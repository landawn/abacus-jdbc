package com.landawn.abacus.jdbc;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.stubbing.Answer;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.ReadOnly;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.annotation.NonDBOperation;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.JoinEntityHelper;
import com.landawn.abacus.jdbc.dao.NonUpdateDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.UncheckedDao;
import com.landawn.abacus.query.Filters;

import lombok.Data;

class DaoImplJoinRoutingTest extends TestBase {
    private static final ThreadLocal<DataSource> ROUTED_SOURCE = new ThreadLocal<>();
    private static final ThreadLocal<DataSource> CHILD_SOURCE = new ThreadLocal<>();
    private static final ThreadLocal<Runnable> DURING_CHILD_ROUTE = new ThreadLocal<>();
    private static final ThreadLocal<Integer> CHILD_PREPARATIONS = ThreadLocal.withInitial(() -> 0);
    private static final ThreadLocal<Map<DataSource, PreparedQuery>> QUERIES = ThreadLocal.withInitial(IdentityHashMap::new);

    @ParameterizedTest(name = "delete={0}, overload={1} (0=entity, 1=singleton, 2=batch)")
    @CsvSource({ "false,0", "false,1", "false,2", "true,0", "true,1", "true,2" })
    void joinOperation_overriddenDataSource_usesRegisteredDaoForActualSource(final boolean delete, final int sourceCount) throws SQLException {
        final DataSource constructionSource = dataSource();
        final DataSource actualSource = dataSource();
        final PreparedQuery constructionQuery = mock(PreparedQuery.class, RETURNS_SELF);
        final PreparedQuery actualQuery = mock(PreparedQuery.class, RETURNS_SELF);
        when(constructionQuery.list(Child.class)).thenReturn(List.of());
        when(actualQuery.list(Child.class)).thenReturn(List.of());
        when(actualQuery.query(ArgumentMatchers.<Jdbc.BiResultExtractor<Map<Object, List<Object>>>> any())).thenReturn(Map.of());
        when(constructionQuery.update()).thenReturn(71);
        when(actualQuery.update()).thenReturn(2);
        QUERIES.get().put(constructionSource, constructionQuery);
        QUERIES.get().put(actualSource, actualQuery);
        ROUTED_SOURCE.set(actualSource);

        try {
            JdbcUtil.createDao(ChildDao.class, constructionSource);
            JdbcUtil.createDao(ChildDao.class, actualSource);
            final ParentDao parentDao = JdbcUtil.createDao(ParentDao.class, constructionSource);
            final Parent first = new Parent();
            first.setId(1);
            final Parent second = new Parent();
            second.setId(2);
            final List<Parent> parents = sourceCount == 1 ? List.of(first) : List.of(first, second);

            if (delete) {
                assertEquals(2, sourceCount == 0 ? parentDao.deleteJoinEntities(first, "children") : parentDao.deleteJoinEntities(parents, "children"));
                verify(actualQuery).update();
                verify(constructionQuery, never()).update();
            } else {
                if (sourceCount == 0) {
                    parentDao.loadJoinEntities(first, "children", null);
                } else {
                    parentDao.loadJoinEntities(parents, "children", null);
                }
                assertEquals(List.of(), first.getChildren());
                if (sourceCount > 1) {
                    // Batch joins group rows in the extractor, before the query is closed.
                    assertEquals(List.of(), second.getChildren());
                    verify(actualQuery).query(ArgumentMatchers.<Jdbc.BiResultExtractor<?>> any());
                    verify(constructionQuery, never()).query(ArgumentMatchers.<Jdbc.BiResultExtractor<?>> any());
                } else {
                    verify(actualQuery).list(Child.class);
                    verify(constructionQuery, never()).list(Child.class);
                }
            }
        } finally {
            ROUTED_SOURCE.remove();
            QUERIES.remove();
        }
    }

    @Test
    void redeclaredJoinMethods_shareBuiltInOperationsWithErasedParentMethods() throws SQLException {
        final DataSource source = dataSource();
        final PreparedQuery query = mock(PreparedQuery.class, RETURNS_SELF);
        final Parent parent = new Parent();
        parent.setId(7);
        final Child child = new Child();
        child.setParentId(7);
        when(query.list(Child.class)).thenReturn(List.of(child), List.of());
        when(query.update()).thenReturn(1, 0);
        QUERIES.get().put(source, query);

        try {
            JdbcUtil.createDao(ChildDao.class, source);
            final RedeclaredParentDao dao = JdbcUtil.createDao(RedeclaredParentDao.class, source);
            final JoinEntityHelper<Parent, RedeclaredParentDao> inherited = dao;

            dao.loadJoinEntities(parent, "children", null);
            assertEquals(List.of(child), parent.getChildren());
            assertEquals(1, inherited.deleteJoinEntities(parent, "children"));
            inherited.loadJoinEntities(parent, "children", null);
            assertEquals(List.of(), parent.getChildren());
            assertEquals(0, dao.deleteJoinEntities(parent, "children"));
            verify(query, times(2)).list(Child.class);
            verify(query, times(2)).update();
        } finally {
            QUERIES.remove();
        }
    }

    @Test
    void loadJoinEntities_textAliasesUseTheRoutedDaoForSubsetAndIndividualChecks() throws SQLException {
        final DataSource construction = dataSource();
        final DataSource routed = dataSource();
        final PreparedQuery query = mock(PreparedQuery.class, RETURNS_SELF);
        final Parent exact = new Parent();
        exact.setCode("known");
        final Parent alias = new Parent();
        alias.setCode("alias");
        final Parent absent = new Parent();
        absent.setCode("absent");
        final Child match = new Child();
        match.setCode("known");
        final Map<Object, List<Object>> groups = new HashMap<>();
        groups.put("known", List.of(match));
        when(query.query(ArgumentMatchers.<Jdbc.BiResultExtractor<Map<Object, List<Object>>>> any())).thenReturn(groups);
        when(query.exists()).thenReturn(true);
        when(query.list(Child.class)).thenReturn(List.of(match), List.of());
        QUERIES.get().put(routed, query);
        ROUTED_SOURCE.set(routed);

        try {
            JdbcUtil.createDao(ChildDao.class, routed);
            final ParentDao dao = JdbcUtil.createDao(ParentDao.class, construction);

            dao.loadJoinEntities(List.of(exact, alias, absent), "byCode", List.of("code"));

            assertEquals(List.of(match), exact.getByCode());
            assertEquals(List.of(match), alias.getByCode());
            assertEquals(List.of(), absent.getByCode());
            verify(query).exists();
            verify(query, times(2)).list(Child.class);
        } finally {
            ROUTED_SOURCE.remove();
            QUERIES.remove();
        }
    }

    @Test
    void createDao_overlappingJoinRegistrationsCloseOnlyTheDiscardedCache() throws SQLException {
        final DataSource source = dataSource();
        final Jdbc.DefaultDaoCache discarded = mock(Jdbc.DefaultDaoCache.class);
        final Jdbc.DefaultDaoCache retained = mock(Jdbc.DefaultDaoCache.class);
        final AtomicReference<CachedParentDao> registered = new AtomicReference<>();

        try (var caches = mockStatic(Jdbc.DaoCache.class)) {
            // Complete the second creation between the first lookup and its attempt to register the proxy.
            caches.when(() -> Jdbc.DaoCache.create(JdbcUtil.DEFAULT_CACHE_CAPACITY, JdbcUtil.DEFAULT_CACHE_EVICT_DELAY)).thenAnswer(invocation -> {
                registered.set(JdbcUtil.createDao(CachedParentDao.class, source));
                return discarded;
            }).thenReturn(retained);

            final CachedParentDao dao = JdbcUtil.createDao(CachedParentDao.class, source);

            assertSame(registered.get(), dao);
            assertSame(dao, JdbcUtil.createDao(CachedParentDao.class, source));
            assertSame(source, dao.dataSource());
            verify(discarded).close();
            verify(retained, never()).close();
        }
    }

