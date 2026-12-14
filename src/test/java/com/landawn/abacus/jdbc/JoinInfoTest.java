/*
 * Copyright (c) 2025, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.landawn.abacus.jdbc;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.function.BiFunction;
import com.landawn.abacus.util.function.Function;
import com.landawn.abacus.util.function.IntFunction;

@Tag("2025")
public class JoinInfoTest extends TestBase {

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface UserDao extends Dao<UserEntity, UserDao> {
    }

    interface InheritedUserDao extends UserDao {
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = false)
    interface StrictInheritedUserDao extends InheritedUserDao {
    }

    @Test
    public void testInheritedDaoConfigAllowsDefaultJoinKeys() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(InheritedUserDao.class, UserEntity.class, "user_entity", "orders");
        final UserEntity user = new UserEntity();
        final OrderEntity order = new OrderEntity();

        joinInfo.setJoinPropEntities(List.of(user), List.of(order));

        assertTrue(joinInfo.allowNullOrDefaultJoinKeys);
        assertEquals(List.of(order), user.getOrders());
    }

    @Test
    public void testDirectDaoConfigOverridesInheritedJoinKeySetting() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(StrictInheritedUserDao.class, UserEntity.class, "user_entity", "orders");

        assertFalse(joinInfo.allowNullOrDefaultJoinKeys);
        assertThrows(IllegalArgumentException.class, () -> joinInfo.setJoinPropEntities(List.of(new UserEntity()), List.of(new OrderEntity())));
    }

    @lombok.Data
    public static class TemporalOwner {
        private long tenantId;
        private long regionId;
        private Instant eventTime;
        @JoinedBy("eventTime")
        private List<TemporalChild> children;
        @JoinedBy("tenantId, eventTime")
        private List<TemporalChild> tenantChildren;
        @JoinedBy("tenantId, regionId, eventTime")
        private List<TemporalChild> regionChildren;
        @JoinedBy("eventTime=JoinInfoTest$TemporalLink.eventTime, JoinInfoTest$TemporalLink.tenantId=tenantId")
        private List<TemporalChild> linkedChildren;
        @JoinedBy("tenantId=JoinInfoTest$TemporalLink.targetKey, JoinInfoTest$TemporalLink.eventTime=eventTime")
        private List<TemporalChild> keyedChildren;
    }

    @lombok.Data
    public static class TemporalChild {
        private long tenantId;
        private long regionId;
        private Instant eventTime;
    }

    @lombok.Data
    public static class TemporalLink {
        private Instant eventTime;
        private long targetKey;
        private long tenantId;
    }

    interface TemporalDao extends Dao<TemporalOwner, TemporalDao> {
    }

    @Test
    void batchJoinSeparatesTheTargetAliasFromAnOwnerColumnNamedTargetKey() throws SQLException {
        final JoinInfo join = JoinInfo.getPropJoinInfo(TemporalDao.class, TemporalOwner.class, "temporal_owner", "keyedChildren");
        final var plan = join.batchSelectSqlPlan(PSC);
        final String sql = plan._1.apply(null, 2);
        assertTrue(sql.contains("join_links_keys.target_key"), sql);
        assertTrue(sql.contains("temporal_child.event_time AS item_key"), sql);
        assertTrue(sql.contains("temporal_link.target_key IN (?, ?)"), sql);
        assertTrue(sql.endsWith(" ON temporal_child.event_time = join_links_keys.item_key"), sql);

        final var first = new TemporalOwner();
        first.setTenantId(23);
        final var second = new TemporalOwner();
        second.setTenantId(37);
        final PreparedStatement statement = Mockito.mock(PreparedStatement.class);
        plan._2.accept(statement, List.of(first, second));
        Mockito.verify(statement).setLong(1, 23L);
        Mockito.verify(statement).setLong(2, 37L);
        Mockito.verifyNoMoreInteractions(statement);
    }

    @ParameterizedTest
    @CsvSource({ "children,1", "tenantChildren,2", "regionChildren,3", "linkedChildren,1" })
    void temporalJoinKeysCannotOverflowWhenBindingSelectsOrDeletes(final String property, final int timeIndex) throws SQLException {
        final JoinInfo info = JoinInfo.getPropJoinInfo(TemporalDao.class, TemporalOwner.class, "temporal_owner", property);
        final PreparedStatement statement = Mockito.mock(PreparedStatement.class);
        final TemporalOwner owner = new TemporalOwner();
        owner.setTenantId(21L);
        owner.setRegionId(42L);
        owner.setEventTime(Instant.MAX);
        final String overflow = "Value is outside the range of java.sql.Timestamp";
        assertEquals(overflow, assertThrows(IllegalArgumentException.class, () -> info.selectSqlPlan(PSC)._2.accept(statement, owner)).getMessage());
        assertEquals(overflow,
                assertThrows(IllegalArgumentException.class, () -> info.batchSelectSqlPlan(PSC)._2.accept(statement, List.of(owner))).getMessage());
        assertEquals(overflow, assertThrows(IllegalArgumentException.class, () -> info.deleteSqlPlan(PSC)._3.accept(statement, owner)).getMessage());
        assertEquals(overflow,
                assertThrows(IllegalArgumentException.class, () -> info.batchDeleteSqlPlan(PSC)._3.accept(statement, List.of(owner))).getMessage());
        if (timeIndex >= 2) {
            Mockito.verify(statement, Mockito.times(4)).setLong(1, owner.getTenantId());
        }
        if (timeIndex == 3) {
            Mockito.verify(statement, Mockito.times(4)).setLong(2, owner.getRegionId());
        }
        Mockito.verifyNoMoreInteractions(statement);
    }

    public static final class UserEntity {
        private long userId;

        @JoinedBy("userId")
        private List<OrderEntity> orders;

        public long getUserId() {
            return userId;
        }

        public void setUserId(long userId) {
            this.userId = userId;
        }

        public List<OrderEntity> getOrders() {
            return orders;
        }

        public void setOrders(List<OrderEntity> orders) {
            this.orders = orders;
        }
    }

    public static final class OrderEntity {
        private long id;
        private long userId;

        public long getId() {
            return id;
        }

        public void setId(long id) {
            this.id = id;
        }

        public long getUserId() {
            return userId;
        }

        public void setUserId(long userId) {
            this.userId = userId;
        }
    }

    @Test
    void expressionsResemblingTheReferencedKeyStillRequireTheKeyColumn() {
        final JoinInfo info = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        final List<String> expression = List.of("user - id");
        final List<String> withKey = List.of("userId", "user - id");
        final var single = info.selectSqlPlan(PSC)._1;
        final var batch = info.batchSelectSqlPlan(PSC)._1;
        assertEquals(single.apply(withKey), single.apply(expression));
        assertEquals(batch.apply(withKey, 2), batch.apply(expression, 2));
    }

    @Test
    public void testGetEntityJoinInfo() {
        Map<String, JoinInfo> joinInfoMap = JoinInfo.getEntityJoinInfo(UserDao.class, UserEntity.class, "user_entity");

        assertEquals(1, joinInfoMap.size());
        assertTrue(joinInfoMap.containsKey("orders"));
        assertTrue(joinInfoMap.get("orders").allowNullOrDefaultJoinKeys);
    }

    @Test
    public void testGetPropJoinInfo() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");

        assertEquals("orders", joinInfo.joinPropInfo.name);
        assertTrue(joinInfo.referencedEntityClass == OrderEntity.class);
    }

    @Test
    public void testGetJoinEntityPropNamesByType() {
        List<String> propNames = JoinInfo.getJoinEntityPropNamesByType(UserDao.class, UserEntity.class, "user_entity", OrderEntity.class);

        assertEquals(List.of("orders"), propNames);
    }

    @Test
    public void testStaticLookupMethodsRejectNullArguments() {
        assertThrows(IllegalArgumentException.class, () -> JoinInfo.getEntityJoinInfo(null, UserEntity.class, "user_entity"));
        assertThrows(IllegalArgumentException.class, () -> JoinInfo.getEntityJoinInfo(UserDao.class, null, "user_entity"));
        assertThrows(IllegalArgumentException.class, () -> JoinInfo.getEntityJoinInfo(UserDao.class, UserEntity.class, null));
        assertThrows(IllegalArgumentException.class, () -> JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", null));
        assertThrows(IllegalArgumentException.class, () -> JoinInfo.getJoinEntityPropNamesByType(UserDao.class, UserEntity.class, "user_entity", null));
    }

    @Test
    public void testGetPropJoinInfo_InvalidProperty() {
        assertThrows(IllegalArgumentException.class, () -> JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "missing"));
    }

    // Test selectSqlPlan returns valid plan
    @Test
    public void testSelectSqlPlan() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        Tuple2<Function<Collection<String>, String>, ?> plan = joinInfo.selectSqlPlan(PSC);
        assertNotNull(plan);
        // SQL should contain the referenced table
        String sql = plan._1.apply(null);
        assertNotNull(sql);
    }

    // Test selectSqlPlan with columns
    @Test
    public void testGetSelectSqlPlan_WithColumns() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        Tuple2<Function<Collection<String>, String>, ?> plan = joinInfo.selectSqlPlan(PSC);
        String sql = plan._1.apply(Arrays.asList("id", "userId"));
        assertNotNull(sql);
        assertTrue(sql.contains("SELECT"));
    }

    // Test batchSelectSqlPlan returns valid plan
    @Test
    public void testBatchSelectSqlPlan() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        Tuple2<BiFunction<Collection<String>, Integer, String>, ?> batchPlan = joinInfo.batchSelectSqlPlan(PSC);
        assertNotNull(batchPlan);
        String sql = batchPlan._1.apply(null, 3);
        assertNotNull(sql);
    }

    @Test
    public void testBatchSelectSqlPlanRejectsNonPositiveBatchSize() {
        final JoinInfo directJoin = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        final JoinInfo manyToManyJoin = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_entity", "roles");

        assertThrows(IllegalArgumentException.class, () -> directJoin.batchSelectSqlPlan(PSC)._1.apply(null, 0));
        assertThrows(IllegalArgumentException.class, () -> manyToManyJoin.batchSelectSqlPlan(PSC)._1.apply(null, -1));
        assertThrows(IllegalArgumentException.class, () -> directJoin.batchSelectSqlPlan(PSC)._1.apply(null, null));
        assertThrows(IllegalArgumentException.class, () -> manyToManyJoin.batchSelectSqlPlan(PSC)._1.apply(null, null));
    }

    @Test
    public void testJoinAssignmentRejectsInvalidNullsAndRetainsEmptyInputs() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        final UserEntity user = new UserEntity();

        assertThrows(IllegalArgumentException.class, () -> joinInfo.setJoinPropEntities(null, List.of()));
        assertThrows(IllegalArgumentException.class, () -> joinInfo.setJoinPropEntities(null, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> joinInfo.setJoinPropEntities(List.of(user), (Map<Object, List<Object>>) null));
        assertThrows(IllegalArgumentException.class, () -> joinInfo.setJoinPropEntities(Arrays.asList((UserEntity) null), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> joinInfo.setJoinPropEntities(List.of(user), Arrays.asList((OrderEntity) null)));

        assertDoesNotThrow(() -> joinInfo.setJoinPropEntities(List.of(), (Map<Object, List<Object>>) null));
        assertDoesNotThrow(() -> joinInfo.setJoinPropEntities(List.of(user), (Collection<?>) null));
        assertTrue(user.getOrders().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> joinInfo.batchSelectSqlPlan(PSC)._2.accept(null, null));
        assertDoesNotThrow(() -> joinInfo.batchSelectSqlPlan(PSC)._2.accept(null, List.of()));
    }

    // Test PAC SqlBuilder also works
    @Test
    public void testGetSelectSqlPlan_PACBuilder() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        Tuple2<Function<Collection<String>, String>, ?> plan = joinInfo.selectSqlPlan(Dsl.PAC);
        assertNotNull(plan);
        String sql = plan._1.apply(null);
        assertNotNull(sql);
    }

    // Entity with 2-column join (exercises srcPropInfos.length == 2 code path)
    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface OrderItemDao extends Dao<OrderItemEntity, OrderItemDao> {
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface UserRoleUserDao extends Dao<UserRoleUserEntity, UserRoleUserDao> {
    }

    public static final class OrderItemEntity {
        private long orderId;
        private long productId;

        @JoinedBy("orderId=OrderDetailEntity.orderId, productId=OrderDetailEntity.productId")
        private List<OrderDetailEntity> details;

        public long getOrderId() {
            return orderId;
        }

        public void setOrderId(long orderId) {
            this.orderId = orderId;
        }

        public long getProductId() {
            return productId;
        }

        public void setProductId(long productId) {
            this.productId = productId;
        }

        public List<OrderDetailEntity> getDetails() {
            return details;
        }

        public void setDetails(List<OrderDetailEntity> details) {
            this.details = details;
        }
    }

    public static final class OrderDetailEntity {
        private long orderId;
        private long productId;
        private int qty;

        public long getOrderId() {
            return orderId;
        }

        public void setOrderId(long orderId) {
            this.orderId = orderId;
        }

        public long getProductId() {
            return productId;
        }

        public void setProductId(long productId) {
            this.productId = productId;
        }

        public int getQty() {
            return qty;
        }

        public void setQty(int qty) {
            this.qty = qty;
        }
    }

    @Test
    public void testJoinInfo_TwoColumnJoin() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(OrderItemDao.class, OrderItemEntity.class, "order_item", "details");
        assertNotNull(joinInfo);
        assertEquals("details", joinInfo.joinPropInfo.name);
    }

    @Test
    public void testGetSelectSqlPlan_TwoColumnJoin() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(OrderItemDao.class, OrderItemEntity.class, "order_item", "details");
        Tuple2<Function<Collection<String>, String>, ?> plan = joinInfo.selectSqlPlan(PSC);
        assertNotNull(plan);
        String sql = plan._1.apply(null);
        assertNotNull(sql);
    }

    @Test
    public void testGetBatchSelectSqlPlan_TwoColumnJoin() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(OrderItemDao.class, OrderItemEntity.class, "order_item", "details");
        Tuple2<BiFunction<Collection<String>, Integer, String>, ?> plan = joinInfo.batchSelectSqlPlan(PSC);
        assertNotNull(plan);
        String sql = plan._1.apply(null, 2);
        assertNotNull(sql);
    }

    @Test
    public void testJoinInfo_ManyToManyJoin() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_entity", "roles");

        assertNotNull(joinInfo);
        assertTrue(joinInfo.isManyToManyJoin());
        assertEquals("roles", joinInfo.joinPropInfo.name);
        assertEquals(RoleLookupEntity.class, joinInfo.referencedEntityClass);
    }

    @Test
    public void testGetBatchSelectSqlPlan_ManyToManyJoin() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_entity", "roles");
        Tuple2<BiFunction<Collection<String>, Integer, String>, ?> plan = joinInfo.batchSelectSqlPlan(PSC);

        assertNotNull(plan);

        String sql = plan._1.apply(List.of("roleId"), 2);

        assertNotNull(sql);
        assertTrue(sql.contains("JOIN"));
    }

    // Test deleteSqlPlan returns valid plan
    @Test
    public void testDeleteSqlPlan() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        Tuple3<String, String, ?> plan = joinInfo.deleteSqlPlan(PSC);
        assertNotNull(plan);
        assertNotNull(plan._1);
        assertTrue(plan._1.contains("DELETE"));
    }

    // Test deleteSqlPlan for many-to-many join
    @Test
    public void testGetDeleteSqlPlan_ManyToManyJoin() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_entity", "roles");
        Tuple3<String, String, ?> plan = joinInfo.deleteSqlPlan(PSC);
        assertNotNull(plan);
        assertNotNull(plan._1);
        assertTrue(joinInfo.isManyToManyJoin());
    }

    // Test batchDeleteSqlPlan returns valid plan
    @Test
    public void testBatchDeleteSqlPlan() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        Tuple3<IntFunction<String>, IntFunction<String>, ?> plan = joinInfo.batchDeleteSqlPlan(PSC);
        assertNotNull(plan);
        assertNotNull(plan._1.apply(3));
        assertTrue(plan._1.apply(3).contains("DELETE"));
    }

    @Test
    public void testBatchDeleteSqlPlanRejectsNonPositiveBatchSize() {
        final JoinInfo directJoin = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        final JoinInfo manyToManyJoin = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_entity", "roles");

        assertThrows(IllegalArgumentException.class, () -> directJoin.batchDeleteSqlPlan(PSC)._1.apply(0));
        assertThrows(IllegalArgumentException.class, () -> manyToManyJoin.batchDeleteSqlPlan(PSC)._1.apply(-1));
    }

    // Test that selectSqlPlan throws for unsupported (non-parameterized) SqlBuilder. Guard test: passes both
    // before and after the custom-dialect fix (these DSLs were rejected before and must stay rejected).
    @Test
    public void testGetSelectSqlPlan_UnsupportedBuilder() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        assertThrows(IllegalArgumentException.class, () -> joinInfo.selectSqlPlan(Dsl.NSC));
        assertThrows(IllegalArgumentException.class, () -> joinInfo.selectSqlPlan(null));
        // A dialect without a SQL policy renders raw SQL (inlined values), so it is rejected as well.
        assertThrows(IllegalArgumentException.class, () -> joinInfo.selectSqlPlan(Dsl.forDialect(PSC.sqlDialect().toBuilder().sqlPolicy(null).build())));
    }

    // Test that batchSelectSqlPlan throws for unsupported (non-parameterized) SqlBuilder
    @Test
    public void testGetBatchSelectSqlPlan_UnsupportedBuilder() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        assertThrows(IllegalArgumentException.class, () -> joinInfo.batchSelectSqlPlan(Dsl.NSC));
        assertThrows(IllegalArgumentException.class, () -> joinInfo.batchSelectSqlPlan(null));
    }

    // Regression: the plans existed only for the PSC/PAC/PLC Dsl instances (Dsl has identity equality), so
    // every loadJoinEntities/deleteJoinEntities of a DAO created with any other parameterized-SQL dialect
    // (a custom SqlDialect with productInfo, NO_CHANGE naming, ...) failed with "Not supported SQL builder DSL".
    @Test
    public void testPlansBuiltForNonPredefinedParameterizedDsl() {
        final JoinInfo directJoin = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        final JoinInfo manyToManyJoin = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_entity", "roles");
        final SqlDialect dialect = PSC.sqlDialect().toBuilder().productInfo(new SqlDialect.ProductInfo("Microsoft SQL Server", "16.0")).build();
        final Dsl dsl = Dsl.forDialect(dialect);
        final Dsl sameDialectDsl = Dsl.forDialect(dialect);

        assertNotSame(dsl, sameDialectDsl);

        for (final JoinInfo joinInfo : List.of(directJoin, manyToManyJoin)) {
            assertEquals(joinInfo.selectSqlPlan(PSC)._1.apply(null), joinInfo.selectSqlPlan(dsl)._1.apply(null));
            assertEquals(joinInfo.batchSelectSqlPlan(PSC)._1.apply(null, 3), joinInfo.batchSelectSqlPlan(dsl)._1.apply(null, 3));
            assertEquals(joinInfo.deleteSqlPlan(PSC)._1, joinInfo.deleteSqlPlan(dsl)._1);
            assertEquals(joinInfo.batchDeleteSqlPlan(PSC)._1.apply(3), joinInfo.batchDeleteSqlPlan(dsl)._1.apply(3));
            // An equal dialect reached through another Dsl instance reuses the plans built for the first one.
            assertSame(joinInfo.selectSqlPlan(dsl), joinInfo.selectSqlPlan(sameDialectDsl));
            assertSame(joinInfo.batchDeleteSqlPlan(dsl), joinInfo.batchDeleteSqlPlan(sameDialectDsl));
        }

        // NO_CHANGE naming renders property names as-is.
        assertTrue(directJoin.selectSqlPlan(Dsl.PSB)._1.apply(null).endsWith("WHERE userId = ?"), directJoin.selectSqlPlan(Dsl.PSB)._1.apply(null));
        // Many-to-many with NO_CHANGE naming: no "AS alias" column slots, so the middle/left SELECT token anchors and the
        // "?, ?, ?" sub-query splice must still produce valid SQL.
        assertEquals("SELECT roleId, name FROM RoleLookupEntity WHERE roleId IN (SELECT roleId FROM UserRoleLink WHERE userId = ?)",
                manyToManyJoin.selectSqlPlan(Dsl.PSB)._1.apply(null));
        assertEquals("SELECT RoleLookupEntity.roleId, RoleLookupEntity.name, join_links.userId FROM RoleLookupEntity INNER JOIN "
                + "(SELECT DISTINCT UserRoleLink.userId, UserRoleLink.roleId FROM UserRoleLink WHERE UserRoleLink.userId IN (?, ?))"
                + " join_links ON RoleLookupEntity.roleId = join_links.roleId", manyToManyJoin.batchSelectSqlPlan(Dsl.PSB)._1.apply(null, 2));
        assertEquals("DELETE FROM RoleLookupEntity WHERE roleId IN (SELECT roleId FROM UserRoleLink WHERE userId IN (?, ?))",
                manyToManyJoin.batchDeleteSqlPlan(Dsl.PSB)._1.apply(2));
    }

    // Concurrent first use of a non-predefined DSL must build its plans once and never expose a partially built plan
    // set: every thread (each with its own Dsl instance of the same dialect) gets the same complete plans.
    @Test
    public void testPlansForNonPredefinedDsl_ConcurrentFirstUse() throws Exception {
        final SqlDialect dialect = PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("H2", "2.5")).build();
        final int threadCount = 8;
        final ExecutorService executor = Executors.newFixedThreadPool(threadCount);

        try {
            for (int round = 0; round < 20; round++) {
                final JoinInfo joinInfo = new JoinInfo(UserRoleUserEntity.class, "user_role_user_entity", "roles", true);
                final CountDownLatch start = new CountDownLatch(1);
                final List<Future<Object[]>> futures = new ArrayList<>(threadCount);

                for (int i = 0; i < threadCount; i++) {
                    final Dsl dsl = Dsl.forDialect(dialect);

                    futures.add(executor.submit(() -> {
                        start.await();
                        return new Object[] { joinInfo.selectSqlPlan(dsl), joinInfo.batchSelectSqlPlan(dsl), joinInfo.deleteSqlPlan(dsl),
                                joinInfo.batchDeleteSqlPlan(dsl) };
                    }));
                }

                start.countDown();

                final Object[] first = futures.get(0).get();

                for (final Future<Object[]> future : futures) {
                    final Object[] plans = future.get();

                    for (int j = 0; j < plans.length; j++) {
                        assertNotNull(plans[j]);
                        assertSame(first[j], plans[j]);
                    }
                }
            }
        } finally {
            executor.shutdownNow();
        }
    }

    // Test setJoinPropEntities populates join properties
    @Test
    public void testSetJoinPropEntities() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        UserEntity user1 = new UserEntity();
        user1.setUserId(1L);
        UserEntity user2 = new UserEntity();
        user2.setUserId(2L);
        OrderEntity o1 = new OrderEntity();
        o1.setUserId(1L);
        OrderEntity o2 = new OrderEntity();
        o2.setUserId(2L);

        joinInfo.setJoinPropEntities(Arrays.asList(user1, user2), Arrays.asList(o1, o2));

        assertNotNull(user1.getOrders());
        assertEquals(1, user1.getOrders().size());
        assertEquals(o1, user1.getOrders().get(0));
        assertNotNull(user2.getOrders());
        assertEquals(1, user2.getOrders().size());
    }

    // A source entity with NO matching join rows must receive a fresh MUTABLE empty collection,
    // not the shared immutable N.emptyList() singleton (matched entities get a mutable ArrayList).
    @Test
    public void testSetJoinPropEntities_NoMatch_AssignsMutableEmptyList() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        final UserEntity matched = new UserEntity();
        matched.setUserId(1L);
        final UserEntity unmatched = new UserEntity();
        unmatched.setUserId(2L);
        final OrderEntity order = new OrderEntity();
        order.setUserId(1L);

        joinInfo.setJoinPropEntities(Arrays.asList(matched, unmatched), Arrays.asList(order));

        assertNotNull(unmatched.getOrders());
        assertTrue(unmatched.getOrders().isEmpty());

        final OrderEntity lateOrder = new OrderEntity();
        lateOrder.setUserId(2L);
        unmatched.getOrders().add(lateOrder); // must not throw UnsupportedOperationException
        assertEquals(1, unmatched.getOrders().size());
    }

    @Test
    public void testSetJoinPropEntities_EqualSourceKeys_GetSeparateCollections() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        final UserEntity user1 = new UserEntity();
        user1.setUserId(1L);
        final UserEntity user2 = new UserEntity();
        user2.setUserId(1L);
        final OrderEntity order = new OrderEntity();
        order.setUserId(1L);

        joinInfo.setJoinPropEntities(Arrays.asList(user1, user2), Arrays.asList(order));

        assertEquals(List.of(order), user1.getOrders());
        assertEquals(List.of(order), user2.getOrders());
        assertNotSame(user1.getOrders(), user2.getOrders());

        user1.getOrders().clear();
        assertEquals(List.of(order), user2.getOrders());

        final List<Object> group = new ArrayList<>(List.of(order));
        final UserEntity user3 = new UserEntity();
        user3.setUserId(1L);
        final UserEntity user4 = new UserEntity();
        user4.setUserId(1L);

        joinInfo.setJoinPropEntities(Arrays.asList(user3, user4), Map.of(1L, group));

        assertSame(group, user3.getOrders());
        assertNotSame(group, user4.getOrders());
        assertEquals(List.of(order), user4.getOrders());
    }

    // Test isManyToManyJoin is false for direct join
    @Test
    public void testIsManyToManyJoin_False() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        assertFalse(joinInfo.isManyToManyJoin());
    }

    // Test constructor throws for non-existent property name
    @Test
    public void testConstructor_PropertyNotFound() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(UserEntity.class, "user_entity", "nonExistentProperty", false));
    }

    // Test constructor throws for property not annotated with @JoinedBy
    @Test
    public void testConstructor_PropertyNotAnnotatedWithJoinedBy() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(OrderEntity.class, "order_entity", "userId", false));
    }

    // Test constructor throws for property with @Column and @JoinedBy
    @Test
    public void testConstructor_PropertyWithColumnAnnotation() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(InvalidColumnJoinEntity.class, "invalid", "orders", false));
    }

    // Test constructor throws for join property with non-bean referenced type
    @Test
    public void testConstructor_NonBeanReferencedType() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(NonBeanJoinEntity.class, "non_bean", "tag", false));
    }

    // Test constructor throws for many-to-many with wrong number of join column pairs
    @Test
    public void testConstructor_ManyToManyJoin_WrongPairCount() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(InvalidManyToManyEntity.class, "invalid_m2m", "items", false));
    }

    @Test
    public void testPropertyLookupValidatesArgumentsInSignatureOrder() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JoinInfo.getPropJoinInfo(null, null, null, null)).getMessage().contains("daoClass"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JoinInfo.getPropJoinInfo(UserDao.class, null, null, null)).getMessage()
                .contains("entityClass"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, null, null)).getMessage()
                .contains("tableName"));
    }

    @Test
    public void testConstructorRejectsMalformedJoinSeparators() {
        for (final String property : List.of("separatorOnly", "missingSource", "missingReference", "repeatedEquals", "emptyPair", "blank")) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> new JoinInfo(MalformedJoinEntity.class, "malformed", property, false), property);
            assertTrue(failure.getMessage().contains("@JoinedBy"), property);
            assertTrue(failure.getMessage().contains(property), property);
        }
    }

    public static final class MalformedJoinEntity {
        private long userId;
        @JoinedBy("=")
        private List<OrderEntity> separatorOnly;
        @JoinedBy("=userId")
        private List<OrderEntity> missingSource;
        @JoinedBy("userId=")
        private List<OrderEntity> missingReference;
        @JoinedBy("userId==userId")
        private List<OrderEntity> repeatedEquals;
        @JoinedBy("userId,,userId")
        private List<OrderEntity> emptyPair;
        @JoinedBy("   ")
        private List<OrderEntity> blank;

        public long getUserId() {
            return userId;
        }

        public void setUserId(final long userId) {
            this.userId = userId;
        }

        public List<OrderEntity> getSeparatorOnly() {
            return separatorOnly;
        }

        public void setSeparatorOnly(final List<OrderEntity> separatorOnly) {
            this.separatorOnly = separatorOnly;
        }

        public List<OrderEntity> getMissingSource() {
            return missingSource;
        }

        public void setMissingSource(final List<OrderEntity> missingSource) {
            this.missingSource = missingSource;
        }

        public List<OrderEntity> getMissingReference() {
            return missingReference;
        }

        public void setMissingReference(final List<OrderEntity> missingReference) {
            this.missingReference = missingReference;
        }

        public List<OrderEntity> getRepeatedEquals() {
            return repeatedEquals;
        }

        public void setRepeatedEquals(final List<OrderEntity> repeatedEquals) {
            this.repeatedEquals = repeatedEquals;
        }

        public List<OrderEntity> getEmptyPair() {
            return emptyPair;
        }

        public void setEmptyPair(final List<OrderEntity> emptyPair) {
            this.emptyPair = emptyPair;
        }

        public List<OrderEntity> getBlank() {
            return blank;
        }

        public void setBlank(final List<OrderEntity> blank) {
            this.blank = blank;
        }
    }

    // Entity with @Column + @JoinedBy (invalid combination)
    public static final class InvalidColumnJoinEntity {
        private long id;
        @Column("orders_col")
        @JoinedBy("id=OrderEntity.id")
        private List<OrderEntity> orders;

        public long getId() {
            return id;
        }

        public void setId(long id) {
            this.id = id;
        }

        public List<OrderEntity> getOrders() {
            return orders;
        }

        public void setOrders(List<OrderEntity> orders) {
            this.orders = orders;
        }
    }

    // Entity with @JoinedBy pointing to a non-bean type (String)
    public static final class NonBeanJoinEntity {
        private long id;
        @JoinedBy("id=String.id")
        private String tag;

        public long getId() {
            return id;
        }

        public void setId(long id) {
            this.id = id;
        }

        public String getTag() {
            return tag;
        }

        public void setTag(String tag) {
            this.tag = tag;
        }
    }

    // Entity with many-to-many @JoinedBy that has wrong number of pairs (3 pairs)
    public static final class InvalidManyToManyEntity {
        private long id;
        @JoinedBy("id = Link.id, Link.itemId = OrderEntity.id, Link.otherId = OrderEntity.otherId")
        private List<OrderEntity> items;

        public long getId() {
            return id;
        }

        public void setId(long id) {
            this.id = id;
        }

        public List<OrderEntity> getItems() {
            return items;
        }

        public void setItems(List<OrderEntity> items) {
            this.items = items;
        }
    }

    // Entity with @JoinedBy("") - empty value - triggers L241-243
    public static final class EmptyJoinedByEntity {
        private long id;
        @JoinedBy("")
        private List<OrderEntity> orders;

        public long getId() {
            return id;
        }

        public void setId(long id) {
            this.id = id;
        }

        public List<OrderEntity> getOrders() {
            return orders;
        }

        public void setOrders(List<OrderEntity> orders) {
            this.orders = orders;
        }
    }

    // Direct join with '=' appearing more than once in a pair (L509-511)
    public static final class MultiEqJoinEntity {
        private long userId;
        @JoinedBy("userId = OrderEntity.id = extra")
        private List<OrderEntity> orders;

        public long getUserId() {
            return userId;
        }

        public void setUserId(long userId) {
            this.userId = userId;
        }

        public List<OrderEntity> getOrders() {
            return orders;
        }

        public void setOrders(List<OrderEntity> orders) {
            this.orders = orders;
        }
    }

    // Direct join with non-existent source property (L514-517)
    public static final class NoSrcPropJoinEntity {
        private long userId;
        @JoinedBy("nonExistentSrcProp = userId")
        private List<OrderEntity> orders;

        public long getUserId() {
            return userId;
        }

        public void setUserId(long userId) {
            this.userId = userId;
        }

        public List<OrderEntity> getOrders() {
            return orders;
        }

        public void setOrders(List<OrderEntity> orders) {
            this.orders = orders;
        }
    }

    // Direct join with non-existent referenced property (L520-524)
    public static final class NoRefPropJoinEntity {
        private long userId;
        @JoinedBy("userId = nonExistentRefProp")
        private List<OrderEntity> orders;

        public long getUserId() {
            return userId;
        }

        public void setUserId(long userId) {
            this.userId = userId;
        }

        public List<OrderEntity> getOrders() {
            return orders;
        }

        public void setOrders(List<OrderEntity> orders) {
            this.orders = orders;
        }
    }

    // Referenced entity with a String id to cause type mismatch (L527-530)
    public static final class StringIdEntity {
        private String id;
        private long userId;

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public long getUserId() {
            return userId;
        }

        public void setUserId(long userId) {
            this.userId = userId;
        }
    }

    // Direct join where source type (long) != referenced type (String) → type mismatch (L527-530)
    public static final class TypeMismatchJoinEntity {
        private long userId;
        @JoinedBy("userId = id")
        private List<StringIdEntity> items;

        public long getUserId() {
            return userId;
        }

        public void setUserId(long userId) {
            this.userId = userId;
        }

        public List<StringIdEntity> getItems() {
            return items;
        }

        public void setItems(List<StringIdEntity> items) {
            this.items = items;
        }
    }

    // Entity with single (non-collection) join property (L993)
    public static final class SingleJoinEntity {
        private long userId;
        @JoinedBy("userId")
        private OrderEntity order;

        public long getUserId() {
            return userId;
        }

        public void setUserId(long userId) {
            this.userId = userId;
        }

        public OrderEntity getOrder() {
            return order;
        }

        public void setOrder(OrderEntity order) {
            this.order = order;
        }
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface SingleJoinDao extends Dao<SingleJoinEntity, SingleJoinDao> {
    }

    // Test constructor with empty @JoinedBy value throws
    @Test
    public void testConstructor_EmptyJoinedByValue() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(EmptyJoinedByEntity.class, "empty_joined_by_entity", "orders", false));
    }

    // Test constructor throws when direct join pair contains more than one '='
    @Test
    public void testConstructor_MultiEqInJoinPair() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(MultiEqJoinEntity.class, "multi_eq_join_entity", "orders", false));
    }

    // Test constructor throws when source property name does not exist
    @Test
    public void testConstructor_DirectJoin_NoSrcProp() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(NoSrcPropJoinEntity.class, "no_src_prop_join_entity", "orders", false));
    }

    // Test constructor throws when referenced property name does not exist
    @Test
    public void testConstructor_DirectJoin_NoRefProp() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(NoRefPropJoinEntity.class, "no_ref_prop_join_entity", "orders", false));
    }

    // Test constructor throws when source and referenced property types do not match
    @Test
    public void testConstructor_DirectJoin_TypeMismatch() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(TypeMismatchJoinEntity.class, "type_mismatch_join_entity", "items", false));
    }

    // Test setJoinPropEntities populates a single (non-collection) join property (L993)
    @Test
    public void testSetJoinPropEntities_SingleEntityProp() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(SingleJoinDao.class, SingleJoinEntity.class, "single_join_entity", "order");
        final SingleJoinEntity parent = new SingleJoinEntity();
        parent.setUserId(10L);
        final OrderEntity child = new OrderEntity();
        child.setUserId(10L);

        joinInfo.setJoinPropEntities(List.of(parent), List.of(child));

        assertEquals(child, parent.getOrder());
    }

    @Test
    public void testSetJoinPropEntities_ExplicitEmptyGroupClearsSingleEntityProp() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(SingleJoinDao.class, SingleJoinEntity.class, "single_join_entity_empty", "order");
        final SingleJoinEntity parent = new SingleJoinEntity();
        parent.setUserId(10L);
        parent.setOrder(new OrderEntity());
        final Map<Object, List<Object>> grouped = new java.util.HashMap<>();
        grouped.put(10L, List.of());

        joinInfo.setJoinPropEntities(List.of(parent), grouped);

        assertNull(parent.getOrder());
    }

    // M2M: first pair has no '=' separator → L268-271
    @Test
    public void testConstructor_ManyToManyJoin_NoEqInFirstPair() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(M2MNoEqSeparatorEntity.class, "m2m_no_eq", "roles", false));
    }

    @Test
    public void testConstructor_ManyToManyJoin_MultiEqInFirstPair() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(M2MMultiEqInFirstPairEntity.class, "m2m_multi_eq_first", "roles", false));
    }

    @Test
    public void testConstructor_ManyToManyJoin_MultiEqInSecondPair() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(M2MMultiEqInSecondPairEntity.class, "m2m_multi_eq_second", "roles", false));
    }

    // M2M: source property name not found in entity class → L274-277
    @Test
    public void testConstructor_ManyToManyJoin_NoSrcProp() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(M2MNoSrcPropEntity.class, "m2m_no_src", "roles", false));
    }

    // M2M: referenced property name not found in referenced entity class → L280-283
    @Test
    public void testConstructor_ManyToManyJoin_NoRefProp() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(M2MNoRefPropEntity.class, "m2m_no_ref", "roles", false));
    }

    // M2M: left[1] has no dot notation (no middle entity prefix) → L288-290
    @Test
    public void testConstructor_ManyToManyJoin_NoDotInMiddleRef() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(M2MNoDotInMiddleEntity.class, "m2m_no_dot", "roles", false));
    }

    // M2M: right[0] prefix does not match left[1] prefix → L295-298
    @Test
    public void testConstructor_ManyToManyJoin_WrongMiddleEntityPrefix() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(M2MWrongMiddleEntityEntity.class, "m2m_wrong_prefix", "roles", false));
    }

    // M2M: intermediate entity class does not exist on classpath → L307-309
    @Test
    public void testConstructor_ManyToManyJoin_MiddleClassNotFound() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(M2MClassNotFoundEntity.class, "m2m_class_not_found", "roles", false));
    }

    // M2M: left middle property not found in intermediate entity → L324-326
    @Test
    public void testConstructor_ManyToManyJoin_LeftMiddlePropNotFound() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(M2MLeftMiddlePropNotFoundEntity.class, "m2m_left_prop", "roles", false));
    }

    // M2M: right middle property not found in intermediate entity → L329-331
    @Test
    public void testConstructor_ManyToManyJoin_RightMiddlePropNotFound() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(M2MRightMiddlePropNotFoundEntity.class, "m2m_right_prop", "roles", false));
    }

    // M2M: source prop type (long) does not match middle entity left prop type (String) → L335-340
    @Test
    public void testConstructor_ManyToManyJoin_TypeMismatch() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(M2MTypeMismatchEntity.class, "m2m_type_mismatch", "roles", false));
    }

    // M2M selectSqlPlan with selectPropNames not containing the referenced prop (L381-386)
    @Test
    public void testGetSelectSqlPlan_ManyToMany_WithColumnsMissingRefProp() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_entity", "roles");
        Tuple2<Function<Collection<String>, String>, ?> plan = joinInfo.selectSqlPlan(PSC);
        // Pass column names that do NOT include the referenced prop (roleId)
        String sql = plan._1.apply(List.of("name"));
        assertNotNull(sql);
        assertTrue(sql.contains("SELECT"));
    }

    // M2M selectSqlPlan with selectPropNames containing the referenced prop (L388)
    @Test
    public void testGetSelectSqlPlan_ManyToMany_WithColumnsIncludingRefProp() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_entity", "roles");
        Tuple2<Function<Collection<String>, String>, ?> plan = joinInfo.selectSqlPlan(PSC);
        // Pass column names that include roleId (the referenced prop)
        String sql = plan._1.apply(List.of("roleId", "name"));
        assertNotNull(sql);
        assertTrue(sql.contains("SELECT"));
    }

    // A many-to-many @JoinedBy spelling that the property lookup accepts (here upper case) must render the same columns
    // as the canonical property names, as the direct-join plans do.
    @Test
    public void testManyToManyPlans_NonCanonicalPropertySpellingRendersCanonicalColumns() {
        final JoinInfo canonical = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_entity", "roles");
        final JoinInfo upperCase = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UpperCaseJoinedByUserEntity.class, "upper_case_joined_by_user_entity",
                "roles");

        assertTrue(upperCase.isManyToManyJoin());

        for (final Dsl dsl : List.of(PSC, Dsl.PAC, Dsl.PLC)) {
            assertEquals(canonical.selectSqlPlan(dsl)._1.apply(null), upperCase.selectSqlPlan(dsl)._1.apply(null));
            assertEquals(canonical.selectSqlPlan(dsl)._1.apply(List.of("name")), upperCase.selectSqlPlan(dsl)._1.apply(List.of("name")));
            assertEquals(canonical.batchSelectSqlPlan(dsl)._1.apply(null, 2), upperCase.batchSelectSqlPlan(dsl)._1.apply(null, 2));
            assertEquals(canonical.batchSelectSqlPlan(dsl)._1.apply(List.of("name"), 2), upperCase.batchSelectSqlPlan(dsl)._1.apply(List.of("name"), 2));
            assertEquals(canonical.deleteSqlPlan(dsl)._1, upperCase.deleteSqlPlan(dsl)._1);
            assertEquals(canonical.batchDeleteSqlPlan(dsl)._1.apply(2), upperCase.batchDeleteSqlPlan(dsl)._1.apply(2));
        }
    }

    // deleteSqlPlan throws on unsupported SqlBuilder (L845)
    @Test
    public void testGetDeleteSqlPlan_UnsupportedBuilder() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        assertThrows(IllegalArgumentException.class, () -> joinInfo.deleteSqlPlan(Dsl.NSC));
        assertThrows(IllegalArgumentException.class, () -> joinInfo.deleteSqlPlan(null));
    }

    // batchDeleteSqlPlan throws on unsupported SqlBuilder (L894)
    @Test
    public void testGetBatchDeleteSqlPlan_UnsupportedBuilder() {
        JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity", "orders");
        assertThrows(IllegalArgumentException.class, () -> joinInfo.batchDeleteSqlPlan(Dsl.NSC));
        assertThrows(IllegalArgumentException.class, () -> joinInfo.batchDeleteSqlPlan(null));
    }

    // getJoinPropValue throws when join value is null/default and allowNullOrDefaultJoinKeys=false (L1026-1028)
    interface UserStrictDao extends Dao<UserEntity, UserStrictDao> {
    }

    @Test
    public void testParamSetter_NullJoinValue_NotAllowed_Throws() {
        // UserStrictDao has no @DaoConfig allowNullOrDefaultJoinKeys -> defaults to false.
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserStrictDao.class, UserEntity.class, "user_entity_strict", "orders");
        final Tuple2<?, com.landawn.abacus.jdbc.Jdbc.BiParametersSetter<java.sql.PreparedStatement, Object>> plan = joinInfo.selectSqlPlan(PSC);
        final java.sql.PreparedStatement stmt = org.mockito.Mockito.mock(java.sql.PreparedStatement.class);
        final UserEntity entity = new UserEntity();
        entity.setUserId(0L); // 0 is the default for long → triggers the "not allowed" path

        assertThrows(IllegalArgumentException.class, () -> plan._2.accept(stmt, entity));
    }

    // setJoinPropEntities for a non-List collection prop (Set) (L978-981)
    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface SetUserDao extends Dao<SetUserEntity, SetUserDao> {
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = false)
    interface AllowFalseDao extends Dao<UserEntity, AllowFalseDao> {
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface CollectionUserDao extends Dao<CollectionUserEntity, CollectionUserDao> {
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface ConcreteListUserDao extends Dao<ConcreteListUserEntity, ConcreteListUserDao> {
    }

    public static final class OrderList<E> extends java.util.ArrayList<E> {
        private static final long serialVersionUID = 1L;
    }

    public static final class ConcreteListUserEntity {
        private long userId;

        @JoinedBy("userId")
        private OrderList<OrderEntity> orders;

        public long getUserId() {
            return userId;
        }

        public void setUserId(final long userId) {
            this.userId = userId;
        }

        public OrderList<OrderEntity> getOrders() {
            return orders;
        }

        public void setOrders(final OrderList<OrderEntity> orders) {
            this.orders = orders;
        }
    }

    public static final class CollectionUserEntity {
        private long userId;
        @JoinedBy("userId")
        private Collection<OrderEntity> orders;

        public long getUserId() {
            return userId;
        }

        public void setUserId(long userId) {
            this.userId = userId;
        }

        public Collection<OrderEntity> getOrders() {
            return orders;
        }

        public void setOrders(Collection<OrderEntity> orders) {
            this.orders = orders;
        }
    }

    public static final class SetUserEntity {
        private long userId;
        @JoinedBy("userId")
        private java.util.Set<OrderEntity> orders;

        public long getUserId() {
            return userId;
        }

        public void setUserId(long userId) {
            this.userId = userId;
        }

        public java.util.Set<OrderEntity> getOrders() {
            return orders;
        }

        public void setOrders(java.util.Set<OrderEntity> orders) {
            this.orders = orders;
        }
    }

    @Test
    public void testSetJoinPropEntities_SetCollection() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(SetUserDao.class, SetUserEntity.class, "set_user_entity", "orders");
        final SetUserEntity user = new SetUserEntity();
        user.setUserId(1L);
        final OrderEntity o = new OrderEntity();
        o.setUserId(1L);

        joinInfo.setJoinPropEntities(List.of(user), List.of(o));

        assertNotNull(user.getOrders());
        assertEquals(1, user.getOrders().size());
    }

    @Test
    public void testSetJoinPropEntities_ConcreteListTypeReceivesCompatibleCollection() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(ConcreteListUserDao.class, ConcreteListUserEntity.class, "concrete_list_user_entity", "orders");
        final ConcreteListUserEntity user = new ConcreteListUserEntity();
        user.setUserId(1L);
        final OrderEntity order = new OrderEntity();
        order.setUserId(1L);

        joinInfo.setJoinPropEntities(List.of(user), List.of(order));

        assertNotNull(user.getOrders());
        assertEquals(OrderList.class, user.getOrders().getClass());
        assertEquals(List.of(order), user.getOrders());
    }

    // setJoinPropEntities for Map property (L988-991)
    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface MapUserDao extends Dao<MapUserEntity, MapUserDao> {
    }

    public static final class MapUserEntity {
        private long userId;
        @JoinedBy("userId")
        private java.util.Map<Object, OrderEntity> orderByKey;

        public long getUserId() {
            return userId;
        }

        public void setUserId(long userId) {
            this.userId = userId;
        }

        public java.util.Map<Object, OrderEntity> getOrderByKey() {
            return orderByKey;
        }

        public void setOrderByKey(java.util.Map<Object, OrderEntity> orderByKey) {
            this.orderByKey = orderByKey;
        }
    }

    @Test
    public void testSetJoinPropEntities_MapProperty() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(MapUserDao.class, MapUserEntity.class, "map_user_entity", "orderByKey");
        final MapUserEntity user = new MapUserEntity();
        user.setUserId(1L);
        final OrderEntity o = new OrderEntity();
        o.setUserId(1L);

        joinInfo.setJoinPropEntities(List.of(user), List.of(o));

        assertNotNull(user.getOrderByKey());
        assertEquals(1, user.getOrderByKey().size());
    }

    @Test
    public void testSetJoinPropEntities_ExplicitEmptyGroupAssignsEmptyMap() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(MapUserDao.class, MapUserEntity.class, "map_user_entity_empty", "orderByKey");
        final MapUserEntity user = new MapUserEntity();
        user.setUserId(1L);
        user.setOrderByKey(Map.of("old", new OrderEntity()));
        final Map<Object, List<Object>> grouped = new java.util.HashMap<>();
        grouped.put(1L, List.of());

        joinInfo.setJoinPropEntities(List.of(user), grouped);

        assertNotNull(user.getOrderByKey());
        assertTrue(user.getOrderByKey().isEmpty());
    }

    // setJoinPropEntities for Map prop with multiple matched entities (L984-985)
    @Test
    public void testSetJoinPropEntities_MapProperty_MultipleMatches_Throws() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(MapUserDao.class, MapUserEntity.class, "map_user_entity_multi", "orderByKey");
        final MapUserEntity user = new MapUserEntity();
        user.setUserId(2L);
        final OrderEntity o1 = new OrderEntity();
        o1.setUserId(2L);
        final OrderEntity o2 = new OrderEntity();
        o2.setUserId(2L);

        assertThrows(IllegalArgumentException.class, () -> joinInfo.setJoinPropEntities(List.of(user), List.of(o1, o2)));
    }

    // 2-column composite join — exercise the BiParametersSetter & batch setter for srcPropInfos.length == 2
    @Test
    public void testParamSetter_TwoColumnJoin_ExecutesLambda() throws java.sql.SQLException {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(OrderItemDao.class, OrderItemEntity.class, "order_item_2col", "details");
        final java.sql.PreparedStatement stmt = org.mockito.Mockito.mock(java.sql.PreparedStatement.class);
        final OrderItemEntity entity = new OrderItemEntity();
        entity.setOrderId(10L);
        entity.setProductId(20L);

        final Tuple2<?, com.landawn.abacus.jdbc.Jdbc.BiParametersSetter<java.sql.PreparedStatement, Object>> plan = joinInfo.selectSqlPlan(PSC);
        plan._2.accept(stmt, entity);

        // Two parameter slots should have been set.
        org.mockito.Mockito.verify(stmt).setLong(1, 10L);
        org.mockito.Mockito.verify(stmt).setLong(2, 20L);
    }

    @Test
    public void testBatchParamSetter_TwoColumnJoin_ExecutesLambda() throws java.sql.SQLException {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(OrderItemDao.class, OrderItemEntity.class, "order_item_2col_batch", "details");
        final java.sql.PreparedStatement stmt = org.mockito.Mockito.mock(java.sql.PreparedStatement.class);
        final OrderItemEntity e1 = new OrderItemEntity();
        e1.setOrderId(1L);
        e1.setProductId(2L);
        final OrderItemEntity e2 = new OrderItemEntity();
        e2.setOrderId(3L);
        e2.setProductId(4L);

        final Tuple2<?, com.landawn.abacus.jdbc.Jdbc.BiParametersSetter<java.sql.PreparedStatement, Collection<?>>> batchPlan = joinInfo
                .batchSelectSqlPlan(PSC);
        batchPlan._2.accept(stmt, List.of(e1, e2));

        org.mockito.Mockito.verify(stmt).setLong(1, 1L);
        org.mockito.Mockito.verify(stmt).setLong(2, 2L);
        org.mockito.Mockito.verify(stmt).setLong(3, 3L);
        org.mockito.Mockito.verify(stmt).setLong(4, 4L);
    }

    // Delete param setter for a 2-column composite join.
    @Test
    public void testDeleteParamSetter_TwoColumnJoin() throws java.sql.SQLException {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(OrderItemDao.class, OrderItemEntity.class, "order_item_delete_2", "details");
        final java.sql.PreparedStatement stmt = org.mockito.Mockito.mock(java.sql.PreparedStatement.class);
        final OrderItemEntity entity = new OrderItemEntity();
        entity.setOrderId(7L);
        entity.setProductId(8L);

        final Tuple3<String, ?, com.landawn.abacus.jdbc.Jdbc.BiParametersSetter<java.sql.PreparedStatement, Object>> plan = joinInfo.deleteSqlPlan(PSC);
        plan._3.accept(stmt, entity);

        org.mockito.Mockito.verify(stmt).setLong(1, 7L);
        org.mockito.Mockito.verify(stmt).setLong(2, 8L);
    }

    // 3-column composite key — exercises srcPropInfos.length == 3 branch (L671-683)
    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface ThreeColParentDao extends Dao<ThreeColParent, ThreeColParentDao> {
    }

    public static final class ThreeColParent {
        private long a;
        private long b;
        private long c;

        @JoinedBy("a=ThreeColChild.a, b=ThreeColChild.b, c=ThreeColChild.c")
        private List<ThreeColChild> children;

        public long getA() {
            return a;
        }

        public void setA(long a) {
            this.a = a;
        }

        public long getB() {
            return b;
        }

        public void setB(long b) {
            this.b = b;
        }

        public long getC() {
            return c;
        }

        public void setC(long c) {
            this.c = c;
        }

        public List<ThreeColChild> getChildren() {
            return children;
        }

        public void setChildren(List<ThreeColChild> children) {
            this.children = children;
        }
    }

    public static final class ThreeColChild {
        private long a;
        private long b;
        private long c;

        public long getA() {
            return a;
        }

        public void setA(long a) {
            this.a = a;
        }

        public long getB() {
            return b;
        }

        public void setB(long b) {
            this.b = b;
        }

        public long getC() {
            return c;
        }

        public void setC(long c) {
            this.c = c;
        }
    }

    @Test
    public void testThreeColumnJoin_KeyExtractor() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(ThreeColParentDao.class, ThreeColParent.class, "three_col_parent", "children");
        final ThreeColParent p = new ThreeColParent();
        p.setA(1L);
        p.setB(2L);
        p.setC(3L);
        final ThreeColChild c = new ThreeColChild();
        c.setA(1L);
        c.setB(2L);
        c.setC(3L);

        joinInfo.setJoinPropEntities(List.of(p), List.of(c));

        assertNotNull(p.getChildren());
        assertEquals(1, p.getChildren().size());
    }

    // 4-column composite key — exercises srcPropInfos.length > 3 branch (L685-702)
    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface FourColParentDao extends Dao<FourColParent, FourColParentDao> {
    }

    public static final class FourColParent {
        private long a;
        private long b;
        private long c;
        private long d;

        @JoinedBy("a=FourColChild.a, b=FourColChild.b, c=FourColChild.c, d=FourColChild.d")
        private List<FourColChild> children;

        public long getA() {
            return a;
        }

        public void setA(long a) {
            this.a = a;
        }

        public long getB() {
            return b;
        }

        public void setB(long b) {
            this.b = b;
        }

        public long getC() {
            return c;
        }

        public void setC(long c) {
            this.c = c;
        }

        public long getD() {
            return d;
        }

        public void setD(long d) {
            this.d = d;
        }

        public List<FourColChild> getChildren() {
            return children;
        }

        public void setChildren(List<FourColChild> children) {
            this.children = children;
        }
    }

    public static final class FourColChild {
        private long a;
        private long b;
        private long c;
        private long d;

        public long getA() {
            return a;
        }

        public void setA(long a) {
            this.a = a;
        }

        public long getB() {
            return b;
        }

        public void setB(long b) {
            this.b = b;
        }

        public long getC() {
            return c;
        }

        public void setC(long c) {
            this.c = c;
        }

        public long getD() {
            return d;
        }

        public void setD(long d) {
            this.d = d;
        }
    }

    @Test
    public void testFourColumnJoin_KeyExtractor() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(FourColParentDao.class, FourColParent.class, "four_col_parent", "children");
        final FourColParent p = new FourColParent();
        p.setA(1L);
        p.setB(2L);
        p.setC(3L);
        p.setD(4L);
        final FourColChild c = new FourColChild();
        c.setA(1L);
        c.setB(2L);
        c.setC(3L);
        c.setD(4L);

        joinInfo.setJoinPropEntities(List.of(p), List.of(c));

        assertNotNull(p.getChildren());
        assertEquals(1, p.getChildren().size());
    }

    @Test
    public void testFourColumnJoin_BatchParamSetter() throws java.sql.SQLException {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(FourColParentDao.class, FourColParent.class, "four_col_parent_batch", "children");
        final java.sql.PreparedStatement stmt = org.mockito.Mockito.mock(java.sql.PreparedStatement.class);
        final FourColParent p = new FourColParent();
        p.setA(10L);
        p.setB(20L);
        p.setC(30L);
        p.setD(40L);

        // Param setter for >2-column branch (L562-570).
        final Tuple2<?, com.landawn.abacus.jdbc.Jdbc.BiParametersSetter<java.sql.PreparedStatement, Collection<?>>> plan = joinInfo.batchSelectSqlPlan(PSC);
        plan._2.accept(stmt, List.of(p));

        org.mockito.Mockito.verify(stmt).setLong(1, 10L);
        org.mockito.Mockito.verify(stmt).setLong(2, 20L);
        org.mockito.Mockito.verify(stmt).setLong(3, 30L);
        org.mockito.Mockito.verify(stmt).setLong(4, 40L);
    }

    // 2-column join key extractors via setJoinPropEntities (L652-653)
    @Test
    public void testTwoColumnJoin_SetJoinPropEntities() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(OrderItemDao.class, OrderItemEntity.class, "order_item_2col_set", "details");
        final OrderItemEntity item = new OrderItemEntity();
        item.setOrderId(10L);
        item.setProductId(20L);
        final OrderDetailEntity detail = new OrderDetailEntity();
        detail.setOrderId(10L);
        detail.setProductId(20L);
        detail.setQty(5);

        joinInfo.setJoinPropEntities(List.of(item), List.of(detail));

        assertNotNull(item.getDetails());
        assertEquals(1, item.getDetails().size());
    }

    // m2m single param setter (L333-334)
    @Test
    public void testParamSetter_ManyToMany_ExecutesLambda() throws java.sql.SQLException {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_m2m_param", "roles");
        final java.sql.PreparedStatement stmt = org.mockito.Mockito.mock(java.sql.PreparedStatement.class);
        final UserRoleUserEntity entity = new UserRoleUserEntity();
        entity.setUserId(42L);

        final Tuple2<?, com.landawn.abacus.jdbc.Jdbc.BiParametersSetter<java.sql.PreparedStatement, Object>> plan = joinInfo.selectSqlPlan(PSC);
        plan._2.accept(stmt, entity);

        org.mockito.Mockito.verify(stmt).setLong(1, 42L);
    }

    // m2m batch param setter (L337-342)
    @Test
    public void testBatchParamSetter_ManyToMany_ExecutesLambda() throws java.sql.SQLException {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_m2m_batch", "roles");
        final java.sql.PreparedStatement stmt = org.mockito.Mockito.mock(java.sql.PreparedStatement.class);
        final UserRoleUserEntity e1 = new UserRoleUserEntity();
        e1.setUserId(1L);
        final UserRoleUserEntity e2 = new UserRoleUserEntity();
        e2.setUserId(2L);

        final Tuple2<?, com.landawn.abacus.jdbc.Jdbc.BiParametersSetter<java.sql.PreparedStatement, Collection<?>>> plan = joinInfo.batchSelectSqlPlan(PSC);
        plan._2.accept(stmt, List.of(e1, e2));

        org.mockito.Mockito.verify(stmt).setLong(1, 1L);
        org.mockito.Mockito.verify(stmt).setLong(2, 2L);
    }

    // m2m select plan with null/empty selectPropNames (L361-362)
    @Test
    public void testGetSelectSqlPlan_ManyToMany_NullColumns() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_m2m_null", "roles");
        final Tuple2<Function<Collection<String>, String>, ?> plan = joinInfo.selectSqlPlan(PSC);
        final String sql = plan._1.apply(null);
        assertNotNull(sql);
        assertTrue(sql.contains("SELECT"));
    }

    // m2m batch select plan with null/empty selectPropNames (L411-412)
    @Test
    public void testGetBatchSelectSqlPlan_ManyToMany_NullColumns() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_m2m_bnull", "roles");
        final Tuple2<BiFunction<Collection<String>, Integer, String>, ?> plan = joinInfo.batchSelectSqlPlan(PSC);
        final String sql = plan._1.apply(null, 2);
        assertNotNull(sql);
        assertTrue(sql.contains("JOIN"));
    }

    // m2m batch select plan with selectPropNames not containing ref prop (L416-419)
    @Test
    public void testGetBatchSelectSqlPlan_ManyToMany_ColumnsNotIncludingRefProp() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_m2m_bref", "roles");
        final Tuple2<BiFunction<Collection<String>, Integer, String>, ?> plan = joinInfo.batchSelectSqlPlan(PSC);
        final String sql = plan._1.apply(List.of("name"), 2);
        assertNotNull(sql);
        assertTrue(sql.contains("JOIN"));
    }

    // batch select plan with size==1 for direct join (L594-595)
    @Test
    public void testGetBatchSelectSqlPlan_DirectJoin_SizeOne() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity_direct_s1", "orders");
        final Tuple2<BiFunction<Collection<String>, Integer, String>, ?> plan = joinInfo.batchSelectSqlPlan(PSC);
        final String sql = plan._1.apply(null, 1);
        assertNotNull(sql);
        assertTrue(sql.contains("SELECT"));
    }

    // batch select plan with columns missing referenced prop for direct join (L600-609)
    @Test
    public void testGetBatchSelectSqlPlan_DirectJoin_ColumnsMissingRefProp() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity_direct_cmr", "orders");
        final Tuple2<BiFunction<Collection<String>, Integer, String>, ?> plan = joinInfo.batchSelectSqlPlan(PSC);
        final String sql = plan._1.apply(List.of("id"), 2);
        assertNotNull(sql);
        assertTrue(sql.contains("SELECT"));
    }

    // batch select plan with columns including referenced prop for direct join (L612)
    @Test
    public void testGetBatchSelectSqlPlan_DirectJoin_ColumnsIncludingRefProp() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity_direct_cir", "orders");
        final Tuple2<BiFunction<Collection<String>, Integer, String>, ?> plan = joinInfo.batchSelectSqlPlan(PSC);
        final String sql = plan._1.apply(List.of("userId"), 2);
        assertNotNull(sql);
        assertTrue(sql.contains("SELECT"));
    }

    // batch delete plan with size==1 for direct join (L627-628)
    @Test
    public void testGetBatchDeleteSqlPlan_DirectJoin_SizeOne() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity_direct_bd1", "orders");
        final Tuple3<IntFunction<String>, IntFunction<String>, ?> plan = joinInfo.batchDeleteSqlPlan(PSC);
        final String sql = plan._1.apply(1);
        assertNotNull(sql);
        assertTrue(sql.contains("DELETE"));
    }

    // m2m batch delete plan with size==1 (L456-459)
    @Test
    public void testGetBatchDeleteSqlPlan_ManyToMany_SizeOne() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_m2m_bd1", "roles");
        final Tuple3<IntFunction<String>, IntFunction<String>, ?> plan = joinInfo.batchDeleteSqlPlan(PSC);
        final String sql = plan._1.apply(1);
        assertNotNull(sql);
        assertTrue(sql.contains("DELETE"));
    }

    // m2m batch delete plan with size>1 (L459)
    @Test
    public void testGetBatchDeleteSqlPlan_ManyToMany_SizeMultiple() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_m2m_bd3", "roles");
        final Tuple3<IntFunction<String>, IntFunction<String>, ?> plan = joinInfo.batchDeleteSqlPlan(PSC);
        final String sql = plan._1.apply(3);
        assertNotNull(sql);
        assertTrue(sql.contains("DELETE"));
    }

    // 1-column batch param setter (L533-536)
    @Test
    public void testBatchParamSetter_OneColumn_ExecutesLambda() throws java.sql.SQLException {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity_batch1", "orders");
        final java.sql.PreparedStatement stmt = org.mockito.Mockito.mock(java.sql.PreparedStatement.class);
        final UserEntity e1 = new UserEntity();
        e1.setUserId(10L);
        final UserEntity e2 = new UserEntity();
        e2.setUserId(20L);

        final Tuple2<?, com.landawn.abacus.jdbc.Jdbc.BiParametersSetter<java.sql.PreparedStatement, Collection<?>>> plan = joinInfo.batchSelectSqlPlan(PSC);
        plan._2.accept(stmt, List.of(e1, e2));

        org.mockito.Mockito.verify(stmt).setLong(1, 10L);
        org.mockito.Mockito.verify(stmt).setLong(2, 20L);
    }

    // param setter for strict dao with non-null value (L1018 branch 4: !allow && !isNullOrDefault)
    @Test
    public void testParamSetter_Strict_NonNullValue() throws java.sql.SQLException {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserStrictDao.class, UserEntity.class, "user_entity_strict_ok", "orders");
        final java.sql.PreparedStatement stmt = org.mockito.Mockito.mock(java.sql.PreparedStatement.class);
        final UserEntity entity = new UserEntity();
        entity.setUserId(5L);

        final Tuple2<?, com.landawn.abacus.jdbc.Jdbc.BiParametersSetter<java.sql.PreparedStatement, Object>> plan = joinInfo.selectSqlPlan(PSC);
        plan._2.accept(stmt, entity);

        org.mockito.Mockito.verify(stmt).setLong(1, 5L);
    }

    // DaoConfig with allowNullOrDefaultJoinKeys=false (L1075)
    @Test
    public void testDaoConfig_AllowJoiningFalse() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(AllowFalseDao.class, UserEntity.class, "user_entity_allow_false", "orders");
        assertNotNull(joinInfo);
        assertFalse(joinInfo.allowNullOrDefaultJoinKeys);
    }

    // A load with no matching joined entity must replace a stale association with an empty value.
    @Test
    public void testSetJoinPropEntities_NoMatchingEntity() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity_no_match", "orders");
        final UserEntity user = new UserEntity();
        user.setUserId(99L);
        final OrderEntity staleOrder = new OrderEntity();
        staleOrder.setUserId(99L);
        user.setOrders(new java.util.ArrayList<>(List.of(staleOrder)));
        final OrderEntity order = new OrderEntity();
        order.setUserId(1L);

        joinInfo.setJoinPropEntities(List.of(user), List.of(order));

        assertNotNull(user.getOrders());
        assertTrue(user.getOrders().isEmpty());
    }

    // Regression: a joined entity whose single-column join key is null (an unassigned row of a nullable foreign key,
    // e.g. when assigning all loaded orders to their users) made the grouping throw
    // NullPointerException("element cannot be mapped to a null key"). Such a row matches no source entity, just as
    // "user_id = ?" never matches NULL in the generated SQL, so it is skipped.
    @Test
    public void testSetJoinPropEntities_NullReferencedJoinKeyMatchesNoSourceEntity() {
        final NullableFkOrderEntity assigned = new NullableFkOrderEntity();
        assigned.setUserId(1L);
        final NullableFkOrderEntity unassigned = new NullableFkOrderEntity();

        final JoinInfo strict = new JoinInfo(NullableFkUserEntity.class, "nullable_fk_user", "orders", false);
        final NullableFkUserEntity user = new NullableFkUserEntity();
        user.setUserId(1L);

        strict.setJoinPropEntities(List.of(user), Arrays.asList(unassigned, assigned));

        assertEquals(List.of(assigned), user.getOrders());

        // A source entity whose own key is null (allowed here) is not matched with the null-keyed row either.
        final JoinInfo lenient = new JoinInfo(NullableFkUserEntity.class, "nullable_fk_user", "orders", true);
        final NullableFkUserEntity userWithoutId = new NullableFkUserEntity();

        lenient.setJoinPropEntities(List.of(userWithoutId), Arrays.asList(unassigned, assigned));

        assertNotNull(userWithoutId.getOrders());
        assertTrue(userWithoutId.getOrders().isEmpty());
    }

    public static final class NullableFkUserEntity {
        private Long userId;

        @JoinedBy("userId")
        private List<NullableFkOrderEntity> orders;

        public Long getUserId() {
            return userId;
        }

        public void setUserId(final Long userId) {
            this.userId = userId;
        }

        public List<NullableFkOrderEntity> getOrders() {
            return orders;
        }

        public void setOrders(final List<NullableFkOrderEntity> orders) {
            this.orders = orders;
        }
    }

    public static final class NullableFkOrderEntity {
        private long id;
        private Long userId;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public Long getUserId() {
            return userId;
        }

        public void setUserId(final Long userId) {
            this.userId = userId;
        }
    }

    // setJoinPropEntities with Collection (non-List) prop type (L967 assignableFrom branch)
    @Test
    public void testSetJoinPropEntities_CollectionProp_NotList() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(CollectionUserDao.class, CollectionUserEntity.class, "collection_user", "orders");
        final CollectionUserEntity user = new CollectionUserEntity();
        user.setUserId(1L);
        final OrderEntity o = new OrderEntity();
        o.setUserId(1L);

        joinInfo.setJoinPropEntities(List.of(user), List.of(o));

        assertNotNull(user.getOrders());
        assertEquals(1, user.getOrders().size());
    }

    // Regression: pre-fix the Collection overload silently produced empty/wrong results for M:M
    // joins because srcEntityKeyExtractor (e.g., employee.employeeId) and
    // referencedEntityKeyExtractor (e.g., project.projectId) read unrelated namespaces. The
    // previous form of this test only "passed" because userId=1L and roleId=1L coincidentally
    // matched. Fix throws UnsupportedOperationException to fail fast — callers must use the
    // Map overload with junction-table-augmented keys (DaoImpl's path).
    @Test
    public void testSetJoinPropEntities_ManyToMany_ThrowsForCollectionOverload() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_m2m_set", "roles");
        final UserRoleUserEntity user = new UserRoleUserEntity();
        user.setUserId(1L);
        final RoleLookupEntity role = new RoleLookupEntity();
        role.setRoleId(1L);
        role.setName("Admin");

        assertThrows(UnsupportedOperationException.class, () -> joinInfo.setJoinPropEntities(List.of(user), List.of(role)));
    }

    // Argument validation precedes the many-to-many state check: a null source collection is an
    // IllegalArgumentException, not the UnsupportedOperationException reserved for valid arguments.
    @Test
    public void testSetJoinPropEntities_ManyToMany_NullEntitiesRejectedBeforeUnsupportedJoin() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_m2m_set", "roles");

        assertThrows(IllegalArgumentException.class, () -> joinInfo.setJoinPropEntities(null, List.of()));
    }

    // The Map overload remains the supported entry point for M:M: callers/the framework augment
    // each joined entity with the source-side junction key, then group by that key.
    @Test
    public void testSetJoinPropEntities_ManyToMany_MapOverloadWorks() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_m2m_set", "roles");
        final UserRoleUserEntity user = new UserRoleUserEntity();
        user.setUserId(42L);
        final RoleLookupEntity role = new RoleLookupEntity();
        role.setRoleId(7L);
        role.setName("Admin");

        // Caller (DaoImpl in production) provides the junction-keyed map; here we simulate it by
        // keying on the source's userId.
        final java.util.Map<Object, java.util.List<Object>> grouped = new java.util.HashMap<>();
        grouped.put(42L, new java.util.ArrayList<>(List.of(role)));
        joinInfo.setJoinPropEntities(List.of(user), grouped);

        assertNotNull(user.getRoles());
        assertEquals(1, user.getRoles().size());
    }

    // M2M right pair missing '=' separator (L251 branch 2)
    @Test
    public void testConstructor_ManyToManyJoin_NoEqInSecondPair() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(M2MNoEqInSecondPairEntity.class, "m2m_no_eq2", "roles", false));
    }

    // ---- Three-column direct join: exercises the srcPropInfos.length > 2 param-setter branch (JoinInfo L526-530) ----

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface ThreeColDao extends Dao<ThreeColEntity, ThreeColDao> {
    }

    public static final class ThreeColEntity {
        private long aId;
        private long bId;
        private long cId;

        @JoinedBy("aId=aId, bId=bId, cId=cId")
        private List<ThreeColRefEntity> refs;

        public long getAId() {
            return aId;
        }

        public void setAId(final long aId) {
            this.aId = aId;
        }

        public long getBId() {
            return bId;
        }

        public void setBId(final long bId) {
            this.bId = bId;
        }

        public long getCId() {
            return cId;
        }

        public void setCId(final long cId) {
            this.cId = cId;
        }

        public List<ThreeColRefEntity> getRefs() {
            return refs;
        }

        public void setRefs(final List<ThreeColRefEntity> refs) {
            this.refs = refs;
        }
    }

    public static final class ThreeColRefEntity {
        private long aId;
        private long bId;
        private long cId;

        public long getAId() {
            return aId;
        }

        public void setAId(final long aId) {
            this.aId = aId;
        }

        public long getBId() {
            return bId;
        }

        public void setBId(final long bId) {
            this.bId = bId;
        }

        public long getCId() {
            return cId;
        }

        public void setCId(final long cId) {
            this.cId = cId;
        }
    }

    // The non-batch param setter for a >2 column direct join loops over all source props (JoinInfo L526-530).
    @Test
    public void testParamSetter_ThreeColumnDirectJoin_ExecutesLoop() throws java.sql.SQLException {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(ThreeColDao.class, ThreeColEntity.class, "three_col_entity", "refs");
        assertNotNull(joinInfo);

        final java.sql.PreparedStatement stmt = org.mockito.Mockito.mock(java.sql.PreparedStatement.class);
        final ThreeColEntity entity = new ThreeColEntity();
        entity.setAId(11L);
        entity.setBId(22L);
        entity.setCId(33L);

        final Tuple3<String, String, com.landawn.abacus.jdbc.Jdbc.BiParametersSetter<java.sql.PreparedStatement, Object>> plan = joinInfo.deleteSqlPlan(PSC);
        assertNotNull(plan);
        plan._3.accept(stmt, entity);

        org.mockito.Mockito.verify(stmt).setLong(1, 11L);
        org.mockito.Mockito.verify(stmt).setLong(2, 22L);
        org.mockito.Mockito.verify(stmt).setLong(3, 33L);
    }

    // The select-plan param setter for a >2 column direct join also loops over all source props.
    @Test
    public void testParamSetter_ThreeColumnDirectJoin_SelectPlan() throws java.sql.SQLException {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(ThreeColDao.class, ThreeColEntity.class, "three_col_entity_sel", "refs");
        final java.sql.PreparedStatement stmt = org.mockito.Mockito.mock(java.sql.PreparedStatement.class);
        final ThreeColEntity entity = new ThreeColEntity();
        entity.setAId(1L);
        entity.setBId(2L);
        entity.setCId(3L);

        final Tuple2<Function<Collection<String>, String>, com.landawn.abacus.jdbc.Jdbc.BiParametersSetter<java.sql.PreparedStatement, Object>> plan = joinInfo
                .selectSqlPlan(PSC);
        plan._2.accept(stmt, entity);

        org.mockito.Mockito.verify(stmt).setLong(1, 1L);
        org.mockito.Mockito.verify(stmt).setLong(2, 2L);
        org.mockito.Mockito.verify(stmt).setLong(3, 3L);
    }

    // For an m2m join, batchDeleteSqlPlan still returns a usable main builder; the middle
    // builder slot (._2) is intentionally null because cascade delete is assumed DB-side.
    @Test
    public void testGetBatchDeleteSqlPlan_ManyToMany_MiddleBuilderIsNull() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_m2m_mid1", "roles");
        final Tuple3<IntFunction<String>, IntFunction<String>, ?> plan = joinInfo.batchDeleteSqlPlan(PSC);
        assertNotNull(plan);
        assertNotNull(plan._1.apply(2));
        // cascadeDeleteDefinedInDB is hardcoded true, so the middle-delete builder is null.
        assertNull(plan._2);
    }

    // TODO: JoinInfo batchMiddleDeleteSqlBuilder bodies (L471, L473) and the middleDeleteSql slot
    // (L446) are unreachable: cascadeDeleteDefinedInDB is a hardcoded `true` constant (JoinInfo
    // L221), so the `? null :` ternary never evaluates the middle-delete branch. Dead code until
    // DB-side cascade handling is implemented.
    // TODO: JoinInfo L296 ("intermediate entity class is required but not found" when forName
    // returns null) is defensive dead code — ClassUtil.forName throws before returning null.

    // Regression: pre-fix the M2M batch SELECT SQL builder relied on fixed token offsets
    // (.get(2)/.get(10)/.get(14)) of the parsed middle SELECT SQL. Those positions only hold
    // the right tokens when SqlBuilder emits `AS "alias"` for every column — but it omits AS
    // when the column name already equals the property name. PLC (LOWER_CAMEL_CASE) never
    // emits AS, so pre-fix middleTableName resolved to a column name like "userId" instead of
    // the actual middle table name, producing nonsense SQL like `... INNER JOIN userId ON ...
    // WHERE userId.? IN (...)`. Fix anchors lookups on SELECT/FROM/WHERE keyword tokens
    // instead of fixed offsets.
    @Test
    public void testGetBatchSelectSqlPlan_PLC_ManyToMany_BuildsCorrectSql() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_user_plc_m2m", "roles");
        final Tuple2<BiFunction<Collection<String>, Integer, String>, ?> plan = joinInfo.batchSelectSqlPlan(Dsl.PLC);
        assertNotNull(plan);
        final String sql = plan._1.apply(null, 2);
        assertNotNull(sql);
        // PLC = LOWER_CAMEL_CASE, so SqlBuilder lowercase-first the middle class name to
        // `userRoleLink`. This appears in the junction subquery and as the source-side
        // condition column qualifier. Pre-fix middleTableName resolved to `userId` (a column
        // name, not a table), producing broken SQL.
        assertTrue(sql.contains("SELECT DISTINCT userRoleLink.userId, userRoleLink.roleId FROM userRoleLink WHERE"), sql);
        assertTrue(sql.contains("join_links ON roleLookupEntity.roleId = join_links.roleId"), sql);
        assertTrue(sql.contains("userRoleLink.userId IN ("), "Expected WHERE on middle table's source-side column, got:\n" + sql);
        // Pre-fix the magic indices read column-name tokens as the table name; "INNER JOIN userId"
        // would have appeared instead of "INNER JOIN userRoleLink".
        assertFalse(sql.contains("INNER JOIN userId ON"), "Pre-fix broken-SQL pattern leaked into output:\n" + sql);
    }

    // M2M DAO whose middle FK column (perm_ref) does NOT collide with any referenced-entity column
    // (perm_id, label), unlike the other M2M fixtures (UserRoleLink.roleId vs RoleLookupEntity.roleId).
    // The batch SELECT builder now qualifies the referenced columns in both cases.
    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface UserPermDao extends Dao<UserPermEntity, UserPermDao> {
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface AliasedUserRoleDao extends Dao<AliasedUserRoleEntity, AliasedUserRoleDao> {
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface TagUserDao extends Dao<TagUserEntity, TagUserDao> {
    }

    @Test
    public void testGetBatchSelectSqlPlan_ManyToMany_DistinctColumnNames() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(UserPermDao.class, UserPermEntity.class, "user_perm_entity", "perms");
        assertTrue(joinInfo.isManyToManyJoin());

        final Tuple2<BiFunction<Collection<String>, Integer, String>, ?> plan = joinInfo.batchSelectSqlPlan(PSC);
        assertNotNull(plan);

        // Eager-built batchSelectAllLeftSql already ran the L422 (false) branch during construction;
        // null columns returns that eager SQL.
        final String sqlAll = plan._1.apply(null, 2);
        assertNotNull(sqlAll);
        assertTrue(sqlAll.contains("JOIN"));

        // Non-empty columns (not containing the referenced prop) drives the dynamic builder through
        // the L447 (false) branch.
        final String sqlCols = plan._1.apply(List.of("label"), 2);
        assertNotNull(sqlCols);
        assertTrue(sqlCols.contains("JOIN"));
    }

    // Regression: the M2M batch SELECT qualified the referenced-entity columns only when the middle FK
    // column name (tag_ref) also appeared among them. Any other column name shared by both tables (here
    // the surrogate "id") stayed unqualified next to the INNER JOIN, so the database rejected the
    // statement as ambiguous and batch-loading the join property failed.
    @Tag("integration")
    @Test
    public void testGetBatchSelectSqlPlan_ManyToMany_SharedNonKeyColumnIsQualified() throws Exception {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(TagUserDao.class, TagUserEntity.class, "tag_user_entity", "tags");
        final BiFunction<Collection<String>, Integer, String> sqlBuilder = joinInfo.batchSelectSqlPlan(PSC)._1;

        try (java.sql.Connection conn = java.sql.DriverManager.getConnection("jdbc:h2:mem:join_info_m2m_shared_id", "sa", "");
             java.sql.Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE tag_lookup_entity (id BIGINT PRIMARY KEY, label VARCHAR(32))");
            stmt.execute("CREATE TABLE tag_user_link (id BIGINT PRIMARY KEY, user_id BIGINT, tag_ref BIGINT)");
            stmt.execute("INSERT INTO tag_lookup_entity VALUES (1, 'a'), (2, 'b')");
            stmt.execute("INSERT INTO tag_user_link VALUES (100, 7, 1), (101, 8, 2)");

            for (final List<String> selectPropNames : Arrays.asList(null, List.of("label"))) {
                final String sql = sqlBuilder.apply(selectPropNames, 2);
                final List<String> rows = new java.util.ArrayList<>();

                try (java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setLong(1, 7L);
                    ps.setLong(2, 8L);

                    try (java.sql.ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            rows.add(rs.getLong("id") + ":" + rs.getString("label") + ":" + rs.getLong(3));
                        }
                    }
                }

                rows.sort(null);
                assertEquals(List.of("1:a:7", "2:b:8"), rows, sql);
            }
        }
    }

    // Regression: @Table aliases qualify the generated SELECT/WHERE columns. The old token
    // reconstruction read only the token before the dot ("ar" from "ar.role_id") and then
    // prepended the physical table name, producing invalid references such as
    // "aliased_role.ar" and "aliased_user_role_link.aurl".
    @Test
    public void testGetBatchSelectSqlPlan_ManyToMany_TableAliasesRemainValid() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(AliasedUserRoleDao.class, AliasedUserRoleEntity.class, "aliased_user", "roles");
        final String sql = joinInfo.batchSelectSqlPlan(PSC)._1.apply(null, 2);

        assertTrue(sql.contains("FROM aliased_role ar INNER JOIN (SELECT DISTINCT aurl.user_id, aurl.role_id FROM aliased_user_role_link aurl"), sql);
        assertTrue(sql.contains("join_links ON ar.role_id = join_links.role_id"), sql);
        assertTrue(sql.contains("WHERE aurl.user_id IN (?, ?)"), sql);
        assertFalse(sql.contains("aliased_role.ar"), sql);
        assertFalse(sql.contains("aliased_user_role_link.aurl"), sql);
    }

    // Regression: for a many-to-many join whose referenced entity declares @Table(alias = ...),
    // the single-entity delete statement reused the SELECT's alias-qualified WHERE fragment
    // ("ar.role_id IN ..."), but that alias is not bound in a DELETE statement, so the generated
    // SQL failed at runtime with an "unknown column ar.role_id" error. The WHERE fragment for
    // DELETE must be unqualified, matching the batch delete builder.
    @Test
    public void testGetDeleteSqlPlan_ManyToMany_TableAliasNotDangling() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(AliasedUserRoleDao.class, AliasedUserRoleEntity.class, "aliased_user_delete", "roles");
        final String deleteSql = joinInfo.deleteSqlPlan(PSC)._1;

        assertTrue(deleteSql.contains("DELETE FROM aliased_role WHERE role_id IN (SELECT"), deleteSql);
        assertFalse(deleteSql.contains("ar.role_id"), deleteSql);
        // Batch delete with size 1 falls back to the same single-entity delete SQL.
        assertEquals(deleteSql, joinInfo.batchDeleteSqlPlan(PSC)._1.apply(1));
    }

    // ---- Direct unit tests for the private SQL-token helpers (JoinInfo L1266/L1275/L1283). These
    // defensive return paths are not reached by normal SELECT/FROM/WHERE SQL, so exercise them
    // directly via reflection. ----

    @Test
    public void testIndexOfKeyword_NotFound() throws Exception {
        final java.lang.reflect.Method m = JoinInfo.class.getDeclaredMethod("indexOfKeyword", List.class, String.class);
        m.setAccessible(true);
        final int idx = (int) m.invoke(null, List.of("alpha", "beta", "gamma"), "SELECT");
        assertEquals(-1, idx);
    }

    @Test
    void nextNonBlankToken_joinsSpacedIdentifiersAndPreservesTrailingDot() throws ReflectiveOperationException {
        final var method = JoinInfo.class.getDeclaredMethod("nextNonBlankToken", List.class, int.class);
        method.setAccessible(true);

        assertEquals("catalog.schema.table", method.invoke(null, List.of("FROM", " ", "catalog", ".", " ", "schema", " ", ".", "table", " ", "t"), 0));
        assertEquals("schema.", method.invoke(null, List.of("FROM", "schema", ".", " "), 0));
    }

    @Test
    void lastIdentifier_preservesReferenceWithoutAnIdentifier() throws ReflectiveOperationException {
        final var method = JoinInfo.class.getDeclaredMethod("lastIdentifier", String.class);
        method.setAccessible(true);

        assertEquals(" . ", method.invoke(null, " . "));
        assertEquals("orders", method.invoke(null, "catalog . orders  "));
    }

    @Test
    public void testNextNonBlankToken_NegativeIndex() throws Exception {
        final java.lang.reflect.Method m = JoinInfo.class.getDeclaredMethod("nextNonBlankToken", List.class, int.class);
        m.setAccessible(true);
        final Object res = m.invoke(null, List.of("alpha", "beta"), -1);
        assertNull(res);
    }

    @Test
    public void testNextNonBlankToken_NoNonBlankAfterIndex() throws Exception {
        final java.lang.reflect.Method m = JoinInfo.class.getDeclaredMethod("nextNonBlankToken", List.class, int.class);
        m.setAccessible(true);
        // afterIndex=0 is valid, but every token after it is blank -> falls through to the final null.
        final Object res = m.invoke(null, Arrays.asList("alpha", "   ", "\t"), 0);
        assertNull(res);
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface SpacedDotUserRoleDao extends Dao<SpacedDotUserRoleEntity, SpacedDotUserRoleDao> {
    }

    @Test
    public void testConstructor_ManyToManyJoin_TrimsAroundDots() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(SpacedDotUserRoleDao.class, SpacedDotUserRoleEntity.class, "spaced_dot_user", "roles");
        assertTrue(joinInfo.isManyToManyJoin());
        final String sql = joinInfo.batchSelectSqlPlan(PSC)._1.apply(null, 2);
        assertTrue(sql.contains("SELECT DISTINCT user_role_link.user_id, user_role_link.role_id FROM user_role_link WHERE"), sql);
    }

    @Test
    public void testConstructor_MalformedDotTokensRejected() {
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(DirectLeadingDotEntity.class, "direct_leading_dot", "orders", false));
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(DirectTrailingDotEntity.class, "direct_trailing_dot", "orders", false));
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(M2MDoubleDotEntity.class, "m2m_double_dot", "roles", false));
        assertThrows(IllegalArgumentException.class, () -> new JoinInfo(M2MTrailingDotEntity.class, "m2m_trailing_dot", "roles", false));
    }

    @Test
    public void testSelectSqlPlan_VariantCaseOrSnakeCaseRefJoinKeyNotDuplicated() {
        final JoinInfo directJoin = JoinInfo.getPropJoinInfo(UserDao.class, UserEntity.class, "user_entity_dedup", "orders");
        for (final String keySpelling : List.of("user_id", "USERID", "USER_ID")) {
            final String singleSql = directJoin.selectSqlPlan(PSC)._1.apply(List.of(keySpelling, "id"));
            final String selectClause = singleSql.substring(0, singleSql.indexOf(" FROM "));
            assertEquals(2, selectClause.split(",").length, "Referenced join key column duplicated for '" + keySpelling + "': " + singleSql);

            final String batchSql = directJoin.batchSelectSqlPlan(PSC)._1.apply(List.of(keySpelling, "id"), 2);
            final String batchSelectClause = batchSql.substring(0, batchSql.indexOf(" FROM "));
            assertEquals(2, batchSelectClause.split(",").length, "Referenced join key column duplicated in batch SQL for '" + keySpelling + "': " + batchSql);
        }

        final JoinInfo m2mJoin = JoinInfo.getPropJoinInfo(UserRoleUserDao.class, UserRoleUserEntity.class, "user_role_dedup", "roles");
        for (final String keySpelling : List.of("role_id", "ROLEID", "ROLE_ID")) {
            final String batchM2mSql = m2mJoin.batchSelectSqlPlan(PSC)._1.apply(List.of(keySpelling, "name"), 2);
            final String m2mSelectClause = batchM2mSql.substring(0, batchM2mSql.indexOf(" FROM "));
            assertEquals(3, m2mSelectClause.split(",").length, "M2M referenced join key column duplicated for '" + keySpelling + "': " + batchM2mSql);
        }
    }

    @Test
    public void testCompositeJoin_BatchSelectAndDeleteSqlPlans_MultipleEntities() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(ThreeColDao.class, ThreeColEntity.class, "three_col_batch", "refs");
        final String batchSelect = joinInfo.batchSelectSqlPlan(PSC)._1.apply(List.of("A_ID", "b_id", "cId"), 3);
        final String selectClause = batchSelect.substring(0, batchSelect.indexOf(" FROM "));
        assertEquals(3, selectClause.split(",").length, batchSelect);
        assertTrue(batchSelect.contains(" OR "), batchSelect);

        final String batchDelete = joinInfo.batchDeleteSqlPlan(PSC)._1.apply(3);
        assertTrue(batchDelete.contains("DELETE FROM"), batchDelete);
        assertTrue(batchDelete.contains(" OR "), batchDelete);

        // Exact shape: one parenthesized single-entity condition per entity, OR-ed inside one outer pair of parentheses.
        for (final int batchSize : new int[] { 2, 3, 5 }) {
            final String select = joinInfo.batchSelectSqlPlan(PSC)._1.apply(null, batchSize);
            final String delete = joinInfo.batchDeleteSqlPlan(PSC)._1.apply(batchSize);
            final String expectedWhere = " WHERE ("
                    + String.join(" OR ", java.util.Collections.nCopies(batchSize, "((a_id = ?) AND (b_id = ?) AND (c_id = ?))")) + ")";

            assertTrue(select.endsWith(expectedWhere), select);
            assertTrue(delete.endsWith(expectedWhere), delete);
            assertTrue(delete.startsWith("DELETE FROM three_col_ref_entity WHERE "), delete);
            assertEquals(3 * batchSize, countPlaceholders(select), select);
            assertEquals(3 * batchSize, countPlaceholders(delete), delete);
        }
    }

    private static int countPlaceholders(final String sql) {
        return sql.length() - sql.replace("?", "").length();
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface AliasedTwoColDao extends Dao<AliasedTwoColEntity, AliasedTwoColDao> {
    }

    // A composite direct join to an entity with @Table(alias = ...): the batch SELECT qualifies the columns with the alias,
    // the batch DELETE (whose statement binds no alias) must not.
    @Test
    public void testCompositeJoin_AliasedReferencedEntity_BatchSelectQualifiedBatchDeleteNot() {
        final JoinInfo joinInfo = JoinInfo.getPropJoinInfo(AliasedTwoColDao.class, AliasedTwoColEntity.class, "aliased_two_col", "refs");

        final String singleSelect = joinInfo.selectSqlPlan(PSC)._1.apply(null);
        final String singleDelete = joinInfo.deleteSqlPlan(PSC)._1;

        for (final int batchSize : new int[] { 2, 3 }) {
            final String select = joinInfo.batchSelectSqlPlan(PSC)._1.apply(null, batchSize);
            final String delete = joinInfo.batchDeleteSqlPlan(PSC)._1.apply(batchSize);

            assertTrue(select.endsWith(" WHERE (" + String.join(" OR ", java.util.Collections.nCopies(batchSize, "((atc.a_id = ?) AND (atc.b_id = ?))")) + ")"),
                    select);
            assertTrue(select.startsWith(singleSelect.substring(0, singleSelect.lastIndexOf(" WHERE "))), select + " / " + singleSelect);
            assertEquals("DELETE FROM aliased_two_col_ref WHERE ("
                    + String.join(" OR ", java.util.Collections.nCopies(batchSize, "((a_id = ?) AND (b_id = ?))")) + ")", delete);
            assertFalse(delete.contains("atc."), delete);
            assertEquals(2 * batchSize, countPlaceholders(select), select);
            assertEquals(2 * batchSize, countPlaceholders(delete), delete);
        }

        assertTrue(singleSelect.endsWith(" WHERE (atc.a_id = ?) AND (atc.b_id = ?)"), singleSelect);
        assertEquals("DELETE FROM aliased_two_col_ref WHERE (a_id = ?) AND (b_id = ?)", singleDelete);
        assertEquals(singleDelete, joinInfo.batchDeleteSqlPlan(PSC)._1.apply(1));
    }

    public static final class AliasedTwoColEntity {
        private long aId;
        private long bId;

        @JoinedBy("aId=aId, bId=bId")
        private List<AliasedTwoColRef> refs;

        public long getAId() {
            return aId;
        }

        public void setAId(final long aId) {
            this.aId = aId;
        }

        public long getBId() {
            return bId;
        }

        public void setBId(final long bId) {
            this.bId = bId;
        }

        public List<AliasedTwoColRef> getRefs() {
            return refs;
        }

        public void setRefs(final List<AliasedTwoColRef> refs) {
            this.refs = refs;
        }
    }

    @Table(name = "aliased_two_col_ref", alias = "atc")
    public static final class AliasedTwoColRef {
        private long aId;
        private long bId;

        public long getAId() {
            return aId;
        }

        public void setAId(final long aId) {
            this.aId = aId;
        }

        public long getBId() {
            return bId;
        }

        public void setBId(final long bId) {
            this.bId = bId;
        }
    }

    // TODO: JoinInfo L315-317 ("intermediate entity class is required but not found" when forName returns
    // null) is defensive dead code: ClassUtil.forName throws on a missing class, so the preceding catch at
    // L310-313 fires first (already covered by testConstructor_ManyToManyJoin_MiddleClassNotFound) and the
    // null check at L315 is never true. Unreachable in isolation.
    // TODO: JoinInfo L507-513 (batchMiddleDeleteSqlBuilder, returning middleDeleteSql at L509 / the
    // Strings.repeat(...) batch branch at L511) is unreachable: cascadeDeleteDefinedInDB is a hardcoded
    // `true` (L241), so the `? null : batchMiddleDeleteSqlBuilder` ternary at L516 always stores null and
    // the lambda is never invoked. It is a local var, not stored in any field, so reflection cannot reach it.
}

final class UserPermEntity {
    private long userId;

    @JoinedBy("userId = UserPermLink.userId, UserPermLink.permRef = permId")
    private List<PermLookupEntity> perms;

    public long getUserId() {
        return userId;
    }

    public void setUserId(final long userId) {
        this.userId = userId;
    }

    public List<PermLookupEntity> getPerms() {
        return perms;
    }

    public void setPerms(final List<PermLookupEntity> perms) {
        this.perms = perms;
    }
}

final class AliasedUserRoleEntity {
    private long userId;

    @JoinedBy("userId = AliasedUserRoleLink.userId, AliasedUserRoleLink.roleId = roleId")
    private List<AliasedRoleEntity> roles;

    public long getUserId() {
        return userId;
    }

    public void setUserId(final long userId) {
        this.userId = userId;
    }

    public List<AliasedRoleEntity> getRoles() {
        return roles;
    }

    public void setRoles(final List<AliasedRoleEntity> roles) {
        this.roles = roles;
    }
}

@Table(name = "aliased_role", alias = "ar")
final class AliasedRoleEntity {
    private long roleId;
    private String name;

    public long getRoleId() {
        return roleId;
    }

    public void setRoleId(final long roleId) {
        this.roleId = roleId;
    }

    public String getName() {
        return name;
    }

    public void setName(final String name) {
        this.name = name;
    }
}

@Table(name = "aliased_user_role_link", alias = "aurl")
final class AliasedUserRoleLink {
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

final class PermLookupEntity {
    private long permId;
    private String label;

    public long getPermId() {
        return permId;
    }

    public void setPermId(final long permId) {
        this.permId = permId;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(final String label) {
        this.label = label;
    }
}

final class UserPermLink {
    private long userId;
    private long permRef;

    public long getUserId() {
        return userId;
    }

    public void setUserId(final long userId) {
        this.userId = userId;
    }

    public long getPermRef() {
        return permRef;
    }

    public void setPermRef(final long permRef) {
        this.permRef = permRef;
    }
}

// M2M fixture whose middle table has its own surrogate "id" column, like the referenced table. The
// middle FK column (tag_ref) does not collide with a referenced column, but "id" does.
final class TagUserEntity {
    private long userId;

    @JoinedBy("userId = TagUserLink.userId, TagUserLink.tagRef = id")
    private List<TagLookupEntity> tags;

    public long getUserId() {
        return userId;
    }

    public void setUserId(final long userId) {
        this.userId = userId;
    }

    public List<TagLookupEntity> getTags() {
        return tags;
    }

    public void setTags(final List<TagLookupEntity> tags) {
        this.tags = tags;
    }
}

final class TagLookupEntity {
    private long id;
    private String label;

    public long getId() {
        return id;
    }

    public void setId(final long id) {
        this.id = id;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(final String label) {
        this.label = label;
    }
}

final class TagUserLink {
    private long id;
    private long userId;
    private long tagRef;

    public long getId() {
        return id;
    }

    public void setId(final long id) {
        this.id = id;
    }

    public long getUserId() {
        return userId;
    }

    public void setUserId(final long userId) {
        this.userId = userId;
    }

    public long getTagRef() {
        return tagRef;
    }

    public void setTagRef(final long tagRef) {
        this.tagRef = tagRef;
    }
}

final class UserRoleUserEntity {
    private long userId;

    @JoinedBy("userId = UserRoleLink.userId, UserRoleLink.roleId = roleId")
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

final class RoleLookupEntity {
    private long roleId;
    private String name;

    public long getRoleId() {
        return roleId;
    }

    public void setRoleId(final long roleId) {
        this.roleId = roleId;
    }

    public String getName() {
        return name;
    }

    public void setName(final String name) {
        this.name = name;
    }
}

final class UserRoleLink {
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

// Same join as UserRoleUserEntity, spelled with property names in upper case.
final class UpperCaseJoinedByUserEntity {
    private long userId;

    @JoinedBy("USERID = UserRoleLink.USERID, UserRoleLink.ROLEID = ROLEID")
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

// M2M join where only the second pair has no '=' separator → L251 branch 2
final class M2MNoEqInSecondPairEntity {
    private long userId;

    @JoinedBy("userId = UserRoleLink.userId, UserRoleLink.roleId")
    private List<RoleLookupEntity> roles;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public List<RoleLookupEntity> getRoles() {
        return roles;
    }

    public void setRoles(List<RoleLookupEntity> roles) {
        this.roles = roles;
    }
}

// M2M join where the first pair has no '=' separator → L268-271
final class M2MNoEqSeparatorEntity {
    private long userId;

    @JoinedBy("userId, UserRoleLink.roleId = roleId")
    private List<RoleLookupEntity> roles;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public List<RoleLookupEntity> getRoles() {
        return roles;
    }

    public void setRoles(List<RoleLookupEntity> roles) {
        this.roles = roles;
    }
}

// M2M join where the first pair has more than one '=' separator.
final class M2MMultiEqInFirstPairEntity {
    private long userId;

    @JoinedBy("userId = UserRoleLink.userId = extra, UserRoleLink.roleId = roleId")
    private List<RoleLookupEntity> roles;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public List<RoleLookupEntity> getRoles() {
        return roles;
    }

    public void setRoles(List<RoleLookupEntity> roles) {
        this.roles = roles;
    }
}

// M2M join where the second pair has more than one '=' separator.
final class M2MMultiEqInSecondPairEntity {
    private long userId;

    @JoinedBy("userId = UserRoleLink.userId, UserRoleLink.roleId = roleId = extra")
    private List<RoleLookupEntity> roles;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public List<RoleLookupEntity> getRoles() {
        return roles;
    }

    public void setRoles(List<RoleLookupEntity> roles) {
        this.roles = roles;
    }
}

// M2M join with non-existent source property → L274-277
final class M2MNoSrcPropEntity {
    private long userId;

    @JoinedBy("nonExistentSrc = UserRoleLink.userId, UserRoleLink.roleId = roleId")
    private List<RoleLookupEntity> roles;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public List<RoleLookupEntity> getRoles() {
        return roles;
    }

    public void setRoles(List<RoleLookupEntity> roles) {
        this.roles = roles;
    }
}

// M2M join with non-existent referenced property → L280-283
final class M2MNoRefPropEntity {
    private long userId;

    @JoinedBy("userId = UserRoleLink.userId, UserRoleLink.roleId = nonExistentRef")
    private List<RoleLookupEntity> roles;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public List<RoleLookupEntity> getRoles() {
        return roles;
    }

    public void setRoles(List<RoleLookupEntity> roles) {
        this.roles = roles;
    }
}

// M2M join where left[1] has no dot notation → L288-290
final class M2MNoDotInMiddleEntity {
    private long userId;

    @JoinedBy("userId = nodotpart, UserRoleLink.roleId = roleId")
    private List<RoleLookupEntity> roles;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public List<RoleLookupEntity> getRoles() {
        return roles;
    }

    public void setRoles(List<RoleLookupEntity> roles) {
        this.roles = roles;
    }
}

// M2M join where right[0] doesn't start with the middle entity prefix → L295-298
final class M2MWrongMiddleEntityEntity {
    private long userId;

    @JoinedBy("userId = UserRoleLink.userId, DifferentClass.roleId = roleId")
    private List<RoleLookupEntity> roles;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public List<RoleLookupEntity> getRoles() {
        return roles;
    }

    public void setRoles(List<RoleLookupEntity> roles) {
        this.roles = roles;
    }
}

// M2M join where intermediate entity class does not exist → L307-309
final class M2MClassNotFoundEntity {
    private long userId;

    @JoinedBy("userId = NonExistentMiddleClassXyz.userId, NonExistentMiddleClassXyz.roleId = roleId")
    private List<RoleLookupEntity> roles;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public List<RoleLookupEntity> getRoles() {
        return roles;
    }

    public void setRoles(List<RoleLookupEntity> roles) {
        this.roles = roles;
    }
}

// M2M join where left middle property does not exist → L324-326
final class M2MLeftMiddlePropNotFoundEntity {
    private long userId;

    @JoinedBy("userId = UserRoleLink.nonExistentProp, UserRoleLink.roleId = roleId")
    private List<RoleLookupEntity> roles;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public List<RoleLookupEntity> getRoles() {
        return roles;
    }

    public void setRoles(List<RoleLookupEntity> roles) {
        this.roles = roles;
    }
}

// M2M join where right middle property does not exist → L329-331
final class M2MRightMiddlePropNotFoundEntity {
    private long userId;

    @JoinedBy("userId = UserRoleLink.userId, UserRoleLink.nonExistentProp = roleId")
    private List<RoleLookupEntity> roles;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public List<RoleLookupEntity> getRoles() {
        return roles;
    }

    public void setRoles(List<RoleLookupEntity> roles) {
        this.roles = roles;
    }
}

// Middle entity where userId is String (type mismatch with long in source entity) → L335-340
final class M2MTypeMismatchLink {
    private String userId; // String instead of long → type mismatch
    private long roleId;

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public long getRoleId() {
        return roleId;
    }

    public void setRoleId(long roleId) {
        this.roleId = roleId;
    }
}

// M2M join where source prop type (long) does not match middle entity left prop type (String) → L335-340
final class M2MTypeMismatchEntity {
    private long userId;

    @JoinedBy("userId = M2MTypeMismatchLink.userId, M2MTypeMismatchLink.roleId = roleId")
    private List<RoleLookupEntity> roles;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public List<RoleLookupEntity> getRoles() {
        return roles;
    }

    public void setRoles(List<RoleLookupEntity> roles) {
        this.roles = roles;
    }
}

final class SpacedDotUserRoleEntity {
    private long userId;

    @JoinedBy("userId = UserRoleLink . userId, UserRoleLink . roleId = roleId")
    private List<RoleLookupEntity> roles;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public List<RoleLookupEntity> getRoles() {
        return roles;
    }

    public void setRoles(List<RoleLookupEntity> roles) {
        this.roles = roles;
    }
}

final class DirectLeadingDotEntity {
    private long userId;

    @JoinedBy(".userId")
    private List<JoinInfoTest.NullableFkOrderEntity> orders;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public List<JoinInfoTest.NullableFkOrderEntity> getOrders() {
        return orders;
    }

    public void setOrders(List<JoinInfoTest.NullableFkOrderEntity> orders) {
        this.orders = orders;
    }
}

final class DirectTrailingDotEntity {
    private long userId;

    @JoinedBy("userId.")
    private List<JoinInfoTest.NullableFkOrderEntity> orders;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public List<JoinInfoTest.NullableFkOrderEntity> getOrders() {
        return orders;
    }

    public void setOrders(List<JoinInfoTest.NullableFkOrderEntity> orders) {
        this.orders = orders;
    }
}

final class M2MDoubleDotEntity {
    private long userId;

    @JoinedBy("userId = UserRoleLink..userId, UserRoleLink.roleId = roleId")
    private List<RoleLookupEntity> roles;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public List<RoleLookupEntity> getRoles() {
        return roles;
    }

    public void setRoles(List<RoleLookupEntity> roles) {
        this.roles = roles;
    }
}

final class M2MTrailingDotEntity {
    private long userId;

    @JoinedBy("userId = UserRoleLink., UserRoleLink.roleId = roleId")
    private List<RoleLookupEntity> roles;

    public long getUserId() {
        return userId;
    }

    public void setUserId(long userId) {
        this.userId = userId;
    }

    public List<RoleLookupEntity> getRoles() {
        return roles;
    }

    public void setRoles(List<RoleLookupEntity> roles) {
        this.roles = roles;
    }
}
