package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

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
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.ReadOnly;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.jdbc.Propagation;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.u.Optional;
import com.landawn.abacus.util.stream.Stream;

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

        // An invalid name is rejected before any task is submitted.
        final RejectAfterFirstExecutor executor = new RejectAfterFirstExecutor();

        try {
            assertThrows(IllegalArgumentException.class,
                    () -> userDao.loadJoinEntities(userDao.getOrNull(seeded.getId()), List.of("noSuchJoinProp", "orders"), executor));
            assertEquals(0, executor.submitted.get(), "no task was submitted");
        } finally {
            executor.awaitTasks();
        }
    }

    // Every join property name is validated before any parallel load or delete task is submitted.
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

    // Sequential multi-property loads and deletes validate every property name up front before modifying state or opening a nested transaction scope.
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

    // Parallel and sequential loadJoinEntitiesIfAbsent validate names and elements in the same order and report identical failures.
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

    // Parallel loadJoinEntitiesIfAbsent against real join metadata skips already-populated non-join properties and rejects absent ones before submitting tasks.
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

    // Parallel join tasks run inline only inside a transaction on the DAO's own DataSource; a transaction on another DataSource still uses the executor.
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

    // Waiting for already-submitted tasks survives an interrupt on the calling thread and restores the interrupt status afterward.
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

    // =========================================================================
    // Null element & disallowed null/default join-key integration fixtures/tests
    // =========================================================================

    @Table("jnk_user")
    public static class JnkUser {
        @Id
        private Long id;
        private String name;

        // Two join properties of the same type: deletes by join entity class cover both in one transaction scope.
        @JoinedBy("id=JnkOrder.userId")
        private List<JnkOrder> orders;
        @JoinedBy("id=JnkOrder.userId")
        private List<JnkOrder> backupOrders;

        public JnkUser() {
        }

        public JnkUser(final Long id) {
            this.id = id;
        }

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

        public List<JnkOrder> getOrders() {
            return orders;
        }

        public void setOrders(final List<JnkOrder> orders) {
            this.orders = orders;
        }

        public List<JnkOrder> getBackupOrders() {
            return backupOrders;
        }

        public void setBackupOrders(final List<JnkOrder> backupOrders) {
            this.backupOrders = backupOrders;
        }
    }

    @Table("jnk_order")
    public static class JnkOrder {
        @Id
        private Long id;
        private Long userId;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Long getUserId() {
            return userId;
        }

        public void setUserId(final Long userId) {
            this.userId = userId;
        }
    }

    public interface JnkUserDao extends CrudDao<JnkUser, Long, JnkUserDao>, CrudJoinEntityHelper<JnkUser, Long, JnkUserDao> {
    }

    public interface UncheckedJnkUserDao
            extends UncheckedCrudDao<JnkUser, Long, UncheckedJnkUserDao>, UncheckedCrudJoinEntityHelper<JnkUser, Long, UncheckedJnkUserDao> {
    }

    // Two join properties on different source keys: orders on id, address on addressId.
    @Table("jnk_addr_user")
    public static class JnkAddrUser {
        @Id
        private Long id;
        private Long addressId;

        @JoinedBy("id=JnkOrder.userId")
        private List<JnkOrder> orders;
        @JoinedBy("addressId=JnkAddress.id")
        private JnkAddress address;

        public JnkAddrUser() {
        }

        public JnkAddrUser(final Long id, final Long addressId) {
            this.id = id;
            this.addressId = addressId;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Long getAddressId() {
            return addressId;
        }

        public void setAddressId(final Long addressId) {
            this.addressId = addressId;
        }

        public List<JnkOrder> getOrders() {
            return orders;
        }

        public void setOrders(final List<JnkOrder> orders) {
            this.orders = orders;
        }

        public JnkAddress getAddress() {
            return address;
        }

        public void setAddress(final JnkAddress address) {
            this.address = address;
        }
    }

    @Table("jnk_address")
    public static class JnkAddress {
        @Id
        private Long id;
        private String street;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getStreet() {
            return street;
        }

        public void setStreet(final String street) {
            this.street = street;
        }
    }

    public interface JnkAddrUserDao extends CrudDao<JnkAddrUser, Long, JnkAddrUserDao>, CrudJoinEntityHelper<JnkAddrUser, Long, JnkAddrUserDao> {
    }

    public interface UncheckedJnkAddrUserDao
            extends UncheckedCrudDao<JnkAddrUser, Long, UncheckedJnkAddrUserDao>, UncheckedCrudJoinEntityHelper<JnkAddrUser, Long, UncheckedJnkAddrUserDao> {
    }

    // A join key read through its getter: no field is named after the property.
    public static class JnkGetterUser {
        final AtomicInteger idReads = new AtomicInteger();
        private Long userId;

        @JoinedBy("id=JnkOrder.userId")
        private List<JnkOrder> orders;

        public Long getId() {
            idReads.incrementAndGet();
            return userId;
        }

        public void setId(final Long id) {
            this.userId = id;
        }

        public List<JnkOrder> getOrders() {
            return orders;
        }

        public void setOrders(final List<JnkOrder> orders) {
            this.orders = orders;
        }
    }

    public interface StrictJnkGetterUserDao extends Dao<JnkGetterUser, StrictJnkGetterUserDao>, JoinEntityHelper<JnkGetterUser, StrictJnkGetterUserDao> {
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    public interface LenientJnkGetterUserDao extends Dao<JnkGetterUser, LenientJnkGetterUserDao>, JoinEntityHelper<JnkGetterUser, LenientJnkGetterUserDao> {
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    public interface LenientJnkUserDao extends CrudDao<JnkUser, Long, LenientJnkUserDao>, CrudJoinEntityHelper<JnkUser, Long, LenientJnkUserDao> {
    }

    // A join key computed by its getter: 1 on the first read and 2 on every later one.
    public static class JnkMovingUser {
        final AtomicInteger idReads = new AtomicInteger();

        @JoinedBy("id=JnkOrder.userId")
        private List<JnkOrder> orders;

        public Long getId() {
            return idReads.incrementAndGet() == 1 ? 1L : 2L;
        }

        public void setId(final Long id) {
            // Computed.
        }

        public List<JnkOrder> getOrders() {
            return orders;
        }

        public void setOrders(final List<JnkOrder> orders) {
            this.orders = orders;
        }
    }

    public interface JnkMovingUserDao extends Dao<JnkMovingUser, JnkMovingUserDao>, JoinEntityHelper<JnkMovingUser, JnkMovingUserDao> {
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    public interface LenientJnkMovingUserDao extends Dao<JnkMovingUser, LenientJnkMovingUserDao>, JoinEntityHelper<JnkMovingUser, LenientJnkMovingUserDao> {
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class NullElementAndNullKeyTests {

        private static final List<String> NAMES = List.of("orders", "backupOrders");
        private static final String NULL_KEY_MESSAGE = "The join property value can't be null or default for property: id";
        private static final String NULL_ADDRESS_KEY_MESSAGE = "The join property value can't be null or default for property: addressId";

        private JdbcDataSource jnkDs;
        private JnkUserDao checkedDao;
        private UncheckedJnkUserDao uncheckedDao;
        private JnkAddrUserDao checkedAddrDao;
        private UncheckedJnkAddrUserDao uncheckedAddrDao;

        @BeforeAll
        void initJnkDb() throws SQLException {
            jnkDs = new JdbcDataSource();
            jnkDs.setURL("jdbc:h2:mem:join_null_element_and_key_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

            try (Connection conn = jnkDs.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE jnk_user (id BIGINT PRIMARY KEY, name VARCHAR(64))");
                st.execute("CREATE TABLE jnk_order (id BIGINT PRIMARY KEY, user_id BIGINT)");
                st.execute("CREATE TABLE jnk_addr_user (id BIGINT PRIMARY KEY, address_id BIGINT)");
                st.execute("CREATE TABLE jnk_address (id BIGINT PRIMARY KEY, street VARCHAR(64))");
            }

            checkedDao = JdbcUtil.createDao(JnkUserDao.class, jnkDs);
            uncheckedDao = JdbcUtil.createDao(UncheckedJnkUserDao.class, jnkDs);
            checkedAddrDao = JdbcUtil.createDao(JnkAddrUserDao.class, jnkDs);
            uncheckedAddrDao = JdbcUtil.createDao(UncheckedJnkAddrUserDao.class, jnkDs);
        }

        @AfterAll
        void shutdownJnkDb() throws SQLException {
            try (Connection conn = jnkDs.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("SHUTDOWN");
            }
        }

        @BeforeEach
        void seedJnk() throws SQLException {
            try (Connection conn = jnkDs.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("DELETE FROM jnk_order");
                st.execute("DELETE FROM jnk_user");
                st.execute("DELETE FROM jnk_address");
                st.execute("INSERT INTO jnk_user (id, name) VALUES (1, 'u1'), (2, 'u2')");
                st.execute("INSERT INTO jnk_order (id, user_id) VALUES (10, 1), (11, 1), (20, 2)");
                st.execute("INSERT INTO jnk_address (id, street) VALUES (5, 'main')");
            }
        }

        private int orderCount() throws SQLException {
            return count("jnk_order");
        }

        private int count(final String table) throws SQLException {
            try (Connection conn = jnkDs.getConnection();
                 Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
                rs.next();
                return rs.getInt(1);
            }
        }

        private static final class CountingExecutor implements Executor {
            final AtomicInteger submitted = new AtomicInteger();

            @Override
            public void execute(final Runnable command) {
                submitted.incrementAndGet();
                command.run();
            }
        }

        private static final Executor REJECTING_EXECUTOR = command -> {
            throw new RejectedExecutionException("no task expected");
        };

        private interface ParallelCall {
            void call(Collection<JnkUser> entities, Executor executor) throws Exception;
        }

        private interface ExecutorCall {
            void call(Executor executor) throws Exception;
        }

        private List<ParallelCall> parallelCallsOfSeveralNames() {
            return List.of((entities, executor) -> checkedDao.loadJoinEntities(entities, NAMES, executor),
                    (entities, executor) -> uncheckedDao.loadJoinEntities(entities, NAMES, executor),
                    (entities, executor) -> checkedDao.deleteJoinEntities(entities, NAMES, executor),
                    (entities, executor) -> uncheckedDao.deleteJoinEntities(entities, NAMES, executor),
                    (entities, executor) -> checkedDao.loadAllJoinEntities(entities, executor),
                    (entities, executor) -> uncheckedDao.loadAllJoinEntities(entities, executor),
                    (entities, executor) -> checkedDao.deleteAllJoinEntities(entities, executor),
                    (entities, executor) -> uncheckedDao.deleteAllJoinEntities(entities, executor));
        }

        private void assertNullKeyRejected(final String label, final Executable call) {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call, label);
            assertTrue(e.getMessage().startsWith(NULL_KEY_MESSAGE), label + ": " + e.getMessage());
        }

        private void assertNullAddressKeyRejected(final String label, final Executable call) {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call, label);
            assertTrue(e.getMessage().startsWith(NULL_ADDRESS_KEY_MESSAGE), label + ": " + e.getMessage());
            assertEquals(0, e.getSuppressed().length, label + ": no duplicate rejection of another task");
        }

        @Test
        void parallelOverloadsOfSeveralNames_nullElementRejectedBeforeAnyTaskIsSubmitted() throws Exception {
            for (final Collection<JnkUser> withNull : List.of(Arrays.asList(new JnkUser(1L), null), Arrays.asList(null, new JnkUser(1L)))) {
                int callIndex = 0;

                for (final ParallelCall call : parallelCallsOfSeveralNames()) {
                    final String label = "call " + callIndex++;
                    final CountingExecutor executor = new CountingExecutor();

                    final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> call.call(withNull, executor), label);

                    assertEquals(0, executor.submitted.get(), label + ": no task is submitted for a collection with a null element");
                    assertEquals(0, e.getSuppressed().length, label + ": no duplicate rejection of another task");
                    assertTrue(e.getMessage().contains("'entities'"), label + ": " + e.getMessage());

                    assertThrows(IllegalArgumentException.class, () -> call.call(withNull, REJECTING_EXECUTOR), label);
                }

                assertEquals(3, orderCount(), "nothing was deleted");
            }
        }

        @Test
        void parallelOverloadsOfSeveralNames_otherChecksAndValidCalls() throws Exception {
            final List<JnkUser> withNull = Arrays.asList(new JnkUser(1L), null);
            final List<String> invalidNames = List.of("orders", "noSuchJoinProp");

            for (final Executable call : List.<Executable> of(() -> checkedDao.loadJoinEntities(withNull, invalidNames, REJECTING_EXECUTOR),
                    () -> uncheckedDao.loadJoinEntities(withNull, invalidNames, REJECTING_EXECUTOR),
                    () -> checkedDao.deleteJoinEntities(withNull, invalidNames, REJECTING_EXECUTOR),
                    () -> uncheckedDao.deleteJoinEntities(withNull, invalidNames, REJECTING_EXECUTOR))) {
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call);
                assertTrue(e.getMessage().contains("noSuchJoinProp"), e.getMessage());
            }

            final List<JnkUser> users = List.of(new JnkUser(1L), new JnkUser(2L));
            final CountingExecutor loadExecutor = new CountingExecutor();

            checkedDao.loadJoinEntities(users, List.of("orders", "backupOrders", "orders"), loadExecutor);

            assertEquals(2, loadExecutor.submitted.get(), "one task per distinct name");
            assertEquals(2, users.get(0).getOrders().size());
            assertEquals(1, users.get(1).getBackupOrders().size());

            final CountingExecutor deleteExecutor = new CountingExecutor();

            assertEquals(3, uncheckedDao.deleteJoinEntities(users, NAMES, deleteExecutor));
            assertEquals(2, deleteExecutor.submitted.get());
            assertEquals(0, orderCount());
        }

        @Test
        void sequentialDeletesOfSeveralProperties_nullJoinKeyLeavesCallerTransactionActive() throws Exception {
            final JnkUser noId = new JnkUser();
            final JnkUser seeded = new JnkUser(1L);
            final List<JnkUser> withNoId = List.of(seeded, noId);
            final SqlTransaction tran = JdbcUtil.beginTransaction(jnkDs);

            try {
                assertNullKeyRejected("checked entity names", () -> checkedDao.deleteJoinEntities(noId, NAMES));
                assertNullKeyRejected("unchecked entity names", () -> uncheckedDao.deleteJoinEntities(noId, NAMES));
                assertNullKeyRejected("checked entity class", () -> checkedDao.deleteJoinEntities(noId, JnkOrder.class));
                assertNullKeyRejected("unchecked entity class", () -> uncheckedDao.deleteJoinEntities(noId, JnkOrder.class));
                assertNullKeyRejected("checked entity all", () -> checkedDao.deleteAllJoinEntities(noId));
                assertNullKeyRejected("unchecked entity all", () -> uncheckedDao.deleteAllJoinEntities(noId));

                assertNullKeyRejected("checked entities names", () -> checkedDao.deleteJoinEntities(withNoId, NAMES));
                assertNullKeyRejected("unchecked entities names", () -> uncheckedDao.deleteJoinEntities(withNoId, NAMES));
                assertNullKeyRejected("checked entities class", () -> checkedDao.deleteJoinEntities(withNoId, JnkOrder.class));
                assertNullKeyRejected("unchecked entities class", () -> uncheckedDao.deleteJoinEntities(withNoId, JnkOrder.class));
                assertNullKeyRejected("checked entities all", () -> checkedDao.deleteAllJoinEntities(withNoId));
                assertNullKeyRejected("unchecked entities all", () -> uncheckedDao.deleteAllJoinEntities(withNoId));

                assertNullKeyRejected("checked entity names executor", () -> checkedDao.deleteJoinEntities(noId, NAMES, REJECTING_EXECUTOR));
                assertNullKeyRejected("unchecked entities names executor", () -> uncheckedDao.deleteJoinEntities(withNoId, NAMES, REJECTING_EXECUTOR));
                assertNullKeyRejected("checked entities all executor", () -> checkedDao.deleteAllJoinEntities(withNoId, REJECTING_EXECUTOR));

                assertNullKeyRejected("checked entity name", () -> checkedDao.deleteJoinEntities(noId, "orders"));
                assertNullKeyRejected("unchecked single entity name", () -> uncheckedDao.deleteJoinEntities(List.of(noId), "orders"));

                assertEquals(SqlTransaction.Status.ACTIVE, tran.status(), "no delete ran in a nested scope: the transaction is not rollback-only");
                assertEquals(3, orderCount(), "nothing was deleted");

                tran.commit();
            } finally {
                tran.rollbackIfNotCommitted();
            }

            assertEquals(3, orderCount());
        }

        @Test
        void sequentialDeleteOfOnePropertyForSeveralEntities_nullJoinKeyLeavesCallerTransactionActive() throws Exception {
            final List<JnkUser> withNoId = List.of(new JnkUser(1L), new JnkUser());
            final SqlTransaction tran = JdbcUtil.beginTransaction(jnkDs);

            try {
                assertNullKeyRejected("checked entities name", () -> checkedDao.deleteJoinEntities(withNoId, "orders"));
                assertNullKeyRejected("unchecked entities name", () -> uncheckedDao.deleteJoinEntities(withNoId, "orders"));
                assertNullKeyRejected("checked entities one distinct name", () -> checkedDao.deleteJoinEntities(withNoId, List.of("orders", "orders")));

                assertEquals(SqlTransaction.Status.ACTIVE, tran.status(), "no delete ran in a nested scope: the transaction is not rollback-only");
                assertEquals(3, orderCount(), "nothing was deleted");

                tran.commit();
            } finally {
                tran.rollbackIfNotCommitted();
            }
        }

        @Test
        void sequentialDeletesOfSeveralProperties_validKeysStillDelete() throws Exception {
            final SqlTransaction tran = JdbcUtil.beginTransaction(jnkDs);

            try {
                assertEquals(2, checkedDao.deleteJoinEntities(new JnkUser(1L), NAMES));
                assertEquals(1, uncheckedDao.deleteJoinEntities(List.of(new JnkUser(2L), new JnkUser(1L)), JnkOrder.class));
                assertEquals(SqlTransaction.Status.ACTIVE, tran.status());

                tran.commit();
            } finally {
                tran.rollbackIfNotCommitted();
            }

            assertEquals(0, orderCount());
        }

        @Test
        void conditionalLoadValidatesTheOnlyMissingJoinBeforeSubmittingItsTask() {
            final List<String> names = List.of("orders", "address");
            final JnkAddrUser user = new JnkAddrUser(1L, null);
            user.setOrders(List.of());
            final List<JnkAddrUser> users = List.of(user);

            assertNullAddressKeyRejected("checked entity", () -> checkedAddrDao.loadJoinEntitiesIfAbsent(user, names, REJECTING_EXECUTOR));
            assertNullAddressKeyRejected("checked collection", () -> checkedAddrDao.loadJoinEntitiesIfAbsent(users, names, REJECTING_EXECUTOR));
            assertNullAddressKeyRejected("unchecked entity", () -> uncheckedAddrDao.loadJoinEntitiesIfAbsent(user, names, REJECTING_EXECUTOR));
            assertNullAddressKeyRejected("unchecked collection", () -> uncheckedAddrDao.loadJoinEntitiesIfAbsent(users, names, REJECTING_EXECUTOR));
            assertNullAddressKeyRejected("all checked", () -> checkedAddrDao.loadAllJoinEntitiesIfAbsent(user, REJECTING_EXECUTOR));
            assertNullAddressKeyRejected("all unchecked", () -> uncheckedAddrDao.loadAllJoinEntitiesIfAbsent(users, REJECTING_EXECUTOR));
        }

        @Test
        @SuppressWarnings("deprecation")
        void parallelOverloadsOfSeveralProperties_nullKeyOfOnePropertyRejectedBeforeAnyTaskIsSubmitted() throws Exception {
            final List<String> names = List.of("orders", "address");
            final JnkAddrUser noAddress = new JnkAddrUser(1L, null);
            final List<JnkAddrUser> withNoAddress = List.of(new JnkAddrUser(2L, 5L), noAddress);
            final List<ExecutorCall> calls = List.of(executor -> checkedAddrDao.deleteJoinEntities(noAddress, names, executor),
                    executor -> uncheckedAddrDao.deleteJoinEntities(noAddress, names, executor),
                    executor -> checkedAddrDao.deleteJoinEntities(withNoAddress, names, executor),
                    executor -> uncheckedAddrDao.deleteJoinEntities(withNoAddress, names, executor),
                    executor -> checkedAddrDao.deleteAllJoinEntities(noAddress, executor),
                    executor -> uncheckedAddrDao.deleteAllJoinEntities(noAddress, executor),
                    executor -> checkedAddrDao.deleteAllJoinEntities(withNoAddress, executor),
                    executor -> uncheckedAddrDao.deleteAllJoinEntities(withNoAddress, executor),
                    executor -> checkedAddrDao.loadJoinEntities(noAddress, names, executor),
                    executor -> uncheckedAddrDao.loadJoinEntities(noAddress, names, executor),
                    executor -> checkedAddrDao.loadJoinEntities(withNoAddress, names, executor),
                    executor -> uncheckedAddrDao.loadJoinEntities(withNoAddress, names, executor),
                    executor -> checkedAddrDao.loadAllJoinEntities(noAddress, executor), executor -> uncheckedAddrDao.loadAllJoinEntities(noAddress, executor),
                    executor -> checkedAddrDao.loadAllJoinEntities(withNoAddress, executor),
                    executor -> uncheckedAddrDao.loadAllJoinEntities(withNoAddress, executor));
            int callIndex = 0;

            for (final ExecutorCall call : calls) {
                final String label = "call " + callIndex++;
                final CountingExecutor executor = new CountingExecutor();

                assertNullAddressKeyRejected(label, () -> call.call(executor));
                assertEquals(0, executor.submitted.get(), label + ": no task is submitted");
                assertNullAddressKeyRejected(label + " (rejecting executor)", () -> call.call(REJECTING_EXECUTOR));
                assertEquals(3, orderCount(), label + ": no order was deleted");
                assertEquals(1, count("jnk_address"), label + ": no address was deleted");

                for (final JnkAddrUser user : withNoAddress) {
                    assertNull(user.getOrders(), label + ": no join was loaded");
                    assertNull(user.getAddress(), label + ": no join was loaded");
                }
            }

            callIndex = 0;

            for (final Executable call : List.<Executable> of(() -> checkedAddrDao.deleteJoinEntities(noAddress, names, true),
                    () -> uncheckedAddrDao.deleteJoinEntities(noAddress, names, true), () -> checkedAddrDao.deleteJoinEntities(withNoAddress, names, true),
                    () -> uncheckedAddrDao.deleteJoinEntities(withNoAddress, names, true), () -> checkedAddrDao.deleteAllJoinEntities(noAddress, true),
                    () -> uncheckedAddrDao.deleteAllJoinEntities(noAddress, true), () -> checkedAddrDao.deleteAllJoinEntities(withNoAddress, true),
                    () -> uncheckedAddrDao.deleteAllJoinEntities(withNoAddress, true), () -> checkedAddrDao.loadJoinEntities(noAddress, names, true),
                    () -> uncheckedAddrDao.loadJoinEntities(withNoAddress, names, true), () -> checkedAddrDao.loadAllJoinEntities(withNoAddress, true),
                    () -> uncheckedAddrDao.loadAllJoinEntities(noAddress, true))) {
                final String label = "inParallel call " + callIndex++;

                assertNullAddressKeyRejected(label, call);
                assertEquals(3, orderCount(), label + ": no order was deleted");
                assertEquals(1, count("jnk_address"), label + ": no address was deleted");
                assertNull(noAddress.getOrders(), label + ": no join was loaded");
            }

            final CountingExecutor executor = new CountingExecutor();
            final JnkAddrUser withAddress = new JnkAddrUser(1L, 5L);

            checkedAddrDao.loadJoinEntities(withAddress, names, executor);
            assertEquals(2, withAddress.getOrders().size());
            assertEquals("main", withAddress.getAddress().getStreet());

            assertEquals(3, uncheckedAddrDao.deleteJoinEntities(withAddress, names, executor));
            assertEquals(4, executor.submitted.get());
            assertEquals(1, orderCount());
            assertEquals(0, count("jnk_address"));
        }

        @Test
        void sourceSelectPropNames_nullEmptyOrBlankNameRejectedUpFront() throws SQLException {
            final Condition cond = Filters.eq("id", 1L);
            final List<Class<?>> classes = List.of(JnkOrder.class);

            for (final Collection<String> names : List.<Collection<String>> of(Arrays.asList("id", " "), Arrays.asList("id", ""), Arrays.asList("id", null))) {
                final List<Executable> calls = List.of(() -> checkedDao.findFirst(names, JnkOrder.class, cond),
                        () -> checkedDao.findFirst(names, classes, cond), () -> checkedDao.findFirst(names, true, cond),
                        () -> checkedDao.findFirst(names, false, cond), () -> checkedDao.findOnlyOne(names, JnkOrder.class, cond),
                        () -> checkedDao.findOnlyOne(names, classes, cond), () -> checkedDao.findOnlyOne(names, true, cond),
                        () -> checkedDao.findOnlyOne(names, false, cond), () -> checkedDao.list(names, JnkOrder.class, cond),
                        () -> checkedDao.list(names, classes, cond), () -> checkedDao.list(names, true, cond), () -> checkedDao.list(names, false, cond),
                        () -> checkedDao.stream(names, JnkOrder.class, cond), () -> checkedDao.stream(names, classes, cond),
                        () -> checkedDao.stream(names, List.<Class<?>> of(), cond), () -> checkedDao.stream(names, true, cond),
                        () -> checkedDao.stream(names, false, cond), () -> checkedDao.get(1L, names, JnkOrder.class), () -> checkedDao.get(1L, names, classes),
                        () -> checkedDao.get(1L, names, true), () -> checkedDao.get(1L, names, false), () -> checkedDao.getOrNull(1L, names, JnkOrder.class),
                        () -> checkedDao.getOrNull(1L, names, classes), () -> checkedDao.getOrNull(1L, names, true),
                        () -> checkedDao.getOrNull(1L, names, false), () -> uncheckedDao.findFirst(names, JnkOrder.class, cond),
                        () -> uncheckedDao.findFirst(names, classes, cond), () -> uncheckedDao.findFirst(names, true, cond),
                        () -> uncheckedDao.findFirst(names, false, cond), () -> uncheckedDao.findOnlyOne(names, JnkOrder.class, cond),
                        () -> uncheckedDao.findOnlyOne(names, classes, cond), () -> uncheckedDao.findOnlyOne(names, true, cond),
                        () -> uncheckedDao.findOnlyOne(names, false, cond), () -> uncheckedDao.list(names, JnkOrder.class, cond),
                        () -> uncheckedDao.list(names, classes, cond), () -> uncheckedDao.list(names, true, cond), () -> uncheckedDao.list(names, false, cond),
                        () -> uncheckedDao.stream(names, JnkOrder.class, cond), () -> uncheckedDao.stream(names, classes, cond),
                        () -> uncheckedDao.stream(names, true, cond), () -> uncheckedDao.get(1L, names, JnkOrder.class),
                        () -> uncheckedDao.get(1L, names, classes), () -> uncheckedDao.get(1L, names, true), () -> uncheckedDao.get(1L, names, false),
                        () -> uncheckedDao.getOrNull(1L, names, JnkOrder.class), () -> uncheckedDao.getOrNull(1L, names, classes),
                        () -> uncheckedDao.getOrNull(1L, names, true), () -> uncheckedDao.getOrNull(1L, names, false));
                int callIndex = 0;

                for (final Executable call : calls) {
                    final String label = "call " + callIndex++ + " with " + names;
                    final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call, label);

                    assertTrue(e.getMessage().contains("'sourceSelectPropNames'"), label + ": " + e.getMessage());
                }
            }

            final JnkUser user = checkedDao.findFirst(List.of("name"), JnkOrder.class, cond).orElseThrow();
            assertEquals(2, user.getOrders().size());
            assertFalse(uncheckedDao.list(List.of("name"), true, cond).isEmpty());
        }

        // The checked key is the one that is bound, and by which a batch assigns the loaded rows. With a second read, a delete
        // removed the rows of another owner than the one that was checked.
        @ParameterizedTest(name = "lenient = {0}, owners = {1}")
        @CsvSource({ "false, 0", "false, 1", "false, 2", "true, 0", "true, 1", "true, 2" })
        void joinKeyIsReadOnceForTheCheckAndTheStatement(final boolean lenient, final int owners) throws SQLException {
            final JoinEntityHelper<JnkMovingUser, ?> dao = lenient ? JdbcUtil.createDao(LenientJnkMovingUserDao.class, jnkDs)
                    : JdbcUtil.createDao(JnkMovingUserDao.class, jnkDs);
            final List<JnkMovingUser> loaded = List.of(new JnkMovingUser(), new JnkMovingUser()).subList(0, Math.max(owners, 1));
            final List<JnkMovingUser> deleted = List.of(new JnkMovingUser(), new JnkMovingUser()).subList(0, Math.max(owners, 1));

            if (owners == 0) { // the overload for a single entity
                dao.loadJoinEntities(loaded.get(0), "orders");
            } else {
                dao.loadJoinEntities(loaded, "orders");
            }

            for (final JnkMovingUser user : loaded) {
                assertEquals(Set.of(10L, 11L), user.getOrders().stream().map(JnkOrder::getId).collect(Collectors.toSet()));
                assertEquals(1, user.idReads.get());
            }

            assertEquals(2, owners == 0 ? dao.deleteJoinEntities(deleted.get(0), "orders") : dao.deleteJoinEntities(deleted, "orders"));
            assertEquals(1, orderCount(), "the order of owner 2 is left");
            deleted.forEach(user -> assertEquals(1, user.idReads.get()));
        }

        // One DELETE removed the rows of both owners when the getter returned another key for the second mention.
        @ParameterizedTest(name = "lenient = {0}")
        @ValueSource(booleans = { false, true })
        void ownerListedTwice_hasOneJoinKey(final boolean lenient) throws SQLException {
            final JoinEntityHelper<JnkMovingUser, ?> dao = lenient ? JdbcUtil.createDao(LenientJnkMovingUserDao.class, jnkDs)
                    : JdbcUtil.createDao(JnkMovingUserDao.class, jnkDs);
            final JnkMovingUser loaded = new JnkMovingUser();
            final JnkMovingUser deleted = new JnkMovingUser();

            dao.loadJoinEntities(List.of(loaded, loaded), "orders");
            assertEquals(Set.of(10L, 11L), loaded.getOrders().stream().map(JnkOrder::getId).collect(Collectors.toSet()));
            assertEquals(1, loaded.idReads.get());

            assertEquals(2, dao.deleteJoinEntities(List.of(deleted, deleted), "orders"));
            assertEquals(1, orderCount(), "the order of owner 2 is left");
            assertEquals(1, deleted.idReads.get());
        }

        @Test
        void joinInfoCheckJoinKeys() {
            final JoinInfo ordersJoin = JoinInfo.getPropJoinInfo(JnkUserDao.class, JnkUser.class, "jnk_user", "orders");

            ordersJoin.checkJoinKeys(new JnkUser(1L));
            ordersJoin.checkAllJoinKeys(List.of(new JnkUser(1L), new JnkUser(2L)));
            ordersJoin.checkAllJoinKeys(List.of());

            assertNullKeyRejected("null key", () -> ordersJoin.checkJoinKeys(new JnkUser()));
            assertNullKeyRejected("null key of an element", () -> ordersJoin.checkAllJoinKeys(List.of(new JnkUser(1L), new JnkUser())));
            assertThrows(IllegalArgumentException.class, () -> ordersJoin.checkJoinKeys(null));
            assertThrows(IllegalArgumentException.class, () -> ordersJoin.checkAllJoinKeys(null));
            assertThrows(IllegalArgumentException.class, () -> ordersJoin.checkAllJoinKeys(Arrays.asList(new JnkUser(1L), null)));

            final JoinInfo lenientJoin = JoinInfo.getPropJoinInfo(LenientJnkUserDao.class, JnkUser.class, "jnk_user", "orders");

            lenientJoin.checkJoinKeys(new JnkUser());
            lenientJoin.checkAllJoinKeys(List.of(new JnkUser(1L), new JnkUser()));

            final JoinInfo strictGetterJoin = JoinInfo.getPropJoinInfo(StrictJnkGetterUserDao.class, JnkGetterUser.class, "jnk_getter_user", "orders");
            final JoinInfo lenientGetterJoin = JoinInfo.getPropJoinInfo(LenientJnkGetterUserDao.class, JnkGetterUser.class, "jnk_getter_user", "orders");
            final JnkGetterUser getterUser = new JnkGetterUser();
            getterUser.setId(1L);

            strictGetterJoin.checkJoinKeys(getterUser);
            assertEquals(1, getterUser.idReads.get(), "the strict check reads the key");

            lenientGetterJoin.checkJoinKeys(getterUser);
            lenientGetterJoin.checkAllJoinKeys(List.of(getterUser, getterUser));
            assertEquals(1, getterUser.idReads.get(), "the lenient check reads no key");

            assertThrows(IllegalArgumentException.class, () -> lenientGetterJoin.checkJoinKeys(null));
            assertThrows(IllegalArgumentException.class, () -> lenientGetterJoin.checkAllJoinKeys(Arrays.asList(getterUser, null)));
            assertThrows(IllegalArgumentException.class, () -> lenientGetterJoin.checkAllJoinKeys(null));
        }
    }

    // =========================================================================
    // Partial joinSelectPropNames integration fixtures & tests
    // =========================================================================

    @Table("jsp_user")
    public static class JspUser {
        @Id
        private Long id;
        private String name;

        @JoinedBy("id=JspOrder.userId")
        private List<JspOrder> orders;

        @JoinedBy("id=JspUserRoleLink.userId, JspUserRoleLink.roleId=id")
        private List<JspRole> roles;

        public JspUser() {
        }

        public JspUser(final Long id) {
            this.id = id;
        }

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

        public List<JspOrder> getOrders() {
            return orders;
        }

        public void setOrders(final List<JspOrder> orders) {
            this.orders = orders;
        }

        public List<JspRole> getRoles() {
            return roles;
        }

        public void setRoles(final List<JspRole> roles) {
            this.roles = roles;
        }
    }

    @Table("jsp_order")
    public static class JspOrder {
        @Id
        private Long id;
        private Long userId;
        private Double amount;
        private String note;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Long getUserId() {
            return userId;
        }

        public void setUserId(final Long userId) {
            this.userId = userId;
        }

        public Double getAmount() {
            return amount;
        }

        public void setAmount(final Double amount) {
            this.amount = amount;
        }

        public String getNote() {
            return note;
        }

        public void setNote(final String note) {
            this.note = note;
        }
    }

    @Table("jsp_role")
    public static class JspRole {
        @Id
        private Long id;
        private String name;
        private String note;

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

        public String getNote() {
            return note;
        }

        public void setNote(final String note) {
            this.note = note;
        }
    }

    public interface JspUserDao extends CrudDao<JspUser, Long, JspUserDao>, CrudJoinEntityHelper<JspUser, Long, JspUserDao> {
    }

    public interface UncheckedJspUserDao
            extends UncheckedCrudDao<JspUser, Long, UncheckedJspUserDao>, UncheckedCrudJoinEntityHelper<JspUser, Long, UncheckedJspUserDao> {
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class SelectPropNamesTests {

        private static final String BLANK_NAME_MESSAGE = "'joinSelectPropNames' cannot contain a null, empty or blank property name: ";

        private JdbcDataSource jspDs;
        private JspUserDao checkedDao;
        private UncheckedJspUserDao uncheckedDao;

        private interface Loader {
            void load(JspUser entity, String joinEntityPropName, Collection<String> joinSelectPropNames) throws Exception;

            void load(Collection<JspUser> entities, String joinEntityPropName, Collection<String> joinSelectPropNames) throws Exception;

            void load(JspUser entity, Class<?> joinEntityClass, Collection<String> joinSelectPropNames) throws Exception;

            void load(Collection<JspUser> entities, Class<?> joinEntityClass, Collection<String> joinSelectPropNames) throws Exception;

            void loadIfAbsent(JspUser entity, String joinEntityPropName, Collection<String> joinSelectPropNames) throws Exception;

            void loadIfAbsent(Collection<JspUser> entities, String joinEntityPropName, Collection<String> joinSelectPropNames) throws Exception;

            void loadIfAbsent(JspUser entity, Class<?> joinEntityClass, Collection<String> joinSelectPropNames) throws Exception;

            void loadIfAbsent(Collection<JspUser> entities, Class<?> joinEntityClass, Collection<String> joinSelectPropNames) throws Exception;
        }

        @BeforeAll
        void initJspDb() throws SQLException {
            jspDs = new JdbcDataSource();
            jspDs.setURL("jdbc:h2:mem:join_select_prop_names_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

            try (Connection conn = jspDs.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE jsp_user (id BIGINT PRIMARY KEY, name VARCHAR(64))");
                st.execute("CREATE TABLE jsp_order (id BIGINT PRIMARY KEY, user_id BIGINT, amount DOUBLE, note VARCHAR(64))");
                st.execute("CREATE TABLE jsp_role (id BIGINT PRIMARY KEY, name VARCHAR(64), note VARCHAR(64))");
                st.execute("CREATE TABLE jsp_user_role_link (user_id BIGINT, role_id BIGINT)");

                st.execute("INSERT INTO jsp_user (id, name) VALUES (1, 'u1'), (2, 'u2'), (3, 'u3')");
                st.execute("INSERT INTO jsp_order (id, user_id, amount, note) VALUES (10, 1, 1.5, 'a'), (11, 1, 2.5, 'b'), (20, 2, 3.5, 'c')");
                st.execute("INSERT INTO jsp_role (id, name, note) VALUES (100, 'admin', 'x'), (101, 'dev', 'y')");
                st.execute("INSERT INTO jsp_user_role_link (user_id, role_id) VALUES (1, 100), (1, 101), (2, 101)");
            }

            checkedDao = JdbcUtil.createDao(JspUserDao.class, jspDs);
            uncheckedDao = JdbcUtil.createDao(UncheckedJspUserDao.class, jspDs);
        }

        @AfterAll
        void shutdownJspDb() throws SQLException {
            try (Connection conn = jspDs.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("SHUTDOWN");
            }
        }

        private List<Loader> loaders() {
            final Loader checked = new Loader() {
                @Override
                public void load(final JspUser entity, final String name, final Collection<String> select) throws Exception {
                    checkedDao.loadJoinEntities(entity, name, select);
                }

                @Override
                public void load(final Collection<JspUser> entities, final String name, final Collection<String> select) throws Exception {
                    checkedDao.loadJoinEntities(entities, name, select);
                }

                @Override
                public void load(final JspUser entity, final Class<?> cls, final Collection<String> select) throws Exception {
                    checkedDao.loadJoinEntities(entity, cls, select);
                }

                @Override
                public void load(final Collection<JspUser> entities, final Class<?> cls, final Collection<String> select) throws Exception {
                    checkedDao.loadJoinEntities(entities, cls, select);
                }

                @Override
                public void loadIfAbsent(final JspUser entity, final String name, final Collection<String> select) throws Exception {
                    checkedDao.loadJoinEntitiesIfAbsent(entity, name, select);
                }

                @Override
                public void loadIfAbsent(final Collection<JspUser> entities, final String name, final Collection<String> select) throws Exception {
                    checkedDao.loadJoinEntitiesIfAbsent(entities, name, select);
                }

                @Override
                public void loadIfAbsent(final JspUser entity, final Class<?> cls, final Collection<String> select) throws Exception {
                    checkedDao.loadJoinEntitiesIfAbsent(entity, cls, select);
                }

                @Override
                public void loadIfAbsent(final Collection<JspUser> entities, final Class<?> cls, final Collection<String> select) throws Exception {
                    checkedDao.loadJoinEntitiesIfAbsent(entities, cls, select);
                }
            };

            final Loader unchecked = new Loader() {
                @Override
                public void load(final JspUser entity, final String name, final Collection<String> select) {
                    uncheckedDao.loadJoinEntities(entity, name, select);
                }

                @Override
                public void load(final Collection<JspUser> entities, final String name, final Collection<String> select) {
                    uncheckedDao.loadJoinEntities(entities, name, select);
                }

                @Override
                public void load(final JspUser entity, final Class<?> cls, final Collection<String> select) {
                    uncheckedDao.loadJoinEntities(entity, cls, select);
                }

                @Override
                public void load(final Collection<JspUser> entities, final Class<?> cls, final Collection<String> select) {
                    uncheckedDao.loadJoinEntities(entities, cls, select);
                }

                @Override
                public void loadIfAbsent(final JspUser entity, final String name, final Collection<String> select) {
                    uncheckedDao.loadJoinEntitiesIfAbsent(entity, name, select);
                }

                @Override
                public void loadIfAbsent(final Collection<JspUser> entities, final String name, final Collection<String> select) {
                    uncheckedDao.loadJoinEntitiesIfAbsent(entities, name, select);
                }

                @Override
                public void loadIfAbsent(final JspUser entity, final Class<?> cls, final Collection<String> select) {
                    uncheckedDao.loadJoinEntitiesIfAbsent(entity, cls, select);
                }

                @Override
                public void loadIfAbsent(final Collection<JspUser> entities, final Class<?> cls, final Collection<String> select) {
                    uncheckedDao.loadJoinEntitiesIfAbsent(entities, cls, select);
                }
            };

            return List.of(checked, unchecked);
        }

        private void assertOrdersWithAmountAndKeyOnly(final JspUser user, final int expectedCount) {
            assertNotNull(user.getOrders(), "orders of user " + user.getId());
            assertEquals(expectedCount, user.getOrders().size(), "orders of user " + user.getId());

            for (final JspOrder order : user.getOrders()) {
                assertEquals(user.getId(), order.getUserId(), "the referenced join key is selected with a partial selection");
                assertNotNull(order.getAmount());
                assertNull(order.getId(), "no other column is added to the selection");
                assertNull(order.getNote(), "no other column is added to the selection");
            }
        }

        private void assertRolesWithNameAndKeyOnly(final JspUser user, final int expectedCount) {
            assertNotNull(user.getRoles(), "roles of user " + user.getId());
            assertEquals(expectedCount, user.getRoles().size(), "roles of user " + user.getId());

            for (final JspRole role : user.getRoles()) {
                assertNotNull(role.getId(), "the referenced join key is selected with a partial selection");
                assertNotNull(role.getName());
                assertNull(role.getNote(), "no other column is added to the selection");
            }
        }

        private String selectList(final String sql) {
            return sql.substring("SELECT ".length(), sql.indexOf(" FROM "));
        }

        private int selectedColumnCount(final String sql, final String columnName) {
            int count = 0;

            for (final String item : selectList(sql).split(",")) {
                final String column = item.trim().split(" ")[0];

                if (column.equalsIgnoreCase(columnName)) {
                    count++;
                }
            }

            return count;
        }

        private void assertBlankNameRejected(final Collection<String> select, final Executable call) {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call);
            assertEquals(BLANK_NAME_MESSAGE + select, e.getMessage());
        }

        @Test
        void oneParent_partialSelectionPopulatesReferencedKey_oneToMany() throws Exception {
            final List<String> select = List.of("amount");

            for (final Loader loader : loaders()) {
                final JspUser byEntity = new JspUser(1L);
                loader.load(byEntity, "orders", select);
                assertOrdersWithAmountAndKeyOnly(byEntity, 2);

                final JspUser byCollection = new JspUser(1L);
                loader.load(List.of(byCollection), "orders", select);
                assertOrdersWithAmountAndKeyOnly(byCollection, 2);

                final JspUser byClass = new JspUser(1L);
                loader.load(byClass, JspOrder.class, select);
                assertOrdersWithAmountAndKeyOnly(byClass, 2);

                final JspUser byClassAndCollection = new JspUser(2L);
                loader.load(List.of(byClassAndCollection), JspOrder.class, select);
                assertOrdersWithAmountAndKeyOnly(byClassAndCollection, 1);
            }
        }

        @Test
        void joinProjectionsRejectDatabaseCommentsBeforeReplacingAssociations() {
            final List<String> select = List.of("id // note");
            for (final Loader loader : loaders()) {
                final JspUser one = new JspUser(1L);
                final JspUser two = new JspUser(2L);
                assertThrows(IllegalArgumentException.class, () -> loader.load(one, "orders", select));
                assertThrows(IllegalArgumentException.class, () -> loader.load(List.of(one), JspOrder.class, select));
                assertThrows(IllegalArgumentException.class, () -> loader.load(List.of(one, two), "roles", select));
                assertNull(one.getOrders());
                assertNull(one.getRoles());
                assertNull(two.getRoles());
            }
        }

        @Test
        void joinProjectionsPreserveQuotedCommentMarkersAndH2Backslashes() throws Exception {
            final List<String> select = List.of("E'//dir\\' AS note", "id");
            for (final Loader loader : loaders()) {
                final JspUser one = new JspUser(1L);
                final JspUser two = new JspUser(2L);
                loader.load(one, "orders", select);
                assertEquals(2, one.getOrders().size());
                assertEquals("//dir\\", one.getOrders().getFirst().getNote());
                loader.load(List.of(one, two), "roles", select);
                assertEquals(2, one.getRoles().size());
                assertEquals(101L, two.getRoles().getFirst().getId());
                assertEquals("//dir\\", two.getRoles().getFirst().getNote());
                assertEquals("E'//dir\\' AS note", select.getFirst());
            }
        }

        @Test
        void twoParents_partialSelectionPopulatesReferencedKey_oneToMany() throws Exception {
            for (final Loader loader : loaders()) {
                final JspUser user1 = new JspUser(1L);
                final JspUser user2 = new JspUser(2L);

                loader.load(List.of(user1, user2), "orders", List.of("amount"));

                assertOrdersWithAmountAndKeyOnly(user1, 2);
                assertOrdersWithAmountAndKeyOnly(user2, 1);
            }
        }

        @Test
        void ifAbsent_oneOfTwoParentsAbsentPopulatesReferencedKey() throws Exception {
            final List<String> select = List.of("amount");

            for (final Loader loader : loaders()) {
                final JspUser loaded = new JspUser(1L);
                final List<JspOrder> alreadySet = new ArrayList<>();
                loaded.setOrders(alreadySet);
                final JspUser absent = new JspUser(2L);

                loader.loadIfAbsent(List.of(loaded, absent), "orders", select);

                assertSame(alreadySet, loaded.getOrders(), "a property that is set is left alone");
                assertTrue(alreadySet.isEmpty());
                assertOrdersWithAmountAndKeyOnly(absent, 1);

                final JspUser absentAlone = new JspUser(1L);
                loader.loadIfAbsent(absentAlone, "orders", select);
                assertOrdersWithAmountAndKeyOnly(absentAlone, 2);

                final JspUser absentByClass = new JspUser(1L);
                absentByClass.setRoles(new ArrayList<>());
                loader.loadIfAbsent(List.of(absentByClass), JspOrder.class, select);
                assertOrdersWithAmountAndKeyOnly(absentByClass, 2);

                final JspUser bothAbsent1 = new JspUser(1L);
                final JspUser bothAbsent2 = new JspUser(2L);
                loader.loadIfAbsent(List.of(bothAbsent1, bothAbsent2), "orders", select);
                assertOrdersWithAmountAndKeyOnly(bothAbsent1, 2);
                assertOrdersWithAmountAndKeyOnly(bothAbsent2, 1);
            }
        }

        @Test
        void partialSelectionPopulatesReferencedKey_manyToMany() throws Exception {
            final List<String> select = List.of("name");

            for (final Loader loader : loaders()) {
                final JspUser one = new JspUser(1L);
                loader.load(one, "roles", select);
                assertRolesWithNameAndKeyOnly(one, 2);

                final JspUser oneInCollection = new JspUser(2L);
                loader.load(List.of(oneInCollection), "roles", select);
                assertRolesWithNameAndKeyOnly(oneInCollection, 1);

                final JspUser user1 = new JspUser(1L);
                final JspUser user2 = new JspUser(2L);
                final JspUser user3 = new JspUser(3L);
                loader.load(List.of(user1, user2, user3), JspRole.class, select);
                assertRolesWithNameAndKeyOnly(user1, 2);
                assertRolesWithNameAndKeyOnly(user2, 1);
                assertRolesWithNameAndKeyOnly(user3, 0);
            }
        }

        @Test
        void singleEntitySelectSql_addsOnlyMissingKey() {
            final JoinInfo ordersJoin = JoinInfo.getPropJoinInfo(JspUserDao.class, JspUser.class, "jsp_user", "orders");
            final java.util.function.Function<Collection<String>, String> sqlBuilder = ordersJoin.selectSqlPlan(Dsl.PSC)._1;

            final String selectAll = sqlBuilder.apply(null);
            assertEquals(selectAll, sqlBuilder.apply(List.of()));
            assertEquals(1, selectedColumnCount(selectAll, "user_id"), selectAll);
            assertEquals(1, selectedColumnCount(selectAll, "note"), selectAll);

            final String partial = sqlBuilder.apply(List.of("amount"));
            assertEquals(1, selectedColumnCount(partial, "user_id"), partial);
            assertEquals(1, selectedColumnCount(partial, "amount"), partial);
            assertEquals(2, selectList(partial).split(",").length, partial);

            for (final List<String> withKey : List.of(List.of("userId", "amount"), List.of("amount", "user_id"), List.of("amount", "USER_ID"))) {
                final String sql = sqlBuilder.apply(withKey);
                assertEquals(1, selectedColumnCount(sql, "user_id"), withKey + ": " + sql);
                assertEquals(2, selectList(sql).split(",").length, withKey + ": " + sql);
            }

            assertEquals(partial, ordersJoin.batchSelectSqlPlan(Dsl.PSC)._1.apply(List.of("amount"), 1));
        }

        @Test
        void noEntities_blankSelectNameRejected() {
            for (final Loader loader : loaders()) {
                for (final Collection<String> select : Arrays.<Collection<String>> asList(List.of(" "), List.of(""), Arrays.asList("amount", null))) {
                    for (final Collection<JspUser> none : Arrays.<Collection<JspUser>> asList(null, new ArrayList<>())) {
                        assertBlankNameRejected(select, () -> loader.load(none, JspOrder.class, select));
                        assertBlankNameRejected(select, () -> loader.load(none, "orders", select));
                        assertBlankNameRejected(select, () -> loader.loadIfAbsent(none, JspOrder.class, select));
                        assertBlankNameRejected(select, () -> loader.loadIfAbsent(none, "orders", select));
                    }
                }
            }
        }

        @Test
        void ifAbsent_propertyAlreadySet_blankSelectNameRejected() {
            for (final Loader loader : loaders()) {
                for (final Collection<String> select : Arrays.<Collection<String>> asList(List.of(" "), Arrays.asList((String) null))) {
                    final JspUser loaded = new JspUser(1L);
                    final List<JspOrder> alreadySet = new ArrayList<>();
                    loaded.setOrders(alreadySet);

                    assertBlankNameRejected(select, () -> loader.loadIfAbsent(loaded, "orders", select));
                    assertBlankNameRejected(select, () -> loader.loadIfAbsent(List.of(loaded), "orders", select));
                    assertBlankNameRejected(select, () -> loader.loadIfAbsent(loaded, JspOrder.class, select));
                    assertBlankNameRejected(select, () -> loader.loadIfAbsent(List.of(loaded), JspOrder.class, select));

                    assertSame(alreadySet, loaded.getOrders());
                }
            }
        }

        @Test
        void entitiesToLoad_blankSelectNameRejectedBeforeAnyLoad() {
            final List<String> select = List.of("amount", " ");

            for (final Loader loader : loaders()) {
                final JspUser user = new JspUser(1L);

                assertBlankNameRejected(select, () -> loader.load(user, JspOrder.class, select));
                assertBlankNameRejected(select, () -> loader.load(List.of(user), JspOrder.class, select));
                assertBlankNameRejected(select, () -> loader.load(user, "orders", select));
                assertBlankNameRejected(select, () -> loader.load(List.of(user), "orders", select));
                assertBlankNameRejected(select, () -> loader.loadIfAbsent(user, "orders", select));
                assertBlankNameRejected(select, () -> loader.loadIfAbsent(List.of(user), "orders", select));
                assertBlankNameRejected(select, () -> loader.loadIfAbsent(user, JspOrder.class, select));
                assertBlankNameRejected(select, () -> loader.loadIfAbsent(List.of(user), JspOrder.class, select));

                assertNull(user.getOrders(), "nothing was loaded");
            }
        }

        @Test
        void selectAllAndOtherArgumentChecksUnchanged() {
            for (final Loader loader : loaders()) {
                for (final Collection<String> selectAll : Arrays.<Collection<String>> asList(null, List.of())) {
                    assertDoesNotThrow(() -> loader.load(new ArrayList<>(), JspOrder.class, selectAll));
                    assertDoesNotThrow(() -> loader.loadIfAbsent(new ArrayList<>(), JspOrder.class, selectAll));
                    assertDoesNotThrow(() -> loader.loadIfAbsent(new ArrayList<>(), "orders", selectAll));

                    final JspUser user = new JspUser(1L);
                    assertDoesNotThrow(() -> loader.loadIfAbsent(user, "orders", selectAll));
                    assertEquals(2, user.getOrders().size());
                    assertEquals(Long.valueOf(1L), user.getOrders().get(0).getUserId());
                    assertNotNull(user.getOrders().get(0).getNote());
                }

                assertEquals("'joinEntityClass' cannot be null",
                        assertThrows(IllegalArgumentException.class, () -> loader.load(new ArrayList<>(), (Class<?>) null, List.of(" "))).getMessage());
                assertDoesNotThrow(() -> loader.load(new ArrayList<>(), String.class, null));
                assertDoesNotThrow(() -> loader.loadIfAbsent(new ArrayList<>(), String.class, null));
                assertTrue(assertThrows(IllegalArgumentException.class, () -> loader.loadIfAbsent(new ArrayList<>(), "noSuchProp", List.of(" "))).getMessage()
                        .contains("noSuchProp"));
                assertTrue(assertThrows(IllegalArgumentException.class, () -> loader.loadIfAbsent(new JspUser(1L), "noSuchProp", List.of(" "))).getMessage()
                        .contains("noSuchProp"));
            }
        }
    }

    // ==================== Routed DataSource Pinning Integration (H2) ====================

    @Table("routed_child_one")
    public static class RoutedChildOne {
        private Long parentId;
        private String label;

        public Long getParentId() {
            return parentId;
        }

        public void setParentId(final Long parentId) {
            this.parentId = parentId;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    @Table("routed_child_two")
    public static class RoutedChildTwo {
        private Long parentId;
        private String detail;

        public Long getParentId() {
            return parentId;
        }

        public void setParentId(final Long parentId) {
            this.parentId = parentId;
        }

        public String getDetail() {
            return detail;
        }

        public void setDetail(final String detail) {
            this.detail = detail;
        }
    }

    @Table("routed_parent")
    public static class RoutedParent {
        @Id
        private Long id;
        @JoinedBy("id = parentId")
        private List<RoutedChildOne> ones;
        @JoinedBy("id = parentId")
        private List<RoutedChildTwo> twos;

        public RoutedParent() {
        }

        public RoutedParent(final Long id) {
            this.id = id;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<RoutedChildOne> getOnes() {
            return ones;
        }

        public void setOnes(final List<RoutedChildOne> ones) {
            this.ones = ones;
        }

        public List<RoutedChildTwo> getTwos() {
            return twos;
        }

        public void setTwos(final List<RoutedChildTwo> twos) {
            this.twos = twos;
        }
    }

    @Table("routed_twin_child")
    public static class RoutedTwinChild {
        private Long primaryParentId;
        private Long secondaryParentId;
        private String tag;

        public Long getPrimaryParentId() {
            return primaryParentId;
        }

        public void setPrimaryParentId(final Long primaryParentId) {
            this.primaryParentId = primaryParentId;
        }

        public Long getSecondaryParentId() {
            return secondaryParentId;
        }

        public void setSecondaryParentId(final Long secondaryParentId) {
            this.secondaryParentId = secondaryParentId;
        }

        public String getTag() {
            return tag;
        }

        public void setTag(final String tag) {
            this.tag = tag;
        }
    }

    @Table("routed_twin_parent")
    public static class RoutedTwinParent {
        @Id
        private Long id;
        @JoinedBy("id = primaryParentId")
        private List<RoutedTwinChild> primaryChildren;
        @JoinedBy("id = secondaryParentId")
        private List<RoutedTwinChild> secondaryChildren;

        public RoutedTwinParent() {
        }

        public RoutedTwinParent(final Long id) {
            this.id = id;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<RoutedTwinChild> getPrimaryChildren() {
            return primaryChildren;
        }

        public void setPrimaryChildren(final List<RoutedTwinChild> primaryChildren) {
            this.primaryChildren = primaryChildren;
        }

        public List<RoutedTwinChild> getSecondaryChildren() {
            return secondaryChildren;
        }

        public void setSecondaryChildren(final List<RoutedTwinChild> secondaryChildren) {
            this.secondaryChildren = secondaryChildren;
        }
    }

    public interface RoutedParentPlainDao extends Dao<RoutedParent, RoutedParentPlainDao>, JoinEntityHelper<RoutedParent, RoutedParentPlainDao> {
    }

    public interface RoutingParentDao extends CrudDao<RoutedParent, Long, RoutingParentDao>, JoinEntityHelper<RoutedParent, RoutingParentDao> {
        AtomicReference<java.util.function.Supplier<DataSource>> NEXT_DS = new AtomicReference<>();

        @Override
        default DataSource dataSource() {
            final java.util.function.Supplier<DataSource> supplier = NEXT_DS.get();
            if (supplier == null) {
                throw new IllegalStateException("RoutingParentDao.NEXT_DS is not configured");
            }
            return supplier.get();
        }

        @Transactional(propagation = Propagation.REQUIRED)
        default int runChildrenCleanupAndFailInRequired(final RoutedParent parent) throws SQLException {
            deleteJoinEntities(parent, List.of("ones", "twos"));
            throw new IllegalStateException("force rollback in REQUIRED");
        }

        @Transactional(propagation = Propagation.MANDATORY)
        default DataSource readDataSourceInMandatory() {
            return dataSource();
        }

        @Transactional(propagation = Propagation.NOT_SUPPORTED)
        default DataSource readDataSourceInNotSupported() {
            return dataSource();
        }
    }

    public interface RoutingCacheableParentDao extends ReadOnlyDao<RoutedParent, RoutingCacheableParentDao> {
        @Override
        default DataSource dataSource() {
            final java.util.function.Supplier<DataSource> supplier = RoutingParentDao.NEXT_DS.get();
            if (supplier == null) {
                throw new IllegalStateException("RoutingParentDao.NEXT_DS is not configured");
            }
            return supplier.get();
        }

        @CacheResult(enabled = true)
        default int cachedDataSourceIdentity() {
            return System.identityHashCode(dataSource());
        }

        @RefreshCache
        default int refreshCacheDataSourceIdentity() {
            return System.identityHashCode(dataSource());
        }
    }

    public interface RoutingCrudParentDao
            extends CrudDao<RoutedParent, Long, RoutingCrudParentDao>, CrudJoinEntityHelper<RoutedParent, Long, RoutingCrudParentDao> {
        @Override
        default DataSource dataSource() {
            final java.util.function.Supplier<DataSource> supplier = RoutingParentDao.NEXT_DS.get();
            if (supplier == null) {
                throw new IllegalStateException("RoutingParentDao.NEXT_DS is not configured");
            }
            return supplier.get();
        }
    }

    public interface CapturingRoutingParentDao extends RoutingCrudParentDao {
        @Override
        default Stream<RoutedParent> stream(final Collection<String> selectPropNames, final Condition cond) {
            // Capture the target immediately, while leaving the actual SELECT lazy.
            return JdbcUtil.createDao(RoutedParentPlainDao.class, dataSource()).stream(selectPropNames, cond);
        }
    }

    public interface PagedRoutingParentDao extends RoutingCrudParentDao {
        @Override
        default Stream<RoutedParent> stream(final Collection<String> selectPropNames, final Condition cond) {
            return Stream.of(0, JdbcUtil.DEFAULT_BATCH_SIZE).flatmap(offset -> {
                try {
                    return list(selectPropNames, Criteria.builder().where(cond).orderBy("id").limit(JdbcUtil.DEFAULT_BATCH_SIZE, offset).build());
                } catch (final SQLException e) {
                    throw new UncheckedSQLException(e);
                }
            });
        }
    }

    public interface RoutingUncheckedCrudParentDao extends UncheckedCrudDao<RoutedParent, Long, RoutingUncheckedCrudParentDao>,
            UncheckedCrudJoinEntityHelper<RoutedParent, Long, RoutingUncheckedCrudParentDao> {
        @Override
        default DataSource dataSource() {
            final java.util.function.Supplier<DataSource> supplier = RoutingParentDao.NEXT_DS.get();
            if (supplier == null) {
                throw new IllegalStateException("RoutingParentDao.NEXT_DS is not configured");
            }
            return supplier.get();
        }
    }

    public interface RoutingTwinParentDao
            extends CrudDao<RoutedTwinParent, Long, RoutingTwinParentDao>, CrudJoinEntityHelper<RoutedTwinParent, Long, RoutingTwinParentDao> {
        @Override
        default DataSource dataSource() {
            final java.util.function.Supplier<DataSource> supplier = RoutingParentDao.NEXT_DS.get();
            if (supplier == null) {
                throw new IllegalStateException("RoutingParentDao.NEXT_DS is not configured");
            }
            return supplier.get();
        }
    }

    public interface RoutingUncheckedTwinParentDao extends UncheckedCrudDao<RoutedTwinParent, Long, RoutingUncheckedTwinParentDao>,
            UncheckedCrudJoinEntityHelper<RoutedTwinParent, Long, RoutingUncheckedTwinParentDao> {
        @Override
        default DataSource dataSource() {
            final java.util.function.Supplier<DataSource> supplier = RoutingParentDao.NEXT_DS.get();
            if (supplier == null) {
                throw new IllegalStateException("RoutingParentDao.NEXT_DS is not configured");
            }
            return supplier.get();
        }
    }

    @Nested
    class RoutedDataSourcePinningIntegrationTests {

        @Test
        public void testExecutorJoinDeletesAndLoadsStayPinnedToActiveTransactionDataSource() throws SQLException {
            final JdbcDataSource dsA = new JdbcDataSource();
            dsA.setURL("jdbc:h2:mem:join_route_a_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            final JdbcDataSource dsB = new JdbcDataSource();
            dsB.setURL("jdbc:h2:mem:join_route_b_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

            try (Connection connA = dsA.getConnection();
                 Connection connB = dsB.getConnection()) {
                for (final Connection c : List.of(connA, connB)) {
                    JdbcUtil.executeUpdate(c, "CREATE TABLE routed_parent (id BIGINT PRIMARY KEY)");
                    JdbcUtil.executeUpdate(c, "CREATE TABLE routed_child_one (parent_id BIGINT, label VARCHAR(64))");
                    JdbcUtil.executeUpdate(c, "CREATE TABLE routed_child_two (parent_id BIGINT, detail VARCHAR(64))");
                    JdbcUtil.executeUpdate(c, "INSERT INTO routed_parent VALUES (1)");
                    JdbcUtil.executeUpdate(c, "INSERT INTO routed_child_one VALUES (1, 'one')");
                    JdbcUtil.executeUpdate(c, "INSERT INTO routed_child_two VALUES (1, 'two')");
                }

                final RoutingParentDao dao = JdbcUtil.createDao(RoutingParentDao.class, dsA);
                final Executor forbiddenExecutor = cmd -> {
                    throw new AssertionError("Executor must not be used inside an active transaction");
                };

                try {
                    final AtomicInteger routeCalls = new AtomicInteger();
                    RoutingParentDao.NEXT_DS.set(() -> routeCalls.getAndIncrement() == 0 ? dsA : dsB);
                    try (SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                        final RoutedParent p = new RoutedParent(1L);
                        assertEquals(2, dao.deleteJoinEntities(p, List.of("ones", "twos"), forbiddenExecutor));
                        assertEquals(1, routeCalls.get(), "dataSource() must be resolved only once");
                        txA.rollback();
                    }
                    assertEquals(1, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM routed_child_one").queryForInt().orElseZero(),
                            "rolling back DB A must undo DB A's deletes");
                    assertEquals(1, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM routed_child_two").queryForInt().orElseZero());
                    assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM routed_child_one").queryForInt().orElseZero(),
                            "DB B must remain untouched");
                    assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM routed_child_two").queryForInt().orElseZero());

                    routeCalls.set(0);
                    try (SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                        assertEquals(1, dao.deleteJoinEntities(new RoutedParent(1L), List.of("ones"), forbiddenExecutor));
                        assertEquals(1, routeCalls.get());
                        txA.rollback();
                    }
                    assertEquals(1, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM routed_child_one").queryForInt().orElseZero());
                    assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM routed_child_one").queryForInt().orElseZero());

                    routeCalls.set(0);
                    try (SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                        assertEquals(2, dao.deleteJoinEntities(List.of(new RoutedParent(1L)), List.of("ones", "twos"), forbiddenExecutor));
                        assertEquals(1, routeCalls.get());
                        txA.rollback();
                    }
                    assertEquals(1, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM routed_child_one").queryForInt().orElseZero());
                    assertEquals(1, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM routed_child_two").queryForInt().orElseZero());
                    assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM routed_child_one").queryForInt().orElseZero());
                    assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM routed_child_two").queryForInt().orElseZero());

                    routeCalls.set(0);
                    try (SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                        JdbcUtil.executeUpdate(dsA, "INSERT INTO routed_child_one VALUES (1, 'uncommitted-A')");
                        final RoutedParent p = new RoutedParent(1L);
                        dao.loadJoinEntities(p, List.of("ones", "twos"), forbiddenExecutor);
                        assertEquals(1, routeCalls.get());
                        assertEquals(2, p.getOnes().size(), "must read uncommitted rows from DB A instead of routing to DB B");
                        assertEquals(1, p.getTwos().size());
                        txA.rollback();
                    }
                } finally {
                    RoutingParentDao.NEXT_DS.set(null);
                }
            }
        }

        @Test
        public void testRoutedJoinAndTransactionalOpsStayPinnedWithActiveDaoCacheScope() throws SQLException {
            final JdbcDataSource dsA = new JdbcDataSource();
            dsA.setURL("jdbc:h2:mem:join_cache_route_a_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            final JdbcDataSource dsB = new JdbcDataSource();
            dsB.setURL("jdbc:h2:mem:join_cache_route_b_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

            try (Connection connA = dsA.getConnection();
                 Connection connB = dsB.getConnection()) {
                for (final Connection c : List.of(connA, connB)) {
                    JdbcUtil.executeUpdate(c, "CREATE TABLE routed_parent (id BIGINT PRIMARY KEY)");
                    JdbcUtil.executeUpdate(c, "CREATE TABLE routed_child_one (parent_id BIGINT, label VARCHAR(64))");
                    JdbcUtil.executeUpdate(c, "CREATE TABLE routed_child_two (parent_id BIGINT, detail VARCHAR(64))");
                    JdbcUtil.executeUpdate(c, "INSERT INTO routed_parent VALUES (1)");
                    JdbcUtil.executeUpdate(c, "INSERT INTO routed_child_one VALUES (1, 'one')");
                    JdbcUtil.executeUpdate(c, "INSERT INTO routed_child_two VALUES (1, 'two')");
                }

                final RoutingParentDao dao = JdbcUtil.createDao(RoutingParentDao.class, dsA);
                final RoutingCacheableParentDao cacheableDao = JdbcUtil.createDao(RoutingCacheableParentDao.class, dsA,
                        JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
                final Executor forbiddenExecutor = cmd -> {
                    throw new AssertionError("Executor must not be used inside an active transaction");
                };

                try {
                    final AtomicInteger routeCalls = new AtomicInteger();
                    RoutingParentDao.NEXT_DS.set(() -> routeCalls.getAndIncrement() == 0 ? dsA : dsB);

                    // 1) Active openDaoCacheScope() + executor join delete inside DB A's transaction
                    try (JdbcUtil.DaoCacheScope ignoredCache = JdbcUtil.openDaoCacheScope();
                         SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                        final RoutedParent p = new RoutedParent(1L);
                        assertEquals(2, dao.deleteJoinEntities(p, List.of("ones", "twos"), forbiddenExecutor));
                        assertEquals(1, routeCalls.get(), "dataSource() must be resolved once even with openDaoCacheScope()");
                        txA.rollback();
                    }
                    assertEquals(1, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM routed_child_one").queryForInt().orElseZero());
                    assertEquals(1, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM routed_child_two").queryForInt().orElseZero());
                    assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM routed_child_one").queryForInt().orElseZero(),
                            "rolling back DB A must leave DB B untouched");
                    assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM routed_child_two").queryForInt().orElseZero(),
                            "rolling back DB A must leave DB B untouched");

                    // 2) Active openDaoCacheScope() + executor join load inside DB A's transaction
                    routeCalls.set(0);
                    try (JdbcUtil.DaoCacheScope ignoredCache = JdbcUtil.openDaoCacheScope();
                         SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                        JdbcUtil.executeUpdate(dsA, "INSERT INTO routed_child_one VALUES (1, 'uncommitted-A')");
                        JdbcUtil.executeUpdate(dsA, "INSERT INTO routed_child_two VALUES (1, 'uncommitted-A-2')");
                        final RoutedParent p = new RoutedParent(1L);
                        dao.loadJoinEntities(p, List.of("ones", "twos"), forbiddenExecutor);
                        assertEquals(1, routeCalls.get());
                        assertEquals(2, p.getOnes().size(), "join read with active cache scope must see uncommitted rows in DB A");
                        assertEquals(2, p.getTwos().size(), "join read with active cache scope must see uncommitted rows in DB A");
                        txA.rollback();
                    }

                    // 3) Sequential multi-prop join load (both without and with openDaoCacheScope())
                    for (final boolean withCacheScope : new boolean[] { false, true }) {
                        routeCalls.set(0);
                        try (JdbcUtil.DaoCacheScope ignoredCache = withCacheScope ? JdbcUtil.openDaoCacheScope() : null;
                             SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                            JdbcUtil.executeUpdate(dsA, "INSERT INTO routed_child_one VALUES (1, 'seq-A-1')");
                            JdbcUtil.executeUpdate(dsA, "INSERT INTO routed_child_two VALUES (1, 'seq-A-2')");
                            final RoutedParent p = new RoutedParent(1L);
                            dao.loadJoinEntities(p, List.of("ones", "twos"));
                            assertEquals(1, routeCalls.get(), "sequential multi-prop load must resolve dataSource() once (cacheScope=" + withCacheScope + ")");
                            assertEquals(2, p.getOnes().size());
                            assertEquals(2, p.getTwos().size());
                            txA.rollback();
                        }
                    }

                    // 4) @RefreshCache and @CacheResult(enabled = true) on a Cacheable DAO pin the resolved DataSource across the body.
                    routeCalls.set(0);
                    try (SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                        assertEquals(System.identityHashCode(dsA), cacheableDao.refreshCacheDataSourceIdentity());
                        assertEquals(1, routeCalls.get(), "@RefreshCache must pin its resolved DataSource");
                        txA.rollback();
                    }

                    routeCalls.set(0);
                    assertEquals(System.identityHashCode(dsA), cacheableDao.cachedDataSourceIdentity());
                    assertEquals(1, routeCalls.get(), "@CacheResult must pin its resolved DataSource");

                    // 5) @Transactional(REQUIRED / MANDATORY / NOT_SUPPORTED) pins the resolved DataSource across its body.
                    routeCalls.set(0);
                    assertThrows(IllegalStateException.class, () -> dao.runChildrenCleanupAndFailInRequired(new RoutedParent(1L)));
                    assertEquals(1, routeCalls.get(), "@Transactional(REQUIRED) must pin its resolved DataSource");
                    assertEquals(1, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM routed_child_one").queryForInt().orElseZero());
                    assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM routed_child_one").queryForInt().orElseZero(),
                            "rolling back REQUIRED on DB A must leave DB B untouched");

                    routeCalls.set(0);
                    try (SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                        assertSame(dsA, dao.readDataSourceInMandatory());
                        assertEquals(1, routeCalls.get());
                        routeCalls.set(0);
                        assertSame(dsA, dao.readDataSourceInNotSupported());
                        assertEquals(1, routeCalls.get());
                        txA.rollback();
                    }
                } finally {
                    RoutingParentDao.NEXT_DS.set(null);
                }
            }
        }

        @Test
        public void testRoutedDataSourcePinnedAcrossIfAbsentJoinLoaderAndParentReads() throws SQLException {
            final JdbcDataSource dsA = new JdbcDataSource();
            dsA.setURL("jdbc:h2:mem:pin_all_reads_a_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            final JdbcDataSource dsB = new JdbcDataSource();
            dsB.setURL("jdbc:h2:mem:pin_all_reads_b_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

            try (Connection connA = dsA.getConnection();
                 Connection connB = dsB.getConnection()) {
                for (final Connection c : List.of(connA, connB)) {
                    final String tag = c == connA ? "from-A" : "from-B";
                    JdbcUtil.executeUpdate(c, "CREATE TABLE routed_parent (id BIGINT PRIMARY KEY)");
                    JdbcUtil.executeUpdate(c, "CREATE TABLE routed_child_one (parent_id BIGINT, label VARCHAR(64))");
                    JdbcUtil.executeUpdate(c, "CREATE TABLE routed_child_two (parent_id BIGINT, detail VARCHAR(64))");
                    JdbcUtil.executeUpdate(c, "INSERT INTO routed_parent VALUES (1)");
                    JdbcUtil.executeUpdate(c, "INSERT INTO routed_parent VALUES (2)");
                    JdbcUtil.executeUpdate(c, "INSERT INTO routed_child_one VALUES (1, '" + tag + "')");
                    JdbcUtil.executeUpdate(c, "INSERT INTO routed_child_one VALUES (2, '" + tag + "')");
                    JdbcUtil.executeUpdate(c, "INSERT INTO routed_child_two VALUES (1, '" + tag + "')");
                    JdbcUtil.executeUpdate(c, "INSERT INTO routed_child_two VALUES (2, '" + tag + "')");

                    JdbcUtil.executeUpdate(c, "CREATE TABLE routed_twin_parent (id BIGINT PRIMARY KEY)");
                    JdbcUtil.executeUpdate(c, "CREATE TABLE routed_twin_child (primary_parent_id BIGINT, secondary_parent_id BIGINT, tag VARCHAR(64))");
                    JdbcUtil.executeUpdate(c, "INSERT INTO routed_twin_parent VALUES (1)");
                    JdbcUtil.executeUpdate(c, "INSERT INTO routed_twin_child VALUES (1, 1, '" + tag + "')");
                }

                final RoutingCrudParentDao checkedDao = JdbcUtil.createDao(RoutingCrudParentDao.class, dsA);
                final RoutingUncheckedCrudParentDao uncheckedDao = JdbcUtil.createDao(RoutingUncheckedCrudParentDao.class, dsA);
                final RoutingTwinParentDao checkedTwinDao = JdbcUtil.createDao(RoutingTwinParentDao.class, dsA);
                final RoutingUncheckedTwinParentDao uncheckedTwinDao = JdbcUtil.createDao(RoutingUncheckedTwinParentDao.class, dsA);

                try {
                    final AtomicInteger routeCalls = new AtomicInteger();
                    RoutingParentDao.NEXT_DS.set(() -> routeCalls.getAndIncrement() == 0 ? dsA : dsB);

                    // 1) Both loadJoinEntitiesIfAbsent(..., Class<?>, Collection<String>) overloads (checked & unchecked).
                    for (final JoinEntityReadOps<RoutedTwinParent, ?> twinDao : List.<JoinEntityReadOps<RoutedTwinParent, ?>> of(checkedTwinDao,
                            uncheckedTwinDao)) {
                        routeCalls.set(0);
                        final RoutedTwinParent singleAbsent = new RoutedTwinParent(1L);
                        twinDao.loadJoinEntitiesIfAbsent(singleAbsent, RoutedTwinChild.class, null);
                        assertEquals(1, routeCalls.get());
                        assertEquals("from-A", singleAbsent.getPrimaryChildren().getFirst().getTag());
                        assertEquals("from-A", singleAbsent.getSecondaryChildren().getFirst().getTag());

                        routeCalls.set(0);
                        twinDao.loadJoinEntitiesIfAbsent(singleAbsent, RoutedTwinChild.class, null);
                        assertEquals(0, routeCalls.get(), "already-populated single entity must not call dataSource()");

                        routeCalls.set(0);
                        final RoutedTwinParent singleOneAbsent = new RoutedTwinParent(1L);
                        final List<RoutedTwinChild> existingPrimary = List.of();
                        singleOneAbsent.setPrimaryChildren(existingPrimary);
                        twinDao.loadJoinEntitiesIfAbsent(singleOneAbsent, RoutedTwinChild.class, null);
                        assertEquals(1, routeCalls.get());
                        assertSame(existingPrimary, singleOneAbsent.getPrimaryChildren());
                        assertEquals("from-A", singleOneAbsent.getSecondaryChildren().getFirst().getTag());

                        routeCalls.set(0);
                        final RoutedTwinParent colAbsent = new RoutedTwinParent(1L);
                        twinDao.loadJoinEntitiesIfAbsent(List.of(colAbsent), RoutedTwinChild.class, null);
                        assertEquals(1, routeCalls.get());
                        assertEquals("from-A", colAbsent.getPrimaryChildren().getFirst().getTag());
                        assertEquals("from-A", colAbsent.getSecondaryChildren().getFirst().getTag());

                        routeCalls.set(0);
                        twinDao.loadJoinEntitiesIfAbsent(List.of(colAbsent), RoutedTwinChild.class, null);
                        assertEquals(0, routeCalls.get(), "already-populated collection must not call dataSource()");

                        routeCalls.set(0);
                        final RoutedTwinParent colOneAbsent = new RoutedTwinParent(1L);
                        final List<RoutedTwinChild> existingColPrimary = List.of();
                        colOneAbsent.setPrimaryChildren(existingColPrimary);
                        twinDao.loadJoinEntitiesIfAbsent(List.of(colAbsent, colOneAbsent), RoutedTwinChild.class, null);
                        assertEquals(1, routeCalls.get());
                        assertSame(existingColPrimary, colOneAbsent.getPrimaryChildren());
                        assertEquals("from-A", colOneAbsent.getSecondaryChildren().getFirst().getTag());

                        // Single-pass key validation: already-populated entity with null key skips key check,
                        // whereas a missing property with a null key rejects up front without touching dataSource().
                        routeCalls.set(0);
                        final RoutedTwinParent populatedNullKey = new RoutedTwinParent(null);
                        populatedNullKey.setPrimaryChildren(List.of());
                        populatedNullKey.setSecondaryChildren(List.of());
                        twinDao.loadJoinEntitiesIfAbsent(populatedNullKey, RoutedTwinChild.class, null);
                        twinDao.loadJoinEntitiesIfAbsent(List.of(populatedNullKey), RoutedTwinChild.class, null);
                        assertEquals(0, routeCalls.get());

                        final RoutedTwinParent missingNullKey = new RoutedTwinParent(null);
                        missingNullKey.setPrimaryChildren(List.of());
                        assertThrows(IllegalArgumentException.class, () -> twinDao.loadJoinEntitiesIfAbsent(missingNullKey, RoutedTwinChild.class, null));
                        assertThrows(IllegalArgumentException.class,
                                () -> twinDao.loadJoinEntitiesIfAbsent(List.of(missingNullKey), RoutedTwinChild.class, null));
                        assertEquals(0, routeCalls.get());
                    }

                    // 2) Collection overloads, JoinLoader multi-class / multi-batch loops, & parent+join reads (checked & unchecked).
                    for (final CrudJoinEntityReadOps<RoutedParent, Long, ?> dao : List.<CrudJoinEntityReadOps<RoutedParent, Long, ?>> of(checkedDao,
                            uncheckedDao)) {
                        routeCalls.set(0);
                        final List<RoutedParent> loadCol = List.of(new RoutedParent(1L));
                        dao.loadJoinEntities(loadCol, List.of("ones", "twos"));
                        assertEquals(1, routeCalls.get());
                        assertEquals("from-A", loadCol.getFirst().getOnes().getFirst().getLabel());
                        assertEquals("from-A", loadCol.getFirst().getTwos().getFirst().getDetail());

                        routeCalls.set(0);
                        final List<RoutedParent> loadIfAbsentCol = List.of(new RoutedParent(1L));
                        dao.loadJoinEntitiesIfAbsent(loadIfAbsentCol, List.of("ones", "twos"));
                        assertEquals(1, routeCalls.get());
                        assertEquals("from-A", loadIfAbsentCol.getFirst().getOnes().getFirst().getLabel());
                        assertEquals("from-A", loadIfAbsentCol.getFirst().getTwos().getFirst().getDetail());

                        routeCalls.set(0);
                        final RoutedParent jlSingle = new RoutedParent(1L);
                        JoinLoader.load(dao, jlSingle, List.of(RoutedChildOne.class, RoutedChildTwo.class));
                        assertEquals(1, routeCalls.get());
                        assertEquals("from-A", jlSingle.getOnes().getFirst().getLabel());
                        assertEquals("from-A", jlSingle.getTwos().getFirst().getDetail());

                        routeCalls.set(0);
                        final List<RoutedParent> jlBatch = List.of(new RoutedParent(1L), new RoutedParent(2L));
                        JoinLoader.loadBatches(dao, jlBatch, List.of(RoutedChildOne.class, RoutedChildTwo.class), 1);
                        assertEquals(1, routeCalls.get());
                        assertEquals("from-A", jlBatch.get(0).getOnes().getFirst().getLabel());
                        assertEquals("from-A", jlBatch.get(1).getTwos().getFirst().getDetail());

                        routeCalls.set(0);
                        final List<RoutedParent> jlAllBatch = List.of(new RoutedParent(1L), new RoutedParent(2L));
                        JoinLoader.loadAllBatches(dao, jlAllBatch, 1);
                        assertEquals(1, routeCalls.get());
                        assertEquals("from-A", jlAllBatch.get(0).getOnes().getFirst().getLabel());
                        assertEquals("from-A", jlAllBatch.get(1).getTwos().getFirst().getDetail());

                        // Empty inputs in JoinLoader and batchGet must never touch dataSource().
                        routeCalls.set(0);
                        JoinLoader.load(dao, null, List.of(RoutedChildOne.class, RoutedChildTwo.class));
                        JoinLoader.loadBatches(dao, List.<RoutedParent> of(), List.of(RoutedChildOne.class, RoutedChildTwo.class), 1);
                        JoinLoader.loadAllBatches(dao, List.<RoutedParent> of(), 1);
                        assertTrue(dao.batchGet(List.<Long> of(), null, RoutedChildOne.class, 10).isEmpty());
                        assertTrue(dao.batchGet(List.<Long> of(), null, List.<Class<?>> of(RoutedChildOne.class), 10).isEmpty());
                        assertTrue(dao.batchGet(List.<Long> of(), null, true, 10).isEmpty());
                        assertEquals(0, routeCalls.get(), "empty inputs must not call dataSource()");

                        // findFirst (all 3 overloads)
                        routeCalls.set(0);
                        final RoutedParent ff1 = dao.findFirst(null, RoutedChildOne.class, Filters.eq("id", 1L)).orElseThrow();
                        assertEquals(1, routeCalls.get());
                        assertEquals("from-A", ff1.getOnes().getFirst().getLabel());

                        routeCalls.set(0);
                        final RoutedParent ff2 = dao.findFirst(null, List.of(RoutedChildOne.class, RoutedChildTwo.class), Filters.eq("id", 1L)).orElseThrow();
                        assertEquals(1, routeCalls.get());
                        assertEquals("from-A", ff2.getOnes().getFirst().getLabel());
                        assertEquals("from-A", ff2.getTwos().getFirst().getDetail());

                        routeCalls.set(0);
                        final RoutedParent ff3 = dao.findFirst(null, true, Filters.eq("id", 1L)).orElseThrow();
                        assertEquals(1, routeCalls.get());
                        assertEquals("from-A", ff3.getOnes().getFirst().getLabel());
                        assertEquals("from-A", ff3.getTwos().getFirst().getDetail());

                        // findOnlyOne (all 3 overloads)
                        routeCalls.set(0);
                        final RoutedParent fo1 = dao.findOnlyOne(null, RoutedChildOne.class, Filters.eq("id", 1L)).orElseThrow();
                        assertEquals(1, routeCalls.get());
                        assertEquals("from-A", fo1.getOnes().getFirst().getLabel());

                        routeCalls.set(0);
                        final RoutedParent fo2 = dao.findOnlyOne(null, List.of(RoutedChildOne.class, RoutedChildTwo.class), Filters.eq("id", 1L)).orElseThrow();
                        assertEquals(1, routeCalls.get());
                        assertEquals("from-A", fo2.getTwos().getFirst().getDetail());

                        routeCalls.set(0);
                        final RoutedParent fo3 = dao.findOnlyOne(null, true, Filters.eq("id", 1L)).orElseThrow();
                        assertEquals(1, routeCalls.get());
                        assertEquals("from-A", fo3.getTwos().getFirst().getDetail());

                        // list (all 3 overloads)
                        routeCalls.set(0);
                        final List<RoutedParent> l1 = dao.list(null, RoutedChildOne.class, Filters.eq("id", 1L));
                        assertEquals(1, routeCalls.get());
                        assertEquals("from-A", l1.getFirst().getOnes().getFirst().getLabel());

                        routeCalls.set(0);
                        final List<RoutedParent> l2 = dao.list(null, List.of(RoutedChildOne.class, RoutedChildTwo.class), Filters.eq("id", 1L));
                        assertEquals(1, routeCalls.get());
                        assertEquals("from-A", l2.getFirst().getTwos().getFirst().getDetail());

                        routeCalls.set(0);
                        final List<RoutedParent> l3 = dao.list(null, true, Filters.eq("id", 1L));
                        assertEquals(1, routeCalls.get());
                        assertEquals("from-A", l3.getFirst().getTwos().getFirst().getDetail());

                        // getOrNull (all 5 overloads)
                        routeCalls.set(0);
                        assertEquals("from-A", dao.getOrNull(1L, RoutedChildOne.class).getOnes().getFirst().getLabel());
                        assertEquals(1, routeCalls.get());

                        routeCalls.set(0);
                        assertEquals("from-A", dao.getOrNull(1L, true).getTwos().getFirst().getDetail());
                        assertEquals(1, routeCalls.get());

                        routeCalls.set(0);
                        assertEquals("from-A", dao.getOrNull(1L, null, RoutedChildOne.class).getOnes().getFirst().getLabel());
                        assertEquals(1, routeCalls.get());

                        routeCalls.set(0);
                        assertEquals("from-A", dao.getOrNull(1L, null, List.of(RoutedChildOne.class, RoutedChildTwo.class)).getTwos().getFirst().getDetail());
                        assertEquals(1, routeCalls.get());

                        routeCalls.set(0);
                        assertEquals("from-A", dao.getOrNull(1L, null, true).getTwos().getFirst().getDetail());
                        assertEquals(1, routeCalls.get());

                        // batchGet (all 3 core 4-arg overloads)
                        routeCalls.set(0);
                        final List<RoutedParent> bg1 = dao.batchGet(List.of(1L, 2L), null, RoutedChildOne.class, 1);
                        assertEquals(1, routeCalls.get());
                        assertEquals(2, bg1.size());
                        assertEquals("from-A", bg1.get(0).getOnes().getFirst().getLabel());
                        assertEquals("from-A", bg1.get(1).getOnes().getFirst().getLabel());

                        routeCalls.set(0);
                        final List<RoutedParent> bg2 = dao.batchGet(List.of(1L, 2L), null, List.of(RoutedChildOne.class, RoutedChildTwo.class), 1);
                        assertEquals(1, routeCalls.get());
                        assertEquals(2, bg2.size());
                        assertEquals("from-A", bg2.get(0).getTwos().getFirst().getDetail());
                        assertEquals("from-A", bg2.get(1).getTwos().getFirst().getDetail());

                        routeCalls.set(0);
                        final List<RoutedParent> bg3 = dao.batchGet(List.of(1L, 2L), null, true, 1);
                        assertEquals(1, routeCalls.get());
                        assertEquals(2, bg3.size());
                        assertEquals("from-A", bg3.get(0).getTwos().getFirst().getDetail());
                        assertEquals("from-A", bg3.get(1).getTwos().getFirst().getDetail());
                    }

                    // 3) When no join loading is requested, JoinEntityReadOps / CrudJoinEntityReadOps must not invoke dataSource() via JoinTasks.callPinned.
                    final RoutingCrudParentDao noJoinMock = mock(RoutingCrudParentDao.class, CALLS_REAL_METHODS);
                    doAnswer(inv -> {
                        throw new AssertionError("dataSource() must not be called when no join loading is requested");
                    }).when(noJoinMock).dataSource();
                    final RoutedParent stubParent = new RoutedParent(1L);
                    final Condition id1 = Filters.eq("id", 1L);
                    doReturn(Optional.of(stubParent)).when(noJoinMock).findFirst((Collection<String>) null, id1);
                    doReturn(Optional.of(stubParent)).when(noJoinMock).findOnlyOne((Collection<String>) null, id1);
                    doReturn(List.of(stubParent)).when(noJoinMock).list((Collection<String>) null, id1);
                    doReturn(stubParent).when(noJoinMock).getOrNull(1L);
                    doReturn(stubParent).when(noJoinMock).getOrNull(1L, (Collection<String>) null);
                    doReturn(List.of(stubParent)).when(noJoinMock).batchGet(List.of(1L), (Collection<String>) null, 10);

                    assertSame(stubParent, noJoinMock.findFirst(null, List.<Class<?>> of(), id1).orElseThrow());
                    assertSame(stubParent, noJoinMock.findFirst(null, false, id1).orElseThrow());
                    assertSame(stubParent, noJoinMock.findOnlyOne(null, List.<Class<?>> of(), id1).orElseThrow());
                    assertSame(stubParent, noJoinMock.findOnlyOne(null, false, id1).orElseThrow());
                    assertEquals(List.of(stubParent), noJoinMock.list(null, List.<Class<?>> of(), id1));
                    assertEquals(List.of(stubParent), noJoinMock.list(null, false, id1));
                    assertSame(stubParent, noJoinMock.getOrNull(1L, false));
                    assertSame(stubParent, noJoinMock.getOrNull(1L, null, List.<Class<?>> of()));
                    assertSame(stubParent, noJoinMock.getOrNull(1L, null, false));
                    assertEquals(List.of(stubParent), noJoinMock.batchGet(List.of(1L), null, List.<Class<?>> of(), 10));
                    assertEquals(List.of(stubParent), noJoinMock.batchGet(List.of(1L), null, false, 10));
                } finally {
                    RoutingParentDao.NEXT_DS.set(null);
                }
            }
        }

        @Test
        public void testStreamAllOverloadsPinRoutedDataSourceAcrossBatchesWithoutLeak() throws Exception {
            final JdbcDataSource dsA = new JdbcDataSource();
            dsA.setURL("jdbc:h2:mem:stream_pin_a_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            final JdbcDataSource dsB = new JdbcDataSource();
            dsB.setURL("jdbc:h2:mem:stream_pin_b_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

            final int totalRows = JdbcUtil.DEFAULT_BATCH_SIZE + 5; // spans 2 batches (200 + 5)

            try (Connection connA = dsA.getConnection();
                 Connection connB = dsB.getConnection()) {
                for (final Connection c : List.of(connA, connB)) {
                    JdbcUtil.executeUpdate(c, "CREATE TABLE routed_parent (id BIGINT PRIMARY KEY)");
                    JdbcUtil.executeUpdate(c, "CREATE TABLE routed_child_one (parent_id BIGINT, label VARCHAR(64))");
                    JdbcUtil.executeUpdate(c, "CREATE TABLE routed_child_two (parent_id BIGINT, detail VARCHAR(64))");
                }

                try (PreparedStatement psParent = connA.prepareStatement("INSERT INTO routed_parent VALUES (?)");
                     PreparedStatement psOne = connA.prepareStatement("INSERT INTO routed_child_one VALUES (?, 'from-A')");
                     PreparedStatement psTwo = connA.prepareStatement("INSERT INTO routed_child_two VALUES (?, 'from-A')")) {
                    for (long i = 1; i <= totalRows; i++) {
                        psParent.setLong(1, i);
                        psParent.addBatch();
                        psOne.setLong(1, i);
                        psOne.addBatch();
                        psTwo.setLong(1, i);
                        psTwo.addBatch();
                    }
                    psParent.executeBatch();
                    psOne.executeBatch();
                    psTwo.executeBatch();
                }

                JdbcUtil.executeUpdate(connB, "INSERT INTO routed_parent VALUES (9001)");
                JdbcUtil.executeUpdate(connB, "INSERT INTO routed_parent VALUES (9002)");
                JdbcUtil.executeUpdate(connB, "INSERT INTO routed_child_one VALUES (1, 'from-B')");
                JdbcUtil.executeUpdate(connB, "INSERT INTO routed_child_one VALUES (" + totalRows + ", 'from-B')");
                JdbcUtil.executeUpdate(connB, "INSERT INTO routed_child_two VALUES (1, 'from-B')");
                JdbcUtil.executeUpdate(connB, "INSERT INTO routed_child_two VALUES (" + totalRows + ", 'from-B')");

                final RoutingCrudParentDao checkedDao = JdbcUtil.createDao(RoutingCrudParentDao.class, dsA);
                final RoutingUncheckedCrudParentDao uncheckedDao = JdbcUtil.createDao(RoutingUncheckedCrudParentDao.class, dsA);

                final Field pinTlField = DaoUtil.class.getDeclaredField("PINNED_DATA_SOURCE");
                pinTlField.setAccessible(true);
                final ThreadLocal<?> pinTl = (ThreadLocal<?>) pinTlField.get(null);

                try {
                    final AtomicInteger routeCalls = new AtomicInteger();

                    for (final JoinEntityHelper<RoutedParent, ?> dao : List.<JoinEntityHelper<RoutedParent, ?>> of(checkedDao, uncheckedDao)) {
                        final DaoBase<?, ?> daoBase = (DaoBase<?, ?>) dao;
                        RoutingParentDao.NEXT_DS.set(() -> routeCalls.getAndIncrement() == 0 ? dsA : dsB);

                        // 1) stream(selectPropNames, Class, cond)
                        routeCalls.set(0);
                        final List<RoutedParent> s1 = new ArrayList<>();
                        try (Stream<RoutedParent> stream = dao.stream(null, RoutedChildOne.class, Filters.alwaysTrue())) {
                            assertEquals(0, routeCalls.get(), "stream creation must remain lazy");
                            assertNull(DaoUtil.pinnedDataSource(daoBase));
                            stream.forEach(p -> {
                                assertNull(DaoUtil.pinnedDataSource(daoBase), "ThreadLocal pin must not remain set across yields");
                                s1.add(p);
                            });
                        }
                        assertEquals(1, routeCalls.get(), "dataSource() must be resolved only once across cursor open and all batches");
                        assertEquals(totalRows, s1.size());
                        assertEquals("from-A", s1.getFirst().getOnes().getFirst().getLabel());
                        assertEquals("from-A", s1.getLast().getOnes().getFirst().getLabel());
                        assertNull(pinTl.get());

                        // 2) stream(selectPropNames, Collection<Class<?>>, cond)
                        routeCalls.set(0);
                        final List<RoutedParent> s2 = new ArrayList<>();
                        try (Stream<RoutedParent> stream = dao.stream(null, List.of(RoutedChildOne.class, RoutedChildTwo.class), Filters.alwaysTrue())) {
                            assertEquals(0, routeCalls.get());
                            stream.forEach(p -> {
                                assertNull(DaoUtil.pinnedDataSource(daoBase));
                                s2.add(p);
                            });
                        }
                        assertEquals(1, routeCalls.get());
                        assertEquals(totalRows, s2.size());
                        assertEquals("from-A", s2.getFirst().getOnes().getFirst().getLabel());
                        assertEquals("from-A", s2.getLast().getTwos().getFirst().getDetail());
                        assertNull(pinTl.get());

                        // 3) stream(selectPropNames, boolean includeAllJoinEntities, cond)
                        routeCalls.set(0);
                        final List<RoutedParent> s3 = new ArrayList<>();
                        try (Stream<RoutedParent> stream = dao.stream(null, true, Filters.alwaysTrue())) {
                            assertEquals(0, routeCalls.get());
                            stream.forEach(p -> {
                                assertNull(DaoUtil.pinnedDataSource(daoBase));
                                s3.add(p);
                            });
                        }
                        assertEquals(1, routeCalls.get());
                        assertEquals(totalRows, s3.size());
                        assertEquals("from-A", s3.getFirst().getOnes().getFirst().getLabel());
                        assertEquals("from-A", s3.getLast().getTwos().getFirst().getDetail());
                        assertNull(pinTl.get());

                        // 4) Closing an unconsumed stream never resolves dataSource() and leaves no ThreadLocal pin.
                        routeCalls.set(0);
                        try (Stream<RoutedParent> unconsumed = dao.stream(null, RoutedChildOne.class, Filters.alwaysTrue())) {
                            assertEquals(0, routeCalls.get());
                        }
                        assertEquals(0, routeCalls.get());
                        assertNull(pinTl.get());

                        // 5) Under an active outer pin, stream honors the outer pin without calling dataSource() and keeps it intact.
                        routeCalls.set(0);
                        RoutingParentDao.NEXT_DS.set(() -> {
                            routeCalls.incrementAndGet();
                            return dsB;
                        });
                        DaoUtil.withPinnedDataSource(daoBase, dsA, () -> {
                            final List<RoutedParent> pinnedOut = new ArrayList<>();
                            try (Stream<RoutedParent> stream = dao.stream(null, RoutedChildOne.class, Filters.alwaysTrue())) {
                                stream.forEach(p -> {
                                    assertSame(dsA, DaoUtil.pinnedDataSource(daoBase));
                                    pinnedOut.add(p);
                                });
                            }
                            assertEquals(totalRows, pinnedOut.size());
                            assertEquals("from-A", pinnedOut.getLast().getOnes().getFirst().getLabel());
                            assertSame(dsA, DaoUtil.pinnedDataSource(daoBase));
                            return null;
                        });
                        assertEquals(0, routeCalls.get());
                        assertNull(pinTl.get());
                    }
                } finally {
                    RoutingParentDao.NEXT_DS.set(null);
                }
            }
        }

        @Test
        public void testParentStreamFactoryUsesTheRouteAtFirstTraversal() throws SQLException {
            final JdbcDataSource dsA = new JdbcDataSource();
            dsA.setURL("jdbc:h2:mem:parent_factory_a_" + UUID.randomUUID());
            final JdbcDataSource dsB = new JdbcDataSource();
            dsB.setURL("jdbc:h2:mem:parent_factory_b_" + UUID.randomUUID());

            try (Connection a = dsA.getConnection();
                 Connection b = dsB.getConnection()) {
                for (final Connection conn : List.of(a, b)) {
                    JdbcUtil.executeUpdate(conn, "CREATE TABLE routed_parent (id BIGINT PRIMARY KEY)");
                    JdbcUtil.executeUpdate(conn, "INSERT INTO routed_parent VALUES (" + (conn == a ? 1 : 2) + ")");
                    JdbcUtil.executeUpdate(conn, "CREATE TABLE routed_child_one (parent_id BIGINT, label VARCHAR(64))");
                    JdbcUtil.executeUpdate(conn, "CREATE TABLE routed_child_two (parent_id BIGINT, detail VARCHAR(64))");
                }
                JdbcUtil.executeUpdate(b, "INSERT INTO routed_child_one VALUES (1, 'wrong-parent'), (2, 'from-B')");
                JdbcUtil.executeUpdate(b, "INSERT INTO routed_child_two VALUES (2, 'from-B')");

                final CapturingRoutingParentDao dao = JdbcUtil.createDao(CapturingRoutingParentDao.class, dsA);
                final AtomicInteger routeCalls = new AtomicInteger();
                RoutingParentDao.NEXT_DS.set(() -> dsA);
                final List<String> selection = new ArrayList<>(List.of("id"));
                try (Stream<RoutedParent> one = dao.stream(selection, RoutedChildOne.class, Filters.alwaysTrue());
                     Stream<RoutedParent> many = dao.stream(selection, List.of(RoutedChildOne.class, RoutedChildTwo.class), Filters.alwaysTrue());
                     Stream<RoutedParent> all = dao.stream(selection, true, Filters.alwaysTrue())) {
                    selection.add("missing_column");
                    RoutingParentDao.NEXT_DS.set(() -> {
                        routeCalls.incrementAndGet();
                        return dsB;
                    });
                    for (final Stream<RoutedParent> stream : List.of(one, many, all)) {
                        final RoutedParent row = stream.toList().getFirst();
                        assertEquals(2L, row.getId());
                        assertEquals("from-B", row.getOnes().getFirst().getLabel());
                        if (stream != one) {
                            assertEquals("from-B", row.getTwos().getFirst().getDetail());
                        }
                        assertNull(DaoUtil.pinnedDataSource(dao));
                    }
                    assertEquals(3, routeCalls.get());
                } finally {
                    RoutingParentDao.NEXT_DS.set(null);
                }
            }
        }

        @Test
        public void testLazyParentPagesStayOnTheInitialRouteWhenTheConsumerChangesIt() throws SQLException {
            final JdbcDataSource dsA = new JdbcDataSource();
            dsA.setURL("jdbc:h2:mem:parent_pages_a_" + UUID.randomUUID());
            final JdbcDataSource dsB = new JdbcDataSource();
            dsB.setURL("jdbc:h2:mem:parent_pages_b_" + UUID.randomUUID());
            final long lastId = JdbcUtil.DEFAULT_BATCH_SIZE + 1L;

            try (Connection connA = dsA.getConnection();
                 Connection connB = dsB.getConnection()) {
                for (final Connection conn : List.of(connA, connB)) {
                    JdbcUtil.executeUpdate(conn, "CREATE TABLE routed_parent (id BIGINT PRIMARY KEY)");
                    JdbcUtil.executeUpdate(conn, "INSERT INTO routed_parent SELECT X FROM SYSTEM_RANGE(1, " + JdbcUtil.DEFAULT_BATCH_SIZE + ")");
                    JdbcUtil.executeUpdate(conn, "INSERT INTO routed_parent VALUES (" + (conn == connA ? lastId : lastId + 1) + ")");
                    JdbcUtil.executeUpdate(conn, "CREATE TABLE routed_child_one (parent_id BIGINT, label VARCHAR(64))");
                    JdbcUtil.executeUpdate(conn, "INSERT INTO routed_child_one SELECT X, '" + (conn == connA ? "from-A" : "from-B") + "' FROM SYSTEM_RANGE(1, "
                            + (lastId + 1) + ")");
                }

                final PagedRoutingParentDao dao = JdbcUtil.createDao(PagedRoutingParentDao.class, dsA);
                RoutingParentDao.NEXT_DS.set(() -> dsA);
                try (Stream<RoutedParent> stream = dao.stream(null, RoutedChildOne.class, Filters.alwaysTrue())) {
                    final Iterator<RoutedParent> rows = Stream.iteratorWithoutCloseWarning(stream);
                    for (long id = 1; id < lastId; id++) {
                        assertEquals(id, rows.next().getId());
                    }
                    assertNull(DaoUtil.pinnedDataSource(dao));
                    RoutingParentDao.NEXT_DS.set(() -> dsB);
                    assertTrue(rows.hasNext());
                    final RoutedParent last = rows.next();
                    assertEquals(lastId, last.getId());
                    assertEquals("from-A", last.getOnes().getFirst().getLabel());
                    assertFalse(rows.hasNext());
                    assertNull(DaoUtil.pinnedDataSource(dao));
                } finally {
                    RoutingParentDao.NEXT_DS.set(null);
                }
            }
        }

        @Test
        @SuppressWarnings("deprecation")
        public void testParallelJoinTasksLoadAndDeleteOutsideTransactionPinDataSourceOnWorkers() throws Exception {
            final JdbcDataSource dsA = new JdbcDataSource();
            dsA.setURL("jdbc:h2:mem:parallel_pin_a_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            final JdbcDataSource dsB = new JdbcDataSource();
            dsB.setURL("jdbc:h2:mem:parallel_pin_b_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

            try (Connection connA = dsA.getConnection();
                 Connection connB = dsB.getConnection()) {
                for (final Connection c : List.of(connA, connB)) {
                    final String tag = c == connA ? "from-A" : "from-B";
                    JdbcUtil.executeUpdate(c, "CREATE TABLE routed_parent (id BIGINT PRIMARY KEY)");
                    JdbcUtil.executeUpdate(c, "CREATE TABLE routed_child_one (parent_id BIGINT, label VARCHAR(64))");
                    JdbcUtil.executeUpdate(c, "CREATE TABLE routed_child_two (parent_id BIGINT, detail VARCHAR(64))");
                    JdbcUtil.executeUpdate(c, "INSERT INTO routed_parent VALUES (1)");
                    JdbcUtil.executeUpdate(c, "INSERT INTO routed_child_one VALUES (1, '" + tag + "')");
                    JdbcUtil.executeUpdate(c, "INSERT INTO routed_child_two VALUES (1, '" + tag + "')");
                }

                final RoutingCrudParentDao checkedDao = JdbcUtil.createDao(RoutingCrudParentDao.class, dsA);
                final RoutingUncheckedCrudParentDao uncheckedDao = JdbcUtil.createDao(RoutingUncheckedCrudParentDao.class, dsA);

                final Field pinTlField = DaoUtil.class.getDeclaredField("PINNED_DATA_SOURCE");
                pinTlField.setAccessible(true);
                final ThreadLocal<?> pinTl = (ThreadLocal<?>) pinTlField.get(null);

                final ExecutorService pool = Executors.newFixedThreadPool(2);
                final ExecutorService singleWorker = Executors.newSingleThreadExecutor();
                final Thread callerThread = Thread.currentThread();

                try {
                    final AtomicInteger routeCalls = new AtomicInteger();

                    // 1) Direct JoinTasks.load and JoinTasks.delete on a worker thread
                    for (final JoinEntityHelper<RoutedParent, ?> dao : List.<JoinEntityHelper<RoutedParent, ?>> of(checkedDao, uncheckedDao)) {
                        final DaoBase<?, ?> daoBase = (DaoBase<?, ?>) dao;
                        RoutingParentDao.NEXT_DS.set(() -> routeCalls.getAndIncrement() == 0 ? dsA : dsB);

                        routeCalls.set(0);
                        final List<DataSource> loadWorkerDs = Collections.synchronizedList(new ArrayList<>());
                        JoinTasks.load(dao, List.of("ones", "twos"), singleWorker, prop -> {
                            assertNotSame(callerThread, Thread.currentThread());
                            loadWorkerDs.add(DaoUtil.pinnedDataSource(daoBase));
                        });
                        assertEquals(1, routeCalls.get());
                        assertEquals(List.of(dsA, dsA), loadWorkerDs);
                        assertNull(singleWorker.submit(() -> pinTl.get()).get(5, TimeUnit.SECONDS), "worker ThreadLocal must be cleared after JoinTasks.load");

                        routeCalls.set(0);
                        final List<DataSource> deleteWorkerDs = Collections.synchronizedList(new ArrayList<>());
                        final int deleted = JoinTasks.delete(dao, JoinTasks.transactionState(dao), List.of("ones", "twos"), singleWorker, prop -> {
                            assertNotSame(callerThread, Thread.currentThread());
                            deleteWorkerDs.add(DaoUtil.pinnedDataSource(daoBase));
                            return 1;
                        });
                        assertEquals(2, deleted);
                        assertEquals(1, routeCalls.get());
                        assertEquals(List.of(dsA, dsA), deleteWorkerDs);
                        assertNull(singleWorker.submit(() -> pinTl.get()).get(5, TimeUnit.SECONDS),
                                "worker ThreadLocal must be cleared after JoinTasks.delete");

                        // Under an active calling-thread pin, worker threads inherit dsA without calling dataSource().
                        routeCalls.set(0);
                        RoutingParentDao.NEXT_DS.set(() -> {
                            routeCalls.incrementAndGet();
                            return dsB;
                        });
                        DaoUtil.withPinnedDataSource(daoBase, dsA, () -> {
                            final List<DataSource> inheritedLoadDs = Collections.synchronizedList(new ArrayList<>());
                            JoinTasks.load(dao, List.of("ones", "twos"), singleWorker, prop -> inheritedLoadDs.add(DaoUtil.pinnedDataSource(daoBase)));
                            assertEquals(List.of(dsA, dsA), inheritedLoadDs);

                            final List<DataSource> inheritedDeleteDs = Collections.synchronizedList(new ArrayList<>());
                            assertEquals(2, JoinTasks.delete(dao, JoinTasks.transactionState(dao), List.of("ones", "twos"), singleWorker, prop -> {
                                inheritedDeleteDs.add(DaoUtil.pinnedDataSource(daoBase));
                                return 1;
                            }));
                            assertEquals(List.of(dsA, dsA), inheritedDeleteDs);
                            assertEquals(1, JoinTasks.delete(dao, JoinTasks.transactionState(dao), List.of("ones"), Runnable::run, prop -> {
                                assertSame(dsA, DaoUtil.pinnedDataSource(daoBase));
                                return 1;
                            }));
                            assertSame(dsA, DaoUtil.pinnedDataSource(daoBase));
                            final IllegalStateException failed = new IllegalStateException("worker failed");
                            assertSame(failed, assertThrows(IllegalStateException.class,
                                    () -> JoinTasks.delete(dao, JoinTasks.transactionState(dao), List.of("ones"), singleWorker, prop -> {
                                        assertSame(dsA, DaoUtil.pinnedDataSource(daoBase));
                                        throw failed;
                                    })));
                            return null;
                        });
                        assertEquals(0, routeCalls.get());
                        assertNull(singleWorker.submit(() -> pinTl.get()).get(5, TimeUnit.SECONDS));
                    }

                    // 2) End-to-end parallel loadJoinEntities & deleteJoinEntities against H2 DB A vs DB B (outside a transaction).
                    for (final JoinEntityHelper<RoutedParent, ?> dao : List.<JoinEntityHelper<RoutedParent, ?>> of(checkedDao, uncheckedDao)) {
                        RoutingParentDao.NEXT_DS.set(() -> routeCalls.getAndIncrement() == 0 ? dsA : dsB);

                        JdbcUtil.executeUpdate(connA, "DELETE FROM routed_child_one");
                        JdbcUtil.executeUpdate(connA, "DELETE FROM routed_child_two");
                        JdbcUtil.executeUpdate(connA, "INSERT INTO routed_child_one VALUES (1, 'from-A')");
                        JdbcUtil.executeUpdate(connA, "INSERT INTO routed_child_two VALUES (1, 'from-A')");

                        routeCalls.set(0);
                        final RoutedParent p = new RoutedParent(1L);
                        dao.loadJoinEntities(p, List.of("ones", "twos"), pool);
                        assertEquals(1, routeCalls.get());
                        assertEquals("from-A", p.getOnes().getFirst().getLabel());
                        assertEquals("from-A", p.getTwos().getFirst().getDetail());

                        routeCalls.set(0);
                        assertEquals(2, dao.deleteJoinEntities(p, List.of("ones", "twos"), pool));
                        assertEquals(1, routeCalls.get());
                        JdbcUtil.executeUpdate(connA, "INSERT INTO routed_child_one VALUES (1, 'from-A')");
                        JdbcUtil.executeUpdate(connA, "INSERT INTO routed_child_two VALUES (1, 'from-A')");
                        routeCalls.set(0);
                        assertEquals(2, dao.deleteJoinEntities(List.of(p), List.of("ones", "twos"), pool));
                        assertEquals(1, routeCalls.get());
                        assertEquals(0, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM routed_child_one").queryForInt().orElseZero());
                        assertEquals(0, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM routed_child_two").queryForInt().orElseZero());
                        assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM routed_child_one").queryForInt().orElseZero(),
                                "DB B must remain untouched");
                        assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM routed_child_two").queryForInt().orElseZero(),
                                "DB B must remain untouched");
                    }
                } finally {
                    RoutingParentDao.NEXT_DS.set(null);
                    pool.shutdownNow();
                    singleWorker.shutdownNow();
                }
            }
        }
    }
}

@Table("jsp_user_role_link")
final class JspUserRoleLink {
    private Long userId;
    private Long roleId;

    public Long getUserId() {
        return userId;
    }

    public void setUserId(final Long userId) {
        this.userId = userId;
    }

    public Long getRoleId() {
        return roleId;
    }

    public void setRoleId(final Long roleId) {
        this.roleId = roleId;
    }
}
