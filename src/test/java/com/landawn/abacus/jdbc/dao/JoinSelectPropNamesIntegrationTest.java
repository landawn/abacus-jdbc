package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.function.Executable;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.query.Dsl;

/**
 * The {@code joinSelectPropNames} of the join loads:
 * <ul>
 * <li>a partial selection includes the referenced join-key properties also when the join entities of ONE source entity are
 * loaded (the single-entity plan selected exactly the given names, so {@code order.userId} stayed {@code null} for one
 * parent and was filled for two), without selecting a key the selection already names;</li>
 * <li>a {@code null}, empty or blank name is rejected up front, also when there is nothing to load (it was rejected only
 * once a join query was built).</li>
 * </ul>
 */
@Tag("integration")
@TestInstance(Lifecycle.PER_CLASS)
public class JoinSelectPropNamesIntegrationTest extends TestBase {

    @Table("jsp_user")
    public static class JspUser {
        @Id
        private Long id;
        private String name;

        @JoinedBy("id=JspOrder.userId")
        private List<JspOrder> orders;

        // many-to-many through jsp_user_role_link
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

    /** The join loads taking {@code joinSelectPropNames}, of the checked or the unchecked DAO. */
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

    private static final String BLANK_NAME_MESSAGE = "'joinSelectPropNames' cannot contain a null, empty or blank property name: ";

    private JdbcDataSource ds;
    private JspUserDao checkedDao;
    private UncheckedJspUserDao uncheckedDao;

    @BeforeAll
    public void initDb() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_select_prop_names_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection();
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

        checkedDao = JdbcUtil.createDao(JspUserDao.class, ds);
        uncheckedDao = JdbcUtil.createDao(UncheckedJspUserDao.class, ds);
    }

