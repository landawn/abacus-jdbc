package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.util.ImmutableBiMap;
import com.landawn.abacus.util.ImmutableCollection;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.ImmutableNavigableMap;
import com.landawn.abacus.util.ImmutableNavigableSet;
import com.landawn.abacus.util.ImmutableSet;
import com.landawn.abacus.util.ImmutableSortedMap;
import com.landawn.abacus.util.ImmutableSortedSet;
import com.landawn.abacus.util.N;

@Tag("integration")
@Tag("2025")
class DaoCacheImmutableContainersTest {
    private static final Map<String, Object> values = new LinkedHashMap<>();
    private static DataSource dataSource;
    private static CacheDao dao;

    @BeforeAll
    static void setUp() {
        dataSource = JdbcUtil.createHikariDataSource("jdbc:h2:mem:cache_container_review", "sa", "");
        dao = JdbcUtil.createDao(CacheDao.class, dataSource);
    }

    @AfterAll
    static void tearDown() {
        ((com.zaxxer.hikari.HikariDataSource) dataSource).close();
        values.clear();
    }

    public static class Value implements Comparable<Value> {
        @Id
        private long id;
        private String name;
        private Object link;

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

        public Object getLink() {
            return link;
        }

        public void setLink(final Object link) {
            this.link = link;
        }

        @Override
        public int compareTo(final Value other) {
            return Long.compare(id, other.id);
        }
    }

