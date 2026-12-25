package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.ReadOnly;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.ReadOnlyCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.UncheckedReadOnlyCrudDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.EnumType;
import com.landawn.abacus.util.Tuple;

import lombok.Data;

/**
 * Cross-component contract tests for key matching and join-key consistency across {@link JoinInfo},
 * {@link DaoImpl}, and CRUD / join-helper DAOs:
 * <ul>
 *   <li>content-based matching of array-typed ({@code byte[]}) primary and join keys in {@code batchUpsert},
 *       {@code batchRefresh}, {@code batchGet}, {@code count}, and single/batch/multi-column/many-to-many join loads;</li>
 *   <li>null and composite-null join key rejection and fail-fast validation before partial mutations or task submission;</li>
 *   <li>consistent binding of record-based composite IDs across single-key and batch lookups/counts.</li>
 * </ul>
 */
public class JoinAndKeyMatchingContractTest extends TestBase {

    public interface BinKeyOwnerDao
            extends UncheckedCrudDao<BinKeyOwner, byte[], BinKeyOwnerDao>, UncheckedCrudJoinEntityHelper<BinKeyOwner, byte[], BinKeyOwnerDao> {
    }

    public interface BinKeyPetDao extends UncheckedCrudDao<BinKeyPet, Long, BinKeyPetDao> {
    }

    public interface BinKeyClubDao extends UncheckedCrudDao<BinKeyClub, Long, BinKeyClubDao> {
    }

    public interface JoinOwnerDao extends UncheckedCrudDao<JoinOwner, Long, JoinOwnerDao>, UncheckedCrudJoinEntityHelper<JoinOwner, Long, JoinOwnerDao> {
    }

    public interface CheckedJoinOwnerDao extends CrudDao<JoinOwner, Long, CheckedJoinOwnerDao>, CrudJoinEntityHelper<JoinOwner, Long, CheckedJoinOwnerDao> {
    }

    public interface JoinItemDao extends UncheckedCrudDao<JoinItem, Long, JoinItemDao> {
    }

    @Data
    @Table("join_owner")
    public static class JoinOwner {
        @Id
        private Long id;
        private Integer category;
        @JoinedBy("id=ownerId")
        private List<JoinItem> items;
        @JoinedBy({ "id=ownerId", "category" })
        private List<JoinItem> byCategory;
    }

    @Data
    @Table("join_item")
    public static class JoinItem {
        @Id
        private Long id;
        private Long ownerId;
        private Integer category;
    }

    @Data
    @Table("priority_row")
    public static class PriorityRow {
        @Id
        private Long tenantId;
        @Id
        private Integer priority;
        private String name;
    }

    public enum Priority {
        LOW, MEDIUM, HIGH
    }

    // Only the ID class knows how to encode the enum. The entity sees the stored integer directly.
    public record PriorityId(Long tenantId, @Type(enumerated = EnumType.ORDINAL) Priority priority) {
    }

    interface PriorityDao extends ReadOnlyCrudDao<PriorityRow, PriorityId, PriorityDao> {
    }

    interface UncheckedPriorityDao extends UncheckedReadOnlyCrudDao<PriorityRow, PriorityId, UncheckedPriorityDao> {
    }

    // ---- Binary (byte[]) key content matching ----

    @Nested
    @Tag("integration")
    @TestInstance(Lifecycle.PER_CLASS)
    class BinaryKeyMatchingTests {

        private DataSource ds;
        private BinKeyOwnerDao ownerDao;
        private BinKeyPetDao petDao;

        @BeforeAll
        void initDb() throws SQLException {
            ds = JdbcUtil.createHikariDataSource("jdbc:h2:mem:binary_key_matching;DB_CLOSE_DELAY=-1", "sa", "");

            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE bin_key_owner (id VARBINARY(16) PRIMARY KEY, name VARCHAR(32))");
                st.execute("CREATE TABLE bin_key_pet (id BIGINT AUTO_INCREMENT PRIMARY KEY, owner_id VARBINARY(16), name VARCHAR(32))");
                st.execute("CREATE TABLE bin_key_club (id BIGINT PRIMARY KEY, name VARCHAR(32))");
                st.execute("CREATE TABLE bin_key_owner_club (owner_id VARBINARY(16), club_id BIGINT)");
            }

