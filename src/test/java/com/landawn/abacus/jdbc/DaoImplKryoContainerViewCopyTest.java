package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.util.ImmutableEntry;
import com.landawn.abacus.util.ImmutableMap;

/**
 * A DAO method returning an {@code EnumMap}, a view of a map ({@code map.values()}), a reversed list, a map entry or a
 * synchronized wrapper can be called inside a cache scope: the Kryo copy used to fail the first call already, because Kryo cannot
 * construct such a class. Sorted collections keep their comparator, without which the copy is ordered differently.
 */
@Tag("integration")
class DaoImplKryoContainerViewCopyTest extends TestBase {
    private static com.zaxxer.hikari.HikariDataSource dataSource;
    private static ViewDao dao;
    private static Object result;

    @BeforeAll
    static void setUp() {
        dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:kryo_container_view_copy", "sa", "");
        dao = JdbcUtil.createDao(ViewDao.class, dataSource);
    }

    @AfterAll
    static void tearDown() {
        dataSource.close();
        result = null;
    }

    public static class Row {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    public interface ViewDao extends NonUpdateCrudDao<Row, Long, ViewDao> {
        default Object getResult() {
            return result;
        }
    }

    /** Returns the source's cached copy: the second call is served from the cache scope. */
    @SuppressWarnings("unchecked")
    private static <T> T cached(final T source) {
        result = source;

        try (var scope = JdbcUtil.openDaoCacheScope()) {
            assertSame(source, dao.getResult());
            result = null;
            final T copy = (T) dao.getResult();
            assertNotSame(source, copy);
            assertSame(source.getClass(), copy.getClass());
            return copy;
        }
    }

    static List<Collection<?>> views() {
        final List<Collection<?>> views = new ArrayList<>();
        final Map<Integer, String> entries = new LinkedHashMap<>();
        entries.put(3, "c");
        entries.put(1, "a");
        entries.put(2, "b");

        for (final Map<Integer, String> map : List.of(new HashMap<>(entries), entries, new TreeMap<>(entries), new ConcurrentHashMap<>(entries), Map.of(1, "a"),
                Map.copyOf(entries), ImmutableMap.wrap(entries), Collections.unmodifiableMap(entries), Collections.synchronizedMap(entries))) {
            views.add(map.keySet());
            views.add(map.values());
        }

        for (final Map<Integer, String> map : List.of(new HashMap<>(entries), entries, new TreeMap<>(entries), new ConcurrentHashMap<>(entries))) {
            views.add(map.entrySet());
        }

        final EnumMap<TimeUnit, String> enumMap = new EnumMap<>(Map.of(TimeUnit.HOURS, "h", TimeUnit.DAYS, "d"));
        for (final Map<?, String> map : List.of(new ConcurrentSkipListMap<>(entries), enumMap, new EnumMap<TimeUnit, String>(TimeUnit.class))) {
            views.add(map.keySet());
            views.add(map.values());
            views.add(map.entrySet());
        }

        // The single entry of Map.of(k, v) is a JDK-internal class of its own, as are the entry sets of a TreeMap's views.
        views.add(Map.of(1, "a").entrySet());
        views.add(Map.copyOf(entries).entrySet());
        views.add(List.of(Map.entry(1, "a")));

        final TreeMap<Integer, String> tree = new TreeMap<>(entries);
        for (final Map<Integer, String> map : List.of(tree.headMap(3), tree.subMap(1, true, 2, true), tree.tailMap(2), tree.descendingMap())) {
            views.add(map.keySet());
            views.add(map.values());
            views.add(map.entrySet());
        }

        final List<String> list = new ArrayList<>(entries.values());
        views.add(list.reversed());
        views.add(List.copyOf(list).reversed());
        views.add(java.util.Arrays.asList(1, 2, 3).reversed());
        views.add(new CopyOnWriteArrayList<>(entries.values()).reversed());
        views.add(Collections.synchronizedList(list));
        views.add(Collections.synchronizedSortedSet(new java.util.TreeSet<>(list)));
        views.add(Collections.synchronizedCollection(list));
        return views;
    }

    @ParameterizedTest
    @MethodSource("views")
    void collectionViewIsCachedAndCopied(final Collection<?> view) {
        final List<Object> expected = new ArrayList<>(view);

        assertEquals(expected, new ArrayList<>(cached(view)));
    }

