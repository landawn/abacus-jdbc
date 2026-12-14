/*
 * Copyright (c) 2026, Haiyang Li.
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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.jdbc.dao.JoinEntityHelper;
import com.landawn.abacus.query.AbstractQueryBuilder.SP;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.SqlBuilder;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.function.BiFunction;
import com.landawn.abacus.util.function.Function;

/**
 * Targeted tests for the Module 8 {@link JoinInfo} fixes:
 * alias-safe M2M batch SELECT deduplication, ClassValue caching &amp; removed strong pools,
 * constructor guards &amp; direct-join whitespace normalization, capped 2-row Map reads,
 * and the {@code verifyOwnerKeys} duplicate-owner fast path.
 */
public class JoinInfoReviewFixesTest extends TestBase {

    // --- Many-to-many aliasable target key entities ---

    @Table("m2m_dec_owner")
    public static class M2mDecimalOwner {
        @Id
        private Long id;
        @JoinedBy({ "id = JoinInfoReviewFixesTest$M2mDecimalLink.ownerId", "JoinInfoReviewFixesTest$M2mDecimalLink.targetCode = code" })
        private List<M2mDecimalTarget> targets;

        public M2mDecimalOwner() {
        }

        public M2mDecimalOwner(final Long id) {
            this.id = id;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<M2mDecimalTarget> getTargets() {
            return targets;
        }

        public void setTargets(final List<M2mDecimalTarget> targets) {
            this.targets = targets;
        }
    }

    @Table("m2m_dec_link")
    public static class M2mDecimalLink {
        private Long ownerId;
        private BigDecimal targetCode;

        public Long getOwnerId() {
            return ownerId;
        }

        public void setOwnerId(final Long ownerId) {
            this.ownerId = ownerId;
        }

        public BigDecimal getTargetCode() {
            return targetCode;
        }

        public void setTargetCode(final BigDecimal targetCode) {
            this.targetCode = targetCode;
        }
    }

    @Table("m2m_dec_target")
    public static class M2mDecimalTarget {
        @Id
        private BigDecimal code;
        private String label;

        public BigDecimal getCode() {
            return code;
        }

