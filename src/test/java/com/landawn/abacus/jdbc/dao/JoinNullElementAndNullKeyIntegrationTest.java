package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;

/**
 * Argument checks of the join loads and deletes of several properties that used to happen too late:
 * <ul>
 * <li>a {@code null} element is rejected on the calling thread by the executor-based {@code loadJoinEntities} and
 * {@code deleteJoinEntities} of several names, before any task is submitted (each task rejected it on its own);</li>
 * <li>a disallowed {@code null}/default join key is rejected before a sequential delete of several properties opens its
 * transaction scope (it was rejected while the first DELETE was bound, inside the scope, which marked the caller's
 * transaction rollback-only), and on the calling thread by the executor-based loads and deletes of several properties, before
 * any task is submitted (outside a transaction, the delete task of another property had committed its deletes);</li>
 * <li>a {@code null}, empty or blank source property name of the join-loading find/list/stream/get overloads is rejected up
 * front, naming {@code sourceSelectPropNames}.</li>
 * </ul>
 */
@Tag("integration")
@TestInstance(Lifecycle.PER_CLASS)
public class JoinNullElementAndNullKeyIntegrationTest extends TestBase {

    @Table("jnk_user")
    public static class JnkUser {
        @Id
        private Long id;
        private String name;

        // Two join properties of the same type: the deletes by join entity class cover both, in one transaction scope.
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

    // Neither DAO allows null/default join keys.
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

    private static final List<String> NAMES = List.of("orders", "backupOrders");
    private static final String NULL_KEY_MESSAGE = "The join property value can't be null or default for property: id";
    private static final String NULL_ADDRESS_KEY_MESSAGE = "The join property value can't be null or default for property: addressId";

    private JdbcDataSource ds;
    private JnkUserDao checkedDao;
    private UncheckedJnkUserDao uncheckedDao;
    private JnkAddrUserDao checkedAddrDao;
    private UncheckedJnkAddrUserDao uncheckedAddrDao;

    @BeforeAll
    public void initDb() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_null_element_and_key_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE jnk_user (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            st.execute("CREATE TABLE jnk_order (id BIGINT PRIMARY KEY, user_id BIGINT)");
            st.execute("CREATE TABLE jnk_addr_user (id BIGINT PRIMARY KEY, address_id BIGINT)");
            st.execute("CREATE TABLE jnk_address (id BIGINT PRIMARY KEY, street VARCHAR(64))");
        }

        checkedDao = JdbcUtil.createDao(JnkUserDao.class, ds);
        uncheckedDao = JdbcUtil.createDao(UncheckedJnkUserDao.class, ds);
        checkedAddrDao = JdbcUtil.createDao(JnkAddrUserDao.class, ds);
        uncheckedAddrDao = JdbcUtil.createDao(UncheckedJnkAddrUserDao.class, ds);
    }

