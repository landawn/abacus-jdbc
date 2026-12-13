package com.landawn.abacus.jdbc;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.annotation.NonDBOperation;
import com.landawn.abacus.jdbc.dao.CrudDao;

/**
 * Regression tests: join-DAO resolution of a DAO whose overriding {@code targetEntityClass()} changes its answer, and the
 * JDK-compatible {@code toString()} of resolved nested parameterized types.
 */
public class DaoImplJoinDaoRetargetTest extends TestBase {

    public static class RetargetBaseEntity {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    public static class RetargetEntityA extends RetargetBaseEntity {
    }

    public static class RetargetEntityB extends RetargetBaseEntity {
    }

    public static class RetargetFixedEntity {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    public static class RetargetFallbackEntity {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    static volatile Class<?> currentTarget = RetargetEntityA.class;

    interface RetargetingDao extends CrudDao<RetargetBaseEntity, Long, RetargetingDao> {
        @SuppressWarnings({ "rawtypes", "unchecked" })
        @Override
        @NonDBOperation
        default Class<RetargetBaseEntity> targetEntityClass() {
            return (Class) currentTarget;
        }
    }

    interface RetargetFixedDao extends CrudDao<RetargetFixedEntity, Long, RetargetFixedDao> {
    }

    interface RetargetFallbackDao extends CrudDao<RetargetFallbackEntity, Long, RetargetFallbackDao> {
    }

    @AfterEach
    void resetTarget() {
        currentTarget = RetargetEntityA.class;
    }

