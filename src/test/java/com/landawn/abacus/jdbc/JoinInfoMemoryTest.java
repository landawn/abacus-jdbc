package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReferenceArray;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.JoinEntityHelperIntegrationTest;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudJoinEntityHelper;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.util.function.Function;

@Tag("2025")
class JoinInfoMemoryTest {
    @DaoConfig(allowNullOrDefaultJoinKeys = false)
    interface StrictUserDao {
    }

    @Test
    void entitiesWithoutJoinsDoNotRetainTableKeys() throws Exception {
        final Map<String, JoinInfo> first = JoinInfo.getEntityJoinInfo(getClass(), JoinInfoTest.OrderEntity.class, "empty_0");

        for (int i = 1; i <= 10_000; i++) {
            assertSame(first, JoinInfo.getEntityJoinInfo(getClass(), JoinInfoTest.OrderEntity.class, "empty_" + i));
            assertTrue(JoinInfo.getJoinEntityPropNamesByType(getClass(), JoinInfoTest.OrderEntity.class, "empty_" + i, getClass()).isEmpty());
        }

        final AtomicReferenceArray<?> slots = metadataSlots(JoinInfoTest.OrderEntity.class);
        assertEquals(null, slots.get(0));
        assertEquals(null, slots.get(1));
    }

    @Test
    void tableChurnReusesEntityMetadataWithoutGrowingCache() throws Exception {
        final String table = "bounded_first";
        final Map<String, JoinInfo> first = JoinInfo.getEntityJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, table);
        final List<String> names = JoinInfo.getJoinEntityPropNamesByType(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, table,
                JoinInfoTest.OrderEntity.class);
        final String sql = first.get("orders").selectSqlPlan(Dsl.PSC)._1.apply(null);

