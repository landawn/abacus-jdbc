package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper;
import com.landawn.abacus.util.EntityId;

import lombok.Data;

/** JDBC creates a new builder or atomic wrapper each time it reads one of these columns. */
@Tag("integration")
class JdbcMutableKeyTest extends TestBase {
    private final JdbcDataSource ds = new JdbcDataSource();
    private Connection keeper;
    private ItemDao items;

    @BeforeEach
    void createRows() throws SQLException {
        ds.setURL("jdbc:h2:mem:mutable_keys_" + System.nanoTime());
        keeper = ds.getConnection();
        try (Statement statement = keeper.createStatement()) {
            statement.execute("CREATE TABLE mutable_item(code VARCHAR_IGNORECASE(20) PRIMARY KEY, tenant INT, tag VARCHAR_IGNORECASE(10), "
                    + "marker BIGINT, active BOOLEAN, label VARCHAR(20))");
            statement.execute("INSERT INTO mutable_item VALUES('original', 11, 'red', 101, TRUE, 'stored'), ('other', 12, 'red', 101, FALSE, 'different')");
        }
        items = JdbcUtil.createDao(ItemDao.class, ds);
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        keeper.close();
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 8 })
    void readsAndRefreshesUseTheStoredValueWithoutReplacingTheInputKey(final int batchSize) throws SQLException {
        final Item first = item("original", "old");
        final Item second = item("original", "another");
        final Item alias = item("ORIGINAL", "alias");
        final Item absent = item("absent", "missing");
        final StringBuilder key = alias.getCode();

        assertEquals("stored", items.get(key).get().getLabel());
        assertEquals(1, items.batchGet(List.of(first.getCode(), second.getCode(), key), batchSize).size());
        assertEquals(3, items.batchRefresh(List.of(first, second, alias, absent), List.of("label"), batchSize));
        assertSame(key, alias.getCode());
        assertEquals("ORIGINAL", key.toString());
        assertEquals(List.of("stored", "stored", "stored", "missing"), List.of(first.getLabel(), second.getLabel(), alias.getLabel(), absent.getLabel()));
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 8 })
    void compositeIdsRetainTheirOriginalJdbcBindings(final int batchSize) throws SQLException {
        final CompositeDao dao = JdbcUtil.createDao(CompositeDao.class, ds);
        final Composite first = composite(11, "red");
        final Composite second = composite(11, "RED");
        final Composite other = composite(12, "red");
        final AtomicInteger tenant = first.getTenant();
        final StringBuffer tag = second.getTag();

        assertEquals(2, dao.batchGet(List.of(id(11, "red"), id(11, "red"), id(11, "RED"), id(12, "red")), batchSize).size());
        assertEquals(3, dao.batchRefresh(List.of(first, second, other), List.of("label"), batchSize));
        assertSame(tenant, first.getTenant());
        assertSame(tag, second.getTag());
        assertEquals(List.of("stored", "stored", "different"), List.of(first.getLabel(), second.getLabel(), other.getLabel()));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void upsertPairsAliasesWithOneRowAndKeepsTheStoredKeys(final boolean composite) throws SQLException {
        final Item first = item("original", "first");
        final Item second = item("ORIGINAL", "second");
        if (composite) {
            second.setTag(new StringBuffer("RED"));
        }
        final List<String> match = composite ? List.of("tenant", "tag", "marker", "active") : List.of("code");
        final List<Item> result = items.batchUpsert(List.of(first, second), match, 1);
        assertSame(result.getFirst(), result.getLast());
        assertEquals("original", result.getFirst().getCode().toString());
        assertEquals("red", result.getFirst().getTag().toString());
        assertEquals("second", items.get(first.getCode()).get().getLabel());
        assertEquals("different", items.get(new StringBuilder("other")).get().getLabel());
    }

    @ParameterizedTest
    @ValueSource(strings = { "byCode", "byFields" })
    void joinGroupsMatchFreshKeyObjectsAndKeepOwnersIndependent(final String property) throws SQLException {
        final OwnerDao owners = JdbcUtil.createDao(OwnerDao.class, ds);
        final Owner first = owner("original", "red", 11);
        final Owner alias = owner("ORIGINAL", "RED", 11);
        final Owner second = owner("other", "red", 12);
        final Owner absent = owner("missing", "blue", 11);
        owners.loadJoinEntities(List.of(first, alias, second, absent), property);
        assertEquals("stored", first.rows(property).getFirst().getLabel());
        assertEquals("stored", alias.rows(property).getFirst().getLabel());
        assertNotSame(first.rows(property), alias.rows(property));
        assertEquals("different", second.rows(property).getFirst().getLabel());
        assertTrue(absent.rows(property).isEmpty());
    }

    @Test
    void generatedMutableIdRevertsOnRollbackUnlessTheApplicationEditedIt() throws SQLException {
        JdbcUtil.executeUpdate(keeper, "CREATE SEQUENCE item_code");
        JdbcUtil.executeUpdate(keeper, "ALTER TABLE mutable_item ALTER COLUMN code SET DEFAULT NEXT VALUE FOR item_code");
        final Item untouched = new Item();
        untouched.setLabel("untouched");
        final Item edited = new Item();
        edited.setLabel("edited");
        final SqlTransaction transaction = JdbcUtil.beginTransaction(ds);
        try {
            items.batchInsert(List.of(untouched, edited));
            assertTrue(untouched.getCode().length() > 0);
            assertTrue(edited.getCode().length() > 0);
            edited.getCode().replace(0, edited.getCode().length(), "replacement");
        } finally {
            transaction.rollbackIfNotCommitted();
        }

        assertNull(untouched.getCode());
        assertEquals("replacement", edited.getCode().toString());
    }

    @Test
    void atomicBooleanIsOneColumnEvenThoughItHasBeanAccessors() throws SQLException {
        final FlagDao flags = JdbcUtil.createDao(FlagDao.class, ds);
        final Flag row = flags.get(new AtomicBoolean(true)).get();
        assertEquals("stored", row.getLabel());
        assertEquals(2, flags.batchGet(List.of(new AtomicBoolean(true), new AtomicBoolean(true), new AtomicBoolean(false)), 1).size());
        final Flag copy = new Flag();
        copy.setActive(new AtomicBoolean(true));
        assertEquals(2, flags.batchRefresh(List.of(row, copy), List.of("label"), 2));
        assertEquals("stored", copy.getLabel());
    }

    private static Item item(final String code, final String label) {
        final Item item = new Item();
        item.setCode(new StringBuilder(code));
        item.setTenant(new AtomicInteger(11));
        item.setTag(new StringBuffer("red"));
        item.setMarker(new AtomicLong(101));
        item.setActive(new AtomicBoolean(true));
        item.setLabel(label);
        return item;
    }

    private static Composite composite(final int tenant, final String tag) {
        final Composite key = new Composite();
        key.setTenant(new AtomicInteger(tenant));
        key.setTag(new StringBuffer(tag));
        return key;
    }

    private static EntityId id(final int tenant, final String tag) {
        return EntityId.of("tenant", new AtomicInteger(tenant), "tag", new StringBuffer(tag));
    }

    private static Owner owner(final String code, final String tag, final int tenant) {
        final Owner owner = new Owner();
        owner.setCode(new StringBuilder(code));
        owner.setTag(new StringBuffer(tag));
        owner.setTenant(new AtomicInteger(tenant));
        owner.setMarker(new AtomicLong(101));
        owner.setActive(new AtomicBoolean(tenant == 11));
        return owner;
    }

    @Data
    @Table("mutable_item")
    public static class Item {
        @Id
        private StringBuilder code;
        private AtomicInteger tenant;
        private StringBuffer tag;
        private AtomicLong marker;
        private AtomicBoolean active;
        private String label;
    }

    @Data
    @Table("mutable_item")
    public static class Composite {
        @Id
        private AtomicInteger tenant;
        @Id
        private StringBuffer tag;
        private String label;
    }

    @Data
    @Table("mutable_item")
    public static class Flag {
        @Id
        private AtomicBoolean active;
        private String label;
    }

    @Data
    @Table("mutable_owner")
    public static class Owner {
        @Id
        private Long id;
        private StringBuilder code;
        private AtomicInteger tenant;
        private StringBuffer tag;
        private AtomicLong marker;
        private AtomicBoolean active;
        @JoinedBy("code")
        private List<Item> byCode;
        @JoinedBy({ "tenant", "tag", "marker", "active" })
        private List<Item> byFields;

        List<Item> rows(final String property) {
            return property.equals("byCode") ? byCode : byFields;
        }
    }

    public interface ItemDao extends CrudDao<Item, StringBuilder, ItemDao> {
    }

    public interface CompositeDao extends CrudDao<Composite, EntityId, CompositeDao> {
    }

    public interface FlagDao extends CrudDao<Flag, AtomicBoolean, FlagDao> {
    }

    public interface OwnerDao extends CrudDao<Owner, Long, OwnerDao>, CrudJoinEntityHelper<Owner, Long, OwnerDao> {
    }
}