    // WHY: DB_CLOSE_DELAY=-1 keeps the uniquely named in-memory database for the life of the JVM unless it is shut down.
    @AfterAll
    public void shutdownDb() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("SHUTDOWN");
        }
    }

    @BeforeEach
    public void seed() throws SQLException {
        try (Connection conn = ds.getConnection();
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
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    /** Counts the tasks handed to it and runs them on the calling thread. */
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

    private List<ParallelCall> parallelCallsOfSeveralNames() {
        return List.of((entities, executor) -> checkedDao.loadJoinEntities(entities, NAMES, executor),
                (entities, executor) -> uncheckedDao.loadJoinEntities(entities, NAMES, executor),
                (entities, executor) -> checkedDao.deleteJoinEntities(entities, NAMES, executor),
                (entities, executor) -> uncheckedDao.deleteJoinEntities(entities, NAMES, executor),
                // The overloads of all join properties (which checked it already) share the check.
                (entities, executor) -> checkedDao.loadAllJoinEntities(entities, executor),
                (entities, executor) -> uncheckedDao.loadAllJoinEntities(entities, executor),
                (entities, executor) -> checkedDao.deleteAllJoinEntities(entities, executor),
                (entities, executor) -> uncheckedDao.deleteAllJoinEntities(entities, executor));
    }

    // Outside a transaction the tasks run on the executor: with a null element, none is submitted, and the exception is the
    // rejection itself, without the rejections of the other tasks as suppressed duplicates.
    @Test
    public void testParallelOverloadsOfSeveralNames_NullElement_RejectedBeforeAnyTaskIsSubmitted() throws Exception {
        for (final Collection<JnkUser> withNull : List.of(Arrays.asList(new JnkUser(1L), null), Arrays.asList(null, new JnkUser(1L)))) {
            int callIndex = 0;

            for (final ParallelCall call : parallelCallsOfSeveralNames()) {
                final String label = "call " + callIndex++;
                final CountingExecutor executor = new CountingExecutor();

                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> call.call(withNull, executor), label);

                assertEquals(0, executor.submitted.get(), label + ": no task is submitted for a collection with a null element");
                assertEquals(0, e.getSuppressed().length, label + ": no duplicate rejection of another task");
                assertTrue(e.getMessage().contains("'entities'"), label + ": " + e.getMessage());

                // An executor that refuses every task does not replace the documented exception.
                assertThrows(IllegalArgumentException.class, () -> call.call(withNull, REJECTING_EXECUTOR), label);
            }

            assertEquals(3, orderCount(), "nothing was deleted");
        }
    }

    // The names are still checked first, and valid arguments still run one task per distinct name.
    @Test
    public void testParallelOverloadsOfSeveralNames_OtherChecksAndValidCalls() throws Exception {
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

    private static void assertNullKeyRejected(final String label, final Executable call) {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call, label);
        assertTrue(e.getMessage().startsWith(NULL_KEY_MESSAGE), label + ": " + e.getMessage());
    }

    // An entity whose id (the join key) is null: every sequential delete of several join properties rejects it before its
    // transaction scope begins, so a caller's transaction stays active and can still commit.
    @Test
    public void testSequentialDeletesOfSeveralProperties_NullJoinKey_LeaveCallerTransactionActive() throws Exception {
        final JnkUser noId = new JnkUser();
        final JnkUser seeded = new JnkUser(1L);
        final List<JnkUser> withNoId = List.of(seeded, noId);
        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);

        try {
            // entity x (names | class | all)
            assertNullKeyRejected("checked entity names", () -> checkedDao.deleteJoinEntities(noId, NAMES));
            assertNullKeyRejected("unchecked entity names", () -> uncheckedDao.deleteJoinEntities(noId, NAMES));
            assertNullKeyRejected("checked entity class", () -> checkedDao.deleteJoinEntities(noId, JnkOrder.class));
            assertNullKeyRejected("unchecked entity class", () -> uncheckedDao.deleteJoinEntities(noId, JnkOrder.class));
            assertNullKeyRejected("checked entity all", () -> checkedDao.deleteAllJoinEntities(noId));
            assertNullKeyRejected("unchecked entity all", () -> uncheckedDao.deleteAllJoinEntities(noId));

            // entities x (names | class | all)
            assertNullKeyRejected("checked entities names", () -> checkedDao.deleteJoinEntities(withNoId, NAMES));
            assertNullKeyRejected("unchecked entities names", () -> uncheckedDao.deleteJoinEntities(withNoId, NAMES));
            assertNullKeyRejected("checked entities class", () -> checkedDao.deleteJoinEntities(withNoId, JnkOrder.class));
            assertNullKeyRejected("unchecked entities class", () -> uncheckedDao.deleteJoinEntities(withNoId, JnkOrder.class));
            assertNullKeyRejected("checked entities all", () -> checkedDao.deleteAllJoinEntities(withNoId));
            assertNullKeyRejected("unchecked entities all", () -> uncheckedDao.deleteAllJoinEntities(withNoId));

            // In a transaction, the executor overloads delete as the sequential ones do.
            assertNullKeyRejected("checked entity names executor", () -> checkedDao.deleteJoinEntities(noId, NAMES, REJECTING_EXECUTOR));
            assertNullKeyRejected("unchecked entities names executor", () -> uncheckedDao.deleteJoinEntities(withNoId, NAMES, REJECTING_EXECUTOR));
            assertNullKeyRejected("checked entities all executor", () -> checkedDao.deleteAllJoinEntities(withNoId, REJECTING_EXECUTOR));

            // A single property of a single entity opens no scope: as before.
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

    // The delete of ONE join property for several entities opens its transaction scope in the DAO implementation, which must
    // check the join keys before it as well (with JoinInfo.checkAllJoinKeys).
    @Test
    public void testSequentialDeleteOfOnePropertyForSeveralEntities_NullJoinKey_LeavesCallerTransactionActive() throws Exception {
        final List<JnkUser> withNoId = List.of(new JnkUser(1L), new JnkUser());
        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);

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

    // Valid keys: the deletes of several properties still run in one scope of the caller's transaction and commit with it.
    @Test
    public void testSequentialDeletesOfSeveralProperties_ValidKeys_StillDelete() throws Exception {
        final SqlTransaction tran = JdbcUtil.beginTransaction(ds);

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

    private interface ExecutorCall {
        void call(Executor executor) throws Exception;
    }

    private static void assertNullAddressKeyRejected(final String label, final Executable call) {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call, label);
        assertTrue(e.getMessage().startsWith(NULL_ADDRESS_KEY_MESSAGE), label + ": " + e.getMessage());
        assertEquals(0, e.getSuppressed().length, label + ": no duplicate rejection of another task");
    }

    @Test
    public void testConditionalLoadValidatesTheOnlyMissingJoinBeforeSubmittingItsTask() {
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

    // BUG FIX: outside a transaction, the Executor (and inParallel) deletes of several join properties checked the join keys
    // only in each property's task: with a disallowed null key of one property (address, on addressId), the task of the other
    // one (orders, on id) had already deleted, and committed, the orders. The parallel deletes and loads now reject it on the
    // calling thread, before any task is submitted, as the sequential deletes reject it before their scope begins (a load
    // also loaded the other property first, and an executor refusing a task replaced the IllegalArgumentException).
    @Test
    @SuppressWarnings("deprecation")
    public void testParallelOverloadsOfSeveralProperties_NullKeyOfOneProperty_RejectedBeforeAnyTaskIsSubmitted() throws Exception {
        final List<String> names = List.of("orders", "address");
        final JnkAddrUser noAddress = new JnkAddrUser(1L, null);
        final List<JnkAddrUser> withNoAddress = List.of(new JnkAddrUser(2L, 5L), noAddress);
        final List<ExecutorCall> calls = List.of(executor -> checkedAddrDao.deleteJoinEntities(noAddress, names, executor),
                executor -> uncheckedAddrDao.deleteJoinEntities(noAddress, names, executor),
                executor -> checkedAddrDao.deleteJoinEntities(withNoAddress, names, executor),
                executor -> uncheckedAddrDao.deleteJoinEntities(withNoAddress, names, executor),
                executor -> checkedAddrDao.deleteAllJoinEntities(noAddress, executor), executor -> uncheckedAddrDao.deleteAllJoinEntities(noAddress, executor),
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

            // An executor that refuses every task does not replace the documented exception.
            assertNullAddressKeyRejected(label + " (rejecting executor)", () -> call.call(REJECTING_EXECUTOR));

            assertEquals(3, orderCount(), label + ": no order was deleted");
            assertEquals(1, count("jnk_address"), label + ": no address was deleted");

            for (final JnkAddrUser user : withNoAddress) {
                assertNull(user.getOrders(), label + ": no join was loaded");
                assertNull(user.getAddress(), label + ": no join was loaded");
            }
        }

        // The inParallel overloads, which run the tasks on the DAO's executor.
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

        // Valid keys: one task per join property, as before.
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

    // The join-loading find/list/stream/get/getOrNull overloads reject a null, empty or blank source property name up front,
    // naming the argument, as batchGet does: it was rejected only by the select of the main entity, with a message of its own.
    @Test
    public void testSourceSelectPropNames_NullEmptyOrBlankName_RejectedUpFront() throws SQLException {
        final Condition cond = Filters.eq("id", 1L);
        final List<Class<?>> classes = List.of(JnkOrder.class);

        for (final Collection<String> names : List.<Collection<String>> of(Arrays.asList("id", " "), Arrays.asList("id", ""), Arrays.asList("id", null))) {
            final List<Executable> calls = List.of(() -> checkedDao.findFirst(names, JnkOrder.class, cond), () -> checkedDao.findFirst(names, classes, cond),
                    () -> checkedDao.findFirst(names, true, cond), () -> checkedDao.findFirst(names, false, cond),
                    () -> checkedDao.findOnlyOne(names, JnkOrder.class, cond), () -> checkedDao.findOnlyOne(names, classes, cond),
                    () -> checkedDao.findOnlyOne(names, true, cond), () -> checkedDao.findOnlyOne(names, false, cond),
                    () -> checkedDao.list(names, JnkOrder.class, cond), () -> checkedDao.list(names, classes, cond), () -> checkedDao.list(names, true, cond),
                    () -> checkedDao.list(names, false, cond), () -> checkedDao.stream(names, JnkOrder.class, cond),
                    () -> checkedDao.stream(names, classes, cond), () -> checkedDao.stream(names, List.<Class<?>> of(), cond),
                    () -> checkedDao.stream(names, true, cond), () -> checkedDao.stream(names, false, cond), () -> checkedDao.get(1L, names, JnkOrder.class),
                    () -> checkedDao.get(1L, names, classes), () -> checkedDao.get(1L, names, true), () -> checkedDao.get(1L, names, false),
                    () -> checkedDao.getOrNull(1L, names, JnkOrder.class), () -> checkedDao.getOrNull(1L, names, classes),
                    () -> checkedDao.getOrNull(1L, names, true), () -> checkedDao.getOrNull(1L, names, false),
                    () -> uncheckedDao.findFirst(names, JnkOrder.class, cond), () -> uncheckedDao.findFirst(names, classes, cond),
                    () -> uncheckedDao.findFirst(names, true, cond), () -> uncheckedDao.findFirst(names, false, cond),
                    () -> uncheckedDao.findOnlyOne(names, JnkOrder.class, cond), () -> uncheckedDao.findOnlyOne(names, classes, cond),
                    () -> uncheckedDao.findOnlyOne(names, true, cond), () -> uncheckedDao.findOnlyOne(names, false, cond),
                    () -> uncheckedDao.list(names, JnkOrder.class, cond), () -> uncheckedDao.list(names, classes, cond),
                    () -> uncheckedDao.list(names, true, cond), () -> uncheckedDao.list(names, false, cond),
                    () -> uncheckedDao.stream(names, JnkOrder.class, cond), () -> uncheckedDao.stream(names, classes, cond),
                    () -> uncheckedDao.stream(names, true, cond), () -> uncheckedDao.get(1L, names, JnkOrder.class), () -> uncheckedDao.get(1L, names, classes),
                    () -> uncheckedDao.get(1L, names, true), () -> uncheckedDao.get(1L, names, false), () -> uncheckedDao.getOrNull(1L, names, JnkOrder.class),
                    () -> uncheckedDao.getOrNull(1L, names, classes), () -> uncheckedDao.getOrNull(1L, names, true),
                    () -> uncheckedDao.getOrNull(1L, names, false));
            int callIndex = 0;

            for (final Executable call : calls) {
                final String label = "call " + callIndex++ + " with " + names;
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call, label);

                assertTrue(e.getMessage().contains("'sourceSelectPropNames'"), label + ": " + e.getMessage());
            }
        }

        // A valid selection still works, with the join keys added.
        final JnkUser user = checkedDao.findFirst(List.of("name"), JnkOrder.class, cond).orElseThrow();
        assertEquals(2, user.getOrders().size());
        assertFalse(uncheckedDao.list(List.of("name"), true, cond).isEmpty());
    }

    // The checks the interfaces (and the DAO implementation) run before a scope: the rule of the parameter setters, per join.
    @Test
    public void testJoinInfoCheckJoinKeys() {
        final JoinInfo ordersJoin = JoinInfo.getPropJoinInfo(JnkUserDao.class, JnkUser.class, "jnk_user", "orders");

        ordersJoin.checkJoinKeys(new JnkUser(1L));
        ordersJoin.checkAllJoinKeys(List.of(new JnkUser(1L), new JnkUser(2L)));
        ordersJoin.checkAllJoinKeys(List.of());

        assertNullKeyRejected("null key", () -> ordersJoin.checkJoinKeys(new JnkUser()));
        assertNullKeyRejected("null key of an element", () -> ordersJoin.checkAllJoinKeys(List.of(new JnkUser(1L), new JnkUser())));
        assertThrows(IllegalArgumentException.class, () -> ordersJoin.checkJoinKeys(null));
        assertThrows(IllegalArgumentException.class, () -> ordersJoin.checkAllJoinKeys(null));
        assertThrows(IllegalArgumentException.class, () -> ordersJoin.checkAllJoinKeys(Arrays.asList(new JnkUser(1L), null)));

        // A DAO that allows null/default join keys accepts them here as well.
        final JoinInfo lenientJoin = JoinInfo.getPropJoinInfo(LenientJnkUserDao.class, JnkUser.class, "jnk_user", "orders");

        lenientJoin.checkJoinKeys(new JnkUser());
        lenientJoin.checkAllJoinKeys(List.of(new JnkUser(1L), new JnkUser()));

        // Every value being allowed, the lenient check reads no key (here through a getter, as no field backs the key); it
        // still rejects a null entity.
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

    @com.landawn.abacus.jdbc.annotation.DaoConfig(allowNullOrDefaultJoinKeys = true)
    public interface LenientJnkGetterUserDao extends Dao<JnkGetterUser, LenientJnkGetterUserDao>, JoinEntityHelper<JnkGetterUser, LenientJnkGetterUserDao> {
    }

    @com.landawn.abacus.jdbc.annotation.DaoConfig(allowNullOrDefaultJoinKeys = true)
    public interface LenientJnkUserDao extends CrudDao<JnkUser, Long, LenientJnkUserDao>, CrudJoinEntityHelper<JnkUser, Long, LenientJnkUserDao> {
    }
}
