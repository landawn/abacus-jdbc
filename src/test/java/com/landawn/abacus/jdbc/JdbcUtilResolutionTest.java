package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;

import com.landawn.abacus.exception.UncheckedSQLException;

@Tag("base-test")
class JdbcUtilResolutionTest {

    @Test
    void getDBProductInfo_throwsUncheckedSqlExceptionOnNullMetaData() throws Exception {
        final Connection conn = mock(Connection.class);
        when(conn.getMetaData()).thenReturn(null);

        assertThrows(UncheckedSQLException.class, () -> JdbcUtil.getDBProductInfo(conn));
    }

    @Test
    void qualifiedIdentifierHonorsEscapedDelimitersAndWhitespaceBetweenParts() {
        final String name = " catalog . " + "\u2003".repeat(4096) + "[a.b]]c] . \"d\"\"e\" ";
        assertArrayEquals(new String[] { "catalog", "a.b]c", "d\"e" }, JdbcUtil.splitQualifiedSqlIdentifier(name, "table"));
        assertArrayEquals(new boolean[] { false, true, true }, SqlIdentifierUtil.explicitlyDelimitedIdentifierParts(name, 3));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.splitQualifiedSqlIdentifier(name + "x", "table"));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.splitQualifiedSqlIdentifier(name + ".extra", "table"));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.splitQualifiedSqlIdentifier("a. [b]]", "table"));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.splitQualifiedSqlIdentifier("a..b", "table"));
    }

    @Test
    void nestedSpringDataSourcesRejectRevisitedTargets() {
        final DataSource target = mock(DataSource.class);
        final TransactionAwareDataSourceProxy first = mock(TransactionAwareDataSourceProxy.class);
        final TransactionAwareDataSourceProxy second = new TransactionAwareDataSourceProxy(first);
        final TransactionAwareDataSourceProxy outer = new TransactionAwareDataSourceProxy(second);
        // An extra read escapes the cycle so a regression fails the assertion instead of hanging this test.
        when(first.getTargetDataSource()).thenReturn(second, target);

        assertThrows(IllegalStateException.class, () -> JdbcUtil.dataSourceOutsideSpringTransaction(outer));
        assertSame(target, JdbcUtil.dataSourceOutsideSpringTransaction(outer));
    }

    @Test
    void springDataSourceStopsAtSelfReferenceOrMissingTarget() {
        final TransactionAwareDataSourceProxy proxy = new TransactionAwareDataSourceProxy();
        assertSame(proxy, JdbcUtil.dataSourceOutsideSpringTransaction(proxy));
        proxy.setTargetDataSource(proxy);
        assertSame(proxy, JdbcUtil.dataSourceOutsideSpringTransaction(proxy));
    }

    @Test
    void retargetingAProxyResumesOnlyTheOriginalDataSource() {
        final DataSource original = mock(DataSource.class);
        final DataSource other = mock(DataSource.class);
        final TransactionAwareDataSourceProxy proxy = new TransactionAwareDataSourceProxy(original);

        try {
            JdbcUtil.runOutsideTransaction(other, () -> {
                JdbcUtil.runOutsideTransaction(proxy, () -> {
                    assertFalse(JdbcUtil.isSpringTransactionalUsed(original));
                    proxy.setTargetDataSource(other);
                });

                assertTrue(JdbcUtil.isSpringTransactionalUsed(original));
                assertFalse(JdbcUtil.isSpringTransactionalUsed(other));
            });
            assertTrue(JdbcUtil.isSpringTransactionalUsed(other));
        } finally {
            JdbcUtil.resumeSpringTransactional(original);
            JdbcUtil.resumeSpringTransactional(other);
        }
    }

    @Test
    void aBrokenProxyCannotMaskTheCommandFailureOrStrandTheLocalTransaction() {
        final JdbcDataSource original = new JdbcDataSource();
        original.setURL("jdbc:h2:mem:suspension_" + UUID.randomUUID());
        final TransactionAwareDataSourceProxy proxy = new TransactionAwareDataSourceProxy(original);
        final IllegalArgumentException commandFailure = new IllegalArgumentException("command");

        try (SqlTransaction transaction = JdbcUtil.beginTransaction(proxy)) {
            try {
                assertSame(commandFailure, assertThrows(IllegalArgumentException.class, () -> transaction.runOutsideTransaction(() -> {
                    // A second resolution in finally would hit a cycle before the transaction could be restored.
                    proxy.setTargetDataSource(new TransactionAwareDataSourceProxy(proxy));
                    throw commandFailure;
                })));
            } finally {
                proxy.setTargetDataSource(original);
            }

            assertTrue(JdbcUtil.isSpringTransactionalUsed(original));
            assertTrue(JdbcUtil.isInTransaction(proxy));
        } finally {
            JdbcUtil.resumeSpringTransactional(original);
        }
    }

    public record Parent(List<Child> children) {
    }

    public record Child(String name) {
    }

    @Test
    void nestedLabelsCacheResolvedPathsWithoutRetainingArbitraryMisses() throws ReflectiveOperationException {
        final String valid = "children.name";
        final String unknown = "children.unrelated";
        final var property = JdbcUtil.getSubPropInfo(Parent.class, valid);
        assertEquals("name", property.name);
        assertSame(property, JdbcUtil.getSubPropInfo(Parent.class, valid));
        assertNull(JdbcUtil.getSubPropInfo(Parent.class, "children..name"));
        assertNull(JdbcUtil.getSubPropInfo(Parent.class, "children."));
        assertNull(JdbcUtil.getSubPropInfo(Parent.class, unknown));
        assertNull(JdbcUtil.getSubPropInfo(Parent.class, "children.name.length"));

        final Map<?, ?> paths = nestedPropertyCache(Parent.class);
        assertSame(property, paths.get(valid));
        assertFalse(paths.containsKey(unknown));
        assertFalse(paths.containsKey("children.name.length"));
    }

    public record Node(Node parent, String name) {
    }

    @Test
    void validRecursivePathsAndCaseAliasesStayResolvableBeyondTheCacheLimits() throws ReflectiveOperationException {
        final var name = JdbcUtil.getSubPropInfo(Node.class, "parent.name");
        assertEquals("name", name.name);
        final Map<?, ?> paths = nestedPropertyCache(Node.class);
        final String longPath = "parent.".repeat(100) + "name";
        assertSame(name, JdbcUtil.getSubPropInfo(Node.class, longPath));
        assertFalse(paths.containsKey(longPath));

        // Every spelling below resolves to the same leaf, even after this class's cache fills.
        for (int i = 0; i < 1024; i++) {
            final StringBuilder alias = new StringBuilder();
            for (int bit = 0; bit < 10; bit++) {
                alias.append((i & (1 << bit)) == 0 ? "parent." : "PARENT.");
            }
            assertSame(name, JdbcUtil.getSubPropInfo(Node.class, alias.append("name").toString()));
        }

        assertEquals(JdbcUtil.DEFAULT_CACHE_CAPACITY, paths.size());
        assertSame(name, paths.get("parent.name"));
        assertSame(name, JdbcUtil.getSubPropInfo(Node.class, "PARENT.name"));
        assertFalse(paths.containsKey("PARENT.name"));
    }

    @Test
    void sharedParentBeanResolvesWithoutRetainingApplicationPropertyMetadata() throws ReflectiveOperationException {
        // A bootstrap-loaded bean stands in for a DTO shared by several deployments. The PropInfo class
        // belongs to this deployment and must not be attached to the longer-lived bean's ClassValue.
        assertEquals("width", JdbcUtil.getSubPropInfo(java.awt.Rectangle.class, "size.width").name);
        assertNull(nestedPropertyCache(java.awt.Rectangle.class));
    }

    private static Map<?, ?> nestedPropertyCache(final Class<?> entityClass) throws ReflectiveOperationException {
        final Field field = JdbcUtil.class.getDeclaredField("nestedProperties");
        field.setAccessible(true);
        final ClassValue<?> cache = (ClassValue<?>) field.get(null);
        return (Map<?, ?>) cache.get(entityClass);
    }

    public static class JoinedBeforeRegularEntity {
        @com.landawn.abacus.annotation.JoinedBy("id = parentId")
        private List<Child> joinedFirst;
        private Long id;
        private String keepMe;
        private String excludeMe;

        public List<Child> getJoinedFirst() {
            return joinedFirst;
        }

        public void setJoinedFirst(final List<Child> joinedFirst) {
            this.joinedFirst = joinedFirst;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getKeepMe() {
            return keepMe;
        }

        public void setKeepMe(final String keepMe) {
            this.keepMe = keepMe;
        }

        public String getExcludeMe() {
            return excludeMe;
        }

        public void setExcludeMe(final String excludeMe) {
            this.excludeMe = excludeMe;
        }
    }

    @Test
    void getUpdatePropNames_excludesJoinedByPropertyAppearingBeforeRegularProperties() {
        final java.util.Collection<String> names = JdbcUtil.getUpdatePropNames(JoinedBeforeRegularEntity.class, java.util.Set.of("excludeMe"));

        assertTrue(names.contains("keepMe"));
        assertFalse(names.contains("joinedFirst"));
        assertFalse(names.contains("excludeMe"));
    }

    public static class CompositeKeyBean {
        private long tenantId;
        private long entityId;

        public long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final long tenantId) {
            this.tenantId = tenantId;
        }

        public long getEntityId() {
            return entityId;
        }

        public void setEntityId(final long entityId) {
            this.entityId = entityId;
        }
    }

    public static class JavaxGeneratedCompositeEntity {
        @com.landawn.abacus.annotation.Id
        private long tenantId;
        @com.landawn.abacus.annotation.Id
        @javax.persistence.GeneratedValue
        private long entityId;

        public long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final long tenantId) {
            this.tenantId = tenantId;
        }

        public long getEntityId() {
            return entityId;
        }

        public void setEntityId(final long entityId) {
            this.entityId = entityId;
        }
    }

    public static class DuplicateAndThreeWayCollisionEntity {
        @com.landawn.abacus.annotation.Id
        @com.landawn.abacus.annotation.Column("SAME_COL")
        private Long id;
        @com.landawn.abacus.annotation.Column("SAME_COL")
        private Long duplicateCol;
        @com.landawn.abacus.annotation.Column("MIX_COL")
        private String mixUpper;
        @com.landawn.abacus.annotation.Column("mix_col")
        private String mixLower;
        @com.landawn.abacus.annotation.Column("Mix_Col")
        private String mixTitle;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Long getDuplicateCol() {
            return duplicateCol;
        }

        public void setDuplicateCol(final Long duplicateCol) {
            this.duplicateCol = duplicateCol;
        }

        public String getMixUpper() {
            return mixUpper;
        }

        public void setMixUpper(final String mixUpper) {
            this.mixUpper = mixUpper;
        }

        public String getMixLower() {
            return mixLower;
        }

        public void setMixLower(final String mixLower) {
            this.mixLower = mixLower;
        }

        public String getMixTitle() {
            return mixTitle;
        }

        public void setMixTitle(final String mixTitle) {
            this.mixTitle = mixTitle;
        }
    }

    public static class MappedSingleIdWithNonIdPropEntity {
        @com.landawn.abacus.annotation.Id
        @com.landawn.abacus.annotation.Column("user_id")
        private Long id;
        @com.landawn.abacus.annotation.Column("full_name")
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

    interface ResolutionTestDao
            extends com.landawn.abacus.jdbc.dao.CrudDao<JavaxGeneratedCompositeEntity, com.landawn.abacus.util.EntityId, ResolutionTestDao> {
    }

    @Test
    void idAccessors_compositeIdValidationAndSetterFallbackBranches() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getIdGeneratorGetterSetter(ResolutionTestDao.class, JavaxGeneratedCompositeEntity.class,
                com.landawn.abacus.util.NamingPolicy.SNAKE_CASE, null));

        final var entityIdAccessors = JdbcUtil.getIdGeneratorGetterSetter(ResolutionTestDao.class, JavaxGeneratedCompositeEntity.class,
                com.landawn.abacus.util.NamingPolicy.SNAKE_CASE, com.landawn.abacus.util.EntityId.class);
        final JavaxGeneratedCompositeEntity target1 = new JavaxGeneratedCompositeEntity();
        final CompositeKeyBean beanKey = new CompositeKeyBean();
        beanKey.setTenantId(10L);
        beanKey.setEntityId(20L);
        // isEntityId == true: passing a bean is logged and ignored instead of using the bean branch.
        entityIdAccessors._3.accept(beanKey, target1);
        assertEquals(0L, target1.getTenantId());
        assertEquals(0L, target1.getEntityId());

        // Single unlabeled generated key resolves to the @javax.persistence.GeneratedValue ID property.
        entityIdAccessors._3.accept(com.landawn.abacus.util.Seid.of("JavaxGeneratedCompositeEntity").set("GENERATED_KEY", 77L), target1);
        assertEquals(0L, target1.getTenantId());
        assertEquals(77L, target1.getEntityId());

        final var beanIdAccessors = JdbcUtil.getIdGeneratorGetterSetter(ResolutionTestDao.class, JavaxGeneratedCompositeEntity.class,
                com.landawn.abacus.util.NamingPolicy.SNAKE_CASE, CompositeKeyBean.class);
        final JavaxGeneratedCompositeEntity target2 = new JavaxGeneratedCompositeEntity();
        // !isEntityId: null and non-bean inputs are logged and ignored.
        beanIdAccessors._3.accept(null, target2);
        beanIdAccessors._3.accept("not-a-bean", target2);
        assertEquals(0L, target2.getTenantId());
        assertEquals(0L, target2.getEntityId());

        beanIdAccessors._3.accept(beanKey, target2);
        assertEquals(10L, target2.getTenantId());
        assertEquals(20L, target2.getEntityId());
    }

    @Test
    void idAccessors_handlesDuplicateColumnsThreeWayCaseCollisionsAndSingleIdLabelBranches() throws Exception {
        final var collisionAccessors = JdbcUtil.getIdGeneratorGetterSetter(ResolutionTestDao.class, DuplicateAndThreeWayCollisionEntity.class,
                com.landawn.abacus.util.NamingPolicy.SNAKE_CASE, Long.class);
        final java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
        when(rs.getObject(1)).thenReturn(11L);
        when(rs.getObject(2)).thenReturn(22L);
        assertEquals(11L, collisionAccessors._1.apply(rs, List.of("SAME_COL")));

        final var mappedAccessors = JdbcUtil.getIdGeneratorGetterSetter(ResolutionTestDao.class, MappedSingleIdWithNonIdPropEntity.class,
                com.landawn.abacus.util.NamingPolicy.SNAKE_CASE, Long.class);
        // Duplicate property-name labels keep the first position (propertyIndex != 0 on second "id").
        assertEquals(11L, mappedAccessors._1.apply(rs, List.of("id", "id")));
        // Empty label and non-ID property name before mapped column.
        assertEquals(22L, mappedAccessors._1.apply(rs, List.of("", "user_id")));
        assertEquals(22L, mappedAccessors._1.apply(rs, List.of("name", "user_id")));
        // Single empty label falls back to column 1; single non-ID property name ("name") returns null.
        assertEquals(11L, mappedAccessors._1.apply(rs, List.of("")));
        assertNull(mappedAccessors._1.apply(rs, List.of("name")));
        assertEquals(11L, mappedAccessors._1.apply(rs, List.of("GENERATED_KEY")));
    }
}
