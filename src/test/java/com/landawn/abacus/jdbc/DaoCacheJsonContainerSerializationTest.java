package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.TestBase;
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
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.u;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentNavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.Deque;
import java.util.function.Supplier;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

/**
 * Tests for DAO cache container serialization: immutable containers (JSON & Kryo), outer containers,
 * held containers inside Optional/Nullable, tree-copied held containers, and root queue/deque/navigable copy classes.
 */
@Tag("integration")
public class DaoCacheJsonContainerSerializationTest extends TestBase {

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class ImmutableContainers {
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
                    dynamicTest("JSON set",
                            () -> checkCollection("jsonSet", ImmutableSet.wrap(new LinkedHashSet<>(newValues())), () -> dao.getJsonSet("jsonSet"))),
                    dynamicTest("JSON sorted set",
                            () -> checkCollection("jsonSortedSet", ImmutableSortedSet.wrap(new TreeSet<>(newValues())),
                                    () -> dao.getJsonSortedSet("jsonSortedSet"))),
                    dynamicTest("JSON navigable set",
                            () -> checkCollection("jsonNavigableSet", ImmutableNavigableSet.wrap(new TreeSet<>(newValues())),
                                    () -> dao.getJsonNavigableSet("jsonNavigableSet"))),
                    dynamicTest("JSON map", () -> checkMap("jsonMap", ImmutableMap.wrap(mappedValues()), () -> dao.getJsonMap("jsonMap"))),
                    dynamicTest("JSON sorted map",
                            () -> checkMap("jsonSortedMap", ImmutableSortedMap.wrap(new TreeMap<>(mappedValues())),
                                    () -> dao.getJsonSortedMap("jsonSortedMap"))),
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

        /** Each of these factories can keep its elements in a private container class of its own. */
        @ParameterizedTest
        @ValueSource(ints = { 1, 2, 3 })
        void wrappersOfEverySizeAndTheirViewsAreCopiedWithTheirElements(final int size) {
            final List<Value> source = new ArrayList<>();
            for (int i = 1; i <= size; i++) {
                source.add(new Value(i, "v" + i));
            }
            final Value first = source.getFirst();
            final Value last = source.getLast();
            final ImmutableList<Value> list = size == 1 ? ImmutableList.of(first)
                    : size == 2 ? ImmutableList.of(first, last) : ImmutableList.of(first, source.get(1), last);
            final ImmutableSet<Value> set = size == 1 ? ImmutableSet.of(first)
                    : size == 2 ? ImmutableSet.of(first, last) : ImmutableSet.of(first, source.get(1), last);
            final ImmutableMap<Value, Integer> map = size == 1 ? ImmutableMap.of(first, 1)
                    : size == 2 ? ImmutableMap.of(first, 1, last, 2) : ImmutableMap.of(first, 1, source.get(1), 2, last, 3);
            final ImmutableMap<Integer, Value> inverse = size == 1 ? ImmutableMap.of(1, first)
                    : size == 2 ? ImmutableMap.of(1, first, 2, last) : ImmutableMap.of(1, first, 2, source.get(1), 3, last);

            final List<Collection<Value>> containers = List.of(list, ImmutableList.copyOf(source), list.subList(0, size), list.reversed(), set,
                    ImmutableSet.copyOf(source), map.keySet(), inverse.values());
            for (int i = 0; i < containers.size(); i++) {
                final String key = "sized" + size + "_" + i;
                values.put(key, containers.get(i));
                assertSame(containers.get(i), dao.getAnyValue(key));
            }
            values.put("sizedMap" + size, inverse);
            assertSame(inverse, dao.getAnyValue("sizedMap" + size));
            source.forEach(value -> value.name = "changed");

            for (int i = 0; i < containers.size(); i++) {
                final Collection<?> copy = (Collection<?>) dao.getAnyValue("sized" + size + "_" + i);
                assertNotSame(containers.get(i), copy);
                assertSame(containers.get(i).getClass(), copy.getClass());
                assertEquals(containers.get(i).stream().map(value -> "v" + value.id).toList(), copy.stream().map(value -> ((Value) value).name).toList());
                assertThrows(UnsupportedOperationException.class, copy::clear);
            }
            final Map<?, ?> mapCopy = (Map<?, ?>) dao.getAnyValue("sizedMap" + size);
            assertSame(inverse.getClass(), mapCopy.getClass());
            assertEquals("v" + size, ((Value) mapCopy.get(size)).name);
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
            final java.lang.reflect.Constructor<?> envelope = Class.forName("com.landawn.abacus.jdbc.DaoImpl$KryoCacheCopy")
                    .getDeclaredConstructor(Object.class);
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

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class OuterContainers {
        private static final Map<String, Object> results = new LinkedHashMap<>();
        private static com.zaxxer.hikari.HikariDataSource dataSource;
        private static CacheDao dao;

        @BeforeAll
        static void setUp() {
            dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:json_outer_containers_review", "sa", "");
            dao = JdbcUtil.createDao(CacheDao.class, dataSource);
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

        public static class NaturalValueMap extends java.util.TreeMap<Long, Value> {
            private static final long serialVersionUID = 1L;

            public NaturalValueMap() {
            }
        }

        public static class NaturalLongSet extends java.util.TreeSet<Long> {
            private static final long serialVersionUID = 1L;

            public NaturalLongSet() {
            }
        }

        public static class NaturalParentMap extends java.util.TreeMap<Long, SortedMap<Long, Value>> {
            private static final long serialVersionUID = 1L;

            public NaturalParentMap() {
            }
        }

        @SuppressWarnings("unchecked")
        public interface CacheDao extends NonUpdateCrudDao<Value, Long, CacheDao> {
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default ImmutableCollection<ImmutableSortedMap<Long, Value>> getCollection(final String key) {
                return (ImmutableCollection<ImmutableSortedMap<Long, Value>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default ImmutableSet<ImmutableSortedMap<Long, Value>> getSet(final String key) {
                return (ImmutableSet<ImmutableSortedMap<Long, Value>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default ImmutableBiMap<String, ImmutableSortedMap<Long, Value>> getBiMap(final String key) {
                return (ImmutableBiMap<String, ImmutableSortedMap<Long, Value>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default ArrayList<ImmutableSortedMap<Long, Value>> getList(final String key) {
                return (ArrayList<ImmutableSortedMap<Long, Value>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default LinkedHashMap<String, ImmutableSortedMap<Long, Value>> getMap(final String key) {
                return (LinkedHashMap<String, ImmutableSortedMap<Long, Value>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default ImmutableMap<String, Object> getObjects(final String key) {
                return (ImmutableMap<String, Object>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default ImmutableMap<Object, Object> getUntypedKeys(final String key) {
                return (ImmutableMap<Object, Object>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default ImmutableCollection<SortedMap<Long, Value>> getMapViews(final String key) {
                return (ImmutableCollection<SortedMap<Long, Value>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default ImmutableMap<String, SortedSet<Long>> getSetViews(final String key) {
                return (ImmutableMap<String, SortedSet<Long>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default ImmutableCollection<List<SortedMap<Long, Value>>> getListParents(final String key) {
                return (ImmutableCollection<List<SortedMap<Long, Value>>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default ImmutableCollection<Map<String, SortedMap<Long, Value>>> getMapParents(final String key) {
                return (ImmutableCollection<Map<String, SortedMap<Long, Value>>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default java.util.TreeMap<Long, Value> getNaturalMap(final String key) {
                return (java.util.TreeMap<Long, Value>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default java.util.TreeSet<Long> getNaturalSet(final String key) {
                return (java.util.TreeSet<Long>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default java.util.TreeMap<Long, SortedMap<Long, Value>> getNaturalParent(final String key) {
                return (java.util.TreeMap<Long, SortedMap<Long, Value>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default ImmutableCollection<ImmutableMap<Long, Value>> getBaseMaps(final String key) {
                return (ImmutableCollection<ImmutableMap<Long, Value>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default ImmutableCollection<ImmutableSet<Long>> getBaseSets(final String key) {
                return (ImmutableCollection<ImmutableSet<Long>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default ImmutableCollection<ImmutableCollection<Long>> getBaseCollections(final String key) {
                return (ImmutableCollection<ImmutableCollection<Long>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default java.util.concurrent.ConcurrentSkipListMap<Long, Value> getConcurrentMap(final String key) {
                return (java.util.concurrent.ConcurrentSkipListMap<Long, Value>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default java.util.concurrent.ConcurrentSkipListSet<Value> getConcurrentSet(final String key) {
                return (java.util.concurrent.ConcurrentSkipListSet<Value>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default ImmutableCollection<java.util.concurrent.ConcurrentMap<Long, Value>> getConcurrentMapChildren(final String key) {
                return (ImmutableCollection<java.util.concurrent.ConcurrentMap<Long, Value>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default ImmutableCollection<java.util.concurrent.ConcurrentNavigableMap<Long, Value>> getConcurrentNavigableChildren(final String key) {
                return (ImmutableCollection<java.util.concurrent.ConcurrentNavigableMap<Long, Value>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Object[] getUntypedArray(final String key) {
                return (Object[]) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<Object> getUntypedList(final String key) {
                return (List<Object>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Status getStatus(final String key) {
                return (Status) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Object getAny(final String key) {
                return results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<Value> getValues(final String key) {
                return (List<Value>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Set<Long> getLongSet(final String key) {
                return (Set<Long>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Map<String, Long> getCounts(final String key) {
                return (Map<String, Long>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default SortedMap<Long, Value> getSortedValues(final String key) {
                return (SortedMap<Long, Value>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<java.sql.Timestamp> getTimestamps(final String key) {
                return (List<java.sql.Timestamp>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default java.util.EnumSet<Status> getStatusSet(final String key) {
                return (java.util.EnumSet<Status>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default SortedSet<Long> getSortedLongs(final String key) {
                return (SortedSet<Long>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Map<String, Long> getEmptyCounts(final String key) {
                return (Map<String, Long>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Op getOp(final String key) {
                return (Op) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default java.util.Queue<String> getQueue(final String key) {
                return (java.util.Queue<String>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default com.landawn.abacus.util.u.Optional<Object> getHeldOptional(final String key) {
                return com.landawn.abacus.util.u.Optional.ofNullable(results.get(key));
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default com.landawn.abacus.util.u.Nullable<Object> getHeldNullable(final String key) {
                return com.landawn.abacus.util.u.Nullable.of(results.get(key));
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<u.Nullable<String>> getNullableRows(final String key) {
                return (List<u.Nullable<String>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<java.util.Optional<java.util.Optional<String>>> getNestedJdkOptionals(final String key) {
                return (List<java.util.Optional<java.util.Optional<String>>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Map<String, u.Optional<u.Optional<Value>>> getNestedOptionals(final String key) {
                return (Map<String, u.Optional<u.Optional<Value>>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<java.util.Optional<Object>> getObjectHolders(final String key) {
                return (List<java.util.Optional<Object>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default u.Nullable<?>[] getWildcardHolders(final String key) {
                return (u.Nullable<?>[]) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Map<String, u.Nullable<Value>> getNullableValues(final String key) {
                return (Map<String, u.Nullable<Value>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default java.util.Optional<java.util.EnumSet<Status>> getHeldStatusSet(final String key) {
                return java.util.Optional.ofNullable((java.util.EnumSet<Status>) results.get(key));
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default <T> java.util.Optional<T> getHeldJdkOptional(final String key) {
                return java.util.Optional.ofNullable((T) results.get(key));
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Map<Status, Long> getStatusCounts(final String key) {
                return (Map<Status, Long>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default java.util.EnumMap<Status, List<Value>> getStatusValues(final String key) {
                return (java.util.EnumMap<Status, List<Value>>) results.get(key);
            }
        }

        public enum Status {
            ACTIVE, INACTIVE
        }

        public enum Op {
            PLUS {
                @Override
                long apply(final long a, final long b) {
                    return a + b;
                }
            };

            abstract long apply(long a, long b);
        }

        public enum Kind {
            PLAIN, SPECIAL {
                @Override
                int weight() {
                    return 2;
                }
            };

            int weight() {
                return 1;
            }
        }

        @TestFactory
        List<DynamicTest> sortedChildrenRetainTheirOuterContainerFamilies() {
            return List.of(dynamicTest("ImmutableCollection", () -> {
                final ImmutableSortedMap<Long, Value> child = sortedChild();
                check("collection", ImmutableCollection.wrap(new ArrayList<>(List.of(child))), ImmutableCollection.class, true,
                        () -> dao.getCollection("collection"));
            }), dynamicTest("ImmutableSet", () -> {
                final ImmutableSortedMap<Long, Value> child = sortedChild();
                check("set", ImmutableSet.wrap(new LinkedHashSet<>(List.of(child))), ImmutableSet.class, true, () -> dao.getSet("set"));
            }), dynamicTest("ImmutableBiMap", () -> {
                final ImmutableSortedMap<Long, Value> child = sortedChild();
                check("biMap", ImmutableBiMap.of("child", child), ImmutableBiMap.class, true, () -> dao.getBiMap("biMap"));
                final ImmutableBiMap<String, ImmutableSortedMap<Long, Value>> copy = dao.getBiMap("biMap");
                assertEquals("child", copy.inverse().get(copy.get("child")));
            }), dynamicTest("ArrayList", () -> check("list", new ArrayList<>(List.of(sortedChild())), ArrayList.class, false, () -> dao.getList("list"))),
                    dynamicTest("LinkedHashMap", () -> {
                        final LinkedHashMap<String, ImmutableSortedMap<Long, Value>> source = new LinkedHashMap<>();
                        source.put("child", sortedChild());
                        check("map", source, LinkedHashMap.class, false, () -> dao.getMap("map"));
                    }));
        }

        @Test
        @SuppressWarnings("unchecked")
        void heterogeneousObjectValuesKeepJsonDefaultsAlongsideASortedChild() {
            final ImmutableSortedMap<Long, Value> child = sortedChild();
            results.put("objects", ImmutableMap.of("number", 1L, "text", "text", "child", child));
            dao.getObjects("objects");
            child.get(2L).name = "changed after write";
            final ImmutableMap<String, Object> copy = dao.getObjects("objects");
            assertEquals(Integer.class, copy.get("number").getClass());
            assertEquals(1, copy.get("number"));
            assertEquals("text", copy.get("text"));
            final ImmutableSortedMap<Long, Map<String, Object>> copiedChild = (ImmutableSortedMap<Long, Map<String, Object>>) copy.get("child");
            assertSame(child.comparator(), copiedChild.comparator());
            assertEquals("original", copiedChild.get(2L).get("name"));
            assertThrows(UnsupportedOperationException.class, copy::clear);
            copiedChild.get(2L).put("name", "changed after read");
            final ImmutableSortedMap<Long, Map<String, Object>> nextChild = (ImmutableSortedMap<Long, Map<String, Object>>) dao.getObjects("objects")
                    .get("child");
            assertEquals("original", nextChild.get(2L).get("name"));
        }

        @Test
        @SuppressWarnings("unchecked")
        void untypedRootsRebuildUniformPrivateContainerViewsFromTheirRuntimeShape() {
            // Every element shares a JDK view class without a default constructor. Naming that class as the inferred
            // element type fails the copy ("No default constructor found"); the views must be rebuilt as sorted copies.
            final java.util.TreeMap<Long, Value> reversed = new java.util.TreeMap<>(Comparator.reverseOrder());
            reversed.putAll(sortedChild());
            // putAll rather than the copy constructor, which would inherit the child's reverse comparator.
            final java.util.TreeMap<Long, Value> natural = new java.util.TreeMap<>();
            natural.putAll(sortedChild());

            results.put("unmodifiableArray",
                    new Object[] { java.util.Collections.unmodifiableSortedMap(reversed), java.util.Collections.unmodifiableSortedMap(natural) });
            dao.getUntypedArray("unmodifiableArray");
            final Object[] arrayCopy = dao.getUntypedArray("unmodifiableArray");
            assertSame(Object[].class, arrayCopy.getClass());
            final SortedMap<Long, Map<String, Object>> reversedCopy = (SortedMap<Long, Map<String, Object>>) arrayCopy[0];
            assertSame(reversed.comparator(), reversedCopy.comparator());
            assertEquals(List.of(2L, 1L), new ArrayList<>(reversedCopy.keySet()));
            assertEquals("original", reversedCopy.get(2L).get("name"));
            // The natural-order view carries no comparator, so it keeps the JSON default container of an Object slot.
            final Map<String, Map<String, Object>> naturalCopy = (Map<String, Map<String, Object>>) arrayCopy[1];
            assertEquals(List.of("1", "2"), new ArrayList<>(naturalCopy.keySet()));
            assertEquals("original", naturalCopy.get("2").get("name"));
            reversedCopy.get(2L).put("name", "changed after read");
            assertEquals("original", ((SortedMap<Long, Map<String, Object>>) dao.getUntypedArray("unmodifiableArray")[0]).get(2L).get("name"));

            results.put("descendingArray", new Object[] { natural.descendingMap(), new java.util.TreeMap<>(natural).descendingMap() });
            dao.getUntypedArray("descendingArray");
            final Object[] descendingCopy = dao.getUntypedArray("descendingArray");
            for (final Object element : descendingCopy) {
                final SortedMap<Long, Map<String, Object>> view = (SortedMap<Long, Map<String, Object>>) element;
                assertSame(natural.descendingMap().comparator(), view.comparator());
                assertEquals(List.of(2L, 1L), new ArrayList<>(view.keySet()));
            }
            assertNotSame(descendingCopy[0], descendingCopy[1]);

            results.put("factoryListArray", new Object[] { List.of(reversed), List.of(new java.util.TreeMap<>(reversed)) });
            dao.getUntypedArray("factoryListArray");
            for (final Object element : dao.getUntypedArray("factoryListArray")) {
                final List<SortedMap<Long, Map<String, Object>>> list = (List<SortedMap<Long, Map<String, Object>>>) element;
                assertEquals(1, list.size());
                assertSame(reversed.comparator(), list.get(0).comparator());
                assertEquals(List.of(2L, 1L), new ArrayList<>(list.get(0).keySet()));
            }

            results.put("unmodifiableList",
                    new ArrayList<>(List.of(java.util.Collections.unmodifiableSortedMap(reversed), java.util.Collections.unmodifiableSortedMap(natural))));
            dao.getUntypedList("unmodifiableList");
            final List<Object> listCopy = dao.getUntypedList("unmodifiableList");
            assertEquals(2, listCopy.size());
            final SortedMap<Long, Map<String, Object>> listElement = (SortedMap<Long, Map<String, Object>>) listCopy.get(0);
            assertSame(reversed.comparator(), listElement.comparator());
            assertEquals(List.of(2L, 1L), new ArrayList<>(listElement.keySet()));
            assertEquals("original", ((Map<String, Map<String, Object>>) listCopy.get(1)).get("2").get("name"));
        }

        @Test
        void untypedRootsRebuildUniformContainersTheParserCannotConstructFromTheirRuntimeShape() {
            // Collections.emptyList()/emptyMap()/emptySet() have a private no-argument constructor in java.base.
            // The parser also rejects anonymous containers. Naming such a class as the inferred element type failed
            // the copy, and so the call, after the method had returned its result.
            results.put("emptyLists", new ArrayList<>(List.of(java.util.Collections.emptyList(), java.util.Collections.emptyList())));
            assertEquals(List.of(List.of(), List.of()), dao.getUntypedList("emptyLists"));
            results.put("emptyLists", new ArrayList<>());
            assertEquals(List.of(List.of(), List.of()), dao.getUntypedList("emptyLists"), "served from the cache");

            results.put("emptyMaps", new ArrayList<>(List.of(java.util.Collections.emptyMap(), java.util.Collections.emptyMap())));
            assertEquals(List.of(Map.of(), Map.of()), dao.getUntypedList("emptyMaps"));
            assertEquals(List.of(Map.of(), Map.of()), dao.getUntypedList("emptyMaps"));

            // A plain ImmutableMap root is copied as a tree, which infers its value type from the values the same way.
            // The first call returns the method's own result (empty sets); the cached copy reads them back as untyped lists.
            results.put("emptySets", ImmutableMap.of("a", java.util.Collections.emptySet(), "b", java.util.Collections.emptySet()));
            assertEquals(Map.of("a", Set.of(), "b", Set.of()), new LinkedHashMap<>(dao.getObjects("emptySets")));
            assertEquals(Map.of("a", List.of(), "b", List.of()), new LinkedHashMap<>(dao.getObjects("emptySets")));

            // The cached copy reads the untyped numbers back as JSON's default Integer.
            results.put("anonymousLists", new ArrayList<>(List.of(anonymousList(), anonymousList())));
            assertEquals(List.of(List.of(1L), List.of(1L)), dao.getUntypedList("anonymousLists"));
            assertEquals(List.of(List.of(1), List.of(1)), dao.getUntypedList("anonymousLists"));
        }

        @Test
        void rootEnumIsServedFromTheCache() {
            // The parser writes a root enum quoted but read it back with its quotes ("No enum constant ...\"ACTIVE\""), which
            // failed every call of the method after it had returned its result.
            results.put("status", Status.ACTIVE);
            assertSame(Status.ACTIVE, dao.getStatus("status"));
            results.put("status", null);
            assertSame(Status.ACTIVE, dao.getStatus("status"), "served from the cache");

            results.put("anyStatus", Status.INACTIVE);
            assertSame(Status.INACTIVE, dao.getAny("anyStatus"));
            results.put("anyStatus", null);
            assertSame(Status.INACTIVE, dao.getAny("anyStatus"), "served from the cache");
        }

        @Test
        void rootsTheParserCannotConstructAreRebuiltAsDefaultContainersOfTheirKind() {
            // List.of, Stream.toList(), Arrays.asList, Collections.unmodifiable* and EnumSet classes have no constructor the parser can
            // call: naming them as the class of the copy failed every call of the method after it had returned its result.
            final List<Supplier<List<Value>>> lists = List.of(() -> List.of(new Value(1, "a"), new Value(2, "b")),
                    () -> java.util.stream.Stream.of(new Value(1, "a"), new Value(2, "b")).toList(),
                    () -> java.util.Arrays.asList(new Value(1, "a"), new Value(2, "b")),
                    () -> java.util.Collections.unmodifiableList(new ArrayList<>(List.of(new Value(1, "a"), new Value(2, "b")))));

            for (int i = 0; i < lists.size(); i++) {
                final String key = "list" + i;
                final List<Value> source = lists.get(i).get();
                results.put(key, source);
                assertSame(source, dao.getValues(key));
                results.put(key, null);
                final List<Value> copy = dao.getValues(key);
                assertSame(ArrayList.class, copy.getClass(), key);
                assertEquals(List.of(1L, 2L), copy.stream().map(Value::getId).toList(), key);
                assertEquals("b", copy.get(1).getName(), key);
            }

            results.put("set", java.util.Collections.unmodifiableSet(new LinkedHashSet<>(List.of(3L, 1L, 2L))));
            dao.getLongSet("set");
            results.put("set", null);
            final Set<Long> setCopy = dao.getLongSet("set");
            assertSame(LinkedHashSet.class, setCopy.getClass());
            assertEquals(List.of(3L, 1L, 2L), new ArrayList<>(setCopy), "keeps the source's iteration order");

            results.put("enumSet", java.util.EnumSet.of(Status.INACTIVE));
            dao.getAny("enumSet");
            results.put("enumSet", null);
            assertEquals(new LinkedHashSet<>(List.of(Status.INACTIVE)), dao.getAny("enumSet"));

            final Map<String, Long> counts = new LinkedHashMap<>();
            counts.put("z", 1L);
            counts.put("a", 2L);
            results.put("map", java.util.Collections.unmodifiableMap(counts));
            dao.getCounts("map");
            results.put("map", null);
            final Map<String, Long> mapCopy = dao.getCounts("map");
            assertSame(LinkedHashMap.class, mapCopy.getClass());
            assertEquals(List.of("z", "a"), new ArrayList<>(mapCopy.keySet()));
            assertEquals(2L, mapCopy.get("a"));

            results.put("mapOf", Map.of("k", 5L));
            dao.getCounts("mapOf");
            results.put("mapOf", null);
            assertEquals(Map.of("k", 5L), dao.getCounts("mapOf"));

            // Copied as a tree (a comparator, a Timestamp): the root container class is chosen the same way.
            final java.util.TreeMap<Long, Value> reversed = new java.util.TreeMap<>(Comparator.reverseOrder());
            reversed.put(1L, new Value(1, "a"));
            reversed.put(2L, new Value(2, "b"));
            results.put("sorted", java.util.Collections.unmodifiableSortedMap(reversed));
            dao.getSortedValues("sorted");
            results.put("sorted", null);
            final SortedMap<Long, Value> sortedCopy = dao.getSortedValues("sorted");
            assertSame(java.util.TreeMap.class, sortedCopy.getClass());
            assertSame(reversed.comparator(), sortedCopy.comparator());
            assertEquals(List.of(2L, 1L), new ArrayList<>(sortedCopy.keySet()));
            assertEquals("b", sortedCopy.get(2L).getName());

            final java.sql.Timestamp timestamp = new java.sql.Timestamp(123456789000L);
            timestamp.setNanos(123456789);
            results.put("timestamps", List.of(timestamp));
            dao.getTimestamps("timestamps");
            results.put("timestamps", null);
            final List<java.sql.Timestamp> timestampsCopy = dao.getTimestamps("timestamps");
            assertSame(ArrayList.class, timestampsCopy.getClass());
            assertEquals(List.of(timestamp), timestampsCopy);
            assertNotSame(timestamp, timestampsCopy.get(0));

            // An EnumSet is copied as an EnumSet (its elements are constants): rebuilt through JSON, a declared EnumSet failed
            // every call of the method, as no default container fits it and its runtime class has no constructor to call.
            final java.util.EnumSet<Status> statusSet = java.util.EnumSet.of(Status.ACTIVE);
            results.put("statusSet", statusSet);
            assertSame(statusSet, dao.getStatusSet("statusSet"));
            results.put("statusSet", null);
            final java.util.EnumSet<Status> statusSetCopy = dao.getStatusSet("statusSet");
            assertNotSame(statusSet, statusSetCopy);
            assertEquals(java.util.EnumSet.of(Status.ACTIVE), statusSetCopy);
            statusSetCopy.add(Status.INACTIVE);
            statusSet.clear();
            assertEquals(java.util.EnumSet.of(Status.ACTIVE), dao.getStatusSet("statusSet"), "the cached copy is isolated");

            final java.util.EnumSet<Status> heldStatusSet = java.util.EnumSet.of(Status.INACTIVE);
            results.put("heldStatusSet", heldStatusSet);
            dao.getHeldStatusSet("heldStatusSet");
            results.put("heldStatusSet", null);
            final java.util.EnumSet<Status> heldStatusSetCopy = dao.getHeldStatusSet("heldStatusSet").get();
            assertNotSame(heldStatusSet, heldStatusSetCopy);
            assertEquals(java.util.EnumSet.of(Status.INACTIVE), heldStatusSetCopy);
            heldStatusSetCopy.clear();
            assertEquals(java.util.EnumSet.of(Status.INACTIVE), dao.getHeldStatusSet("heldStatusSet").get(), "the cached copy is isolated");

            // A return type that does not accept the first default container of the result's kind rebuilds a default
            // container that fits. A LIFO queue keeps its wrapper so its poll order is not changed.
            results.put("lifoQueue", java.util.Collections.asLifoQueue(new java.util.ArrayDeque<>(List.of("a"))));
            dao.getQueue("lifoQueue");
            results.put("lifoQueue", null);
            final java.util.Queue<String> lifoQueueCopy = dao.getQueue("lifoQueue");
            assertEquals("java.util.Collections$AsLIFOQueue", lifoQueueCopy.getClass().getName());
            assertEquals(List.of("a"), new ArrayList<>(lifoQueueCopy));
        }

        @Test
        void nonPublicSortedSetRootsAreRebuiltAsTreeSetsKeepingTheirOrdering() {
            final java.util.TreeSet<Long> natural = new java.util.TreeSet<>(List.of(3L, 1L, 2L));
            final java.util.TreeSet<Long> reversed = new java.util.TreeSet<>(Comparator.reverseOrder());
            reversed.addAll(List.of(3L, 1L, 2L));
            final java.util.TreeMap<Long, String> map = new java.util.TreeMap<>();
            map.put(2L, "b");
            map.put(1L, "a");
            final Map<String, SortedSet<Long>> views = new LinkedHashMap<>();
            views.put("unmodifiableNatural", java.util.Collections.unmodifiableSortedSet(natural));
            views.put("unmodifiableReversed", java.util.Collections.unmodifiableSortedSet(reversed));
            views.put("keySet", (SortedSet<Long>) map.keySet());
            views.put("descendingKeySet", map.descendingKeySet());
            views.put("navigableKeySetDescending", map.navigableKeySet().descendingSet());

            for (final Map.Entry<String, SortedSet<Long>> e : views.entrySet()) {
                final String key = "sortedRoot." + e.getKey();
                final SortedSet<Long> source = e.getValue();
                final List<Long> expectedOrder = new ArrayList<>(source);
                results.put(key, source);
                assertSame(source, dao.getSortedLongs(key), key);
                results.put(key, null);
                final SortedSet<Long> copy = dao.getSortedLongs(key);
                assertSame(java.util.TreeSet.class, copy.getClass(), key);
                assertEquals(expectedOrder, new ArrayList<>(copy), key);
                if (source.comparator() == null) {
                    assertEquals(null, copy.comparator(), key);
                }
                copy.add(99L);
                assertEquals(expectedOrder, new ArrayList<>(dao.getSortedLongs(key)), key + ": the cached copy is isolated");
            }
        }

        @Test
        void privateJdkEmptySetUsesTheDefaultContainer() {
            final Set<Long> source = java.util.Collections.emptySet();
            results.put("emptySet", source);
            assertSame(source, dao.getLongSet("emptySet"));
            results.put("emptySet", null);

            final Set<Long> copy = dao.getLongSet("emptySet");
            assertSame(LinkedHashSet.class, copy.getClass());
            copy.add(5L);
            assertEquals(Set.of(), dao.getLongSet("emptySet"));
        }

        @Test
        void privateJdkEmptySortedContainersUseMutableIsolatedCopies() {
            for (final boolean navigable : new boolean[] { false, true }) {
                final String setKey = navigable ? "emptyNavigableSet" : "emptySortedSet";
                final SortedSet<Long> set = navigable ? Collections.emptyNavigableSet() : Collections.emptySortedSet();
                results.put(setKey, set);
                assertSame(set, dao.getSortedLongs(setKey));
                results.remove(setKey);
                final SortedSet<Long> setCopy = dao.getSortedLongs(setKey);
                setCopy.add(2L);
                setCopy.add(1L);
                assertEquals(List.of(1L, 2L), new ArrayList<>(setCopy), setKey);
                assertTrue(dao.getSortedLongs(setKey).isEmpty(), setKey);

                final String mapKey = navigable ? "emptyNavigableMap" : "emptySortedMap";
                final SortedMap<Long, Value> map = navigable ? Collections.emptyNavigableMap() : Collections.emptySortedMap();
                results.put(mapKey, map);
                assertSame(map, dao.getSortedValues(mapKey));
                results.remove(mapKey);
                final SortedMap<Long, Value> mapCopy = dao.getSortedValues(mapKey);
                mapCopy.put(2L, new Value(2, "two"));
                mapCopy.put(1L, new Value(1, "one"));
                assertEquals(List.of(1L, 2L), new ArrayList<>(mapCopy.keySet()), mapKey);
                assertTrue(dao.getSortedValues(mapKey).isEmpty(), mapKey);
            }
        }

        // Opening java.util makes the JDK's private empty-container constructors accessible. Verify
        // in a second JVM that this does not change the mutability of a cached copy.
        @Test
        void privateJdkEmptyContainersUseTheSameFallbackWhenJavaUtilIsOpen(@TempDir final Path directory) throws Exception {
            final Path output = directory.resolve("probe.log");
            final String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
            final Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", executable).toString(), "-Xmx256m", "-XX:+UseSerialGC",
                    "--add-opens", "java.base/java.util=ALL-UNNAMED", "--add-opens", "java.base/java.lang=ALL-UNNAMED", "-cp",
                    System.getProperty("java.class.path"), OpenJavaUtilProbe.class.getName()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
            try {
                assertTrue(process.waitFor(120, TimeUnit.SECONDS), "The probe did not finish");
                assertEquals(0, process.exitValue(), () -> readOutput(output));
                assertTrue(readOutput(output).contains(OpenJavaUtilProbe.PASSED), () -> readOutput(output));
            } finally {
                process.destroyForcibly().waitFor();
            }
        }

        private static String readOutput(final Path output) {
            try {
                return Files.readString(output);
            } catch (final java.io.IOException e) {
                return e.toString();
            }
        }

        public static final class OpenJavaUtilProbe {
            static final String PASSED = "OPEN JAVA.UTIL PASSED";

            public static void main(final String[] args) {
                assertTrue(List.class.getModule().isOpen("java.util", OpenJavaUtilProbe.class.getModule()));
                setUp();
                try {
                    final OuterContainers test = new DaoCacheJsonContainerSerializationTest().new OuterContainers();
                    test.privateJdkEmptySetUsesTheDefaultContainer();
                    test.privateJdkEmptySortedContainersUseMutableIsolatedCopies();
                    test.factoryAndEmptyRootsAreRebuiltAsDefaultContainers();
                    test.untypedRootsRebuildUniformContainersTheParserCannotConstructFromTheirRuntimeShape();
                } finally {
                    tearDown();
                }
                System.out.println(PASSED);
            }
        }

        @Test
        void factoryAndEmptyRootsAreRebuiltAsDefaultContainers() {
            final Set<Long> setOf = Set.of(5L, 6L, 7L);
            results.put("setOf", setOf);
            dao.getLongSet("setOf");
            results.put("setOf", null);
            final Set<Long> setOfCopy = dao.getLongSet("setOf");
            assertSame(LinkedHashSet.class, setOfCopy.getClass());
            assertEquals(new ArrayList<>(setOf), new ArrayList<>(setOfCopy), "keeps the source's iteration order");

            results.put("emptyList", java.util.Collections.emptyList());
            dao.getValues("emptyList");
            results.put("emptyList", null);
            final List<Value> emptyListCopy = dao.getValues("emptyList");
            assertEquals(List.of(), emptyListCopy);
            emptyListCopy.add(new Value(1, "added"));
            assertEquals(List.of(), dao.getValues("emptyList"));

            results.put("emptyMap", java.util.Collections.emptyMap());
            dao.getEmptyCounts("emptyMap");
            results.put("emptyMap", null);
            final Map<String, Long> emptyMapCopy = dao.getEmptyCounts("emptyMap");
            assertEquals(Map.of(), emptyMapCopy);
            emptyMapCopy.put("added", 1L);
            assertEquals(Map.of(), dao.getEmptyCounts("emptyMap"));
        }

        @Test
        void rootEnumConstantWithABodyIsServedFromTheCache() {
            // The constant's class is an anonymous subclass of the enum.
            results.put("op", Op.PLUS);
            assertSame(Op.PLUS, dao.getOp("op"));
            results.put("op", null);
            assertSame(Op.PLUS, dao.getOp("op"), "served from the cache");
            assertEquals(3L, dao.getOp("op").apply(1, 2));

            results.put("anyOp", Op.PLUS);
            assertSame(Op.PLUS, dao.getAny("anyOp"));
            results.put("anyOp", null);
            assertSame(Op.PLUS, dao.getAny("anyOp"), "served from the cache");
        }

        // The class of a constant with a body is an anonymous subclass of its enum: an untyped container holding it and another
        // constant of the enum had no common element class, so the cached copy read the constants back as Strings. (For an enum
        // the library's class loader cannot see, see DaoCacheJsonChildLoaderEnumTest.)
        @Test
        void enumConstantsWithABodyInUnresolvedPositionsAreServedFromTheCache() {
            final Map<String, java.util.function.Function<String, Object>> getters = new LinkedHashMap<>();
            getters.put("u.Optional", k -> dao.getHeldOptional(k).get());
            getters.put("u.Nullable", k -> dao.getHeldNullable(k).get());
            getters.put("java.util.Optional", k -> dao.getHeldJdkOptional(k).get());

            for (final Map.Entry<String, java.util.function.Function<String, Object>> getter : getters.entrySet()) {
                final String key = "heldOp." + getter.getKey();
                results.put(key, Op.PLUS);
                assertSame(Op.PLUS, getter.getValue().apply(key), key);
                results.put(key, null);
                assertSame(Op.PLUS, getter.getValue().apply(key), key + ": served from the cache");
            }

            results.put("opList", new ArrayList<>(List.of(Op.PLUS, Op.PLUS)));
            dao.getUntypedList("opList");
            results.put("opList", null);
            assertEquals(List.of(Op.PLUS, Op.PLUS), dao.getUntypedList("opList"));

            final LinkedHashMap<Op, Op> ops = new LinkedHashMap<>();
            ops.put(Op.PLUS, Op.PLUS);
            results.put("opMap", ops);
            dao.getAny("opMap");
            results.put("opMap", null);
            final Map<?, ?> opMapCopy = (Map<?, ?>) dao.getAny("opMap");
            assertNotSame(ops, opMapCopy);
            assertSame(Op.PLUS, opMapCopy.keySet().iterator().next());
            assertSame(Op.PLUS, opMapCopy.get(Op.PLUS));

            // Mixed with a constant without a body of the same enum: the elements still share the enum's type.
            results.put("mixedEnumList", new ArrayList<>(List.of(Kind.SPECIAL, Kind.PLAIN)));
            dao.getUntypedList("mixedEnumList");
            results.put("mixedEnumList", null);
            assertEquals(List.of(Kind.SPECIAL, Kind.PLAIN), dao.getUntypedList("mixedEnumList"));
        }

        // EnumMap is public but has no no-argument constructor: naming it as the class of the copy failed every call of a method
        // returning one. It is copied as an EnumMap with deep-copied values.
        @Test
        void enumMapsAreCopiedAsEnumMapsWithDeepCopiedValues() {
            final java.util.EnumMap<Status, Long> counts = new java.util.EnumMap<>(Status.class);
            counts.put(Status.INACTIVE, 2L);
            counts.put(Status.ACTIVE, 1L);
            results.put("enumMap", counts);
            assertSame(counts, dao.getStatusCounts("enumMap"));
            results.put("enumMap", null);
            final Map<Status, Long> copy = dao.getStatusCounts("enumMap");
            assertSame(java.util.EnumMap.class, copy.getClass());
            assertNotSame(counts, copy);
            assertEquals(counts, copy);
            assertSame(Long.class, copy.get(Status.ACTIVE).getClass());
            copy.clear();
            assertEquals(counts, dao.getStatusCounts("enumMap"), "the cached copy is isolated");

            final java.util.EnumMap<Status, List<Value>> values = new java.util.EnumMap<>(Status.class);
            values.put(Status.ACTIVE, new ArrayList<>(List.of(new Value(1, "a"))));
            results.put("enumMapValues", values);
            dao.getStatusValues("enumMapValues");
            results.put("enumMapValues", null);
            final java.util.EnumMap<Status, List<Value>> valuesCopy = dao.getStatusValues("enumMapValues");
            assertNotSame(values.get(Status.ACTIVE), valuesCopy.get(Status.ACTIVE));
            assertNotSame(values.get(Status.ACTIVE).get(0), valuesCopy.get(Status.ACTIVE).get(0));
            assertEquals(1L, valuesCopy.get(Status.ACTIVE).get(0).getId());
            assertEquals("a", valuesCopy.get(Status.ACTIVE).get(0).getName());
            valuesCopy.get(Status.ACTIVE).get(0).setName("changed");
            valuesCopy.get(Status.ACTIVE).add(new Value(2, "added"));
            final List<Value> cachedValues = dao.getStatusValues("enumMapValues").get(Status.ACTIVE);
            assertEquals(1, cachedValues.size(), "the cached copy is isolated");
            assertEquals("a", cachedValues.get(0).getName(), "the cached copy is isolated");

            // An empty EnumMap keeps its key type.
            results.put("emptyEnumMap", new java.util.EnumMap<Status, Long>(Status.class));
            dao.getStatusCounts("emptyEnumMap");
            results.put("emptyEnumMap", null);
            final Map<Status, Long> emptyCopy = dao.getStatusCounts("emptyEnumMap");
            assertSame(java.util.EnumMap.class, emptyCopy.getClass());
            emptyCopy.put(Status.ACTIVE, 1L);
            assertEquals(Map.of(), dao.getStatusCounts("emptyEnumMap"), "the cached copy is isolated");

            // Untyped (Object) and held by a holder of an unresolved type: the values are typed by their runtime class.
            final java.util.EnumMap<Status, Long> held = new java.util.EnumMap<>(counts);
            results.put("anyEnumMap", held);
            dao.getAny("anyEnumMap");
            results.put("anyEnumMap", null);
            final Object anyCopy = dao.getAny("anyEnumMap");
            assertSame(java.util.EnumMap.class, anyCopy.getClass());
            assertEquals(held, anyCopy);

            results.put("heldEnumMap", held);
            dao.getHeldOptional("heldEnumMap");
            results.put("heldEnumMap", null);
            final Object heldCopy = dao.getHeldOptional("heldEnumMap").get();
            assertSame(java.util.EnumMap.class, heldCopy.getClass());
            assertNotSame(held, heldCopy);
            assertEquals(held, heldCopy);
        }

        // A public container class without a no-argument constructor (ConcurrentHashMap.KeySetView) was named as the class of the
        // copy, which failed every call: it is rebuilt as the default container of its kind, as a non-public one is.
        @Test
        void publicRootsWithoutANoArgumentConstructorAreRebuiltAsDefaultContainers() {
            final Set<Long> keySet = java.util.concurrent.ConcurrentHashMap.newKeySet();
            keySet.add(7L);
            results.put("keySetView", keySet);
            assertSame(keySet, dao.getLongSet("keySetView"));
            results.put("keySetView", null);
            final Set<Long> copy = dao.getLongSet("keySetView");
            assertSame(LinkedHashSet.class, copy.getClass());
            assertEquals(Set.of(7L), copy);
        }

        @Test
        void nullableRowsDistinguishNoRowFromSqlNullOnCacheHits() {
            final List<u.Nullable<String>> rows = List.of(u.Nullable.empty(), u.Nullable.of(null), u.Nullable.of("value"));
            results.put("rows", rows);
            assertSame(rows, dao.getNullableRows("rows"));
            results.remove("rows");
            final List<u.Nullable<String>> cached = dao.getNullableRows("rows");
            assertNotSame(rows, cached);
            assertEquals(rows, cached);
            assertFalse(cached.get(0).isPresent());
            assertNull(cached.get(1).get());
        }

        @Test
        void nestedJdkOptionalsPreserveWhichLayerWasEmpty() {
            final List<java.util.Optional<java.util.Optional<String>>> source = List.of(java.util.Optional.empty(),
                    java.util.Optional.of(java.util.Optional.empty()), java.util.Optional.of(java.util.Optional.of("value")));
            results.put("nestedJdk", source);
            assertSame(source, dao.getNestedJdkOptionals("nestedJdk"));
            results.remove("nestedJdk");
            assertEquals(source, dao.getNestedJdkOptionals("nestedJdk"));
        }

        @Test
        void nestedOptionalsKeepTheirPresenceAndCopyMutableContents() {
            final Value value = new Value(1, "before");
            final Map<String, u.Optional<u.Optional<Value>>> source = Map.of("absent", u.Optional.empty(), "empty", u.Optional.of(u.Optional.empty()),
                    "present", u.Optional.of(u.Optional.of(value)));
            results.put("nestedOptionalValues", source);
            assertSame(source, dao.getNestedOptionals("nestedOptionalValues"));
            results.remove("nestedOptionalValues");
            value.setName("changed");
            final var cached = dao.getNestedOptionals("nestedOptionalValues");
            assertEquals(u.Optional.empty(), cached.get("absent"));
            assertEquals(u.Optional.empty(), cached.get("empty").get());
            assertEquals("before", cached.get("present").get().get().getName());
        }

        @Test
        void untypedResultsKeepEmptyPresentNullAndNestedWrappersDistinct() {
            final List<?> source = List.of(u.Nullable.empty(), u.Nullable.of(null), u.Nullable.of(u.Nullable.empty()), u.Nullable.of("present"),
                    java.util.Optional.empty(), u.Optional.empty(), "plain");
            results.put("mixedWrappers", source);
            assertSame(source, dao.getAny("mixedWrappers"));
            results.remove("mixedWrappers");
            assertEquals(source, dao.getAny("mixedWrappers"));
        }

        @Test
        void nestedObjectHoldersKeepSetSemanticsAndOrderedMapViews() {
            final Map<String, Integer> row = new LinkedHashMap<>();
            row.put("c", 3);
            row.put("b", 2);
            row.put("a", 1);
            final List<java.util.Optional<Object>> source = List.of(java.util.Optional.of(Set.of(1, 2)),
                    java.util.Optional.of(java.util.Collections.unmodifiableMap(row)));
            results.put("objectHolders", source);
            assertSame(source, dao.getObjectHolders("objectHolders"));
            results.remove("objectHolders");
            row.clear();

            for (int i = 0; i < 2; i++) {
                final List<java.util.Optional<Object>> copy = dao.getObjectHolders("objectHolders");
                final Object set = copy.get(0).orElseThrow();
                assertSame(LinkedHashSet.class, set.getClass());
                assertEquals(Set.of(1, 2), set);
                ((Set<?>) set).clear();
                final Map<?, ?> map = (Map<?, ?>) copy.get(1).orElseThrow();
                assertSame(LinkedHashMap.class, map.getClass());
                assertEquals(List.of("c", "b", "a"), List.copyOf(map.keySet()));
                map.clear();
            }
        }

        @Test
        void wildcardHolderArraysKeepSetsEvenWhenTheirElementsNeedIndividualCopies() {
            final Set<u.Nullable<String>> set = Set.of(u.Nullable.empty(), u.Nullable.of(null), u.Nullable.of("present"));
            final u.Nullable<?>[] source = { u.Nullable.of(set), u.Nullable.of(u.Optional.of(Set.of("nested"))) };
            results.put("wildcardHolders", source);
            assertSame(source, dao.getWildcardHolders("wildcardHolders"));
            results.remove("wildcardHolders");

            final u.Nullable<?>[] copy = dao.getWildcardHolders("wildcardHolders");
            assertNotSame(source, copy);
            assertSame(LinkedHashSet.class, copy[0].get().getClass());
            assertEquals(set, copy[0].get());
            assertEquals(u.Optional.of(Set.of("nested")), copy[1].get());
        }

        @Test
        void nullableMapValuesPreserveSqlNullAndIsolateTheOtherEntries() {
            final Value value = new Value(1, "before");
            results.put("nullableMap", Map.of("null", u.Nullable.of(null), "present", u.Nullable.of(value), "missing", u.Nullable.empty()));
            dao.getNullableValues("nullableMap");
            results.remove("nullableMap");
            value.setName("after");

            final Map<String, u.Nullable<Value>> cached = dao.getNullableValues("nullableMap");
            assertFalse(cached.get("missing").isPresent());
            assertNull(cached.get("null").get());
            assertEquals("before", cached.get("present").get().getName());
            cached.get("present").get().setName("changed again");
            assertEquals("before", dao.getNullableValues("nullableMap").get("present").get().getName());
        }

        @Test
        void heldNonPublicContainersOfAnUnresolvedTypeAreRebuiltAsDefaultContainers() {
            final java.util.TreeSet<Long> reversed = new java.util.TreeSet<>(Comparator.reverseOrder());
            reversed.addAll(List.of(1L, 2L));
            final Map<String, Object> held = new LinkedHashMap<>();
            held.put("listOf", List.of(1, 2));
            held.put("arraysAsList", java.util.Arrays.asList(1, 2));
            held.put("unmodifiableList", java.util.Collections.unmodifiableList(new ArrayList<>(List.of(1, 2))));
            held.put("setOf", Set.of(1));
            held.put("unmodifiableSortedSet", java.util.Collections.unmodifiableSortedSet(reversed));
            held.put("mapOf", Map.of("k", 1));
            held.put("unmodifiableMap", java.util.Collections.unmodifiableMap(new LinkedHashMap<>(Map.of("k", 1))));
            final Map<String, java.util.function.Function<String, Object>> getters = new LinkedHashMap<>();
            getters.put("u.Optional", k -> dao.getHeldOptional(k).get());
            getters.put("u.Nullable", k -> dao.getHeldNullable(k).get());
            getters.put("java.util.Optional", k -> dao.getHeldJdkOptional(k).get());

            for (final Map.Entry<String, java.util.function.Function<String, Object>> getter : getters.entrySet()) {
                for (final Map.Entry<String, Object> e : held.entrySet()) {
                    final String key = "held." + getter.getKey() + "." + e.getKey();
                    final Object source = e.getValue();
                    results.put(key, source);
                    // The first call caches the result: its copy is returned only on a later call.
                    getter.getValue().apply(key);
                    final Object copy = getter.getValue().apply(key);
                    assertNotSame(source, copy, key);
                    assertEquals(source, copy, key);

                    if (source instanceof SortedSet<?> sortedSet) {
                        assertSame(java.util.TreeSet.class, copy.getClass(), key);
                        assertEquals(new ArrayList<>(sortedSet), new ArrayList<>((Set<?>) copy), key);
                    } else {
                        assertSame(source instanceof List ? ArrayList.class : source instanceof Set ? LinkedHashSet.class : LinkedHashMap.class,
                                copy.getClass(), key);
                    }

                    if (copy instanceof Map<?, ?> map) {
                        map.clear();
                    } else {
                        ((Collection<?>) copy).clear();
                    }

                    assertEquals(source, getter.getValue().apply(key), key + ": the cached copy is isolated");
                }
            }
        }

        @Test
        @SuppressWarnings("unchecked")
        void heldNaturallyOrderedContainersOfAnUnresolvedTypeKeepTheirElementAndKeyClasses() {
            // Read with the parser's untyped elements, the beans of a held TreeSet, sorted-map key set or PriorityQueue in
            // natural order came back as Maps, which are not Comparable: every call of the method failed
            // (ClassCastException). Longs came back as Integers, and Long keys as Strings, in another order.
            final Map<String, Supplier<Object>> held = new LinkedHashMap<>();
            held.put("treeSet", () -> new TreeSet<>(List.of(new OrderedValue(2, "b"), new OrderedValue(10, "a"))));
            held.put("unmodifiableSortedSet",
                    () -> java.util.Collections.unmodifiableSortedSet(new TreeSet<>(List.of(new OrderedValue(2, "b"), new OrderedValue(10, "a")))));
            held.put("skipListSet", () -> new java.util.concurrent.ConcurrentSkipListSet<>(List.of(new OrderedValue(2, "b"), new OrderedValue(10, "a"))));
            held.put("immutableSortedSet", () -> ImmutableSortedSet.wrap(new TreeSet<>(List.of(new OrderedValue(2, "b"), new OrderedValue(10, "a")))));
            held.put("priorityQueue", () -> new PriorityQueue<>(List.of(new OrderedValue(10, "a"), new OrderedValue(2, "b"))));
            held.put("priorityBlockingQueue", () -> new PriorityBlockingQueue<>(List.of(new OrderedValue(10, "a"), new OrderedValue(2, "b"))));
            final Map<String, java.util.function.Function<String, Object>> getters = new LinkedHashMap<>();
            getters.put("u.Optional", k -> dao.getHeldOptional(k).get());
            getters.put("u.Nullable", k -> dao.getHeldNullable(k).get());
            getters.put("java.util.Optional", k -> dao.getHeldJdkOptional(k).get());

            for (final Map.Entry<String, java.util.function.Function<String, Object>> getter : getters.entrySet()) {
                for (final Map.Entry<String, Supplier<Object>> e : held.entrySet()) {
                    final String key = "heldNatural." + getter.getKey() + "." + e.getKey();
                    final Object source = e.getValue().get();
                    results.put(key, source);
                    assertSame(source, getter.getValue().apply(key), key);
                    final Collection<OrderedValue> copy = (Collection<OrderedValue>) getter.getValue().apply(key);
                    assertNotSame(source, copy, key);
                    // The view's class cannot be constructed: it is rebuilt as the default sorted set.
                    assertSame("unmodifiableSortedSet".equals(e.getKey()) ? TreeSet.class : source.getClass(), copy.getClass(), key);

                    final List<OrderedValue> ordered = new ArrayList<>();
                    if (copy instanceof Queue<?> queue) {
                        while (!queue.isEmpty()) {
                            ordered.add((OrderedValue) queue.poll());
                        }
                    } else {
                        ordered.addAll(copy);
                    }

                    assertEquals(List.of(2L, 10L), ordered.stream().map(OrderedValue::getId).toList(), key);
                    assertEquals(List.of("b", "a"), ordered.stream().map(OrderedValue::getName).toList(), key);
                    ordered.get(0).setName("changed after read");
                    final Collection<OrderedValue> next = (Collection<OrderedValue>) getter.getValue().apply(key);
                    assertTrue(next.stream().noneMatch(it -> "changed after read".equals(it.getName())), key + ": the cached copy is isolated");
                }

                final String prefix = "heldNatural." + getter.getKey();
                final TreeMap<OrderedValue, String> byBean = new TreeMap<>();
                byBean.put(new OrderedValue(2, "b"), "two");
                byBean.put(new OrderedValue(10, "a"), "ten");
                results.put(prefix + ".beanKeys", byBean);
                getter.getValue().apply(prefix + ".beanKeys");
                final TreeMap<OrderedValue, String> beanKeysCopy = (TreeMap<OrderedValue, String>) getter.getValue().apply(prefix + ".beanKeys");
                assertEquals(List.of(2L, 10L), beanKeysCopy.keySet().stream().map(OrderedValue::getId).toList());
                assertEquals(List.of("two", "ten"), new ArrayList<>(beanKeysCopy.values()));

                final TreeSet<Long> longs = new TreeSet<>(List.of(2L, 10L));
                results.put(prefix + ".longs", longs);
                getter.getValue().apply(prefix + ".longs");
                assertEquals(longs, getter.getValue().apply(prefix + ".longs"));

                final TreeMap<Long, String> byLong = new TreeMap<>(Map.of(2L, "two", 10L, "ten"));
                results.put(prefix + ".longKeys", byLong);
                getter.getValue().apply(prefix + ".longKeys");
                final TreeMap<Long, String> longKeysCopy = (TreeMap<Long, String>) getter.getValue().apply(prefix + ".longKeys");
                assertNotSame(byLong, longKeysCopy);
                assertEquals(byLong, longKeysCopy);
                assertEquals(List.of(2L, 10L), new ArrayList<>(longKeysCopy.keySet()));
            }
        }

        public static class OrderedValue extends Value implements Comparable<OrderedValue> {
            public OrderedValue() {
            }

            OrderedValue(final long id, final String name) {
                super(id, name);
            }

            @Override
            public int compareTo(final OrderedValue other) {
                return Long.compare(getId(), other.getId());
            }
        }

        @SuppressWarnings("serial")
        private static List<Long> anonymousList() {
            // Declared in a static context: the anonymous class has a no-argument constructor.
            return new ArrayList<>() {
                {
                    add(1L);
                }
            };
        }

        @Test
        void ordinaryMapKeysRetainTheirQuotedJsonContextAlongsideASortedChild() {
            final LinkedHashMap<Object, Object> entries = new LinkedHashMap<>();
            entries.put(1L, "number");
            entries.put(null, "null key");
            entries.put(true, "boolean");
            entries.put("child", new ArrayList<>());
            results.put("keyControl", ImmutableMap.wrap(new LinkedHashMap<>(entries)));
            dao.getUntypedKeys("keyControl");
            final ImmutableMap<Object, Object> control = dao.getUntypedKeys("keyControl");
            assertEquals("number", control.get("1"));
            // A null key stays null (it used to come back as the String "null", which could also collide with a real "null"
            // key); the other Object-typed scalar keys keep JSON's quoted-key defaults.
            assertEquals("null key", control.get(null));
            assertFalse(control.containsKey("null"));
            assertEquals("boolean", control.get("true"));

            entries.put("child", sortedChild());
            results.put("sortedKeys", ImmutableMap.wrap(entries));
            dao.getUntypedKeys("sortedKeys");
            final ImmutableMap<Object, Object> copy = dao.getUntypedKeys("sortedKeys");
            assertEquals(control.keySet(), copy.keySet());
            assertEquals("number", copy.get("1"));
            assertEquals("null key", copy.get(null));
            assertEquals("boolean", copy.get("true"));
        }

        @Test
        void declaredSortedMapChildrenAcceptUnmodifiableAndRangeViews() {
            final java.util.TreeMap<Long, Value> backing = new java.util.TreeMap<>(Comparator.reverseOrder());
            backing.putAll(sortedChild());
            final List<SortedMap<Long, Value>> views = List.of(java.util.Collections.unmodifiableSortedMap(backing),
                    java.util.Collections.unmodifiableNavigableMap(backing), backing.subMap(2L, true, 1L, true));
            for (int i = 0; i < views.size(); i++) {
                final String key = "mapView" + i;
                results.put(key, ImmutableCollection.wrap(new ArrayList<>(List.of(views.get(i)))));
                dao.getMapViews(key);
                final SortedMap<Long, Value> copy = dao.getMapViews(key).iterator().next();
                assertSame(backing.comparator(), copy.comparator());
                assertEquals(List.of(2L, 1L), new ArrayList<>(copy.keySet()));
                assertNotSame(backing.get(2L), copy.get(2L));
                copy.get(2L).name = "changed";
                assertEquals("original", dao.getMapViews(key).iterator().next().get(2L).name);
            }
        }

        @Test
        void declaredSortedSetChildrenAcceptUnmodifiableViews() {
            final java.util.TreeSet<Long> backing = new java.util.TreeSet<>(Comparator.reverseOrder());
            backing.addAll(List.of(1L, 2L));
            final List<SortedSet<Long>> views = List.of(java.util.Collections.unmodifiableSortedSet(backing),
                    java.util.Collections.unmodifiableNavigableSet(backing));
            for (int i = 0; i < views.size(); i++) {
                final String key = "setView" + i;
                results.put(key, ImmutableMap.of("child", views.get(i)));
                dao.getSetViews(key);
                final SortedSet<Long> copy = dao.getSetViews(key).get("child");
                assertSame(backing.comparator(), copy.comparator());
                assertEquals(List.of(2L, 1L), new ArrayList<>(copy));
                assertNotSame(backing, copy);
            }
        }

        @Test
        void nestedListUsesItsDeclaredTypeToAcceptAFactoryCreatedParent() {
            final ImmutableSortedMap<Long, Value> child = sortedChild();
            results.put("listParent", ImmutableCollection.wrap(new ArrayList<>(List.of(List.of(child)))));
            dao.getListParents("listParent");
            child.get(2L).name = "changed";
            final List<SortedMap<Long, Value>> copy = dao.getListParents("listParent").iterator().next();
            assertSame(child.comparator(), copy.get(0).comparator());
            assertEquals("original", copy.get(0).get(2L).name);
            copy.clear();
            assertEquals(1, dao.getListParents("listParent").iterator().next().size());
        }

        @Test
        void nestedMapUsesItsDeclaredTypeToAcceptAFactoryCreatedParent() {
            final ImmutableSortedMap<Long, Value> child = sortedChild();
            results.put("mapParent", ImmutableCollection.wrap(new ArrayList<>(List.of(Map.of("child", child)))));
            dao.getMapParents("mapParent");
            child.get(2L).name = "changed";
            final Map<String, SortedMap<Long, Value>> copy = dao.getMapParents("mapParent").iterator().next();
            assertSame(child.comparator(), copy.get("child").comparator());
            assertEquals("original", copy.get("child").get(2L).name);
            copy.clear();
            assertEquals(1, dao.getMapParents("mapParent").iterator().next().size());
        }

        @Test
        void naturalOrderPublicSubclassesRetainTheirExistingJsonCopySupport() {
            final NaturalValueMap map = new NaturalValueMap();
            map.putAll(sortedChild());
            results.put("naturalMap", map);
            dao.getNaturalMap("naturalMap");
            map.get(2L).name = "changed";
            final java.util.TreeMap<Long, Value> copiedMap = dao.getNaturalMap("naturalMap");
            assertEquals(NaturalValueMap.class, copiedMap.getClass());
            assertEquals(List.of(1L, 2L), new ArrayList<>(copiedMap.keySet()));
            assertEquals("original", copiedMap.get(2L).name);

            final NaturalLongSet set = new NaturalLongSet();
            set.addAll(List.of(2L, 1L));
            results.put("naturalSet", set);
            dao.getNaturalSet("naturalSet");
            set.clear();
            final java.util.TreeSet<Long> copiedSet = dao.getNaturalSet("naturalSet");
            assertEquals(NaturalLongSet.class, copiedSet.getClass());
            assertEquals(List.of(1L, 2L), new ArrayList<>(copiedSet));
        }

        @Test
        void naturalOrderPublicSubclassCanContainAChildNeedingComparatorRepair() {
            final ImmutableSortedMap<Long, Value> child = sortedChild();
            final NaturalParentMap source = new NaturalParentMap();
            source.put(1L, child);
            results.put("naturalParent", source);
            dao.getNaturalParent("naturalParent");
            child.get(2L).name = "changed";
            final java.util.TreeMap<Long, SortedMap<Long, Value>> copy = dao.getNaturalParent("naturalParent");
            assertEquals(NaturalParentMap.class, copy.getClass());
            assertSame(child.comparator(), copy.get(1L).comparator());
            assertEquals("original", copy.get(1L).get(2L).name);
            copy.clear();
            assertEquals(1, dao.getNaturalParent("naturalParent").size());
        }

        @Test
        void declaredBaseImmutableTypesAcceptTheirSortedSubclasses() {
            final ImmutableSortedMap<Long, Value> map = sortedChild();
            final java.util.TreeSet<Long> backing = new java.util.TreeSet<>(Comparator.reverseOrder());
            backing.addAll(List.of(1L, 2L));
            final ImmutableSortedSet<Long> set = ImmutableSortedSet.wrap(backing);
            results.put("baseMaps", ImmutableCollection.wrap(new ArrayList<>(List.of(map))));
            results.put("baseSets", ImmutableCollection.wrap(new ArrayList<>(List.of(set))));
            results.put("baseCollections", ImmutableCollection.wrap(new ArrayList<>(List.of(set))));
            dao.getBaseMaps("baseMaps");
            dao.getBaseSets("baseSets");
            dao.getBaseCollections("baseCollections");
            map.get(2L).name = "changed";
            final ImmutableMap<Long, Value> copiedMap = dao.getBaseMaps("baseMaps").iterator().next();
            final ImmutableSet<Long> copiedSet = dao.getBaseSets("baseSets").iterator().next();
            final ImmutableCollection<Long> copiedCollection = dao.getBaseCollections("baseCollections").iterator().next();
            assertSame(map.comparator(), ((SortedMap<?, ?>) copiedMap).comparator());
            assertSame(set.comparator(), ((SortedSet<?>) copiedSet).comparator());
            assertSame(set.comparator(), ((SortedSet<?>) copiedCollection).comparator());
            assertEquals("original", copiedMap.get(2L).name);
            assertEquals(List.of(2L, 1L), new ArrayList<>(copiedSet));
            assertEquals(List.of(2L, 1L), new ArrayList<>(copiedCollection));
            assertThrows(UnsupportedOperationException.class, copiedMap::clear);
            assertThrows(UnsupportedOperationException.class, copiedSet::clear);
            assertThrows(UnsupportedOperationException.class, copiedCollection::clear);
        }

        @Test
        void declaredBaseImmutableTypesAcceptPlainSortedContainers() {
            // A plain TreeMap/TreeSet is not assignable to the declared ImmutableMap/ImmutableSet/ImmutableCollection
            // base, so the copy must be rebuilt as the base's sorted member instead of populating an empty immutable.
            final java.util.TreeMap<Long, Value> map = new java.util.TreeMap<>(Comparator.reverseOrder());
            map.putAll(sortedChild());
            final java.util.TreeSet<Long> set = new java.util.TreeSet<>(Comparator.reverseOrder());
            set.addAll(List.of(1L, 2L));
            results.put("plainBaseMaps", ImmutableCollection.wrap(new ArrayList<>(List.of(map))));
            results.put("plainBaseSets", ImmutableCollection.wrap(new ArrayList<>(List.of(set))));
            results.put("plainBaseCollections", ImmutableCollection.wrap(new ArrayList<>(List.of(set))));
            dao.getBaseMaps("plainBaseMaps");
            dao.getBaseSets("plainBaseSets");
            dao.getBaseCollections("plainBaseCollections");
            map.get(2L).name = "changed";
            final ImmutableMap<Long, Value> copiedMap = dao.getBaseMaps("plainBaseMaps").iterator().next();
            final ImmutableSet<Long> copiedSet = dao.getBaseSets("plainBaseSets").iterator().next();
            final ImmutableCollection<Long> copiedCollection = dao.getBaseCollections("plainBaseCollections").iterator().next();
            assertSame(map.comparator(), ((SortedMap<?, ?>) copiedMap).comparator());
            assertSame(set.comparator(), ((SortedSet<?>) copiedSet).comparator());
            assertSame(set.comparator(), ((SortedSet<?>) copiedCollection).comparator());
            assertEquals(List.of(2L, 1L), new ArrayList<>(copiedMap.keySet()));
            assertEquals("original", copiedMap.get(2L).name);
            assertEquals(List.of(2L, 1L), new ArrayList<>(copiedSet));
            assertEquals(List.of(2L, 1L), new ArrayList<>(copiedCollection));
            assertThrows(UnsupportedOperationException.class, copiedMap::clear);
            assertThrows(UnsupportedOperationException.class, copiedSet::clear);
            assertThrows(UnsupportedOperationException.class, copiedCollection::clear);
        }

        @Test
        void concurrentSortedContainersRetainTypeComparatorAndIsolation() {
            final java.util.concurrent.ConcurrentSkipListMap<Long, Value> map = new java.util.concurrent.ConcurrentSkipListMap<>(Comparator.reverseOrder());
            map.putAll(sortedChild());
            results.put("concurrentMap", map);
            dao.getConcurrentMap("concurrentMap");
            map.get(2L).name = "changed after write";
            final java.util.concurrent.ConcurrentSkipListMap<Long, Value> copiedMap = dao.getConcurrentMap("concurrentMap");
            assertEquals(java.util.concurrent.ConcurrentSkipListMap.class, copiedMap.getClass());
            assertSame(map.comparator(), copiedMap.comparator());
            assertEquals(List.of(2L, 1L), new ArrayList<>(copiedMap.keySet()));
            assertEquals("original", copiedMap.get(2L).name);
            copiedMap.get(2L).name = "changed after read";
            copiedMap.clear();
            assertEquals("original", dao.getConcurrentMap("concurrentMap").get(2L).name);

            final java.util.concurrent.ConcurrentSkipListSet<Value> set = new java.util.concurrent.ConcurrentSkipListSet<>(
                    Comparator.comparingLong(Value::getId).reversed());
            set.add(new Value(1, "other"));
            set.add(new Value(2, "original"));
            results.put("concurrentSet", set);
            dao.getConcurrentSet("concurrentSet");
            set.first().name = "changed after write";
            final java.util.concurrent.ConcurrentSkipListSet<Value> copiedSet = dao.getConcurrentSet("concurrentSet");
            assertEquals(java.util.concurrent.ConcurrentSkipListSet.class, copiedSet.getClass());
            assertSame(set.comparator(), copiedSet.comparator());
            assertEquals(2L, copiedSet.first().id);
            assertEquals("original", copiedSet.first().name);
            copiedSet.first().name = "changed after read";
            copiedSet.clear();
            assertEquals(2, dao.getConcurrentSet("concurrentSet").size());
            assertEquals("original", dao.getConcurrentSet("concurrentSet").first().name);

            final java.util.concurrent.ConcurrentSkipListMap<Long, Value> child = new java.util.concurrent.ConcurrentSkipListMap<>(Comparator.reverseOrder());
            child.putAll(sortedChild());
            results.put("concurrentMapChildren", ImmutableCollection.wrap(new ArrayList<>(List.of(child))));
            results.put("concurrentNavigableChildren", ImmutableCollection.wrap(new ArrayList<>(List.of(child))));
            dao.getConcurrentMapChildren("concurrentMapChildren");
            dao.getConcurrentNavigableChildren("concurrentNavigableChildren");
            child.get(2L).name = "changed after write";
            final java.util.concurrent.ConcurrentMap<Long, Value> copiedChild = dao.getConcurrentMapChildren("concurrentMapChildren").iterator().next();
            final java.util.concurrent.ConcurrentNavigableMap<Long, Value> navigableChild = dao.getConcurrentNavigableChildren("concurrentNavigableChildren")
                    .iterator()
                    .next();
            assertSame(child.comparator(), ((SortedMap<?, ?>) copiedChild).comparator());
            assertSame(child.comparator(), navigableChild.comparator());
            assertEquals(List.of(2L, 1L), new ArrayList<>(copiedChild.keySet()));
            assertEquals(2L, navigableChild.firstKey());
            assertEquals("original", copiedChild.get(2L).name);
            assertEquals("original", navigableChild.get(2L).name);
            copiedChild.get(2L).name = "changed after read";
            navigableChild.get(2L).name = "changed after read";
            assertEquals("original", dao.getConcurrentMapChildren("concurrentMapChildren").iterator().next().get(2L).name);
            assertEquals("original", dao.getConcurrentNavigableChildren("concurrentNavigableChildren").iterator().next().get(2L).name);
        }

        private static void check(final String key, final Object source, final Class<?> expectedClass, final boolean immutable, final Supplier<?> call) {
            results.put(key, source);
            final ImmutableSortedMap<Long, Value> child = childOf(source);
            assertSame(source, call.get());
            child.get(2L).name = "changed after write";
            final Object copy = call.get();
            assertEquals(expectedClass, copy.getClass());
            assertNotSame(source, copy);
            final ImmutableSortedMap<Long, Value> copiedChild = childOf(copy);
            assertSame(child.comparator(), copiedChild.comparator());
            assertEquals(List.of(2L, 1L), new ArrayList<>(copiedChild.keySet()));
            assertEquals("original", copiedChild.get(2L).name);
            assertNotSame(child.get(2L), copiedChild.get(2L));
            assertThrows(UnsupportedOperationException.class, copiedChild::clear);
            copiedChild.get(2L).name = "changed after read";
            if (copy instanceof Map<?, ?> map) {
                if (immutable) {
                    assertThrows(UnsupportedOperationException.class, map::clear);
                } else {
                    map.clear();
                }
            } else if (immutable) {
                assertThrows(UnsupportedOperationException.class, ((Collection<?>) copy)::clear);
            } else {
                ((Collection<?>) copy).clear();
            }
            assertEquals("original", childOf(call.get()).get(2L).name);
        }

        private static ImmutableSortedMap<Long, Value> childOf(final Object outer) {
            return sortedChildOf(outer instanceof Map<?, ?> map ? map.values().iterator().next() : ((Collection<?>) outer).iterator().next());
        }

        @SuppressWarnings("unchecked")
        private static ImmutableSortedMap<Long, Value> sortedChildOf(final Object child) {
            return (ImmutableSortedMap<Long, Value>) child;
        }

        private static ImmutableSortedMap<Long, Value> sortedChild() {
            final java.util.TreeMap<Long, Value> child = new java.util.TreeMap<>(Comparator.reverseOrder());
            child.put(1L, new Value(1, "other"));
            child.put(2L, new Value(2, "original"));
            return ImmutableSortedMap.wrap(child);
        }
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class HeldContainers {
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

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class HeldTreeCopiedContainers {
        private static final Map<String, Object> results = new HashMap<>();
        private static com.zaxxer.hikari.HikariDataSource dataSource;
        private static HeldDao dao;

        @BeforeAll
        static void setUp() {
            dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:json_held_tree_copied_container", "sa", "");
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

            public long getId() {
                return id;
            }

            public void setId(final long id) {
                this.id = id;
            }
        }

        @SuppressWarnings("unchecked")
        public interface HeldDao extends NonUpdateCrudDao<Value, Long, HeldDao> {
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Tuple.Tuple2<u.Optional<Map<String, Integer>>, Jdbc.OutParamResult> getProcedure(final String key) {
                return (Tuple.Tuple2<u.Optional<Map<String, Integer>>, Jdbc.OutParamResult>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<u.Optional<Collection<Integer>>> getNested(final String key) {
                return (List<u.Optional<Collection<Integer>>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default u.Optional<Map<String, Integer>> getMap(final String key) {
                return (u.Optional<Map<String, Integer>>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default java.util.Optional<Collection<LocalDate>> getDates(final String key) {
                return (java.util.Optional<Collection<LocalDate>>) results.get(key);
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

        @Test
        void procedureResultPreservesTheFlatMapHeldByItsFirstComponent() {
            final LinkedHashMap<String, Integer> map = withNullKey();
            map.remove(null);
            final var result = Tuple.of(u.Optional.of(map), new Jdbc.OutParamResult(List.of(), Map.of()));
            // Simulate a hit from a custom cache. The default write policy skips opaque procedure columns.
            final Jdbc.DaoCache cache = mock(Jdbc.DaoCache.class);
            when(cache.get(any(), any(), any(), any())).thenReturn(result);
            final HeldDao custom = JdbcUtil.createDao(HeldDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
            final var copy = custom.getProcedure("procedure");
            assertNotSame(map, copy._1.get());
            assertInstanceOf(LinkedHashMap.class, copy._1.get());
            assertEquals(List.of("c", "b", "a"), List.copyOf(copy._1.get().keySet()));
        }

        @Test
        void nestedHolderUsesTheDeclaredCollectionType() {
            final var source = List.of(u.Optional.of(new LinkedHashSet<>(List.of(3, 2, 1))));
            final var copy = cached("nested", source, () -> dao.getNested("nested"));
            assertEquals(List.of(3, 2, 1), copy.getFirst().get());
        }

        private static LinkedHashMap<String, Integer> withNullKey() {
            // Insertion order c, null, b, a: a HashMap iterates null, a, b, c.
            final LinkedHashMap<String, Integer> map = new LinkedHashMap<>();
            map.put("c", 3);
            map.put(null, 0);
            map.put("b", 2);
            map.put("a", 1);
            return map;
        }

        @Test
        void heldLinkedHashMapWithNullKeyKeepsItsClassAndOrder() {
            final u.Optional<Map<String, Integer>> copy = cached("nullKey", u.Optional.of(withNullKey()), () -> dao.getMap("nullKey"));

            final Map<String, Integer> map = copy.get();
            assertInstanceOf(LinkedHashMap.class, map);
            assertEquals(Arrays.asList("c", null, "b", "a"), new ArrayList<>(map.keySet()));
            assertEquals(List.of(3, 0, 2, 1), new ArrayList<>(map.values()));
            assertTrue(map.containsKey(null));
        }

        @Test
        void heldUnmodifiableMapWithNullKeyIsRebuiltInItsIterationOrder() {
            final u.Optional<Map<String, Integer>> copy = cached("unmodifiableNullKey", u.Optional.of(java.util.Collections.unmodifiableMap(withNullKey())),
                    () -> dao.getMap("unmodifiableNullKey"));

            assertInstanceOf(LinkedHashMap.class, copy.get());
            assertEquals(Arrays.asList("c", null, "b", "a"), new ArrayList<>(copy.get().keySet()));
        }

        @Test
        void heldSetOfJavaTimeValuesDeclaredAsCollectionStaysASet() {
            final LinkedHashSet<LocalDate> source = new LinkedHashSet<>(List.of(LocalDate.of(2024, 3, 1), LocalDate.of(2023, 1, 2), LocalDate.of(2025, 5, 3)));
            final java.util.Optional<Collection<LocalDate>> copy = cached("dates", java.util.Optional.of(source), () -> dao.getDates("dates"));

            assertInstanceOf(LinkedHashSet.class, copy.get());
            assertEquals(new ArrayList<>(source), new ArrayList<>(copy.get()));
        }
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class RootQueueCopyClasses {
        private static final Map<String, Object> results = new HashMap<>();
        private static com.zaxxer.hikari.HikariDataSource dataSource;
        private static QueueDao dao;

        @BeforeAll
        static void setUp() {
            dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:json_root_queue_copy_class", "sa", "");
            dao = JdbcUtil.createDao(QueueDao.class, dataSource);
        }

        @AfterAll
        static void tearDown() {
            dataSource.close();
            results.clear();
        }

        public static class Value {
            @Id
            private long id;

            public long getId() {
                return id;
            }

            public void setId(final long id) {
                this.id = id;
            }
        }

        @SuppressWarnings("unchecked")
        public interface QueueDao extends NonUpdateCrudDao<Value, Long, QueueDao> {
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Queue<Integer> queue(final String key) {
                return (Queue<Integer>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default BlockingQueue<Integer> blockingQueue(final String key) {
                return (BlockingQueue<Integer>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Deque<Integer> deque(final String key) {
                return (Deque<Integer>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default ConcurrentNavigableMap<Integer, String> navigableMap(final String key) {
                return (ConcurrentNavigableMap<Integer, String>) results.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default u.Optional<Queue<Integer>> heldQueue(final String key) {
                return (u.Optional<Queue<Integer>>) results.get(key);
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

        @Test
        void lifoQueueCopyKeepsItsPollOrderAfterMutation() {
            final Queue<Integer> source = Collections.asLifoQueue(new ArrayDeque<>(List.of(1, 2, 3)));
            final Queue<Integer> copy = cached("lifo", source, () -> dao.queue("lifo"));

            assertInstanceOf(Queue.class, copy);
            assertEquals("java.util.Collections$AsLIFOQueue", copy.getClass().getName());
            assertEquals(List.of(1, 2, 3), new ArrayList<>(copy));
            assertEquals(source.poll(), copy.poll());
            source.add(4);
            copy.add(4);
            assertEquals(source.peek(), copy.peek());
            assertEquals(source.poll(), copy.poll());
            assertEquals(source.poll(), copy.poll());
        }

        @Test
        void checkedQueueIsCopied() {
            final Queue<Integer> source = Collections.checkedQueue(new ArrayDeque<>(List.of(3, 1, 2)), Integer.class);
            final Queue<Integer> copy = cached("checked", source, () -> dao.queue("checked"));

            assertEquals(List.of(3, 1, 2), new ArrayList<>(copy));
            @SuppressWarnings({ "rawtypes", "unchecked" })
            final Queue rawCopy = copy;
            assertThrows(ClassCastException.class, () -> rawCopy.add("wrong"));
        }

        @Test
        void arrayBlockingQueueIsCopiedAsABlockingQueue() {
            final ArrayBlockingQueue<Integer> source = new ArrayBlockingQueue<>(10);
            source.addAll(List.of(1, 2, 3));
            final BlockingQueue<Integer> copy = cached("blocking", source, () -> dao.blockingQueue("blocking"));

            assertInstanceOf(BlockingQueue.class, copy);
            assertEquals(List.of(1, 2, 3), new ArrayList<>(copy));
        }

        @Test
        void reversedDequeViewIsCopiedInItsIterationOrder() {
            final Deque<Integer> source = new ArrayDeque<>(List.of(1, 2, 3)).reversed();
            final Deque<Integer> copy = cached("reversed", source, () -> dao.deque("reversed"));

            assertEquals(List.of(3, 2, 1), new ArrayList<>(copy));
            assertEquals(3, copy.peekFirst());
        }

        @Test
        void descendingSkipListMapViewKeepsItsOrder() {
            final ConcurrentNavigableMap<Integer, String> source = new ConcurrentSkipListMap<>(Map.of(1, "a", 2, "b", 3, "c")).descendingMap();
            final ConcurrentNavigableMap<Integer, String> copy = cached("descending", source, () -> dao.navigableMap("descending"));

            assertInstanceOf(ConcurrentSkipListMap.class, copy);
            assertEquals(List.of(3, 2, 1), new ArrayList<>(copy.keySet()));
            assertEquals(3, copy.firstKey());
            assertEquals("b", copy.get(2));
        }

        @Test
        void heldLifoQueueIsCopied() {
            final Queue<Integer> source = Collections.asLifoQueue(new ArrayDeque<>(List.of(1, 2, 3)));
            final Queue<Integer> copy = cached("held", u.Optional.of(source), () -> dao.heldQueue("held")).get();

            assertEquals(List.of(1, 2, 3), new ArrayList<>(copy));
        }
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class EmptyAndImmutableElementInference {
        private final Map<String, List<Object>> results = new LinkedHashMap<>();
        private UntypedElementDao dao;

        public static class Value {
            @Id
            public long id;
        }

        public interface UntypedElementDao extends NonUpdateCrudDao<Value, Long, UntypedElementDao> {
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<Object> objects(final String key) {
                return CURRENT_ELEMENTS.get().get(key);
            }
        }

        private static final ThreadLocal<Map<String, List<Object>>> CURRENT_ELEMENTS = new ThreadLocal<>();

        @BeforeAll
        void setUp() {
            final DataSource ds = mock(DataSource.class);
            dao = JdbcUtil.createDao(UntypedElementDao.class, ds);
        }

        @Test
        void emptyStandardAndImmutableElementsAreHandledCleanlyInUntypedLists() {
            results.put("emptyList", List.of(Collections.emptyList()));
            results.put("emptySet", List.of(Collections.emptySet()));
            results.put("emptySortedSet", List.of(Collections.emptySortedSet()));
            results.put("emptyNavigableSet", List.of(Collections.emptyNavigableSet()));
            results.put("emptyMap", List.of(Collections.emptyMap()));
            results.put("emptySortedMap", List.of(Collections.emptySortedMap()));
            results.put("emptyNavigableMap", List.of(Collections.emptyNavigableMap()));
            results.put("immutableList", List.of(ImmutableList.of("a")));
            results.put("immutableSet", List.of(ImmutableSet.of("b")));
            results.put("immutableMap", List.of(ImmutableMap.of("k", "v")));
            results.put("immutableBiMap", List.of(ImmutableBiMap.of("k", "v")));

            CURRENT_ELEMENTS.set(results);
            try {
                for (final String key : results.keySet()) {
                    final List<Object> first = dao.objects(key);
                    final List<Object> second = dao.objects(key);
                    assertNotSame(first, second);
                    assertEquals(1, second.size());
                }
                assertInstanceOf(ImmutableList.class, dao.objects("immutableList").getFirst());
                assertInstanceOf(ImmutableSet.class, dao.objects("immutableSet").getFirst());
                assertInstanceOf(ImmutableMap.class, dao.objects("immutableMap").getFirst());
                assertInstanceOf(ImmutableBiMap.class, dao.objects("immutableBiMap").getFirst());
                assertTrue(((Collection<?>) dao.objects("emptySortedSet").getFirst()).isEmpty());
                assertTrue(((Collection<?>) dao.objects("emptyNavigableSet").getFirst()).isEmpty());
                assertTrue(((Map<?, ?>) dao.objects("emptySortedMap").getFirst()).isEmpty());
                assertTrue(((Map<?, ?>) dao.objects("emptyNavigableMap").getFirst()).isEmpty());
            } finally {
                CURRENT_ELEMENTS.remove();
            }
        }
    }
}