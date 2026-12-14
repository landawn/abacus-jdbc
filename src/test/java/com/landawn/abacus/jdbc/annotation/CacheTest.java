package com.landawn.abacus.jdbc.annotation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;

public class CacheTest extends TestBase {

    @Test
    public void testRetentionPolicy() {
        Retention retention = Cache.class.getAnnotation(Retention.class);
        assertNotNull(retention);
        assertEquals(RetentionPolicy.RUNTIME, retention.value());
    }

    @Test
    public void testTarget() {
        Target target = Cache.class.getAnnotation(Target.class);
        assertNotNull(target);
        assertEquals(1, target.value().length);
        assertEquals(ElementType.TYPE, target.value()[0]);
    }

    @Test
    public void testDefaultCapacity() throws Exception {
        assertEquals(JdbcUtil.DEFAULT_CACHE_CAPACITY, Cache.class.getMethod("capacity").getDefaultValue());
    }

    @Test
    public void testDefaultEvictionSweepIntervalMillis() throws Exception {
        assertEquals((long) JdbcUtil.DEFAULT_CACHE_EVICT_DELAY, Cache.class.getMethod("evictDelayMillis").getDefaultValue());
    }

    @Test
    public void testDefaultImpl() throws Exception {
        assertEquals(Jdbc.DefaultDaoCache.class, Cache.class.getMethod("impl").getDefaultValue());
    }

    @Test
    public void testBetaAnnotation() throws Exception {
        // @Beta has CLASS retention, so verify its RuntimeInvisibleAnnotations entry in bytecode.
        try (var in = Cache.class.getResourceAsStream(Cache.class.getSimpleName() + ".class")) {
            assertNotNull(in);
            assertTrue(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1).contains("Lcom/landawn/abacus/annotation/Beta;"));
        }
    }

    @Test
    public void testIsAnnotation() {
        assertTrue(Cache.class.isAnnotation());
    }
}
