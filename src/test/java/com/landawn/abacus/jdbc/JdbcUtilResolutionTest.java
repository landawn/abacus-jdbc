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
}
