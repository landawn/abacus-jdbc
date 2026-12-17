package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.util.u;

/**
 * A collection or map held by an {@code Optional}/{@code Nullable} result, where a collection or map type is declared, is
 * copied into the JSON cache as a root collection or map result is: as its own class, with the declared element types.
 * It used to be rebuilt as the class the parser builds for its declared interface (a {@code LinkedHashMap} came back as a {@code HashMap} in another order, a
 * {@code TreeSet} as a {@code HashSet}, a {@code LinkedHashSet} declared as a {@code Collection} as an
 * {@code ArrayList}).
 *
 * <p>Each test returns the source on the first call, then removes it, so the second call proves it was served (copied)
 * from the cache.</p>
 */
@Tag("integration")
class DaoImplJsonHeldContainerCopyTest extends TestBase {
    private static final Map<String, Object> results = new HashMap<>();
    private static com.zaxxer.hikari.HikariDataSource dataSource;
    private static HeldDao dao;

    @BeforeAll
    static void setUp() {
        dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:json_held_container_copy", "sa", "");
        dao = JdbcUtil.createDao(HeldDao.class, dataSource);
    }

    @AfterAll
    static void tearDown() {
        dataSource.close();
        results.clear();
    }

    public static class Value {
        @Id
        private long id;
        private String name;

        public Value() {
        }

        Value(final long id, final String name) {
            this.id = id;
            this.name = name;
        }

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

