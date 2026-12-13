package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.ReadOnly;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.u.Optional;

/**
 * End-to-end integration coverage for the dynamically generated join-entity helper bodies
 * ({@link UncheckedJoinEntityHelper} / {@link UncheckedCrudJoinEntityHelper}) backed by a real
 * in-memory H2 database. The existing {@code JoinEntityHelperTest} / {@code UncheckedJoinEntityHelperTest}
 * mock the {@code DataSource}, which short-circuits every {@code loadJoinEntities} /
 * {@code deleteJoinEntities} / find/list-by-join-class body before it touches a live DAO. This test
 * wires a genuine {@code @JoinedBy} relationship (with two same-type join properties so the
 * multi-property transaction branches are reached) so those bodies actually execute.
 */
@Tag("integration")
@TestInstance(Lifecycle.PER_CLASS)
public class JoinEntityHelperIntegrationTest extends TestBase {

    @Table("join_user")
    public static class JoinUser {
        @Id
        @ReadOnly
        private Long id;
        private String name;

        // Two distinct join properties of the SAME referenced type drive the size() > 1
        // (multi-property, transactional) branches in deleteJoinEntities(..., Class)/(..., Collection).
        @JoinedBy("id=JoinOrder.userId")
        private List<JoinOrder> orders;
        @JoinedBy("id=JoinOrder.userId")
        private List<JoinOrder> backupOrders;
        @JoinedBy("id=JoinProfile.userId")
        private Map<Long, JoinProfile> profileByUserId;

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

        public List<JoinOrder> getOrders() {
            return orders;
        }

        public void setOrders(final List<JoinOrder> orders) {
            this.orders = orders;
        }

        public List<JoinOrder> getBackupOrders() {
            return backupOrders;
        }

        public void setBackupOrders(final List<JoinOrder> backupOrders) {
            this.backupOrders = backupOrders;
        }

        public Map<Long, JoinProfile> getProfileByUserId() {
            return profileByUserId;
        }

        public void setProfileByUserId(final Map<Long, JoinProfile> profileByUserId) {
            this.profileByUserId = profileByUserId;
        }
    }

    @Table("join_order")
    public static class JoinOrder {
        @Id
        @ReadOnly
        private Long id;
        private long userId;
        private double amount;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public long getUserId() {
            return userId;
        }

        public void setUserId(final long userId) {
            this.userId = userId;
        }

        public double getAmount() {
            return amount;
        }

        public void setAmount(final double amount) {
            this.amount = amount;
        }
    }

    @Table("join_profile")
    public static class JoinProfile {
        @Id
        @ReadOnly
        private Long id;
        private long userId;
        private String label;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public long getUserId() {
            return userId;
        }

        public void setUserId(final long userId) {
            this.userId = userId;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    // Composite (two-column) one-to-many join; the referenced entity declares a table alias, which the select SQL uses to
    // qualify its columns and the delete SQL must not.
    @Table("comp_parent")
    public static class CompParent {
        @Id
        private Long id;
        private String tenant;
        private String code;

        @JoinedBy("tenant=CompChild.tenant, code=CompChild.parentCode")
        private List<CompChild> children;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getTenant() {
            return tenant;
        }

        public void setTenant(final String tenant) {
            this.tenant = tenant;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }

        public List<CompChild> getChildren() {
            return children;
        }

        public void setChildren(final List<CompChild> children) {
            this.children = children;
        }
    }

    @Table(name = "comp_child", alias = "cc")
    public static class CompChild {
        @Id
        private Long id;
        private String tenant;
        private String parentCode;
        private String note;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getTenant() {
            return tenant;
        }

        public void setTenant(final String tenant) {
            this.tenant = tenant;
        }

        public String getParentCode() {
            return parentCode;
        }

        public void setParentCode(final String parentCode) {
            this.parentCode = parentCode;
        }

        public String getNote() {
            return note;
        }

        public void setNote(final String note) {
            this.note = note;
        }
    }

    public interface CompParentDao extends UncheckedCrudDao<CompParent, Long, CompParentDao>, UncheckedCrudJoinEntityHelper<CompParent, Long, CompParentDao> {
    }

    public interface CompChildDao extends UncheckedCrudDao<CompChild, Long, CompChildDao> {
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    public interface JoinUserDao extends UncheckedCrudDao<JoinUser, Long, JoinUserDao>, UncheckedCrudJoinEntityHelper<JoinUser, Long, JoinUserDao> {
    }

    public interface CheckedJoinUserDao extends CrudDao<JoinUser, Long, CheckedJoinUserDao>, CrudJoinEntityHelper<JoinUser, Long, CheckedJoinUserDao> {
    }

    public interface JoinOrderDao extends UncheckedCrudDao<JoinOrder, Long, JoinOrderDao> {
    }

    public interface JoinProfileDao extends UncheckedCrudDao<JoinProfile, Long, JoinProfileDao> {
    }

    /** Same-thread executor so the deprecated parallel overloads run deterministically. */
    private static final Executor DIRECT_EXECUTOR = Runnable::run;

    private DataSource ds;
    private JoinUserDao userDao;
    private JoinOrderDao orderDao;
    private JoinProfileDao profileDao;

    @BeforeAll
    public void initDb() throws SQLException {
        ds = JdbcUtil.createHikariDataSource("jdbc:h2:mem:join_it;DB_CLOSE_DELAY=-1", "sa", "");

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS join_user (id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(64))");
            st.execute("CREATE TABLE IF NOT EXISTS join_order (id BIGINT AUTO_INCREMENT PRIMARY KEY, user_id BIGINT, amount DOUBLE)");
            st.execute("CREATE TABLE IF NOT EXISTS join_profile (id BIGINT AUTO_INCREMENT PRIMARY KEY, user_id BIGINT, label VARCHAR(64))");
            st.execute("CREATE TABLE IF NOT EXISTS comp_parent (id BIGINT PRIMARY KEY, tenant VARCHAR(16), code VARCHAR(16))");
            st.execute("CREATE TABLE IF NOT EXISTS comp_child (id BIGINT PRIMARY KEY, tenant VARCHAR(16), parent_code VARCHAR(16), note VARCHAR(64))");
        }

        userDao = JdbcUtil.createDao(JoinUserDao.class, ds);
        orderDao = JdbcUtil.createDao(JoinOrderDao.class, ds);
        profileDao = JdbcUtil.createDao(JoinProfileDao.class, ds);
    }

    @AfterAll
    public void dropDb() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS join_user");
            st.execute("DROP TABLE IF EXISTS join_order");
            st.execute("DROP TABLE IF EXISTS join_profile");
            st.execute("DROP TABLE IF EXISTS comp_parent");
            st.execute("DROP TABLE IF EXISTS comp_child");
        }
    }

