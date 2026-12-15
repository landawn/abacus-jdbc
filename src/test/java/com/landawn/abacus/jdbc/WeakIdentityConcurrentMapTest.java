package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    @Test
    void removalTestsLiveIdentitiesAndDropsClearedReferencesBeforeEnqueue() throws ReflectiveOperationException {
        final WeakIdentityConcurrentMap<Integer> map = new WeakIdentityConcurrentMap<>();
        final Key cleared = new Key("same");
        map.put(cleared, 1);
        final var field = WeakIdentityConcurrentMap.class.getDeclaredField("map");
        field.setAccessible(true);
        final Reference<?> stale = (Reference<?>) ((Map<?, ?>) field.get(map)).keySet().iterator().next();
        stale.clear();
        final Key retained = new Key("same");
        final Key removed = new Key("same");
        map.put(retained, 2);
        map.put(removed, 3);

        map.removeKeysIf(key -> {
            assertTrue(key == retained || key == removed);
            return key == removed;
        });
        assertEquals(1, map.size());
        assertEquals(2, map.get(retained));
        assertNull(map.get(removed));
        stale.enqueue();
        assertEquals(2, map.get(retained));
    }

    @Test
    void lookupAndStoredKeys_agreeOnIdentityUntilTheReferentIsCleared() throws ReflectiveOperationException {
        final WeakIdentityConcurrentMap<String> map = new WeakIdentityConcurrentMap<>();
        final Key key = new Key("same");
        map.put(key, "v");
        final var field = WeakIdentityConcurrentMap.class.getDeclaredField("map");
        field.setAccessible(true);
        final Reference<?> stored = (Reference<?>) ((Map<?, ?>) field.get(map)).keySet().iterator().next();

        // ConcurrentHashMap normally compares in just one direction. Both key types must agree even after a clear.
        final var constructor = Class.forName(WeakIdentityConcurrentMap.class.getName() + "$LookupKey").getDeclaredConstructor(Object.class);
        constructor.setAccessible(true);
        final Object lookup = constructor.newInstance(key);
        final Object other = constructor.newInstance(new Key("same"));
        assertEquals(lookup, stored);
        assertEquals(stored, lookup);
        assertEquals(stored.hashCode(), lookup.hashCode());
        assertEquals(lookup, constructor.newInstance(key));
        assertFalse(lookup.equals(other));
        assertFalse(lookup.equals(key));
        assertFalse(stored.equals(other));

        stored.clear();
        assertFalse(stored.equals(lookup));
        assertFalse(lookup.equals(stored));
        assertEquals(lookup, constructor.newInstance(key));
    }

    @Test
    void nullValueWithNonNullKeyThrowsAndWeakKeyEqualityUsesIdentityAndRefersTo() throws ReflectiveOperationException {
        final WeakIdentityConcurrentMap<String> map = new WeakIdentityConcurrentMap<>();
        final Key first = new Key("same");
        final Key second = new Key("same");

        assertThrows(NullPointerException.class, () -> map.put(first, null));
        // Null key with null value is still a no-op.
        map.put(null, null);
        assertEquals(0, map.size());

        map.put(first, "v1");
        map.put(second, "v2");

        final var field = WeakIdentityConcurrentMap.class.getDeclaredField("map");
        field.setAccessible(true);
        final var keys = ((Map<?, ?>) field.get(map)).keySet().toArray();
        assertEquals(2, keys.length);
        assertTrue(keys[0].equals(keys[0]));
        assertFalse(keys[0].equals(keys[1]));
        assertFalse(keys[0].equals("not-a-weak-key"));

        ((Reference<?>) keys[0]).clear();
        assertFalse(keys[0].equals(keys[1]));
        assertTrue(keys[0].equals(keys[0]));
    }
}