    @Test
    void emptyJoinBatches_validateThePropertyWithoutResolvingARoute() throws SQLException {
        final ParentDao dao = JdbcUtil.createDao(ParentDao.class, dataSource());
        final List<Parent> empty = List.of();

        dao.loadJoinEntities(empty, "children", null);
        assertEquals(0, dao.deleteJoinEntities(empty, "children"));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(empty, "missing", null));
        assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(empty, "missing"));
    }

    @ParameterizedTest(name = "target initially matches={0}")
    @ValueSource(booleans = { false, true })
    void loadJoinEntities_targetRouteChanges_rechecksWhetherRegisteredTargetMatches(final boolean initiallyMatches) throws SQLException {
        final DataSource source = dataSource();
        final DataSource otherSource = dataSource();
        final PreparedQuery sourceQuery = mock(PreparedQuery.class, RETURNS_SELF);
        final PreparedQuery otherQuery = mock(PreparedQuery.class, RETURNS_SELF);
        when(sourceQuery.list(Child.class)).thenReturn(List.of());
        when(otherQuery.list(Child.class)).thenReturn(List.of());
        QUERIES.get().put(source, sourceQuery);
        QUERIES.get().put(otherSource, otherQuery);
        ROUTED_SOURCE.set(source);
        CHILD_SOURCE.set(initiallyMatches ? source : otherSource);

        try {
            JdbcUtil.createDao(RoutedChildDao.class, otherSource);
            final ParentDao parentDao = JdbcUtil.createDao(ParentDao.class, source);
            final Parent parent = new Parent();
            parent.setId(1);
            parentDao.loadJoinEntities(parent, "children", null);
            assertEquals(initiallyMatches ? 1 : 0, CHILD_PREPARATIONS.get());
            CHILD_SOURCE.set(initiallyMatches ? otherSource : source);
            parentDao.loadJoinEntities(parent, "children", null);
            assertEquals(1, CHILD_PREPARATIONS.get(), "The routed target must be selected only while it matches the parent's source");
            verify(sourceQuery, times(2)).list(Child.class);
            verify(otherQuery, never()).list(Child.class);
        } finally {
            ROUTED_SOURCE.remove();
            CHILD_SOURCE.remove();
            CHILD_PREPARATIONS.remove();
            QUERIES.remove();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void loadJoinEntities_warnsOncePerRegistrationVersionAndRechecksRoutes(final boolean registerDuringLookup) throws SQLException {
        final DataSource source = dataSource();
        final DataSource otherSource = dataSource();
        final PreparedQuery sourceQuery = mock(PreparedQuery.class, RETURNS_SELF);
        when(sourceQuery.list(Child.class)).thenReturn(List.of());
        QUERIES.get().put(source, sourceQuery);
        ROUTED_SOURCE.set(source);
        CHILD_SOURCE.set(otherSource);

        final List<LogEvent> events = new ArrayList<>();
        final AbstractAppender appender = new AbstractAppender("join-dao-miss-capture", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(final LogEvent event) {
                if (event.getMessage().getFormattedMessage().contains("No Dao interface/instance found for join operations")
                        && event.getMessage().getFormattedMessage().contains("dataSourceId=" + System.identityHashCode(source) + ",")) {
                    events.add(event.toImmutable());
                }
            }
        };
        final org.apache.logging.log4j.core.Logger logger = (org.apache.logging.log4j.core.Logger) LogManager.getLogger(JdbcUtil.class);
        final Level previousLevel = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);

        try {
            JdbcUtil.createDao(RoutedChildDao.class, otherSource);
            final ParentDao parentDao = JdbcUtil.createDao(ParentDao.class, source);
            final Parent parent = new Parent();
            parent.setId(1);

            if (registerDuringLookup) {
                // Register another DAO between reading the version and completing the first unsuccessful scan.
                DURING_CHILD_ROUTE.set(() -> JdbcUtil.createDao(ChildDao.class, otherSource));
            }
            for (int i = 0; i < 3; i++) {
                parentDao.loadJoinEntities(parent, "children", null);
            }

            assertEquals(0, CHILD_PREPARATIONS.get());
            assertEquals(List.of(Level.WARN, registerDuringLookup ? Level.WARN : Level.DEBUG, Level.DEBUG), events.stream().map(LogEvent::getLevel).toList(),
                    "A miss from a stale scan must not suppress the first warning in the new registry");

            // The warning entry must not turn into a cached miss: the routed target is selected once it matches.
            CHILD_SOURCE.set(source);
            parentDao.loadJoinEntities(parent, "children", null);
            assertEquals(1, CHILD_PREPARATIONS.get());
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
            DURING_CHILD_ROUTE.remove();
            ROUTED_SOURCE.remove();
            CHILD_SOURCE.remove();
            CHILD_PREPARATIONS.remove();
            QUERIES.remove();
        }
    }

    @Test
    void loadJoinEntities_missForRetiredRoute_doesNotRetainDataSource() throws Exception {
        final ParentDao parentDao = JdbcUtil.createDao(ParentDao.class, dataSource());
        final WeakReference<DataSource> retired = loadOrphansThroughTransientRoute(parentDao);

        for (int attempt = 0; attempt < 50 && retired.get() != null; attempt++) {
            System.gc();
            Thread.sleep(20);
        }

        assertNull(retired.get(), "The join-DAO miss cache must not keep a retired routed data source reachable");
    }

    // Orphan has no DAO at all, so the miss is cached (no routed candidate can exist).
    private static WeakReference<DataSource> loadOrphansThroughTransientRoute(final ParentDao parentDao) throws SQLException {
        final DataSource transientSource = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "transient route";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        final PreparedQuery query = mock(PreparedQuery.class, RETURNS_SELF);
        when(query.list(Orphan.class)).thenReturn(List.of());
        QUERIES.get().put(transientSource, query);
        ROUTED_SOURCE.set(transientSource);

        try {
            final Parent parent = new Parent();
            parent.setId(1);
            parentDao.loadJoinEntities(parent, "orphans", null);
            verify(query).list(Orphan.class);
        } finally {
            ROUTED_SOURCE.remove();
            QUERIES.remove();
        }

        return new WeakReference<>(transientSource);
    }

    private static DataSource dataSource() throws SQLException {
        final DataSource source = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        when(metadata.getDatabaseProductName()).thenReturn("H2");
        when(metadata.getDatabaseProductVersion()).thenReturn("2");
        return source;
    }

    interface CachedParentDao extends ReadOnlyDao<Parent, CachedParentDao>, ReadOnlyJoinEntityHelper<Parent, CachedParentDao> {
        @CacheResult(enabled = true)
        default String findCode() {
            return "cached";
        }
    }

    interface RedeclaredParentDao extends Dao<Parent, RedeclaredParentDao>, JoinEntityHelper<Parent, RedeclaredParentDao> {
        @Override
        void loadJoinEntities(Parent parent, String property, Collection<String> selection) throws SQLException;

        @Override
        int deleteJoinEntities(Parent parent, String property) throws SQLException;
    }

    interface ParentDao extends Dao<Parent, ParentDao>, JoinEntityHelper<Parent, ParentDao> {
        @Override
        default DataSource dataSource() {
            return ROUTED_SOURCE.get();
        }

        @Override
        default PreparedQuery prepareQuery(final String sql) {
            return QUERIES.get().get(dataSource());
        }
    }

    interface RoutedChildDao extends Dao<Child, RoutedChildDao> {
        @Override
        default DataSource dataSource() {
            final Runnable onRoute = DURING_CHILD_ROUTE.get();
            if (onRoute != null) {
                DURING_CHILD_ROUTE.remove();
                onRoute.run();
            }
            return CHILD_SOURCE.get();
        }

        @Override
        default PreparedQuery prepareQuery(final String sql) {
            CHILD_PREPARATIONS.set(CHILD_PREPARATIONS.get() + 1);
            return QUERIES.get().get(dataSource());
        }
    }

    interface ChildDao extends Dao<Child, ChildDao> {
        @Override
        default PreparedQuery prepareQuery(final String sql) {
            return QUERIES.get().get(dataSource());
        }
    }

    @Data
    public static class Parent {
        private long id;
        private String code;
        @JoinedBy("code")
        private List<Child> byCode;
        @JoinedBy("id=parentId")
        private List<Child> children;
        @JoinedBy("id=parentId")
        private List<Orphan> orphans;
    }

    @Data
    public static class Child {
        private long parentId;
        private String code;
    }

    @Data
    public static class Orphan {
        private long parentId;
    }

    // ---- Join DAO retargeting (overridden targetEntityClass) ----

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

    static volatile Class<?> currentRetarget = RetargetEntityA.class;

    interface RetargetingDao extends CrudDao<RetargetBaseEntity, Long, RetargetingDao> {
        @SuppressWarnings({ "rawtypes", "unchecked" })
        @Override
        @NonDBOperation
        default Class<RetargetBaseEntity> targetEntityClass() {
            return (Class) currentRetarget;
        }
    }

    interface RetargetFixedDao extends CrudDao<RetargetFixedEntity, Long, RetargetFixedDao> {
    }

    interface RetargetFallbackDao extends CrudDao<RetargetFallbackEntity, Long, RetargetFallbackDao> {
    }

    @Nested
    class JoinDaoRetargetTests {
        @AfterEach
        void resetTarget() {
            currentRetarget = RetargetEntityA.class;
        }

        @Test
        void retargetedDao_switchFromAToB_isFollowedByBothLookups() throws Exception {
            final DataSource ds = mockMySqlDataSource();
            final RetargetingDao retargeting = DaoImpl.createDao(RetargetingDao.class, null, ds, PSC, null, null, null);
            final RetargetFallbackDao fallback = DaoImpl.createDao(RetargetFallbackDao.class, null, ds, PSC, null, null, null);

            currentRetarget = RetargetEntityA.class;
            assertSame(retargeting, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityA.class, ds, fallback));
            assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityB.class, ds, fallback));
            assertSame(retargeting, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityA.class, ds, fallback));
            assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityB.class, ds, fallback));

            assertFalse(joinEntityDaoPool().containsValue(retargeting), "a match of a retargetable DAO must not be cached");

            currentRetarget = RetargetEntityB.class;
            assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityA.class, ds, fallback), "A no longer routes to the DAO");
            assertSame(retargeting, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityB.class, ds, fallback), "B now routes to the DAO");

            currentRetarget = RetargetEntityA.class;
            assertSame(retargeting, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityA.class, ds, fallback));
            assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityB.class, ds, fallback));

            final Map<?, ?> misses = joinEntityDaoMisses();

            synchronized (misses) {
                assertEquals(Boolean.FALSE, missFor(misses, RetargetEntityB.class, ds));
            }
        }

        @Test
        void fixedTargetDao_isStillCached() throws Exception {
            final DataSource ds = mockMySqlDataSource();
            final RetargetingDao retargeting = DaoImpl.createDao(RetargetingDao.class, null, ds, PSC, null, null, null);
            final RetargetFixedDao fixed = DaoImpl.createDao(RetargetFixedDao.class, null, ds, PSC, null, null, null);
            final RetargetFallbackDao fallback = DaoImpl.createDao(RetargetFallbackDao.class, null, ds, PSC, null, null, null);

            assertSame(fixed, DaoImpl.getApplicableDaoForJoinEntity(RetargetFixedEntity.class, ds, fallback));
            assertTrue(joinEntityDaoPool().containsValue(fixed), "a fixed-target DAO match is cached");
            assertSame(fixed, DaoImpl.getApplicableDaoForJoinEntity(RetargetFixedEntity.class, ds, fallback));

            assertSame(retargeting, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityA.class, ds, fallback));
            assertFalse(joinEntityDaoPool().containsValue(retargeting));
        }

        @Test
        void missIsRememberedUnlessARetargetableDaoServesTheDataSource() throws Exception {
            final DataSource otherDs = mockMySqlDataSource();
            DaoImpl.createDao(RetargetingDao.class, null, otherDs, PSC, null, null, null);
            final DataSource ds = mockMySqlDataSource();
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

            currentRetarget = RetargetEntityB.class;
            assertSame(retargeting, DaoImpl.getApplicableDaoForJoinEntity(RetargetEntityB.class, ds, fallback));
        }

        @Test
        void aJoinMissDoesNotKeepAnApplicationClassLoaderAlive() throws Exception {
            final DataSource ds = mockMySqlDataSource();
            final RetargetFallbackDao fallback = DaoImpl.createDao(RetargetFallbackDao.class, null, ds, PSC, null, null, null);
            final WeakReference<ClassLoader> loader = recordMissingClass(ds, fallback);

            for (int attempt = 0; attempt < 50 && loader.get() != null; attempt++) {
                System.gc();
                Thread.sleep(20);
            }

            assertNull(loader.get(), "The miss cache must release a retired target class even while the fallback DAO and data source remain live");
            java.lang.ref.Reference.reachabilityFence(fallback);
        }

        private WeakReference<ClassLoader> recordMissingClass(final DataSource ds, final RetargetFallbackDao fallback) throws Exception {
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

        private Map<?, ?> joinEntityDaoPool() throws Exception {
            final Field field = DaoImpl.class.getDeclaredField("joinEntityDaoPool");
            field.setAccessible(true);
            return (Map<?, ?>) field.get(null);
        }

        private Map<?, ?> joinEntityDaoMisses() throws Exception {
            final Field field = DaoImpl.class.getDeclaredField("joinEntityDaoMisses");
            field.setAccessible(true);
            return (Map<?, ?>) field.get(null);
        }

        private Object missFor(final Map<?, ?> misses, final Class<?> entityClass, final DataSource ds) {
            return misses.get(new DaoImpl.JoinEntityDaoCacheKey(entityClass, ds, false));
        }

        private DataSource mockMySqlDataSource() throws SQLException {
            final DataSource ds = mock(DataSource.class);
            final Connection conn = mock(Connection.class);
            final DatabaseMetaData meta = mock(DatabaseMetaData.class);
            when(ds.getConnection()).thenReturn(conn);
            when(conn.getMetaData()).thenReturn(meta);
            when(meta.getDatabaseProductName()).thenReturn("MySQL");
            when(meta.getDatabaseProductVersion()).thenReturn("8.0");
            return ds;
        }
    }

    // ---- Join entity argument checks and routing snapshot isolation ----

    private static final ThreadLocal<Supplier<DataSource>> ARGUMENT_CHECK_ROUTE = new ThreadLocal<>();

    public interface OwnerDao extends UncheckedCrudDao<Owner, Long, OwnerDao>, UncheckedCrudJoinEntityHelper<Owner, Long, OwnerDao> {
    }

    public interface CheckedOwnerDao extends CrudDao<Owner, Long, CheckedOwnerDao>, CrudJoinEntityHelper<Owner, Long, CheckedOwnerDao> {
    }

    public interface RoutedOwnerDao extends CrudDao<Owner, Long, RoutedOwnerDao>, CrudJoinEntityHelper<Owner, Long, RoutedOwnerDao> {
        @Override
        default DataSource dataSource() {
            return ARGUMENT_CHECK_ROUTE.get().get();
        }
    }

    @DaoConfig(allowNullOrDefaultJoinKeys = true)
    public interface LenientOwnerDao extends UncheckedCrudDao<Owner, Long, LenientOwnerDao>, UncheckedCrudJoinEntityHelper<Owner, Long, LenientOwnerDao> {
    }

    public interface ItemDao extends UncheckedCrudDao<Item, Long, ItemDao> {
    }

    @Table("jac_owner")
    public static class Owner {
        @Id
        @ReadOnly
        private Long id;
        private String name;
        @JoinedBy("id=Item.ownerId")
        private List<Item> items;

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

        public List<Item> getItems() {
            return items;
        }

        public void setItems(final List<Item> items) {
            this.items = items;
        }
    }

    @Table("jac_item")
    public static class Item {
        @Id
        @ReadOnly
        private Long id;
        private Long ownerId;
        private String label;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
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

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    class JoinEntityArgumentCheckTests {
        private final JdbcDataSource h2DataSource = new JdbcDataSource();
        private Connection keeper;
        private OwnerDao ownerDao;
        private CheckedOwnerDao checkedOwnerDao;
        private LenientOwnerDao lenientOwnerDao;

        @BeforeAll
        void createDatabase() throws SQLException {
            h2DataSource.setURL("jdbc:h2:mem:dao_impl_join_entity_argument_check_" + System.nanoTime());
            keeper = h2DataSource.getConnection();

            try (Statement statement = keeper.createStatement()) {
                statement.execute("CREATE TABLE jac_owner (id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(64))");
                statement.execute("CREATE TABLE jac_item (id BIGINT AUTO_INCREMENT PRIMARY KEY, owner_id BIGINT, label VARCHAR(64))");
            }

            ownerDao = JdbcUtil.createDao(OwnerDao.class, h2DataSource);
            checkedOwnerDao = JdbcUtil.createDao(CheckedOwnerDao.class, h2DataSource);
            lenientOwnerDao = JdbcUtil.createDao(LenientOwnerDao.class, h2DataSource);
            JdbcUtil.createDao(ItemDao.class, h2DataSource);
        }

        @AfterAll
        void closeDatabase() throws SQLException {
            if (keeper != null) {
                try (Statement statement = keeper.createStatement()) {
                    statement.execute("SHUTDOWN");
                } finally {
                    keeper.close();
                }
            }
        }

        @BeforeEach
        void clearTables() throws SQLException {
            try (Statement statement = keeper.createStatement()) {
                statement.execute("TRUNCATE TABLE jac_owner RESTART IDENTITY");
                statement.execute("TRUNCATE TABLE jac_item RESTART IDENTITY");
            }
        }

        private Owner seedOwner(final String name, final int itemCount) throws SQLException {
            final Owner owner = new Owner();
            owner.setName(name);
            owner.setId(ownerDao.insert(owner));

            try (Statement statement = keeper.createStatement()) {
                for (int i = 0; i < itemCount; i++) {
                    statement.executeUpdate("INSERT INTO jac_item (owner_id, label) VALUES (" + owner.getId() + ", '" + name + "-" + i + "')");
                }
            }

            return owner;
        }

        private int itemCount() throws SQLException {
            return JdbcUtil.prepareQuery(keeper, "SELECT count(*) FROM jac_item").queryForInt().orElseThrow();
        }

        private IllegalArgumentException assertRejectedWithoutMarkingTheTransaction(final Executable call) throws SQLException {
            final SqlTransaction tran = JdbcUtil.beginTransaction(h2DataSource);

            try {
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call);

                assertEquals(SqlTransaction.Status.ACTIVE, tran.status(), "an argument error must not mark the caller's transaction rollback-only");
                tran.commit();

                return e;
            } finally {
                tran.rollbackIfNotCommitted();
            }
        }

        @ParameterizedTest
        @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
        void loadJoinEntitiesRoutingCannotReplaceARequestedOwner(final boolean cacheScope, final boolean batch) throws SQLException {
            final Owner requested = seedOwner("requested", 1);
            final Owner other = seedOwner("other", 1);
            final List<Owner> owners = new ArrayList<>(List.of(requested));
            if (batch) {
                owners.add(seedOwner("second", 1));
            }

            final RoutedOwnerDao dao = JdbcUtil.createDao(RoutedOwnerDao.class, h2DataSource);
            ARGUMENT_CHECK_ROUTE.set(() -> {
                owners.set(0, other);
                return h2DataSource;
            });
            try (var ignored = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
                dao.loadJoinEntities(owners, "items", null);
                assertEquals(other, owners.getFirst());
                assertNull(other.getItems());
                assertEquals("requested-0", requested.getItems().getFirst().getLabel());
                if (batch) {
                    assertEquals("second-0", owners.getLast().getItems().getFirst().getLabel());
                }
            } finally {
                ARGUMENT_CHECK_ROUTE.remove();
            }
        }

        @ParameterizedTest
        @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
        void loadJoinEntitiesRoutingCannotWidenAProjection(final boolean cacheScope, final boolean batch) throws SQLException {
            final Owner requested = seedOwner("requested", 1);
            final List<String> columns = new ArrayList<>(List.of("id"));
            final RoutedOwnerDao dao = JdbcUtil.createDao(RoutedOwnerDao.class, h2DataSource);
            ARGUMENT_CHECK_ROUTE.set(() -> {
                columns.clear();
                return h2DataSource;
            });
            try (var ignored = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
                if (batch) {
                    dao.loadJoinEntities(List.of(requested, seedOwner("second", 1)), "items", columns);
                } else {
                    dao.loadJoinEntities(requested, "items", columns);
                }
                assertTrue(columns.isEmpty());
                final Item item = requested.getItems().getFirst();
                assertNotNull(item.getId());
                assertEquals(requested.getId(), item.getOwnerId());
                assertNull(item.getLabel(), "Clearing the original list must not select an additional column");
            } finally {
                ARGUMENT_CHECK_ROUTE.remove();
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void batchGetRoutingCannotReplaceIdsOrChangeTheProjectionAndJoins(final boolean cacheScope) throws SQLException {
            final Owner requested = seedOwner("requested", 1);
            final Owner other = seedOwner("other", 1);
            final List<Long> ids = new ArrayList<>(List.of(requested.getId()));
            final List<String> columns = new ArrayList<>(List.of("id"));
            final List<Class<?>> joins = new ArrayList<>(List.of(Item.class));
            final RoutedOwnerDao dao = JdbcUtil.createDao(RoutedOwnerDao.class, h2DataSource);
            ARGUMENT_CHECK_ROUTE.set(() -> {
                ids.set(0, other.getId());
                columns.clear();
                joins.clear();
                return h2DataSource;
            });
            try (var ignored = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
                final Owner loaded = dao.batchGet(ids, columns, joins).getFirst();
                assertEquals(other.getId(), ids.getFirst());
                assertEquals(requested.getId(), loaded.getId());
                assertNull(loaded.getName());
                assertEquals("requested-0", loaded.getItems().getFirst().getLabel());
            } finally {
                ARGUMENT_CHECK_ROUTE.remove();
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void cacheScopeRoutingCannotDropJoinLoadProperties(final boolean ifAbsent) throws SQLException {
            final Owner owner = seedOwner("requested", 1);
            final List<String> names = new ArrayList<>(List.of("items"));
            final RoutedOwnerDao dao = JdbcUtil.createDao(RoutedOwnerDao.class, h2DataSource);
            ARGUMENT_CHECK_ROUTE.set(() -> {
                names.clear();
                return h2DataSource;
            });
            try (var ignored = JdbcUtil.openDaoCacheScope()) {
                if (ifAbsent) {
                    dao.loadJoinEntitiesIfAbsent(owner, names);
                } else {
                    dao.loadJoinEntities(owner, names);
                }
                assertTrue(names.isEmpty());
                assertEquals("requested-0", owner.getItems().getFirst().getLabel());
            } finally {
                ARGUMENT_CHECK_ROUTE.remove();
            }
        }

        @ParameterizedTest
        @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
        void deleteJoinEntitiesRoutingCannotReplaceARequestedOwner(final boolean cacheScope, final boolean batch) throws SQLException {
            final Owner requested = seedOwner("requested", 1);
            final Owner other = seedOwner("other", 1);
            final List<Owner> owners = new ArrayList<>(List.of(requested));
            if (batch) {
                owners.add(seedOwner("second", 1));
            }

            final RoutedOwnerDao dao = JdbcUtil.createDao(RoutedOwnerDao.class, h2DataSource);
            ARGUMENT_CHECK_ROUTE.set(() -> {
                owners.set(0, other);
                return h2DataSource;
            });
            try (var ignored = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
                assertEquals(batch ? 2 : 1, dao.deleteJoinEntities(owners, "items"));
                assertEquals(other, owners.getFirst());
                assertEquals(other.getId(), JdbcUtil.prepareQuery(keeper, "SELECT owner_id FROM jac_item").queryForLong().orElseThrow());
            } finally {
                ARGUMENT_CHECK_ROUTE.remove();
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void cacheScopeRoutingCannotDropJoinDeleteProperties(final boolean collection) throws SQLException {
            final Owner owner = seedOwner("requested", 1);
            final List<String> names = new ArrayList<>(List.of("items"));
            final RoutedOwnerDao dao = JdbcUtil.createDao(RoutedOwnerDao.class, h2DataSource);
            ARGUMENT_CHECK_ROUTE.set(() -> {
                names.clear();
                return h2DataSource;
            });
            try (var ignored = JdbcUtil.openDaoCacheScope()) {
                assertEquals(1, collection ? dao.deleteJoinEntities(List.of(owner), names) : dao.deleteJoinEntities(owner, names));
                assertTrue(names.isEmpty());
                assertEquals(0, itemCount());
            } finally {
                ARGUMENT_CHECK_ROUTE.remove();
            }
        }

        @Test
        void deleteJoinEntitiesWithANullElement_isRejectedBeforeTheTransactionScope() throws SQLException {
            final Owner seeded = seedOwner("a", 2);
            final List<Owner> withNull = Arrays.asList(seeded, null);

            final IllegalArgumentException unchecked = assertRejectedWithoutMarkingTheTransaction(() -> ownerDao.deleteJoinEntities(withNull, "items"));
            assertTrue(unchecked.getMessage().contains("entity"), unchecked.getMessage());
            assertEquals(2, itemCount(), "no item may be deleted");

            final IllegalArgumentException checked = assertRejectedWithoutMarkingTheTransaction(() -> checkedOwnerDao.deleteJoinEntities(withNull, "items"));
            assertTrue(checked.getMessage().contains("entity"), checked.getMessage());
            assertEquals(2, itemCount(), "no item may be deleted");

            assertEquals(2, ownerDao.deleteJoinEntities(Arrays.asList(seeded, seedOwner("b", 0)), "items"));
            assertEquals(0, itemCount());
        }

        @Test
        void deleteJoinEntitiesWithADisallowedNullJoinKey_isRejectedBeforeTheTransactionScope() throws SQLException {
            final Owner seeded = seedOwner("a", 2);
            final Owner withoutId = new Owner();
            withoutId.setName("no id");
            final List<Owner> withNullKey = Arrays.asList(seeded, withoutId);

            final IllegalArgumentException unchecked = assertRejectedWithoutMarkingTheTransaction(() -> ownerDao.deleteJoinEntities(withNullKey, "items"));
            assertTrue(unchecked.getMessage().contains("The join property value can't be null or default for property: id"), unchecked.getMessage());
            assertEquals(2, itemCount(), "no item may be deleted");

            final IllegalArgumentException checked = assertRejectedWithoutMarkingTheTransaction(() -> checkedOwnerDao.deleteJoinEntities(withNullKey, "items"));
            assertEquals(unchecked.getMessage(), checked.getMessage());
            assertEquals(2, itemCount(), "no item may be deleted");

            final IllegalArgumentException single = assertRejectedWithoutMarkingTheTransaction(() -> ownerDao.deleteJoinEntities(withoutId, "items"));
            assertEquals(single.getMessage(), unchecked.getMessage());

            final IllegalArgumentException one = assertRejectedWithoutMarkingTheTransaction(
                    () -> ownerDao.deleteJoinEntities(Arrays.asList(withoutId), "items"));
            assertEquals(single.getMessage(), one.getMessage());
            assertEquals(2, itemCount());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void singleOwnerWithADisallowedNullJoinKey_isRejectedBeforeRouting(final boolean delete) throws SQLException {
            final Owner withoutId = new Owner();
            final AtomicInteger routed = new AtomicInteger();
            final RoutedOwnerDao dao = JdbcUtil.createDao(RoutedOwnerDao.class, h2DataSource);
            ARGUMENT_CHECK_ROUTE.set(() -> {
                routed.incrementAndGet();
                return h2DataSource;
            });

            try {
                final IllegalArgumentException one = assertThrows(IllegalArgumentException.class, () -> {
                    if (delete) {
                        dao.deleteJoinEntities(List.of(withoutId), "items");
                    } else {
                        dao.loadJoinEntities(List.of(withoutId), "items", null);
                    }
                });
                assertEquals(0, routed.get(), "a one-element collection is rejected before the data source is chosen");

                final IllegalArgumentException single = assertThrows(IllegalArgumentException.class, () -> {
                    if (delete) {
                        dao.deleteJoinEntities(withoutId, "items");
                    } else {
                        dao.loadJoinEntities(withoutId, "items", null);
                    }
                });
                assertEquals(one.getMessage(), single.getMessage());
                assertEquals(0, routed.get(), "a single owner must be rejected before the data source is chosen, as a one-element collection is");
            } finally {
                ARGUMENT_CHECK_ROUTE.remove();
            }
        }

        @Test
        void deleteJoinEntitiesWithAnAllowedNullJoinKey_stillRuns() throws SQLException {
            final Owner seeded = seedOwner("a", 2);
            final Owner withoutId = new Owner();
            final SqlTransaction tran = JdbcUtil.beginTransaction(h2DataSource);

            try {
                assertEquals(2, lenientOwnerDao.deleteJoinEntities(Arrays.asList(seeded, withoutId), "items"));
                assertEquals(SqlTransaction.Status.ACTIVE, tran.status());
                tran.commit();
            } finally {
                tran.rollbackIfNotCommitted();
            }

            assertEquals(0, itemCount());
        }

        @Test
        void loadJoinEntitiesWithANullElementInALaterChunk_loadsNothing() throws SQLException {
            final List<Owner> owners = new ArrayList<>();

            for (int i = 0; i < JdbcUtil.DEFAULT_BATCH_SIZE + 5; i++) {
                owners.add(seedOwner("o" + i, i == 0 ? 2 : 0));
            }

            final List<Owner> withLateNull = new ArrayList<>(owners);
            withLateNull.set(JdbcUtil.DEFAULT_BATCH_SIZE + 2, null);

            final IllegalArgumentException unchecked = assertThrows(IllegalArgumentException.class, () -> ownerDao.loadJoinEntities(withLateNull, "items"));
            assertTrue(unchecked.getMessage().contains("entity"), unchecked.getMessage());
            assertNull(owners.get(0).getItems(), "the first chunk must not be loaded before the null element of the second one is rejected");

            final IllegalArgumentException checked = assertThrows(IllegalArgumentException.class,
                    () -> checkedOwnerDao.loadJoinEntities(withLateNull, "items"));
            assertTrue(checked.getMessage().contains("entity"), checked.getMessage());
            assertNull(owners.get(0).getItems());

            ownerDao.loadJoinEntities(owners, "items");
            assertNotNull(owners.get(0).getItems());
            assertEquals(2, owners.get(0).getItems().size());
            assertEquals(0, owners.get(JdbcUtil.DEFAULT_BATCH_SIZE + 2).getItems().size());
        }
    }

    // ---- Join statement failure translation ----

    interface DecoratingItemDao extends UncheckedDao<Item, DecoratingItemDao> {
        @Override
        default PreparedQuery prepareQuery(final String sql) {
            try {
                return UncheckedDao.super.prepareQuery(sql);
            } catch (final UncheckedSQLException e) {
                e.addSuppressed(new CancellationException("child cleanup"));
                throw e;
            }
        }
    }

    @Nested
    class JoinStatementFailureTests {
        @Tag("integration")
        @Test
        void registeringAnUncheckedChildKeepsStatementFailuresCheckedForCheckedJoins() throws SQLException {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:join_statement_" + System.nanoTime());

            try (Connection connection = ds.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE jac_owner (id BIGINT PRIMARY KEY, name VARCHAR(32))");
                statement.execute("INSERT INTO jac_owner VALUES (1, 'first'), (2, 'second')");
                final CheckedOwnerDao checked = JdbcUtil.createDao(CheckedOwnerDao.class, ds);
                final OwnerDao unchecked = JdbcUtil.createDao(OwnerDao.class, ds);
                final Owner first = checked.getOrNull(1L);
                final List<Owner> owners = List.of(first, checked.getOrNull(2L));
                final SQLException original = assertThrows(SQLException.class, () -> checked.loadJoinEntities(first, "items"));

                JdbcUtil.createDao(ItemDao.class, ds);
                final SQLException failure = assertThrows(SQLException.class, () -> checked.loadJoinEntities(first, Item.class));
                assertEquals(original.getSQLState(), failure.getSQLState());
                assertThrows(SQLException.class, () -> checked.getOrNull(1L, Item.class));
                assertThrows(SQLException.class, () -> checked.batchGet(List.of(1L, 2L), Item.class));
                assertThrows(SQLException.class, () -> checked.loadJoinEntities(List.of(first), "items"));
                assertThrows(SQLException.class, () -> checked.deleteJoinEntities(first, Item.class));
                assertThrows(SQLException.class, () -> checked.deleteJoinEntities(List.of(first), "items"));
                assertThrows(SQLException.class, () -> checked.deleteJoinEntities(owners, "items"));
                assertThrows(SQLException.class, () -> checked.loadJoinEntities(first, List.of("items"), Runnable::run));

                final UncheckedSQLException wrapped = assertThrows(UncheckedSQLException.class, () -> unchecked.getOrNull(1L, Item.class));
                assertEquals(original.getSQLState(), wrapped.getCause().getSQLState());
                assertThrows(UncheckedSQLException.class, () -> unchecked.deleteJoinEntities(owners, Item.class));

                try (var rows = checked.stream(null, Item.class, Filters.eq("id", 1L))) {
                    assertEquals(original.getSQLState(), assertThrows(UncheckedSQLException.class, rows::toList).getCause().getSQLState());
                }
                try (var rows = unchecked.stream(null, List.<Class<?>> of(Item.class), Filters.eq("id", 2L))) {
                    assertEquals(original.getSQLState(), assertThrows(UncheckedSQLException.class, rows::toList).getCause().getSQLState());
                }
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void uncheckedReadOverloadsTranslateAStatementFailureExactlyOnce(final boolean translated) {
            final OwnerDao dao = mock(OwnerDao.class, CALLS_REAL_METHODS);
            final SQLException failure = new SQLException("cannot read parent", "42000");
            final List<String> columns = null;
            final List<Class<?>> classes = List.of(Item.class);
            final List<Long> ids = List.of(1L, 2L);
            final var condition = Filters.eq("id", 1L);
            final Answer<?> fail = failingStatement(failure, translated);

            doAnswer(fail).when(dao).findFirst(columns, condition);
            doAnswer(fail).when(dao).findOnlyOne(columns, condition);
            doAnswer(fail).when(dao).list(columns, condition);
            doAnswer(fail).when(dao).getOrNull(1L);
            doAnswer(fail).when(dao).getOrNull(1L, columns);
            doAnswer(fail).when(dao).batchGet(ids, columns, 2);

            assertTranslated(failure, () -> dao.findFirst(columns, Item.class, condition), () -> dao.findFirst(columns, classes, condition),
                    () -> dao.findFirst(columns, true, condition), () -> dao.findOnlyOne(columns, Item.class, condition),
                    () -> dao.findOnlyOne(columns, classes, condition), () -> dao.findOnlyOne(columns, true, condition),
                    () -> dao.list(columns, Item.class, condition), () -> dao.list(columns, classes, condition), () -> dao.list(columns, true, condition));
            assertTranslated(failure, () -> dao.getOrNull(1L, Item.class), () -> dao.getOrNull(1L, true), () -> dao.getOrNull(1L, columns, Item.class),
                    () -> dao.getOrNull(1L, columns, classes), () -> dao.getOrNull(1L, columns, true), () -> dao.batchGet(ids, columns, Item.class, 2),
                    () -> dao.batchGet(ids, columns, classes, 2), () -> dao.batchGet(ids, columns, true, 2));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void uncheckedJoinOverloadsTranslateAChildStatementFailureExactlyOnce(final boolean translated) {
            final OwnerDao dao = mock(OwnerDao.class, CALLS_REAL_METHODS);
            doReturn(OwnerDao.class).when(dao).targetDaoInterface();
            doReturn(Owner.class).when(dao).targetEntityClass();
            doReturn("jac_owner").when(dao).targetTableName();
            doReturn(mock(DataSource.class)).when(dao).dataSource();
            final Owner owner = new Owner();
            owner.setId(1L);
            final List<Owner> owners = List.of(owner);
            final List<String> joins = List.of("items");
            final SQLException failure = new SQLException("cannot access child", "42000");
            final Answer<?> fail = failingStatement(failure, translated);
            doAnswer(fail).when(dao).loadJoinEntities(owner, "items", null);
            doAnswer(fail).when(dao).loadJoinEntities(owners, "items", null);
            doAnswer(fail).when(dao).deleteJoinEntities(owner, "items");
            doAnswer(fail).when(dao).deleteJoinEntities(owners, "items");

            assertTranslated(failure, () -> dao.loadJoinEntities(owner, Item.class), () -> dao.loadJoinEntities(owners, Item.class),
                    () -> dao.loadJoinEntities(owner, joins), () -> dao.loadJoinEntities(owners, joins),
                    () -> dao.loadJoinEntities(owner, joins, Runnable::run), () -> dao.loadJoinEntities(owners, joins, Runnable::run),
                    () -> dao.loadAllJoinEntities(owner), () -> dao.loadAllJoinEntities(owners), () -> dao.loadAllJoinEntities(owner, Runnable::run),
                    () -> dao.loadAllJoinEntities(owners, Runnable::run));
            assertTranslated(failure, () -> dao.loadJoinEntitiesIfAbsent(owner, Item.class), () -> dao.loadJoinEntitiesIfAbsent(owners, Item.class),
                    () -> dao.loadJoinEntitiesIfAbsent(owner, "items"), () -> dao.loadJoinEntitiesIfAbsent(owners, "items"),
                    () -> dao.loadJoinEntitiesIfAbsent(owner, joins), () -> dao.loadJoinEntitiesIfAbsent(owners, joins),
                    () -> dao.loadJoinEntitiesIfAbsent(owner, joins, Runnable::run), () -> dao.loadJoinEntitiesIfAbsent(owners, joins, Runnable::run),
                    () -> dao.loadAllJoinEntitiesIfAbsent(owner), () -> dao.loadAllJoinEntitiesIfAbsent(owners),
                    () -> dao.loadAllJoinEntitiesIfAbsent(owner, Runnable::run), () -> dao.loadAllJoinEntitiesIfAbsent(owners, Runnable::run));
            assertTranslated(failure, () -> dao.deleteJoinEntities(owner, Item.class), () -> dao.deleteJoinEntities(owners, Item.class),
                    () -> dao.deleteJoinEntities(owner, joins), () -> dao.deleteJoinEntities(owners, joins),
                    () -> dao.deleteJoinEntities(owner, joins, Runnable::run), () -> dao.deleteJoinEntities(owners, joins, Runnable::run),
                    () -> dao.deleteAllJoinEntities(owner), () -> dao.deleteAllJoinEntities(owners), () -> dao.deleteAllJoinEntities(owner, Runnable::run),
                    () -> dao.deleteAllJoinEntities(owners, Runnable::run));
        }

        private Answer<?> failingStatement(final SQLException failure, final boolean translated) {
            return invocation -> {
                if (translated) {
                    throw new UncheckedSQLException(failure);
                }
                throw failure;
            };
        }

        private void assertTranslated(final SQLException failure, final Runnable... calls) {
            for (final Runnable call : calls) {
                assertSame(failure, assertThrows(UncheckedSQLException.class, call::run).getCause());
            }
        }

        @Test
        void checkedJoinPreservesTheDriverExceptionAndFailuresSuppressedByTheChild() throws SQLException {
            final DataSource ds = mock(DataSource.class);
            final Connection connection = mock(Connection.class);
            final SQLException failure = new SQLException("cannot prepare");
            when(ds.getConnection()).thenReturn(connection);
            when(connection.prepareStatement(anyString())).thenThrow(failure);
            final CheckedOwnerDao parent = JdbcUtil.createDao(CheckedOwnerDao.class, ds);
            JdbcUtil.createDao(DecoratingItemDao.class, ds);
            final Owner owner = new Owner();
            owner.setId(1L);

            assertSame(failure, assertThrows(SQLException.class, () -> parent.loadJoinEntities(owner, "items")));
            assertEquals(1, failure.getSuppressed().length);
            assertInstanceOf(CancellationException.class, failure.getSuppressed()[0]);
        }

        @Test
        void uncheckedChildStillTranslatesConnectionAcquisitionForEitherParent() throws SQLException {
            final DataSource ds = mock(DataSource.class);
            final SQLException failure = new SQLException("no connection", "08001");
            when(ds.getConnection()).thenThrow(failure);
            final CheckedOwnerDao checked = JdbcUtil.createDao(CheckedOwnerDao.class, ds);
            final OwnerDao unchecked = JdbcUtil.createDao(OwnerDao.class, ds);
            JdbcUtil.createDao(ItemDao.class, ds);
            final Owner owner = new Owner();
            owner.setId(1L);

            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> checked.loadJoinEntities(owner, "items")).getCause());
            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> checked.deleteJoinEntities(owner, "items")).getCause());
            assertSame(failure, assertThrows(UncheckedSQLException.class, () -> unchecked.loadJoinEntities(owner, "items")).getCause());
        }
    }

    // ---- REQUIRES_NEW single-source pinning & join helper validation rules ----

    static final JdbcDataSource RN_FIRST = new JdbcDataSource();
    static final JdbcDataSource RN_SECOND = new JdbcDataSource();
    static final AtomicBoolean RN_ROUTING = new AtomicBoolean();
    static final AtomicInteger RN_DATA_SOURCE_CALLS = new AtomicInteger();

    @Table("rn_row")
    public static class Row {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    @Data
    @Table("batch_overflow")
    public static class RoutedScore {
        @Id
        private Long id;
        private int score;
    }

    public interface RoutingInsertDao extends CrudDao<Row, Long, RoutingInsertDao> {
        @Query("INSERT INTO rn_row (id) VALUES (:id)")
        Long addRow(Row row) throws SQLException;

        @Query(value = "INSERT INTO rn_row (id) VALUES (:id)", batch = true)
        List<Long> addRows(List<Row> rows) throws SQLException;

        @Query(value = "UPDATE rn_row SET id = id WHERE id = :id", batch = true)
        int updateRows(List<Row> rows) throws SQLException;

        @Override
        default DataSource dataSource() {
            return !RN_ROUTING.get() || RN_DATA_SOURCE_CALLS.incrementAndGet() == 1 ? RN_FIRST : RN_SECOND;
        }
    }

    public interface RoutingDao extends Dao<Row, RoutingDao> {
        @Override
        default DataSource dataSource() {
            if (!RN_ROUTING.get()) {
                return RN_FIRST;
            }
            return RN_DATA_SOURCE_CALLS.incrementAndGet() == 1 ? RN_FIRST : RN_SECOND;
        }

        @Transactional(propagation = Propagation.REQUIRES_NEW)
        default Object[] requiresNew(final Supplier<Object[]> work) {
            return work.get();
        }
    }

    interface RoutedJoinDao extends Dao<Parent, RoutedJoinDao>, JoinEntityHelper<Parent, RoutedJoinDao> {
        @Override
        default DataSource dataSource() {
            return !RN_ROUTING.get() || RN_DATA_SOURCE_CALLS.incrementAndGet() == 1 ? RN_FIRST : RN_SECOND;
        }
    }

    interface RoutedScoreDao extends CrudDao<RoutedScore, Long, RoutedScoreDao> {
        @Override
        default DataSource dataSource() {
            return !RN_ROUTING.get() || RN_DATA_SOURCE_CALLS.incrementAndGet() == 1 ? RN_FIRST : RN_SECOND;
        }
    }

    @Table("rn_parent")
    public static class RnParent {
        @Id
        private long id;
        @JoinedBy("id=parentId")
        private List<RnChild> children;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public List<RnChild> getChildren() {
            return children;
        }

        public void setChildren(final List<RnChild> children) {
            this.children = children;
        }
    }

    @Table("rn_child")
    public static class RnChild {
        @Id
        private long id;
        private long parentId;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public long getParentId() {
            return parentId;
        }

        public void setParentId(final long parentId) {
            this.parentId = parentId;
        }
    }

    public interface RnParentDao extends Dao<RnParent, RnParentDao> {
    }

    public interface RnParentCrudDao extends CrudDao<RnParent, Long, RnParentCrudDao> {
    }

    public interface DeleteHelperOnNonUpdateDao extends NonUpdateDao<RnParent, DeleteHelperOnNonUpdateDao>, JoinEntityHelper<RnParent, RnParentDao> {
    }

    public interface CrudHelperOnPlainDao extends Dao<RnParent, CrudHelperOnPlainDao>, CrudJoinEntityHelper<RnParent, Long, RnParentCrudDao> {
    }

    public interface HelperOnly extends JoinEntityHelper<RnParent, RnParentDao> {
    }

    public interface NotADao {
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    class RequiresNewRoutingAndJoinHelperRulesTests {
        private Connection firstKeeper;
        private Connection secondKeeper;

        @BeforeAll
        void createDatabases() throws SQLException {
            RN_FIRST.setURL("jdbc:h2:mem:requires_new_first_" + UUID.randomUUID());
            RN_SECOND.setURL("jdbc:h2:mem:requires_new_second_" + UUID.randomUUID());
            firstKeeper = RN_FIRST.getConnection();
            secondKeeper = RN_SECOND.getConnection();
        }

        @AfterAll
        void closeDatabases() throws SQLException {
            firstKeeper.close();
            secondKeeper.close();
        }

        @AfterEach
        void stopRouting() {
            RN_ROUTING.set(false);
        }

        @Test
        void requiresNewSuspendsAndBeginsOnTheSameDataSource() throws SQLException {
            final RoutingDao dao = JdbcUtil.createDao(RoutingDao.class, RN_FIRST);
            final SqlTransaction outer = JdbcUtil.beginTransaction(RN_FIRST);

            try {
                RN_DATA_SOURCE_CALLS.set(0);
                RN_ROUTING.set(true);

                final Object[] seen = dao.requiresNew(
                        () -> new Object[] { RN_DATA_SOURCE_CALLS.get(), JdbcUtil.isInTransaction(RN_FIRST), JdbcUtil.isInTransaction(RN_SECOND) });

                RN_ROUTING.set(false);

                assertEquals(1, seen[0], "dataSource() read once");
                assertTrue((Boolean) seen[1], "the new transaction is begun on the data source whose transaction was suspended");
                assertFalse((Boolean) seen[2], "no transaction on the data source of a second dataSource() call");
                assertTrue(JdbcUtil.isInTransaction(RN_FIRST), "the suspended transaction is resumed");
                assertFalse(JdbcUtil.isInTransaction(RN_SECOND));
            } finally {
                RN_ROUTING.set(false);
                outer.rollbackIfNotCommitted();
            }

            assertFalse(JdbcUtil.isInTransaction(RN_FIRST));
            assertFalse(JdbcUtil.isInTransaction(RN_SECOND));
        }

        @ParameterizedTest
        @ValueSource(strings = { "insert", "insertColumns", "insertSql", "batch", "batchColumns", "batchSql", "custom", "customBatch", "customUpdate", "save",
                "saveColumns", "saveSql", "delete", "deleteIds" })
        void writesUseOneSourceForRollbackAndStatements(final String mode) throws SQLException {
            for (final Connection keeper : List.of(firstKeeper, secondKeeper)) {
                JdbcUtil.executeUpdate(keeper, "CREATE TABLE IF NOT EXISTS rn_row (id BIGINT PRIMARY KEY)");
                JdbcUtil.executeUpdate(keeper, "DELETE FROM rn_row");
            }

            final RoutingInsertDao dao = JdbcUtil.createDao(RoutingInsertDao.class, RN_FIRST);
            final Row first = new Row();
            final Row second = new Row();
            first.setId(1L);
            second.setId(2L);
            final String sql = "INSERT INTO rn_row (id) VALUES (:id)";
            RN_DATA_SOURCE_CALLS.set(0);
            RN_ROUTING.set(true);

            try (SqlTransaction ignored = JdbcUtil.beginTransaction(RN_FIRST)) {
                switch (mode) {
                    case "insert" -> dao.insert(first);
                    case "insertColumns" -> dao.insert(first, List.of("id"));
                    case "insertSql" -> dao.insert(sql, first);
                    case "batch" -> dao.batchInsert(List.of(first, second), 1);
                    case "batchColumns" -> dao.batchInsert(List.of(first, second), List.of("id"), 1);
                    case "batchSql" -> dao.batchInsert(sql, List.of(first, second), 1);
                    case "save" -> dao.batchSave(List.of(first, second), 1);
                    case "saveColumns" -> dao.batchSave(List.of(first, second), List.of("id"), 1);
                    case "saveSql" -> dao.batchSave(sql, List.of(first, second), 1);
                    case "delete" -> dao.batchDelete(List.of(first, second), 1);
                    case "deleteIds" -> dao.batchDeleteByIds(List.of(1L, 2L), 1);
                    case "custom" -> dao.addRow(first);
                    case "customBatch" -> dao.addRows(List.of(first, second));
                    case "customUpdate" -> dao.updateRows(List.of(first, second));
                    default -> throw new AssertionError(mode);
                }
            }

            assertEquals(1, RN_DATA_SOURCE_CALLS.get());
            assertEquals(0, JdbcUtil.prepareQuery(firstKeeper, "SELECT COUNT(*) FROM rn_row").queryForInt().get());
            assertEquals(0, JdbcUtil.prepareQuery(secondKeeper, "SELECT COUNT(*) FROM rn_row").queryForInt().get());
        }

        @Test
        void joinDeleteUsesOneSourceForLookupAndEveryChunk() throws SQLException {
            final int count = JdbcUtil.DEFAULT_BATCH_SIZE + 1;
            for (final Connection keeper : List.of(firstKeeper, secondKeeper)) {
                JdbcUtil.executeUpdate(keeper, "CREATE TABLE IF NOT EXISTS orphan (parent_id BIGINT)");
                JdbcUtil.executeUpdate(keeper, "DELETE FROM orphan");
                JdbcUtil.executeUpdate(keeper, "INSERT INTO orphan VALUES (1), (" + count + ")");
            }
            final RoutedJoinDao dao = JdbcUtil.createDao(RoutedJoinDao.class, RN_FIRST);
            final var parents = java.util.stream.IntStream.rangeClosed(1, count).mapToObj(id -> {
                final var row = new Parent();
                row.setId(id);
                return row;
            }).toList();
            RN_DATA_SOURCE_CALLS.set(0);
            RN_ROUTING.set(true);
            try (SqlTransaction ignored = JdbcUtil.beginTransaction(RN_FIRST)) {
                assertEquals(2, dao.deleteJoinEntities(parents, "orphans"));
            }
            assertEquals(1, RN_DATA_SOURCE_CALLS.get());
            for (final Connection keeper : List.of(firstKeeper, secondKeeper)) {
                assertEquals(2, JdbcUtil.prepareQuery(keeper, "SELECT COUNT(*) FROM orphan").queryForInt().get());
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "update", "updateColumns", "mixedSave" })
        void routedBatchKeepsBothPreparedStatementsOnTheTransaction(final String mode) throws SQLException {
            for (final Connection keeper : List.of(firstKeeper, secondKeeper)) {
                JdbcUtil.executeUpdate(keeper, "CREATE TABLE IF NOT EXISTS batch_overflow (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, score INT)");
                JdbcUtil.executeUpdate(keeper, "DELETE FROM batch_overflow");
                JdbcUtil.executeUpdate(keeper, "INSERT INTO batch_overflow VALUES (10, 1), (20, 1)");
            }
            final RoutedScoreDao dao = JdbcUtil.createDao(RoutedScoreDao.class, RN_FIRST);
            final var first = new RoutedScore();
            final var second = new RoutedScore();
            first.setScore(2);
            second.setScore(3);
            final boolean mixed = mode.equals("mixedSave");
            first.setId(mixed ? null : 10L);
            second.setId(mixed ? 30L : 20L);
            RN_DATA_SOURCE_CALLS.set(0);
            RN_ROUTING.set(true);
            try (SqlTransaction ignored = JdbcUtil.beginTransaction(RN_FIRST)) {
                switch (mode) {
                    case "update" -> assertEquals(2, dao.batchUpdate(List.of(first, second), 1));
                    case "updateColumns" -> assertEquals(2, dao.batchUpdate(List.of(first, second), List.of("score"), 1));
                    case "mixedSave" -> dao.batchSave(List.of(first, second), 1);
                    default -> throw new AssertionError(mode);
                }
            }
            assertEquals(1, RN_DATA_SOURCE_CALLS.get());
            for (final Connection keeper : List.of(firstKeeper, secondKeeper)) {
                assertEquals(2, JdbcUtil.prepareQuery(keeper, "SELECT SUM(score) FROM batch_overflow").queryForInt().get());
            }
        }

        @Test
        void deleteCapableJoinHelperRequiresReadWriteDao() {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> JdbcUtil.createDao(DeleteHelperOnNonUpdateDao.class, RN_FIRST));

            assertTrue(e.getMessage().contains(DeleteHelperOnNonUpdateDao.class.getSimpleName()), e.getMessage());
            assertTrue(e.getMessage().contains("must also extend a corresponding read/write Dao interface"), e.getMessage());
        }

        @Test
        void crudJoinHelperRequiresCrudDao() {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(CrudHelperOnPlainDao.class, RN_FIRST));

            assertTrue(e.getMessage().contains(CrudHelperOnPlainDao.class.getSimpleName()), e.getMessage());
            assertTrue(e.getMessage().contains("must also extend a corresponding read/write Dao interface"), e.getMessage());
        }

        @SuppressWarnings({ "rawtypes", "unchecked" })
        @Test
        void joinHelperWithoutDaoBaseIsRejectedWithItsOwnMessage() {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao((Class) HelperOnly.class, RN_FIRST));

            assertTrue(e.getMessage().contains(HelperOnly.class.getSimpleName()), e.getMessage());
            assertTrue(e.getMessage().contains("extending JoinEntityHelper/CrudJoinEntityHelper must also extend a corresponding read Dao interface"),
                    e.getMessage());

            e = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao((Class) NotADao.class, RN_FIRST));

            assertTrue(e.getMessage().contains("'daoInterface' must extend DaoBase"), e.getMessage());
        }
    }

    // ---- Join empty/null collection handling & routed join DAO chunk pinning ----

    @Table("jr_pinned_parent")
    public static class PinnedParent {
        @Id
        private Long id;
        private String name;
        @JoinedBy("id=parentId")
        private List<PinnedChild> children;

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

        public List<PinnedChild> getChildren() {
            return children;
        }

        public void setChildren(final List<PinnedChild> children) {
            this.children = children;
        }
    }

    @Table("jr_pinned_child")
    public static class PinnedChild {
        @Id
        private Long id;
        private Long parentId;
        private String label;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Long getParentId() {
            return parentId;
        }

        public void setParentId(final Long parentId) {
            this.parentId = parentId;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    @Table("jr_unregistered_child")
    public static class UnregisteredChild {
        @Id
        private Long id;
        private Long parentId;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Long getParentId() {
            return parentId;
        }

        public void setParentId(final Long parentId) {
            this.parentId = parentId;
        }
    }

    @Table("jr_empty_parent")
    public static class EmptyCheckParent {
        @Id
        private long id;
        private String name;
        @JoinedBy("id = parentId")
        private List<UnregisteredChild> children;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public List<UnregisteredChild> getChildren() {
            return children;
        }

        public void setChildren(final List<UnregisteredChild> children) {
            this.children = children;
        }
    }

    public interface EmptyCheckParentDao extends com.landawn.abacus.jdbc.dao.UncheckedCrudDao<EmptyCheckParent, Long, EmptyCheckParentDao>,
            com.landawn.abacus.jdbc.dao.UncheckedCrudJoinEntityHelper<EmptyCheckParent, Long, EmptyCheckParentDao> {
    }

    static final ThreadLocal<DataSource> ROUTED_CHILD_DS_FIRST = new ThreadLocal<>();
    static final ThreadLocal<DataSource> ROUTED_CHILD_DS_SECOND = new ThreadLocal<>();
    static final AtomicBoolean ROUTED_CHILD_SWITCH = new AtomicBoolean();
    static final AtomicInteger ROUTED_CHILD_DS_CALLS = new AtomicInteger();

    public interface RoutedPinnedChildDao extends com.landawn.abacus.jdbc.dao.Dao<PinnedChild, RoutedPinnedChildDao> {
        @Override
        default DataSource dataSource() {
            if (!ROUTED_CHILD_SWITCH.get() || ROUTED_CHILD_DS_CALLS.incrementAndGet() == 1) {
                return ROUTED_CHILD_DS_FIRST.get();
            }
            return ROUTED_CHILD_DS_SECOND.get();
        }
    }

    public interface PinnedParentJoinDao extends com.landawn.abacus.jdbc.dao.Dao<PinnedParent, PinnedParentJoinDao>,
            com.landawn.abacus.jdbc.dao.JoinEntityHelper<PinnedParent, PinnedParentJoinDao> {
    }

    @Test
    @Tag("integration")
    void joinOpsHandleEmptyCollectionsWithoutRegisteredChildDaoAndRejectNullElements() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:jr_empty_check_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE jr_empty_parent (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            st.execute("CREATE TABLE jr_unregistered_child (id BIGINT PRIMARY KEY, parentId BIGINT)");

            final EmptyCheckParentDao parentDao = JdbcUtil.createDao(EmptyCheckParentDao.class, ds);
            assertDoesNotThrow(() -> parentDao.loadJoinEntities(Collections.emptyList(), UnregisteredChild.class));
            assertEquals(0, parentDao.deleteJoinEntities(Collections.emptyList(), UnregisteredChild.class));

            assertThrows(IllegalArgumentException.class, () -> parentDao.loadJoinEntities(Arrays.asList((EmptyCheckParent) null), UnregisteredChild.class));
            assertThrows(IllegalArgumentException.class, () -> parentDao.deleteJoinEntities(Arrays.asList((EmptyCheckParent) null), UnregisteredChild.class));
        }
    }

    @Test
    @Tag("integration")
    void joinLoadAndDelete_pinRoutedJoinDaoDataSourceAcrossAllChunks() throws SQLException {
        final JdbcDataSource firstDs = new JdbcDataSource();
        firstDs.setURL("jdbc:h2:mem:jr_pin_first_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        final JdbcDataSource secondDs = new JdbcDataSource();
        secondDs.setURL("jdbc:h2:mem:jr_pin_second_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

        try (Connection firstKeeper = firstDs.getConnection();
             Connection secondKeeper = secondDs.getConnection();
             Statement st1 = firstKeeper.createStatement();
             Statement st2 = secondKeeper.createStatement()) {
            st1.execute("CREATE TABLE jr_pinned_parent (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            st1.execute("CREATE TABLE jr_pinned_child (id BIGINT PRIMARY KEY, parent_id BIGINT, label VARCHAR(64))");
            st2.execute("CREATE TABLE jr_pinned_parent (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            st2.execute("CREATE TABLE jr_pinned_child (id BIGINT PRIMARY KEY, parent_id BIGINT, label VARCHAR(64))");

            final int count = JdbcUtil.DEFAULT_BATCH_SIZE + 1;
            st1.execute("INSERT INTO jr_pinned_child (id, parent_id, label) VALUES (1, 1, 'first'), (2, " + count + ", 'last')");

            ROUTED_CHILD_DS_FIRST.set(firstDs);
            ROUTED_CHILD_DS_SECOND.set(secondDs);
            ROUTED_CHILD_DS_CALLS.set(0);
            ROUTED_CHILD_SWITCH.set(false);

            try {
                JdbcUtil.createDao(RoutedPinnedChildDao.class, firstDs);
                final PinnedParentJoinDao parentDao = JdbcUtil.createDao(PinnedParentJoinDao.class, firstDs);

                final List<PinnedParent> owners = new ArrayList<>(count);
                for (int i = 1; i <= count; i++) {
                    final PinnedParent p = new PinnedParent();
                    p.setId((long) i);
                    p.setName("o" + i);
                    owners.add(p);
                }

                ROUTED_CHILD_SWITCH.set(true);
                parentDao.loadJoinEntities(owners, "children", null);

                assertEquals(1, owners.get(0).getChildren().size());
                assertEquals("first", owners.get(0).getChildren().get(0).getLabel());
                assertEquals(1, owners.get(count - 1).getChildren().size());
                assertEquals("last", owners.get(count - 1).getChildren().get(0).getLabel());

                ROUTED_CHILD_DS_CALLS.set(0);
                assertEquals(1, parentDao.deleteJoinEntities(owners.get(0), "children"));
            } finally {
                ROUTED_CHILD_SWITCH.set(false);
                ROUTED_CHILD_DS_FIRST.remove();
                ROUTED_CHILD_DS_SECOND.remove();
                st1.execute("SHUTDOWN");
                st2.execute("SHUTDOWN");
            }
        }
    }

    // ---- Join property validation, join-delete observer cache invalidation, and join cache selector branch coverage ----

    private static final ThreadLocal<DataSource> JOIN_OBS_ROUTED_DS = new ThreadLocal<>();

    public interface JoinDeleteObserverDefaultDao
            extends CrudDao<PinnedParent, Long, JoinDeleteObserverDefaultDao>, CrudJoinEntityHelper<PinnedParent, Long, JoinDeleteObserverDefaultDao> {
        default int deleteViaSuperExecutor(final PinnedParent entity, final java.util.concurrent.Executor exec, final Object extraArg) throws SQLException {
            return CrudJoinEntityHelper.super.deleteJoinEntities(entity, List.of("children"), exec);
        }
    }

    public interface RoutedJoinDeleteObserverDefaultDao extends CrudDao<PinnedParent, Long, RoutedJoinDeleteObserverDefaultDao>,
            CrudJoinEntityHelper<PinnedParent, Long, RoutedJoinDeleteObserverDefaultDao> {
        @Override
        default DataSource dataSource() {
            return JOIN_OBS_ROUTED_DS.get();
        }

        default int deleteViaSuperExecutor(final PinnedParent entity, final java.util.concurrent.Executor exec, final Object extraArg) throws SQLException {
            return CrudJoinEntityHelper.super.deleteJoinEntities(entity, List.of("children"), exec);
        }
    }

    public interface CacheableReadOnlyJoinDao extends com.landawn.abacus.jdbc.dao.ReadOnlyCrudDao<PinnedParent, Long, CacheableReadOnlyJoinDao>,
            com.landawn.abacus.jdbc.dao.ReadOnlyCrudJoinEntityHelper<PinnedParent, Long, CacheableReadOnlyJoinDao> {
    }

    @Test
    @Tag("integration")
    void singleEntityJoinOps_rejectUnknownJoinPropertyName() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:jr_unknown_prop_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE jr_pinned_parent (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            st.execute("CREATE TABLE jr_pinned_child (id BIGINT PRIMARY KEY, parent_id BIGINT, label VARCHAR(64))");

            final PinnedParentJoinDao dao = JdbcUtil.createDao(PinnedParentJoinDao.class, ds);
            final PinnedParent parent = new PinnedParent();
            parent.setId(1L);

            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(parent, "noSuchJoinProp", List.of("id")));
            assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(parent, "noSuchJoinProp"));

            st.execute("SHUTDOWN");
        }
    }

    @Test
    @Tag("integration")
    void defaultMethodCallingSuperExecutorDeleteJoinEntities_handlesCustomCacheRoutesUncacheableArgsAndSqlException() throws SQLException {
        final JdbcDataSource primaryDs = new JdbcDataSource();
        primaryDs.setURL("jdbc:h2:mem:jr_obs_pri_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        final JdbcDataSource secondaryDs = new JdbcDataSource();
        secondaryDs.setURL("jdbc:h2:mem:jr_obs_sec_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");

        try (Connection c1 = primaryDs.getConnection();
             Connection c2 = secondaryDs.getConnection();
             Statement st1 = c1.createStatement();
             Statement st2 = c2.createStatement()) {
            st1.execute("CREATE TABLE jr_pinned_parent (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            st1.execute("CREATE TABLE jr_pinned_child (id BIGINT PRIMARY KEY, parent_id BIGINT, label VARCHAR(64))");
            st2.execute("CREATE TABLE jr_pinned_parent (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            st2.execute("CREATE TABLE jr_pinned_child (id BIGINT PRIMARY KEY, parent_id BIGINT, label VARCHAR(64))");

            final List<String> refreshedKeys = Collections.synchronizedList(new ArrayList<>());
            final AtomicReference<RuntimeException> failureToThrow = new AtomicReference<>();

            final Jdbc.DaoCache customCache = new Jdbc.DaoCache() {
                @Override
                public Object get(final String cacheKey, final Object dao, final Object[] args,
                        final com.landawn.abacus.util.Tuple.Tuple3<java.lang.reflect.Method, com.landawn.abacus.util.ImmutableList<Class<?>>, Class<?>> methodSignature) {
                    return null;
                }

                @Override
                public boolean put(final String cacheKey, final Object result, final Object dao, final Object[] args,
                        final com.landawn.abacus.util.Tuple.Tuple3<java.lang.reflect.Method, com.landawn.abacus.util.ImmutableList<Class<?>>, Class<?>> methodSignature) {
                    return false;
                }

                @Override
                public boolean put(final String cacheKey, final Object result, final long liveTime, final long maxIdleTime, final Object dao,
                        final Object[] args,
                        final com.landawn.abacus.util.Tuple.Tuple3<java.lang.reflect.Method, com.landawn.abacus.util.ImmutableList<Class<?>>, Class<?>> methodSignature) {
                    return false;
                }

                @Override
                public void update(final String cacheKey, final Object result, final Object dao, final Object[] args,
                        final com.landawn.abacus.util.Tuple.Tuple3<java.lang.reflect.Method, com.landawn.abacus.util.ImmutableList<Class<?>>, Class<?>> methodSignature) {
                    refreshedKeys.add(cacheKey);
                    final RuntimeException ex = failureToThrow.get();
                    if (ex != null) {
                        throw ex;
                    }
                }

                @Override
                public void clear() {
                }
            };

            final java.util.concurrent.Executor directExec = Runnable::run;
            final PinnedParent parent = new PinnedParent();
            parent.setId(1L);

            final JoinDeleteObserverDefaultDao nonRoutedDao = JdbcUtil.createDao(JoinDeleteObserverDefaultDao.class, primaryDs);
            final RoutedJoinDeleteObserverDefaultDao routedDao = JdbcUtil.createDao(RoutedJoinDeleteObserverDefaultDao.class, primaryDs);

            try (JdbcUtil.DaoCacheScope ignored = JdbcUtil.openDaoCacheScope(customCache)) {
                // 1. Non-routed DAO (routedCacheIds == null) + serializable extraArg
                assertEquals(0, nonRoutedDao.deleteViaSuperExecutor(parent, directExec, "tag"));
                assertFalse(refreshedKeys.isEmpty());
                refreshedKeys.clear();

                // 2. Routed DAO pointing to primaryDataSource (source == primaryDataSource)
                JOIN_OBS_ROUTED_DS.set(primaryDs);
                assertEquals(0, routedDao.deleteViaSuperExecutor(parent, directExec, "tag"));
                assertFalse(refreshedKeys.isEmpty());
                refreshedKeys.clear();

                // 3. Routed DAO pointing to secondaryDataSource (routedCacheIds.get(source)) + uncacheable InputStream arg (key empty)
                JOIN_OBS_ROUTED_DS.set(secondaryDs);
                assertEquals(0, routedDao.deleteViaSuperExecutor(parent, directExec, new java.io.ByteArrayInputStream(new byte[] { 1 })));
                assertFalse(refreshedKeys.isEmpty());
                refreshedKeys.clear();

                // 4. Custom cache remove throws UncheckedSQLException -> unwrapped and rethrown as SQLException (L13079-L13080)
                failureToThrow.set(new UncheckedSQLException(new SQLException("cache-invalidate-sql-fail")));
                final SQLException sqlEx = assertThrows(SQLException.class, () -> nonRoutedDao.deleteViaSuperExecutor(parent, directExec, "tag"));
                assertEquals("cache-invalidate-sql-fail", sqlEx.getMessage());

                // 5. Custom cache remove throws non-SQL RuntimeException -> rethrown directly
                failureToThrow.set(new IllegalStateException("cache-invalidate-runtime-fail"));
                final IllegalStateException runtimeEx = assertThrows(IllegalStateException.class,
                        () -> nonRoutedDao.deleteViaSuperExecutor(parent, directExec, "tag"));
                assertEquals("cache-invalidate-runtime-fail", runtimeEx.getMessage());
            } finally {
                failureToThrow.set(null);
                JOIN_OBS_ROUTED_DS.remove();
                st1.execute("SHUTDOWN");
                st2.execute("SHUTDOWN");
            }
        }
    }

    @Test
    @Tag("integration")
    void joinCacheOperation_withNullAndFalseSelector_andDebugLoggingOnRepeatedMiss() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:jr_cache_sel_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE jr_pinned_parent (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            st.execute("CREATE TABLE jr_pinned_child (id BIGINT PRIMARY KEY, parent_id BIGINT, label VARCHAR(64))");
            st.execute("INSERT INTO jr_pinned_parent (id, name) VALUES (1, 'p1')");

            final CacheableReadOnlyJoinDao roDao = JdbcUtil.createDao(CacheableReadOnlyJoinDao.class, ds);
            // cacheableDao == true, localThreadCache == null, selected == null and selected == Boolean.FALSE
            assertThrows(IllegalArgumentException.class, () -> roDao.get(1L, (Class<?>) null));
            assertEquals("p1", roDao.get(1L, false).get().getName());
            assertEquals("p1", roDao.get(1L, true).get().getName());

            // Also cover JdbcUtil.logger.isDebugEnabled() branch on repeated join DAO miss with a routed candidate registered
            final org.apache.logging.log4j.core.Logger jdbcUtilLogger = (org.apache.logging.log4j.core.Logger) LogManager.getLogger(JdbcUtil.class);
            final Level prevLevel = jdbcUtilLogger.getLevel();
            jdbcUtilLogger.setLevel(Level.DEBUG);
            try {
                final PinnedParentJoinDao parentDao = JdbcUtil.createDao(PinnedParentJoinDao.class, ds);
                final JdbcDataSource otherDs = new JdbcDataSource();
                otherDs.setURL("jdbc:h2:mem:jr_miss_other_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
                ROUTED_CHILD_DS_FIRST.set(otherDs);
                ROUTED_CHILD_SWITCH.set(false);
                JdbcUtil.createDao(RoutedPinnedChildDao.class, otherDs);

                // First lookup logs WARN; second lookup with routed candidate logs DEBUG (L16395)
                assertSame(parentDao, DaoImpl.getApplicableDaoForJoinEntity(PinnedChild.class, ds, parentDao));
                assertSame(parentDao, DaoImpl.getApplicableDaoForJoinEntity(PinnedChild.class, ds, parentDao));
            } finally {
                jdbcUtilLogger.setLevel(prevLevel);
                ROUTED_CHILD_DS_FIRST.remove();
            }

            st.execute("SHUTDOWN");
        }
    }
}
