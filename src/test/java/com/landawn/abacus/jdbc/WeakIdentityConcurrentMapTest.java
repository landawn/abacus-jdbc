package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.ref.Reference;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("base-test")
class WeakIdentityConcurrentMapTest {
    private record Key(String name) {
    }

    @Test
    void equalKeysHaveIndependentEntriesAndUpdatesReplaceOnlyTheSameInstance() {
        final WeakIdentityConcurrentMap<Integer> map = new WeakIdentityConcurrentMap<>();
        final Key first = new Key("same");
        final Key second = new Key("same");
        map.put(first, 1);
        map.put(second, 2);
        map.put(first, 3);
        map.put(null, 4);

        assertEquals(2, map.size());
        assertEquals(3, map.get(first));
        assertEquals(2, map.get(second));
        assertNull(map.get(new Key("same")));
        assertNull(map.get(null));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void drainingAnOldReferenceKeepsTheReplacement(final boolean drainOnRead) throws ReflectiveOperationException {
        final WeakIdentityConcurrentMap<String> map = new WeakIdentityConcurrentMap<>();
        final Key key = new Key("customer");
        map.put(key, "old");

        // Simulate collection and a delayed queue notification without relying on GC timing. An old
        // reference can still occupy the same hash bucket when a replacement is registered.
        final var field = WeakIdentityConcurrentMap.class.getDeclaredField("map");
        field.setAccessible(true);
        final Reference<?> stale = (Reference<?>) ((Map<?, ?>) field.get(map)).keySet().iterator().next();
        stale.clear();
        assertNull(map.get(key));
        map.put(key, "current");
        assertEquals(2, map.size());
        stale.enqueue();
        assertEquals(2, map.size());
        if (drainOnRead) {
            assertEquals("current", map.get(key));
        } else {
            map.put(key, "current");
        }
        assertEquals(1, map.size());
        assertEquals("current", map.get(key));
    }
}
