package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.Period;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.ImmutableNavigableMap;
import com.landawn.abacus.util.ImmutableNavigableSet;
import com.landawn.abacus.util.ImmutableSortedMap;
import com.landawn.abacus.util.ImmutableSortedSet;
import com.landawn.abacus.util.IntFunctions;
import com.landawn.abacus.util.Suppliers;
import com.landawn.abacus.util.u;

import jdbc.testsupport.RegisteredFactoryList;

/**
 * Tests for JSON-serialized DAO result caching: comparator preservation, sorted subclasses,
 * date/time precision, null map keys, nested {@code EnumMap}/{@code EnumSet}, isolated child-loader enums,
 * and scalar entry copying.
 *
 * <p>NOTE: This outer class is loaded in a no-Kryo child JVM by {@link DaoCacheRuntimeCompatibilityTest}
 * via {@link #verifyNoKryoThreadScope()}; keep all direct {@code com.esotericsoftware.kryo.*} references out of this file.</p>
 */
@Tag("integration")
class DaoCacheJsonSerializationTest extends TestBase {

    // ---- Comparator preservation (also verified in the no-Kryo child JVM) ----

    private static final Map<String, Object> comparatorResults = new LinkedHashMap<>();
    private static com.zaxxer.hikari.HikariDataSource comparatorDataSource;
    private static ComparatorCacheDao comparatorDao;

    private static void setUpComparatorDao() {
        comparatorDataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:json_comparator_review", "sa", "");
        comparatorDao = JdbcUtil.createDao(ComparatorCacheDao.class, comparatorDataSource);
    }

    private static void tearDownComparatorDao() {
        if (comparatorDataSource != null) {
            comparatorDataSource.close();
            comparatorDataSource = null;
        }
        comparatorDao = null;
        comparatorResults.clear();
    }