    @BeforeEach
    public void cleanTables() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("TRUNCATE TABLE join_user");
            st.execute("TRUNCATE TABLE join_order");
            st.execute("TRUNCATE TABLE join_profile");
            st.execute("TRUNCATE TABLE comp_parent");
            st.execute("TRUNCATE TABLE comp_child");
        }
    }

    /** Inserts one user plus {@code amounts.length} orders linked to it; returns the persisted user. */
    private JoinUser seedUser(final String name, final double... amounts) {
        final JoinUser u = new JoinUser();
        u.setName(name);
        final Long id = userDao.insert(u);
        u.setId(id);
        for (final double amt : amounts) {
            final JoinOrder o = new JoinOrder();
            o.setUserId(id);
            o.setAmount(amt);
            orderDao.insert(o);
        }
        return u;
    }

    private long orderCountForUser(final long userId) {
        return orderDao.count(Filters.eq("userId", userId));
    }

    @Test
    public void refreshRejectsRelationsEvenWhenTheCollectionIsEmpty() throws SQLException {
        final JoinUser seeded = seedUser("Original", 12.5);
        final CheckedJoinUserDao checked = JdbcUtil.createDao(CheckedJoinUserDao.class, ds);
        for (final String relationship : List.of("orders", "profileByUserId")) {
            final List<String> names = List.of("name", relationship);
            assertThrows(IllegalArgumentException.class, () -> checked.refresh(seeded, names));
            assertThrows(IllegalArgumentException.class, () -> userDao.batchRefresh(List.of(seeded), names));
            assertThrows(IllegalArgumentException.class, () -> checked.batchRefresh(List.of(), names));
        }

        seeded.setName("stale");
        assertTrue(userDao.refresh(seeded));
        assertEquals("Original", seeded.getName());
    }

    @Test
    public void testEmptySourceSelectionPreservesAllDefaultProperties() throws SQLException {
        final JoinUser seeded = seedUser("All properties", 12.5);
        final CheckedJoinUserDao checkedDao = JdbcUtil.createDao(CheckedJoinUserDao.class, ds);
        final List<JoinUser> loaded = List.of(userDao.getOrNull(seeded.getId(), List.of(), JoinOrder.class),
                userDao.getOrNull(seeded.getId(), List.of(), List.of(JoinOrder.class)), userDao.getOrNull(seeded.getId(), List.of(), true),
                checkedDao.getOrNull(seeded.getId(), List.of(), JoinOrder.class), checkedDao.getOrNull(seeded.getId(), List.of(), List.of(JoinOrder.class)),
                checkedDao.getOrNull(seeded.getId(), List.of(), true), userDao.list(List.of(), JoinOrder.class, Filters.eq("id", seeded.getId())).get(0));

        for (final JoinUser user : loaded) {
            assertEquals(seeded.getId(), user.getId());
            assertEquals("All properties", user.getName());
            assertEquals(1, user.getOrders().size());
            assertEquals(12.5, user.getOrders().get(0).getAmount());
        }

        try (var stream = checkedDao.stream(List.of(), true, Filters.eq("id", seeded.getId()))) {
            assertEquals("All properties", stream.first().get().getName());
        }
    }

    // loadJoinEntities by prop-name and by class (both single-type join properties are populated).
    @Test
    public void testLoadJoinEntities_ByPropNameAndByClass() {
        final JoinUser u = seedUser("Loader", 10.0, 20.0, 30.0);

        userDao.loadJoinEntities(u, "orders");
        assertNotNull(u.getOrders());
        assertEquals(3, u.getOrders().size());

        // by class -> getJoinEntityPropNamesByType returns {orders, backupOrders}; both get loaded.
        final JoinUser u2 = userDao.getOrNull(u.getId());
        userDao.loadJoinEntities(u2, JoinOrder.class);
        assertEquals(3, u2.getOrders().size());
        assertEquals(3, u2.getBackupOrders().size());

        // by class with explicit select columns drives the select-prop loop branch.
        final JoinUser u3 = userDao.getOrNull(u.getId());
        userDao.loadJoinEntities(u3, JoinOrder.class, List.of("id", "userId", "amount"));
        assertEquals(3, u3.getOrders().size());
    }

    // loadJoinEntities over a collection of entities, by class and with select columns.
    @Test
    public void testLoadJoinEntities_Collection_ByClass() {
        final JoinUser a = seedUser("CollA", 1.0, 2.0);
        final JoinUser b = seedUser("CollB", 3.0);
        final List<JoinUser> users = new ArrayList<>(List.of(userDao.getOrNull(a.getId()), userDao.getOrNull(b.getId())));

        userDao.loadJoinEntities(users, JoinOrder.class);
        assertEquals(2, users.get(0).getOrders().size());
        assertEquals(1, users.get(1).getOrders().size());

        final List<JoinUser> users2 = new ArrayList<>(List.of(userDao.getOrNull(a.getId()), userDao.getOrNull(b.getId())));
        userDao.loadJoinEntities(users2, JoinOrder.class, List.of("id", "userId", "amount"));
        assertEquals(2, users2.get(0).getOrders().size());
    }

    // Regression: JoinInfo had join SQL plans only for the PSC/PAC/PLC Dsl instances, so every join operation of
    // a DAO created with a custom SqlDialect (its own Dsl instance) failed with "Not supported SQL builder DSL".
    @Test
    public void testJoinEntitiesOfDaoCreatedWithCustomSqlDialect() throws Exception {
        final JoinUser a = seedUser("DialectA", 1.0, 2.0);
        final JoinUser b = seedUser("DialectB", 3.0);
        final JoinUserDao dialectDao = JdbcUtil.createDao(JoinUserDao.class, ds,
                SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("H2", "2.5")).build());
        final JoinUserDao snakeCaseDialectDao = JdbcUtil.createDao(JoinUserDao.class, ds,
                SqlDialect.builder()
                        .namingPolicy(NamingPolicy.SNAKE_CASE)
                        .sqlPolicy(SqlDialect.SqlPolicy.PARAMETERIZED_SQL)
                        .productInfo(SqlDialect.ProductInfo.of("H2", "2.5"))
                        .build());

        final JoinUser loadedBySnakeCaseDao = snakeCaseDialectDao.getOrNull(a.getId());
        snakeCaseDialectDao.loadJoinEntities(loadedBySnakeCaseDao, "orders");
        assertEquals(2, loadedBySnakeCaseDao.getOrders().size());

        final JoinUser single = dialectDao.getOrNull(a.getId());
        dialectDao.loadJoinEntities(single, "orders");
        assertEquals(2, single.getOrders().size());

        final List<JoinUser> users = new ArrayList<>(List.of(dialectDao.getOrNull(a.getId()), dialectDao.getOrNull(b.getId())));
        dialectDao.loadJoinEntities(users, "orders");
        assertEquals(2, users.get(0).getOrders().size());
        assertEquals(1, users.get(1).getOrders().size());

        assertEquals(1, dialectDao.deleteJoinEntities(users.get(1), "orders"));
        assertEquals(0, orderCountForUser(b.getId()));
        assertEquals(2, orderCountForUser(a.getId()));

        // Checked twin, same custom dialect.
        final CheckedJoinUserDao checkedDialectDao = JdbcUtil.createDao(CheckedJoinUserDao.class, ds,
                SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("H2", "2.5")).build());
        final JoinUser loadedByCheckedDao = checkedDialectDao.getOrNull(a.getId());
        checkedDialectDao.loadJoinEntities(loadedByCheckedDao, "orders");
        assertEquals(2, loadedByCheckedDao.getOrders().size());

        // Multi-entity delete goes through the batch delete plan.
        final JoinUser c = seedUser("DialectC", 4.0);
        assertEquals(3, dialectDao.deleteJoinEntities(List.of(users.get(0), dialectDao.getOrNull(c.getId())), "orders"));
        assertEquals(0, orderCountForUser(a.getId()));
        assertEquals(0, orderCountForUser(c.getId()));
    }

    @Test
    public void testLoadMapJoinWithNoMatchReplacesStaleValue() {
        final JoinUser persisted = seedUser("NoProfile");
        final JoinProfile staleProfile = new JoinProfile();
        staleProfile.setUserId(persisted.getId());

        final JoinUser single = userDao.getOrNull(persisted.getId());
        single.setProfileByUserId(Map.of(persisted.getId(), staleProfile));
        userDao.loadJoinEntities(single, "profileByUserId");
        assertNotNull(single.getProfileByUserId());
        assertTrue(single.getProfileByUserId().isEmpty());

        final JoinUser inOneElementCollection = userDao.getOrNull(persisted.getId());
        inOneElementCollection.setProfileByUserId(Map.of(persisted.getId(), staleProfile));
        userDao.loadJoinEntities(List.of(inOneElementCollection), "profileByUserId");
        assertNotNull(inOneElementCollection.getProfileByUserId());
        assertTrue(inOneElementCollection.getProfileByUserId().isEmpty());

        final JoinUser secondPersisted = seedUser("AlsoNoProfile");
        final JoinUser firstInBatch = userDao.getOrNull(persisted.getId());
        final JoinUser secondInBatch = userDao.getOrNull(secondPersisted.getId());
        firstInBatch.setProfileByUserId(Map.of(persisted.getId(), staleProfile));
        secondInBatch.setProfileByUserId(Map.of(secondPersisted.getId(), staleProfile));

        userDao.loadJoinEntities(List.of(firstInBatch, secondInBatch), "profileByUserId");

        assertNotNull(firstInBatch.getProfileByUserId());
        assertTrue(firstInBatch.getProfileByUserId().isEmpty());
        assertNotNull(secondInBatch.getProfileByUserId());
        assertTrue(secondInBatch.getProfileByUserId().isEmpty());
    }

    @Test
    public void testBatchLoadMissingJoinsCreatesIndependentEmptyCollections() {
        final JoinUser withOrders = seedUser("HasOrders", 1.0);
        final JoinUser withoutOrders = seedUser("NoOrders");
        final JoinUser firstMissing = userDao.getOrNull(withoutOrders.getId());
        final JoinUser secondMissing = userDao.getOrNull(withoutOrders.getId());
        final JoinOrder staleOrder = new JoinOrder();
        firstMissing.setOrders(new ArrayList<>(List.of(staleOrder)));
        secondMissing.setOrders(new ArrayList<>(List.of(staleOrder)));

        userDao.loadJoinEntities(List.of(withOrders, firstMissing, secondMissing), "orders");

        assertEquals(1, withOrders.getOrders().size());
        assertTrue(firstMissing.getOrders().isEmpty());
        assertTrue(secondMissing.getOrders().isEmpty());
        firstMissing.getOrders().add(staleOrder);
        assertTrue(secondMissing.getOrders().isEmpty());
    }

    // Pins the null-element contract of the collection overloads: their one-element path passes the element to
    // setParameters without the single-entity overloads' up-front check, and the batch path binds each element. JoinInfo's
    // parameter setters reject a null source entity with the single-entity overloads' IAE before binding anything (even
    // with allowNullOrDefaultJoinKeys = true), and setParameters closes the query, so no pooled connection is kept.
    @Test
    public void testCollectionOverloadsRejectNullElementLikeSingleEntityOverloads() {
        final JoinUser u = userDao.getOrNull(seedUser("NullElement", 1.0).getId());
        final com.zaxxer.hikari.HikariPoolMXBean pool = ((com.zaxxer.hikari.HikariDataSource) ds).getHikariPoolMXBean();

        final String singleMessage = assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntities((JoinUser) null, "orders")).getMessage();
        assertEquals(singleMessage, assertThrows(IllegalArgumentException.class, () -> userDao.deleteJoinEntities((JoinUser) null, "orders")).getMessage());

        for (final List<JoinUser> users : List.of(java.util.Arrays.asList((JoinUser) null), java.util.Arrays.asList(u, null))) {
            assertEquals(singleMessage, assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntities(users, "orders")).getMessage());
            assertEquals(0, pool.getActiveConnections(), "the prepared query's connection must be released");

            assertEquals(singleMessage, assertThrows(IllegalArgumentException.class, () -> userDao.deleteJoinEntities(users, "orders")).getMessage());
            assertEquals(0, pool.getActiveConnections(), "the prepared query's connection must be released");
        }

        assertEquals(1, orderCountForUser(u.getId()));
    }

    @Test
    public void testSparseBatchMapJoinReplacesMissingValuesAndEnforcesCardinality() {
        final JoinUser withoutProfile = seedUser("MissingProfile");
        final JoinUser firstMissing = userDao.getOrNull(withoutProfile.getId());
        final JoinUser secondMissing = userDao.getOrNull(withoutProfile.getId());
        final JoinUser withProfile = seedUser("HasProfile");
        final JoinProfile profile = new JoinProfile();
        profile.setUserId(withProfile.getId());
        profile.setLabel("one");
        profileDao.insert(profile);
        firstMissing.setProfileByUserId(Map.of(withoutProfile.getId(), profile));
        secondMissing.setProfileByUserId(Map.of(withoutProfile.getId(), profile));

        userDao.loadJoinEntities(List.of(firstMissing, withProfile, secondMissing), "profileByUserId");

        assertTrue(firstMissing.getProfileByUserId().isEmpty());
        assertTrue(secondMissing.getProfileByUserId().isEmpty());
        assertEquals("one", withProfile.getProfileByUserId().get(withProfile.getId()).getLabel());
        firstMissing.getProfileByUserId().put(withoutProfile.getId(), profile);
        assertTrue(secondMissing.getProfileByUserId().isEmpty());

        final JoinProfile duplicate = new JoinProfile();
        duplicate.setUserId(withProfile.getId());
        duplicate.setLabel("two");
        profileDao.insert(duplicate);
        assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntities(List.of(firstMissing, withProfile), "profileByUserId"));
        assertTrue(firstMissing.getProfileByUserId().isEmpty());
    }

    // loadAllJoinEntities loads every @JoinedBy property; single + collection + executor overloads.
    @Test
    public void testLoadAllJoinEntities_Variants() {
        final JoinUser u = seedUser("AllLoader", 5.0, 6.0);

        final JoinUser single = userDao.getOrNull(u.getId());
        userDao.loadAllJoinEntities(single);
        assertEquals(2, single.getOrders().size());
        assertEquals(2, single.getBackupOrders().size());

        final JoinUser parallel = userDao.getOrNull(u.getId());
        userDao.loadAllJoinEntities(parallel, true);
        assertEquals(2, parallel.getOrders().size());

        final JoinUser exec = userDao.getOrNull(u.getId());
        userDao.loadAllJoinEntities(exec, DIRECT_EXECUTOR);
        assertEquals(2, exec.getOrders().size());

        final List<JoinUser> users = new ArrayList<>(List.of(userDao.getOrNull(u.getId())));
        userDao.loadAllJoinEntities(users);
        assertEquals(2, users.get(0).getOrders().size());

        final List<JoinUser> usersExec = new ArrayList<>(List.of(userDao.getOrNull(u.getId())));
        userDao.loadAllJoinEntities(usersExec, DIRECT_EXECUTOR);
        assertEquals(2, usersExec.get(0).getOrders().size());
    }

    @Test
    void conditionalMultiPropertyLoadRejectsNullBeforePopulatingAnyAssociation() {
        final JoinUser fresh = userDao.getOrNull(seedUser("ValidateFirst", 5.0).getId());
        assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntitiesIfAbsent(java.util.Arrays.asList(fresh, null), JoinOrder.class, null));
        org.junit.jupiter.api.Assertions.assertNull(fresh.getOrders());
    }

    // loadJoinEntitiesIfAbsent only loads when the property is currently null (single + collection + by class).
    @Test
    public void testloadJoinEntitiesIfAbsent_Variants() {
        final JoinUser u = seedUser("IfNull", 7.0, 8.0, 9.0);

        final JoinUser fresh = userDao.getOrNull(u.getId());
        userDao.loadJoinEntitiesIfAbsent(fresh, JoinOrder.class);
        assertEquals(3, fresh.getOrders().size());

        // already populated -> the IfNull guard skips the reload (still 3, no error).
        userDao.loadJoinEntitiesIfAbsent(fresh, JoinOrder.class);
        assertEquals(3, fresh.getOrders().size());

        final JoinUser byProps = userDao.getOrNull(u.getId());
        userDao.loadJoinEntitiesIfAbsent(byProps, JoinOrder.class, List.of("id", "userId", "amount"));
        assertEquals(3, byProps.getOrders().size());

        final List<JoinUser> users = new ArrayList<>(List.of(userDao.getOrNull(u.getId())));
        userDao.loadJoinEntitiesIfAbsent(users, JoinOrder.class);
        assertEquals(3, users.get(0).getOrders().size());

        final List<JoinUser> usersByProps = new ArrayList<>(List.of(userDao.getOrNull(u.getId())));
        userDao.loadJoinEntitiesIfAbsent(usersByProps, JoinOrder.class, List.of("id", "amount"));
        assertEquals(3, usersByProps.get(0).getOrders().size());
    }

    // loadJoinEntities(entity/entities, Collection<String>) plus the deprecated parallel / executor overloads.
    @Test
    public void testLoadJoinEntities_PropNameCollection_AndParallel() {
        final JoinUser u = seedUser("MultiProp", 1.0, 2.0);

        final JoinUser byNames = userDao.getOrNull(u.getId());
        userDao.loadJoinEntities(byNames, List.of("orders", "backupOrders"));
        assertEquals(2, byNames.getOrders().size());
        assertEquals(2, byNames.getBackupOrders().size());

        final JoinUser parallel = userDao.getOrNull(u.getId());
        userDao.loadJoinEntities(parallel, List.of("orders", "backupOrders"), true);
        assertEquals(2, parallel.getOrders().size());

        final JoinUser exec = userDao.getOrNull(u.getId());
        userDao.loadJoinEntities(exec, List.of("orders", "backupOrders"), DIRECT_EXECUTOR);
        assertEquals(2, exec.getOrders().size());

        final List<JoinUser> users = new ArrayList<>(List.of(userDao.getOrNull(u.getId())));
        userDao.loadJoinEntities(users, List.of("orders", "backupOrders"));
        assertEquals(2, users.get(0).getOrders().size());

        final List<JoinUser> usersExec = new ArrayList<>(List.of(userDao.getOrNull(u.getId())));
        userDao.loadJoinEntities(usersExec, List.of("orders", "backupOrders"), DIRECT_EXECUTOR);
        assertEquals(2, usersExec.get(0).getOrders().size());
    }

    /** Runs the first task on its own thread after a short delay and rejects every later task, like a saturated pool. */
    private static final class RejectAfterFirstExecutor implements Executor {
        private final AtomicInteger submitted = new AtomicInteger();
        private final List<Thread> threads = new ArrayList<>();

        @Override
        public void execute(final Runnable task) {
            if (submitted.getAndIncrement() > 0) {
                throw new RejectedExecutionException("saturated");
            }

            final Thread thread = new Thread(() -> {
                N.sleepUninterruptibly(200);
                task.run();
            });

            threads.add(thread);
            thread.start();
        }

        void awaitTasks() throws InterruptedException {
            for (final Thread thread : threads) {
                thread.join();
            }
        }
    }

    private interface ParallelJoinCall {
        void apply(JoinUser user, Executor executor) throws Exception;
    }

    // A rejected submission must not be reported while an already-submitted load task is still running (and still
    // writing the entity); that task's own failure must not be lost either.
    @Test
    public void testParallelLoad_ExecutorRejection_AwaitsSubmittedTasksBeforeThrowing() throws Exception {
        final JoinUser seeded = seedUser("LoadRejected", 1.0, 2.0);
        final CheckedJoinUserDao checkedDao = JdbcUtil.createDao(CheckedJoinUserDao.class, ds);
        final List<String> propNames = List.of("orders", "backupOrders");
        final Map<String, ParallelJoinCall> calls = new LinkedHashMap<>();
        calls.put("unchecked loadJoinEntities(entity)", (user, executor) -> userDao.loadJoinEntities(user, propNames, executor));
        calls.put("unchecked loadJoinEntities(entities)", (user, executor) -> userDao.loadJoinEntities(List.of(user), propNames, executor));
        calls.put("unchecked loadJoinEntitiesIfAbsent(entity)", (user, executor) -> userDao.loadJoinEntitiesIfAbsent(user, propNames, executor));
        calls.put("unchecked loadJoinEntitiesIfAbsent(entities)", (user, executor) -> userDao.loadJoinEntitiesIfAbsent(List.of(user), propNames, executor));
        calls.put("checked loadJoinEntities(entity)", (user, executor) -> checkedDao.loadJoinEntities(user, propNames, executor));
        calls.put("checked loadJoinEntities(entities)", (user, executor) -> checkedDao.loadJoinEntities(List.of(user), propNames, executor));
        calls.put("checked loadJoinEntitiesIfAbsent(entity)", (user, executor) -> checkedDao.loadJoinEntitiesIfAbsent(user, propNames, executor));
        calls.put("checked loadJoinEntitiesIfAbsent(entities)", (user, executor) -> checkedDao.loadJoinEntitiesIfAbsent(List.of(user), propNames, executor));

        for (final Map.Entry<String, ParallelJoinCall> call : calls.entrySet()) {
            final JoinUser user = userDao.getOrNull(seeded.getId());
            final RejectAfterFirstExecutor executor = new RejectAfterFirstExecutor();

            try {
                assertThrows(RejectedExecutionException.class, () -> call.getValue().apply(user, executor), call.getKey());
                assertNotNull(user.getOrders(), call.getKey());
                assertEquals(2, user.getOrders().size(), call.getKey());
            } finally {
                executor.awaitTasks();
            }
        }

        // An invalid name is rejected before any task is submitted (Round 16 review: its own task failed, once the task of the
        // valid name before it had been submitted; that failure was attached to the rejection of the next submission).
        final RejectAfterFirstExecutor executor = new RejectAfterFirstExecutor();

        try {
            assertThrows(IllegalArgumentException.class,
                    () -> userDao.loadJoinEntities(userDao.getOrNull(seeded.getId()), List.of("noSuchJoinProp", "orders"), executor));
            assertEquals(0, executor.submitted.get(), "no task was submitted");
        } finally {
            executor.awaitTasks();
        }
    }

    // Round 16 review: the parallel join deletes (and loads) checked each property name in its own task only: outside a
    // transaction, the deletes of the valid names before an invalid one ran, each committing on its own, before the
    // IllegalArgumentException. Every name is checked before any task runs now.
    @Test
    public void testParallelDelete_WithAnInvalidName_DeletesNothing() throws Exception {
        final JoinUser seeded = seedUser("DeleteChecked", 1.0, 2.0);
        final CheckedJoinUserDao checkedDao = JdbcUtil.createDao(CheckedJoinUserDao.class, ds);
        final AtomicInteger submitted = new AtomicInteger();
        final Executor counting = task -> {
            submitted.incrementAndGet();
            task.run();
        };

        assertThrows(IllegalArgumentException.class, () -> userDao.deleteJoinEntities(seeded, List.of("orders", "noSuchJoinProp"), counting));
        assertThrows(IllegalArgumentException.class, () -> userDao.deleteJoinEntities(List.of(seeded), List.of("orders", "noSuchJoinProp"), counting));
        assertThrows(IllegalArgumentException.class, () -> checkedDao.deleteJoinEntities(seeded, List.of("orders", "noSuchJoinProp"), counting));
        assertThrows(IllegalArgumentException.class, () -> checkedDao.deleteJoinEntities(List.of(seeded), List.of("orders", "noSuchJoinProp"), counting));
        assertThrows(IllegalArgumentException.class,
                () -> checkedDao.loadJoinEntitiesIfAbsent(List.of(userDao.getOrNull(seeded.getId())), List.of("orders", "noSuchJoinProp"), counting));

        assertEquals(0, submitted.get(), "no task ran");
        assertEquals(2, orderCountForUser(seeded.getId()), "nothing was deleted");
    }

    // A null element among the entities is rejected before the nested scope of a several-name (or several-property join class)
    // delete begins: it was rejected by the first single-name delete inside the scope, whose failure marked the caller's
    // transaction rollback-only.
    @Test
    public void testSequentialJoinDeletes_WithANullEntity_LeaveCallerTransactionActive() throws Exception {
        final JoinUser seeded = seedUser("SequentialNullEntity", 1.0, 2.0);
        final CheckedJoinUserDao checkedDao = JdbcUtil.createDao(CheckedJoinUserDao.class, ds);
        final List<JoinUser> withNull = java.util.Arrays.asList(seeded, null);
        final List<String> names = List.of("orders", "backupOrders");
        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);

        try {
            assertThrows(IllegalArgumentException.class, () -> userDao.deleteJoinEntities(withNull, names));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.deleteJoinEntities(withNull, names));
            assertThrows(IllegalArgumentException.class, () -> userDao.deleteJoinEntities(withNull, JoinOrder.class));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.deleteJoinEntities(withNull, JoinOrder.class));

            assertEquals(SqlTransaction.Status.ACTIVE, tran.status(), "no delete ran in a nested scope: the transaction is not rollback-only");
            assertEquals(2, orderCountForUser(seeded.getId()), "nothing was deleted");

            tran.commit();
        } finally {
            tran.rollbackIfNotCommitted();
        }
    }

    // Round 17 review: the sequential overloads of several names checked each name only when they reached it: an invalid
    // later name failed once the deletes of the names before it had run in their scope, which then marked the caller's
    // transaction rollback-only (a caller catching the exception could not commit), and once the loads had filled in the
    // properties before it. Every name is checked first now.
    @Test
    public void testSequentialJoinOperations_WithAnInvalidLaterName_DoNothing() throws Exception {
        final JoinUser seeded = seedUser("SequentialChecked", 1.0, 2.0);
        final CheckedJoinUserDao checkedDao = JdbcUtil.createDao(CheckedJoinUserDao.class, ds);
        final List<String> names = List.of("orders", "noSuchJoinProp");
        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);

        try {
            assertThrows(IllegalArgumentException.class, () -> userDao.deleteJoinEntities(seeded, names));
            assertThrows(IllegalArgumentException.class, () -> userDao.deleteJoinEntities(List.of(seeded), names));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.deleteJoinEntities(seeded, names));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.deleteJoinEntities(List.of(seeded), names));
            // In a transaction, the executor overloads delete as the sequential ones do.
            assertThrows(IllegalArgumentException.class, () -> userDao.deleteJoinEntities(seeded, names, DIRECT_EXECUTOR));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.deleteJoinEntities(List.of(seeded), names, DIRECT_EXECUTOR));

            assertEquals(SqlTransaction.Status.ACTIVE, tran.status(), "no delete ran in a nested scope: the transaction is not rollback-only");
            assertEquals(2, orderCountForUser(seeded.getId()), "nothing was deleted");

            final JoinUser loaded = userDao.getOrNull(seeded.getId());
            assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntities(loaded, names));
            assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntities(List.of(loaded), names));
            assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntitiesIfAbsent(loaded, names));
            assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntitiesIfAbsent(List.of(loaded), names));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.loadJoinEntities(loaded, names));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.loadJoinEntities(List.of(loaded), names));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.loadJoinEntitiesIfAbsent(loaded, names));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.loadJoinEntitiesIfAbsent(List.of(loaded), names));
            assertEquals(null, loaded.getOrders(), "nothing was loaded");

            tran.commit();
        } finally {
            tran.rollbackIfNotCommitted();
        }

        assertEquals(2, orderCountForUser(seeded.getId()));
    }

    // Validation before the early return for no entities: the overloads of several names returned for a null or empty
    // collection of entities without checking the names, and the single-name loadJoinEntitiesIfAbsent checked only that the
    // name is not empty, while the single-name loadJoinEntities rejected a name that is not a join entity property. An
    // invalid name is rejected now whatever the entities; with no entities, loadJoinEntitiesIfAbsent (for which no property
    // is then null on an entity) requires a property of the entity class, as with entities whose property is set.
    @Test
    public void testJoinOperations_WithNoEntities_StillCheckTheNames() {
        final CheckedJoinUserDao checkedDao = JdbcUtil.createDao(CheckedJoinUserDao.class, ds);
        final List<String> names = List.of("orders", "noSuchJoinProp");

        for (final List<JoinUser> none : java.util.Arrays.asList(List.<JoinUser> of(), (List<JoinUser>) null)) {
            assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntities(none, names));
            assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntities(none, names, false));
            assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntities(none, names, DIRECT_EXECUTOR));
            assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntitiesIfAbsent(none, names));
            assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntitiesIfAbsent(none, names, false));
            assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntitiesIfAbsent(none, names, DIRECT_EXECUTOR));
            assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntitiesIfAbsent(none, "noSuchJoinProp"));
            assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntitiesIfAbsent(none, "noSuchJoinProp", List.of("id")));
            assertThrows(IllegalArgumentException.class, () -> userDao.deleteJoinEntities(none, names));
            assertThrows(IllegalArgumentException.class, () -> userDao.deleteJoinEntities(none, names, DIRECT_EXECUTOR));

            assertThrows(IllegalArgumentException.class, () -> checkedDao.loadJoinEntities(none, names));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.loadJoinEntities(none, names, false));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.loadJoinEntities(none, names, DIRECT_EXECUTOR));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.loadJoinEntitiesIfAbsent(none, names));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.loadJoinEntitiesIfAbsent(none, names, false));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.loadJoinEntitiesIfAbsent(none, names, DIRECT_EXECUTOR));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.loadJoinEntitiesIfAbsent(none, "noSuchJoinProp"));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.loadJoinEntitiesIfAbsent(none, "noSuchJoinProp", List.of("id")));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.deleteJoinEntities(none, names));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.deleteJoinEntities(none, names, false));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.deleteJoinEntities(none, names, DIRECT_EXECUTOR));

            // The same message as the single-name loadJoinEntities, which checked the name with no entities already.
            assertEquals(assertThrows(IllegalArgumentException.class, () -> checkedDao.loadJoinEntities(none, "noSuchJoinProp")).getMessage(),
                    assertThrows(IllegalArgumentException.class, () -> checkedDao.loadJoinEntities(none, names)).getMessage());

            // Valid names, and with no entities a property that is not a join entity property for the IfAbsent overloads (no
            // property is null on an entity), still do nothing.
            assertDoesNotThrow(() -> {
                userDao.loadJoinEntities(none, List.of("orders", "backupOrders"));
                userDao.loadJoinEntities(none, List.of("orders", "backupOrders"), DIRECT_EXECUTOR);
                userDao.loadJoinEntitiesIfAbsent(none, List.of("orders", "name"));
                userDao.loadJoinEntitiesIfAbsent(none, List.of("orders", "name"), DIRECT_EXECUTOR);
                userDao.loadJoinEntitiesIfAbsent(none, "name");
                checkedDao.loadJoinEntitiesIfAbsent(none, "name", null);
                assertEquals(0, userDao.deleteJoinEntities(none, List.of("orders", "backupOrders")));
                assertEquals(0, checkedDao.deleteJoinEntities(none, List.of("orders", "backupOrders"), DIRECT_EXECUTOR));
            });
        }
    }

    // Round 17 review: the parallel loadJoinEntitiesIfAbsent checked that every name exists before it checked the join
    // metadata of any, and the elements with another message, so it reported another failure than the sequential overload
    // (another name, or the message of a null element). It checks name by name, as the sequential overload does.
    @Test
    public void testLoadJoinEntitiesIfAbsent_ParallelAndSequential_ReportTheSameFailure() {
        final CheckedJoinUserDao checkedDao = JdbcUtil.createDao(CheckedJoinUserDao.class, ds);
        final JoinUser unnamed = new JoinUser(); // "name" is null and no join entity property
        final List<String> names = List.of("name", "noSuchJoinProp");

        assertSameFailure(() -> userDao.loadJoinEntitiesIfAbsent(List.of(unnamed), names),
                () -> userDao.loadJoinEntitiesIfAbsent(List.of(unnamed), names, DIRECT_EXECUTOR));
        assertSameFailure(() -> userDao.loadJoinEntitiesIfAbsent(unnamed, names), () -> userDao.loadJoinEntitiesIfAbsent(unnamed, names, DIRECT_EXECUTOR));
        assertSameFailure(() -> checkedDao.loadJoinEntitiesIfAbsent(List.of(unnamed), names),
                () -> checkedDao.loadJoinEntitiesIfAbsent(List.of(unnamed), names, DIRECT_EXECUTOR));

        final List<JoinUser> leadingNull = new ArrayList<>();
        leadingNull.add(null);
        leadingNull.add(new JoinUser());

        assertSameFailure(() -> userDao.loadJoinEntitiesIfAbsent(leadingNull, List.of("orders")),
                () -> userDao.loadJoinEntitiesIfAbsent(leadingNull, List.of("orders"), DIRECT_EXECUTOR));
        assertSameFailure(() -> userDao.loadJoinEntitiesIfAbsent(leadingNull, List.of("orders", "backupOrders")),
                () -> userDao.loadJoinEntitiesIfAbsent(leadingNull, List.of("orders", "backupOrders"), DIRECT_EXECUTOR));
    }

    // Round 17 review (tests): the parallel loadJoinEntitiesIfAbsent against real join metadata: a property that is no join entity
    // property is no error while it is non-null on every entity (there is nothing to load), and fails before any task runs
    // once it is null on one of them; only the properties to load get a task.
    @Test
    public void testParallelLoadJoinEntitiesIfAbsent_ChecksTheAbsentPropertiesBeforeAnyTask() {
        final JoinUser seeded = seedUser("Named", 1.0);
        final AtomicInteger submitted = new AtomicInteger();
        final Executor counting = task -> {
            submitted.incrementAndGet();
            task.run();
        };

        final JoinUser named = userDao.getOrNull(seeded.getId());
        userDao.loadJoinEntitiesIfAbsent(List.of(named), List.of("name", "orders"), counting);
        assertEquals(1, submitted.get(), "a task for the absent join property only");
        assertEquals(1, named.getOrders().size());

        submitted.set(0);
        final JoinUser other = userDao.getOrNull(seeded.getId());
        final JoinUser unnamed = userDao.getOrNull(seeded.getId());
        unnamed.setName(null);

        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> userDao.loadJoinEntitiesIfAbsent(List.of(other, unnamed), List.of("orders", "name"), counting));
        assertTrue(thrown.getMessage().contains("name"), thrown.getMessage());
        assertEquals(0, submitted.get(), "no task ran");
        assertEquals(null, other.getOrders());
    }

    private static void assertSameFailure(final org.junit.jupiter.api.function.Executable sequential,
            final org.junit.jupiter.api.function.Executable parallel) {
        final IllegalArgumentException expected = assertThrows(IllegalArgumentException.class, sequential);
        final IllegalArgumentException actual = assertThrows(IllegalArgumentException.class, parallel);
        assertEquals(expected.getMessage(), actual.getMessage());
    }

    // Round 16 review (tests): the parallel join tasks run on the calling thread inside a transaction on the DAO's data source
    // only: inside a transaction on another data source, they go to the executor.
    @Test
    public void testParallelLoad_InATransactionOnAnotherDataSource_UsesTheExecutor() throws Exception {
        final JoinUser seeded = seedUser("OtherTransaction", 1.0, 2.0);
        final org.h2.jdbcx.JdbcDataSource other = new org.h2.jdbcx.JdbcDataSource();
        other.setURL("jdbc:h2:mem:join_it_other_" + java.util.UUID.randomUUID());
        final AtomicInteger submitted = new AtomicInteger();
        final Executor counting = task -> {
            submitted.incrementAndGet();
            task.run();
        };

        final com.landawn.abacus.jdbc.SqlTransaction tran = JdbcUtil.beginTransaction(other);

        try {
            final JoinUser user = userDao.getOrNull(seeded.getId());
            userDao.loadJoinEntities(user, List.of("orders", "backupOrders"), counting);
            assertEquals(2, submitted.get(), "the tasks went to the executor");
            assertEquals(2, user.getOrders().size());
        } finally {
            tran.rollbackIfNotCommitted();
        }
    }

    // BUG FIX: the wait for already-submitted tasks must survive an interrupt of the calling thread. getAsResult() returned
    // at once when interrupted (and restored the flag, so every later wait returned at once too), so the rejection escaped
    // while the submitted load was still running. The caller's interrupt status must still be set afterwards.
    @Test
    public void testParallelLoad_ExecutorRejection_InterruptedCallerStillAwaitsSubmittedTasks() throws Exception {
        final JoinUser seeded = seedUser("LoadRejectedInterrupted", 1.0, 2.0);
        final CheckedJoinUserDao checkedDao = JdbcUtil.createDao(CheckedJoinUserDao.class, ds);
        final List<String> propNames = List.of("orders", "backupOrders");
        final Map<String, ParallelJoinCall> calls = new LinkedHashMap<>();
        calls.put("unchecked loadJoinEntities(entity)", (user, executor) -> userDao.loadJoinEntities(user, propNames, executor));
        calls.put("checked loadJoinEntities(entities)", (user, executor) -> checkedDao.loadJoinEntities(List.of(user), propNames, executor));

        for (final Map.Entry<String, ParallelJoinCall> call : calls.entrySet()) {
            final JoinUser user = userDao.getOrNull(seeded.getId());
            final RejectAfterFirstExecutor executor = new RejectAfterFirstExecutor();

            try {
                Thread.currentThread().interrupt();
                assertThrows(RejectedExecutionException.class, () -> call.getValue().apply(user, executor), call.getKey());
                assertTrue(Thread.interrupted(), call.getKey() + ": the interrupt status must be restored");
                assertNotNull(user.getOrders(), call.getKey() + ": the submitted load must have finished");
                assertEquals(2, user.getOrders().size(), call.getKey());
            } finally {
                Thread.interrupted(); // never leak the interrupt into later tests
                executor.awaitTasks();
            }
        }
    }

    // findFirst / findOnlyOne / list with a join-entity class (single, collection, includeAll overloads).
    @Test
    public void testFindAndList_WithJoinClass() {
        final JoinUser u = seedUser("Finder", 100.0, 200.0);

        final Optional<JoinUser> first = userDao.findFirst(null, JoinOrder.class, Filters.eq("id", u.getId()));
        assertTrue(first.isPresent());
        assertEquals(2, first.get().getOrders().size());

        final Optional<JoinUser> firstColl = userDao.findFirst(null, List.<Class<?>> of(JoinOrder.class), Filters.eq("id", u.getId()));
        assertTrue(firstColl.isPresent());
        assertEquals(2, firstColl.get().getOrders().size());

        final Optional<JoinUser> firstAll = userDao.findFirst(null, true, Filters.eq("id", u.getId()));
        assertTrue(firstAll.isPresent());
        assertEquals(2, firstAll.get().getBackupOrders().size());

        final Optional<JoinUser> only = userDao.findOnlyOne(null, JoinOrder.class, Filters.eq("id", u.getId()));
        assertTrue(only.isPresent());
        assertEquals(2, only.get().getOrders().size());

        final Optional<JoinUser> onlyColl = userDao.findOnlyOne(null, List.<Class<?>> of(JoinOrder.class), Filters.eq("id", u.getId()));
        assertTrue(onlyColl.isPresent());
        assertEquals(2, onlyColl.get().getOrders().size());

        final Optional<JoinUser> onlyAll = userDao.findOnlyOne(null, true, Filters.eq("id", u.getId()));
        assertTrue(onlyAll.isPresent());
        assertEquals(2, onlyAll.get().getOrders().size());

        final List<JoinUser> byClass = userDao.list(null, JoinOrder.class, Filters.eq("id", u.getId()));
        assertEquals(1, byClass.size());
        assertEquals(2, byClass.get(0).getOrders().size());

        final List<JoinUser> byClassColl = userDao.list(null, List.<Class<?>> of(JoinOrder.class), Filters.eq("id", u.getId()));
        assertEquals(2, byClassColl.get(0).getOrders().size());

        final List<JoinUser> includeAll = userDao.list(null, true, Filters.eq("id", u.getId()));
        assertEquals(2, includeAll.get(0).getOrders().size());
    }

    @Test
    public void testSelectiveSourceReadsAutomaticallyIncludeJoinKeys() {
        final JoinUser first = seedUser("SelectiveA", 1.0, 2.0);
        final JoinUser second = seedUser("SelectiveB", 3.0);

        final JoinUser byId = userDao.getOrNull(first.getId(), List.of("name"), JoinOrder.class);
        assertEquals(first.getId(), byId.getId());
        assertEquals(2, byId.getOrders().size());

        final List<JoinUser> batch = userDao.batchGet(List.of(first.getId(), second.getId()), List.of("name"), List.<Class<?>> of(JoinOrder.class), 2);
        assertEquals(2, batch.size());
        assertEquals(3, batch.stream().mapToInt(user -> user.getOrders().size()).sum());

        try (com.landawn.abacus.util.stream.Stream<JoinUser> stream = userDao.stream(List.of("name"), true, Filters.gt("id", 0))) {
            final List<JoinUser> streamed = stream.toList();
            assertEquals(2, streamed.size());
            assertEquals(3, streamed.stream().mapToInt(user -> user.getOrders().size()).sum());
        }
    }

    // deleteJoinEntities by prop-name and by class (multi-property -> transactional branch).
    @Test
    public void testDeleteJoinEntities_ByPropNameAndByClass() {
        final JoinUser u = seedUser("Deleter", 1.0, 2.0, 3.0);
        assertEquals(3, orderCountForUser(u.getId()));

        // single prop-name delete removes all 3 linked rows.
        final int byName = userDao.deleteJoinEntities(u, "orders");
        assertEquals(3, byName);
        assertEquals(0, orderCountForUser(u.getId()));

        // by class with two same-type join props -> transactional multi-prop branch.
        final JoinUser u2 = seedUser("Deleter2", 4.0, 5.0);
        final int byClass = userDao.deleteJoinEntities(u2, JoinOrder.class);
        assertEquals(2, byClass);
        assertEquals(0, orderCountForUser(u2.getId()));
    }

    // deleteJoinEntities(entity, Collection<String>) single + multi-prop, plus deprecated parallel/executor overloads.
    @Test
    public void testDeleteJoinEntities_PropNameCollection_AndParallel() {
        // multi-prop list -> transactional branch.
        final JoinUser u = seedUser("DelMulti", 1.0, 2.0);
        final int multi = userDao.deleteJoinEntities(u, List.of("orders", "backupOrders"));
        assertEquals(2, multi);
        assertEquals(0, orderCountForUser(u.getId()));

        // single-element list -> delegates to the single prop-name overload.
        final JoinUser u2 = seedUser("DelSingle", 9.0);
        assertEquals(1, userDao.deleteJoinEntities(u2, List.of("orders")));
        assertEquals(0, orderCountForUser(u2.getId()));

        // deprecated inParallel=false / true and explicit executor (single prop-name -> deterministic).
        final JoinUser u3 = seedUser("DelSeq", 1.0, 2.0);
        assertEquals(2, userDao.deleteJoinEntities(u3, List.of("orders"), false));
        assertEquals(0, orderCountForUser(u3.getId()));

        final JoinUser u4 = seedUser("DelPar", 1.0, 2.0);
        userDao.deleteJoinEntities(u4, List.of("orders"), true);
        assertEquals(0, orderCountForUser(u4.getId()));

        final JoinUser u5 = seedUser("DelExec", 1.0);
        userDao.deleteJoinEntities(u5, List.of("orders"), DIRECT_EXECUTOR);
        assertEquals(0, orderCountForUser(u5.getId()));
    }

    // A rejected submission must not be reported while an already-submitted DELETE task is still running.
    @SuppressWarnings("deprecation")
    @Test
    public void testParallelDelete_ExecutorRejection_AwaitsSubmittedTasksBeforeThrowing() throws Exception {
        final CheckedJoinUserDao checkedDao = JdbcUtil.createDao(CheckedJoinUserDao.class, ds);
        final List<String> propNames = List.of("orders", "backupOrders");
        final Map<String, ParallelJoinCall> calls = new LinkedHashMap<>();
        calls.put("unchecked deleteJoinEntities(entity)", (user, executor) -> userDao.deleteJoinEntities(user, propNames, executor));
        calls.put("unchecked deleteJoinEntities(entities)", (user, executor) -> userDao.deleteJoinEntities(List.of(user), propNames, executor));
        calls.put("checked deleteJoinEntities(entity)", (user, executor) -> checkedDao.deleteJoinEntities(user, propNames, executor));
        calls.put("checked deleteJoinEntities(entities)", (user, executor) -> checkedDao.deleteJoinEntities(List.of(user), propNames, executor));

        for (final Map.Entry<String, ParallelJoinCall> call : calls.entrySet()) {
            final JoinUser user = seedUser("DelRejected", 1.0, 2.0);
            final RejectAfterFirstExecutor executor = new RejectAfterFirstExecutor();

            try {
                assertThrows(RejectedExecutionException.class, () -> call.getValue().apply(user, executor), call.getKey());
                assertEquals(0, orderCountForUser(user.getId()), call.getKey());
            } finally {
                executor.awaitTasks();
            }
        }
    }

    // deleteJoinEntities over a collection of entities: by class, by prop-name collection, deprecated overloads.
    @Test
    public void testDeleteJoinEntities_Collection_Variants() {
        final JoinUser a = seedUser("DelCollA", 1.0, 2.0);
        final JoinUser b = seedUser("DelCollB", 3.0);
        final List<JoinUser> users = List.of(a, b);

        // by class -> multi same-type prop, transactional.
        final int byClass = userDao.deleteJoinEntities(users, JoinOrder.class);
        assertEquals(3, byClass);
        assertEquals(0, orderCountForUser(a.getId()) + orderCountForUser(b.getId()));

        // by prop-name collection (multi) -> transactional.
        final JoinUser c = seedUser("DelCollC", 4.0, 5.0);
        final List<JoinUser> users2 = List.of(c);
        assertEquals(2, userDao.deleteJoinEntities(users2, List.of("orders", "backupOrders")));
        assertEquals(0, orderCountForUser(c.getId()));

        // deprecated collection overloads (single prop-name -> deterministic).
        final JoinUser d = seedUser("DelCollD", 1.0, 2.0);
        final List<JoinUser> users3 = List.of(d);
        userDao.deleteJoinEntities(users3, List.of("orders"), true);
        assertEquals(0, orderCountForUser(d.getId()));

        final JoinUser e = seedUser("DelCollE", 1.0);
        final List<JoinUser> users4 = List.of(e);
        userDao.deleteJoinEntities(users4, List.of("orders"), DIRECT_EXECUTOR);
        assertEquals(0, orderCountForUser(e.getId()));
    }

    @Test
    public void testLoadJoinEntitiesIfAbsent_NonCanonicalNamesRejectedAndDuplicatePropNamesDeduplicated() throws Exception {
        final CheckedJoinUserDao checkedDao = JdbcUtil.createDao(CheckedJoinUserDao.class, ds);
        final JoinUser seeded = seedUser("NonCanonicalAndDup", 1.0, 2.0);
        final JoinUser loaded = userDao.getOrNull(seeded.getId(), true);

        for (final String nonCanonical : List.of("ORDERS", "NAME")) {
            assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntitiesIfAbsent(loaded, nonCanonical));
            assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntitiesIfAbsent(List.of(loaded), nonCanonical));
            assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntitiesIfAbsent(List.<JoinUser> of(), nonCanonical));
            assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntitiesIfAbsent(loaded, List.of(nonCanonical)));
            assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntitiesIfAbsent(loaded, List.of(nonCanonical), DIRECT_EXECUTOR));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.loadJoinEntitiesIfAbsent(loaded, nonCanonical));
            assertThrows(IllegalArgumentException.class, () -> checkedDao.loadJoinEntitiesIfAbsent(List.<JoinUser> of(), nonCanonical));
        }

        final AtomicInteger submitted = new AtomicInteger();
        final Executor counting = task -> {
            submitted.incrementAndGet();
            task.run();
        };
        final JoinUser fresh = userDao.getOrNull(seeded.getId());
        userDao.loadJoinEntities(fresh, List.of("orders", "orders"), counting);
        assertEquals(1, submitted.get(), "duplicate property names must be deduplicated to a single executor task");
        assertEquals(2, fresh.getOrders().size());

        final JoinUser fresh2 = userDao.getOrNull(seeded.getId());
        checkedDao.loadJoinEntitiesIfAbsent(List.of(fresh2), List.of("orders", "orders"), counting);
        assertEquals(2, submitted.get(), "duplicate absent property names must be deduplicated to a single executor task");
        assertEquals(2, fresh2.getOrders().size());
    }

    /** Wraps {@link #ds} so every SQL string passed to a {@code Connection.prepare*} method is recorded in {@code sqls}. */
    private DataSource sqlRecordingDataSource(final List<String> sqls) {
        return (DataSource) java.lang.reflect.Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class },
                (dsProxy, dsMethod, dsArgs) -> {
                    final Object result;
                    try {
                        result = dsMethod.invoke(ds, dsArgs);
                    } catch (final java.lang.reflect.InvocationTargetException ex) {
                        throw ex.getCause();
                    }

                    if (!(result instanceof Connection conn)) {
                        return result;
                    }

                    return java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                            (connProxy, method, args) -> {
                                if (method.getName().startsWith("prepare") && args != null && args.length > 0 && args[0] instanceof String sql) {
                                    sqls.add(sql);
                                }

                                try {
                                    return method.invoke(conn, args);
                                } catch (final java.lang.reflect.InvocationTargetException ex) {
                                    throw ex.getCause();
                                }
                            });
                });
    }

    private static long countSql(final List<String> sqls, final String prefix, final String table) {
        return sqls.stream().filter(sql -> sql.trim().toUpperCase().startsWith(prefix) && sql.toLowerCase().contains(table)).count();
    }

    // Regression: a null joinEntityClasses collection is documented as "no join entities loaded", but the duplicate-class
    // filter dereferenced it, so getOrNull/batchGet with (Collection<Class<?>>) null threw NullPointerException.
    @Test
    public void testNullJoinEntityClassCollection_PlainLookupWithoutJoins() throws SQLException {
        final JoinUser seeded = seedUser("NullClasses", 1.0, 2.0);
        final CheckedJoinUserDao checkedDao = JdbcUtil.createDao(CheckedJoinUserDao.class, ds);

        final List<JoinUser> loaded = new ArrayList<>();
        loaded.add(userDao.getOrNull(seeded.getId(), null, (java.util.Collection<Class<?>>) null));
        loaded.add(userDao.getOrNull(seeded.getId(), List.of("id", "name"), (java.util.Collection<Class<?>>) null));
        loaded.addAll(userDao.batchGet(List.of(seeded.getId()), null, (java.util.Collection<Class<?>>) null, 10));
        loaded.add(checkedDao.getOrNull(seeded.getId(), null, (java.util.Collection<Class<?>>) null));
        loaded.add(checkedDao.getOrNull(seeded.getId(), List.of("id", "name"), (java.util.Collection<Class<?>>) null));
        loaded.addAll(checkedDao.batchGet(List.of(seeded.getId()), null, (java.util.Collection<Class<?>>) null, 10));

        assertEquals(6, loaded.size());

        for (final JoinUser user : loaded) {
            assertEquals(seeded.getId(), user.getId());
            assertEquals("NullClasses", user.getName());
            assertEquals(null, user.getOrders(), "no join entities may be loaded for a null class collection");
            assertEquals(null, user.getProfileByUserId());
        }
    }

    // A blank source property name is rejected before the empty-ids early return, checked and unchecked: it was reported only
    // when a query ran, so the documented IllegalArgumentException depended on the contents of ids.
    @Test
    public void testBatchGetBlankSourceSelectPropName_RejectedEvenForEmptyIds() {
        final CheckedJoinUserDao checkedDao = JdbcUtil.createDao(CheckedJoinUserDao.class, ds);
        final List<String> blank = java.util.Arrays.asList("id", " ");

        assertThrows(IllegalArgumentException.class, () -> userDao.batchGet(List.of(), blank, JoinOrder.class, 10));
        assertThrows(IllegalArgumentException.class, () -> userDao.batchGet(List.of(), blank, (java.util.Collection<Class<?>>) null, 10));
        assertThrows(IllegalArgumentException.class, () -> userDao.batchGet(List.of(), blank, true, 10));
        assertThrows(IllegalArgumentException.class, () -> checkedDao.batchGet(List.of(), blank, JoinOrder.class, 10));
        assertThrows(IllegalArgumentException.class, () -> checkedDao.batchGet(List.of(), blank, (java.util.Collection<Class<?>>) null, 10));
        assertThrows(IllegalArgumentException.class, () -> checkedDao.batchGet(List.of(), blank, true, 10));
    }

    // The same join class passed twice is loaded once (one SELECT on the join table per lookup), checked and unchecked:
    // findFirst, findOnlyOne, list, getOrNull and batchGet taking several join entity classes.
    @Test
    public void testDuplicateJoinEntityClass_LoadedOnce() throws SQLException {
        final JoinUser seeded = seedUser("DupClass", 1.0);
        final JoinProfile profile = new JoinProfile();
        profile.setUserId(seeded.getId());
        profile.setLabel("p");
        profileDao.insert(profile);

        final List<String> sqls = java.util.Collections.synchronizedList(new ArrayList<>());
        final DataSource recordingDs = sqlRecordingDataSource(sqls);
        final JoinUserDao uncheckedDao = JdbcUtil.createDao(JoinUserDao.class, recordingDs);
        final CheckedJoinUserDao checkedDao = JdbcUtil.createDao(CheckedJoinUserDao.class, recordingDs);
        final List<Class<?>> dupClasses = List.of(JoinProfile.class, JoinProfile.class);

        final List<Throwables.Supplier<JoinUser, SQLException>> lookups = List.of( //
                () -> uncheckedDao.findFirst(null, dupClasses, Filters.eq("id", seeded.getId())).get(),
                () -> uncheckedDao.findOnlyOne(null, dupClasses, Filters.eq("id", seeded.getId())).get(),
                () -> uncheckedDao.list(null, dupClasses, Filters.eq("id", seeded.getId())).get(0),
                () -> uncheckedDao.getOrNull(seeded.getId(), null, dupClasses),
                () -> uncheckedDao.batchGet(List.of(seeded.getId()), null, dupClasses, 10).get(0),
                () -> checkedDao.findFirst(null, dupClasses, Filters.eq("id", seeded.getId())).get(),
                () -> checkedDao.findOnlyOne(null, dupClasses, Filters.eq("id", seeded.getId())).get(),
                () -> checkedDao.list(null, dupClasses, Filters.eq("id", seeded.getId())).get(0), () -> checkedDao.getOrNull(seeded.getId(), null, dupClasses),
                () -> checkedDao.batchGet(List.of(seeded.getId()), null, dupClasses, 10).get(0));

        for (int i = 0; i < lookups.size(); i++) {
            sqls.clear();
            final JoinUser user = lookups.get(i).get();
            assertEquals(1, user.getProfileByUserId().size(), "lookup #" + i);
            assertEquals(1, countSql(sqls, "SELECT", "join_profile"), "lookup #" + i + " must load the duplicated join class once: " + sqls);
        }
    }

    // A join property name passed twice runs a single DELETE, checked and unchecked.
    @Test
    public void testDeleteJoinEntities_DuplicatePropNameRunsOneDelete() throws SQLException {
        final List<String> sqls = java.util.Collections.synchronizedList(new ArrayList<>());
        final DataSource recordingDs = sqlRecordingDataSource(sqls);
        final JoinUserDao uncheckedDao = JdbcUtil.createDao(JoinUserDao.class, recordingDs);
        final CheckedJoinUserDao checkedDao = JdbcUtil.createDao(CheckedJoinUserDao.class, recordingDs);

        final JoinUser a = seedUser("DupDelA", 1.0, 2.0);
        sqls.clear();
        assertEquals(2, uncheckedDao.deleteJoinEntities(a, List.of("orders", "orders")));
        assertEquals(1, countSql(sqls, "DELETE", "join_order"), sqls.toString());
        assertEquals(0, orderCountForUser(a.getId()));

        final JoinUser b = seedUser("DupDelB", 1.0, 2.0, 3.0);
        sqls.clear();
        assertEquals(3, checkedDao.deleteJoinEntities(b, List.of("orders", "orders")));
        assertEquals(1, countSql(sqls, "DELETE", "join_order"), sqls.toString());
        assertEquals(0, orderCountForUser(b.getId()));
    }

    // The referenced join key selected under another spelling ("USER_ID", "user_id" for the property userId) counts as
    // selected: it is not added again under its canonical name, and the fetched rows are still matched back to their source
    // entities (by the referenced key read from that column), for a batch (IN) select of several users and for one user.
    @Test
    public void testLoadJoinEntities_ReferencedKeySelectedUnderAnotherSpelling_MatchesRowsBack() throws SQLException {
        final JoinUser a = seedUser("SpellA", 1.0, 2.0);
        final JoinUser b = seedUser("SpellB", 3.0);
        final JoinUser c = seedUser("SpellC");
        final List<String> sqls = java.util.Collections.synchronizedList(new ArrayList<>());
        final JoinUserDao recordingDao = JdbcUtil.createDao(JoinUserDao.class, sqlRecordingDataSource(sqls));

        for (final String keySpelling : List.of("USER_ID", "user_id")) {
            final List<JoinUser> users = new ArrayList<>(List.of(userDao.getOrNull(a.getId()), userDao.getOrNull(b.getId()), userDao.getOrNull(c.getId())));
            sqls.clear();
            recordingDao.loadJoinEntities(users, "orders", List.of(keySpelling, "amount"));

            assertEquals(1, sqls.size(), sqls.toString());
            final String selectClause = sqls.get(0).substring(0, sqls.get(0).indexOf(" FROM "));
            assertEquals(2, selectClause.split(",").length, "the join key must not be selected twice: " + sqls);
            assertTrue(selectClause.contains(keySpelling), sqls.toString());

            assertEquals(List.of(1.0, 2.0), users.get(0).getOrders().stream().map(JoinOrder::getAmount).sorted().toList(), keySpelling);
            assertEquals(List.of(3.0), users.get(1).getOrders().stream().map(JoinOrder::getAmount).toList(), keySpelling);
            assertTrue(users.get(2).getOrders().isEmpty(), keySpelling);

            for (int i = 0; i < 2; i++) {
                for (final JoinOrder order : users.get(i).getOrders()) {
                    assertEquals(users.get(i).getId().longValue(), order.getUserId(), keySpelling);
                }
            }

            final List<JoinUser> single = new ArrayList<>(List.of(userDao.getOrNull(a.getId())));
            recordingDao.loadJoinEntities(single, "orders", List.of(keySpelling, "amount"));
            assertEquals(List.of(1.0, 2.0), single.get(0).getOrders().stream().map(JoinOrder::getAmount).sorted().toList(), keySpelling);

            final JoinUser one = userDao.getOrNull(b.getId());
            recordingDao.loadJoinEntities(one, "orders", List.of(keySpelling, "amount"));
            assertEquals(List.of(3.0), one.getOrders().stream().map(JoinOrder::getAmount).toList(), keySpelling);
            assertEquals(b.getId().longValue(), one.getOrders().get(0).getUserId(), keySpelling);
        }
    }

    private CompParent seedCompParent(final CompParentDao parentDao, final CompChildDao childDao, final long id, final String tenant, final String code,
            final String... notes) {
        final CompParent parent = new CompParent();
        parent.setId(id);
        parent.setTenant(tenant);
        parent.setCode(code);
        parentDao.insert(parent);

        long childId = id * 100;

        for (final String note : notes) {
            final CompChild child = new CompChild();
            child.setId(childId++);
            child.setTenant(tenant);
            child.setParentCode(code);
            child.setNote(note);
            childDao.insert(child);
        }

        return parent;
    }

    // A composite one-to-many join selects/deletes several source entities with one statement whose condition is the
    // single-entity condition repeated with OR. The select qualifies the columns with the referenced entity's table alias; the
    // delete has no alias to qualify them with.
    @Test
    public void testCompositeJoin_BatchSelectAndDeleteSql_EndToEnd() throws SQLException {
        final List<String> sqls = java.util.Collections.synchronizedList(new ArrayList<>());
        final DataSource recordingDs = sqlRecordingDataSource(sqls);
        final CompParentDao parentDao = JdbcUtil.createDao(CompParentDao.class, recordingDs);
        final CompChildDao childDao = JdbcUtil.createDao(CompChildDao.class, ds);

        final CompParent p1 = seedCompParent(parentDao, childDao, 1, "t1", "A", "t1-A-1", "t1-A-2");
        final CompParent p2 = seedCompParent(parentDao, childDao, 2, "t2", "A", "t2-A-1");
        final CompParent p3 = seedCompParent(parentDao, childDao, 3, "t1", "B", "t1-B-1");
        // Same tenant and code as no parent pair: must not be matched to p1 (t1, A) or p2 (t2, A).
        seedCompParent(parentDao, childDao, 4, "t2", "B", "t2-B-1");

        final List<CompParent> parents = new ArrayList<>(List.of(p1, p2, p3));
        sqls.clear();
        parentDao.loadJoinEntities(parents, "children");

        assertEquals(List.of("SELECT cc.id AS \"id\", cc.tenant AS \"tenant\", cc.parent_code AS \"parentCode\", cc.note AS \"note\" FROM comp_child cc"
                + " WHERE (((cc.tenant = ?) AND (cc.parent_code = ?)) OR ((cc.tenant = ?) AND (cc.parent_code = ?)) OR ((cc.tenant = ?) AND (cc.parent_code = ?)))"),
                sqls);
        assertEquals(List.of("t1-A-1", "t1-A-2"), p1.getChildren().stream().map(CompChild::getNote).sorted().toList());
        assertEquals(List.of("t2-A-1"), p2.getChildren().stream().map(CompChild::getNote).toList());
        assertEquals(List.of("t1-B-1"), p3.getChildren().stream().map(CompChild::getNote).toList());

        // With select columns that leave out the join keys, they are added in front for the matching.
        final List<CompParent> selected = new ArrayList<>(List.of(p1, p2));
        sqls.clear();
        parentDao.loadJoinEntities(selected, "children", List.of("note"));

        assertEquals(List.of("SELECT cc.tenant AS \"tenant\", cc.parent_code AS \"parentCode\", cc.note AS \"note\" FROM comp_child cc"
                + " WHERE (((cc.tenant = ?) AND (cc.parent_code = ?)) OR ((cc.tenant = ?) AND (cc.parent_code = ?)))"), sqls);
        assertEquals(List.of("t1-A-1", "t1-A-2"), selected.get(0).getChildren().stream().map(CompChild::getNote).sorted().toList());
        assertEquals(List.of("t2-A-1"), selected.get(1).getChildren().stream().map(CompChild::getNote).toList());

        sqls.clear();
        assertEquals(3, parentDao.deleteJoinEntities(List.of(p1, p2), "children"));

        assertEquals(List.of("DELETE FROM comp_child WHERE (((tenant = ?) AND (parent_code = ?)) OR ((tenant = ?) AND (parent_code = ?)))"), sqls);
        assertEquals(2, childDao.count(Filters.alwaysTrue()));
        assertEquals(List.of("t1-B-1", "t2-B-1"), childDao.list(Filters.alwaysTrue()).stream().map(CompChild::getNote).sorted().toList());
    }
}
