package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.ImmutableCollection;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.ImmutableNavigableMap;
import com.landawn.abacus.util.ImmutableNavigableSet;
import com.landawn.abacus.util.ImmutableSet;
import com.landawn.abacus.util.ImmutableSortedMap;
import com.landawn.abacus.util.ImmutableSortedSet;

import lombok.Data;

class JoinInfoContainerTest extends TestBase {
    @Data
    @Table("join_container_owner")
    public static class Owner {
        @Id
        private Long id;
        @JoinedBy("id=ownerId")
        private ImmutableList<Child> children;
        @JoinedBy("id=ownerId")
        private ImmutableCollection<Child> group;
        @JoinedBy("id=ownerId")
        private LinkedBlockingQueue<Child> pending;
        @JoinedBy("id=ownerId")
        private ImmutableSet<Child> members;
        @JoinedBy("id=ownerId")
        private ImmutableSortedSet<Child> sorted;
        @JoinedBy("id=ownerId")
        private ImmutableNavigableSet<Child> ordered;
        @JoinedBy("id=ownerId")
        private ImmutableMap<Long, Child> byOwner;
        @JoinedBy("id=ownerId")
        private ImmutableSortedMap<Long, Child> sortedMap;
        @JoinedBy("id=ownerId")
        private ImmutableNavigableMap<Long, Child> orderedMap;
    }

    @Data
    @Table("join_container_child")
    public static class Child implements Comparable<Child> {
        @Id
        private Long id;
        private Long ownerId;

        @Override
        public int compareTo(final Child other) {
            return id.compareTo(other.id);
        }
    }

    interface OwnerDao extends CrudDao<Owner, Long, OwnerDao>, CrudJoinEntityHelper<Owner, Long, OwnerDao> {
    }

    interface ChildDao extends CrudDao<Child, Long, ChildDao> {
    }

    private static Owner owner(final long id) {
        final Owner owner = new Owner();
        owner.setId(id);
        return owner;
    }

    @ParameterizedTest
    @ValueSource(strings = { "children", "group", "pending", "members", "sorted", "ordered", "byOwner", "sortedMap", "orderedMap" })
    void singleAndBatchLoadsRespectTheDeclaredTypeEvenWithoutMatches(final String name) throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_containers_" + System.nanoTime());
        try (Connection keep = ds.getConnection();
             Statement stmt = keep.createStatement()) {
            stmt.execute("CREATE TABLE join_container_child(id BIGINT PRIMARY KEY, owner_id BIGINT)");
            stmt.execute("INSERT INTO join_container_child VALUES(11, 1)");
            JdbcUtil.createDao(ChildDao.class, ds);
            final OwnerDao dao = JdbcUtil.createDao(OwnerDao.class, ds);
            final Owner first = owner(1);
            final Owner missing = owner(2);
            dao.loadJoinEntities(first, name);
            dao.loadJoinEntities(missing, name);
            checkProperty(first, name, 1);
            checkProperty(missing, name, 0);

            final Owner duplicate = owner(1);
            dao.loadJoinEntities(List.of(first, duplicate, missing), name);
            checkProperty(first, name, 1);
            checkProperty(duplicate, name, 1);
            checkProperty(missing, name, 0);
        }
    }

    private static void checkProperty(final Owner owner, final String name, final int count) throws Exception {
        final Object value = Beans.getPropValue(owner, name);
        assertTrue(Owner.class.getDeclaredField(name).getType().isInstance(value));
        if (value instanceof final Collection<?> elements) {
            assertEquals(count, elements.size());
            if (count != 0) {
                assertEquals(11L, ((Child) elements.iterator().next()).getId());
            }
            if (elements instanceof LinkedBlockingQueue<?>) {
                assertTrue(owner.getPending().offer(new Child()), "loading must not cap queue capacity at the number of rows");
            } else {
                assertThrows(UnsupportedOperationException.class, elements::clear);
            }
        } else {
            final Map<?, ?> map = (Map<?, ?>) value;
            assertEquals(count, map.size());
            if (count != 0) {
                assertEquals(11L, ((Child) map.get(owner.getId())).getId());
            }
            assertThrows(UnsupportedOperationException.class, map::clear);
        }
    }

    enum Kind {
        FIRST, SECOND
    }

    @Data
    @Table("enum_owner")
    public static class EnumOwner {
        @Id
        private Kind id;
        @JoinedBy("id=ownerId")
        private EnumMap<Kind, EnumChild> children;
    }

    @Data
    @Table("enum_child")
    public static class EnumChild {
        private Kind ownerId;
    }

    @Test
    void convertsJoinedMapUsingThePropertysEnumKeyTypeEvenWhenEmpty() {
        final EnumOwner first = new EnumOwner();
        first.setId(Kind.FIRST);
        final EnumOwner missing = new EnumOwner();
        missing.setId(Kind.SECOND);
        final EnumChild child = new EnumChild();
        child.setOwnerId(Kind.FIRST);
        final JoinInfo join = new JoinInfo(EnumOwner.class, "enum_owner", "children", false);
        join.setJoinPropEntities(List.of(first, missing), Map.of(Kind.FIRST, List.of(child)));
        assertEquals(Map.of(Kind.FIRST, child), first.getChildren());
        assertTrue(missing.getChildren().isEmpty());
        missing.getChildren().put(Kind.SECOND, child);
        assertEquals(1, first.getChildren().size());
    }

    public static class BoundedMap<K, V> extends java.util.LinkedHashMap<K, V> {
        private static final long serialVersionUID = 1L;
        private final int maxEntries;

        public BoundedMap() {
            this(Integer.MAX_VALUE);
        }

        public BoundedMap(final int maxEntries) {
            this.maxEntries = maxEntries;
        }

        @Override
        protected boolean removeEldestEntry(final Map.Entry<K, V> eldest) {
            return size() > maxEntries;
        }
    }

    @Data
    @Table("custom_map_owner")
    public static class CustomMapOwner {
        @Id
        private Long id;
        @JoinedBy("id=ownerId")
        private BoundedMap<Long, Child> bounded;
        @JoinedBy("id=ownerId")
        private jdbc.testsupport.RegisteredJoinMap<Long, Child> registered;
    }

    @Test
    void setJoinMapUsesZeroArgFactoryForBoundedAndRegisteredMaps() {
        com.landawn.abacus.util.Suppliers.registerForMap(jdbc.testsupport.RegisteredJoinMap.class, jdbc.testsupport.RegisteredJoinMap::create);
        final CustomMapOwner owner = new CustomMapOwner();
        owner.setId(1L);
        final Child child = new Child();
        child.setId(10L);
        child.setOwnerId(1L);

        new JoinInfo(CustomMapOwner.class, "custom_map_owner", "bounded", false).setJoinPropEntities(List.of(owner), Map.of(1L, List.of(child)));
        owner.getBounded().put(2L, child);
        assertEquals(2, owner.getBounded().size());

        new JoinInfo(CustomMapOwner.class, "custom_map_owner", "registered", false).setJoinPropEntities(List.of(owner), Map.of(1L, List.of(child)));
        assertEquals(Map.of(1L, child), owner.getRegistered());
    }

    @Test
    void immutablePropertyDoesNotExposeAViewOfTheCallersMutableGroup() {
        final Owner first = owner(1);
        final Child child = new Child();
        child.setId(11L);
        child.setOwnerId(1L);
        final List<Object> group = new ArrayList<>(List.of(child));
        new JoinInfo(Owner.class, "join_container_owner", "children", false).setJoinPropEntities(List.of(first), Map.of(1L, group));
        group.clear();
        assertEquals(List.of(child), first.getChildren());
    }
}