            ownerDao = JdbcUtil.createDao(BinKeyOwnerDao.class, ds);
            petDao = JdbcUtil.createDao(BinKeyPetDao.class, ds);
            JdbcUtil.createDao(BinKeyClubDao.class, ds);
        }

        @AfterAll
        void closeDb() {
            ((com.zaxxer.hikari.HikariDataSource) ds).close();
        }

        @BeforeEach
        void cleanTables() throws SQLException {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("TRUNCATE TABLE bin_key_owner");
                st.execute("TRUNCATE TABLE bin_key_pet");
                st.execute("TRUNCATE TABLE bin_key_club");
                st.execute("TRUNCATE TABLE bin_key_owner_club");
            }
        }

        // Every call builds a new array instance, as a row read from the database or a caller-built key would.
        private static byte[] key(final int... bytes) {
            final byte[] result = new byte[bytes.length];

            for (int i = 0; i < bytes.length; i++) {
                result[i] = (byte) bytes[i];
            }

            return result;
        }

        private static BinKeyOwner owner(final byte[] id, final String name) {
            final BinKeyOwner owner = new BinKeyOwner();
            owner.setId(id);
            owner.setName(name);
            return owner;
        }

        private static BinKeyPet pet(final String name) {
            final BinKeyPet pet = new BinKeyPet();
            pet.setName(name);
            return pet;
        }

        private BinKeyPet insertPet(final byte[] ownerId, final String name) {
            final BinKeyPet pet = pet(name);
            pet.setOwnerId(ownerId);
            pet.setId(petDao.insert(pet));
            return pet;
        }

        private List<String> ownerNames() {
            return ownerDao.list(Filters.alwaysTrue()).stream().map(BinKeyOwner::getName).sorted().toList();
        }

        @Test
        void batchUpsertUpdatesExistingRowsMatchedByBinaryId() {
            ownerDao.insert(owner(key(1, 2, 3), "original"));

            final List<BinKeyOwner> saved = ownerDao.batchUpsert(List.of(owner(key(1, 2, 3), "updated"), owner(key(9), "inserted")));

            assertEquals(List.of("updated", "inserted"), saved.stream().map(BinKeyOwner::getName).toList());
            assertEquals(List.of("inserted", "updated"), ownerNames());
        }

        @Test
        void batchUpsertMatchesANonUniqueBinaryColumnInsteadOfInsertingADuplicate() {
            final BinKeyPet existing = insertPet(key(7, 7), "rex");
            final BinKeyPet incoming = new BinKeyPet();
            incoming.setOwnerId(key(7, 7));
            incoming.setName("max");

            final List<BinKeyPet> saved = petDao.batchUpsert(List.of(incoming), List.of("ownerId"));

            assertEquals(existing.getId(), saved.get(0).getId());
            assertEquals(1, petDao.count(Filters.alwaysTrue()));
            assertEquals("max", petDao.getOrNull(existing.getId()).getName());
        }

        // Two content-equal keys that fell into different lookup batches must be looked up once: otherwise the same row is
        // loaded twice and the duplicate check reports two rows for one key. A Long key is de-duplicated and both entities
        // update the one row; a binary key must behave the same.
        @Test
        void batchUpsertTreatsContentEqualBinaryKeysInDifferentLookupBatchesAsOneKey() {
            final BinKeyPet existing = insertPet(key(7, 7), "rex");
            final BinKeyPet first = new BinKeyPet();
            first.setOwnerId(key(7, 7));
            first.setName("max");
            final BinKeyPet second = new BinKeyPet();
            second.setOwnerId(key(7, 7));
            second.setName("bella");

            final List<BinKeyPet> saved = petDao.batchUpsert(List.of(first, second), List.of("ownerId"), 1);

            assertEquals(2, saved.size());
            assertEquals(existing.getId(), saved.get(0).getId());
            assertEquals(existing.getId(), saved.get(1).getId());
            assertEquals(1, petDao.count(Filters.alwaysTrue()));
            assertEquals("bella", petDao.getOrNull(existing.getId()).getName());
        }

        // Content matching also restores the documented check that one key must not match two existing rows.
        @Test
        void batchUpsertRejectsTwoExistingRowsSharingOneBinaryKey() {
            insertPet(key(8), "first");
            insertPet(key(8), "second");
            final BinKeyPet incoming = new BinKeyPet();
            incoming.setOwnerId(key(8));
            incoming.setName("third");

            assertThrows(IllegalStateException.class, () -> petDao.batchUpsert(List.of(incoming), List.of("ownerId")));
            assertEquals(2, petDao.count(Filters.alwaysTrue()));
        }

        @Test
        void batchRefreshMatchesLoadedRowsByBinaryIdContent() {
            ownerDao.insert(owner(key(1, 2, 3), "fresh"));
            final BinKeyOwner stale = owner(key(1, 2, 3), "stale");
            final BinKeyOwner staleCopy = owner(key(1, 2, 3), "stale copy");
            final BinKeyOwner missing = owner(key(5), "missing");

            final int refreshed = ownerDao.batchRefresh(List.of(stale, staleCopy, missing), List.of("name"));

            assertEquals(2, refreshed);
            assertEquals("fresh", stale.getName());
            assertEquals("fresh", staleCopy.getName());
            assertEquals("missing", missing.getName());
        }

        // A Set of binary ids collected from separate rows holds content-equal ids as separate instances. batchGet copied a Set
        // as is, so such a duplicate that fell into another query chunk returned the same row twice.
        @Test
        void batchGetTreatsContentEqualBinaryIdsInASetAsOneId() {
            ownerDao.batchInsert(List.of(owner(key(1, 2, 3), "a"), owner(key(9), "b")));
            final Set<byte[]> ids = new LinkedHashSet<>(List.of(key(1, 2, 3), key(9), key(1, 2, 3)));

            assertEquals(List.of("a", "b"), ownerDao.batchGet(ids, 2).stream().map(BinKeyOwner::getName).sorted().toList());
            assertEquals(2, ownerDao.count(ids));
        }

        // More than one source entity takes the batch path, which groups the loaded pets by their join key.
        @Test
        void batchJoinLoadMatchesBinaryJoinKeys() {
            ownerDao.batchInsert(List.of(owner(key(1), "a"), owner(key(2), "b"), owner(key(3), "c")));
            insertPet(key(1), "a1");
            insertPet(key(1), "a2");
            insertPet(key(2), "b1");

            final List<BinKeyOwner> owners = new ArrayList<>(ownerDao.list(Filters.alwaysTrue()));
            owners.sort(Comparator.comparing(BinKeyOwner::getName));
            ownerDao.loadJoinEntities(owners, "pets");

            assertEquals(List.of("a1", "a2"), owners.get(0).getPets().stream().map(BinKeyPet::getName).sorted().toList());
            assertEquals(List.of("b1"), owners.get(1).getPets().stream().map(BinKeyPet::getName).toList());
            assertTrue(owners.get(2).getPets().isEmpty());

            // The single-entity path must agree with the batch path.
            final BinKeyOwner single = owner(key(1), "a");
            ownerDao.loadJoinEntities(single, "pets");
            assertEquals(2, single.getPets().size());
        }

        // Many-to-many batch loading groups the joined rows by the intermediate table's key column.
        @Test
        void batchManyToManyJoinLoadMatchesBinaryJoinKeys() throws SQLException {
            ownerDao.batchInsert(List.of(owner(key(1), "a"), owner(key(2), "b"), owner(key(3), "c")));

            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("INSERT INTO bin_key_club VALUES (10, 'chess'), (20, 'go')");
                st.execute("INSERT INTO bin_key_owner_club VALUES (X'01', 10), (X'01', 20), (X'02', 20)");
            }

            final List<BinKeyOwner> owners = List.of(owner(key(1), "a"), owner(key(2), "b"), owner(key(3), "c"));
            ownerDao.loadJoinEntities(owners, "clubs");

            assertEquals(List.of("chess", "go"), owners.get(0).getClubs().stream().map(BinKeyClub::getName).sorted().toList());
            assertEquals(List.of("go"), owners.get(1).getClubs().stream().map(BinKeyClub::getName).toList());
            assertTrue(owners.get(2).getClubs().isEmpty());
        }

        // Multi-column join keys are Tuples (2-3 columns) or Lists (4+ columns); an array component made them identity-keyed too.
        @Test
        void multiColumnJoinKeysWithABinaryComponentMatchByContent() {
            final JoinInfo twoColumns = new JoinInfo(BinKeyTwoColumnParent.class, "bin_key_two_column_parent", "children", false);
            final BinKeyTwoColumnParent first = new BinKeyTwoColumnParent(key(1), 1);
            final BinKeyTwoColumnParent second = new BinKeyTwoColumnParent(key(1), 2);

            twoColumns.setJoinPropEntities(List.of(first, second), List.of(new BinKeyTwoColumnChild(key(1), 1, "x"), new BinKeyTwoColumnChild(key(1), 1, "y"),
                    new BinKeyTwoColumnChild(key(2), 2, "other tenant")));

            assertEquals(List.of("x", "y"), first.getChildren().stream().map(BinKeyTwoColumnChild::getName).toList());
            assertTrue(second.getChildren().isEmpty());

            final JoinInfo fourColumns = new JoinInfo(BinKeyFourColumnParent.class, "bin_key_four_column_parent", "children", false);
            final BinKeyFourColumnParent parent = new BinKeyFourColumnParent(key(4), 1, 2, 3);
            final BinKeyFourColumnParent unmatched = new BinKeyFourColumnParent(key(4), 1, 2, 9);

            fourColumns.setJoinPropEntities(List.of(parent, unmatched),
                    List.of(new BinKeyFourColumnChild(key(4), 1, 2, 3, "match"), new BinKeyFourColumnChild(key(5), 1, 2, 3, "other")));

            assertEquals(List.of("match"), parent.getChildren().stream().map(BinKeyFourColumnChild::getName).toList());
            assertTrue(unmatched.getChildren().isEmpty());
        }

        // Pre-grouped raw keys with equal content (one group per row) are merged in the map's iteration order.
        @Test
        void preGroupedBinaryKeysAreMergedInMapOrder() {
            final JoinInfo joinInfo = new JoinInfo(BinKeyOwner.class, "bin_key_owner", "pets", false);
            final Map<Object, List<Object>> grouped = new LinkedHashMap<>();
            grouped.put(key(1), List.<Object> of(pet("first")));
            grouped.put(key(2), List.<Object> of(pet("other owner")));
            grouped.put(key(1), List.<Object> of(pet("second")));
            grouped.put(key(1), null);
            final BinKeyOwner owner = owner(key(1), "owner");

            joinInfo.setJoinPropEntities(List.of(owner), grouped);

            assertEquals(List.of("first", "second"), owner.getPets().stream().map(BinKeyPet::getName).toList());
        }

        // A pet whose binary owner id is null (an unassigned row of the nullable foreign key) matches no owner.
        @Test
        void nullBinaryJoinKeyMatchesNoSourceEntity() {
            final JoinInfo joinInfo = new JoinInfo(BinKeyOwner.class, "bin_key_owner", "pets", false);
            final BinKeyPet unassigned = pet("unassigned");
            final BinKeyPet assigned = pet("assigned");
            assigned.setOwnerId(key(1));
            final BinKeyOwner owner = owner(key(1), "owner");

            joinInfo.setJoinPropEntities(List.of(owner), List.of(unassigned, assigned));

            assertEquals(List.of("assigned"), owner.getPets().stream().map(BinKeyPet::getName).toList());
        }

        // A single-valued join property receives its match by content, and null when nothing matches.
        @Test
        void singleValuedJoinPropertyIsMatchedAndUnmatchedIsNull() {
            final JoinInfo joinInfo = new JoinInfo(BinKeyTwoColumnParent.class, "bin_key_two_column_parent", "firstChild", false);
            final BinKeyTwoColumnParent matched = new BinKeyTwoColumnParent(key(3), 3);
            final BinKeyTwoColumnParent unmatched = new BinKeyTwoColumnParent(key(3), 4);

            joinInfo.setJoinPropEntities(List.of(matched, unmatched), List.of(new BinKeyTwoColumnChild(key(3), 3, "only")));

            assertEquals("only", matched.getFirstChild().getName());
            assertNull(unmatched.getFirstChild());
        }
    }

    // ---- Join key validation & null-key consistency ----

    @Nested
    class JoinKeyConsistencyTests {

        @Test
        void nullJoinKeyDoesNotProbeImmutableMapOrMatchNullGroup() {
            final JoinInfo info = new JoinInfo(JoinOwner.class, "join_owner", "items", true);
            final JoinOwner owner = new JoinOwner();
            owner.setItems(List.of(new JoinItem()));
            info.setJoinPropEntities(List.of(owner), Map.of());
            assertTrue(owner.getItems().isEmpty());

            final Map<Object, List<Object>> grouped = new HashMap<>();
            grouped.put(null, List.of(new JoinItem()));
            info.setJoinPropEntities(List.of(owner), grouped);
            assertTrue(owner.getItems().isEmpty());
        }

        @Test
        void compositeNullComponentDoesNotMatchEvenWhenGroupedKeysCompareEqual() {
            final JoinInfo info = new JoinInfo(JoinOwner.class, "join_owner", "byCategory", true);
            final JoinOwner owner = new JoinOwner();
            owner.setId(3L);
            final JoinItem item = new JoinItem();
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
                final JoinOwnerDao dao = JdbcUtil.createDao(JoinOwnerDao.class, ds);
                final CheckedJoinOwnerDao checked = JdbcUtil.createDao(CheckedJoinOwnerDao.class, ds);
                JdbcUtil.createDao(JoinItemDao.class, ds);
                final List<JoinOwner> owners = new ArrayList<>();

                for (long i = 1; i <= JdbcUtil.DEFAULT_BATCH_SIZE; i++) {
                    final JoinOwner owner = new JoinOwner();
                    owner.setId(i);
                    owners.add(owner);
                }

                owners.add(new JoinOwner());
                final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(owners, "items"));
                assertTrue(error.getMessage().contains("join property value"), error.getMessage());
                assertNull(owners.get(0).getItems());

                // The first property uses only the id. The second also needs category, which is missing.
                final JoinOwner first = owners.get(0);
                final List<String> names = List.of("items", "byCategory");
                assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(first, names));
                assertThrows(IllegalArgumentException.class, () -> checked.loadJoinEntities(List.of(first), names));
                assertThrows(IllegalArgumentException.class, () -> checked.loadJoinEntities(first, JoinItem.class));
                assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(List.of(first), JoinItem.class));
                assertNull(first.getItems());
                assertNull(first.getByCategory());
            }
        }

        @Test
        void conditionalLoadChecksAllMissingKeysBeforeLoadingOrSubmittingTasks() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:missing_join_key_" + System.nanoTime());

            try (Connection connection = ds.getConnection();
                 Statement stmt = connection.createStatement()) {
                stmt.execute("CREATE TABLE join_item (id BIGINT PRIMARY KEY, owner_id BIGINT, category INT)");
                final JoinOwnerDao dao = JdbcUtil.createDao(JoinOwnerDao.class, ds);
                final CheckedJoinOwnerDao checked = JdbcUtil.createDao(CheckedJoinOwnerDao.class, ds);
                JdbcUtil.createDao(JoinItemDao.class, ds);
                final JoinOwner valid = new JoinOwner();
                valid.setId(1L);
                valid.setCategory(2);
                final JoinOwner missing = new JoinOwner();
                missing.setId(2L);
                final List<JoinOwner> owners = List.of(valid, missing);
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
                assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(missing, JoinItem.class));
                assertThrows(IllegalArgumentException.class, () -> checked.loadJoinEntitiesIfAbsent(owners, JoinItem.class));
                assertNull(missing.getItems());
                assertNull(valid.getByCategory());

                // Once byCategory is present on this owner, its missing category key does not participate.
                missing.setByCategory(List.of(new JoinItem()));
                checked.loadJoinEntitiesIfAbsent(owners, names);
                assertTrue(valid.getByCategory().isEmpty());
                assertTrue(missing.getItems().isEmpty());
                assertEquals(1, missing.getByCategory().size());
            }
        }
    }

    // ---- Composite ID binding consistency ----

    @Nested
    @Tag("integration")
    class CompositeIdBindingConsistencyTests {

        @Test
        void batchReadAndCountBindRecordComponentsLikeSingleKeyLookups() throws SQLException {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:composite_id_binding_" + UUID.randomUUID());

            try (Connection connection = source.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE priority_row (tenant_id BIGINT, priority INT, name VARCHAR(24), PRIMARY KEY (tenant_id, priority))");
                statement.executeUpdate("INSERT INTO priority_row VALUES (1, 0, 'low'), (1, 2, 'high'), (2, 1, 'other')");

                final PriorityDao checked = JdbcUtil.createDao(PriorityDao.class, source);
                final UncheckedPriorityDao unchecked = JdbcUtil.createDao(UncheckedPriorityDao.class, source);
                final PriorityId key = new PriorityId(1L, Priority.HIGH);
                final List<PriorityId> ids = List.of(key, new PriorityId(1L, Priority.MEDIUM), key);

                final PriorityRow expected = checked.getOrNull(key);
                assertEquals("high", expected.getName());
                assertTrue(unchecked.exists(key));
                assertAll(() -> assertEquals(List.of(expected), checked.batchGet(ids, 1)), () -> assertEquals(1, checked.count(ids)),
                        () -> assertEquals(List.of(expected), unchecked.batchGet(ids)), () -> assertEquals(1, unchecked.count(ids)));
            }
        }
    }
}

