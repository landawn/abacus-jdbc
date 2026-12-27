package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.logging.Logger;
import com.landawn.abacus.logging.LoggerFactory;
import com.landawn.abacus.parser.ParserFactory;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Binary;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.u;

class JdbcDaoCacheTest extends JdbcTestSupport {

    // DaoCache Tests
    @Test
    public void testDaoCacheCreate() {
        Jdbc.DaoCache cache = Jdbc.DaoCache.create(100, 1000);
        assertNotNull(cache);
        assertTrue(cache instanceof Jdbc.DefaultDaoCache);
    }

    @Test
    public void testCacheUpdateValidatesMetadataBeforeInvalidatingEntries() {
        final Method builtInMethod = JdbcUtil.BUILT_IN_DAO_UPDATE_METHODS.iterator().next();
        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> missingReturnType = Tuple.of(builtInMethod, ImmutableList.empty(), null);

        for (final Jdbc.DaoCache cache : List.of(Jdbc.DaoCache.createByMap(), Jdbc.DaoCache.createByMap(2), Jdbc.DaoCache.create(10, 0))) {
            cache.put("method#users#1", "cached", null, null, null);
            assertTrue(assertThrows(IllegalArgumentException.class, () -> cache.update("method#users#2", 1, null, null, null)).getMessage()
                    .contains("methodSignature"));
            assertThrows(IllegalArgumentException.class, () -> cache.update("method#users#2", 0, null, null, missingReturnType));
            assertEquals("cached", cache.get("method#users#1", null, null, null));
            assertFalse(cache.put("method#users#null", null, null, null, null));
            cache.clear();
        }
    }