    // WHY: DB_CLOSE_DELAY=-1 keeps the uniquely named in-memory database for the life of the JVM unless it is shut down.
    @AfterAll
    public void shutdownDb() throws SQLException {
        try (Connection conn = ds.getConnection();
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

    // The orders of a user, loaded with only "amount" selected: the referenced join key is populated, nothing else is.
    private static void assertOrdersWithAmountAndKeyOnly(final JspUser user, final int expectedCount) {
        assertNotNull(user.getOrders(), "orders of user " + user.getId());
        assertEquals(expectedCount, user.getOrders().size(), "orders of user " + user.getId());

        for (final JspOrder order : user.getOrders()) {
            assertEquals(user.getId(), order.getUserId(), "the referenced join key is selected with a partial selection");
            assertNotNull(order.getAmount());
            assertNull(order.getId(), "no other column is added to the selection");
            assertNull(order.getNote(), "no other column is added to the selection");
        }
    }

    private static void assertRolesWithNameAndKeyOnly(final JspUser user, final int expectedCount) {
        assertNotNull(user.getRoles(), "roles of user " + user.getId());
        assertEquals(expectedCount, user.getRoles().size(), "roles of user " + user.getId());

        for (final JspRole role : user.getRoles()) {
            assertNotNull(role.getId(), "the referenced join key is selected with a partial selection");
            assertNotNull(role.getName());
            assertNull(role.getNote(), "no other column is added to the selection");
        }
    }

    // One parent: loaded through the single-entity plan, which selected exactly the given names.
    @Test
    public void testOneParent_PartialSelection_PopulatesTheReferencedKey_OneToMany() throws Exception {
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
    public void joinProjectionsRejectDatabaseCommentsBeforeReplacingAssociations() {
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
    public void joinProjectionsPreserveQuotedCommentMarkersAndH2Backslashes() throws Exception {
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

    // Two parents (the batch plan): the same shape as for one parent.
    @Test
    public void testTwoParents_PartialSelection_PopulatesTheReferencedKey_OneToMany() throws Exception {
        for (final Loader loader : loaders()) {
            final JspUser user1 = new JspUser(1L);
            final JspUser user2 = new JspUser(2L);

            loader.load(List.of(user1, user2), "orders", List.of("amount"));

            assertOrdersWithAmountAndKeyOnly(user1, 2);
            assertOrdersWithAmountAndKeyOnly(user2, 1);
        }
    }

    // loadJoinEntitiesIfAbsent loads the parents whose property is null: with one of two absent, the single-entity plan is
    // used, so the shape of the loaded orders depended on how many parents happened to be absent.
    @Test
    public void testIfAbsent_OneOfTwoParentsAbsent_PopulatesTheReferencedKey() throws Exception {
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

    // Many-to-many: the referenced key (role.id) is selected for one parent and for two.
    @Test
    public void testPartialSelection_PopulatesTheReferencedKey_ManyToMany() throws Exception {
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

    private static String selectList(final String sql) {
        return sql.substring("SELECT ".length(), sql.indexOf(" FROM "));
    }

    // The number of selected columns that are the given column (whatever their alias).
    private static int selectedColumnCount(final String sql, final String columnName) {
        int count = 0;

        for (final String item : selectList(sql).split(",")) {
            final String column = item.trim().split(" ")[0];

            if (column.equalsIgnoreCase(columnName)) {
                count++;
            }
        }

        return count;
    }

    // The single-entity SELECT: the missing key is added once, a key the selection names (under its property name or its
    // column name) is not added again, and select-all is unchanged.
    @Test
    public void testSingleEntitySelectSql_AddsOnlyAMissingKey() {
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

        // The batch plan of one source entity builds the same statement.
        assertEquals(partial, ordersJoin.batchSelectSqlPlan(Dsl.PSC)._1.apply(List.of("amount"), 1));
    }

    private static void assertBlankNameRejected(final Collection<String> select, final Executable call) {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call);
        assertEquals(BLANK_NAME_MESSAGE + select, e.getMessage());
    }

    // No entities: nothing is loaded, so nothing built the join query that used to reject the name.
    @Test
    public void testNoEntities_BlankSelectNameRejected() {
        for (final Loader loader : loaders()) {
            for (final Collection<String> select : Arrays.<Collection<String>> asList(List.of(" "), List.of(""), Arrays.asList("amount", null))) {
                for (final Collection<JspUser> none : Arrays.<Collection<JspUser>> asList(null, new ArrayList<>())) {
                    assertBlankNameRejected(select, () -> loader.load(none, JspOrder.class, select));
                    // The single-name collection overload is a built-in of the DAO implementation, not an interface default.
                    assertBlankNameRejected(select, () -> loader.load(none, "orders", select));
                    assertBlankNameRejected(select, () -> loader.loadIfAbsent(none, JspOrder.class, select));
                    assertBlankNameRejected(select, () -> loader.loadIfAbsent(none, "orders", select));
                }
            }
        }
    }

    // The property is already set on every entity: loadJoinEntitiesIfAbsent loads nothing.
    @Test
    public void testIfAbsent_PropertyAlreadySet_BlankSelectNameRejected() {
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

    // With something to load, the name is rejected with the same exception, before any join is loaded.
    @Test
    public void testEntitiesToLoad_BlankSelectNameRejectedBeforeAnyLoad() {
        final List<String> select = List.of("amount", " ");

        for (final Loader loader : loaders()) {
            final JspUser user = new JspUser(1L);

            assertBlankNameRejected(select, () -> loader.load(user, JspOrder.class, select));
            assertBlankNameRejected(select, () -> loader.load(List.of(user), JspOrder.class, select));
            // The single-name overloads are built-ins of the DAO implementation: no interface default checks the names first.
            assertBlankNameRejected(select, () -> loader.load(user, "orders", select));
            assertBlankNameRejected(select, () -> loader.load(List.of(user), "orders", select));
            assertBlankNameRejected(select, () -> loader.loadIfAbsent(user, "orders", select));
            assertBlankNameRejected(select, () -> loader.loadIfAbsent(List.of(user), "orders", select));
            assertBlankNameRejected(select, () -> loader.loadIfAbsent(user, JspOrder.class, select));
            assertBlankNameRejected(select, () -> loader.loadIfAbsent(List.of(user), JspOrder.class, select));

            assertNull(user.getOrders(), "nothing was loaded");
        }
    }

    // A null or empty selection selects all, and the other argument checks keep their order and their conditions.
    @Test
    public void testSelectAllAndOtherArgumentChecksUnchanged() {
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

            // The join entity class is still checked first, and an unknown one still only for non-empty entities.
            assertEquals("'joinEntityClass' cannot be null",
                    assertThrows(IllegalArgumentException.class, () -> loader.load(new ArrayList<>(), (Class<?>) null, List.of(" "))).getMessage());
            assertDoesNotThrow(() -> loader.load(new ArrayList<>(), String.class, null));
            assertDoesNotThrow(() -> loader.loadIfAbsent(new ArrayList<>(), String.class, null));
            // The join property name is checked before the selection.
            assertTrue(assertThrows(IllegalArgumentException.class, () -> loader.loadIfAbsent(new ArrayList<>(), "noSuchProp", List.of(" "))).getMessage()
                    .contains("noSuchProp"));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> loader.loadIfAbsent(new JspUser(1L), "noSuchProp", List.of(" "))).getMessage()
                    .contains("noSuchProp"));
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
