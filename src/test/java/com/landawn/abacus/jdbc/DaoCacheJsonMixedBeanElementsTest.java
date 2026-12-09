package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateCrudDao;
import com.landawn.abacus.util.u;

/**
 * JSON DAO-cache copies of beans in positions the declared return type gives no type for (a type variable bound to an
 * abstract class, or, for the elements and map values of the result itself, {@code Object}, a wildcard or a raw type):
 * 4.10.0 read them back as {@code Map}s when they were of different classes, and in every nested position. Each is
 * copied as its own class.
 */
@TestInstance(Lifecycle.PER_CLASS)
public class DaoCacheJsonMixedBeanElementsTest extends TestBase {

    @Table("mb_user")
    public static class MbUser {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    public abstract static class MbShape {
        private String label;

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    public static class MbCircle extends MbShape {
        private int radius;

        public MbCircle() {
        }

        MbCircle(final String label, final int radius) {
            setLabel(label);
            this.radius = radius;
        }

        public int getRadius() {
            return radius;
        }

        public void setRadius(final int radius) {
            this.radius = radius;
        }
    }

    public static class MbSquare extends MbShape {
        private int side;
        private List<String> tags;

        public MbSquare() {
        }

        MbSquare(final String label, final int side) {
            setLabel(label);
            this.side = side;
        }

        public int getSide() {
            return side;
        }

        public void setSide(final int side) {
            this.side = side;
        }

        public List<String> getTags() {
            return tags;
        }

        public void setTags(final List<String> tags) {
            this.tags = tags;
        }
    }

    /** A bean class the JSON parser cannot construct: neither a no-argument nor an all-arguments constructor. */
    public static class MbUnbuildable extends MbShape {
        private int corners;

        public MbUnbuildable(final String label, final int corners, final boolean unused) {
            setLabel(label);
            this.corners = corners;
        }

        public int getCorners() {
            return corners;
        }

        public void setCorners(final int corners) {
            this.corners = corners;
        }
    }

    public enum MbColor {
        RED, GREEN
    }

