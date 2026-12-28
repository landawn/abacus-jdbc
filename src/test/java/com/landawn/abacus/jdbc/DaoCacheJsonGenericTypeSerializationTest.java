package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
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
 * Tests for JSON DAO-cache copies of generic return types: bound type variables from generic
 * intermediate DAO interfaces and mixed concrete bean subclasses in abstract/wildcard/Object/raw positions.
 */
public class DaoCacheJsonGenericTypeSerializationTest extends TestBase {

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class BoundTypeVariables {

        @Table("bt_user")
        public static class BtUser {
            @Id
            private long id;

            public long getId() {
                return id;
            }

            public void setId(final long id) {
                this.id = id;
            }
        }

        public static class BtAnimal {
            private long id;
            private String name;

            public BtAnimal() {
            }

            BtAnimal(final long id, final String name) {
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

        public static class BtDog extends BtAnimal {
            private String bark;

            public BtDog() {
            }

            BtDog(final long id, final String name) {
                super(id, name);
                bark = "woof";
            }

            public String getBark() {
                return bark;
            }

            public void setBark(final String bark) {
                this.bark = bark;
            }
        }

        public static class BtCat extends BtAnimal {
            private String meow;

            public BtCat() {
            }

            BtCat(final long id, final String name) {
                super(id, name);
                meow = "meow";
            }

            public String getMeow() {
                return meow;
            }

            public void setMeow(final String meow) {
                this.meow = meow;
            }
        }

        /** A subclass of the concrete bound class that the JSON parser cannot construct: no no-argument constructor. */
        public static class BtHusky extends BtAnimal {
            private String sled;

            public BtHusky(final long id) {
                super(id, "husky" + id);
                sled = "s" + id;
            }

            public String getSled() {
                return sled;
            }

            public void setSled(final String sled) {
                this.sled = sled;
            }
        }

        /** A row class that declares no type parameters of its own. */
        public static class BtRow extends LinkedHashMap<String, Object> {
            private static final long serialVersionUID = 1L;
        }

        public abstract static class BtShape {
            private String label;

            public String getLabel() {
                return label;
            }

            public void setLabel(final String label) {
                this.label = label;
            }
        }

        public static class BtCircle extends BtShape {
            private int radius;

            public BtCircle() {
            }

            BtCircle(final String label, final int radius) {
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

        public static class BtSquare extends BtShape {
            private int side;

            public BtSquare() {
            }

            BtSquare(final String label, final int side) {
                setLabel(label);
                this.side = side;
            }

            public int getSide() {
                return side;
            }

            public void setSide(final int side) {
                this.side = side;
            }
        }

        public interface BtNamed {
            String getName();
        }

        public static class BtPerson implements BtNamed {
            private String name;
            private int age;

            public BtPerson() {
            }

            BtPerson(final String name, final int age) {
                this.name = name;
                this.age = age;
            }

            @Override
            public String getName() {
                return name;
            }

            public void setName(final String name) {
                this.name = name;
            }

            public int getAge() {
                return age;
            }

            public void setAge(final int age) {
                this.age = age;
            }
        }

        public static class BtCompany implements BtNamed {
            private String name;
            private String country;

            public BtCompany() {
            }

            BtCompany(final String name, final String country) {
                this.name = name;
                this.country = country;
            }

            @Override
            public String getName() {
                return name;
            }

            public void setName(final String name) {
                this.name = name;
            }

            public String getCountry() {
                return country;
            }

            public void setCountry(final String country) {
                this.country = country;
            }
        }

        /** An abstract generic bean class. */
        public abstract static class BtAbstractBox<V> {
            private V value;

            public V getValue() {
                return value;
            }

            public void setValue(final V value) {
                this.value = value;
            }
        }

        public static class BtStringBox extends BtAbstractBox<String> {
            private int extra;

            public BtStringBox() {
            }

            BtStringBox(final String value, final int extra) {
                setValue(value);
                this.extra = extra;
            }

            public int getExtra() {
                return extra;
            }

            public void setExtra(final int extra) {
                this.extra = extra;
            }
        }

        public static class BtLabelBox extends BtAbstractBox<String> {
            private String label;

            public BtLabelBox() {
            }

            BtLabelBox(final String value, final String label) {
                setValue(value);
                this.label = label;
            }

            public String getLabel() {
                return label;
            }

            public void setLabel(final String label) {
                this.label = label;
            }
        }

        /** A concrete generic bean class. */
        public static class BtBox<V> {
            private V value;

            public BtBox() {
            }

            BtBox(final V value) {
                this.value = value;
            }

            public V getValue() {
                return value;
            }

            public void setValue(final V value) {
                this.value = value;
            }
        }

        public static class BtFancyBox extends BtBox<String> {
            private String color;

            public BtFancyBox() {
            }

            BtFancyBox(final String value, final String color) {
                super(value);
                this.color = color;
            }

            public String getColor() {
                return color;
            }

            public void setColor(final String color) {
                this.color = color;
            }
        }

        public static class BtSizedBox extends BtBox<String> {
            private int size;

            public BtSizedBox() {
            }

            BtSizedBox(final String value, final int size) {
                super(value);
                this.size = size;
            }

            public int getSize() {
                return size;
            }

            public void setSize(final int size) {
                this.size = size;
            }
        }

        /** A generic interface the JSON parser has no type for (no bean properties of its own). */
        public interface BtHasValue<V> {
            V getValue();
        }

        public static class BtHolder implements BtHasValue<String> {
            private String value;
            private int count;

            public BtHolder() {
            }

            BtHolder(final String value, final int count) {
                this.value = value;
                this.count = count;
            }

            @Override
            public String getValue() {
                return value;
            }

            public void setValue(final String value) {
                this.value = value;
            }

            public int getCount() {
                return count;
            }

            public void setCount(final int count) {
                this.count = count;
            }
        }

        public static class BtRank implements Comparable<BtRank> {
            private String name;

            public BtRank() {
            }

            BtRank(final String name) {
                this.name = name;
            }

            public String getName() {
                return name;
            }

            public void setName(final String name) {
                this.name = name;
            }

            @Override
            public int compareTo(final BtRank other) {
                return name.compareTo(other.name);
            }
        }

        static final Map<String, Object> SOURCE = new ConcurrentHashMap<>();

        @SuppressWarnings("unchecked")
        public interface WholeResultBase<R> {
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default R getCachedResult(final String key) {
                return (R) SOURCE.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Map<String, R> getCachedResultMap(final String key) {
                return (Map<String, R>) SOURCE.get(key);
            }
        }

        @SuppressWarnings("unchecked")
        public interface ElementBase<T> {
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<T> getCachedList(final String key) {
                return (List<T>) SOURCE.get(key);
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
            default Map<String, List<T>> getCachedNested(final String key) {
                return (Map<String, List<T>>) SOURCE.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default u.Optional<T> getCachedUOptional(final String key) {
                return u.Optional.ofNullable((T) SOURCE.get(key));
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default u.Nullable<T> getCachedNullable(final String key) {
                return u.Nullable.of((T) SOURCE.get(key));
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default java.util.Optional<List<T>> getCachedOptionalList(final String key) {
                return java.util.Optional.ofNullable((List<T>) SOURCE.get(key));
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<List<T>> getCachedListOfLists(final String key) {
                return (List<List<T>>) SOURCE.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Map<String, Map<String, T>> getCachedMapOfMaps(final String key) {
                return (Map<String, Map<String, T>>) SOURCE.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<u.Optional<T>> getCachedListOfOptionals(final String key) {
                return (List<u.Optional<T>>) SOURCE.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<? extends T> getCachedWildcardList(final String key) {
                return (List<? extends T>) SOURCE.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Map<String, List<? extends T>> getCachedNestedWildcard(final String key) {
                return (Map<String, List<? extends T>>) SOURCE.get(key);
            }
        }

        @SuppressWarnings("unchecked")
        public interface ArrayBase<T> {
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<T[]> getCachedArrays(final String key) {
                return (List<T[]>) SOURCE.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Map<String, T[]> getCachedArrayMap(final String key) {
                return (Map<String, T[]>) SOURCE.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<T[][]> getCachedArrayArrays(final String key) {
                return (List<T[][]>) SOURCE.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<List<T>[]> getCachedListArrays(final String key) {
                return (List<List<T>[]>) SOURCE.get(key);
            }
        }

        /** Declarations the resolved types are compared with. */
        public interface ReferenceTypes {
            List<? extends BtAnimal> wildcardList();

            Map<String, List<? extends BtAnimal>> nestedWildcard();

            List<? super BtAnimal> lowerBoundedList();

            List<? extends BtShape> wildcardShapeList();
        }

        public interface LowerBoundedBase<T> {
            List<? super T> lowerBoundedList();

            List<?> unboundedList();
        }

        public interface AnimalListDao extends UncheckedNonUpdateCrudDao<BtUser, Long, AnimalListDao>, WholeResultBase<List<BtAnimal>> {
            // Declared directly, not through a type variable.
            @SuppressWarnings("unchecked")
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<BtAnimal> getCachedAnimalList(final String key) {
                return (List<BtAnimal>) SOURCE.get(key);
            }
        }

        public interface ShapeDao extends UncheckedNonUpdateCrudDao<BtUser, Long, ShapeDao>, ElementBase<BtShape> {
        }

        public interface NamedDao extends UncheckedNonUpdateCrudDao<BtUser, Long, NamedDao>, ElementBase<BtNamed> {
        }

        public interface ShapeListDao extends UncheckedNonUpdateCrudDao<BtUser, Long, ShapeListDao>, WholeResultBase<List<BtShape>> {
        }

        public interface AnimalDao extends UncheckedNonUpdateCrudDao<BtUser, Long, AnimalDao>, ElementBase<BtAnimal> {
        }

        public interface RowDao extends UncheckedNonUpdateCrudDao<BtUser, Long, RowDao>, ElementBase<Map<String, Object>> {
        }

        public interface LongRowDao extends UncheckedNonUpdateCrudDao<BtUser, Long, LongRowDao>, ElementBase<Map<String, Long>> {
        }

        public interface NameSetDao extends UncheckedNonUpdateCrudDao<BtUser, Long, NameSetDao>, ElementBase<Set<String>> {
        }

        @SuppressWarnings("rawtypes")
        public interface RawRowDao extends UncheckedNonUpdateCrudDao<BtUser, Long, RawRowDao>, ElementBase<Map> {
        }

        public interface ShapeArrayDao extends UncheckedNonUpdateCrudDao<BtUser, Long, ShapeArrayDao>, ArrayBase<BtShape> {
        }

        public interface DogArrayDao extends UncheckedNonUpdateCrudDao<BtUser, Long, DogArrayDao>, ArrayBase<BtDog> {
        }

        public interface NamedArrayDao extends UncheckedNonUpdateCrudDao<BtUser, Long, NamedArrayDao>, ArrayBase<BtNamed> {
        }

        public interface AbstractBoxDao extends UncheckedNonUpdateCrudDao<BtUser, Long, AbstractBoxDao>, ElementBase<BtAbstractBox<String>>,
                ArrayBase<BtAbstractBox<String>>, WholeResultBase<BtAbstractBox<String>> {
        }

        public interface BoxDao extends UncheckedNonUpdateCrudDao<BtUser, Long, BoxDao>, ElementBase<BtBox<String>>, WholeResultBase<BtBox<String>> {
            // Declared directly, not through a type variable.
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default BtBox<String> getDirectBox(final String key) {
                return new BtFancyBox(key, "blue");
            }
        }

        public interface HasValueDao
                extends UncheckedNonUpdateCrudDao<BtUser, Long, HasValueDao>, ElementBase<BtHasValue<String>>, ArrayBase<BtHasValue<String>> {
        }

        public interface ComparableDao extends UncheckedNonUpdateCrudDao<BtUser, Long, ComparableDao>, ElementBase<Comparable<?>> {
        }

        public interface ComparableLongDao extends UncheckedNonUpdateCrudDao<BtUser, Long, ComparableLongDao>, WholeResultBase<Comparable<Long>> {
            // Declared directly: the JSON parser cannot read a result as an interface it has no type for.
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Comparable<Long> getDirectComparable(final String key) {
                return Long.valueOf(key.length());
            }
        }

        public interface EntryDao
                extends UncheckedNonUpdateCrudDao<BtUser, Long, EntryDao>, ElementBase<Map.Entry<String, Long>>, WholeResultBase<Map.Entry<String, Long>> {
        }

        public interface ObjectDao extends UncheckedNonUpdateCrudDao<BtUser, Long, ObjectDao>, ElementBase<Object> {
        }

        public interface DirectRowDao extends UncheckedNonUpdateCrudDao<BtUser, Long, DirectRowDao> {
            @SuppressWarnings("unchecked")
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<Map<String, Object>> getDirectRows(final String key) {
                return (List<Map<String, Object>>) SOURCE.get(key);
            }

            @SuppressWarnings("unchecked")
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Map<String, List<Object>> getDirectNestedObjects(final String key) {
                return (Map<String, List<Object>>) SOURCE.get(key);
            }
        }

        private DataSource ds;

        @BeforeAll
        public void initDb() throws SQLException {
            ds = JdbcUtil.createHikariDataSource("jdbc:h2:mem:dao_cache_json_bound_type_variable;DB_CLOSE_DELAY=-1", "sa", "");

            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE bt_user (id BIGINT PRIMARY KEY)");
            }
        }

        @AfterAll
        public void closeDb() {
            ((com.zaxxer.hikari.HikariDataSource) ds).close();
        }

        // R = List<BtAnimal>: 4.10.0 left the method's return type R unresolved and copied uniform elements by their runtime
        // class. Resolved to List<BtAnimal>, the elements must not lose the properties of their shared subclass.
        @Test
        public void testTypeVariableBoundToParameterizedTypeKeepsUniformRuntimeSubclass() {
            final AnimalListDao dao = JdbcUtil.createDao(AnimalListDao.class, ds);

            SOURCE.put("dogs", new ArrayList<>(List.of(new BtDog(1, "rex"), new BtDog(2, "fido"))));
            SOURCE.put("mixed", new ArrayList<>(List.of(new BtDog(3, "max"), new BtCat(4, "tom"))));
            SOURCE.put("animals", new ArrayList<>(List.of(new BtAnimal(5, "generic"))));
            final Map<String, List<BtAnimal>> byKind = new LinkedHashMap<>();
            byKind.put("dogs", new ArrayList<>(List.of(new BtDog(6, "bo"))));
            SOURCE.put("byKind", byKind);

            // The first calls return the sources themselves (and cache copies); the calls after them return copies.
            assertTrue(dao.getCachedResult("dogs") == SOURCE.get("dogs"));
            assertTrue(dao.getCachedResult("mixed") == SOURCE.get("mixed"));
            assertTrue(dao.getCachedResult("animals") == SOURCE.get("animals"));
            assertTrue(dao.getCachedAnimalList("dogs") == SOURCE.get("dogs"));
            assertTrue(dao.getCachedResultMap("byKind") == byKind);

            for (int call = 0; call < 2; call++) {
                final List<BtAnimal> dogs = dao.getCachedResult("dogs");
                assertTrue(dogs != SOURCE.get("dogs"));
                assertEquals(2, dogs.size());
                assertEquals(BtDog.class, dogs.get(0).getClass());
                assertEquals(BtDog.class, dogs.get(1).getClass());
                assertEquals("woof", ((BtDog) dogs.get(0)).getBark());
                assertEquals("fido", dogs.get(1).getName());

                // Elements of different subclasses are read as the type the variable's binding declares.
                final List<BtAnimal> mixed = dao.getCachedResult("mixed");
                assertEquals(BtAnimal.class, mixed.get(0).getClass());
                assertEquals(BtAnimal.class, mixed.get(1).getClass());
                assertEquals("tom", mixed.get(1).getName());

                assertEquals(BtAnimal.class, dao.getCachedResult("animals").get(0).getClass());

                // Declared directly: read as declared, as in 4.10.0.
                final List<BtAnimal> direct = dao.getCachedAnimalList("dogs");
                assertEquals(BtAnimal.class, direct.get(0).getClass());
                assertEquals("rex", direct.get(0).getName());

                // The elements of each bound List<BtAnimal> value keep the subclass they share, as those of the result itself do.
                final Map<String, List<BtAnimal>> copy = dao.getCachedResultMap("byKind");
                assertTrue(copy != byKind);
                assertEquals(ArrayList.class, copy.get("dogs").getClass());
                assertEquals(1, copy.get("dogs").size());
                assertEquals(BtDog.class, copy.get("dogs").get(0).getClass());
                assertEquals("bo", copy.get("dogs").get(0).getName());
                assertEquals("woof", ((BtDog) copy.get("dogs").get(0)).getBark());
            }
        }

        // T = an abstract class: 4.10.0 left List<T> unresolved, so uniform elements were copied as their class and mixed ones
        // untyped (as Maps, which are no BtShapes). The abstract class cannot type them either (the JSON parser cannot
        // instantiate it), so each element is copied as its own class.
        @Test
        public void testTypeVariableBoundToAbstractClassDoesNotFailForMixedElements() {
            final ShapeDao dao = JdbcUtil.createDao(ShapeDao.class, ds);

            SOURCE.put("mixedShapes", new ArrayList<>(List.of(new BtCircle("c", 2), new BtSquare("s", 3))));
            SOURCE.put("circles", new ArrayList<>(List.of(new BtCircle("c1", 1), new BtCircle("c2", 2))));
            final Map<String, BtShape> shapeMap = new LinkedHashMap<>();
            shapeMap.put("circle", new BtCircle("c", 4));
            shapeMap.put("square", new BtSquare("s", 5));
            SOURCE.put("shapeMap", shapeMap);
            SOURCE.put("circle", new BtCircle("only", 7));
            final Map<String, List<BtShape>> nested = new LinkedHashMap<>();
            nested.put("circles", new ArrayList<>(List.of(new BtCircle("n", 8))));
            SOURCE.put("nestedShapes", nested);

            assertTrue(dao.getCachedList("mixedShapes") == SOURCE.get("mixedShapes"));
            assertTrue(dao.getCachedList("circles") == SOURCE.get("circles"));
            assertTrue(dao.getCachedMap("shapeMap") == shapeMap);
            assertTrue(dao.getCachedOptional("circle").orElseThrow() == SOURCE.get("circle"));
            assertTrue(dao.getCachedNested("nestedShapes") == nested);

            for (int call = 0; call < 2; call++) {
                // No class is shared, and the bound class cannot be instantiated: each element is copied as its own class.
                final List<BtShape> mixed = dao.getCachedList("mixedShapes");
                assertTrue(mixed != SOURCE.get("mixedShapes"));
                assertEquals(ArrayList.class, mixed.getClass());
                assertEquals(2, mixed.size());
                final BtShape first = mixed.get(0);
                assertEquals(BtCircle.class, first.getClass());
                assertTrue(first != ((List<?>) SOURCE.get("mixedShapes")).get(0));
                assertEquals("c", first.getLabel());
                assertEquals(2, ((BtCircle) first).getRadius());
                assertEquals(BtSquare.class, mixed.get(1).getClass());
                assertEquals("s", mixed.get(1).getLabel());
                assertEquals(3, ((BtSquare) mixed.get(1)).getSide());

                final List<BtShape> circles = dao.getCachedList("circles");
                assertEquals(BtCircle.class, circles.get(0).getClass());
                assertEquals(2, ((BtCircle) circles.get(1)).getRadius());
                assertEquals("c1", circles.get(0).getLabel());

                final Map<String, BtShape> map = dao.getCachedMap("shapeMap");
                assertTrue(map != shapeMap);
                assertEquals(LinkedHashMap.class, map.getClass());
                assertEquals(List.of("circle", "square"), List.copyOf(map.keySet()));
                assertEquals(4, ((BtCircle) map.get("circle")).getRadius());
                assertEquals(BtSquare.class, map.get("square").getClass());
                assertEquals("s", map.get("square").getLabel());
                assertEquals(5, ((BtSquare) map.get("square")).getSide());

                final BtShape circle = dao.getCachedOptional("circle").orElseThrow();
                assertTrue(circle != SOURCE.get("circle"));
                assertEquals(BtCircle.class, circle.getClass());
                assertEquals(7, ((BtCircle) circle).getRadius());

                // A nested List<T>: 4.10.0 read its elements back as Maps, also the ones sharing a class.
                final Map<String, List<BtShape>> nestedCopy = dao.getCachedNested("nestedShapes");
                assertTrue(nestedCopy != nested);
                assertEquals(1, nestedCopy.get("circles").size());
                assertEquals(BtCircle.class, nestedCopy.get("circles").get(0).getClass());
                assertEquals("n", nestedCopy.get("circles").get(0).getLabel());
                assertEquals(8, ((BtCircle) nestedCopy.get("circles").get(0)).getRadius());
            }
        }

        // T = an interface: as for an abstract class.
        @Test
        public void testTypeVariableBoundToInterfaceDoesNotFailForMixedElements() {
            final NamedDao dao = JdbcUtil.createDao(NamedDao.class, ds);

            SOURCE.put("mixedNamed", new ArrayList<>(List.of(new BtPerson("ann", 30), new BtCompany("acme", "US"))));
            SOURCE.put("persons", new ArrayList<>(List.of(new BtPerson("bob", 40), new BtPerson("cy", 50))));
            SOURCE.put("person", new BtPerson("dee", 60));

            assertTrue(dao.getCachedList("mixedNamed") == SOURCE.get("mixedNamed"));
            assertTrue(dao.getCachedList("persons") == SOURCE.get("persons"));
            assertTrue(dao.getCachedOptional("person").orElseThrow() == SOURCE.get("person"));
            final Map<String, List<BtNamed>> nestedNamed = new LinkedHashMap<>();
            nestedNamed.put("mixed", new ArrayList<>(List.of(new BtCompany("init", "DE"), new BtPerson("eve", 20))));
            SOURCE.put("nestedNamed", nestedNamed);
            assertTrue(dao.getCachedNested("nestedNamed") == nestedNamed);

            for (int call = 0; call < 2; call++) {
                final List<BtNamed> nestedMixed = dao.getCachedNested("nestedNamed").get("mixed");
                assertTrue(nestedMixed != nestedNamed.get("mixed"));
                assertEquals("DE", ((BtCompany) nestedMixed.get(0)).getCountry());
                assertEquals(20, ((BtPerson) nestedMixed.get(1)).getAge());

                final List<BtNamed> mixed = dao.getCachedList("mixedNamed");
                assertEquals(2, mixed.size());
                assertEquals(BtPerson.class, mixed.get(0).getClass());
                assertEquals("ann", mixed.get(0).getName());
                assertEquals(30, ((BtPerson) mixed.get(0)).getAge());
                assertEquals(BtCompany.class, mixed.get(1).getClass());
                assertEquals("US", ((BtCompany) mixed.get(1)).getCountry());

                final List<BtNamed> persons = dao.getCachedList("persons");
                assertEquals(BtPerson.class, persons.get(0).getClass());
                assertEquals(50, ((BtPerson) persons.get(1)).getAge());

                final BtNamed person = dao.getCachedOptional("person").orElseThrow();
                assertEquals(BtPerson.class, person.getClass());
                assertEquals("dee", person.getName());
            }
        }

        // R = List<abstract class>: both rules together.
        @Test
        public void testTypeVariableBoundToListOfAbstractClass() {
            final ShapeListDao dao = JdbcUtil.createDao(ShapeListDao.class, ds);

            SOURCE.put("mixedShapeList", new ArrayList<>(List.of(new BtCircle("c", 2), new BtSquare("s", 3))));
            SOURCE.put("squareList", new ArrayList<>(List.of(new BtSquare("s1", 1), new BtSquare("s2", 2))));

            assertTrue(dao.getCachedResult("mixedShapeList") == SOURCE.get("mixedShapeList"));
            assertTrue(dao.getCachedResult("squareList") == SOURCE.get("squareList"));

            for (int call = 0; call < 2; call++) {
                final List<BtShape> mixed = dao.getCachedResult("mixedShapeList");
                assertEquals(2, ((BtCircle) mixed.get(0)).getRadius());
                assertEquals(3, ((BtSquare) mixed.get(1)).getSide());

                final List<BtShape> squares = dao.getCachedResult("squareList");
                assertEquals(BtSquare.class, squares.get(0).getClass());
                assertEquals(2, ((BtSquare) squares.get(1)).getSide());
            }
        }

        @Test
        public void testBoundTypeVariableClassesCollectsTypeArgumentsOfParameterizedBinding() throws Exception {
            final TypeVariable<?> r = WholeResultBase.class.getTypeParameters()[0];
            final Type wholeResult = WholeResultBase.class.getMethod("getCachedResult", String.class).getGenericReturnType();
            final Type resultMap = WholeResultBase.class.getMethod("getCachedResultMap", String.class).getGenericReturnType();
            final Type listOfAnimal = AnimalListDao.class.getMethod("getCachedAnimalList", String.class).getGenericReturnType();

            // The type arguments of the binding, not its raw container class (which boundContainerTypes records).
            assertEquals(Set.of(BtAnimal.class), DaoImpl.boundTypeVariableClasses(wholeResult, Map.of(r, listOfAnimal)));
            assertEquals(Set.of(BtAnimal.class), DaoImpl.boundTypeVariableClasses(resultMap, Map.of(r, listOfAnimal)));
            assertEquals(Set.of(BtAnimal.class), DaoImpl.boundTypeVariableClasses(wholeResult, Map.of(r, BtAnimal.class)));
            // A type argument declared directly is not bound through a type variable.
            assertTrue(DaoImpl.boundTypeVariableClasses(listOfAnimal, Map.of(r, BtAnimal.class)).isEmpty());
            assertFalse(DaoImpl.boundTypeVariableClasses(resultMap, Map.of(r, listOfAnimal)).contains(String.class));
        }

        @Test
        public void testEraseUninstantiableBoundBeanClasses() throws Exception {
            final TypeVariable<?> t = ElementBase.class.getTypeParameters()[0];
            final Type nestedOfT = ElementBase.class.getMethod("getCachedNested", String.class).getGenericReturnType();

            final Type nestedOfShape = DaoImpl.resolveBoundTypeDeeply(nestedOfT, Map.of(t, BtShape.class));
            assertEquals("java.util.Map<java.lang.String, java.util.List<" + BtShape.class.getName() + ">>", nestedOfShape.getTypeName());
            // An abstract bean class bound to a type variable is left to the runtime result.
            assertEquals("java.util.Map<java.lang.String, java.util.List<java.lang.Object>>",
                    DaoImpl.eraseUninstantiableBoundBeanClasses(nestedOfShape, Set.of(BtShape.class)).getTypeName());
            // Not bound through a type variable, a concrete bean class, an interface without bean properties: unchanged.
            assertTrue(DaoImpl.eraseUninstantiableBoundBeanClasses(nestedOfShape, Set.of()) == nestedOfShape);
            assertTrue(DaoImpl.eraseUninstantiableBoundBeanClasses(nestedOfShape, Set.of(BtAnimal.class)) == nestedOfShape);

            final Type nestedOfAnimal = DaoImpl.resolveBoundTypeDeeply(nestedOfT, Map.of(t, BtAnimal.class));
            assertTrue(DaoImpl.eraseUninstantiableBoundBeanClasses(nestedOfAnimal, Set.of(BtAnimal.class)) == nestedOfAnimal);

            final Type nestedOfNamed = DaoImpl.resolveBoundTypeDeeply(nestedOfT, Map.of(t, BtNamed.class));
            assertTrue(DaoImpl.eraseUninstantiableBoundBeanClasses(nestedOfNamed, Set.of(BtNamed.class)) == nestedOfNamed);

            final Type nestedOfNumber = DaoImpl.resolveBoundTypeDeeply(nestedOfT, Map.of(t, Number.class));
            assertTrue(DaoImpl.eraseUninstantiableBoundBeanClasses(nestedOfNumber, Set.of(Number.class)) == nestedOfNumber);
        }

        private static Map<String, Object> row(final Object... keysAndValues) {
            final Map<String, Object> row = new LinkedHashMap<>();

            for (int i = 0; i < keysAndValues.length; i += 2) {
                row.put((String) keysAndValues[i], keysAndValues[i + 1]);
            }

            return row;
        }

        // T = Map<String, Object>: 4.10.0 left List<T>/Optional<T>/Map<String, T> unresolved and typed the rows by the class
        // they share, so LinkedHashMap rows kept their class and column order. Read as the resolved Map<String, Object>, they
        // came back as HashMaps: a cache hit iterated the columns in another order than the uncached call.
        @Test
        public void testTypeVariableBoundToParameterizedMapKeepsRowClassAndOrder() {
            final RowDao dao = JdbcUtil.createDao(RowDao.class, ds);

            // Keys in an order that a HashMap does not iterate in.
            final List<String> columns = List.of("c", "b", "a");
            final List<Map<String, Object>> rows = new ArrayList<>(List.of(row("c", "1", "b", "2", "a", "3"), row("c", "6", "b", "7", "a", "8")));
            final Map<String, Object> single = row("c", "x", "b", "y", "a", "z");
            final Map<String, Map<String, Object>> rowsByKey = new LinkedHashMap<>();
            rowsByKey.put("k2", row("c", "1", "b", "2", "a", "3"));
            rowsByKey.put("k1", row("c", "4", "b", "5", "a", "6"));
            SOURCE.put("rows", rows);
            SOURCE.put("singleRow", single);
            SOURCE.put("rowsByKey", rowsByKey);
            assertFalse(columns.equals(List.copyOf(new HashMap<>(single).keySet())), "the keys must not be in hash order");

            assertSame(rows, dao.getCachedList("rows"));
            assertSame(single, dao.getCachedUOptional("singleRow").orElseThrow());
            assertSame(single, dao.getCachedOptional("singleRow").orElseThrow());
            assertSame(single, dao.getCachedNullable("singleRow").orElseThrow());
            assertSame(rowsByKey, dao.getCachedMap("rowsByKey"));

            for (int call = 0; call < 2; call++) {
                final List<Map<String, Object>> copy = dao.getCachedList("rows");
                assertNotSame(rows, copy);
                assertEquals(rows, copy);

                for (int i = 0; i < rows.size(); i++) {
                    assertNotSame(rows.get(i), copy.get(i));
                    assertEquals(LinkedHashMap.class, copy.get(i).getClass());
                    assertEquals(columns, List.copyOf(copy.get(i).keySet()));
                }

                for (final Map<String, Object> held : List.of(dao.getCachedUOptional("singleRow").orElseThrow(),
                        dao.getCachedOptional("singleRow").orElseThrow(), dao.getCachedNullable("singleRow").orElseThrow())) {
                    assertNotSame(single, held);
                    assertEquals(LinkedHashMap.class, held.getClass());
                    assertEquals(columns, List.copyOf(held.keySet()));
                    assertEquals(single, held);
                }

                final Map<String, Map<String, Object>> byKey = dao.getCachedMap("rowsByKey");
                assertNotSame(rowsByKey, byKey);
                assertEquals(List.of("k2", "k1"), List.copyOf(byKey.keySet()));

                for (final String key : rowsByKey.keySet()) {
                    assertNotSame(rowsByKey.get(key), byKey.get(key));
                    assertEquals(LinkedHashMap.class, byKey.get(key).getClass());
                    assertEquals(columns, List.copyOf(byKey.get(key).keySet()));
                    assertEquals(rowsByKey.get(key), byKey.get(key));
                }
            }

            // Every hit is a copy of its own: changing one changes neither the cached value nor the source.
            final List<Map<String, Object>> changed = dao.getCachedList("rows");
            changed.get(0).put("d", "new");
            changed.remove(1);
            assertEquals(rows, dao.getCachedList("rows"));
            assertEquals(2, rows.size());
            assertEquals(columns, List.copyOf(rows.get(0).keySet()));
        }

        // The rows keep their class also where the copy goes entry by entry (a Timestamp value is copied exactly), and rows of
        // different classes are read as the declared type.
        @Test
        public void testTypeVariableBoundToParameterizedMap_entryByEntryCopyAndMixedRowClasses() {
            final RowDao dao = JdbcUtil.createDao(RowDao.class, ds);

            final Timestamp at = Timestamp.valueOf("2026-01-02 03:04:05.123456789");
            final List<Map<String, Object>> timed = new ArrayList<>(List.of(row("c", at, "b", "2", "a", "3"), row("c", at, "b", "7", "a", "8")));
            SOURCE.put("timedRows", timed);
            SOURCE.put("timedRow", row("c", at, "b", "2", "a", "3"));
            final List<Map<String, Object>> mixed = new ArrayList<>(List.of(row("c", "1", "b", "2", "a", "3"), new HashMap<>(row("c", "6", "b", "7"))));
            SOURCE.put("mixedRows", mixed);

            assertSame(timed, dao.getCachedList("timedRows"));
            assertSame(SOURCE.get("timedRow"), dao.getCachedUOptional("timedRow").orElseThrow());
            assertSame(mixed, dao.getCachedList("mixedRows"));

            for (int call = 0; call < 2; call++) {
                final List<Map<String, Object>> copy = dao.getCachedList("timedRows");
                assertNotSame(timed, copy);
                assertEquals(timed, copy);

                for (final Map<String, Object> row : copy) {
                    assertEquals(LinkedHashMap.class, row.getClass());
                    assertEquals(List.of("c", "b", "a"), List.copyOf(row.keySet()));
                    assertEquals(at, row.get("c"));
                    assertNotSame(at, row.get("c"));
                }

                final Map<String, Object> held = dao.getCachedUOptional("timedRow").orElseThrow();
                assertEquals(LinkedHashMap.class, held.getClass());
                assertEquals(List.of("c", "b", "a"), List.copyOf(held.keySet()));
                assertEquals(at, held.get("c"));

                // No class is shared: the rows are read as the declared Map<String, Object>, as 4.10.0 read them untyped.
                final List<Map<String, Object>> mixedCopy = dao.getCachedList("mixedRows");
                assertNotSame(mixed, mixedCopy);
                assertEquals(mixed, mixedCopy);
                assertEquals(HashMap.class, mixedCopy.get(0).getClass());
                assertEquals(HashMap.class, mixedCopy.get(1).getClass());
            }
        }

        // A held map of a class the parser cannot construct was rebuilt by 4.10.0 as a LinkedHashMap (the Optional<T> was
        // unresolved), iterating like the source; the resolved Map<String, Object> made it a HashMap.
        @Test
        public void testTypeVariableBoundToParameterizedMap_heldUnmodifiableViewKeepsOrder() {
            final RowDao dao = JdbcUtil.createDao(RowDao.class, ds);

            final Map<String, Object> view = Collections.unmodifiableMap(row("c", "1", "b", "2", "a", "3"));
            SOURCE.put("unmodifiableRow", view);
            SOURCE.put("nestedUnmodifiableRow", List.of(u.Optional.of(view)));

            assertSame(view, dao.getCachedUOptional("unmodifiableRow").orElseThrow());
            assertSame(view, dao.getCachedOptional("unmodifiableRow").orElseThrow());
            assertSame(view, dao.getCachedNullable("unmodifiableRow").orElseThrow());
            assertSame(view, dao.getCachedListOfOptionals("nestedUnmodifiableRow").getFirst().orElseThrow());

            for (int call = 0; call < 2; call++) {
                for (final Map<String, Object> held : List.of(dao.getCachedUOptional("unmodifiableRow").orElseThrow(),
                        dao.getCachedOptional("unmodifiableRow").orElseThrow(), dao.getCachedNullable("unmodifiableRow").orElseThrow(),
                        dao.getCachedListOfOptionals("nestedUnmodifiableRow").getFirst().orElseThrow())) {
                    assertNotSame(view, held);
                    assertEquals(LinkedHashMap.class, held.getClass());
                    assertEquals(List.of("c", "b", "a"), List.copyOf(held.keySet()));
                    assertEquals(view, held);
                }
            }
        }

        // The rows of a nested List<T> keep their class too (4.10.0 read them untyped, as HashMaps), a row class of the
        // application is kept whatever type parameters it declares, and a sorted row keeps its comparator.
        @Test
        public void testTypeVariableBoundToParameterizedMap_nestedRowsCustomRowClassAndSortedRow() {
            final RowDao dao = JdbcUtil.createDao(RowDao.class, ds);

            final Map<String, List<Map<String, Object>>> nested = new LinkedHashMap<>();
            nested.put("linked", new ArrayList<>(List.of(row("c", "1", "b", "2", "a", "3"), row("c", "4", "b", "5", "a", "6"))));
            nested.put("hashed", new ArrayList<>(List.of(new HashMap<>(row("c", "7", "b", "8")))));
            SOURCE.put("nestedRows", nested);
            final BtRow custom = new BtRow();
            custom.put("c", 1);
            custom.put("b", "2");
            custom.put("a", "3");
            final List<Map<String, Object>> customRows = new ArrayList<>(List.of(custom));
            SOURCE.put("customRows", customRows);
            final Comparator<String> reversed = Comparator.reverseOrder();
            final TreeMap<String, Object> sorted = new TreeMap<>(reversed);
            sorted.putAll(row("a", "1", "b", "2", "c", "3"));
            SOURCE.put("sortedRow", sorted);
            final List<Map<String, Object>> wildcardRows = new ArrayList<>(List.of(row("c", "1", "b", "2", "a", "3")));
            SOURCE.put("wildcardRows", wildcardRows);
            final Map<String, List<? extends Map<String, Object>>> nestedWildcardRows = new LinkedHashMap<>();
            nestedWildcardRows.put("k", new ArrayList<>(List.of(row("c", "4", "b", "5", "a", "6"))));
            SOURCE.put("nestedWildcardRows", nestedWildcardRows);

            assertSame(nested, dao.getCachedNested("nestedRows"));
            assertSame(customRows, dao.getCachedList("customRows"));
            assertSame(sorted, dao.getCachedUOptional("sortedRow").orElseThrow());
            assertSame(wildcardRows, dao.getCachedWildcardList("wildcardRows"));
            assertSame(nestedWildcardRows, dao.getCachedNestedWildcard("nestedWildcardRows"));

            for (int call = 0; call < 2; call++) {
                final Map<String, List<Map<String, Object>>> copy = dao.getCachedNested("nestedRows");
                assertNotSame(nested, copy);
                assertEquals(nested, copy);
                assertEquals(List.of("linked", "hashed"), List.copyOf(copy.keySet()));

                for (final Map<String, Object> row : copy.get("linked")) {
                    assertEquals(LinkedHashMap.class, row.getClass());
                    assertEquals(List.of("c", "b", "a"), List.copyOf(row.keySet()));
                }

                assertNotSame(nested.get("linked").get(0), copy.get("linked").get(0));
                assertEquals(HashMap.class, copy.get("hashed").get(0).getClass());

                final Map<String, Object> customCopy = dao.getCachedList("customRows").get(0);
                assertNotSame(custom, customCopy);
                assertEquals(BtRow.class, customCopy.getClass());
                assertEquals(List.of("c", "b", "a"), List.copyOf(customCopy.keySet()));
                assertEquals(custom, customCopy);

                final Map<String, Object> sortedCopy = dao.getCachedUOptional("sortedRow").orElseThrow();
                assertNotSame(sorted, sortedCopy);
                assertEquals(TreeMap.class, sortedCopy.getClass());
                assertSame(reversed, ((TreeMap<String, Object>) sortedCopy).comparator());
                assertEquals(List.of("c", "b", "a"), List.copyOf(sortedCopy.keySet()));
                assertEquals(sorted, sortedCopy);

                // A wildcard of the type variable (List<? extends T>) is read as the type variable is: 4.10.0, leaving the
                // wildcard unresolved, typed these rows by their class too.
                final Map<String, Object> wildcardCopy = dao.getCachedWildcardList("wildcardRows").get(0);
                assertNotSame(wildcardRows.get(0), wildcardCopy);
                assertEquals(LinkedHashMap.class, wildcardCopy.getClass());
                assertEquals(List.of("c", "b", "a"), List.copyOf(wildcardCopy.keySet()));
                assertEquals(wildcardRows.get(0), wildcardCopy);

                final Map<String, Object> nestedWildcardCopy = dao.getCachedNestedWildcard("nestedWildcardRows").get("k").get(0);
                assertEquals(LinkedHashMap.class, nestedWildcardCopy.getClass());
                assertEquals(List.of("c", "b", "a"), List.copyOf(nestedWildcardCopy.keySet()));
            }
        }

        // The type arguments of the binding type the rows that are read as their runtime class: T = Map<String, Long>.
        @Test
        @SuppressWarnings({ "unchecked", "rawtypes" })
        public void testTypeVariableBoundToParameterizedMapKeepsDeclaredValueType() {
            final LongRowDao dao = JdbcUtil.createDao(LongRowDao.class, ds);

            final Map<String, Long> counts = new LinkedHashMap<>();
            counts.put("z", 1L);
            counts.put("a", 2L);
            final List<Map<String, Long>> rows = new ArrayList<>(List.of(counts));
            SOURCE.put("longRows", rows);
            SOURCE.put("longRow", counts);

            assertSame(rows, dao.getCachedList("longRows"));
            assertSame(counts, dao.getCachedUOptional("longRow").orElseThrow());

            for (int call = 0; call < 2; call++) {
                final Map<String, Long> copy = dao.getCachedList("longRows").get(0);
                assertNotSame(counts, copy);
                assertEquals(LinkedHashMap.class, copy.getClass());
                assertEquals(List.of("z", "a"), List.copyOf(copy.keySet()));
                // Not the Integer of an untyped JSON number.
                assertEquals(Long.class, copy.get("z").getClass());
                assertEquals(counts, copy);

                final Map<String, Long> held = dao.getCachedUOptional("longRow").orElseThrow();
                assertEquals(LinkedHashMap.class, held.getClass());
                assertEquals(Long.class, held.get("a").getClass());
                assertEquals(counts, held);
            }

            // A raw binding (T = Map) yields to the runtime class as well, as before.
            final RawRowDao rawDao = JdbcUtil.createDao(RawRowDao.class, ds);
            final List<Map> rawRows = new ArrayList<>(List.of(row("c", "1", "b", "2", "a", "3")));
            SOURCE.put("rawRows", rawRows);
            assertSame(rawRows, rawDao.getCachedList("rawRows"));
            final Map rawCopy = rawDao.getCachedList("rawRows").get(0);
            assertEquals(LinkedHashMap.class, rawCopy.getClass());
            assertEquals(List.of("c", "b", "a"), List.copyOf(rawCopy.keySet()));
        }

        // T = Set<String>: a TreeSet came back as a HashSet, a LinkedHashSet lost its order.
        @Test
        public void testTypeVariableBoundToParameterizedSetKeepsSetClassAndOrder() {
            final NameSetDao dao = JdbcUtil.createDao(NameSetDao.class, ds);

            final List<String> insertionOrder = List.of("c", "b", "a");
            assertFalse(insertionOrder.equals(List.copyOf(new java.util.HashSet<>(insertionOrder))), "the elements must not be in hash order");

            final List<Set<String>> treeSets = new ArrayList<>(List.of(new TreeSet<>(insertionOrder), new TreeSet<>(List.of("y", "x"))));
            final List<Set<String>> linkedSets = new ArrayList<>(List.of(new LinkedHashSet<>(insertionOrder)));
            final Comparator<String> reversed = Comparator.reverseOrder();
            final TreeSet<String> reversedSet = new TreeSet<>(reversed);
            reversedSet.addAll(insertionOrder);
            final List<Set<String>> reversedSets = new ArrayList<>(List.of(reversedSet));
            final List<Set<String>> mixedSets = new ArrayList<>(List.of(new TreeSet<>(insertionOrder), new LinkedHashSet<>(insertionOrder)));
            final Map<String, Set<String>> setsByKey = new LinkedHashMap<>();
            setsByKey.put("k", new LinkedHashSet<>(insertionOrder));
            SOURCE.put("treeSets", treeSets);
            SOURCE.put("linkedSets", linkedSets);
            SOURCE.put("reversedSets", reversedSets);
            SOURCE.put("mixedSets", mixedSets);
            SOURCE.put("linkedSet", new LinkedHashSet<>(insertionOrder));
            SOURCE.put("setsByKey", setsByKey);

            assertSame(treeSets, dao.getCachedList("treeSets"));
            assertSame(linkedSets, dao.getCachedList("linkedSets"));
            assertSame(reversedSets, dao.getCachedList("reversedSets"));
            assertSame(mixedSets, dao.getCachedList("mixedSets"));
            assertSame(SOURCE.get("linkedSet"), dao.getCachedUOptional("linkedSet").orElseThrow());
            assertSame(setsByKey, dao.getCachedMap("setsByKey"));

            for (int call = 0; call < 2; call++) {
                final List<Set<String>> treeCopy = dao.getCachedList("treeSets");
                assertNotSame(treeSets, treeCopy);
                assertEquals(TreeSet.class, treeCopy.get(0).getClass());
                assertEquals(TreeSet.class, treeCopy.get(1).getClass());
                assertNotSame(treeSets.get(0), treeCopy.get(0));
                assertEquals(List.of("a", "b", "c"), List.copyOf(treeCopy.get(0)));
                assertEquals(List.of("x", "y"), List.copyOf(treeCopy.get(1)));

                final Set<String> linkedCopy = dao.getCachedList("linkedSets").get(0);
                assertNotSame(linkedSets.get(0), linkedCopy);
                assertEquals(LinkedHashSet.class, linkedCopy.getClass());
                assertEquals(insertionOrder, List.copyOf(linkedCopy));

                // A sorted set with a comparator keeps it.
                final Set<String> reversedCopy = dao.getCachedList("reversedSets").get(0);
                assertNotSame(reversedSet, reversedCopy);
                assertEquals(TreeSet.class, reversedCopy.getClass());
                assertSame(reversed, ((TreeSet<String>) reversedCopy).comparator());
                assertEquals(insertionOrder, List.copyOf(reversedCopy));

                // No class is shared: read as the declared Set<String>.
                final List<Set<String>> mixedCopy = dao.getCachedList("mixedSets");
                assertEquals(mixedSets, mixedCopy);
                assertNotSame(mixedSets.get(1), mixedCopy.get(1));

                final Set<String> held = dao.getCachedUOptional("linkedSet").orElseThrow();
                assertNotSame(SOURCE.get("linkedSet"), held);
                assertEquals(LinkedHashSet.class, held.getClass());
                assertEquals(insertionOrder, List.copyOf(held));

                final Set<String> byKey = dao.getCachedMap("setsByKey").get("k");
                assertNotSame(setsByKey.get("k"), byKey);
                assertEquals(LinkedHashSet.class, byKey.getClass());
                assertEquals(insertionOrder, List.copyOf(byKey));
            }
        }

        // R = List<BtAnimal> as the values of a Map<String, R>: LinkedList values came back as ArrayLists.
        @Test
        public void testTypeVariableBoundToParameterizedListKeepsListClassOfMapValues() {
            final AnimalListDao dao = JdbcUtil.createDao(AnimalListDao.class, ds);

            final Map<String, List<BtAnimal>> linked = new LinkedHashMap<>();
            linked.put("dogs", new LinkedList<>(List.of(new BtDog(1, "rex"), new BtDog(2, "fido"))));
            linked.put("cats", new LinkedList<>(List.of(new BtCat(3, "tom"))));
            linked.put("mixed", new LinkedList<>(List.of(new BtDog(4, "max"), new BtCat(5, "kit"))));
            SOURCE.put("linkedByKind", linked);
            final Map<String, List<BtAnimal>> differing = new LinkedHashMap<>();
            differing.put("linked", new LinkedList<>(List.of(new BtDog(6, "bo"))));
            differing.put("array", new ArrayList<>(List.of(new BtCat(7, "mo"))));
            SOURCE.put("differingByKind", differing);

            assertSame(linked, dao.getCachedResultMap("linkedByKind"));
            assertSame(differing, dao.getCachedResultMap("differingByKind"));

            for (int call = 0; call < 2; call++) {
                final Map<String, List<BtAnimal>> copy = dao.getCachedResultMap("linkedByKind");
                assertNotSame(linked, copy);
                assertEquals(List.of("dogs", "cats", "mixed"), List.copyOf(copy.keySet()));

                for (final String key : linked.keySet()) {
                    assertNotSame(linked.get(key), copy.get(key));
                    assertEquals(LinkedList.class, copy.get(key).getClass());
                    assertEquals(linked.get(key).size(), copy.get(key).size());
                }

                // The elements of each list keep the subclass they share; others are read as the bound class.
                assertEquals(BtDog.class, copy.get("dogs").get(0).getClass());
                assertEquals("woof", ((BtDog) copy.get("dogs").get(1)).getBark());
                assertEquals("fido", copy.get("dogs").get(1).getName());
                assertEquals(BtCat.class, copy.get("cats").get(0).getClass());
                assertEquals("meow", ((BtCat) copy.get("cats").get(0)).getMeow());
                assertEquals(BtAnimal.class, copy.get("mixed").get(0).getClass());
                assertEquals(BtAnimal.class, copy.get("mixed").get(1).getClass());
                assertEquals("kit", copy.get("mixed").get(1).getName());

                // Lists of different classes are read as the declared List.
                final Map<String, List<BtAnimal>> differingCopy = dao.getCachedResultMap("differingByKind");
                assertEquals(ArrayList.class, differingCopy.get("linked").getClass());
                assertEquals(ArrayList.class, differingCopy.get("array").getClass());
                assertEquals(BtDog.class, differingCopy.get("linked").get(0).getClass());
                assertEquals("bo", differingCopy.get("linked").get(0).getName());
                assertEquals(BtCat.class, differingCopy.get("array").get(0).getClass());
            }
        }

        // T = a concrete class in a nested position: a cache hit returned the Dogs of the uncached call cut down to the bound
        // class (their own properties lost), although the elements of the result itself kept the subclass they share.
        @Test
        public void testNestedElementsOfConcreteBoundTypeKeepSharedSubclass() {
            final AnimalDao dao = JdbcUtil.createDao(AnimalDao.class, ds);

            final Map<String, List<BtAnimal>> nested = new LinkedHashMap<>();
            nested.put("dogs", new ArrayList<>(List.of(new BtDog(1, "rex"), new BtDog(2, "fido"))));
            nested.put("cats", new ArrayList<>(Arrays.asList(new BtCat(3, "tom"), null)));
            nested.put("mixed", new ArrayList<>(List.of(new BtDog(4, "max"), new BtCat(5, "kit"))));
            nested.put("animals", new ArrayList<>(List.of(new BtAnimal(6, "generic"))));
            nested.put("empty", new ArrayList<>());
            nested.put("none", null);
            SOURCE.put("nestedAnimals", nested);
            SOURCE.put("heldDogs", new ArrayList<>(List.of(new BtDog(7, "d7"), new BtDog(8, "d8"))));
            SOURCE.put("heldMixed", new ArrayList<>(List.of(new BtDog(9, "d9"), new BtCat(10, "c10"))));
            final List<List<BtAnimal>> lists = new ArrayList<>();
            lists.add(new ArrayList<>(List.of(new BtDog(11, "d11"))));
            lists.add(new ArrayList<>(List.of(new BtDog(12, "d12"), new BtCat(13, "c13"))));
            lists.add(new ArrayList<>(List.of(new BtCat(14, "c14"), new BtCat(15, "c15"))));
            SOURCE.put("animalLists", lists);
            final Map<String, Map<String, BtAnimal>> maps = new LinkedHashMap<>();
            maps.put("uniform", new LinkedHashMap<>(Map.of("a", new BtDog(16, "d16"))));
            final Map<String, BtAnimal> mixedMap = new LinkedHashMap<>();
            mixedMap.put("a", new BtDog(17, "d17"));
            mixedMap.put("b", new BtCat(18, "c18"));
            maps.put("mixed", mixedMap);
            SOURCE.put("animalMaps", maps);
            final List<u.Optional<BtAnimal>> optionals = new ArrayList<>(
                    List.of(u.Optional.<BtAnimal> of(new BtDog(19, "d19")), u.Optional.<BtAnimal> of(new BtCat(20, "c20")), u.Optional.<BtAnimal> empty()));
            SOURCE.put("animalOptionals", optionals);

            assertSame(nested, dao.getCachedNested("nestedAnimals"));
            assertSame(SOURCE.get("heldDogs"), dao.getCachedOptionalList("heldDogs").orElseThrow());
            assertSame(SOURCE.get("heldMixed"), dao.getCachedOptionalList("heldMixed").orElseThrow());
            assertSame(lists, dao.getCachedListOfLists("animalLists"));
            assertSame(maps, dao.getCachedMapOfMaps("animalMaps"));
            assertSame(optionals, dao.getCachedListOfOptionals("animalOptionals"));

            for (int call = 0; call < 2; call++) {
                final Map<String, List<BtAnimal>> copy = dao.getCachedNested("nestedAnimals");
                assertNotSame(nested, copy);
                assertEquals(List.copyOf(Arrays.asList("dogs", "cats", "mixed", "animals", "empty", "none")), List.copyOf(copy.keySet()));
                assertNotSame(nested.get("dogs"), copy.get("dogs"));
                assertNotSame(nested.get("dogs").get(0), copy.get("dogs").get(0));
                assertEquals(BtDog.class, copy.get("dogs").get(0).getClass());
                assertEquals(BtDog.class, copy.get("dogs").get(1).getClass());
                assertEquals("woof", ((BtDog) copy.get("dogs").get(0)).getBark());
                assertEquals("fido", copy.get("dogs").get(1).getName());
                assertEquals(2, copy.get("cats").size());
                assertEquals(BtCat.class, copy.get("cats").get(0).getClass());
                assertEquals("meow", ((BtCat) copy.get("cats").get(0)).getMeow());
                assertNull(copy.get("cats").get(1));
                // Elements of different subclasses are read as the type the variable's binding declares, as at the root.
                assertEquals(BtAnimal.class, copy.get("mixed").get(0).getClass());
                assertEquals(BtAnimal.class, copy.get("mixed").get(1).getClass());
                assertEquals("kit", copy.get("mixed").get(1).getName());
                assertEquals(BtAnimal.class, copy.get("animals").get(0).getClass());
                assertTrue(copy.get("empty").isEmpty());
                assertTrue(copy.containsKey("none"));
                assertNull(copy.get("none"));

                final List<BtAnimal> heldDogs = dao.getCachedOptionalList("heldDogs").orElseThrow();
                assertNotSame(SOURCE.get("heldDogs"), heldDogs);
                assertEquals(BtDog.class, heldDogs.get(0).getClass());
                assertEquals("woof", ((BtDog) heldDogs.get(1)).getBark());
                final List<BtAnimal> heldMixed = dao.getCachedOptionalList("heldMixed").orElseThrow();
                assertEquals(BtAnimal.class, heldMixed.get(0).getClass());
                assertEquals("c10", heldMixed.get(1).getName());

                final List<List<BtAnimal>> listsCopy = dao.getCachedListOfLists("animalLists");
                assertNotSame(lists, listsCopy);
                assertEquals(BtDog.class, listsCopy.get(0).get(0).getClass());
                assertEquals(BtAnimal.class, listsCopy.get(1).get(0).getClass());
                assertEquals(BtAnimal.class, listsCopy.get(1).get(1).getClass());
                assertEquals(BtCat.class, listsCopy.get(2).get(0).getClass());
                assertEquals("c15", listsCopy.get(2).get(1).getName());

                final Map<String, Map<String, BtAnimal>> mapsCopy = dao.getCachedMapOfMaps("animalMaps");
                assertNotSame(maps, mapsCopy);
                assertEquals(BtDog.class, mapsCopy.get("uniform").get("a").getClass());
                assertEquals("woof", ((BtDog) mapsCopy.get("uniform").get("a")).getBark());
                assertEquals(BtAnimal.class, mapsCopy.get("mixed").get("a").getClass());
                assertEquals("c18", mapsCopy.get("mixed").get("b").getName());

                // The value of each nested Optional is looked at on its own.
                final List<u.Optional<BtAnimal>> optionalsCopy = dao.getCachedListOfOptionals("animalOptionals");
                assertNotSame(optionals, optionalsCopy);
                assertEquals(3, optionalsCopy.size());
                assertEquals(BtDog.class, optionalsCopy.get(0).orElseThrow().getClass());
                assertEquals("woof", ((BtDog) optionalsCopy.get(0).orElseThrow()).getBark());
                assertEquals(BtCat.class, optionalsCopy.get(1).orElseThrow().getClass());
                assertEquals("c20", optionalsCopy.get(1).orElseThrow().getName());
                assertTrue(optionalsCopy.get(2).isEmpty());
            }

            // Every hit is a copy of its own.
            final Map<String, List<BtAnimal>> changed = dao.getCachedNested("nestedAnimals");
            changed.get("dogs").get(0).setName("changed");
            changed.get("dogs").remove(1);
            final Map<String, List<BtAnimal>> again = dao.getCachedNested("nestedAnimals");
            assertEquals(2, again.get("dogs").size());
            assertEquals("rex", again.get("dogs").get(0).getName());
            assertEquals("rex", nested.get("dogs").get(0).getName());
        }

        // A subclass of the concrete bound class that the parser cannot construct, shared by all elements: typed as that
        // subclass, every call failed, the first, uncached one included. The bound class can be built.
        @Test
        public void testUniformUnconstructibleSubclassIsReadAsConcreteBoundClass() {
            final AnimalDao dao = JdbcUtil.createDao(AnimalDao.class, ds);

            final List<BtAnimal> huskies = new ArrayList<>(List.of(new BtHusky(1), new BtHusky(2)));
            final BtHusky husky = new BtHusky(3);
            final Map<String, List<BtAnimal>> nested = new LinkedHashMap<>();
            nested.put("huskies", new ArrayList<>(List.of(new BtHusky(4))));
            final Map<String, BtAnimal> huskyMap = new LinkedHashMap<>();
            huskyMap.put("h", new BtHusky(5));
            SOURCE.put("huskies", huskies);
            SOURCE.put("husky", husky);
            SOURCE.put("nestedHuskies", nested);
            SOURCE.put("huskyMap", huskyMap);

            assertSame(huskies, dao.getCachedList("huskies"));
            assertSame(husky, dao.getCachedOptional("husky").orElseThrow());
            assertSame(husky, dao.getCachedUOptional("husky").orElseThrow());
            assertSame(husky, dao.getCachedNullable("husky").orElseThrow());
            assertSame(nested, dao.getCachedNested("nestedHuskies"));
            assertSame(huskyMap, dao.getCachedMap("huskyMap"));

            for (int call = 0; call < 2; call++) {
                final List<BtAnimal> copy = dao.getCachedList("huskies");
                assertNotSame(huskies, copy);
                assertEquals(2, copy.size());
                assertEquals(BtAnimal.class, copy.get(0).getClass());
                assertEquals("husky1", copy.get(0).getName());
                assertEquals(2, copy.get(1).getId());

                for (final BtAnimal held : List.of(dao.getCachedOptional("husky").orElseThrow(), dao.getCachedUOptional("husky").orElseThrow(),
                        dao.getCachedNullable("husky").orElseThrow())) {
                    assertEquals(BtAnimal.class, held.getClass());
                    assertEquals("husky3", held.getName());
                    assertEquals(3, held.getId());
                }

                final BtAnimal nestedCopy = dao.getCachedNested("nestedHuskies").get("huskies").get(0);
                assertEquals(BtAnimal.class, nestedCopy.getClass());
                assertEquals("husky4", nestedCopy.getName());

                final BtAnimal mapped = dao.getCachedMap("huskyMap").get("h");
                assertEquals(BtAnimal.class, mapped.getClass());
                assertEquals(5, mapped.getId());
            }
        }

        // A wildcard bounded by a type variable declares that subclasses are expected: each bean is copied as its own class,
        // also for a concrete bound class and in a nested position (where the wildcard stayed unresolved, and the beans came
        // back as Maps).
        @Test
        public void testWildcardOfConcreteBoundTypeCopiesEachBeanAsItsClass() {
            final AnimalDao dao = JdbcUtil.createDao(AnimalDao.class, ds);

            final List<BtAnimal> mixed = new ArrayList<>(List.of(new BtDog(1, "rex"), new BtCat(2, "tom")));
            SOURCE.put("wildcardMixed", mixed);
            final Map<String, List<? extends BtAnimal>> nested = new LinkedHashMap<>();
            nested.put("mixed", new ArrayList<>(List.of(new BtDog(3, "max"), new BtCat(4, "kit"))));
            nested.put("dogs", new ArrayList<>(List.of(new BtDog(5, "bo"))));
            SOURCE.put("nestedWildcardAnimals", nested);

            assertSame(mixed, dao.getCachedWildcardList("wildcardMixed"));
            assertSame(nested, dao.getCachedNestedWildcard("nestedWildcardAnimals"));

            for (int call = 0; call < 2; call++) {
                final List<? extends BtAnimal> copy = dao.getCachedWildcardList("wildcardMixed");
                assertNotSame(mixed, copy);
                final BtAnimal first = copy.get(0);
                assertEquals(BtDog.class, first.getClass());
                assertEquals("woof", ((BtDog) first).getBark());
                assertEquals(BtCat.class, copy.get(1).getClass());
                assertEquals("tom", copy.get(1).getName());

                final Map<String, List<? extends BtAnimal>> nestedCopy = dao.getCachedNestedWildcard("nestedWildcardAnimals");
                assertNotSame(nested, nestedCopy);
                // Usable as the declared type: a Map here failed with a ClassCastException.
                final BtAnimal nestedFirst = nestedCopy.get("mixed").get(0);
                assertEquals(BtDog.class, nestedFirst.getClass());
                assertEquals("max", nestedFirst.getName());
                assertEquals(BtCat.class, nestedCopy.get("mixed").get(1).getClass());
                assertEquals("meow", ((BtCat) nestedCopy.get("mixed").get(1)).getMeow());
                assertEquals(BtDog.class, nestedCopy.get("dogs").get(0).getClass());
            }
        }

        // An array of a type variable bound to an abstract class: resolved to the array class of the abstract class, it made
        // every call fail, the first, uncached one included. It is read as an Object[], as 4.10.0 read the unresolved T[].
        @Test
        public void testArraysOfTypeVariableBoundToAbstractClassDoNotFail() {
            final ShapeArrayDao dao = JdbcUtil.createDao(ShapeArrayDao.class, ds);

            final List<BtShape[]> arrays = new ArrayList<>();
            arrays.add(new BtShape[] { new BtCircle("c", 1), new BtSquare("s", 2) });
            arrays.add(new BtCircle[] { new BtCircle("c2", 3) });
            final Map<String, BtShape[]> arrayMap = new LinkedHashMap<>();
            arrayMap.put("k", new BtShape[] { new BtSquare("s3", 4) });
            final List<BtShape[][]> arrayArrays = new ArrayList<>();
            arrayArrays.add(new BtShape[][] { { new BtCircle("c4", 5) } });
            SOURCE.put("shapeArrays", arrays);
            SOURCE.put("shapeArrayMap", arrayMap);
            SOURCE.put("shapeArrayArrays", arrayArrays);

            assertSame(arrays, dao.getCachedArrays("shapeArrays"));
            assertSame(arrayMap, dao.getCachedArrayMap("shapeArrayMap"));
            assertSame(arrayArrays, dao.getCachedArrayArrays("shapeArrayArrays"));

            for (int call = 0; call < 2; call++) {
                final List<?> copy = dao.getCachedArrays("shapeArrays");
                assertNotSame(arrays, copy);
                assertEquals(2, copy.size());
                assertEquals(Object[].class, copy.get(0).getClass());
                final Object[] first = (Object[]) copy.get(0);
                assertEquals(2, first.length);
                // The elements of an array keep the parser's untyped form, as in 4.10.0.
                assertEquals("c", ((Map<?, ?>) first[0]).get("label"));
                assertEquals(2, ((Number) ((Map<?, ?>) first[1]).get("side")).intValue());
                assertEquals("c2", ((Map<?, ?>) ((Object[]) copy.get(1))[0]).get("label"));

                final Map<String, ?> mapCopy = dao.getCachedArrayMap("shapeArrayMap");
                assertNotSame(arrayMap, mapCopy);
                assertEquals(Object[].class, mapCopy.get("k").getClass());
                assertEquals("s3", ((Map<?, ?>) ((Object[]) mapCopy.get("k"))[0]).get("label"));

                final List<?> arrayArraysCopy = dao.getCachedArrayArrays("shapeArrayArrays");
                assertEquals(Object[][].class, arrayArraysCopy.get(0).getClass());
                assertEquals("c4", ((Map<?, ?>) ((Object[][]) arrayArraysCopy.get(0))[0][0]).get("label"));
            }

            // T = an interface the parser has no type for: its elements, read untyped, could not be stored in an array of it
            // (every call failed with an ArrayStoreException).
            final NamedArrayDao namedDao = JdbcUtil.createDao(NamedArrayDao.class, ds);
            final List<BtNamed[]> namedArrays = new ArrayList<>();
            namedArrays.add(new BtNamed[] { new BtPerson("ann", 30), new BtCompany("acme", "US") });
            namedArrays.add(new BtPerson[] { new BtPerson("bob", 40) });
            SOURCE.put("namedArrays", namedArrays);

            assertSame(namedArrays, namedDao.getCachedArrays("namedArrays"));

            for (int call = 0; call < 2; call++) {
                final List<?> copy = namedDao.getCachedArrays("namedArrays");
                assertNotSame(namedArrays, copy);
                assertEquals(Object[].class, copy.get(0).getClass());
                assertEquals("ann", ((Map<?, ?>) ((Object[]) copy.get(0))[0]).get("name"));
                assertEquals("US", ((Map<?, ?>) ((Object[]) copy.get(0))[1]).get("country"));
                assertEquals(40, ((Number) ((Map<?, ?>) ((Object[]) copy.get(1))[0]).get("age")).intValue());
            }
        }

        // Negative: an array of a type variable bound to a concrete class is read as the array of that class.
        @Test
        public void testArraysOfTypeVariableBoundToConcreteClassAreTyped() {
            final DogArrayDao dao = JdbcUtil.createDao(DogArrayDao.class, ds);

            final List<BtDog[]> arrays = new ArrayList<>();
            arrays.add(new BtDog[] { new BtDog(1, "rex"), new BtDog(2, "fido") });
            final Map<String, BtDog[]> arrayMap = new LinkedHashMap<>();
            arrayMap.put("k", new BtDog[] { new BtDog(3, "max") });
            SOURCE.put("dogArrays", arrays);
            SOURCE.put("dogArrayMap", arrayMap);

            assertSame(arrays, dao.getCachedArrays("dogArrays"));
            assertSame(arrayMap, dao.getCachedArrayMap("dogArrayMap"));

            for (int call = 0; call < 2; call++) {
                final List<BtDog[]> copy = dao.getCachedArrays("dogArrays");
                assertNotSame(arrays, copy);
                final BtDog[] first = copy.get(0);
                assertNotSame(arrays.get(0), first);
                assertEquals(BtDog[].class, first.getClass());
                assertEquals(2, first.length);
                assertEquals("woof", first[0].getBark());
                assertEquals("fido", first[1].getName());

                final BtDog[] mapped = dao.getCachedArrayMap("dogArrayMap").get("k");
                assertEquals(BtDog[].class, mapped.getClass());
                assertEquals("max", mapped[0].getName());
                assertEquals("woof", mapped[0].getBark());
            }
        }

        @Test
        public void testEraseUninstantiableBoundBeanClassesInArraysAndWildcards() throws Exception {
            final TypeVariable<?> t = ArrayBase.class.getTypeParameters()[0];
            final String shape = BtShape.class.getName();

            final Type arraysOfShape = DaoImpl.resolveBoundTypeDeeply(ArrayBase.class.getMethod("getCachedArrays", String.class).getGenericReturnType(),
                    Map.of(t, BtShape.class));
            assertEquals("java.util.List<" + shape + "[]>", arraysOfShape.getTypeName());
            assertEquals("java.util.List<java.lang.Object[]>", DaoImpl.eraseUninstantiableBoundBeanClasses(arraysOfShape, Set.of(BtShape.class)).getTypeName());

            final Type arrayMapOfShape = DaoImpl.resolveBoundTypeDeeply(ArrayBase.class.getMethod("getCachedArrayMap", String.class).getGenericReturnType(),
                    Map.of(t, BtShape.class));
            assertEquals("java.util.Map<java.lang.String, java.lang.Object[]>",
                    DaoImpl.eraseUninstantiableBoundBeanClasses(arrayMapOfShape, Set.of(BtShape.class)).getTypeName());

            final Type arrayArraysOfShape = DaoImpl
                    .resolveBoundTypeDeeply(ArrayBase.class.getMethod("getCachedArrayArrays", String.class).getGenericReturnType(), Map.of(t, BtShape.class));
            assertEquals("java.util.List<java.lang.Object[][]>",
                    DaoImpl.eraseUninstantiableBoundBeanClasses(arrayArraysOfShape, Set.of(BtShape.class)).getTypeName());

            // The component type of a generic array is erased like a type argument.
            final Type listArraysOfShape = DaoImpl.resolveBoundTypeDeeply(ArrayBase.class.getMethod("getCachedListArrays", String.class).getGenericReturnType(),
                    Map.of(t, BtShape.class));
            assertEquals("java.util.List<java.util.List<" + shape + ">[]>", listArraysOfShape.getTypeName());
            final Type erasedListArrays = DaoImpl.eraseUninstantiableBoundBeanClasses(listArraysOfShape, Set.of(BtShape.class));
            assertEquals("java.util.List<java.util.List<java.lang.Object>[]>", erasedListArrays.getTypeName());
            assertEquals(Object.class, com.landawn.abacus.type.Type.of(erasedListArrays).elementType().elementType().elementType().javaType());

            // A type variable bound to the array class itself.
            final TypeVariable<?> e = ElementBase.class.getTypeParameters()[0];
            final Type listOfShapeArray = DaoImpl.resolveBoundTypeDeeply(ElementBase.class.getMethod("getCachedList", String.class).getGenericReturnType(),
                    Map.of(e, BtShape[].class));
            assertEquals("java.util.List<java.lang.Object[]>",
                    DaoImpl.eraseUninstantiableBoundBeanClasses(listOfShapeArray, Set.of(BtShape[].class)).getTypeName());

            // An array of an interface the parser has no type for; as a type argument itself, the interface is kept.
            final Type arraysOfNamed = DaoImpl.resolveBoundTypeDeeply(ArrayBase.class.getMethod("getCachedArrays", String.class).getGenericReturnType(),
                    Map.of(t, BtNamed.class));
            assertEquals("java.util.List<java.lang.Object[]>", DaoImpl.eraseUninstantiableBoundBeanClasses(arraysOfNamed, Set.of(BtNamed.class)).getTypeName());
            // An array of an abstract class the parser has a type for is read as declared.
            final Type arraysOfNumber = DaoImpl.resolveBoundTypeDeeply(ArrayBase.class.getMethod("getCachedArrays", String.class).getGenericReturnType(),
                    Map.of(t, Number.class));
            assertSame(arraysOfNumber, DaoImpl.eraseUninstantiableBoundBeanClasses(arraysOfNumber, Set.of(Number.class)));

            // Negative: a concrete class, a class not bound through a type variable, a class at the top.
            final Type arraysOfDog = DaoImpl.resolveBoundTypeDeeply(ArrayBase.class.getMethod("getCachedArrays", String.class).getGenericReturnType(),
                    Map.of(t, BtDog.class));
            assertSame(arraysOfDog, DaoImpl.eraseUninstantiableBoundBeanClasses(arraysOfDog, Set.of(BtDog.class)));
            assertSame(arraysOfShape, DaoImpl.eraseUninstantiableBoundBeanClasses(arraysOfShape, Set.of(BtDog.class)));
            assertSame(BtShape[].class, DaoImpl.eraseUninstantiableBoundBeanClasses(BtShape[].class, Set.of(BtShape.class)));
            assertSame(BtShape.class, DaoImpl.eraseUninstantiableBoundBeanClasses(BtShape.class, Set.of(BtShape.class)));

            // A wildcard bounded by a bound bean class, abstract or concrete, is left to the runtime result.
            final Type nestedWildcardOfT = ElementBase.class.getMethod("getCachedNestedWildcard", String.class).getGenericReturnType();
            final Type nestedWildcardOfShape = DaoImpl.resolveBoundTypeDeeply(nestedWildcardOfT, Map.of(e, BtShape.class));
            assertEquals("java.util.Map<java.lang.String, java.util.List<? extends " + shape + ">>", nestedWildcardOfShape.getTypeName());
            assertEquals("java.util.Map<java.lang.String, java.util.List<java.lang.Object>>",
                    DaoImpl.eraseUninstantiableBoundBeanClasses(nestedWildcardOfShape, Set.of(BtShape.class)).getTypeName());
            final Type nestedWildcardOfAnimal = DaoImpl.resolveBoundTypeDeeply(nestedWildcardOfT, Map.of(e, BtAnimal.class));
            assertEquals("java.util.Map<java.lang.String, java.util.List<java.lang.Object>>",
                    DaoImpl.eraseUninstantiableBoundBeanClasses(nestedWildcardOfAnimal, Set.of(BtAnimal.class)).getTypeName());
            // Not a bean, or not bound through a type variable: the wildcard is kept.
            final Type nestedWildcardOfString = DaoImpl.resolveBoundTypeDeeply(nestedWildcardOfT, Map.of(e, String.class));
            assertSame(nestedWildcardOfString, DaoImpl.eraseUninstantiableBoundBeanClasses(nestedWildcardOfString, Set.of(String.class)));
            assertEquals(String.class, com.landawn.abacus.type.Type.of(nestedWildcardOfString).parameterTypes().get(1).elementType().javaType());
            assertSame(nestedWildcardOfAnimal, DaoImpl.eraseUninstantiableBoundBeanClasses(nestedWildcardOfAnimal, Set.of(BtShape.class)));
            // A wildcard declared with the class itself, not through a type variable, is read as declared.
            final Type declaredWildcard = ReferenceTypes.class.getMethod("nestedWildcard").getGenericReturnType();
            assertEquals(declaredWildcard, nestedWildcardOfAnimal);
            assertSame(declaredWildcard, DaoImpl.eraseUninstantiableBoundBeanClasses(declaredWildcard, Set.of(BtAnimal.class)));
            // Unless the class cannot be instantiated (a wildcard inside the type a type variable is bound to).
            assertEquals("java.util.List<java.lang.Object>", DaoImpl
                    .eraseUninstantiableBoundBeanClasses(ReferenceTypes.class.getMethod("wildcardShapeList").getGenericReturnType(), Set.of(BtShape.class))
                    .getTypeName());
        }

        // resolveBoundTypeDeeply substitutes the bounds of a wildcard; the result equals the JDK's type and is named like it.
        @Test
        public void testResolveBoundTypeDeeplySubstitutesWildcardBounds() throws Exception {
            final TypeVariable<?> e = ElementBase.class.getTypeParameters()[0];
            final Map<TypeVariable<?>, Type> bindings = Map.of(e, BtAnimal.class);

            final Type wildcardList = DaoImpl.resolveBoundTypeDeeply(ElementBase.class.getMethod("getCachedWildcardList", String.class).getGenericReturnType(),
                    bindings);
            final Type jdkWildcardList = ReferenceTypes.class.getMethod("wildcardList").getGenericReturnType();
            assertEquals(jdkWildcardList, wildcardList);
            assertEquals(wildcardList, jdkWildcardList);
            assertEquals(jdkWildcardList.hashCode(), wildcardList.hashCode());
            assertEquals(jdkWildcardList.getTypeName(), wildcardList.getTypeName());
            assertEquals(jdkWildcardList.toString(), wildcardList.toString());
            assertEquals(BtAnimal.class, com.landawn.abacus.type.Type.of(wildcardList).elementType().javaType());

            final Type nestedWildcard = DaoImpl
                    .resolveBoundTypeDeeply(ElementBase.class.getMethod("getCachedNestedWildcard", String.class).getGenericReturnType(), bindings);
            final Type jdkNestedWildcard = ReferenceTypes.class.getMethod("nestedWildcard").getGenericReturnType();
            assertEquals(jdkNestedWildcard, nestedWildcard);
            assertEquals(jdkNestedWildcard.hashCode(), nestedWildcard.hashCode());
            assertEquals(jdkNestedWildcard.toString(), nestedWildcard.toString());

            final TypeVariable<?> l = LowerBoundedBase.class.getTypeParameters()[0];
            final Type lowerBounded = DaoImpl.resolveBoundTypeDeeply(LowerBoundedBase.class.getMethod("lowerBoundedList").getGenericReturnType(),
                    Map.of(l, BtAnimal.class));
            final Type jdkLowerBounded = ReferenceTypes.class.getMethod("lowerBoundedList").getGenericReturnType();
            assertEquals(jdkLowerBounded, lowerBounded);
            assertEquals(lowerBounded, jdkLowerBounded);
            assertEquals(jdkLowerBounded.hashCode(), lowerBounded.hashCode());
            assertEquals(jdkLowerBounded.toString(), lowerBounded.toString());

            // Nothing to substitute: the same instance.
            final Type unbounded = LowerBoundedBase.class.getMethod("unboundedList").getGenericReturnType();
            assertSame(unbounded, DaoImpl.resolveBoundTypeDeeply(unbounded, Map.of(l, BtAnimal.class)));
            assertSame(jdkWildcardList, DaoImpl.resolveBoundTypeDeeply(jdkWildcardList, bindings));

            // The class a wildcard's type variable is bound to is a bound class as that of a List<T> is.
            assertEquals(Set.of(BtAnimal.class),
                    DaoImpl.boundTypeVariableClasses(ElementBase.class.getMethod("getCachedNestedWildcard", String.class).getGenericReturnType(), bindings));
        }

        @Test
        public void testBoundContainerTypesCollectsParameterizedCollectionAndMapBindings() throws Exception {
            final TypeVariable<?> e = ElementBase.class.getTypeParameters()[0];
            final Type listOfT = ElementBase.class.getMethod("getCachedList", String.class).getGenericReturnType();
            final Type rowType = ((ParameterizedType) RowDao.class.getGenericInterfaces()[1]).getActualTypeArguments()[0];
            assertEquals("java.util.Map<java.lang.String, java.lang.Object>", rowType.getTypeName());

            final Map<com.landawn.abacus.type.Type<?>, ParameterizedType> rowTypes = DaoImpl.boundContainerTypes(listOfT, Map.of(e, rowType),
                    Set.of(String.class, Object.class));
            assertEquals(2, rowTypes.size());
            // Keyed by the type declared for the bound position, and by that of a wildcard of it.
            final com.landawn.abacus.type.Type<?> declaredRowType = com.landawn.abacus.type.Type.of(DaoImpl.resolveBoundTypeDeeply(listOfT, Map.of(e, rowType)))
                    .elementType();
            assertEquals(rowType, rowTypes.get(declaredRowType));
            final com.landawn.abacus.type.Type<?> declaredWildcardRowType = com.landawn.abacus.type.Type.of(DaoImpl
                    .resolveBoundTypeDeeply(ElementBase.class.getMethod("getCachedWildcardList", String.class).getGenericReturnType(), Map.of(e, rowType)))
                    .elementType();
            assertFalse(declaredRowType.equals(declaredWildcardRowType));
            assertEquals(rowType, rowTypes.get(declaredWildcardRowType));

            // A binding to a class (also a raw collection class) or no binding: none.
            assertTrue(DaoImpl.boundContainerTypes(listOfT, Map.of(e, BtAnimal.class), Set.of(BtAnimal.class)).isEmpty());
            assertTrue(DaoImpl.boundContainerTypes(listOfT, Map.of(e, Map.class), Set.of(Map.class)).isEmpty());
            assertTrue(DaoImpl.boundContainerTypes(listOfT, Map.of(), Set.of()).isEmpty());
            // A parameterized type declared directly is not bound through a type variable.
            assertTrue(DaoImpl.boundContainerTypes(rowType, Map.of(e, BtAnimal.class), Set.of(BtAnimal.class)).isEmpty());

            // As the return type declares it: an abstract bean class of the binding is held as Object.
            final TypeVariable<?> r = WholeResultBase.class.getTypeParameters()[0];
            final Type resultMap = WholeResultBase.class.getMethod("getCachedResultMap", String.class).getGenericReturnType();
            final Type listOfShape = ((ParameterizedType) ShapeListDao.class.getGenericInterfaces()[1]).getActualTypeArguments()[0];
            final Map<com.landawn.abacus.type.Type<?>, ParameterizedType> shapeListTypes = DaoImpl.boundContainerTypes(resultMap, Map.of(r, listOfShape),
                    Set.of(BtShape.class));
            assertEquals(2, shapeListTypes.size());
            assertEquals(Set.of("java.util.List<java.lang.Object>"),
                    shapeListTypes.values().stream().map(Type::getTypeName).collect(java.util.stream.Collectors.toSet()));
        }

        private static Type bindingOf(final Class<?> daoClass, final Class<?> baseInterface) {
            for (final Type genericInterface : daoClass.getGenericInterfaces()) {
                if (genericInterface instanceof final ParameterizedType parameterized && parameterized.getRawType() == baseInterface) {
                    return parameterized.getActualTypeArguments()[0];
                }
            }

            throw new AssertionError(daoClass + " does not extend " + baseInterface);
        }

        // The raw class of a parameterized binding counts as bound when the parser reads it as a bean or has no type for it;
        // Object is never collected (it marks an erased bound class).
        @Test
        public void testBoundTypeVariableClassesOfParameterizedNonContainerBindings() throws Exception {
            final TypeVariable<?> e = ElementBase.class.getTypeParameters()[0];
            final Type listOfT = ElementBase.class.getMethod("getCachedList", String.class).getGenericReturnType();

            assertEquals(Set.of(BtAbstractBox.class, String.class),
                    DaoImpl.boundTypeVariableClasses(listOfT, Map.of(e, bindingOf(AbstractBoxDao.class, ElementBase.class))));
            assertEquals(Set.of(BtBox.class, String.class), DaoImpl.boundTypeVariableClasses(listOfT, Map.of(e, bindingOf(BoxDao.class, ElementBase.class))));
            assertEquals(Set.of(BtHasValue.class, String.class),
                    DaoImpl.boundTypeVariableClasses(listOfT, Map.of(e, bindingOf(HasValueDao.class, ElementBase.class))));
            // Comparable<?>: the bound of the wildcard is Object.
            assertEquals(Set.of(Comparable.class), DaoImpl.boundTypeVariableClasses(listOfT, Map.of(e, bindingOf(ComparableDao.class, ElementBase.class))));
            // A type the parser reads itself keeps its type arguments only.
            assertEquals(Set.of(String.class, Long.class), DaoImpl.boundTypeVariableClasses(listOfT, Map.of(e, bindingOf(EntryDao.class, ElementBase.class))));
            // Not Object, neither from a type argument nor as the binding itself.
            assertEquals(Set.of(String.class), DaoImpl.boundTypeVariableClasses(listOfT, Map.of(e, bindingOf(RowDao.class, ElementBase.class))));
            assertTrue(DaoImpl.boundTypeVariableClasses(listOfT, Map.of(e, Object.class)).isEmpty());
        }

        @Test
        public void testEraseUninstantiableBoundBeanClassesOfParameterizedBindings() throws Exception {
            final TypeVariable<?> e = ElementBase.class.getTypeParameters()[0];
            final TypeVariable<?> a = ArrayBase.class.getTypeParameters()[0];
            final Type listOfT = ElementBase.class.getMethod("getCachedList", String.class).getGenericReturnType();
            final Type wildcardListOfT = ElementBase.class.getMethod("getCachedWildcardList", String.class).getGenericReturnType();
            final Type arraysOfT = ArrayBase.class.getMethod("getCachedArrays", String.class).getGenericReturnType();

            final Type abstractBox = bindingOf(AbstractBoxDao.class, ElementBase.class);
            final Set<Class<?>> abstractBoxClasses = DaoImpl.boundTypeVariableClasses(listOfT, Map.of(e, abstractBox));
            // An abstract generic bean class is left to the runtime result, also as an array component.
            assertEquals("java.util.List<java.lang.Object>",
                    DaoImpl.eraseUninstantiableBoundBeanClasses(DaoImpl.resolveBoundTypeDeeply(listOfT, Map.of(e, abstractBox)), abstractBoxClasses)
                            .getTypeName());
            assertEquals("java.util.List<java.lang.Object[]>",
                    DaoImpl.eraseUninstantiableBoundBeanClasses(DaoImpl.resolveBoundTypeDeeply(arraysOfT, Map.of(a, abstractBox)), abstractBoxClasses)
                            .getTypeName());
            // At the top it is no type argument.
            assertSame(abstractBox, DaoImpl.eraseUninstantiableBoundBeanClasses(abstractBox, abstractBoxClasses));

            // An interface the parser has no type for: kept as a type argument, an Object[] as an array component.
            final Type hasValue = bindingOf(HasValueDao.class, ElementBase.class);
            final Set<Class<?>> hasValueClasses = DaoImpl.boundTypeVariableClasses(listOfT, Map.of(e, hasValue));
            final Type listOfHasValue = DaoImpl.resolveBoundTypeDeeply(listOfT, Map.of(e, hasValue));
            assertSame(listOfHasValue, DaoImpl.eraseUninstantiableBoundBeanClasses(listOfHasValue, hasValueClasses));
            assertEquals("java.util.List<java.lang.Object[]>",
                    DaoImpl.eraseUninstantiableBoundBeanClasses(DaoImpl.resolveBoundTypeDeeply(arraysOfT, Map.of(a, hasValue)), hasValueClasses).getTypeName());

            // A concrete generic bean class is read as declared, except as the bound of a wildcard.
            final Type box = bindingOf(BoxDao.class, ElementBase.class);
            final Set<Class<?>> boxClasses = DaoImpl.boundTypeVariableClasses(listOfT, Map.of(e, box));
            final Type listOfBox = DaoImpl.resolveBoundTypeDeeply(listOfT, Map.of(e, box));
            assertSame(listOfBox, DaoImpl.eraseUninstantiableBoundBeanClasses(listOfBox, boxClasses));
            assertEquals("java.util.List<java.lang.Object>",
                    DaoImpl.eraseUninstantiableBoundBeanClasses(DaoImpl.resolveBoundTypeDeeply(wildcardListOfT, Map.of(e, box)), boxClasses).getTypeName());

            // Not bound through a type variable: unchanged.
            final Type listOfAbstractBox = DaoImpl.resolveBoundTypeDeeply(listOfT, Map.of(e, abstractBox));
            assertSame(listOfAbstractBox, DaoImpl.eraseUninstantiableBoundBeanClasses(listOfAbstractBox, Set.of(String.class)));
        }

        // T = an abstract generic bean class (BtAbstractBox<String>): read as that class, every call failed, the first, uncached
        // one included ("No all arguments constructor found"). 4.10.0 left T unresolved: as for a T bound to the class itself,
        // elements sharing a class are read as that class, others each as its own class.
        @Test
        public void testTypeVariableBoundToParameterizedAbstractBeanClass() {
            final AbstractBoxDao dao = JdbcUtil.createDao(AbstractBoxDao.class, ds);

            final List<BtAbstractBox<String>> boxes = new ArrayList<>(List.of(new BtStringBox("a", 1), new BtStringBox("b", 2)));
            final List<BtAbstractBox<String>> mixedBoxes = new ArrayList<>(List.of(new BtStringBox("c", 3), new BtLabelBox("d", "L")));
            final BtStringBox box = new BtStringBox("e", 5);
            final Map<String, List<BtAbstractBox<String>>> nested = new LinkedHashMap<>();
            nested.put("k", new ArrayList<>(List.of(new BtStringBox("f", 6), new BtLabelBox("g", "M"))));
            final List<BtAbstractBox<String>[]> arrays = new ArrayList<>();
            arrays.add(new BtAbstractBox[] { new BtStringBox("h", 8) });
            SOURCE.put("absBoxes", boxes);
            SOURCE.put("absMixedBoxes", mixedBoxes);
            SOURCE.put("absBox", box);
            SOURCE.put("absNested", nested);
            SOURCE.put("absArrays", arrays);

            assertSame(boxes, dao.getCachedList("absBoxes"));
            assertSame(mixedBoxes, dao.getCachedList("absMixedBoxes"));
            assertSame(box, dao.getCachedUOptional("absBox").orElseThrow());
            assertSame(box, dao.getCachedOptional("absBox").orElseThrow());
            assertSame(box, dao.getCachedResult("absBox"));
            assertSame(nested, dao.getCachedNested("absNested"));
            assertSame(boxes, dao.getCachedWildcardList("absBoxes"));
            assertSame(arrays, dao.getCachedArrays("absArrays"));

            for (int call = 0; call < 2; call++) {
                final List<BtAbstractBox<String>> copy = dao.getCachedList("absBoxes");
                assertNotSame(boxes, copy);
                assertEquals(BtStringBox.class, copy.get(0).getClass());
                assertEquals("a", copy.get(0).getValue());
                assertEquals(2, ((BtStringBox) copy.get(1)).getExtra());

                final List<BtAbstractBox<String>> mixedCopy = dao.getCachedList("absMixedBoxes");
                assertEquals(BtStringBox.class, mixedCopy.get(0).getClass());
                assertEquals(3, ((BtStringBox) mixedCopy.get(0)).getExtra());
                assertEquals(BtLabelBox.class, mixedCopy.get(1).getClass());
                assertEquals("L", ((BtLabelBox) mixedCopy.get(1)).getLabel());

                for (final BtAbstractBox<String> held : List.of(dao.getCachedUOptional("absBox").orElseThrow(), dao.getCachedOptional("absBox").orElseThrow(),
                        dao.getCachedResult("absBox"))) {
                    assertNotSame(box, held);
                    assertEquals(BtStringBox.class, held.getClass());
                    assertEquals("e", held.getValue());
                    assertEquals(5, ((BtStringBox) held).getExtra());
                }

                final List<BtAbstractBox<String>> nestedCopy = dao.getCachedNested("absNested").get("k");
                assertNotSame(nested.get("k"), nestedCopy);
                assertEquals(6, ((BtStringBox) nestedCopy.get(0)).getExtra());
                assertEquals("M", ((BtLabelBox) nestedCopy.get(1)).getLabel());

                assertEquals(BtStringBox.class, dao.getCachedWildcardList("absBoxes").get(1).getClass());

                // An array of it is read as an Object[], its elements untyped, as in 4.10.0.
                final List<?> arraysCopy = dao.getCachedArrays("absArrays");
                assertEquals(Object[].class, arraysCopy.get(0).getClass());
                assertEquals("h", ((Map<?, ?>) ((Object[]) arraysCopy.get(0))[0]).get("value"));
            }
        }

        // T = a concrete generic bean class (BtBox<String>): a cache hit returned the BtFancyBoxes of the uncached call cut down
        // to BtBox. As for a T bound to the class itself, elements sharing a subclass keep it, others are read as the bound
        // class, and those of a wildcard each as its own class.
        @Test
        public void testTypeVariableBoundToParameterizedConcreteBeanClass() {
            final BoxDao dao = JdbcUtil.createDao(BoxDao.class, ds);

            final List<BtBox<String>> fancy = new ArrayList<>(List.of(new BtFancyBox("a", "red"), new BtFancyBox("b", "green")));
            final List<BtBox<String>> mixed = new ArrayList<>(List.of(new BtFancyBox("c", "blue"), new BtSizedBox("d", 4)));
            final BtFancyBox fancyBox = new BtFancyBox("e", "gray");
            final BtBox<String> plainBox = new BtBox<>("f");
            final Map<String, List<BtBox<String>>> nested = new LinkedHashMap<>();
            nested.put("k", new ArrayList<>(List.of(new BtFancyBox("g", "pink"))));
            SOURCE.put("fancyBoxes", fancy);
            SOURCE.put("mixedBoxes", mixed);
            SOURCE.put("fancyBox", fancyBox);
            SOURCE.put("plainBox", plainBox);
            SOURCE.put("nestedBoxes", nested);

            assertSame(fancy, dao.getCachedList("fancyBoxes"));
            assertSame(mixed, dao.getCachedList("mixedBoxes"));
            assertSame(fancyBox, dao.getCachedUOptional("fancyBox").orElseThrow());
            assertSame(fancyBox, dao.getCachedResult("fancyBox"));
            assertSame(plainBox, dao.getCachedResult("plainBox"));
            assertSame(nested, dao.getCachedNested("nestedBoxes"));
            assertSame(mixed, dao.getCachedWildcardList("mixedBoxes"));
            assertEquals(BtFancyBox.class, dao.getDirectBox("x").getClass());

            for (int call = 0; call < 2; call++) {
                final List<BtBox<String>> copy = dao.getCachedList("fancyBoxes");
                assertNotSame(fancy, copy);
                assertEquals(BtFancyBox.class, copy.get(0).getClass());
                assertEquals("green", ((BtFancyBox) copy.get(1)).getColor());
                assertEquals("b", copy.get(1).getValue());

                final List<BtBox<String>> mixedCopy = dao.getCachedList("mixedBoxes");
                assertEquals(BtBox.class, mixedCopy.get(0).getClass());
                assertEquals("d", mixedCopy.get(1).getValue());

                for (final BtBox<String> held : List.of(dao.getCachedUOptional("fancyBox").orElseThrow(), dao.getCachedResult("fancyBox"))) {
                    assertNotSame(fancyBox, held);
                    assertEquals(BtFancyBox.class, held.getClass());
                    assertEquals("gray", ((BtFancyBox) held).getColor());
                }

                final BtBox<String> plainCopy = dao.getCachedResult("plainBox");
                assertNotSame(plainBox, plainCopy);
                assertEquals(BtBox.class, plainCopy.getClass());
                assertEquals("f", plainCopy.getValue());

                final BtBox<String> nestedCopy = dao.getCachedNested("nestedBoxes").get("k").get(0);
                assertEquals(BtFancyBox.class, nestedCopy.getClass());
                assertEquals("pink", ((BtFancyBox) nestedCopy).getColor());

                final List<? extends BtBox<String>> wildcardCopy = dao.getCachedWildcardList("mixedBoxes");
                assertEquals("blue", ((BtFancyBox) wildcardCopy.get(0)).getColor());
                assertEquals(4, ((BtSizedBox) wildcardCopy.get(1)).getSize());

                // Declared directly: read as declared, as in 4.10.0.
                assertEquals(BtBox.class, dao.getDirectBox("x").getClass());
            }
        }

        // T = a generic interface the parser has no type for (BtHasValue<String>): the elements came back as HashMaps
        // (ClassCastException in the caller), and every call of a method returning an array of it failed.
        @Test
        public void testTypeVariableBoundToParameterizedInterface() {
            final HasValueDao dao = JdbcUtil.createDao(HasValueDao.class, ds);

            final List<BtHasValue<String>> holders = new ArrayList<>(List.of(new BtHolder("a", 1), new BtHolder("b", 2)));
            final Map<String, List<BtHasValue<String>>> nested = new LinkedHashMap<>();
            nested.put("k", new ArrayList<>(List.of(new BtHolder("c", 3))));
            final List<BtHasValue<String>[]> arrays = new ArrayList<>();
            arrays.add(new BtHasValue[] { new BtHolder("d", 4) });
            SOURCE.put("holders", holders);
            SOURCE.put("nestedHolders", nested);
            SOURCE.put("holderArrays", arrays);

            assertSame(holders, dao.getCachedList("holders"));
            assertSame(nested, dao.getCachedNested("nestedHolders"));
            assertSame(arrays, dao.getCachedArrays("holderArrays"));

            for (int call = 0; call < 2; call++) {
                final List<BtHasValue<String>> copy = dao.getCachedList("holders");
                assertNotSame(holders, copy);
                assertEquals(BtHolder.class, copy.get(0).getClass());
                assertEquals("b", copy.get(1).getValue());
                assertEquals(2, ((BtHolder) copy.get(1)).getCount());

                final BtHasValue<String> nestedCopy = dao.getCachedNested("nestedHolders").get("k").get(0);
                assertEquals(BtHolder.class, nestedCopy.getClass());
                assertEquals(3, ((BtHolder) nestedCopy).getCount());

                final List<?> arraysCopy = dao.getCachedArrays("holderArrays");
                assertEquals(Object[].class, arraysCopy.get(0).getClass());
                assertEquals("d", ((Map<?, ?>) ((Object[]) arraysCopy.get(0))[0]).get("value"));
            }
        }

        // T = Comparable<?>: read as Comparable, Longs came back as Integers and beans as HashMaps; R = Comparable<Long> failed
        // every call ("Unsupported class: java.lang.Comparable"), also when declared directly (as in 4.10.0).
        @Test
        public void testTypeVariableBoundToParameterizedComparable() {
            final ComparableDao dao = JdbcUtil.createDao(ComparableDao.class, ds);

            final List<Comparable<?>> longs = new ArrayList<>(List.of(1L, 2L));
            final List<Comparable<?>> ranks = new ArrayList<>(List.of(new BtRank("x"), new BtRank("y")));
            final List<Comparable<?>> mixed = new ArrayList<>(List.of(new BtRank("z"), "s"));
            SOURCE.put("comparableLongs", longs);
            SOURCE.put("comparableRanks", ranks);
            SOURCE.put("comparableMixed", mixed);

            assertSame(longs, dao.getCachedList("comparableLongs"));
            assertSame(ranks, dao.getCachedList("comparableRanks"));
            assertSame(mixed, dao.getCachedList("comparableMixed"));

            final ComparableLongDao longDao = JdbcUtil.createDao(ComparableLongDao.class, ds);
            SOURCE.put("comparableLong", 7L);
            assertEquals(7L, longDao.getCachedResult("comparableLong"));
            assertEquals(3L, longDao.getDirectComparable("abc"));

            for (int call = 0; call < 2; call++) {
                assertEquals(List.of(1L, 2L), dao.getCachedList("comparableLongs"));
                assertEquals(Long.class, dao.getCachedList("comparableLongs").get(0).getClass());

                final List<Comparable<?>> ranksCopy = dao.getCachedList("comparableRanks");
                assertNotSame(ranks, ranksCopy);
                assertEquals(BtRank.class, ranksCopy.get(0).getClass());
                assertEquals("y", ((BtRank) ranksCopy.get(1)).getName());

                // Of different classes: the bean is copied as its own class.
                final List<Comparable<?>> mixedCopy = dao.getCachedList("comparableMixed");
                assertEquals(BtRank.class, mixedCopy.get(0).getClass());
                assertEquals("z", ((BtRank) mixedCopy.get(0)).getName());
                assertEquals("s", mixedCopy.get(1));

                final Comparable<Long> held = longDao.getCachedResult("comparableLong");
                assertEquals(Long.class, held.getClass());
                assertEquals(7L, held);
                assertEquals(Long.class, longDao.getDirectComparable("abc").getClass());
                assertEquals(3L, longDao.getDirectComparable("abc"));
            }
        }

        // Negative: T bound to a parameterized type the parser reads itself (Map.Entry<String, Long>) keeps its type
        // arguments; typed by the raw runtime class, as 4.10.0 did, the Long values came back as Integers.
        @Test
        public void testTypeVariableBoundToParameterizedMapEntryKeepsTypeArguments() {
            final EntryDao dao = JdbcUtil.createDao(EntryDao.class, ds);

            final List<Map.Entry<String, Long>> entries = new ArrayList<>(List.of(new java.util.AbstractMap.SimpleEntry<>("a", 1L)));
            final Map.Entry<String, Long> entry = new java.util.AbstractMap.SimpleEntry<>("b", 2L);
            SOURCE.put("entries", entries);
            SOURCE.put("entry", entry);

            assertSame(entries, dao.getCachedList("entries"));
            assertSame(entry, dao.getCachedResult("entry"));

            for (int call = 0; call < 2; call++) {
                final Map.Entry<String, Long> copy = dao.getCachedList("entries").get(0);
                assertNotSame(entries.get(0), copy);
                assertEquals("a", copy.getKey());
                assertEquals(Long.class, copy.getValue().getClass());

                final Map.Entry<String, Long> rootCopy = dao.getCachedResult("entry");
                assertNotSame(entry, rootCopy);
                assertEquals(Long.class, rootCopy.getValue().getClass());
                assertEquals(2L, rootCopy.getValue());
            }
        }

        // The Object of a binding (T = Map<String, Object>, or T = Object) marked every Object position below the root as one
        // copied by runtime class: a bean among the values of a row came back as itself through the generic DAO, but as a Map
        // through the same declaration made directly (and in 4.10.0).
        @Test
        public void testObjectOfBindingKeepsJsonDefaultsBelowRootAsDirectDeclaration() {
            final RowDao rowDao = JdbcUtil.createDao(RowDao.class, ds);
            final ObjectDao objectDao = JdbcUtil.createDao(ObjectDao.class, ds);
            final DirectRowDao directDao = JdbcUtil.createDao(DirectRowDao.class, ds);

            final List<Map<String, Object>> rows = new ArrayList<>(List.of(row("pet", new BtDog(1, "rex"), "n", 1L)));
            final Map<String, List<Object>> nested = new LinkedHashMap<>();
            nested.put("k", new ArrayList<>(List.of(new BtDog(2, "fido"), "s")));
            SOURCE.put("beanRows", rows);
            SOURCE.put("nestedObjects", nested);

            assertSame(rows, rowDao.getCachedList("beanRows"));
            assertSame(rows, directDao.getDirectRows("beanRows"));
            assertSame(nested, objectDao.getCachedNested("nestedObjects"));
            assertSame(nested, directDao.getDirectNestedObjects("nestedObjects"));

            for (int call = 0; call < 2; call++) {
                final Object pet = rowDao.getCachedList("beanRows").get(0).get("pet");
                final Object directPet = directDao.getDirectRows("beanRows").get(0).get("pet");
                assertEquals(directPet.getClass(), pet.getClass());
                assertEquals("rex", ((Map<?, ?>) pet).get("name"));
                // The row itself keeps its class (see testTypeVariableBoundToParameterizedMapKeepsRowClassAndOrder).
                assertEquals(LinkedHashMap.class, rowDao.getCachedList("beanRows").get(0).getClass());

                final Object dog = objectDao.getCachedNested("nestedObjects").get("k").get(0);
                final Object directDog = directDao.getDirectNestedObjects("nestedObjects").get("k").get(0);
                assertEquals(directDog.getClass(), dog.getClass());
                assertEquals("fido", ((Map<?, ?>) dog).get("name"));
            }
        }
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class MixedBeanElements {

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
            final List<Object> source = new ArrayList<>(Arrays.asList(new MbCircle("c", 2), "text", 5L, null, new MbSquare("s", 3), MbColor.GREEN,
                    new ArrayList<>(List.of(new MbCircle("in", 4)))));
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
            source.put("mixed", new ArrayList<>(Arrays.asList(new MbCircle("c", 1), null, new MbSquare("s", 2))));
            source.put("circles", new ArrayList<>(List.of(new MbCircle("c1", 3), new MbCircle("c2", 4))));
            source.put("empty", new ArrayList<>());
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

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class GenericTypeResolutionAndErasureBranches {

        public static class GenEntity {
            @Id
            private long id;
            private List<Long> tags;
            private List<?> wildcardTags;

            public long getId() {
                return id;
            }

            public void setId(final long id) {
                this.id = id;
            }

            public List<Long> getTags() {
                return tags;
            }

            public void setTags(final List<Long> tags) {
                this.tags = tags;
            }

            public List<?> getWildcardTags() {
                return wildcardTags;
            }

            public void setWildcardTags(final List<?> wildcardTags) {
                this.wildcardTags = wildcardTags;
            }
        }

        public static abstract class AbstractBox<T> {
            private T value;

            public T getValue() {
                return value;
            }

            public void setValue(final T value) {
                this.value = value;
            }
        }

        public static class ConcreteBox<T> extends AbstractBox<T> {
        }

        public interface MarkerInterface<T> {
            T marker();
        }

        public static abstract class AbstractNonBean<T> {
            abstract T raw();
        }

        public static class OuterGeneric<T> {
            public class InnerGeneric<U> {
            }
        }

        public static class StaticOuter {
            public static class StaticInner<T> {
            }
        }

        private static final ThreadLocal<Map<String, Object>> GEN_RESULTS = new ThreadLocal<>();

        public interface GenericContainerBase<M, S, L, C, LO> extends UncheckedNonUpdateCrudDao<GenEntity, Long, GenericContainerDao> {
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @SuppressWarnings("unchecked")
            default List<M> listMaps(final String key) {
                return (List<M>) GEN_RESULTS.get().get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @SuppressWarnings("unchecked")
            default List<S> listSets(final String key) {
                return (List<S>) GEN_RESULTS.get().get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @SuppressWarnings("unchecked")
            default List<L> listLists(final String key) {
                return (List<L>) GEN_RESULTS.get().get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @SuppressWarnings("unchecked")
            default List<C> listCollections(final String key) {
                return (List<C>) GEN_RESULTS.get().get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @SuppressWarnings("unchecked")
            default List<LO> listObjectLists(final String key) {
                return (List<LO>) GEN_RESULTS.get().get(key);
            }
        }

        public interface GenericContainerDao extends GenericContainerBase<Map<String, Object>, Set<String>, List<String>, Collection<String>, List<Object>> {
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @com.landawn.abacus.jdbc.annotation.MappedByKey("tags")
            @com.landawn.abacus.jdbc.annotation.Query("SELECT id FROM gen_entity")
            Map<List<Long>, GenEntity> mappedByParameterizedTags();

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @com.landawn.abacus.jdbc.annotation.MappedByKey("tags")
            @com.landawn.abacus.jdbc.annotation.Query("SELECT id FROM gen_entity")
            Map<Collection<Long>, GenEntity> mappedBySuperTags();

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @com.landawn.abacus.jdbc.annotation.MappedByKey("tags")
            @com.landawn.abacus.jdbc.annotation.Query("SELECT id FROM gen_entity")
            Map<Object, GenEntity> mappedByObjectTags();

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @com.landawn.abacus.jdbc.annotation.MappedByKey("wildcardTags")
            @com.landawn.abacus.jdbc.annotation.Query("SELECT id FROM gen_entity")
            Map<Object, GenEntity> mappedByWildcardTags();
        }

        @SuppressWarnings("unused")
        interface TypeSamples<T> {
            List<AbstractBox<String>> listAbstractBox();

            AbstractBox<String> topAbstractBox();

            List<ConcreteBox<String>> listConcreteBox();

            List<MarkerInterface<String>> listMarker();

            MarkerInterface<String>[] arrayMarker();

            AbstractNonBean<String>[] arrayAbstractNonBean();

            ConcreteBox<String>[] arrayConcreteBox();

            List<? super T> wildcardSuper();

            List<? extends T[]> wildcardArray();

            List<? extends T> wildcardT();

            List<? extends List<AbstractBox<String>>> wildcardNestedAbstract();

            List<? extends AbstractBox<String>> wildcardDirectAbstract();

            OuterGeneric<T>.InnerGeneric<Long> ownedInner();

            StaticOuter.StaticInner<T> staticInner();

            T[] genericArray();
        }

        @Test
        void boundRuntimeContainers_defaultsNullsAndObjectOnlyContainerBindings() {
            final DataSource ds = org.mockito.Mockito.mock(DataSource.class);
            final GenericContainerDao dao = JdbcUtil.createDao(GenericContainerDao.class, ds);

            final Map<String, Object> data = new HashMap<>();
            data.put("hashMap", new ArrayList<>(List.of(new HashMap<>(Map.of("a", 1)))));
            data.put("hashSet", new ArrayList<>(List.of(new java.util.HashSet<>(List.of("x")))));
            data.put("arrayList", new ArrayList<>(List.of(new ArrayList<>(List.of("y")))));
            data.put("arrayListAsColl", new ArrayList<>(List.of(new ArrayList<>(List.of("z")))));
            data.put("singletonList", new ArrayList<>(List.of(Collections.singletonList("s"))));
            final List<Object> nullList = new ArrayList<>();
            nullList.add(null);
            data.put("onlyNull", nullList);
            data.put("objectList", new ArrayList<>(List.of(new LinkedList<>(List.of("obj")))));

            GEN_RESULTS.set(data);
            try {
                assertEquals(HashMap.class, dao.listMaps("hashMap").getFirst().getClass());
                assertEquals(HashMap.class, dao.listMaps("hashMap").getFirst().getClass());
                assertEquals(java.util.HashSet.class, dao.listSets("hashSet").getFirst().getClass());
                assertEquals(java.util.HashSet.class, dao.listSets("hashSet").getFirst().getClass());
                assertEquals(ArrayList.class, dao.listLists("arrayList").getFirst().getClass());
                assertEquals(ArrayList.class, dao.listLists("arrayList").getFirst().getClass());
                assertEquals(ArrayList.class, dao.listCollections("arrayListAsColl").getFirst().getClass());
                assertEquals(ArrayList.class, dao.listCollections("arrayListAsColl").getFirst().getClass());
                assertEquals(List.of("s"), dao.listLists("singletonList").getFirst());
                assertEquals(List.of("s"), dao.listLists("singletonList").getFirst());
                assertNull(dao.listLists("onlyNull").getFirst());
                assertNull(dao.listLists("onlyNull").getFirst());
                // T = List<Object> exercises JsonBoundTypes.isEmpty() with empty classes and non-empty containerTypes
                assertEquals(LinkedList.class, dao.listObjectLists("objectList").getFirst().getClass());
                assertEquals(LinkedList.class, dao.listObjectLists("objectList").getFirst().getClass());
            } finally {
                GEN_RESULTS.remove();
            }
        }

        public interface OpenKeyTypeDao extends UncheckedNonUpdateCrudDao<GenEntity, Long, OpenKeyTypeDao> {
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @com.landawn.abacus.jdbc.annotation.MappedByKey("tags")
            @com.landawn.abacus.jdbc.annotation.Query("SELECT id, tags FROM gen_entity")
            Map<List<?>, GenEntity> byWildcardList();

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @com.landawn.abacus.jdbc.annotation.MappedByKey("tags")
            @com.landawn.abacus.jdbc.annotation.Query("SELECT id, tags FROM gen_entity")
            Map<List<? extends Number>, GenEntity> byBoundedWildcardList();

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @com.landawn.abacus.jdbc.annotation.MappedByKey("tags")
            @com.landawn.abacus.jdbc.annotation.Query("SELECT id, tags FROM gen_entity")
            Map<List<Object>, GenEntity> byObjectList();
        }

        @lombok.Data
        public static class OpenValueEntity {
            @Id
            private long id;
            private Map<Long, Object> tags;
        }

        public interface OpenValueTypeDao extends UncheckedNonUpdateCrudDao<OpenValueEntity, Long, OpenValueTypeDao> {
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @com.landawn.abacus.jdbc.annotation.MappedByKey("tags")
            @com.landawn.abacus.jdbc.annotation.Query("SELECT id, tags FROM open_value_entity")
            Map<Map<Long, Object>, OpenValueEntity> byDeclaredMap();

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @com.landawn.abacus.jdbc.annotation.MappedByKey("tags")
            @com.landawn.abacus.jdbc.annotation.Query("SELECT id, tags FROM open_value_entity")
            Map<Map<?, ?>, OpenValueEntity> byWildcardMap();

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @com.landawn.abacus.jdbc.annotation.MappedByKey("tags")
            @com.landawn.abacus.jdbc.annotation.Query("SELECT id, tags FROM open_value_entity")
            Map<Object, OpenValueEntity> byObject();
        }

        // Only the value type of the property is open: the Long keys must not come back as Strings, as a raw Map returns them.
        @Test
        void mappedByKey_openPropertyValueType_keepsItsKeyTypeOnCacheHit() throws SQLException {
            final org.h2.jdbcx.JdbcDataSource ds = new org.h2.jdbcx.JdbcDataSource();
            ds.setURL("jdbc:h2:mem:dao_cache_json_open_value_type");

            try (Connection conn = ds.getConnection();
                    Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE open_value_entity (id BIGINT PRIMARY KEY, tags VARCHAR(100))");
                st.execute("INSERT INTO open_value_entity (id, tags) VALUES (7, '{\"1\": \"a\"}')");

                final OpenValueTypeDao dao = JdbcUtil.createDao(OpenValueTypeDao.class, ds);
                final Set<Map<Long, String>> keys = Set.of(Map.of(1L, "a"));

                for (int call = 0; call < 2; call++) {
                    assertEquals(keys, dao.byDeclaredMap().keySet());
                    assertEquals(keys, dao.byWildcardMap().keySet());
                    assertEquals(keys, dao.byObject().keySet());
                }
            }
        }

        // The Long elements of the keys came back as Integers on a cache hit, so the key of the first result was not found.
        @Test
        @Tag("integration")
        void mappedByKey_openDeclaredElementType_keepsPropertyElementTypeOnCacheHit() throws SQLException {
            final org.h2.jdbcx.JdbcDataSource ds = new org.h2.jdbcx.JdbcDataSource();
            ds.setURL("jdbc:h2:mem:dao_cache_json_open_key_type");

            // Keeps the in-memory database alive for the DAO's own connections.
            try (Connection conn = ds.getConnection();
                    Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE gen_entity (id BIGINT PRIMARY KEY, tags VARCHAR(100))");
                st.execute("INSERT INTO gen_entity (id, tags) VALUES (7, '[1, 2]')");

                final OpenKeyTypeDao dao = JdbcUtil.createDao(OpenKeyTypeDao.class, ds);
                final List<Long> key = List.of(1L, 2L);

                for (int call = 0; call < 2; call++) {
                    assertEquals(Set.of(key), dao.byWildcardList().keySet());
                    assertEquals(Set.of(key), dao.byBoundedWildcardList().keySet());
                    assertEquals(Set.of(key), dao.byObjectList().keySet());
                    assertEquals(7, dao.byWildcardList().get(key).getId());
                }
            }
        }

        @Test
        void eraseUninstantiableAndResolvedTypes_coverAllTypeAndToStringBranches() throws Exception {
            final TypeVariable<?> tVar = TypeSamples.class.getTypeParameters()[0];

            // eraseUninstantiableBoundBeanClasses branches (L9366, 9390-9391, 9401, 9412, 9420)
            final Type listAbstract = TypeSamples.class.getMethod("listAbstractBox").getGenericReturnType();
            final Type topAbstract = TypeSamples.class.getMethod("topAbstractBox").getGenericReturnType();
            final Type listConcrete = TypeSamples.class.getMethod("listConcreteBox").getGenericReturnType();
            final Type listMarker = TypeSamples.class.getMethod("listMarker").getGenericReturnType();
            final Type arrMarker = TypeSamples.class.getMethod("arrayMarker").getGenericReturnType();
            final Type arrAbstractNonBean = TypeSamples.class.getMethod("arrayAbstractNonBean").getGenericReturnType();
            final Type arrConcrete = TypeSamples.class.getMethod("arrayConcreteBox").getGenericReturnType();
            final Type wcSuper = TypeSamples.class.getMethod("wildcardSuper").getGenericReturnType();
            final Type wcArray = TypeSamples.class.getMethod("wildcardArray").getGenericReturnType();
            final Type wcT = TypeSamples.class.getMethod("wildcardT").getGenericReturnType();
            final Type wcNestedAbstract = TypeSamples.class.getMethod("wildcardNestedAbstract").getGenericReturnType();
            final Type wcDirectAbstract = TypeSamples.class.getMethod("wildcardDirectAbstract").getGenericReturnType();

            final Set<Class<?>> boundAll = Set.of(AbstractBox.class, ConcreteBox.class, MarkerInterface.class, AbstractNonBean.class, String.class);
            assertEquals(Object.class, ((ParameterizedType) DaoImpl.eraseUninstantiableBoundBeanClasses(listAbstract, boundAll)).getActualTypeArguments()[0]);
            assertSame(topAbstract, DaoImpl.eraseUninstantiableBoundBeanClasses(topAbstract, boundAll));
            assertSame(listConcrete, DaoImpl.eraseUninstantiableBoundBeanClasses(listConcrete, boundAll));
            assertSame(listMarker, DaoImpl.eraseUninstantiableBoundBeanClasses(listMarker, boundAll));
            assertEquals(Object[].class, DaoImpl.eraseUninstantiableBoundBeanClasses(arrMarker, boundAll));
            assertEquals(Object[].class, DaoImpl.eraseUninstantiableBoundBeanClasses(arrAbstractNonBean, boundAll));
            assertSame(arrConcrete, DaoImpl.eraseUninstantiableBoundBeanClasses(arrConcrete, boundAll));
            assertSame(arrMarker, DaoImpl.eraseUninstantiableBoundBeanClasses(arrMarker, Set.of(String.class)));

            final Type resolvedSuper = DaoImpl.resolveBoundTypeDeeply(wcSuper, Map.of(tVar, AbstractBox.class));
            assertSame(resolvedSuper, DaoImpl.eraseUninstantiableBoundBeanClasses(resolvedSuper, boundAll));

            final Type resolvedArrayWc = DaoImpl.resolveBoundTypeDeeply(wcArray, Map.of(tVar, ConcreteBox.class));
            assertSame(resolvedArrayWc, DaoImpl.eraseUninstantiableBoundBeanClasses(resolvedArrayWc, boundAll));

            final Type resolvedNonBeanWc = DaoImpl.resolveBoundTypeDeeply(wcT, Map.of(tVar, String.class));
            assertSame(resolvedNonBeanWc, DaoImpl.eraseUninstantiableBoundBeanClasses(resolvedNonBeanWc, boundAll));

            final Type resolvedUnboundClassWc = DaoImpl.resolveBoundTypeDeeply(wcT, Map.of(tVar, ConcreteBox.class));
            assertSame(resolvedUnboundClassWc, DaoImpl.eraseUninstantiableBoundBeanClasses(resolvedUnboundClassWc, Set.of(String.class)));

            final Type erasedNestedWc = DaoImpl.eraseUninstantiableBoundBeanClasses(wcNestedAbstract, boundAll);
            assertTrue(erasedNestedWc.toString().contains("? extends java.util.List<java.lang.Object>"), erasedNestedWc.toString());
            final Type erasedDirectWc = DaoImpl.eraseUninstantiableBoundBeanClasses(wcDirectAbstract, boundAll);
            assertEquals(Object.class, ((ParameterizedType) erasedDirectWc).getActualTypeArguments()[0]);

            // ResolvedParameterizedType / ResolvedGenericArrayType / ResolvedWildcardType equals & toString (L9516-9650)
            final Type ownedResolved = DaoImpl.resolveBoundTypeDeeply(TypeSamples.class.getMethod("ownedInner").getGenericReturnType(),
                    Map.of(tVar, String.class));
            final Type staticResolved = DaoImpl.resolveBoundTypeDeeply(TypeSamples.class.getMethod("staticInner").getGenericReturnType(),
                    Map.of(tVar, String.class));
            assertTrue(ownedResolved.toString().contains("$InnerGeneric<java.lang.Long>"), ownedResolved.toString());
            assertTrue(staticResolved.toString().contains("$StaticInner<java.lang.String>"), staticResolved.toString());
            assertFalse(ownedResolved.equals("not-a-type"));
            assertFalse(ownedResolved.equals(staticResolved));

            final ParameterizedType syntheticNonClassRaw = new ParameterizedType() {
                @Override
                public Type[] getActualTypeArguments() {
                    return new Type[] { tVar };
                }

                @Override
                public Type getRawType() {
                    return new Type() {
                        @Override
                        public String getTypeName() {
                            return "SyntheticRaw";
                        }
                    };
                }

                @Override
                public Type getOwnerType() {
                    return null;
                }
            };
            final Type resolvedSyntheticNoOwner = DaoImpl.resolveBoundTypeDeeply(syntheticNonClassRaw, Map.of(tVar, String.class));
            assertEquals("SyntheticRaw<java.lang.String>", resolvedSyntheticNoOwner.toString());

            final ParameterizedType syntheticWithOwner = new ParameterizedType() {
                @Override
                public Type[] getActualTypeArguments() {
                    return new Type[] { tVar };
                }

                @Override
                public Type getRawType() {
                    return new Type() {
                        @Override
                        public String getTypeName() {
                            return "SyntheticChild";
                        }
                    };
                }

                @Override
                public Type getOwnerType() {
                    return syntheticNonClassRaw;
                }
            };
            final Type resolvedSyntheticWithOwner = DaoImpl.resolveBoundTypeDeeply(syntheticWithOwner, Map.of(tVar, String.class));
            assertEquals("SyntheticRaw<java.lang.String>$SyntheticChild<java.lang.String>", resolvedSyntheticWithOwner.toString());

            final Type resolvedArr1 = DaoImpl.resolveBoundTypeDeeply(TypeSamples.class.getMethod("genericArray").getGenericReturnType(),
                    Map.of(tVar, listConcrete));
            final Type resolvedArr2 = DaoImpl.resolveBoundTypeDeeply(TypeSamples.class.getMethod("genericArray").getGenericReturnType(),
                    Map.of(tVar, listAbstract));
            assertFalse(resolvedArr1.equals("not-an-array"));
            assertFalse(resolvedArr1.equals(resolvedArr2));
            assertEquals(resolvedArr1,
                    DaoImpl.resolveBoundTypeDeeply(TypeSamples.class.getMethod("genericArray").getGenericReturnType(), Map.of(tVar, listConcrete)));

            final Type resolvedObjectWc = ((ParameterizedType) DaoImpl.resolveBoundTypeDeeply(wcT, Map.of(tVar, Object.class))).getActualTypeArguments()[0];
            assertEquals("?", resolvedObjectWc.toString());
            final Type resolvedSuperWc = ((ParameterizedType) resolvedSuper).getActualTypeArguments()[0];
            assertTrue(resolvedSuperWc.toString().startsWith("? super "), resolvedSuperWc.toString());

            final java.lang.reflect.WildcardType multiBoundWc = new java.lang.reflect.WildcardType() {
                @Override
                public Type[] getUpperBounds() {
                    return new Type[] { tVar, java.io.Serializable.class };
                }

                @Override
                public Type[] getLowerBounds() {
                    return new Type[0];
                }
            };
            final Type resolvedMultiWc = DaoImpl.resolveBoundTypeDeeply(multiBoundWc, Map.of(tVar, String.class));
            assertEquals("? extends java.lang.String & java.io.Serializable", resolvedMultiWc.toString());

            // hasUnresolvedTypeArgument branches (L9127-9139)
            final var hasUnresolved = DaoImpl.class.getDeclaredMethod("hasUnresolvedTypeArgument", Type.class);
            hasUnresolved.setAccessible(true);
            assertTrue((Boolean) hasUnresolved.invoke(null, tVar));
            assertTrue((Boolean) hasUnresolved.invoke(null, multiBoundWc));
            assertTrue((Boolean) hasUnresolved.invoke(null, TypeSamples.class.getMethod("ownedInner").getGenericReturnType()));
            assertTrue((Boolean) hasUnresolved.invoke(null, TypeSamples.class.getMethod("genericArray").getGenericReturnType()));
            assertFalse((Boolean) hasUnresolved.invoke(null, ownedResolved));
            assertFalse((Boolean) hasUnresolved.invoke(null, resolvedArr1));
        }
    }
}