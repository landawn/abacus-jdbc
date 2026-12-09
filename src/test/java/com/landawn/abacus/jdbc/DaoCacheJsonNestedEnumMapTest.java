package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.util.u;

/**
 * JSON-serialized DAO result caches: an {@code EnumMap} (or {@code EnumSet}) inside a container or held by an
 * {@code Optional}/{@code Nullable} is copied as one, with deep-copied values, like a top-level one. The JSON parser
 * cannot construct either class, so every call of such a method used to fail (or, for an {@code EnumMap} of a
 * declared {@code Map} element type, read back a plain map).
 */
@Tag("integration")
@Tag("2025")
class DaoCacheJsonNestedEnumMapTest {
    private static final Map<String, Object> results = new LinkedHashMap<>();
    private static com.zaxxer.hikari.HikariDataSource dataSource;
    private static CacheDao dao;

    @BeforeAll
    static void setUp() {
        dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:json_nested_enum_map", "sa", "");
        dao = JdbcUtil.createDao(CacheDao.class, dataSource);
    }

    @AfterAll
    static void tearDown() {
        dataSource.close();
        results.clear();
    }

    public enum Status {
        ACTIVE, INACTIVE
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
    public interface CacheDao extends NonUpdateCrudDao<Value, Long, CacheDao> {
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default java.util.Optional<EnumMap<Status, LocalDateTime>> getOptionalTimes(final String key) {
            return java.util.Optional.ofNullable((EnumMap<Status, LocalDateTime>) results.get(key));
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Nullable<EnumMap<Status, Long>> getNullableCounts(final String key) {
            return u.Nullable.of((EnumMap<Status, Long>) results.get(key));
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<EnumMap<Status, Long>> getCountsList(final String key) {
            return (List<EnumMap<Status, Long>>) results.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<Map<Status, Long>> getDeclaredMapList(final String key) {
            return (List<Map<Status, Long>>) results.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<EnumMap<Status, Value>> getValuesList(final String key) {
            return (List<EnumMap<Status, Value>>) results.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<String, EnumMap<Status, Long>> getCountsByName(final String key) {
            return (Map<String, EnumMap<Status, Long>>) results.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<EnumSet<Status>> getStatusSets(final String key) {
            return (List<EnumSet<Status>>) results.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Object getAny(final String key) {
            return results.get(key);
        }
    }

    private static EnumMap<Status, Long> counts(final long active, final long inactive) {
        final EnumMap<Status, Long> map = new EnumMap<>(Status.class);
        map.put(Status.ACTIVE, active);
        map.put(Status.INACTIVE, inactive);
        return map;
    }

    @Test
    void optionalEnumMapOfDateTimesIsCopiedAsEnumMap() {
        final EnumMap<Status, LocalDateTime> times = new EnumMap<>(Status.class);
        times.put(Status.ACTIVE, LocalDateTime.of(2026, 11, 19, 10, 30, 15, 123_456_789));
        results.put("times", times);
        dao.getOptionalTimes("times");
        results.put("times", null);

        final EnumMap<Status, LocalDateTime> copy = dao.getOptionalTimes("times").orElseThrow();
        assertSame(EnumMap.class, copy.getClass());
        assertNotSame(times, copy);
        assertEquals(times, copy);
        copy.put(Status.INACTIVE, LocalDateTime.MIN);
        assertEquals(times, dao.getOptionalTimes("times").orElseThrow(), "the cached copy is isolated");
    }

    @Test
    void nullableEnumMapIsCopiedAsEnumMap() {
        results.put("nullable", counts(1, 2));
        dao.getNullableCounts("nullable");
        results.put("nullable", null);

        final EnumMap<Status, Long> copy = dao.getNullableCounts("nullable").orElseThrow();
        assertSame(EnumMap.class, copy.getClass());
        assertEquals(counts(1, 2), copy);
        assertSame(Long.class, copy.get(Status.ACTIVE).getClass());
    }

    @Test
    void enumMapsInAListAreCopiedAsEnumMaps() {
        final List<EnumMap<Status, Long>> source = new ArrayList<>(List.of(counts(1, 2), counts(3, 4)));
        results.put("list", source);
        dao.getCountsList("list");
        results.put("list", null);

        final List<EnumMap<Status, Long>> copy = dao.getCountsList("list");
        assertEquals(source, copy);
        for (final EnumMap<Status, Long> element : copy) {
            assertSame(EnumMap.class, element.getClass());
            assertSame(Long.class, element.get(Status.ACTIVE).getClass());
        }
        copy.get(0).put(Status.ACTIVE, 100L);
        assertEquals(source, dao.getCountsList("list"), "the cached copy is isolated");
    }

    @Test
    void enumMapsOfADeclaredMapElementTypeStayEnumMaps() {
        final List<Map<Status, Long>> source = new ArrayList<>(List.of(counts(5, 6)));
        results.put("declaredMap", source);
        dao.getDeclaredMapList("declaredMap");
        results.put("declaredMap", null);

        final List<Map<Status, Long>> copy = dao.getDeclaredMapList("declaredMap");
        assertEquals(source, copy);
        assertSame(EnumMap.class, copy.get(0).getClass());
    }

    @Test
    void enumMapsOfMutableValuesAreDeeplyCopied() {
        final EnumMap<Status, Value> values = new EnumMap<>(Status.class);
        values.put(Status.ACTIVE, new Value(1, "original"));
        results.put("values", new ArrayList<>(List.of(values)));
        dao.getValuesList("values");
        values.get(Status.ACTIVE).setName("changed after write");
        results.put("values", null);

        final List<EnumMap<Status, Value>> copy = dao.getValuesList("values");
        assertSame(EnumMap.class, copy.get(0).getClass());
        final Value copiedValue = copy.get(0).get(Status.ACTIVE);
        assertSame(Value.class, copiedValue.getClass());
        assertEquals("original", copiedValue.getName());
        copiedValue.setName("changed after read");
        assertEquals("original", dao.getValuesList("values").get(0).get(Status.ACTIVE).getName());
    }

    @Test
    void emptyNestedEnumMapKeepsItsKeyType() {
        final EnumMap<Status, Long> empty = new EnumMap<>(Status.class);
        results.put("empty", new ArrayList<>(List.of(empty)));
        dao.getCountsList("empty");
        results.put("empty", null);

        final EnumMap<Status, Long> copy = dao.getCountsList("empty").get(0);
        assertSame(EnumMap.class, copy.getClass());
        assertNotSame(empty, copy);
        assertTrue(copy.isEmpty());
        // Only an EnumMap of the source's key type accepts a constant of that type.
        copy.put(Status.ACTIVE, 1L);
        assertTrue(dao.getCountsList("empty").get(0).isEmpty(), "the cached copy is isolated");
    }

    @Test
    void enumMapsAsMapValuesAreCopiedAsEnumMaps() {
        final Map<String, EnumMap<Status, Long>> source = new LinkedHashMap<>();
        source.put("a", counts(7, 8));
        results.put("byName", source);
        dao.getCountsByName("byName");
        results.put("byName", null);

        final Map<String, EnumMap<Status, Long>> copy = dao.getCountsByName("byName");
        assertEquals(source, copy);
        assertSame(EnumMap.class, copy.get("a").getClass());
    }

    @Test
    void untypedContainerOfEnumMapsKeepsThem() {
        final List<Object> source = new ArrayList<>(List.of(counts(1, 2), EnumSet.of(Status.ACTIVE)));
        results.put("any", source);
        dao.getAny("any");
        results.put("any", null);

        final List<?> copy = (List<?>) dao.getAny("any");
        assertSame(EnumMap.class, copy.get(0).getClass());
        assertEquals(counts(1, 2), copy.get(0));
        assertTrue(copy.get(1) instanceof EnumSet);
        assertEquals(EnumSet.of(Status.ACTIVE), copy.get(1));
        assertNotSame(source.get(0), copy.get(0));
        assertNotSame(source.get(1), copy.get(1));
    }

    @Test
    void enumSetsInAListAreCopiedAsEnumSets() {
        final List<EnumSet<Status>> source = new ArrayList<>(List.of(EnumSet.of(Status.ACTIVE), EnumSet.noneOf(Status.class)));
        results.put("sets", source);
        dao.getStatusSets("sets");
        results.put("sets", null);

        final List<EnumSet<Status>> copy = dao.getStatusSets("sets");
        assertEquals(source, copy);
        assertTrue(copy.get(0) instanceof EnumSet);
        assertTrue(copy.get(1) instanceof EnumSet);
        copy.get(1).add(Status.INACTIVE);
        assertTrue(dao.getStatusSets("sets").get(1).isEmpty(), "the cached copy is isolated");
    }
}
