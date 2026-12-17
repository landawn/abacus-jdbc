package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.u;

/**
 * A collection or map held by an {@code Optional}/{@code Nullable} result that the JSON cache copies entry by entry (a map
 * with a {@code null} key, a collection of {@code java.time} values) keeps its class too, as one copied in a single pass
 * does (see {@link DaoImplJsonHeldContainerCopyTest}). It used to be rebuilt as the class the parser builds for its declared
 * interface: a {@code LinkedHashMap} with a {@code null} key held by an {@code Optional<Map<K, V>>} came back as a
 * {@code HashMap} in another order.
 *
 * <p>Each test returns the source on the first call, then removes it, so the second call proves it was served (copied)
 * from the cache.</p>
 */
@Tag("integration")
class DaoImplJsonHeldTreeCopiedContainerTest extends TestBase {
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
