package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.BindList;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.annotation.SqlFragmentList;
import com.landawn.abacus.jdbc.annotation.SqlScript;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.JoinEntityHelper;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateCrudDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Strings;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.util.stream.Stream;
import com.landawn.abacus.util.u;

@TestInstance(Lifecycle.PER_CLASS)
@Tag("integration")
public class DaoImplDeepReviewTest extends TestBase {

    @Table("dr_user")
    public static class DrUser {
        @Id
        private long id;
        private String name;
        @JoinedBy("id = parentId")
        private List<DrChild> children;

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

        public List<DrChild> getChildren() {
            return children;
        }

        public void setChildren(final List<DrChild> children) {
            this.children = children;
        }
    }

    @Table("dr_child")
    public static class DrChild {
        @Id
        private long id;
        private long parentId;
        private String label;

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

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    @Table("dr_special")
    public static class DrSpecialEntity {
        @Id
        private long id;
        private String name;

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
    }

    @Table("dr_bin_entity")
    public static class DrBinEntity {
        @Id
        private byte[] id;
        private String name;

        public byte[] getId() {
            return id == null ? null : id.clone();
        }

        public void setId(final byte[] id) {
            this.id = id == null ? null : id.clone();
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface BaseGenericCustomDao<T, ID> {
        @Query("SELECT id, name FROM dr_user WHERE id = :targetId")
        T findCustomEntity(@Bind("targetId") ID id);

        @Query("SELECT id, name FROM dr_user ORDER BY id ;   \n ")
        List<T> listCustomEntities();

        @Query("SELECT id, name FROM dr_user WHERE id = :id")
        u.Optional<T> findOptionalEntity(@Bind("id") ID id);

        @Query("SELECT id FROM dr_user WHERE name = :lookupName")
        ID findIdByUserName(@Bind("lookupName") String name);

        @Query(value = "SELECT id FROM dr_user WHERE :now IS NOT NULL AND name = :singleName AND name = :singleName", collectionAsSingleParameter = true, injectCurrentTimeParameters = true)
        ID findIdByRepeatedSingleNamedParam(String name);
    }

    public interface DrUserDao
            extends UncheckedCrudDao<DrUser, Long, DrUserDao>, UncheckedCrudJoinEntityHelper<DrUser, Long, DrUserDao>, BaseGenericCustomDao<DrUser, Long> {
    }

    // A generic intermediate interface whose @Query parameters are declared by the interface's type variables: the parameter
    // types must be resolved through the DAO's type arguments (DrUser / Map / EntityId) to be bound as bean / Map / EntityId.
    public interface GenericParamBase<T, P, K> {
        @Query("INSERT INTO dr_user (id, name) VALUES (:id, :name)")
        void insertOne(T entity);

        @Query("SELECT name FROM dr_user WHERE id = :id")
        String findNameByKey(K key);

        @Query("SELECT name FROM dr_user WHERE id = :id AND name = :name")
        String findNameByParams(P params);
    }

    public interface DrGenericParamDao extends UncheckedCrudDao<DrUser, Long, DrGenericParamDao>, GenericParamBase<DrUser, Map<String, Object>, EntityId> {
    }

    public interface DrUniqueNameDao extends UncheckedCrudDao<DrUser, Long, DrUniqueNameDao> {
        // "findOnlyOne" name prefix, but a Stream return: dispatched as a multi-row query, not a unique one.
        @Query("SELECT id, name FROM dr_user WHERE id >= :minId")
        Stream<DrUser> findOnlyOneOrMoreFromId(@Bind("minId") long minId);

        // A Collection return with a single-query prefix maps the one row to a collection: still a unique query.
        @Query("SELECT id, name FROM dr_user WHERE id = :id")
        List<Object> findOnlyOneRowAsList(@Bind("id") long id);

        @Query("SELECT id, name FROM dr_user WHERE id = :id")
        DrUser findOnlyOneById(@Bind("id") long id);

        // "queryForUnique" name prefix with a single-value return: a unique query.
        @Query("SELECT name FROM dr_user WHERE id = :id")
        String queryForUniqueName(@Bind("id") long id);

        @Query("SELECT name FROM dr_user WHERE id = :id")
        u.Optional<String> queryForUniqueNameIfPresent(@Bind("id") long id);

        // "queryForUnique" is no single-query prefix (see DaoImpl.singleQueryPrefix): a Collection return is a list query.
        @Query("SELECT name FROM dr_user WHERE id >= :minId ORDER BY id")
        List<String> queryForUniqueNamesFromId(@Bind("minId") long minId);
    }

    public interface DrChildDao extends UncheckedCrudDao<DrChild, Long, DrChildDao> {
    }

    public interface DrBinEntityDao extends UncheckedCrudDao<DrBinEntity, byte[], DrBinEntityDao> {
    }

    @CacheResult(enabled = true)
    public interface EncodedTableCacheDao extends UncheckedNonUpdateCrudDao<DrSpecialEntity, Long, EncodedTableCacheDao> {
        @Query("SELECT name FROM \"dr#hash%tbl\" WHERE id = :id")
        String findCachedName(@Bind("id") long id);

        @RefreshCache
        @Query("INSERT INTO \"dr#hash%tbl\" (id, name) VALUES (:id, :name)")
        int insertRaw(@Bind("id") long id, @Bind("name") String name);
    }

    public interface InvalidSysTimeBindDao extends CrudDao<DrUser, Long, InvalidSysTimeBindDao> {
        @Query(value = "SELECT name FROM dr_user WHERE id > 0 AND :now IS NOT NULL", injectCurrentTimeParameters = true)
        List<String> findAt(@Bind("now") Timestamp now) throws SQLException;
    }

    public interface ValidExplicitSysTimeBindDao extends UncheckedCrudDao<DrUser, Long, ValidExplicitSysTimeBindDao> {
        @Query(value = "SELECT name FROM dr_user WHERE :now IS NOT NULL ORDER BY id", injectCurrentTimeParameters = false)
        List<String> findAt(@Bind("now") Timestamp now);
    }

    public interface GenericStreamBase<S> {
        @Transactional
        default S openInvalidTransactionalStream() {
            return null;
        }
    }

    public interface InvalidGenericTransactionalStreamDao
            extends UncheckedCrudDao<DrUser, Long, InvalidGenericTransactionalStreamDao>, GenericStreamBase<Stream<DrUser>> {
    }

    public interface NotADaoBase {
        String ping();
    }

    @SuppressWarnings("rawtypes")
    public interface InvalidReadOnlyWithDeleteJoinHelper extends ReadOnlyDao<DrUser, InvalidReadOnlyWithDeleteJoinHelper>, JoinEntityHelper {
    }

    public interface NullSqlScriptFieldDao extends UncheckedCrudDao<DrUser, Long, NullSqlScriptFieldDao> {
        @SqlScript
        String FIND_SQL = null;
    }

    public interface NullHandlerFieldDao extends UncheckedCrudDao<DrUser, Long, NullHandlerFieldDao> {
        Jdbc.Handler<NullHandlerFieldDao> NULL_HANDLER = null;
    }

    public interface MultipleFragmentAnnotationsDao extends UncheckedCrudDao<DrUser, Long, MultipleFragmentAnnotationsDao> {
        @Query("SELECT name FROM {tbl} WHERE id IN ({ids})")
        List<String> invalid(@BindList("ids") @SqlFragment("{tbl}") List<Long> ids);
    }

    public interface EmptyFragmentPlaceholderDao extends UncheckedCrudDao<DrUser, Long, EmptyFragmentPlaceholderDao> {
        @Query("SELECT name FROM dr_user")
        List<String> invalid(@SqlFragment("{ }") String clause);
    }

    public interface BlankFragmentPlaceholderDao extends UncheckedCrudDao<DrUser, Long, BlankFragmentPlaceholderDao> {
        @Query("SELECT name FROM dr_user")
        List<String> invalid(@SqlFragment(" ") String clause);
    }

    public interface EmptyBracesFragmentPlaceholderDao extends UncheckedCrudDao<DrUser, Long, EmptyBracesFragmentPlaceholderDao> {
        @Query("SELECT name FROM dr_user")
        List<String> invalid(@SqlFragment("{}") String clause);
    }

    public interface BlankFragmentListPlaceholderDao extends UncheckedCrudDao<DrUser, Long, BlankFragmentListPlaceholderDao> {
        @Query("SELECT name FROM dr_user")
        List<String> invalid(@SqlFragmentList("\t ") List<String> columns);
    }

    public interface EmptyBracesFragmentListPlaceholderDao extends UncheckedCrudDao<DrUser, Long, EmptyBracesFragmentListPlaceholderDao> {
        @Query("SELECT name FROM dr_user")
        List<String> invalid(@SqlFragmentList("{}") List<String> columns);
    }

    public interface BlankBracesFragmentListPlaceholderDao extends UncheckedCrudDao<DrUser, Long, BlankBracesFragmentListPlaceholderDao> {
        @Query("SELECT name FROM dr_user")
        List<String> invalid(@SqlFragmentList("{ }") String[] columns);
    }

    public interface BlankBindListPlaceholderDao extends UncheckedCrudDao<DrUser, Long, BlankBindListPlaceholderDao> {
        @Query("SELECT name FROM dr_user")
        List<String> invalid(@BindList(" ") List<Long> ids);
    }

    public interface EmptyBracesBindListPlaceholderDao extends UncheckedCrudDao<DrUser, Long, EmptyBracesBindListPlaceholderDao> {
        @Query("SELECT name FROM dr_user")
        List<String> invalid(@BindList("{}") List<Long> ids);
    }

    public interface BlankBracesBindListPlaceholderDao extends UncheckedCrudDao<DrUser, Long, BlankBracesBindListPlaceholderDao> {
        @Query("SELECT name FROM dr_user")
        List<String> invalid(@BindList("{  }") long[] ids);
    }

    public interface FragmentAndFragmentListDao extends UncheckedCrudDao<DrUser, Long, FragmentAndFragmentListDao> {
        @Query("SELECT {cols} FROM dr_user")
        List<String> invalid(@SqlFragment("{cols}") @SqlFragmentList("{cols}") List<String> columns);
    }

    public interface FragmentListAndBindListDao extends UncheckedCrudDao<DrUser, Long, FragmentListAndBindListDao> {
        @Query("SELECT name FROM dr_user WHERE id IN ({ids})")
        List<String> invalid(@SqlFragmentList("{ids}") @BindList("{ids}") List<Long> ids);
    }

    // A valid placeholder of each kind, with and without the braces.
    public interface ValidFragmentPlaceholdersDao extends UncheckedCrudDao<DrUser, Long, ValidFragmentPlaceholdersDao> {
        @Query("SELECT {cols} FROM {tbl} WHERE id IN ({ids}) ORDER BY id")
        List<String> names(@SqlFragmentList("cols") List<String> columns, @SqlFragment("{tbl}") String table, @BindList("ids") List<Long> ids);
    }

    public interface DrCheckedUserDao extends CrudDao<DrUser, Long, DrCheckedUserDao> {
    }

    public interface DrPlainUserDao extends UncheckedCrudDao<DrUser, Long, DrPlainUserDao> {
    }

    public interface DrBatchSingleParamDao extends UncheckedCrudDao<DrUser, Long, DrBatchSingleParamDao> {
        // The auto-injected :now comes first: each element must be bound to :name, not to the first marker.
        @Query(value = "INSERT INTO dr_batch_log (created, name) VALUES (:now, :name)", batch = true, collectionAsSingleParameter = true, injectCurrentTimeParameters = true)
        void insertNames(List<String> names);

        // :name occurs twice, after :sysTime.
        @Query(value = "INSERT INTO dr_batch_log (created, name, alias) VALUES (:sysTime, :name, :name)", batch = true, collectionAsSingleParameter = true, injectCurrentTimeParameters = true)
        void insertNamesAsAliases(List<String> names, int batchSize);

        @Query(value = "UPDATE dr_batch_log SET touched = :now, hits = hits + 1 WHERE name = :x OR alias = :x", batch = true, collectionAsSingleParameter = true, injectCurrentTimeParameters = true)
        int touch(List<String> names);

        @Query(value = "UPDATE dr_batch_log SET hits = hits + 1 WHERE name = :x OR alias = :x", batch = true, collectionAsSingleParameter = true)
        long touchLarge(List<String> names, int batchSize);

        @Query(value = "UPDATE dr_batch_log SET hits = hits + 1 WHERE name = ?", batch = true, collectionAsSingleParameter = true)
        int touchPositional(List<String> names);

        @Query(value = "UPDATE dr_batch_log SET touched = :now, hits = hits + 1 WHERE {cond}", batch = true, collectionAsSingleParameter = true, fragmentsContainNamedParameters = true, injectCurrentTimeParameters = true)
        int touchWhere(@SqlFragment("cond") String cond, List<String> names);
    }

    public interface InvalidBatchSingleTwoParamsDao extends UncheckedCrudDao<DrUser, Long, InvalidBatchSingleTwoParamsDao> {
        @Query(value = "INSERT INTO dr_batch_log (name, alias) VALUES (:name, :alias)", batch = true, collectionAsSingleParameter = true)
        void insertNames(List<String> names);
    }

    public interface InvalidBatchSingleNotInjectedDao extends UncheckedCrudDao<DrUser, Long, InvalidBatchSingleNotInjectedDao> {
        // Without injectCurrentTimeParameters, :now is an ordinary second parameter.
        @Query(value = "INSERT INTO dr_batch_log (created, name) VALUES (:now, :name)", batch = true, collectionAsSingleParameter = true)
        void insertNames(List<String> names);
    }

    @Table("dr_payload")
    public static class DrPayload {
        @Id
        private long id;
        private Object payload;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public Object getPayload() {
            return payload;
        }

        public void setPayload(final Object payload) {
            this.payload = payload;
        }
    }

    public interface DrPayloadDao extends UncheckedCrudDao<DrPayload, Long, DrPayloadDao> {
    }

    public static class DrAnimal {
        private long id;
        private String name;

        public DrAnimal() {
        }

        DrAnimal(final long id, final String name) {
            this.id = id;
            this.name = name;
        }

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
    }

    public static class DrDog extends DrAnimal {
        private String bark;

        public DrDog() {
        }

        DrDog(final long id, final String name) {
            super(id, name);
            bark = "woof";
        }

        public String getBark() {
            return bark;
        }

        public void setBark(final String bark) {
            this.bark = bark;
        }
    }

    public static class DrCat extends DrAnimal {
        private String meow;

        public DrCat() {
        }

        DrCat(final long id, final String name) {
            super(id, name);
            meow = "meow";
        }

        public String getMeow() {
            return meow;
        }

        public void setMeow(final String meow) {
            this.meow = meow;
        }
    }

    static final Map<String, Object> JSON_CACHE_SOURCE = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    public interface GenericJsonCacheBase<T> {
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<T> getCachedList(final String key) {
            return (List<T>) JSON_CACHE_SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Map<String, T> getCachedMap(final String key) {
            return (Map<String, T>) JSON_CACHE_SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default java.util.Optional<T> getCachedOptional(final String key) {
            return java.util.Optional.ofNullable((T) JSON_CACHE_SOURCE.get(key));
        }
    }

    public interface DrAnimalJsonCacheDao extends UncheckedNonUpdateCrudDao<DrUser, Long, DrAnimalJsonCacheDao>, GenericJsonCacheBase<DrAnimal> {
        // Declared directly, not through a type variable.
        @SuppressWarnings("unchecked")
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<DrAnimal> getCachedAnimalList(final String key) {
            return (List<DrAnimal>) JSON_CACHE_SOURCE.get(key);
        }
    }

    public interface SemicolonQueries {
        @Query("SELECT 1;;")
        int doubled();

        @Query(" SELECT id FROM dr_user WHERE id = ? ; ")
        int single();

        @Query(id = "doubledById")
        String doubledById();

        @Query(id = "cleanById")
        String cleanById();
    }

    private DataSource ds;
    private DrUserDao userDao;
    private DrBinEntityDao binDao;

    @BeforeAll
    public void initDb() throws SQLException {
        ds = JdbcUtil.createHikariDataSource("jdbc:h2:mem:dao_impl_deep_review;DB_CLOSE_DELAY=-1", "sa", "");

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE dr_user (id BIGINT PRIMARY KEY, name VARCHAR(64), \"order\" INT DEFAULT 0)");
            st.execute("CREATE TABLE dr_child (id BIGINT PRIMARY KEY, parentId BIGINT, label VARCHAR(64))");
            st.execute("CREATE TABLE \"dr#hash%tbl\" (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            st.execute("CREATE TABLE dr_bin_entity (id VARBINARY(16) DEFAULT X'09080706' PRIMARY KEY, name VARCHAR(64))");
            st.execute("CREATE TABLE dr_batch_log (id BIGINT AUTO_INCREMENT PRIMARY KEY, created TIMESTAMP, name VARCHAR(64), alias VARCHAR(64),"
                    + " hits INT DEFAULT 0, touched TIMESTAMP)");
            st.execute("CREATE TABLE dr_payload (id BIGINT PRIMARY KEY, payload VARBINARY(64))");
        }

        userDao = JdbcUtil.createDao(DrUserDao.class, ds);
        binDao = JdbcUtil.createDao(DrBinEntityDao.class, ds);
    }

    @AfterAll
    public void closeDb() {
        ((com.zaxxer.hikari.HikariDataSource) ds).close();
    }

    @BeforeEach
    public void cleanTables() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("TRUNCATE TABLE dr_user");
            st.execute("TRUNCATE TABLE dr_child");
            st.execute("TRUNCATE TABLE \"dr#hash%tbl\"");
            st.execute("TRUNCATE TABLE dr_bin_entity");
            st.execute("TRUNCATE TABLE dr_batch_log");
            st.execute("TRUNCATE TABLE dr_payload");
        }
    }

    @Test
    public void testGenericIntermediateInterfaceAndSingleNamedParamWithoutBindAndTrailingSemicolon() {
        final DrUser u1 = new DrUser();
        u1.setId(10L);
        u1.setName("Alice");
        final DrUser u2 = new DrUser();
        u2.setId(20L);
        u2.setName("Bob");
        userDao.insert(u1);
        userDao.insert(u2);

        // Single scalar parameter bound by resolved SQL named parameter (:targetId / :lookupName) without @Bind
        final DrUser loaded = userDao.findCustomEntity(10L);
        assertEquals(10L, loaded.getId());
        assertEquals("Alice", loaded.getName());

        assertEquals(20L, userDao.findIdByUserName("Bob"));
        assertEquals(20L, userDao.findIdByRepeatedSingleNamedParam("Bob"));

        // Generic List<T> and Optional<T> on intermediate interface + trailing ";   \n " stripped cleanly
        final List<DrUser> all = userDao.listCustomEntities();
        assertEquals(2, all.size());
        assertEquals("Alice", all.get(0).getName());
        assertEquals("Bob", all.get(1).getName());

        final u.Optional<DrUser> opt = userDao.findOptionalEntity(20L);
        assertTrue(opt.isPresent());
        assertEquals("Bob", opt.get().getName());
    }

    @Test
    public void testGenericIntermediateInterfaceParameterTypesAreResolvedForBinding() {
        final DrGenericParamDao dao = assertDoesNotThrow(() -> JdbcUtil.createDao(DrGenericParamDao.class, ds));

        final DrUser user = new DrUser();
        user.setId(31L);
        user.setName("Generic");
        // T resolved to DrUser: bound as a bean by its :id / :name properties (was rejected at createDao as Object).
        dao.insertOne(user);

        assertEquals("Generic", userDao.getOrNull(31L).getName());
        // K resolved to EntityId: bound by its property names, without @Bind.
        assertEquals("Generic", dao.findNameByKey(EntityId.of("id", 31L)));
        // P resolved to Map<String, Object>: bound by its keys.
        assertEquals("Generic", dao.findNameByParams(Map.of("id", 31L, "name", "Generic")));
        assertNull(dao.findNameByParams(Map.of("id", 31L, "name", "Other")));
    }

    /**
     * Wraps {@code ds} so every prepared statement reports fetch size 17 / FETCH_REVERSE initially and keeps the values the
     * library sets; each statement's final values are recorded on close (and all values seen while open).
     */
    private DataSource fetchTrackingDataSource(final List<int[]> closedStates, final List<int[]> seenStates) {
        return fetchTrackingDataSource(closedStates, seenStates, 17);
    }

    /** As {@link #fetchTrackingDataSource(List, List)}, with every prepared statement reporting {@code initialFetchSize} initially. */
    private DataSource fetchTrackingDataSource(final List<int[]> closedStates, final List<int[]> seenStates, final int initialFetchSize) {
        return (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { DataSource.class }, (dsProxy, dsMethod, dsArgs) -> {
            final Object result = invokeUnwrapped(ds, dsMethod, dsArgs);

            if (!(result instanceof final Connection conn)) {
                return result;
            }

            return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Connection.class }, (connProxy, connMethod, connArgs) -> {
                final Object connResult = invokeUnwrapped(conn, connMethod, connArgs);

                if (!(connResult instanceof final PreparedStatement stmt) || !connMethod.getName().equals("prepareStatement")) {
                    return connResult;
                }

                final int[] state = { initialFetchSize, ResultSet.FETCH_REVERSE };

                return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { PreparedStatement.class }, (stProxy, stMethod, stArgs) -> {
                    switch (stMethod.getName()) {
                        case "getFetchSize":
                            return state[0];
                        case "getFetchDirection":
                            return state[1];
                        case "setFetchSize":
                            state[0] = (Integer) stArgs[0];
                            seenStates.add(state.clone());
                            return null;
                        case "setFetchDirection":
                            state[1] = (Integer) stArgs[0];
                            seenStates.add(state.clone());
                            return null;
                        case "close":
                            closedStates.add(state.clone());
                            break;
                        default:
                            break;
                    }

                    return invokeUnwrapped(stmt, stMethod, stArgs);
                });
            });
        });
    }