    static final Map<String, Object> SOURCE = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    public interface ElementBase<T> {
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<T> getCachedList(final String key) {
            return (List<T>) SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Collection<T> getCachedCollection(final String key) {
            return (Collection<T>) SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<String, T> getCachedMap(final String key) {
            return (Map<String, T>) SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default java.util.Optional<T> getCachedOptional(final String key) {
            return java.util.Optional.ofNullable((T) SOURCE.get(key));
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default java.util.Optional<List<T>> getCachedOptionalList(final String key) {
            return java.util.Optional.ofNullable((List<T>) SOURCE.get(key));
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Nullable<List<T>> getCachedNullableList(final String key) {
            return u.Nullable.of((List<T>) SOURCE.get(key));
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<String, List<T>> getCachedNested(final String key) {
            return (Map<String, List<T>>) SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<u.Optional<T>> getCachedListOfOptionals(final String key) {
            return (List<u.Optional<T>>) SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<u.Nullable<T>> getCachedListOfNullables(final String key) {
            return (List<u.Nullable<T>>) SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<String, java.util.Optional<T>> getCachedMapOfOptionals(final String key) {
            return (Map<String, java.util.Optional<T>>) SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<String, List<? extends T>> getCachedNestedWildcard(final String key) {
            return (Map<String, List<? extends T>>) SOURCE.get(key);
        }
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    public interface ShapeDao extends UncheckedNonUpdateCrudDao<MbUser, Long, ShapeDao>, ElementBase<MbShape> {
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<Object> getCachedObjectList(final String key) {
            return (List<Object>) SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List getCachedRawList(final String key) {
            return (List) SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<?> getCachedWildcardList(final String key) {
            return (List<?>) SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<String, Object> getCachedObjectMap(final String key) {
            return (Map<String, Object>) SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Object[] getCachedObjectArray(final String key) {
            return (Object[]) SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<String, List<Object>> getCachedObjectNested(final String key) {
            return (Map<String, List<Object>>) SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default java.util.Optional<List<Object>> getCachedOptionalObjectList(final String key) {
            return java.util.Optional.ofNullable((List<Object>) SOURCE.get(key));
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<MbColor, Object> getCachedEnumMap(final String key) {
            return (Map<MbColor, Object>) SOURCE.get(key);
        }

        // Declared as a concrete bean class: read as declared, whatever the elements are.
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<MbCircle> getCachedCircleList(final String key) {
            return (List<MbCircle>) SOURCE.get(key);
        }
    }

    private DataSource ds;
    private ShapeDao dao;

    @BeforeAll
    public void initDb() throws SQLException {
        ds = JdbcUtil.createHikariDataSource("jdbc:h2:mem:dao_cache_json_mixed_bean_elements;DB_CLOSE_DELAY=-1", "sa", "");

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE mb_user (id BIGINT PRIMARY KEY)");
        }

        dao = JdbcUtil.createDao(ShapeDao.class, ds);
    }

    @AfterAll
    public void closeDb() {
        ((com.zaxxer.hikari.HikariDataSource) ds).close();
    }

    private static void assertCircle(final Object actual, final String label, final int radius) {
        assertEquals(MbCircle.class, actual.getClass());
        assertEquals(label, ((MbCircle) actual).getLabel());
        assertEquals(radius, ((MbCircle) actual).getRadius());
    }

    private static void assertSquare(final Object actual, final String label, final int side) {
        assertEquals(MbSquare.class, actual.getClass());
        assertEquals(label, ((MbSquare) actual).getLabel());
        assertEquals(side, ((MbSquare) actual).getSide());
    }

    @Test
    public void testMixedListOfBoundAbstractTypeIsCopiedByElementClass() {
        final MbCircle circle = new MbCircle("c", 2);
        final MbSquare square = new MbSquare("s", 3);
        square.setTags(new ArrayList<>(List.of("a", "b")));
        final List<MbShape> source = new ArrayList<>(Arrays.asList(circle, null, square));
        SOURCE.put("mixedWithNull", source);

        // The first call returns the source itself and caches a copy of it.
        assertSame(source, dao.getCachedList("mixedWithNull"));

        final List<MbShape> first = dao.getCachedList("mixedWithNull");
        final List<MbShape> second = dao.getCachedList("mixedWithNull");

        for (final List<MbShape> copy : List.of(first, second)) {
            assertTrue(copy != source);
            assertEquals(ArrayList.class, copy.getClass());
            assertEquals(3, copy.size());
            // Usable as the declared element type: 4.10.0 failed here with a ClassCastException (HashMap).
            final MbShape shape = copy.get(0);
            assertTrue(shape != circle);
            assertCircle(shape, "c", 2);
            assertNull(copy.get(1));
            assertTrue(copy.get(2) != square);
            assertSquare(copy.get(2), "s", 3);
            assertEquals(List.of("a", "b"), ((MbSquare) copy.get(2)).getTags());
            assertTrue(((MbSquare) copy.get(2)).getTags() != square.getTags());
        }

        // Every hit is a copy of its own: changing one changes neither the cached value nor the source.
        assertTrue(first.get(0) != second.get(0));
        first.get(0).setLabel("changed");
        ((MbSquare) first.get(2)).getTags().add("c");
        first.remove(1);

        final List<MbShape> third = dao.getCachedList("mixedWithNull");
        assertEquals(3, third.size());
        assertCircle(third.get(0), "c", 2);
        assertEquals(List.of("a", "b"), ((MbSquare) third.get(2)).getTags());
        assertEquals("c", circle.getLabel());
    }

    @Test
    public void testUniformAndEmptyAndAllNullListsOfBoundAbstractType() {
        SOURCE.put("uniform", new ArrayList<>(Arrays.asList(new MbCircle("c1", 1), null, new MbCircle("c2", 2))));
        SOURCE.put("empty", new ArrayList<>());
        SOURCE.put("nulls", new ArrayList<>(Arrays.asList(null, null)));

        dao.getCachedList("uniform");
        dao.getCachedList("empty");
        dao.getCachedList("nulls");

        final List<MbShape> uniform = dao.getCachedList("uniform");
        assertTrue(uniform != SOURCE.get("uniform"));
        assertCircle(uniform.get(0), "c1", 1);
        assertNull(uniform.get(1));
        assertCircle(uniform.get(2), "c2", 2);

        assertEquals(new ArrayList<>(), dao.getCachedList("empty"));
        assertTrue(dao.getCachedList("empty") != SOURCE.get("empty"));
        assertEquals(Arrays.asList(null, null), dao.getCachedList("nulls"));
    }

    @Test
    public void testMixedListKeepsContainerKindRules() {
        // A class the parser cannot construct is rebuilt as the default container of its kind.
        SOURCE.put("immutable", List.of(new MbCircle("c", 2), new MbSquare("s", 3)));
        dao.getCachedList("immutable");

        final List<MbShape> immutable = dao.getCachedList("immutable");
        assertEquals(ArrayList.class, immutable.getClass());
        assertCircle(immutable.get(0), "c", 2);
        assertSquare(immutable.get(1), "s", 3);

        // A sorted set keeps its comparator.
        final Comparator<MbShape> byLabelDesc = Comparator.comparing(MbShape::getLabel).reversed();
        final TreeSet<MbShape> sorted = new TreeSet<>(byLabelDesc);
        sorted.add(new MbCircle("a", 1));
        sorted.add(new MbSquare("b", 2));
        sorted.add(new MbCircle("c", 3));
        SOURCE.put("sorted", sorted);
        dao.getCachedCollection("sorted");

        final Collection<MbShape> sortedCopy = dao.getCachedCollection("sorted");
        assertTrue(sortedCopy != sorted);
        assertEquals(TreeSet.class, sortedCopy.getClass());
        assertSame(byLabelDesc, ((TreeSet<MbShape>) sortedCopy).comparator());
        final List<MbShape> inOrder = new ArrayList<>(sortedCopy);
        assertCircle(inOrder.get(0), "c", 3);
        assertSquare(inOrder.get(1), "b", 2);
        assertCircle(inOrder.get(2), "a", 1);

        final Set<MbShape> set = new java.util.LinkedHashSet<>(List.of(new MbSquare("s", 5), new MbCircle("c", 6)));
        SOURCE.put("set", set);
        dao.getCachedCollection("set");

        final Collection<MbShape> setCopy = dao.getCachedCollection("set");
        assertEquals(java.util.LinkedHashSet.class, setCopy.getClass());
        final List<MbShape> setInOrder = new ArrayList<>(setCopy);
        assertSquare(setInOrder.get(0), "s", 5);
        assertCircle(setInOrder.get(1), "c", 6);
    }

    @Test
    public void testMixedMapValuesOfBoundAbstractType() {
        final Map<String, MbShape> source = new LinkedHashMap<>();
        source.put("circle", new MbCircle("c", 4));
        source.put("none", null);
        source.put("square", new MbSquare("s", 5));
        SOURCE.put("shapeMap", source);

        assertSame(source, dao.getCachedMap("shapeMap"));

        for (int call = 0; call < 2; call++) {
            final Map<String, MbShape> copy = dao.getCachedMap("shapeMap");
            assertTrue(copy != source);
            assertEquals(LinkedHashMap.class, copy.getClass());
            assertEquals(List.of("circle", "none", "square"), List.copyOf(copy.keySet()));
            final MbShape shape = copy.get("circle");
            assertTrue(shape != source.get("circle"));
            assertCircle(shape, "c", 4);
            assertTrue(copy.containsKey("none"));
            assertNull(copy.get("none"));
            assertSquare(copy.get("square"), "s", 5);
        }
    }

    @Test
    public void testOptionalOfBoundAbstractType() {
        final MbSquare square = new MbSquare("only", 7);
        SOURCE.put("square", square);
        final List<MbShape> list = new ArrayList<>(List.of(new MbCircle("c", 1), new MbSquare("s", 2)));
        SOURCE.put("optionalList", list);

        assertSame(square, dao.getCachedOptional("square").orElseThrow());
        assertSame(list, dao.getCachedOptionalList("optionalList").orElseThrow());
        assertSame(list, dao.getCachedNullableList("optionalList").orElseThrow());

        for (int call = 0; call < 2; call++) {
            final MbShape copy = dao.getCachedOptional("square").orElseThrow();
            assertTrue(copy != square);
            assertSquare(copy, "only", 7);

            // A container held by the optional: its elements were Maps in 4.10.0.
            final List<MbShape> listCopy = dao.getCachedOptionalList("optionalList").orElseThrow();
            assertTrue(listCopy != list);
            assertCircle(listCopy.get(0), "c", 1);
            assertSquare(listCopy.get(1), "s", 2);

            final List<MbShape> nullableCopy = dao.getCachedNullableList("optionalList").orElseThrow();
            assertTrue(nullableCopy != list);
            assertCircle(nullableCopy.get(0), "c", 1);
            assertSquare(nullableCopy.get(1), "s", 2);
        }

        assertTrue(dao.getCachedOptional("absent").isEmpty());
        assertTrue(dao.getCachedOptional("absent").isEmpty());
        assertTrue(dao.getCachedOptionalList("absent").isEmpty());
    }

    @Test
    public void testNestedMapOfListsOfBoundAbstractType() {
        final Map<String, List<MbShape>> source = new LinkedHashMap<>();
        source.put("mixed", new ArrayList<>(Arrays.asList(new MbCircle("c", 8), new MbSquare("s", 9), null)));
        source.put("circles", new ArrayList<>(List.of(new MbCircle("c1", 1), new MbCircle("c2", 2))));
        source.put("empty", new ArrayList<>());
        SOURCE.put("nested", source);

        assertSame(source, dao.getCachedNested("nested"));

        for (int call = 0; call < 2; call++) {
            final Map<String, List<MbShape>> copy = dao.getCachedNested("nested");
            assertTrue(copy != source);
            assertEquals(List.of("mixed", "circles", "empty"), List.copyOf(copy.keySet()));

            final List<MbShape> mixed = copy.get("mixed");
            assertTrue(mixed != source.get("mixed"));
            assertEquals(3, mixed.size());
            final MbShape shape = mixed.get(0);
            assertCircle(shape, "c", 8);
            assertSquare(mixed.get(1), "s", 9);
            assertNull(mixed.get(2));

            assertCircle(copy.get("circles").get(0), "c1", 1);
            assertCircle(copy.get("circles").get(1), "c2", 2);
            assertTrue(copy.get("empty").isEmpty());
        }
    }

    @Test
    @SuppressWarnings({ "unchecked", "rawtypes" })
    public void testMixedBeansInObjectRawAndWildcardLists() {
        final List<Object> source = new ArrayList<>(
                Arrays.asList(new MbCircle("c", 2), "text", 5L, null, new MbSquare("s", 3), MbColor.GREEN, new ArrayList<>(List.of(new MbCircle("in", 4)))));
        SOURCE.put("objects", source);
        SOURCE.put("uniformObjects", new ArrayList<>(List.of(new MbCircle("u1", 1), new MbCircle("u2", 2))));
        SOURCE.put("scalars", new ArrayList<>(Arrays.asList("a", 1, null, 2.5d)));

        assertSame(source, dao.getCachedObjectList("objects"));
        assertSame(source, dao.getCachedRawList("objects"));
        assertSame(source, dao.getCachedWildcardList("objects"));
        dao.getCachedObjectList("uniformObjects");
        dao.getCachedObjectList("scalars");

        for (int call = 0; call < 2; call++) {
            for (final List<?> copy : List.of(dao.getCachedObjectList("objects"), (List<?>) dao.getCachedRawList("objects"),
                    dao.getCachedWildcardList("objects"))) {
                assertTrue(copy != source);
                assertEquals(7, copy.size());
                // Beans come back as the beans the uncached call returned (Maps in 4.10.0).
                assertTrue(copy.get(0) != source.get(0));
                assertCircle(copy.get(0), "c", 2);
                assertSquare(copy.get(4), "s", 3);
                // The other elements keep the JSON parser's defaults for an untyped position.
                assertEquals("text", copy.get(1));
                assertEquals(5, ((Number) copy.get(2)).intValue());
                assertNull(copy.get(3));
                assertEquals("GREEN", String.valueOf(copy.get(5)));
                // So does a nested untyped container: its bean is a Map, as in 4.10.0.
                assertTrue(copy.get(6) != source.get(6));
                assertEquals("in", ((Map<?, ?>) ((List<?>) copy.get(6)).get(0)).get("label"));
            }

            // Elements sharing a class: as in 4.10.0.
            final List<Object> uniform = dao.getCachedObjectList("uniformObjects");
            assertCircle(uniform.get(0), "u1", 1);
            assertCircle(uniform.get(1), "u2", 2);

            // No bean: the JSON parser's single pass, as in 4.10.0.
            final List<Object> scalars = dao.getCachedObjectList("scalars");
            assertEquals("a", scalars.get(0));
            assertEquals(1, ((Number) scalars.get(1)).intValue());
            assertNull(scalars.get(2));
            assertEquals(2.5d, ((Number) scalars.get(3)).doubleValue());
        }
    }

    @Test
    public void testMixedBeansInObjectMapAndArray() {
        final Map<String, Object> row = new LinkedHashMap<>();
        row.put("circle", new MbCircle("c", 2));
        row.put("name", "n");
        row.put("count", 3);
        row.put("square", new MbSquare("s", 4));
        row.put("at", Timestamp.valueOf("2026-01-02 03:04:05.123456789"));
        SOURCE.put("row", row);

        final Object[] array = { new MbCircle("ac", 5), "x", new MbSquare("as", 6), null };
        SOURCE.put("array", array);

        assertSame(row, dao.getCachedObjectMap("row"));
        assertSame(array, dao.getCachedObjectArray("array"));

        for (int call = 0; call < 2; call++) {
            final Map<String, Object> copy = dao.getCachedObjectMap("row");
            assertTrue(copy != row);
            assertEquals(List.copyOf(row.keySet()), List.copyOf(copy.keySet()));
            assertCircle(copy.get("circle"), "c", 2);
            assertSquare(copy.get("square"), "s", 4);
            assertEquals("n", copy.get("name"));
            assertEquals(3, ((Number) copy.get("count")).intValue());
            assertEquals(row.get("at"), copy.get("at"));

            // Unchanged from 4.10.0: the elements of an Object[] keep the JSON parser's defaults.
            final Object[] arrayCopy = dao.getCachedObjectArray("array");
            assertTrue(arrayCopy != array);
            assertEquals(Object[].class, arrayCopy.getClass());
            assertEquals(4, arrayCopy.length);
            assertEquals("ac", ((Map<?, ?>) arrayCopy[0]).get("label"));
            assertEquals("x", arrayCopy[1]);
            assertEquals("as", ((Map<?, ?>) arrayCopy[2]).get("label"));
            assertNull(arrayCopy[3]);
        }
    }

    // Negative: below the root, a position that is plainly untyped (not declared through a bound type variable) keeps
    // the JSON parser's defaults, as in 4.10.0.
    @Test
    public void testNestedObjectPositionsKeepJsonDefaults() {
        final Map<String, List<Object>> source = new LinkedHashMap<>();
        source.put("mixed", new ArrayList<>(List.of(new MbCircle("c", 1), new MbSquare("s", 2))));
        source.put("uniform", new ArrayList<>(List.of(new MbCircle("u", 3))));
        SOURCE.put("objectNested", source);
        final List<Object> held = new ArrayList<>(List.of(new MbCircle("h", 4), new MbSquare("i", 5)));
        SOURCE.put("heldObjects", held);

        assertSame(source, dao.getCachedObjectNested("objectNested"));
        assertSame(held, dao.getCachedOptionalObjectList("heldObjects").orElseThrow());

        for (int call = 0; call < 2; call++) {
            final Map<String, List<Object>> copy = dao.getCachedObjectNested("objectNested");
            assertTrue(copy != source);
            assertEquals("c", ((Map<?, ?>) copy.get("mixed").get(0)).get("label"));
            assertEquals(2, ((Number) ((Map<?, ?>) copy.get("mixed").get(1)).get("side")).intValue());
            assertEquals("u", ((Map<?, ?>) copy.get("uniform").get(0)).get("label"));

            final List<Object> heldCopy = dao.getCachedOptionalObjectList("heldObjects").orElseThrow();
            assertTrue(heldCopy != held);
            assertEquals("h", ((Map<?, ?>) heldCopy.get(0)).get("label"));
        }
    }

    // The values of an EnumMap are typed like those of a root map.
    @Test
    public void testMixedBeanValuesOfEnumMap() {
        final java.util.EnumMap<MbColor, Object> source = new java.util.EnumMap<>(MbColor.class);
        source.put(MbColor.RED, new MbCircle("c", 1));
        source.put(MbColor.GREEN, new MbSquare("s", 2));
        SOURCE.put("enumMap", source);

        assertSame(source, dao.getCachedEnumMap("enumMap"));

        for (int call = 0; call < 2; call++) {
            final Map<MbColor, Object> copy = dao.getCachedEnumMap("enumMap");
            assertTrue(copy != source);
            assertEquals(java.util.EnumMap.class, copy.getClass());
            assertCircle(copy.get(MbColor.RED), "c", 1);
            assertSquare(copy.get(MbColor.GREEN), "s", 2);
        }
    }

    // A bean class the JSON parser cannot construct must not fail the call: it keeps the untyped form (a Map of its
    // properties) that every mixed element had in 4.10.0, while the other beans are copied as their classes.
    @Test
    public void testUnconstructibleBeanElementFallsBackToMap() {
        final List<MbShape> source = new ArrayList<>(List.of(new MbCircle("c", 2), new MbUnbuildable("u", 5, true)));
        SOURCE.put("unbuildable", source);

        assertSame(source, dao.getCachedList("unbuildable"));

        for (int call = 0; call < 2; call++) {
            final List<?> copy = dao.getCachedList("unbuildable");
            assertEquals(2, copy.size());
            assertCircle(copy.get(0), "c", 2);
            assertTrue(copy.get(1) instanceof Map);
            assertEquals("u", ((Map<?, ?>) copy.get(1)).get("label"));
            assertEquals(5, ((Number) ((Map<?, ?>) copy.get(1)).get("corners")).intValue());
        }
    }

    // Negative: a position declared as a concrete bean class is read as that class in a single pass.
    @Test
    public void testDeclaredConcreteElementTypeIsReadAsDeclared() {
        final List<MbCircle> source = new ArrayList<>(List.of(new MbCircle("c1", 1), new MbCircle("c2", 2)));
        SOURCE.put("declared", source);

        assertSame(source, dao.getCachedCircleList("declared"));

        final List<MbCircle> copy = dao.getCachedCircleList("declared");
        assertTrue(copy != source);
        assertCircle(copy.get(0), "c1", 1);
        assertCircle(copy.get(1), "c2", 2);
    }

    // A bean held by an Optional/Nullable that is itself an element or a map value, declared through a type variable bound
    // to an abstract class (List<Optional<T>>, Map<String, Optional<T>>): only containers held by such a holder were
    // looked into, so the bean came back as a Map (ClassCastException in the caller), as in 4.10.0.
    @Test
    public void testBeanHeldByNestedOptionalOfBoundAbstractTypeIsCopiedAsItsClass() {
        final List<u.Optional<MbShape>> optionals = new ArrayList<>(
                List.of(u.Optional.<MbShape> of(new MbCircle("c", 1)), u.Optional.<MbShape> of(new MbSquare("s", 2)), u.Optional.<MbShape> empty()));
        final List<u.Optional<MbShape>> uniform = new ArrayList<>(
                List.of(u.Optional.<MbShape> of(new MbCircle("u1", 3)), u.Optional.<MbShape> of(new MbCircle("u2", 4))));
        final List<u.Nullable<MbShape>> nullables = new ArrayList<>(
                List.of(u.Nullable.<MbShape> of(new MbSquare("n1", 5)), u.Nullable.<MbShape> of(new MbCircle("n2", 6))));
        final Map<String, java.util.Optional<MbShape>> byKey = new LinkedHashMap<>();
        byKey.put("circle", java.util.Optional.of(new MbCircle("mc", 7)));
        byKey.put("empty", java.util.Optional.empty());
        byKey.put("square", java.util.Optional.of(new MbSquare("ms", 8)));
        SOURCE.put("optionalShapes", optionals);
        SOURCE.put("uniformOptionalShapes", uniform);
        SOURCE.put("nullableShapes", nullables);
        SOURCE.put("optionalShapesByKey", byKey);

        assertSame(optionals, dao.getCachedListOfOptionals("optionalShapes"));
        assertSame(uniform, dao.getCachedListOfOptionals("uniformOptionalShapes"));
        assertSame(nullables, dao.getCachedListOfNullables("nullableShapes"));
        assertSame(byKey, dao.getCachedMapOfOptionals("optionalShapesByKey"));

        for (int call = 0; call < 2; call++) {
            final List<u.Optional<MbShape>> copy = dao.getCachedListOfOptionals("optionalShapes");
            assertTrue(copy != optionals);
            assertEquals(ArrayList.class, copy.getClass());
            assertEquals(3, copy.size());
            // Usable as the declared type.
            final MbShape first = copy.get(0).orElseThrow();
            assertTrue(first != optionals.get(0).orElseThrow());
            assertCircle(first, "c", 1);
            assertSquare(copy.get(1).orElseThrow(), "s", 2);
            assertTrue(copy.get(2).isEmpty());

            final List<u.Optional<MbShape>> uniformCopy = dao.getCachedListOfOptionals("uniformOptionalShapes");
            assertCircle(uniformCopy.get(0).orElseThrow(), "u1", 3);
            assertCircle(uniformCopy.get(1).orElseThrow(), "u2", 4);

            final List<u.Nullable<MbShape>> nullablesCopy = dao.getCachedListOfNullables("nullableShapes");
            assertTrue(nullablesCopy != nullables);
            assertSquare(nullablesCopy.get(0).orElseThrow(), "n1", 5);
            assertCircle(nullablesCopy.get(1).orElseThrow(), "n2", 6);

            final Map<String, java.util.Optional<MbShape>> byKeyCopy = dao.getCachedMapOfOptionals("optionalShapesByKey");
            assertTrue(byKeyCopy != byKey);
            assertEquals(LinkedHashMap.class, byKeyCopy.getClass());
            assertEquals(List.of("circle", "empty", "square"), List.copyOf(byKeyCopy.keySet()));
            final MbShape mapped = byKeyCopy.get("circle").orElseThrow();
            assertTrue(mapped != byKey.get("circle").orElseThrow());
            assertCircle(mapped, "mc", 7);
            assertTrue(byKeyCopy.get("empty").isEmpty());
            assertSquare(byKeyCopy.get("square").orElseThrow(), "ms", 8);
        }

        // Every hit is a copy of its own.
        dao.getCachedListOfOptionals("optionalShapes").get(0).orElseThrow().setLabel("changed");
        assertCircle(dao.getCachedListOfOptionals("optionalShapes").get(0).orElseThrow(), "c", 1);
        assertEquals("c", optionals.get(0).orElseThrow().getLabel());
    }

    // A bean the parser cannot construct, held by a nested Optional, keeps the untyped form and does not fail the call.
    @Test
    public void testUnconstructibleBeanHeldByNestedOptionalFallsBackToMap() {
        final List<u.Optional<MbShape>> source = new ArrayList<>(
                List.of(u.Optional.<MbShape> of(new MbUnbuildable("u", 5, true)), u.Optional.<MbShape> of(new MbCircle("c", 2))));
        SOURCE.put("optionalUnbuildable", source);

        assertSame(source, dao.getCachedListOfOptionals("optionalUnbuildable"));

        for (int call = 0; call < 2; call++) {
            final List<?> copy = dao.getCachedListOfOptionals("optionalUnbuildable");
            assertEquals(2, copy.size());
            final Object unbuildable = ((u.Optional<?>) copy.get(0)).orElseThrow();
            assertTrue(unbuildable instanceof Map);
            assertEquals("u", ((Map<?, ?>) unbuildable).get("label"));
            assertCircle(((u.Optional<?>) copy.get(1)).orElseThrow(), "c", 2);
        }
    }

    // A nested position declared as a wildcard of the type variable (Map<String, List<? extends T>>): the wildcard stayed
    // unresolved, so its beans came back as Maps (ClassCastException in the caller), as in 4.10.0.
    @Test
    public void testNestedWildcardOfBoundAbstractTypeIsCopiedByElementClass() {
        final Map<String, List<? extends MbShape>> source = new LinkedHashMap<>();
        source.put("mixed", new ArrayList<MbShape>(Arrays.asList(new MbCircle("c", 1), null, new MbSquare("s", 2))));
        source.put("circles", new ArrayList<MbCircle>(List.of(new MbCircle("c1", 3), new MbCircle("c2", 4))));
        source.put("empty", new ArrayList<MbShape>());
        SOURCE.put("nestedWildcard", source);

        assertSame(source, dao.getCachedNestedWildcard("nestedWildcard"));

        for (int call = 0; call < 2; call++) {
            final Map<String, List<? extends MbShape>> copy = dao.getCachedNestedWildcard("nestedWildcard");
            assertTrue(copy != source);
            assertEquals(List.of("mixed", "circles", "empty"), List.copyOf(copy.keySet()));
            assertEquals(3, copy.get("mixed").size());
            final MbShape shape = copy.get("mixed").get(0);
            assertTrue(shape != source.get("mixed").get(0));
            assertCircle(shape, "c", 1);
            assertNull(copy.get("mixed").get(1));
            assertSquare(copy.get("mixed").get(2), "s", 2);
            assertCircle(copy.get("circles").get(0), "c1", 3);
            assertCircle(copy.get("circles").get(1), "c2", 4);
            assertTrue(copy.get("empty").isEmpty());
        }
    }

    // Beans of one class the JSON parser cannot construct: typed as the class they share, every call failed, the first,
    // uncached one included ("No all arguments constructor found in class ..."), although such a bean among beans of other
    // classes already kept the untyped form (see testUnconstructibleBeanElementFallsBackToMap).
    @Test
    public void testUniformUnconstructibleBeansFallBackToMaps() {
        final List<MbShape> list = new ArrayList<>(List.of(new MbUnbuildable("u1", 3, true), new MbUnbuildable("u2", 4, true)));
        final MbUnbuildable single = new MbUnbuildable("only", 5, true);
        final Map<String, MbShape> map = new LinkedHashMap<>();
        map.put("a", new MbUnbuildable("m", 6, true));
        final List<Object> objects = new ArrayList<>(List.of(new MbUnbuildable("o", 7, true)));
        SOURCE.put("uniformUnbuildable", list);
        SOURCE.put("heldUnbuildable", single);
        SOURCE.put("mappedUnbuildable", map);
        SOURCE.put("objectUnbuildable", objects);

        assertSame(list, dao.getCachedList("uniformUnbuildable"));
        assertSame(single, dao.getCachedOptional("heldUnbuildable").orElseThrow());
        assertSame(map, dao.getCachedMap("mappedUnbuildable"));
        assertSame(objects, dao.getCachedObjectList("objectUnbuildable"));

        for (int call = 0; call < 2; call++) {
            final List<?> copy = dao.getCachedList("uniformUnbuildable");
            assertTrue(copy != list);
            assertEquals(ArrayList.class, copy.getClass());
            assertEquals(2, copy.size());
            assertTrue(copy.get(0) instanceof Map);
            assertEquals("u1", ((Map<?, ?>) copy.get(0)).get("label"));
            assertEquals(4, ((Number) ((Map<?, ?>) copy.get(1)).get("corners")).intValue());

            final Object held = ((java.util.Optional<?>) dao.getCachedOptional("heldUnbuildable")).orElseThrow();
            assertTrue(held instanceof Map);
            assertEquals("only", ((Map<?, ?>) held).get("label"));
            assertEquals(5, ((Number) ((Map<?, ?>) held).get("corners")).intValue());

            final Map<String, ?> mapCopy = dao.getCachedMap("mappedUnbuildable");
            assertEquals(LinkedHashMap.class, mapCopy.getClass());
            assertTrue(mapCopy.get("a") instanceof Map);
            assertEquals("m", ((Map<?, ?>) mapCopy.get("a")).get("label"));

            // The same holds for a plainly untyped position.
            final List<Object> objectsCopy = dao.getCachedObjectList("objectUnbuildable");
            assertTrue(objectsCopy.get(0) instanceof Map);
            assertEquals("o", ((Map<?, ?>) objectsCopy.get(0)).get("label"));
        }
    }
}