    @SuppressWarnings("unchecked")
    public interface CacheDao extends NonUpdateCrudDao<Value, Long, CacheDao> {
        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default ImmutableCollection<Value> getCollection(final String key) {
            return (ImmutableCollection<Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default ImmutableList<Value> getList(final String key) {
            return (ImmutableList<Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default ImmutableSet<Value> getSet(final String key) {
            return (ImmutableSet<Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default ImmutableSortedSet<Value> getSortedSet(final String key) {
            return (ImmutableSortedSet<Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default ImmutableNavigableSet<Value> getNavigableSet(final String key) {
            return (ImmutableNavigableSet<Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default ImmutableMap<Long, Value> getMap(final String key) {
            return (ImmutableMap<Long, Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default ImmutableSortedMap<Long, Value> getSortedMap(final String key) {
            return (ImmutableSortedMap<Long, Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default ImmutableNavigableMap<Long, Value> getNavigableMap(final String key) {
            return (ImmutableNavigableMap<Long, Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default ImmutableBiMap<Long, Value> getBiMap(final String key) {
            return (ImmutableBiMap<Long, Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default ImmutableList<ImmutableMap<Long, Value>> getNested(final String key) {
            return (ImmutableList<ImmutableMap<Long, Value>>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default ImmutableList<Object> getObjects(final String key) {
            return (ImmutableList<Object>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default ImmutableMap<String, Object> getObjectMap(final String key) {
            return (ImmutableMap<String, Object>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default <T> Collection<T> getGenericCollection(final String key) {
            return (Collection<T>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default Value getValue(final String key) {
            return (Value) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default StatefulCollection getStatefulCollection(final String key) {
            return (StatefulCollection) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default Object getAnyValue(final String key) {
            return values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableCollection<Value> getJsonCollection(final String key) {
            return (ImmutableCollection<Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableList<Value> getJsonList(final String key) {
            return (ImmutableList<Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableSet<Value> getJsonSet(final String key) {
            return (ImmutableSet<Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableSortedSet<Value> getJsonSortedSet(final String key) {
            return (ImmutableSortedSet<Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableNavigableSet<Value> getJsonNavigableSet(final String key) {
            return (ImmutableNavigableSet<Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableMap<Long, Value> getJsonMap(final String key) {
            return (ImmutableMap<Long, Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableSortedMap<Long, Value> getJsonSortedMap(final String key) {
            return (ImmutableSortedMap<Long, Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableNavigableMap<Long, Value> getJsonNavigableMap(final String key) {
            return (ImmutableNavigableMap<Long, Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableBiMap<Long, Value> getJsonBiMap(final String key) {
            return (ImmutableBiMap<Long, Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableList<ImmutableMap<Long, Value>> getJsonNested(final String key) {
            return (ImmutableList<ImmutableMap<Long, Value>>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableSet<String> getJsonStringSet(final String key) {
            return (ImmutableSet<String>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableMap<String, Integer> getJsonStringMap(final String key) {
            return (ImmutableMap<String, Integer>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableBiMap<String, Integer> getJsonStringBiMap(final String key) {
            return (ImmutableBiMap<String, Integer>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Collection<Value> getJsonValueCollection(final String key) {
            return (Collection<Value>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<Object> getJsonObjects(final String key) {
            return (List<Object>) values.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default <T> java.util.Optional<T> getJsonHeld(final String key) {
            return java.util.Optional.ofNullable((T) values.get(key));
        }
    }

    @TestFactory
    List<DynamicTest> preservesEveryImmutableContainerShape() {
        return List.of(
                dynamicTest("collection",
                        () -> checkCollection("collection", ImmutableCollection.wrap(new ArrayList<>(newValues())), () -> dao.getCollection("collection"))),
                dynamicTest("list", () -> checkCollection("list", ImmutableList.wrap(newValues()), () -> dao.getList("list"))),
                dynamicTest("reversed list", () -> checkCollection("reversed", ImmutableList.wrap(newValues()).reversed(), () -> dao.getList("reversed"))),
                dynamicTest("sublist", () -> checkCollection("sublist", ImmutableList.wrap(newValues()).subList(1, 2), () -> dao.getList("sublist"))),
                dynamicTest("linked sublist",
                        () -> checkCollection("linkedSublist", ImmutableList.wrap(new java.util.LinkedList<>(newValues())).subList(1, 2),
                                () -> dao.getList("linkedSublist"))),
                dynamicTest("set", () -> checkCollection("set", ImmutableSet.wrap(new LinkedHashSet<>(newValues())), () -> dao.getSet("set"))),
                dynamicTest("sorted set", () -> {
                    final ImmutableSortedSet<Value> source = ImmutableSortedSet.wrap(sortedValues());
                    checkCollection("sortedSet", source, () -> dao.getSortedSet("sortedSet"));
                    assertSame(source.comparator(), dao.getSortedSet("sortedSet").comparator());
                    assertEquals(2, dao.getSortedSet("sortedSet").first().id);
                }), dynamicTest("navigable set", () -> {
                    final ImmutableNavigableSet<Value> source = ImmutableNavigableSet.wrap(sortedValues());
                    checkCollection("navigableSet", source, () -> dao.getNavigableSet("navigableSet"));
                    assertSame(source.comparator(), dao.getNavigableSet("navigableSet").comparator());
                    assertEquals(1, dao.getNavigableSet("navigableSet").last().id);
                }), dynamicTest("map", () -> checkMap("map", ImmutableMap.wrap(mappedValues()), () -> dao.getMap("map"))), dynamicTest("sorted map", () -> {
                    final ImmutableSortedMap<Long, Value> source = ImmutableSortedMap.wrap(sortedMappedValues());
                    checkMap("sortedMap", source, () -> dao.getSortedMap("sortedMap"));
                    assertSame(source.comparator(), dao.getSortedMap("sortedMap").comparator());
                    assertEquals(2L, dao.getSortedMap("sortedMap").firstKey());
                }), dynamicTest("navigable map", () -> {
                    final ImmutableNavigableMap<Long, Value> source = ImmutableNavigableMap.wrap(sortedMappedValues());
                    checkMap("navigableMap", source, () -> dao.getNavigableMap("navigableMap"));
                    assertSame(source.comparator(), dao.getNavigableMap("navigableMap").comparator());
                    assertEquals(1L, dao.getNavigableMap("navigableMap").lastKey());
                }),
                dynamicTest("sorted range map",
                        () -> checkMap("sortedRange", ImmutableSortedMap.wrap(sortedMappedValues().subMap(2L, 0L)), () -> dao.getSortedMap("sortedRange"))),
                dynamicTest("navigable descending range map",
                        () -> checkMap("navigableRange", ImmutableNavigableMap.wrap(sortedMappedValues().descendingMap().headMap(2L, true)),
                                () -> dao.getNavigableMap("navigableRange"))),
                dynamicTest("bimap", () -> checkMap("bimap", ImmutableBiMap.copyOf(mappedValues()), () -> dao.getBiMap("bimap"))));
    }

    @Test
    void keepsNestedImmutableContainersAndGenericElementTypes() {
        values.put("nested", ImmutableList.of(ImmutableMap.wrap(mappedValues())));
        final ImmutableList<ImmutableMap<Long, Value>> first = dao.getNested("nested");
        first.get(0).get(1L).name = "changed";
        final ImmutableList<ImmutableMap<Long, Value>> cached = dao.getNested("nested");
        assertEquals("one", cached.get(0).get(1L).name);
        assertNotSame(first.get(0), cached.get(0));
        assertThrows(UnsupportedOperationException.class, () -> cached.get(0).clear());
    }

    @TestFactory
    List<DynamicTest> jsonPreservesSupportedImmutableContainerShapes() {
        return List.of(
                dynamicTest("JSON collection",
                        () -> checkCollection("jsonCollection", ImmutableCollection.wrap(newValues()), () -> dao.getJsonCollection("jsonCollection"))),
                dynamicTest("JSON list", () -> checkCollection("jsonList", ImmutableList.wrap(newValues()), () -> dao.getJsonList("jsonList"))),
                dynamicTest("JSON set", () -> checkCollection("jsonSet", ImmutableSet.wrap(new LinkedHashSet<>(newValues())), () -> dao.getJsonSet("jsonSet"))),
                dynamicTest("JSON sorted set",
                        () -> checkCollection("jsonSortedSet", ImmutableSortedSet.wrap(new TreeSet<>(newValues())),
                                () -> dao.getJsonSortedSet("jsonSortedSet"))),
                dynamicTest("JSON navigable set",
                        () -> checkCollection("jsonNavigableSet", ImmutableNavigableSet.wrap(new TreeSet<>(newValues())),
                                () -> dao.getJsonNavigableSet("jsonNavigableSet"))),
                dynamicTest("JSON map", () -> checkMap("jsonMap", ImmutableMap.wrap(mappedValues()), () -> dao.getJsonMap("jsonMap"))),
                dynamicTest("JSON sorted map",
                        () -> checkMap("jsonSortedMap", ImmutableSortedMap.wrap(new TreeMap<>(mappedValues())), () -> dao.getJsonSortedMap("jsonSortedMap"))),
                dynamicTest("JSON navigable map",
                        () -> checkMap("jsonNavigableMap", ImmutableNavigableMap.wrap(new TreeMap<>(mappedValues())),
                                () -> dao.getJsonNavigableMap("jsonNavigableMap"))),
                dynamicTest("JSON bimap", () -> checkMap("jsonBimap", ImmutableBiMap.copyOf(mappedValues()), () -> dao.getJsonBiMap("jsonBimap"))));
    }

    @Test
    void jsonKeepsNestedImmutableContainersAndDeclaredElementTypes() {
        values.put("jsonNested", ImmutableList.of(ImmutableMap.wrap(mappedValues())));
        final ImmutableList<ImmutableMap<Long, Value>> first = dao.getJsonNested("jsonNested");
        first.get(0).get(1L).name = "changed";
        final ImmutableList<ImmutableMap<Long, Value>> cached = dao.getJsonNested("jsonNested");
        assertEquals("one", cached.get(0).get(1L).name);
        assertNotSame(first.get(0), cached.get(0));
        assertEquals(List.of(2L, 1L), new ArrayList<>(cached.get(0).keySet()));
    }

    @Test
    void jsonCopiesOfPlainImmutableSetsAndMapsKeepInsertionOrder() {
        // "a" < "b" < "c" and 1 < 2 < 3 by hash code, so a HashSet/HashMap copy would iterate in sorted order.
        values.put("orderedSet", ImmutableSet.of("c", "a", "b"));
        values.put("orderedMap", ImmutableMap.of("c", 3, "a", 1, "b", 2));
        values.put("orderedBiMap", ImmutableBiMap.of("c", 3, "a", 1, "b", 2));
        // Identity-hashed elements would make every HashSet copy iterate in its own order.
        values.put("identityOrderedSet", ImmutableSet.wrap(new LinkedHashSet<>(List.of(new Value(3, "three"), new Value(1, "one"), new Value(2, "two")))));
        for (int read = 0; read < 3; read++) {
            final ImmutableSet<String> set = dao.getJsonStringSet("orderedSet");
            assertEquals(List.of("c", "a", "b"), new ArrayList<>(set));
            final ImmutableMap<String, Integer> map = dao.getJsonStringMap("orderedMap");
            assertEquals(List.of("c", "a", "b"), new ArrayList<>(map.keySet()));
            assertEquals(List.of(3, 1, 2), new ArrayList<>(map.values()));
            final ImmutableBiMap<String, Integer> biMap = dao.getJsonStringBiMap("orderedBiMap");
            assertEquals(List.of("c", "a", "b"), new ArrayList<>(biMap.keySet()));
            assertEquals(List.of(3, 1, 2), new ArrayList<>(biMap.values()));
            assertEquals(List.of(3, 1, 2), new ArrayList<>(biMap.inverse().keySet()));
            assertEquals(List.of(3L, 1L, 2L), dao.getJsonSet("identityOrderedSet").stream().map(Value::getId).toList());
        }
        assertNotSame(values.get("orderedSet"), dao.getJsonStringSet("orderedSet"));
        assertNotSame(values.get("orderedMap"), dao.getJsonStringMap("orderedMap"));
        assertNotSame(values.get("orderedBiMap"), dao.getJsonStringBiMap("orderedBiMap"));
    }

    // N.slice over a collection that is not a List returns a package-private subclass of ImmutableCollection that the JSON
    // parser cannot construct. Every subclass of ImmutableCollection counted as rebuilt by name, so it was named as the
    // class of the copy, and every call failed, the first, uncached one included ("No default constructor found").
    @Test
    void jsonCopiesImmutableCollectionSubclassTheParserCannotConstruct() {
        final Collection<Value> slice = N.slice(new ArrayDeque<>(newValues()), 0, 2);
        assertFalse(slice instanceof List);
        assertFalse(java.lang.reflect.Modifier.isPublic(slice.getClass().getModifiers()));

        // Declared as ImmutableCollection or Collection: rebuilt as an ImmutableList, immutable and iterating like the source.
        checkCollection("jsonSlice", slice, () -> dao.getJsonCollection("jsonSlice"));
        assertTrue(dao.getJsonCollection("jsonSlice") instanceof ImmutableList);
        checkCollection("jsonSliceAsCollection", N.slice(new ArrayDeque<>(newValues()), 0, 2), () -> dao.getJsonValueCollection("jsonSliceAsCollection"));
        assertTrue(dao.getJsonValueCollection("jsonSliceAsCollection") instanceof ImmutableList);

        // Elements of an untyped position: read as the parser's default list.
        final List<Object> slices = new ArrayList<>(
                List.of(N.slice(new ArrayDeque<>(List.of("a", "b", "c")), 0, 2), N.slice(new ArrayDeque<>(List.of("x", "y")), 1, 2)));
        values.put("jsonSlices", slices);
        assertSame(slices, dao.getJsonObjects("jsonSlices"));

        // Held by an Optional of an unresolved type: rebuilt as an ImmutableList too.
        final Collection<String> heldSlice = N.slice(new ArrayDeque<>(List.of("p", "q", "r")), 1, 3);
        values.put("jsonHeldSlice", heldSlice);
        assertSame(heldSlice, dao.getJsonHeld("jsonHeldSlice").orElseThrow());

        for (int read = 0; read < 2; read++) {
            final List<Object> cachedSlices = dao.getJsonObjects("jsonSlices");
            assertNotSame(slices, cachedSlices);
            assertEquals(List.of(List.of("a", "b"), List.of("y")), cachedSlices);

            final Collection<String> cachedHeld = dao.<Collection<String>> getJsonHeld("jsonHeldSlice").orElseThrow();
            assertNotSame(heldSlice, cachedHeld);
            assertTrue(cachedHeld instanceof ImmutableList);
            assertEquals(List.of("q", "r"), new ArrayList<>(cachedHeld));
        }
    }

    public static final class CustomCollection extends ImmutableCollection<Value> {
        CustomCollection(final Collection<Value> backing) {
            super(backing);
        }
    }

    public static final class ColdParserMarker {
    }

    public static final class StatefulCollection extends ImmutableCollection<Value> {
        private final Value metadata;
        private final long version;
        private final Comparator<Value> ordering = new MutableComparator();
        private transient Value temporary;

        StatefulCollection(final Collection<Value> backing, final Value metadata, final long version) {
            super(backing);
            this.metadata = metadata;
            this.version = version;
            temporary = metadata;
        }
    }

    public static final class MutableComparator implements Comparator<Value> {
        private int direction = 1;

        @Override
        public int compare(final Value first, final Value second) {
            return direction * first.compareTo(second);
        }
    }

    @Test
    void preservesApplicationSubclassTypeStateAndBackReferences() {
        final Value metadata = new Value(3, "metadata");
        final StatefulCollection source = new StatefulCollection(newValues(), metadata, 42);
        metadata.link = source;
        values.put("subclass", source);
        dao.getStatefulCollection("subclass");
        metadata.name = "changed";
        ((MutableComparator) source.ordering).direction = -1;
        final StatefulCollection cached = dao.getStatefulCollection("subclass");
        assertEquals(StatefulCollection.class, cached.getClass());
        assertEquals(42, cached.version);
        assertEquals("metadata", cached.metadata.name);
        assertSame(cached.metadata, cached.temporary);
        assertSame(cached, cached.metadata.link);
        assertNotSame(source, cached);
        assertNotSame(metadata, cached.metadata);
        assertNotSame(source.ordering, cached.ordering);
        assertEquals(1, ((MutableComparator) cached.ordering).direction);
        assertEquals("one", cached.iterator().next().name);
    }

    @Test
    void preservesIdentityBackedMapAndSetEntries() {
        final String firstKey = new String("same");
        final String secondKey = new String("same");
        final Map<String, Object> backing = new java.util.IdentityHashMap<>();
        backing.put(firstKey, new Value(1, "one"));
        backing.put(secondKey, new Value(2, "two"));
        values.put("identityMap", ImmutableMap.wrap(backing));
        dao.getObjectMap("identityMap");
        backing.clear();
        final ImmutableMap<String, Object> copiedMap = dao.getObjectMap("identityMap");
        assertEquals(2, copiedMap.size());
        assertEquals("one", ((Value) copiedMap.get(firstKey)).name);
        assertEquals("two", ((Value) copiedMap.get(secondKey)).name);
        ((Value) copiedMap.get(firstKey)).name = "changed";
        assertEquals("one", ((Value) dao.getObjectMap("identityMap").get(firstKey)).name);

        final java.util.Set<String> setBacking = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        setBacking.add(firstKey);
        setBacking.add(secondKey);
        values.put("identitySet", ImmutableSet.wrap(setBacking));
        dao.getGenericCollection("identitySet");
        setBacking.clear();
        final Collection<String> copiedSet = dao.getGenericCollection("identitySet");
        assertEquals(2, copiedSet.size());
        assertEquals(2, copiedSet.stream().count());
        assertEquals(true, copiedSet.contains(firstKey));
        assertEquals(true, copiedSet.contains(secondKey));
        assertEquals(false, copiedSet.contains(new String("same")));
    }

    @Test
    void preservesBiMapBackingPoliciesAndInverseAliases() {
        final String firstKey = new String("key");
        final String secondKey = new String("key");
        final String firstValue = new String("value");
        final String secondValue = new String("value");
        final com.landawn.abacus.util.BiMap<String, String> backing = new com.landawn.abacus.util.BiMap<>(java.util.IdentityHashMap::new,
                java.util.IdentityHashMap::new);
        backing.put(firstKey, firstValue);
        backing.put(secondKey, secondValue);
        final ImmutableBiMap<String, String> source = ImmutableBiMap.wrap(backing);
        values.put("identityBiMap", ImmutableList.of(source, source.inverse()));
        dao.getAnyValue("identityBiMap");
        backing.clear();
        final ImmutableList<?> cached = (ImmutableList<?>) dao.getAnyValue("identityBiMap");
        final ImmutableBiMap<?, ?> forward = (ImmutableBiMap<?, ?>) cached.get(0);
        final ImmutableBiMap<?, ?> reverse = (ImmutableBiMap<?, ?>) cached.get(1);
        assertEquals(2, forward.size());
        assertSame(firstValue, forward.get(firstKey));
        assertSame(secondValue, forward.get(secondKey));
        assertSame(forward, reverse.inverse());
        assertSame(reverse, forward.inverse());
        assertSame(firstKey, reverse.get(firstValue));
    }

    public static final class RegistrationProbe extends Value implements com.esotericsoftware.kryo.KryoCopyable<RegistrationProbe> {
        @Override
        public RegistrationProbe copy(final com.esotericsoftware.kryo.Kryo kryo) {
            assertEquals(2000001, kryo.getRegistration(ImmutableSet.class).getId());
            final RegistrationProbe copy = new RegistrationProbe();
            kryo.reference(copy);
            copy.setLink(kryo.copy(getLink()));
            return copy;
        }
    }

    @Test
    void supportsClassOnlyAndSparseIdRegistrationsWithoutChangingIds() {
        for (final Class<?> type : List.of(ImmutableCollection.class, ImmutableList.class, ImmutableSortedSet.class, ImmutableNavigableSet.class,
                ImmutableMap.class, ImmutableSortedMap.class, ImmutableNavigableMap.class, ImmutableBiMap.class)) {
            com.landawn.abacus.parser.ParserFactory.registerKryo(type);
        }
        for (final Class<?> type : ImmutableList.class.getPermittedSubclasses()) {
            com.landawn.abacus.parser.ParserFactory.registerKryo(type);
        }
        com.landawn.abacus.parser.ParserFactory.registerKryo(ImmutableSet.class, 2000001);
        values.put("registeredCollection", ImmutableCollection.wrap(newValues()));
        dao.getCollection("registeredCollection");
        assertEquals(2, dao.getCollection("registeredCollection").size());
        values.put("registeredList", ImmutableList.wrap(new java.util.LinkedList<>(newValues())));
        dao.getList("registeredList");
        assertEquals(2, dao.getList("registeredList").size());
        final RegistrationProbe probe = new RegistrationProbe();
        probe.setLink(ImmutableSet.wrap(new LinkedHashSet<>(newValues())));
        values.put("registeredId", probe);
        dao.getValue("registeredId");
        assertEquals(2, ((Collection<?>) dao.getValue("registeredId").link).size());
    }

    @Test
    void coldParserSupportsImmutableContainersInsideAnOrdinaryBean() {
        com.landawn.abacus.parser.ParserFactory.registerKryo(ColdParserMarker.class);
        final Value source = new Value(1, "root");
        final Value child = new Value(2, "child");
        source.link = ImmutableList.of(child);
        values.put("beanRoot", source);
        dao.getValue("beanRoot");
        child.name = "changed";
        final Value cached = dao.getValue("beanRoot");
        assertNotSame(source, cached);
        assertEquals("child", ((Value) ((ImmutableList<?>) cached.link).get(0)).name);
    }

    @Test
    void explicitApplicationSerializerWinsAfterTheParserPoolIsRebuilt() {
        final java.util.concurrent.atomic.AtomicInteger copies = new java.util.concurrent.atomic.AtomicInteger();
        com.landawn.abacus.parser.ParserFactory.registerKryo(CustomCollection.class, new com.esotericsoftware.kryo.Serializer<CustomCollection>() {
            @Override
            public CustomCollection copy(final com.esotericsoftware.kryo.Kryo kryo, final CustomCollection original) {
                copies.incrementAndGet();
                final List<Value> backing = new ArrayList<>();
                final CustomCollection copy = new CustomCollection(backing);
                kryo.reference(copy);
                original.forEach(value -> backing.add(kryo.copy(value)));
                return copy;
            }

            @Override
            public void write(final com.esotericsoftware.kryo.Kryo kryo, final com.esotericsoftware.kryo.io.Output output, final CustomCollection object) {
                throw new UnsupportedOperationException();
            }

            @Override
            public CustomCollection read(final com.esotericsoftware.kryo.Kryo kryo, final com.esotericsoftware.kryo.io.Input input,
                    final Class<? extends CustomCollection> type) {
                throw new UnsupportedOperationException();
            }
        });
        values.put("customSerializer", new CustomCollection(newValues()));
        dao.getGenericCollection("customSerializer");
        final Collection<Value> cached = dao.getGenericCollection("customSerializer");
        assertEquals(CustomCollection.class, cached.getClass());
        assertEquals(2, copies.get());
        assertEquals("one", cached.iterator().next().name);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void preservesExplicitStockSerializerImmutableSettingsAndRegistrationIds(final boolean requireRegistration) throws Exception {
        final com.esotericsoftware.kryo.Kryo kryo = new com.esotericsoftware.kryo.Kryo();
        kryo.setRegistrationRequired(requireRegistration);
        kryo.register(ArrayList.class);
        final com.esotericsoftware.kryo.serializers.CollectionSerializer<Collection<?>> collectionSerializer = new com.esotericsoftware.kryo.serializers.CollectionSerializer<>();
        collectionSerializer.setImmutable(true);
        final com.esotericsoftware.kryo.serializers.MapSerializer<Map<?, ?>> mapSerializer = new com.esotericsoftware.kryo.serializers.MapSerializer<>();
        mapSerializer.setImmutable(true);
        final com.esotericsoftware.kryo.Registration collectionRegistration = kryo.register(ImmutableCollection.class, collectionSerializer, 2000002);
        final com.esotericsoftware.kryo.Registration mapRegistration = kryo.register(ImmutableMap.class, mapSerializer, 2000003);
        final var timestampSerializer = new com.esotericsoftware.kryo.serializers.DefaultSerializers.DateSerializer();
        timestampSerializer.setImmutable(true);
        final com.esotericsoftware.kryo.Registration timestampRegistration = kryo.register(java.sql.Timestamp.class, timestampSerializer, 2000004);
        final var recordSerializer = new com.esotericsoftware.kryo.serializers.RecordSerializer<>(Label.class);
        final var recordRegistration = kryo.register(Label.class, recordSerializer, 2000005);
        final var jdkList = kryo.register(List.of().getClass(), collectionSerializer, 2000006);
        final var jdkMap = kryo.register(LinkedHashMap.class, mapSerializer, 2000007);
        final var custom = new com.esotericsoftware.kryo.serializers.CollectionSerializer<Collection<?>>() {
        };
        final var singleton = kryo.register(Collections.singletonList(1).getClass(), custom, 2000008);
        final var registeredFactory = kryo.register(List.of(1).getClass(), 2000009);

        // Install DAO defaults in an isolated Kryo without altering ParserFactory's global registrations.
        // The probe copies an ordinary list: stock collection/map copy overrides need not honor isImmutable.
        final java.lang.reflect.Constructor<?> envelope = Class.forName("com.landawn.abacus.jdbc.DaoImpl$KryoCacheCopy").getDeclaredConstructor(Object.class);
        envelope.setAccessible(true);
        final ArrayList<String> source = new ArrayList<>(List.of("value"));
        final Object copied = kryo.copy(envelope.newInstance(source));
        assertEquals(source, copied);
        assertNotSame(source, copied);
        assertSame(collectionRegistration, kryo.getClassResolver().getRegistration(ImmutableCollection.class));
        assertSame(mapRegistration, kryo.getClassResolver().getRegistration(ImmutableMap.class));
        assertSame(collectionSerializer, collectionRegistration.getSerializer());
        assertSame(mapSerializer, mapRegistration.getSerializer());
        assertSame(timestampSerializer, timestampRegistration.getSerializer());
        assertSame(recordSerializer, recordRegistration.getSerializer());
        assertSame(collectionSerializer, jdkList.getSerializer());
        assertSame(mapSerializer, jdkMap.getSerializer());
        assertSame(custom, singleton.getSerializer());
        assertEquals(2000009, registeredFactory.getId());
        final List<Integer> child = List.of(1);
        final ArrayList<?> pair = (ArrayList<?>) kryo.copy(envelope.newInstance(new ArrayList<>(List.of(child, child))));
        assertSame(pair.getFirst(), pair.getLast());
        if (requireRegistration) {
            assertThrows(IllegalArgumentException.class, () -> kryo.getRegistration(Set.of(1).getClass()));
        }
        assertEquals(2000005, recordRegistration.getId());
        final Label label = new Label(5, "registered");
        assertSame(label, kryo.copy(envelope.newInstance(label)));
        assertEquals(2000004, timestampRegistration.getId());
        assertEquals(2000002, collectionRegistration.getId());
        assertEquals(2000003, mapRegistration.getId());
        assertEquals(true, collectionRegistration.getSerializer().isImmutable());
        assertEquals(true, mapRegistration.getSerializer().isImmutable());
    }

    private record Label(long id, String text) {
    }

    private record Group(List<Object> items) {
    }

    private record SharedMaps(Map<String, Integer> first, Map<String, Integer> backing, Map<String, Integer> last) {
    }

    private record SharedItems(Collection<Integer> first, Collection<Integer> second) {
    }

    private static List<Collection<Integer>> immutableItems() {
        return List.of(List.of(), List.of(1), Set.of(), Set.of(1));
    }

    @ParameterizedTest
    @MethodSource("immutableItems")
    void aliasesInOrdinaryListsKeepTheImmutableFactoryResult(final Collection<Integer> items) {
        final String key = "nested-items-" + (items instanceof Set ? "set-" : "list-") + items.size();
        final List<?> original = List.of(items, items);
        values.put(key, original);
        assertSame(original, dao.getAnyValue(key));

        final List<?> copy = (List<?>) dao.getAnyValue(key);
        assertNotSame(original, copy);
        assertEquals(items, copy.getFirst());
        assertSame(copy.getFirst(), copy.getLast());
        assertThrows(UnsupportedOperationException.class, ((Collection<?>) copy.getLast())::clear);
    }

    @Test
    void streamListsRetainNullElementsAndAliases() {
        final List<String> source = java.util.stream.Stream.of("one", null, "three").toList();
        values.put("nullable-list", new Object[] { source, source });
        dao.getAnyValue("nullable-list");

        final Object[] copy = (Object[]) dao.getAnyValue("nullable-list");
        assertEquals(source, copy[0]);
        assertSame(copy[0], copy[1]);
        assertThrows(UnsupportedOperationException.class, ((List<?>) copy[1])::clear);
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2, 3 })
    void typedArraysOfImmutableListsKeepTheirElementTypeAndNullPolicy(final int size) {
        final List<Integer> stream = java.util.stream.IntStream.range(0, size).boxed().toList();
        final List<Integer> factory = List.copyOf(stream);
        assertTypedListCopy("typed-stream-list-" + size, stream, true);
        assertTypedListCopy("typed-factory-list-" + size, factory, false);
        assertTypedListCopy("typed-stream-sublist-" + size, stream.subList(0, size), true);
        assertTypedListCopy("typed-factory-sublist-" + size, factory.subList(0, size), false);
    }

    private static void assertTypedListCopy(final String key, final List<Integer> source, final boolean permitsNulls) {
        final Object[] array = (Object[]) java.lang.reflect.Array.newInstance(source.getClass(), 2);
        array[0] = source;
        array[1] = source;
        values.put(key, array);
        dao.getAnyValue(key);

        final Object[] copy = (Object[]) dao.getAnyValue(key);
        assertEquals(array.getClass(), copy.getClass());
        assertSame(copy[0], copy[1]);
        assertEquals(source, copy[0]);
        if (permitsNulls) {
            assertFalse(((List<?>) copy[0]).contains(null));
        } else {
            assertThrows(NullPointerException.class, () -> ((List<?>) copy[0]).contains(null));
        }
    }

    private static List<?> singletons() {
        return List.of(Collections.singleton(1), Collections.singletonList(1), Collections.singleton(null), Collections.singletonList(null),
                Collections.singletonMap(null, "value"), Collections.singletonMap("key", null));
    }

    @ParameterizedTest
    @MethodSource("singletons")
    void repeatedSingletonsKeepTheirShapeAndNulls(final Object singleton) {
        final String key = singleton.getClass().getName() + singleton;
        values.put(key, new Object[] { singleton, singleton });
        dao.getAnyValue(key);
        final Object[] copy = (Object[]) dao.getAnyValue(key);
        assertEquals(singleton.getClass(), copy[0].getClass());
        assertSame(copy[0], copy[1]);
        assertEquals(singleton, copy[0]);
    }

    @Test
    void repeatedFactoryMapsInArraysShareTheirCopiedValues() {
        final Value value = new Value(1, "original");
        final Map<String, Value> map = Map.of("item", value);
        values.put("factory-map", new Object[] { map, map });
        dao.getAnyValue("factory-map");
        value.name = "changed";

        final Object[] copy = (Object[]) dao.getAnyValue("factory-map");
        assertSame(copy[0], copy[1]);
        final Map<?, ?> copiedMap = (Map<?, ?>) copy[0];
        assertThrows(UnsupportedOperationException.class, copiedMap::clear);
        assertEquals("original", ((Value) copiedMap.get("item")).name);
    }

    private static List<Map<String, Integer>> backingMaps() {
        return List.of(new LinkedHashMap<>(), new TreeMap<>(String.CASE_INSENSITIVE_ORDER),
                new java.util.concurrent.ConcurrentSkipListMap<>(String.CASE_INSENSITIVE_ORDER));
    }

    @ParameterizedTest
    @MethodSource("backingMaps")
    void aMapCopiedBeforeItsViewRemainsTheOnlyBackingMap(final Map<String, Integer> backing) {
        final String key = "backing-first-" + backing.getClass().getName();
        backing.put("item", 1);
        values.put(key, new ArrayList<>(List.of(backing, Collections.unmodifiableMap(backing), backing)));
        dao.getAnyValue(key);

        final List<?> copy = (List<?>) dao.getAnyValue(key);
        assertSame(copy.getFirst(), copy.getLast());
        if (backing instanceof final java.util.SortedMap<?, ?> sorted) {
            assertSame(sorted.comparator(), ((java.util.SortedMap<?, ?>) copy.getFirst()).comparator());
            assertEquals(1, ((Map<?, ?>) copy.get(1)).get("ITEM"));
        }
        ((Map<?, ?>) copy.getFirst()).clear();
        assertEquals(Map.of(), copy.get(1));
        assertEquals(Map.of("item", 1), backing);
        assertEquals(Map.of("item", 1), ((List<?>) dao.getAnyValue(key)).getFirst());
    }

    @Test
    void aMutableMapCanReferBackToItselfThroughAnEntry() {
        final Map<String, Object> source = new LinkedHashMap<>();
        source.put("self", source);
        values.put("mutable-map-cycle", source);
        dao.getAnyValue("mutable-map-cycle");
        final Map<?, ?> copy = (Map<?, ?>) dao.getAnyValue("mutable-map-cycle");
        assertNotSame(source, copy);
        assertSame(copy, copy.get("self"));
    }

    @Test
    void cycleThroughAnImmutableFactoryFailsWithoutPublishingATemporaryList() {
        final Value value = new Value(1, "item");
        final List<Value> source = List.of(value);
        value.link = source;
        values.put("factory-cycle", source);
        // Kryo adds the bean field's name to the failure while preserving the adapter's cause.
        final var failure = assertThrows(com.esotericsoftware.kryo.KryoException.class, () -> dao.getAnyValue("factory-cycle"));
        assertTrue(failure.getCause() instanceof UnsupportedOperationException);
        value.link = null;
        assertSame(source, dao.getAnyValue("factory-cycle"));
        assertNotSame(source, dao.getAnyValue("factory-cycle"));
    }

    @ParameterizedTest
    @MethodSource("immutableItems")
    void repeatedRecordComponentsUseTheFinishedCollection(final Collection<Integer> items) {
        final String key = "record-items-" + (items instanceof Set ? "set-" : "list-") + items.size();
        final SharedItems original = new SharedItems(items, items);
        values.put(key, original);
        assertSame(original, dao.getAnyValue(key));

        final SharedItems copy = (SharedItems) dao.getAnyValue(key);
        assertEquals(items, copy.first());
        assertSame(copy.first(), copy.second());
        assertThrows(UnsupportedOperationException.class, () -> copy.second().add(2));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void recordCopiesPreserveAliasesBetweenMapsAndViewsInEitherOrder(final boolean viewFirst) {
        // A nonempty map makes Kryo copy a child before it has registered the map itself.
        final Map<String, Integer> backing = new LinkedHashMap<>(Map.of("item", 1));
        final Map<String, Integer> view = Collections.unmodifiableMap(backing);
        final SharedMaps original = viewFirst ? new SharedMaps(view, backing, backing) : new SharedMaps(backing, backing, view);
        final String key = "record-map-view-" + viewFirst;
        values.put(key, original);
        assertSame(original, dao.getAnyValue(key));
        backing.clear();

        final SharedMaps copy = (SharedMaps) dao.getAnyValue(key);
        assertEquals(Map.of("item", 1), copy.backing());
        assertSame(copy.backing(), viewFirst ? copy.last() : copy.first());
        final Map<String, Integer> copiedView = viewFirst ? copy.first() : copy.last();
        assertThrows(UnsupportedOperationException.class, copiedView::clear);
        copy.backing().put("item", 2);
        assertEquals(Map.of("item", 2), copiedView);
        assertTrue(backing.isEmpty());
        assertEquals(Map.of("item", 1), ((SharedMaps) dao.getAnyValue(key)).backing());
    }

    @Test
    void adaptedMapViewsRetainOneSharedBackingWithinEachCacheCopy() {
        final Map<String, Integer> backing = new LinkedHashMap<>(Map.of("item", 1));
        values.put("shared-map-views", ImmutableList.of(ImmutableMap.wrap(backing), Collections.unmodifiableMap(backing), backing));
        dao.getObjects("shared-map-views");
        backing.clear();

        final List<?> copy = dao.getObjects("shared-map-views");
        assertEquals(Map.of("item", 1), copy.get(2));
        ((Map<?, ?>) copy.get(2)).clear();
        assertEquals(Map.of(), copy.get(0));
        assertEquals(Map.of(), copy.get(1));
        assertEquals(Map.of("item", 1), dao.getObjects("shared-map-views").getFirst());
    }

    @Test
    void recordCopiesPreserveSharedComponentsAndIsolateMutableState() {
        final Value value = new Value(1, "one");
        final Group group = new Group(new ArrayList<>(List.of(value)));
        final Label label = new Label(1, "label");
        values.put("records", ImmutableList.of(group, group, value, label));
        dao.getObjects("records");
        group.items().clear();
        value.setName("changed");

        final ImmutableList<Object> copy = dao.getObjects("records");
        assertEquals(label, copy.get(3));
        assertSame(copy.get(0), copy.get(1));
        final Group cached = (Group) copy.get(0);
        assertNotSame(group, cached);
        assertSame(copy.get(2), cached.items().getFirst());
        assertEquals("one", ((Value) copy.get(2)).getName());
        cached.items().clear();
        assertEquals(1, ((Group) dao.getObjects("records").getFirst()).items().size());
    }

    @Test
    void cycleThroughRecordConstructorFailsWithoutPublishingAnEntry() {
        final Group group = new Group(new ArrayList<>());
        group.items().add(group);
        values.put("record-cycle", ImmutableList.of(group));
        final var failure = assertThrows(UnsupportedOperationException.class, () -> dao.getObjects("record-cycle"));
        assertTrue(failure.getMessage().contains(Group.class.getName()));
        group.items().clear();
        values.put("record-cycle", ImmutableList.of("resolved"));
        assertEquals("resolved", dao.getObjects("record-cycle").getFirst());
    }

    @Test
    void scalarKeysKeepTheirEncodingWhenSharingAParserWithTimestampLists() {
        final var independent = com.landawn.abacus.parser.ParserFactory.createKryoParser();
        final Object[] ordinary = { 3L, "group", List.of("x", "y", "z"), new ArrayList<>(List.of(1, 2)), null };
        final String expected = independent.serialize(ordinary);
        assertEquals(independent.serialize(new Object[0]), DaoImpl.serializeCacheKey(new Object[0]));
        assertEquals(expected, DaoImpl.serializeCacheKey(ordinary));

        final var first = java.sql.Timestamp.valueOf("2024-01-02 03:04:05.123456789");
        final var second = java.sql.Timestamp.valueOf("2024-01-02 03:04:05.123456788");
        final Object[] left = { "x", new ArrayList<>(List.of(1L, first, 3L)), 4L };
        final Object[] right = { "x", new ArrayList<>(List.of(1L, second, 3L)), 4L };
        assertNotEquals(DaoImpl.serializeCacheKey(left), DaoImpl.serializeCacheKey(right));
        assertEquals(expected, DaoImpl.serializeCacheKey(ordinary));
    }

    @Test
    void timestampKeyAdapterHonorsApplicationSerializersAndLeavesOtherParsersAlone() {
        final Object[] args = { java.sql.Timestamp.valueOf("2024-01-02 03:04:05.123456789") };
        final var independent = com.landawn.abacus.parser.ParserFactory.createKryoParser();
        final String original = independent.serialize(args);
        JdbcUtil.createCacheKey("events", "EventDao.get", "1", args, JdbcUtil.logger);
        assertEquals(original, independent.serialize(args));

        final var customized = com.landawn.abacus.parser.ParserFactory.createKryoParser();
        final var writes = new java.util.concurrent.atomic.AtomicInteger();
        customized.register(java.sql.Timestamp.class, new com.esotericsoftware.kryo.serializers.DefaultSerializers.DateSerializer() {
            @Override
            public void write(final com.esotericsoftware.kryo.Kryo kryo, final com.esotericsoftware.kryo.io.Output output, final java.util.Date value) {
                writes.incrementAndGet();
                super.write(kryo, output, value);
            }
        });
        assertEquals(customized.serialize(args), DaoImpl.serializeCacheKey(customized, args));
        assertEquals(2, writes.get());
    }

    @Test
    void cacheCopyDefaultsDoNotChangeIndependentKryoParsers() {
        values.put("independent", ImmutableList.wrap(newValues()));
        dao.getList("independent");
        final com.landawn.abacus.parser.KryoParser independent = com.landawn.abacus.parser.ParserFactory.createKryoParser();
        assertThrows(com.esotericsoftware.kryo.KryoException.class, () -> independent.deepCopy(ImmutableCollection.wrap(newValues())));
        final ArrayList<String> source = new ArrayList<>(List.of("still serializable"));
        assertEquals(source, independent.deserialize(independent.serialize(source), ArrayList.class));
    }

    @Test
    void preservesElementAliasesAndCyclesInEachSnapshot() {
        final Value source = new Value(1, "one");
        source.link = source;
        values.put("aliases", ImmutableList.of(source, source));
        dao.getList("aliases");
        final ImmutableList<Value> firstCopy = dao.getList("aliases");
        final ImmutableList<Value> secondCopy = dao.getList("aliases");
        assertSame(firstCopy.get(0), firstCopy.get(1));
        assertSame(firstCopy.get(0), firstCopy.get(0).link);
        assertNotSame(source, firstCopy.get(0));
        assertNotSame(firstCopy.get(0), secondCopy.get(0));
    }

    @Test
    void preservesRootListCycles() {
        final List<Object> backing = new ArrayList<>();
        final ImmutableList<Object> source = ImmutableList.wrap(backing);
        backing.add(source);
        values.put("listCycle", source);
        dao.getObjects("listCycle");
        final ImmutableList<Object> copy = dao.getObjects("listCycle");
        assertNotSame(source, copy);
        assertSame(copy, copy.get(0));
    }

    @Test
    void preservesSublistCyclesAfterItsBackingListFinishesCopying() {
        final List<Object> backing = new ArrayList<>(List.of("before", "placeholder", "after"));
        final ImmutableList<Object> source = ImmutableList.wrap(backing).subList(1, 2);
        backing.set(1, source);
        values.put("sublistCycle", source);
        dao.getObjects("sublistCycle");
        final ImmutableList<Object> copy = dao.getObjects("sublistCycle");
        assertSame(copy, copy.get(0));
        assertEquals(1, copy.size());
    }

    @Test
    void preservesRootMapCyclesAndBeanBackReferences() {
        final Map<String, Object> backing = new LinkedHashMap<>();
        final ImmutableMap<String, Object> source = ImmutableMap.wrap(backing);
        final Value value = new Value(1, "one");
        value.link = source;
        backing.put("self", source);
        backing.put("value", value);
        values.put("mapCycle", source);
        dao.getObjectMap("mapCycle");
        final ImmutableMap<String, Object> copy = dao.getObjectMap("mapCycle");
        assertNotSame(source, copy);
        assertSame(copy, copy.get("self"));
        assertSame(copy, ((Value) copy.get("value")).link);
    }

    @Test
    void snapshotsTheBackingContainerAndSupportsGenericDeclarations() {
        final List<Value> backing = newValues();
        values.put("generic", ImmutableList.wrap(backing));
        dao.<Value> getGenericCollection("generic");
        backing.clear();
        final Collection<Value> cached = dao.getGenericCollection("generic");
        assertEquals(2, cached.size());
        assertEquals("one", cached.iterator().next().name);
        assertThrows(UnsupportedOperationException.class, cached::clear);
    }

    @Test
    void emptySortedContainersRetainTheirComparator() {
        final TreeSet<Value> set = sortedValues();
        set.clear();
        values.put("emptySet", ImmutableNavigableSet.wrap(set));
        dao.getNavigableSet("emptySet");
        assertSame(set.comparator(), dao.getNavigableSet("emptySet").comparator());

        final TreeMap<Long, Value> map = sortedMappedValues();
        map.clear();
        values.put("emptyMap", ImmutableNavigableMap.wrap(map));
        dao.getNavigableMap("emptyMap");
        assertSame(map.comparator(), dao.getNavigableMap("emptyMap").comparator());
    }

    private static void checkCollection(final String key, final Collection<Value> source, final Supplier<? extends Collection<Value>> lookup) {
        values.put(key, source);
        final List<Long> order = source.stream().map(Value::getId).toList();
        final long firstId = source.iterator().next().id;
        final String firstName = source.iterator().next().name;
        findById(lookup.get(), firstId).name = "changed after write";
        final Collection<Value> cached = lookup.get();
        assertEquals(source.size(), cached.size());
        assertEquals(firstName, findById(cached, firstId).name);
        // Every source here is ordered (lists, sorted sets, LinkedHashSet-backed sets), so the copy must iterate
        // the same way; the elements use identity hash codes, so a hash-ordered copy would not.
        assertEquals(order, cached.stream().map(Value::getId).toList());
        assertNotSame(source, cached);
        assertThrows(UnsupportedOperationException.class, cached::clear);
        findById(cached, firstId).name = "changed after read";
        assertEquals(firstName, findById(lookup.get(), firstId).name);
    }

    private static Value findById(final Collection<Value> values, final long id) {
        return values.stream().filter(value -> value.id == id).findFirst().orElseThrow();
    }

    private static void checkMap(final String key, final Map<Long, Value> source, final Supplier<? extends Map<Long, Value>> lookup) {
        values.put(key, source);
        lookup.get().get(1L).name = "changed after write";
        final Map<Long, Value> cached = lookup.get();
        assertEquals("one", cached.get(1L).name);
        // Every source here is ordered and the keys are inserted in reverse hash order, so a hash-ordered copy
        // would iterate differently.
        assertEquals(new ArrayList<>(source.keySet()), new ArrayList<>(cached.keySet()));
        assertNotSame(source, cached);
        assertThrows(UnsupportedOperationException.class, cached::clear);
        cached.get(1L).name = "changed after read";
        assertEquals("one", lookup.get().get(1L).name);
    }

    private static List<Value> newValues() {
        return new ArrayList<>(List.of(new Value(1, "one"), new Value(2, "two")));
    }

    private static TreeSet<Value> sortedValues() {
        final TreeSet<Value> result = new TreeSet<>(Comparator.comparingLong(Value::getId).reversed());
        result.addAll(newValues());
        return result;
    }

    private static Map<Long, Value> mappedValues() {
        // Inserted in reverse hash order (2, then 1) so that a hash-ordered copy is distinguishable.
        final Map<Long, Value> result = new LinkedHashMap<>();
        newValues().reversed().forEach(value -> result.put(value.id, value));
        return result;
    }

    private static TreeMap<Long, Value> sortedMappedValues() {
        final TreeMap<Long, Value> result = new TreeMap<>(Comparator.reverseOrder());
        result.putAll(mappedValues());
        return result;
    }
}
