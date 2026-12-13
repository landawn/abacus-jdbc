package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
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
import com.landawn.abacus.util.Tuple;

import lombok.Data;

class JoinInfoDecimalKeyTest extends TestBase {
    @Test
    void batchMatchesTheSameRowsAsSingleOwnerDespiteDifferentColumnScales() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:decimal_join_" + System.nanoTime());

        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE decimal_item (id BIGINT PRIMARY KEY, owner_code DECIMAL(10, 3), category INT)");
            statement.execute("INSERT INTO decimal_item VALUES (11, 12.500, 1), (12, 12.501, 1)");
            statement.execute("CREATE TABLE decimal_link (owner_code DECIMAL(10, 4), item_id BIGINT)");
            statement.execute("INSERT INTO decimal_link VALUES (12.5000, 11), (12.5010, 12)");
            final OwnerDao dao = JdbcUtil.createDao(OwnerDao.class, ds);
            JdbcUtil.createDao(ItemDao.class, ds);
            final Owner owner = owner("12.50");
            final Owner other = owner("12.501");

            dao.loadJoinEntities(owner, "items");
            final List<Item> single = owner.getItems();
            assertEquals(11L, single.get(0).getId());
            owner.setItems(null);

            dao.loadJoinEntities(List.of(owner, other), "items");
            assertEquals(single, owner.getItems());
            assertEquals(12L, other.getItems().get(0).getId());
            assertEquals(new BigDecimal("12.500"), owner.getItems().get(0).getOwnerCode());

            dao.loadJoinEntities(List.of(owner, other), "linkedItems");
            assertEquals(single, owner.getLinkedItems());
            assertEquals(other.getItems(), other.getLinkedItems());
        }
    }

    @Test
    void failedBatchCleanupLeavesPreviouslyAssignedRowsUntouched() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:decimal_join_cleanup_" + System.nanoTime());
        final JoinInfo join = new JoinInfo(Owner.class, "decimal_owner", "items", false);
        final Owner owner = owner("12.50");
        final List<Item> before = List.of(new Item());
        owner.setItems(before);
        final IllegalStateException failure = new IllegalStateException("cleanup");

        try (PreparedQuery query = JdbcUtil.prepareQuery(ds, "SELECT 11 AS id, 12.500 AS owner_code, 1 AS category").onClose(() -> {
            throw failure;
        })) {
            assertSame(failure, assertThrows(IllegalStateException.class, () -> join.loadBatch(List.of(owner), query, ignored -> {
                throw new AssertionError("A failed batch must not issue another query");
            })));
            assertSame(before, owner.getItems());
        }
    }

    @Test
    void compositeGroupsMergeInIterationOrderAndKeepOwnersIndependent() {
        final JoinInfo join = new JoinInfo(Owner.class, "decimal_owner", "byCategory", false);
        final Owner owner = owner("120");
        final Owner same = owner("120.00");
        final Owner other = owner("120.01");
        final Item first = new Item();
        first.setId(1L);
        final Item second = new Item();
        second.setId(2L);
        final Map<Object, List<Object>> groups = new LinkedHashMap<>();
        groups.put(Tuple.of(new BigDecimal("120.0"), 1), List.of(first));
        groups.put(Tuple.of(new BigDecimal("120.000"), 1), List.of(second));
        groups.put(Tuple.of(new BigDecimal("120"), 2), List.of(new Item()));

        join.setJoinPropEntities(List.of(owner, same, other), groups);

        assertEquals(List.of(first, second), owner.getByCategory());
        assertEquals(owner.getByCategory(), same.getByCategory());
        assertNotSame(owner.getByCategory(), same.getByCategory());
        assertTrue(other.getByCategory().isEmpty());
    }

    @Test
    void mapAssociationKeepsOriginalOwnerKey() {
        final JoinInfo join = new JoinInfo(Owner.class, "decimal_owner", "byCode", false);
        final Owner owner = owner("120.00");
        final Item item = new Item();
        item.setOwnerCode(new BigDecimal("120.0"));

        join.setJoinPropEntities(List.of(owner), List.of(item));

        assertSame(item, owner.getByCode().get(new BigDecimal("120.00")));
        assertSame(owner.getCode(), owner.getByCode().keySet().iterator().next());
    }

    private static Owner owner(final String code) {
        final Owner owner = new Owner();
        owner.setCode(new BigDecimal(code));
        owner.setCategory(1);
        return owner;
    }

    public interface OwnerDao extends CrudDao<Owner, Long, OwnerDao>, CrudJoinEntityHelper<Owner, Long, OwnerDao> {
    }

    public interface ItemDao extends CrudDao<Item, Long, ItemDao> {
    }

    @Data
    @Table("decimal_owner")
    public static class Owner {
        @Id
        private Long id;
        private BigDecimal code;
        private Integer category;
        @JoinedBy("code=ownerCode")
        private List<Item> items;
        @JoinedBy({ "code=ownerCode", "category" })
        private List<Item> byCategory;
        @JoinedBy("code=ownerCode")
        private Map<BigDecimal, Item> byCode;
        @JoinedBy("code=DecimalOwnerLink.ownerCode, DecimalOwnerLink.itemId=id")
        private List<Item> linkedItems;
    }

    @Data
    @Table("decimal_item")
    public static class Item {
        @Id
        private Long id;
        private BigDecimal ownerCode;
        private Integer category;
    }
}

@Data
@Table("decimal_link")
class DecimalOwnerLink {
    private BigDecimal ownerCode;
    private Long itemId;
}
