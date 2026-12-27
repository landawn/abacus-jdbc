package com.landawn.abacus.jdbc;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.NonColumn;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Transient;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.JoinEntityHelperIntegrationTest;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudJoinEntityHelper;
import com.landawn.abacus.query.AbstractQueryBuilder.SP;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SqlBuilder;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.ImmutableCollection;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.ImmutableNavigableMap;
import com.landawn.abacus.util.ImmutableNavigableSet;
import com.landawn.abacus.util.ImmutableSet;
import com.landawn.abacus.util.ImmutableSortedMap;
import com.landawn.abacus.util.ImmutableSortedSet;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.function.BiFunction;
import com.landawn.abacus.util.function.Function;

import lombok.Data;

/**
 * Tests for {@link JoinInfo} metadata caching/lifecycle, isolated classloader resolution,
 * container instantiation, constructor/SQL-plan guards, batch SQL templates, partial key selection,
 * projection/grouping, and batch/single row-cap enforcement.
 */
class JoinInfoBatchAndLifecycleTest extends TestBase {

    static final String REENTRANT_TABLE = "reentrant_user";
    static final String RACE_TABLE = "promotion_race_user";
    static final CountDownLatch RACE_BUILDING = new CountDownLatch(1);
    static final CountDownLatch RACE_REGISTERED = new CountDownLatch(1);

    // ---- Metadata caching, concurrency & dialect plan lifecycle ----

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
    void classValueCacheSeparatesStrictAndLenientSlotsAndRejectsNullTableName() {
        final Map<String, JoinInfo> strictFirst = JoinInfo.getEntityJoinInfo(StrictDirectOwnerDao.class, DirectWhitespaceOwner.class, "ws_owner_1");
        final Map<String, JoinInfo> strictSecond = JoinInfo.getEntityJoinInfo(StrictDirectOwnerDao.class, DirectWhitespaceOwner.class, "ws_owner_2");
        assertSame(strictFirst, strictSecond);

        final Map<String, JoinInfo> lenient = JoinInfo.getEntityJoinInfo(LenientDirectOwnerDao.class, DirectWhitespaceOwner.class, "ws_owner_1");
        assertNotSame(strictFirst, lenient);

        // Strict rejects default key 0L; lenient permits it.
        assertThrows(IllegalArgumentException.class, () -> strictFirst.get("children").checkJoinKeys(new DirectWhitespaceOwner(0L)));
        lenient.get("children").checkJoinKeys(new DirectWhitespaceOwner(0L));

        assertThrows(IllegalArgumentException.class, () -> JoinInfo.getEntityJoinInfo(StrictDirectOwnerDao.class, DirectWhitespaceOwner.class, null));

        // Legacy strong static pools and write-only tableName field are gone.
        assertThrows(NoSuchFieldException.class, () -> JoinInfo.class.getDeclaredField("joinMetadataPool"));
        assertThrows(NoSuchFieldException.class, () -> JoinInfo.class.getDeclaredField("joinMetadataKeys"));
        assertThrows(NoSuchFieldException.class, () -> JoinInfo.class.getDeclaredField("daoJoinMetadataPool"));
        assertThrows(NoSuchFieldException.class, () -> JoinInfo.class.getDeclaredField("tableName"));

        assertSame(strictFirst, JoinInfo.getEntityJoinInfo(StrictDirectOwnerDao.class, DirectWhitespaceOwner.class, "ws_owner_1"));
    }

    @Test
    void recentlyUsedEntriesSurviveTableChurn() {
        final Map<String, JoinInfo> hot = JoinInfo.getEntityJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, "hot_table");