        public void setCode(final BigDecimal code) {
            this.code = code;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    interface M2mDecimalOwnerDao extends Dao<M2mDecimalOwner, M2mDecimalOwnerDao>, JoinEntityHelper<M2mDecimalOwner, M2mDecimalOwnerDao> {
    }

    @Table("m2m_bin_owner")
    public static class M2mBinaryOwner {
        @Id
        private Long id;
        @JoinedBy({ "id = JoinInfoReviewFixesTest$M2mBinaryLink.ownerId", "JoinInfoReviewFixesTest$M2mBinaryLink.targetKey = keyBytes" })
        private List<M2mBinaryTarget> targets;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<M2mBinaryTarget> getTargets() {
            return targets;
        }

        public void setTargets(final List<M2mBinaryTarget> targets) {
            this.targets = targets;
        }
    }

    @Table("m2m_bin_link")
    public static class M2mBinaryLink {
        private Long ownerId;
        private byte[] targetKey;

        public Long getOwnerId() {
            return ownerId;
        }

        public void setOwnerId(final Long ownerId) {
            this.ownerId = ownerId;
        }

        public byte[] getTargetKey() {
            return targetKey;
        }

        public void setTargetKey(final byte[] targetKey) {
            this.targetKey = targetKey;
        }
    }

    @Table("m2m_bin_target")
    public static class M2mBinaryTarget {
        @Id
        private byte[] keyBytes;
        private String label;

        public byte[] getKeyBytes() {
            return keyBytes;
        }

        public void setKeyBytes(final byte[] keyBytes) {
            this.keyBytes = keyBytes;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    interface M2mBinaryOwnerDao extends Dao<M2mBinaryOwner, M2mBinaryOwnerDao> {
    }

    @Table("m2m_ts_owner")
    public static class M2mTemporalOwner {
        @Id
        private Long id;
        @JoinedBy({ "id = JoinInfoReviewFixesTest$M2mTemporalLink.ownerId", "JoinInfoReviewFixesTest$M2mTemporalLink.eventAt = eventAt" })
        private List<M2mTemporalTarget> targets;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<M2mTemporalTarget> getTargets() {
            return targets;
        }

        public void setTargets(final List<M2mTemporalTarget> targets) {
            this.targets = targets;
        }
    }

    @Table("m2m_ts_link")
    public static class M2mTemporalLink {
        private Long ownerId;
        private OffsetDateTime eventAt;

        public Long getOwnerId() {
            return ownerId;
        }

        public void setOwnerId(final Long ownerId) {
            this.ownerId = ownerId;
        }

        public OffsetDateTime getEventAt() {
            return eventAt;
        }

        public void setEventAt(final OffsetDateTime eventAt) {
            this.eventAt = eventAt;
        }
    }

    @Table("m2m_ts_target")
    public static class M2mTemporalTarget {
        @Id
        private OffsetDateTime eventAt;
        private String label;

        public OffsetDateTime getEventAt() {
            return eventAt;
        }

        public void setEventAt(final OffsetDateTime eventAt) {
            this.eventAt = eventAt;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    interface M2mTemporalOwnerDao extends Dao<M2mTemporalOwner, M2mTemporalOwnerDao> {
    }

    @Table("m2m_long_owner")
    public static class M2mLongOwner {
        @Id
        private Long id;
        @JoinedBy({ "id = JoinInfoReviewFixesTest$M2mLongLink.ownerId", "JoinInfoReviewFixesTest$M2mLongLink.targetId = id" })
        private List<M2mLongTarget> targets;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<M2mLongTarget> getTargets() {
            return targets;
        }

        public void setTargets(final List<M2mLongTarget> targets) {
            this.targets = targets;
        }
    }

    @Table("m2m_long_link")
    public static class M2mLongLink {
        private Long ownerId;
        private Long targetId;

        public Long getOwnerId() {
            return ownerId;
        }

        public void setOwnerId(final Long ownerId) {
            this.ownerId = ownerId;
        }

        public Long getTargetId() {
            return targetId;
        }

        public void setTargetId(final Long targetId) {
            this.targetId = targetId;
        }
    }

    @Table("m2m_long_target")
    public static class M2mLongTarget {
        @Id
        private Long id;
        private String label;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    interface M2mLongOwnerDao extends Dao<M2mLongOwner, M2mLongOwnerDao> {
    }

    @Table("m2m_sb_owner")
    public static class M2mStringBuilderOwner {
        @Id
        private Long id;
        @JoinedBy({ "id = JoinInfoReviewFixesTest$M2mStringBuilderLink.ownerId", "JoinInfoReviewFixesTest$M2mStringBuilderLink.targetCode = code" })
        private List<M2mStringBuilderTarget> targets;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<M2mStringBuilderTarget> getTargets() {
            return targets;
        }

        public void setTargets(final List<M2mStringBuilderTarget> targets) {
            this.targets = targets;
        }
    }

    @Table("m2m_sb_link")
    public static class M2mStringBuilderLink {
        private Long ownerId;
        private StringBuilder targetCode;

        public Long getOwnerId() {
            return ownerId;
        }

        public void setOwnerId(final Long ownerId) {
            this.ownerId = ownerId;
        }

        public StringBuilder getTargetCode() {
            return targetCode;
        }

        public void setTargetCode(final StringBuilder targetCode) {
            this.targetCode = targetCode;
        }
    }

    @Table("m2m_sb_target")
    public static class M2mStringBuilderTarget {
        @Id
        private StringBuilder code;
        private String label;

        public StringBuilder getCode() {
            return code;
        }

        public void setCode(final StringBuilder code) {
            this.code = code;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    interface M2mStringBuilderOwnerDao extends Dao<M2mStringBuilderOwner, M2mStringBuilderOwnerDao> {
    }

    // --- Direct join whitespace & constructor-guard entities ---

    @Table("ws_child")
    public static class DirectWhitespaceChild {
        private Long ownerId;
        private String label;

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

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public List<DirectWhitespaceChild> getChildren() {
            return children;
        }

        public void setChildren(final List<DirectWhitespaceChild> children) {
            this.children = children;
        }

        public Map<Long, DirectWhitespaceChild> getChildByOwner() {
            return childByOwner;
        }

        public void setChildByOwner(final Map<Long, DirectWhitespaceChild> childByOwner) {
            this.childByOwner = childByOwner;
        }
    }

    interface StrictDirectOwnerDao extends Dao<DirectWhitespaceOwner, StrictDirectOwnerDao> {
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface LenientDirectOwnerDao extends Dao<DirectWhitespaceOwner, LenientDirectOwnerDao> {
    }

    @SuppressWarnings("rawtypes")
    public static class RawMapJoinOwner {
        private Long id;
        @JoinedBy("id = ownerId")
        private Map rawChildren;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Map getRawChildren() {
            return rawChildren;
        }

        public void setRawChildren(final Map rawChildren) {
            this.rawChildren = rawChildren;
        }
    }

    @SuppressWarnings("rawtypes")
    public static class RawCollectionJoinOwner {
        private Long id;
        @JoinedBy("id = ownerId")
        private Collection rawCollection;
        @JoinedBy("id = ownerId")
        private List rawList;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Collection getRawCollection() {
            return rawCollection;
        }

        public void setRawCollection(final Collection rawCollection) {
            this.rawCollection = rawCollection;
        }

        public List getRawList() {
            return rawList;
        }

        public void setRawList(final List rawList) {
            this.rawList = rawList;
        }
    }

    public static class NonBeanMapValueOwner {
        private Long id;
        @JoinedBy("id = ownerId")
        private Map<Long, String> labels;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Map<Long, String> getLabels() {
            return labels;
        }

        public void setLabels(final Map<Long, String> labels) {
            this.labels = labels;
        }
    }

    public static class MultiDotDirectJoinOwner {
        private Long id;
        @JoinedBy("MultiDotDirectJoinOwner..id = DirectWhitespaceChild.ownerId")
        private List<DirectWhitespaceChild> children;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<DirectWhitespaceChild> getChildren() {
            return children;
        }

        public void setChildren(final List<DirectWhitespaceChild> children) {
            this.children = children;
        }
    }

    @Table("m2m_ws_owner")
    public static class M2mWhitespaceOwner {
        @Id
        private Long id;
        @JoinedBy({ " id = JoinInfoReviewFixesTest$M2mLongLink . ownerId ", " JoinInfoReviewFixesTest$M2mLongLink . targetId = id " })
        private List<M2mLongTarget> targets;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<M2mLongTarget> getTargets() {
            return targets;
        }

        public void setTargets(final List<M2mLongTarget> targets) {
            this.targets = targets;
        }
    }

    @Table("m2m_md_owner")
    public static class M2mMultiDotOwner {
        @Id
        private Long id;
        @JoinedBy({ "id = JoinInfoReviewFixesTest$M2mLongLink..ownerId", "JoinInfoReviewFixesTest$M2mLongLink.targetId = id" })
        private List<M2mLongTarget> targets;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<M2mLongTarget> getTargets() {
            return targets;
        }

        public void setTargets(final List<M2mLongTarget> targets) {
            this.targets = targets;
        }
    }

    @Table("\"m2m_del = ?)\"")
    public static class M2mQuotedDeleteTarget {
        @Id
        private Long id;
        private String label;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    @Table("m2m_qdel_owner")
    public static class M2mQuotedDeleteOwner {
        @Id
        private Long id;
        @JoinedBy({ "id = JoinInfoReviewFixesTest$M2mLongLink.ownerId", "JoinInfoReviewFixesTest$M2mLongLink.targetId = id" })
        private List<M2mQuotedDeleteTarget> targets;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<M2mQuotedDeleteTarget> getTargets() {
            return targets;
        }

        public void setTargets(final List<M2mQuotedDeleteTarget> targets) {
            this.targets = targets;
        }
    }

    @Table("ws_child")
    public static class CountingMapChild {
        static final AtomicInteger CONSTRUCTED = new AtomicInteger();

        private Long ownerId;
        private String label;

        public CountingMapChild() {
            CONSTRUCTED.incrementAndGet();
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

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public Map<Long, CountingMapChild> getChildByOwner() {
            return childByOwner;
        }

        public void setChildByOwner(final Map<Long, CountingMapChild> childByOwner) {
            this.childByOwner = childByOwner;
        }
    }

    // --- String-keyed join entities for verifyOwnerKeys & Map verifyOwner capping ---

    @Table("str_child")
    public static class StringKeyChild {
        private String code;
        private String label;

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    @Table("str_owner")
    public static class StringKeyOwner {
        private String code;
        @JoinedBy("code = code")
        private List<StringKeyChild> children;
        @JoinedBy("code = code")
        private Map<String, StringKeyChild> childMap;

        public StringKeyOwner() {
        }

        public StringKeyOwner(final String code) {
            this.code = code;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }

        public List<StringKeyChild> getChildren() {
            return children;
        }

        public void setChildren(final List<StringKeyChild> children) {
            this.children = children;
        }

        public Map<String, StringKeyChild> getChildMap() {
            return childMap;
        }

        public void setChildMap(final Map<String, StringKeyChild> childMap) {
            this.childMap = childMap;
        }
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    interface LenientStringKeyOwnerDao extends Dao<StringKeyOwner, LenientStringKeyOwnerDao> {
    }

    private static Object invokeUnwrapping(final java.lang.reflect.Method method, final Object target, final Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (final InvocationTargetException e) {
            throw e.getTargetException();
        }
    }

    private static DataSource trackingDataSource(final DataSource delegate, final AtomicInteger nextCalls, final List<Integer> fetchSizes) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class }, (proxy, method, args) -> {
            final Object result = invokeUnwrapping(method, delegate, args);
            if ("getConnection".equals(method.getName()) && result instanceof final Connection conn) {
                return wrapConnection(conn, nextCalls, fetchSizes);
            }
            return result;
        });
    }

    private static Connection wrapConnection(final Connection delegate, final AtomicInteger nextCalls, final List<Integer> fetchSizes) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (proxy, method, args) -> {
            final Object result = invokeUnwrapping(method, delegate, args);
            if ("prepareStatement".equals(method.getName()) && result instanceof final PreparedStatement stmt) {
                return wrapStatement(stmt, nextCalls, fetchSizes);
            }
            return result;
        });
    }

    private static PreparedStatement wrapStatement(final PreparedStatement delegate, final AtomicInteger nextCalls, final List<Integer> fetchSizes) {
        return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] { PreparedStatement.class },
                (proxy, method, args) -> {
                    if ("setFetchSize".equals(method.getName()) && args != null && args.length == 1 && args[0] instanceof final Integer size) {
                        fetchSizes.add(size);
                    }
                    final Object result = invokeUnwrapping(method, delegate, args);
                    if ("executeQuery".equals(method.getName()) && result instanceof final ResultSet rs) {
                        return wrapResultSet(rs, nextCalls);
                    }
                    return result;
                });
    }

    private static ResultSet wrapResultSet(final ResultSet delegate, final AtomicInteger nextCalls) {
        return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class }, (proxy, method, args) -> {
            if ("next".equals(method.getName())) {
                nextCalls.incrementAndGet();
            }
            return invokeUnwrapping(method, delegate, args);
        });
    }

    @Test
    public void testManyToManyBatchSelectSqlUsesAliasSafeDeduplicationForAliasableTargetKeys() throws SQLException {
        final JoinInfo decimalJoin = JoinInfo.getPropJoinInfo(M2mDecimalOwnerDao.class, M2mDecimalOwner.class, "m2m_dec_owner", "targets");
        final JoinInfo binaryJoin = JoinInfo.getPropJoinInfo(M2mBinaryOwnerDao.class, M2mBinaryOwner.class, "m2m_bin_owner", "targets");
        final JoinInfo temporalJoin = JoinInfo.getPropJoinInfo(M2mTemporalOwnerDao.class, M2mTemporalOwner.class, "m2m_ts_owner", "targets");
        final JoinInfo stringBuilderJoin = JoinInfo.getPropJoinInfo(M2mStringBuilderOwnerDao.class, M2mStringBuilderOwner.class, "m2m_sb_owner", "targets");
        final JoinInfo longJoin = JoinInfo.getPropJoinInfo(M2mLongOwnerDao.class, M2mLongOwner.class, "m2m_long_owner", "targets");

        final String decimalSql = decimalJoin.batchSelectSqlPlan(PSC)._1.apply(null, 2);
        final String binarySql = binaryJoin.batchSelectSqlPlan(PSC)._1.apply(null, 2);
        final String temporalSql = temporalJoin.batchSelectSqlPlan(PSC)._1.apply(null, 2);
        final String stringBuilderSql = stringBuilderJoin.batchSelectSqlPlan(PSC)._1.apply(null, 2);
        final String longSql = longJoin.batchSelectSqlPlan(PSC)._1.apply(null, 2);

        assertTrue(decimalSql.contains("join_links_keys"), decimalSql);
        assertTrue(decimalSql.contains(" AS target_key"), decimalSql);
        assertTrue(binarySql.contains("join_links_keys"), binarySql);
        assertTrue(temporalSql.contains("join_links_keys"), temporalSql);
        assertTrue(DaoUtil.mayHaveKeyAliases(StringBuilder.class));
        assertTrue(stringBuilderSql.contains("join_links_keys"), stringBuilderSql);
        assertTrue(stringBuilderSql.contains(" AS target_key"), stringBuilderSql);
        assertFalse(longSql.contains("join_links_keys"), longSql);

        // Also verify the M2M batch delete SQL template splice produces a valid IN (...) clause.
        final String batchDeleteSql = decimalJoin.batchDeleteSqlPlan(PSC)._1.apply(3);
        assertTrue(batchDeleteSql.contains("IN (?, ?, ?)"), batchDeleteSql);

        // End-to-end execution on H2: distinct BigDecimal scales (1.0 vs 1.00) must not duplicate the target row.
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:m2m_dec_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection()) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE m2m_dec_owner (id BIGINT PRIMARY KEY)");
            JdbcUtil.executeUpdate(conn, "CREATE TABLE m2m_dec_target (code DECIMAL(10, 2) PRIMARY KEY, label VARCHAR(64))");
            JdbcUtil.executeUpdate(conn, "CREATE TABLE m2m_dec_link (owner_id BIGINT, target_code DECIMAL(10, 4))");
            JdbcUtil.executeUpdate(conn, "INSERT INTO m2m_dec_owner VALUES (1), (2)");
            JdbcUtil.executeUpdate(conn, "INSERT INTO m2m_dec_target VALUES (1.00, 'one'), (2.50, 'two-half')");
            JdbcUtil.executeUpdate(conn, "INSERT INTO m2m_dec_link VALUES (1, 1.0), (1, 1.00), (1, 1.000), (2, 2.5)");

            final M2mDecimalOwnerDao dao = JdbcUtil.createDao(M2mDecimalOwnerDao.class, ds);
            final M2mDecimalOwner owner1 = new M2mDecimalOwner(1L);
            final M2mDecimalOwner owner2 = new M2mDecimalOwner(2L);
            dao.loadJoinEntities(List.of(owner1, owner2), "targets");

            assertNotNull(owner1.getTargets());
            assertEquals(1, owner1.getTargets().size());
            assertEquals("one", owner1.getTargets().get(0).getLabel());
            assertEquals(1, owner2.getTargets().size());
            assertEquals("two-half", owner2.getTargets().get(0).getLabel());
        }
    }

    @Test
    public void testClassValueCacheSeparatesStrictAndLenientSlotsAndRejectsNullTableName() {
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

        // Package-private retention hooks remain callable no-ops for cross-module compatibility.
        JoinInfo.retainDaoJoinInfo(StrictDirectOwnerDao.class, DirectWhitespaceOwner.class, "ws_owner_1", strictFirst);
        JoinInfo.releaseDaoJoinInfo(StrictDirectOwnerDao.class, DirectWhitespaceOwner.class, "ws_owner_1", strictFirst);
        assertSame(strictFirst, JoinInfo.getEntityJoinInfo(StrictDirectOwnerDao.class, DirectWhitespaceOwner.class, "ws_owner_1"));
    }

    @Test
    public void testConstructorGuardsRawMapAndDirectJoinWhitespaceAroundDot() {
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
        assertTrue(m2mWsSql.contains("m2m_long_link") && m2mWsSql.contains("m2m_long_target"), m2mWsSql);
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
    public void testMapJoinLoadSingleCapsReadAtTwoRows() throws SQLException {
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
        final DataSource trackedDs = trackingDataSource(rawDs, nextCalls, fetchSizes);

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

    @Test
    public void testVerifyOwnerKeysFastPathWithDuplicateOwnersAndNullKeyAndCappedVerifyOwner() throws SQLException {
        final JdbcDataSource rawDs = new JdbcDataSource();
        rawDs.setURL("jdbc:h2:mem:verify_owner_fast_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = rawDs.getConnection()) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE str_child (code VARCHAR(32), label VARCHAR(64))");
            JdbcUtil.executeUpdate(conn, "INSERT INTO str_child VALUES ('A', 'alpha')");
            JdbcUtil.executeUpdate(conn, "INSERT INTO str_child VALUES ('abc', 'm1'), ('abc', 'm2'), ('abc', 'm3'), ('abc', 'm4')");
        }

        // Part 1: duplicate owners ("A", "A") + null key owner -> groups.size() == 1 == owners.size(),
        // so verifyOwnerKeys fast-paths without issuing any fallback probe via queryForOwners.
        final JoinInfo listJoin = JoinInfo.getPropJoinInfo(LenientStringKeyOwnerDao.class, StringKeyOwner.class, "str_owner", "children");
        final Tuple2<BiFunction<Collection<String>, Integer, String>, Jdbc.BiParametersSetter<PreparedStatement, Collection<?>>> batchPlan = listJoin
                .batchSelectSqlPlan(PSC);
        final StringKeyOwner a1 = new StringKeyOwner("A");
        final StringKeyOwner a2 = new StringKeyOwner("A");
        final StringKeyOwner missingKey = new StringKeyOwner(null);
        final List<StringKeyOwner> owners = List.of(a1, a2, missingKey);
        final AtomicInteger fallbackProbes = new AtomicInteger();

        try (PreparedQuery batchQuery = JdbcUtil.prepareQuery(rawDs, batchPlan._1.apply(null, owners.size()))) {
            batchQuery.setParameters(owners, batchPlan._2);
            listJoin.loadBatch(owners, batchQuery, subset -> {
                fallbackProbes.incrementAndGet();
                throw new AssertionError("Expected fast path without fallback probes, but got subset: " + subset);
            });
        }

        assertEquals(0, fallbackProbes.get());
        assertEquals(1, a1.getChildren().size());
        assertEquals("alpha", a1.getChildren().get(0).getLabel());
        assertEquals(1, a2.getChildren().size());
        assertEquals("alpha", a2.getChildren().get(0).getLabel());
        assertTrue(missingKey.getChildren().isEmpty());

        // Part 2: Map join batch verification via verifyOwner caps reads at 2 rows when alias triggers single-owner query.
        final JoinInfo mapJoin = JoinInfo.getPropJoinInfo(LenientStringKeyOwnerDao.class, StringKeyOwner.class, "str_owner", "childMap");
        final StringKeyOwner upperOwner = new StringKeyOwner("ABC");
        final AtomicInteger verifyNextCalls = new AtomicInteger();
        final List<Integer> verifyFetchSizes = Collections.synchronizedList(new ArrayList<>());
        final DataSource trackedDs = trackingDataSource(rawDs, verifyNextCalls, verifyFetchSizes);

        // Initial batch query returns lowercase 'abc' rows (simulating case-insensitive match for owner 'ABC'),
        // forcing verifyOwner to run a single-owner query that returns 4 rows.
        try (PreparedQuery initialQuery = JdbcUtil.prepareQuery(rawDs, "SELECT code, label FROM str_child WHERE code = 'abc'")) {
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> mapJoin.loadBatch(List.of(upperOwner), initialQuery, subset -> {
                        final PreparedQuery q = JdbcUtil.prepareQuery(trackedDs, "SELECT code, label FROM str_child WHERE code = 'abc'");
                        return q;
                    }));
            assertTrue(ex.getMessage().contains("childMap"), ex.getMessage());
        }
        assertEquals(2, verifyNextCalls.get(), "verifyOwner for Map joins must stop after reading 2 rows");
        assertTrue(verifyFetchSizes.contains(2), "Expected fetch size hint 2, got: " + verifyFetchSizes);
    }
}