    // BUG FIX: a match of a DAO overriding targetEntityClass() was cached (and a miss remembered) as for a fixed-target DAO,
    // so after its target switched from A to B, A still selected it and B still selected the fallback.
    @Test
    public void testRetargetedDao_switchFromAToB_isFollowedByBothLookups() throws Exception {
        final DataSource ds = mockDataSourceForDaoCreation();
        final RetargetingDao retargeting = DaoImpl.createDao(RetargetingDao.class, null, ds, PSC, null, null, null);
        final RetargetFallbackDao fallback = DaoImpl.createDao(RetargetFallbackDao.class, null, ds, PSC, null, null, null);

        currentTarget = RetargetEntityA.class;
        assertSame(retargeting, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityA.class, ds, fallback));
        assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityB.class, ds, fallback));
        // Repeated lookups (a cached match or miss would answer them).
        assertSame(retargeting, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityA.class, ds, fallback));
        assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityB.class, ds, fallback));

        assertFalse(joinEntityDaoPool().containsValue(retargeting), "a match of a retargetable DAO must not be cached");

        currentTarget = RetargetEntityB.class;
        assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityA.class, ds, fallback), "A no longer routes to the DAO");
        assertSame(retargeting, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityB.class, ds, fallback), "B now routes to the DAO");

        // And back again.
        currentTarget = RetargetEntityA.class;
        assertSame(retargeting, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityA.class, ds, fallback));
        assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityB.class, ds, fallback));

        // The misses only recorded their warning (FALSE): a TRUE entry would answer later lookups without a scan.
        final Map<?, ?> misses = joinEntityDaoMisses();

        synchronized (misses) {
            assertEquals(Boolean.FALSE, missFor(misses, RetargetEntityB.class, ds));
        }
    }

    // A fixed-target, fixed-source DAO is still cached, also while a retargetable DAO is registered.
    @Test
    public void testFixedTargetDao_isStillCached() throws Exception {
        final DataSource ds = mockDataSourceForDaoCreation();
        final RetargetingDao retargeting = DaoImpl.createDao(RetargetingDao.class, null, ds, PSC, null, null, null);
        final RetargetFixedDao fixed = DaoImpl.createDao(RetargetFixedDao.class, null, ds, PSC, null, null, null);
        final RetargetFallbackDao fallback = DaoImpl.createDao(RetargetFallbackDao.class, null, ds, PSC, null, null, null);

        assertSame(fixed, DaoImpl.getApplicableDaoForJoinEntity(RetargetFixedEntity.class, ds, fallback));
        assertTrue(joinEntityDaoPool().containsValue(fixed), "a fixed-target DAO match is cached");
        assertSame(fixed, DaoImpl.getApplicableDaoForJoinEntity(RetargetFixedEntity.class, ds, fallback));

        assertSame(retargeting, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityA.class, ds, fallback));
        assertFalse(joinEntityDaoPool().containsValue(retargeting));
    }

    // A miss is still remembered while only fixed-target DAOs (or retargetable DAOs bound to other data sources) are
    // registered, and only its warning is remembered once a retargetable DAO serves the data source.
    @Test
    public void testMissIsRememberedUnlessARetargetableDaoServesTheDataSource() throws Exception {
        final DataSource otherDs = mockDataSourceForDaoCreation();
        DaoImpl.createDao(RetargetingDao.class, null, otherDs, PSC, null, null, null);
        final DataSource ds = mockDataSourceForDaoCreation();
        final RetargetFallbackDao fallback = DaoImpl.createDao(RetargetFallbackDao.class, null, ds, PSC, null, null, null);

        assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityB.class, ds, fallback));
        final Map<?, ?> misses = joinEntityDaoMisses();

        synchronized (misses) {
            assertEquals(Boolean.TRUE, missFor(misses, RetargetEntityB.class, ds), "a miss with no retargetable DAO for ds is remembered");
        }

        final RetargetingDao retargeting = DaoImpl.createDao(RetargetingDao.class, null, ds, PSC, null, null, null);
        assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityB.class, ds, fallback));

        synchronized (misses) {
            assertEquals(Boolean.FALSE, missFor(misses, RetargetEntityB.class, ds), "only the warning is remembered");
        }

        currentTarget = RetargetEntityB.class;
        assertSame(retargeting, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityB.class, ds, fallback));
    }

    @Test
    void aJoinMissDoesNotKeepAnApplicationClassLoaderAlive() throws Exception {
        final DataSource ds = mockDataSourceForDaoCreation();
        final RetargetFallbackDao fallback = DaoImpl.createDao(RetargetFallbackDao.class, null, ds, PSC, null, null, null);
        final WeakReference<ClassLoader> loader = recordMissingClass(ds, fallback);

        for (int attempt = 0; attempt < 50 && loader.get() != null; attempt++) {
            System.gc();
            Thread.sleep(20);
        }

        assertNull(loader.get(), "The miss cache must release a retired target class even while the fallback DAO and data source remain live");
        java.lang.ref.Reference.reachabilityFence(fallback);
    }

    private static WeakReference<ClassLoader> recordMissingClass(final DataSource ds, final RetargetFallbackDao fallback) throws Exception {
        final ClassLoader loader = new ClassLoader(null) {
        };
        final Class<?> target = Proxy.newProxyInstance(loader, new Class<?>[] { Runnable.class }, (proxy, method, args) -> null).getClass();
        assertSame(loader, target.getClassLoader());
        assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(target, ds, fallback));

        final Map<?, ?> misses = joinEntityDaoMisses();
        synchronized (misses) {
            assertEquals(Boolean.TRUE, missFor(misses, target, ds));
        }
        return new WeakReference<>(loader);
    }

    private static Map<?, ?> joinEntityDaoPool() throws Exception {
        final Field field = DaoImpl.class.getDeclaredField("joinEntityDaoPool");
        field.setAccessible(true);
        return (Map<?, ?>) field.get(null);
    }

    private static Map<?, ?> joinEntityDaoMisses() throws Exception {
        final Field field = DaoImpl.class.getDeclaredField("joinEntityDaoMisses");
        field.setAccessible(true);
        return (Map<?, ?>) field.get(null);
    }

    private static Object missFor(final Map<?, ?> misses, final Class<?> entityClass, final DataSource ds) {
        return misses.get(new DaoImpl.JoinEntityDaoCacheKey(entityClass, ds, false));
    }

    private static DataSource mockDataSourceForDaoCreation() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);

        Mockito.when(ds.getConnection()).thenReturn(conn);
        Mockito.when(conn.getMetaData()).thenReturn(meta);
        Mockito.when(meta.getDatabaseProductName()).thenReturn("MySQL");
        Mockito.when(meta.getDatabaseProductVersion()).thenReturn("8.0");

        return ds;
    }

    // ---------------------------------------------------------------------------------------------------------------
    // ResolvedParameterizedType.toString(): the JDK's format, including the resolved owner's type arguments
    // ---------------------------------------------------------------------------------------------------------------

    public static class Outer<T> {
        public class Inner<U> {
        }
    }

    interface GenericTypes<T> {
        Outer<T>.Inner<Long> nestedWithOwnerArg();

        Outer<String>.Inner<T> nestedWithInnerArg();

        Map.Entry<T, Long> entryOfPlainOwner();

        List<T> topLevel();
    }

    interface ReferenceTypes {
        Outer<String>.Inner<Long> nestedWithOwnerArg();

        Outer<String>.Inner<String> nestedWithInnerArg();

        Map.Entry<String, Long> entryOfPlainOwner();

        List<String> topLevel();
    }

    // BUG FIX: the resolved Outer<T>.Inner<Long> (T = String) was named "...$Outer$Inner<java.lang.Long>", dropping the owner's
    // type argument, where the JDK names "...$Outer<java.lang.String>$Inner<java.lang.Long>".
    @Test
    public void testResolvedParameterizedTypeToString_matchesTheJdk() throws Exception {
        final TypeVariable<?> t = GenericTypes.class.getTypeParameters()[0];
        final Map<TypeVariable<?>, Type> bindings = Map.of(t, String.class);

        for (final String name : List.of("nestedWithOwnerArg", "nestedWithInnerArg", "entryOfPlainOwner", "topLevel")) {
            final Type declared = GenericTypes.class.getMethod(name).getGenericReturnType();
            final Type resolved = DaoImpl.resolveBoundTypeDeeply(declared, bindings);
            final Type jdk = ReferenceTypes.class.getMethod(name).getGenericReturnType();

            assertNotSame(declared, resolved, name);
            assertEquals(jdk, resolved, name);
            assertEquals(jdk.toString(), resolved.toString(), name);
            assertEquals(jdk.getTypeName(), resolved.getTypeName(), name);
        }

        final String outerName = Outer.class.getName();
        assertEquals(outerName + "<java.lang.String>$Inner<java.lang.Long>",
                DaoImpl.resolveBoundTypeDeeply(GenericTypes.class.getMethod("nestedWithOwnerArg").getGenericReturnType(), bindings).toString());
        assertEquals("java.util.Map$Entry<java.lang.String, java.lang.Long>",
                DaoImpl.resolveBoundTypeDeeply(GenericTypes.class.getMethod("entryOfPlainOwner").getGenericReturnType(), bindings).toString());
        assertEquals("java.util.List<java.lang.String>",
                DaoImpl.resolveBoundTypeDeeply(GenericTypes.class.getMethod("topLevel").getGenericReturnType(), bindings).toString());
    }
}