        for (int i = 0; i < 4_096; i++) {
            JoinInfo.getEntityJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, "cold_partition_" + i);
            assertSame(hot, JoinInfo.getEntityJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, "hot_table"));
        }
    }

    @Test
    void cachedMetadataOfADaoTableSurvivesTableChurn() {
        final String table = "dao_owned";
        final Map<String, JoinInfo> metadata = JoinInfo.getEntityJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, table);

        for (int i = 0; i < 2_048; i++) {
            JoinInfo.getEntityJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, "dao_churn_" + i);
        }

        assertSame(metadata, JoinInfo.getEntityJoinInfo(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, table));
        assertEquals(List.of("orders"),
                JoinInfo.getJoinEntityPropNamesByType(JoinInfoTest.UserDao.class, JoinInfoTest.UserEntity.class, table, JoinInfoTest.OrderEntity.class));
    }

    @Test
    void lookupFromAnEntityInitializerDuringTheBuildSucceeds() {
        final Map<String, JoinInfo> joinInfo = JoinInfo.getEntityJoinInfo(JoinInfoBatchAndLifecycleTest.class, ReentrantUser.class, REENTRANT_TABLE);

        // Built outside ClassValue.computeValue and without holding a lock, the nested lookup succeeds and shares the published map.
        assertSame(joinInfo, ReentrantUserRoleLink.NESTED_LOOKUP, String.valueOf(ReentrantUserRoleLink.NESTED_LOOKUP));
        assertSame(joinInfo, JoinInfo.getEntityJoinInfo(JoinInfoBatchAndLifecycleTest.class, ReentrantUser.class, REENTRANT_TABLE));
    }

    @Test
    void concurrentLookupsPublishAndShareSingleMetadataInstance() throws Exception {
        final ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            final Future<Map<String, JoinInfo>> first = executor
                    .submit(() -> JoinInfo.getEntityJoinInfo(JoinInfoBatchAndLifecycleTest.class, RaceUser.class, RACE_TABLE));
            assertTrue(RACE_BUILDING.await(10, TimeUnit.SECONDS));

            final Future<Map<String, JoinInfo>> second = executor
                    .submit(() -> JoinInfo.getEntityJoinInfo(JoinInfoBatchAndLifecycleTest.class, RaceUser.class, RACE_TABLE + "_2"));
            RACE_REGISTERED.countDown();

            final Map<String, JoinInfo> firstMap = first.get(20, TimeUnit.SECONDS);
            final Map<String, JoinInfo> secondMap = second.get(20, TimeUnit.SECONDS);
            assertSame(firstMap, secondMap);
            assertSame(firstMap, JoinInfo.getEntityJoinInfo(JoinInfoBatchAndLifecycleTest.class, RaceUser.class, RACE_TABLE));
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

    @Test
    void invalidDaoIsRejectedBeforeItsJoinPlansAreBuilt() throws Exception {
        final Class<UnannotatedMethodUser> entityClass = UnannotatedMethodUser.class;
        final String tableName = "unannotated_method_user";
        final Map<String, JoinInfo> joinInfo = JoinInfo.getEntityJoinInfo(UnannotatedMethodUserDao.class, entityClass, tableName);
        final Field builderField = JoinInfo.class.getDeclaredField("planBuilder");
        builderField.setAccessible(true);
        final Map<JoinInfo, Object> builders = new IdentityHashMap<>();
        final AtomicInteger builds = new AtomicInteger();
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

    // ---- Isolated child classloader M2M resolution ----

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class IsolatedClassLoaderResolution {
        private static final String PACKAGE = "isolated.m2m";

        private static final Map<String, String> SOURCES = Map.of("IsoUser", """
                package isolated.m2m;

                import com.landawn.abacus.annotation.JoinedBy;

                public class IsoUser {
                    private long userId;

                    @JoinedBy("userId = IsoUserRole.userId, IsoUserRole.roleId = roleId")
                    private IsoRole primaryRole;

                    @JoinedBy("userId = IsoMissingLink.userId, IsoMissingLink.roleId = roleId")
                    private IsoRole missingLinkRole;

                    @JoinedBy("userId = IsoFailingInitLink.userId, IsoFailingInitLink.roleId = roleId")
                    private IsoRole failingInitRole;

                    public long getUserId() { return userId; }
                    public void setUserId(long userId) { this.userId = userId; }
                    public IsoRole getPrimaryRole() { return primaryRole; }
                    public void setPrimaryRole(IsoRole primaryRole) { this.primaryRole = primaryRole; }
                    public IsoRole getMissingLinkRole() { return missingLinkRole; }
                    public void setMissingLinkRole(IsoRole missingLinkRole) { this.missingLinkRole = missingLinkRole; }
                    public IsoRole getFailingInitRole() { return failingInitRole; }
                    public void setFailingInitRole(IsoRole failingInitRole) { this.failingInitRole = failingInitRole; }
                }
                """, "IsoRole", """
                package isolated.m2m;

                public class IsoRole {
                    private long roleId;
                    private String name;

                    public long getRoleId() { return roleId; }
                    public void setRoleId(long roleId) { this.roleId = roleId; }
                    public String getName() { return name; }
                    public void setName(String name) { this.name = name; }
                }
                """, "IsoUserRole", """
                package isolated.m2m;

                public class IsoUserRole {
                    private long userId;
                    private long roleId;

                    public long getUserId() { return userId; }
                    public void setUserId(long userId) { this.userId = userId; }
                    public long getRoleId() { return roleId; }
                    public void setRoleId(long roleId) { this.roleId = roleId; }
                }
                """, "IsoFailingInitLink", """
                package isolated.m2m;

                public class IsoFailingInitLink {
                    static {
                        if (Boolean.TRUE) {
                            throw new IllegalStateException("the intermediate class must not be initialized to read its metadata");
                        }
                    }

                    private long userId;
                    private long roleId;

                    public long getUserId() { return userId; }
                    public void setUserId(long userId) { this.userId = userId; }
                    public long getRoleId() { return roleId; }
                    public void setRoleId(long roleId) { this.roleId = roleId; }
                }
                """);

        private URLClassLoader isolatedLoader;
        private Class<?> userClass;

        @BeforeAll
        void compileIsolatedEntities(@TempDir final Path directory) throws IOException, ClassNotFoundException {
            final Path sourceDir = Files.createDirectories(directory.resolve("src").resolve(PACKAGE.replace('.', '/')));
            final Path classesDir = Files.createDirectories(directory.resolve("classes"));
            final List<String> args = new ArrayList<>(
                    List.of("-encoding", "UTF-8", "-proc:none", "-classpath", System.getProperty("java.class.path"), "-d", classesDir.toString()));

            for (final Map.Entry<String, String> source : SOURCES.entrySet()) {
                final Path file = sourceDir.resolve(source.getKey() + ".java");
                Files.writeString(file, source.getValue());
                args.add(file.toString());
            }

            final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
            final int exitCode = TestJavaCompiler.run(diagnostics, args.toArray(new String[0]));
            assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8));

            isolatedLoader = new URLClassLoader(new URL[] { classesDir.toUri().toURL() }, JoinInfoBatchAndLifecycleTest.class.getClassLoader());
            userClass = Class.forName(PACKAGE + ".IsoUser", true, isolatedLoader);
        }

        @AfterAll
        void closeLoader() throws IOException {
            if (isolatedLoader != null) {
                isolatedLoader.close();
            }
        }

        @Test
        void intermediateClassIsResolvedThroughTheEntityClassLoader() {
            // The loader that defined abacus-common (and this test) cannot see the intermediate class.
            assertThrows(ClassNotFoundException.class, () -> Class.forName(PACKAGE + ".IsoUserRole"));

            final JoinInfo joinInfo = new JoinInfo(userClass, "iso_user", "primaryRole", false);

            assertTrue(joinInfo.isManyToManyJoin());
            assertEquals(List.of("userId"), joinInfo.sourcePropNames());
        }

        @Test
        void missingIntermediateClassIsReportedAsNotFound() {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> new JoinInfo(userClass, "iso_user", "missingLinkRole", false));

            assertTrue(failure.getMessage().contains("intermediate entity class is required but not found: " + PACKAGE + ".IsoMissingLink"),
                    failure.getMessage());
            assertInstanceOf(ClassNotFoundException.class, failure.getCause());
        }

        @Test
        void intermediateClassIsNotInitialized() {
            final JoinInfo joinInfo = new JoinInfo(userClass, "iso_user", "failingInitRole", false);

            assertTrue(joinInfo.isManyToManyJoin());
        }

        @Test
        void defaultPackageManyToManyResolvesMiddleEntityWithoutPackagePrefix(@TempDir final Path defaultPkgDir) throws Exception {
            final Path srcDir = Files.createDirectories(defaultPkgDir.resolve("src"));
            final Path classesDir = Files.createDirectories(defaultPkgDir.resolve("classes"));
            final Map<String, String> defaultPkgSources = Map.of("DefaultPkgOwner", """
                    import com.landawn.abacus.annotation.JoinedBy;

                    public class DefaultPkgOwner {
                        private long ownerId;
                        @JoinedBy("ownerId = DefaultPkgLink.ownerId, DefaultPkgLink.targetId = targetId")
                        private DefaultPkgTarget target;

                        public long getOwnerId() { return ownerId; }
                        public void setOwnerId(long ownerId) { this.ownerId = ownerId; }
                        public DefaultPkgTarget getTarget() { return target; }
                        public void setTarget(DefaultPkgTarget target) { this.target = target; }
                    }
                    """, "DefaultPkgTarget", """
                    public class DefaultPkgTarget {
                        private long targetId;
                        public long getTargetId() { return targetId; }
                        public void setTargetId(long targetId) { this.targetId = targetId; }
                    }
                    """, "DefaultPkgLink", """
                    public class DefaultPkgLink {
                        private long ownerId;
                        private long targetId;
                        public long getOwnerId() { return ownerId; }
                        public void setOwnerId(long ownerId) { this.ownerId = ownerId; }
                        public long getTargetId() { return targetId; }
                        public void setTargetId(long targetId) { this.targetId = targetId; }
                    }
                    """);
            final List<String> args = new ArrayList<>(
                    List.of("-encoding", "UTF-8", "-proc:none", "-classpath", System.getProperty("java.class.path"), "-d", classesDir.toString()));
            for (final Map.Entry<String, String> entry : defaultPkgSources.entrySet()) {
                final Path file = srcDir.resolve(entry.getKey() + ".java");
                Files.writeString(file, entry.getValue());
                args.add(file.toString());
            }
            final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
            final int exitCode = TestJavaCompiler.run(diagnostics, args.toArray(new String[0]));
            assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8));

            try (URLClassLoader loader = new URLClassLoader(new URL[] { classesDir.toUri().toURL() }, JoinInfoBatchAndLifecycleTest.class.getClassLoader())) {
                final Class<?> defaultOwner = Class.forName("DefaultPkgOwner", true, loader);
                final JoinInfo joinInfo = new JoinInfo(defaultOwner, "default_pkg_owner", "target", false);
                assertTrue(joinInfo.isManyToManyJoin());
                assertEquals(List.of("ownerId"), joinInfo.sourcePropNames());
            }
        }
    }

    // ---- Constructor guards & SQL plan validation ----

    @Test
    void constructorGuardsRawMapAndDirectJoinWhitespaceAroundDot() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(RawMapJoinOwner.class, "raw_owner", "rawChildren", false));
        final IllegalArgumentException rawCollectionEx = assertThrows(IllegalArgumentException.class,
                () -> new JoinInfo(RawCollectionJoinOwner.class, "raw_coll_owner", "rawCollection", false));
        assertTrue(rawCollectionEx.getMessage().contains("not an entity type"), rawCollectionEx.getMessage());
        final IllegalArgumentException rawListEx = assertThrows(IllegalArgumentException.class,
                () -> new JoinInfo(RawCollectionJoinOwner.class, "raw_coll_owner", "rawList", false));
        assertTrue(rawListEx.getMessage().contains("not an entity type"), rawListEx.getMessage());
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(NonBeanMapValueOwner.class, "non_bean_owner", "labels", false));
        final IllegalArgumentException multiDotDirectEx = assertThrows(IllegalArgumentException.class,
                () -> new JoinInfo(MultiDotDirectJoinOwner.class, "multi_dot_owner", "children", false));
        assertTrue(multiDotDirectEx.getMessage().contains("MultiDotDirectJoinOwner..id"), multiDotDirectEx.getMessage());

        // Many-to-many whitespace around '.' is normalized, while multi-dot tokens are rejected.
        final JoinInfo m2mWhitespaceJoin = new JoinInfo(M2mWhitespaceOwner.class, "m2m_ws_owner", "targets", false);
        assertEquals(List.of("id"), m2mWhitespaceJoin.sourcePropNames());
        final String m2mWsSql = m2mWhitespaceJoin.selectSqlPlan(PSC)._1.apply(null);
        assertTrue(m2mWsSql.contains("m2m_ws_link") && m2mWsSql.contains("m2m_ws_target"), m2mWsSql);
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(M2mMultiDotOwner.class, "m2m_md_owner", "targets", false));

        // Many-to-many batchDeleteSqlPlan anchors on the final " = ?)" so quoted identifiers containing " = ?)" stay intact,
        // and batchSize == 1 returns the single-entity delete SQL unchanged.
        final JoinInfo quotedDelJoin = new JoinInfo(M2mQuotedDeleteOwner.class, "m2m_qdel_owner", "targets", false);
        final String singleDelSql = quotedDelJoin.deleteSqlPlan(PSC)._1;
        assertEquals(singleDelSql, quotedDelJoin.batchDeleteSqlPlan(PSC)._1.apply(1));
        final String batchDelSql = quotedDelJoin.batchDeleteSqlPlan(PSC)._1.apply(2);
        assertTrue(batchDelSql.contains("\"m2m_del = ?)\""), batchDelSql);
        assertTrue(batchDelSql.endsWith("IN (?, ?))"), batchDelSql);

        final JoinInfo childrenJoin = new JoinInfo(DirectWhitespaceOwner.class, "ws_owner", "children", false);
        assertEquals(List.of("id"), childrenJoin.sourcePropNames());
        final String sql = childrenJoin.selectSqlPlan(PSC)._1.apply(null);
        assertTrue(sql.contains("ws_child"), sql);

        final JoinInfo mapJoin = new JoinInfo(DirectWhitespaceOwner.class, "ws_owner", "childByOwner", false);
        assertEquals(List.of("id"), mapJoin.sourcePropNames());
    }

    @ParameterizedTest
    @ValueSource(strings = { "byTransient", "byNonColumn", "byJoinedBy", "byTransientLink", "byNonColumnLink" })
    void constructorRejectsNonColumnReferencedAndMiddleJoinKeys(final String property) {
        final IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new JoinInfo(InvalidKeyOwner.class, "invalid_owner", property, false));
        assertTrue(error.getMessage().contains("not a mapped column"), error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = { "users", "orders", "publicUsers" })
    void manyToManyPlansUseSyntheticAliasForUnaliasedReservedTableNames(final String property) {
        final JoinInfo join = new JoinInfo(TeamOwner.class, "team_owner", property, false);

        assertNotNull(join.selectSqlPlan(PSC)._1.apply(null));
        final String batchAll = join.batchSelectSqlPlan(PSC)._1.apply(null, 2);
        final String batchPartial = join.batchSelectSqlPlan(PSC)._1.apply(List.of("id"), 2);
        assertTrue(batchAll.contains("join_target"), batchAll);
        assertTrue(batchPartial.contains("join_target.id"), batchPartial);
        assertTrue(batchAll.contains("ON join_target.id ="), batchAll);
        assertNotNull(join.deleteSqlPlan(PSC)._1);
        assertNotNull(join.batchDeleteSqlPlan(PSC)._1.apply(2));
    }

    @ParameterizedTest
    @ValueSource(strings = { "byOffset", "byLimit", "byOn", "byUsing", "byUnion", "byDollar", "byUnicode" })
    void directSingleKeyPlansSupportKeywordAndDollarPropertyNames(final String property) {
        final JoinInfo join = new JoinInfo(KeywordOwner.class, "kw_owner", property, false);
        final String expectedColumn = switch (property) {
            case "byOffset" -> "offset_key";
            case "byLimit" -> "limit_key";
            case "byOn" -> "on_key";
            case "byUsing" -> "using_key";
            case "byUnion" -> "union_key";
            case "byUnicode" -> "cafe_id";
            default -> "owner_id";
        };

        assertNotNull(join.selectSqlPlan(PSC)._1.apply(null));
        final String batchAll = join.batchSelectSqlPlan(PSC)._1.apply(null, 2);
        final String batchPartial = join.batchSelectSqlPlan(PSC)._1.apply(List.of("name"), 2);
        assertTrue(batchAll.contains("WHERE " + expectedColumn + " IN (?, ?)"), batchAll);
        assertTrue(batchPartial.contains("WHERE " + expectedColumn + " IN (?, ?)"), batchPartial);
        assertNotNull(join.deleteSqlPlan(PSC)._1);
        final String batchDelete = join.batchDeleteSqlPlan(PSC)._1.apply(2);
        assertTrue(batchDelete.contains("WHERE " + expectedColumn + " IN (?, ?)"), batchDelete);
    }

    @Test
    void compositeDirectPlansPreserveTrailingDialectSuffixOnce() {
        final Dsl dsl = mock(Dsl.class, delegatesTo(PSC));
        final SqlBuilder delete = mock(SqlBuilder.class, RETURNS_SELF);
        final SqlBuilder select = mock(SqlBuilder.class, RETURNS_SELF);
        doReturn(delete).when(dsl).deleteFrom(CompositeTarget.class);
        doReturn(select).when(dsl).selectFrom(CompositeTarget.class);
        when(delete.build()).thenReturn(new SP("DELETE FROM target WHERE a = ? AND b = ? RETURNING id", ImmutableList.empty()));
        when(select.build()).thenReturn(new SP("SELECT a, b, name FROM target WHERE a = ? AND b = ? FOR UPDATE", ImmutableList.empty()));

        final JoinInfo join = new JoinInfo(CompositeOwner.class, "owner", "targets", false);
        assertEquals("DELETE FROM target WHERE ((a = ? AND b = ?) OR (a = ? AND b = ?)) RETURNING id", join.batchDeleteSqlPlan(dsl)._1.apply(2));
        assertEquals("SELECT a, b, name FROM target WHERE ((a = ? AND b = ?) OR (a = ? AND b = ?)) FOR UPDATE", join.batchSelectSqlPlan(dsl)._1.apply(null, 2));
    }

    @Test
    void malformedFromAndWhereTemplatesThrowIllegalStateException() {
        final Dsl m2mDsl = mock(Dsl.class, delegatesTo(PSC));
        final SqlBuilder middleSelect = mock(SqlBuilder.class, RETURNS_SELF);
        doReturn(middleSelect).when(m2mDsl).select(List.of("userId"));
        when(middleSelect.build()).thenReturn(new SP("SELECT userId FROM WHERE groupId = ?", ImmutableList.empty()));
        final JoinInfo m2m = new JoinInfo(TeamOwner.class, "team_owner", "users", false);
        assertThrows(IllegalStateException.class, () -> m2m.selectSqlPlan(m2mDsl));

        final Dsl directDsl = mock(Dsl.class, delegatesTo(PSC));
        final SqlBuilder directSelect = mock(SqlBuilder.class, RETURNS_SELF);
        doReturn(directSelect).when(directDsl).selectFrom(CompositeTarget.class);
        when(directSelect.build()).thenReturn(new SP("SELECT a, b FROM target WHERE", ImmutableList.empty()));
        final JoinInfo direct = new JoinInfo(CompositeOwner.class, "owner", "targets", false);
        assertThrows(IllegalStateException.class, () -> direct.selectSqlPlan(directDsl));
    }

    @Test
    void batchDeletePreservesSqlAfterTheJunctionSubquery() {
        // Keep the real junction SELECT and vary only the dialect's outer DELETE text.
        final Dsl dsl = mock(Dsl.class, delegatesTo(PSC));
        final SqlBuilder delete = mock(SqlBuilder.class, RETURNS_SELF);
        doReturn(delete).when(dsl).deleteFrom(M2mQuotedDeleteTarget.class);
        when(delete.build()).thenReturn(new SP("DELETE FROM target WHERE code IN (?, ?, ?) RETURNING code", ImmutableList.empty()));
        final JoinInfo join = new JoinInfo(M2mQuotedDeleteOwner.class, "m2m_qdel_owner", "targets", false);
        final String single = join.deleteSqlPlan(dsl)._1;
        assertTrue(single.endsWith(" = ?) RETURNING code"), single);
        assertEquals(single, join.batchDeleteSqlPlan(dsl)._1.apply(1));
        assertEquals(single.substring(0, single.lastIndexOf(" = ?)")) + " IN (?, ?, ?)) RETURNING code", join.batchDeleteSqlPlan(dsl)._1.apply(3));
    }

    @Test
    void joinSelectRejectsPlaceholdersFoundOnlyOutsideTheWhereClause() {
        final Dsl dsl = mock(Dsl.class, delegatesTo(PSC));
        final SqlBuilder select = mock(SqlBuilder.class, RETURNS_SELF);
        doReturn(select).when(dsl).selectFrom(M2mQuotedDeleteTarget.class);
        when(select.build()).thenReturn(new SP("SELECT '?, ?, ?' AS label FROM target WHERE code IN (?)", ImmutableList.empty()));
        final JoinInfo join = new JoinInfo(M2mQuotedDeleteOwner.class, "m2m_qdel_owner", "targets", false);
        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> join.selectSqlPlan(dsl));
        assertTrue(failure.getMessage().contains("WHERE clause does not contain expected IN placeholders"), failure.getMessage());
    }

    @Test
    void withMissingPropsPreservesDuplicateSelectedNamesInBothBranches() {
        final JoinInfo join = new JoinInfo(ScalarOwner.class, "scalar_owner", "firstChild", false);
        final String missingKeySql = join.selectSqlPlan(PSC)._1.apply(List.of("label", "label"));
        final String presentKeySql = join.selectSqlPlan(PSC)._1.apply(List.of("ownerId", "label", "label"));
        assertEquals("SELECT owner_id AS \"ownerId\", label AS \"label\", label AS \"label\" FROM scalar_child WHERE owner_id = ?", missingKeySql);
        assertEquals("SELECT owner_id AS \"ownerId\", label AS \"label\", label AS \"label\" FROM scalar_child WHERE owner_id = ?", presentKeySql);

        // Two source columns joined to the same referenced column add that referenced column only once in withMissingProps.
        final JoinInfo sharedRefJoin = new JoinInfo(DuplicateTargetKeyOwner.class, "dup_target_owner", "children", false);
        final String dedupedKeySql = sharedRefJoin.selectSqlPlan(PSC)._1.apply(List.of("label"));
        assertEquals("SELECT owner_id AS \"ownerId\", label AS \"label\" FROM scalar_child WHERE (owner_id = ?) AND (owner_id = ?)", dedupedKeySql);
    }

    @Test
    void constructorGuardsMissingRightDotAndMissingDirectReferencedProps() {
        // M2M with right[0] missing dot (dotIndexInRight0 < 0).
        final IllegalArgumentException noDotRightEx = assertThrows(IllegalArgumentException.class,
                () -> new JoinInfo(ExtraGuardOwner.class, "extra_owner", "noDotInRight0", false));
        assertTrue(noDotRightEx.getMessage().contains("many-many join"), noDotRightEx.getMessage());

        // Direct join missing referenced property in both shorthand (1-token) and explicit (2-token) forms.
        final IllegalArgumentException missingShort = assertThrows(IllegalArgumentException.class,
                () -> new JoinInfo(ExtraGuardOwner.class, "extra_owner", "missingRefShorthand", false));
        assertTrue(missingShort.getMessage().contains("onlyInOwner"), missingShort.getMessage());
        final IllegalArgumentException missingExplicit = assertThrows(IllegalArgumentException.class,
                () -> new JoinInfo(ExtraGuardOwner.class, "extra_owner", "missingRefExplicit", false));
        assertTrue(missingExplicit.getMessage().contains("noSuchRefProp"), missingExplicit.getMessage());
    }

    @Tag("integration")
    @Test
    void joinsLoadIntoContainerClassesThatFixTheirElementType() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_info_container_classes;DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE typed_container_owner(id BIGINT PRIMARY KEY)");
            stmt.execute("CREATE TABLE scalar_child(owner_id BIGINT, label VARCHAR(20))");
            stmt.execute("INSERT INTO typed_container_owner VALUES(1), (2), (3)");
            stmt.execute("INSERT INTO scalar_child VALUES(1, 'a'), (2, 'b')");

            final TypedContainerOwnerDao dao = JdbcUtil.createDao(TypedContainerOwnerDao.class, ds);
            final TypedContainerOwner single = dao.getOrNull(1L, true);
            assertEquals("a", single.getById().get(1L).getLabel());
            assertEquals("a", single.getChildren().getFirst().getLabel());

            final List<TypedContainerOwner> batch = dao.batchGet(List.of(1L, 2L, 3L), true);
            batch.sort(java.util.Comparator.comparing(TypedContainerOwner::getId));
            assertEquals("a", batch.get(0).getById().get(1L).getLabel());
            assertEquals("b", batch.get(1).getById().get(2L).getLabel());
            assertEquals("b", batch.get(1).getChildren().getFirst().getLabel());
            assertTrue(batch.get(2).getById() == null || batch.get(2).getById().isEmpty());

            stmt.execute("DROP ALL OBJECTS DELETE FILES");
        }
    }

    @Test
    void manyToManyAndDirectPlanTemplatesValidateAllMalformedClausesAndCatchBranches() {
        final JoinInfo m2m = new JoinInfo(TeamOwner.class, "team_owner", "users", false);

        // 1. leftSelectSql missing WHERE (L486)
        assertThrows(IllegalStateException.class, () -> {
            final Dsl dsl = mock(Dsl.class, delegatesTo(PSC));
            final SqlBuilder leftSelect = mock(SqlBuilder.class, RETURNS_SELF);
            doReturn(leftSelect).when(dsl).selectFrom(ReservedUser.class);
            when(leftSelect.build()).thenReturn(new SP("SELECT id FROM user", ImmutableList.empty()));
            m2m.selectSqlPlan(dsl);
        });

        // 2. middleSelectSql malformed variations: missing SELECT prop, missing WHERE prop, missing FROM, WHERE before FROM, empty FROM table (L509, L513)
        for (final String badMiddle : List.of("SELECT", "SELECT userId FROM team_link WHERE", "SELECT userId WHERE teamId = ?",
                "SELECT userId WHERE teamId = ? FROM team_link", "SELECT userId FROM   WHERE teamId = ?")) {
            assertThrows(IllegalStateException.class, () -> {
                final Dsl dsl = mock(Dsl.class, delegatesTo(PSC));
                final SqlBuilder middle = mock(SqlBuilder.class, RETURNS_SELF);
                doReturn(middle).when(dsl).select(List.of("userId"));
                when(middle.build()).thenReturn(new SP(badMiddle, ImmutableList.empty()));
                m2m.selectSqlPlan(dsl);
            }, badMiddle);
        }

        // 3. leftSelectSql malformed FROM variations: missing FROM, WHERE before FROM, empty FROM table (L519, L525)
        for (final String badLeft : List.of("SELECT id WHERE id IN (?, ?, ?)", "SELECT id WHERE id IN (?, ?, ?) FROM user",
                "SELECT id FROM   WHERE id IN (?, ?, ?)")) {
            assertThrows(IllegalStateException.class, () -> {
                final Dsl dsl = mock(Dsl.class, delegatesTo(PSC));
                final SqlBuilder left = mock(SqlBuilder.class, RETURNS_SELF);
                doReturn(left).when(dsl).selectFrom(ReservedUser.class);
                when(left.build()).thenReturn(new SP(badLeft, ImmutableList.empty()));
                m2m.selectSqlPlan(dsl);
            }, badLeft);
        }

        // 4. leftSelectSqlForBatch missing FROM (L583)
        assertThrows(IllegalStateException.class, () -> {
            final Dsl dsl = mock(Dsl.class, delegatesTo(PSC));
            final SqlBuilder batchLeft = mock(SqlBuilder.class, RETURNS_SELF);
            doReturn(batchLeft).when(dsl).select(JdbcUtil.getSelectPropNames(ReservedUser.class));
            when(batchLeft.build()).thenReturn(new SP("SELECT id", ImmutableList.empty()));
            m2m.selectSqlPlan(dsl);
        });

        // 5. Rethrow IllegalArgumentException from batch alias rendering when message is null, unrelated, or leftQualifierFromCond != null (L542-543)
        for (final IllegalArgumentException injected : List.of(new IllegalArgumentException(), new IllegalArgumentException("unrelated failure"))) {
            final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> {
                final Dsl dsl = mock(Dsl.class, delegatesTo(PSC));
                final SqlBuilder batchLeft = mock(SqlBuilder.class, RETURNS_SELF);
                doReturn(batchLeft).when(dsl).select(JdbcUtil.getSelectPropNames(ReservedUser.class));
                when(batchLeft.from(any(Class.class), any(String.class))).thenThrow(injected);
                m2m.selectSqlPlan(dsl);
            });
            assertSame(injected, thrown);
        }
        final JoinInfo aliasedM2m = new JoinInfo(ProjectionOwner.class, "proj_owner", "linked", false);
        final IllegalArgumentException aliasedFailure = new IllegalArgumentException("Table alias for 't' rejected");
        final IllegalArgumentException rethrownAliased = assertThrows(IllegalArgumentException.class, () -> {
            final Dsl dsl = mock(Dsl.class, delegatesTo(PSC));
            final SqlBuilder batchLeft = mock(SqlBuilder.class, RETURNS_SELF);
            doReturn(batchLeft).when(dsl).select(JdbcUtil.getSelectPropNames(ProjectionTarget.class));
            when(batchLeft.from(any(Class.class), any(String.class))).thenThrow(aliasedFailure);
            aliasedM2m.selectSqlPlan(dsl);
        });
        assertSame(aliasedFailure, rethrownAliased);

        // 6. Composite direct join missing WHERE in SELECT or DELETE, or truncated DELETE WHERE (L704-705)
        final JoinInfo composite = new JoinInfo(CompositeOwner.class, "owner", "targets", false);
        for (final String[] pair : new String[][] { { "SELECT a, b FROM target", "DELETE FROM target WHERE a = ? AND b = ?" },
                { "SELECT a, b FROM target WHERE a = ? AND b = ?", "DELETE FROM target" },
                { "SELECT a, b FROM target WHERE a = ? AND b = ?", "DELETE FROM target WHERE" } }) {
            assertThrows(IllegalStateException.class, () -> {
                final Dsl dsl = mock(Dsl.class, delegatesTo(PSC));
                final SqlBuilder select = mock(SqlBuilder.class, RETURNS_SELF);
                final SqlBuilder delete = mock(SqlBuilder.class, RETURNS_SELF);
                doReturn(select).when(dsl).selectFrom(CompositeTarget.class);
                doReturn(delete).when(dsl).deleteFrom(CompositeTarget.class);
                when(select.build()).thenReturn(new SP(pair[0], ImmutableList.empty()));
                when(delete.build()).thenReturn(new SP(pair[1], ImmutableList.empty()));
                composite.selectSqlPlan(dsl);
            }, pair[0] + " / " + pair[1]);
        }

        // 7. Single-key direct join aroundPlaceholder without '?' (L2098)
        final JoinInfo singleDirect = new JoinInfo(ScalarOwner.class, "scalar_owner", "firstChild", false);
        assertThrows(IllegalStateException.class, () -> {
            final Dsl dsl = mock(Dsl.class, delegatesTo(PSC));
            final SqlBuilder select = mock(SqlBuilder.class, RETURNS_SELF);
            doReturn(select).when(dsl).selectFrom(ScalarChild.class);
            when(select.build()).thenReturn(new SP("SELECT owner_id, label FROM scalar_child WHERE owner_id = 1", ImmutableList.empty()));
            singleDirect.selectSqlPlan(dsl);
        });
    }

    @Test
    void compositeSplitPredicateAndSuffixHandlesParensUnmatchedCloseAndTruncatedPredicates() {
        final JoinInfo composite = new JoinInfo(CompositeOwner.class, "owner", "targets", false);

        // Double parentheses, stray leading ')', unclosed '(' with trailing suffix, unclosed '(' at EOF, and fewer placeholders.
        for (final String[] spec : new String[][] {
                { "SELECT a, b FROM target WHERE ((a = ? AND b = ?)) FOR UPDATE",
                        "SELECT a, b FROM target WHERE ((((a = ? AND b = ?))) OR (((a = ? AND b = ?)))) FOR UPDATE" },
                { "SELECT a, b FROM target WHERE ) a = ? AND b = ? FOR UPDATE",
                        "SELECT a, b FROM target WHERE (() a = ? AND b = ?) OR () a = ? AND b = ?)) FOR UPDATE" },
                { "SELECT a, b FROM target WHERE (a = ? AND b = ? \u3000 FOR UPDATE",
                        "SELECT a, b FROM target WHERE (((a = ? AND b = ?) OR ((a = ? AND b = ?)) \u3000 FOR UPDATE" },
                { "SELECT a, b FROM target WHERE (a = ? AND b = ?", "SELECT a, b FROM target WHERE (((a = ? AND b = ?) OR ((a = ? AND b = ?))" },
                { "SELECT a, b FROM target WHERE a = ?", "SELECT a, b FROM target WHERE ((a = ?) OR (a = ?))" } }) {
            final JoinInfo freshComposite = new JoinInfo(CompositeOwner.class, "owner", "targets", false);
            final Dsl dsl = mock(Dsl.class, delegatesTo(PSC));
            final SqlBuilder select = mock(SqlBuilder.class, RETURNS_SELF);
            final SqlBuilder delete = mock(SqlBuilder.class, RETURNS_SELF);
            doReturn(select).when(dsl).selectFrom(CompositeTarget.class);
            doReturn(delete).when(dsl).deleteFrom(CompositeTarget.class);
            when(select.build()).thenReturn(new SP(spec[0], ImmutableList.empty()));
            when(delete.build()).thenReturn(new SP("DELETE FROM target WHERE a = ? AND b = ?", ImmutableList.empty()));

            assertEquals(spec[1], freshComposite.batchSelectSqlPlan(dsl)._1.apply(null, 2), spec[0]);
        }
    }

    @Test
    void syntheticTargetAliasAvoidsCollisionsWithMiddleAndLeftTableQualifiers() {
        final JoinInfo middleCollision = new JoinInfo(AliasCollisionOwner.class, "alias_owner", "viaJoinTargetLink", false);
        final String middleBatch = middleCollision.batchSelectSqlPlan(PSC)._1.apply(null, 2);
        assertTrue(middleBatch.contains("join_target_1"), middleBatch);

        final JoinInfo leftCollision = new JoinInfo(AliasCollisionOwner.class, "alias_owner", "viaJoinTargetLeft", false);
        final String leftBatch = leftCollision.batchSelectSqlPlan(PSC)._1.apply(null, 2);
        assertTrue(leftBatch.contains("join_target_1"), leftBatch);
    }

    @Test
    void tokenAndDelimiterHelpersCoverBacktickBracketUnclosedAndTrailingDotReferences() {
        final JoinInfo m2m = new JoinInfo(TeamOwner.class, "team_owner", "users", false);

        // Backtick-quoted and bracket-quoted dotted references, trailing '.' and Unicode blank token in FROM table, and WHERE ending with token or Unicode blank token.
        for (final String middleSql : List.of("SELECT `link`.`user.id` FROM `link` WHERE `link`.`team.id` = ?",
                "SELECT [link].[user.id] FROM [link] WHERE [link].[team.id] = ?", "SELECT userId FROM team_link \u3000 . WHERE teamId = ?",
                "SELECT userId FROM team_link WHERE teamId", "SELECT userId FROM team_link WHERE teamId \u3000")) {
            final JoinInfo freshM2m = new JoinInfo(TeamOwner.class, "team_owner", "users", false);
            final Dsl dsl = mock(Dsl.class, delegatesTo(PSC));
            final SqlBuilder middle = mock(SqlBuilder.class, RETURNS_SELF);
            final SqlBuilder delete = mock(SqlBuilder.class, RETURNS_SELF);
            doReturn(middle).when(dsl).select(List.of("userId"));
            doReturn(delete).when(dsl).deleteFrom(ReservedUser.class);
            when(middle.build()).thenReturn(new SP(middleSql, ImmutableList.empty()));
            when(delete.build()).thenReturn(new SP("DELETE FROM user WHERE id IN (?, ?, ?)", ImmutableList.empty()));

            if (middleSql.endsWith("= ?")) {
                assertNotNull(freshM2m.batchSelectSqlPlan(dsl)._1.apply(null, 2), middleSql);
            } else {
                // Templates without "= ?" reach nextNonBlankToken EOF paths before failing on DELETE check.
                assertThrows(IllegalStateException.class, () -> freshM2m.batchSelectSqlPlan(dsl), middleSql);
            }
        }

        // Unclosed quote delimiter in generated WHERE reference throws IllegalStateException in lastQualifierSeparator (L2202).
        final JoinInfo unclosedM2m = new JoinInfo(TeamOwner.class, "team_owner", "users", false);
        final Dsl unclosedDsl = mock(Dsl.class, delegatesTo(PSC));
        final SqlBuilder unclosedMiddle = mock(SqlBuilder.class, RETURNS_SELF);
        doReturn(unclosedMiddle).when(unclosedDsl).select(List.of("userId"));
        when(unclosedMiddle.build()).thenReturn(new SP("SELECT userId FROM team_link WHERE a.[b", ImmutableList.empty()));
        final IllegalStateException unclosedEx = assertThrows(IllegalStateException.class, () -> unclosedM2m.selectSqlPlan(unclosedDsl));
        assertTrue(unclosedEx.getMessage().contains("Unclosed delimiter"), unclosedEx.getMessage());
    }

    // ---- Batch SQL templates ----

    @Test
    void batchSqlEqualsTheStatementBuiltForEachChunkSize() {
        for (final String prop : List.of("children", "aliasedChildren")) {
            final JoinInfo join = new JoinInfo(TplOwner.class, "tpl_owner", prop, false);
            final Class<?> childClass = join.referencedEntityClass;

            assertEquals(dslSelectIn(childClass, " IN (?, ?)"), join.batchSelectSqlPlan(PSC)._1.apply(null, 2));
            assertEquals(dslSelectIn(childClass, " IN (?, ?, ?)"), join.batchSelectSqlPlan(PSC)._1.apply(List.of(), 3));
            assertEquals(dslDeleteIn(childClass, " IN (?, ?)"), join.batchDeleteSqlPlan(PSC)._1.apply(2));
            assertEquals(dslDeleteIn(childClass, " IN (?, ?, ?, ?)"), join.batchDeleteSqlPlan(PSC)._1.apply(4));

            // A one-element chunk keeps the single-owner statements.
            assertEquals(join.selectSqlPlan(PSC)._1.apply(null), join.batchSelectSqlPlan(PSC)._1.apply(null, 1));
            assertEquals(join.deleteSqlPlan(PSC)._1, join.batchDeleteSqlPlan(PSC)._1.apply(1));
        }
    }

    @Test
    void batchSqlIsNotRebuiltThroughTheDslPerChunk() {
        final Dsl dsl = mock(Dsl.class, delegatesTo(PSC));
        final JoinInfo join = new JoinInfo(TplOwner.class, "tpl_owner", "children", false);
        final var select = join.batchSelectSqlPlan(dsl)._1;
        final var delete = join.batchDeleteSqlPlan(dsl)._1;
        clearInvocations(dsl);

        for (int size = 2; size <= 5; size++) {
            select.apply(null, size);
            delete.apply(size);
        }

        verify(dsl, never()).selectFrom(any(Class.class));
        verify(dsl, never()).deleteFrom(any(Class.class));
    }

    // ---- Partial key selection ----

    @Test
    void batchSelectKeySelectedUnderColumnSpellingNotSelectedTwiceMissingKeysAdded() {
        for (final int batchSize : new int[] { 1, 2 }) {
            final String sql = partialKeyJoinInfo().batchSelectSqlPlan(PSC)._1.apply(List.of("a_id", "name"), batchSize);

            assertEquals(List.of("b_id AS \"bId\"", "c_id AS \"cId\"", "a_id AS \"a_id\"", "name AS \"name\""), selectColumns(sql),
                    "batchSize " + batchSize + ": " + sql);
        }
    }

    @Test
    void batchSelectAllKeysSelectedSelectionUnchanged() {
        for (final int batchSize : new int[] { 1, 2 }) {
            final String sql = partialKeyJoinInfo().batchSelectSqlPlan(PSC)._1.apply(List.of("name", "C_ID", "a_id", "bId"), batchSize);

            assertEquals(List.of("name AS \"name\"", "c_id AS \"C_ID\"", "a_id AS \"a_id\"", "b_id AS \"bId\""), selectColumns(sql),
                    "batchSize " + batchSize + ": " + sql);
        }
    }

    @Test
    void batchSelectNoKeySelectedAllKeysAdded() {
        for (final int batchSize : new int[] { 1, 2 }) {
            final String sql = partialKeyJoinInfo().batchSelectSqlPlan(PSC)._1.apply(List.of("name"), batchSize);

            assertEquals(List.of("a_id AS \"aId\"", "b_id AS \"bId\"", "c_id AS \"cId\"", "name AS \"name\""), selectColumns(sql),
                    "batchSize " + batchSize + ": " + sql);
        }
    }

    // 201 parents: the DAO loads a chunk of 200 (batchSize > 1) and a chunk of 1 (batchSize == 1).
    @Tag("integration")
    @Test
    void loadJoinEntitiesPartialKeySelectionMatchesRowsBackToEntities() throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_partial_key_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE partial_key_parent (id BIGINT PRIMARY KEY, a_id BIGINT, b_id BIGINT, c_id BIGINT)");
            stmt.execute("CREATE TABLE partial_key_child (id BIGINT PRIMARY KEY, a_id BIGINT, b_id BIGINT, c_id BIGINT, name VARCHAR(32))");

            final int parentCount = JdbcUtil.DEFAULT_BATCH_SIZE + 1;

            try (PreparedStatement parentInsert = conn.prepareStatement("INSERT INTO partial_key_parent VALUES (?, ?, ?, ?)");
                 PreparedStatement childInsert = conn.prepareStatement("INSERT INTO partial_key_child VALUES (?, ?, ?, ?, ?)")) {
                for (int i = 0; i < parentCount; i++) {
                    // Same aId for every parent: only bId/cId (the keys the caller did not select) tell them apart.
                    parentInsert.setLong(1, i);
                    parentInsert.setLong(2, 7);
                    parentInsert.setLong(3, i + 1L);
                    parentInsert.setLong(4, (i + 1L) * 10);
                    parentInsert.addBatch();

                    for (int k = 0; k < 2; k++) {
                        childInsert.setLong(1, i * 2L + k);
                        childInsert.setLong(2, 7);
                        childInsert.setLong(3, i + 1L);
                        childInsert.setLong(4, (i + 1L) * 10);
                        childInsert.setString(5, "c" + i + "_" + k);
                        childInsert.addBatch();
                    }
                }

                parentInsert.executeBatch();
                childInsert.executeBatch();
            }

            // The batchSize == 1 SQL runs as built: exactly one a_id column next to the added keys.
            try (PreparedStatement ps = conn.prepareStatement(partialKeyJoinInfo().batchSelectSqlPlan(PSC)._1.apply(List.of("a_id", "name"), 1))) {
                ps.setLong(1, 7);
                ps.setLong(2, 3);
                ps.setLong(3, 30);

                try (ResultSet rs = ps.executeQuery()) {
                    assertEquals(4, rs.getMetaData().getColumnCount());
                }
            }

            final PartialKeyParentDao parentDao = JdbcUtil.createDao(PartialKeyParentDao.class, ds);
            JdbcUtil.createDao(PartialKeyChildDao.class, ds);

            final List<PartialKeyParent> parents = new ArrayList<>(parentDao.list(Filters.alwaysTrue()));
            parents.sort((x, y) -> Long.compare(x.getId(), y.getId()));
            assertEquals(parentCount, parents.size());

            parentDao.loadJoinEntities(parents, "children", List.of("a_id", "name"));

            for (final PartialKeyParent parent : parents) {
                final int i = parent.getId().intValue();
                assertNotNull(parent.getChildren(), "parent " + i);

                final List<String> names = new ArrayList<>();

                for (final PartialKeyChild child : parent.getChildren()) {
                    assertEquals(7, child.getAId());
                    assertEquals(i + 1L, child.getBId());
                    assertEquals((i + 1L) * 10, child.getCId());
                    names.add(child.getName());
                }

                names.sort(null);
                assertEquals(List.of("c" + i + "_0", "c" + i + "_1"), names, "parent " + i);
            }
        }
    }

    // A Map-valued @JoinedBy property is not a sub-entity for the query builder, which would select it as a column.
    @Test
    void defaultSelect_referencedEntityWithMapJoinProperty_omitsTheJoinProperty() {
        final JoinInfo direct = new JoinInfo(MapJoinTeam.class, "map_join_team", "members", false);
        final JoinInfo linked = new JoinInfo(MapJoinTeam.class, "map_join_team", "linkedMembers", false);
        final String expected = "id AS \"id\", team_id AS \"teamId\", name AS \"name\"";

        for (final Dsl dsl : new Dsl[] { PSC, Dsl.PAC, Dsl.PLC }) {
            for (final JoinInfo join : List.of(direct, linked)) {
                for (final String sql : List.of(join.selectSqlPlan(dsl)._1.apply(null), join.batchSelectSqlPlan(dsl)._1.apply(null, 1),
                        join.batchSelectSqlPlan(dsl)._1.apply(null, 3))) {
                    assertFalse(sql.toLowerCase().contains("badge"), sql);
                }
            }
        }

        assertEquals("SELECT " + expected + " FROM map_join_member WHERE team_id = ?", direct.selectSqlPlan(PSC)._1.apply(null));
        assertEquals("SELECT " + expected + " FROM map_join_member WHERE team_id IN (?, ?)", direct.batchSelectSqlPlan(PSC)._1.apply(null, 2));
        assertEquals("SELECT " + expected + " FROM map_join_member WHERE id IN (SELECT member_id AS \"memberId\" FROM map_join_link WHERE team_id = ?)",
                linked.selectSqlPlan(PSC)._1.apply(null));

        // The entity's table alias qualifies the columns as it does for an entity without join properties.
        final JoinInfo aliased = new JoinInfo(MapJoinTeam.class, "map_join_team", "aliasedMembers", false);
        final JoinInfo aliasedLinked = new JoinInfo(MapJoinTeam.class, "map_join_team", "aliasedLinkedMembers", false);
        final String qualified = "m.id AS \"id\", m.team_id AS \"teamId\", m.name AS \"name\"";
        assertEquals("SELECT " + qualified + " FROM map_join_member m WHERE m.team_id = ?", aliased.selectSqlPlan(PSC)._1.apply(null));
        assertEquals("SELECT " + qualified + " FROM map_join_member m WHERE m.team_id IN (?, ?)", aliased.batchSelectSqlPlan(PSC)._1.apply(null, 2));
        assertEquals("SELECT " + qualified + " FROM map_join_member m WHERE m.id IN (SELECT member_id AS \"memberId\" FROM map_join_link WHERE team_id = ?)",
                aliasedLinked.selectSqlPlan(PSC)._1.apply(null));
    }

    @Tag("integration")
    @Test
    void loadJoinEntities_referencedEntityWithMapJoinProperty_loadsThroughEveryPlan() throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_map_referenced_" + System.nanoTime());

        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE map_join_team (id BIGINT PRIMARY KEY)");
            stmt.execute("CREATE TABLE map_join_member (id BIGINT PRIMARY KEY, team_id BIGINT, name VARCHAR(32))");
            stmt.execute("CREATE TABLE map_join_badge (id BIGINT PRIMARY KEY, member_id BIGINT, label VARCHAR(32))");
            stmt.execute("CREATE TABLE map_join_link (team_id BIGINT, member_id BIGINT)");
            stmt.execute("INSERT INTO map_join_team VALUES (1), (2)");
            stmt.execute("INSERT INTO map_join_member VALUES (10, 1, 'a'), (11, 1, 'b'), (20, 2, 'c')");
            stmt.execute("INSERT INTO map_join_badge VALUES (100, 10, 'gold')");
            stmt.execute("INSERT INTO map_join_link VALUES (1, 20), (2, 10), (2, 11)");

            final MapJoinTeamDao teamDao = JdbcUtil.createDao(MapJoinTeamDao.class, ds);
            // The only association of this DAO's entity is the Map-valued one.
            final MapJoinMemberDao memberDao = JdbcUtil.createDao(MapJoinMemberDao.class, ds);

            // One owner uses the single-owner plan, two owners the batch plan.
            final MapJoinTeam single = teamDao.getOrNull(1L);
            teamDao.loadJoinEntities(single, "members");
            assertEquals(List.of("a", "b"), memberNames(single.getMembers()));
            teamDao.loadJoinEntities(single, "linkedMembers");
            assertEquals(List.of("c"), memberNames(single.getLinkedMembers()));

            final List<MapJoinTeam> teams = List.of(teamDao.getOrNull(1L), teamDao.getOrNull(2L));
            teamDao.loadJoinEntities(teams, "members");
            assertEquals(List.of("a", "b"), memberNames(teams.get(0).getMembers()));
            assertEquals(List.of("c"), memberNames(teams.get(1).getMembers()));
            teamDao.loadJoinEntities(teams, "linkedMembers");
            assertEquals(List.of("c"), memberNames(teams.get(0).getLinkedMembers()));
            assertEquals(List.of("a", "b"), memberNames(teams.get(1).getLinkedMembers()));

            // The association of the referenced entity is left for its own load.
            final MapJoinMember member = teams.get(1).getLinkedMembers().stream().filter(it -> it.getId() == 10L).findFirst().orElseThrow();
            assertNull(member.getBadge());
            memberDao.loadAllJoinEntities(member);
            assertEquals(java.util.Set.of(10L), member.getBadge().keySet());
            assertEquals("gold", member.getBadge().get(10L).getLabel());

            final MapJoinMember found = memberDao.findFirst(null, true, Filters.eq("id", 10L)).orElseThrow();
            assertEquals("gold", found.getBadge().get(10L).getLabel());
        }
    }

    private static List<String> memberNames(final List<MapJoinMember> members) {
        return members.stream().map(MapJoinMember::getName).sorted().toList();
    }

    // ---- Projection, quoted identifiers & grouping ----

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "named", "bare" })
    void dotsInQuotedColumnsOrAliasesAreNotQualificationSeparators(final String property) throws SQLException {
        final ProjectionParent one = new ProjectionParent();
        one.id = 1;
        final ProjectionParent two = new ProjectionParent();
        two.id = 2;
        final JoinInfo info = new JoinInfo(ProjectionParent.class, "parents", property, false);
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:");
             Statement schema = connection.createStatement()) {
            schema.execute("CREATE TABLE child (\"ref.id\" BIGINT, label VARCHAR)");
            schema.execute("CREATE TABLE links (\"owner.id\" BIGINT, \"child\"\"s.id\" BIGINT)");
            schema.execute("INSERT INTO child VALUES (10,'a'), (20,'b'), (30,'c')");
            schema.execute("INSERT INTO links VALUES (1,10), (2,20), (3,30)");

            final var select = info.batchSelectSqlPlan(Dsl.PSC);
            for (final List<String> columns : List.of(List.<String> of(), List.of("label"))) {
                final String sql = select._1.apply(columns, 2);
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    select._2.accept(statement, List.of(one, two));
                    try (ResultSet rows = statement.executeQuery()) {
                        final Map<Long, String> byOwner = new LinkedHashMap<>();
                        while (rows.next()) {
                            byOwner.put(rows.getLong(3), rows.getString("label"));
                        }
                        assertEquals(Map.of(1L, "a", 2L, "b"), byOwner, sql);
                    }
                }
            }
            final var delete = info.batchDeleteSqlPlan(Dsl.PSC);
            try (PreparedStatement statement = connection.prepareStatement(delete._1.apply(2))) {
                delete._3.accept(statement, List.of(one, two));
                assertEquals(2, statement.executeUpdate());
            }
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "direct", "linked" })
    void backslashAtTheEndOfAQuotedNameDoesNotEscapeTheClosingQuote(final String property) throws SQLException {
        final ProjectionParent first = new ProjectionParent();
        first.id = 1;
        final ProjectionParent second = new ProjectionParent();
        second.id = 2;
        final List<ProjectionParent> parents = List.of(first, second);
        final JoinInfo info = new JoinInfo(ProjectionParent.class, "parents", property, false);
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:");
             Statement schema = connection.createStatement()) {
            schema.execute("CREATE TABLE \"child\\\" (id BIGINT, owner_id BIGINT)");
            schema.execute("CREATE TABLE \"link\\\" (owner_id BIGINT, child_id BIGINT)");
            schema.execute("INSERT INTO \"child\\\" VALUES (10, 1), (20, 2), (30, 3)");
            schema.execute("INSERT INTO \"link\\\" VALUES (1, 10), (2, 20), (3, 30)");

            final var select = info.batchSelectSqlPlan(Dsl.PSC);
            try (PreparedStatement statement = connection.prepareStatement(select._1.apply(null, parents.size()))) {
                select._2.accept(statement, parents);
                try (ResultSet rows = statement.executeQuery()) {
                    final List<Long> ids = new ArrayList<>();
                    while (rows.next()) {
                        ids.add(rows.getLong("id"));
                    }
                    assertEquals(List.of(10L, 20L), ids.stream().sorted().toList());
                }
            }
            final var delete = info.batchDeleteSqlPlan(Dsl.PSC);
            try (PreparedStatement statement = connection.prepareStatement(delete._1.apply(parents.size()))) {
                delete._3.accept(statement, parents);
                assertEquals(2, statement.executeUpdate());
            }
        }
    }

    @Tag("integration")
    @Test
    void quotedIdentifiersDoNotSplitTheFromClauseOrReplacePlaceholderText() throws SQLException {
        final JoinInfo info = new JoinInfo(ProjectionOwner.class, "owners", "linked", false);
        final ProjectionOwner one = new ProjectionOwner();
        one.setId(1);
        final ProjectionOwner two = new ProjectionOwner();
        two.setId(2);
        final List<ProjectionOwner> owners = List.of(one, two);
        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:");
             Statement schema = connection.createStatement()) {
            schema.execute("CREATE TABLE \"links FROM archive\" (owner_id BIGINT, target_id BIGINT)");
            schema.execute("CREATE TABLE \"targets FROM ?, ?, ?\" (id BIGINT, code DECIMAL, label VARCHAR)");
            schema.execute("INSERT INTO \"links FROM archive\" VALUES (1, 10), (2, 20)");
            schema.execute("INSERT INTO \"targets FROM ?, ?, ?\" VALUES (10, 10, 'one'), (20, 20, 'two')");

            final var select = info.batchSelectSqlPlan(Dsl.PSC);
            for (final List<String> columns : List.of(List.<String> of(), List.of("label"))) {
                final String sql = select._1.apply(columns, owners.size());
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    select._2.accept(statement, owners);
                    try (ResultSet rows = statement.executeQuery()) {
                        final Map<Long, String> byOwner = new LinkedHashMap<>();
                        while (rows.next()) {
                            byOwner.put(rows.getLong(rows.getMetaData().getColumnCount()), rows.getString("label"));
                        }
                        assertEquals(Map.of(1L, "one", 2L, "two"), byOwner, sql);
                    }
                }
            }

            final var delete = info.batchDeleteSqlPlan(Dsl.PSC);
            try (PreparedStatement statement = connection.prepareStatement(delete._1.apply(owners.size()))) {
                delete._3.accept(statement, owners);
                assertEquals(2, statement.executeUpdate());
            }
        }
    }

    @Test
    void emptyOwnerCollectionValidatesJoinedRowsWithoutReadingOrGroupingKeys() {
        final JoinInfo join = new JoinInfo(ProjectionOwner.class, "owners", "all", false);
        final ProjectionTarget target = new ProjectionTarget() {
            @Override
            public BigDecimal getCode() {
                throw new AssertionError("An unused join key was read");
            }
        };
        assertDoesNotThrow(() -> join.setJoinPropEntities(List.of(), List.of(target)));
        assertDoesNotThrow(() -> join.setJoinPropEntities(List.of(), (Collection<?>) null));
        assertThrows(IllegalArgumentException.class, () -> join.setJoinPropEntities(List.of(), Arrays.asList(target, null)));
    }

    @Test
    void scalarAndMapAssociationsNeedOnlyABoundedPrefixOfANormalizedGroup() {
        final ProjectionOwner owner = new ProjectionOwner();
        owner.setCode(BigDecimal.ONE);
        final ProjectionTarget target = new ProjectionTarget();
        final List<Object> many = new AbstractList<>() {
            @Override
            public Object get(final int index) {
                assertTrue(index < 2, "The rest of this group is irrelevant to a scalar or map association");
                return target;
            }

            @Override
            public int size() {
                return 100_000;
            }
        };

        final Map<Object, List<Object>> groups = Map.of(new BigDecimal("1.00"), many);
        new JoinInfo(ProjectionOwner.class, "owners", "first", false).setJoinPropEntities(List.of(owner), groups);
        assertSame(target, owner.getFirst());
        final JoinInfo byCode = new JoinInfo(ProjectionOwner.class, "owners", "byCode", false);
        assertThrows(IllegalArgumentException.class, () -> byCode.setJoinPropEntities(List.of(owner), groups));
    }

    @Test
    void duplicateRowsPreserveTheFirstScalarAndAllCollectionEntriesButRejectAMap() {
        final ProjectionOwner owner = new ProjectionOwner();
        owner.setCode(BigDecimal.ONE);
        final ProjectionTarget first = new ProjectionTarget();
        first.setCode(new BigDecimal("1.00"));
        final ProjectionTarget second = new ProjectionTarget();
        second.setCode(new BigDecimal("1.0"));
        final List<ProjectionTarget> rows = List.of(first, second, first);
        new JoinInfo(ProjectionOwner.class, "owners", "first", false).setJoinPropEntities(List.of(owner), rows);
        assertSame(first, owner.getFirst());
        new JoinInfo(ProjectionOwner.class, "owners", "all", false).setJoinPropEntities(List.of(owner), rows);
        assertEquals(rows, owner.getAll());
        final JoinInfo byCode = new JoinInfo(ProjectionOwner.class, "owners", "byCode", false);
        assertThrows(IllegalArgumentException.class, () -> byCode.setJoinPropEntities(List.of(owner), rows));
        final Map<Object, List<Object>> split = new LinkedHashMap<>();
        split.put(first.getCode(), List.of(first));
        split.put(second.getCode(), List.of(second));
        assertThrows(IllegalArgumentException.class, () -> byCode.setJoinPropEntities(List.of(owner), split));
    }

    // ---- Container instantiation & immutable/custom collections/maps ----

    @ParameterizedTest
    @ValueSource(strings = { "children", "group", "pending", "members", "sorted", "ordered", "byOwner", "sortedMap", "orderedMap" })
    void singleAndBatchLoadsRespectTheDeclaredContainerTypeEvenWithoutMatches(final String name) throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_containers_" + System.nanoTime());
        try (Connection keep = ds.getConnection();
             Statement stmt = keep.createStatement()) {
            stmt.execute("CREATE TABLE join_container_child(id BIGINT PRIMARY KEY, owner_id BIGINT)");
            stmt.execute("INSERT INTO join_container_child VALUES(11, 1)");
            JdbcUtil.createDao(ContainerChildDao.class, ds);
            final ContainerOwnerDao dao = JdbcUtil.createDao(ContainerOwnerDao.class, ds);
            final ContainerOwner first = containerOwner(1);
            final ContainerOwner missing = containerOwner(2);
            dao.loadJoinEntities(first, name);
            dao.loadJoinEntities(missing, name);
            checkContainerProperty(first, name, 1);
            checkContainerProperty(missing, name, 0);

            final ContainerOwner duplicate = containerOwner(1);
            dao.loadJoinEntities(List.of(first, duplicate, missing), name);
            checkContainerProperty(first, name, 1);
            checkContainerProperty(duplicate, name, 1);
            checkContainerProperty(missing, name, 0);
        }
    }

    @Test
    void convertsJoinedMapUsingThePropertysEnumKeyTypeEvenWhenEmpty() {
        final EnumContainerOwner first = new EnumContainerOwner();
        first.setId(ContainerKind.FIRST);
        final EnumContainerOwner missing = new EnumContainerOwner();
        missing.setId(ContainerKind.SECOND);
        final EnumContainerChild child = new EnumContainerChild();
        child.setOwnerId(ContainerKind.FIRST);
        final JoinInfo join = new JoinInfo(EnumContainerOwner.class, "enum_owner", "children", false);
        join.setJoinPropEntities(List.of(first, missing), Map.of(ContainerKind.FIRST, List.of(child)));
        assertEquals(Map.of(ContainerKind.FIRST, child), first.getChildren());
        assertTrue(missing.getChildren().isEmpty());
        missing.getChildren().put(ContainerKind.SECOND, child);
        assertEquals(1, first.getChildren().size());
    }

    @Test
    void setJoinMapUsesZeroArgFactoryForBoundedAndRegisteredMaps() {
        com.landawn.abacus.util.Suppliers.registerForMap(jdbc.testsupport.RegisteredJoinMap.class, jdbc.testsupport.RegisteredJoinMap::create);
        final CustomMapOwner owner = new CustomMapOwner();
        owner.setId(1L);
        final ContainerChild child = new ContainerChild();
        child.setId(10L);
        child.setOwnerId(1L);

        new JoinInfo(CustomMapOwner.class, "custom_map_owner", "bounded", false).setJoinPropEntities(List.of(owner), Map.of(1L, List.of(child)));
        owner.getBounded().put(2L, child);
        assertEquals(2, owner.getBounded().size());

        new JoinInfo(CustomMapOwner.class, "custom_map_owner", "registered", false).setJoinPropEntities(List.of(owner), Map.of(1L, List.of(child)));
        assertEquals(Map.of(1L, child), owner.getRegistered());
    }

    @Test
    void immutablePropertyDoesNotExposeAViewOfTheCallersMutableGroup() {
        final ContainerOwner first = containerOwner(1);
        final ContainerChild child = new ContainerChild();
        child.setId(11L);
        child.setOwnerId(1L);
        final List<Object> group = new ArrayList<>(List.of(child));
        new JoinInfo(ContainerOwner.class, "join_container_owner", "children", false).setJoinPropEntities(List.of(first), Map.of(1L, group));
        group.clear();
        assertEquals(List.of(child), first.getChildren());
    }

    // ---- Row caps & fetch size hints ----

    @Test
    void scalarLoadSingleAppliesFetchSizeOne() throws Exception {
        final JdbcDataSource rawDs = new JdbcDataSource();
        rawDs.setURL("jdbc:h2:mem:scalar_fetch_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = rawDs.getConnection()) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE scalar_child (owner_id BIGINT, label VARCHAR(64))");
            JdbcUtil.executeUpdate(conn, "INSERT INTO scalar_child VALUES (1, 'first'), (1, 'second'), (1, 'third')");
        }

        final List<Integer> fetchSizes = Collections.synchronizedList(new ArrayList<>());
        final DataSource tracked = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class },
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        final Connection realConn = (Connection) method.invoke(rawDs, args);
                        return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (cProxy, cMethod, cArgs) -> {
                            final Object result = cMethod.invoke(realConn, cArgs);
                            if (result instanceof final PreparedStatement stmt && "prepareStatement".equals(cMethod.getName())) {
                                return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] { PreparedStatement.class },
                                        (sProxy, sMethod, sArgs) -> {
                                            if ("setFetchSize".equals(sMethod.getName())) {
                                                fetchSizes.add((Integer) sArgs[0]);
                                            }
                                            return sMethod.invoke(stmt, sArgs);
                                        });
                            }
                            return result;
                        });
                    }
                    return method.invoke(rawDs, args);
                });

        final JoinInfo join = new JoinInfo(ScalarOwner.class, "scalar_owner", "firstChild", false);
        final var plan = join.selectSqlPlan(PSC);
        final ScalarOwner owner = new ScalarOwner();
        owner.setId(1L);
        try (PreparedQuery query = JdbcUtil.prepareQuery(tracked, plan._1.apply(null))) {
            query.setParameters(owner, plan._2);
            join.loadSingle(owner, query);
        }
        assertNotNull(owner.getFirstChild());
        assertEquals("first", owner.getFirstChild().getLabel());
        assertTrue(fetchSizes.contains(1), "Expected fetch size hint 1, got: " + fetchSizes);
    }

    @Test
    void mapJoinLoadSingleCapsReadAtTwoRows() throws SQLException {
        final JdbcDataSource rawDs = new JdbcDataSource();
        rawDs.setURL("jdbc:h2:mem:map_cap_single_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = rawDs.getConnection()) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE ws_child (owner_id BIGINT, label VARCHAR(64))");
            JdbcUtil.executeUpdate(conn, "INSERT INTO ws_child VALUES (1, 'r1'), (1, 'r2'), (1, 'r3'), (1, 'r4'), (1, 'r5')");
            JdbcUtil.executeUpdate(conn, "INSERT INTO ws_child VALUES (2, 'only')");
        }

        final JoinInfo mapJoin = new JoinInfo(DirectWhitespaceOwner.class, "ws_owner", "childByOwner", false);
        final Tuple2<Function<Collection<String>, String>, Jdbc.BiParametersSetter<PreparedStatement, Object>> plan = mapJoin.selectSqlPlan(PSC);
        final String sql = plan._1.apply(null);

        final AtomicInteger nextCalls = new AtomicInteger();
        final List<Integer> fetchSizes = Collections.synchronizedList(new ArrayList<>());
        final DataSource trackedDs = JoinInfoKeyMatchingTest.trackingDataSource(rawDs, nextCalls, fetchSizes);

        // 5 matching rows: must throw after reading at most 2 rows, hint fetch size 2, and NOT map row 2.
        final JoinInfo countingMapJoin = new JoinInfo(CountingMapOwner.class, "ws_owner", "childByOwner", false);
        final Tuple2<Function<Collection<String>, String>, Jdbc.BiParametersSetter<PreparedStatement, Object>> countingPlan = countingMapJoin
                .selectSqlPlan(PSC);
        CountingMapChild.CONSTRUCTED.set(0);
        final CountingMapOwner countingOwnerMany = new CountingMapOwner(1L);
        try (PreparedQuery query = JdbcUtil.prepareQuery(trackedDs, countingPlan._1.apply(null))) {
            query.setParameters(countingOwnerMany, countingPlan._2);
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> countingMapJoin.loadSingle(countingOwnerMany, query));
            assertTrue(ex.getMessage().contains("childByOwner"), ex.getMessage());
        }
        assertEquals(2, nextCalls.get(), "loadAtMostTwoRows must stop after reading the 2nd row");
        assertEquals(1, CountingMapChild.CONSTRUCTED.get(), "loadAtMostTwoRows must not map row 2 when rejecting duplicates");
        assertTrue(fetchSizes.contains(2), "Expected fetch size hint 2, got: " + fetchSizes);

        // 1 matching row: succeeds and populates 1-entry map.
        final DirectWhitespaceOwner ownerOne = new DirectWhitespaceOwner(2L);
        try (PreparedQuery query = JdbcUtil.prepareQuery(rawDs, sql)) {
            query.setParameters(ownerOne, plan._2);
            mapJoin.loadSingle(ownerOne, query);
        }
        assertNotNull(ownerOne.getChildByOwner());
        assertEquals(1, ownerOne.getChildByOwner().size());
        assertEquals("only", ownerOne.getChildByOwner().get(2L).getLabel());

        // 0 matching rows: populates empty map.
        final DirectWhitespaceOwner ownerZero = new DirectWhitespaceOwner(99L);
        try (PreparedQuery query = JdbcUtil.prepareQuery(rawDs, sql)) {
            query.setParameters(ownerZero, plan._2);
            mapJoin.loadSingle(ownerZero, query);
        }
        assertNotNull(ownerZero.getChildByOwner());
        assertTrue(ownerZero.getChildByOwner().isEmpty());
    }

    @Nested
    class BatchRowCap {
        private JdbcDataSource dataSource;

        @BeforeEach
        void setUpDatabase() throws SQLException {
            dataSource = new JdbcDataSource();
            dataSource.setURL("jdbc:h2:mem:join_info_batch_row_cap_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
            try (Connection conn = dataSource.getConnection()) {
                JdbcUtil.executeUpdate(conn, "CREATE TABLE cap_child (seq INT PRIMARY KEY, owner_id BIGINT, label VARCHAR(64))");
                JdbcUtil.executeUpdate(conn, "INSERT INTO cap_child VALUES (1, 1, 'r1'), (2, 2, 'only'), (3, 1, 'r2'), (4, 1, 'r3'), (5, 1, 'r4')");
            }
        }

        @AfterEach
        void dropDatabase() throws SQLException {
            try (Connection conn = dataSource.getConnection()) {
                JdbcUtil.executeUpdate(conn, "DROP ALL OBJECTS");
            }
        }

        private void loadBatch(final String propName, final List<CapOwner> owners) throws SQLException {
            final JoinInfo joinInfo = new JoinInfo(CapOwner.class, "cap_owner", propName, false);
            final Tuple2<BiFunction<Collection<String>, Integer, String>, Jdbc.BiParametersSetter<PreparedStatement, Collection<?>>> plan = joinInfo
                    .batchSelectSqlPlan(PSC);
            final AtomicInteger fallbackQueries = new AtomicInteger();

            try (PreparedQuery query = JdbcUtil.prepareQuery(dataSource, plan._1.apply(null, owners.size()) + " ORDER BY seq DESC")) {
                query.setParameters(owners, plan._2);
                joinInfo.loadBatch(owners, query, subset -> {
                    fallbackQueries.incrementAndGet();
                    throw new AssertionError("exactly matching numeric keys need no verification query: " + subset);
                });
            } finally {
                assertEquals(0, fallbackQueries.get());
            }
        }

        @Test
        void scalarPropertyTakesTheFirstRowOfTheResultForEachOwner() throws SQLException {
            final CapOwner many = new CapOwner(1);
            final CapOwner one = new CapOwner(2);
            final CapOwner none = new CapOwner(3);

            loadBatch("firstChild", List.of(many, one, none));

            assertEquals("r4", many.getFirstChild().getLabel());
            assertEquals(1L, many.getFirstChild().getOwnerId());
            assertEquals("only", one.getFirstChild().getLabel());
            assertNull(none.getFirstChild());
        }

        @Test
        void mapPropertyRejectsMoreThanOneRowForAnOwner() throws SQLException {
            final CapOwner many = new CapOwner(1);
            final CapOwner one = new CapOwner(2);

            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> loadBatch("childByOwner", List.of(one, many)));
            assertTrue(e.getMessage().contains("childByOwner"), e.getMessage());
        }

        @Test
        void mapPropertyAcceptsASingleRowPerOwner() throws SQLException {
            final CapOwner one = new CapOwner(2);
            final CapOwner none = new CapOwner(3);

            loadBatch("childByOwner", List.of(one, none));

            assertEquals(1, one.getChildByOwner().size());
            assertEquals("only", one.getChildByOwner().get(2L).getLabel());
            assertTrue(none.getChildByOwner().isEmpty());
        }

        @Test
        void collectionPropertyKeepsEveryRowInResultOrder() throws SQLException {
            final CapOwner many = new CapOwner(1);
            final CapOwner one = new CapOwner(2);

            loadBatch("children", List.of(many, one));

            assertEquals(List.of("r4", "r3", "r2", "r1"), many.getChildren().stream().map(CapChild::getLabel).toList());
            assertEquals(List.of("only"), one.getChildren().stream().map(CapChild::getLabel).toList());
        }
    }

    // ---- Shared helpers ----

    private static Collection<?> registeredDaos() throws Exception {
        final Field field = DaoImpl.class.getDeclaredField("daoPool");
        field.setAccessible(true);
        final List<Object> daos = new ArrayList<>();

        // The pool holds an entry per registered proxy; its 'dao' field is the proxy.
        for (final Object pooledDao : ((Map<?, ?>) field.get(null)).values()) {
            final Field daoField = pooledDao.getClass().getDeclaredField("dao");
            daoField.setAccessible(true);
            daos.add(daoField.get(pooledDao));
        }

        return daos;
    }

    private static Map<?, ?> plansOf(final JoinInfo info) throws Exception {
        final Field field = JoinInfo.class.getDeclaredField("plansByDialect");
        field.setAccessible(true);
        return (Map<?, ?>) field.get(info);
    }

    @SuppressWarnings("unchecked")
    private static AtomicReferenceArray<?> metadataSlots(final Class<?> entityClass) throws Exception {
        final Field field = JoinInfo.class.getDeclaredField("joinMetadataByEntity");
        field.setAccessible(true);
        final ClassValue<AtomicReferenceArray<?>> cache = (ClassValue<AtomicReferenceArray<?>>) field.get(null);
        return cache.get(entityClass);
    }

    private static String dslSelectIn(final Class<?> entityClass, final String in) {
        return PSC.selectFrom(entityClass).append(Filters.expr("ownerId")).append(in).build().query();
    }

    private static String dslDeleteIn(final Class<?> entityClass, final String in) {
        return PSC.deleteFrom(entityClass).append(Filters.expr("ownerId")).append(in).build().query();
    }

    private static JoinInfo partialKeyJoinInfo() {
        return JoinInfo.getPropJoinInfo(PartialKeyParentDao.class, PartialKeyParent.class, "partial_key_parent", "children");
    }

    private static List<String> selectColumns(final String sql) {
        return Arrays.asList(sql.substring("SELECT ".length(), sql.indexOf(" FROM ")).split(", "));
    }

    private static ContainerOwner containerOwner(final long id) {
        final ContainerOwner owner = new ContainerOwner();
        owner.setId(id);
        return owner;
    }

    private static void checkContainerProperty(final ContainerOwner owner, final String name, final int count) throws Exception {
        final Object value = Beans.getPropValue(owner, name);
        assertTrue(ContainerOwner.class.getDeclaredField(name).getType().isInstance(value));
        if (value instanceof final Collection<?> elements) {
            assertEquals(count, elements.size());
            if (count != 0) {
                assertEquals(11L, ((ContainerChild) elements.iterator().next()).getId());
            }
            if (elements instanceof LinkedBlockingQueue<?>) {
                assertTrue(owner.getPending().offer(new ContainerChild()), "loading must not cap queue capacity at the number of rows");
            } else {
                assertThrows(UnsupportedOperationException.class, elements::clear);
            }
        } else {
            final Map<?, ?> map = (Map<?, ?>) value;
            assertEquals(count, map.size());
            if (count != 0) {
                assertEquals(11L, ((ContainerChild) map.get(owner.getId())).getId());
            }
            assertThrows(UnsupportedOperationException.class, map::clear);
        }
    }

    // ---- Fixture entities & DAOs ----

    @DaoConfig(allowNullOrDefaultJoinKeys = false)
    interface StrictUserDao {
    }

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

    public interface PlanFailureUserDao
            extends UncheckedCrudDao<PlanFailureUser, Long, PlanFailureUserDao>, UncheckedCrudJoinEntityHelper<PlanFailureUser, Long, PlanFailureUserDao> {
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

    public interface UnannotatedMethodUserDao extends UncheckedCrudDao<UnannotatedMethodUser, Long, UnannotatedMethodUserDao>,
            UncheckedCrudJoinEntityHelper<UnannotatedMethodUser, Long, UnannotatedMethodUserDao> {
        List<UnannotatedMethodUser> listWithoutQuery();
    }

    @Data
    @Table("ws_child")
    public static class DirectWhitespaceChild {
        private Long ownerId;
        private String label;
    }

    @Data
    @Table("ws_owner")
    public static class DirectWhitespaceOwner {
        @Id
        private long id;
        @JoinedBy(" DirectWhitespaceOwner . id = DirectWhitespaceChild . ownerId ")
        private List<DirectWhitespaceChild> children;
        @JoinedBy(" id = DirectWhitespaceChild . ownerId ")
        private Map<Long, DirectWhitespaceChild> childByOwner;

        public DirectWhitespaceOwner() {
        }

        public DirectWhitespaceOwner(final long id) {
            this.id = id;
        }
    }

    interface StrictDirectOwnerDao extends Dao<DirectWhitespaceOwner, StrictDirectOwnerDao> {
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface LenientDirectOwnerDao extends Dao<DirectWhitespaceOwner, LenientDirectOwnerDao> {
    }

    @Data
    @SuppressWarnings("rawtypes")
    public static class RawMapJoinOwner {
        private Long id;
        @JoinedBy("id = ownerId")
        private Map rawChildren;
    }

    @Data
    @SuppressWarnings("rawtypes")
    public static class RawCollectionJoinOwner {
        private Long id;
        @JoinedBy("id = ownerId")
        private Collection rawCollection;
        @JoinedBy("id = ownerId")
        private List rawList;
    }

    @Data
    public static class NonBeanMapValueOwner {
        private Long id;
        @JoinedBy("id = ownerId")
        private Map<Long, String> labels;
    }

    @Data
    public static class MultiDotDirectJoinOwner {
        private Long id;
        @JoinedBy("MultiDotDirectJoinOwner..id = DirectWhitespaceChild.ownerId")
        private List<DirectWhitespaceChild> children;
    }

    @Data
    @Table("m2m_ws_link")
    public static class M2mWsLink {
        private Long ownerId;
        private Long targetId;
    }

    @Data
    @Table("m2m_ws_target")
    public static class M2mWsTarget {
        @Id
        private Long id;
        private String label;
    }

    @Data
    @Table("m2m_ws_owner")
    public static class M2mWhitespaceOwner {
        @Id
        private Long id;
        @JoinedBy({ " id = JoinInfoBatchAndLifecycleTest$M2mWsLink . ownerId ", " JoinInfoBatchAndLifecycleTest$M2mWsLink . targetId = id " })
        private List<M2mWsTarget> targets;
    }

    @Data
    @Table("m2m_md_owner")
    public static class M2mMultiDotOwner {
        @Id
        private Long id;
        @JoinedBy({ "id = JoinInfoBatchAndLifecycleTest$M2mWsLink..ownerId", "JoinInfoBatchAndLifecycleTest$M2mWsLink.targetId = id" })
        private List<M2mWsTarget> targets;
    }

    @Data
    @Table("\"m2m_del = ?)\"")
    public static class M2mQuotedDeleteTarget {
        @Id
        private Long id;
        private String label;
    }

    @Data
    @Table("m2m_qdel_owner")
    public static class M2mQuotedDeleteOwner {
        @Id
        private Long id;
        @JoinedBy({ "id = JoinInfoBatchAndLifecycleTest$M2mWsLink.ownerId", "JoinInfoBatchAndLifecycleTest$M2mWsLink.targetId = id" })
        private List<M2mQuotedDeleteTarget> targets;
    }

    @Data
    @Table("ws_child")
    public static class CountingMapChild {
        static final AtomicInteger CONSTRUCTED = new AtomicInteger();

        private Long ownerId;
        private String label;

        public CountingMapChild() {
            CONSTRUCTED.incrementAndGet();
        }
    }

    @Data
    @Table("ws_owner")
    public static class CountingMapOwner {
        @Id
        private long id;
        @JoinedBy("id = ownerId")
        private Map<Long, CountingMapChild> childByOwner;

        public CountingMapOwner() {
        }

        public CountingMapOwner(final long id) {
            this.id = id;
        }
    }

    @Data
    @Table("user")
    public static class ReservedUser {
        @Id
        private Long id;
        private String name;
    }

    @Data
    @Table("order")
    public static class ReservedOrder {
        @Id
        private Long id;
        private String code;
    }

    @Data
    @Table("PUBLIC.user")
    public static class PublicUser {
        @Id
        private Long id;
        private String name;
    }

    @Data
    public static class UserGroupLink {
        private Long groupId;
        private Long userId;
    }

    @Data
    public static class OrderGroupLink {
        private Long groupId;
        private Long orderId;
    }

    @Data
    public static class TeamOwner {
        @Id
        private Long id;
        @JoinedBy("id = JoinInfoBatchAndLifecycleTest$UserGroupLink.groupId, JoinInfoBatchAndLifecycleTest$UserGroupLink.userId = id")
        private List<ReservedUser> users;
        @JoinedBy("id = JoinInfoBatchAndLifecycleTest$OrderGroupLink.groupId, JoinInfoBatchAndLifecycleTest$OrderGroupLink.orderId = id")
        private List<ReservedOrder> orders;
        @JoinedBy("id = JoinInfoBatchAndLifecycleTest$UserGroupLink.groupId, JoinInfoBatchAndLifecycleTest$UserGroupLink.userId = id")
        private List<PublicUser> publicUsers;
    }

    @Data
    @Table("kw_target")
    public static class KeywordTarget {
        @Id
        private Long id;
        @Column("offset_key")
        private Long offset;
        @Column("limit_key")
        private Long limit;
        @Column("on_key")
        private Long on;
        @Column("using_key")
        private Long using;
        @Column("union_key")
        private Long union;
        @Column("owner_id")
        private Long $ownerId;
        @Column("cafe_id")
        private Long caféId;
        private String name;

        // Lombok skips '$'-prefixed fields, so expose the JavaBean accessors explicitly.
        public Long get$ownerId() {
            return $ownerId;
        }

        public void set$ownerId(final Long $ownerId) {
            this.$ownerId = $ownerId;
        }
    }

    @Data
    public static class KeywordOwner {
        @Id
        private Long id;
        @JoinedBy("id = offset")
        private List<KeywordTarget> byOffset;
        @JoinedBy("id = limit")
        private List<KeywordTarget> byLimit;
        @JoinedBy("id = on")
        private List<KeywordTarget> byOn;
        @JoinedBy("id = using")
        private List<KeywordTarget> byUsing;
        @JoinedBy("id = union")
        private List<KeywordTarget> byUnion;
        @JoinedBy("id = $ownerId")
        private List<KeywordTarget> byDollar;
        @JoinedBy("id = caféId")
        private List<KeywordTarget> byUnicode;
    }

    @Data
    @Table("target")
    public static class CompositeTarget {
        private Long a;
        private Long b;
        private String name;
    }

    @Data
    public static class CompositeOwner {
        private Long a;
        private Long b;
        @JoinedBy({ "a", "b" })
        private List<CompositeTarget> targets;
    }

    @Data
    @Table("invalid_target")
    public static class InvalidTarget {
        @Id
        private Long id;
        @Transient
        private Long transientKey;
        @NonColumn
        private Long nonColumnKey;
        @JoinedBy("id")
        private InvalidTarget nestedJoinKey;
    }

    @Data
    public static class InvalidLink {
        private Long ownerId;
        @Transient
        private Long transientTargetId;
        @NonColumn
        private Long nonColumnOwnerId;
    }

    @Data
    public static class InvalidKeyOwner {
        @Id
        private Long id;
        private InvalidTarget nested;
        @JoinedBy("id = transientKey")
        private List<InvalidTarget> byTransient;
        @JoinedBy("id = nonColumnKey")
        private List<InvalidTarget> byNonColumn;
        @JoinedBy("nested = nestedJoinKey")
        private List<InvalidTarget> byJoinedBy;
        @JoinedBy("id = JoinInfoBatchAndLifecycleTest$InvalidLink.ownerId, JoinInfoBatchAndLifecycleTest$InvalidLink.transientTargetId = id")
        private List<InvalidTarget> byTransientLink;
        @JoinedBy("id = JoinInfoBatchAndLifecycleTest$InvalidLink.nonColumnOwnerId, JoinInfoBatchAndLifecycleTest$InvalidLink.ownerId = id")
        private List<InvalidTarget> byNonColumnLink;
    }

    @Data
    @Table("scalar_child")
    public static class ScalarChild {
        private Long ownerId;
        private String label;
    }

    @Data
    @Table("scalar_owner")
    public static class ScalarOwner {
        @Id
        private Long id;
        @JoinedBy("id = ownerId")
        private ScalarChild firstChild;
    }

    @Data
    @Table("tpl_child")
    public static class TplChild {
        private Long ownerId;
        private String label;
    }

    // A quoted table name containing '?' must not be mistaken for the generated placeholder.
    @Data
    @Table(name = "\"tpl kids ?\"", alias = "k")
    public static class TplAliasedChild {
        private Long ownerId;
    }

    @Data
    @Table("tpl_owner")
    public static class TplOwner {
        @Id
        private Long id;
        @JoinedBy("id = ownerId")
        private List<TplChild> children;
        @JoinedBy("id = ownerId")
        private List<TplAliasedChild> aliasedChildren;
    }

    public interface TplOwnerDao extends CrudDao<TplOwner, Long, TplOwnerDao> {
    }

    @Data
    @Table("partial_key_parent")
    public static class PartialKeyParent {
        @Id
        private Long id;
        private long aId;
        private long bId;
        private long cId;
        @JoinedBy("aId=aId, bId=bId, cId=cId")
        private List<PartialKeyChild> children;
    }

    @Data
    @Table("partial_key_child")
    public static class PartialKeyChild {
        @Id
        private Long id;
        private long aId;
        private long bId;
        private long cId;
        private String name;
    }

    public interface PartialKeyParentDao
            extends UncheckedCrudDao<PartialKeyParent, Long, PartialKeyParentDao>, UncheckedCrudJoinEntityHelper<PartialKeyParent, Long, PartialKeyParentDao> {
    }

    public interface PartialKeyChildDao extends UncheckedCrudDao<PartialKeyChild, Long, PartialKeyChildDao> {
    }

    @Data
    @Table("map_join_team")
    public static class MapJoinTeam {
        @Id
        private Long id;
        @JoinedBy("id = teamId")
        private List<MapJoinMember> members;
        @JoinedBy("id = JoinInfoBatchAndLifecycleTest$MapJoinLink.teamId, JoinInfoBatchAndLifecycleTest$MapJoinLink.memberId = id")
        private List<MapJoinMember> linkedMembers;
        @JoinedBy("id = teamId")
        private List<MapJoinAliasedMember> aliasedMembers;
        @JoinedBy("id = JoinInfoBatchAndLifecycleTest$MapJoinLink.teamId, JoinInfoBatchAndLifecycleTest$MapJoinLink.memberId = id")
        private List<MapJoinAliasedMember> aliasedLinkedMembers;
    }

    @Data
    @Table("map_join_member")
    public static class MapJoinMember {
        @Id
        private Long id;
        private long teamId;
        private String name;
        @JoinedBy("id = memberId")
        private Map<Long, MapJoinBadge> badge;
    }

    @Data
    @Table(name = "map_join_member", alias = "m")
    public static class MapJoinAliasedMember {
        @Id
        private Long id;
        private long teamId;
        private String name;
        @JoinedBy("id = memberId")
        private Map<Long, MapJoinBadge> badge;
    }

    @Data
    @Table("map_join_badge")
    public static class MapJoinBadge {
        @Id
        private Long id;
        private long memberId;
        private String label;
    }

    @Data
    @Table("map_join_link")
    public static class MapJoinLink {
        private long teamId;
        private long memberId;
    }

    public interface MapJoinTeamDao
            extends UncheckedCrudDao<MapJoinTeam, Long, MapJoinTeamDao>, UncheckedCrudJoinEntityHelper<MapJoinTeam, Long, MapJoinTeamDao> {
    }

    public interface MapJoinMemberDao
            extends UncheckedCrudDao<MapJoinMember, Long, MapJoinMemberDao>, UncheckedCrudJoinEntityHelper<MapJoinMember, Long, MapJoinMemberDao> {
    }

    @Data
    public static class ProjectionOwner {
        private long id;
        private BigDecimal code;
        @JoinedBy("id=JoinInfoBatchAndLifecycleTest$ProjectionLink.ownerId, JoinInfoBatchAndLifecycleTest$ProjectionLink.targetId=id")
        private List<ProjectionTarget> linked;
        @JoinedBy("code")
        private ProjectionTarget first;
        @JoinedBy("code")
        private Map<BigDecimal, ProjectionTarget> byCode;
        @JoinedBy("code")
        private List<ProjectionTarget> all;
    }

    @Data
    @Table(name = "\"links FROM archive\"", alias = "j")
    public static class ProjectionLink {
        private long ownerId;
        private long targetId;
    }

    @Data
    @Table(name = "\"targets FROM ?, ?, ?\"", alias = "t")
    public static class ProjectionTarget {
        private long id;
        private BigDecimal code;
        private String label;
    }

    public static class ProjectionParent {
        public long id;
        @JoinedBy("id=JoinInfoBatchAndLifecycleTest$NamedLink.ownerId, JoinInfoBatchAndLifecycleTest$NamedLink.childId=id")
        public List<NamedChild> named;
        @JoinedBy("id=JoinInfoBatchAndLifecycleTest$BareLink.ownerId, JoinInfoBatchAndLifecycleTest$BareLink.childId=id")
        public List<BareChild> bare;
        @JoinedBy("id=ownerId")
        public List<BackslashChild> direct;
        @JoinedBy("id=JoinInfoBatchAndLifecycleTest$ChildLink.ownerId, JoinInfoBatchAndLifecycleTest$ChildLink.childId=id")
        public List<BackslashChild> linked;
    }

    @Table(name = "child", alias = "\"c.c\"")
    public static class NamedChild {
        @Column("\"ref.id\"")
        public long id;
        public String label;
    }

    @Table(name = "links", alias = "\"j.j\"")
    public static class NamedLink {
        @Column("\"owner.id\"")
        public long ownerId;
        @Column("\"child\"\"s.id\"")
        public long childId;
    }

    @Table("PUBLIC.child")
    public static class BareChild {
        @Column("\"ref.id\"")
        public long id;
        public String label;
    }

    @Table("\"PUBLIC\".links")
    public static class BareLink {
        @Column("\"owner.id\"")
        public long ownerId;
        @Column("\"child\"\"s.id\"")
        public long childId;
    }

    @Table(name = "\"child\\\"", alias = "c")
    public static class BackslashChild {
        public long id;
        public long ownerId;
    }

    @Table(name = "\"link\\\"", alias = "j")
    public static class ChildLink {
        public long ownerId;
        public long childId;
    }

    @Data
    @Table("join_container_owner")
    public static class ContainerOwner {
        @Id
        private Long id;
        @JoinedBy("id=ownerId")
        private ImmutableList<ContainerChild> children;
        @JoinedBy("id=ownerId")
        private ImmutableCollection<ContainerChild> group;
        @JoinedBy("id=ownerId")
        private LinkedBlockingQueue<ContainerChild> pending;
        @JoinedBy("id=ownerId")
        private ImmutableSet<ContainerChild> members;
        @JoinedBy("id=ownerId")
        private ImmutableSortedSet<ContainerChild> sorted;
        @JoinedBy("id=ownerId")
        private ImmutableNavigableSet<ContainerChild> ordered;
        @JoinedBy("id=ownerId")
        private ImmutableMap<Long, ContainerChild> byOwner;
        @JoinedBy("id=ownerId")
        private ImmutableSortedMap<Long, ContainerChild> sortedMap;
        @JoinedBy("id=ownerId")
        private ImmutableNavigableMap<Long, ContainerChild> orderedMap;
    }

    @Data
    @Table("join_container_child")
    public static class ContainerChild implements Comparable<ContainerChild> {
        @Id
        private Long id;
        private Long ownerId;

        @Override
        public int compareTo(final ContainerChild other) {
            return id.compareTo(other.id);
        }
    }

    interface ContainerOwnerDao extends CrudDao<ContainerOwner, Long, ContainerOwnerDao>, CrudJoinEntityHelper<ContainerOwner, Long, ContainerOwnerDao> {
    }

    interface ContainerChildDao extends CrudDao<ContainerChild, Long, ContainerChildDao> {
    }

    enum ContainerKind {
        FIRST, SECOND
    }

    @Data
    @Table("enum_owner")
    public static class EnumContainerOwner {
        @Id
        private ContainerKind id;
        @JoinedBy("id=ownerId")
        private EnumMap<ContainerKind, EnumContainerChild> children;
    }

    @Data
    @Table("enum_child")
    public static class EnumContainerChild {
        private ContainerKind ownerId;
    }

    public static class BoundedMap<K, V> extends LinkedHashMap<K, V> {
        private static final long serialVersionUID = 1L;
        private final int maxEntries;

        public BoundedMap() {
            this(Integer.MAX_VALUE);
        }

        public BoundedMap(final int maxEntries) {
            this.maxEntries = maxEntries;
        }

        @Override
        protected boolean removeEldestEntry(final Map.Entry<K, V> eldest) {
            return size() > maxEntries;
        }
    }

    @Data
    @Table("custom_map_owner")
    public static class CustomMapOwner {
        @Id
        private Long id;
        @JoinedBy("id=ownerId")
        private BoundedMap<Long, ContainerChild> bounded;
        @JoinedBy("id=ownerId")
        private jdbc.testsupport.RegisteredJoinMap<Long, ContainerChild> registered;
    }

    @Data
    @Table("cap_child")
    public static class CapChild {
        private Long ownerId;
        private String label;
    }

    @Data
    @Table("cap_owner")
    public static class CapOwner {
        @Id
        private long id;
        @JoinedBy("id = ownerId")
        private List<CapChild> children;
        @JoinedBy("id = ownerId")
        private CapChild firstChild;
        @JoinedBy("id = ownerId")
        private Map<Long, CapChild> childByOwner;

        public CapOwner() {
        }

        public CapOwner(final long id) {
            this.id = id;
        }
    }

    public static class ConcreteScalarMap extends LinkedHashMap<Long, ScalarChild> {
        private static final long serialVersionUID = 1L;
    }

    public static class ConcreteScalarList extends ArrayList<ScalarChild> {
        private static final long serialVersionUID = 1L;
    }

    @Data
    @Table("typed_container_owner")
    public static class TypedContainerOwner {
        @Id
        private Long id;
        @JoinedBy("id = ownerId")
        private ConcreteScalarMap byId;
        @JoinedBy("id = ownerId")
        private ConcreteScalarList children;
    }

    public interface TypedContainerOwnerDao
            extends CrudDao<TypedContainerOwner, Long, TypedContainerOwnerDao>, CrudJoinEntityHelper<TypedContainerOwner, Long, TypedContainerOwnerDao> {
    }

    @Data
    public static class ExtraGuardOwner {
        private Long id;
        private Long onlyInOwner;
        @JoinedBy("id = JoinInfoBatchAndLifecycleTest$InvalidLink.ownerId, targetId = ownerId")
        private List<ScalarChild> noDotInRight0;
        @JoinedBy("onlyInOwner")
        private List<ScalarChild> missingRefShorthand;
        @JoinedBy("id = noSuchRefProp")
        private List<ScalarChild> missingRefExplicit;
    }

    @Data
    public static class DuplicateTargetKeyOwner {
        private Long a;
        private Long b;
        @JoinedBy("a = ownerId, b = ownerId")
        private List<ScalarChild> children;
    }

    @Data
    @Table("join_target")
    public static class JoinTargetLink {
        private Long teamId;
        private Long userId;
    }

    @Data
    @Table("1join_target")
    public static class DigitJoinTargetEntity {
        @Id
        private Long id;
        private String name;
    }

    @Data
    @Table("normal_target_link")
    public static class NormalTargetLink {
        private Long teamId;
        private Long userId;
    }

    @Data
    public static class AliasCollisionOwner {
        @Id
        private Long id;
        @JoinedBy("id = JoinInfoBatchAndLifecycleTest$JoinTargetLink.teamId, JoinInfoBatchAndLifecycleTest$JoinTargetLink.userId = id")
        private List<ReservedUser> viaJoinTargetLink;
        @JoinedBy("id = JoinInfoBatchAndLifecycleTest$NormalTargetLink.teamId, JoinInfoBatchAndLifecycleTest$NormalTargetLink.userId = id")
        private List<DigitJoinTargetEntity> viaJoinTargetLeft;
    }
}

// The many-to-many link classes are resolved by name in the source entity's package, so they are top-level classes.
final class ReentrantUserRoleLink {
    static final Object NESTED_LOOKUP;

    static {
        Object result;

        try {
            result = JoinInfo.getEntityJoinInfo(JoinInfoBatchAndLifecycleTest.class, JoinInfoBatchAndLifecycleTest.ReentrantUser.class,
                    JoinInfoBatchAndLifecycleTest.REENTRANT_TABLE);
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

final class RaceUserRoleLink {
    static {
        JoinInfoBatchAndLifecycleTest.RACE_BUILDING.countDown();

        try {
            JoinInfoBatchAndLifecycleTest.RACE_REGISTERED.await(10, TimeUnit.SECONDS);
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