    @Test
    public void testDaoCacheFactoriesPropagateInvalidCapacityAndEvictionDelay() {
        assertThrows(IllegalArgumentException.class, () -> Jdbc.DaoCache.create(-1, 0));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.DaoCache.create(1, -1));
        assertThrows(IllegalArgumentException.class, () -> new Jdbc.DefaultDaoCache(-1, 0));
        assertThrows(IllegalArgumentException.class, () -> new Jdbc.DefaultDaoCache(1, -1));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.DaoCache.createByMap(-1));
        assertThrows(IllegalArgumentException.class, () -> new Jdbc.DaoCacheByMap(-1));
    }

    // DefaultDaoCache.close() (used by createDao to release the cache of a discarded proxy) closes the backing pool:
    // it is idempotent and the cache rejects further use like a pool closed during JVM shutdown. Removal of the pool's
    // shutdown hook is asserted by DaoImplTest.DefaultCacheGateProbe.
    @Test
    public void testDefaultDaoCacheCloseReleasesBackingPool() {
        final Jdbc.DefaultDaoCache cache = new Jdbc.DefaultDaoCache(10, 1000);
        assertTrue(cache.put("method#users#1", "cached", 60_000, 60_000, null, null, null));

        cache.close();
        cache.close();

        assertThrows(IllegalStateException.class, () -> cache.get("method#users#1", null, null, null));
        assertThrows(IllegalStateException.class, cache::clear);
    }

    /** Finds a field of the abacus-common pool, whichever class of its hierarchy declares it. */
    private static Field poolField(final Object pool, final String name) throws NoSuchFieldException {
        for (Class<?> type = pool.getClass(); type != null; type = type.getSuperclass()) {
            for (final Field field : type.getDeclaredFields()) {
                if (field.getName().equals(name)) {
                    field.setAccessible(true);
                    return field;
                }
            }
        }
        throw new NoSuchFieldException(name);
    }

    @Test
    public void testDefaultDaoCacheClosesBackgroundResourcesInTryWithResources() throws Exception {
        final Jdbc.DefaultDaoCache cache = new Jdbc.DefaultDaoCache(10, 60_000);
        final Field poolField = Jdbc.DefaultDaoCache.class.getDeclaredField("pool");
        poolField.setAccessible(true);
        final Object pool = poolField.get(cache);
        final ScheduledFuture<?> evictionTask = (ScheduledFuture<?>) poolField(pool, "scheduleFuture").get(pool);
        final Field hookField = poolField(pool, "shutdownHook");

        try (cache) {
            assertNotNull(hookField.get(pool));
            assertFalse(evictionTask.isCancelled());
            assertTrue(cache.put("key", "value", null, null, null));
        }

        assertTrue(evictionTask.isCancelled());
        assertNull(hookField.get(pool));
        assertThrows(IllegalStateException.class, () -> cache.get("key", null, null, null));
    }

    @Test
    void clear_withoutAnOverrideLeavesLegacyCacheOpen() {
        final LegacyCache legacy = new LegacyCache();
        legacy.clear();
        assertFalse(legacy.closed);
    }

    // createDao closes a cache it created for a proxy that it then discards only if the cache is AutoCloseable: the
    // default cache and the documented forwarding example are released, any other cache is left untouched, and a
    // release failure is logged instead of thrown.
    @Test
    public void testDiscardedProxyCacheIsClosedOnlyWhenAutoCloseable() throws Exception {
        final Method release = DaoImpl.class.getDeclaredMethod("releaseDiscardedDaoCache", Jdbc.DaoCache.class, Logger.class);
        release.setAccessible(true);
        final Logger logger = LoggerFactory.getLogger(JdbcDaoCacheTest.class);

        final Jdbc.DaoCache created = Jdbc.DaoCache.create(10, 60_000);
        release.invoke(null, created, logger);
        assertThrows(IllegalStateException.class, () -> created.get("key", null, null, null));

        final ForwardingCache forwarding = new ForwardingCache(10, 60_000);
        release.invoke(null, forwarding, logger);
        assertThrows(IllegalStateException.class, () -> forwarding.delegate.get("key", null, null, null));

        final Map<String, Object> values = new HashMap<>(Map.of("key", "value"));
        final Jdbc.DaoCache byMap = Jdbc.DaoCache.createByMap(values);
        release.invoke(null, byMap, logger);
        assertEquals("value", byMap.get("key", null, null, null));

        final LegacyCache legacy = new LegacyCache();
        release.invoke(null, legacy, logger);
        assertFalse(legacy.closed);

        final ForwardingCache failing = new ForwardingCache(1, 0) {
            @Override
            public void close() {
                throw new IllegalStateException("injected close failure");
            }
        };

        try {
            release.invoke(null, failing, logger);
        } finally {
            failing.delegate.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void interruptedDiscardedCacheReleaseRestoresTheInterrupt(final boolean wrapped) throws Exception {
        final Method release = DaoImpl.class.getDeclaredMethod("releaseDiscardedDaoCache", Jdbc.DaoCache.class, Logger.class);
        release.setAccessible(true);
        final Jdbc.DaoCache cache = org.mockito.Mockito.mock(Jdbc.DaoCache.class, org.mockito.Mockito.withSettings().extraInterfaces(AutoCloseable.class));
        final InterruptedException interrupt = new InterruptedException("interrupted");
        org.mockito.Mockito.doThrow(wrapped ? new UncheckedInterruptedException(interrupt) : interrupt).when((AutoCloseable) cache).close();

        try {
            release.invoke(null, cache, LoggerFactory.getLogger(JdbcDaoCacheTest.class));
            assertTrue(Thread.interrupted());
            verify((AutoCloseable) cache).close();
        } finally {
            Thread.interrupted();
        }
    }

    // The @Cache(impl = ...) example composes a DefaultDaoCache and forwards close() to release the delegate's
    // eviction task and JVM shutdown hook.
    @Test
    public void testDocumentedForwardingCustomCacheReleasesItsDelegate() throws Exception {
        final ForwardingCache cache = new ForwardingCache(10, 60_000);
        final Field poolField = Jdbc.DefaultDaoCache.class.getDeclaredField("pool");
        poolField.setAccessible(true);
        final Object pool = poolField.get(cache.delegate);
        final ScheduledFuture<?> evictionTask = (ScheduledFuture<?>) poolField(pool, "scheduleFuture").get(pool);
        final Field hookField = poolField(pool, "shutdownHook");

        assertTrue(cache.put("key", "value", null, null, null));
        cache.clear();
        assertNull(cache.delegate.get("key", null, null, null));
        assertFalse(evictionTask.isCancelled());

        cache.close();

        assertTrue(evictionTask.isCancelled());
        assertNull(hookField.get(pool));
        assertThrows(IllegalStateException.class, () -> cache.delegate.get("key", null, null, null));
    }

    @Test
    public void testDaoCacheLifetimeValidationPrecedesNullResultShortCircuit() {
        final Jdbc.DaoCache pooled = Jdbc.DaoCache.create(2, 0);
        assertThrows(IllegalArgumentException.class, () -> pooled.put("key", null, 0, -1, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> pooled.put("key", "value", 0, 1, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> pooled.put("key", "value", 1, 0, null, null, null));
        assertNull(pooled.get("key", null, null, null));

        final Jdbc.DaoCache mapped = Jdbc.DaoCache.createByMap();
        assertTrue(mapped.put("key", "value", 0, -1, null, null, null));
        assertEquals("value", mapped.get("key", null, null, null));
    }

    @Test
    public void testMapBackedCachePropagatesUnsupportedMutationOnlyWhenNeeded() {
        final Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap(Map.of("existing", "value"));
        assertFalse(cache.put("key", null, null, null, null));
        assertFalse(cache.put("key", null, -1, -1, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> cache.put(null, "value", null, null, null));
        assertThrows(UnsupportedOperationException.class, () -> cache.put("key", "value", null, null, null));
        assertThrows(UnsupportedOperationException.class, () -> cache.put("key", "value", 1, 1, null, null, null));
        assertThrows(UnsupportedOperationException.class, cache::clear);
        assertEquals("value", cache.get("existing", null, null, null));
    }

    @Test
    public void testDaoCacheCreateByMap() {
        Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap();
        assertNotNull(cache);
        // Verify the factory produces a DaoCacheByMap instance
        assertTrue(cache instanceof Jdbc.DaoCacheByMap);
        // Verify cache starts empty (get returns null for unknown key)
        assertNull(cache.get("nonexistent", null, null, null));
    }

    @Test
    public void testDaoCacheCreateByMapWithMap() {
        Map<String, Object> map = new HashMap<>();
        map.put("preloaded", "value1");
        Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap(map);
        assertNotNull(cache);
        assertTrue(cache instanceof Jdbc.DaoCacheByMap);
        // Verify the cache is backed by the provided map and can see pre-existing entries
        assertEquals("value1", cache.get("preloaded", null, null, null));
    }

    @Test
    public void testDaoCacheCreateByMapWithNullMap() {
        assertThrows(IllegalArgumentException.class, () -> Jdbc.DaoCache.createByMap(null));
        assertThrows(IllegalArgumentException.class, () -> new Jdbc.DaoCacheByMap(null));
    }

    @Test
    public void testDaoCacheByMapConstructors() {
        // Default constructor: empty cache backed by ConcurrentHashMap
        Jdbc.DaoCacheByMap cache1 = new Jdbc.DaoCacheByMap();
        assertNotNull(cache1);
        assertTrue(cache1.cache().isEmpty());

        // Capacity constructor: empty cache with initial capacity
        Jdbc.DaoCacheByMap cache2 = new Jdbc.DaoCacheByMap(50);
        assertNotNull(cache2);
        assertTrue(cache2.cache().isEmpty());

        // Map constructor: cache backed by the provided map
        Map<String, Object> map = new HashMap<>();
        map.put("key1", "val1");
        Jdbc.DaoCacheByMap cache3 = new Jdbc.DaoCacheByMap(map);
        assertNotNull(cache3);
        // Verify the backing map is the same instance and contains the pre-loaded entry
        assertSame(map, cache3.cache());
        assertEquals(1, cache3.cache().size());
        assertEquals("val1", cache3.cache().get("key1"));
    }

    // DaoCacheByMap Tests
    @Test
    public void testDaoCacheByMapGetPut() throws Exception {
        Jdbc.DaoCacheByMap cache = new Jdbc.DaoCacheByMap();

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        String cacheKey = "testKey";
        Object result = "testResult";

        // Initially should be null
        assertNull(cache.get(cacheKey, null, null, methodSignature));

        // Put and get
        assertTrue(cache.put(cacheKey, result, null, null, methodSignature));
        assertEquals(result, cache.get(cacheKey, null, null, methodSignature));
    }

    // Bug fix: DaoCacheByMap.put() should reject null cache keys consistently with DefaultDaoCache.
    @Tag("2025")
    @Test
    public void testDaoCacheByMapPut_NullKey_ThrowsIAE() throws Exception {
        Jdbc.DaoCacheByMap cache = new Jdbc.DaoCacheByMap();

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        assertThrows(IllegalArgumentException.class, () -> cache.put(null, "value", null, null, methodSignature));
    }

    @Test
    public void testDaoCacheByMapPutNullResult() throws Exception {
        Jdbc.DaoCacheByMap cache = new Jdbc.DaoCacheByMap();

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        // null result should return false and not be stored
        assertFalse(cache.put("key1", null, null, null, methodSignature));
        assertNull(cache.get("key1", null, null, methodSignature));

        // null result with TTL should return false too
        assertFalse(cache.put("key2", null, 5000, 3000, null, null, methodSignature));
        assertNull(cache.get("key2", null, null, methodSignature));
    }

    @Test
    public void testDaoCacheByMapPutWithTTL() throws Exception {
        Jdbc.DaoCacheByMap cache = new Jdbc.DaoCacheByMap();

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        String cacheKey = "testKey";
        Object result = "testResult";

        // TTL is ignored in map implementation
        assertTrue(cache.put(cacheKey, result, 5000, 3000, null, null, methodSignature));
        assertEquals(result, cache.get(cacheKey, null, null, methodSignature));
    }

    @Tag("2025")
    @Test
    public void testDaoCacheByMapPutWithTTL_NullKey_ThrowsIAE() throws Exception {
        Jdbc.DaoCacheByMap cache = new Jdbc.DaoCacheByMap();

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        assertThrows(IllegalArgumentException.class, () -> cache.put(null, "value", 5000L, 3000L, null, null, methodSignature));
    }

    @Test
    public void testDaoCacheByMapUpdate() throws Exception {
        Jdbc.DaoCacheByMap cache = new Jdbc.DaoCacheByMap();

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        // Put some entries
        cache.put("method#users#params1", "result1", null, null, methodSignature);
        cache.put("method#products#params2", "result2", null, null, methodSignature);
        cache.put("method#users#params3", "result3", null, null, methodSignature);

        // Update with table name
        cache.update("method#users#updateParams", 1, null, null, methodSignature);

        // Users entries should be removed
        assertNull(cache.get("method#users#params1", null, null, methodSignature));
        assertNull(cache.get("method#users#params3", null, null, methodSignature));
        // Products entry should remain
        assertEquals("result2", cache.get("method#products#params2", null, null, methodSignature));
    }

    @Test
    public void testDaoCacheByMapUpdate_OnlyInvalidatesExactTableSegment() throws Exception {
        Jdbc.DaoCacheByMap cache = new Jdbc.DaoCacheByMap();

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        cache.put("method#users#params1", "users", null, null, methodSignature);
        cache.put("method#superusers#params2", "superusers", null, null, methodSignature);
        cache.put("method#orders#[\"users\"]", "orders", null, null, methodSignature);

        cache.update("method#users#updateParams", 1, null, null, methodSignature);

        assertNull(cache.get("method#users#params1", null, null, methodSignature));
        assertEquals("superusers", cache.get("method#superusers#params2", null, null, methodSignature));
        assertEquals("orders", cache.get("method#orders#[\"users\"]", null, null, methodSignature));
    }

    @Test
    public void testDaoCacheByMapUpdate_TableSegmentMatchedInPlaceIgnoringCase() throws Exception {
        final Map<String, Object> backingMap = new HashMap<>();
        final Jdbc.DaoCacheByMap cache = new Jdbc.DaoCacheByMap(backingMap);

        final Method method = Object.class.getMethods()[0];
        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, ImmutableList.empty(), Object.class);

        backingMap.put("m#USERS#1#[1]", "upper");
        backingMap.put("#Users#", "tableKey");
        backingMap.put("m#user#1#[1]", "prefixTable");
        backingMap.put("m#users2#1#[1]", "longerTable");
        backingMap.put("m##users#[1]", "emptyTableSegment");
        backingMap.put("m#users", "noSecondSeparator");
        backingMap.put("users", "noSeparator");
        backingMap.put(null, "nullKey");

        cache.update("#users#", null, null, null, methodSignature);

        assertFalse(backingMap.containsKey("m#USERS#1#[1]"));
        assertFalse(backingMap.containsKey("#Users#"));
        assertEquals("prefixTable", backingMap.get("m#user#1#[1]"));
        assertEquals("longerTable", backingMap.get("m#users2#1#[1]"));
        assertEquals("emptyTableSegment", backingMap.get("m##users#[1]"));
        assertEquals("noSecondSeparator", backingMap.get("m#users"));
        assertEquals("noSeparator", backingMap.get("users"));
        assertEquals("nullKey", backingMap.get(null));
    }

    @Test
    public void testDaoCacheByMapUpdate_EmptyTableName() throws Exception {
        Jdbc.DaoCacheByMap cache = new Jdbc.DaoCacheByMap();

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        cache.put("entry1", "val1", null, null, methodSignature);
        cache.put("entry2", "val2", null, null, methodSignature);

        // key without '#' → empty table name → entire cache cleared
        cache.update("simplekey", 1, null, null, methodSignature);

        assertNull(cache.get("entry1", null, null, methodSignature));
        assertNull(cache.get("entry2", null, null, methodSignature));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = { 0, 1 })
    void builtInUpdatePreservesCachedRowsOnlyForAKnownZeroCount(final Integer count) throws Exception {
        final Method update = CrudDao.class.getMethod("update", Object.class);
        assertTrue(JdbcUtil.BUILT_IN_DAO_UPDATE_METHODS.contains(update));
        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature = Tuple.of(update, ImmutableList.of(Object.class), int.class);
        try (var defaultCache = new Jdbc.DefaultDaoCache(10, 0)) {
            for (final Jdbc.DaoCache cache : List.of(Jdbc.DaoCache.createByMap(), defaultCache)) {
                cache.put("method#users#params", "cached", null, null, signature);
                cache.put("method#roles#params", "separate", null, null, signature);

                cache.update("method#users#update", count, null, null, signature);

                assertEquals(Integer.valueOf(0).equals(count) ? "cached" : null, cache.get("method#users#params", null, null, signature));
                assertEquals("separate", cache.get("method#roles#params", null, null, signature));
            }
        }
    }

    // DefaultDaoCache Tests
    @Test
    public void testDefaultDaoCacheGetPut() throws Exception {
        Jdbc.DefaultDaoCache cache = new Jdbc.DefaultDaoCache(100, 1000);

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        String cacheKey = "testKey";
        Object result = "testResult";

        // Initially should be null
        assertNull(cache.get(cacheKey, null, null, methodSignature));

        // Put and get
        assertTrue(cache.put(cacheKey, result, null, null, methodSignature));
        assertEquals(result, cache.get(cacheKey, null, null, methodSignature));
    }

    // Regression: DefaultDaoCache.put used to accept null result, but a cached null is
    // indistinguishable from a miss under the sentinel-free get() contract — so the slot was
    // wasted and the underlying method got re-invoked on every call. DaoCacheByMap already
    // rejected null result; this brings the default impl in line.
    @Tag("2025")
    @Test
    public void testDefaultDaoCachePut_NullResultRejected() throws Exception {
        Jdbc.DefaultDaoCache cache = new Jdbc.DefaultDaoCache(1000, 3000);

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        // Both overloads must return false (rejected) for a null result.
        assertFalse(cache.put("key1", null, null, null, methodSignature));
        assertFalse(cache.put("key2", null, 5000L, 3000L, null, null, methodSignature));

        // Subsequent get must return null (true "miss"), not a wrapped null sentinel.
        assertNull(cache.get("key1", null, null, methodSignature));
        assertNull(cache.get("key2", null, null, methodSignature));

        // Sanity: a non-null result IS stored.
        assertTrue(cache.put("key3", "the-value", null, null, methodSignature));
        assertEquals("the-value", cache.get("key3", null, null, methodSignature));
    }

    @Test
    public void testDefaultDaoCachePutWithTTL() throws Exception {
        Jdbc.DefaultDaoCache cache = new Jdbc.DefaultDaoCache(100, 1000);

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        String cacheKey = "testKey";
        Object result = "testResult";

        assertTrue(cache.put(cacheKey, result, 5000, 3000, null, null, methodSignature));
        assertEquals(result, cache.get(cacheKey, null, null, methodSignature));
    }

    @Test
    public void testDefaultDaoCacheUpdate() throws Exception {
        Jdbc.DefaultDaoCache cache = new Jdbc.DefaultDaoCache(100, 1000);

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        // Put some entries
        cache.put("method#users#params1", "result1", null, null, methodSignature);
        cache.put("method#products#params2", "result2", null, null, methodSignature);
        cache.put("method#users#params3", "result3", null, null, methodSignature);

        // Update with table name
        cache.update("method#users#updateParams", 1, null, null, methodSignature);

        // Users entries should be removed
        assertNull(cache.get("method#users#params1", null, null, methodSignature));
        assertNull(cache.get("method#users#params3", null, null, methodSignature));
        // Products entry should remain
        assertEquals("result2", cache.get("method#products#params2", null, null, methodSignature));
    }

    @Test
    public void testDefaultDaoCacheUpdate_OnlyInvalidatesExactTableSegment() throws Exception {
        Jdbc.DefaultDaoCache cache = new Jdbc.DefaultDaoCache(100, 1000);

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        cache.put("method#users#params1", "users", null, null, methodSignature);
        cache.put("method#superusers#params2", "superusers", null, null, methodSignature);
        cache.put("method#orders#[\"users\"]", "orders", null, null, methodSignature);

        cache.update("method#users#updateParams", 1, null, null, methodSignature);

        assertNull(cache.get("method#users#params1", null, null, methodSignature));
        assertEquals("superusers", cache.get("method#superusers#params2", null, null, methodSignature));
        assertEquals("orders", cache.get("method#orders#[\"users\"]", null, null, methodSignature));
    }

    @Test
    public void testDefaultDaoCacheUpdate_EmptyTableName() throws Exception {
        Jdbc.DefaultDaoCache cache = new Jdbc.DefaultDaoCache(100, 1000);

        Method method = Object.class.getMethods()[0];
        ImmutableList<Class<?>> paramTypes = ImmutableList.empty();
        Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(method, paramTypes, Object.class);

        cache.put("entry1", "val1", null, null, methodSignature);
        cache.put("entry2", "val2", null, null, methodSignature);

        // key without '#' → empty table name → entire pool cleared
        cache.update("simplekey", 1, null, null, methodSignature);

        assertNull(cache.get("entry1", null, null, methodSignature));
        assertNull(cache.get("entry2", null, null, methodSignature));
    }

    // Review 2026-11-02: a built-in batch method returns the sum of the positive update counts, which is 0 when the driver
    // reports Statement.SUCCESS_NO_INFO for its statements (Oracle before 12c) although rows were changed. Both built-in caches
    // took that 0 for "no row changed" and skipped the invalidation. (DaoCacheTransactionTest covers it through a CRUD DAO in an
    // openDaoCacheScope.)
    @Test
    public void testBuiltInCachesUpdate_BuiltInBatchMethodZeroResult_StillInvalidates() throws Exception {
        final List<Method> batchMethods = JdbcUtil.BUILT_IN_DAO_UPDATE_METHODS.stream()
                .filter(m -> List.of("batchUpdate", "batchDelete", "batchDeleteByIds").contains(m.getName()) && m.getReturnType() == int.class)
                .toList();
        assertFalse(batchMethods.isEmpty());

        for (final Method batchMethod : batchMethods) {
            final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(batchMethod, ImmutableList.empty(), int.class);

            try (Jdbc.DefaultDaoCache defaultCache = new Jdbc.DefaultDaoCache(10, 0)) {
                for (final Jdbc.DaoCache cache : List.of(Jdbc.DaoCache.createByMap(), defaultCache)) {
                    cache.put("method#users#params", "cached", null, null, methodSignature);

                    cache.update("method#users#batch", 0, null, null, methodSignature);

                    assertNull(cache.get("method#users#params", null, null, methodSignature), batchMethod + " " + cache.getClass().getSimpleName());
                }
            }
        }
    }

    // A built-in batch method called with a null or empty collection runs no SQL (DaoImpl returns 0 at once): invalidating for
    // it made a loop of empty batches scan and clear the table's entries every time. A non-empty batch's 0, and the update
    // after a commit (no args), still invalidate.
    @Test
    public void testBuiltInCachesUpdate_BuiltInBatchMethodWithNoElement_DoesNotInvalidate() throws Exception {
        final List<Method> batchMethods = JdbcUtil.BUILT_IN_DAO_UPDATE_METHODS.stream()
                .filter(m -> List.of("batchUpdate", "batchDelete", "batchDeleteByIds").contains(m.getName()) && m.getReturnType() == int.class)
                .toList();
        assertFalse(batchMethods.isEmpty());

        for (final Method batchMethod : batchMethods) {
            final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(batchMethod, ImmutableList.empty(), int.class);
            final int paramCount = batchMethod.getParameterCount();
            final Object[] emptyArgs = new Object[paramCount];
            emptyArgs[0] = List.of();
            final Object[] nullArgs = new Object[paramCount];
            final Object[] nonEmptyArgs = new Object[paramCount];
            nonEmptyArgs[0] = List.of(1L);

            try (Jdbc.DefaultDaoCache defaultCache = new Jdbc.DefaultDaoCache(10, 0)) {
                for (final Jdbc.DaoCache cache : List.of(Jdbc.DaoCache.createByMap(), defaultCache)) {
                    final String label = batchMethod + " " + cache.getClass().getSimpleName();
                    cache.put("method#users#params", "cached", null, null, methodSignature);

                    cache.update("method#users#batch", 0, null, emptyArgs, methodSignature);
                    cache.update("method#users#batch", 0, null, nullArgs, methodSignature);
                    assertEquals("cached", cache.get("method#users#params", null, null, methodSignature), label);

                    cache.update("method#users#batch", 0, null, nonEmptyArgs, methodSignature);
                    assertNull(cache.get("method#users#params", null, null, methodSignature), label);

                    cache.put("method#users#params", "cached", null, null, methodSignature);
                    cache.update("#users#", null, null, null, methodSignature); // the update after a commit: no args, no result
                    assertNull(cache.get("method#users#params", null, null, methodSignature), label);
                }
            }
        }
    }

    // The same skip for the built-in batch writes that return no count (batchInsert's IDs, batchSave's void, batchUpsert's
    // entities): an empty or null collection runs no SQL, also as the second argument of a named-SQL overload (after the SQL),
    // while a non-empty one still invalidates.
    @ParameterizedTest(name = "include parameter types = {0}")
    @ValueSource(booleans = { false, true })
    public void testBuiltInCachesUpdate_BuiltInBatchInsertSaveUpsertWithNoElement_DoesNotInvalidate(final boolean includeParameterTypes) throws Exception {
        final List<Method> batchMethods = JdbcUtil.BUILT_IN_DAO_UPDATE_METHODS.stream()
                .filter(m -> List.of("batchInsert", "batchSave", "batchUpsert").contains(m.getName()))
                .toList();
        assertTrue(batchMethods.stream().map(Method::getName).distinct().count() == 3, batchMethods.toString());

        for (final Method batchMethod : batchMethods) {
            final ImmutableList<Class<?>> types = includeParameterTypes ? ImmutableList.copyOf(List.of(batchMethod.getParameterTypes()))
                    : ImmutableList.empty();
            final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature = Tuple.of(batchMethod, types, batchMethod.getReturnType());
            final int paramCount = batchMethod.getParameterCount();
            final boolean namedSql = batchMethod.getParameterTypes()[0] == String.class;
            final Object emptyResult = batchMethod.getReturnType() == void.class ? null : List.of();
            final int entitiesIndex = namedSql ? 1 : 0;
            final String namedInsertSql = "INSERT INTO users (name) VALUES (:name)";
            final Object[] emptyArgs = new Object[paramCount];
            final Object[] nullArgs = new Object[paramCount];
            final Object[] nonEmptyArgs = new Object[paramCount];
            if (namedSql) {
                emptyArgs[0] = namedInsertSql;
                nullArgs[0] = namedInsertSql;
                nonEmptyArgs[0] = namedInsertSql;
            }
            emptyArgs[entitiesIndex] = List.of();
            nonEmptyArgs[entitiesIndex] = List.of(new Object());

            try (Jdbc.DefaultDaoCache defaultCache = new Jdbc.DefaultDaoCache(10, 0)) {
                for (final Jdbc.DaoCache cache : List.of(Jdbc.DaoCache.createByMap(), defaultCache)) {
                    final String label = batchMethod + " " + cache.getClass().getSimpleName();
                    cache.put("method#users#params", "cached", null, null, methodSignature);

                    cache.update("method#users#batch", emptyResult, null, emptyArgs, methodSignature);
                    cache.update("method#users#batch", emptyResult, null, nullArgs, methodSignature);
                    assertEquals("cached", cache.get("method#users#params", null, null, methodSignature), label);

                    cache.put("method#roles#params", "separate", null, null, methodSignature);
                    cache.update("method#users#batch", emptyResult, null, nonEmptyArgs, methodSignature);
                    assertEquals("separate", cache.get("method#roles#params", null, null, methodSignature), label);
                    assertNull(cache.get("method#users#params", null, null, methodSignature), label);
                }
            }
        }
    }

    // DaoCacheByMap identity, hashCode, toString, and key-set invalidation

    @Test
    void distinctCachesWithEqualContentsAreNotEqual() {
        final Jdbc.DaoCache first = Jdbc.DaoCache.createByMap();
        final Jdbc.DaoCache second = Jdbc.DaoCache.createByMap();

        assertNotEquals(first, second);
        assertEquals(first, first);

        final Map<String, Object> shared = new HashMap<>();
        assertNotEquals(Jdbc.DaoCache.createByMap(shared), Jdbc.DaoCache.createByMap(shared));
    }

    @Test
    void hashCodeDoesNotChangeWhenEntriesAreAdded() {
        final Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap();
        final Set<Jdbc.DaoCache> caches = new HashSet<>();
        caches.add(cache);
        final int hash = cache.hashCode();

        assertTrue(cache.put("m#users#1#[1]", "cached", null, null, null));

        assertEquals(hash, cache.hashCode());
        assertTrue(caches.contains(cache));
    }

    @Test
    void toStringDoesNotPrintCachedResults() {
        final Jdbc.DaoCacheByMap cache = new Jdbc.DaoCacheByMap();
        cache.put("m#users#1#[1]", "secret-cached-row", null, null, null);
        final JdbcUtil.DaoCreationOptions options = JdbcUtil.DaoCreationOptions.builder().cache(cache).build();

        assertFalse(cache.toString().contains("secret-cached-row"), cache.toString());
        assertFalse(options.toString().contains("secret-cached-row"), options.toString());
        assertTrue(cache.toString().contains("size=1"), cache.toString());
    }

    @Test
    void daoCacheByMapInvalidatesByKeySetWithoutTouchingOtherTables() throws NoSuchMethodException {
        final Map<String, Object> backing = new HashMap<>();
        final Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap(backing);
        final Method dummyMethod = Object.class.getMethod("toString");
        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> sig = Tuple.of(dummyMethod, ImmutableList.empty(), String.class);

        assertTrue(cache.put("Dao.find#users#d1#[1]", "u1", null, null, sig));
        assertTrue(cache.put("Dao.find#USERS#d2#[2]", "u2", null, null, sig));
        assertTrue(cache.put("Dao.find#orders#d1#[1]", "o1", null, null, sig));

        cache.update("Dao.update#users#d1#[1]", 1, null, null, sig);

        assertNull(cache.get("Dao.find#users#d1#[1]", null, null, sig));
        assertNull(cache.get("Dao.find#USERS#d2#[2]", null, null, sig));
        assertEquals("o1", cache.get("Dao.find#orders#d1#[1]", null, null, sig));
        assertEquals(1, backing.size());
    }

    // Named-SQL batch argument resolution

    private static Method batchInsertMethod(final Class<?>... parameterTypes) {
        return JdbcUtil.BUILT_IN_DAO_UPDATE_METHODS.stream()
                .filter(it -> it.getName().equals("batchInsert") && Arrays.equals(it.getParameterTypes(), parameterTypes))
                .findFirst()
                .orElseThrow();
    }

    private static boolean isNoRow(final Method method, final Object... args) {
        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature = Tuple.of(method, ImmutableList.copyOf(List.of(method.getParameterTypes())),
                method.getReturnType());
        return Jdbc.isBuiltInUpdateOfNoRow(null, args, signature);
    }

    @Test
    void nullSqlArgumentIsNotAnEmptyBatch() {
        final Method namedSql = batchInsertMethod(String.class, Collection.class);
        final Method plain = batchInsertMethod(Collection.class);

        assertFalse(isNoRow(namedSql, null, List.of("entity")));
        assertTrue(isNoRow(namedSql, null, List.of()));
        assertTrue(isNoRow(namedSql, "INSERT", null));

        assertFalse(isNoRow(plain, List.of("entity")));
        assertTrue(isNoRow(plain, new Object[] { null }));
        assertFalse(isNoRow(plain, (Object[]) null));
    }

    @Test
    void missingCollectionArgumentStillInvalidates() {
        final Method namedSql = batchInsertMethod(String.class, Collection.class);

        assertFalse(isNoRow(namedSql, "INSERT"));
        assertFalse(isNoRow(namedSql));
    }

    @Test
    public void testDaoCacheInvalidatesNamedSqlBatchInsertWithNullSqlAndNonEmptyEntities() throws Exception {
        final Method batchInsertWithNamedSql = CrudDao.class.getMethod("batchInsert", String.class, Collection.class);
        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> sig = Tuple.of(batchInsertWithNamedSql, ImmutableList.of(String.class, Collection.class),
                List.class);

        try (Jdbc.DefaultDaoCache defaultCache = new Jdbc.DefaultDaoCache(16, 0)) {
            final String readKey = "UserDao.findById#users#dao1#[1]";
            defaultCache.put(readKey, "cachedUser", null, new Object[] { 1L }, sig);
            assertEquals("cachedUser", defaultCache.get(readKey, null, null, sig));

            defaultCache.update("UserDao.batchInsert#users#dao1#[]", Collections.emptyList(), null, new Object[] { null, Collections.emptyList() }, sig);
            assertEquals("cachedUser", defaultCache.get(readKey, null, null, sig));

            defaultCache.update("UserDao.batchInsert#users#dao1#[]", List.of(1L), null, new Object[] { null, List.of(new TestEntity()) }, sig);
            assertNull(defaultCache.get(readKey, null, null, sig));
        }

        final Jdbc.DaoCache mapCache = Jdbc.DaoCache.createByMap();
        final String readKey = "UserDao.findById#users#dao1#[1]";
        mapCache.put(readKey, "cachedUser", null, new Object[] { 1L }, sig);
        mapCache.update("UserDao.batchInsert#users#dao1#[]", List.of(1L), null, new Object[] { null, List.of(new TestEntity()) }, sig);
        assertNull(mapCache.get(readKey, null, null, sig));
    }

    private static boolean invalidatesCachedRead(final Jdbc.DaoCache cache, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> sig) {
        final String readKey = "UserDao.findById#users#dao1#[1]";
        cache.put(readKey, "cachedUser", null, new Object[] { 1L }, sig);
        cache.update("UserDao.batchInsert#users#dao1#[]", Collections.emptyList(), null, args, sig);

        final boolean invalidated = cache.get(readKey, null, null, sig) == null;
        cache.clear();
        return invalidated;
    }

    @Test
    public void testDaoCacheLocatesBatchCollectionFromMethodWhenSignatureHasNoParameterTypes() throws Exception {
        final Method namedSqlBatchInsert = CrudDao.class.getMethod("batchInsert", String.class, Collection.class);
        final Method batchInsert = CrudDao.class.getMethod("batchInsert", Collection.class);
        final List<TestEntity> entities = List.of(new TestEntity());

        try (Jdbc.DefaultDaoCache defaultCache = new Jdbc.DefaultDaoCache(16, 0)) {
            for (final Jdbc.DaoCache cache : List.of(defaultCache, Jdbc.DaoCache.createByMap())) {
                for (final ImmutableList<Class<?>> noParamTypes : Arrays.<ImmutableList<Class<?>>> asList(null, ImmutableList.empty())) {
                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> namedSqlSig = Tuple.of(namedSqlBatchInsert, noParamTypes, List.class);

                    assertFalse(invalidatesCachedRead(cache, new Object[] { null, Collections.emptyList() }, namedSqlSig));
                    assertFalse(invalidatesCachedRead(cache, new Object[] { "INSERT INTO users (name) VALUES (:name)", null }, namedSqlSig));
                    assertFalse(invalidatesCachedRead(cache, new Object[] { "INSERT INTO users (name) VALUES (:name)", Collections.emptyList() }, namedSqlSig));
                    assertTrue(invalidatesCachedRead(cache, new Object[] { null, entities }, namedSqlSig));
                    assertTrue(invalidatesCachedRead(cache, new Object[] { "INSERT INTO users (name) VALUES (:name)", entities }, namedSqlSig));

                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> sig = Tuple.of(batchInsert, noParamTypes, List.class);

                    assertFalse(invalidatesCachedRead(cache, new Object[] { Collections.emptyList() }, sig));
                    assertFalse(invalidatesCachedRead(cache, new Object[] { null }, sig));
                    assertTrue(invalidatesCachedRead(cache, new Object[] { entities }, sig));
                }
            }
        }
    }

    @Test
    public void testDaoCacheInvalidatesBatchWriteWhoseCollectionArgumentIsMissing() throws Exception {
        final Method namedSqlBatchInsert = CrudDao.class.getMethod("batchInsert", String.class, Collection.class);

        try (Jdbc.DefaultDaoCache defaultCache = new Jdbc.DefaultDaoCache(16, 0)) {
            for (final Jdbc.DaoCache cache : List.of(defaultCache, Jdbc.DaoCache.createByMap())) {
                for (final ImmutableList<Class<?>> paramTypes : Arrays.<ImmutableList<Class<?>>> asList(ImmutableList.of(String.class, Collection.class),
                        null)) {
                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> sig = Tuple.of(namedSqlBatchInsert, paramTypes, List.class);

                    assertTrue(invalidatesCachedRead(cache, new Object[] { null }, sig));
                    assertTrue(invalidatesCachedRead(cache, new Object[] { "INSERT INTO users (name) VALUES (:name)" }, sig));
                    assertTrue(invalidatesCachedRead(cache, new Object[0], sig));
                    assertTrue(invalidatesCachedRead(cache, null, sig));
                    assertTrue(invalidatesCachedRead(cache, new Object[] { "INSERT INTO users (name) VALUES (:name)", "not-a-collection" }, sig));
                }
            }
        }
    }

    @Test
    public void testDaoCacheInvalidatesPrimitiveIntOrLongUpdateWhenResultIsNull() throws Exception {
        final Method deleteById = CrudDao.class.getMethod("deleteById", Object.class);
        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> intSig = Tuple.of(deleteById, ImmutableList.of(Object.class), int.class);
        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> longSig = Tuple.of(deleteById, ImmutableList.of(Object.class), long.class);

        try (Jdbc.DefaultDaoCache defaultCache = new Jdbc.DefaultDaoCache(16, 0)) {
            for (final Jdbc.DaoCache cache : List.of(defaultCache, Jdbc.DaoCache.createByMap())) {
                for (final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> sig : List.of(intSig, longSig)) {
                    cache.put("method#users#1", "cached", null, null, sig);
                    cache.update("method#users#del", null, null, null, sig);
                    assertNull(cache.get("method#users#1", null, null, sig));
                }
            }
        }
    }

    // Cache key encoding & JSON mode cache key creation

    @Test
    public void testEncodeCacheKeySegmentEscapesSeparatorAndPercent() throws Exception {
        assertEquals("users", JdbcUtil.encodeCacheKeySegment("users"));
        assertEquals("temp%23items", JdbcUtil.encodeCacheKeySegment("temp#items"));
        assertEquals("100%25%23tbl", JdbcUtil.encodeCacheKeySegment("100%#tbl"));

        final Method getMethod = CrudDao.class.getMethod("get", Object.class);
        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> sig = Tuple.of(getMethod, ImmutableList.of(Object.class), Object.class);
        final String keyWithHashTable = JdbcUtil.createCacheKey("temp#items", "Dao.get", "dao1", new Object[] { 1L },
                LoggerFactory.getLogger(JdbcDaoCacheTest.class));
        final String keyOtherTable = JdbcUtil.createCacheKey("temp", "Dao.get", "dao1", new Object[] { 1L }, LoggerFactory.getLogger(JdbcDaoCacheTest.class));

        final Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap();
        cache.put(keyWithHashTable, "v1", null, new Object[] { 1L }, sig);
        cache.put(keyOtherTable, "v2", null, new Object[] { 1L }, sig);

        cache.update("#" + JdbcUtil.encodeCacheKeySegment("temp#items") + "#", null, null, null, sig);
        assertNull(cache.get(keyWithHashTable, null, null, sig));
        assertEquals("v2", cache.get(keyOtherTable, null, null, sig));
    }

    public record FloatingPointBindings(Double score, Float rating) {
    }

    public static class CacheKeyChildBean {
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

    @Test
    void jsonConditionKeysPreserveMembershipRowsAndSkipUnsupportedOperandsQuietly() {
        try (MockedStatic<ParserFactory> pf = mockStatic(ParserFactory.class, CALLS_REAL_METHODS)) {
            pf.when(ParserFactory::isKryoParserAvailable).thenReturn(false);
            final var logger = mock(Logger.class);
            final java.util.function.Function<Object, String> key = arg -> JdbcUtil.createCacheKey("items", "ItemDao.find", "dao1", new Object[] { arg },
                    logger);
            final List<String> props = List.of("a", "b");
            final String rows = key.apply(Filters.in(props, List.of(List.of(1, 2), List.of(3, 4))));
            assertNotNull(rows);
            assertNotEquals(rows, key.apply(Filters.in(props, List.of(List.of(1L, 2), List.of(3, 4)))));
            assertNotNull(key.apply(Filters.notIn(props, List.of(List.of(1, 2)))));
            assertNull(key.apply(Filters.in(props, List.of(List.of(1, List.of(2, 3))))));
            for (final Operator op : List.of(Operator.IN, Operator.NOT_IN)) {
                final String ids = key.apply(new Binary("id", op, List.of(1, 2)));
                assertNotNull(ids);
                assertNotEquals(ids, key.apply(new Binary("id", op, List.of(1L, 2))));
                assertNotEquals(ids, key.apply(new Binary("id", op, List.of(1, 3))));
                assertNull(key.apply(new Binary("id", op, List.of(List.of(1, 2)))));
            }
            assertNull(key.apply(Filters.eq("id", EntityId.of("id", 1))));
            for (final Number value : List.of(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Float.NaN, Float.POSITIVE_INFINITY,
                    Float.NEGATIVE_INFINITY)) {
                assertNull(key.apply(Filters.eq("score", value)));
                assertNull(key.apply(Filters.in("score", List.of(1, value))));
                final Object typed = DaoUtil.TypedParameter.of(value,
                        ParserUtil.getBeanInfo(FloatingPointBindings.class).getPropInfo(value instanceof Double ? "score" : "rating"));
                assertInstanceOf(DaoUtil.TypedParameter.class, typed);
                assertNull(key.apply(Filters.eq("score", typed)));
            }
            verifyNoInteractions(logger);
        }
    }

    @Test
    void createCacheKeyInJsonModeSnapshotsEntityIdsConditionsMapsArraysAndHolders() {
        try (MockedStatic<ParserFactory> pf = mockStatic(ParserFactory.class, CALLS_REAL_METHODS)) {
            pf.when(ParserFactory::isKryoParserAvailable).thenReturn(false);

            final java.util.function.Function<Object, String> jsonKey = arg -> JdbcUtil.createCacheKey("items", "ItemDao.find", "dao1", new Object[] { arg },
                    JdbcUtil.logger);

            // (a) EntityId with distinct entityName values (and unnamed EntityId) holding Condition and TypedParameter.
            final String userCondKey = jsonKey.apply(EntityId.of("User", "k", Filters.eq("a", 1)));
            final String orderCondKey = jsonKey.apply(EntityId.of("Order", "k", Filters.eq("a", 1)));
            final String unnamedCondKey = jsonKey.apply(EntityId.of("k", Filters.eq("a", 1)));
            final String userOtherCondKey = jsonKey.apply(EntityId.of("User", "k", Filters.eq("a", 2)));
            assertNotNull(userCondKey);
            assertNotNull(orderCondKey);
            assertNotNull(unnamedCondKey);
            assertNotNull(userOtherCondKey);
            assertNotEquals(userCondKey, orderCondKey);
            assertNotEquals(userCondKey, unnamedCondKey);
            assertNotEquals(orderCondKey, unnamedCondKey);
            assertNotEquals(userCondKey, userOtherCondKey);
            assertEquals(userCondKey, jsonKey.apply(EntityId.of("User", "k", Filters.eq("a", 1))));
            assertEquals(unnamedCondKey, jsonKey.apply(EntityId.of("k", Filters.eq("a", 1))));

            final Object typedLong1 = DaoUtil.TypedParameter.of(1L, ParserUtil.getBeanInfo(CacheKeyChildBean.class).getPropInfo("id"));
            final Object typedLong2 = DaoUtil.TypedParameter.of(2L, ParserUtil.getBeanInfo(CacheKeyChildBean.class).getPropInfo("id"));
            final Object typedStr1 = DaoUtil.TypedParameter.of("1", ParserUtil.getBeanInfo(CacheKeyChildBean.class).getPropInfo("name"));
            assertInstanceOf(DaoUtil.TypedParameter.class, typedLong1);
            assertInstanceOf(DaoUtil.TypedParameter.class, typedLong2);
            assertInstanceOf(DaoUtil.TypedParameter.class, typedStr1);

            final String userTypedKey = jsonKey.apply(EntityId.of("User", "k", typedLong1));
            final String orderTypedKey = jsonKey.apply(EntityId.of("Order", "k", typedLong1));
            final String unnamedTypedKey = jsonKey.apply(EntityId.of("k", typedLong1));
            final String userTypedDiffValKey = jsonKey.apply(EntityId.of("User", "k", typedLong2));
            final String userTypedDiffTypeKey = jsonKey.apply(EntityId.of("User", "k", typedStr1));
            assertNotNull(userTypedKey);
            assertNotNull(orderTypedKey);
            assertNotNull(unnamedTypedKey);
            assertNotNull(userTypedDiffValKey);
            assertNotNull(userTypedDiffTypeKey);
            assertNotEquals(userTypedKey, orderTypedKey);
            assertNotEquals(userTypedKey, unnamedTypedKey);
            assertNotEquals(orderTypedKey, unnamedTypedKey);
            assertNotEquals(userTypedKey, userTypedDiffValKey);
            assertNotEquals(userTypedKey, userTypedDiffTypeKey);
            assertEquals(userTypedKey, jsonKey.apply(EntityId.of("User", "k", typedLong1)));

            // (b) Map with distinct Condition keys having identical toString(): eq("id", 1) vs eq("id", 1L).
            final Condition eqInt = Filters.eq("id", 1);
            final Condition eqLong = Filters.eq("id", 1L);
            assertEquals(eqInt.toString(), eqLong.toString());
            assertNotEquals(eqInt, eqLong);

            final Map<Object, Object> mapA = new LinkedHashMap<>();
            mapA.put(eqInt, "int-entry");
            mapA.put(eqLong, "long-entry");
            final Map<Object, Object> mapB = new LinkedHashMap<>();
            mapB.put(eqInt, "int-entry-modified");
            mapB.put(eqLong, "long-entry");
            final String mapAKey = jsonKey.apply(mapA);
            final String mapBKey = jsonKey.apply(mapB);
            assertNotNull(mapAKey);
            assertNotNull(mapBKey);
            assertNotEquals(mapAKey, mapBKey, "normalized Map entry pairs must not overwrite distinct Condition keys with equal toString()");
            assertEquals(mapAKey, jsonKey.apply(mapA));

            final String intOnlyKey = jsonKey.apply(Map.of(eqInt, "v"));
            final String longOnlyKey = jsonKey.apply(Map.of(eqLong, "v"));
            assertNotNull(intOnlyKey);
            assertNotNull(longOnlyKey);
            assertNotEquals(intOnlyKey, longOnlyKey);

            // (c) Snapshot typed arrays without storing normalized values back into the source array.
            final Condition[] condArr1 = new Condition[] { Filters.eq("a", 1), Filters.eq("b", 2) };
            final Condition[] condArr2 = new Condition[] { Filters.eq("a", 1), Filters.eq("b", 3) };
            final Condition[] condArrNullFirst = new Condition[] { null, Filters.eq("b", 2) };
            final Object[] objArrSame = new Object[] { Filters.eq("a", 1), Filters.eq("b", 2) };
            final String condArr1Key = jsonKey.apply(condArr1);
            final String condArr2Key = jsonKey.apply(condArr2);
            final String condArrNullFirstKey = jsonKey.apply(condArrNullFirst);
            final String objArrSameKey = jsonKey.apply(objArrSame);
            assertNotNull(condArr1Key);
            assertNotNull(condArr2Key);
            assertNotNull(condArrNullFirstKey);
            assertNotNull(objArrSameKey);
            assertNotEquals(condArr1Key, condArr2Key);
            assertNotEquals(condArr1Key, condArrNullFirstKey);
            assertNotEquals(condArr1Key, objArrSameKey);
            assertEquals(condArr1Key, jsonKey.apply(new Condition[] { Filters.eq("a", 1), Filters.eq("b", 2) }));

            // (d) u.Optional and u.Nullable (and java.util.Optional) holding Condition.
            final String uOpt1Key = jsonKey.apply(u.Optional.of(Filters.eq("a", 1)));
            final String uOpt2Key = jsonKey.apply(u.Optional.of(Filters.eq("a", 2)));
            final String uOptEmptyKey = jsonKey.apply(u.Optional.empty());
            final String nullable1Key = jsonKey.apply(u.Nullable.of(Filters.eq("a", 1)));
            final String nullable2Key = jsonKey.apply(u.Nullable.of(Filters.eq("a", 2)));
            final String nullablePresentNullKey = jsonKey.apply(u.Nullable.of(null));
            final String nullableEmptyKey = jsonKey.apply(u.Nullable.empty());
            final String jdkOpt1Key = jsonKey.apply(Optional.of(Filters.eq("a", 1)));
            assertNotNull(uOpt1Key);
            assertNotNull(uOpt2Key);
            assertNotNull(uOptEmptyKey);
            assertNotNull(nullable1Key);
            assertNotNull(nullable2Key);
            assertNotNull(nullablePresentNullKey);
            assertNotNull(nullableEmptyKey);
            assertNotNull(jdkOpt1Key);
            assertNotEquals(uOpt1Key, uOpt2Key);
            assertNotEquals(uOpt1Key, uOptEmptyKey);
            assertNotEquals(nullable1Key, nullable2Key);
            assertNotEquals(nullable1Key, nullablePresentNullKey);
            assertNotEquals(nullablePresentNullKey, nullableEmptyKey);
            assertNotEquals(uOpt1Key, nullable1Key);
            assertNotEquals(uOpt1Key, jdkOpt1Key);
            assertEquals(uOpt1Key, jsonKey.apply(u.Optional.of(Filters.eq("a", 1))));
            assertEquals(nullable1Key, jsonKey.apply(u.Nullable.of(Filters.eq("a", 1))));

            // (e) A snapshot must retain earlier values when a later element needs normalization.
            final String listAKey = jsonKey.apply(List.of("keep0", 42, Filters.eq("a", 1)));
            final String listBKey = jsonKey.apply(List.of("diff0", 42, Filters.eq("a", 1)));
            final String listCKey = jsonKey.apply(List.of("keep0", 99, Filters.eq("a", 1)));
            final String listDKey = jsonKey.apply(List.of("keep0", 42, Filters.eq("a", 2)));
            assertNotNull(listAKey);
            assertNotNull(listBKey);
            assertNotNull(listCKey);
            assertNotNull(listDKey);
            assertNotEquals(listAKey, listBKey);
            assertNotEquals(listAKey, listCKey);
            assertNotEquals(listAKey, listDKey);
            assertEquals(listAKey, jsonKey.apply(List.of("keep0", 42, Filters.eq("a", 1))));

            final Map<Object, Object> snapshot1 = new LinkedHashMap<>();
            snapshot1.put("k0", "v0");
            snapshot1.put("k1", 10);
            snapshot1.put("k2", Filters.eq("x", 1));
            final Map<Object, Object> snapshot2 = new LinkedHashMap<>();
            snapshot2.put("k0", "v0-changed");
            snapshot2.put("k1", 10);
            snapshot2.put("k2", Filters.eq("x", 1));
            final Map<Object, Object> snapshot3 = new LinkedHashMap<>();
            snapshot3.put("k0", "v0");
            snapshot3.put("k1", 20);
            snapshot3.put("k2", Filters.eq("x", 1));
            final Map<Object, Object> snapshot4 = new LinkedHashMap<>();
            snapshot4.put("k0", "v0");
            snapshot4.put("k1", 10);
            snapshot4.put("k2", Filters.eq("x", 2));
            final String snapshotKey1 = jsonKey.apply(snapshot1);
            final String snapshotKey2 = jsonKey.apply(snapshot2);
            final String snapshotKey3 = jsonKey.apply(snapshot3);
            final String snapshotKey4 = jsonKey.apply(snapshot4);
            assertNotNull(snapshotKey1);
            assertNotNull(snapshotKey2);
            assertNotNull(snapshotKey3);
            assertNotNull(snapshotKey4);
            assertNotEquals(snapshotKey1, snapshotKey2);
            assertNotEquals(snapshotKey1, snapshotKey3);
            assertNotEquals(snapshotKey1, snapshotKey4);
            assertEquals(snapshotKey1, jsonKey.apply(snapshot1));

            final String entityKey1 = jsonKey.apply(EntityId.of("User", "k0", "v0", "k1", Filters.eq("x", 1)));
            final String entityKey2 = jsonKey.apply(EntityId.of("User", "k0", "v0-diff", "k1", Filters.eq("x", 1)));
            final String entityKeyOrder = jsonKey.apply(EntityId.of("Order", "k0", "v0", "k1", Filters.eq("x", 1)));
            assertNotNull(entityKey1);
            assertNotNull(entityKey2);
            assertNotNull(entityKeyOrder);
            assertNotEquals(entityKey1, entityKey2);
            assertNotEquals(entityKey1, entityKeyOrder);
        }
    }

    // Declares its own close(), with a signature AutoCloseable does not allow: this compiles because DaoCache declares
    // no close(), and createDao never calls it.
    private static class LegacyCache implements Jdbc.DaoCache {
        boolean closed;

        @Override
        public Object get(final String key, final Object dao, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            return null;
        }

        @Override
        public boolean put(final String key, final Object result, final Object dao, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            return false;
        }

        @Override
        public boolean put(final String key, final Object result, final long liveTime, final long maxIdleTime, final Object dao, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            return false;
        }

        @Override
        public void update(final String key, final Object result, final Object dao, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            // No updates needed for this compatibility fixture.
        }

        boolean close() {
            closed = true;
            return true;
        }
    }

    // Mirrors the MyCustomDaoCache example in the Javadoc of Cache#impl().
    public static class ForwardingCache implements Jdbc.DaoCache, AutoCloseable {
        private final Jdbc.DefaultDaoCache delegate;

        public ForwardingCache(final int capacity, final long evictDelay) {
            this.delegate = new Jdbc.DefaultDaoCache(capacity, evictDelay);
        }

        @Override
        public Object get(final String defaultCacheKey, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return delegate.get(defaultCacheKey, daoProxy, args, methodSignature);
        }

        @Override
        public boolean put(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return delegate.put(defaultCacheKey, result, daoProxy, args, methodSignature);
        }

        @Override
        public boolean put(final String defaultCacheKey, final Object result, final long liveTime, final long maxIdleTime, final Object daoProxy,
                final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return delegate.put(defaultCacheKey, result, liveTime, maxIdleTime, daoProxy, args, methodSignature);
        }

        @Override
        public void update(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            delegate.update(defaultCacheKey, result, daoProxy, args, methodSignature);
        }

        @Override
        public void clear() {
            delegate.clear();
        }

        @Override
        public void close() {
            delegate.close();
        }
    }
}