// The intermediate entity of a many-to-many join must be a top-level class in the entity's package, so the fixtures
// are package-level classes (as in JoinInfoTest).
final class BinKeyOwner {
    @Id
    private byte[] id;
    private String name;

    @JoinedBy("id=BinKeyPet.ownerId")
    private List<BinKeyPet> pets;

    @JoinedBy("id = BinKeyOwnerClub.ownerId, BinKeyOwnerClub.clubId = id")
    private List<BinKeyClub> clubs;

    public byte[] getId() {
        return id;
    }

    public void setId(final byte[] id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(final String name) {
        this.name = name;
    }

    public List<BinKeyPet> getPets() {
        return pets;
    }

    public void setPets(final List<BinKeyPet> pets) {
        this.pets = pets;
    }

    public List<BinKeyClub> getClubs() {
        return clubs;
    }

    public void setClubs(final List<BinKeyClub> clubs) {
        this.clubs = clubs;
    }
}

final class BinKeyPet {
    @Id
    @ReadOnly
    private Long id;
    private byte[] ownerId;
    private String name;

    public Long getId() {
        return id;
    }

    public void setId(final Long id) {
        this.id = id;
    }

    public byte[] getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(final byte[] ownerId) {
        this.ownerId = ownerId;
    }

    public String getName() {
        return name;
    }