        for (int i = 0; i < 2_048; i++) {
            final String rotatingTable = "bounded_partition_" + i;
            assertSame(first, JoinInfo.getEntityJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, rotatingTable));
            assertEquals(List.of("orders"), JoinInfo.getJoinEntityPropNamesByType(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, rotatingTable,
                    JoinInfoTest.OrderEntity.class));
        }

        assertEquals(List.of("orders"), names);
        assertThrows(UnsupportedOperationException.class, () -> names.add("other"));
        assertThrows(UnsupportedOperationException.class, () -> first.remove("orders"));
        assertEquals(sql, first.get("orders").selectSqlPlan(Dsl.PSC)._1.apply(null));
        assertTrue(first.get("orders").allowNullOrDefaultJoinKeys);

        // Strict vs lenient @DaoConfig settings occupy separate ClassValue slots on the entity class.
        final Map<String, JoinInfo> strict = JoinInfo.getEntityJoinInfo(StrictUserDao.class, JoinInfoTest.UserEntity.class, table);
        assertNotSame(first, strict);
        assertFalse(strict.get("orders").allowNullOrDefaultJoinKeys);
    }

    @Test
    void recentlyUsedEntriesSurviveTableChurn() throws Exception {
        final Map<String, JoinInfo> hot = JoinInfo.getEntityJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, "hot_table");

        for (int i = 0; i < 4_096; i++) {
            JoinInfo.getEntityJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, "cold_partition_" + i);
            assertSame(hot, JoinInfo.getEntityJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, "hot_table"));
        }
    }

    @Test
    void retainAndReleaseHooksAreSafeNoOpsAndPreserveCachedMetadata() throws Exception {
        final String table = "dao_owned";
        final Map<String, JoinInfo> metadata = JoinInfo.getEntityJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, table);
        JoinInfo.retainDaoJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, table, metadata);

        for (int i = 0; i < 2_048; i++) {
            JoinInfo.getEntityJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, "dao_churn_" + i);
        }

        assertSame(metadata, JoinInfo.getEntityJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, table));
        assertEquals(List.of("orders"),
                JoinInfo.getJoinEntityPropNamesByType(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, table, JoinInfoTest.OrderEntity.class));

        JoinInfo.releaseDaoJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, table, metadata);
        JoinInfo.releaseDaoJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, table, metadata);

        assertSame(metadata, JoinInfo.getEntityJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, table));
    }

    static final String REENTRANT_TABLE = "reentrant_user";

    // Its many-to-many link class, ReentrantUserRoleLink, looks up this join metadata from its static initializer.
    public static final class ReentrantUser {
        private long userId;

        @JoinedBy("userId = ReentrantUserRoleLink.userId, ReentrantUserRoleLink.roleId = roleId")
        private List<RoleLookupEntity> roles;

        public long getUserId() {
            return userId;
        }

        public void setUserId(final long userId) {
            this.userId = userId;
        }

        public List<RoleLookupEntity> getRoles() {
            return roles;
        }

        public void setRoles(final List<RoleLookupEntity> roles) {
            this.roles = roles;
        }
    }

    @Test
    void lookupFromAnEntityInitializerDuringTheBuildSucceeds() throws Exception {
        final Map<String, JoinInfo> joinInfo = JoinInfo.getEntityJoinInfo(JoinInfoMemoryTest.class, ReentrantUser.class, REENTRANT_TABLE);

        // Built outside ClassValue.computeValue and without holding a lock, the nested lookup succeeds and shares the published map.
        assertSame(joinInfo, ReentrantUserRoleLink.NESTED_LOOKUP, String.valueOf(ReentrantUserRoleLink.NESTED_LOOKUP));
        assertSame(joinInfo, JoinInfo.getEntityJoinInfo(JoinInfoMemoryTest.class, ReentrantUser.class, REENTRANT_TABLE));
    }

    static final String RACE_TABLE = "promotion_race_user";
    static final CountDownLatch RACE_BUILDING = new CountDownLatch(1);
    static final CountDownLatch RACE_REGISTERED = new CountDownLatch(1);

    // Its many-to-many link class, RaceUserRoleLink, holds the first lookup while building join metadata until
    // the test submits a concurrent lookup so both threads race to publish and share one metadata instance.
    public static final class RaceUser {
        private long userId;

        @JoinedBy("userId = RaceUserRoleLink.userId, RaceUserRoleLink.roleId = roleId")
        private List<RoleLookupEntity> roles;

        public long getUserId() {
            return userId;
        }

        public void setUserId(final long userId) {
            this.userId = userId;
        }

        public List<RoleLookupEntity> getRoles() {
            return roles;
        }

        public void setRoles(final List<RoleLookupEntity> roles) {
            this.roles = roles;
        }
    }

    @Test
    void concurrentLookupsPublishAndShareSingleMetadataInstance() throws Exception {
        final ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            final Future<Map<String, JoinInfo>> first = executor.submit(() -> JoinInfo.getEntityJoinInfo(JoinInfoMemoryTest.class, RaceUser.class, RACE_TABLE));
            assertTrue(RACE_BUILDING.await(10, TimeUnit.SECONDS));

            final Future<Map<String, JoinInfo>> second = executor
                    .submit(() -> JoinInfo.getEntityJoinInfo(JoinInfoMemoryTest.class, RaceUser.class, RACE_TABLE + "_2"));
            RACE_REGISTERED.countDown();

            final Map<String, JoinInfo> firstMap = first.get(20, TimeUnit.SECONDS);
            final Map<String, JoinInfo> secondMap = second.get(20, TimeUnit.SECONDS);
            assertSame(firstMap, secondMap);
            assertSame(firstMap, JoinInfo.getEntityJoinInfo(JoinInfoMemoryTest.class, RaceUser.class, RACE_TABLE));
        } finally {
            RACE_REGISTERED.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void daoCreationBuildsItsJoinPlansAndRetainsItsMetadata() throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_retention_" + System.nanoTime());
        final JoinEntityHelperIntegrationTest.JoinUserDao dao = JdbcUtil.createDao(JoinEntityHelperIntegrationTest.JoinUserDao.class, ds);
        final Map<String, JoinInfo> daoJoinInfo = JoinInfo.getEntityJoinInfo(dao.targetDaoInterface(), dao.targetEntityClass(), dao.targetTableName());
        assertFalse(daoJoinInfo.isEmpty());

        for (final JoinInfo info : daoJoinInfo.values()) {
            assertFalse(plansOf(info).isEmpty(), "DAO creation must build the plans of its dialect");
        }

        for (int i = 0; i < 2_048; i++) {
            JoinInfo.getEntityJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, "dao_creation_churn_" + i);
        }

        assertSame(daoJoinInfo, JoinInfo.getEntityJoinInfo(dao.targetDaoInterface(), dao.targetEntityClass(), dao.targetTableName()));
    }

    // Dedicated entities so PlanFailureUserDao and UnannotatedMethodUserDao do not share ClassValue metadata with JoinUserDao.
    public static final class PlanFailureUser {
        @Id
        private long userId;

        @JoinedBy("userId")
        private List<JoinInfoTest.OrderEntity> primaryOrders;

        @JoinedBy("userId")
        private List<JoinInfoTest.OrderEntity> secondaryOrders;

        public long getUserId() {
            return userId;
        }

        public void setUserId(final long userId) {
            this.userId = userId;
        }

        public List<JoinInfoTest.OrderEntity> getPrimaryOrders() {
            return primaryOrders;
        }

        public void setPrimaryOrders(final List<JoinInfoTest.OrderEntity> primaryOrders) {
            this.primaryOrders = primaryOrders;
        }

        public List<JoinInfoTest.OrderEntity> getSecondaryOrders() {
            return secondaryOrders;
        }

        public void setSecondaryOrders(final List<JoinInfoTest.OrderEntity> secondaryOrders) {
            this.secondaryOrders = secondaryOrders;
        }
    }

    // Used only by daoCreationFailsWhenItsJoinPlansCannotBeBuilt, so no other test shares its join metadata.
    public interface PlanFailureUserDao
            extends UncheckedCrudDao<PlanFailureUser, Long, PlanFailureUserDao>, UncheckedCrudJoinEntityHelper<PlanFailureUser, Long, PlanFailureUserDao> {
    }

    @Test
    void daoCreationFailsWhenItsJoinPlansCannotBeBuilt() throws Exception {
        final Class<PlanFailureUser> entityClass = PlanFailureUser.class;
        final String tableName = "plan_failure_user";
        final Map<String, JoinInfo> joinInfo = JoinInfo.getEntityJoinInfo(PlanFailureUserDao.class, entityClass, tableName);
        assertTrue(joinInfo.size() > 1);

        // Fail only the last join, after the earlier joins of the same DAO have been planned successfully.
        final JoinInfo failing = new ArrayList<>(joinInfo.values()).get(joinInfo.size() - 1);
        final Field builderField = JoinInfo.class.getDeclaredField("planBuilder");
        builderField.setAccessible(true);
        final Object builder = builderField.get(failing);
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_plan_failure_" + System.nanoTime());

        builderField.set(failing, (Function<Dsl, Object>) dsl -> {
            throw new IllegalStateException("injected join plan failure");
        });

        try {
            final IllegalStateException e = assertThrows(IllegalStateException.class, () -> JdbcUtil.createDao(PlanFailureUserDao.class, ds));
            assertEquals("injected join plan failure", e.getMessage());
            assertFalse(registeredDaos().stream().anyMatch(PlanFailureUserDao.class::isInstance), "a DAO whose join plans failed must not be registered");
        } finally {
            builderField.set(failing, builder);
        }

        assertTrue(plansOf(failing).isEmpty(), "the failed build must not publish plans");

        // Once the plans can be built, creating the same DAO succeeds and publishes it.
        final PlanFailureUserDao dao = JdbcUtil.createDao(PlanFailureUserDao.class, ds);
        assertEquals(tableName, dao.targetTableName());
        assertSame(joinInfo, JoinInfo.getEntityJoinInfo(PlanFailureUserDao.class, entityClass, tableName));
        assertTrue(registeredDaos().stream().anyMatch(it -> it == dao));

        for (final JoinInfo info : joinInfo.values()) {
            assertFalse(plansOf(info).isEmpty());
        }
    }

    public static final class UnannotatedMethodUser {
        @Id
        private long userId;

        @JoinedBy("userId")
        private List<JoinInfoTest.OrderEntity> orders;

        public long getUserId() {
            return userId;
        }

        public void setUserId(final long userId) {
            this.userId = userId;
        }

        public List<JoinInfoTest.OrderEntity> getOrders() {
            return orders;
        }

        public void setOrders(final List<JoinInfoTest.OrderEntity> orders) {
            this.orders = orders;
        }
    }

    // Used only by invalidDaoIsRejectedBeforeItsJoinPlansAreBuilt: the unannotated abstract method fails DAO validation.
    public interface UnannotatedMethodUserDao extends UncheckedCrudDao<UnannotatedMethodUser, Long, UnannotatedMethodUserDao>,
            UncheckedCrudJoinEntityHelper<UnannotatedMethodUser, Long, UnannotatedMethodUserDao> {
        List<UnannotatedMethodUser> listWithoutQuery();
    }

    @Test
    void invalidDaoIsRejectedBeforeItsJoinPlansAreBuilt() throws Exception {
        final Class<UnannotatedMethodUser> entityClass = UnannotatedMethodUser.class;
        final String tableName = "unannotated_method_user";
        final Map<String, JoinInfo> joinInfo = JoinInfo.getEntityJoinInfo(UnannotatedMethodUserDao.class, entityClass, tableName);
        final Field builderField = JoinInfo.class.getDeclaredField("planBuilder");
        builderField.setAccessible(true);
        final Map<JoinInfo, Object> builders = new java.util.IdentityHashMap<>();
        final java.util.concurrent.atomic.AtomicInteger builds = new java.util.concurrent.atomic.AtomicInteger();
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_plan_order_" + System.nanoTime());

        for (final JoinInfo info : joinInfo.values()) {
            builders.put(info, builderField.get(info));
            builderField.set(info, (Function<Dsl, Object>) dsl -> {
                builds.incrementAndGet();
                throw new IllegalStateException("join plans must not be built for a DAO that fails validation");
            });
        }

        try {
            // The validation failure, not a plan failure, is reported, and no plan is built for the rejected DAO.
            final UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class,
                    () -> JdbcUtil.createDao(UnannotatedMethodUserDao.class, ds));
            assertTrue(e.getMessage().contains("listWithoutQuery"), e.getMessage());
            assertEquals(0, builds.get());
            assertFalse(registeredDaos().stream().anyMatch(UnannotatedMethodUserDao.class::isInstance));
        } finally {
            for (final Map.Entry<JoinInfo, Object> entry : builders.entrySet()) {
                builderField.set(entry.getKey(), entry.getValue());
            }
        }
    }

    private static java.util.Collection<?> registeredDaos() throws Exception {
        final Field field = DaoImpl.class.getDeclaredField("daoPool");
        field.setAccessible(true);
        final List<Object> daos = new java.util.ArrayList<>();

        // The pool holds an entry per registered proxy; its 'dao' field is the proxy.
        for (final Object pooledDao : ((Map<?, ?>) field.get(null)).values()) {
            final Field daoField = pooledDao.getClass().getDeclaredField("dao");
            daoField.setAccessible(true);
            daos.add(daoField.get(pooledDao));
        }

        return daos;
    }

    @Test
    void predefinedPlansAreLazyAndPublishedCompletelyUnderConcurrentUse() throws Exception {
        final JoinInfo info = new JoinInfo(JoinInfoTest.UserEntity.class, "lazy_plans", "orders", true);
        assertTrue(plansOf(info).isEmpty());
        final CountDownLatch start = new CountDownLatch(1);

        try (var executor = Executors.newFixedThreadPool(8)) {
            final List<Future<Object[]>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return new Object[] { info.selectSqlPlan(Dsl.PSC), info.batchSelectSqlPlan(Dsl.PSC), info.deleteSqlPlan(Dsl.PSC),
                            info.batchDeleteSqlPlan(Dsl.PSC) };
                }));
            }
            start.countDown();
            final Object[] first = futures.get(0).get(10, TimeUnit.SECONDS);
            for (final Future<Object[]> future : futures) {
                final Object[] result = future.get(10, TimeUnit.SECONDS);
                for (int i = 0; i < first.length; i++) {
                    assertSame(first[i], result[i]);
                }
            }
        }

        assertEquals(1, plansOf(info).size());
        info.selectSqlPlan(Dsl.PAC);
        assertEquals(2, plansOf(info).size());
    }

    private static Map<?, ?> plansOf(final JoinInfo info) throws Exception {
        final Field field = JoinInfo.class.getDeclaredField("plansByDialect");
        field.setAccessible(true);
        return (Map<?, ?>) field.get(info);
    }

    @Test
    void positionalPlansIgnoreNamedParameterHandlers() throws Exception {
        final JoinInfo info = new JoinInfo(JoinInfoTest.UserEntity.class, "parameter_handler", "orders", true);
        final SqlDialect dialect = Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("H2", "2.5")).build();
        final Dsl withHandler = Dsl.forDialect(dialect.toBuilder().namedParameterHandler((sql, name) -> {
            throw new AssertionError("A positional join must never render a named parameter");
        }).build());
        final Dsl positional = Dsl.forDialect(dialect);

        // Build with the callback first. All four plans and the selected-column paths must use positional SQL.
        assertSame(info.selectSqlPlan(withHandler), info.selectSqlPlan(positional));
        assertSame(info.batchSelectSqlPlan(withHandler), info.batchSelectSqlPlan(positional));
        assertSame(info.deleteSqlPlan(withHandler), info.deleteSqlPlan(positional));
        assertSame(info.batchDeleteSqlPlan(withHandler), info.batchDeleteSqlPlan(positional));
        assertTrue(info.selectSqlPlan(withHandler)._1.apply(List.of("userId")).contains("?"));
        assertTrue(info.batchSelectSqlPlan(withHandler)._1.apply(List.of("userId"), 2).contains("?, ?"));
        assertTrue(info.deleteSqlPlan(withHandler)._1.contains("?"));
        assertTrue(info.batchDeleteSqlPlan(withHandler)._1.apply(2).contains("?, ?"));
        assertEquals(List.of(dialect), new ArrayList<>(plansOf(info).keySet()));
    }

    @Test
    void boundedDialectPlansSurviveEvictionAndRebuildAllFourOperations() throws Exception {
        final Field capacity = JoinInfo.class.getDeclaredField("MAX_CACHED_DIALECTS");
        capacity.setAccessible(true);
        final int limit = capacity.getInt(null);
        final JoinInfo info = new JoinInfo(JoinInfoTest.UserEntity.class, "dialect_churn", "orders", true);
        final var first = info.selectSqlPlan(Dsl.PSC);
        final String expected = first._1.apply(null);

        for (int i = 0; i < limit; i++) {
            final SqlDialect dialect = Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("H2", "2." + i)).build();
            final Dsl dsl = Dsl.forDialect(dialect);
            assertSame(info.batchSelectSqlPlan(dsl), info.batchSelectSqlPlan(Dsl.forDialect(dialect)));
        }

        assertEquals(limit, plansOf(info).size());
        assertFalse(plansOf(info).containsKey(Dsl.PSC.sqlDialect()));
        assertEquals(expected, first._1.apply(null), "A plan already in use stays valid");
        assertNotSame(first, info.selectSqlPlan(Dsl.PSC));
        assertEquals(expected, info.selectSqlPlan(Dsl.PSC)._1.apply(null));
        assertEquals(expected, info.batchSelectSqlPlan(Dsl.PSC)._1.apply(null, 1));
        assertEquals(info.deleteSqlPlan(Dsl.PSC)._1, info.batchDeleteSqlPlan(Dsl.PSC)._1.apply(1));
        assertEquals(limit, plansOf(info).size());
    }

    @SuppressWarnings("unchecked")
    private static AtomicReferenceArray<?> metadataSlots(final Class<?> entityClass) throws Exception {
        final Field field = JoinInfo.class.getDeclaredField("joinMetadataByEntity");
        field.setAccessible(true);
        final ClassValue<AtomicReferenceArray<?>> cache = (ClassValue<AtomicReferenceArray<?>>) field.get(null);
        return cache.get(entityClass);
    }

    @Test
    @SuppressWarnings("unchecked")
    void failedPlanConstructionDoesNotRetainUnpublishedPlans() throws Exception {
        final JoinInfo info = new JoinInfo(JoinInfoTest.UserEntity.class, "failed_plans", "orders", true);
        final Object published = info.selectSqlPlan(Dsl.PSC);
        final Field builderField = JoinInfo.class.getDeclaredField("planBuilder");
        builderField.setAccessible(true);
        final Function<Dsl, ?> builder = (Function<Dsl, ?>) builderField.get(info);
        builderField.set(info, (Function<Dsl, Object>) dsl -> {
            builder.apply(dsl);
            throw new IllegalStateException("injected plan construction failure");
        });

        for (int i = 0; i < 3; i++) {
            assertThrows(IllegalStateException.class, () -> info.selectSqlPlan(Dsl.forDialect(Dsl.PAC.sqlDialect())));
        }

        assertEquals(1, plansOf(info).size());
        assertSame(published, info.selectSqlPlan(Dsl.PSC));
        builderField.set(info, builder);
        assertSame(info.selectSqlPlan(Dsl.PAC), info.selectSqlPlan(Dsl.forDialect(Dsl.PAC.sqlDialect())));
        assertEquals(2, plansOf(info).size());
    }
}