    static void verifyNoKryoThreadScope() {
        assertEquals(false, com.landawn.abacus.parser.ParserFactory.isKryoParserAvailable());
        setUpComparatorDao();
        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
            final ImmutableSortedMap<ComparatorKey, ComparatorValue> source = comparatorKeyMap();
            comparatorResults.put("threadScope", source);
            comparatorDao.getThreadScopeFallback();
            source.get(source.firstKey()).name = "changed";
            final ImmutableSortedMap<ComparatorKey, ComparatorValue> copy = comparatorDao.getThreadScopeFallback();
            assertSame(source.comparator(), copy.comparator());
            assertEquals("original", copy.get(copy.firstKey()).name);
        } finally {
            tearDownComparatorDao();
        }
    }

    private static ImmutableSortedMap<ComparatorKey, ComparatorValue> comparatorKeyMap() {
        final TreeMap<ComparatorKey, ComparatorValue> result = new TreeMap<>(Comparator.comparingInt(ComparatorKey::getCode).reversed());
        result.put(new ComparatorKey(1, "one"), new ComparatorValue(1, "original"));
        result.put(new ComparatorKey(2, "two"), new ComparatorValue(2, "original"));
        return ImmutableSortedMap.wrap(result);
    }

    public static final class ComparatorNames extends ArrayList<String> {
        private static final long serialVersionUID = 1L;

        public ComparatorNames() {
        }
    }

    public static final class ComparatorCsv extends ArrayList<String> {
        private static final long serialVersionUID = 1L;

        private ComparatorCsv(final String csv) {
            addAll(List.of(csv.split(",")));
        }

        static ComparatorCsv of(final String csv) {
            return new ComparatorCsv(csv);
        }
    }

    public static class ComparatorValue {
        @Id
        private long id;
        private String name;

        public ComparatorValue() {
        }

        ComparatorValue(final long id, final String name) {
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

    public static class ComparatorKey {
        private int code;
        private String label;

        public ComparatorKey() {
        }

        ComparatorKey(final int code, final String label) {
            this.code = code;
            this.label = label;
        }

        public int getCode() {
            return code;
        }

        public void setCode(final int code) {
            this.code = code;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    public static class BeanWithSortedProperty {
        private ImmutableSortedMap<Long, ComparatorValue> items;

        public BeanWithSortedProperty() {
        }

        public ImmutableSortedMap<Long, ComparatorValue> getItems() {
            return items;
        }

        public void setItems(final ImmutableSortedMap<Long, ComparatorValue> items) {
            this.items = items;
        }
    }

    @SuppressWarnings("unchecked")
    public interface ComparatorCacheDao extends NonUpdateCrudDao<ComparatorValue, Long, ComparatorCacheDao> {
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default <K, V> ImmutableSortedMap<K, V> getSortedMap(final String key) {
            return (ImmutableSortedMap<K, V>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default <K, V> ImmutableNavigableMap<K, V> getNavigableMap(final String key) {
            return (ImmutableNavigableMap<K, V>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default <E> ImmutableSortedSet<E> getSortedSet(final String key) {
            return (ImmutableSortedSet<E>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default <E> ImmutableNavigableSet<E> getNavigableSet(final String key) {
            return (ImmutableNavigableSet<E>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableList<ImmutableSortedMap<ComparatorKey, ComparatorValue>> getNestedList(final String key) {
            return (ImmutableList<ImmutableSortedMap<ComparatorKey, ComparatorValue>>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableMap<String, List<ImmutableNavigableSet<ComparatorKey>>> getNestedMap(final String key) {
            return (ImmutableMap<String, List<ImmutableNavigableSet<ComparatorKey>>>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Optional<ImmutableNavigableMap<ComparatorKey, ComparatorValue>> getOptional(final String key) {
            return (u.Optional<ImmutableNavigableMap<ComparatorKey, ComparatorValue>>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default java.util.Optional<ImmutableSortedSet<ComparatorKey>> getJdkOptional(final String key) {
            return (java.util.Optional<ImmutableSortedSet<ComparatorKey>>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Nullable<ImmutableSortedMap<ComparatorKey, ComparatorValue>> getNullable(final String key) {
            return (u.Nullable<ImmutableSortedMap<ComparatorKey, ComparatorValue>>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableList<u.Optional<ImmutableSortedSet<ComparatorKey>>> getNestedOptional(final String key) {
            return (ImmutableList<u.Optional<ImmutableSortedSet<ComparatorKey>>>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableList<Object> getHeterogeneous(final String key) {
            return (ImmutableList<Object>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Object[] getArray(final String key) {
            return (Object[]) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableList<Map<Long, ComparatorValue>[]> getCovariantArrays(final String key) {
            return (ImmutableList<Map<Long, ComparatorValue>[]>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Optional<Object> getUnknownOptional(final String key) {
            return (u.Optional<Object>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        @SuppressWarnings("rawtypes")
        default u.Optional getRawOptional(final String key) {
            return (u.Optional) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default java.util.Optional<Object> getUnknownJdkOptional(final String key) {
            return (java.util.Optional<Object>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        @SuppressWarnings("rawtypes")
        default java.util.Optional getRawJdkOptional(final String key) {
            return (java.util.Optional) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Nullable<Object> getUnknownNullable(final String key) {
            return (u.Nullable<Object>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        @SuppressWarnings("rawtypes")
        default u.Nullable getRawNullable(final String key) {
            return (u.Nullable) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableList<u.Nullable<ImmutableSortedSet<ComparatorKey>>> getNestedNullable(final String key) {
            return (ImmutableList<u.Nullable<ImmutableSortedSet<ComparatorKey>>>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableList<java.util.Optional<ImmutableSortedSet<ComparatorKey>>> getNestedJdkOptional(final String key) {
            return (ImmutableList<java.util.Optional<ImmutableSortedSet<ComparatorKey>>>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableMap<ImmutableSortedSet<ComparatorKey>, ComparatorValue> getSortedKeys(final String key) {
            return (ImmutableMap<ImmutableSortedSet<ComparatorKey>, ComparatorValue>) comparatorResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableList<BeanWithSortedProperty> getBeans(final String key) {
            return (ImmutableList<BeanWithSortedProperty>) comparatorResults.get(key);
        }

        default ImmutableSortedMap<ComparatorKey, ComparatorValue> getThreadScopeFallback() {
            return (ImmutableSortedMap<ComparatorKey, ComparatorValue>) comparatorResults.get("threadScope");
        }
    }

    private enum ComparatorFamily {
        SORTED_MAP, NAVIGABLE_MAP, SORTED_SET, NAVIGABLE_SET;

        boolean isMap() {
            return this == SORTED_MAP || this == NAVIGABLE_MAP;
        }

        Object get(final String key) {
            return switch (this) {
                case SORTED_MAP -> comparatorDao.getSortedMap(key);
                case NAVIGABLE_MAP -> comparatorDao.getNavigableMap(key);
                case SORTED_SET -> comparatorDao.getSortedSet(key);
                case NAVIGABLE_SET -> comparatorDao.getNavigableSet(key);
            };
        }

        <K> Object wrap(final List<K> keys, final Comparator<? super K> comparator) {
            if (isMap()) {
                final TreeMap<K, ComparatorValue> map = new TreeMap<>(comparator);
                keys.forEach(key -> map.put(key, new ComparatorValue(1, "original")));
                return this == SORTED_MAP ? ImmutableSortedMap.wrap(map) : ImmutableNavigableMap.wrap(map);
            }
            final TreeSet<K> set = new TreeSet<>(comparator);
            set.addAll(keys);
            return this == SORTED_SET ? ImmutableSortedSet.wrap(set) : ImmutableNavigableSet.wrap(set);
        }
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class ComparatorPreservation {
        @BeforeAll
        void setUp() {
            setUpComparatorDao();
        }

        @AfterAll
        void tearDown() {
            tearDownComparatorDao();
        }

        @TestFactory
        List<DynamicTest> preservesComparatorsForAllSortedFamilies() {
            final List<DynamicTest> tests = new ArrayList<>();
            for (final ComparatorFamily family : ComparatorFamily.values()) {
                tests.add(dynamicTest(family + " reverse", () -> {
                    final Comparator<Long> comparator = Comparator.reverseOrder();
                    final Object copy = cached(family, family + "reverse", family.wrap(List.of(1L, 2L), comparator));
                    assertEquals(List.of(2L, 1L), orderedKeys(copy));
                    assertSame(comparator, comparator(copy));
                }));
                tests.add(dynamicTest(family + " non-Comparable and isolation", () -> {
                    final Comparator<ComparatorKey> comparator = Comparator.comparingInt(ComparatorKey::getCode).reversed();
                    final ComparatorKey first = new ComparatorKey(1, "one");
                    final ComparatorKey second = new ComparatorKey(2, "two");
                    final Object source = family.wrap(List.of(first, second), comparator);
                    final String key = family + "nonComparable";
                    comparatorResults.put(key, source);
                    assertSame(source, family.get(key));
                    second.label = "changed after write";
                    if (source instanceof Map<?, ?> map) {
                        ((ComparatorValue) map.values().iterator().next()).name = "changed after write";
                    }
                    final Object copy = family.get(key);
                    assertSame(comparator, comparator(copy));
                    assertEquals(List.of(2, 1), orderedKeys(copy).stream().map(value -> ((ComparatorKey) value).code).toList());
                    final ComparatorKey copiedKey = (ComparatorKey) orderedKeys(copy).get(0);
                    assertNotSame(second, copiedKey);
                    assertEquals("two", copiedKey.label);
                    copiedKey.label = "changed after read";
                    if (copy instanceof Map<?, ?> map) {
                        final ComparatorValue copiedValue = (ComparatorValue) map.values().iterator().next();
                        assertEquals("original", copiedValue.name);
                        copiedValue.name = "changed after read";
                        assertEquals("original", ((ComparatorValue) ((Map<?, ?>) family.get(key)).values().iterator().next()).name);
                    }
                    assertEquals("two", ((ComparatorKey) orderedKeys(family.get(key)).get(0)).label);
                    if (copy instanceof Collection<?> collection) {
                        assertThrows(UnsupportedOperationException.class, collection::clear);
                    } else {
                        assertThrows(UnsupportedOperationException.class, ((Map<?, ?>) copy)::clear);
                    }
                }));
                tests.add(dynamicTest(family + " comparator-distinct cardinality", () -> {
                    final Comparator<BigDecimal> comparator = Comparator.comparingInt(BigDecimal::scale);
                    final Object copy = cached(family, family + "cardinality", family.wrap(List.of(new BigDecimal("1.0"), new BigDecimal("1.00")), comparator));
                    assertEquals(2, orderedKeys(copy).size());
                    assertEquals(List.of(1, 2), orderedKeys(copy).stream().map(value -> ((BigDecimal) value).scale()).toList());
                }));
                tests.add(dynamicTest(family + " empty and null-aware", () -> {
                    final Comparator<ComparatorKey> comparator = Comparator.nullsFirst(Comparator.comparingInt(ComparatorKey::getCode));
                    final Object empty = cached(family, family + "empty", family.wrap(List.<ComparatorKey> of(), comparator));
                    assertSame(comparator, comparator(empty));
                    assertEquals(0, orderedKeys(empty).size());
                    final Object copy = cached(family, family + "null", family.wrap(Arrays.asList(null, new ComparatorKey(1, "one")), comparator));
                    assertSame(comparator, comparator(copy));
                    assertEquals(2, orderedKeys(copy).size());
                    assertNull(orderedKeys(copy).get(0));
                    final Object onlyNull = cached(family, family + "onlyNull", family.wrap(Collections.singletonList(null), comparator));
                    assertSame(comparator, comparator(onlyNull));
                    assertEquals(1, orderedKeys(onlyNull).size());
                    assertNull(orderedKeys(onlyNull).get(0));
                    final Comparator<String> nullFirst = Comparator.nullsFirst(Comparator.naturalOrder());
                    final Object nullAndString = cached(family, family + "nullAndString", family.wrap(Arrays.asList(null, "null"), nullFirst));
                    assertEquals(Arrays.asList(null, "null"), orderedKeys(nullAndString));
                }));
            }
            return tests;
        }

        @Test
        void preservesNestedListMapAndDeclaredGenericValues() {
            final ImmutableSortedMap<ComparatorKey, ComparatorValue> source = comparatorKeyMap();
            comparatorResults.put("nestedList", ImmutableList.of(source));
            comparatorDao.getNestedList("nestedList");
            source.get(source.firstKey()).name = "changed";
            final ImmutableSortedMap<ComparatorKey, ComparatorValue> copy = comparatorDao.getNestedList("nestedList").get(0);
            assertSame(source.comparator(), copy.comparator());
            assertEquals("original", copy.get(copy.firstKey()).name);
            assertNotSame(source.firstKey(), copy.firstKey());
        }

        @Test
        void preservesNestedMapListSetAndEmptyComparator() {
            final Comparator<ComparatorKey> comparator = Comparator.comparingInt(ComparatorKey::getCode).reversed();
            final TreeSet<ComparatorKey> set = new TreeSet<>(comparator);
            set.add(new ComparatorKey(1, "one"));
            final ImmutableNavigableSet<ComparatorKey> source = ImmutableNavigableSet.wrap(set);
            comparatorResults.put("nestedMap",
                    ImmutableMap.of("sets", new ArrayList<>(List.of(source, ImmutableNavigableSet.wrap(new TreeSet<>(comparator))))));
            comparatorDao.getNestedMap("nestedMap");
            source.first().label = "changed";
            final List<ImmutableNavigableSet<ComparatorKey>> copy = comparatorDao.getNestedMap("nestedMap").get("sets");
            assertSame(comparator, copy.get(0).comparator());
            assertSame(comparator, copy.get(1).comparator());
            assertEquals("one", copy.get(0).first().label);
        }

        @Test
        void preservesOptionalNullableAndNestedOptionalContainers() {
            final ImmutableSortedMap<ComparatorKey, ComparatorValue> source = comparatorKeyMap();
            final TreeMap<ComparatorKey, ComparatorValue> navigable = new TreeMap<>(source.comparator());
            navigable.putAll(source);
            comparatorResults.put("optional", u.Optional.of(ImmutableNavigableMap.wrap(navigable)));
            comparatorResults.put("nullable", u.Nullable.of(source));
            final TreeSet<ComparatorKey> keys = new TreeSet<>(source.comparator());
            keys.addAll(source.keySet());
            comparatorResults.put("jdkOptional", java.util.Optional.of(ImmutableSortedSet.wrap(keys)));
            comparatorResults.put("nestedOptional", ImmutableList.of(u.Optional.of(ImmutableSortedSet.wrap(keys))));
            comparatorDao.getOptional("optional");
            comparatorDao.getNullable("nullable");
            comparatorDao.getJdkOptional("jdkOptional");
            comparatorDao.getNestedOptional("nestedOptional");
            source.get(source.firstKey()).name = "changed";
            source.firstKey().label = "changed";
            assertSame(source.comparator(), comparatorDao.getOptional("optional").get().comparator());
            assertEquals("original", comparatorDao.getOptional("optional").get().firstEntry().getValue().name);
            assertSame(source.comparator(), comparatorDao.getNullable("nullable").get().comparator());
            assertSame(source.comparator(), comparatorDao.getJdkOptional("jdkOptional").get().comparator());
            assertSame(source.comparator(), comparatorDao.getNestedOptional("nestedOptional").get(0).get().comparator());
            assertEquals("two", comparatorDao.getJdkOptional("jdkOptional").get().first().label);
            assertEquals("two", comparatorDao.getNestedOptional("nestedOptional").get(0).get().first().label);
        }

        @Test
        void retainsEmptyAndPresentNullHolderSemantics() {
            comparatorResults.put("absent", u.Optional.empty());
            comparatorResults.put("jdkAbsent", java.util.Optional.empty());
            comparatorResults.put("presentNull", u.Nullable.of(null));
            assertEquals(false, comparatorDao.getOptional("absent").isPresent());
            assertEquals(false, comparatorDao.getOptional("absent").isPresent());
            assertEquals(false, comparatorDao.getJdkOptional("jdkAbsent").isPresent());
            assertEquals(true, comparatorDao.getNullable("presentNull").isPresent());
            assertNull(comparatorDao.getNullable("presentNull").get());
        }

        @Test
        void preservesOrdinaryHeterogeneousJsonValuesAlongsideSortedContainers() {
            comparatorResults.put("heterogeneous", ImmutableList.of(1L, "text", comparatorKeyMap()));
            comparatorDao.getHeterogeneous("heterogeneous");
            final ImmutableList<Object> copy = comparatorDao.getHeterogeneous("heterogeneous");
            assertEquals(Integer.class, copy.get(0).getClass());
            assertEquals(1, copy.get(0));
            assertEquals("text", copy.get(1));
            assertEquals(2, ((SortedMap<?, ?>) copy.get(2)).size());
        }

        @Test
        @SuppressWarnings("unchecked")
        void preservesSortedContainersInObjectArraysWithoutPromotingOtherValues() {
            final ImmutableSortedMap<ComparatorKey, ComparatorValue> child = comparatorKeyMap();
            comparatorResults.put("array", new Object[] { 1L, "text", null, child, new Object[] { 2L, child } });
            comparatorDao.getArray("array");
            child.get(child.firstKey()).name = "changed after write";
            final Object[] copy = comparatorDao.getArray("array");
            assertEquals(Object[].class, copy.getClass());
            assertEquals(Integer.class, copy[0].getClass());
            assertEquals("text", copy[1]);
            assertNull(copy[2]);
            final List<?> untypedArrayCopy = (List<?>) copy[4];
            assertEquals(Integer.class, untypedArrayCopy.get(0).getClass());
            assertEquals(2, untypedArrayCopy.get(0));
            assertSame(child.comparator(), ((SortedMap<?, ?>) untypedArrayCopy.get(1)).comparator());
            final SortedMap<ComparatorKey, Map<String, Object>> copiedChild = (SortedMap<ComparatorKey, Map<String, Object>>) copy[3];
            assertSame(child.comparator(), copiedChild.comparator());
            assertEquals("original", copiedChild.get(copiedChild.firstKey()).get("name"));
            copiedChild.get(copiedChild.firstKey()).put("name", "changed after read");
            final SortedMap<ComparatorKey, Map<String, Object>> next = (SortedMap<ComparatorKey, Map<String, Object>>) comparatorDao.getArray("array")[3];
            assertEquals("original", next.get(next.firstKey()).get("name"));

            final TreeMap<Long, ComparatorValue> typedMap = new TreeMap<>(Comparator.reverseOrder());
            typedMap.put(1L, new ComparatorValue(1, "typed"));
            final ImmutableSortedMap<Long, ComparatorValue>[] covariant = new ImmutableSortedMap[] { ImmutableSortedMap.wrap(typedMap) };
            comparatorResults.put("covariantArray", ImmutableList.wrap(Collections.singletonList(covariant)));
            comparatorDao.getCovariantArrays("covariantArray");
            typedMap.get(1L).name = "changed";
            final Map<Long, ComparatorValue>[] typedCopy = comparatorDao.getCovariantArrays("covariantArray").get(0);
            assertEquals(Map[].class, typedCopy.getClass());
            assertSame(typedMap.comparator(), ((SortedMap<?, ?>) typedCopy[0]).comparator());
            assertEquals("typed", typedCopy[0].get(1L).name);
        }

        @Test
        @SuppressWarnings("unchecked")
        void rootArraysParseUnresolvedElementsAsTheirRuntimeComponentType() {
            final TreeMap<Long, ComparatorValue> reverse = new TreeMap<>(Comparator.reverseOrder());
            reverse.put(1L, new ComparatorValue(1, "reverse"));
            reverse.put(2L, new ComparatorValue(2, "reverse"));
            final TreeMap<Long, ComparatorValue> natural = new TreeMap<>();
            natural.put(1L, new ComparatorValue(1, "natural"));
            natural.put(2L, new ComparatorValue(2, "natural"));
            comparatorResults.put("treeMapArray", new TreeMap[] { reverse, natural });
            comparatorDao.getArray("treeMapArray");
            reverse.get(1L).name = "changed after write";
            natural.get(1L).name = "changed after write";
            final Object[] copy = comparatorDao.getArray("treeMapArray");
            assertEquals(TreeMap[].class, copy.getClass());
            final TreeMap<Object, Map<String, Object>> copiedReverse = (TreeMap<Object, Map<String, Object>>) copy[0];
            final TreeMap<Object, Map<String, Object>> copiedNatural = (TreeMap<Object, Map<String, Object>>) copy[1];
            assertSame(reverse.comparator(), copiedReverse.comparator());
            assertNull(copiedNatural.comparator());
            assertEquals(List.of(2L, 1L), new ArrayList<>(copiedReverse.keySet()));
            assertEquals(List.of("1", "2"), copiedNatural.keySet().stream().map(String::valueOf).toList());
            assertNotSame(Long.class, copiedNatural.firstKey().getClass());
            assertEquals("reverse", copiedReverse.get(1L).get("name"));
            assertEquals("natural", copiedNatural.firstEntry().getValue().get("name"));
            copiedNatural.firstEntry().getValue().put("name", "changed after read");
            assertEquals("natural", ((TreeMap<Object, Map<String, Object>>) comparatorDao.getArray("treeMapArray")[1]).firstEntry().getValue().get("name"));
        }

        @Test
        @SuppressWarnings("unchecked")
        void unresolvedHolderValuesRetainJsonMapValueDefaults() {
            final TreeMap<Long, ComparatorValue> child = new TreeMap<>(Comparator.reverseOrder());
            child.put(1L, new ComparatorValue(1, "original"));
            comparatorResults.put("unknownOptional", u.Optional.of(ImmutableSortedMap.wrap(child)));
            comparatorDao.getUnknownOptional("unknownOptional");
            child.get(1L).name = "changed after write";
            final SortedMap<Long, Map<String, Object>> copy = (SortedMap<Long, Map<String, Object>>) comparatorDao.getUnknownOptional("unknownOptional").get();
            assertSame(child.comparator(), copy.comparator());
            assertEquals("original", copy.get(1L).get("name"));
            assertEquals(Integer.class, copy.get(1L).get("id").getClass());
            copy.get(1L).put("name", "changed after read");
            final SortedMap<Long, Map<String, Object>> next = (SortedMap<Long, Map<String, Object>>) comparatorDao.getUnknownOptional("unknownOptional").get();
            assertEquals("original", next.get(1L).get("name"));
        }

        @Test
        void unresolvedHoldersCopyPlainValuesThroughTheirRuntimeClass() {
            final ComparatorNames names = new ComparatorNames();
            names.add("a");
            comparatorResults.put("rawNames", u.Optional.of(names));
            comparatorResults.put("unknownNames", u.Optional.of(names));
            comparatorDao.getRawOptional("rawNames");
            comparatorDao.getUnknownOptional("unknownNames");
            names.add("added after write");
            for (final Object copy : new Object[] { comparatorDao.getRawOptional("rawNames").get(), comparatorDao.getUnknownOptional("unknownNames").get() }) {
                assertEquals(ComparatorNames.class, copy.getClass());
                assertEquals(List.of("a"), copy);
            }

            comparatorResults.put("rawCsv", u.Optional.of(ComparatorCsv.of("a,b")));
            comparatorResults.put("unknownCsv", u.Optional.of(ComparatorCsv.of("a,b")));
            for (final Runnable read : new Runnable[] { () -> comparatorDao.getRawOptional("rawCsv"), () -> comparatorDao.getUnknownOptional("unknownCsv") }) {
                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, read::run);
                assertTrue(failure.getMessage().contains("No default constructor"), failure.getMessage());
                assertTrue(failure.getMessage().contains("ComparatorCsv"), failure.getMessage());
            }
        }

        @TestFactory
        List<DynamicTest> unresolvedHoldersCopyEmptyRegisteredCollections() {
            assertTrue(Suppliers.registerForCollection(RegisteredFactoryList.class, () -> new RegisteredFactoryList("factory")));
            assertTrue(IntFunctions.registerForCollection(RegisteredFactoryList.class, capacity -> new RegisteredFactoryList("factory")));

            record HolderCase(String name, Function<RegisteredFactoryList, Object> wrap, Function<String, Object> read) {
            }

            final List<HolderCase> holders = List.of(new HolderCase("rawOptional", u.Optional::of, key -> comparatorDao.getRawOptional(key).get()),
                    new HolderCase("objectOptional", u.Optional::of, key -> comparatorDao.getUnknownOptional(key).get()),
                    new HolderCase("rawJdkOptional", java.util.Optional::of, key -> comparatorDao.getRawJdkOptional(key).get()),
                    new HolderCase("objectJdkOptional", java.util.Optional::of, key -> comparatorDao.getUnknownJdkOptional(key).get()),
                    new HolderCase("rawNullable", u.Nullable::of, key -> comparatorDao.getRawNullable(key).get()),
                    new HolderCase("objectNullable", u.Nullable::of, key -> comparatorDao.getUnknownNullable(key).get()));

            return holders.stream().map(holder -> dynamicTest(holder.name(), () -> {
                final String key = "emptyFactory_" + holder.name();
                final RegisteredFactoryList source = new RegisteredFactoryList("source");
                comparatorResults.put(key, holder.wrap().apply(source));
                holder.read().apply(key);
                source.add("changed after write");

                RegisteredFactoryList previous = source;
                for (int read = 0; read < 3; read++) {
                    final RegisteredFactoryList copy = assertInstanceOf(RegisteredFactoryList.class, holder.read().apply(key));
                    assertNotSame(source, copy);
                    assertNotSame(previous, copy);
                    assertEquals("factory", copy.getConstructorState());
                    assertTrue(copy.isEmpty());
                    copy.add("changed after read");
                    previous = copy;
                }
            })).toList();
        }

        @Test
        void nullAndEmptyHolderSiblingsRetainJsonElementSemantics() {
            final TreeSet<ComparatorKey> keys = new TreeSet<>(Comparator.comparingInt(ComparatorKey::getCode).reversed());
            keys.add(new ComparatorKey(1, "one"));
            final ImmutableSortedSet<ComparatorKey> child = ImmutableSortedSet.wrap(keys);
            comparatorResults.put("optionalSiblings", ImmutableList.wrap(Arrays.asList(null, u.Optional.empty(), u.Optional.of(child))));
            comparatorResults.put("nullableSiblings", ImmutableList.wrap(Arrays.asList(null, u.Nullable.empty(), u.Nullable.of(null), u.Nullable.of(child))));
            comparatorResults.put("jdkOptionalSiblings", ImmutableList.wrap(Arrays.asList(null, java.util.Optional.empty(), java.util.Optional.of(child))));
            comparatorDao.getNestedOptional("optionalSiblings");
            comparatorDao.getNestedNullable("nullableSiblings");
            comparatorDao.getNestedJdkOptional("jdkOptionalSiblings");
            final ImmutableList<u.Optional<ImmutableSortedSet<ComparatorKey>>> optionalCopy = comparatorDao.getNestedOptional("optionalSiblings");
            assertEquals(false, optionalCopy.get(0).isPresent());
            assertEquals(false, optionalCopy.get(1).isPresent());
            assertSame(keys.comparator(), optionalCopy.get(2).get().comparator());
            final ImmutableList<u.Nullable<ImmutableSortedSet<ComparatorKey>>> nullableCopy = comparatorDao.getNestedNullable("nullableSiblings");
            assertEquals(false, nullableCopy.get(0).isPresent());
            assertEquals(false, nullableCopy.get(1).isPresent());
            assertEquals(u.Nullable.of(null), nullableCopy.get(2));
            assertSame(keys.comparator(), nullableCopy.get(3).get().comparator());
            final ImmutableList<java.util.Optional<ImmutableSortedSet<ComparatorKey>>> jdkCopy = comparatorDao.getNestedJdkOptional("jdkOptionalSiblings");
            assertEquals(false, jdkCopy.get(0).isPresent());
            assertEquals(false, jdkCopy.get(1).isPresent());
            assertSame(keys.comparator(), jdkCopy.get(2).get().comparator());
        }

        @Test
        void preservesSortedContainersUsedAsMapKeys() {
            final TreeSet<ComparatorKey> keys = new TreeSet<>(Comparator.comparingInt(ComparatorKey::getCode).reversed());
            keys.add(new ComparatorKey(1, "one"));
            keys.add(new ComparatorKey(2, "two"));
            final ImmutableSortedSet<ComparatorKey> child = ImmutableSortedSet.wrap(keys);
            final ComparatorValue value = new ComparatorValue(1, "original");
            comparatorResults.put("sortedKeys", ImmutableMap.of(child, value));
            comparatorDao.getSortedKeys("sortedKeys");
            keys.first().label = "changed after write";
            value.name = "changed after write";
            final ImmutableMap<ImmutableSortedSet<ComparatorKey>, ComparatorValue> copy = comparatorDao.getSortedKeys("sortedKeys");
            final ImmutableSortedSet<ComparatorKey> copiedKeys = copy.keySet().iterator().next();
            assertSame(keys.comparator(), copiedKeys.comparator());
            assertEquals("two", copiedKeys.first().label);
            assertEquals("original", copy.values().iterator().next().name);
            copiedKeys.first().label = "changed after read";
            copy.values().iterator().next().name = "changed after read";
            final ImmutableMap<ImmutableSortedSet<ComparatorKey>, ComparatorValue> next = comparatorDao.getSortedKeys("sortedKeys");
            assertEquals("two", next.keySet().iterator().next().first().label);
            assertEquals("original", next.values().iterator().next().name);
        }

        @Test
        void leavesBeanPropertySerializationWithTheExistingJsonParser() {
            final BeanWithSortedProperty bean = new BeanWithSortedProperty();
            final TreeMap<Long, ComparatorValue> map = new TreeMap<>(Comparator.reverseOrder());
            map.put(1L, new ComparatorValue(1, "one"));
            map.put(2L, new ComparatorValue(2, "two"));
            bean.items = ImmutableSortedMap.wrap(map);
            comparatorResults.put("beanProperty", ImmutableList.of(bean));
            comparatorDao.getBeans("beanProperty");
            final BeanWithSortedProperty copy = comparatorDao.getBeans("beanProperty").get(0);
            assertNull(copy.items.comparator());
            assertEquals(1L, copy.items.firstKey());
            assertNotSame(bean, copy);
        }

        private Object cached(final ComparatorFamily family, final String key, final Object source) {
            comparatorResults.put(key, source);
            family.get(key);
            return family.get(key);
        }

        private List<?> orderedKeys(final Object value) {
            return value instanceof Map<?, ?> map ? new ArrayList<>(map.keySet()) : new ArrayList<>((Collection<?>) value);
        }

        private Comparator<?> comparator(final Object value) {
            return value instanceof SortedMap<?, ?> map ? map.comparator() : ((SortedSet<?>) value).comparator();
        }
    }

    // ---- Sorted subclasses with fresh comparators ----

    private static final Map<String, Object> subclassResults = new LinkedHashMap<>();
    private static final Map<String, Integer> subclassInvocations = new LinkedHashMap<>();
    private static final Comparator<Object> sharedSubclassComparator = new StateComparator(new ConstructorState(SubclassPolicy.ASCENDING));
    private static SubclassPolicy constructionPolicy = SubclassPolicy.ASCENDING;
    private static Object constructorSeed;

    public static class SubclassValue {
        @Id
        private long id;
        private String name;

        public SubclassValue() {
        }

        SubclassValue(final long id, final String name) {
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

    private enum SubclassPolicy {
        ASCENDING, REVERSED, DECIMAL_SCALE, DECIMAL_VALUE, SHARED_ASCENDING
    }

    private static final class ConstructorState {
        final SubclassPolicy policy;
        String note = "constructed";
        Map<Object, Boolean> allowedValues;
        RuntimeException comparisonFailure;

        ConstructorState(final SubclassPolicy policy) {
            this.policy = policy;
        }
    }

    private static final class StateComparator implements Comparator<Object> {
        final ConstructorState owner;

        StateComparator(final ConstructorState owner) {
            this.owner = owner;
        }

        @Override
        public int compare(final Object left, final Object right) {
            if (owner.allowedValues != null && (!owner.allowedValues.containsKey(left) || !owner.allowedValues.containsKey(right))) {
                throw owner.comparisonFailure;
            }
            return switch (owner.policy) {
                case DECIMAL_SCALE -> Integer.compare(((BigDecimal) left).scale(), ((BigDecimal) right).scale());
                case DECIMAL_VALUE -> ((BigDecimal) left).compareTo((BigDecimal) right);
                case REVERSED -> Long.compare(subclassIdOf(right), subclassIdOf(left));
                default -> Long.compare(subclassIdOf(left), subclassIdOf(right));
            };
        }
    }

    private static long subclassIdOf(final Object value) {
        return value instanceof SubclassValue ? ((SubclassValue) value).id : ((Number) value).longValue();
    }

    public static class FreshMap<K, V> extends TreeMap<K, V> {
        private static final long serialVersionUID = 1L;
        final ConstructorState constructorState;

        public FreshMap() {
            this(new ConstructorState(constructionPolicy));
        }

        @SuppressWarnings("unchecked")
        private FreshMap(final ConstructorState state) {
            super((Comparator<? super K>) (state.policy == SubclassPolicy.SHARED_ASCENDING ? sharedSubclassComparator : new StateComparator(state)));
            constructorState = state;
            if (constructorSeed != null) {
                put((K) constructorSeed, (V) new SubclassValue(0, "constructor seed"));
            }
        }
    }

    public static class FreshSet<E> extends TreeSet<E> {
        private static final long serialVersionUID = 1L;
        final ConstructorState constructorState;

        public FreshSet() {
            this(new ConstructorState(constructionPolicy));
        }

        @SuppressWarnings("unchecked")
        private FreshSet(final ConstructorState state) {
            super((Comparator<? super E>) (state.policy == SubclassPolicy.SHARED_ASCENDING ? sharedSubclassComparator : new StateComparator(state)));
            constructorState = state;
            if (constructorSeed != null) {
                add((E) constructorSeed);
            }
        }
    }

    private static Object subclassResult(final String key) {
        subclassInvocations.merge(key, 1, Integer::sum);
        return subclassResults.get(key);
    }

    @SuppressWarnings("unchecked")
    public interface SortedSubclassCacheDao extends NonUpdateCrudDao<SubclassValue, Long, SortedSubclassCacheDao> {
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default FreshMap<Long, SubclassValue> getMap(final String key) {
            return (FreshMap<Long, SubclassValue>) subclassResult(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default FreshSet<SubclassValue> getSet(final String key) {
            return (FreshSet<SubclassValue>) subclassResult(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<FreshMap<Long, SubclassValue>> getMapList(final String key) {
            return (List<FreshMap<Long, SubclassValue>>) subclassResult(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<FreshSet<SubclassValue>> getSetList(final String key) {
            return (List<FreshSet<SubclassValue>>) subclassResult(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default FreshMap<BigDecimal, SubclassValue> getDecimalMap(final String key) {
            return (FreshMap<BigDecimal, SubclassValue>) subclassResult(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default FreshSet<BigDecimal> getDecimalSet(final String key) {
            return (FreshSet<BigDecimal>) subclassResult(key);
        }
    }

    @Nested
    @Execution(ExecutionMode.SAME_THREAD)
    @TestInstance(Lifecycle.PER_CLASS)
    class SortedSubclass {
        private com.zaxxer.hikari.HikariDataSource dataSource;
        private SortedSubclassCacheDao dao;

        @BeforeAll
        void setUp() {
            dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:json_sorted_subclass_review", "sa", "");
            dao = JdbcUtil.createDao(SortedSubclassCacheDao.class, dataSource);
        }

        @AfterAll
        void tearDown() {
            dataSource.close();
            subclassResults.clear();
            subclassInvocations.clear();
            constructorSeed = null;
            constructionPolicy = SubclassPolicy.ASCENDING;
        }

        @TestFactory
        List<DynamicTest> equivalentFreshComparatorsRetainConstructorAndCacheIsolation() {
            final List<DynamicTest> tests = new ArrayList<>();
            for (final boolean map : List.of(true, false)) {
                for (final boolean nested : List.of(false, true)) {
                    for (final int size : List.of(0, 1, 3)) {
                        final String key = "equivalent-" + family(map) + "-" + (nested ? "list-" : "root-") + size;
                        tests.add(dynamicTest(key, () -> checkEquivalentCopy(key, map, nested, size)));
                    }
                }
            }
            return tests;
        }

        @TestFactory
        List<DynamicTest> unchangedComparatorIdentityRemainsSupported() {
            final List<DynamicTest> tests = new ArrayList<>();
            for (final boolean map : List.of(true, false)) {
                final String key = "shared-" + family(map);
                tests.add(dynamicTest(key, () -> {
                    configure(SubclassPolicy.SHARED_ASCENDING, null);
                    final Object source = ordinarySource(map, 2);
                    subclassResults.put(key, source);
                    final Supplier<?> call = ordinaryCall(key, map, false);
                    assertSame(source, call.get());
                    mutateValuesAndAddEntry(source);
                    final Object copy = call.get();
                    assertSame(sharedSubclassComparator, comparator(copy));
                    assertOrdinaryContents(copy, 2);
                    assertNotSame(state(source), state(copy));
                    mutateValuesAndAddEntry(copy);
                    assertOrdinaryContents(call.get(), 2);
                    assertEquals(1, subclassInvocations.get(key));
                }));
            }
            return tests;
        }

        @TestFactory
        List<DynamicTest> emptyAndSingletonSnapshotsDoNotRequireUniversalComparatorEquivalence() {
            final List<DynamicTest> tests = new ArrayList<>();
            for (final boolean map : List.of(true, false)) {
                for (final int size : List.of(0, 1)) {
                    final String key = "snapshot-" + family(map) + "-" + size;
                    tests.add(dynamicTest(key, () -> {
                        configure(SubclassPolicy.ASCENDING, null);
                        final Object source = ordinarySource(map, size);
                        subclassResults.put(key, source);
                        configure(SubclassPolicy.REVERSED, null);
                        final Supplier<?> call = ordinaryCall(key, map, false);
                        assertSame(source, call.get());
                        final Object copy = call.get();
                        assertOrdinaryContents(copy, size);
                        final Object first = map ? 1L : new SubclassValue(1, "one");
                        final Object second = map ? 2L : new SubclassValue(2, "two");
                        assertTrue(comparator(source).compare(first, second) < 0);
                        assertTrue(comparator(copy).compare(first, second) > 0);
                        assertSame(state(copy), ((StateComparator) comparator(copy)).owner);
                        assertNotSame(state(source), state(copy));
                        assertEquals(1, subclassInvocations.get(key));
                    }));
                }
            }
            return tests;
        }

        @TestFactory
        List<DynamicTest> changedOrderOrCollapsedEntriesFailOnCacheWritesAndReads() {
            final List<DynamicTest> tests = new ArrayList<>();
            for (final boolean map : List.of(true, false)) {
                for (final boolean read : List.of(false, true)) {
                    for (final boolean decimals : List.of(false, true)) {
                        final String key = "reject-" + family(map) + "-" + (read ? "read-" : "write-") + (decimals ? "size" : "order");
                        tests.add(dynamicTest(key, () -> checkRejectedCopy(key, map, read, decimals, false)));
                    }
                }
            }
            return tests;
        }

        @TestFactory
        List<DynamicTest> constructorEntriesAreAllowedWhenTheyPreserveTheSnapshot() {
            final List<DynamicTest> tests = new ArrayList<>();
            for (final boolean map : List.of(true, false)) {
                final String key = "seed-compatible-" + family(map);
                tests.add(dynamicTest(key, () -> {
                    configure(SubclassPolicy.DECIMAL_SCALE, new BigDecimal("1.0"));
                    final Object source = decimalSource(map);
                    subclassResults.put(key, source);
                    final Supplier<?> call = decimalCall(key, map);
                    assertSame(source, call.get());
                    final Object copy = call.get();
                    assertDecimalContents(copy);
                    assertNotSame(state(source), state(copy));
                    clear(copy);
                    assertDecimalContents(call.get());
                    assertEquals(1, subclassInvocations.get(key));
                }));
            }
            return tests;
        }

        @TestFactory
        List<DynamicTest> constructorEntriesCannotMaskLostKeysWithTheSameSize() {
            final List<DynamicTest> tests = new ArrayList<>();
            for (final boolean map : List.of(true, false)) {
                for (final boolean read : List.of(false, true)) {
                    final String key = "seed-reject-" + family(map) + "-" + (read ? "read" : "write");
                    tests.add(dynamicTest(key, () -> checkRejectedCopy(key, map, read, true, true)));
                }
            }
            return tests;
        }

        @Test
        @SuppressWarnings("unchecked")
        void comparisonFailureRetainsItsCauseAndDoesNotInstallACacheEntry() {
            final String key = "source-comparator-rejects-copy";
            configure(SubclassPolicy.ASCENDING, null);
            final FreshSet<SubclassValue> source = (FreshSet<SubclassValue>) ordinarySource(false, 2);
            final ConstructorState state = source.constructorState;
            state.allowedValues = new IdentityHashMap<>();
            source.forEach(value -> state.allowedValues.put(value, Boolean.TRUE));
            state.comparisonFailure = new IllegalStateException("The source comparator accepts only its original values");
            subclassResults.put(key, source);

            final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, () -> dao.getSet(key));
            assertSame(state.comparisonFailure, failure.getCause());
            assertTrue(failure.getMessage().contains(FreshSet.class.getName()), failure::getMessage);
            assertEquals(1, subclassInvocations.get(key));

            state.allowedValues = null;
            assertSame(source, dao.getSet(key));
            assertOrdinaryContents(dao.getSet(key), 2);
            assertEquals(2, subclassInvocations.get(key));
        }

        private void checkEquivalentCopy(final String key, final boolean map, final boolean nested, final int size) {
            configure(SubclassPolicy.ASCENDING, null);
            final Object source = ordinarySource(map, size);
            final Object supplied = nested ? new ArrayList<>(List.of(source)) : source;
            subclassResults.put(key, supplied);
            final Supplier<?> call = ordinaryCall(key, map, nested);
            assertSame(supplied, call.get());
            mutateValuesAndAddEntry(source);
            state(source).note = "source state changed";
            if (nested) {
                ((List<?>) supplied).clear();
            }

            final Object returned = call.get();
            final Object copy = child(returned, nested);
            assertEquals(source.getClass(), copy.getClass());
            assertNotSame(source, copy);
            assertOrdinaryContents(copy, size);
            assertNotSame(comparator(source), comparator(copy));
            assertFalse(comparator(source).equals(comparator(copy)));
            assertNotSame(state(source), state(copy));
            assertEquals("constructed", state(copy).note);
            assertSame(state(copy), ((StateComparator) comparator(copy)).owner);

            mutateValuesAndAddEntry(copy);
            state(copy).note = "returned state changed";
            if (nested) {
                ((List<?>) returned).clear();
            }
            final Object next = child(call.get(), nested);
            assertOrdinaryContents(next, size);
            assertNotSame(state(copy), state(next));
            assertEquals("constructed", state(next).note);
            assertEquals("source state changed", state(source).note);
            assertSame(state(next), ((StateComparator) comparator(next)).owner);
            assertEquals(1, subclassInvocations.get(key));
        }

        private void checkRejectedCopy(final String key, final boolean map, final boolean read, final boolean decimals, final boolean seed) {
            final SubclassPolicy originalPolicy = decimals ? SubclassPolicy.DECIMAL_SCALE : SubclassPolicy.ASCENDING;
            configure(originalPolicy, null);
            final Object source = decimals ? decimalSource(map) : ordinarySource(map, 2);
            subclassResults.put(key, source);
            final Supplier<?> call = decimals ? decimalCall(key, map) : ordinaryCall(key, map, false);
            if (read) {
                assertSame(source, call.get());
            }

            configure(decimals ? SubclassPolicy.DECIMAL_VALUE : SubclassPolicy.REVERSED, seed ? new BigDecimal("2.000") : null);
            final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, call::get);
            assertTrue(failure.getMessage().contains(decimals && !seed ? "changed the size" : "changed the order"), failure::getMessage);
            assertEquals(1, subclassInvocations.get(key));

            configure(originalPolicy, null);
            final Object recovered = call.get();
            final Object next = call.get();
            if (decimals) {
                assertDecimalContents(recovered);
                assertDecimalContents(next);
            } else {
                assertOrdinaryContents(recovered, 2);
                assertOrdinaryContents(next, 2);
            }
            assertEquals(read ? 1 : 2, subclassInvocations.get(key));
        }

        private void configure(final SubclassPolicy policy, final Object seed) {
            constructionPolicy = policy;
            constructorSeed = seed;
        }

        private String family(final boolean map) {
            return map ? "map" : "set";
        }

        private Object ordinarySource(final boolean map, final int size) {
            if (map) {
                final FreshMap<Long, SubclassValue> source = new FreshMap<>();
                for (int i = size; i > 0; i--) {
                    source.put((long) i, new SubclassValue(i, "v" + i));
                }
                return source;
            }
            final FreshSet<SubclassValue> source = new FreshSet<>();
            for (int i = size; i > 0; i--) {
                source.add(new SubclassValue(i, "v" + i));
            }
            return source;
        }

        private Object decimalSource(final boolean map) {
            if (map) {
                final FreshMap<BigDecimal, SubclassValue> source = new FreshMap<>();
                source.put(new BigDecimal("1.0"), new SubclassValue(1, "v1"));
                source.put(new BigDecimal("1.00"), new SubclassValue(2, "v2"));
                return source;
            }
            final FreshSet<BigDecimal> source = new FreshSet<>();
            source.add(new BigDecimal("1.0"));
            source.add(new BigDecimal("1.00"));
            return source;
        }

        private Supplier<?> ordinaryCall(final String key, final boolean map, final boolean nested) {
            return nested ? map ? () -> dao.getMapList(key) : () -> dao.getSetList(key) : map ? () -> dao.getMap(key) : () -> dao.getSet(key);
        }

        private Supplier<?> decimalCall(final String key, final boolean map) {
            return map ? () -> dao.getDecimalMap(key) : () -> dao.getDecimalSet(key);
        }

        private Object child(final Object result, final boolean nested) {
            if (nested) {
                assertEquals(1, ((List<?>) result).size());
                return ((List<?>) result).get(0);
            }
            return result;
        }

        private ConstructorState state(final Object value) {
            return value instanceof FreshMap<?, ?> ? ((FreshMap<?, ?>) value).constructorState : ((FreshSet<?>) value).constructorState;
        }

        @SuppressWarnings("unchecked")
        private Comparator<Object> comparator(final Object value) {
            return (Comparator<Object>) (value instanceof FreshMap<?, ?> ? ((FreshMap<?, ?>) value).comparator() : ((FreshSet<?>) value).comparator());
        }

        @SuppressWarnings("unchecked")
        private void mutateValuesAndAddEntry(final Object value) {
            if (value instanceof FreshMap<?, ?>) {
                final FreshMap<Long, SubclassValue> map = (FreshMap<Long, SubclassValue>) value;
                map.values().forEach(item -> item.name = "changed");
                map.put(99L, new SubclassValue(99, "added"));
            } else {
                final FreshSet<SubclassValue> set = (FreshSet<SubclassValue>) value;
                set.forEach(item -> item.name = "changed");
                set.add(new SubclassValue(99, "added"));
            }
        }

        private void assertOrdinaryContents(final Object value, final int size) {
            final Collection<?> elements = value instanceof Map<?, ?> ? ((Map<?, ?>) value).values() : (Collection<?>) value;
            assertEquals(size, elements.size());
            int id = 1;
            for (final Object element : elements) {
                final SubclassValue item = (SubclassValue) element;
                assertEquals(id, item.id);
                assertEquals("v" + id, item.name);
                id++;
            }
            if (value instanceof Map<?, ?>) {
                assertEquals(elements.stream().map(element -> ((SubclassValue) element).id).toList(), new ArrayList<>(((Map<?, ?>) value).keySet()));
            }
        }

        private void assertDecimalContents(final Object value) {
            final Collection<?> keys = value instanceof Map<?, ?> ? ((Map<?, ?>) value).keySet() : (Collection<?>) value;
            assertEquals(List.of(new BigDecimal("1.0"), new BigDecimal("1.00")), new ArrayList<>(keys));
            if (value instanceof Map<?, ?>) {
                assertEquals("v1", ((SubclassValue) ((Map<?, ?>) value).get(new BigDecimal("1.0"))).name);
                assertEquals("v2", ((SubclassValue) ((Map<?, ?>) value).get(new BigDecimal("1.00"))).name);
            }
        }

        private void clear(final Object value) {
            if (value instanceof Map<?, ?>) {
                ((Map<?, ?>) value).clear();
            } else {
                ((Collection<?>) value).clear();
            }
        }
    }

    // ---- Date, Timestamp, Calendar & java.time precision ----

    private static final Map<String, Object> dateResults = new HashMap<>();

    public static class DateValue {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    public static class SubDate extends Date {
        private static final long serialVersionUID = 1L;

        public SubDate() {
        }

        public SubDate(final long time) {
            super(time);
        }
    }

    public static class SubSqlDate extends java.sql.Date {
        private static final long serialVersionUID = 1L;

        public SubSqlDate(final long time) {
            super(time);
        }
    }

    public static class SubTime extends java.sql.Time {
        private static final long serialVersionUID = 1L;

        public SubTime(final long time) {
            super(time);
        }
    }

    public static class DatedValue extends DateValue {
        private Date when;

        public Date getWhen() {
            return when;
        }

        public void setWhen(final Date when) {
            this.when = when;
        }
    }

    public static class ReverseDateMap extends TreeMap<Date, String> {
        private static final long serialVersionUID = 1L;

        public ReverseDateMap() {
            super(Collections.reverseOrder());
        }
    }

    @SuppressWarnings("unchecked")
    public interface DatePrecisionCacheDao extends NonUpdateCrudDao<DateValue, Long, DatePrecisionCacheDao> {
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Date getDate(final String key) {
            return (Date) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default SubDate getSubDate(final String key) {
            return (SubDate) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Optional<Date> getOptional(final String key) {
            return (u.Optional<Date>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<u.Optional<SubDate>> getNestedDates(final String key) {
            return (List<u.Optional<SubDate>>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<SubDate> getDates(final String key) {
            return (List<SubDate>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<String, SubDate> getDateValues(final String key) {
            return (Map<String, SubDate>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default <V> u.Nullable<V> getNullable(final String key) {
            return (u.Nullable<V>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default java.util.Optional<Date> getJdkOptional(final String key) {
            return (java.util.Optional<Date>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<Date, String> getDateKeyed(final String key) {
            return (Map<Date, String>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default <K, V> Map<K, V> getUntyped(final String key) {
            return (Map<K, V>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<Map<Date, String>> getNested(final String key) {
            return (List<Map<Date, String>>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<Map<Object, String>> getNestedUntyped(final String key) {
            return (List<Map<Object, String>>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<DatedValue> getDatedValues(final String key) {
            return (List<DatedValue>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Dataset getDataset(final String key) {
            return (Dataset) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default TreeMap<Date, String> getSorted(final String key) {
            return (TreeMap<Date, String>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Optional<Map<Date, String>> getOptionalMap(final String key) {
            return (u.Optional<Map<Date, String>>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ReverseDateMap getReverseDateMap(final String key) {
            return (ReverseDateMap) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableMap<Date, String> getImmutable(final String key) {
            return (ImmutableMap<Date, String>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<String, Map<Date, String>> getMapValued(final String key) {
            return (Map<String, Map<Date, String>>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Timestamp getTimestamp(final String key) {
            return (Timestamp) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Period getPeriod(final String key) {
            return (Period) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<Object> getObjects(final String key) {
            return (List<Object>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<ZonedDateTime> getZoned(final String key) {
            return (List<ZonedDateTime>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Set<Instant> getInstants(final String key) {
            return (Set<Instant>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Timestamp[] getTimestampArray(final String key) {
            return (Timestamp[]) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<Map<String, Object>> getRows(final String key) {
            return (List<Map<String, Object>>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<Instant, Calendar> getInstantKeyed(final String key) {
            return (Map<Instant, Calendar>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default TreeMap<Timestamp, OffsetDateTime> getSortedTimestampKeyed(final String key) {
            return (TreeMap<Timestamp, OffsetDateTime>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Optional<Timestamp> getOptionalTimestamp(final String key) {
            return (u.Optional<Timestamp>) dateResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default java.util.Optional<List<OffsetTime>> getJdkOptionalOffsetTimes(final String key) {
            return (java.util.Optional<List<OffsetTime>>) dateResults.get(key);
        }
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class DatePrecision {
        private static final long MILLIS = 123456789L;
        private static final ZoneId ZONE = ZoneId.systemDefault().equals(ZoneId.of("Asia/Tokyo")) ? ZoneId.of("Europe/Paris") : ZoneId.of("Asia/Tokyo");
        private static final ZoneOffset OFFSET = ZONE.getRules().getOffset(Instant.ofEpochSecond(1_600_000_000L));

        private com.zaxxer.hikari.HikariDataSource dataSource;
        private DatePrecisionCacheDao dao;

        @BeforeAll
        void setUp() {
            dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:json_date_precision", "sa", "");
            dao = JdbcUtil.createDao(DatePrecisionCacheDao.class, dataSource);
        }

        @AfterAll
        void tearDown() {
            dataSource.close();
            dateResults.clear();
        }

        private <T> T cached(final String key, final T source, final Supplier<T> call) {
            dateResults.put(key, source);
            assertSame(source, call.get());
            dateResults.put(key, null);
            final T cached = call.get();
            assertNotSame(source, cached);
            return cached;
        }

        private Map<Date, String> dateKeyedMap(final boolean withNullKey) {
            final Map<Date, String> map = new LinkedHashMap<>();
            map.put(new Date(MILLIS), "a");
            map.put(new Date(MILLIS + 1000), "b");
            if (withNullKey) {
                map.put(null, "none");
            }
            return map;
        }

        private Timestamp timestamp(final int nanos) {
            final Timestamp timestamp = new Timestamp(MILLIS);
            timestamp.setNanos(nanos);
            return timestamp;
        }

        private Calendar calendar() {
            final Calendar calendar = new GregorianCalendar(TimeZone.getTimeZone(ZONE));
            calendar.setTimeInMillis(MILLIS);
            return calendar;
        }

        private ZonedDateTime zoned() {
            return ZonedDateTime.of(2020, 1, 2, 3, 4, 5, 123_456_789, ZONE);
        }

        private void assertSameCalendar(final Calendar expected, final Object actual) {
            assertNotSame(expected, actual);
            assertEquals(expected.getClass(), actual.getClass());
            assertEquals(expected.getTimeInMillis(), ((Calendar) actual).getTimeInMillis());
            assertEquals(expected.getTimeZone().getID(), ((Calendar) actual).getTimeZone().getID());
        }

        @Test
        void rootDateKeepsItsMilliseconds() {
            final Date cached = cached("root", new Date(MILLIS), () -> dao.getDate("root"));
            assertEquals(MILLIS, cached.getTime());
            assertEquals(Date.class, cached.getClass());
        }

        @Test
        void rootDateSubclassKeepsItsMillisecondsAndClass() {
            final SubDate cached = cached("subclass", new SubDate(MILLIS), () -> dao.getSubDate("subclass"));
            assertEquals(SubDate.class, cached.getClass());
            assertEquals(MILLIS, cached.getTime());
        }

        @Test
        void heldDatesKeepTheirMilliseconds() {
            assertEquals(MILLIS, cached("optional", u.Optional.of(new Date(MILLIS)), () -> dao.getOptional("optional")).get().getTime());
            assertEquals(MILLIS, cached("nullable", u.Nullable.of(new Date(MILLIS)), () -> dao.<Date> getNullable("nullable")).get().getTime());
            assertEquals(MILLIS, cached("jdkOptional", java.util.Optional.of(new Date(MILLIS)), () -> dao.getJdkOptional("jdkOptional")).get().getTime());
        }

        @Test
        void nestedHeldDateKeepsItsTypeAndMilliseconds() {
            final SubDate source = new SubDate(MILLIS);
            final List<u.Optional<SubDate>> result = cached("nestedDate", new ArrayList<>(List.of(u.Optional.of(source))),
                    () -> dao.getNestedDates("nestedDate"));
            final SubDate copy = result.getFirst().get();
            assertNotSame(source, copy);
            assertEquals(MILLIS, copy.getTime());
        }

        @Test
        void dateSubclassSurvivesCollectionAndMapCopies() {
            final SubDate source = new SubDate(MILLIS);
            final List<SubDate> list = cached("dates", new ArrayList<>(List.of(source)), () -> dao.getDates("dates"));
            final Map<String, SubDate> map = cached("dateValues", new HashMap<>(Map.of("date", source)), () -> dao.getDateValues("dateValues"));
            assertNotSame(source, list.getFirst());
            assertEquals(MILLIS, list.getFirst().getTime());
            assertNotSame(source, map.get("date"));
            assertEquals(MILLIS, map.get("date").getTime());
        }

        @Test
        void dateSubclassMapKeysFollowTheDeclaredKeyType() {
            for (final Date source : List.of(new SubDate(MILLIS), new SubSqlDate(MILLIS), new SubTime(MILLIS))) {
                final String name = source.getClass().getSimpleName();
                final Date typed = cached("typed" + name, new ArrayList<>(List.of(new HashMap<>(Map.of(source, "a")))), () -> dao.getNested("typed" + name))
                        .getFirst()
                        .keySet()
                        .iterator()
                        .next();
                assertNotSame(source, typed);
                assertEquals(source.getClass(), typed.getClass());
                assertEquals(MILLIS, typed.getTime());

                final Map<Object, String> untypedKeys = new HashMap<>();
                untypedKeys.put(source, "a");
                final Object untyped = cached("untyped" + name, new ArrayList<>(List.of(untypedKeys)), () -> dao.getNestedUntyped("untyped" + name)).getFirst()
                        .keySet()
                        .iterator()
                        .next();
                assertEquals(String.class, untyped.getClass(), name);
            }
        }

        @Test
        void dateSubclassInABeanPropertyOrDatasetBecomesAPlainDate() {
            final DatedValue value = new DatedValue();
            value.setWhen(new SubDate(MILLIS));
            final Date property = cached("datedValues", new ArrayList<>(List.of(value)), () -> dao.getDatedValues("datedValues")).getFirst().getWhen();
            assertEquals(Date.class, property.getClass());
            assertEquals(MILLIS, property.getTime());

            final Dataset dataset = Dataset.rows(List.of("d"), List.of(List.<Object> of(new SubDate(MILLIS))));
            final Date cell = cached("dataset", dataset, () -> dao.getDataset("dataset")).get(0, 0);
            assertEquals(Date.class, cell.getClass());
            assertEquals(MILLIS, cell.getTime());
        }

        @Test
        void mapDateKeysKeepTheirMilliseconds() {
            final Map<Date, String> source = dateKeyedMap(false);
            final Map<Date, String> cached = cached("map", source, () -> dao.getDateKeyed("map"));

            assertEquals(source, cached);
            assertEquals(new ArrayList<>(source.keySet()), new ArrayList<>(cached.keySet()));
            assertEquals("a", cached.get(new Date(MILLIS)));

            final Map<Date, String> withNullKey = dateKeyedMap(true);
            assertEquals(withNullKey, cached("mapWithNullKey", withNullKey, () -> dao.getDateKeyed("mapWithNullKey")));
            assertEquals(source, cached("untyped", source, () -> dao.<Date, String> getUntyped("untyped")));
        }

        @Test
        void nestedAndSortedMapDateKeysKeepTheirMilliseconds() {
            final Map<Date, String> child = dateKeyedMap(false);
            assertEquals(List.of(child), cached("nested", new ArrayList<>(List.of(child)), () -> dao.getNested("nested")));

            final TreeMap<Date, String> sorted = new TreeMap<>(child);
            final TreeMap<Date, String> cachedSorted = cached("sorted", sorted, () -> dao.getSorted("sorted"));
            assertEquals(sorted, cachedSorted);
            assertEquals(MILLIS, cachedSorted.firstKey().getTime());

            assertEquals(child, cached("optionalMap", u.Optional.of(child), () -> dao.getOptionalMap("optionalMap")).get());

            final Map<String, Map<Date, String>> mapValued = new HashMap<>(Map.of("child", child));
            assertEquals(mapValued, cached("mapValued", mapValued, () -> dao.getMapValued("mapValued")));
        }

        @Test
        void comparatorSortedAndImmutableMapDateKeysKeepTheirMilliseconds() {
            final TreeMap<Date, String> reversed = new TreeMap<>(Collections.reverseOrder());
            reversed.putAll(dateKeyedMap(false));
            final TreeMap<Date, String> cachedReversed = cached("reversed", reversed, () -> dao.getSorted("reversed"));
            assertEquals(reversed, cachedReversed);
            assertSame(reversed.comparator(), cachedReversed.comparator());
            assertEquals(MILLIS + 1000, cachedReversed.firstKey().getTime());

            final ReverseDateMap custom = new ReverseDateMap();
            custom.putAll(dateKeyedMap(false));
            final ReverseDateMap cachedCustom = cached("custom", custom, () -> dao.getReverseDateMap("custom"));
            assertEquals(custom, cachedCustom);
            assertEquals(new ArrayList<>(custom.keySet()), new ArrayList<>(cachedCustom.keySet()));

            final ImmutableMap<Date, String> immutable = ImmutableMap.wrap(dateKeyedMap(false));
            final ImmutableMap<Date, String> cachedImmutable = cached("immutable", immutable, () -> dao.getImmutable("immutable"));
            assertEquals(immutable, cachedImmutable);
            assertEquals(new ArrayList<>(immutable.keySet()), new ArrayList<>(cachedImmutable.keySet()));
        }

        @Test
        void timestampsKeepTheirNanos() {
            final Timestamp source = timestamp(789_123_456);
            final Timestamp cached = cached("timestamp", source, () -> dao.getTimestamp("timestamp"));
            assertEquals(source, cached);
            assertEquals(789_123_456, cached.getNanos());

            final Timestamp[] array = cached("timestampArray", new Timestamp[] { timestamp(1), timestamp(2) }, () -> dao.getTimestampArray("timestampArray"));
            assertEquals(1, array[0].getNanos());
            assertEquals(2, array[1].getNanos());

            final u.Optional<Timestamp> optional = cached("optionalTimestamp", u.Optional.of(timestamp(3)),
                    () -> dao.getOptionalTimestamp("optionalTimestamp"));
            assertEquals(timestamp(3), optional.get());
        }

        @Test
        void dateTimeValuesInContainersAreCopiedExactly() {
            final OffsetDateTime offsetDateTime = OffsetDateTime.of(2020, 1, 2, 3, 4, 5, 123_456_789, OFFSET);
            final Instant instant = Instant.ofEpochSecond(1_000, 123_456_789);
            final OffsetTime offsetTime = OffsetTime.of(3, 4, 5, 123_456_789, OFFSET);
            final Calendar calendar = calendar();
            final Timestamp timestamp = timestamp(456);
            final List<Object> source = new ArrayList<>(
                    List.of(timestamp, calendar, zoned(), offsetDateTime, instant, offsetTime, LocalDate.of(2020, 1, 2), Duration.ofNanos(5), "text"));

            final List<Object> cached = cached("objects", source, () -> dao.getObjects("objects"));
            assertEquals(timestamp, cached.get(0));
            assertNotSame(timestamp, cached.get(0));
            assertSameCalendar(calendar, cached.get(1));
            assertEquals(source.subList(2, source.size()), cached.subList(2, cached.size()));

            assertEquals(List.of(zoned()), cached("zoned", new ArrayList<>(List.of(zoned())), () -> dao.getZoned("zoned")));
            assertEquals(Set.of(instant), cached("instants", new HashSet<>(Set.of(instant)), () -> dao.getInstants("instants")));

            final Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", 1L);
            row.put("name", "a");
            row.put("created", timestamp(789));
            row.put("updated", zoned());
            final List<Map<String, Object>> rows = cached("rows", new ArrayList<>(List.of(row)), () -> dao.getRows("rows"));
            assertEquals(row.keySet(), rows.get(0).keySet());
            assertEquals("a", rows.get(0).get("name"));
            assertEquals(timestamp(789), rows.get(0).get("created"));
            assertEquals(zoned(), rows.get(0).get("updated"));
            assertEquals(1, ((Number) rows.get(0).get("id")).intValue());
        }

        @Test
        void dateTimeMapKeysAndHeldValuesAreCopiedExactly() {
            final Instant instant = Instant.ofEpochSecond(1_000, 123_456_789);
            final Map<Instant, Calendar> instantKeyed = new LinkedHashMap<>();
            instantKeyed.put(instant, calendar());
            instantKeyed.put(instant.plusNanos(1), calendar());
            final Map<Instant, Calendar> cachedInstantKeyed = cached("instantKeyed", instantKeyed, () -> dao.getInstantKeyed("instantKeyed"));
            assertEquals(new ArrayList<>(instantKeyed.keySet()), new ArrayList<>(cachedInstantKeyed.keySet()));
            assertSameCalendar(instantKeyed.get(instant), cachedInstantKeyed.get(instant));

            final OffsetDateTime offsetDateTime = OffsetDateTime.of(2020, 1, 2, 3, 4, 5, 123_456_789, OFFSET);
            final TreeMap<Timestamp, OffsetDateTime> sorted = new TreeMap<>(Collections.reverseOrder());
            sorted.put(timestamp(1), offsetDateTime);
            sorted.put(timestamp(2), offsetDateTime.plusNanos(1));
            final TreeMap<Timestamp, OffsetDateTime> cachedSorted = cached("sortedTimestampKeyed", sorted,
                    () -> dao.getSortedTimestampKeyed("sortedTimestampKeyed"));
            assertSame(sorted.comparator(), cachedSorted.comparator());
            assertEquals(new ArrayList<>(sorted.entrySet()), new ArrayList<>(cachedSorted.entrySet()));
            assertEquals(2, cachedSorted.firstKey().getNanos());

            final List<OffsetTime> offsetTimes = List.of(OffsetTime.of(3, 4, 5, 6, OFFSET));
            assertEquals(offsetTimes, cached("jdkOptionalOffsetTimes", java.util.Optional.of(new ArrayList<>(offsetTimes)),
                    () -> dao.getJdkOptionalOffsetTimes("jdkOptionalOffsetTimes")).get());
        }

        @Test
        void rootJavaTimeValueIsShared() {
            final Period period = Period.of(1, 2, 3);
            dateResults.put("period", period);
            assertSame(period, dao.getPeriod("period"));
            dateResults.put("period", null);
            assertSame(period, dao.getPeriod("period"));
        }
    }

    // ---- Null map keys ----

    private static final Map<String, Object> nullKeyResults = new HashMap<>();

    public static class NullKeyValue {
        @Id
        private long id;
        private String name;

        public NullKeyValue() {
        }

        NullKeyValue(final long id, final String name) {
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
    public interface NullMapKeyCacheDao extends NonUpdateCrudDao<NullKeyValue, Long, NullMapKeyCacheDao> {
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<String, Integer> getStringKeyed(final String key) {
            return (Map<String, Integer>) nullKeyResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<Integer, String> getIntegerKeyed(final String key) {
            return (Map<Integer, String>) nullKeyResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default <K, V> Map<K, V> getUntyped(final String key) {
            return (Map<K, V>) nullKeyResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default LinkedHashMap<String, NullKeyValue> getLinkedValues(final String key) {
            return (LinkedHashMap<String, NullKeyValue>) nullKeyResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ImmutableMap<String, Integer> getImmutable(final String key) {
            return (ImmutableMap<String, Integer>) nullKeyResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<Map<Long, String>> getNested(final String key) {
            return (List<Map<Long, String>>) nullKeyResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Optional<Map<Integer, String>> getOptional(final String key) {
            return (u.Optional<Map<Integer, String>>) nullKeyResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default TreeMap<String, Integer> getSorted(final String key) {
            return (TreeMap<String, Integer>) nullKeyResults.get(key);
        }
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class NullMapKey {
        private com.zaxxer.hikari.HikariDataSource dataSource;
        private NullMapKeyCacheDao dao;

        @BeforeAll
        void setUp() {
            dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:json_null_map_key", "sa", "");
            dao = JdbcUtil.createDao(NullMapKeyCacheDao.class, dataSource);
        }

        @AfterAll
        void tearDown() {
            dataSource.close();
            nullKeyResults.clear();
        }

        private <T> List<T> firstAndCached(final String key, final T source, final Supplier<T> call) {
            nullKeyResults.put(key, source);
            final T first = call.get();
            nullKeyResults.put(key, null);
            final T cached = call.get();
            assertNotSame(source, cached);
            return List.of(first, cached);
        }

        @Test
        void stringKeyedMapKeepsTheNullKey() {
            final Map<String, Integer> source = new HashMap<>();
            source.put(null, 1);
            source.put("a", 2);

            final Map<String, Integer> cached = firstAndCached("string", source, () -> dao.getStringKeyed("string")).get(1);

            assertEquals(source, cached);
            assertTrue(cached.containsKey(null));
            assertEquals(1, cached.get(null));
            assertFalse(cached.containsKey("null"));
        }

        @Test
        void integerKeyedMapIsCachedInsteadOfFailingTheFirstCall() {
            final Map<Integer, String> source = new HashMap<>();
            source.put(null, "none");
            source.put(7, "seven");

            final List<Map<Integer, String>> calls = firstAndCached("integer", source, () -> dao.getIntegerKeyed("integer"));

            assertSame(source, calls.get(0));
            assertEquals(source, calls.get(1));
            assertEquals("none", calls.get(1).get(null));
            assertEquals("seven", calls.get(1).get(7));
        }

        @Test
        void mapWhoseOnlyKeyIsNullKeepsIt() {
            final Map<String, Integer> source = new HashMap<>();
            source.put(null, 1);

            assertEquals(source, firstAndCached("nullOnly", source, () -> dao.getStringKeyed("nullOnly")).get(1));
            assertEquals(source, firstAndCached("nullOnlyUntyped", source, () -> dao.<String, Integer> getUntyped("nullOnlyUntyped")).get(1));
        }

        @Test
        void untypedMapKeepsTheNullKeyAndInfersTheOtherKeys() {
            final Map<Long, String> source = new HashMap<>();
            source.put(null, "none");
            source.put(5L, "five");

            final Map<Long, String> cached = firstAndCached("untyped", source, () -> dao.<Long, String> getUntyped("untyped")).get(1);

            assertEquals(source, cached);
            assertEquals("five", cached.get(5L));
        }

        @Test
        void linkedMapKeepsEntryOrderAndValueTypes() {
            final LinkedHashMap<String, NullKeyValue> source = new LinkedHashMap<>();
            source.put("first", new NullKeyValue(1, "one"));
            source.put(null, new NullKeyValue(2, "two"));
            source.put("last", new NullKeyValue(3, "three"));

            final LinkedHashMap<String, NullKeyValue> cached = firstAndCached("linked", source, () -> dao.getLinkedValues("linked")).get(1);

            assertEquals(new ArrayList<>(source.keySet()), new ArrayList<>(cached.keySet()));
            assertInstanceOf(NullKeyValue.class, cached.get(null));
            assertEquals("two", cached.get(null).getName());
            assertNotSame(source.get(null), cached.get(null));
        }

        @Test
        void immutableMapKeepsTheNullKeyAndItsOrder() {
            final LinkedHashMap<String, Integer> backing = new LinkedHashMap<>();
            backing.put("b", 2);
            backing.put(null, 0);
            backing.put("a", 1);
            final ImmutableMap<String, Integer> source = ImmutableMap.wrap(backing);

            final ImmutableMap<String, Integer> cached = firstAndCached("immutable", source, () -> dao.getImmutable("immutable")).get(1);

            assertEquals(source, cached);
            assertEquals(new ArrayList<>(backing.keySet()), new ArrayList<>(cached.keySet()));
        }

        @Test
        void nestedMapKeepsTheNullKeyAndItsDeclaredKeyType() {
            final Map<Long, String> child = new HashMap<>();
            child.put(null, "none");
            child.put(3L, "three");

            final List<Map<Long, String>> cached = firstAndCached("nested", new ArrayList<>(List.of(child)), () -> dao.getNested("nested")).get(1);

            assertEquals(List.of(child), cached);
            assertEquals("three", cached.get(0).get(3L));
        }

        @Test
        void mapHeldByAnOptionalKeepsTheNullKey() {
            final Map<Integer, String> held = new HashMap<>();
            held.put(null, "none");
            held.put(1, "one");

            final u.Optional<Map<Integer, String>> cached = firstAndCached("optional", u.Optional.of(held), () -> dao.getOptional("optional")).get(1);

            assertEquals(held, cached.get());
        }

        @Test
        void sortedMapWithNullFriendlyComparatorKeepsTheNullKeyAndComparator() {
            final TreeMap<String, Integer> source = new TreeMap<>(Comparator.nullsFirst(Comparator.<String> reverseOrder()));
            source.put("a", 1);
            source.put(null, 0);
            source.put("b", 2);

            final TreeMap<String, Integer> cached = firstAndCached("sorted", source, () -> dao.getSorted("sorted")).get(1);

            assertEquals(source, cached);
            assertSame(source.comparator(), cached.comparator());
            assertEquals(new ArrayList<>(source.keySet()), new ArrayList<>(cached.keySet()));
        }
    }

    // ---- Nested EnumMap & EnumSet ----

    private static final Map<String, Object> nestedEnumResults = new LinkedHashMap<>();

    public enum NestedStatus {
        ACTIVE, INACTIVE
    }

    public static class NestedEnumValue {
        @Id
        private long id;
        private String name;

        public NestedEnumValue() {
        }

        NestedEnumValue(final long id, final String name) {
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
    public interface NestedEnumMapCacheDao extends NonUpdateCrudDao<NestedEnumValue, Long, NestedEnumMapCacheDao> {
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default java.util.Optional<EnumMap<NestedStatus, LocalDateTime>> getOptionalTimes(final String key) {
            return java.util.Optional.ofNullable((EnumMap<NestedStatus, LocalDateTime>) nestedEnumResults.get(key));
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Nullable<EnumMap<NestedStatus, Long>> getNullableCounts(final String key) {
            return u.Nullable.of((EnumMap<NestedStatus, Long>) nestedEnumResults.get(key));
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<EnumMap<NestedStatus, Long>> getCountsList(final String key) {
            return (List<EnumMap<NestedStatus, Long>>) nestedEnumResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<Map<NestedStatus, Long>> getDeclaredMapList(final String key) {
            return (List<Map<NestedStatus, Long>>) nestedEnumResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<EnumMap<NestedStatus, NestedEnumValue>> getValuesList(final String key) {
            return (List<EnumMap<NestedStatus, NestedEnumValue>>) nestedEnumResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<String, EnumMap<NestedStatus, Long>> getCountsByName(final String key) {
            return (Map<String, EnumMap<NestedStatus, Long>>) nestedEnumResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<EnumSet<NestedStatus>> getStatusSets(final String key) {
            return (List<EnumSet<NestedStatus>>) nestedEnumResults.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Object getAny(final String key) {
            return nestedEnumResults.get(key);
        }
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class NestedEnumMapAndSet {
        private com.zaxxer.hikari.HikariDataSource dataSource;
        private NestedEnumMapCacheDao dao;

        @BeforeAll
        void setUp() {
            dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:json_nested_enum_map", "sa", "");
            dao = JdbcUtil.createDao(NestedEnumMapCacheDao.class, dataSource);
        }

        @AfterAll
        void tearDown() {
            dataSource.close();
            nestedEnumResults.clear();
        }

        private EnumMap<NestedStatus, Long> counts(final long active, final long inactive) {
            final EnumMap<NestedStatus, Long> map = new EnumMap<>(NestedStatus.class);
            map.put(NestedStatus.ACTIVE, active);
            map.put(NestedStatus.INACTIVE, inactive);
            return map;
        }

        @Test
        void optionalEnumMapOfDateTimesIsCopiedAsEnumMap() {
            final EnumMap<NestedStatus, LocalDateTime> times = new EnumMap<>(NestedStatus.class);
            times.put(NestedStatus.ACTIVE, LocalDateTime.of(2026, 11, 19, 10, 30, 15, 123_456_789));
            nestedEnumResults.put("times", times);
            dao.getOptionalTimes("times");
            nestedEnumResults.put("times", null);

            final EnumMap<NestedStatus, LocalDateTime> copy = dao.getOptionalTimes("times").orElseThrow();
            assertSame(EnumMap.class, copy.getClass());
            assertNotSame(times, copy);
            assertEquals(times, copy);
            copy.put(NestedStatus.INACTIVE, LocalDateTime.MIN);
            assertEquals(times, dao.getOptionalTimes("times").orElseThrow(), "the cached copy is isolated");
        }

        @Test
        void nullableEnumMapIsCopiedAsEnumMap() {
            nestedEnumResults.put("nullable", counts(1, 2));
            dao.getNullableCounts("nullable");
            nestedEnumResults.put("nullable", null);

            final EnumMap<NestedStatus, Long> copy = dao.getNullableCounts("nullable").orElseThrow();
            assertSame(EnumMap.class, copy.getClass());
            assertEquals(counts(1, 2), copy);
            assertSame(Long.class, copy.get(NestedStatus.ACTIVE).getClass());
        }

        @Test
        void enumMapsInAListAreCopiedAsEnumMaps() {
            final List<EnumMap<NestedStatus, Long>> source = new ArrayList<>(List.of(counts(1, 2), counts(3, 4)));
            nestedEnumResults.put("list", source);
            dao.getCountsList("list");
            nestedEnumResults.put("list", null);

            final List<EnumMap<NestedStatus, Long>> copy = dao.getCountsList("list");
            assertEquals(source, copy);
            for (final EnumMap<NestedStatus, Long> element : copy) {
                assertSame(EnumMap.class, element.getClass());
                assertSame(Long.class, element.get(NestedStatus.ACTIVE).getClass());
            }
            copy.get(0).put(NestedStatus.ACTIVE, 100L);
            assertEquals(source, dao.getCountsList("list"), "the cached copy is isolated");
        }

        @Test
        void enumMapsOfADeclaredMapElementTypeStayEnumMaps() {
            final List<Map<NestedStatus, Long>> source = new ArrayList<>(List.of(counts(5, 6)));
            nestedEnumResults.put("declaredMap", source);
            dao.getDeclaredMapList("declaredMap");
            nestedEnumResults.put("declaredMap", null);

            final List<Map<NestedStatus, Long>> copy = dao.getDeclaredMapList("declaredMap");
            assertEquals(source, copy);
            assertSame(EnumMap.class, copy.get(0).getClass());
        }

        @Test
        void enumMapsOfMutableValuesAreDeeplyCopied() {
            final EnumMap<NestedStatus, NestedEnumValue> values = new EnumMap<>(NestedStatus.class);
            values.put(NestedStatus.ACTIVE, new NestedEnumValue(1, "original"));
            nestedEnumResults.put("values", new ArrayList<>(List.of(values)));
            dao.getValuesList("values");
            values.get(NestedStatus.ACTIVE).setName("changed after write");
            nestedEnumResults.put("values", null);

            final List<EnumMap<NestedStatus, NestedEnumValue>> copy = dao.getValuesList("values");
            assertSame(EnumMap.class, copy.get(0).getClass());
            final NestedEnumValue copiedValue = copy.get(0).get(NestedStatus.ACTIVE);
            assertSame(NestedEnumValue.class, copiedValue.getClass());
            assertEquals("original", copiedValue.getName());
            copiedValue.setName("changed after read");
            assertEquals("original", dao.getValuesList("values").get(0).get(NestedStatus.ACTIVE).getName());
        }

        @Test
        void emptyNestedEnumMapKeepsItsKeyType() {
            final EnumMap<NestedStatus, Long> empty = new EnumMap<>(NestedStatus.class);
            nestedEnumResults.put("empty", new ArrayList<>(List.of(empty)));
            dao.getCountsList("empty");
            nestedEnumResults.put("empty", null);

            final EnumMap<NestedStatus, Long> copy = dao.getCountsList("empty").get(0);
            assertSame(EnumMap.class, copy.getClass());
            assertNotSame(empty, copy);
            assertTrue(copy.isEmpty());
            copy.put(NestedStatus.ACTIVE, 1L);
            assertTrue(dao.getCountsList("empty").get(0).isEmpty(), "the cached copy is isolated");
        }

        @Test
        void enumMapsAsMapValuesAreCopiedAsEnumMaps() {
            final Map<String, EnumMap<NestedStatus, Long>> source = new LinkedHashMap<>();
            source.put("a", counts(7, 8));
            nestedEnumResults.put("byName", source);
            dao.getCountsByName("byName");
            nestedEnumResults.put("byName", null);

            final Map<String, EnumMap<NestedStatus, Long>> copy = dao.getCountsByName("byName");
            assertEquals(source, copy);
            assertSame(EnumMap.class, copy.get("a").getClass());
        }

        @Test
        void untypedContainerOfEnumMapsKeepsThem() {
            final List<Object> source = new ArrayList<>(List.of(counts(1, 2), EnumSet.of(NestedStatus.ACTIVE)));
            nestedEnumResults.put("any", source);
            dao.getAny("any");
            nestedEnumResults.put("any", null);

            final List<?> copy = (List<?>) dao.getAny("any");
            assertSame(EnumMap.class, copy.get(0).getClass());
            assertEquals(counts(1, 2), copy.get(0));
            assertTrue(copy.get(1) instanceof EnumSet);
            assertEquals(EnumSet.of(NestedStatus.ACTIVE), copy.get(1));
            assertNotSame(source.get(0), copy.get(0));
            assertNotSame(source.get(1), copy.get(1));
        }

        @Test
        void enumSetsInAListAreCopiedAsEnumSets() {
            final List<EnumSet<NestedStatus>> source = new ArrayList<>(List.of(EnumSet.of(NestedStatus.ACTIVE), EnumSet.noneOf(NestedStatus.class)));
            nestedEnumResults.put("sets", source);
            dao.getStatusSets("sets");
            nestedEnumResults.put("sets", null);

            final List<EnumSet<NestedStatus>> copy = dao.getStatusSets("sets");
            assertEquals(source, copy);
            assertTrue(copy.get(0) instanceof EnumSet);
            assertTrue(copy.get(1) instanceof EnumSet);
            copy.get(1).add(NestedStatus.INACTIVE);
            assertTrue(dao.getStatusSets("sets").get(1).isEmpty(), "the cached copy is isolated");
        }
    }

    // ---- Child-loader enum with constant body ----

    private static final Map<String, Object> childEnumResults = new ConcurrentHashMap<>();

    public static class ChildEnumRow {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    public interface ChildLoaderEnumCacheDao extends NonUpdateCrudDao<ChildEnumRow, Long, ChildLoaderEnumCacheDao> {
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Optional<Object> getHeldOptional(final String key) {
            return u.Optional.ofNullable(childEnumResults.get(key));
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Nullable<Object> getHeldNullable(final String key) {
            return u.Nullable.of(childEnumResults.get(key));
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        @SuppressWarnings("unchecked")
        default <T> java.util.Optional<T> getHeldJdkOptional(final String key) {
            return java.util.Optional.ofNullable((T) childEnumResults.get(key));
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Object getAny(final String key) {
            return childEnumResults.get(key);
        }
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class ChildLoaderEnum {
        private static final String PACKAGE = "com.landawn.abacus.jdbc.childenum";

        private static final String SOURCE = """
                package com.landawn.abacus.jdbc.childenum;

                public enum Op {
                    PLUS {
                        @Override
                        public long apply(final long a, final long b) {
                            return a + b;
                        }
                    },
                    MINUS;

                    public long apply(final long a, final long b) {
                        return a - b;
                    }
                }
                """;

        private URLClassLoader isolatedLoader;
        private Object plus;
        private com.zaxxer.hikari.HikariDataSource dataSource;
        private ChildLoaderEnumCacheDao dao;

        @BeforeAll
        void compileIsolatedEnum(@TempDir final Path directory) throws IOException, ClassNotFoundException {
            final Path sourceDir = Files.createDirectories(directory.resolve("src").resolve(PACKAGE.replace('.', '/')));
            final Path classesDir = Files.createDirectories(directory.resolve("classes"));
            final Path file = sourceDir.resolve("Op.java");
            Files.writeString(file, SOURCE);

            final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
            final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-proc:none", "-d", classesDir.toString(), file.toString());
            assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8));

            isolatedLoader = new URLClassLoader(new URL[] { classesDir.toUri().toURL() }, DaoCacheJsonSerializationTest.class.getClassLoader());
            final Object[] constants = Class.forName(PACKAGE + ".Op", true, isolatedLoader).getEnumConstants();
            plus = constants[0];

            dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:json_child_loader_enum", "sa", "");
            dao = JdbcUtil.createDao(ChildLoaderEnumCacheDao.class, dataSource);
        }

        @AfterAll
        void close() throws IOException {
            if (dataSource != null) {
                dataSource.close();
            }

            if (isolatedLoader != null) {
                isolatedLoader.close();
            }

            childEnumResults.clear();
        }

        @Test
        void enumInNestedValueHoldersUsesItsDeclaringLoader() {
            childEnumResults.put("nested", u.Optional.of(plus));
            childEnumResults.put("list", List.of(u.Optional.of(plus)));
            for (int i = 0; i < 2; i++) {
                assertSame(plus, ((u.Optional<?>) dao.getHeldOptional("nested").get()).get());
                assertSame(plus, ((u.Optional<?>) ((List<?>) dao.getAny("list")).getFirst()).get());
            }
        }

        @Test
        void heldConstantWithABodyIsServedFromTheCache() {
            assertThrows(ClassNotFoundException.class, () -> Class.forName(PACKAGE + ".Op"));
            assertNotSame(((Enum<?>) plus).getDeclaringClass(), plus.getClass(), "a constant with a body");

            final Map<String, Function<String, Object>> getters = new LinkedHashMap<>();
            getters.put("u.Optional", k -> dao.getHeldOptional(k).get());
            getters.put("u.Nullable", k -> dao.getHeldNullable(k).get());
            getters.put("java.util.Optional", k -> dao.getHeldJdkOptional(k).get());

            for (final Map.Entry<String, Function<String, Object>> getter : getters.entrySet()) {
                final String key = "held." + getter.getKey();
                childEnumResults.put(key, plus);
                assertSame(plus, getter.getValue().apply(key), key);
                childEnumResults.remove(key);
                assertSame(plus, getter.getValue().apply(key), key + ": served from the cache");
            }

            childEnumResults.put("any", plus);
            assertSame(plus, dao.getAny("any"));
            childEnumResults.remove("any");
            assertSame(plus, dao.getAny("any"), "served from the cache");
        }
    }

    // ---- Scalar entry copy ----

    private static Object scalarEntryResult;

    public static class ScalarRow {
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
    public interface ScalarEntryRowDao extends NonUpdateCrudDao<ScalarRow, Long, ScalarEntryRowDao> {
        @CacheResult(serialization = CacheSerialization.JSON)
        default List<Map<String, Object>> listRows(final String key) {
            return (List<Map<String, Object>>) scalarEntryResult;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default Map<String, Long> getCounts(final String key) {
            return (Map<String, Long>) scalarEntryResult;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default Map<String, Number> getNumbers(final String key) {
            return (Map<String, Number>) scalarEntryResult;
        }
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class ScalarEntryCopy {
        private com.zaxxer.hikari.HikariDataSource dataSource;
        private ScalarEntryRowDao dao;

        @BeforeAll
        void setUp() {
            dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:json_scalar_entry_copy", "sa", "");
            dao = JdbcUtil.createDao(ScalarEntryRowDao.class, dataSource);
        }

        @AfterAll
        void tearDown() {
            dataSource.close();
            scalarEntryResult = null;
        }

        @Test
        void untypedScalarsAreReadAsInASinglePass() {
            final Map<String, Object> row = new LinkedHashMap<>();
            row.put("integer", -7);
            row.put("small", 5L);
            row.put("large", 1L << 40);
            row.put("flag", true);
            row.put("text", "1");
            row.put("ratio", 2.5);
            final Map<String, Object> rowWithDate = new LinkedHashMap<>(row);
            rowWithDate.put("created", new Timestamp(1234));

            scalarEntryResult = List.of(row);
            dao.listRows("single pass");
            final Map<String, Object> expected = dao.listRows("single pass").getFirst();
            scalarEntryResult = List.of(rowWithDate);
            dao.listRows("by entry");
            final Map<String, Object> copy = dao.listRows("by entry").getFirst();

            assertNotSame(rowWithDate, copy);
            assertEquals(new Timestamp(1234), copy.remove("created"));
            assertEquals(expected, copy);
            assertEquals(5, copy.get("small"));
            assertEquals(1L << 40, copy.get("large"));
        }

        @Test
        void declaredNumbersKeepTheirType() {
            final Map<String, Long> counts = new LinkedHashMap<>();
            counts.put(null, 1L);
            counts.put("a", 1L << 40);
            scalarEntryResult = counts;
            dao.getCounts("counts");
            final Map<String, Long> countsCopy = dao.getCounts("counts");
            assertNotSame(counts, countsCopy);
            assertEquals(counts, countsCopy);

            final Map<String, Number> numbers = new LinkedHashMap<>();
            numbers.put(null, 1);
            numbers.put("a", 2.5);
            scalarEntryResult = numbers;
            dao.getNumbers("numbers");
            final Map<String, Number> numbersCopy = dao.getNumbers("numbers");
            assertNotSame(numbers, numbersCopy);
            assertEquals(numbers, numbersCopy);
        }
    }
}
