package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.StringReader;
import java.lang.reflect.ParameterizedType;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.GregorianCalendar;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.esotericsoftware.kryo.KryoException;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.exception.ParsingException;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.BiMap;
import com.landawn.abacus.util.Dataset;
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
import com.landawn.abacus.util.RowDataset;
import com.landawn.abacus.util.u;

@Tag("base-test")
class DaoCacheSnapshotTest {

    private final Source source = mock(Source.class);
    private SnapshotDao dao;

    @BeforeEach
    void setUp() throws SQLException {
        when(source.getConnection()).thenThrow(new AssertionError("default methods must not open a connection"));
        final SqlDialect dialect = SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("H2", "2")).build();
        dao = JdbcUtil.createDao(SnapshotDao.class, source, dialect);
    }

    @Test
    void kryo_customImmutableCollection_keepsPrimitiveStateAndIsolatesMutableRecordComponents() {
        final Timestamp stamp = Timestamp.valueOf("2024-05-06 07:08:09.123456789");
        final Reading reading = new Reading(stamp, new ArrayList<>(List.of(11, 13)));
        final Readings original = new Readings(List.of(reading, reading));
        when(source.load()).thenReturn(original);

        assertSame(original, dao.getKryo("readings"));
        stamp.setNanos(1);
        reading.samples().clear();
        final Readings copy = assertInstanceOf(Readings.class, dao.getKryo("readings"));
        assertNotSame(original, copy);
        assertEquals((byte) -2, copy.code);
        assertEquals('\u03bb', copy.unit);
        assertEquals((short) 32000, copy.limit);
        assertEquals(9_000_000_000L, copy.version);
        assertEquals(3.25f, copy.scale);
        assertEquals(-0.125d, copy.offset);
        final var iterator = copy.iterator();
        final Reading copied = iterator.next();
        assertSame(copied, iterator.next());
        assertNotSame(reading, copied);
        assertEquals(Timestamp.valueOf("2024-05-06 07:08:09.123456789"), copied.timestamp());
        assertEquals(List.of(11, 13), copied.samples());

        copied.samples().removeFirst();
        final Readings next = (Readings) dao.getKryo("readings");
        assertEquals(List.of(11, 13), next.iterator().next().samples());
        verify(source).load();
    }

    @ParameterizedTest(name = "descendant loader = {0}")
    @ValueSource(booleans = { false, true })
    void kryo_customContainerFromAnotherLoader_keepsItsRuntimeClassAndCopiesItsContents(final boolean descendant) throws Exception {
        final ClassLoader parent = descendant ? DaoImpl.class.getClassLoader() : ClassLoader.getPlatformClassLoader();
        final Class<?> container = new ContainerLoader(parent).defineReadings();
        final var constructor = container.getDeclaredConstructor(List.class);
        constructor.setAccessible(true);
        final var reading = new Reading(new Timestamp(1L), new ArrayList<>(List.of(7, 9)));
        final Object original = constructor.newInstance(List.of(reading));
        when(source.load()).thenReturn(original);

        assertSame(original, dao.getKryo("isolated"));
        reading.samples().removeFirst();
        final Object copy = dao.getKryo("isolated");

        assertNotSame(original, copy);
        assertSame(container, copy.getClass());
        final Reading copied = (Reading) ((Collection<?>) copy).iterator().next();
        assertEquals(List.of(7, 9), copied.samples());
        verify(source).load();
    }

    @Test
    void kryo_bidirectionalMap_buildsFreshViewsAndALiveInverseOnCacheHits() {
        final BiMap<String, Long> map = BiMap.of("first", 1L, "second", 2L);
        assertEquals(Set.of("first", "second"), map.keySet());
        assertEquals(Set.of(1L, 2L), map.values());
        assertEquals(2, map.entrySet().size());
        when(source.load()).thenReturn(map);

        assertSame(map, dao.getKryo("inverse"));
        map.clear();
        final BiMap<?, ?> forward = (BiMap<?, ?>) dao.getKryo("inverse");
        final BiMap<?, ?> inverse = forward.inverse();

        assertSame(forward, inverse.inverse());
        assertSame(inverse, forward.inverse());
        assertEquals(Set.of("first", "second"), forward.keySet());
        assertEquals(Set.of(1L, 2L), forward.values());
        assertEquals("second", inverse.remove(2L));
        assertEquals(Map.of("first", 1L), forward);
        final BiMap<?, ?> next = (BiMap<?, ?>) dao.getKryo("inverse");
        assertEquals(Map.of("first", 1L, "second", 2L), next);
        assertEquals("second", next.inverse().get(2L));
    }

    @ParameterizedTest(name = "inverse precedes forward map = {0}")
    @ValueSource(booleans = { false, true })
    void kryo_bidirectionalMap_copiesBothDirectionsAsOneLivePair(final boolean inverseFirst) {
        final BiMap<String, Long> map = BiMap.of("first", 1L, "second", 2L);
        final List<?> graph = inverseFirst ? ImmutableList.of(map.inverse(), map) : ImmutableList.of(map, map.inverse());
        when(source.load()).thenReturn(graph);

        assertSame(graph, dao.getKryo("pair"));
        map.clear();
        final List<?> copy = (List<?>) dao.getKryo("pair");
        final BiMap<?, ?> forward = (BiMap<?, ?>) copy.get(inverseFirst ? 1 : 0);
        final BiMap<?, ?> inverse = (BiMap<?, ?>) copy.get(inverseFirst ? 0 : 1);
        final Set<?> keys = forward.keySet();
        final Set<?> values = inverse.keySet();

        assertSame(forward, inverse.inverse());
        assertSame(inverse, forward.inverse());
        assertEquals("second", inverse.remove(2L));
        assertEquals(Map.of("first", 1L), forward);
        assertEquals(Set.of("first"), keys);
        assertEquals(1L, forward.remove("first"));
        assertEquals(Map.of(), inverse);
        assertTrue(values.isEmpty());

        final List<?> next = (List<?>) dao.getKryo("pair");
        assertEquals(Map.of("first", 1L, "second", 2L), next.get(inverseFirst ? 1 : 0));
        assertEquals(Map.of(1L, "first", 2L, "second"), next.get(inverseFirst ? 0 : 1));
        verify(source).load();
    }

    @Test
    @SuppressWarnings("unchecked")
    void kryo_entryLeadingBackToInverseKeepsBothBackingMapsLive() {
        final BiMap<String, Object> map = new BiMap<>();
        final Object[] slot = { map.inverse() };
        map.put("self", slot);
        when(source.load()).thenReturn(map);

        assertSame(map, dao.getKryo("cycle"));
        slot[0] = null;
        map.clear();
        for (int hit = 0; hit < 2; hit++) {
            final BiMap<String, Object> copy = (BiMap<String, Object>) dao.getKryo("cycle");
            final BiMap<Object, String> inverse = copy.inverse();
            final Object[] copiedSlot = (Object[]) copy.get("self");
            assertNotSame(slot, copiedSlot);
            assertSame(inverse, copiedSlot[0]);
            assertSame(copy, inverse.inverse());
            assertEquals("self", inverse.get(copiedSlot));
            inverse.put(1L, "added");
            assertEquals(1L, copy.get("added"));
            copy.put("another", 2L);
            assertEquals("another", inverse.get(2L));
            assertEquals("self", inverse.remove(copiedSlot));
            assertEquals(Map.of("added", 1L, "another", 2L), copy);
        }
        verify(source).load();
    }

    @Test
    @SuppressWarnings("unchecked")
    void kryo_identityMapCanContainItsOwnInverseDirectly() {
        final BiMap<Object, Object> map = new BiMap<>(IdentityHashMap::new, IdentityHashMap::new);
        map.put("self", map.inverse());
        when(source.load()).thenReturn(map);
        assertSame(map, dao.getKryo("identityCycle"));
        final BiMap<Object, Object> copy = (BiMap<Object, Object>) dao.getKryo("identityCycle");
        assertSame(copy.inverse(), copy.get("self"));
        copy.inverse().put(1L, "added");
        assertEquals(1L, copy.get("added"));
        assertEquals("self", copy.inverse().remove(copy.inverse()));
        assertEquals(1, copy.size());
        assertEquals(1, map.size());
        verify(source).load();
    }

    @Test
    void kryo_copiedViews_keepTheirBackingReferencesWithinEachSnapshot() {
        final List<String> list = new ArrayList<>(List.of("before", "middle", "after"));
        final Set<Object> set = Collections.newSetFromMap(new IdentityHashMap<>());
        final List<String> middle = list.subList(1, 2);
        final List<Object> graph = ImmutableList.of(list, middle, set);
        set.add(middle);
        when(source.load()).thenReturn(graph);

        assertSame(graph, dao.getKryo("views"));
        list.clear();
        set.clear();
        final List<?> copy = (List<?>) dao.getKryo("views");
        final List<?> slice = (List<?>) copy.get(1);
        final Set<?> members = (Set<?>) copy.get(2);
        assertTrue(members.contains(slice));
        assertFalse(members.contains(List.of("middle")));
        assertEquals(List.of("middle"), slice);
        slice.clear();
        assertEquals(List.of("before", "after"), copy.get(0));
        assertEquals(List.of("before", "middle", "after"), ((List<?>) dao.getKryo("views")).get(0));
        verify(source).load();
    }

    @Test
    void kryo_failingRecordConstructor_doesNotPoisonTheNextCopyOfTheSameRecord() {
        final var values = new ArrayList<>(List.of(1));
        final var reading = new Reading(new Timestamp(42L), values);
        when(source.load()).thenReturn(reading);
        values.clear();

        final KryoException failure = assertThrows(KryoException.class, () -> dao.getKryo("retry"));
        assertTrue(failure.getMessage().contains(Reading.class.getName()), failure::getMessage);
        assertInstanceOf(IllegalArgumentException.class, failure.getCause().getCause());
        values.add(2);
        assertSame(reading, dao.getKryo("retry"));
        values.add(3);
        assertEquals(List.of(2), ((Reading) dao.getKryo("retry")).samples());
        verify(source, times(2)).load();
    }

    @Test
    void json_cyclicContainer_rejectsTheCycleButAllowsSharedAcyclicChildrenOnRetry() {
        final List<Object> cyclic = new ArrayList<>();
        cyclic.add(cyclic);
        final EnumSet<Day> shared = EnumSet.of(Day.MONDAY);
        final List<Object> acyclic = List.of(shared, shared);
        when(source.load()).thenReturn(cyclic, acyclic);

        final ParsingException failure = assertThrows(ParsingException.class, () -> dao.getJson("retry"));
        assertTrue(failure.getMessage().contains("Cyclic containers"));
        assertSame(acyclic, dao.getJson("retry"));
        shared.clear();
        assertEquals(List.of(Set.of(Day.MONDAY), Set.of(Day.MONDAY)), dao.getJson("retry"));
        verify(source, times(2)).load();
    }

    @Test
    void json_sortedConcurrentMap_preservesComparatorAndNestedTimePrecision() {
        final var events = new ConcurrentSkipListMap<Integer, Calendar>(Comparator.reverseOrder());
        final Calendar calendar = new GregorianCalendar(TimeZone.getTimeZone("Asia/Kathmandu"));
        calendar.setTimeInMillis(1_702_005_600_123L);
        events.put(1, calendar);
        events.put(2, (Calendar) calendar.clone());
        when(source.load()).thenReturn(events);

        assertSame(events, dao.getEvents("calendar"));
        calendar.clear();
        final var cached = dao.getEvents("calendar");
        assertNotSame(events, cached);
        assertEquals(List.of(2, 1), new ArrayList<>(cached.keySet()));
        assertEquals("Asia/Kathmandu", cached.get(1).getTimeZone().getID());
        assertEquals(1_702_005_600_123L, cached.get(1).getTimeInMillis());
        cached.get(1).clear();
        assertEquals(1_702_005_600_123L, dao.getEvents("calendar").get(1).getTimeInMillis());
        verify(source).load();
    }

    @Test
    void json_timestampMapKeysAndValues_keepNanosecondsAndImmutableShape() {
        final Instant instant = Instant.parse("2024-05-06T07:08:09.123456789Z");
        final Timestamp key = Timestamp.from(instant);
        final ImmutableMap<Timestamp, Instant> original = ImmutableMap.of(key, instant);
        when(source.load()).thenReturn(original);

        assertSame(original, dao.getJson("timestamp"));
        key.setNanos(999);
        final Map<?, ?> copy = assertInstanceOf(ImmutableMap.class, dao.getJson("timestamp"));
        assertEquals(instant, copy.get(Timestamp.from(instant)));
        assertNotSame(key, copy.keySet().iterator().next());
        assertThrows(UnsupportedOperationException.class, copy::clear);
        verify(source).load();
    }

    @Test
    void kryo_cycleThroughRecordConstructor_failsBeforePublishingAnIncompleteEntry() {
        final List<Object> children = new ArrayList<>();
        final Node node = new Node(children);
        children.add(node);
        when(source.load()).thenReturn(node);

        final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, () -> dao.getKryo("cycle"));
        assertTrue(failure.getMessage().contains("record constructor"));
        children.clear();
        assertSame(node, dao.getKryo("cycle"));
        assertNotSame(node, dao.getKryo("cycle"));
        verify(source, times(2)).load();
    }

    @Test
    void json_datesAtRootAsKeysAndInOptionals_keepMillisecondsAndAreIndependent() {
        final long millis = 1_701_002_003_456L;
        final Date date = new Date(millis);
        final Timestamp timestamp = Timestamp.from(Instant.parse("2023-05-14T08:22:46.123456789Z"));
        final Optional<Date> held = Optional.of(date);
        final Map<Date, String> keyed = Map.of(date, "entry");
        when(source.load()).thenReturn(date, timestamp, held, keyed);

        assertSame(date, dao.getJson("date"));
        assertSame(timestamp, dao.getJson("timestamp"));
        assertSame(held, dao.getJson("held"));
        assertSame(keyed, dao.getJson("map"));
        date.setTime(0);
        timestamp.setNanos(0);

        assertEquals(new Date(millis), dao.getJson("date"));
        assertEquals(Timestamp.from(Instant.parse("2023-05-14T08:22:46.123456789Z")), dao.getJson("timestamp"));
        assertEquals(Optional.of(new Date(millis)), dao.getJson("held"));
        assertEquals(Map.of(new Date(millis), "entry"), dao.getJson("map"));
        verify(source, times(4)).load();
    }

    @ParameterizedTest
    @MethodSource("immutableValues")
    void json_immutableResultsAndTheirOptionalWrappersAreSafeToReuse(final Object value) {
        when(source.load()).thenReturn(value);
        assertSame(value, dao.getJson("immutable"));
        assertSame(value, dao.getJson("immutable"));
        verify(source).load();
    }

    private static Stream<Object> immutableValues() {
        return Stream.of(Optional.of("value"), u.Optional.of(Day.MONDAY), u.Nullable.of(42), Optional.empty(), u.Optional.empty(), u.Nullable.of(null),
                Boolean.TRUE, (byte) 42, (short) 42, 42L, 4.25f, 4.25d, 'x', java.math.BigInteger.TEN, new BigDecimal("10.00"), new java.util.UUID(1, 2));
    }

    @Test
    void json_mapWithAFixedKeyTypeFallsBackToTheRuntimeValueType() {
        final NamedRow row = new NamedRow();
        row.id = 27L;
        row.setName("Ada");
        final StringMap<NamedRow> values = new StringMap<>();
        values.put("first", row);
        when(source.load()).thenReturn(values);

        assertSame(values, dao.getRowsByName("names"));
        row.setName("changed");
        values.clear();

        final StringMap<NamedRow> copy = dao.getRowsByName("names");
        assertNotSame(values, copy);
        final NamedRow saved = copy.get("first");
        assertNotSame(row, saved);
        assertEquals(27L, saved.id);
        assertEquals("Ada", saved.getName());
        saved.setName("changed again");
        assertEquals("Ada", dao.getRowsByName("names").get("first").getName());
        verify(source).load();
    }

    @Test
    void json_unavailableRuntimeMapTypeFallsBackToTheDeclaredValueType() {
        final Map<String, Long> counts = new LinkedHashMap<>(Map.of("total", 4L));
        final List<Map<String, Long>> input = List.of(counts);
        when(source.load()).thenReturn(input);
        final AtomicBoolean attempted = new AtomicBoolean();
        try (var types = Mockito.mockStatic(Type.class, invocation -> {
            if ("of".equals(invocation.getMethod().getName()) && invocation.getArguments().length == 1
                    && invocation.getArgument(0) instanceof ParameterizedType type && type.getRawType() == LinkedHashMap.class) {
                attempted.set(true);
                throw new IllegalArgumentException("runtime map type unavailable");
            }
            return invocation.callRealMethod();
        })) {
            assertSame(input, dao.getCounts("totals"));
            counts.put("total", 9L);

            final Map<String, Long> copy = dao.getCounts("totals").getFirst();
            assertTrue(attempted.get());
            assertNotSame(counts, copy);
            assertEquals(Map.of("total", 4L), copy);
            verify(source).load();
        }
    }

    @Test
    void json_declaredMapRestoresLongKeysEvenWhenTheyFitInAnInteger() {
        final Map<Long, String> values = new LinkedHashMap<>(Map.of(1L, "one"));
        when(source.load()).thenReturn(values);

        assertSame(values, dao.getLabels("labels"));
        values.clear();
        final Map<Long, String> copy = dao.getLabels("labels");
        assertEquals(Map.of(1L, "one"), copy);
        copy.clear();
        assertEquals("one", dao.getLabels("labels").get(1L));
        verify(source).load();
    }

    @Test
    void json_sortedMapDistinguishesNullFromTheStringNullAndCopiesOptionalTimestamps() {
        final TreeMap<String, Optional<Timestamp>> values = new TreeMap<>(Comparator.nullsFirst(Comparator.reverseOrder()));
        final Timestamp time = timestamp();
        values.put(null, Optional.of(time));
        values.put("null", Optional.empty());
        values.put("a", Optional.of(new Timestamp(5)));
        when(source.load()).thenReturn(values);

        assertSame(values, dao.getTimes("nullable"));
        time.setTime(0);
        values.clear();

        final Map<String, Optional<Timestamp>> copy = dao.getTimes("nullable");
        assertInstanceOf(TreeMap.class, copy);
        assertEquals(java.util.Arrays.asList(null, "null", "a"), new ArrayList<>(copy.keySet()));
        assertEquals(Optional.of(timestamp()), copy.get(null));
        assertEquals(Optional.empty(), copy.get("null"));
        assertEquals(Optional.of(new Timestamp(5)), copy.get("a"));

        copy.get(null).orElseThrow().setTime(0);
        assertEquals(Optional.of(timestamp()), dao.getTimes("nullable").get(null));
        verify(source).load();
    }

    @Test
    void json_untypedChildrenKeepTheirOrderAndWrappedEnums() {
        final var times = new ConcurrentSkipListSet<Timestamp>(Comparator.reverseOrder());
        times.addAll(descendingTimes());
        final var map = new ConcurrentSkipListMap<Integer, Timestamp>(Comparator.reverseOrder());
        map.putAll(descendingMap());
        final Object[] values = { times, map, Optional.of(Day.MONDAY), u.Nullable.of(null) };
        when(source.load()).thenReturn((Object) values);

        assertSame(values, dao.getJson("nested"));
        times.clear();
        map.clear();
        final Object[] copy = assertInstanceOf(Object[].class, dao.getJson("nested"));
        final Set<?> sortedTimes = assertInstanceOf(ConcurrentSkipListSet.class, copy[0]);
        final Map<?, ?> sortedMap = assertInstanceOf(ConcurrentSkipListMap.class, copy[1]);
        assertSame(Comparator.reverseOrder(), ((ConcurrentSkipListSet<?>) sortedTimes).comparator());
        assertSame(Comparator.reverseOrder(), ((ConcurrentSkipListMap<?, ?>) sortedMap).comparator());
        assertEquals(List.of(timestamp(), new Timestamp(1)), new ArrayList<>(sortedTimes));
        assertEquals(List.of(2, 1), new ArrayList<>(sortedMap.keySet()));
        assertEquals(timestamp(), sortedMap.get(2));
        assertEquals(Optional.of(Day.MONDAY), copy[2]);
        assertEquals(u.Nullable.of(null), copy[3]);
        verify(source).load();
    }

    @Test
    void json_untypedMapsInferKeysAndValuesIndependently() {
        final Map<Object, String> mixedKeys = new LinkedHashMap<>();
        mixedKeys.put("first", "one");
        mixedKeys.put(2, "two");
        final Map<String, Object> mixedValues = new LinkedHashMap<>();
        mixedValues.put("first", "one");
        mixedValues.put("second", 2);
        final Map<Object, Object> mixedBoth = new LinkedHashMap<>();
        mixedBoth.put("first", "one");
        mixedBoth.put(2, 2);
        when(source.load()).thenReturn(mixedKeys, mixedValues, mixedBoth);

        assertSame(mixedKeys, dao.getJson("keys"));
        assertSame(mixedValues, dao.getJson("values"));
        assertSame(mixedBoth, dao.getJson("both"));
        mixedKeys.clear();
        mixedValues.clear();
        mixedBoth.clear();

        final Map<?, ?> keys = assertInstanceOf(Map.class, dao.getJson("keys"));
        assertEquals(List.of("one", "two"), new ArrayList<>(keys.values()));
        assertEquals(Map.of("first", "one", "second", 2), dao.getJson("values"));
        final Map<?, ?> both = assertInstanceOf(Map.class, dao.getJson("both"));
        assertEquals(List.of("one", 2), new ArrayList<>(both.values()));
        verify(source, times(3)).load();
    }

    @Test
    void json_rootEnumSetClonesAreIndependentOnBothStoreAndRead() {
        final EnumSet<Day> original = EnumSet.of(Day.MONDAY);
        when(source.load()).thenReturn(original);
        assertSame(original, dao.getJson("week"));
        original.clear();

        final EnumSet<?> copy = assertInstanceOf(EnumSet.class, dao.getJson("week"));
        assertEquals(Set.of(Day.MONDAY), copy);
        copy.clear();
        assertEquals(Set.of(Day.MONDAY), dao.getJson("week"));
        verify(source).load();
    }

    @Test
    void json_unconstructibleOptionalValueDoesNotPoisonTheCacheKey() {
        final var invalid = Optional.of(new RequiredValues("first", "second"));
        final var recovered = Optional.of(new ArrayList<>(List.of("recovered")));
        when(source.load()).thenReturn(invalid, recovered);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> dao.getJson("retry optional"));
        assertTrue(failure.getMessage().contains("RequiredValues"), failure::getMessage);
        assertTrue(failure.getMessage().contains("No default constructor"), failure::getMessage);

        assertSame(recovered, dao.getJson("retry optional"));
        recovered.orElseThrow().clear();
        assertEquals(Optional.of(List.of("recovered")), dao.getJson("retry optional"));
        verify(source, times(2)).load();
    }

    @Test
    void json_untypedOptionalAndAnonymousElementsUseConstructibleLists() {
        final var items = new ArrayList<>(List.of("one", "two"));
        final var held = Optional.of(items);
        final List<String> anonymous = new ArrayList<>(items) {
            private static final long serialVersionUID = 1L;
        };
        final var nested = List.of(anonymous);
        when(source.load()).thenReturn(held, nested);

        assertSame(held, dao.getJson("held list"));
        assertSame(nested, dao.getJson("anonymous"));
        items.clear();
        anonymous.clear();

        assertEquals(Optional.of(List.of("one", "two")), dao.getJson("held list"));
        assertEquals(List.of(List.of("one", "two")), dao.getJson("anonymous"));
        verify(source, times(2)).load();
    }

    @Test
    void json_nonListImmutableSliceRetainsElementOrderAndImmutability() {
        final var slice = N.slice(new ArrayDeque<>(List.of("first", "second", "last")), 0, 2);
        when(source.load()).thenReturn(slice);
        assertSame(slice, dao.getJson("slice"));
        final ImmutableList<?> copy = assertInstanceOf(ImmutableList.class, dao.getJson("slice"));
        assertEquals(List.of("first", "second"), copy);
        verify(source).load();
    }

    @Test
    void json_untypedArrayUsesTheParsersMapRepresentationForNestedBeans() {
        final Row row = new Row();
        row.id = 37L;
        final Object[] original = { null, List.of(row) };
        when(source.load()).thenReturn(original);
        assertSame(original, dao.getJson("rows"));
        row.id = 99L;

        final Object[] copy = assertInstanceOf(Object[].class, dao.getJson("rows"));
        assertNull(copy[0]);
        final List<?> rows = assertInstanceOf(List.class, copy[1]);
        final Map<?, ?> value = assertInstanceOf(Map.class, rows.getFirst());
        assertEquals(37L, assertInstanceOf(Number.class, value.get("id")).longValue());
        verify(source).load();
    }

    @Test
    void json_genericArrayPreservesBeanSubtypesInsideTheBoundList() {
        final NamedRow row = new NamedRow();
        row.id = 37L;
        row.setName("saved");
        final var groups = java.util.Collections.singletonList(new List<?>[] { List.of(row) });
        when(source.load()).thenReturn(groups);

        assertSame(groups, dao.getGroups("typed"));
        row.id = 99L;
        row.setName("changed");

        final Row copy = dao.getGroups("typed").getFirst()[0].getFirst();
        assertEquals(37L, copy.id);
        assertEquals("saved", assertInstanceOf(NamedRow.class, copy).getName());
        verify(source).load();
    }

    @Test
    void json_untypedArrayCopiesNestedContainersAndRetainsEnumMapKeyType() {
        final Timestamp stamp = Timestamp.from(Instant.parse("2024-01-01T00:00:00.123456789Z"));
        final EnumMap<Day, Timestamp> days = new EnumMap<>(Day.class);
        days.put(Day.MONDAY, stamp);
        final Object[] tree = { days, new Object[] { stamp, "text" }, List.of(stamp), Map.of("at", stamp), null };
        when(source.load()).thenReturn(tree);

        assertSame(tree, dao.getJson("tree"));
        days.clear();
        stamp.setNanos(0);

        final Object[] copy = assertInstanceOf(Object[].class, dao.getJson("tree"));
        final Timestamp expected = Timestamp.from(Instant.parse("2024-01-01T00:00:00.123456789Z"));
        assertNotSame(tree, copy);
        assertEquals(Map.of(Day.MONDAY, expected), assertInstanceOf(EnumMap.class, copy[0]));
        assertEquals(List.of(expected, "text"), copy[1]);
        assertEquals(List.of(expected), copy[2]);
        assertEquals(Map.of("at", expected), copy[3]);
        assertEquals(5, copy.length);
        assertNull(copy[4]);
        verify(source).load();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("timestampCollections")
    void json_collectionCopiesRetainTheirTypeOrderAndPrecision(final Class<?> type, final Collection<Timestamp> values) {
        final Timestamp original = values.iterator().next();
        final Timestamp expected = (Timestamp) original.clone();
        when(source.load()).thenReturn(values);

        assertSame(values, dao.getJson("collection"));
        original.setNanos(0);

        final Collection<?> copy = (Collection<?>) assertInstanceOf(type, dao.getJson("collection"));
        assertNotSame(values, copy);
        assertEquals(expected, copy.iterator().next());
        assertEquals(values.size(), copy.size());
        if (copy instanceof ImmutableCollection<?>) {
            assertThrows(UnsupportedOperationException.class, copy::clear);
        }
        verify(source).load();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("timestampMaps")
    void json_mapCopiesRetainTheirTypeOrderingAndIndependentValues(final Class<?> type, final Map<Integer, Timestamp> values) {
        final Timestamp expected = (Timestamp) values.get(2).clone();
        when(source.load()).thenReturn(values);

        assertSame(values, dao.getJson("map"));
        values.get(2).setNanos(0);

        final Map<?, ?> copy = (Map<?, ?>) assertInstanceOf(type, dao.getJson("map"));
        assertNotSame(values, copy);
        assertEquals(expected, copy.get(2));
        assertEquals(new ArrayList<>(values.keySet()), new ArrayList<>(copy.keySet()));
        if (copy instanceof ImmutableMap<?, ?>) {
            assertThrows(UnsupportedOperationException.class, copy::clear);
        }
        verify(source).load();
    }

    @Test
    void json_incompatibleSortedContainerRejectsOrderChangesAndAllowsRetry() {
        final CustomSet<Timestamp> descending = new CustomSet<>(Comparator.reverseOrder());
        descending.add(new Timestamp(1));
        descending.add(new Timestamp(2));
        final CustomSet<Timestamp> ascending = new CustomSet<>();
        ascending.addAll(descending);
        when(source.load()).thenReturn(descending, ascending);

        final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, () -> dao.getJson("sorted"));
        assertTrue(failure.getMessage().contains("changed the order"), failure::getMessage);
        assertSame(ascending, dao.getJson("sorted"));
        assertEquals(ascending, dao.getJson("sorted"));
        verify(source, times(2)).load();
    }

    @Test
    void cacheResult_singleUseValuesRemainWithCallerEvenWhenWrapped() throws Exception {
        try (StringReader reader = new StringReader("one")) {
            final var iterator = List.of("item").iterator();
            final var held = Optional.of(reader);
            when(source.load()).thenReturn(held, iterator, "ordinary");

            assertSame(held, dao.getJson("one-shot"));
            assertEquals('o', reader.read());
            assertSame(iterator, dao.getJson("one-shot"));
            assertEquals("item", iterator.next());
            assertEquals("ordinary", dao.getJson("one-shot"));
            assertEquals("ordinary", dao.getJson("one-shot"));
            verify(source, times(3)).load();
        }
    }

    @Test
    void cacheResult_datasetSizeUsesRowsAndKeepsTypedValuesOnHit() {
        final Dataset small = new RowDataset(List.of("id", "name"), List.of(List.of(1L), List.of("one")));
        final Dataset accepted = new RowDataset(List.of("id"), List.of(List.of(1L, 2L)));
        when(source.load()).thenReturn(small, accepted);

        assertSame(small, dao.getPage("rows"));
        assertSame(accepted, dao.getPage("rows"));
        final Dataset copy = dao.getPage("rows");
        assertNotSame(accepted, copy);
        assertEquals(List.of(1L, 2L), copy.getColumn(0));
        verify(source, times(2)).load();
    }

    @Test
    void json_nestedImmutableMapsAndSetsKeepTheirSortedImplementations() {
        final List<ImmutableSet<Timestamp>> sets = List.of(ImmutableNavigableSet.wrap(descendingTimes()));
        final List<ImmutableMap<Integer, Timestamp>> maps = List.of(ImmutableSortedMap.wrap(descendingMap()));
        when(source.load()).thenReturn(sets, maps);

        assertSame(sets, dao.getSets("times"));
        assertSame(maps, dao.getMaps("values"));
        final var cachedTimes = dao.getSets("times").getFirst();
        final var cachedValues = dao.getMaps("values").getFirst();
        assertInstanceOf(ImmutableNavigableSet.class, cachedTimes);
        assertInstanceOf(ImmutableSortedMap.class, cachedValues);
        assertEquals(List.of(timestamp(), new Timestamp(1)), new ArrayList<>(cachedTimes));
        assertEquals(List.of(2, 1), new ArrayList<>(cachedValues.keySet()));
        assertNotSame(sets.getFirst().iterator().next(), cachedTimes.iterator().next());
        assertNotSame(maps.getFirst().get(2), cachedValues.get(2));
        verify(source, times(2)).load();
    }

    @Test
    void json_sortedCopyRejectsKeysCollapsedByNaturalOrdering() {
        final CustomSet<BigDecimal> sourceValues = new CustomSet<>(Comparator.comparingInt(BigDecimal::scale));
        sourceValues.add(new BigDecimal("2.0"));
        sourceValues.add(new BigDecimal("2.00"));
        when(source.load()).thenReturn(sourceValues, "retry");

        final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, () -> dao.getJson("scale"));
        assertTrue(failure.getMessage().contains("changed the size"), failure::getMessage);
        assertEquals("retry", dao.getJson("scale"));
        verify(source, times(2)).load();
    }

    @Test
    void json_sortedCopyRetainsComparisonFailureAndDoesNotCacheTheEntry() {
        final IllegalArgumentException cause = new IllegalArgumentException("unknown timestamp");
        final CustomSet<Timestamp> times = new CustomSet<>((left, right) -> {
            if (left != right) {
                throw cause;
            }
            return 0;
        });
        times.add(timestamp());
        when(source.load()).thenReturn(times, "retry");

        final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, () -> dao.getJson("compare"));
        assertSame(cause, failure.getCause());
        assertEquals("retry", dao.getJson("compare"));
        verify(source, times(2)).load();
    }

    @Test
    void serializeCacheKey_covariantArgumentArrays_haveStableValueSensitiveKeys() {
        final String key = DaoImpl.serializeCacheKey(new String[] { "one", "two" });
        assertNotNull(key);
        assertEquals(key, DaoImpl.serializeCacheKey(new String[] { "one", "two" }));
        assertFalse(key.equals(DaoImpl.serializeCacheKey(new String[] { "two", "one" })));
    }

    private static Timestamp timestamp() {
        return Timestamp.from(Instant.parse("2024-01-01T00:00:00.123456789Z"));
    }

    private static TreeSet<Timestamp> descendingTimes() {
        final TreeSet<Timestamp> sorted = new TreeSet<>(Comparator.reverseOrder());
        sorted.add(timestamp());
        sorted.add(new Timestamp(1));
        return sorted;
    }

    private static TreeMap<Integer, Timestamp> descendingMap() {
        final TreeMap<Integer, Timestamp> sorted = new TreeMap<>(Comparator.reverseOrder());
        sorted.put(1, new Timestamp(1));
        sorted.put(2, timestamp());
        return sorted;
    }

    private static Stream<Arguments> timestampCollections() {
        final CustomSet<Timestamp> custom = new CustomSet<>();
        custom.add(timestamp());
        return Stream.of(Arguments.of(ImmutableList.class, ImmutableList.of(timestamp())), Arguments.of(ImmutableSet.class, ImmutableSet.of(timestamp())),
                Arguments.of(ImmutableCollection.class, ImmutableCollection.wrap(List.of(timestamp()))),
                Arguments.of(LinkedHashSet.class, Collections.unmodifiableSet(new LinkedHashSet<>(descendingTimes()))),
                Arguments.of(TreeSet.class, Collections.unmodifiableSortedSet(descendingTimes())),
                Arguments.of(ImmutableSortedSet.class, ImmutableSortedSet.wrap(descendingTimes())),
                Arguments.of(ImmutableNavigableSet.class, ImmutableNavigableSet.wrap(descendingTimes())),
                Arguments.of(ConcurrentSkipListSet.class, new ConcurrentSkipListSet<>(descendingTimes())), Arguments.of(CustomSet.class, custom));
    }

    private static Stream<Arguments> timestampMaps() {
        final CustomMap<Integer, Timestamp> custom = new CustomMap<>();
        custom.putAll(descendingMap());
        return Stream.of(Arguments.of(ImmutableBiMap.class, ImmutableBiMap.of(2, timestamp())),
                Arguments.of(LinkedHashMap.class, Collections.unmodifiableMap(new LinkedHashMap<>(descendingMap()))),
                Arguments.of(TreeMap.class, Collections.unmodifiableSortedMap(descendingMap())),
                Arguments.of(ImmutableSortedMap.class, ImmutableSortedMap.wrap(descendingMap())),
                Arguments.of(ImmutableNavigableMap.class, ImmutableNavigableMap.wrap(descendingMap())), Arguments.of(CustomMap.class, custom));
    }

    private interface Source extends DataSource {
        Object load();
    }

    public interface GroupDao<T, M, D extends GroupDao<T, M, D>> extends NonUpdateCrudDao<Row, Long, D> {
        @SuppressWarnings("unchecked")
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<M> getCounts(final String key) {
            return (List<M>) ((Source) dataSource()).load();
        }

        @SuppressWarnings("unchecked")
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<List<T>[]> getGroups(final String key) {
            return (List<List<T>[]>) ((Source) dataSource()).load();
        }
    }

    public interface SnapshotDao extends GroupDao<Row, Map<String, Long>, SnapshotDao> {
        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default Object getKryo(final String key) {
            return ((Source) dataSource()).load();
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Object getJson(final String key) {
            return ((Source) dataSource()).load();
        }

        @SuppressWarnings("unchecked")
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<String, Optional<Timestamp>> getTimes(final String key) {
            return (Map<String, Optional<Timestamp>>) ((Source) dataSource()).load();
        }

        @SuppressWarnings("unchecked")
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default StringMap<NamedRow> getRowsByName(final String key) {
            return (StringMap<NamedRow>) ((Source) dataSource()).load();
        }

        @SuppressWarnings("unchecked")
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<Long, String> getLabels(final String key) {
            return (Map<Long, String>) ((Source) dataSource()).load();
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON, minSize = 2)
        default Dataset getPage(final String key) {
            return (Dataset) ((Source) dataSource()).load();
        }

        @SuppressWarnings("unchecked")
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<ImmutableSet<Timestamp>> getSets(final String key) {
            return (List<ImmutableSet<Timestamp>>) ((Source) dataSource()).load();
        }

        @SuppressWarnings("unchecked")
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<ImmutableMap<Integer, Timestamp>> getMaps(final String key) {
            return (List<ImmutableMap<Integer, Timestamp>>) ((Source) dataSource()).load();
        }

        @SuppressWarnings("unchecked")
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ConcurrentSkipListMap<Integer, Calendar> getEvents(final String key) {
            return (ConcurrentSkipListMap<Integer, Calendar>) ((Source) dataSource()).load();
        }
    }

    public static class Row {
        @Id
        public Long id;
    }

    public static class NamedRow extends Row {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    private enum Day {
        MONDAY
    }

    public record Node(List<Object> children) {
    }

    public static final class RequiredValues extends ArrayList<String> {
        private static final long serialVersionUID = 1L;

        RequiredValues(final String first, final String second) {
            super(List.of(first, second));
        }
    }

    public static final class CustomSet<T> extends TreeSet<T> {
        private static final long serialVersionUID = 1L;

        public CustomSet() {
        }

        CustomSet(final Comparator<? super T> comparator) {
            super(comparator);
        }
    }

    public static final class StringMap<V> extends LinkedHashMap<String, V> {
        private static final long serialVersionUID = 1L;
    }

    public static final class CustomMap<K, V> extends TreeMap<K, V> {
        private static final long serialVersionUID = 1L;
    }

    public record Reading(Timestamp timestamp, List<Integer> samples) {
        public Reading {
            if (samples.isEmpty()) {
                throw new IllegalArgumentException("readings require at least one sample");
            }
        }
    }

    private static final class ContainerLoader extends ClassLoader {
        ContainerLoader(final ClassLoader parent) {
            super(parent);
        }

        Class<?> defineReadings() throws IOException {
            final String name = Readings.class.getName();
            try (var input = Readings.class.getResourceAsStream("/" + name.replace('.', '/') + ".class")) {
                assertNotNull(input);
                final byte[] bytes = input.readAllBytes();
                return defineClass(name, bytes, 0, bytes.length);
            }
        }

        @Override
        protected Class<?> findClass(final String name) throws ClassNotFoundException {
            return Readings.class.getClassLoader().loadClass(name);
        }
    }

    public static final class Readings extends ImmutableCollection<Reading> {
        private byte code = -2;
        private char unit = '\u03bb';
        private short limit = 32000;
        private long version = 9_000_000_000L;
        private float scale = 3.25f;
        private double offset = -0.125d;

        Readings(final List<Reading> readings) {
            super(readings);
        }
    }
}