    @SuppressWarnings("unchecked")
    public interface HeldDao extends NonUpdateCrudDao<Value, Long, HeldDao> {
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Optional<Queue<Integer>> getQueue(final String key) {
            return (u.Optional<Queue<Integer>>) results.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Queue<Value> getRootQueue(final String key) {
            return (Queue<Value>) results.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Set<String> getRootSet(final String key) {
            return (Set<String>) results.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Optional<Map<String, Integer>> getMap(final String key) {
            return (u.Optional<Map<String, Integer>>) results.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Nullable<Set<String>> getSet(final String key) {
            return (u.Nullable<Set<String>>) results.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default java.util.Optional<Collection<Value>> getCollection(final String key) {
            return (java.util.Optional<Collection<Value>>) results.get(key);
        }
    }

    private static <T> T cached(final String key, final Object source, final Supplier<T> call) {
        results.put(key, source);
        final T first = call.get();
        results.remove(key);
        final T cached = call.get();
        assertNotSame(first, cached);
        return cached;
    }

    public static class CustomQueue extends PriorityQueue<Integer> {
        private static final long serialVersionUID = 1L;

        public CustomQueue() {
        }

        CustomQueue(final Comparator<Integer> comparator) {
            super(comparator);
        }
    }

    public static class CustomBlockingQueue extends PriorityBlockingQueue<Integer> {
        private static final long serialVersionUID = 1L;

        public CustomBlockingQueue() {
        }

        CustomBlockingQueue(final Comparator<Integer> comparator) {
            super(3, comparator);
        }
    }

    @Test
    void priorityQueuesKeepTheirOrderingForPollingAndNewElements() {
        for (final Queue<Integer> source : List.<Queue<Integer>> of(new PriorityQueue<>(Comparator.reverseOrder()),
                new PriorityBlockingQueue<>(3, Comparator.reverseOrder()), new CustomQueue(Comparator.reverseOrder()),
                new CustomBlockingQueue(Comparator.reverseOrder()))) {
            source.addAll(List.of(1, 5, 3));
            final String key = source.getClass().getName();
            final Queue<Integer> copy = cached(key, u.Optional.of(source), () -> dao.getQueue(key)).get();
            assertEquals(5, copy.remove());
            assertEquals(source instanceof PriorityBlockingQueue, copy instanceof PriorityBlockingQueue);
            copy.add(4);
            assertEquals(List.of(4, 3, 1), List.of(copy.remove(), copy.remove(), copy.remove()));
            assertEquals(5, dao.getQueue(key).get().remove());
        }
    }

    @Test
    void rootPriorityQueueCopiesNonComparableElements() {
        final Queue<Value> source = new PriorityQueue<>(Comparator.comparingLong(Value::getId).reversed());
        source.add(new Value(1, "one"));
        source.add(new Value(2, "two"));
        final Queue<Value> copy = cached("queue", source, () -> dao.getRootQueue("queue"));
        assertNotSame(source.element(), copy.element());
        assertEquals(2, copy.remove().getId());
    }

    public static class CustomSet extends TreeSet<String> {
        private static final long serialVersionUID = 1L;

        public CustomSet() {
        }

        CustomSet(final Comparator<String> comparator) {
            super(comparator);
        }
    }

    public static class CustomMap extends TreeMap<String, Integer> {
        private static final long serialVersionUID = 1L;

        public CustomMap() {
        }

        CustomMap(final Comparator<String> comparator) {
            super(comparator);
        }
    }

    @Test
    void sortedSubclassesWithConstructorArgumentsKeepTheSuppliedOrdering() {
        final CustomSet set = new CustomSet(Comparator.reverseOrder());
        set.addAll(List.of("a", "c", "b"));
        final Set<String> held = cached("heldSet", u.Nullable.of(set), () -> dao.getSet("heldSet")).get();
        final Set<String> root = cached("rootSet", set, () -> dao.getRootSet("rootSet"));
        assertEquals(List.of("c", "b", "a"), List.copyOf(held));
        assertEquals(List.of("c", "b", "a"), List.copyOf(root));

        final CustomMap map = new CustomMap(String.CASE_INSENSITIVE_ORDER);
        map.put("key", 1);
        final Map<String, Integer> copy = cached("heldMap", u.Optional.of(map), () -> dao.getMap("heldMap")).get();
        assertEquals(1, copy.get("KEY"));
    }

    private static LinkedHashMap<String, Integer> reversedKeys() {
        // Insertion order c, b, a: a HashMap iterates a, b, c.
        final LinkedHashMap<String, Integer> map = new LinkedHashMap<>();
        map.put("c", 3);
        map.put("b", 2);
        map.put("a", 1);
        return map;
    }

    @Test
    void heldLinkedHashMapKeepsItsClassAndOrder() {
        final u.Optional<Map<String, Integer>> copy = cached("map", u.Optional.of(reversedKeys()), () -> dao.getMap("map"));

        final Map<String, Integer> map = copy.get();
        assertInstanceOf(LinkedHashMap.class, map);
        assertEquals(List.of("c", "b", "a"), new ArrayList<>(map.keySet()));
        assertEquals(List.of(3, 2, 1), new ArrayList<>(map.values()));
    }

    @Test
    void heldUnmodifiableMapIsRebuiltInItsIterationOrder() {
        final u.Optional<Map<String, Integer>> copy = cached("unmodifiableMap", u.Optional.of(java.util.Collections.unmodifiableMap(reversedKeys())),
                () -> dao.getMap("unmodifiableMap"));

        assertInstanceOf(LinkedHashMap.class, copy.get());
        assertEquals(List.of("c", "b", "a"), new ArrayList<>(copy.get().keySet()));
    }

    @Test
    void heldTreeSetStaysSorted() {
        final u.Nullable<Set<String>> copy = cached("set", u.Nullable.of(new TreeSet<>(List.of("c", "a", "b"))), () -> dao.getSet("set"));

        assertInstanceOf(TreeSet.class, copy.get());
        assertEquals(List.of("a", "b", "c"), new ArrayList<>(copy.get()));
    }

    @Test
    void heldSetDeclaredAsCollectionStaysASet() {
        final LinkedHashSet<Value> source = new LinkedHashSet<>(List.of(new Value(2, "two"), new Value(1, "one")));
        final java.util.Optional<Collection<Value>> copy = cached("collection", java.util.Optional.of(source), () -> dao.getCollection("collection"));

        assertInstanceOf(LinkedHashSet.class, copy.get());
        final List<Value> values = new ArrayList<>(copy.get());
        assertEquals(2, values.get(0).getId());
        assertEquals("one", values.get(1).getName());
    }
}