    public void setName(final String name) {
        this.name = name;
    }
}

final class BinKeyClub {
    @Id
    private Long id;
    private String name;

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
}

final class BinKeyOwnerClub {
    private byte[] ownerId;
    private long clubId;

    public byte[] getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(final byte[] ownerId) {
        this.ownerId = ownerId;
    }

    public long getClubId() {
        return clubId;
    }

    public void setClubId(final long clubId) {
        this.clubId = clubId;
    }
}

final class BinKeyTwoColumnParent {
    private byte[] tenant;
    private int code;

    @JoinedBy("tenant=BinKeyTwoColumnChild.tenant, code=BinKeyTwoColumnChild.code")
    private List<BinKeyTwoColumnChild> children;

    @JoinedBy("tenant=BinKeyTwoColumnChild.tenant, code=BinKeyTwoColumnChild.code")
    private BinKeyTwoColumnChild firstChild;

    public BinKeyTwoColumnParent() {
    }

    BinKeyTwoColumnParent(final byte[] tenant, final int code) {
        this.tenant = tenant;
        this.code = code;
    }

    public byte[] getTenant() {
        return tenant;
    }

    public void setTenant(final byte[] tenant) {
        this.tenant = tenant;
    }

    public int getCode() {
        return code;
    }

    public void setCode(final int code) {
        this.code = code;
    }

