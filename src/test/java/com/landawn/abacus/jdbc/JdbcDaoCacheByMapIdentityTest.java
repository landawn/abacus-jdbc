package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/**
 * A map-backed {@code DaoCache} is a distinct, mutable cache: equality, hashing and its string form must not depend on
 * the cached entries.
 */
class JdbcDaoCacheByMapIdentityTest extends TestBase {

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
    void cacheAccessorReturnsTheSuppliedMap() {
        final Map<String, Object> map = new HashMap<>();

        assertSame(map, new Jdbc.DaoCacheByMap(map).cache());
    }
}