    private static Object invokeUnwrapped(final Object target, final java.lang.reflect.Method method, final Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (final InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Test
    public void testPaginateAppliesOnlyThePageSizeAndRestoresFetchHints() {
        // A driver can accept a small page size and reject an intermediate large-result hint.
        for (final int initial : new int[] { 0, 2, 17, Integer.MIN_VALUE }) {
            final List<int[]> closed = new ArrayList<>();
            final List<int[]> seen = new ArrayList<>();
            final DrUserDao dao = JdbcUtil.createDao(DrUserDao.class, fetchTrackingDataSource(closed, seen, initial));
            final int expected = initial < 0 ? initial : 2;

            try (var pages = dao.paginate(Filters.orderBy("id"), 2, (query, previous) -> {
                assertNull(previous);
                query.configureStatement(stmt -> {
                    assertEquals(expected, stmt.getFetchSize());
                    assertEquals(ResultSet.FETCH_FORWARD, stmt.getFetchDirection());
                });
            })) {
                assertTrue(seen.isEmpty(), "no statement before consumption");
                assertEquals(0, pages.count());
            }

            assertTrue(seen.stream().allMatch(state -> state[0] == initial || state[0] == expected), "unexpected fetch size for " + initial);
            assertEquals(1, closed.size());
            assertArrayEquals(new int[] { initial, ResultSet.FETCH_REVERSE }, closed.get(0));
        }
    }

    @Test
    public void testDaoLargeResultAndStreamQueriesRestoreStatementFetchPropertiesOnClose() {
        final DrUser u1 = new DrUser();
        u1.setId(41L);
        u1.setName("F1");
        userDao.insert(u1);

        final List<int[]> closedStates = new CopyOnWriteArrayList<>();
        final List<int[]> seenStates = new CopyOnWriteArrayList<>();
        final DrUserDao trackedDao = JdbcUtil.createDao(DrUserDao.class, fetchTrackingDataSource(closedStates, seenStates));

        // Built-in large-result path (list(Condition)), built-in stream path (stream(Condition)),
        // and custom @Query list / stream paths (prepareQuery's fetch-size defaults).
        assertEquals(1, trackedDao.list(Filters.eq("id", 41L)).size());
        assertTrue(seenStates.stream().anyMatch(s -> s[0] == JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET && s[1] == ResultSet.FETCH_FORWARD));
        seenStates.clear();

        try (Stream<DrUser> stream = trackedDao.stream(Filters.eq("id", 41L))) {
            assertEquals(1, stream.count());
        }
        assertTrue(seenStates.stream().anyMatch(s -> s[0] == JdbcUtil.DEFAULT_FETCH_SIZE_FOR_STREAM && s[1] == ResultSet.FETCH_FORWARD));

        assertEquals(1, trackedDao.listCustomEntities().size());

        assertTrue(closedStates.size() >= 3, "statements closed: " + closedStates.size());

        for (final int[] closed : closedStates) {
            assertEquals(17, closed[0], "fetch size restored before close");
            assertEquals(ResultSet.FETCH_REVERSE, closed[1], "fetch direction restored before close");
        }
    }

    // With QueryOperation.DEFAULT the unique-result check reads only the name prefix: a Stream method named "findOnlyOne..."
    // got the unique query's fetch size of 2 instead of the streaming fetch size.
    @Test
    public void testFindOnlyOneNamePrefixGivesUniqueFetchSizeOnlyToSingleResultMethods() {
        final DrUser u1 = new DrUser();
        u1.setId(51L);
        u1.setName("U1");
        userDao.insert(u1);

        final List<int[]> closedStates = new CopyOnWriteArrayList<>();
        final List<int[]> seenStates = new CopyOnWriteArrayList<>();
        final DrUniqueNameDao trackedDao = JdbcUtil.createDao(DrUniqueNameDao.class, fetchTrackingDataSource(closedStates, seenStates));

        try (Stream<DrUser> stream = trackedDao.findOnlyOneOrMoreFromId(51L)) {
            assertEquals(1, stream.filter(it -> it.getId() == 51L).count());
        }
        assertTrue(seenStates.stream().anyMatch(s -> s[0] == JdbcUtil.DEFAULT_FETCH_SIZE_FOR_STREAM), "streaming fetch size expected");
        assertTrue(seenStates.stream().noneMatch(s -> s[0] == 2), "the unique fetch size must not be used for a Stream method");
        seenStates.clear();

        assertEquals(2, trackedDao.findOnlyOneRowAsList(51L).size());
        assertTrue(seenStates.stream().anyMatch(s -> s[0] == 2), "a findOnlyOne row-as-List method is a unique query");
        seenStates.clear();

        assertEquals("U1", trackedDao.findOnlyOneById(51L).getName());
        assertTrue(seenStates.stream().anyMatch(s -> s[0] == 2), "a single-result findOnlyOne method keeps the unique fetch size");
    }

    // The "queryForUnique" name prefix gives the unique fetch size of 2 only to single-result methods; a Collection return is a
    // list query (the prefix is not in singleQueryPrefix) and gets the large-result fetch size.
    @Test
    public void testQueryForUniqueNamePrefixGivesUniqueFetchSizeOnlyToSingleResultMethods() {
        final DrUser u1 = new DrUser();
        u1.setId(61L);
        u1.setName("Q1");
        userDao.insert(u1);
        final DrUser u2 = new DrUser();
        u2.setId(62L);
        u2.setName("Q2");
        userDao.insert(u2);

        final List<int[]> closedStates = new CopyOnWriteArrayList<>();
        final List<int[]> seenStates = new CopyOnWriteArrayList<>();
        final DrUniqueNameDao trackedDao = JdbcUtil.createDao(DrUniqueNameDao.class, fetchTrackingDataSource(closedStates, seenStates));

        assertEquals("Q1", trackedDao.queryForUniqueName(61L));
        assertTrue(seenStates.stream().anyMatch(s -> s[0] == 2), "a single-value queryForUnique method is a unique query");
        assertTrue(seenStates.stream().noneMatch(s -> s[0] == JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET));
        seenStates.clear();

        assertEquals("Q2", trackedDao.queryForUniqueNameIfPresent(62L).orElseNull());
        assertTrue(seenStates.stream().anyMatch(s -> s[0] == 2), "an Optional queryForUnique method is a unique query");
        seenStates.clear();

        assertEquals(List.of("Q1", "Q2"), trackedDao.queryForUniqueNamesFromId(61L));
        assertTrue(seenStates.stream().anyMatch(s -> s[0] == JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET),
                "a Collection-returning queryForUnique method is a list query");
        assertTrue(seenStates.stream().noneMatch(s -> s[0] == 2), "the unique fetch size must not be used for a list query");
    }

    @Test
    public void testAutoSetSysTimeParamRejectsExplicitBindOnlyWhenEnabled() {
        final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidSysTimeBindDao.class, ds));
        assertTrue(ex.getMessage().contains("injectCurrentTimeParameters"));

        final ValidExplicitSysTimeBindDao validDao = JdbcUtil.createDao(ValidExplicitSysTimeBindDao.class, ds);
        final DrUser u1 = new DrUser();
        u1.setId(1L);
        u1.setName("Alice");
        validDao.insert(u1);
        assertEquals(List.of("Alice"), validDao.findAt(new Timestamp(System.currentTimeMillis())));
    }