    @Test
    void reversedCopyOnWriteListRetainsTheCopiedBackingListAndAliases() {
        final List<Integer> base = new CopyOnWriteArrayList<>(List.of(1, 2));
        final List<Integer> view = base.reversed();
        for (final boolean viewFirst : new boolean[] { true, false }) {
            final List<List<Integer>> graph = cached(new ArrayList<>(viewFirst ? List.of(view, base, view) : List.of(base, view, view)));
            final List<Integer> copiedBase = graph.get(viewFirst ? 1 : 0);
            final List<Integer> copiedView = graph.get(2);
            assertSame(graph.get(viewFirst ? 0 : 1), copiedView);
            assertSame(copiedBase, copiedView.reversed());
            copiedView.addFirst(3);
            assertEquals(List.of(1, 2, 3), copiedBase);
            copiedBase.set(0, 4);
            assertEquals(List.of(3, 2, 4), copiedView);
            assertEquals(List.of(1, 2), base);
        }
    }

    @Test
    void reversedCopyOnWriteListMayContainTheViewItself() {
        final List<Object> view = new CopyOnWriteArrayList<>().reversed();
        view.add(view);
        final List<Object> copy = cached(view);
        assertSame(copy, copy.getFirst());
        assertSame(copy, copy.reversed().getFirst());
    }

    @Test
    void aReversedLinkedListIsStillUnsupported() {
        result = new java.util.LinkedList<>(List.of(1, 2)).reversed();
        try (var scope = JdbcUtil.openDaoCacheScope()) {
            final RuntimeException failure = assertThrows(RuntimeException.class, () -> dao.getResult());
            assertTrue(failure.toString().contains("KryoException"), failure.toString());
        }
    }

    @Test
    void copiedViewIsDetachedFromItsSource() {
        final Map<String, List<Integer>> map = new LinkedHashMap<>();
        map.put("a", new ArrayList<>(List.of(1)));
        final Collection<List<Integer>> copy = cached(map.values());

        map.get("a").add(2);
        map.put("b", new ArrayList<>());

        assertEquals(List.of(List.of(1)), new ArrayList<>(copy));
    }