    public List<BinKeyTwoColumnChild> getChildren() {
        return children;
    }

    public void setChildren(final List<BinKeyTwoColumnChild> children) {
        this.children = children;
    }

    public BinKeyTwoColumnChild getFirstChild() {
        return firstChild;
    }

    public void setFirstChild(final BinKeyTwoColumnChild firstChild) {
        this.firstChild = firstChild;
    }
}

final class BinKeyTwoColumnChild {
    private byte[] tenant;
    private int code;
    private String name;

    public BinKeyTwoColumnChild() {
    }

    BinKeyTwoColumnChild(final byte[] tenant, final int code, final String name) {
        this.tenant = tenant;
        this.code = code;
        this.name = name;
    }

    public byte[] getTenant() {
        return tenant;
    }

    public void setTenant(final byte[] tenant) {
        this.tenant = tenant;
    }

    public int getCode() {
        return code;
    }

    public void setCode(final int code) {
        this.code = code;
    }

    public String getName() {
        return name;
    }

    public void setName(final String name) {
        this.name = name;
    }
}

final class BinKeyFourColumnParent {
    private byte[] a;
    private int b;
    private int c;
    private int d;

    @JoinedBy("a=BinKeyFourColumnChild.a, b=BinKeyFourColumnChild.b, c=BinKeyFourColumnChild.c, d=BinKeyFourColumnChild.d")
    private List<BinKeyFourColumnChild> children;

