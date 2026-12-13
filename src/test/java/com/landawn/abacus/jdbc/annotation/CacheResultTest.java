package com.landawn.abacus.jdbc.annotation;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.jdbc.JdbcUtil;

public class CacheResultTest extends TestBase {

    @Test
    public void testRetentionPolicy() {
        Retention retention = CacheResult.class.getAnnotation(Retention.class);
        assertNotNull(retention);
        assertEquals(RetentionPolicy.RUNTIME, retention.value());
    }

    @Test
    public void testTarget() {
        Target target = CacheResult.class.getAnnotation(Target.class);
        assertNotNull(target);
        Set<ElementType> types = new HashSet<>(Arrays.asList(target.value()));
        assertEquals(2, types.size());
        assertTrue(types.contains(ElementType.METHOD));
        assertTrue(types.contains(ElementType.TYPE));
    }

    @Test
    public void testDefaultEnabled() throws Exception {
        assertEquals(false, CacheResult.class.getMethod("enabled").getDefaultValue());
    }

    @Test
    public void testDefaultTimeToLiveMillis() throws Exception {
        assertEquals((long) JdbcUtil.DEFAULT_CACHE_LIVE_TIME, CacheResult.class.getMethod("maxLiveTimeMillis").getDefaultValue());
    }

    @Test
    public void testDefaultMaxIdleTimeMillis() throws Exception {
        assertEquals((long) JdbcUtil.DEFAULT_CACHE_MAX_IDLE_TIME, CacheResult.class.getMethod("maxIdleTimeMillis").getDefaultValue());
    }

    @Test
    public void testDefaultMinSize() throws Exception {
        assertEquals(0, CacheResult.class.getMethod("minSize").getDefaultValue());
    }

    @Test
    public void testDefaultMaxSize() throws Exception {
        assertEquals(Integer.MAX_VALUE, CacheResult.class.getMethod("maxSize").getDefaultValue());
    }

    @Test
    public void testDefaultSerialization() throws Exception {
        assertEquals(CacheSerialization.NONE, CacheResult.class.getMethod("serialization").getDefaultValue());
        assertEquals(CacheSerialization.class, CacheResult.class.getMethod("serialization").getReturnType());
        assertArrayEquals(new CacheSerialization[] { CacheSerialization.NONE, CacheSerialization.KRYO, CacheSerialization.JSON }, CacheSerialization.values());
    }

    @Test
    public void testDefaultCacheNestedResults() throws Exception {
        assertEquals(true, CacheResult.class.getMethod("cacheNestedResults").getDefaultValue());
    }

    @Test
    public void testDefaultFilter() throws Exception {
        String[] expected = { "query", "list", "get", "batchGet", "find", "exists", "notExists", "count" };
        assertArrayEquals(expected, (String[]) CacheResult.class.getMethod("filter").getDefaultValue());
    }

    @Test
    public void testBetaAnnotation() throws Exception {
        // @Beta has CLASS retention, so verify its RuntimeInvisibleAnnotations entry in bytecode.
        try (var in = CacheResult.class.getResourceAsStream(CacheResult.class.getSimpleName() + ".class")) {
            assertNotNull(in);
            assertTrue(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1).contains("Lcom/landawn/abacus/annotation/Beta;"));
        }
    }

    @Test
    public void testIsAnnotation() {
        assertTrue(CacheResult.class.isAnnotation());
    }
}
