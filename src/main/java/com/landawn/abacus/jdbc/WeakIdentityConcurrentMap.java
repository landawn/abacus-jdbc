/*
 * Copyright (c) 2026, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.landawn.abacus.jdbc;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Concurrent map with weak keys compared by reference identity. Values are held strongly,
 * so a value must not keep its key alive, directly or indirectly.
 *
 * @param <V> the type of value associated with each key
 */
final class WeakIdentityConcurrentMap<V> {
    private final ConcurrentHashMap<Object, V> map = new ConcurrentHashMap<>();
    private final ReferenceQueue<Object> queue = new ReferenceQueue<>();

    /**
     * Returns the value associated with {@code key} by reference identity, or {@code null} if
     * {@code key} is {@code null} or not currently mapped.
     *
     * @param key the key to look up, may be {@code null}
     * @return the associated value, or {@code null} if absent or if {@code key} is {@code null}
     */
    V get(final Object key) {
        if (key == null) {
            return null;
        }

        expungeStaleEntries();
        return map.get(new LookupKey(key));
    }

    /**
     * Associates {@code value} with {@code key} by reference identity. A {@code null} {@code key}
     * is ignored as a no-op; {@code value} must be non-{@code null} and must not strongly retain
     * {@code key}.
     *
     * @param key the key to associate with {@code value}, or {@code null} to do nothing
     * @param value the non-{@code null} value to associate with {@code key}
     * @throws NullPointerException if {@code key} is non-{@code null} and {@code value} is {@code null}
     */
    void put(final Object key, final V value) {
        if (key == null) {
            return;
        }

        expungeStaleEntries();
        map.put(new WeakKey(key, queue), value);
        // Keep the key alive until publication. Otherwise a concurrent lookup could drain its
        // queued reference before the entry is installed, leaving the value permanently reachable.
        Reference.reachabilityFence(key);
    }

    /** Number of entries, including collected keys awaiting removal by the next read or write. */
    int size() {
        return map.size();
    }

    private void expungeStaleEntries() {
        for (Reference<?> ref; (ref = queue.poll()) != null;) {
            map.remove(ref);
        }
    }

    private static final class WeakKey extends WeakReference<Object> {
        private final int hash;

        WeakKey(final Object referent, final ReferenceQueue<Object> queue) {
            super(referent, queue);
            this.hash = System.identityHashCode(referent);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }

            if (obj instanceof LookupKey lookup) {
                return refersTo(lookup.target);
            }

            if (obj instanceof WeakKey other) {
                final Object referent = get();
                // WHY: refersTo avoids creating a temporary strong reference to other's referent during concurrent GC marking.
                return referent != null && other.refersTo(referent);
            }

            return false;
        }
    }

    // A lookup uses its hash once. Only the stored weak key needs to retain the identity hash
    // after collection so the reference queue can remove it.
    private record LookupKey(Object target) {
        @Override
        public int hashCode() {
            return System.identityHashCode(target);
        }

        @Override
        public boolean equals(final Object obj) {
            return obj instanceof WeakKey weakKey ? weakKey.refersTo(target) : obj instanceof LookupKey lookup && lookup.target == target;
        }
    }
}