    @Test
    public void testQueryInfoNormalizesTrailingSemicolonWithWhitespaceAndNullOperation() {
        final DaoImpl.QueryInfo info = new DaoImpl.QueryInfo("SELECT 1 ;  \t\n", null, -1, -1, false, 100, null, false, false, true, false, false, false);
        assertEquals("SELECT 1", info.sql);
        assertEquals(QueryOperation.DEFAULT, info.queryOperation);
    }

    @Test
    public void testBatchSaveValidatesNullEntityBeforeExecutingSqlAndJoinOpsHandleEmptyOrNullElements() {
        final DrUser valid = new DrUser();
        valid.setId(1L);
        valid.setName("Valid");

        assertThrows(IllegalArgumentException.class, () -> userDao.batchSave(Arrays.asList(valid, null)));
        assertEquals(0L, userDao.count(Filters.alwaysTrue()));

        // Empty collection returns early even though DrChildDao has not been registered yet
        assertDoesNotThrow(() -> userDao.loadJoinEntities(Collections.emptyList(), DrChild.class));
        assertEquals(0, userDao.deleteJoinEntities(Collections.emptyList(), DrChild.class));

        // Null entity inside non-empty collection is rejected up front
        assertThrows(IllegalArgumentException.class, () -> userDao.loadJoinEntities(Arrays.asList((DrUser) null), DrChild.class));
        assertThrows(IllegalArgumentException.class, () -> userDao.deleteJoinEntities(Arrays.asList((DrUser) null), DrChild.class));
    }

