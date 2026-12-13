package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.MappedByKey;
import com.landawn.abacus.jdbc.annotation.MergedById;
import com.landawn.abacus.jdbc.annotation.PrefixFieldMapping;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateCrudDao;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.u;

/**
 * {@code @MappedByKey}/{@code @MergedById}/{@code @PrefixFieldMapping} methods (and custom INSERTs, procedures returning
 * OUT parameters and {@code @CacheResult} methods) declared on a generic
 * intermediate interface: their return-type checks read the type the DAO binds the interface's type variable to, also
 * when the variable is bound through a nested intermediate interface, and their error messages name that type instead of
 * the type variable.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class DaoImplGenericIntermediateResultMappingTest extends TestBase {

    private static final String USER = GimUser.class.getName();

    private final JdbcDataSource dataSource = new JdbcDataSource();
    private Connection keeper;

    @BeforeAll
    void createDatabase() throws SQLException {
        dataSource.setURL("jdbc:h2:mem:dao_impl_generic_intermediate_result_mapping_" + System.nanoTime());
        keeper = dataSource.getConnection();

        try (Statement statement = keeper.createStatement()) {
            statement.execute("CREATE TABLE gim_user (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            statement.execute("INSERT INTO gim_user VALUES (1, 'a'), (2, 'b')");
        }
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

    @Test
    void typeVariablesBoundToTheWholeReturnType_areResolved() {
        final WholeDao dao = JdbcUtil.createDao(WholeDao.class, dataSource);

        final Map<Long, GimUser> byId = dao.mapAll();
        assertEquals(HashMap.class, byId.getClass());
        assertEquals(List.of(1L, 2L), new ArrayList<>(new java.util.TreeSet<>(byId.keySet())));
        assertEquals("b", byId.get(2L).getName());

        final List<GimUser> merged = dao.mergedAll();
        assertEquals(2, merged.size());
        assertEquals("a", merged.get(0).getName());

        assertEquals("b", dao.mergedOne(2L).map(GimUser::getName).orElseThrow());
        assertTrue(dao.mergedOne(99L).isEmpty());

        final List<GimUser> prefixed = dao.prefixedAll();
        assertEquals(2, prefixed.size());
        assertEquals("a", prefixed.get(0).getName());

        final GimUser inserted = new GimUser();
        inserted.setId(3L);
        inserted.setName("c");
        assertEquals(3L, dao.insertOne(inserted));
        dao.deleteById(3L);

        // A more specific Map type is honoured when the configured mapClass satisfies it.
        final LinkedHashMap<Long, GimUser> linked = JdbcUtil.createDao(LinkedMapDao.class, dataSource).linkedAll();
        assertEquals(List.of(1L, 2L), new ArrayList<>(linked.keySet()));
    }

    @Test
    void typeVariablesBoundThroughANestedIntermediateInterface_areResolved() {
        final NestedDao dao = JdbcUtil.createDao(NestedDao.class, dataSource);

        assertEquals(2, dao.mapAll().size());
        assertEquals("a", dao.mapAll().get(1L).getName());
        assertEquals(2, dao.mapAllDeclared().size());
        assertEquals(2, dao.merged().size());
        assertEquals("b", dao.mergedOne(2L).map(GimUser::getName).orElseThrow());
    }

    @Test
    void boundComponentTypeIsUsedForArrayRowsAndListsOfArrayRows() {
        final ArrayDao dao = JdbcUtil.createDao(ArrayDao.class, dataSource);
        final String[] row = dao.findPair();
        final List<String[]> rows = dao.listPairs();

        assertArrayEquals(new String[] { "a", "A" }, row);
        assertEquals(2, rows.size());
        assertArrayEquals(new String[] { "b", "B" }, rows.get(1));
    }

    public interface ArrayRows<T> {
        @Query("SELECT name, UPPER(name) FROM gim_user WHERE id = 1")
        T[] findPair();

        @Query("SELECT name, UPPER(name) FROM gim_user ORDER BY id")
        List<T[]> listPairs();
    }

    public interface ArrayDao extends UncheckedCrudDao<GimUser, Long, ArrayDao>, ArrayRows<String> {
    }

    @Test
    void arrayRowsUseTheRawClassOfAParameterizedComponent() {
        final MapArrayDao dao = JdbcUtil.createDao(MapArrayDao.class, dataSource);
        final Map<String, Object>[] pair = dao.findDetails();
        assertEquals(Map[].class, pair.getClass());
        assertEquals(Map.of("name", "a"), pair[0]);
        assertEquals(2, pair.length);
    }

    @Test
    void collectionRowsCanContainArraysOfAnInheritedMapType() {
        final MapArrayListDao dao = JdbcUtil.createDao(MapArrayListDao.class, dataSource);
        final List<Map<String, Object>[]> pairs = dao.listDetails();
        assertEquals(2, pairs.size());
        assertEquals(Map[].class, pairs.get(1).getClass());
        assertEquals(Map.of("name", "b"), pairs.get(1)[1]);
    }

    public interface SingleDetails<T> {
        @Query("SELECT '{\"name\":\"a\"}', NULL FROM gim_user WHERE id = 1")
        T[] findDetails();
    }

    public interface MultipleDetails<T> {
        @Query("SELECT NULL, '{\"name\":\"b\"}' FROM gim_user ORDER BY id")
        List<T[]> listDetails();
    }

    public interface MapArrayDao extends UncheckedCrudDao<GimUser, Long, MapArrayDao>, SingleDetails<Map<String, Object>> {
    }

    public interface MapArrayListDao extends UncheckedCrudDao<GimUser, Long, MapArrayListDao>, MultipleDetails<Map<String, Object>> {
    }

    // The rejected bindings; every message names the bound type, not the type variable the method declares.
    @Test
    void invalidBindings_areRejectedAtDaoCreationWithTheResolvedTypeInTheMessage() {
        // @MappedByKey: the default mapClass (HashMap) does not satisfy the bound LinkedHashMap.
        final String linked = creationFailure(IllegalArgumentException.class, DefaultMapClassForLinkedMapDao.class);
        assertTrue(linked.contains("The mapClass: java.util.HashMap"), linked);
        assertTrue(linked.contains("is not assignable to the declared return type: java.util.LinkedHashMap"), linked);

        // @MappedByKey: the key type of the bound Map is not the key property's.
        final String stringKey = creationFailure(IllegalArgumentException.class, StringKeyMapDao.class);
        assertTrue(stringKey.contains("annotated by @MappedByKey must be: Map<K, V>"), stringKey);
        assertTrue(stringKey.endsWith("It can't be: java.util.Map<java.lang.String, " + USER + ">"), stringKey);

        // The same through the nested interface: Base<Map<K, V>> with V bound to String.
        final String nestedValue = creationFailure(IllegalArgumentException.class, NestedStringValueDao.class);
        assertTrue(nestedValue.contains("annotated by @MappedByKey must be: Map<K, V>"), nestedValue);
        assertTrue(nestedValue.endsWith("It can't be: java.util.Map<java.lang.Long, java.lang.String>"), nestedValue);

        // @MergedById: the element type of the bound List is not the entity.
        final String stringElement = creationFailure(IllegalArgumentException.class, StringElementListDao.class);
        assertTrue(stringElement.contains("annotated by @MergedById must be: Optional/List/Collection"), stringElement);
        assertTrue(stringElement.endsWith("It can't be: java.util.List<java.lang.String>"), stringElement);

        // @MergedById: java.util.Optional and java.util.stream.Stream are no supported return types of any DAO method.
        final String javaOptional = creationFailure(UnsupportedOperationException.class, JavaOptionalDao.class);
        assertTrue(javaOptional.contains("can't be: class java.util.Optional"), javaOptional);
        final String javaStream = creationFailure(UnsupportedOperationException.class, JavaStreamDao.class);
        assertTrue(javaStream.contains("can't be: interface java.util.stream.Stream"), javaStream);

        // @PrefixFieldMapping: the element type of the bound List is not the entity.
        final String prefixed = creationFailure(IllegalArgumentException.class, StringElementPrefixDao.class);
        assertTrue(prefixed.contains("annotated by @PrefixFieldMapping must be"), prefixed);
        assertTrue(prefixed.endsWith("It can't be: java.util.List<java.lang.String>"), prefixed);

        // A custom INSERT of the entity: the bound return type is not the ID type.
        final String insertReturn = creationFailure(UnsupportedOperationException.class, StringInsertReturnDao.class);
        assertTrue(insertReturn.contains("only can be: void/Void, the 'ID' type (or a supertype), or Optional<ID>"), insertReturn);
        assertTrue(insertReturn.endsWith("It can't be: class java.lang.String"), insertReturn);

        final String batchInsertReturn = creationFailure(UnsupportedOperationException.class, StringBatchInsertReturnDao.class);
        assertTrue(batchInsertReturn.contains("only can be: void/Void/List<ID>"), batchInsertReturn);
        assertTrue(batchInsertReturn.endsWith("It can't be: java.util.List<java.lang.String>"), batchInsertReturn);

        // A procedure returning results and OUT parameters: the second type argument of the bound Tuple2 is not OutParamResult.
        final String procedure = creationFailure(UnsupportedOperationException.class, StringOutParametersProcedureDao.class);
        assertTrue(procedure.contains("must be Jdbc.OutParamResult (or a supertype)"), procedure);
        assertTrue(procedure.endsWith("Tuple2<java.util.List<" + USER + ">, java.lang.String>"), procedure);

        // @CacheResult: the bound return type is a Stream, which is not cacheable.
        final String cached = creationFailure(UnsupportedOperationException.class, CachedStreamDao.class);
        assertTrue(cached.endsWith("is not cacheable: com.landawn.abacus.util.stream.Stream<" + USER + ">"), cached);
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private String creationFailure(final Class<? extends RuntimeException> exceptionType, final Class<?> daoInterface) {
        final RuntimeException e = assertThrows(exceptionType, () -> JdbcUtil.createDao((Class) daoInterface, dataSource), daoInterface.getSimpleName());
        final String message = String.valueOf(e.getMessage());

        for (final String typeVariable : List.of("M", "L", "O", "V", "P", "R", "B", "K", "T", "C")) {
            assertFalse(message.endsWith("It can't be: " + typeVariable), message);
            assertFalse(message.endsWith("is not cacheable: " + typeVariable), message);
        }

        return message;
    }

    /** Each return type is a type variable of this interface. */
    public interface WholeBase<M, L, O, P, V> {
        @Query("SELECT id, name FROM gim_user ORDER BY id")
        @MappedByKey("id")
        M mapAll();

        @Query("SELECT id, name FROM gim_user ORDER BY id")
        @MergedById("id")
        L mergedAll();

        @Query("SELECT id, name FROM gim_user WHERE id = :id")
        @MergedById("id")
        O mergedOne(@Bind("id") long id);

        // The mapping is not used by the query: its field name only has to name a property of the bound element type.
        @Query("SELECT id, name FROM gim_user ORDER BY id")
        @PrefixFieldMapping("n=name")
        P prefixedAll();

        @Query("INSERT INTO gim_user (id, name) VALUES (:id, :name)")
        V insertOne(GimUser user);
    }

    public interface WholeDao
            extends UncheckedCrudDao<GimUser, Long, WholeDao>, WholeBase<Map<Long, GimUser>, List<GimUser>, u.Optional<GimUser>, List<GimUser>, Long> {
    }

    public interface LinkedMapBase<M> {
        @Query("SELECT id, name FROM gim_user ORDER BY id")
        @MappedByKey(value = "id", mapClass = LinkedHashMap.class)
        M linkedAll();
    }

    public interface LinkedMapDao extends UncheckedCrudDao<GimUser, Long, LinkedMapDao>, LinkedMapBase<LinkedHashMap<Long, GimUser>> {
    }

    public interface DefaultMapClassForLinkedMapDao extends UncheckedCrudDao<GimUser, Long, DefaultMapClassForLinkedMapDao>,
            WholeBase<LinkedHashMap<Long, GimUser>, List<GimUser>, u.Optional<GimUser>, List<GimUser>, Long> {
    }

    public interface StringKeyMapDao
            extends UncheckedCrudDao<GimUser, Long, StringKeyMapDao>, WholeBase<Map<String, GimUser>, List<GimUser>, u.Optional<GimUser>, List<GimUser>, Long> {
    }

    public interface StringElementListDao extends UncheckedCrudDao<GimUser, Long, StringElementListDao>,
            WholeBase<Map<Long, GimUser>, List<String>, u.Optional<GimUser>, List<GimUser>, Long> {
    }

    public interface JavaOptionalDao extends UncheckedCrudDao<GimUser, Long, JavaOptionalDao>,
            WholeBase<Map<Long, GimUser>, List<GimUser>, java.util.Optional<GimUser>, List<GimUser>, Long> {
    }

    public interface JavaStreamDao extends UncheckedCrudDao<GimUser, Long, JavaStreamDao>,
            WholeBase<Map<Long, GimUser>, java.util.stream.Stream<GimUser>, u.Optional<GimUser>, List<GimUser>, Long> {
    }

    public interface StringElementPrefixDao extends UncheckedCrudDao<GimUser, Long, StringElementPrefixDao>,
            WholeBase<Map<Long, GimUser>, List<GimUser>, u.Optional<GimUser>, List<String>, Long> {
    }

    public interface StringInsertReturnDao extends UncheckedCrudDao<GimUser, Long, StringInsertReturnDao>,
            WholeBase<Map<Long, GimUser>, List<GimUser>, u.Optional<GimUser>, List<GimUser>, String> {
    }

    public interface BatchInsertBase<R> {
        @Query(value = "INSERT INTO gim_user (id, name) VALUES (:id, :name)", batch = true)
        R insertAll(List<GimUser> users);
    }

    public interface StringBatchInsertReturnDao extends UncheckedCrudDao<GimUser, Long, StringBatchInsertReturnDao>, BatchInsertBase<List<String>> {
    }

    public interface ProcedureBase<T> {
        @Query(value = "call gim_proc()", procedure = true)
        T callProc();
    }

    public interface StringOutParametersProcedureDao
            extends UncheckedCrudDao<GimUser, Long, StringOutParametersProcedureDao>, ProcedureBase<Tuple2<List<GimUser>, String>> {
    }

    public interface CachedBase<C> {
        @CacheResult(enabled = true)
        default C cachedStream() {
            return null;
        }
    }

    public interface CachedStreamDao
            extends UncheckedNonUpdateCrudDao<GimUser, Long, CachedStreamDao>, CachedBase<com.landawn.abacus.util.stream.Stream<GimUser>> {
    }

    /** The return type is a type variable bound, by {@link NestedMid}, to a type built from further type variables. */
    public interface NestedBase<M> {
        @Query("SELECT id, name FROM gim_user ORDER BY id")
        @MappedByKey("id")
        M mapAll();
    }

    public interface NestedMid<K, V> extends NestedBase<Map<K, V>> {
        @Query("SELECT id, name FROM gim_user ORDER BY id")
        @MappedByKey("id")
        Map<K, V> mapAllDeclared();

        @Query("SELECT id, name FROM gim_user ORDER BY id")
        @MergedById("id")
        Collection<V> merged();

        @Query("SELECT id, name FROM gim_user WHERE id = :id")
        @MergedById("id")
        u.Optional<V> mergedOne(@Bind("id") K id);
    }

    public interface NestedDao extends UncheckedCrudDao<GimUser, Long, NestedDao>, NestedMid<Long, GimUser> {
    }

    public interface NestedMapOnlyMid<K, V> extends NestedBase<Map<K, V>> {
    }

    public interface NestedStringValueDao extends UncheckedCrudDao<GimUser, Long, NestedStringValueDao>, NestedMapOnlyMid<Long, String> {
    }

    @Table("gim_user")
    public static class GimUser {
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
}