    @Test
    void copiedEntrySetOfATreeMapViewIsDetachedAndKeepsItsBounds() {
        final TreeMap<Integer, List<Integer>> tree = new TreeMap<>(Map.of(1, new ArrayList<>(List.of(1)), 5, new ArrayList<>(List.of(5))));
        final java.util.Set<Map.Entry<Integer, List<Integer>>> copy = cached(tree.headMap(3).entrySet());

        tree.get(1).add(2);
        tree.put(2, new ArrayList<>());

        assertEquals(Map.of(1, List.of(1)).entrySet(), copy);
        assertEquals(1, copy.size());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void linkedMapAndItsViewsKeepTheOriginalOrderingPolicy(final boolean accessOrder) {
        final Map<Integer, String> source = new LinkedHashMap<>(16, 0.75f, accessOrder);
        source.put(1, "one");
        source.put(2, "two");
        final List<Object> graph = cached(new ArrayList<>(List.of(source, source.keySet(), source.values(), source.entrySet())));
        final Map<?, ?> copy = (Map<?, ?>) graph.get(0);
        assertEquals("one", copy.get(1));
        final List<Integer> expected = accessOrder ? List.of(2, 1) : List.of(1, 2);
        assertEquals(expected, new ArrayList<>(copy.keySet()));
        assertEquals(expected, new ArrayList<>((Collection<?>) graph.get(1)));
        assertEquals(new ArrayList<>(copy.values()), new ArrayList<>((Collection<?>) graph.get(2)));
        assertEquals(new ArrayList<>(copy.entrySet()), new ArrayList<>((Collection<?>) graph.get(3)));
        assertEquals(List.of(1, 2), new ArrayList<>(source.keySet()));
    }

    @Test
    void enumMapKeepsItsKeyTypeAndIsCopiedDeeply() {
        final EnumMap<TimeUnit, List<Integer>> source = new EnumMap<>(TimeUnit.class);
        source.put(TimeUnit.HOURS, new ArrayList<>(List.of(1)));
        source.put(TimeUnit.DAYS, null);
        final EnumMap<TimeUnit, List<Integer>> copy = cached(source);

        source.get(TimeUnit.HOURS).add(2);

        final Map<TimeUnit, List<Integer>> expected = new HashMap<>();
        expected.put(TimeUnit.HOURS, List.of(1));
        expected.put(TimeUnit.DAYS, null);
        assertEquals(expected, copy);

        final EnumMap<TimeUnit, List<Integer>> empty = cached(new EnumMap<>(TimeUnit.class));
        empty.put(TimeUnit.DAYS, List.of());
        assertEquals(1, empty.size());
    }

    @Test
    void copiedEnumMapViewsAreDetachedFromTheirSource() {
        final EnumMap<TimeUnit, List<Integer>> source = new EnumMap<>(TimeUnit.class);
        source.put(TimeUnit.HOURS, new ArrayList<>(List.of(1)));
        final Collection<TimeUnit> keys = cached(source.keySet());
        final Collection<List<Integer>> values = cached(source.values());
        final Collection<Map.Entry<TimeUnit, List<Integer>>> entries = cached(source.entrySet());

        source.get(TimeUnit.HOURS).add(2);
        source.put(TimeUnit.DAYS, List.of());

        assertEquals(java.util.Set.of(TimeUnit.HOURS), keys);
        assertEquals(List.of(List.of(1)), new ArrayList<>(values));
        assertEquals(Map.of(TimeUnit.HOURS, List.of(1)).entrySet(), entries);
    }

    static List<Collection<List<Integer>>> comparatorCollections() {
        // A List is not Comparable: only the comparator can order these elements.
        final java.util.Comparator<List<Integer>> largestFirst = java.util.Comparator.<List<Integer>> comparingInt(List::getFirst).reversed();
        final List<Collection<List<Integer>>> collections = List.of(new java.util.TreeSet<>(largestFirst), new ConcurrentSkipListSet<>(largestFirst),
                new java.util.PriorityQueue<>(largestFirst), new PriorityBlockingQueue<>(3, largestFirst));

        for (final Collection<List<Integer>> collection : collections) {
            for (final int i : new int[] { 1, 3, 2 }) {
                collection.add(new ArrayList<>(List.of(i)));
            }
        }

        return collections;
    }

    @ParameterizedTest
    @MethodSource("comparatorCollections")
    void sortedCollectionKeepsItsComparatorAndIsCopiedDeeply(final Collection<List<Integer>> source) {
        final Collection<List<Integer>> copy = cached(source);
        source.iterator().next().add(0);

        assertEquals(List.of(List.of(3), List.of(2), List.of(1)), drain(copy));
    }

    private static List<List<Integer>> drain(final Collection<List<Integer>> collection) {
        if (!(collection instanceof final java.util.Queue<List<Integer>> queue)) {
            return new ArrayList<>(collection);
        }

        final List<List<Integer>> elements = new ArrayList<>();
        while (!queue.isEmpty()) {
            elements.add(queue.poll());
        }
        return elements;
    }

    @Test
    void naturallyOrderedConcurrentCollectionsAreCopied() {
        assertEquals(List.of(1, 2, 3), new ArrayList<>(cached(new ConcurrentSkipListSet<>(List.of(3, 1, 2)))));
        // Its comparator is the reverse of the natural order, although the set was created without one.
        assertEquals(List.of(3, 2, 1), new ArrayList<>(cached(new ConcurrentSkipListSet<>(List.of(3, 1, 2)).descendingSet())));

        final PriorityBlockingQueue<Integer> empty = cached(new PriorityBlockingQueue<>());
        empty.addAll(List.of(2, 1));
        assertEquals(1, empty.poll());
    }

    @Test
    void immutableEntryIsCopiedDeeply() {
        final List<Integer> value = new ArrayList<>(List.of(1));
        final ImmutableEntry<String, List<Integer>> copy = cached(ImmutableEntry.of("a", value));

        value.add(2);

        assertEquals(Map.entry("a", List.of(1)), copy);
    }

    @Test
    void synchronizedMapIsCopied() {
        final Map<String, List<Integer>> source = Collections.synchronizedMap(new HashMap<>(Map.of("a", new ArrayList<>(List.of(1)))));
        final Map<String, List<Integer>> copy = cached(source);

        source.get("a").add(2);

        assertEquals(Map.of("a", List.of(1)), copy);
    }
}