    @Test
    public void testEncodedTableNameCacheInvalidationOutsideAndInsideTransaction() throws SQLException {
        final Jdbc.DaoCache customCache = Jdbc.DaoCache.createByMap();
        final EncodedTableCacheDao cacheDao = JdbcUtil.createDao(EncodedTableCacheDao.class, ds,
                JdbcUtil.DaoCreationOptions.builder().targetTableName("\"dr#hash%tbl\"").cache(customCache).build());

        cacheDao.insertRaw(1L, "initial");
        assertEquals("initial", cacheDao.findCachedName(1L));
        // Mutate underlying row behind cache to verify cache hit first
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("UPDATE \"dr#hash%tbl\" SET name = 'updated-in-db' WHERE id = 1");
        }
        assertEquals("initial", cacheDao.findCachedName(1L));

        // Write inside a JdbcUtil transaction triggers post-commit runCacheUpdateAfterCommit using encoded table segment
        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
            cacheDao.insertRaw(2L, "second");
            tran.commit();
        }

        assertEquals("updated-in-db", cacheDao.findCachedName(1L));
        assertEquals(DaoImpl.CacheGenerations.slotOf("DR#HASH%TBL"), DaoImpl.CacheGenerations.slotOf("dr#hash%tbl"));
        assertEquals(new DaoImpl.CacheUpdateKey(customCache, "DR#HASH%TBL"), new DaoImpl.CacheUpdateKey(customCache, "dr#hash%tbl"));
        assertEquals(new DaoImpl.CacheUpdateKey(customCache, "DR#HASH%TBL").hashCode(), new DaoImpl.CacheUpdateKey(customCache, "dr#hash%tbl").hashCode());
    }

    @Test
    public void testPaginateIgnoresOrderKeywordInParameterValuesAndQualifiedColumnNames() {
        // Parameter containing "ORDER BY" must not satisfy outer ORDER BY requirement
        final Criteria paramWithOrderBy = Criteria.builder().where(Filters.eq("name", "foo ORDER BY id")).build();
        assertThrows(IllegalArgumentException.class, () -> userDao.paginate(paramWithOrderBy, 10, (q, prev) -> {
        }));

        // Qualified column reference dr_user.order must not be mistaken for ORDER BY
        assertThrows(IllegalArgumentException.class, () -> userDao.paginate(Filters.expr("dr_user.\"order\" = 0"), 10, (q, prev) -> {
        }));
        assertThrows(IllegalArgumentException.class, () -> userDao.paginate(Filters.expr("t.order = 0"), 10, (q, prev) -> {
        }));

        try (var stream = userDao.paginate(Filters.expr("dr_user.\"order\" = 0 ORDER BY id"), 10, (q, prev) -> {
        })) {
            assertEquals(0L, stream.count());
        }
    }

    // The tokenizer keeps "t.order" as one token, so the asserts above never reach the guard against a qualified column
    // named ORDER; with spaces around the dot, "." and "order" are separate tokens, and "t . order BY id" is no ORDER BY.
    // Without the guard the condition passed the check and paginate returned a stream that failed only in the database.
    @Test
    public void testPaginateIgnoresSpacedQualifiedOrderColumn() {
        assertThrows(IllegalArgumentException.class, () -> userDao.paginate(Filters.expr("t . order BY id"), 10, (q, prev) -> {
        }));
        // "t. order" is tokenized as "t." and "order": still a qualified column, not ORDER BY.
        assertThrows(IllegalArgumentException.class, () -> userDao.paginate(Filters.expr("t. order BY id"), 10, (q, prev) -> {
        }));

        // The guard covers only the token right after the dot: a later top-level ORDER BY still counts.
        try (var stream = userDao.paginate(Filters.expr("dr_user . id >= 0 ORDER BY id"), 10, (q, prev) -> {
        })) {
            assertEquals(0L, stream.count());
        }
    }

    // A numeric literal ending in '.' ("1.") is no qualifier: the ORDER after it is the keyword, so the condition has a
    // top-level ORDER BY and is accepted.
    @Test
    public void testPaginateRecognizesOrderByAfterNumericLiteralEndingWithDot() {
        try (var stream = userDao.paginate(Filters.expr("id >= 1. ORDER BY id"), 10, (q, prev) -> {
        })) {
            assertEquals(0L, stream.count());
        }

        try (var stream = userDao.paginate(Filters.expr("id >= 1. order by id"), 10, (q, prev) -> {
        })) {
            assertEquals(0L, stream.count());
        }

        // Nested, it is still no top-level ORDER BY.
        assertThrows(IllegalArgumentException.class,
                () -> userDao.paginate(Filters.expr("id IN (SELECT id FROM dr_user WHERE id >= 1. ORDER BY id)"), 10, (q, prev) -> {
                }));
    }

    @Test
    public void testCreateDaoRejectsInvalidInterfacesFieldsAndFragments() {
        assertSuppressWarningsCreateDaoRejectsNotDaoBase();
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidGenericTransactionalStreamDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(InvalidReadOnlyWithDeleteJoinHelper.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(NullSqlScriptFieldDao.class, ds));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(NullHandlerFieldDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(MultipleFragmentAnnotationsDao.class, ds));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(EmptyFragmentPlaceholderDao.class, ds));
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private void assertSuppressWarningsCreateDaoRejectsNotDaoBase() {
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> DaoImpl.createDao((Class) NotADaoBase.class, null, ds, null, null, null, null));
        assertTrue(ex.getMessage().contains("DaoBase"));
    }

    @Test
    public void testRollbackRestoresGeneratedByteArrayIdEvenWithDefensiveCopyingGetter() {
        final DrBinEntity entity = new DrBinEntity();
        entity.setName("binary-rollback");

        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
            final byte[] generated = binDao.insert(entity);
            assertArrayEquals(new byte[] { 9, 8, 7, 6 }, generated);
            assertArrayEquals(new byte[] { 9, 8, 7, 6 }, entity.getId());
            tran.rollback();
        }

        // With Objects.deepEquals in RollbackActionLog.IdSnapshot, defensive-copying byte[] getters still match the
        // written generated ID and restore the pre-insert null ID on rollback.
        assertNull(entity.getId());
    }

    private List<Object[]> batchLogRows() throws SQLException {
        final List<Object[]> rows = new java.util.ArrayList<>();

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT name, alias, created, hits, touched FROM dr_batch_log ORDER BY id")) {
            while (rs.next()) {
                rows.add(new Object[] { rs.getString(1), rs.getString(2), rs.getTimestamp(3), rs.getInt(4), rs.getTimestamp(5) });
            }
        }

        return rows;
    }

    private Map<String, Integer> hitsByName() throws SQLException {
        final Map<String, Integer> result = new LinkedHashMap<>();
        batchLogRows().forEach(r -> result.put((String) r[0], (Integer) r[3]));
        return result;
    }

    // A batch collectionAsSingleParameter method on named SQL bound each element at index 1 (the first marker): with a leading
    // injected :now the element was overwritten by the time and :name stayed unbound, and a repeated :x got the element only
    // at its first occurrence.
    @Test
    public void testBatchSingleParameterOnNamedSqlBindsEachElementByName() throws SQLException {
        final DrBatchSingleParamDao dao = JdbcUtil.createDao(DrBatchSingleParamDao.class, ds);

        // Multi-row (transactional) path and single-row path.
        dao.insertNames(List.of("a", "b"));
        dao.insertNames(List.of("c"));

        List<Object[]> rows = batchLogRows();
        assertEquals(3, rows.size());
        assertEquals(List.of("a", "b", "c"), Stream.of(rows).map(r -> (String) r[0]).toList());

        for (final Object[] row : rows) {
            assertNull(row[1]);
            assertTrue(row[2] instanceof Timestamp, "the injected :now is still set for every row");
        }

        // A repeated parameter after :sysTime, in chunks of 2.
        dao.insertNamesAsAliases(List.of("d", "e", "f"), 2);
        rows = batchLogRows();
        assertEquals(6, rows.size());

        for (int i = 3; i < 6; i++) {
            assertEquals(rows.get(i)[0], rows.get(i)[1], "every occurrence of :name is bound");
            assertTrue(rows.get(i)[2] instanceof Timestamp);
        }

        // UPDATE ... WHERE name = :x OR alias = :x, after an injected :now.
        assertEquals(2, dao.touch(List.of("a", "e")));
        assertEquals(1, dao.touch(List.of("d")));

        // Only the second occurrence of :x (alias) can match this row now.
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("UPDATE dr_batch_log SET name = 'renamed' WHERE alias = 'e'");
        }

        assertEquals(1, dao.touch(List.of("e")));
        assertEquals(2L, dao.touchLarge(List.of("b", "c"), 1));

        assertEquals(Map.of("a", 1, "b", 1, "c", 1, "d", 1, "renamed", 2, "f", 0), hitsByName());
        assertTrue(batchLogRows().get(0)[4] instanceof Timestamp, "the injected :now of the UPDATE is set");

        // Positional SQL keeps binding index 1.
        assertEquals(2, dao.touchPositional(List.of("a", "b")));
        assertEquals(1, dao.touchPositional(List.of("f")));
        assertEquals(Map.of("a", 2, "b", 2, "c", 1, "d", 1, "renamed", 2, "f", 1), hitsByName());
    }

    @Test
    public void testBatchSingleParameterWithFragmentNamedParametersResolvesTheNameOnTheExpandedSql() throws SQLException {
        final DrBatchSingleParamDao dao = JdbcUtil.createDao(DrBatchSingleParamDao.class, ds);
        dao.insertNamesAsAliases(List.of("a", "b", "c"), 10);

        assertEquals(2, dao.touchWhere("name = :v OR alias = :v", List.of("a", "b")));
        assertEquals(1, dao.touchWhere("name = :v", List.of("c")));
        assertEquals(Map.of("a", 1, "b", 1, "c", 1), hitsByName());

        // Two non-system parameters in the expanded SQL: rejected before any statement runs, multi-row and single-row.
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> dao.touchWhere("name = :v OR alias = :w", List.of("a", "b")));
        assertTrue(ex.getMessage().contains("[v, w]"), ex.getMessage());
        assertThrows(IllegalArgumentException.class, () -> dao.touchWhere("name = :v OR alias = :w", List.of("a")));
        // No parameter left besides the injected :now.
        assertThrows(IllegalArgumentException.class, () -> dao.touchWhere("touched IS NULL OR touched <= :now", List.of("a")));

        // The failed calls changed nothing, and the DAO (its connections) is still usable.
        assertEquals(Map.of("a", 1, "b", 1, "c", 1), hitsByName());
        assertEquals(3, dao.touchWhere("name = :v", List.of("a", "b", "c")));
        assertEquals(Map.of("a", 2, "b", 2, "c", 2), hitsByName());
    }

    @Test
    public void testBatchSingleParameterOnNamedSqlRequiresExactlyOneNonSystemParameter() {
        UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
                () -> JdbcUtil.createDao(InvalidBatchSingleTwoParamsDao.class, ds));
        assertTrue(ex.getMessage().contains("[name, alias]"), ex.getMessage());

        ex = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidBatchSingleNotInjectedDao.class, ds));
        assertTrue(ex.getMessage().contains("[now, name]"), ex.getMessage());
    }

    // update(entity, propNamesToUpdate, cond) bound an InputStream held by an Object-typed property with setObject (its
    // ObjectType) instead of as a stream, unlike the other bean binders.
    @Test
    public void testUpdateWithPropNamesBindsStreamOfObjectTypedPropertyAsStream() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("INSERT INTO dr_payload (id, payload) VALUES (1, NULL)");
        }

        final List<String> setters = new CopyOnWriteArrayList<>();
        final DrPayloadDao dao = JdbcUtil.createDao(DrPayloadDao.class, recordingSettersDataSource(setters));

        final DrPayload entity = new DrPayload();
        entity.setId(1L);
        entity.setPayload(new ByteArrayInputStream(new byte[] { 1, 2, 3 }));

        assertEquals(1, dao.update(entity, List.of("payload"), Filters.eq("id", 1L)));
        assertTrue(setters.contains("setBinaryStream:1"), "bound as a stream: " + setters);
        assertTrue(!setters.contains("setObject:1"), "not bound with setObject: " + setters);

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT payload FROM dr_payload WHERE id = 1")) {
            assertTrue(rs.next());
            assertArrayEquals(new byte[] { 1, 2, 3 }, rs.getBytes(1));
        }

        // Any other value of the Object-typed property keeps its ObjectType binding.
        setters.clear();
        entity.setPayload(new byte[] { 4, 5 });
        assertEquals(1, dao.update(entity, List.of("payload"), Filters.eq("id", 1L)));
        assertTrue(!setters.contains("setBinaryStream:1"), setters.toString());
    }

    /** Wraps {@code ds} so each indexed {@code PreparedStatement} setter call is recorded as "name:index". */
    private DataSource recordingSettersDataSource(final List<String> setters) {
        return (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { DataSource.class }, (dsProxy, dsMethod, dsArgs) -> {
            final Object result = invokeUnwrapped(ds, dsMethod, dsArgs);

            if (!(result instanceof final Connection conn)) {
                return result;
            }

            return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Connection.class }, (connProxy, connMethod, connArgs) -> {
                final Object connResult = invokeUnwrapped(conn, connMethod, connArgs);

                if (!(connResult instanceof final PreparedStatement stmt) || !connMethod.getName().equals("prepareStatement")) {
                    return connResult;
                }

                return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { PreparedStatement.class }, (stProxy, stMethod, stArgs) -> {
                    if (stMethod.getName().startsWith("set") && stArgs != null && stArgs.length >= 2 && stArgs[0] instanceof Integer) {
                        setters.add(stMethod.getName() + ":" + stArgs[0]);
                    }

                    return invokeUnwrapped(stmt, stMethod, stArgs);
                });
            });
        });
    }

    // At most one trailing semicolon is stripped from @Query SQL ("SELECT 1;;" keeps one), as 4.10.0 did for inline SQL;
    // the original text of a SqlMapper-supplied ParsedSql is normalized the same way and then re-parsed.
    @Test
    public void testQueryAnnotationStripsAtMostOneTrailingSemicolon() throws Exception {
        DaoImpl.QueryInfo info = DaoImpl.resolveQuery(SemicolonQueries.class.getMethod("doubled").getAnnotation(Query.class), null);
        assertEquals("SELECT 1;", info.sql);
        assertEquals("SELECT 1;", info.parsedSql.originalSql());

        info = DaoImpl.resolveQuery(SemicolonQueries.class.getMethod("single").getAnnotation(Query.class), null);
        assertEquals("SELECT id FROM dr_user WHERE id = ?", info.sql);

        // A SqlMapper-provided ParsedSql is normalized once as well, and re-parsed only when that changes it.
        final com.landawn.abacus.query.SqlMapper sqlMapper = org.mockito.Mockito.mock(com.landawn.abacus.query.SqlMapper.class);
        final com.landawn.abacus.query.ParsedSql doubled = com.landawn.abacus.query.ParsedSql.parse("SELECT name FROM dr_user WHERE id = :id ;; ");
        final com.landawn.abacus.query.ParsedSql clean = com.landawn.abacus.query.ParsedSql.parse("SELECT name FROM dr_user WHERE id = :id");
        org.mockito.Mockito.when(sqlMapper.get("doubledById")).thenReturn(doubled);
        org.mockito.Mockito.when(sqlMapper.get("cleanById")).thenReturn(clean);

        info = DaoImpl.resolveQuery(SemicolonQueries.class.getMethod("doubledById").getAnnotation(Query.class), sqlMapper);
        assertEquals(stripOneTrailingSemicolon(doubled.parameterizedSql()), info.sql);
        assertEquals("SELECT name FROM dr_user WHERE id = :id ;", info.parsedSql.originalSql());
        assertEquals(List.of("id"), info.parsedSql.namedParameters());

        info = DaoImpl.resolveQuery(SemicolonQueries.class.getMethod("cleanById").getAnnotation(Query.class), sqlMapper);
        assertTrue(info.parsedSql == clean);
        assertEquals(clean.parameterizedSql(), info.sql);
    }

    private static String stripOneTrailingSemicolon(final String sql) {
        final String trimmed = Strings.trim(sql);
        return trimmed.endsWith(";") ? Strings.trim(trimmed.substring(0, trimmed.length() - 1)) : trimmed;
    }

    // A List<T>/Map<String, T> declared on a generic intermediate interface was not resolved through the DAO's type arguments
    // (only a top-level T was), so a JSON cache copy typed its elements only from a uniform runtime class: a mix of
    // subclasses of the bound T came back as Maps.
    @Test
    public void testJsonCacheResolvesTypeVariablesNestedInGenericReturnTypeOfIntermediateInterface() {
        final DrAnimalJsonCacheDao dao = JdbcUtil.createDao(DrAnimalJsonCacheDao.class, ds);

        JSON_CACHE_SOURCE.put("list", new java.util.ArrayList<>(List.of(new DrDog(1, "rex"), new DrCat(2, "tom"))));
        final Map<String, DrAnimal> source = new LinkedHashMap<>();
        source.put("dog", new DrDog(3, "fido"));
        source.put("cat", new DrCat(4, "kitty"));
        JSON_CACHE_SOURCE.put("map", source);

        // The first call returns the source itself (and caches a copy); the calls after it return copies.
        assertTrue(dao.getCachedList("list") == JSON_CACHE_SOURCE.get("list"));
        assertTrue(dao.getCachedMap("map") == source);

        for (int call = 0; call < 2; call++) {
            final List<?> list = dao.getCachedList("list");
            assertTrue(list != JSON_CACHE_SOURCE.get("list"));
            assertEquals(2, list.size());
            assertEquals(DrAnimal.class, list.get(0).getClass(), "mixed elements read as the bound type");
            assertEquals(DrAnimal.class, list.get(1).getClass(), "mixed elements read as the bound type");
            assertEquals("rex", ((DrAnimal) list.get(0)).getName());
            assertEquals(2L, ((DrAnimal) list.get(1)).getId());

            final Map<String, ?> map = dao.getCachedMap("map");
            assertEquals(List.of("dog", "cat"), List.copyOf(map.keySet()));
            assertEquals(DrAnimal.class, map.get("dog").getClass(), "mixed values read as the bound type");
            assertEquals("kitty", ((DrAnimal) map.get("cat")).getName());
        }
    }

    // The bound type of a List<T>/Map<String, T>/Optional<T> declared on a generic intermediate interface only types a mix of
    // subclasses: elements (values) sharing one subclass of it are copied as that subclass, keeping its own properties, as
    // 4.10.0 did (it typed them by their shared runtime class). A List<DrAnimal> declared directly reads them as DrAnimal, as
    // in 4.10.0.
    @Test
    public void testJsonCacheKeepsUniformRuntimeSubclassOfBoundTypeVariable() {
        final DrAnimalJsonCacheDao dao = JdbcUtil.createDao(DrAnimalJsonCacheDao.class, ds);

        JSON_CACHE_SOURCE.put("dogs", new java.util.ArrayList<>(List.of(new DrDog(1, "rex"), new DrDog(2, "fido"))));
        final Map<String, DrAnimal> source = new LinkedHashMap<>();
        source.put("a", new DrCat(3, "tom"));
        source.put("b", new DrCat(4, "kitty"));
        JSON_CACHE_SOURCE.put("cats", source);
        JSON_CACHE_SOURCE.put("dog", new DrDog(5, "max"));
        JSON_CACHE_SOURCE.put("animal", new DrAnimal(6, "generic"));

        // The first calls return the sources themselves (and cache copies); the calls after them return copies.
        assertTrue(dao.getCachedList("dogs") == JSON_CACHE_SOURCE.get("dogs"));
        assertTrue(dao.getCachedMap("cats") == source);
        assertTrue(dao.getCachedOptional("dog").orElseThrow() == JSON_CACHE_SOURCE.get("dog"));
        assertTrue(dao.getCachedOptional("animal").orElseThrow() == JSON_CACHE_SOURCE.get("animal"));
        assertTrue(dao.getCachedAnimalList("dogs") == JSON_CACHE_SOURCE.get("dogs"));

        for (int call = 0; call < 2; call++) {
            final List<?> list = dao.getCachedList("dogs");
            assertTrue(list != JSON_CACHE_SOURCE.get("dogs"));
            assertEquals(2, list.size());
            assertEquals(DrDog.class, list.get(0).getClass());
            assertEquals(DrDog.class, list.get(1).getClass());
            assertEquals("woof", ((DrDog) list.get(0)).getBark());
            assertEquals("fido", ((DrDog) list.get(1)).getName());

            final Map<String, ?> map = dao.getCachedMap("cats");
            assertEquals(DrCat.class, map.get("a").getClass());
            assertEquals("meow", ((DrCat) map.get("b")).getMeow());

            final Object dog = dao.getCachedOptional("dog").orElseThrow();
            assertTrue(dog != JSON_CACHE_SOURCE.get("dog"));
            assertEquals(DrDog.class, dog.getClass());
            assertEquals("woof", ((DrDog) dog).getBark());
            assertEquals(5L, ((DrDog) dog).getId());

            assertEquals(DrAnimal.class, dao.getCachedOptional("animal").orElseThrow().getClass());
            assertEquals("generic", dao.getCachedOptional("animal").orElseThrow().getName());

            final List<DrAnimal> direct = dao.getCachedAnimalList("dogs");
            assertEquals(DrAnimal.class, direct.get(0).getClass());
            assertEquals("rex", direct.get(0).getName());
        }

        assertTrue(dao.getCachedOptional("missing").isEmpty());
    }

    // A @PrefixFieldMapping entry is ignored for a column-label prefix that itself resolves to a property of the target entity,
    // which the lookup finds leniently (ignoring case and underscores): the label is kept as it is.
    @Test
    public void testPrefixFieldMappingIgnoredForPrefixResolvingToAProperty() {
        final com.landawn.abacus.parser.ParserUtil.BeanInfo info = com.landawn.abacus.parser.ParserUtil.getBeanInfo(DrDog.class);
        final Map<String, String> prefixMap = Map.of("bark", "name", "BARK", "name", "b_ark", "name", "nm", "name");

        assertEquals("bark.x", JdbcUtil.checkPrefix(info, "bark.x", prefixMap, List.of("bark.x")));
        assertEquals("BARK.x", JdbcUtil.checkPrefix(info, "BARK.x", prefixMap, List.of("BARK.x")));
        assertEquals("b_ark.x", JdbcUtil.checkPrefix(info, "b_ark.x", prefixMap, List.of("b_ark.x")));
        // A prefix naming no property is replaced.
        assertEquals("name.x", JdbcUtil.checkPrefix(info, "nm.x", prefixMap, List.of("nm.x")));
    }

    @Test
    public void testBoundTypeVariableClassesCollectsNestedBindings() throws Exception {
        final java.lang.reflect.TypeVariable<?> t = GenericJsonCacheBase.class.getTypeParameters()[0];
        final java.lang.reflect.Type mapOfT = GenericJsonCacheBase.class.getMethod("getCachedMap", String.class).getGenericReturnType();

        assertEquals(java.util.Set.of(DrAnimal.class), DaoImpl.boundTypeVariableClasses(mapOfT, Map.of(t, DrAnimal.class)));
        // Unbound, or nothing to bind: no class.
        assertTrue(DaoImpl.boundTypeVariableClasses(mapOfT, Map.of()).isEmpty());
        // Bound to a parameterized type (List<DrChild>): its type arguments, not its raw class.
        assertEquals(java.util.Set.of(DrChild.class),
                DaoImpl.boundTypeVariableClasses(mapOfT, Map.of(t, DrUser.class.getDeclaredField("children").getGenericType())));
        assertTrue(DaoImpl.boundTypeVariableClasses(List.class, Map.of(t, DrAnimal.class)).isEmpty());
    }

    @Test
    public void testResolveBoundTypeDeeplySubstitutesNestedTypeVariables() throws Exception {
        final java.lang.reflect.TypeVariable<?> t = GenericJsonCacheBase.class.getTypeParameters()[0];
        final Map<java.lang.reflect.TypeVariable<?>, java.lang.reflect.Type> bindings = Map.of(t, DrAnimal.class);

        final java.lang.reflect.Type listOfT = GenericJsonCacheBase.class.getMethod("getCachedList", String.class).getGenericReturnType();
        final java.lang.reflect.Type resolved = DaoImpl.resolveBoundTypeDeeply(listOfT, bindings);
        assertTrue(resolved instanceof ParameterizedType);
        assertEquals(List.class, ((ParameterizedType) resolved).getRawType());
        assertArrayEquals(new java.lang.reflect.Type[] { DrAnimal.class }, ((ParameterizedType) resolved).getActualTypeArguments());
        assertEquals("java.util.List<" + DrAnimal.class.getName() + ">", resolved.getTypeName());
        assertEquals(DrAnimal.class, com.landawn.abacus.type.Type.of(resolved).elementType().javaType());

        // Nothing to substitute: the same instance.
        assertTrue(DaoImpl.resolveBoundTypeDeeply(listOfT, Map.of()) == listOfT);
        final java.lang.reflect.Type childList = DrUser.class.getDeclaredField("children").getGenericType();
        assertTrue(DaoImpl.resolveBoundTypeDeeply(childList, bindings) == childList);
    }

    // The stream fetch-size setter of DAO stream(...) and of a @Query Stream method keeps a negative fetch size (a driver's
    // streaming mode, such as MySQL Connector/J's Integer.MIN_VALUE) and one at or above the stream default, raises a smaller
    // non-negative one (0, the driver default) to JdbcUtil.DEFAULT_FETCH_SIZE_FOR_STREAM, and closing the query restores the
    // statement's original fetch size and direction.
    @Test
    public void testDaoStreamFetchSize_KeepsNegativeAndLargeRaisesSmallAndRestoresOnClose() {
        final DrUser u1 = new DrUser();
        u1.setId(61L);
        u1.setName("S1");
        userDao.insert(u1);

        final int large = JdbcUtil.DEFAULT_FETCH_SIZE_FOR_STREAM * 3;

        for (final int initialFetchSize : new int[] { Integer.MIN_VALUE, -1, 0, 1, large }) {
            final boolean raised = initialFetchSize >= 0 && initialFetchSize < JdbcUtil.DEFAULT_FETCH_SIZE_FOR_STREAM;
            final List<int[]> closedStates = new CopyOnWriteArrayList<>();
            final List<int[]> seenStates = new CopyOnWriteArrayList<>();
            final DataSource trackingDs = fetchTrackingDataSource(closedStates, seenStates, initialFetchSize);
            final DrUserDao trackedDao = JdbcUtil.createDao(DrUserDao.class, trackingDs);
            final DrUniqueNameDao trackedQueryDao = JdbcUtil.createDao(DrUniqueNameDao.class, trackingDs);

            // Built-in stream(Condition) and a custom @Query method returning a Stream.
            try (Stream<DrUser> stream = trackedDao.stream(Filters.eq("id", 61L))) {
                assertEquals(1, stream.count(), "fetch size " + initialFetchSize);
            }

            try (Stream<DrUser> stream = trackedQueryDao.findOnlyOneOrMoreFromId(61L)) {
                assertEquals(1, stream.filter(it -> it.getId() == 61L).count(), "fetch size " + initialFetchSize);
            }

            assertTrue(seenStates.stream().anyMatch(s -> s[1] == ResultSet.FETCH_FORWARD), "forward fetch direction expected, fetch size " + initialFetchSize);

            if (raised) {
                assertTrue(seenStates.stream().anyMatch(s -> s[0] == JdbcUtil.DEFAULT_FETCH_SIZE_FOR_STREAM && s[1] == ResultSet.FETCH_FORWARD),
                        "fetch size " + initialFetchSize + " must be raised to the stream default");
            } else {
                assertTrue(seenStates.stream().allMatch(s -> s[0] == initialFetchSize), "fetch size " + initialFetchSize + " must be kept");
            }

            assertTrue(closedStates.size() >= 2, "statements closed: " + closedStates.size() + ", fetch size " + initialFetchSize);

            for (final int[] closed : closedStates) {
                assertEquals(initialFetchSize, closed[0], "fetch size restored before close");
                assertEquals(ResultSet.FETCH_REVERSE, closed[1], "fetch direction restored before close");
            }
        }
    }

    // The single-property queries of the DAO proxy reject a blank property name with IllegalArgumentException, as documented
    // and as list/stream do: a blank name passed their empty check and reached the SQL builder.
    @Test
    public void testSinglePropertyQueriesRejectBlankPropertyName() {
        final com.landawn.abacus.query.condition.Condition cond = Filters.eq("id", 1L);
        final List<org.junit.jupiter.api.function.Executable> calls = List.of( //
                () -> userDao.queryForInt(" ", cond), //
                () -> userDao.queryForString("	", cond), //
                () -> userDao.queryForBoolean(" ", cond), //
                () -> userDao.queryForSingleValue(" ", cond, String.class), //
                () -> userDao.queryForUniqueNonNull(" ", cond, String.class), //
                () -> userDao.queryForInt(" ", 1L), //
                () -> userDao.queryForString(" ", 1L), //
                () -> userDao.queryForSingleValue(" ", 1L, String.class));

        for (final org.junit.jupiter.api.function.Executable call : calls) {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call);
            assertTrue(e.getMessage().contains("singleSelectPropName"), e.getMessage());
        }
    }

    // Every single-property query of the DAO proxy (the 19 Condition overloads of ReadOps and the 19 by-id overloads of
    // CrudReadOps), on a checked and an unchecked DAO: a blank property name is rejected before a connection is obtained.
    @Test
    public void testEverySinglePropertyQueryRejectsBlankPropertyNameWithoutAConnection() throws Exception {
        final java.util.concurrent.atomic.AtomicInteger connectionCount = new java.util.concurrent.atomic.AtomicInteger();
        final DataSource countingDs = (DataSource) Proxy.newProxyInstance(DaoImplDeepReviewTest.class.getClassLoader(), new Class<?>[] { DataSource.class },
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        connectionCount.incrementAndGet();
                    }

                    try {
                        return method.invoke(ds, args);
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    }
                });

        final Map<Class<?>, Object> daos = new LinkedHashMap<>();
        daos.put(DrCheckedUserDao.class, JdbcUtil.createDao(DrCheckedUserDao.class, countingDs));
        daos.put(DrPlainUserDao.class, JdbcUtil.createDao(DrPlainUserDao.class, countingDs));

        final com.landawn.abacus.query.condition.Condition cond = Filters.eq("id", 1L);
        final Jdbc.RowMapper<String> rowMapper = rs -> rs.getString(1);

        for (final Map.Entry<Class<?>, Object> daoEntry : daos.entrySet()) {
            // By signature: the unchecked interfaces redeclare the methods of the checked ones.
            final Map<String, java.lang.reflect.Method> singlePropertyQueries = new java.util.TreeMap<>();

            for (final java.lang.reflect.Method method : daoEntry.getKey().getMethods()) {
                if (method.getName().startsWith("queryFor") && method.getParameterCount() >= 2 && String.class.equals(method.getParameterTypes()[0])) {
                    singlePropertyQueries.putIfAbsent(method.getName() + Arrays.toString(method.getParameterTypes()), method);
                }
            }

            assertEquals(38, singlePropertyQueries.size(), singlePropertyQueries.keySet().toString());

            final int connectionsBefore = connectionCount.get();

            for (final String blank : new String[] { " ", "\t", " \n " }) {
                for (final Map.Entry<String, java.lang.reflect.Method> queryEntry : singlePropertyQueries.entrySet()) {
                    final java.lang.reflect.Method method = queryEntry.getValue();
                    final Class<?>[] paramTypes = method.getParameterTypes();
                    final Object[] args = new Object[paramTypes.length];
                    args[0] = blank;

                    for (int i = 1; i < paramTypes.length; i++) {
                        args[i] = com.landawn.abacus.query.condition.Condition.class.equals(paramTypes[i]) ? cond
                                : (Class.class.equals(paramTypes[i]) ? String.class : (Jdbc.RowMapper.class.equals(paramTypes[i]) ? rowMapper : 1L));
                    }

                    // The methods are declared by package-private interfaces.
                    method.setAccessible(true);

                    final String label = daoEntry.getKey().getSimpleName() + "." + queryEntry.getKey();
                    final InvocationTargetException e = assertThrows(InvocationTargetException.class, () -> method.invoke(daoEntry.getValue(), args), label);

                    assertTrue(e.getCause() instanceof IllegalArgumentException, label + ": " + e.getCause());
                    assertTrue(e.getCause().getMessage().contains("singleSelectPropName"), label + ": " + e.getCause().getMessage());
                }
            }

            assertEquals(connectionsBefore, connectionCount.get(), "a rejected call must not obtain a connection");
        }
    }

    // A fragment placeholder that is blank, or braces around nothing (or whitespace), names nothing: rejected at DAO creation for
    // each of the three fragment annotations, as is combining two of them on one parameter.
    @Test
    public void testCreateDaoRejectsBlankFragmentPlaceholdersAndCombinedFragmentAnnotations() {
        final Map<Class<?>, String> emptyPlaceholders = new LinkedHashMap<>();
        emptyPlaceholders.put(EmptyFragmentPlaceholderDao.class, "SqlFragment");
        emptyPlaceholders.put(BlankFragmentPlaceholderDao.class, "SqlFragment");
        emptyPlaceholders.put(EmptyBracesFragmentPlaceholderDao.class, "SqlFragment");
        emptyPlaceholders.put(BlankFragmentListPlaceholderDao.class, "SqlFragmentList");
        emptyPlaceholders.put(EmptyBracesFragmentListPlaceholderDao.class, "SqlFragmentList");
        emptyPlaceholders.put(BlankBracesFragmentListPlaceholderDao.class, "SqlFragmentList");
        emptyPlaceholders.put(BlankBindListPlaceholderDao.class, "BindList");
        emptyPlaceholders.put(EmptyBracesBindListPlaceholderDao.class, "BindList");
        emptyPlaceholders.put(BlankBracesBindListPlaceholderDao.class, "BindList");

        for (final Map.Entry<Class<?>, String> entry : emptyPlaceholders.entrySet()) {
            final UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class, () -> createDaoOf(entry.getKey()),
                    entry.getKey().getSimpleName());

            assertTrue(e.getMessage().startsWith("Empty placeholder name in @" + entry.getValue() + " on parameter[0] in method: "),
                    entry.getKey().getSimpleName() + ": " + e.getMessage());
        }

        final Map<Class<?>, String> combined = new LinkedHashMap<>();
        combined.put(MultipleFragmentAnnotationsDao.class, "(@BindList, @SqlFragment)");
        combined.put(FragmentAndFragmentListDao.class, "(@SqlFragment, @SqlFragmentList)");
        combined.put(FragmentListAndBindListDao.class, "(@SqlFragmentList, @BindList)");

        for (final Map.Entry<Class<?>, String> entry : combined.entrySet()) {
            final UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class, () -> createDaoOf(entry.getKey()),
                    entry.getKey().getSimpleName());

            assertTrue(e.getMessage().startsWith("Multiple SQL fragment annotations " + entry.getValue() + " cannot be combined on parameter[0] in method: "),
                    entry.getKey().getSimpleName() + ": " + e.getMessage());
        }

        final DrUser user = new DrUser();
        user.setId(7L);
        user.setName("Fragment");
        userDao.insert(user);

        assertEquals(List.of("Fragment"), JdbcUtil.createDao(ValidFragmentPlaceholdersDao.class, ds).names(List.of("name"), "dr_user", List.of(7L, 8L)));
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private Object createDaoOf(final Class<?> daoInterface) {
        return JdbcUtil.createDao((Class) daoInterface, ds);
    }

    public interface DrPerfLogDao extends UncheckedCrudDao<DrUser, Long, DrPerfLogDao> {
        @com.landawn.abacus.jdbc.annotation.PerfLog(sqlPerfLogThresholdMillis = 7, maxSqlLogLength = 123, daoMethodPerfLogThresholdMillis = 0)
        @com.landawn.abacus.jdbc.annotation.SqlLogEnabled(value = true, maxSqlLogLength = 321)
        @com.landawn.abacus.jdbc.annotation.Query("SELECT count(*) FROM dr_user")
        int countAll();
    }

    // The thread's SQL-log and SQL-perf-log settings that @SqlLogEnabled/@PerfLog apply for a DAO method are restored also when
    // logging the method's own performance throws (here the DAO logger fails in isInfoEnabled()); the invocation still succeeds.
    @Test
    public void testPerfLogAndSqlLogSettingsAreRestoredWhenMethodPerfLoggingThrows() throws Exception {
        final java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean();
        final com.landawn.abacus.logging.Logger failingLogger = org.mockito.Mockito.mock(com.landawn.abacus.logging.Logger.class);
        org.mockito.Mockito.when(failingLogger.isInfoEnabled()).thenAnswer(inv -> {
            if (armed.getAndSet(false)) {
                throw new IllegalStateException("logger failure");
            }

            return false;
        });

        final DrPerfLogDao dao;

        try (org.mockito.MockedStatic<com.landawn.abacus.logging.LoggerFactory> loggerFactory = org.mockito.Mockito
                .mockStatic(com.landawn.abacus.logging.LoggerFactory.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            loggerFactory.when(() -> com.landawn.abacus.logging.LoggerFactory.getLogger(DrPerfLogDao.class)).thenReturn(failingLogger);
            dao = JdbcUtil.createDao(DrPerfLogDao.class, ds);
        }

        final boolean priorSqlLogEnabled = JdbcUtil.isSqlLogEnabled();
        final int priorMaxSqlLogLength = JdbcUtil.sqlLogConfig().maxSqlLogLength;
        final long priorPerfThreshold = JdbcUtil.getSqlPerfLogThresholdMillis();
        final int priorMaxPerfSqlLogLength = JdbcUtil.sqlPerfLogConfig().maxSqlLogLength;

        assertEquals(0, dao.countAll()); // not armed: the method works and logs nothing

        armed.set(true);
        assertEquals(0, dao.countAll());
        assertEquals(false, armed.get(), "The failing logger must have been invoked");

        assertEquals(priorSqlLogEnabled, JdbcUtil.isSqlLogEnabled());
        assertEquals(priorMaxSqlLogLength, JdbcUtil.sqlLogConfig().maxSqlLogLength);
        assertEquals(priorPerfThreshold, JdbcUtil.getSqlPerfLogThresholdMillis());
        assertEquals(priorMaxPerfSqlLogLength, JdbcUtil.sqlPerfLogConfig().maxSqlLogLength);
    }
}
