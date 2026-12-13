package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudJoinEntityHelper;
import com.landawn.abacus.util.Tuple;

import lombok.Data;

class JoinKeyConsistencyTest extends TestBase {

    @Test
    void nullJoinKeyDoesNotProbeImmutableMapOrMatchNullGroup() {
        final JoinInfo info = new JoinInfo(Owner.class, "join_owner", "items", true);
        final Owner owner = new Owner();
        owner.setItems(List.of(new Item()));
        info.setJoinPropEntities(List.of(owner), Map.of());
        assertTrue(owner.getItems().isEmpty());

        final Map<Object, List<Object>> grouped = new HashMap<>();
        grouped.put(null, List.of(new Item()));
        info.setJoinPropEntities(List.of(owner), grouped);
        assertTrue(owner.getItems().isEmpty());
    }

    @Test
    void compositeNullComponentDoesNotMatchEvenWhenGroupedKeysCompareEqual() {
        final JoinInfo info = new JoinInfo(Owner.class, "join_owner", "byCategory", true);
        final Owner owner = new Owner();
        owner.setId(3L);
        final Item item = new Item();
        final Map<Object, List<Object>> grouped = Map.of(Tuple.of(3L, null), List.of(item), Tuple.of(3L, 0), List.of(item));
        info.setJoinPropEntities(List.of(owner), grouped);
        assertTrue(owner.getByCategory().isEmpty());

        owner.setCategory(0);
        info.setJoinPropEntities(List.of(owner), grouped);
        assertEquals(List.of(item), owner.getByCategory());
    }

    @Test
    void disallowedKeyInLaterChunkLeavesEarlierAssociationsUntouched() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_key_check_" + System.nanoTime());

        try (Connection connection = ds.getConnection();
             Statement stmt = connection.createStatement()) {
            stmt.execute("CREATE TABLE join_owner (id BIGINT PRIMARY KEY, category INT)");
            stmt.execute("CREATE TABLE join_item (id BIGINT PRIMARY KEY, owner_id BIGINT, category INT)");
            final OwnerDao dao = JdbcUtil.createDao(OwnerDao.class, ds);
            final CheckedOwnerDao checked = JdbcUtil.createDao(CheckedOwnerDao.class, ds);
            JdbcUtil.createDao(ItemDao.class, ds);
            final List<Owner> owners = new ArrayList<>();

            for (long i = 1; i <= JdbcUtil.DEFAULT_BATCH_SIZE; i++) {
                final Owner owner = new Owner();
                owner.setId(i);
                owners.add(owner);
            }

            owners.add(new Owner());
            final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(owners, "items"));
            assertTrue(error.getMessage().contains("join property value"), error.getMessage());
            assertNull(owners.get(0).getItems());

            // The first property uses only the id. The second also needs category, which is missing.
            final Owner first = owners.get(0);
            final List<String> names = List.of("items", "byCategory");
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(first, names));
            assertThrows(IllegalArgumentException.class, () -> checked.loadJoinEntities(List.of(first), names));
            assertThrows(IllegalArgumentException.class, () -> checked.loadJoinEntities(first, Item.class));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(List.of(first), Item.class));
            assertNull(first.getItems());
            assertNull(first.getByCategory());
        }
    }

    public interface CheckedOwnerDao extends CrudDao<Owner, Long, CheckedOwnerDao>, CrudJoinEntityHelper<Owner, Long, CheckedOwnerDao> {
    }

    @Test
    void conditionalLoadChecksAllMissingKeysBeforeLoadingOrSubmittingTasks() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:missing_join_key_" + System.nanoTime());

        try (Connection connection = ds.getConnection();
             Statement stmt = connection.createStatement()) {
            stmt.execute("CREATE TABLE join_item (id BIGINT PRIMARY KEY, owner_id BIGINT, category INT)");
            final OwnerDao dao = JdbcUtil.createDao(OwnerDao.class, ds);
            final CheckedOwnerDao checked = JdbcUtil.createDao(CheckedOwnerDao.class, ds);
            JdbcUtil.createDao(ItemDao.class, ds);
            final Owner valid = new Owner();
            valid.setId(1L);
            valid.setCategory(2);
            final Owner missing = new Owner();
            missing.setId(2L);
            final List<Owner> owners = List.of(valid, missing);
            final List<String> names = List.of("items", "byCategory");
            final List<Runnable> submitted = new ArrayList<>();

            assertThrows(IllegalArgumentException.class, () -> checked.loadJoinEntitiesIfAbsent(missing, names));
            assertNull(missing.getItems());
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(owners, names, task -> {
                submitted.add(task);
                task.run();
            }));
            assertTrue(submitted.isEmpty());
            assertNull(valid.getItems());
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(missing, Item.class));
            assertThrows(IllegalArgumentException.class, () -> checked.loadJoinEntitiesIfAbsent(owners, Item.class));
            assertNull(missing.getItems());
            assertNull(valid.getByCategory());

            // Once byCategory is present on this owner, its missing category key does not participate.
            missing.setByCategory(List.of(new Item()));
            checked.loadJoinEntitiesIfAbsent(owners, names);
            assertTrue(valid.getByCategory().isEmpty());
            assertTrue(missing.getItems().isEmpty());
            assertEquals(1, missing.getByCategory().size());
        }
    }

    public interface OwnerDao extends UncheckedCrudDao<Owner, Long, OwnerDao>, UncheckedCrudJoinEntityHelper<Owner, Long, OwnerDao> {
    }

    public interface ItemDao extends UncheckedCrudDao<Item, Long, ItemDao> {
    }

    @Data
    @Table("join_owner")
    public static class Owner {
        @Id
        private Long id;
        private Integer category;
        @JoinedBy("id=ownerId")
        private List<Item> items;
        @JoinedBy({ "id=ownerId", "category" })
        private List<Item> byCategory;
    }

    @Data
    @Table("join_item")
    public static class Item {
        @Id
        private Long id;
        private Long ownerId;
        private Integer category;
    }
}