    public BinKeyFourColumnParent() {
    }

    BinKeyFourColumnParent(final byte[] a, final int b, final int c, final int d) {
        this.a = a;
        this.b = b;
        this.c = c;
        this.d = d;
    }

    public byte[] getA() {
        return a;
    }

    public void setA(final byte[] a) {
        this.a = a;
    }

    public int getB() {
        return b;
    }

    public void setB(final int b) {
        this.b = b;
    }

    public int getC() {
        return c;
    }

    public void setC(final int c) {
        this.c = c;
    }

    public int getD() {
        return d;
    }

    public void setD(final int d) {
        this.d = d;
    }

    public List<BinKeyFourColumnChild> getChildren() {
        return children;
    }

    public void setChildren(final List<BinKeyFourColumnChild> children) {
        this.children = children;
    }
}

final class BinKeyFourColumnChild {
    private byte[] a;
    private int b;
    private int c;
    private int d;
    private String name;

    public BinKeyFourColumnChild() {
    }

    BinKeyFourColumnChild(final byte[] a, final int b, final int c, final int d, final String name) {
        this.a = a;
        this.b = b;
        this.c = c;
        this.d = d;
        this.name = name;
    }

    public byte[] getA() {
        return a;
    }

    public void setA(final byte[] a) {
        this.a = a;
    }

    public int getB() {
        return b;
    }

    public void setB(final int b) {
        this.b = b;
    }

    public int getC() {
        return c;
    }

    public void setC(final int c) {
        this.c = c;
    }

    public int getD() {
        return d;
    }

    public void setD(final int d) {
        this.d = d;
    }

    public String getName() {
        return name;
    }

    public void setName(final String name) {
        this.name = name;
    }
}
