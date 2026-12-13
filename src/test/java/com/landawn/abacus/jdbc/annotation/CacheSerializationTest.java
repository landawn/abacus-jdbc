package com.landawn.abacus.jdbc.annotation;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Beta;

public class CacheSerializationTest extends TestBase {

    @Test
    public void testIsEnum() {
        assertTrue(CacheSerialization.class.isEnum());
    }

    @Test
    public void testBetaAnnotation() throws Exception {
        try (var in = CacheSerialization.class.getResourceAsStream(CacheSerialization.class.getSimpleName() + ".class")) {
            assertNotNull(in);
            assertTrue(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1).contains("Lcom/landawn/abacus/annotation/Beta;"));
        }
    }

    @Test
    public void testValues() {
        CacheSerialization[] expected = { CacheSerialization.NONE, CacheSerialization.KRYO, CacheSerialization.JSON };
        assertArrayEquals(expected, CacheSerialization.values());
    }

    @Test
    public void testValueOf() {
        assertEquals(CacheSerialization.NONE, CacheSerialization.valueOf("NONE"));
        assertEquals(CacheSerialization.KRYO, CacheSerialization.valueOf("KRYO"));
        assertEquals(CacheSerialization.JSON, CacheSerialization.valueOf("JSON"));
        assertThrows(IllegalArgumentException.class, () -> CacheSerialization.valueOf("UNKNOWN"));
    }
}