// The many-to-many link classes are resolved by name in the source entity's package, so they are top-level classes.
// Building join metadata loads a link class without initializing it, but then parses its bean metadata, which
// instantiates the class (abacus-common probes whether it is immutable): its static initializer runs during the build.

// Looks up the join metadata being built, as a link entity creating its own DAO in a static field looks up that DAO's.
final class ReentrantUserRoleLink {
    static final Object NESTED_LOOKUP;

    static {
        Object result;

        try {
            result = JoinInfo.getEntityJoinInfo(JoinInfoMemoryTest.class, JoinInfoMemoryTest.ReentrantUser.class, JoinInfoMemoryTest.REENTRANT_TABLE);
        } catch (final Throwable e) {
            result = e;
        }

        NESTED_LOOKUP = result;
    }

    private long userId;
    private long roleId;

    public long getUserId() {
        return userId;
    }

    public void setUserId(final long userId) {
        this.userId = userId;
    }

    public long getRoleId() {
        return roleId;
    }

    public void setRoleId(final long roleId) {
        this.roleId = roleId;
    }
}

// Signals that the first lookup is building join metadata, then holds it until the test submits a concurrent lookup.
final class RaceUserRoleLink {
    static {
        JoinInfoMemoryTest.RACE_BUILDING.countDown();

        try {
            JoinInfoMemoryTest.RACE_REGISTERED.await(10, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private long userId;
    private long roleId;

    public long getUserId() {
        return userId;
    }

    public void setUserId(final long userId) {
        this.userId = userId;
    }

    public long getRoleId() {
        return roleId;
    }

    public void setRoleId(final long roleId) {
        this.roleId = roleId;
    }
}
