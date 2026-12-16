package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.ReadOnly;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudJoinEntityHelper;

/**
 * The single-property collection forms of {@code loadJoinEntities} and {@code deleteJoinEntities} reject an invalid
 * element before they start any work: a {@code null} element, and (for the delete, which opens a transaction scope) an
 * element whose join key is {@code null} or default when the DAO does not allow that. Such an element was rejected only
 * when its chunk was bound: after the join entities of earlier chunks had been loaded into their owners, or inside the
 * delete's transaction scope, which marked the caller's transaction rollback-only for an argument error.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class DaoImplJoinEntityArgumentCheckTest extends TestBase {
    private static final ThreadLocal<Supplier<DataSource>> ROUTE = new ThreadLocal<>();

    private final JdbcDataSource dataSource = new JdbcDataSource();
    private Connection keeper;
    private OwnerDao ownerDao;
    private CheckedOwnerDao checkedOwnerDao;
    private LenientOwnerDao lenientOwnerDao;

    @BeforeAll
    void createDatabase() throws SQLException {
        dataSource.setURL("jdbc:h2:mem:dao_impl_join_entity_argument_check_" + System.nanoTime());
        keeper = dataSource.getConnection();

        try (Statement statement = keeper.createStatement()) {
            statement.execute("CREATE TABLE jac_owner (id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(64))");
            statement.execute("CREATE TABLE jac_item (id BIGINT AUTO_INCREMENT PRIMARY KEY, owner_id BIGINT, label VARCHAR(64))");
        }

        ownerDao = JdbcUtil.createDao(OwnerDao.class, dataSource);
        checkedOwnerDao = JdbcUtil.createDao(CheckedOwnerDao.class, dataSource);
        lenientOwnerDao = JdbcUtil.createDao(LenientOwnerDao.class, dataSource);
        JdbcUtil.createDao(ItemDao.class, dataSource);
    }

    @AfterAll
    void closeDatabase() throws SQLException {
        if (keeper != null) {
            try (Statement statement = keeper.createStatement()) {
                statement.execute("SHUTDOWN");
            } finally {
                keeper.close();
            }
        }
    }

    @BeforeEach
    void clearTables() throws SQLException {
        try (Statement statement = keeper.createStatement()) {
            statement.execute("TRUNCATE TABLE jac_owner RESTART IDENTITY");
            statement.execute("TRUNCATE TABLE jac_item RESTART IDENTITY");
        }
    }

    /** Inserts an owner with {@code itemCount} items. */
    private Owner seedOwner(final String name, final int itemCount) throws SQLException {
        final Owner owner = new Owner();
        owner.setName(name);
        owner.setId(ownerDao.insert(owner));

        try (Statement statement = keeper.createStatement()) {
            for (int i = 0; i < itemCount; i++) {
                statement.executeUpdate("INSERT INTO jac_item (owner_id, label) VALUES (" + owner.getId() + ", '" + name + "-" + i + "')");
            }
        }

        return owner;
    }

    private int itemCount() throws SQLException {
        return JdbcUtil.prepareQuery(keeper, "SELECT count(*) FROM jac_item").queryForInt().orElseThrow();
    }

    /**
     * Runs {@code call} inside a caller's transaction and expects it to be rejected as an argument error that leaves
     * the transaction usable: it stays ACTIVE and its commit succeeds.
     */
    private IllegalArgumentException assertRejectedWithoutMarkingTheTransaction(final Executable call) throws SQLException {
        final SqlTransaction tran = JdbcUtil.beginTransaction(dataSource);

        try {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call);

            assertEquals(SqlTransaction.Status.ACTIVE, tran.status(), "an argument error must not mark the caller's transaction rollback-only");
            tran.commit();

            return e;
        } finally {
            tran.rollbackIfNotCommitted();
        }
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void loadJoinEntitiesRoutingCannotReplaceARequestedOwner(final boolean cacheScope, final boolean batch) throws SQLException {
        final Owner requested = seedOwner("requested", 1);
        final Owner other = seedOwner("other", 1);
        final List<Owner> owners = new ArrayList<>(List.of(requested));
        if (batch) {
            owners.add(seedOwner("second", 1));
        }

        final RoutedOwnerDao dao = JdbcUtil.createDao(RoutedOwnerDao.class, dataSource);
        ROUTE.set(() -> {
            owners.set(0, other);
            return dataSource;
        });
        try (var ignored = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
            dao.loadJoinEntities(owners, "items", null);
            assertEquals(other, owners.getFirst());
            assertNull(other.getItems());
            assertEquals("requested-0", requested.getItems().getFirst().getLabel());
            if (batch) {
                assertEquals("second-0", owners.getLast().getItems().getFirst().getLabel());
            }
        } finally {
            ROUTE.remove();
        }
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void loadJoinEntitiesRoutingCannotWidenAProjection(final boolean cacheScope, final boolean batch) throws SQLException {
        final Owner requested = seedOwner("requested", 1);
        final List<String> columns = new ArrayList<>(List.of("id"));
        final RoutedOwnerDao dao = JdbcUtil.createDao(RoutedOwnerDao.class, dataSource);
        ROUTE.set(() -> {
            columns.clear();
            return dataSource;
        });
        try (var ignored = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
            if (batch) {
                dao.loadJoinEntities(List.of(requested, seedOwner("second", 1)), "items", columns);
            } else {
                dao.loadJoinEntities(requested, "items", columns);
            }
            assertTrue(columns.isEmpty());
            final Item item = requested.getItems().getFirst();
            assertNotNull(item.getId());
            assertEquals(requested.getId(), item.getOwnerId());
            assertNull(item.getLabel(), "Clearing the original list must not select an additional column");
        } finally {
            ROUTE.remove();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void batchGetRoutingCannotReplaceIdsOrChangeTheProjectionAndJoins(final boolean cacheScope) throws SQLException {
        final Owner requested = seedOwner("requested", 1);
        final Owner other = seedOwner("other", 1);
        final List<Long> ids = new ArrayList<>(List.of(requested.getId()));
        final List<String> columns = new ArrayList<>(List.of("id"));
        final List<Class<?>> joins = new ArrayList<>(List.of(Item.class));
        final RoutedOwnerDao dao = JdbcUtil.createDao(RoutedOwnerDao.class, dataSource);
        ROUTE.set(() -> {
            ids.set(0, other.getId());
            columns.clear();
            joins.clear();
            return dataSource;
        });
        try (var ignored = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
            final Owner loaded = dao.batchGet(ids, columns, joins).getFirst();
            assertEquals(other.getId(), ids.getFirst());
            assertEquals(requested.getId(), loaded.getId());
            assertNull(loaded.getName());
            assertEquals("requested-0", loaded.getItems().getFirst().getLabel());
        } finally {
            ROUTE.remove();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void cacheScopeRoutingCannotDropJoinLoadProperties(final boolean ifAbsent) throws SQLException {
        final Owner owner = seedOwner("requested", 1);
        final List<String> names = new ArrayList<>(List.of("items"));
        final RoutedOwnerDao dao = JdbcUtil.createDao(RoutedOwnerDao.class, dataSource);
        ROUTE.set(() -> {
            names.clear();
            return dataSource;
        });
        try (var ignored = JdbcUtil.openDaoCacheScope()) {
            if (ifAbsent) {
                dao.loadJoinEntitiesIfAbsent(owner, names);
            } else {
                dao.loadJoinEntities(owner, names);
            }
            assertTrue(names.isEmpty());
            assertEquals("requested-0", owner.getItems().getFirst().getLabel());
        } finally {
            ROUTE.remove();
        }
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void deleteJoinEntitiesRoutingCannotReplaceARequestedOwner(final boolean cacheScope, final boolean batch) throws SQLException {
        final Owner requested = seedOwner("requested", 1);
        final Owner other = seedOwner("other", 1);
        final List<Owner> owners = new ArrayList<>(List.of(requested));
        if (batch) {
            owners.add(seedOwner("second", 1));
        }

        final RoutedOwnerDao dao = JdbcUtil.createDao(RoutedOwnerDao.class, dataSource);
        ROUTE.set(() -> {
            owners.set(0, other);
            return dataSource;
        });
        try (var ignored = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
            assertEquals(batch ? 2 : 1, dao.deleteJoinEntities(owners, "items"));
            assertEquals(other, owners.getFirst());
            assertEquals(other.getId(), JdbcUtil.prepareQuery(keeper, "SELECT owner_id FROM jac_item").queryForLong().orElseThrow());
        } finally {
            ROUTE.remove();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void cacheScopeRoutingCannotDropJoinDeleteProperties(final boolean collection) throws SQLException {
        final Owner owner = seedOwner("requested", 1);
        final List<String> names = new ArrayList<>(List.of("items"));
        final RoutedOwnerDao dao = JdbcUtil.createDao(RoutedOwnerDao.class, dataSource);
        ROUTE.set(() -> {
            names.clear();
            return dataSource;
        });
        try (var ignored = JdbcUtil.openDaoCacheScope()) {
            assertEquals(1, collection ? dao.deleteJoinEntities(List.of(owner), names) : dao.deleteJoinEntities(owner, names));
            assertTrue(names.isEmpty());
            assertEquals(0, itemCount());
        } finally {
            ROUTE.remove();
        }
    }

    @Test
    void deleteJoinEntitiesWithANullElement_isRejectedBeforeTheTransactionScope() throws SQLException {
        final Owner seeded = seedOwner("a", 2);
        final List<Owner> withNull = Arrays.asList(seeded, null);

        final IllegalArgumentException unchecked = assertRejectedWithoutMarkingTheTransaction(() -> ownerDao.deleteJoinEntities(withNull, "items"));
        assertTrue(unchecked.getMessage().contains("entity"), unchecked.getMessage());
        assertEquals(2, itemCount(), "no item may be deleted");

        final IllegalArgumentException checked = assertRejectedWithoutMarkingTheTransaction(() -> checkedOwnerDao.deleteJoinEntities(withNull, "items"));
        assertTrue(checked.getMessage().contains("entity"), checked.getMessage());
        assertEquals(2, itemCount(), "no item may be deleted");

        // The valid call still deletes, inside and outside a transaction.
        assertEquals(2, ownerDao.deleteJoinEntities(Arrays.asList(seeded, seedOwner("b", 0)), "items"));
        assertEquals(0, itemCount());
    }

    // A null (or default) join key is a documented argument error unless the DAO allows it. The collection delete binds
    // the keys inside its transaction scope, so the rejection there marked the caller's transaction rollback-only; the
    // single-entity form never did.
    @Test
    void deleteJoinEntitiesWithADisallowedNullJoinKey_isRejectedBeforeTheTransactionScope() throws SQLException {
        final Owner seeded = seedOwner("a", 2);
        final Owner withoutId = new Owner();
        withoutId.setName("no id");
        final List<Owner> withNullKey = Arrays.asList(seeded, withoutId);

        final IllegalArgumentException unchecked = assertRejectedWithoutMarkingTheTransaction(() -> ownerDao.deleteJoinEntities(withNullKey, "items"));
        assertTrue(unchecked.getMessage().contains("The join property value can't be null or default for property: id"), unchecked.getMessage());
        assertEquals(2, itemCount(), "no item may be deleted");

        final IllegalArgumentException checked = assertRejectedWithoutMarkingTheTransaction(() -> checkedOwnerDao.deleteJoinEntities(withNullKey, "items"));
        assertEquals(unchecked.getMessage(), checked.getMessage());
        assertEquals(2, itemCount(), "no item may be deleted");

        // The same message as the single-entity form, which is rejected while its DELETE is bound.
        final IllegalArgumentException single = assertRejectedWithoutMarkingTheTransaction(() -> ownerDao.deleteJoinEntities(withoutId, "items"));
        assertEquals(single.getMessage(), unchecked.getMessage());

        // A collection of one element opens no scope; it is rejected the same way.
        final IllegalArgumentException one = assertRejectedWithoutMarkingTheTransaction(() -> ownerDao.deleteJoinEntities(Arrays.asList(withoutId), "items"));
        assertEquals(single.getMessage(), one.getMessage());
        assertEquals(2, itemCount());
    }

    // With @DaoConfig(allowNullOrDefaultJoinKeys = true) a null join key is no error: it is bound as it is and matches no row.
    @Test
    void deleteJoinEntitiesWithAnAllowedNullJoinKey_stillRuns() throws SQLException {
        final Owner seeded = seedOwner("a", 2);
        final Owner withoutId = new Owner();
        final SqlTransaction tran = JdbcUtil.beginTransaction(dataSource);

        try {
            assertEquals(2, lenientOwnerDao.deleteJoinEntities(Arrays.asList(seeded, withoutId), "items"));
            assertEquals(SqlTransaction.Status.ACTIVE, tran.status());
            tran.commit();
        } finally {
            tran.rollbackIfNotCommitted();
        }

        assertEquals(0, itemCount());
    }

    @Test
    void loadJoinEntitiesWithANullElementInALaterChunk_loadsNothing() throws SQLException {
        final List<Owner> owners = new ArrayList<>();

        for (int i = 0; i < JdbcUtil.DEFAULT_BATCH_SIZE + 5; i++) {
            owners.add(seedOwner("o" + i, i == 0 ? 2 : 0));
        }

        final List<Owner> withLateNull = new ArrayList<>(owners);
        withLateNull.set(JdbcUtil.DEFAULT_BATCH_SIZE + 2, null);

        final IllegalArgumentException unchecked = assertThrows(IllegalArgumentException.class, () -> ownerDao.loadJoinEntities(withLateNull, "items"));
        assertTrue(unchecked.getMessage().contains("entity"), unchecked.getMessage());
        assertNull(owners.get(0).getItems(), "the first chunk must not be loaded before the null element of the second one is rejected");

        final IllegalArgumentException checked = assertThrows(IllegalArgumentException.class, () -> checkedOwnerDao.loadJoinEntities(withLateNull, "items"));
        assertTrue(checked.getMessage().contains("entity"), checked.getMessage());
        assertNull(owners.get(0).getItems());

        // Without the null element every chunk is loaded.
        ownerDao.loadJoinEntities(owners, "items");
        assertNotNull(owners.get(0).getItems());
        assertEquals(2, owners.get(0).getItems().size());
        assertEquals(0, owners.get(JdbcUtil.DEFAULT_BATCH_SIZE + 2).getItems().size());
    }

    public interface OwnerDao extends UncheckedCrudDao<Owner, Long, OwnerDao>, UncheckedCrudJoinEntityHelper<Owner, Long, OwnerDao> {
    }

    public interface CheckedOwnerDao extends CrudDao<Owner, Long, CheckedOwnerDao>, CrudJoinEntityHelper<Owner, Long, CheckedOwnerDao> {
    }

    public interface RoutedOwnerDao extends CrudDao<Owner, Long, RoutedOwnerDao>, CrudJoinEntityHelper<Owner, Long, RoutedOwnerDao> {
        @Override
        default DataSource dataSource() {
            return ROUTE.get().get();
        }
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    public interface LenientOwnerDao extends UncheckedCrudDao<Owner, Long, LenientOwnerDao>, UncheckedCrudJoinEntityHelper<Owner, Long, LenientOwnerDao> {
    }

    public interface ItemDao extends UncheckedCrudDao<Item, Long, ItemDao> {
    }

    @Table("jac_owner")
    public static class Owner {
        @Id
        @ReadOnly
        private Long id;
        private String name;
        @JoinedBy("id=Item.ownerId")
        private List<Item> items;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public List<Item> getItems() {
            return items;
        }

        public void setItems(final List<Item> items) {
            this.items = items;
        }
    }

    @Table("jac_item")
    public static class Item {
        @Id
        @ReadOnly
        private Long id;
        private Long ownerId;
        private String label;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Long getOwnerId() {
            return ownerId;
        }

        public void setOwnerId(final Long ownerId) {
            this.ownerId = ownerId;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }
}
