package com.landawn.abacus.jdbc;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.NonColumn;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Transient;
import com.landawn.abacus.query.AbstractQueryBuilder.SP;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.SqlBuilder;
import com.landawn.abacus.util.ImmutableList;

import lombok.Data;

class JoinInfoD3FixesTest extends TestBase {

    // ---- F104: many-to-many targeting unaliased entities with reserved SQL table names ----

    @Data
    @Table("user")
    public static class User {
        @Id
        private Long id;
        private String name;
    }

    @Data
    @Table("order")
    public static class Order {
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
        @JoinedBy("id = JoinInfoD3FixesTest$UserGroupLink.groupId, JoinInfoD3FixesTest$UserGroupLink.userId = id")
        private List<User> users;
        @JoinedBy("id = JoinInfoD3FixesTest$OrderGroupLink.groupId, JoinInfoD3FixesTest$OrderGroupLink.orderId = id")
        private List<Order> orders;
        @JoinedBy("id = JoinInfoD3FixesTest$UserGroupLink.groupId, JoinInfoD3FixesTest$UserGroupLink.userId = id")
        private List<PublicUser> publicUsers;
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

    // ---- F105: direct single-key joins whose referenced property matches SQL clause keywords or '$' ----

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

    // ---- F108: composite direct joins preserve trailing dialect suffix once ----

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

    // ---- F109: constructor rejects @Transient, @NonColumn, and @JoinedBy join keys ----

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
        @JoinedBy("id = JoinInfoD3FixesTest$InvalidLink.ownerId, JoinInfoD3FixesTest$InvalidLink.transientTargetId = id")
        private List<InvalidTarget> byTransientLink;
        @JoinedBy("id = JoinInfoD3FixesTest$InvalidLink.nonColumnOwnerId, JoinInfoD3FixesTest$InvalidLink.ownerId = id")
        private List<InvalidTarget> byNonColumnLink;
    }

    @ParameterizedTest
    @ValueSource(strings = { "byTransient", "byNonColumn", "byJoinedBy", "byTransientLink", "byNonColumnLink" })
    void constructorRejectsNonColumnReferencedAndMiddleJoinKeys(final String property) {
        final IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new JoinInfo(InvalidKeyOwner.class, "invalid_owner", property, false));
        assertTrue(error.getMessage().contains("not a mapped column"), error.getMessage());
    }

    // ---- F110: malformed SQL templates throw IllegalStateException instead of StringIndexOutOfBoundsException ----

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

    // ---- F111: scalar loadSingle sets fetchSize(1) ----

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

    // ---- F113: withMissingProps preserves caller-supplied duplicates consistently ----

    @Test
    void withMissingPropsPreservesDuplicateSelectedNamesInBothBranches() {
        final JoinInfo join = new JoinInfo(ScalarOwner.class, "scalar_owner", "firstChild", false);
        final String missingKeySql = join.selectSqlPlan(PSC)._1.apply(List.of("label", "label"));
        final String presentKeySql = join.selectSqlPlan(PSC)._1.apply(List.of("ownerId", "label", "label"));
        assertEquals("SELECT owner_id AS \"ownerId\", label AS \"label\", label AS \"label\" FROM scalar_child WHERE owner_id = ?", missingKeySql);
        assertEquals("SELECT owner_id AS \"ownerId\", label AS \"label\", label AS \"label\" FROM scalar_child WHERE owner_id = ?", presentKeySql);
    }
}
