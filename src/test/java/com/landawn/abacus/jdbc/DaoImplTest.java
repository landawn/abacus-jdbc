package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerFailingOn;
import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.Serializable;
import java.io.StringReader;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.AbstractSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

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
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryo.Serializer;
import com.esotericsoftware.kryo.io.Input;
import com.esotericsoftware.kryo.io.Output;
import com.esotericsoftware.kryo.serializers.FieldSerializer;
import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.AccessFieldByMethod;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.JsonXmlConfig;
import com.landawn.abacus.annotation.JsonXmlValue;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.Cache;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.MappedByKey;
import com.landawn.abacus.jdbc.annotation.MergedById;
import com.landawn.abacus.jdbc.annotation.NonDBOperation;
import com.landawn.abacus.jdbc.annotation.OutParameter;
import com.landawn.abacus.jdbc.annotation.PerfLog;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.annotation.SqlFragmentList;
import com.landawn.abacus.jdbc.annotation.SqlLogEnabled;
import com.landawn.abacus.jdbc.annotation.SqlScript;
import com.landawn.abacus.jdbc.annotation.SqlSource;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.DaoBase;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.jdbc.dao.JoinEntityHelperIntegrationTest;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyCrudDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyJoinEntityHelperIntegrationTest;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateDao;
import com.landawn.abacus.jdbc.dao.UncheckedReadOnlyCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedReadOnlyCrudJoinEntityHelper;
import com.landawn.abacus.logging.Logger;
import com.landawn.abacus.logging.LoggerFactory;
import com.landawn.abacus.parser.ParserFactory;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.query.SqlMapper;
import com.landawn.abacus.query.condition.Binary;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.In;
import com.landawn.abacus.query.condition.Junction;
import com.landawn.abacus.query.condition.Limit;
import com.landawn.abacus.query.condition.NotIn;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.condition.Where;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Dates;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.Immutable;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.ListMultimap;
import com.landawn.abacus.util.Pair;
import com.landawn.abacus.util.RowDataset;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Triple;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.u;
import com.landawn.abacus.util.u.Optional;

@Tag("2025")
public class DaoImplTest extends TestBase {

    @Test
    void cacheBindingDiscoveryLeavesUserConditionsAlone() {
        final Condition custom = mock(Condition.class);
        Mockito.when(custom.operator()).thenReturn(Filters.eq("id", 1).operator());
        final Object[] args = { custom, Filters.or(Filters.and(Filters.eq("id", 1), custom), Filters.in("id", List.of(2, 3))) };
        Mockito.clearInvocations(custom);

        assertSame(args, DaoImpl.cacheKeyArguments(args));
        Mockito.verifyNoInteractions(custom);
    }

    @Test
    public void testPaginateAcceptsStandaloneOrderByCondition() throws SQLException {
        final SpecializedTestEntityDao dao = DaoImpl.createDao(SpecializedTestEntityDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null);

        try (var pages = dao.paginate(Filters.orderBy("id"), 10, (query, previousPage) -> {
        })) {
            assertNotNull(pages);
        }

        assertThrows(IllegalArgumentException.class, () -> dao.paginate(Filters.eq("id", 1), 10, (query, previousPage) -> {
        }));
    }

    @Test
    public void testPaginateRequiresOuterOrderByClause() throws SQLException {
        final SpecializedTestEntityDao dao = DaoImpl.createDao(SpecializedTestEntityDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null);

        assertThrows(IllegalArgumentException.class, () -> dao.paginate(Filters.eq("name", " ORDER BY id "), 10, (query, previousPage) -> {
        }));
        assertThrows(IllegalArgumentException.class,
                () -> dao.paginate(Filters.expr("id IN (SELECT id FROM other_table ORDER BY id)"), 10, (query, previousPage) -> {
                }));
        assertThrows(IllegalArgumentException.class, () -> dao.paginate(Filters.expr("id > 0 /* ORDER BY id */"), 10, (query, previousPage) -> {
        }));

        try (var pages = dao.paginate(Filters.expr("id IN (SELECT id FROM other_table ORDER BY id) ORDER\nBY id"), 10, (query, previousPage) -> {
        })) {
            assertNotNull(pages);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "name = $$ ORDER BY id $$", "name = $tag$ ( ORDER BY id $tag$", "id > 0 /* outer /* nested */ ORDER BY id */",
            "name = $$ ( $$ AND id IN (SELECT id FROM t ORDER BY id)" })
    void paginateRejectsOrderingOnlyInsideAStringCommentOrSubquery(final String literal) throws SQLException {
        final SpecializedTestEntityDao dao = postgresDao();
        final SqlExpression expression = Filters.expr(literal);
        for (final Condition cond : List.of(expression, Filters.where(expression), Criteria.builder().where(expression).build())) {
            assertThrows(IllegalArgumentException.class, () -> dao.paginate(cond, 10, (q, prev) -> {
            }), literal);
        }
    }

    // A parenthesis inside a dollar quote or nested block comment must not hide a real outer ORDER BY.
    @Test
    public void testPaginateAcceptsOuterOrderByAfterTextTheTokenizerMisreads() throws SQLException {
        final SpecializedTestEntityDao dao = postgresDao();

        for (final String literal : List.of("name = $$( $$ ORDER BY id", "name = $$) $$ ORDER BY id", "id > 0 /* /* */ ( */ ORDER BY id",
                "id > 0 /* a /* ( */ ) */ ORDER BY id")) {
            try (var pages = dao.paginate(Filters.expr(literal), 10, (query, previousPage) -> {
            })) {
                assertNotNull(pages, literal);
            }
        }

        // With balanced parentheses the tokenizer's view is trusted, so an ORDER BY only inside a subquery is still rejected.
        assertThrows(IllegalArgumentException.class,
                () -> dao.paginate(Filters.expr("name = $$ok$$ AND id IN (SELECT id FROM other_table ORDER BY id)"), 10, (query, previousPage) -> {
                }));
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Test
    public void testCreateDaoValidatesInterfaceBeforeLaterArguments() {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> DaoImpl.createDao((Class) String.class, null, null, null, null, null, null));
        assertTrue(failure.getMessage().contains("must be an interface"));
    }

    static class TestEntity {
        private long id;
        private String name;

        public long getId() {
            return id;
        }

        public void setId(long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    static class IdOnlyEntity {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(long id) {
            this.id = id;
        }
    }

    interface IdOnlyCrudDao extends CrudDao<IdOnlyEntity, Long, IdOnlyCrudDao> {
    }

    interface ValidationBeforeIdExtractorDao extends CrudDao<IdOnlyEntity, Long, ValidationBeforeIdExtractorDao> {
        @Override
        default Jdbc.BiRowMapper<Long> idExtractor() {
            throw new AssertionError("ID extractor lookup must follow argument validation");
        }

        @Query(value = "INSERT INTO id_only_entity (id) VALUES (:id)", batch = true)
        List<Long> insertBatch(Collection<IdOnlyEntity> entities, int batchSize) throws SQLException;
    }

    @Test
    public void testInsertValidatesArgumentsBeforeLookingUpCustomIdExtractor() throws SQLException {
        final ValidationBeforeIdExtractorDao dao = DaoImpl.createDao(ValidationBeforeIdExtractorDao.class, null, mockDataSourceForDaoCreation(), PSC, null,
                null, null);

        assertThrows(IllegalArgumentException.class, () -> dao.insert((IdOnlyEntity) null));
        assertThrows(IllegalArgumentException.class, () -> dao.insert(new IdOnlyEntity(), List.of()));
        assertThrows(IllegalArgumentException.class, () -> dao.insert("", new IdOnlyEntity()));
        assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(List.of(), 0));
        assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(List.of(), List.of("id"), 0));
        assertThrows(IllegalArgumentException.class, () -> dao.batchInsert("INSERT INTO id_only_entity (id) VALUES (:id)", List.of(), 0));
        assertThrows(IllegalArgumentException.class, () -> dao.insertBatch(List.of(), -1));
    }

    interface IdOnlyCrudDaoBase<TD extends IdOnlyCrudDaoBase<TD>> extends CrudDao<IdOnlyEntity, Long, TD> {
    }

    interface SpecializedIdOnlyCrudDao extends IdOnlyCrudDaoBase<SpecializedIdOnlyCrudDao> {
    }

    interface TestEntityDaoBase<TD extends TestEntityDaoBase<TD>> extends Dao<TestEntity, TD> {
    }

    interface SpecializedTestEntityDao extends TestEntityDaoBase<SpecializedTestEntityDao> {
    }

    interface SupertypeInsertReturnDao extends CrudDao<IdOnlyEntity, Long, SupertypeInsertReturnDao> {
        @Query("INSERT INTO id_only_entity (id) VALUES (:id)")
        Number insertReturningNumber(IdOnlyEntity entity) throws SQLException;

        @Query("INSERT INTO id_only_entity (id) VALUES (:id)")
        Optional<Number> insertReturningOptionalNumber(IdOnlyEntity entity) throws SQLException;

        @Query(value = "INSERT INTO id_only_entity (id) VALUES (:id)", batch = true)
        List<Number> batchInsertReturningNumbers(Collection<IdOnlyEntity> entities) throws SQLException;

        @Query(value = "INSERT INTO id_only_entity (id) VALUES (:id)", batch = true)
        java.util.ArrayList<Number> batchInsertReturningArrayList(Collection<IdOnlyEntity> entities) throws SQLException;
    }

    static class NumberIdEntity {
        @Id
        private Number id;

        public Number getId() {
            return id;
        }

        public void setId(final Number id) {
            this.id = id;
        }
    }

    interface NarrowInsertReturnDao extends CrudDao<NumberIdEntity, Number, NarrowInsertReturnDao> {
        @Query("INSERT INTO number_id_entity (id) VALUES (:id)")
        Integer insertReturningInteger(NumberIdEntity entity) throws SQLException;
    }

    interface NarrowOptionalInsertReturnDao extends CrudDao<NumberIdEntity, Number, NarrowOptionalInsertReturnDao> {
        @Query("INSERT INTO number_id_entity (id) VALUES (:id)")
        Optional<Integer> insertReturningOptionalInteger(NumberIdEntity entity) throws SQLException;
    }

    interface NarrowBatchInsertReturnDao extends CrudDao<NumberIdEntity, Number, NarrowBatchInsertReturnDao> {
        @Query(value = "INSERT INTO number_id_entity (id) VALUES (:id)", batch = true)
        List<Integer> batchInsertReturningIntegers(Collection<NumberIdEntity> entities) throws SQLException;
    }

    interface IncompatibleBatchContainerDao extends CrudDao<IdOnlyEntity, Long, IncompatibleBatchContainerDao> {
        @Query(value = "INSERT INTO id_only_entity (id) VALUES (:id)", batch = true)
        java.util.LinkedList<Long> batchInsertReturningLinkedList(Collection<IdOnlyEntity> entities) throws SQLException;
    }

    // Non-CRUD DAOs declare no ID type; IdOnlyEntity's generated id is a long, TenantRow's composite id an EntityId.
    interface NarrowNonCrudInsertReturnDao extends Dao<IdOnlyEntity, NarrowNonCrudInsertReturnDao> {
        @Query("INSERT INTO id_only_entity (id) VALUES (:id)")
        int insertReturningInt(IdOnlyEntity entity) throws SQLException;
    }

    interface NarrowNonCrudOptionalInsertReturnDao extends Dao<IdOnlyEntity, NarrowNonCrudOptionalInsertReturnDao> {
        @Query("INSERT INTO id_only_entity (id) VALUES (:id)")
        Optional<Integer> insertReturningOptionalInteger(IdOnlyEntity entity) throws SQLException;
    }

    interface NarrowNonCrudBatchInsertReturnDao extends Dao<IdOnlyEntity, NarrowNonCrudBatchInsertReturnDao> {
        @Query(value = "INSERT INTO id_only_entity (id) VALUES (:id)", batch = true)
        List<String> batchInsertReturningStrings(Collection<IdOnlyEntity> entities) throws SQLException;
    }

    interface NarrowNonCrudCompositeInsertReturnDao extends Dao<TenantRow, NarrowNonCrudCompositeInsertReturnDao> {
        @Query("INSERT INTO tenant_row (tenant_id, name) VALUES (:tenantId, :name)")
        long insertReturningLong(TenantRow row) throws SQLException;
    }

    interface WideNonCrudInsertReturnDao extends Dao<IdOnlyEntity, WideNonCrudInsertReturnDao> {
        @Query("INSERT INTO id_only_entity (id) VALUES (:id)")
        long insertReturningLong(IdOnlyEntity entity) throws SQLException;

        @Query("INSERT INTO id_only_entity (id) VALUES (:id)")
        Optional<Number> insertReturningOptionalNumber(IdOnlyEntity entity) throws SQLException;

        @Query(value = "INSERT INTO id_only_entity (id) VALUES (:id)", batch = true)
        List<Long> batchInsertReturningLongs(Collection<IdOnlyEntity> entities) throws SQLException;
    }

    interface WideNonCrudCompositeInsertReturnDao extends Dao<TenantRow, WideNonCrudCompositeInsertReturnDao> {
        @Query("INSERT INTO tenant_row (tenant_id, name) VALUES (:tenantId, :name)")
        com.landawn.abacus.util.EntityId insertReturningEntityId(TenantRow row) throws SQLException;
    }

    // An INSERT into another table returns that table's key, not the DAO entity's id, so its return type is not checked
    // against the id type (with or without a declared ID type); a method whose argument may be the entity still is.
    interface OtherTableInsertDao extends Dao<IdOnlyEntity, OtherTableInsertDao> {
        @Query("INSERT INTO audit_log (msg) VALUES (?)")
        int log(String msg) throws SQLException;

        @Query("INSERT INTO audit_log (msg) VALUES (?)")
        Optional<Integer> logReturningOptional(String msg) throws SQLException;

        @Query(value = "INSERT INTO audit_log (msg) VALUES (?)", batch = true, collectionAsSingleParameter = true)
        List<Integer> logAll(List<String> msgs) throws SQLException;
    }

    interface OtherTableInsertCrudDao extends CrudDao<IdOnlyEntity, Long, OtherTableInsertCrudDao> {
        @Query("INSERT INTO audit_log (msg) VALUES (?)")
        int log(String msg) throws SQLException;
    }

    interface MaybeEntityInsertDao extends Dao<IdOnlyEntity, MaybeEntityInsertDao> {
        @Query("INSERT INTO id_only_entity (id) VALUES (?)")
        int insertReturningInt(Object entity) throws SQLException;
    }

    interface OtherTableBatchInsertWithoutListDao extends Dao<IdOnlyEntity, OtherTableBatchInsertWithoutListDao> {
        @Query(value = "INSERT INTO audit_log (msg) VALUES (?)", batch = true, collectionAsSingleParameter = true)
        int logAll(List<String> msgs) throws SQLException;
    }

    interface MergedDao {
        @Query("select * from test")
        @MergedById("id")
        Optional<TestEntity> findMerged();
    }

    interface ProcedureDao extends Dao<TestEntity, ProcedureDao> {
        @Query(value = "call test_proc(?, ?)", procedure = true)
        void callProc(@Bind("p1") String first, String second) throws SQLException;
    }

    interface EmptyBindProcedureDao extends Dao<TestEntity, EmptyBindProcedureDao> {
        @Query(value = "call test_proc(?, ?)", procedure = true)
        void callProc(@Bind("p1") String first, @Bind String second) throws SQLException;
    }

    interface SingleEmptyBindProcedureDao extends Dao<TestEntity, SingleEmptyBindProcedureDao> {
        @Query(value = "call test_proc(?)", procedure = true)
        void callProc(@Bind String value) throws SQLException;
    }

    interface SingleEmptyBindNamedDao extends Dao<TestEntity, SingleEmptyBindNamedDao> {
        @Query("select * from test where name = :name")
        List<TestEntity> list(@Bind TestEntity parameters) throws SQLException;
    }

    interface SingleEmptyBindDynamicDao extends Dao<TestEntity, SingleEmptyBindDynamicDao> {
        @Query(value = "select * from test where {condition}", fragmentsContainNamedParameters = true)
        List<TestEntity> list(@Bind TestEntity parameters, @SqlFragment("condition") String condition) throws SQLException;
    }

    interface DisabledParametersSetterDao extends Dao<TestEntity, DisabledParametersSetterDao> {
        @Query("select * from test where id = ?")
        List<TestEntity> list(long id, Jdbc.ParametersSetter<PreparedStatement> setter) throws SQLException;
    }

    interface DisabledBiParametersSetterDao extends Dao<TestEntity, DisabledBiParametersSetterDao> {
        @Query("select * from test where id = ?")
        List<TestEntity> list(Jdbc.BiParametersSetter<PreparedStatement, Object> setter, long id) throws SQLException;
    }

    interface DisabledTriParametersSetterDao extends Dao<TestEntity, DisabledTriParametersSetterDao> {
        @Query("select * from test where id = ? and name = ?")
        List<TestEntity> list(long id, String name, Jdbc.TriParametersSetter<PreparedStatement, Object> setter) throws SQLException;
    }

    interface ProcedureListAllDao extends Dao<TestEntity, ProcedureListAllDao> {
        @Query(value = "call test_proc()", procedure = true, op = QueryOperation.listAll)
        com.landawn.abacus.util.Tuple.Tuple2<List<List<TestEntity>>, Jdbc.OutParamResult> callProc() throws SQLException;
    }

    interface ShallowProcedureListAllDao extends Dao<TestEntity, ShallowProcedureListAllDao> {
        @Query(value = "call test_proc()", procedure = true, op = QueryOperation.listAll)
        com.landawn.abacus.util.Tuple.Tuple2<List<TestEntity>, Jdbc.OutParamResult> callProc() throws SQLException;
    }

    interface InvalidOuterProcedureListAllDao extends Dao<TestEntity, InvalidOuterProcedureListAllDao> {
        @Query(value = "call test_proc()", procedure = true, op = QueryOperation.listAll)
        com.landawn.abacus.util.Tuple.Tuple2<java.util.Set<List<TestEntity>>, Jdbc.OutParamResult> callProc() throws SQLException;
    }

    interface ShallowProcedureListAllWithMapperDao extends Dao<TestEntity, ShallowProcedureListAllWithMapperDao> {
        @Query(value = "call test_proc()", procedure = true, op = QueryOperation.listAll)
        com.landawn.abacus.util.Tuple.Tuple2<List<TestEntity>, Jdbc.OutParamResult> callProc(Jdbc.RowMapper<TestEntity> mapper) throws SQLException;
    }

    interface ProcedureListAllWithoutOutDao extends Dao<TestEntity, ProcedureListAllWithoutOutDao> {
        @Query(value = "call test_proc()", procedure = true, op = QueryOperation.listAll)
        List<List<TestEntity>> callProc() throws SQLException;
    }

    interface ShallowProcedureListAllWithoutOutDao extends Dao<TestEntity, ShallowProcedureListAllWithoutOutDao> {
        @Query(value = "call test_proc()", procedure = true, op = QueryOperation.listAll)
        List<TestEntity> callProc() throws SQLException;
    }

    interface ShallowProcedureListAllWithoutOutWithMapperDao extends Dao<TestEntity, ShallowProcedureListAllWithoutOutWithMapperDao> {
        @Query(value = "call test_proc()", procedure = true, op = QueryOperation.listAll)
        List<TestEntity> callProc(Jdbc.RowMapper<TestEntity> mapper) throws SQLException;
    }

    interface InvalidConcreteProcedureListAllDao extends Dao<TestEntity, InvalidConcreteProcedureListAllDao> {
        @Query(value = "call test_proc()", procedure = true, op = QueryOperation.listAll)
        java.util.LinkedList<List<TestEntity>> callProc() throws SQLException;
    }

    interface InvalidConcreteProcedureQueryAllDao extends Dao<TestEntity, InvalidConcreteProcedureQueryAllDao> {
        @Query(value = "call test_proc()", procedure = true, op = QueryOperation.queryAll)
        java.util.LinkedList<Dataset> callProc() throws SQLException;
    }

    interface InvalidProcedureOutResultDao extends Dao<TestEntity, InvalidProcedureOutResultDao> {
        @Query(value = "call test_proc()", procedure = true)
        com.landawn.abacus.util.Tuple.Tuple2<List<TestEntity>, String> callProc() throws SQLException;
    }

    interface InvalidProcedureListContainerDao extends Dao<TestEntity, InvalidProcedureListContainerDao> {
        @Query(value = "call test_proc()", procedure = true)
        com.landawn.abacus.util.Tuple.Tuple2<java.util.Set<TestEntity>, Jdbc.OutParamResult> callProc() throws SQLException;
    }

    interface BatchBindListDao extends Dao<TestEntity, BatchBindListDao> {
        @Query(value = "UPDATE test SET status = 1 WHERE id IN ({ids})", batch = true)
        int updateBatch(@com.landawn.abacus.jdbc.annotation.BindList("ids") Collection<Long> ids) throws SQLException;
    }

    interface DuplicateBindListPlaceholderDao extends Dao<TestEntity, DuplicateBindListPlaceholderDao> {
        @Query("SELECT * FROM test WHERE id IN ({ids}) OR parent_id IN ({ids})")
        List<TestEntity> listByIds(@com.landawn.abacus.jdbc.annotation.BindList("ids") Collection<Long> ids) throws SQLException;
    }

    interface NonProcedureTuple2QueryDao extends Dao<TestEntity, NonProcedureTuple2QueryDao> {
        @Query(value = "select * from test", op = QueryOperation.query)
        com.landawn.abacus.util.Tuple.Tuple2<List<TestEntity>, Jdbc.OutParamResult> queryTuple() throws SQLException;
    }

    interface NonProcedureTuple2ListDao extends Dao<TestEntity, NonProcedureTuple2ListDao> {
        @Query(value = "select * from test", op = QueryOperation.list)
        com.landawn.abacus.util.Tuple.Tuple2<List<TestEntity>, Jdbc.OutParamResult> listTuple() throws SQLException;
    }

    interface NonProcedureTuple2DefaultDao extends Dao<TestEntity, NonProcedureTuple2DefaultDao> {
        @Query("select * from test")
        com.landawn.abacus.util.Tuple.Tuple2<List<TestEntity>, Jdbc.OutParamResult> findTuple() throws SQLException;
    }

    @SqlSource
    interface DefaultSqlSourceDao extends Dao<TestEntity, DefaultSqlSourceDao> {
        @Query("select * from test")
        List<TestEntity> list() throws SQLException;
    }

    @SqlSource("sql-source-settings.xml")
    interface SqlSourceSettingsDao extends Dao<TestEntity, SqlSourceSettingsDao> {
        @Query(id = "findWithSettings")
        List<TestEntity> findWithSettings(@Bind("name") String name) throws SQLException;
    }

    interface AmbiguousOutParameterDao extends Dao<TestEntity, AmbiguousOutParameterDao> {
        @Query(value = "{call test_proc(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(name = "out", position = 1, sqlType = Types.INTEGER)
        Jdbc.OutParamResult call();
    }

    interface ZeroPositionOutParameterDao extends Dao<TestEntity, ZeroPositionOutParameterDao> {
        @Query(value = "{call test_proc(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 0, sqlType = Types.INTEGER)
        Jdbc.OutParamResult call() throws SQLException;
    }

    interface BlankOutParameterNameDao extends Dao<TestEntity, BlankOutParameterNameDao> {
        @Query(value = "{call test_proc(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(name = "  ", sqlType = Types.INTEGER)
        Jdbc.OutParamResult run() throws SQLException;
    }

    interface DuplicateOutParameterNameDao extends Dao<TestEntity, DuplicateOutParameterNameDao> {
        @Query(value = "{call test_proc(?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(name = "result", sqlType = Types.INTEGER)
        @OutParameter(name = "result", sqlType = Types.VARCHAR)
        Jdbc.OutParamResult call() throws SQLException;
    }

    interface DuplicateOutParameterPositionDao extends Dao<TestEntity, DuplicateOutParameterPositionDao> {
        @Query(value = "{call test_proc(?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 1, sqlType = Types.INTEGER)
        @OutParameter(position = 1, sqlType = Types.VARCHAR)
        Jdbc.OutParamResult call() throws SQLException;
    }

    interface ExtraNamedBindingDao extends Dao<TestEntity, ExtraNamedBindingDao> {
        @Query("UPDATE test SET name = :name WHERE id = :id")
        int update(@Bind("name") String name, @Bind("id") long id, @Bind("unused") String unused) throws SQLException;
    }

    interface DuplicateNamedBindingDao extends Dao<TestEntity, DuplicateNamedBindingDao> {
        @Query("UPDATE test SET name = :name WHERE id = :id")
        int update(@Bind("name") String name, @Bind("name") String duplicate, @Bind("id") long id) throws SQLException;
    }

    interface MissingInjectedTimeOptInDao extends Dao<TestEntity, MissingInjectedTimeOptInDao> {
        @Query("UPDATE test SET name = :name, update_time = :now")
        int update(@Bind("name") String name) throws SQLException;
    }

    interface ZeroArgMissingInjectedTimeOptInDao extends Dao<TestEntity, ZeroArgMissingInjectedTimeOptInDao> {
        @Query("UPDATE test SET update_time = :now")
        int update() throws SQLException;
    }

    interface DuplicateFragmentPlaceholderDao extends Dao<TestEntity, DuplicateFragmentPlaceholderDao> {
        @Query("SELECT * FROM test ORDER BY {fragment}")
        List<TestEntity> list(@SqlFragment("fragment") String first, @SqlFragment("fragment") String second) throws SQLException;
    }

    interface CurrentTimeInjectionDao extends Dao<TestEntity, CurrentTimeInjectionDao> {
        @Query(value = "UPDATE test SET update_time = :now, system_time = :sysTime, system_date = :sysDate", injectCurrentTimeParameters = true)
        int updateCurrentTime() throws SQLException;
    }

    interface IncompatibleRowMapperListDao {
        @Query("select * from test")
        List<String> list(Jdbc.RowMapper<TestEntity> mapper);
    }

    // Regression: a stored-procedure DAO method declared as Stream<Dataset> with op = QueryOperation.streamAll
    // used to fail at proxy creation time because the Stream-return guard rejected anything other
    // than QueryOperation.stream / QueryOperation.DEFAULT — even though the QueryOperation.streamAll dispatch branch (procedure path)
    // was explicitly written to handle it.
    interface StreamAllProcedureDao extends Dao<TestEntity, StreamAllProcedureDao> {
        @Query(value = "call test_proc()", procedure = true, op = QueryOperation.streamAll)
        com.landawn.abacus.util.stream.Stream<Dataset> streamAll();
    }

    interface PrimitiveExtractorDao {
        @Query("select count(*) from test")
        int count(Jdbc.ResultExtractor<Integer> extractor);
    }

    interface Marker {
    }

    interface BaseDao<T> extends Dao<T, BaseDao<T>> {
    }

    interface ReorderedGenericDao extends Marker, BaseDao<TestEntity> {
    }

    interface InvalidRowFilterPositionDao extends Dao<TestEntity, InvalidRowFilterPositionDao> {
        @Query("select * from test")
        List<TestEntity> findByFilter(Jdbc.RowFilter rowFilter);
    }

    interface QueryClassifierDao {
        List<TestEntity> getEntities();

        List<TestEntity> selectWithExtractor(Jdbc.ResultExtractor<List<TestEntity>> extractor);

        String existsAsString();

        boolean existsWithMapper(Jdbc.RowMapper<TestEntity> mapper);

        boolean notifyExists();

        boolean notExistsExplicit();
    }

    interface NullableOnlyOneDao {
        u.Nullable<TestEntity> findOnlyOneByName(String name);

        u.Nullable<TestEntity> findFirstByName(String name);
    }

    interface BeanUniqueDao {
        TestEntity queryForUniqueByName(String name);
    }

    interface SqlMapperValueIdDao {
        @Query("findByName")
        List<TestEntity> findByName();
    }

    interface RollbackMaskDao extends Dao<TestEntity, RollbackMaskDao> {
        IllegalStateException PRIMARY_FAILURE = new IllegalStateException("primary DAO failure");

        @Transactional
        default void failInTransaction() {
            throw PRIMARY_FAILURE;
        }
    }

    interface PreparationFailureDao extends Dao<TestEntity, PreparationFailureDao> {
        @Query("SELECT id, name FROM test")
        List<TestEntity> listAfterPreparationFailure() throws SQLException;
    }

    // Interface with a method returning List<T> (TypeVariable) — triggers the ClassCastException bug before fix.
    interface GenericListDao<T> {
        List<T> listAll();

        // List<? extends TestEntity> — WildcardType argument — also triggered the bug.
        List<? extends TestEntity> listWildcard();
    }

    // Interface where the ResultExtractor parameter carries a TypeVariable type argument (e.g., ResultExtractor<T>).
    // Before the fix, createQueryFunctionByMethod threw ClassCastException trying to cast TypeVariable to ParameterizedType.
    interface GenericExtractorDao<T> {
        List<T> listWithExtractor(Jdbc.ResultExtractor<T> extractor);
    }

    // isFindFirst/isFindOnlyOne/isQueryForUnique test interfaces
    interface FindFirstOpDao {
        List<TestEntity> anyName();
    }

    interface FindFirstPrefixDao {
        List<TestEntity> findFirstByStatus(String status);
    }

    interface FindOnlyOneMethodDao {
        List<TestEntity> findOnlyOneById(long id);
    }

    interface SelectOnlyOneMethodDao {
        Optional<TestEntity> selectOnlyOneById(long id);
    }

    interface QueryForUniqueMethodDao {
        List<TestEntity> queryForUniqueByName(String name);
    }

    interface AnyOpDaoForUnique {
        List<TestEntity> anyName();
    }

    // isListQuery branch test interfaces
    interface ListAllOpDao {
        java.util.Set<TestEntity> getEntities();
    }

    interface MappedByKeyDao {
        @MappedByKey("id")
        java.util.Map<Long, TestEntity> findMapped();
    }

    interface IncompatibleMappedByKeyMapDao extends Dao<TestEntity, IncompatibleMappedByKeyMapDao> {
        @Query("select * from test")
        @MappedByKey("id")
        java.util.LinkedHashMap<Long, TestEntity> findMapped() throws SQLException;
    }

    interface AbstractMappedByKeyMapDao extends Dao<TestEntity, AbstractMappedByKeyMapDao> {
        @Query("select * from test")
        @MappedByKey(value = "id", mapClass = java.util.Map.class)
        java.util.Map<Long, TestEntity> findMapped() throws SQLException;
    }

    public static final class MapWithoutNoArgConstructor<K, V> extends java.util.HashMap<K, V> {
        private static final long serialVersionUID = 1L;

        public MapWithoutNoArgConstructor(final int initialCapacity) {
            super(initialCapacity);
        }
    }

    interface NoArgConstructorMappedByKeyMapDao extends Dao<TestEntity, NoArgConstructorMappedByKeyMapDao> {
        @Query("select * from test")
        @MappedByKey(value = "id", mapClass = MapWithoutNoArgConstructor.class)
        java.util.Map<Long, TestEntity> findMapped() throws SQLException;
    }

    interface TransactionalStreamDao extends Dao<TestEntity, TransactionalStreamDao> {
        @Transactional
        @Query(value = "select * from test", op = QueryOperation.stream)
        com.landawn.abacus.util.stream.Stream<TestEntity> streamAll();
    }

    interface MandatoryTransactionalStreamDao extends Dao<TestEntity, MandatoryTransactionalStreamDao> {
        @Transactional(propagation = Propagation.MANDATORY)
        @Query(value = "select * from test", op = QueryOperation.stream)
        com.landawn.abacus.util.stream.Stream<TestEntity> streamAll();
    }

    interface RequiresNewTransactionalStreamDao extends Dao<TestEntity, RequiresNewTransactionalStreamDao> {
        @Transactional(propagation = Propagation.REQUIRES_NEW)
        @Query(value = "select * from test", op = QueryOperation.stream)
        com.landawn.abacus.util.stream.Stream<TestEntity> streamAll();
    }

    interface NotSupportedTransactionalStreamDao extends Dao<TestEntity, NotSupportedTransactionalStreamDao> {
        @Transactional(propagation = Propagation.NOT_SUPPORTED)
        @Query(value = "select * from test", op = QueryOperation.stream)
        com.landawn.abacus.util.stream.Stream<TestEntity> streamAll();
    }

    interface NeverTransactionalStreamDao extends Dao<TestEntity, NeverTransactionalStreamDao> {
        @Transactional(propagation = Propagation.NEVER)
        @Query(value = "select * from test", op = QueryOperation.stream)
        com.landawn.abacus.util.stream.Stream<TestEntity> streamAll();
    }

    interface JavaTransactionalStreamDao extends Dao<TestEntity, JavaTransactionalStreamDao> {
        @Transactional
        @Query(value = "select * from test", op = QueryOperation.stream)
        java.util.stream.Stream<TestEntity> streamAll();
    }

    interface TransactionalSeqDao extends Dao<TestEntity, TransactionalSeqDao> {
        @Transactional
        default com.landawn.abacus.util.Seq<TestEntity, SQLException> seqAll() throws SQLException {
            return com.landawn.abacus.util.Seq.of(list(Filters.alwaysTrue()));
        }
    }

    interface TransactionalIteratorDao extends Dao<TestEntity, TransactionalIteratorDao> {
        @Transactional(propagation = Propagation.REQUIRES_NEW)
        default java.util.Iterator<TestEntity> iterateAll() throws SQLException {
            return list(Filters.alwaysTrue()).iterator();
        }
    }

    interface NeverTransactionalIteratorDao extends Dao<TestEntity, NeverTransactionalIteratorDao> {
        @Transactional(propagation = Propagation.NEVER)
        default com.landawn.abacus.util.ObjIterator<TestEntity> iterateAll() throws SQLException {
            return com.landawn.abacus.util.ObjIterator.of(list(Filters.alwaysTrue()));
        }
    }

    interface SupportsTransactionalSeqDao extends Dao<TestEntity, SupportsTransactionalSeqDao> {
        @Transactional(propagation = Propagation.SUPPORTS)
        default com.landawn.abacus.util.Seq<TestEntity, SQLException> seqAll() throws SQLException {
            return com.landawn.abacus.util.Seq.of(list(Filters.alwaysTrue()));
        }
    }

    interface UpdateOpDao {
        int updateCount();
    }

    // isExistsQuery branch test interfaces
    interface ExistsOpDao {
        boolean checkExists();
    }

    // getFirstReturnEleType / getSecondReturnEleType / getFirstReturnEleEleType test interfaces
    interface FirstReturnEleDao {
        java.util.List<TestEntity> getEntities();
    }

    interface SecondReturnEleDao {
        java.util.Map<String, TestEntity> getMapped();
    }

    interface FirstReturnEleEleDao {
        java.util.List<java.util.List<TestEntity>> getNested();
    }

    interface SecondReturnEleEleDao {
        java.util.List<java.util.Set<TestEntity>> getNestedSets();
    }

    // Non-parameterized return type for getFirstReturnEleType null path
    interface PlainReturnDao {
        TestEntity getEntity();
    }

    // Default method for createMethodHandle test
    interface DefaultMethodDao {
        default String greeting() {
            return "hello";
        }
    }

    interface NoArgDefaultMethodDao extends Dao<TestEntity, NoArgDefaultMethodDao> {
        @NonDBOperation
        default String greeting() {
            return "hello";
        }
    }

    interface MultipleSqlDefaultMethodDao extends Dao<TestEntity, MultipleSqlDefaultMethodDao> {
        @Query({ "SELECT 1", "SELECT 2" })
        @NonDBOperation
        default String consumeAndMutateFirstSql(final String... sqls) {
            final String firstSql = sqls[0];
            sqls[0] = "mutated";
            return firstSql;
        }
    }

    interface SqlIdDefaultMethodDao extends Dao<TestEntity, SqlIdDefaultMethodDao> {
        @SqlScript(id = "selectOne")
        String SELECT_ONE = "SELECT 1";

        @Query({ "selectOne", " SELECT 2; " })
        @NonDBOperation
        default List<String> statements(final String... sqls) {
            return List.of(sqls);
        }

        @Query(id = "selectOne")
        @NonDBOperation
        default String firstSql(final String... sqls) {
            return sqls[0];
        }
    }

    // A nested interface that the DAO also extends: its fields are reached both as fields of one of the DAO's interfaces and
    // as fields of a class nested in one of them.
    interface SharedDefinitions {
        interface Nested {
            @SqlScript(id = "nestedSelectOne")
            String NESTED_SELECT_ONE = "SELECT 1";

            CountingHandler NESTED_HANDLER = new CountingHandler();
        }
    }

    interface NestedDefinitionsDao extends Dao<TestEntity, NestedDefinitionsDao>, SharedDefinitions, SharedDefinitions.Nested {
        @Query(id = "nestedSelectOne")
        @NonDBOperation
        default String firstSql(final String... sqls) {
            return sqls[0];
        }

        @com.landawn.abacus.jdbc.annotation.Handler(qualifier = "NESTED_HANDLER")
        default String handled() {
            return "handled";
        }
    }

    static final class CountingHandler implements Jdbc.Handler<Object> {
        final java.util.concurrent.atomic.AtomicInteger beforeInvokeCount = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public void beforeInvoke(final Object proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            beforeInvokeCount.incrementAndGet();
        }
    }

    interface MissingSqlIdDefaultMethodDao extends Dao<TestEntity, MissingSqlIdDefaultMethodDao> {
        @Query(id = "missingSql")
        @NonDBOperation
        default String firstSql(final String... sqls) {
            return sqls[0];
        }
    }

    interface InvalidSqlIdDefaultMethodDao extends Dao<TestEntity, InvalidSqlIdDefaultMethodDao> {
        @Query(id = "not-valid")
        @NonDBOperation
        default String firstSql(final String... sqls) {
            return sqls[0];
        }
    }

    static final class StubQuery extends AbstractQuery<PreparedStatement, StubQuery> {
        private final Dataset dataset;

        StubQuery(Dataset dataset) {
            super(mock(PreparedStatement.class));
            this.dataset = dataset;
        }

        @Override
        public <R> R query(Jdbc.ResultExtractor<? extends R> resultExtractor) {
            return (R) dataset;
        }
    }

    @Test
    @Tag("integration")
    void testMergedByIdReturnsAbacusOptional() throws Exception {
        Method daoMethod = MergedDao.class.getMethod("findMerged");
        Method factory = DaoImpl.class.getDeclaredMethod("createQueryFunctionByMethod", Class.class, Method.class, Map.class, String.class, List.class,
                Map.class, boolean.class, boolean.class, boolean.class, QueryOperation.class, boolean.class, String.class);
        factory.setAccessible(true);

        @SuppressWarnings("unchecked")
        Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException> func = (Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException>) factory
                .invoke(null, TestEntity.class, daoMethod, Map.of(), null, List.of("id"), null, true, false, false, QueryOperation.DEFAULT, false,
                        "MergedDao.findMerged");

        Object result = applyToRows(func, "SELECT 1 AS \"id\", 'name' AS \"name\"");

        assertTrue(result instanceof Optional);

        TestEntity resultEntity = (TestEntity) ((Optional<?>) result).orElseNull();
        assertNotNull(resultEntity);
        assertEquals(1L, resultEntity.getId());
        assertEquals("name", resultEntity.getName());
    }

    @Test
    @Tag("integration")
    public void testMergedByIdReturnsEmptyOptionalForEmptyDataset() throws Exception {
        Method daoMethod = MergedDao.class.getMethod("findMerged");
        Method factory = DaoImpl.class.getDeclaredMethod("createQueryFunctionByMethod", Class.class, Method.class, Map.class, String.class, List.class,
                Map.class, boolean.class, boolean.class, boolean.class, QueryOperation.class, boolean.class, String.class);
        factory.setAccessible(true);

        @SuppressWarnings("unchecked")
        Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException> func = (Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException>) factory
                .invoke(null, TestEntity.class, daoMethod, Map.of(), null, List.of("id"), null, true, false, false, QueryOperation.DEFAULT, false,
                        "MergedDao.findMergedEmpty");

        Object result = applyToRows(func, "SELECT 1 AS \"id\", 'name' AS \"name\" WHERE FALSE");

        assertTrue(result instanceof Optional);
        assertTrue(((Optional<?>) result).isEmpty());
    }

    private static Object applyToRows(final Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException> func, final String sql) throws SQLException {
        try (Connection conn = java.sql.DriverManager.getConnection("jdbc:h2:mem:")) {
            return func.apply(JdbcUtil.prepareQuery(conn, sql), new Object[0]);
        }
    }

    interface RowMapperImmutableReturnDao {
        ImmutableList<Integer> list(Jdbc.RowMapper<Integer> rowMapper);

        ImmutableList<Integer> list(Jdbc.RowFilter rowFilter, Jdbc.RowMapper<Integer> rowMapper);

        ImmutableList<Integer> list(Jdbc.BiRowMapper<Integer> rowMapper);

        ImmutableList<Integer> list(Jdbc.BiRowFilter rowFilter, Jdbc.BiRowMapper<Integer> rowMapper);

        com.landawn.abacus.util.ImmutableSet<Integer> set(Jdbc.RowMapper<Integer> rowMapper);
    }

    /** Returns the rows 3, 1, 2 from every row-mapper stream overload, ignoring the mapper and filter. */
    @SuppressWarnings("unchecked")
    static final class RowStreamStubQuery extends AbstractQuery<PreparedStatement, RowStreamStubQuery> {
        RowStreamStubQuery() {
            super(mock(PreparedStatement.class));
        }

        @Override
        public <T> com.landawn.abacus.util.stream.Stream<T> stream(final Jdbc.RowMapper<? extends T> rowMapper) {
            return (com.landawn.abacus.util.stream.Stream<T>) com.landawn.abacus.util.stream.Stream.of(3, 1, 2);
        }

        @Override
        public <T> com.landawn.abacus.util.stream.Stream<T> stream(final Jdbc.BiRowMapper<? extends T> rowMapper) {
            return (com.landawn.abacus.util.stream.Stream<T>) com.landawn.abacus.util.stream.Stream.of(3, 1, 2);
        }

        @Override
        public <T> com.landawn.abacus.util.stream.Stream<T> stream(final Jdbc.RowFilter rowFilter, final Jdbc.RowMapper<? extends T> rowMapper) {
            return (com.landawn.abacus.util.stream.Stream<T>) com.landawn.abacus.util.stream.Stream.of(3, 1, 2);
        }

        @Override
        public <T> com.landawn.abacus.util.stream.Stream<T> stream(final Jdbc.BiRowFilter rowFilter, final Jdbc.BiRowMapper<? extends T> rowMapper) {
            return (com.landawn.abacus.util.stream.Stream<T>) com.landawn.abacus.util.stream.Stream.of(3, 1, 2);
        }
    }

    // The RowMapper/BiRowMapper branches of custom query methods (createDao doesn't let users reach them at present) wrap an
    // Immutable* collection return type like the automatic-mapping branch, instead of returning the mutable collection that
    // Suppliers.ofCollection creates, which failed with ClassCastException at the proxy boundary.
    @Test
    public void testRowMapperBranchesWrapImmutableCollectionReturnTypes() throws Exception {
        final Method factory = DaoImpl.class.getDeclaredMethod("createQueryFunctionByMethod", Class.class, Method.class, Map.class, String.class, List.class,
                Map.class, boolean.class, boolean.class, boolean.class, QueryOperation.class, boolean.class, String.class);
        factory.setAccessible(true);

        final Object[][] cases = { { "list", new Class<?>[] { Jdbc.RowMapper.class } },
                { "list", new Class<?>[] { Jdbc.RowFilter.class, Jdbc.RowMapper.class } }, { "list", new Class<?>[] { Jdbc.BiRowMapper.class } },
                { "list", new Class<?>[] { Jdbc.BiRowFilter.class, Jdbc.BiRowMapper.class } }, { "set", new Class<?>[] { Jdbc.RowMapper.class } } };

        for (final Object[] c : cases) {
            final Class<?>[] paramTypes = (Class<?>[]) c[1];
            final Method daoMethod = RowMapperImmutableReturnDao.class.getMethod((String) c[0], paramTypes);

            @SuppressWarnings("unchecked")
            final Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException> func = (Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException>) factory
                    .invoke(null, TestEntity.class, daoMethod, Map.of(), null, null, null, false, true, paramTypes.length == 2, QueryOperation.DEFAULT, false,
                            daoMethod.toString());

            final Object result = func.apply(new RowStreamStubQuery(), new Object[paramTypes.length]);

            assertTrue(daoMethod.getReturnType().isInstance(result), daoMethod + " returned " + result.getClass());
            assertEquals(Set.of(1, 2, 3), new java.util.HashSet<>((Collection<?>) result), daoMethod.toString());
        }
    }

    interface IdLessMergedByIdDao extends Dao<DaoImplTest.NameOnlyEntity, IdLessMergedByIdDao> {
        @Query("SELECT name FROM name_only_entity")
        @MergedById
        List<DaoImplTest.NameOnlyEntity> listMerged() throws SQLException;
    }

    interface BlankMergedIdDao extends Dao<TestEntity, BlankMergedIdDao> {
        @Query("SELECT id, name FROM test")
        @MergedById("id, ")
        List<TestEntity> listMerged() throws SQLException;
    }

    // Regression: splitting an empty @MergedById id list produced [""], so an id-less entity got the misleading
    // "No method found by merged id: " instead of the intended "can't be null or empty" error, and a trailing comma
    // ("id, ") was rejected as an unknown property "".
    @Test
    public void testMergedByIdIgnoresEmptyIdNames() throws SQLException {
        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> DaoImpl.createDao(IdLessMergedByIdDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertTrue(thrown.getMessage().contains("can't be null or empty"), thrown.getMessage());

        assertNotNull(DaoImpl.createDao(BlankMergedIdDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
    }

    @Test
    void testProcedureBindRequiresAllParamsBound() {
        final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
                () -> JdbcUtil.createDao(ProcedureDao.class, mockDataSourceForDaoCreation()));
        assertTrue(ex.getMessage().contains("either all procedure parameters must be bound"), ex::getMessage);
    }

    // BUG FIX: a bare @Bind (empty value) resolves to the compiled parameter name when compiled with
    // '-parameters', or fails DAO initialization with UnsupportedOperationException when compiled without
    // '-parameters' (matching @BindList/@SqlFragment/@SqlFragmentList).
    @Test
    @Tag("2025")
    void testProcedureBindRejectsEmptyBindNameAmongNamedOnes() throws Exception {
        final boolean namePresent = EmptyBindProcedureDao.class.getMethod("callProc", String.class, String.class).getParameters()[1].isNamePresent();

        if (namePresent) {
            assertNotNull(JdbcUtil.createDao(EmptyBindProcedureDao.class, mockDataSourceForDaoCreation()));
        } else {
            final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
                    () -> JdbcUtil.createDao(EmptyBindProcedureDao.class, mockDataSourceForDaoCreation()));
            assertTrue(ex.getMessage().contains("non-empty"), ex::getMessage);
        }
    }

    @Test
    void testSingleBareBindIsRejectedForProcedureAndNamedParameters() throws Exception {
        final boolean procNamePresent = SingleEmptyBindProcedureDao.class.getMethod("callProc", String.class).getParameters()[0].isNamePresent();
        final boolean namedNamePresent = SingleEmptyBindNamedDao.class.getMethod("list", TestEntity.class).getParameters()[0].isNamePresent();
        final boolean dynamicNamePresent = SingleEmptyBindDynamicDao.class.getMethod("list", TestEntity.class, String.class).getParameters()[0].isNamePresent();

        if (procNamePresent) {
            assertNotNull(DaoImpl.createDao(SingleEmptyBindProcedureDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        } else {
            assertThrows(UnsupportedOperationException.class,
                    () -> DaoImpl.createDao(SingleEmptyBindProcedureDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        }

        if (namedNamePresent) {
            // Parameter name 'parameters' does not match ':name' in SQL -> IllegalArgumentException.
            assertThrows(IllegalArgumentException.class,
                    () -> DaoImpl.createDao(SingleEmptyBindNamedDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        } else {
            // Without '-parameters', empty @Bind fails parameter-name resolution with UnsupportedOperationException.
            assertThrows(UnsupportedOperationException.class,
                    () -> DaoImpl.createDao(SingleEmptyBindNamedDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        }

        if (dynamicNamePresent) {
            assertNotNull(JdbcUtil.createDao(SingleEmptyBindDynamicDao.class, mockDataSourceForDaoCreation()));
        } else {
            final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
                    () -> JdbcUtil.createDao(SingleEmptyBindDynamicDao.class, mockDataSourceForDaoCreation()));
            assertTrue(ex.getMessage().contains("non-empty"), ex::getMessage);
        }
    }

    @Test
    void testParametersSetterIsRejectedRegardlessOfParameterPosition() throws SQLException {
        assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(DisabledParametersSetterDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(DisabledBiParametersSetterDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(DisabledTriParametersSetterDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
    }

    // BUG FIX: a batch @Query whose Collection parameter also carries @BindList used to pass DAO
    // initialization even though the collection cannot simultaneously supply the batch rows and be
    // expanded into IN-clause placeholders — the first call failed with a confusing bind-shape error.
    // The combination must be rejected at creation time.
    @Test
    @Tag("2025")
    void testBatchWithBindListRejectedAtCreation() throws SQLException {
        final DataSource dataSource = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        Mockito.when(dataSource.getConnection()).thenReturn(connection);
        Mockito.when(connection.getMetaData()).thenReturn(metadata);
        Mockito.when(metadata.getDatabaseProductName()).thenReturn("H2");
        Mockito.when(metadata.getDatabaseProductVersion()).thenReturn("2");

        final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                () -> JdbcUtil.createDao(BatchBindListDao.class, dataSource));

        assertTrue(thrown.getMessage().contains("@BindList"));
    }

    // BUG FIX: a @BindList placeholder referenced more than once in the SQL used to pass DAO
    // initialization; Strings.replaceAll expanded every textual occurrence into '?' lists but the
    // collection values were bound only once, so the first call failed with a confusing
    // parameter-count mismatch. The combination must be rejected at creation time.
    @Test
    @Tag("2025")
    void testDuplicateBindListPlaceholderRejectedAtCreation() throws SQLException {
        final DataSource dataSource = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        Mockito.when(dataSource.getConnection()).thenReturn(connection);
        Mockito.when(connection.getMetaData()).thenReturn(metadata);
        Mockito.when(metadata.getDatabaseProductName()).thenReturn("H2");
        Mockito.when(metadata.getDatabaseProductVersion()).thenReturn("2");

        final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                () -> JdbcUtil.createDao(DuplicateBindListPlaceholderDao.class, dataSource));

        assertTrue(thrown.getMessage().contains("appears more than once"));
    }

    // BUG FIX: op = QueryOperation.query with a Tuple2 return type on a NON-procedure method used to
    // pass DAO initialization even though Tuple2 results are only produced on the procedure path
    // (result sets + OUT parameters); the method fell through to the single-value dispatch and failed
    // obscurely at execution. The combination must be rejected at creation time.
    @Test
    @Tag("2025")
    void testNonProcedureQueryOperationWithTuple2ReturnRejectedAtCreation() throws SQLException {
        final DataSource dataSource = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        Mockito.when(dataSource.getConnection()).thenReturn(connection);
        Mockito.when(connection.getMetaData()).thenReturn(metadata);
        Mockito.when(metadata.getDatabaseProductName()).thenReturn("H2");
        Mockito.when(metadata.getDatabaseProductVersion()).thenReturn("2");

        final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                () -> JdbcUtil.createDao(NonProcedureTuple2QueryDao.class, dataSource));

        assertTrue(thrown.getMessage().contains("not supported by the specified queryOperation"));
    }

    // Regression: the same Tuple2-on-a-non-procedure gap existed for op = QueryOperation.list and for the DEFAULT
    // operation. isListQuery deliberately treats a Tuple2 return as non-list (procedure dispatch), so the method
    // silently fell through to the single-value dispatch (queryForSingleValue(Tuple2.class)) and failed only at
    // execution. Every non-procedure Tuple2 return must be rejected at creation time.
    @Test
    void testNonProcedureTuple2ReturnRejectedAtCreationForListAndDefaultOperations() throws SQLException {
        final UnsupportedOperationException listThrown = assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(NonProcedureTuple2ListDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertTrue(listThrown.getMessage().contains("procedure=true"));

        final UnsupportedOperationException defaultThrown = assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(NonProcedureTuple2DefaultDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertTrue(defaultThrown.getMessage().contains("procedure=true"));
    }

    // Regression: the procedure path produces a Tuple2 only for list/query/DEFAULT/listAll/queryAll. With
    // findFirst/findOnlyOne/queryForSingle/queryForUnique a procedure's Tuple2 return passed DAO creation and fell through
    // to the single-value dispatch (queryForSingleValue(Tuple2.class)), failing only at execution.
    @Test
    void testProcedureTuple2ReturnRejectedAtCreationForSingleResultOperations() throws SQLException {
        for (final Class<? extends Dao> daoClass : List.of(ProcedureTuple2FindFirstDao.class, ProcedureTuple2FindOnlyOneDao.class,
                ProcedureTuple2QueryForSingleDao.class, ProcedureTuple2QueryForUniqueDao.class)) {
            final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                    () -> DaoImpl.createDao(daoClass, null, mockDataSourceForDaoCreation(), PSC, null, null, null), daoClass.getSimpleName());
            assertTrue(thrown.getMessage().contains("not supported by the specified queryOperation"), thrown.getMessage());
        }
    }

    interface ProcedureTuple2FindFirstDao extends Dao<TestEntity, ProcedureTuple2FindFirstDao> {
        @Query(value = "call test_proc()", procedure = true, op = QueryOperation.findFirst)
        com.landawn.abacus.util.Tuple.Tuple2<TestEntity, Jdbc.OutParamResult> callProc() throws SQLException;
    }

    interface ProcedureTuple2FindOnlyOneDao extends Dao<TestEntity, ProcedureTuple2FindOnlyOneDao> {
        @Query(value = "call test_proc()", procedure = true, op = QueryOperation.findOnlyOne)
        com.landawn.abacus.util.Tuple.Tuple2<TestEntity, Jdbc.OutParamResult> callProc() throws SQLException;
    }

    interface ProcedureTuple2QueryForSingleDao extends Dao<TestEntity, ProcedureTuple2QueryForSingleDao> {
        @Query(value = "call test_proc()", procedure = true, op = QueryOperation.queryForSingle)
        com.landawn.abacus.util.Tuple.Tuple2<Long, Jdbc.OutParamResult> callProc() throws SQLException;
    }

    interface ProcedureTuple2QueryForUniqueDao extends Dao<TestEntity, ProcedureTuple2QueryForUniqueDao> {
        @Query(value = "call test_proc()", procedure = true, op = QueryOperation.queryForUnique)
        com.landawn.abacus.util.Tuple.Tuple2<Long, Jdbc.OutParamResult> callProc() throws SQLException;
    }

    @Test
    void testResultExtractorPrimitiveReturnTypeCompatibility() throws Exception {
        Method daoMethod = PrimitiveExtractorDao.class.getMethod("count", Jdbc.ResultExtractor.class);
        Method factory = DaoImpl.class.getDeclaredMethod("createQueryFunctionByMethod", Class.class, Method.class, Map.class, String.class, List.class,
                Map.class, boolean.class, boolean.class, boolean.class, QueryOperation.class, boolean.class, String.class);
        factory.setAccessible(true);

        @SuppressWarnings("unchecked")
        Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException> func = (Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException>) factory
                .invoke(null, TestEntity.class, daoMethod, Map.of(), null, null, null, true, true, false, QueryOperation.DEFAULT, false,
                        "PrimitiveExtractorDao.count");

        assertNotNull(func);

        // Verify the function is actually invocable and returns a value from the extractor
        Dataset dataset = new RowDataset(ImmutableList.of("cnt"), ImmutableList.of(ImmutableList.of(42)));
        Jdbc.ResultExtractor<Integer> extractor = rs -> 42;
        Object result = func.apply(new StubQuery(dataset), new Object[] { extractor });
        // The factory should produce a function that returns a non-null result from the query
        assertNotNull(result);
        // Verify the result is a Dataset containing the expected data
        assertTrue(result instanceof Dataset, "Expected a Dataset result from the query function");
        assertEquals(1, ((Dataset) result).size(), "Dataset should contain one row");
    }

    @Test
    void testCreateDaoWithReorderedGenericInterfaces() throws Exception {
        ReorderedGenericDao dao = DaoImpl.createDao(ReorderedGenericDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null);
        assertNotNull(dao);
        // Verify the proxy implements both the DAO interface and the Marker interface
        assertTrue(dao instanceof BaseDao, "Should implement BaseDao");
        assertTrue(dao instanceof Marker, "Should implement Marker");
        // Verify the proxy is not accidentally the raw interface class itself
        assertFalse(dao.getClass().equals(ReorderedGenericDao.class), "Should be a proxy, not the interface itself");
    }

    interface IdOnlyUncheckedCrudDao extends com.landawn.abacus.jdbc.dao.UncheckedCrudDao<IdOnlyEntity, Long, IdOnlyUncheckedCrudDao> {
    }

    // update(entity) and batchUpdate(entities[, batchSize]) of an entity class without an updatable non-ID property return 0
    // without executing any statement (the batch twins with more than one element would otherwise open a transaction too).
    @Test
    void testCreateDaoWithIdOnlyEntityDoesNotBuildEmptyUpdateSql() throws Exception {
        final DataSource ds = mockDataSourceForDaoCreation();
        IdOnlyCrudDao dao = DaoImpl.createDao(IdOnlyCrudDao.class, null, ds, PSC, null, null, null);
        IdOnlyUncheckedCrudDao uncheckedDao = DaoImpl.createDao(IdOnlyUncheckedCrudDao.class, null, ds, PSC, null, null, null);

        assertNotNull(dao);
        assertNotNull(uncheckedDao);
        Mockito.clearInvocations(ds);

        assertEquals(0, dao.update(new IdOnlyEntity()));
        assertEquals(0, dao.batchUpdate(List.of(new IdOnlyEntity(), new IdOnlyEntity())));
        assertEquals(0, dao.batchUpdate(List.of(new IdOnlyEntity(), new IdOnlyEntity()), 1));
        assertEquals(0, uncheckedDao.update(new IdOnlyEntity()));
        assertEquals(0, uncheckedDao.batchUpdate(List.of(new IdOnlyEntity(), new IdOnlyEntity())));
        assertEquals(0, uncheckedDao.batchUpdate(List.of(new IdOnlyEntity(), new IdOnlyEntity()), 1));

        Mockito.verify(ds, Mockito.never()).getConnection();
    }

    interface NoCacheAnnotationNonUpdateDao extends com.landawn.abacus.jdbc.dao.UncheckedNonUpdateDao<TestEntity, NoCacheAnnotationNonUpdateDao> {
    }

    // A DefaultDaoCache owns a pool that registers a JVM shutdown hook and a periodic eviction task which are never
    // released, so createDao must allocate one only when the DAO declares result caching.
    @Test
    void testCreateDaoAllocatesDefaultDaoCacheOnlyWhenCacheAnnotationsAreDeclared() throws Exception {
        try (org.mockito.MockedConstruction<Jdbc.DefaultDaoCache> constructed = Mockito.mockConstruction(Jdbc.DefaultDaoCache.class)) {
            assertNotNull(DaoImpl.createDao(IdOnlyCrudDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
            assertNotNull(DaoImpl.createDao(NoCacheAnnotationNonUpdateDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
            assertEquals(0, constructed.constructed().size());

            assertNotNull(DaoImpl.createDao(CacheDisabledOverrideDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
            assertEquals(1, constructed.constructed().size());
        }
    }

    @Test
    void testInsertReturnTypeAcceptsIdSupertype() throws Exception {
        final SupertypeInsertReturnDao dao = assertDoesNotThrow(
                () -> DaoImpl.createDao(SupertypeInsertReturnDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));

        assertNotNull(dao);
        assertTrue(dao.batchInsertReturningArrayList(List.of()).isEmpty());
    }

    @Test
    void testInsertReturnTypeRejectsNarrowerIdSubtype() throws Exception {
        final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(NarrowInsertReturnDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));

        assertTrue(thrown.getMessage().contains("return type of insert operations"));
    }

    @Test
    void testInsertReturnTypeRejectsNarrowerOptionalIdSubtype() throws Exception {
        final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(NarrowOptionalInsertReturnDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));

        assertTrue(thrown.getMessage().contains("Optional"));
    }

    @Test
    void testBatchInsertReturnTypeRejectsNarrowerIdSubtype() throws Exception {
        final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(NarrowBatchInsertReturnDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));

        assertTrue(thrown.getMessage().contains("batch insert operations"));
    }

    @Test
    void testBatchInsertReturnTypeRejectsIncompatibleListImplementation() throws Exception {
        final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(IncompatibleBatchContainerDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));

        assertTrue(thrown.getMessage().contains("batch insert operations"));
    }

    // A non-CRUD DAO has no declared ID type, so the INSERT return type used to be accepted unchecked: an int method
    // for a long id inserted the row and then failed with ClassCastException. It is now checked against the id
    // property's type (EntityId for a composite id) at DAO creation, like a CRUD DAO's declared ID type.
    @Test
    void testNonCrudInsertReturnTypeIsCheckedAgainstIdPropertyType() throws Exception {
        assertTrue(assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(NarrowNonCrudInsertReturnDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null)).getMessage()
                        .contains("return type of insert operations"));
        assertTrue(assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(NarrowNonCrudOptionalInsertReturnDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null)).getMessage()
                        .contains("return type of insert operations"));
        assertTrue(assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(NarrowNonCrudBatchInsertReturnDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null)).getMessage()
                        .contains("return type of batch insert operations"));
        assertTrue(assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(NarrowNonCrudCompositeInsertReturnDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null)).getMessage()
                        .contains("return type of insert operations"));

        assertNotNull(DaoImpl.createDao(WideNonCrudInsertReturnDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertNotNull(DaoImpl.createDao(WideNonCrudCompositeInsertReturnDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
    }

    @Test
    void testInsertIntoAnotherTableReturnTypeIsNotCheckedAgainstIdPropertyType() throws Exception {
        assertNotNull(DaoImpl.createDao(OtherTableInsertDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertNotNull(DaoImpl.createDao(OtherTableInsertCrudDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));

        // Guards: an argument that may hold the entity keeps the check; a batch insert still needs a List return type.
        assertTrue(assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(MaybeEntityInsertDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null)).getMessage()
                        .contains("return type of insert operations"));
        assertTrue(assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(OtherTableBatchInsertWithoutListDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null)).getMessage()
                        .contains("return type of batch insert operations"));
    }

    @Test
    void testDaoPoolUsesCollisionSafeCompositeKeys() throws Exception {
        final DataSource dataSource = mockDataSourceForDaoCreation();
        final IdOnlyCrudDao dao = DaoImpl.createDao(IdOnlyCrudDao.class, null, dataSource, PSC, null, null, null);
        final Object key = pooledKey(dao);

        assertNotNull(key);
        assertFalse(key instanceof String, "DAO pool correctness must not depend on a concatenated identity-hash string");
        assertTrue(key.equals(key), "DAO cache keys must be reflexive");
        assertFalse(key.equals(dao), "DAO cache keys must be distinct from their values");
        assertSame(dao, DaoImpl.createDao(IdOnlyCrudDao.class, null, dataSource, PSC, null, null, null));
    }

    @ParameterizedTest(name = "distinct DAO pool keys for different {0}")
    @ValueSource(strings = { "interface", "table", "source", "mapper", "cache", "executor", "dsl", "dialect", "handler" })
    void daoPool_differentConfigurationsNeverShareAProxy(final String difference) throws Exception {
        final DataSource source = mockDataSourceForDaoCreation();
        final var type = NoCacheAnnotationNonUpdateDao.class;
        final SqlDialect dialect = PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("PostgreSQL", "16")).build();
        final Supplier<NoCacheAnnotationNonUpdateDao> create = "handler".equals(difference) || "dialect".equals(difference)
                ? () -> DaoImpl.createDaoForDialect(type, source, dialect, null)
                : () -> DaoImpl.createDao(type, null, source, PSC, null, null, null);
        final var original = create.get();
        final Object other = switch (difference) {
            case "interface" -> DaoImpl.createDao(IdOnlyCrudDao.class, null, source, PSC, null, null, null);
            case "table" -> DaoImpl.createDao(type, "archive", source, PSC, null, null, null);
            case "source" -> DaoImpl.createDao(type, null, mockDataSourceForDaoCreation(), PSC, null, null, null);
            case "mapper" -> DaoImpl.createDao(type, null, source, PSC, new SqlMapper(), null, null);
            case "cache" -> DaoImpl.createDao(type, null, source, PSC, null, Jdbc.DaoCache.createByMap(), null);
            case "executor" -> DaoImpl.createDao(type, null, source, PSC, null, null, Runnable::run);
            case "dsl" -> DaoImpl.createDao(type, null, source, Dsl.PAC, null, null, null);
            case "dialect" -> DaoImpl.createDaoForDialect(type, source, dialect.toBuilder().productInfo(SqlDialect.ProductInfo.of("H2", "2")).build(), null);
            case "handler" -> DaoImpl.createDaoForDialect(type, source,
                    dialect.toBuilder().namedParameterHandler((sql, name) -> sql.append('@').append(name)).build(), null);
            default -> throw new AssertionError(difference);
        };

        assertNotSame(original, other);
        // Compare the keys directly so different hash buckets cannot hide a missing equality check.
        final Object originalKey = pooledKey(original);
        final Object otherKey = pooledKey(other);
        assertNotEquals(originalKey, otherKey);
        assertNotEquals(otherKey, originalKey);
        assertSame(original, create.get());
    }

    private static Object pooledKey(final Object dao) throws ReflectiveOperationException {
        final java.lang.reflect.Field poolField = DaoImpl.class.getDeclaredField("daoPool");
        poolField.setAccessible(true);
        final Map<?, ?> pool = (Map<?, ?>) poolField.get(null);
        return pool.entrySet().stream().filter(entry -> pooledDao(entry.getValue()) == dao).map(Map.Entry::getKey).findFirst().orElseThrow();
    }

    // Returns the DAO proxy of a DAO pool entry.
    private static Object pooledDao(final Object pooledDaoEntry) {
        try {
            final java.lang.reflect.Field daoField = pooledDaoEntry.getClass().getDeclaredField("dao");
            daoField.setAccessible(true);
            return daoField.get(pooledDaoEntry);
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void testCreateDaoRejectsRowFilterInUnsupportedPosition() throws Exception {
        assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(InvalidRowFilterPositionDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
    }

    // Regression: @Query(procedure=true, op = QueryOperation.streamAll) Stream<Dataset> proc()
    // previously threw "is not supported the specified QueryOperation: streamAll" at proxy creation
    // because the Stream-return guard in createQueryFunctionByMethod only allowed
    // QueryOperation.stream and QueryOperation.DEFAULT — the dedicated QueryOperation.streamAll handler was unreachable.
    @Test
    void testCreateDaoAcceptsStreamAllForProcedure() throws Exception {
        StreamAllProcedureDao dao = assertDoesNotThrow(
                () -> DaoImpl.createDao(StreamAllProcedureDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertNotNull(dao);
    }

    @Test
    void testCreateDaoResolvesTypesThroughSpecializedGenericBaseInterfaces() throws Exception {
        final DataSource dataSource = mockDataSourceForDaoCreation();
        final SpecializedTestEntityDao dao = assertDoesNotThrow(
                () -> DaoImpl.createDao(SpecializedTestEntityDao.class, null, dataSource, PSC, null, null, null));
        final SpecializedIdOnlyCrudDao crudDao = assertDoesNotThrow(
                () -> DaoImpl.createDao(SpecializedIdOnlyCrudDao.class, null, dataSource, PSC, null, null, null));

        assertSame(TestEntity.class, dao.targetEntityClass());
        assertSame(IdOnlyEntity.class, crudDao.targetEntityClass());
    }

    // DAO query classifier branches are private factory inputs exercised through reflection.
    @Test
    public void testIsListQuery_ListOpRejectsNonCollection() throws Exception {
        Method method = QueryClassifierDao.class.getMethod("getEntities");
        Method classifier = DaoImpl.class.getDeclaredMethod("isListQuery", Method.class, Map.class, Class.class, QueryOperation.class, String.class);
        classifier.setAccessible(true);

        InvocationTargetException ex = assertThrows(InvocationTargetException.class,
                () -> classifier.invoke(null, method, Map.of(), TestEntity.class, QueryOperation.list, "QueryClassifierDao.getEntities"));

        assertTrue(ex.getCause() instanceof UnsupportedOperationException);
    }

    @Test
    public void testIsListQuery_DefaultSinglePrefixCollection() throws Exception {
        Method method = QueryClassifierDao.class.getMethod("getEntities");
        Method classifier = DaoImpl.class.getDeclaredMethod("isListQuery", Method.class, Map.class, Class.class, QueryOperation.class, String.class);
        classifier.setAccessible(true);

        Object result = classifier.invoke(null, method, Map.of(), List.class, QueryOperation.DEFAULT, "QueryClassifierDao.getEntities");

        assertEquals(false, result);
    }

    @Test
    public void testIsListQuery_ResultExtractorParameter() throws Exception {
        Method method = QueryClassifierDao.class.getMethod("selectWithExtractor", Jdbc.ResultExtractor.class);
        Method classifier = DaoImpl.class.getDeclaredMethod("isListQuery", Method.class, Map.class, Class.class, QueryOperation.class, String.class);
        classifier.setAccessible(true);

        Object result = classifier.invoke(null, method, Map.of(), List.class, QueryOperation.DEFAULT, "QueryClassifierDao.selectWithExtractor");

        assertEquals(false, result);
    }

    @Test
    public void testIsExistsQuery_ExplicitOpRejectsNonBoolean() throws Exception {
        Method method = QueryClassifierDao.class.getMethod("existsAsString");
        Method classifier = DaoImpl.class.getDeclaredMethod("isExistsQuery", Method.class, Class.class, QueryOperation.class, String.class);
        classifier.setAccessible(true);

        InvocationTargetException ex = assertThrows(InvocationTargetException.class,
                () -> classifier.invoke(null, method, method.getReturnType(), QueryOperation.exists, "QueryClassifierDao.existsAsString"));

        assertTrue(ex.getCause() instanceof UnsupportedOperationException);
    }

    @Test
    public void testIsExistsQuery_MapperParameter() throws Exception {
        Method method = QueryClassifierDao.class.getMethod("existsWithMapper", Jdbc.RowMapper.class);
        Method classifier = DaoImpl.class.getDeclaredMethod("isExistsQuery", Method.class, Class.class, QueryOperation.class, String.class);
        classifier.setAccessible(true);

        Object result = classifier.invoke(null, method, method.getReturnType(), QueryOperation.DEFAULT, "QueryClassifierDao.existsWithMapper");

        assertEquals(false, result);
    }

    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void testExistsOperationDoesNotNegateMethodMerelyStartingWithNot() throws Exception {
        final Method method = QueryClassifierDao.class.getMethod("notifyExists");
        final Method factory = DaoImpl.class.getDeclaredMethod("createQueryFunctionByMethod", Class.class, Method.class, Map.class, String.class, List.class,
                Map.class, boolean.class, boolean.class, boolean.class, QueryOperation.class, boolean.class, String.class);
        factory.setAccessible(true);
        final Throwables.BiFunction<AbstractQuery, Object[], Boolean, SQLException> function = (Throwables.BiFunction<AbstractQuery, Object[], Boolean, SQLException>) factory
                .invoke(null, TestEntity.class, method, Map.of(), null, null, null, false, false, false, QueryOperation.exists, false,
                        "QueryClassifierDao.notifyExists");
        final AbstractQuery query = mock(AbstractQuery.class);
        org.mockito.Mockito.when(query.exists()).thenReturn(true);

        assertTrue(function.apply(query, new Object[0]));
        org.mockito.Mockito.verify(query).exists();
        org.mockito.Mockito.verify(query, org.mockito.Mockito.never()).notExists();
    }

    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void testExplicitExistsOperationOverridesNotExistsMethodName() throws Exception {
        final Method method = QueryClassifierDao.class.getMethod("notExistsExplicit");
        final Method factory = DaoImpl.class.getDeclaredMethod("createQueryFunctionByMethod", Class.class, Method.class, Map.class, String.class, List.class,
                Map.class, boolean.class, boolean.class, boolean.class, QueryOperation.class, boolean.class, String.class);
        factory.setAccessible(true);
        final Throwables.BiFunction<AbstractQuery, Object[], Boolean, SQLException> function = (Throwables.BiFunction<AbstractQuery, Object[], Boolean, SQLException>) factory
                .invoke(null, TestEntity.class, method, Map.of(), null, null, null, false, false, false, QueryOperation.exists, false,
                        "QueryClassifierDao.notExistsExplicit");
        final AbstractQuery query = mock(AbstractQuery.class);
        org.mockito.Mockito.when(query.exists()).thenReturn(true);

        assertTrue(function.apply(query, new Object[0]));
        org.mockito.Mockito.verify(query).exists();
        org.mockito.Mockito.verify(query, org.mockito.Mockito.never()).notExists();
    }

    // BUG FIX: a Nullable-returning method named findOnlyOne*/selectOnlyOne* (QueryOperation.DEFAULT) used to
    // dispatch to queryForSingleValue, silently returning the first row, while every other single-result
    // branch (u.Optional, bean, bare scalar) enforces the documented findOnlyOne contract
    // (DuplicateResultException on more than one row). It must dispatch to queryForUniqueValue.
    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void testNullableFindOnlyOneMethodNameHonorsUniqueContract() throws Exception {
        final Method method = NullableOnlyOneDao.class.getMethod("findOnlyOneByName", String.class);
        final Method factory = DaoImpl.class.getDeclaredMethod("createQueryFunctionByMethod", Class.class, Method.class, Map.class, String.class, List.class,
                Map.class, boolean.class, boolean.class, boolean.class, QueryOperation.class, boolean.class, String.class);
        factory.setAccessible(true);
        final Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException> function = (Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException>) factory
                .invoke(null, TestEntity.class, method, Map.of(), null, null, null, false, false, false, QueryOperation.DEFAULT, false,
                        "NullableOnlyOneDao.findOnlyOneByName");
        final AbstractQuery query = mock(AbstractQuery.class);
        final u.Nullable<TestEntity> expected = u.Nullable.of(new TestEntity());
        org.mockito.Mockito.when(query.queryForUniqueValue(TestEntity.class)).thenReturn(expected);

        assertSame(expected, function.apply(query, new Object[0]));
        org.mockito.Mockito.verify(query).queryForUniqueValue(TestEntity.class);
        org.mockito.Mockito.verify(query, org.mockito.Mockito.never()).queryForSingleValue(ArgumentMatchers.any(Class.class));
    }

    // Control for the fix above: a Nullable-returning method without only-one/unique semantics must still
    // dispatch to queryForSingleValue (first row wins, no duplicate check).
    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void testNullableFindFirstMethodNameStillUsesSingleValue() throws Exception {
        final Method method = NullableOnlyOneDao.class.getMethod("findFirstByName", String.class);
        final Method factory = DaoImpl.class.getDeclaredMethod("createQueryFunctionByMethod", Class.class, Method.class, Map.class, String.class, List.class,
                Map.class, boolean.class, boolean.class, boolean.class, QueryOperation.class, boolean.class, String.class);
        factory.setAccessible(true);
        final Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException> function = (Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException>) factory
                .invoke(null, TestEntity.class, method, Map.of(), null, null, null, false, false, false, QueryOperation.DEFAULT, false,
                        "NullableOnlyOneDao.findFirstByName");
        final AbstractQuery query = mock(AbstractQuery.class);
        final u.Nullable<TestEntity> expected = u.Nullable.of(new TestEntity());
        org.mockito.Mockito.when(query.queryForSingleValue(TestEntity.class)).thenReturn(expected);

        assertSame(expected, function.apply(query, new Object[0]));
        org.mockito.Mockito.verify(query).queryForSingleValue(TestEntity.class);
        org.mockito.Mockito.verify(query, org.mockito.Mockito.never()).queryForUniqueValue(ArgumentMatchers.any(Class.class));
    }

    // BUG FIX: a bean-returning method named queryForUnique* (or declared with op = QueryOperation.queryForUnique)
    // used to dispatch to findFirst, silently returning the first row, although the queryForUnique contract
    // promises DuplicateResultException when more than one row is found (and the u.Optional/scalar branches
    // already enforce it). It must dispatch to findOnlyOne.
    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    public void testBeanQueryForUniqueHonorsUniqueContract() throws Exception {
        final Method method = BeanUniqueDao.class.getMethod("queryForUniqueByName", String.class);
        final Method factory = DaoImpl.class.getDeclaredMethod("createQueryFunctionByMethod", Class.class, Method.class, Map.class, String.class, List.class,
                Map.class, boolean.class, boolean.class, boolean.class, QueryOperation.class, boolean.class, String.class);
        factory.setAccessible(true);
        final TestEntity entity = new TestEntity();

        for (final QueryOperation op : new QueryOperation[] { QueryOperation.DEFAULT, QueryOperation.queryForUnique }) {
            final Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException> function = (Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException>) factory
                    .invoke(null, TestEntity.class, method, Map.of(), null, null, null, false, false, false, op, false, "BeanUniqueDao.queryForUniqueByName");
            final AbstractQuery query = mock(AbstractQuery.class);
            org.mockito.Mockito.when(query.findOnlyOne(ArgumentMatchers.any(Jdbc.BiRowMapper.class))).thenReturn(Optional.of(entity));

            assertSame(entity, function.apply(query, new Object[0]));
            org.mockito.Mockito.verify(query).findOnlyOne(ArgumentMatchers.any(Jdbc.BiRowMapper.class));
            org.mockito.Mockito.verify(query, org.mockito.Mockito.never()).findFirst(ArgumentMatchers.any(Jdbc.BiRowMapper.class));
        }
    }

    @Test
    void queryInfo_rejectsMissingSqlBeforeParsing() {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> new DaoImpl.QueryInfo(null, null, 0, 0, false, 0, QueryOperation.DEFAULT, false, false, true, false, false, false));
        assertTrue(failure.getMessage().contains("sql"), failure::getMessage);
    }

    // QueryInfo: sql ends with ";" - trims it (L6536 branch)
    @Test
    void testQueryInfo_SqlWithTrailingSemicolon() {
        DaoImpl.QueryInfo qi = new DaoImpl.QueryInfo("SELECT 1;", null, 0, 0, false, 0, QueryOperation.DEFAULT, false, false, true, false, false, false);
        assertEquals("SELECT 1", qi.sql);
    }

    // QueryInfo: pre-parsed sql provided (L6537 non-null branch)
    @Test
    void testQueryInfo_WithPreParsedSql() {
        com.landawn.abacus.query.ParsedSql parsed = com.landawn.abacus.query.ParsedSql.parse("SELECT 1");
        DaoImpl.QueryInfo qi = new DaoImpl.QueryInfo("SELECT 1", parsed, 0, 0, false, 0, QueryOperation.DEFAULT, false, false, true, false, false, false);
        assertEquals(parsed, qi.parsedSql);
    }

    @Test
    public void testQueryValueSqlMapperIdRetainsParsedSqlAndAttributes() throws Exception {
        final com.landawn.abacus.query.SqlMapper sqlMapper = mock(com.landawn.abacus.query.SqlMapper.class);
        final com.landawn.abacus.query.ParsedSql parsedSql = com.landawn.abacus.query.ParsedSql.parse("SELECT * FROM test_entity WHERE name = :name");
        Mockito.when(sqlMapper.get("findByName")).thenReturn(parsedSql);
        Mockito.when(sqlMapper.attributes("findByName"))
                .thenReturn(com.landawn.abacus.util.ImmutableMap.wrap(Map.of(com.landawn.abacus.query.SqlMapper.TIMEOUT, "37",
                        com.landawn.abacus.query.SqlMapper.FETCH_SIZE, "41", com.landawn.abacus.query.SqlMapper.BATCH_SIZE, "43")));
        final Query query = SqlMapperValueIdDao.class.getMethod("findByName").getAnnotation(Query.class);

        final DaoImpl.QueryInfo queryInfo = DaoImpl.resolveQuery(query, sqlMapper);

        assertSame(parsedSql, queryInfo.parsedSql);
        assertEquals(parsedSql.parameterizedSql(), queryInfo.sql);
        assertEquals(37, queryInfo.queryTimeout);
        assertEquals(41, queryInfo.fetchSize);
        assertEquals(43, queryInfo.batchSize);
        assertTrue(queryInfo.isNamedQuery);
    }

    @Test
    public void testSqlSourceRetainsStatementAttributesAndNamedParameters() throws SQLException {
        final com.landawn.abacus.query.SqlMapper source = new com.landawn.abacus.query.SqlMapper();
        final com.landawn.abacus.query.ParsedSql sql = com.landawn.abacus.query.ParsedSql.parse("SELECT * FROM test_entity WHERE name = :name");
        final Map<String, String> attributes = Map.of(com.landawn.abacus.query.SqlMapper.TIMEOUT, "37", com.landawn.abacus.query.SqlMapper.FETCH_SIZE, "41",
                com.landawn.abacus.query.SqlMapper.BATCH_SIZE, "43");
        source.add("findWithSettings", sql, attributes);

        try (MockedStatic<com.landawn.abacus.query.SqlMapper> sqlMappers = Mockito.mockStatic(com.landawn.abacus.query.SqlMapper.class)) {
            sqlMappers.when(() -> com.landawn.abacus.query.SqlMapper.loadFrom("sql-source-settings.xml")).thenReturn(source);
            final SqlSourceSettingsDao dao = DaoImpl.createDao(SqlSourceSettingsDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null);

            assertEquals(attributes, dao.sqlMapper().attributes("findWithSettings"));
            assertSame(sql, dao.sqlMapper().get("findWithSettings"));
            assertEquals(List.of("name"), dao.sqlMapper().get("findWithSettings").namedParameters());
        }
    }

    // QueryInfo: fragmentsContainNamedParameters=true with named SQL -> isNamedQuery=true
    @Test
    void testQueryInfo_FragmentContainsNamedParameters_NamedSql() {
        DaoImpl.QueryInfo qi = new DaoImpl.QueryInfo("SELECT * FROM t WHERE id = :id", null, 0, 0, false, 0, QueryOperation.DEFAULT, false, false, true, false,
                false, true);
        assertTrue(qi.isNamedQuery);
    }

    // QueryInfo: fragmentsContainNamedParameters=true with positional SQL -> throws
    @Test
    void testQueryInfo_FragmentContainsNamedParameters_PositionalSql_Throws() {
        assertThrows(IllegalArgumentException.class, () -> new DaoImpl.QueryInfo("SELECT * FROM t WHERE id = ?", null, 0, 0, false, 0, QueryOperation.DEFAULT,
                false, false, true, false, false, true));
    }

    @Test
    void testNamedDslPreservesCustomDialectHandlerAndTokenizer() throws Exception {
        final java.util.function.BiConsumer<StringBuilder, String> namedParameterHandler = (sql, name) -> sql.append('@').append(name);
        final com.landawn.abacus.query.SqlParser.TokenizerConfig tokenizerConfig = com.landawn.abacus.query.SqlParser.TokenizerConfig.builder()
                .withSeparator('~')
                .build();
        final com.landawn.abacus.query.SqlDialect customDialect = PSC.sqlDialect()
                .toBuilder()
                .sqlPolicy(com.landawn.abacus.query.SqlDialect.SqlPolicy.RAW_SQL)
                .namedParameterHandler(namedParameterHandler)
                .tokenizerConfig(tokenizerConfig)
                .build();
        final com.landawn.abacus.query.Dsl customDsl = com.landawn.abacus.query.Dsl.forDialect(customDialect);
        final Method namedDslMethod = DaoImpl.class.getDeclaredMethod("namedDsl", com.landawn.abacus.query.Dsl.class);
        namedDslMethod.setAccessible(true);

        final com.landawn.abacus.query.Dsl convertedDsl = (com.landawn.abacus.query.Dsl) namedDslMethod.invoke(null, customDsl);

        assertEquals(com.landawn.abacus.query.SqlDialect.SqlPolicy.NAMED_SQL, convertedDsl.sqlDialect().sqlPolicy());
        assertSame(namedParameterHandler, convertedDsl.sqlDialect().namedParameterHandler());
        assertEquals(tokenizerConfig, convertedDsl.sqlDialect().tokenizerConfig());
        assertEquals(customDialect.productInfo(), convertedDsl.sqlDialect().productInfo());
        assertEquals(customDialect.namingPolicy(), convertedDsl.sqlDialect().namingPolicy());
        assertEquals(customDialect.identifierQuote(), convertedDsl.sqlDialect().identifierQuote());
    }

    /**
     * Regression test: isListQuery must not throw ClassCastException when the collection's
     * type argument is a TypeVariable (e.g., List&lt;T&gt;) rather than a Class or ParameterizedType.
     */
    @Test
    void testIsListQuery_TypeVariableArgument_DoesNotThrow() throws Exception {
        Method method = GenericListDao.class.getMethod("listAll");
        Method classifier = DaoImpl.class.getDeclaredMethod("isListQuery", Method.class, Map.class, Class.class, QueryOperation.class, String.class);
        classifier.setAccessible(true);

        // Should not throw ClassCastException — returns false because paramClassInReturnType is null
        assertDoesNotThrow(() -> classifier.invoke(null, method, Map.of(), List.class, QueryOperation.DEFAULT, "GenericListDao.listAll"));
    }

    /**
     * Regression test: createQueryFunctionByMethod must not throw ClassCastException when the ResultExtractor
     * parameter has a TypeVariable type argument (e.g., ResultExtractor&lt;T&gt;).
     */
    @Test
    void testCreateQueryFunctionByMethod_ResultExtractorWithTypeVariable_DoesNotThrow() throws Exception {
        Method method = GenericExtractorDao.class.getMethod("listWithExtractor", Jdbc.ResultExtractor.class);
        Method factory = DaoImpl.class.getDeclaredMethod("createQueryFunctionByMethod", Class.class, Method.class, Map.class, String.class, List.class,
                Map.class, boolean.class, boolean.class, boolean.class, QueryOperation.class, boolean.class, String.class);
        factory.setAccessible(true);

        // Should not throw ClassCastException when ResultExtractor<T> (TypeVariable) is the last param.
        assertDoesNotThrow(() -> factory.invoke(null, TestEntity.class, method, Map.of(), null, null, null, true, false, true, QueryOperation.DEFAULT, false,
                "GenericExtractorDao.listWithExtractor"));
    }

    /**
     * Regression test: isListQuery must not throw ClassCastException when the collection's
     * type argument is a WildcardType (e.g., List&lt;? extends TestEntity&gt;) rather than a Class or ParameterizedType.
     */
    @Test
    void testIsListQuery_WildcardTypeArgument_DoesNotThrow() throws Exception {
        Method method = GenericListDao.class.getMethod("listWildcard");
        Method classifier = DaoImpl.class.getDeclaredMethod("isListQuery", Method.class, Map.class, Class.class, QueryOperation.class, String.class);
        classifier.setAccessible(true);

        // Should not throw ClassCastException — returns false because paramClassInReturnType is null
        assertDoesNotThrow(() -> classifier.invoke(null, method, Map.of(), List.class, QueryOperation.DEFAULT, "GenericListDao.listWildcard"));
    }

    @CacheResult(enabled = true)
    @RefreshCache
    interface CacheDisabledOverrideDao extends com.landawn.abacus.jdbc.dao.UncheckedNonUpdateDao<TestEntity, CacheDisabledOverrideDao> {
        IllegalStateException INVOCATION_FAILURE = new IllegalStateException("DAO invocation failed");

        // No @NonDBOperation: must reach the proxy's cache wrapper so the resolution logic actually runs.
        @CacheResult(enabled = false)
        default String findCached() {
            return "fresh-result";
        }

        default String findCachedDefault() {
            return "fresh-result";
        }

        @RefreshCache(enabled = false)
        default String updateData() {
            return "refresh-result";
        }

        @RefreshCache
        default String updateWithUnkeyableArgument(final Object argument) {
            return "refresh-result";
        }

        @RefreshCache
        default String updateAndFail() {
            throw INVOCATION_FAILURE;
        }
    }

    /**
     * Regression: when the DAO class has @CacheResult(enabled=true) and a method has @CacheResult(enabled=false),
     * the method-level explicit disable must override the class-level annotation. Previously the
     * opt-out annotation was silently filtered out, causing the class-level annotation to take
     * effect anyway.
     */
    @Test
    void testMethodLevelDisabledCacheResultOverridesClassLevel() throws Exception {
        java.util.concurrent.atomic.AtomicInteger putCount = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger getCount = new java.util.concurrent.atomic.AtomicInteger();
        Jdbc.DaoCache recordingCache = new Jdbc.DaoCache() {
            @Override
            public Object get(String defaultCacheKey, Object daoProxy, Object[] args, Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                getCount.incrementAndGet();
                return null;
            }

            @Override
            public boolean put(String defaultCacheKey, Object result, Object daoProxy, Object[] args,
                    Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                putCount.incrementAndGet();
                return true;
            }

            @Override
            public boolean put(String defaultCacheKey, Object result, long liveTime, long maxIdleTime, Object daoProxy, Object[] args,
                    Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                putCount.incrementAndGet();
                return true;
            }

            @Override
            public void update(String defaultCacheKey, Object result, Object daoProxy, Object[] args,
                    Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            }

            @Override
            public void clear() {
            }
        };

        CacheDisabledOverrideDao dao = DaoImpl.createDao(CacheDisabledOverrideDao.class, null, mockDataSourceForDaoCreation(), PSC, null, recordingCache, null);

        // Method explicitly disabled - must NOT consult the cache or write to it.
        assertEquals("fresh-result", dao.findCached());
        assertEquals(0, getCount.get(), "Disabled method must not query the cache");
        assertEquals(0, putCount.get(), "Disabled method must not write to the cache");

        // Method without explicit disable - class-level @CacheResult(enabled=true) applies (filter matches "find" prefix).
        dao.findCachedDefault();
        assertTrue(getCount.get() > 0 || putCount.get() > 0, "Enabled method should interact with cache");
    }

    /**
     * Regression: same override semantics for @RefreshCache. Method-level enabled=false must take precedence
     * over a class-level @RefreshCache annotation.
     */
    @Test
    void testMethodLevelDisabledRefreshCacheOverridesClassLevel() throws Exception {
        java.util.concurrent.atomic.AtomicInteger updateCount = new java.util.concurrent.atomic.AtomicInteger();
        Jdbc.DaoCache recordingCache = new Jdbc.DaoCache() {
            @Override
            public Object get(String defaultCacheKey, Object daoProxy, Object[] args, Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                return null;
            }

            @Override
            public boolean put(String defaultCacheKey, Object result, Object daoProxy, Object[] args,
                    Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                return true;
            }

            @Override
            public boolean put(String defaultCacheKey, Object result, long liveTime, long maxIdleTime, Object daoProxy, Object[] args,
                    Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                return true;
            }

            @Override
            public void update(String defaultCacheKey, Object result, Object daoProxy, Object[] args,
                    Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                updateCount.incrementAndGet();
            }

            @Override
            public void clear() {
            }
        };

        CacheDisabledOverrideDao dao = DaoImpl.createDao(CacheDisabledOverrideDao.class, null, mockDataSourceForDaoCreation(), PSC, null, recordingCache, null);
        assertEquals("refresh-result", dao.updateData());
        assertEquals(0, updateCount.get(), "@RefreshCache(enabled=false) method must not invalidate the cache");
    }

    @Test
    void testRefreshCacheStillInvalidatesWhenDefaultCacheKeyCannotBeCreated() throws Exception {
        final java.util.concurrent.atomic.AtomicReference<String> updatedKey = new java.util.concurrent.atomic.AtomicReference<>();
        final Jdbc.DaoCache recordingCache = new Jdbc.DaoCache() {
            @Override
            public Object get(final String defaultCacheKey, final Object daoProxy, final Object[] args,
                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                return null;
            }

            @Override
            public boolean put(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                return true;
            }

            @Override
            public boolean put(final String defaultCacheKey, final Object result, final long liveTime, final long maxIdleTime, final Object daoProxy,
                    final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                return true;
            }

            @Override
            public void update(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                updatedKey.set(defaultCacheKey);
            }

            @Override
            public void clear() {
            }
        };

        final CacheDisabledOverrideDao dao = DaoImpl.createDao(CacheDisabledOverrideDao.class, null, mockDataSourceForDaoCreation(), PSC, null, recordingCache,
                null);

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
            jdbcUtil.when(() -> JdbcUtil.createCacheKey(ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                    ArgumentMatchers.<Object[]> any(), ArgumentMatchers.any(com.landawn.abacus.logging.Logger.class))).thenReturn(null);

            assertEquals("refresh-result", dao.updateWithUnkeyableArgument(new Object()));
        }

        assertNotNull(updatedKey.get(), "refresh must receive a table-bearing fallback key when argument serialization fails");
        assertTrue(updatedKey.get().contains(JdbcUtil.CACHE_KEY_SEPARATOR));
        // The fallback key keeps the DAO identity segment after the table: method#table#daoId#
        assertTrue(updatedKey.get()
                .endsWith(JdbcUtil.CACHE_KEY_SEPARATOR + CacheDisabledOverrideDao.class.getSimpleName() + "@" + updatedKey.get().replaceAll(".*@(\\d+)#$", "$1")
                        + JdbcUtil.CACHE_KEY_SEPARATOR),
                updatedKey.get());
    }

    @Test
    void testRefreshCacheFailureIsSuppressedByInvocationFailure() throws Exception {
        final Jdbc.DaoCache failingCache = mock(Jdbc.DaoCache.class);
        final IllegalArgumentException refreshFailure = new IllegalArgumentException("cache refresh failed");
        Mockito.doThrow(refreshFailure)
                .when(failingCache)
                .update(ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.<Object[]> any(),
                        ArgumentMatchers.any());
        final CacheDisabledOverrideDao dao = DaoImpl.createDao(CacheDisabledOverrideDao.class, null, mockDataSourceForDaoCreation(), PSC, null, failingCache,
                null);

        final IllegalStateException thrown = assertThrows(IllegalStateException.class, dao::updateAndFail);

        assertSame(CacheDisabledOverrideDao.INVOCATION_FAILURE, thrown);
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(refreshFailure, thrown.getSuppressed()[0]);
    }

    @ParameterizedTest(name = "methodFailure={0}, sharedRefreshFailure={1}")
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void cacheRefreshAttemptsBothCachesAndPreservesFailures(final boolean methodFailure, final boolean sharedRefreshFailure) throws SQLException {
        final Jdbc.DaoCache localCache = mock(Jdbc.DaoCache.class);
        final Jdbc.DaoCache daoCache = mock(Jdbc.DaoCache.class);
        final IllegalStateException primary = methodFailure ? new IllegalStateException("write failed") : null;
        final IllegalStateException localFailure = new IllegalStateException("local invalidation failed");
        final IllegalStateException daoFailure = sharedRefreshFailure ? localFailure : new IllegalStateException("DAO invalidation failed");
        Mockito.doThrow(localFailure)
                .when(localCache)
                .update(ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.<Object[]> any(),
                        ArgumentMatchers.any());
        Mockito.doThrow(daoFailure)
                .when(daoCache)
                .update(ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.<Object[]> any(),
                        ArgumentMatchers.any());
        final CacheFailureDao dao = DaoImpl.createDao(CacheFailureDao.class, null, mockDataSourceForDaoCreation(), PSC, null, daoCache, null);

        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope(localCache)) {
            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> dao.updateValue(primary));
            assertSame(methodFailure ? primary : localFailure, thrown);
            if (methodFailure) {
                assertArrayEquals(new Throwable[] { localFailure }, primary.getSuppressed());
            }
            assertArrayEquals(sharedRefreshFailure ? new Throwable[0] : new Throwable[] { daoFailure }, localFailure.getSuppressed());
            Mockito.verify(localCache)
                    .update(ArgumentMatchers.anyString(), ArgumentMatchers.eq(methodFailure ? null : "updated"), ArgumentMatchers.same(dao),
                            ArgumentMatchers.<Object[]> any(), ArgumentMatchers.any());
            Mockito.verify(daoCache)
                    .update(ArgumentMatchers.anyString(), ArgumentMatchers.eq(methodFailure ? null : "updated"), ArgumentMatchers.same(dao),
                            ArgumentMatchers.<Object[]> any(), ArgumentMatchers.any());
        }
    }

    @CacheResult(enabled = true)
    interface CacheFailureDao extends com.landawn.abacus.jdbc.dao.UncheckedNonUpdateDao<TestEntity, CacheFailureDao> {
        default String findCachedValue() {
            return "cached";
        }

        @RefreshCache
        default String updateValue(final IllegalStateException failure) {
            if (failure != null) {
                throw failure;
            }
            return "updated";
        }
    }

    // isFindFirst: QueryOperation.findFirst returns true regardless of method name (line 521)
    @Test
    public void testIsFindFirst_OpFindFirst() throws Exception {
        Method method = FindFirstOpDao.class.getMethod("anyName");
        Method m = DaoImpl.class.getDeclaredMethod("isFindFirst", Method.class, QueryOperation.class);
        m.setAccessible(true);

        assertTrue((boolean) m.invoke(null, method, QueryOperation.findFirst));
    }

    // isFindFirst: QueryOperation.DEFAULT with method starting "findFirst" returns true (line 524)
    @Test
    public void testIsFindFirst_DefaultWithFindFirstPrefix() throws Exception {
        Method method = FindFirstPrefixDao.class.getMethod("findFirstByStatus", String.class);
        Method m = DaoImpl.class.getDeclaredMethod("isFindFirst", Method.class, QueryOperation.class);
        m.setAccessible(true);

        assertTrue((boolean) m.invoke(null, method, QueryOperation.DEFAULT));
    }

    // isFindFirst: QueryOperation.DEFAULT with "findOnlyOne" prefix returns false (line 524)
    @Test
    public void testIsFindFirst_DefaultFindOnlyOneReturnsFalse() throws Exception {
        Method method = FindOnlyOneMethodDao.class.getMethod("findOnlyOneById", long.class);
        Method m = DaoImpl.class.getDeclaredMethod("isFindFirst", Method.class, QueryOperation.class);
        m.setAccessible(true);

        assertFalse((boolean) m.invoke(null, method, QueryOperation.DEFAULT));
    }

    @Test
    public void testIsFindFirst_DefaultSelectOnlyOneReturnsFalse() throws Exception {
        final Method method = SelectOnlyOneMethodDao.class.getMethod("selectOnlyOneById", long.class);
        final Method classifier = DaoImpl.class.getDeclaredMethod("isFindFirst", Method.class, QueryOperation.class);
        classifier.setAccessible(true);

        assertFalse((boolean) classifier.invoke(null, method, QueryOperation.DEFAULT));
    }

    // isFindOnlyOne: QueryOperation.findOnlyOne returns true (line 530)
    @Test
    public void testIsFindOnlyOne_OpFindOnlyOne() throws Exception {
        Method method = FindFirstOpDao.class.getMethod("anyName");
        Method m = DaoImpl.class.getDeclaredMethod("isFindOnlyOne", Method.class, QueryOperation.class);
        m.setAccessible(true);

        assertTrue((boolean) m.invoke(null, method, QueryOperation.findOnlyOne));
    }

    // isFindOnlyOne: QueryOperation.DEFAULT with method starting "findOnlyOne" returns true (line 533)
    @Test
    public void testIsFindOnlyOne_DefaultWithFindOnlyOnePrefix() throws Exception {
        Method method = FindOnlyOneMethodDao.class.getMethod("findOnlyOneById", long.class);
        Method m = DaoImpl.class.getDeclaredMethod("isFindOnlyOne", Method.class, QueryOperation.class);
        m.setAccessible(true);

        assertTrue((boolean) m.invoke(null, method, QueryOperation.DEFAULT));
    }

    // isQueryForUnique: QueryOperation.queryForUnique returns true (line 538)
    @Test
    public void testIsQueryForUnique_OpQueryForUnique() throws Exception {
        Method method = AnyOpDaoForUnique.class.getMethod("anyName");
        Method m = DaoImpl.class.getDeclaredMethod("isQueryForUnique", Method.class, QueryOperation.class);
        m.setAccessible(true);

        assertTrue((boolean) m.invoke(null, method, QueryOperation.queryForUnique));
    }

    // isQueryForUnique: QueryOperation.DEFAULT with method starting "queryForUnique" returns true (line 541)
    @Test
    public void testIsQueryForUnique_DefaultWithQueryForUniquePrefix() throws Exception {
        Method method = QueryForUniqueMethodDao.class.getMethod("queryForUniqueByName", String.class);
        Method m = DaoImpl.class.getDeclaredMethod("isQueryForUnique", Method.class, QueryOperation.class);
        m.setAccessible(true);

        assertTrue((boolean) m.invoke(null, method, QueryOperation.DEFAULT));
    }

    // isListQuery: QueryOperation.listAll with valid Collection subtype returns true (line 437)
    @Test
    public void testIsListQuery_ListAllOpWithValidCollection() throws Exception {
        Method method = ListAllOpDao.class.getMethod("getEntities");
        Method m = DaoImpl.class.getDeclaredMethod("isListQuery", Method.class, Map.class, Class.class, QueryOperation.class, String.class);
        m.setAccessible(true);

        assertTrue((boolean) m.invoke(null, method, Map.of(), java.util.Set.class, QueryOperation.listAll, "ListAllOpDao.getEntities"));
    }

    // isListQuery: @MappedByKey annotation returns true (line 439)
    @Test
    public void testIsListQuery_MappedByKeyAnnotation() throws Exception {
        Method method = MappedByKeyDao.class.getMethod("findMapped");
        Method m = DaoImpl.class.getDeclaredMethod("isListQuery", Method.class, Map.class, Class.class, QueryOperation.class, String.class);
        m.setAccessible(true);

        assertTrue((boolean) m.invoke(null, method, Map.of(), java.util.Map.class, QueryOperation.DEFAULT, "MappedByKeyDao.findMapped"));
    }

    @Test
    void testMappedByKeyRejectsMapClassIncompatibleWithDeclaredReturnTypeAtCreation() throws SQLException {
        final DataSource dataSource = mockDataSourceForDaoCreation();

        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.createDao(IncompatibleMappedByKeyMapDao.class, dataSource));

        assertTrue(thrown.getMessage().contains("java.util.HashMap"));
        assertTrue(thrown.getMessage().contains("java.util.LinkedHashMap"));
    }

    @Test
    void testMappedByKeyRejectsNonConcreteMapClassAtCreation() throws SQLException {
        final DataSource dataSource = mockDataSourceForDaoCreation();

        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.createDao(AbstractMappedByKeyMapDao.class, dataSource));

        assertTrue(thrown.getMessage().contains("concrete Map implementation"));
    }

    @Test
    void testMappedByKeyRejectsMapClassWithoutNoArgConstructorAtCreation() throws SQLException {
        final DataSource dataSource = mockDataSourceForDaoCreation();

        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.createDao(NoArgConstructorMappedByKeyMapDao.class, dataSource));

        assertTrue(thrown.getMessage().contains("no-argument constructor"));
    }

    @Test
    void testTransactionalStreamRejectedAtCreation() throws SQLException {
        final DataSource dataSource = mockDataSourceForDaoCreation();

        final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                () -> JdbcUtil.createDao(TransactionalStreamDao.class, dataSource));

        assertTrue(thrown.getMessage().contains("stream-returning"));
        assertTrue(thrown.getMessage().contains("REQUIRED"));
    }

    @Test
    void testMandatoryTransactionalStreamAcceptedAtCreation() throws SQLException {
        final DataSource dataSource = mockDataSourceForDaoCreation();

        final MandatoryTransactionalStreamDao dao = JdbcUtil.createDao(MandatoryTransactionalStreamDao.class, dataSource);

        assertNotNull(dao);
        assertThrows(IllegalStateException.class, dao::streamAll);
    }

    @Test
    void testUnsafeTransactionalStreamPropagationModesRejectedAtCreation() throws SQLException {
        final DataSource dataSource = mockDataSourceForDaoCreation();

        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(RequiresNewTransactionalStreamDao.class, dataSource));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NotSupportedTransactionalStreamDao.class, dataSource));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NeverTransactionalStreamDao.class, dataSource));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(JavaTransactionalStreamDao.class, dataSource));
    }

    // A Seq or Iterator returned by a @Transactional default method is just as lazy as a stream: it escaped the
    // transaction (or the non-transactional context) the proxy managed only for the invocation.
    @Test
    void testTransactionalSeqAndIteratorDefaultMethodsRejectedAtCreation() throws SQLException {
        final DataSource dataSource = mockDataSourceForDaoCreation();

        for (final Class<? extends Dao> daoClass : List.<Class<? extends Dao>> of(TransactionalSeqDao.class, TransactionalIteratorDao.class,
                NeverTransactionalIteratorDao.class)) {
            final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                    () -> JdbcUtil.createDao((Class) daoClass, dataSource));
            assertTrue(thrown.getMessage().contains("Seq/Iterator-returning"), thrown.getMessage());
        }

        // Guard: SUPPORTS neither owns nor suspends a context.
        assertNotNull(JdbcUtil.createDao(SupportsTransactionalSeqDao.class, dataSource));
    }

    // isListQuery: non-DEFAULT non-list QueryOperation returns false (line 441)
    @Test
    public void testIsListQuery_UpdateOpReturnsFalse() throws Exception {
        Method method = UpdateOpDao.class.getMethod("updateCount");
        Method m = DaoImpl.class.getDeclaredMethod("isListQuery", Method.class, Map.class, Class.class, QueryOperation.class, String.class);
        m.setAccessible(true);

        assertFalse((boolean) m.invoke(null, method, Map.of(), int.class, QueryOperation.update, "UpdateOpDao.updateCount"));
    }

    // isExistsQuery: QueryOperation.exists with boolean return returns true (line 500)
    @Test
    public void testIsExistsQuery_OpExistsReturnsTrue() throws Exception {
        Method method = ExistsOpDao.class.getMethod("checkExists");
        Method m = DaoImpl.class.getDeclaredMethod("isExistsQuery", Method.class, Class.class, QueryOperation.class, String.class);
        m.setAccessible(true);

        assertTrue((boolean) m.invoke(null, method, method.getReturnType(), QueryOperation.exists, "ExistsOpDao.checkExists"));
    }

    // isExistsQuery: non-DEFAULT non-exists QueryOperation returns false (line 502)
    @Test
    public void testIsExistsQuery_ListOpReturnsFalse() throws Exception {
        Method method = ExistsOpDao.class.getMethod("checkExists");
        Method m = DaoImpl.class.getDeclaredMethod("isExistsQuery", Method.class, Class.class, QueryOperation.class, String.class);
        m.setAccessible(true);

        assertFalse((boolean) m.invoke(null, method, method.getReturnType(), QueryOperation.list, "ExistsOpDao.checkExists"));
    }

    // isSingleReturnType: checks Optional, Nullable, primitive types
    @Test
    public void testIsSingleReturnType() throws Exception {
        Method m = DaoImpl.class.getDeclaredMethod("isSingleReturnType", Class.class);
        m.setAccessible(true);

        assertTrue((boolean) m.invoke(null, u.Optional.class));
        assertTrue((boolean) m.invoke(null, u.Nullable.class));
        assertTrue((boolean) m.invoke(null, u.OptionalInt.class));
        assertTrue((boolean) m.invoke(null, int.class));
        assertTrue((boolean) m.invoke(null, java.util.Optional.class));
        assertFalse((boolean) m.invoke(null, String.class));
        assertFalse((boolean) m.invoke(null, TestEntity.class));
    }

    // isFindOrListTargetClass: checks bean, map, list, array, record classes
    @Test
    public void testIsFindOrListTargetClass() throws Exception {
        Method m = DaoImpl.class.getDeclaredMethod("isFindOrListTargetClass", Class.class);
        m.setAccessible(true);

        assertTrue((boolean) m.invoke(null, TestEntity.class));
        assertTrue((boolean) m.invoke(null, java.util.Map.class));
        assertTrue((boolean) m.invoke(null, java.util.List.class));
        assertTrue((boolean) m.invoke(null, Object[].class));
        assertFalse((boolean) m.invoke(null, String.class));
    }

    // getFirstReturnEleType: returns element type from parameterized return type
    @Test
    public void testGetFirstReturnEleType_List() throws Exception {
        Method method = FirstReturnEleDao.class.getMethod("getEntities");
        Method m = DaoImpl.class.getDeclaredMethod("getFirstReturnEleType", Method.class, Map.class);
        m.setAccessible(true);

        assertEquals(TestEntity.class, m.invoke(null, method, Map.of()));
    }

    // getFirstReturnEleType: null for non-parameterized return type
    @Test
    public void testGetFirstReturnEleType_PlainReturn() throws Exception {
        Method method = PlainReturnDao.class.getMethod("getEntity");
        Method m = DaoImpl.class.getDeclaredMethod("getFirstReturnEleType", Method.class, Map.class);
        m.setAccessible(true);

        assertEquals(null, m.invoke(null, method, Map.of()));
    }

    // getSecondReturnEleType: returns second element type from Map return
    @Test
    public void testGetSecondReturnEleType_Map() throws Exception {
        Method method = SecondReturnEleDao.class.getMethod("getMapped");
        Method m = DaoImpl.class.getDeclaredMethod("getSecondReturnEleType", Method.class, Map.class);
        m.setAccessible(true);

        assertEquals(TestEntity.class, m.invoke(null, method, Map.of()));
    }

    // getFirstReturnEleEleType: returns nested element type from List<List<>> return
    @Test
    public void testGetFirstReturnEleEleType_NestedList() throws Exception {
        Method method = FirstReturnEleEleDao.class.getMethod("getNested");
        Method m = DaoImpl.class.getDeclaredMethod("getFirstReturnEleEleType", Method.class, Map.class);
        m.setAccessible(true);

        assertEquals(TestEntity.class, m.invoke(null, method, Map.of()));
    }

    // getFirstReturnEleEleType: returns nested element type from List<Set<>> return
    @Test
    public void testGetFirstReturnEleEleType_NestedSet() throws Exception {
        Method method = SecondReturnEleEleDao.class.getMethod("getNestedSets");
        Method m = DaoImpl.class.getDeclaredMethod("getFirstReturnEleEleType", Method.class, Map.class);
        m.setAccessible(true);

        assertEquals(TestEntity.class, m.invoke(null, method, Map.of()));
    }

    // createMethodHandle: creates a method handle for a default interface method (line 375)
    @Test
    public void testCreateMethodHandle_DefaultMethod() throws Exception {
        Method method = DefaultMethodDao.class.getMethod("greeting");
        Method m = DaoImpl.class.getDeclaredMethod("createMethodHandle", Method.class);
        m.setAccessible(true);

        Object handle = m.invoke(null, method);
        assertNotNull(handle);
        assertTrue(handle instanceof java.lang.invoke.MethodHandle);
    }

    // QueryInfo: sql without trailing semicolon is not modified (line 6649)
    @Test
    public void testQueryInfo_SqlWithoutTrailingSemicolon() {
        DaoImpl.QueryInfo qi = new DaoImpl.QueryInfo("SELECT 1", null, 10, 20, true, 50, QueryOperation.update, true, true, false, false, false, false);
        assertEquals("SELECT 1", qi.sql);
        assertEquals(10, qi.queryTimeout);
        assertEquals(20, qi.fetchSize);
        assertTrue(qi.isBatch);
        assertEquals(50, qi.batchSize);
        assertEquals(QueryOperation.update, qi.queryOperation);
        assertTrue(qi.isSingleParameter);
        assertTrue(qi.autoSetSysTimeParam);
        assertFalse(qi.isSelect);
        assertFalse(qi.isInsert);
        assertFalse(qi.isProcedure);
        assertFalse(qi.isNamedQuery);
    }

    @Test
    public void testCreateDao_DefaultSqlSourceDoesNotLoadEmptyMapper() throws SQLException {
        assertDoesNotThrow(() -> DaoImpl.createDao(DefaultSqlSourceDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
    }

    @Test
    public void testCreateDao_InvokesNoArgDefaultMethod() throws Exception {
        NoArgDefaultMethodDao dao = DaoImpl.createDao(NoArgDefaultMethodDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null);

        assertEquals("hello", dao.greeting());
    }

    @Test
    public void testCreateDao_MultipleQuerySqlArrayIsIsolatedPerInvocation() throws Exception {
        MultipleSqlDefaultMethodDao dao = DaoImpl.createDao(MultipleSqlDefaultMethodDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null);

        assertEquals("SELECT 1", dao.consumeAndMutateFirstSql());
        assertEquals("SELECT 1", dao.consumeAndMutateFirstSql());
    }

    @Test
    public void testCreateDao_DefaultMethodResolvesQueryId() throws Exception {
        final SqlIdDefaultMethodDao dao = DaoImpl.createDao(SqlIdDefaultMethodDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null);

        assertEquals("SELECT 1", dao.firstSql());
        assertEquals(List.of("SELECT 1", "SELECT 2"), dao.statements());
        assertThrows(IllegalArgumentException.class, () -> dao.statements("caller supplied SQL"));
    }

    @Test
    void executor_defaultAndExplicitExecutorsDoNotShareAPooledDao() throws SQLException {
        final DataSource source = mockDataSourceForDaoCreation();
        final Executor direct = Runnable::run;
        final NoArgDefaultMethodDao defaultDao = DaoImpl.createDao(NoArgDefaultMethodDao.class, null, source, PSC, null, null, null);
        final NoArgDefaultMethodDao customDao = DaoImpl.createDao(NoArgDefaultMethodDao.class, null, source, PSC, null, null, direct);

        assertSame(JdbcUtil.asyncExecutor.getExecutor(), defaultDao.executor());
        assertSame(direct, customDao.executor());
        assertSame(customDao, DaoImpl.createDao(NoArgDefaultMethodDao.class, null, source, PSC, null, null, direct));
        assertSame(defaultDao, DaoImpl.createDao(NoArgDefaultMethodDao.class, null, source, PSC, null, null, null));
    }

    // The @SqlScript and Handler fields of a nested interface that the DAO also extends were collected twice and rejected
    // as two fields with the same id (or name).
    @Test
    public void testCreateDao_NestedInterfaceAlsoExtendedKeepsItsSqlScriptAndHandlerFields() throws Exception {
        final NestedDefinitionsDao dao = DaoImpl.createDao(NestedDefinitionsDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null);

        assertEquals("SELECT 1", dao.firstSql());

        final int beforeInvokeCount = SharedDefinitions.Nested.NESTED_HANDLER.beforeInvokeCount.get();
        assertEquals("handled", dao.handled());
        assertEquals(beforeInvokeCount + 1, SharedDefinitions.Nested.NESTED_HANDLER.beforeInvokeCount.get());
    }

    @Test
    public void testCreateDao_DefaultMethodRejectsMissingOrInvalidQueryId() throws SQLException {
        assertThrows(IllegalArgumentException.class,
                () -> DaoImpl.createDao(MissingSqlIdDefaultMethodDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> DaoImpl.createDao(InvalidSqlIdDefaultMethodDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
    }

    @Test
    public void testCreateDao_RejectsOutParameterWithNameAndPosition() throws SQLException {
        DataSource ds = mockDataSourceForDaoCreation();

        assertThrows(UnsupportedOperationException.class, () -> DaoImpl.createDao(AmbiguousOutParameterDao.class, null, ds, PSC, null, null, null));
    }

    @Test
    public void testCreateDao_RejectsOutParameterWithZeroPosition() throws SQLException {
        DataSource ds = mockDataSourceForDaoCreation();

        final UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(ZeroPositionOutParameterDao.class, null, ds, PSC, null, null, null));

        assertTrue(e.getMessage().contains("@OutParameter position must be greater than 0"), e.getMessage());
    }

    @Test
    public void testCreateDao_RejectsBlankOutParameterName() throws SQLException {
        final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(BlankOutParameterNameDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertTrue(thrown.getMessage().contains("@OutParameter name"));
    }

    @Test
    public void testCreateDao_RejectsDuplicateOutParameterName() throws SQLException {
        final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(DuplicateOutParameterNameDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));

        assertTrue(thrown.getMessage().contains("Duplicate @OutParameter name"));
    }

    @Test
    public void testCreateDao_RejectsDuplicateOutParameterPosition() throws SQLException {
        final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(DuplicateOutParameterPositionDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));

        assertTrue(thrown.getMessage().contains("Duplicate @OutParameter position"));
    }

    @Test
    public void testCreateDao_RejectsExtraNamedBinding() throws SQLException {
        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> DaoImpl.createDao(ExtraNamedBindingDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));

        assertTrue(thrown.getMessage().contains("not found in the sql"));
        assertTrue(thrown.getMessage().contains("unused"));
    }

    @Test
    public void testCreateDao_RejectsDuplicateNamedBinding() throws SQLException {
        final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(DuplicateNamedBindingDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));

        assertTrue(thrown.getMessage().contains("same named parameter"));
        assertTrue(thrown.getMessage().contains("name"));
    }

    @Test
    public void testCreateDao_RejectsUnboundCurrentTimeAliasWithoutOptIn() throws SQLException {
        final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(MissingInjectedTimeOptInDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));

        assertTrue(thrown.getMessage().contains("Missing bindings"));
        assertTrue(thrown.getMessage().contains(JdbcUtil.PN_NOW));
    }

    @Test
    public void testCreateDao_RejectsZeroArgUnboundCurrentTimeAliasWithoutOptIn() throws SQLException {
        final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(ZeroArgMissingInjectedTimeOptInDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));

        assertTrue(thrown.getMessage().contains("Missing bindings"));
        assertTrue(thrown.getMessage().contains(JdbcUtil.PN_NOW));
    }

    @Test
    public void testCreateDao_RejectsDuplicateSqlFragmentPlaceholder() throws SQLException {
        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> DaoImpl.createDao(DuplicateFragmentPlaceholderDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));

        assertTrue(thrown.getMessage().contains("same SQL fragment placeholder"));
        assertTrue(thrown.getMessage().contains("{fragment}"));
    }

    @Test
    public void testInjectedCurrentTimeAliasesShareOneClockReading() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);

        Mockito.when(ds.getConnection()).thenReturn(conn);
        Mockito.when(conn.getMetaData()).thenReturn(meta);
        Mockito.when(meta.getDatabaseProductName()).thenReturn("MySQL");
        Mockito.when(meta.getDatabaseProductVersion()).thenReturn("8.0");
        Mockito.when(conn.prepareStatement(ArgumentMatchers.anyString())).thenReturn(stmt);
        Mockito.when(stmt.executeUpdate()).thenReturn(1);

        final CurrentTimeInjectionDao dao = DaoImpl.createDao(CurrentTimeInjectionDao.class, null, ds, PSC, null, null, null);
        final java.sql.Timestamp firstClockReading = new java.sql.Timestamp(1_234_567L);
        final java.sql.Timestamp secondClockReading = new java.sql.Timestamp(9_876_543L);

        try (MockedStatic<Dates> dates = Mockito.mockStatic(Dates.class, Mockito.CALLS_REAL_METHODS)) {
            dates.when(Dates::currentTimestamp).thenReturn(firstClockReading, secondClockReading);
            dates.when(Dates::currentDate).thenReturn(new java.sql.Date(secondClockReading.getTime()));

            assertEquals(1, dao.updateCurrentTime());

            dates.verify(Dates::currentTimestamp, Mockito.times(1));
            dates.verify(Dates::currentDate, Mockito.never());
        }

        final ArgumentCaptor<java.sql.Timestamp> timestamps = ArgumentCaptor.forClass(java.sql.Timestamp.class);
        Mockito.verify(stmt, Mockito.times(2)).setTimestamp(ArgumentMatchers.anyInt(), timestamps.capture());
        assertEquals(firstClockReading, timestamps.getAllValues().get(0));
        assertEquals(firstClockReading, timestamps.getAllValues().get(1));

        final ArgumentCaptor<java.sql.Date> dates = ArgumentCaptor.forClass(java.sql.Date.class);
        Mockito.verify(stmt).setDate(ArgumentMatchers.anyInt(), dates.capture());
        assertEquals(firstClockReading.getTime(), dates.getValue().getTime());
    }

    static class NameOnlyEntity {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    interface NameOnlyInsertDao extends Dao<NameOnlyEntity, NameOnlyInsertDao> {
        @Query("INSERT INTO name_only_entity (name) VALUES (:name)")
        void insertOne(NameOnlyEntity entity) throws SQLException;

        @Query(value = "INSERT INTO name_only_entity (name) VALUES (:name)", batch = true)
        void insertAll(List<NameOnlyEntity> entities) throws SQLException;
    }

    // Regression: a custom @Query INSERT that did not request generated keys (an entity without id) still read
    // them back through getGeneratedKeys(), which drivers such as MySQL Connector/J reject when keys were not
    // requested ("Generated keys not requested").
    @Test
    public void testCustomInsertWithoutRequestedKeysDoesNotReadGeneratedKeys() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);

        Mockito.when(ds.getConnection()).thenReturn(conn);
        Mockito.when(conn.getMetaData()).thenReturn(meta);
        Mockito.when(meta.getDatabaseProductName()).thenReturn("MySQL");
        Mockito.when(meta.getDatabaseProductVersion()).thenReturn("8.0");
        Mockito.when(conn.prepareStatement(ArgumentMatchers.anyString())).thenReturn(stmt);
        Mockito.when(stmt.executeUpdate()).thenReturn(1);
        Mockito.when(stmt.executeBatch()).thenReturn(new int[] { 1, 1 });
        Mockito.when(stmt.getGeneratedKeys()).thenThrow(new SQLException("Generated keys not requested"));

        final NameOnlyInsertDao dao = DaoImpl.createDao(NameOnlyInsertDao.class, null, ds, PSC, null, null, null);
        final NameOnlyEntity first = new NameOnlyEntity();
        first.setName("first");
        final NameOnlyEntity second = new NameOnlyEntity();
        second.setName("second");

        assertDoesNotThrow(() -> dao.insertOne(first));
        assertDoesNotThrow(() -> dao.insertAll(List.of(first, second)));

        Mockito.verify(stmt).executeUpdate();
        Mockito.verify(stmt).executeBatch();
        Mockito.verify(stmt, Mockito.never()).getGeneratedKeys();
    }

    public static class TenantRow {
        @Id
        private long tenantId;
        // Declares the database-generated component the unlabeled GENERATED_KEY belongs to.
        @com.landawn.abacus.annotation.ReadOnlyId
        private long rowId;
        private String name;

        public long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final long tenantId) {
            this.tenantId = tenantId;
        }

        public long getRowId() {
            return rowId;
        }

        public void setRowId(final long rowId) {
            this.rowId = rowId;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface TenantRowDao extends CrudDao<TenantRow, com.landawn.abacus.util.EntityId, TenantRowDao> {
    }

    private static java.sql.ResultSet generatedKeyResultSet(final long... keys) throws SQLException {
        final java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
        final java.sql.ResultSetMetaData rsMeta = mock(java.sql.ResultSetMetaData.class);
        final int[] cursor = { -1 };

        Mockito.when(rs.getMetaData()).thenReturn(rsMeta);
        Mockito.when(rsMeta.getColumnCount()).thenReturn(1);
        Mockito.when(rsMeta.getColumnLabel(1)).thenReturn("GENERATED_KEY");
        Mockito.when(rsMeta.getColumnName(1)).thenReturn("GENERATED_KEY");
        Mockito.when(rsMeta.getColumnType(1)).thenReturn(Types.BIGINT);
        Mockito.when(rsMeta.getColumnClassName(1)).thenReturn(Long.class.getName());
        Mockito.when(rs.next()).thenAnswer(inv -> ++cursor[0] < keys.length);
        Mockito.when(rs.getObject(1)).thenAnswer(inv -> keys[cursor[0]]);
        Mockito.when(rs.getLong(1)).thenAnswer(inv -> keys[cursor[0]]);

        return rs;
    }

    // Regression: with a composite id where the driver returns only the auto-increment column under an unmapped label
    // (MySQL GENERATED_KEY), insert/batchInsert returned that partial key (Seid{GENERATED_KEY: n}) instead of the
    // entity's full id. The generated value is merged into the entity, so the full composite id is returned.
    @Test
    public void testCrudInsertReturnsFullCompositeIdWhenDriverReturnsOnlyGeneratedColumn() throws SQLException {
        final DataSource ds = mockDataSourceForDaoCreation();
        final Connection conn = ds.getConnection();
        final PreparedStatement stmt = mock(PreparedStatement.class);

        Mockito.when(conn.prepareStatement(ArgumentMatchers.anyString(), ArgumentMatchers.any(String[].class))).thenReturn(stmt);
        Mockito.when(conn.prepareStatement(ArgumentMatchers.anyString(), ArgumentMatchers.anyInt())).thenReturn(stmt);
        Mockito.when(conn.prepareStatement(ArgumentMatchers.anyString())).thenReturn(stmt);
        Mockito.when(stmt.executeUpdate()).thenReturn(1);
        Mockito.when(stmt.executeBatch()).thenReturn(new int[] { 1, 1 });
        Mockito.when(stmt.getGeneratedKeys()).thenAnswer(inv -> generatedKeyResultSet(7L)).thenAnswer(inv -> generatedKeyResultSet(8L, 9L));

        final TenantRowDao dao = DaoImpl.createDao(TenantRowDao.class, null, ds, PSC, null, null, null);

        final TenantRow row = new TenantRow();
        row.setTenantId(5L);
        row.setName("single");

        final com.landawn.abacus.util.EntityId id = dao.insert(row);

        assertEquals(7L, row.getRowId());
        assertEquals(5L, ((Number) id.get("tenantId")).longValue());
        assertEquals(7L, ((Number) id.get("rowId")).longValue());

        final TenantRow first = new TenantRow();
        first.setTenantId(5L);
        final TenantRow second = new TenantRow();
        second.setTenantId(6L);

        final List<com.landawn.abacus.util.EntityId> ids = dao.batchInsert(List.of(first, second));

        assertEquals(8L, first.getRowId());
        assertEquals(9L, second.getRowId());
        assertEquals(2, ids.size());
        assertEquals(6L, ((Number) ids.get(1).get("tenantId")).longValue());
        assertEquals(9L, ((Number) ids.get(1).get("rowId")).longValue());
    }

    public static class TenantRowKey {
        private long tenantId;
        private long rowId;

        public long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final long tenantId) {
            this.tenantId = tenantId;
        }

        public long getRowId() {
            return rowId;
        }

        public void setRowId(final long rowId) {
            this.rowId = rowId;
        }
    }

    public record TenantRowRecordKey(long tenantId, long rowId) {
    }

    public interface TenantRowBeanIdDao extends CrudDao<TenantRow, TenantRowKey, TenantRowBeanIdDao> {
        // PSC derives tenant_row/tenant_id; these queries must target the entity table to exercise composite ID write-back.
        @Query("INSERT INTO tenant_row (tenant_id, name) VALUES (:tenantId, :name)")
        TenantRowKey insertRow(TenantRow row) throws SQLException;

        @Query(value = "INSERT INTO tenant_row (tenant_id, name) VALUES (:tenantId, :name)", batch = true)
        List<TenantRowKey> insertRows(List<TenantRow> rows) throws SQLException;
    }

    public interface TenantRowRecordIdDao extends CrudDao<TenantRow, TenantRowRecordKey, TenantRowRecordIdDao> {
    }

    public static class UndeclaredTenantRow {
        @Id
        private long tenantId;
        @Id
        private long rowId;

        public long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final long tenantId) {
            this.tenantId = tenantId;
        }

        public long getRowId() {
            return rowId;
        }

        public void setRowId(final long rowId) {
            this.rowId = rowId;
        }
    }

    public interface UndeclaredTenantRowDao extends CrudDao<UndeclaredTenantRow, TenantRowKey, UndeclaredTenantRowDao> {
    }

    private static PreparedStatement mockGeneratedKeyStatement(final Connection conn) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);

        Mockito.when(conn.prepareStatement(ArgumentMatchers.anyString(), ArgumentMatchers.any(String[].class))).thenReturn(stmt);
        Mockito.when(conn.prepareStatement(ArgumentMatchers.anyString(), ArgumentMatchers.anyInt())).thenReturn(stmt);
        Mockito.when(conn.prepareStatement(ArgumentMatchers.anyString())).thenReturn(stmt);
        Mockito.when(stmt.executeUpdate()).thenReturn(1);
        Mockito.when(stmt.executeBatch()).thenReturn(new int[] { 1, 1 });

        return stmt;
    }

    // A composite bean id class with a single unlabeled generated key (MySQL GENERATED_KEY): the key was extracted as the bare
    // value, not assigned, and returned as the id, failing with ClassCastException at the call site. It is now assigned to the
    // declared database-generated id property, and insert/batchInsert/@Query insert return the entity's full composite id.
    @Test
    public void testCompositeBeanIdWithSingleUnlabeledGeneratedKeyReturnsTheFullId() throws SQLException {
        final DataSource ds = mockDataSourceForDaoCreation();
        final PreparedStatement stmt = mockGeneratedKeyStatement(ds.getConnection());
        Mockito.when(stmt.getGeneratedKeys())
                .thenAnswer(inv -> generatedKeyResultSet(7L))
                .thenAnswer(inv -> generatedKeyResultSet(8L, 9L))
                .thenAnswer(inv -> generatedKeyResultSet(10L))
                .thenAnswer(inv -> generatedKeyResultSet(11L, 12L));

        final TenantRowBeanIdDao dao = DaoImpl.createDao(TenantRowBeanIdDao.class, null, ds, PSC, null, null, null);

        final TenantRow row = new TenantRow();
        row.setTenantId(5L);
        final TenantRowKey id = dao.insert(row);
        assertEquals(5L, id.getTenantId());
        assertEquals(7L, id.getRowId());
        assertEquals(7L, row.getRowId());

        final TenantRow first = new TenantRow();
        first.setTenantId(5L);
        final TenantRow second = new TenantRow();
        second.setTenantId(6L);
        final List<TenantRowKey> ids = dao.batchInsert(List.of(first, second));
        assertEquals(List.of(5L, 6L), ids.stream().map(TenantRowKey::getTenantId).toList());
        assertEquals(List.of(8L, 9L), ids.stream().map(TenantRowKey::getRowId).toList());
        assertEquals(9L, second.getRowId());

        final TenantRow queried = new TenantRow();
        queried.setTenantId(4L);
        final TenantRowKey queryId = dao.insertRow(queried);
        assertEquals(4L, queryId.getTenantId());
        assertEquals(10L, queryId.getRowId());
        assertEquals(4L, queried.getTenantId());
        assertEquals(10L, queried.getRowId());

        final TenantRow third = new TenantRow();
        third.setTenantId(3L);
        final TenantRow fourth = new TenantRow();
        fourth.setTenantId(2L);
        final List<TenantRowKey> queryIds = dao.insertRows(List.of(third, fourth));
        assertEquals(List.of(11L, 12L), queryIds.stream().map(TenantRowKey::getRowId).toList());
        assertEquals(2L, queryIds.get(1).getTenantId());
        assertEquals(3L, third.getTenantId());
        assertEquals(11L, third.getRowId());
        assertEquals(2L, fourth.getTenantId());
        assertEquals(12L, fourth.getRowId());
    }

    @Test
    public void testCompositeRecordIdWithSingleUnlabeledGeneratedKeyReturnsTheFullId() throws SQLException {
        final DataSource ds = mockDataSourceForDaoCreation();
        final PreparedStatement stmt = mockGeneratedKeyStatement(ds.getConnection());
        Mockito.when(stmt.getGeneratedKeys()).thenAnswer(inv -> generatedKeyResultSet(7L)).thenAnswer(inv -> generatedKeyResultSet(8L, 9L));

        final TenantRowRecordIdDao dao = DaoImpl.createDao(TenantRowRecordIdDao.class, null, ds, PSC, null, null, null);

        final TenantRow row = new TenantRow();
        row.setTenantId(5L);
        assertEquals(new TenantRowRecordKey(5L, 7L), dao.insert(row));

        final TenantRow first = new TenantRow();
        first.setTenantId(5L);
        final TenantRow second = new TenantRow();
        second.setTenantId(6L);
        assertEquals(List.of(new TenantRowRecordKey(5L, 8L), new TenantRowRecordKey(6L, 9L)), dao.batchInsert(List.of(first, second)));
    }

    // Without exactly one declared database-generated id property, the unlabeled key is not assigned (a warning is logged) and
    // the entity's id is returned, without ClassCastException.
    @Test
    public void testCompositeBeanIdWithUndeclaredGeneratedPropertyReturnsTheEntityId() throws SQLException {
        final DataSource ds = mockDataSourceForDaoCreation();
        final PreparedStatement stmt = mockGeneratedKeyStatement(ds.getConnection());
        Mockito.when(stmt.getGeneratedKeys()).thenAnswer(inv -> generatedKeyResultSet(7L)).thenAnswer(inv -> generatedKeyResultSet(8L, 9L));

        final UndeclaredTenantRowDao dao = DaoImpl.createDao(UndeclaredTenantRowDao.class, null, ds, PSC, null, null, null);

        final UndeclaredTenantRow row = new UndeclaredTenantRow();
        row.setTenantId(5L);
        row.setRowId(1L);
        final TenantRowKey id = dao.insert(row);
        assertEquals(5L, id.getTenantId());
        assertEquals(1L, id.getRowId());
        assertEquals(1L, row.getRowId());

        final UndeclaredTenantRow first = new UndeclaredTenantRow();
        first.setTenantId(5L);
        first.setRowId(2L);
        final UndeclaredTenantRow second = new UndeclaredTenantRow();
        second.setTenantId(6L);
        second.setRowId(3L);
        final List<TenantRowKey> ids = dao.batchInsert(List.of(first, second));
        assertEquals(List.of(2L, 3L), ids.stream().map(TenantRowKey::getRowId).toList());
    }

    public interface SingleIdInsertDao extends CrudDao<TestEntity, Long, SingleIdInsertDao> {
        @Query(value = "INSERT INTO test_entity (id, name) VALUES (:id, :name)", batch = true)
        List<Long> insertAll(List<TestEntity> entities) throws SQLException;
    }

    // When the driver returns keys that don't pair up with the entities, nothing is written back (as before), and batchInsert
    // returns the entities' current ids in input order instead of the unpaired keys.
    @Test
    public void testBatchInsertWithKeyCountMismatchReturnsTheEntitiesIds() throws SQLException {
        final DataSource ds = mockDataSourceForDaoCreation();
        final PreparedStatement stmt = mockGeneratedKeyStatement(ds.getConnection());
        Mockito.when(stmt.getGeneratedKeys()).thenAnswer(inv -> generatedKeyResultSet(7L)).thenAnswer(inv -> generatedKeyResultSet(8L));

        final SingleIdInsertDao dao = DaoImpl.createDao(SingleIdInsertDao.class, null, ds, PSC, null, null, null);
        final TestEntity first = new TestEntity();
        first.setId(100L);
        final TestEntity second = new TestEntity();
        second.setId(200L);

        final var warnings = new java.util.concurrent.atomic.AtomicInteger();
        FailingLogAppender.withLoggerFailingOn(SingleIdInsertDao.class, "The size of returned id list", warnings, () -> {
            assertEquals(List.of(100L, 200L), assertDoesNotThrow(() -> dao.batchInsert(List.of(first, second), 10)));
            assertEquals(List.of(100L, 200L), assertDoesNotThrow(() -> dao.insertAll(List.of(first, second))));
        });
        assertEquals(2, warnings.get());
        assertEquals(100L, first.getId());
        assertEquals(200L, second.getId());
    }

    interface ProcedureWriteCacheDao extends Dao<TestEntity, ProcedureWriteCacheDao> {
        // "get" is a query-method name prefix, but op DEFAULT with an int return executes the procedure as an update.
        @Query(value = "call bump_counter(?)", procedure = true)
        int getAndBumpCounter(String counterName) throws SQLException;

        // A procedure run as a query (op DEFAULT with a result-set return type) stays classified by its name.
        @Query(value = "call list_counters()", procedure = true)
        List<TestEntity> getCounters() throws SQLException;
    }

    // Regression (thread-local DAO cache scope): a procedure executed as an update (op DEFAULT with an update-count
    // return type) was classified only by its "get" name prefix, so it was served from the scope cache instead of
    // being executed again, and it never invalidated the cached query results.
    @Test
    public void testLocalThreadCache_ProcedureExecutedAsUpdateIsClassifiedAsWrite() throws Exception {
        final DataSource ds = mockDataSourceForDaoCreation();
        final Connection conn = ds.getConnection();
        final java.sql.CallableStatement stmt = mock(java.sql.CallableStatement.class);

        Mockito.when(conn.prepareCall(ArgumentMatchers.anyString())).thenReturn(stmt);
        Mockito.when(stmt.executeUpdate()).thenReturn(1);
        Mockito.when(stmt.getUpdateCount()).thenReturn(-1);

        final ProcedureWriteCacheDao dao = DaoImpl.createDao(ProcedureWriteCacheDao.class, null, ds, PSC, null, null, null);
        final Jdbc.DaoCache localCache = mock(Jdbc.DaoCache.class);

        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope(localCache)) {
            assertEquals(1, dao.getAndBumpCounter("c"));
            assertEquals(1, dao.getAndBumpCounter("c"));
        }

        Mockito.verify(stmt, Mockito.times(2)).executeUpdate();
        Mockito.verify(localCache, Mockito.times(2))
                .update(ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verify(localCache, Mockito.never()).get(ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verify(localCache, Mockito.never())
                .put(ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    // Guard: a procedure executed as a query is still classified by its "get" name prefix.
    @Test
    public void testLocalThreadCache_ProcedureExecutedAsQueryKeepsNameClassification() throws Exception {
        final DataSource ds = mockDataSourceForDaoCreation();
        final Connection conn = ds.getConnection();
        final java.sql.CallableStatement stmt = mock(java.sql.CallableStatement.class);

        Mockito.when(conn.prepareCall(ArgumentMatchers.anyString())).thenReturn(stmt);

        final ProcedureWriteCacheDao dao = DaoImpl.createDao(ProcedureWriteCacheDao.class, null, ds, PSC, null, null, null);
        final Jdbc.DaoCache localCache = mock(Jdbc.DaoCache.class);
        final List<TestEntity> cached = new java.util.ArrayList<>();
        Mockito.when(localCache.get(ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(cached);

        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope(localCache)) {
            assertEquals(cached, dao.getCounters());
        }

        Mockito.verify(localCache, Mockito.never())
                .update(ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verify(conn, Mockito.never()).prepareCall(ArgumentMatchers.anyString());
    }

    @Test
    public void testPrepareQueryWithConditionDoesNotConfigureLargeResultStatement() throws SQLException {
        DataSource ds = mockDataSourceForDaoCreation();
        IdOnlyCrudDao dao = DaoImpl.createDao(IdOnlyCrudDao.class, null, ds, PSC, null, null, null);
        PreparedQuery query = mock(PreparedQuery.class);

        org.mockito.Mockito
                .when(query.configureStatement(org.mockito.ArgumentMatchers.<Throwables.Consumer<? super PreparedStatement, ? extends SQLException>> any()))
                .thenReturn(query);
        org.mockito.Mockito.when(query.settParameters(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(query);

        try (MockedStatic<JdbcUtil> jdbcUtil = org.mockito.Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.prepareQuery(org.mockito.ArgumentMatchers.same(ds), org.mockito.ArgumentMatchers.anyString())).thenReturn(query);

            assertSame(query, dao.prepareQuery(List.of("id"), Filters.eq("id", 1L)));
        }

        org.mockito.Mockito.verify(query, org.mockito.Mockito.never())
                .configureStatement(org.mockito.ArgumentMatchers.<Throwables.Consumer<? super PreparedStatement, ? extends SQLException>> any());
    }

    @Test
    public void testPrepareNamedQueryWithConditionDoesNotConfigureLargeResultStatement() throws SQLException {
        DataSource ds = mockDataSourceForDaoCreation();
        IdOnlyCrudDao dao = DaoImpl.createDao(IdOnlyCrudDao.class, null, ds, PSC, null, null, null);
        NamedQuery query = mock(NamedQuery.class);

        org.mockito.Mockito
                .when(query.configureStatement(org.mockito.ArgumentMatchers.<Throwables.Consumer<? super PreparedStatement, ? extends SQLException>> any()))
                .thenReturn(query);
        org.mockito.Mockito.when(query.settParameters(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(query);

        try (MockedStatic<JdbcUtil> jdbcUtil = org.mockito.Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.prepareNamedQuery(org.mockito.ArgumentMatchers.same(ds), org.mockito.ArgumentMatchers.anyString())).thenReturn(query);

            assertSame(query, dao.prepareNamedQuery(List.of("id"), Filters.eq("id", 1L)));
        }

        org.mockito.Mockito.verify(query, org.mockito.Mockito.never())
                .configureStatement(org.mockito.ArgumentMatchers.<Throwables.Consumer<? super PreparedStatement, ? extends SQLException>> any());
    }

    @Test
    public void testPrepareQueryClosesAllocatedQueryAfterCheckedConfigurationFailure() throws SQLException {
        final DataSource ds = mockDataSourceForDaoCreation();
        final PreparationFailureDao dao = DaoImpl.createDao(PreparationFailureDao.class, null, ds, PSC, null, null, null);
        final PreparedQuery query = mock(PreparedQuery.class);
        final SQLException primaryFailure = new SQLException("setFetchDirection failed");
        final IllegalStateException closeFailure = new IllegalStateException("close failed");

        org.mockito.Mockito.doThrow(primaryFailure).when(query).configureDefaultFetchDirection();
        org.mockito.Mockito.doThrow(closeFailure).when(query).close();

        try (MockedStatic<JdbcUtil> jdbcUtil = org.mockito.Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.prepareQuery(org.mockito.ArgumentMatchers.same(ds), org.mockito.ArgumentMatchers.anyString())).thenReturn(query);

            final SQLException thrown = assertThrows(SQLException.class, dao::listAfterPreparationFailure);

            assertSame(primaryFailure, thrown);
            assertEquals(List.of(closeFailure), List.of(thrown.getSuppressed()));
        }

        org.mockito.Mockito.verify(query).close();
    }

    @Test
    public void testIsListQuery_IncompatibleRowMapperTypeIsNotListQuery() throws Exception {
        Method daoMethod = IncompatibleRowMapperListDao.class.getMethod("list", Jdbc.RowMapper.class);
        Method isListQuery = DaoImpl.class.getDeclaredMethod("isListQuery", Method.class, Map.class, Class.class, QueryOperation.class, String.class);
        isListQuery.setAccessible(true);

        assertFalse((Boolean) isListQuery.invoke(null, daoMethod, Map.of(), List.class, QueryOperation.DEFAULT, "IncompatibleRowMapperListDao.list"));
    }

    private static SpecializedTestEntityDao postgresDao() throws SQLException {
        // Dollar quotes and nested block comments use PostgreSQL syntax. The shared mock reports MySQL.
        return JdbcUtil.createDao(SpecializedTestEntityDao.class, mockDataSourceForDaoCreation(),
                SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("PostgreSQL", "16")).build());
    }

    private static DataSource mockDataSourceForDaoCreation() throws SQLException {
        DataSource ds = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        DatabaseMetaData meta = mock(DatabaseMetaData.class);

        org.mockito.Mockito.when(ds.getConnection()).thenReturn(conn);
        org.mockito.Mockito.when(conn.getMetaData()).thenReturn(meta);
        org.mockito.Mockito.when(meta.getDatabaseProductName()).thenReturn("MySQL");
        org.mockito.Mockito.when(meta.getDatabaseProductVersion()).thenReturn("8.0");

        return ds;
    }

    private static Condition invokeHandleLimit(final Condition cond, final int count) throws Exception {
        return invokeHandleLimit(cond, count, false);
    }

    private static Condition invokeHandleLimit(final Condition cond, final int count, final boolean skipLimitWithoutOrderBy) throws Exception {
        final Method handleLimit = DaoImpl.class.getDeclaredMethod("handleLimit", Condition.class, int.class, boolean.class);
        handleLimit.setAccessible(true);

        return (Condition) handleLimit.invoke(null, cond, count, skipLimitWithoutOrderBy);
    }

    @Test
    public void testSumUpdateCountsDoesNotOverflowAtIntBoundary() throws Exception {
        final Method sumUpdateCounts = DaoImpl.class.getDeclaredMethod("sumUpdateCounts", int[].class);
        sumUpdateCounts.setAccessible(true);

        assertEquals(2L * Integer.MAX_VALUE, sumUpdateCounts.invoke(null, new int[] { Integer.MAX_VALUE, Integer.MAX_VALUE }));
        assertEquals(3L, sumUpdateCounts.invoke(null, new int[] { 2, Statement.SUCCESS_NO_INFO, Statement.EXECUTE_FAILED, 1 }));
    }

    @Test
    public void testSumLargeUpdateCountsIgnoresJdbcSentinelsAndDetectsOverflow() throws Exception {
        final Method sumUpdateCounts = DaoImpl.class.getDeclaredMethod("sumUpdateCounts", long[].class);
        sumUpdateCounts.setAccessible(true);

        assertEquals(3L, sumUpdateCounts.invoke(null, new long[] { 2, Statement.SUCCESS_NO_INFO, Statement.EXECUTE_FAILED, 1 }));

        final InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> sumUpdateCounts.invoke(null, new long[] { Long.MAX_VALUE, 1 }));
        assertTrue(thrown.getCause() instanceof ArithmeticException);
    }

    // Regression: handleLimit's SqlExpression-already-has-limit check used to omit " FETCH FIRST ", so an
    // SqlExpression containing FETCH FIRST (which DaoImpl itself emits for Oracle/SQLServer/DB2 and which
    // users may write inline) would fall through to the count>0 branch and get wrapped in a Criteria
    // with a second LIMIT/FETCH appended — producing invalid SQL on those databases.
    @Test
    public void testHandleLimit_FetchFirstSqlExpressionNotDuplicated() throws Exception {
        SqlExpression expr = Filters.expr("id > 0 FETCH FIRST 10 ROWS ONLY");

        // Prior bug → wrapped in Criteria with extra FETCH FIRST appended. After fix, returned as-is.
        Object out = invokeHandleLimit(expr, 5);
        assertSame(expr, out, "SqlExpression already containing FETCH FIRST must not be re-wrapped");

        // Sanity: an SqlExpression containing a plain LIMIT is also returned as-is (already covered before fix).
        SqlExpression limitExpr = Filters.expr("id > 0 LIMIT 10");
        Object out2 = invokeHandleLimit(limitExpr, 5);
        assertSame(limitExpr, out2, "SqlExpression already containing LIMIT must not be re-wrapped");
    }

    // Regression: a LIMIT/FETCH keyword inside a subquery, a quoted literal or a comment is not the condition's own
    // limit. It used to suppress the framework limit, so e.g. a paginate page silently became unbounded.
    @Test
    public void testHandleLimit_NestedOrQuotedLimitKeywordDoesNotSuppressFrameworkLimit() throws Exception {
        for (final String literal : List.of("id IN (SELECT id FROM other_table ORDER BY id LIMIT 100) ORDER BY id",
                "id IN (SELECT id FROM other_table FETCH FIRST 100 ROWS ONLY) ORDER BY id", "name = 'NO LIMIT ' ORDER BY id",
                "id > 0 /* LIMIT 5 */ ORDER BY id")) {
            final SqlExpression expr = Filters.expr(literal);
            for (final Condition cond : List.of(expr, Filters.where(expr), Criteria.builder().where(expr).build())) {
                final Condition limited = invokeHandleLimit(cond, 5);

                assertTrue(limited instanceof Criteria, literal);
                assertEquals(5, ((Criteria) limited).limit().count(), literal);
            }
        }

        // A top-level limit clause spelled out in the literal is still preserved.
        for (final String clause : List.of("LIMIT 10", "OFFSET 2 ROWS", "FETCH FIRST 2 ROWS ONLY", "OFFSET 2 ROWS FETCH NEXT 4 ROWS ONLY")) {
            final SqlExpression ownLimit = Filters.expr("id IN (SELECT id FROM other_table) ORDER BY id " + clause);
            for (final Condition cond : List.of(ownLimit, Filters.where(ownLimit), Criteria.builder().where(ownLimit).build())) {
                assertSame(cond, invokeHandleLimit(cond, 5), clause);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "name = $$ LIMIT 7 $$", "name = $tag$ ( OFFSET 7 $tag$", "name = $$ ( $$ AND id IN (SELECT id FROM x LIMIT 3)",
            "id > 0 /* outer /* nested */ FETCH NEXT 2 ROWS ONLY */", "t . offset > 0", "t. limit = 3", "offset >= 1", "id = :limit", "id = #{offset}",
            "id IN (SELECT id FROM x LIMIT 3) /* comment */", "offset IN (1, 2)", "limit IS NULL", "id = offset + 1", "id > 0 AND limit BETWEEN 1 AND 3",
            "id = t.offset + ABS(1)", "[a]] LIMIT 7] > 0", "id IN (SELECT ARRAY[ARRAY[1]][1][1] LIMIT 1)" })
    void paginationKeywordsOutsideAClauseDoNotSuppressThePageSize(final String predicate) throws Exception {
        final SqlExpression expression = Filters.expr(predicate + " ORDER BY id");
        for (final Condition cond : List.of(expression, Filters.where(expression), Criteria.builder().where(expression).build())) {
            final Condition limited = invokeHandleLimit(cond, 2);
            assertTrue(limited instanceof Criteria criteria && criteria.limit() != null && criteria.limit().count() == 2, predicate);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "offset DESC", "limit + 1", "t.offset", "[offset]] LIMIT 5]", "ARRAY[ARRAY[1]][1][1]" })
    void sortExpressionsStillReceiveThePageSize(final String sort) throws Exception {
        final Condition limited = invokeHandleLimit(Filters.expr("id > 0 ORDER BY " + sort), 2);
        assertTrue(limited instanceof Criteria criteria && criteria.limit() != null && criteria.limit().count() == 2, sort);
    }

    @ParameterizedTest
    @ValueSource(strings = { "FOR UPDATE", "for update SKIP LOCKED", "FOR /* c */ SHARE", "FOR NO KEY UPDATE", "FOR UPDATE OF a FOR SHARE OF b" })
    void frameworkLimitPrecedesALockingClause(final String lock) throws Exception {
        final SqlExpression limited = Filters.expr("id > 0 ORDER BY id LIMIT 2 " + lock);
        final SqlExpression expression = Filters.expr("id > 0 ORDER BY id " + lock);
        assertEquals(limited, invokeHandleLimit(expression, 2));
        assertEquals(Filters.where(limited), invokeHandleLimit(Filters.where(expression), 2));
        assertEquals(Criteria.builder().where(limited).build(), invokeHandleLimit(Criteria.builder().where(expression).build(), 2));

        // The caller's own limit is kept, on either side of the lock.
        assertSame(limited, invokeHandleLimit(limited, 5));
        final SqlExpression limitedAfter = Filters.expr("id > 0 " + lock + " LIMIT 3");
        assertSame(limitedAfter, invokeHandleLimit(limitedAfter, 5));
    }

    // No space is needed before such a lock, but MySQL and PostgreSQL 15+ reject a number followed by one: "LIMIT 2FOR UPDATE".
    @ParameterizedTest
    @ValueSource(strings = { "id = (1)", "name = 'a'", "\"id\" = \"key\"" })
    void frameworkLimitIsSeparatedFromALockingClauseWithoutALeadingSpace(final String predicate) throws Exception {
        for (final String lock : List.of("FOR UPDATE", "for share")) {
            assertEquals(Filters.expr(predicate + " LIMIT 2 " + lock), invokeHandleLimit(Filters.expr(predicate + lock), 2));
        }
    }

    @Test
    void frameworkLimitPrecedesACommentBeforeALockingClause() throws Exception {
        assertEquals(Filters.expr("id > 0 LIMIT 2 /* c */FOR UPDATE"), invokeHandleLimit(Filters.expr("id > 0 /* c */FOR UPDATE"), 2));
        assertEquals(Filters.expr("id > 0 LIMIT 2 /* c */FOR UPDATE"), invokeHandleLimit(Filters.expr("id > 0/* c */FOR UPDATE"), 2));
    }

    @Test
    void frameworkLimitFollowsASetOperationAfterALockingClause() throws Exception {
        for (final String operator : List.of("UNION", "UNION ALL", "INTERSECT", "EXCEPT", "MINUS")) {
            final SqlExpression expression = Filters.expr("id > 0 FOR UPDATE " + operator + " SELECT id FROM b");
            assertTrue(invokeHandleLimit(expression, 2) instanceof Criteria criteria && criteria.limit().count() == 2, operator);

            final String lastLocked = "id > 0 FOR UPDATE " + operator + " SELECT id FROM b";
            assertEquals(Filters.expr(lastLocked + " LIMIT 2 FOR SHARE"), invokeHandleLimit(Filters.expr(lastLocked + " FOR SHARE"), 2));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "LIMIT :rows", "LIMIT ?", "LIMIT $1", "LIMIT #{rows}", "LIMIT ALL", "LIMIT (2 + 3)", "LIMIT -1", "OFFSET (2) ROWS",
            "OFFSET @rows ROWS", "FETCH /* comment */ FIRST ROW ONLY", "LIMIT 3, 6", "LIMIT CAST(1 AS INTEGER)", "LIMIT ABS(1)", "OFFSET ABS(1) ROWS",
            "LIMIT '1'", "LIMIT app.\"row_count\"(1)", "OFFSET dbo.page_start(1) ROWS" })
    void pagingLeavesDialectSpecificOuterLimitsInPlace(final String clause) throws Exception {
        final SqlExpression expression = Filters.expr("name = $$ ( $$ ORDER BY id " + clause);
        for (final Condition cond : List.of(expression, Filters.where(expression), Criteria.builder().where(expression).build())) {
            assertSame(cond, invokeHandleLimit(cond, 2), clause);
        }
    }

    // An element of the property names to update is a raw SET expression only with an '=' outside quoted text, parentheses and
    // brackets, as the query builder renders it; an '=' in the assignment target leaves it a (possibly unknown) property name.
    @Test
    public void testIsRawSetExpression_RequiresTopLevelEquals() {
        for (final String raw : List.of("score = score + 5", "name=CONCAT(name, '=x')", "a = (b = c)", "x = 'it''s = ok'", "notes['k'] = 'v'",
                "notes['it''s=ok'] = ?", "`a``b` = ?", "\"a\"\"=b\" = ?")) {
            assertTrue(DaoImpl.isRawSetExpression(raw), raw);
        }

        for (final String target : List.of("name", "notes['a=b']", "\"a=b\"", "`a=b`", "score[(1 = 1)]", "f(a = b)", "notes['it''s=k']", "`a``=b`",
                "\"a\"\"=b\"", "'unterminated = x", "'a\\' = b'")) {
            assertFalse(DaoImpl.isRawSetExpression(target), target);
        }
    }

    // count(Condition) drops an outer ORDER BY/LIMIT/OFFSET/FETCH trailing a literal condition (they used to be applied to the
    // single COUNT(*) row): only a clause outside subqueries, quotes and comments is cut, and an uncertain literal is kept.
    @Test
    public void testStripTrailingRowClauses_CutsOnlyOuterClauses() throws Exception {
        final Method strip = DaoImpl.class.getDeclaredMethod("stripTrailingRowClauses", SqlExpression.class);
        strip.setAccessible(true);

        final String[][] cut = { { "id > 0 ORDER BY id", "id > 0" }, { "id > 0 LIMIT 1 OFFSET 1", "id > 0" }, { "id > 0 limit 10, 20", "id > 0" },
                { "id > 0 OFFSET 5 ROWS FETCH NEXT 5 ROWS ONLY", "id > 0" }, { "id > 0 FETCH FIRST 1 ROWS ONLY", "id > 0" }, { "id > 0 LIMIT ?", "id > 0" },
                { "id > 0 LIMIT :limit", "id > 0" }, { "id > 0 LIMIT #{limit}", "id > 0" }, { "(a = 1 OR b = 2) ORDER BY id DESC LIMIT 5", "(a = 1 OR b = 2)" },
                { "id > 0 /* note */ ORDER /* x */ BY id", "id > 0" }, { "id > 0 -- note\n ORDER BY id", "id > 0" },
                { "name = 'it''s' ORDER BY id", "name = 'it''s'" }, { "id >= 1. ORDER BY id", "id >= 1." }, { "id >= 2. LIMIT 1", "id >= 2." },
                { "id > 0 LIMIT ABS(1)", "id > 0" }, { "id > 0 OFFSET CAST(1 AS INTEGER) ROWS", "id > 0" },
                { "offset IN (1, 2) ORDER BY id", "offset IN (1, 2)" }, { "id = limit + 1 ORDER BY id", "id = limit + 1" },
                { "limit AND (id > 0) ORDER BY id", "limit AND (id > 0)" }, { "ARRAY[ARRAY[']']] IS NOT NULL ORDER BY id", "ARRAY[ARRAY[']']] IS NOT NULL" },
                { "id IN (SELECT id FROM t ORDER BY id LIMIT 3) ORDER BY id", "id IN (SELECT id FROM t ORDER BY id LIMIT 3)" },
                { "ROW_NUMBER() OVER (ORDER BY id) = 1 ORDER BY id", "ROW_NUMBER() OVER (ORDER BY id) = 1" },
                { "name = $$a ORDER BY b$$ ORDER BY id", "name = $$a ORDER BY b$$" }, { "\"order\" = 1 ORDER BY id", "\"order\" = 1" } };

        for (final String[] c : cut) {
            final SqlExpression stripped = (SqlExpression) strip.invoke(null, Filters.expr(c[0]));
            assertEquals(c[1], stripped.literal(), c[0]);
        }

        // Nothing is left: the condition is dropped.
        assertEquals(null, strip.invoke(null, Filters.expr("ORDER BY id")));

        for (final String literal : List.of("id > 0", "id IN (SELECT id FROM t ORDER BY id LIMIT 3)", "name = 'x ORDER BY y LIMIT 1'",
                "id > 0 /* ORDER BY id */", "id > 0 -- LIMIT 1", "offset > 0 AND t.limit = 2", "a = 1 GROUP BY a ORDER BY a LIMIT 1",
                "a = 1 UNION SELECT 1 ORDER BY 1", "name = 'a\\' AND b = 'c' ORDER BY id", "id > 0 # ORDER BY id", "(id > 0 ORDER BY id",
                "name = 'unterminated ORDER BY id", "id > 0 ORDER BY id /* unfinished", "id > 0 ORDER BY id)", "id > 0 ORDER BY $tag$unfinished",
                "id > 0 LIMIT #{count", "id > 0 LIMIT", "id > 0 ORDER SIBLINGS BY id")) {
            final SqlExpression expr = Filters.expr(literal);
            assertSame(expr, strip.invoke(null, expr), literal);
        }
    }

    // Read as MySQL, the # starts a comment that hides the closing parenthesis. That reading only makes the cut point
    // uncertain: the literal is kept, not rejected as unbalanced.
    @Test
    public void stripTrailingRowClauses_literalUnbalancedOnlyUnderMySqlReading_isKept() throws Exception {
        final Method strip = DaoImpl.class.getDeclaredMethod("stripTrailingRowClauses", SqlExpression.class);
        strip.setAccessible(true);

        for (final String literal : List.of("(flags # 1) > 0 ORDER BY id", "(data #>> '{a}') IS NOT NULL LIMIT 5", "(a # (b + 1)) = 0 ORDER BY id",
                "id IN (SELECT id FROM #recent) ORDER BY id")) {
            final SqlExpression expr = Filters.expr(literal);
            assertSame(expr, strip.invoke(null, expr), literal);
        }
    }

    // The dialect-less SQL builder keeps a '#' only in its #>, #>>, #-, ## and ?# operators, as the prefix of a temporary table
    // name in a table position, in a subscript and in quoted text. Any other '#' is reported as dropped (and then rejected by
    // the literal scanner).
    @Test
    public void builderDropsHashLine_reportsOnlyAHashTheBuilderCannotKeep() throws Exception {
        final Method drops = DaoImpl.class.getDeclaredMethod("builderDropsHashLine", String.class, List.class);
        drops.setAccessible(true);

        for (final String dropped : List.of("a # b", "a #(b)", "a #", "#", "serial# = 5", "a#b", "f(serial#, 1)", "a = 'x'# b", "a = 1# AND b", "a #= b",
                "a @# b", "a\u00e9# = 1", "a #\uD83D\uDE00", "a #1", "a #_b", "a = #t.x", "a ### b", ":id#1", "(a)#3", "1 #note")) {
            assertEquals(Boolean.TRUE, drops.invoke(null, dropped, List.of(dropped.lastIndexOf('#'))), dropped);
        }

        for (final String kept : List.of("a #> b", "a #>> b", "a #- b", "a ## b", "a ?# b", "a <#> b", "serial#>5", "FROM #tmp", "FROM a, #tmp",
                "JOIN dbo.#tmp", "a[1 # 2]", "$$a # b$$", "$q$a # b$q$ || 'x'")) {
            assertEquals(Boolean.FALSE, drops.invoke(null, kept, List.of(kept.indexOf('#'))), kept);
        }

        // The second '#' of "##" belongs to the operator, or to the name of a global temporary table.
        assertEquals(Boolean.FALSE, drops.invoke(null, "FROM ##tmp", List.of(6)));

        // One pass answers for every '#' of the text, wherever the dropped one is.
        for (final String dropped : List.of("a # b AND c #> d", "a #> b AND c # d", "a #> b AND c # d AND e #- f", "a #> b # c", "a # b\n AND c #> d",
                "a # b AND c = $$d # e$$")) {
            assertEquals(Boolean.TRUE, drops.invoke(null, dropped, hashIndexes(dropped)), dropped);
        }

        for (final String kept : List.of("a #> b AND c #>> d AND e ## f", "a ## b", "a[1 # 2] #> b[3 # 4]", "a #> b AND c = $$d # e$$ AND f = $$g # h$$")) {
            assertEquals(Boolean.FALSE, drops.invoke(null, kept, hashIndexes(kept)), kept);
        }
    }

    private static List<Integer> hashIndexes(final String sql) {
        return java.util.stream.IntStream.range(0, sql.length()).filter(i -> sql.charAt(i) == '#').boxed().toList();
    }

    // skipLimitWithoutOrderBy marks a best-effort limit on a dialect (SQL Server) whose LIMIT renders
    // as OFFSET/FETCH requiring ORDER BY: the limit is added only when the condition carries one.
    @Test
    public void testHandleLimit_SkipLimitWithoutOrderBy() throws Exception {
        // No condition cannot provide ORDER BY either; a best-effort limit must be skipped.
        assertEquals(null, invokeHandleLimit(null, 1, true));
        assertTrue(invokeHandleLimit(null, 1, false) instanceof Limit);

        // Bare condition without ORDER BY: returned unchanged, no limit added.
        final Condition bare = Filters.eq("id", 1);
        assertSame(bare, invokeHandleLimit(bare, 1, true));

        // Criteria without ORDER BY (and without its own limit): also returned unchanged.
        final Criteria unordered = Criteria.builder().add(Filters.eq("id", 1)).build();
        assertSame(unordered, invokeHandleLimit(unordered, 1, true));

        // Criteria carrying ORDER BY: the limit IS added.
        final Criteria ordered = Criteria.builder().add(Filters.eq("id", 1)).orderByAsc("id").build();
        final Criteria orderedLimited = (Criteria) invokeHandleLimit(ordered, 1, true);
        assertNotNull(orderedLimited.limit());
        assertNotNull(orderedLimited.orderBy());

        // A bare OrderBy condition routes into the built criteria's ORDER BY slot, so the limit stays.
        final Criteria fromOrderBy = (Criteria) invokeHandleLimit(Filters.orderBy("id"), 1, true);
        assertNotNull(fromOrderBy.limit());
        assertNotNull(fromOrderBy.orderBy());

        // Without the flag, a bare condition is wrapped with the framework limit as before.
        final Criteria wrapped = (Criteria) invokeHandleLimit(bare, 1, false);
        assertNotNull(wrapped.limit());
    }

    @Test
    public void testHandleLimit_StandaloneLimitRetainedForLimitDialect() throws Exception {
        final Limit original = Filters.limit(20, 5);

        assertSame(original, invokeHandleLimit(original, -1));
    }

    @Test
    public void testHandleLimit_CriteriaLimitRetainedAndAppendedForLimitDialect() throws Exception {
        final Criteria withLimit = Criteria.builder().where(Filters.eq("id", 1)).limit(20, 5).build();
        final Criteria retained = (Criteria) invokeHandleLimit(withLimit, -1);

        assertEquals(20, retained.limit().count());
        assertEquals(5, retained.limit().offset());
        assertNotNull(retained.where());

        final Criteria withoutLimit = Criteria.builder().where(Filters.eq("id", 1)).build();
        final Criteria mysqlLimited = (Criteria) invokeHandleLimit(withoutLimit, 3);
        assertEquals(3, mysqlLimited.limit().count());
        assertEquals(0, mysqlLimited.limit().offset());
    }

    @Test
    public void testHandleLimit_BuildsCriteriaForBareConditions() throws Exception {
        final Criteria whereLimited = (Criteria) invokeHandleLimit(Filters.eq("id", 1), 2);
        assertNotNull(whereLimited.where());
        assertEquals(2, whereLimited.limit().count());

        final Criteria orderLimited = (Criteria) invokeHandleLimit(Filters.orderBy("id"), 2);
        assertNotNull(orderLimited.orderBy());
        assertEquals(2, orderLimited.limit().count());

        final Criteria groupLimited = (Criteria) invokeHandleLimit(Filters.groupBy("status"), 2);
        assertNotNull(groupLimited.groupBy());
        assertEquals(2, groupLimited.limit().count());

        // A null condition with a positive count yields a standalone Limit (no wrapping Criteria).
        final Limit noConditionLimited = (Limit) invokeHandleLimit(null, 2);
        assertEquals(2, noConditionLimited.count());
        assertEquals(0, noConditionLimited.offset());
    }

    // Regression: join-DAO lookup keys must retain the actual entity/DataSource identities instead of
    // concatenating their non-unique identity hash codes into a String.
    @Test
    public void testGetApplicableDaoForJoinEntity_UsesIdentitySafeKey() throws Exception {
        final DataSource ds1 = mockDataSourceForDaoCreation();
        final DataSource ds2 = mockDataSourceForDaoCreation();
        final IdOnlyCrudDao daoForDs1 = DaoImpl.createDao(IdOnlyCrudDao.class, null, ds1, PSC, null, null, null);
        final IdOnlyCrudDao daoForDs2 = DaoImpl.createDao(IdOnlyCrudDao.class, null, ds2, PSC, null, null, null);
        final Method method = DaoImpl.class.getDeclaredMethod("getApplicableDaoForJoinEntity", Class.class, DataSource.class, DaoBase.class);
        method.setAccessible(true);

        assertSame(daoForDs1, method.invoke(null, IdOnlyEntity.class, ds1, daoForDs2));
        assertSame(daoForDs2, method.invoke(null, IdOnlyEntity.class, ds2, daoForDs1));

        final java.lang.reflect.Field poolField = DaoImpl.class.getDeclaredField("joinEntityDaoPool");
        poolField.setAccessible(true);
        final Map<?, ?> pool = (Map<?, ?>) poolField.get(null);
        final Object key = pool.entrySet().stream().filter(entry -> entry.getValue() == daoForDs2).map(Map.Entry::getKey).findFirst().orElse(null);

        assertNotNull(key);
        assertFalse(key instanceof String, "Join-DAO pool correctness must not depend on a concatenated identity-hash string");
    }

    @Test
    public void testCreateDaoRejectsIncompatibleProcedureOutResultType() throws SQLException {
        final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(InvalidProcedureOutResultDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));

        assertTrue(thrown.getMessage().contains("Jdbc.OutParamResult"));
    }

    @Test
    public void testCreateDaoRejectsIncompatibleProcedureListContainerType() throws SQLException {
        assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(InvalidProcedureListContainerDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
    }

    @Test
    public void testProcedureListAllResolvesInnermostEntityTypeAndRejectsShallowShape() throws Exception {
        final Method daoMethod = ProcedureListAllDao.class.getMethod("callProc");
        final Method typeResolver = DaoImpl.class.getDeclaredMethod("getFirstReturnEleEleEleType", Method.class, Map.class);
        typeResolver.setAccessible(true);

        assertSame(TestEntity.class, typeResolver.invoke(null, daoMethod, Map.of()));

        final Method queryFunctionFactory = DaoImpl.class.getDeclaredMethod("createQueryFunctionByMethod", Class.class, Method.class, Map.class, String.class,
                List.class, Map.class, boolean.class, boolean.class, boolean.class, QueryOperation.class, boolean.class, String.class);
        queryFunctionFactory.setAccessible(true);

        @SuppressWarnings("unchecked")
        final Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException> queryFunction = (Throwables.BiFunction<AbstractQuery, Object[], Object, SQLException>) queryFunctionFactory
                .invoke(null, TestEntity.class, daoMethod, Map.of(), null, null, null, false, false, false, QueryOperation.listAll, true,
                        "ProcedureListAllDao.callProc");
        final CallableQuery callableQuery = mock(CallableQuery.class);

        queryFunction.apply(callableQuery, new Object[0]);

        Mockito.verify(callableQuery).listAllResultSetsAndGetOutParameters(TestEntity.class);
        assertDoesNotThrow(() -> DaoImpl.createDao(ProcedureListAllDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertDoesNotThrow(() -> DaoImpl.createDao(ProcedureListAllWithoutOutDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(ShallowProcedureListAllDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(InvalidOuterProcedureListAllDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(ShallowProcedureListAllWithMapperDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(ShallowProcedureListAllWithoutOutDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(ShallowProcedureListAllWithoutOutWithMapperDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(InvalidConcreteProcedureListAllDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
        assertThrows(UnsupportedOperationException.class,
                () -> DaoImpl.createDao(InvalidConcreteProcedureQueryAllDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));
    }

    @Test
    public void testHandleLimit_BareUnionConditionDoesNotClassCast() throws Exception {
        final Condition union = Filters.union(Filters.subQuery("select 1"));

        final Criteria limited = (Criteria) invokeHandleLimit(union, 2);

        assertEquals(1, limited.setOperations().size());
        assertEquals(2, limited.limit().count());
    }

    @Test
    public void testTransactionalWrapperPreservesPrimaryFailureWhenRollbackFails() throws SQLException {
        final DataSource dataSource = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        Mockito.when(dataSource.getConnection()).thenReturn(connection);
        Mockito.when(connection.getMetaData()).thenReturn(metadata);
        Mockito.when(metadata.getDatabaseProductName()).thenReturn("H2");
        Mockito.when(metadata.getDatabaseProductVersion()).thenReturn("2");
        Mockito.when(connection.getAutoCommit()).thenReturn(true);
        Mockito.when(connection.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
        Mockito.doThrow(new SQLException("rollback failed")).when(connection).rollback();
        final RollbackMaskDao dao = JdbcUtil.createDao(RollbackMaskDao.class, dataSource);

        final IllegalStateException thrown = assertThrows(IllegalStateException.class, dao::failInTransaction);

        assertSame(RollbackMaskDao.PRIMARY_FAILURE, thrown);
        assertEquals(1, thrown.getSuppressed().length);
    }

    interface UncheckedConditionPrepareDao extends com.landawn.abacus.jdbc.dao.UncheckedDao<TestEntity, UncheckedConditionPrepareDao> {
    }

    interface ObjectEntityDao extends Dao<Object, ObjectEntityDao> {
    }

    // Object is not a bean class, so it is (and always was) rejected as the entity type; the rejection message used to
    // claim "must be: Object.class or entity class ... Can't be: class java.lang.Object", contradicting itself.
    @Test
    public void testCreateDaoRejectsObjectEntityTypeWithConsistentMessage() throws SQLException {
        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> DaoImpl.createDao(ObjectEntityDao.class, null, mockDataSourceForDaoCreation(), PSC, null, null, null));

        assertTrue(thrown.getMessage().contains("entity class with getter/setter methods"));
        assertFalse(thrown.getMessage().contains("Object.class"));
    }

    // Regression: the generated prepareQuery/prepareNamedQuery(Collection, Condition) bodies bind the condition
    // parameters themselves, outside the SQLException-wrapping applied to the other generated methods. On an
    // Unchecked DAO (whose declaration carries no 'throws SQLException') a binding failure therefore escaped the
    // proxy as UndeclaredThrowableException instead of the documented UncheckedSQLException.
    @Test
    public void testUncheckedDaoPrepareQueryByConditionWrapsBindingFailureAsUncheckedSQLException() throws SQLException {
        final DataSource ds = mockDataSourceForDaoCreation();
        final Connection conn = ds.getConnection();
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException bindingFailure = new SQLException("bind failed");
        Mockito.when(conn.prepareStatement(ArgumentMatchers.anyString())).thenReturn(stmt);
        Mockito.doThrow(bindingFailure).when(stmt).setObject(ArgumentMatchers.anyInt(), ArgumentMatchers.any());
        Mockito.doThrow(bindingFailure).when(stmt).setString(ArgumentMatchers.anyInt(), ArgumentMatchers.any());
        Mockito.doThrow(bindingFailure).when(stmt).setLong(ArgumentMatchers.anyInt(), ArgumentMatchers.anyLong());
        Mockito.doThrow(bindingFailure).when(stmt).setInt(ArgumentMatchers.anyInt(), ArgumentMatchers.anyInt());

        final UncheckedConditionPrepareDao dao = DaoImpl.createDao(UncheckedConditionPrepareDao.class, null, ds, PSC, null, null, null);

        final com.landawn.abacus.exception.UncheckedSQLException thrown = assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class,
                () -> dao.prepareQuery(List.of("id", "name"), Filters.eq("name", "x")));
        assertSame(bindingFailure, thrown.getCause());

        final com.landawn.abacus.exception.UncheckedSQLException namedThrown = assertThrows(com.landawn.abacus.exception.UncheckedSQLException.class,
                () -> dao.prepareNamedQuery(List.of("id", "name"), Filters.eq("name", "x")));
        assertSame(bindingFailure, namedThrown.getCause());
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Custom INSERT destination matching (sameTable): case sensitivity is decided per identifier part, so a quoted
    // schema does not force a case-sensitive comparison of an unquoted table name (or vice versa).
    // ---------------------------------------------------------------------------------------------------------------

    private static Connection identifierCaseConnection(final boolean storesUpperCase, final boolean storesLowerCase, final boolean mixedCaseUnquoted,
            final boolean mixedCaseQuoted, final String currentSchema) throws SQLException {
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        Mockito.when(conn.getMetaData()).thenReturn(metadata);
        Mockito.when(conn.getSchema()).thenReturn(currentSchema);
        Mockito.when(metadata.storesUpperCaseIdentifiers()).thenReturn(storesUpperCase);
        Mockito.when(metadata.storesLowerCaseIdentifiers()).thenReturn(storesLowerCase);
        Mockito.when(metadata.supportsMixedCaseIdentifiers()).thenReturn(mixedCaseUnquoted);
        Mockito.when(metadata.supportsMixedCaseQuotedIdentifiers()).thenReturn(mixedCaseQuoted);
        Mockito.when(metadata.supportsSchemasInTableDefinitions()).thenReturn(true);
        Mockito.when(metadata.supportsCatalogsInTableDefinitions()).thenReturn(false);
        return conn;
    }

    private static boolean invokeSameTable(final Connection conn, final String insertTable, final String daoTable) throws Exception {
        final Method sameTable = DaoImpl.class.getDeclaredMethod("sameTable", Connection.class, String.class, String.class);
        sameTable.setAccessible(true);
        return (boolean) sameTable.invoke(null, conn, insertTable, daoTable);
    }

    // A database that keeps the written spelling, matches unquoted names case-insensitively and quoted names exactly.
    @Test
    public void testSameTable_QuotedSchemaWithUnquotedTable_CaseRulesPerPart_NoFolding() throws Exception {
        final Connection conn = identifierCaseConnection(false, false, false, true, "Sales");

        // The unquoted table part keeps case-insensitive matching although the schema part is quoted.
        assertTrue(invokeSameTable(conn, "\"Sales\".users", "\"Sales\".USERS"));
        assertTrue(invokeSameTable(conn, "[Sales].users", "Sales.Users"));
        assertTrue(invokeSameTable(conn, "Sales.users", "SALES.Users"));
        // The quoted schema part is compared exactly.
        assertFalse(invokeSameTable(conn, "\"Sales\".users", "SALES.users"));
        assertFalse(invokeSameTable(conn, "\"Sales\".users", "\"SALES\".users"));
        // A quoted table part is compared exactly as well.
        assertFalse(invokeSameTable(conn, "Sales.\"users\"", "Sales.USERS"));

        // Different part counts: the omitted schema is the connection's current one (an unquoted part there).
        assertTrue(invokeSameTable(conn, "\"Sales\".users", "Users"));
        assertTrue(invokeSameTable(identifierCaseConnection(false, false, false, true, "SALES"), "Sales.users", "Users"));
        assertFalse(invokeSameTable(identifierCaseConnection(false, false, false, true, "SALES"), "\"Sales\".users", "Users"));
        assertFalse(invokeSameTable(conn, "other.users", "users"));
    }

    // Some wrappers implement only one of the case capabilities. An exact part needs neither.
    @Test
    void tableMatchingChecksOnlyTheCaseRulesNeededForDifferingParts() throws Exception {
        final Connection unquoted = identifierCaseConnection(false, false, false, true, "Sales");
        Mockito.when(unquoted.getMetaData().supportsMixedCaseQuotedIdentifiers()).thenThrow(new java.sql.SQLFeatureNotSupportedException());
        assertTrue(invokeSameTable(unquoted, "\"Sales\".users", "\"Sales\".USERS"));
        assertFalse(invokeSameTable(unquoted, "\"Other\".users", "\"Sales\".USERS"));

        final Connection quoted = identifierCaseConnection(false, false, true, false, "Sales");
        Mockito.when(quoted.getMetaData().supportsMixedCaseIdentifiers()).thenThrow(new AbstractMethodError());
        assertTrue(invokeSameTable(quoted, "Sales.\"users\"", "Sales.\"USERS\""));
        assertFalse(invokeSameTable(quoted, "Other.\"users\"", "Sales.\"USERS\""));

        final Connection h2 = identifierCaseConnection(true, false, false, true, "PUBLIC");
        Mockito.when(h2.getMetaData().getDatabaseProductName()).thenReturn("H2");
        Mockito.when(h2.getMetaData().supportsMixedCaseQuotedIdentifiers()).thenThrow(new java.sql.SQLFeatureNotSupportedException());
        assertFalse(invokeSameTable(h2, "other.users", "users"));
        assertFalse(invokeSameTable(h2, "OTHER.PUBLIC.USERS", "CLIENT.PUBLIC.USERS"));
        assertFalse(invokeSameTable(h2, "\"client\".PUBLIC.USERS", "CLIENT.PUBLIC.USERS"));
    }

    @Test
    void tableMatchingPropagatesFailuresOfTheRequiredCaseRule() throws Exception {
        final Connection conn = identifierCaseConnection(false, false, false, false, "Sales");
        final SQLException unavailable = new SQLException("connection lost");
        Mockito.when(conn.getMetaData().supportsMixedCaseQuotedIdentifiers()).thenThrow(unavailable);
        assertSame(unavailable, assertThrows(InvocationTargetException.class, () -> invokeSameTable(conn, "Sales.\"users\"", "Sales.USERS")).getCause());
        Mockito.when(conn.getMetaData().supportsMixedCaseIdentifiers()).thenThrow(unavailable);
        assertSame(unavailable, assertThrows(InvocationTargetException.class, () -> invokeSameTable(conn, "users", "USERS")).getCause());
    }

    // SQL Server's default (case-insensitive) collation: quoting does not make a part case-sensitive either.
    @Test
    public void testSameTable_SqlServerCaseInsensitiveQuotedAndUnquoted() throws Exception {
        final Connection conn = identifierCaseConnection(false, false, false, false, "dbo");

        assertTrue(invokeSameTable(conn, "[DBO].users", "dbo.[USERS]"));
        assertTrue(invokeSameTable(conn, "[Dbo].[Users]", "users"));
        assertFalse(invokeSameTable(conn, "[sales].users", "users"));
    }

    // H2 folds unquoted names to upper case and compares quoted names exactly.
    @Test
    public void testSameTable_H2UpperCaseFolding() throws Exception {
        final Connection conn = identifierCaseConnection(true, false, false, true, "PUBLIC");

        assertTrue(invokeSameTable(conn, "\"PUBLIC\".users", "public.USERS"));
        assertFalse(invokeSameTable(conn, "\"public\".users", "PUBLIC.users"));
        assertFalse(invokeSameTable(conn, "PUBLIC.\"users\"", "PUBLIC.USERS"));
        assertTrue(invokeSameTable(conn, "PUBLIC.\"USERS\"", "public.users"));
        assertTrue(invokeSameTable(conn, "\"PUBLIC\".users", "users"));
        assertFalse(invokeSameTable(identifierCaseConnection(true, false, false, true, "OTHER"), "\"PUBLIC\".users", "users"));
    }

    // PostgreSQL folds unquoted names to lower case and compares quoted names exactly.
    @Test
    public void testSameTable_PostgreSqlLowerCaseFolding() throws Exception {
        final Connection conn = identifierCaseConnection(false, true, false, true, "sales");

        assertTrue(invokeSameTable(conn, "\"sales\".USERS", "Sales.users"));
        assertFalse(invokeSameTable(conn, "\"Sales\".users", "sales.users"));
        assertTrue(invokeSameTable(conn, "\"sales\".Users", "users"));
        assertFalse(invokeSameTable(conn, "\"Sales\".users", "users"));
        // A table name differing in more than case never matches.
        assertFalse(invokeSameTable(conn, "sales.users2", "sales.users"));
    }

    // customInsertGeneratedKeyColumn filters getColumns rows by the returned identifiers too (a driver may not escape
    // wildcards), but a row whose TABLE_SCHEM (or TABLE_CAT) is null - a driver not reporting it - is accepted.
    @Test
    public void testCustomInsertGeneratedKeyColumn_AcceptsRowsWithNullSchema() throws Exception {
        final Method method = DaoImpl.class.getDeclaredMethod("customInsertGeneratedKeyColumn", DatabaseMetaData.class, String[].class, String.class);
        method.setAccessible(true);

        assertEquals("ID", method.invoke(null, generatedKeyColumnMetadata(null, null), new String[] { null, "SALES", "USERS" }, "ID"));
        assertEquals("ID", method.invoke(null, generatedKeyColumnMetadata("SALES", null), new String[] { null, "SALES", "USERS" }, "ID"));
        assertEquals("ID", method.invoke(null, generatedKeyColumnMetadata(null, null), new String[] { "DB", "SALES", "USERS" }, "ID"));

        // A row of another schema is skipped: the primary key is then not found and no key column can be chosen.
        final InvocationTargetException otherSchema = assertThrows(InvocationTargetException.class,
                () -> method.invoke(null, generatedKeyColumnMetadata("OTHER", null), new String[] { null, "SALES", "USERS" }, "ID"));
        assertTrue(otherSchema.getCause() instanceof SQLException, String.valueOf(otherSchema.getCause()));
        assertTrue(otherSchema.getCause().getMessage().contains("Cannot determine an unambiguous generated key"), otherSchema.getCause().getMessage());

        // Likewise a row of another catalog when both catalogs are known.
        final InvocationTargetException otherCatalog = assertThrows(InvocationTargetException.class,
                () -> method.invoke(null, generatedKeyColumnMetadata(null, "OTHER_DB"), new String[] { "DB", "SALES", "USERS" }, "ID"));
        assertTrue(otherCatalog.getCause().getMessage().contains("Cannot determine an unambiguous generated key"), otherCatalog.getCause().getMessage());
    }

    private static DatabaseMetaData generatedKeyColumnMetadata(final String rowSchema, final String rowCatalog) throws SQLException {
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        final java.sql.ResultSet columns = mock(java.sql.ResultSet.class);
        Mockito.when(metadata.getColumns(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(columns);
        Mockito.when(columns.next()).thenReturn(true, false);
        Mockito.when(columns.getString("TABLE_CAT")).thenReturn(rowCatalog);
        Mockito.when(columns.getString("TABLE_SCHEM")).thenReturn(rowSchema);
        Mockito.when(columns.getString("TABLE_NAME")).thenReturn("USERS");
        Mockito.when(columns.getString("COLUMN_NAME")).thenReturn("ID");
        Mockito.when(columns.getString("IS_AUTOINCREMENT")).thenReturn("YES");
        Mockito.when(columns.getString("IS_GENERATEDCOLUMN")).thenReturn("NO");
        return metadata;
    }

    // count(Condition)'s trailing-clause scanner reads a PostgreSQL positional parameter ($1, $2, ...) as a row count after
    // LIMIT/OFFSET/FETCH, not as the start of a dollar-quoted string; "$1abc" is an identifier, not a parameter.
    @Test
    public void testStripTrailingRowClauses_PostgreSqlPositionalParameters() throws Exception {
        final Method strip = DaoImpl.class.getDeclaredMethod("stripTrailingRowClauses", SqlExpression.class);
        strip.setAccessible(true);

        final String[][] cut = { { "id > $1 LIMIT $2", "id > $1" }, { "id > 0 LIMIT $1 OFFSET $2", "id > 0" }, { "id > 0 OFFSET $12", "id > 0" },
                { "id > 0 OFFSET $1 ROWS FETCH NEXT $2 ROWS ONLY", "id > 0" }, { "a = $1 AND b = $2 ORDER BY id", "a = $1 AND b = $2" },
                { "name = $$x$$ AND id = $1 ORDER BY id", "name = $$x$$ AND id = $1" } };

        for (final String[] c : cut) {
            final SqlExpression stripped = (SqlExpression) strip.invoke(null, Filters.expr(c[0]));
            assertNotNull(stripped, c[0]);
            assertEquals(c[1], stripped.literal(), c[0]);
        }

        // Not a row count: the identifier "$1abc" (or "$1_x") after LIMIT, and a bare '$' after LIMIT.
        for (final String literal : List.of("id > 0 LIMIT $1abc", "id > 0 LIMIT $1_x", "id > 0 LIMIT $")) {
            final SqlExpression expr = Filters.expr(literal);
            assertSame(expr, strip.invoke(null, expr), literal);
        }
    }

    // A custom INSERT's generated key is converted to a primitive declared type through its wrapper: a key already of the
    // wrapper type is returned as is, another numeric type is converted, and null stays null.
    @Test
    public void testConvertGeneratedKey_PrimitiveDeclaredType() throws Exception {
        final Method convert = DaoImpl.class.getDeclaredMethod("convertGeneratedKey", Object.class, Class.class);
        convert.setAccessible(true);

        final Integer intKey = Integer.valueOf(1234567);
        assertSame(intKey, convert.invoke(null, intKey, int.class));
        assertEquals(Integer.valueOf(7), convert.invoke(null, 7L, int.class));
        assertEquals(Long.valueOf(8L), convert.invoke(null, 8, long.class));
        assertEquals(Long.valueOf(9L), convert.invoke(null, java.math.BigDecimal.valueOf(9), long.class));
        assertEquals(Short.valueOf((short) 3), convert.invoke(null, 3L, short.class));

        final Long longKey = Long.valueOf(5L);
        assertSame(longKey, convert.invoke(null, longKey, long.class));
        assertSame(longKey, convert.invoke(null, longKey, null));
        assertEquals(null, convert.invoke(null, null, long.class));
    }

    // Join-DAO resolution: a DAO overriding targetEntityClass() is matched by what that method returns (not by the entity
    // type argument it was created with), and a DAO not overriding dataSource() only for the data source it was created with.
    public static class JoinTargetBaseEntity {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    public static class JoinTargetSubEntity extends JoinTargetBaseEntity {
    }

    public static class JoinTargetPlainEntity {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    interface TargetOverridingJoinDao extends CrudDao<JoinTargetBaseEntity, Long, TargetOverridingJoinDao> {
        @SuppressWarnings({ "rawtypes", "unchecked" })
        @Override
        @NonDBOperation
        default Class<JoinTargetBaseEntity> targetEntityClass() {
            return (Class) JoinTargetSubEntity.class;
        }
    }

    interface PlainJoinTargetDao extends CrudDao<JoinTargetPlainEntity, Long, PlainJoinTargetDao> {
    }

    @Test
    public void testGetApplicableDaoForJoinEntity_OverriddenTargetEntityClassAndDataSourceSelection() throws Exception {
        final DataSource ds = mockDataSourceForDaoCreation();
        final DataSource otherDs = mockDataSourceForDaoCreation();
        final TargetOverridingJoinDao overriding = DaoImpl.createDao(TargetOverridingJoinDao.class, null, ds, PSC, null, null, null);
        final PlainJoinTargetDao plain = DaoImpl.createDao(PlainJoinTargetDao.class, null, ds, PSC, null, null, null);
        final IdOnlyCrudDao fallback = DaoImpl.createDao(IdOnlyCrudDao.class, null, ds, PSC, null, null, null);

        assertSame(JoinTargetSubEntity.class, overriding.targetEntityClass());

        // Matched by the overriding targetEntityClass(), not by the entity type it was created for.
        assertSame(overriding, DaoImpl.getApplicableDaoForJoinEntity(JoinTargetSubEntity.class, ds, fallback));
        assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(JoinTargetBaseEntity.class, ds, fallback));

        // A DAO not overriding dataSource() is selected by the data source it was created with (its pool key's).
        assertSame(plain, DaoImpl.getApplicableDaoForJoinEntity(JoinTargetPlainEntity.class, ds, fallback));
        assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(JoinTargetPlainEntity.class, otherDs, fallback));
        assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(JoinTargetSubEntity.class, otherDs, fallback));
    }

    // ---- Internal helper methods ----

    interface HelperGenericReturns {
        Map<String, List<Long>> second();

        List<List<List<List<String>>>> third();

        List<String>[] array();

        Map<String, ? extends Number> wildcard();
    }

    @Nested
    class HelperTests {
        @Test
        void declaredCollectionTypeReturnsAnAlreadyCompatibleInstance() throws Exception {
            final Method method = DaoImpl.class.getDeclaredMethod("toDeclaredCollectionType", Collection.class, Class.class);
            method.setAccessible(true);
            final Collection<String> values = new ArrayList<>();

            assertSame(values, method.invoke(null, values, List.class));
        }

        @Test
        void genericReturnTypesResolveParameterizedElementClasses() throws Exception {
            final Method second = DaoImpl.class.getDeclaredMethod("getSecondReturnEleType", Method.class, Map.class);
            second.setAccessible(true);
            final Method third = DaoImpl.class.getDeclaredMethod("getFirstReturnEleEleEleType", Method.class, Map.class);
            third.setAccessible(true);

            assertEquals(List.class, second.invoke(null, HelperGenericReturns.class.getMethod("second"), Map.of()));
            assertEquals(List.class, third.invoke(null, HelperGenericReturns.class.getMethod("third"), Map.of()));
        }

        @Test
        void handleLimitPreservesExistingLimitsAndLiteralLimits() throws Exception {
            final Method method = DaoImpl.class.getDeclaredMethod("handleLimit", Condition.class, int.class, boolean.class);
            method.setAccessible(true);
            final Limit limit = Filters.limit(5);
            final Condition criteria = Criteria.builder().limit(6).build();
            final SqlExpression expression = Filters.expr("id > 0 LIMIT 7");

            assertSame(limit, method.invoke(null, limit, 1, false));
            assertSame(criteria, method.invoke(null, criteria, 1, false));
            assertNotNull(method.invoke(null, expression, 1, false));
        }

        @Test
        void dollarQuoteTagRejectsPunctuationInTag() {
            assertEquals(0, JdbcCodeGenerationUtil.skipDollarQuotedString("$bad-tag$", 0, JdbcCodeGenerationUtil.DollarQuoteMode.FULL,
                    JdbcCodeGenerationUtil.SqlCommentStyle.NESTED_BLOCKS));
        }

        @Test
        void erasureSupportsGenericArraysWildcardsAndUnknownTypes() throws Exception {
            final Method method = DaoImpl.class.getDeclaredMethod("erasure", Type.class, Map.class);
            method.setAccessible(true);
            final GenericArrayType array = (GenericArrayType) HelperGenericReturns.class.getMethod("array").getGenericReturnType();
            final ParameterizedType wildcardContainer = (ParameterizedType) HelperGenericReturns.class.getMethod("wildcard").getGenericReturnType();
            final WildcardType wildcard = (WildcardType) wildcardContainer.getActualTypeArguments()[1];

            assertEquals(List[].class, method.invoke(null, array, Map.of()));
            assertEquals(Number.class, method.invoke(null, wildcard, Map.of()));
            assertEquals(Object.class, method.invoke(null, new Type() {
            }, Map.of()));
        }

        @Test
        void generatedIdRestoreFailureIsSuppressedOnPrimaryFailure() throws Exception {
            final Method method = DaoImpl.class.getDeclaredMethod("restoreGeneratedIds", Runnable.class, Throwable.class);
            method.setAccessible(true);
            final RuntimeException primary = new RuntimeException("write failed");
            final RuntimeException cleanup = new RuntimeException("restore failed");

            method.invoke(null, (Runnable) () -> {
                throw cleanup;
            }, primary);

            assertArrayEquals(new Throwable[] { cleanup }, primary.getSuppressed());
        }
    }

    // ---- Generic type variable resolution ----

    private static class TypeResScope<T> {
        class View<U> {
        }

        class Marker {
        }
    }

    private interface TypeResResults<A, B, C> {
        A[] array();

        List<A> list();

        TypeResScope<A>.View<B> view();

        TypeResScope<A>.Marker marker();

        Map<A, B>[] groups();

        List<? extends A> upper();

        List<? super A> lower();

        List<? extends B> unbounded();
    }

    private interface TypeResConcrete {
        TypeResScope<String>.View<Long> view();

        TypeResScope<String>.Marker marker();

        Map<String, Long>[] groups();

        List<? extends String> upper();

        List<? super String> lower();

        List<?> unbounded();
    }

    public static class TypeResOuter<T> {
        public class Inner<U> {
        }
    }

    interface TypeResGenericTypes<T> {
        TypeResOuter<T>.Inner<Long> nestedWithOwnerArg();

        TypeResOuter<String>.Inner<T> nestedWithInnerArg();

        Map.Entry<T, Long> entryOfPlainOwner();

        List<T> topLevel();
    }

    interface TypeResReferenceTypes {
        TypeResOuter<String>.Inner<Long> nestedWithOwnerArg();

        TypeResOuter<String>.Inner<String> nestedWithInnerArg();

        Map.Entry<String, Long> entryOfPlainOwner();

        List<String> topLevel();
    }

    @Nested
    class TypeResolutionTests {
        private static final TypeVariable<?> FIRST = TypeResResults.class.getTypeParameters()[0];
        private static final TypeVariable<?> SECOND = TypeResResults.class.getTypeParameters()[1];
        private static final TypeVariable<?> THIRD = TypeResResults.class.getTypeParameters()[2];

        @Test
        void chainedBindings_resolveTransitivelyAndStopAtUnboundVariables() {
            assertSame(String.class, DaoImpl.resolveBoundTypeDeeply(FIRST, Map.of(FIRST, SECOND, SECOND, THIRD, THIRD, String.class)));
            assertSame(SECOND, DaoImpl.resolveBoundTypeDeeply(FIRST, Map.of(FIRST, SECOND)));
            assertSame(SECOND, DaoImpl.resolveBoundTypeDeeply(FIRST, Map.of(FIRST, SECOND, SECOND, SECOND)));
            assertSame(FIRST, DaoImpl.resolveBoundTypeDeeply(FIRST, Map.of(FIRST, FIRST)));
            assertSame(FIRST, DaoImpl.resolveBoundTypeDeeply(FIRST, Map.of(FIRST, SECOND, SECOND, FIRST)));
        }

        @Test
        void unrelatedBindings_preserveGenericArraysAndDoNotContributeCacheTypes() throws ReflectiveOperationException {
            final Type array = result("array");
            assertSame(array, DaoImpl.resolveBoundTypeDeeply(array, Map.of()));
            assertSame(array, DaoImpl.resolveBoundTypeDeeply(array, Map.of(SECOND, Long.class)));
            assertSame(array, DaoImpl.eraseUninstantiableBoundBeanClasses(array, Set.of(Number.class)));
            assertTrue(DaoImpl.boundTypeVariableClasses(array, Map.of()).isEmpty());
            assertTrue(DaoImpl.boundTypeVariableClasses(array, Map.of(SECOND, Long.class)).isEmpty());
        }

        @Test
        void recursiveBinding_keepsItsUnresolvedTailWithoutInventingAConcreteElementType() throws ReflectiveOperationException {
            final Map<TypeVariable<?>, Type> recursive = Map.of(FIRST, result("list"));
            final Type resolved = DaoImpl.resolveBoundTypeDeeply(FIRST, recursive);
            assertTrue(DaoImpl.boundTypeVariableClasses(FIRST, recursive).isEmpty());
            assertSame(resolved, DaoImpl.eraseUninstantiableBoundBeanClasses(resolved, Set.of(Number.class)));

            Type tail = assertInstanceOf(ParameterizedType.class, resolved);
            while (tail instanceof ParameterizedType list) {
                assertSame(List.class, list.getRawType());
                tail = list.getActualTypeArguments()[0];
            }
            assertSame(FIRST, tail);
        }

        @Test
        void ownerAndMemberBindings_matchTheEquivalentJavaDeclarations() throws ReflectiveOperationException {
            final Map<TypeVariable<?>, Type> bindings = Map.of(FIRST, String.class, SECOND, Long.class);
            assertEquals(Set.of(String.class, Long.class), DaoImpl.boundTypeVariableClasses(result("view"), bindings));
            assertMatchesJava("view", bindings);
            assertMatchesJava("marker", bindings);
            assertMatchesJava("groups", bindings);
        }

        @Test
        void wildcardBounds_distinguishLowerUpperAndUnboundedTypes() throws ReflectiveOperationException {
            final Map<TypeVariable<?>, Type> bindings = Map.of(FIRST, String.class, SECOND, Object.class);
            final Type upper = assertMatchesJava("upper", bindings);
            final Type lower = assertMatchesJava("lower", bindings);
            final Type unbounded = assertMatchesJava("unbounded", bindings);
            assertSame(lower, DaoImpl.eraseUninstantiableBoundBeanClasses(lower, Set.of(String.class)));

            final Type upperArgument = argument(upper);
            assertNotEquals(upperArgument, argument(lower));
            assertNotEquals(upperArgument, argument(unbounded));
            assertNotEquals(upperArgument, String.class);
            assertNotEquals(upper, String.class);
        }

        @Test
        void resolvedParameterizedTypeToString_matchesTheJdk() throws Exception {
            final TypeVariable<?> t = TypeResGenericTypes.class.getTypeParameters()[0];
            final Map<TypeVariable<?>, Type> bindings = Map.of(t, String.class);

            for (final String name : List.of("nestedWithOwnerArg", "nestedWithInnerArg", "entryOfPlainOwner", "topLevel")) {
                final Type declared = TypeResGenericTypes.class.getMethod(name).getGenericReturnType();
                final Type resolved = DaoImpl.resolveBoundTypeDeeply(declared, bindings);
                final Type jdk = TypeResReferenceTypes.class.getMethod(name).getGenericReturnType();

                assertNotSame(declared, resolved, name);
                assertEquals(jdk, resolved, name);
                assertEquals(jdk.toString(), resolved.toString(), name);
                assertEquals(jdk.getTypeName(), resolved.getTypeName(), name);
            }

            final String outerName = TypeResOuter.class.getName();
            assertEquals(outerName + "<java.lang.String>$Inner<java.lang.Long>",
                    DaoImpl.resolveBoundTypeDeeply(TypeResGenericTypes.class.getMethod("nestedWithOwnerArg").getGenericReturnType(), bindings).toString());
            assertEquals("java.util.Map$Entry<java.lang.String, java.lang.Long>",
                    DaoImpl.resolveBoundTypeDeeply(TypeResGenericTypes.class.getMethod("entryOfPlainOwner").getGenericReturnType(), bindings).toString());
            assertEquals("java.util.List<java.lang.String>",
                    DaoImpl.resolveBoundTypeDeeply(TypeResGenericTypes.class.getMethod("topLevel").getGenericReturnType(), bindings).toString());
        }

        private Type argument(final Type list) {
            return ((ParameterizedType) list).getActualTypeArguments()[0];
        }

        private Type result(final String name) throws ReflectiveOperationException {
            return TypeResResults.class.getDeclaredMethod(name).getGenericReturnType();
        }

        private Type assertMatchesJava(final String name, final Map<TypeVariable<?>, Type> bindings) throws ReflectiveOperationException {
            final Type resolved = DaoImpl.resolveBoundTypeDeeply(result(name), bindings);
            final Type expected = TypeResConcrete.class.getDeclaredMethod(name).getGenericReturnType();
            assertEquals(expected, resolved);
            assertEquals(resolved, expected);
            assertEquals(expected.hashCode(), resolved.hashCode());
            assertEquals(expected.getTypeName(), resolved.getTypeName());
            return resolved;
        }
    }

    // ---- Invocation scope (transactions, refresh cache, perf/SQL log restore) ----

    interface CachedWrites extends NonUpdateCrudDao<Record, Long, CachedWrites> {
        String INSERT = "INSERT INTO coverage_record (score) VALUES (?)";

        @CacheResult(enabled = true)
        @Query("SELECT MAX(score) FROM coverage_record")
        int getScore() throws SQLException;

        @Query(INSERT)
        @RefreshCache
        @Transactional(propagation = Propagation.REQUIRED)
        void requiredInsert(int score) throws SQLException;

        @Query(INSERT)
        @RefreshCache
        @Transactional(propagation = Propagation.NEVER)
        void nonTransactionalInsert(int score) throws SQLException;

        @Query(INSERT)
        @RefreshCache
        @Transactional(propagation = Propagation.SUPPORTS)
        void supportingInsert(int score) throws SQLException;

        @Query(INSERT)
        @RefreshCache
        @Transactional(propagation = Propagation.MANDATORY)
        void mandatoryInsert(int score) throws SQLException;

        @Query(INSERT)
        @RefreshCache
        @Transactional(propagation = Propagation.NOT_SUPPORTED)
        void independentInsert(int score) throws SQLException;
    }

    public interface ScopeDao extends UncheckedCrudDao<Record, Long, ScopeDao> {
        @Transactional(propagation = Propagation.NEVER)
        default int outside(final Runnable action) {
            action.run();
            return 19;
        }

        @Transactional
        default Object open(final Runnable onClose) {
            return java.util.Optional.of(java.util.stream.Stream.of(1).onClose(onClose));
        }

        @Transactional
        default Object echo(final Object value) {
            return value;
        }

        @PerfLog(sqlPerfLogThresholdMillis = 7, maxSqlLogLength = 123, daoMethodPerfLogThresholdMillis = 0)
        @SqlLogEnabled(value = true, maxSqlLogLength = 321)
        default int inspect(final Runnable action) {
            action.run();
            return 19;
        }
    }

    @Nested
    class InvocationScopeTests extends DaoImplAnnotatedQueryTestSupport {
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void participatingInsertsInvalidateTheCacheOnlyAfterCommit(final boolean commit) throws SQLException {
            final var entries = new ConcurrentHashMap<String, Object>();
            final var dao = cachedWrites(entries);
            assertEquals(4, dao.getScore());
            assertEquals(1, entries.size());

            try (SqlTransaction tx = JdbcUtil.beginTransaction(source)) {
                dao.requiredInsert(7);
                assertEquals(1, entries.size());
                dao.supportingInsert(8);
                assertEquals(1, entries.size());
                dao.mandatoryInsert(9);
                assertEquals(1, entries.size());
                if (commit) {
                    tx.commit();
                }
            }
            assertEquals(commit, entries.isEmpty());
            assertEquals(commit ? 9 : 4, dao.getScore());
            assertEquals(commit ? 9 : 4, dao.getScore(), "the next read must hit the cache");
            verify(statement, times(3)).executeUpdate();
            verify(statement, times(commit ? 2 : 1)).executeQuery();
        }

        @Test
        void nonTransactionalInsertEvictsImmediatelyAndTheNextReadRefillsTheCache() throws SQLException {
            final var entries = new ConcurrentHashMap<String, Object>();
            final var dao = cachedWrites(entries);
            assertEquals(4, dao.getScore());

            dao.nonTransactionalInsert(9);
            assertTrue(entries.isEmpty());
            assertEquals(9, dao.getScore());
            assertEquals(9, dao.getScore());
            verify(statement, times(2)).executeQuery();
            verify(connection, never()).commit();
        }

        @Test
        void suspendedInsertInvalidatesImmediatelyAndDoesNotEvictAgainAtOuterCommit() throws SQLException {
            final var entries = new ConcurrentHashMap<String, Object>();
            final var dao = cachedWrites(entries);
            assertEquals(4, dao.getScore());
            final String key = entries.keySet().iterator().next();
            final var independent = mock(Connection.class);
            final var insert = mock(PreparedStatement.class);
            when(independent.getMetaData()).thenReturn(database);
            when(independent.getAutoCommit()).thenReturn(true);
            when(independent.prepareStatement(ArgumentMatchers.anyString())).thenReturn(insert);
            when(insert.getConnection()).thenReturn(independent);
            when(insert.executeUpdate()).thenReturn(1);
            when(source.getConnection()).thenReturn(connection, independent);

            try (SqlTransaction tx = JdbcUtil.beginTransaction(source)) {
                dao.independentInsert(9);
                verify(insert).executeUpdate();
                verify(independent).close();
                assertTrue(entries.isEmpty());
                assertTrue(JdbcUtil.isInTransaction(source));
                entries.put(key, 9);
                tx.commit();
            }
            assertEquals(9, entries.get(key));
            assertEquals(9, dao.getScore());
            verify(statement).executeQuery();
            verify(connection).commit();
        }

        private CachedWrites cachedWrites(final ConcurrentHashMap<String, Object> entries) throws SQLException {
            final var refreshed = mock(ResultSet.class);
            when(statement.executeQuery()).thenReturn(rows, refreshed);
            when(rows.next()).thenReturn(true, false);
            when(rows.getInt(1)).thenReturn(4);
            when(refreshed.getMetaData()).thenReturn(columns);
            when(refreshed.next()).thenReturn(true, false);
            when(refreshed.getInt(1)).thenReturn(9);
            when(statement.executeUpdate()).thenReturn(1);
            return JdbcUtil.createDao(CachedWrites.class, source, JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap(entries)).build());
        }

        @Test
        void never_insideATransaction_rejectsTheCallBeforeRunningTheBody() throws SQLException {
            final ScopeDao dao = create(ScopeDao.class);
            final AtomicBoolean called = new AtomicBoolean();
            try (SqlTransaction tx = JdbcUtil.beginTransaction(source)) {
                final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> dao.outside(() -> called.set(true)));
                assertTrue(thrown.getMessage().contains("NEVER"), thrown.getMessage());
                assertFalse(called.get());
                tx.commit();
            }
            assertEquals(19, dao.outside(() -> called.set(true)));
            assertTrue(called.get());
            verify(connection).commit();
        }

        @Test
        void required_rejectsAndClosesAnUndeliverableLazyResultBeforeRollback() throws SQLException {
            final ScopeDao dao = create(ScopeDao.class);
            final IllegalStateException closeFailure = new IllegalStateException("stream close");
            final UnsupportedOperationException thrown = assertThrows(UnsupportedOperationException.class, () -> dao.open(() -> {
                throw closeFailure;
            }));
            assertTrue(thrown.getMessage().contains("cannot return a live query or lazy result"), thrown.getMessage());
            assertEquals(List.of(closeFailure), List.of(thrown.getSuppressed()));
            verify(connection).rollback();
            verify(connection, never()).commit();
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void required_rejectsBorrowedStreamsWithoutClosingThem(final boolean wrapped) throws SQLException {
            final ScopeDao dao = create(ScopeDao.class);
            final AtomicBoolean closed = new AtomicBoolean();
            try (java.util.stream.Stream<Integer> borrowed = java.util.stream.Stream.of(1, 2).onClose(() -> closed.set(true))) {
                assertThrows(UnsupportedOperationException.class, () -> dao.echo(wrapped ? java.util.Optional.of(borrowed) : borrowed));
                assertFalse(closed.get());
                assertEquals(List.of(1, 2), borrowed.toList());
            }
            assertTrue(closed.get());
            verify(connection).rollback();
            assertEquals(java.util.Optional.of("materialized"), dao.echo(java.util.Optional.of("materialized")));
            verify(connection).commit();
        }

        @Test
        void required_cleanupFailureAfterCommitIsReportedToTheCaller() throws SQLException {
            final ScopeDao dao = create(ScopeDao.class);
            final SqlTransaction transaction = mock(SqlTransaction.class);
            final IllegalStateException failure = new IllegalStateException("cleanup");
            doThrow(failure).when(transaction).rollbackIfNotCommitted();

            try (MockedStatic<JdbcUtil> jdbc = mockStatic(JdbcUtil.class)) {
                jdbc.when(() -> JdbcUtil.beginTransaction(source, IsolationLevel.DEFAULT)).thenReturn(transaction);
                jdbc.when(() -> JdbcUtil.rollbackAfterTransactionCommand(transaction, null)).thenCallRealMethod();
                assertSame(failure, assertThrows(IllegalStateException.class, () -> dao.echo("value")));
                verify(transaction).commit();
                verify(transaction).rollbackIfNotCommitted();
            }
        }

        @Test
        void performanceLog_observesTheMethodNameAndRestoresBothSettings() throws SQLException {
            final Logger logger = mock(Logger.class);
            final ScopeDao dao = withLogger(logger);
            when(logger.isInfoEnabled()).thenReturn(true);
            final SqlLogConfig sql = JdbcUtil.sqlLogConfig();
            final SqlLogConfig perf = JdbcUtil.sqlPerfLogConfig();

            assertEquals(19, dao.inspect(() -> {
                assertEquals(new SqlLogConfig(true, 321), JdbcUtil.sqlLogConfig());
                assertEquals(new SqlLogConfig(7L, 123), JdbcUtil.sqlPerfLogConfig());
            }));

            verify(logger).info(eq("[DAO-QUERY-OPERATION-PERF]-[{}]: {} ms"), eq("ScopeDao.inspect"), anyLong());
            assertEquals(sql, JdbcUtil.sqlLogConfig());
            assertEquals(perf, JdbcUtil.sqlPerfLogConfig());
        }

        @Test
        void performanceLog_interruptedLoggerPreservesTheResultAndReportsSecondaryFailures() throws SQLException {
            final Logger logger = mock(Logger.class);
            final ScopeDao dao = withLogger(logger);
            final InterruptedException interrupted = new InterruptedException("interrupted logger");
            final IllegalStateException primary = new IllegalStateException("method");
            when(logger.isInfoEnabled()).thenAnswer(call -> {
                throw interrupted;
            });

            try {
                assertEquals(19, dao.inspect(() -> {
                }));
                assertTrue(Thread.interrupted());
                assertSame(primary, assertThrows(IllegalStateException.class, () -> dao.inspect(() -> {
                    throw primary;
                })));
                assertTrue(Thread.interrupted());
                assertEquals(List.of(interrupted), List.of(primary.getSuppressed()));
            } finally {
                Thread.interrupted();
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void restore_keepsTheMethodFailureAndSuppressesDistinctRestoreFailuresInOrder(final boolean sameFailure) throws SQLException {
            final ScopeDao dao = create(ScopeDao.class);
            final SqlLogConfig sql = JdbcUtil.sqlLogConfig();
            final SqlLogConfig perf = JdbcUtil.sqlPerfLogConfig();
            final IllegalStateException primary = new IllegalStateException("method");
            final IllegalStateException perfFailure = sameFailure ? primary : new IllegalStateException("restore performance");
            final IllegalStateException sqlFailure = sameFailure ? primary : new IllegalStateException("restore SQL");

            try (MockedStatic<JdbcUtil> jdbc = mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
                jdbc.when(() -> JdbcUtil.setSqlLogConfig(perf, true)).thenThrow(perfFailure);
                jdbc.when(() -> JdbcUtil.setSqlLogConfig(sql, true)).thenThrow(sqlFailure);
                assertSame(primary, assertThrows(IllegalStateException.class, () -> dao.inspect(() -> {
                    throw primary;
                })));
                jdbc.verify(() -> JdbcUtil.setSqlLogConfig(perf, true));
                jdbc.verify(() -> JdbcUtil.setSqlLogConfig(sql, true));
                if (sameFailure) {
                    assertEquals(0, primary.getSuppressed().length);
                } else {
                    assertEquals(List.of(perfFailure), List.of(primary.getSuppressed()));
                    assertEquals(List.of(sqlFailure), List.of(perfFailure.getSuppressed()));
                }
            } finally {
                JdbcUtil.setSqlLogConfig(perf, true);
                JdbcUtil.setSqlLogConfig(sql, true);
            }
        }

        private ScopeDao withLogger(final Logger logger) throws SQLException {
            try (MockedStatic<LoggerFactory> factory = mockStatic(LoggerFactory.class, Mockito.CALLS_REAL_METHODS)) {
                factory.when(() -> LoggerFactory.getLogger(ScopeDao.class)).thenReturn(logger);
                return create(ScopeDao.class);
            }
        }
    }

    // ---- Bounded DAO proxy pool ----

    public static class PooledEntity {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    interface PooledEntityDao extends CrudDao<PooledEntity, Long, PooledEntityDao> {
    }

    public static class PoolRecordingCache implements Jdbc.DaoCache, AutoCloseable {
        static final AtomicInteger created = new AtomicInteger();
        static final AtomicInteger closed = new AtomicInteger();

        public PoolRecordingCache(final int capacity, final long evictDelay) {
            created.incrementAndGet();
        }

        @Override
        public Object get(final String defaultCacheKey, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return null;
        }

        @Override
        public boolean put(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return false;
        }

        @Override
        public boolean put(final String defaultCacheKey, final Object result, final long liveTime, final long maxIdleTime, final Object daoProxy,
                final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return false;
        }

        @Override
        public void update(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
        }

        @Override
        public void close() {
            closed.incrementAndGet();
        }
    }

    @Cache(impl = PoolRecordingCache.class)
    interface CachedPooledEntityDao extends ReadOnlyCrudDao<PooledEntity, Long, CachedPooledEntityDao> {
    }

    public static final class PoolRacingCache extends PoolRecordingCache {
        private static final CyclicBarrier BOTH_CONSTRUCTED = new CyclicBarrier(2);
        private volatile boolean released;

        public PoolRacingCache(final int capacity, final long evictDelay) throws Exception {
            super(capacity, evictDelay);
            BOTH_CONSTRUCTED.await(15, TimeUnit.SECONDS);
        }

        @Override
        public Object get(final String defaultCacheKey, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return released ? "closed" : "active";
        }

        @Override
        public void close() {
            released = true;
            super.close();
        }
    }

    @Cache(impl = PoolRacingCache.class)
    interface PoolConcurrentDao extends ReadOnlyCrudDao<PooledEntity, Long, PoolConcurrentDao> {
        @CacheResult(enabled = true)
        default String findStatus() {
            return "cache miss";
        }
    }

    public interface PooledJoinUserDao extends UncheckedCrudDao<JoinEntityHelperIntegrationTest.JoinUser, Long, PooledJoinUserDao>,
            UncheckedCrudJoinEntityHelper<JoinEntityHelperIntegrationTest.JoinUser, Long, PooledJoinUserDao> {
    }

    @Nested
    class PoolBoundTests {
        @Test
        void concurrentCreationPublishesOneProxyAndClosesOnlyTheDiscardedCache() throws Exception {
            withIsolatedDaoPool(2, () -> {
                final DataSource source = mock(DataSource.class);
                final int createdBefore = PoolRecordingCache.created.get();
                final int closedBefore = PoolRecordingCache.closed.get();
                try (var executor = Executors.newFixedThreadPool(2)) {
                    final var first = executor.submit(() -> createPoolDao(PoolConcurrentDao.class, source));
                    final var second = executor.submit(() -> createPoolDao(PoolConcurrentDao.class, source));
                    final PoolConcurrentDao dao = first.get(30, TimeUnit.SECONDS);

                    assertSame(dao, second.get(30, TimeUnit.SECONDS));
                    assertSame(dao, createPoolDao(PoolConcurrentDao.class, source));
                    assertEquals(List.of(dao), pooledDaos());
                    assertEquals(createdBefore + 2, PoolRecordingCache.created.get());
                    assertEquals(closedBefore + 1, PoolRecordingCache.closed.get());
                    assertEquals("active", dao.findStatus());
                }
            });
        }

        @Test
        void diagnosticFailureCannotPreventProxyCreation() throws Exception {
            withIsolatedDaoPool(2, () -> {
                final DataSource source = mock(DataSource.class);
                final AtomicInteger failures = new AtomicInteger();

                withLoggerFailingOn(PooledEntityDao.class, "Creating Dao proxy", failures,
                        () -> assertSame(source, createPoolDao(PooledEntityDao.class, source).dataSource()));

                assertEquals(1, failures.get());
                assertSame(pooledDaos().getFirst(), createPoolDao(PooledEntityDao.class, source));
            });
        }

        @Test
        void emptyTargetTableName_isLoggedAsTheDefaultTableByEveryCreationMessage() throws Exception {
            withIsolatedDaoPool(2, () -> {
                final AtomicInteger logged = new AtomicInteger();

                FailingLogAppender.withAppender(PooledEntityDao.class, "targetTableName=null", logged, () -> {
                }, () -> {
                    final PooledEntityDao dao = DaoImpl.createDao(PooledEntityDao.class, "", mock(DataSource.class), PSC, null, null, null);
                    assertEquals("pooled_entity", dao.targetTableName());
                });

                assertEquals(2, logged.get(), "both \"Creating Dao proxy\" and \"Created Dao proxy\" name the default table the same way");
            });
        }

        @Test
        void poolIsBoundedAndKeepsRecentlyUsedProxies() throws Exception {
            withIsolatedDaoPool(2, () -> {
                final DataSource ds1 = mock(DataSource.class);
                final DataSource ds2 = mock(DataSource.class);
                final PooledEntityDao dao1 = createPoolDao(PooledEntityDao.class, ds1);
                final PooledEntityDao dao2 = createPoolDao(PooledEntityDao.class, ds2);

                assertSame(dao1, createPoolDao(PooledEntityDao.class, ds1));

                final List<PooledEntityDao> created = new ArrayList<>();

                for (int i = 0; i < 10; i++) {
                    created.add(createPoolDao(PooledEntityDao.class, mock(DataSource.class)));
                    assertTrue(pooledDaos().size() <= 2, "pool size: " + pooledDaos().size());
                }

                assertFalse(pooledDaos().contains(dao2));
                final PooledEntityDao recreated = createPoolDao(PooledEntityDao.class, ds2);
                assertNotSame(dao2, recreated);
                assertSame(recreated, createPoolDao(PooledEntityDao.class, ds2));
                assertSame(ds2, dao2.dataSource());
                assertSame(PooledEntity.class, dao2.targetEntityClass());
                assertEquals("pooled_entity", dao2.targetTableName());
                assertTrue(created.stream().allMatch(dao -> dao.targetEntityClass() == PooledEntity.class));
            });
        }

        @Test
        void dialectFactoryReusesEqualConfigurationsAndPreservesExplicitDslIdentity() throws Exception {
            withIsolatedDaoPool(10, () -> {
                final DataSource ds = mock(DataSource.class);
                final SqlDialect dialect = PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("H2", "2.5")).build();
                final PooledEntityDao custom = JdbcUtil.createDao(PooledEntityDao.class, ds, dialect);
                assertSame(custom, JdbcUtil.createDao(PooledEntityDao.class, ds, dialect.toBuilder().build()));
                assertNotSame(custom,
                        JdbcUtil.createDao(PooledEntityDao.class, ds, dialect.toBuilder().productInfo(SqlDialect.ProductInfo.of("H2", "2")).build()));

                for (final Dsl dsl : List.of(PSC, Dsl.PAC, Dsl.PLC, Dsl.PSB)) {
                    final PooledEntityDao fromOptions = JdbcUtil.createDao(PooledEntityDao.class, ds, JdbcUtil.DaoCreationOptions.builder().dsl(dsl).build());
                    assertSame(fromOptions, JdbcUtil.createDao(PooledEntityDao.class, ds, dsl.sqlDialect()));
                }
                assertSame(JdbcUtil.createDao(PooledEntityDao.class, ds), JdbcUtil.createDao(PooledEntityDao.class, ds, PSC.sqlDialect()));

                final Dsl explicit = Dsl.forDialect(dialect);
                final JdbcUtil.DaoCreationOptions options = JdbcUtil.DaoCreationOptions.builder().dsl(explicit).build();
                final PooledEntityDao fromOptions = JdbcUtil.createDao(PooledEntityDao.class, ds, options);
                assertSame(fromOptions, JdbcUtil.createDao(PooledEntityDao.class, ds, options));
                assertNotSame(custom, fromOptions);
                assertNotSame(fromOptions,
                        JdbcUtil.createDao(PooledEntityDao.class, ds, JdbcUtil.DaoCreationOptions.builder().dsl(Dsl.forDialect(dialect)).build()));
                assertEquals(8, pooledDaos().size());
            });
        }

        @Test
        void parameterHandlerIdentityDoesNotRunApplicationEqualityUnderThePoolLock() throws Exception {
            withIsolatedDaoPool(4, () -> {
                final DataSource ds = mock(DataSource.class);
                final Object queue = staticField(DaoImpl.class, "daoPoolQueue");
                final AtomicInteger namedParameters = new AtomicInteger();
                class Renderer implements java.util.function.BiConsumer<StringBuilder, String> {
                    private final int group;

                    Renderer(final int group) {
                        this.group = group;
                    }

                    @Override
                    public void accept(final StringBuilder sql, final String name) {
                        namedParameters.incrementAndGet();
                        sql.append(':').append(name);
                    }

                    @Override
                    public boolean equals(final Object other) {
                        assertFalse(Thread.holdsLock(queue), "Publisher called application code after allocating a cache");
                        return other instanceof final Renderer renderer && group == renderer.group;
                    }

                    @Override
                    public int hashCode() {
                        assertFalse(Thread.holdsLock(queue));
                        return 937;
                    }
                }

                final SqlDialect first = PSC.sqlDialect().toBuilder().namedParameterHandler(new Renderer(1)).build();
                final SqlDialect second = first.toBuilder().namedParameterHandler(new Renderer(2)).build();
                final SqlDialect equal = first.toBuilder().namedParameterHandler(new Renderer(1)).build();
                final CachedPooledEntityDao dao = JdbcUtil.createDao(CachedPooledEntityDao.class, ds, first);
                assertTrue(namedParameters.get() > 0, "The DAO's named SQL still uses the supplied renderer");
                assertSame(dao, JdbcUtil.createDao(CachedPooledEntityDao.class, ds, first.toBuilder().build()));
                assertNotSame(dao, JdbcUtil.createDao(CachedPooledEntityDao.class, ds, second));
                assertEquals(first, equal);
                assertNotSame(dao, JdbcUtil.createDao(CachedPooledEntityDao.class, ds, equal));
                assertEquals(3, pooledDaos().size());
            });
        }

        @Test
        void evictedProxyIsNoLongerResolvedForJoins() throws Exception {
            withIsolatedDaoPool(1, () -> {
                final DataSource ds = mock(DataSource.class);
                final PooledEntityDao dao = createPoolDao(PooledEntityDao.class, ds);
                final PooledEntityDao fallback = createPoolDao(PooledEntityDao.class, mock(DataSource.class));

                assertFalse(pooledDaos().contains(dao));
                assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(PooledEntity.class, ds, fallback));

                final DataSource ds2 = mock(DataSource.class);
                final PooledEntityDao dao2 = createPoolDao(PooledEntityDao.class, ds2);
                assertSame(dao2, DaoImpl.getApplicableDaoForJoinEntity(PooledEntity.class, ds2, fallback));
                assertTrue(joinEntityDaoPool().containsValue(dao2));

                createPoolDao(PooledEntityDao.class, mock(DataSource.class));

                assertFalse(joinEntityDaoPool().containsValue(dao2));
                assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(PooledEntity.class, ds2, fallback));
            });
        }

        @Test
        void cacheCreatedForAnEvictedProxyIsClosedOnlyOnceTheProxyIsUnreachable() throws Exception {
            withIsolatedDaoPool(1, () -> {
                final int closedBefore = PoolRecordingCache.closed.get();
                final int createdBefore = PoolRecordingCache.created.get();
                CachedPooledEntityDao dao = createPoolDao(CachedPooledEntityDao.class, mock(DataSource.class));
                assertEquals(createdBefore + 1, PoolRecordingCache.created.get());

                createPoolDao(PooledEntityDao.class, mock(DataSource.class));
                assertFalse(pooledDaos().contains(dao));

                for (int i = 0; i < 3; i++) {
                    System.gc();
                    Thread.sleep(50);
                }

                assertEquals(closedBefore, PoolRecordingCache.closed.get());
                assertSame(PooledEntity.class, dao.targetEntityClass());

                dao = null; // NOSONAR

                for (int i = 0; i < 200 && PoolRecordingCache.closed.get() == closedBefore; i++) {
                    System.gc();
                    Thread.sleep(50);
                }

                assertEquals(closedBefore + 1, PoolRecordingCache.closed.get(), "the cache created for an unreachable evicted proxy must be closed");
            });
        }

        @Test
        void cacheOfAPooledProxyIsNotClosed() throws Exception {
            withIsolatedDaoPool(4, () -> {
                final int closedBefore = PoolRecordingCache.closed.get();
                createPoolDao(CachedPooledEntityDao.class, mock(DataSource.class));

                for (int i = 0; i < 3; i++) {
                    System.gc();
                    Thread.sleep(50);
                }

                assertEquals(closedBefore, PoolRecordingCache.closed.get());
            });
        }

        @Test
        void evictedJoinDaoKeepsWorkingAndSharesClassValueJoinMetadata() throws Exception {
            withIsolatedDaoPool(2, () -> {
                final PooledJoinUserDao dao1 = JdbcUtil.createDao(PooledJoinUserDao.class, h2PoolDataSource());
                final PooledJoinUserDao dao2 = JdbcUtil.createDao(PooledJoinUserDao.class, h2PoolDataSource());
                final Map<String, JoinInfo> initialJoinInfo = JoinInfo.getEntityJoinInfo(dao1.targetDaoInterface(), dao1.targetEntityClass(),
                        dao1.targetTableName());

                assertFalse(initialJoinInfo.isEmpty());

                JdbcUtil.createDao(PooledEntityDao.class, mock(DataSource.class));
                assertFalse(pooledDaos().contains(dao1));

                JdbcUtil.createDao(PooledEntityDao.class, mock(DataSource.class));
                assertFalse(pooledDaos().contains(dao2));

                assertSame(initialJoinInfo, JoinInfo.getEntityJoinInfo(dao1.targetDaoInterface(), dao1.targetEntityClass(), dao1.targetTableName()));
                assertEquals(dao2.targetTableName(), dao1.targetTableName());
            });
        }

        @Test
        void failingCapacityWarningCannotStrandAProxy() throws Exception {
            withIsolatedDaoPool(1, () -> {
                final PooledJoinUserDao first = JdbcUtil.createDao(PooledJoinUserDao.class, h2PoolDataSource());
                final DataSource second = mock(DataSource.class);
                final AtomicInteger failures = new AtomicInteger();

                withLoggerFailingOn("DAO proxy pool reached", failures, () -> createPoolDao(PooledEntityDao.class, second));

                assertEquals(1, failures.get());
                assertFalse(pooledDaos().contains(first));
                assertSame(second, ((PooledEntityDao) pooledDaos().getFirst()).dataSource());
                final PooledEntityDao third = createPoolDao(PooledEntityDao.class, mock(DataSource.class));
                assertEquals(List.of(third), pooledDaos());
            });
        }

        @SuppressWarnings("rawtypes")
        private <T extends DaoBase> T createPoolDao(final Class<T> daoInterface, final DataSource ds) {
            return DaoImpl.createDao(daoInterface, null, ds, PSC, null, null, null);
        }

        @SuppressWarnings({ "rawtypes", "unchecked" })
        private void withIsolatedDaoPool(final int capacity, final Throwables.Runnable<Exception> body) throws Exception {
            final Map pool = (Map) staticField(DaoImpl.class, "daoPool");
            final ArrayDeque queue = (ArrayDeque) staticField(DaoImpl.class, "daoPoolQueue");
            final Map saved;
            final List savedQueue;
            final int previousCapacity;
            final Field warned = DaoImpl.class.getDeclaredField("daoPoolCapacityWarned");
            warned.setAccessible(true);
            final boolean previousWarned;

            synchronized (queue) {
                previousWarned = warned.getBoolean(null);
                warned.setBoolean(null, false);
                saved = new LinkedHashMap(pool);
                savedQueue = new ArrayList(queue);
                pool.clear();
                queue.clear();
                previousCapacity = DaoImpl.setDaoPoolCapacity(capacity);
            }

            try {
                body.run();
            } finally {
                synchronized (queue) {
                    pool.clear();
                    queue.clear();
                    pool.putAll(saved);
                    queue.addAll(savedQueue);
                    DaoImpl.setDaoPoolCapacity(previousCapacity);
                    warned.setBoolean(null, previousWarned);
                }
            }
        }

        private List<Object> pooledDaos() throws Exception {
            final List<Object> daos = new ArrayList<>();

            for (final Object pooledDao : ((Map<?, ?>) staticField(DaoImpl.class, "daoPool")).values()) {
                final Field daoField = pooledDao.getClass().getDeclaredField("dao");
                daoField.setAccessible(true);
                daos.add(daoField.get(pooledDao));
            }

            return daos;
        }

        private Map<?, ?> joinEntityDaoPool() throws Exception {
            return (Map<?, ?>) staticField(DaoImpl.class, "joinEntityDaoPool");
        }

        private Object staticField(final Class<?> cls, final String name) throws Exception {
            final Field field = cls.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(null);
        }

        private DataSource h2PoolDataSource() {
            final JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:dao_pool_bound_" + System.nanoTime());
            return ds;
        }
    }

    // ---- Thread-local SQL & perf log settings restore ----

    private static final long ANNO_PERF_THRESHOLD = 7;
    private static final int ANNO_PERF_LENGTH = 123;
    private static final int ANNO_SQL_LOG_LENGTH = 321;

    @PerfLog(sqlPerfLogThresholdMillis = ANNO_PERF_THRESHOLD, maxSqlLogLength = ANNO_PERF_LENGTH, daoMethodPerfLogThresholdMillis = 0)
    @SqlLogEnabled(value = true, maxSqlLogLength = ANNO_SQL_LOG_LENGTH)
    public interface FailingLoggerDao extends UncheckedCrudDao<TlsRec, Long, FailingLoggerDao> {
        @Query("SELECT count(*) FROM tls_missing")
        int countMissing();
    }

    @PerfLog(sqlPerfLogThresholdMillis = ANNO_PERF_THRESHOLD, maxSqlLogLength = ANNO_PERF_LENGTH)
    @SqlLogEnabled(value = true, maxSqlLogLength = ANNO_SQL_LOG_LENGTH)
    public interface LogSettingsDao extends UncheckedCrudDao<TlsRec, Long, LogSettingsDao> {
        default void fail(final RuntimeException failure) {
            throw failure;
        }

        default com.landawn.abacus.util.stream.Stream<Integer> trackedStream(final AtomicBoolean closed) {
            return com.landawn.abacus.util.stream.Stream.of(Integer.valueOf(1)).onClose(() -> closed.set(true));
        }

        @Query("SELECT count(*) FROM tls_rec")
        int countSupports();

        @Query("SELECT count(*) FROM tls_missing")
        int countMissingSupports();

        @Transactional(propagation = Propagation.REQUIRED)
        @Query("SELECT count(*) FROM tls_rec")
        int countRequired();

        @Transactional(propagation = Propagation.REQUIRED)
        @Query("SELECT count(*) FROM tls_missing")
        int countMissingRequired();

        @Transactional(propagation = Propagation.MANDATORY)
        @Query("SELECT count(*) FROM tls_rec")
        int countMandatory();

        @Transactional(propagation = Propagation.MANDATORY)
        @Query("SELECT count(*) FROM tls_missing")
        int countMissingMandatory();

        @Transactional(propagation = Propagation.REQUIRES_NEW)
        @Query("SELECT count(*) FROM tls_rec")
        int countRequiresNew();

        @Transactional(propagation = Propagation.REQUIRES_NEW)
        @Query("SELECT count(*) FROM tls_missing")
        int countMissingRequiresNew();

        @Transactional(propagation = Propagation.NOT_SUPPORTED)
        @Query("SELECT count(*) FROM tls_rec")
        int countNotSupported();

        @Transactional(propagation = Propagation.NOT_SUPPORTED)
        @Query("SELECT count(*) FROM tls_missing")
        int countMissingNotSupported();

        default int sqlLogLengthDuringCall() {
            return JdbcUtil.sqlLogConfig().maxSqlLogLength;
        }

        default long perfThresholdDuringCall() {
            return JdbcUtil.getSqlPerfLogThresholdMillis();
        }
    }

    @Table("tls_rec")
    public static class TlsRec {
        @Id
        private Long id;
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

    @Nested
    @Tag("integration")
    class ThreadLogSettingsRestoreTests {
        private JdbcDataSource dataSource;
        private Connection keeper;
        private LogSettingsDao dao;

        private boolean priorSqlLogEnabled;
        private int priorMaxSqlLogLength;
        private long priorPerfThreshold;
        private int priorMaxPerfSqlLogLength;

        @BeforeEach
        void createDatabase() throws SQLException {
            dataSource = new JdbcDataSource();
            dataSource.setURL("jdbc:h2:mem:dao_impl_thread_log_settings_" + System.nanoTime());
            keeper = dataSource.getConnection();
            JdbcUtil.executeUpdate(keeper, "CREATE TABLE tls_rec(id BIGINT PRIMARY KEY, name VARCHAR(40))");
            dao = JdbcUtil.createDao(LogSettingsDao.class, dataSource);

            priorSqlLogEnabled = JdbcUtil.isSqlLogEnabled();
            priorMaxSqlLogLength = JdbcUtil.sqlLogConfig().maxSqlLogLength;
            priorPerfThreshold = JdbcUtil.getSqlPerfLogThresholdMillis();
            priorMaxPerfSqlLogLength = JdbcUtil.sqlPerfLogConfig().maxSqlLogLength;
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            JdbcUtil.setSqlLogEnabled(priorSqlLogEnabled, priorMaxSqlLogLength);
            JdbcUtil.setSqlPerfLogThresholdMillis(priorPerfThreshold, priorMaxPerfSqlLogLength);

            if (keeper != null) {
                keeper.close();
            }
        }

        private Map<String, IntSupplier> counts() {
            final Map<String, IntSupplier> counts = new LinkedHashMap<>();
            counts.put("Supports", dao::countSupports);
            counts.put("Required", dao::countRequired);
            counts.put("Mandatory", dao::countMandatory);
            counts.put("RequiresNew", dao::countRequiresNew);
            counts.put("NotSupported", dao::countNotSupported);
            return counts;
        }

        private Map<String, IntSupplier> missingCounts() {
            final Map<String, IntSupplier> counts = new LinkedHashMap<>();
            counts.put("Supports", dao::countMissingSupports);
            counts.put("Required", dao::countMissingRequired);
            counts.put("Mandatory", dao::countMissingMandatory);
            counts.put("RequiresNew", dao::countMissingRequiresNew);
            counts.put("NotSupported", dao::countMissingNotSupported);
            return counts;
        }

        private void assertSqlLogRestored(final String label) {
            assertEquals(priorSqlLogEnabled, JdbcUtil.isSqlLogEnabled(), label);
            assertEquals(priorMaxSqlLogLength, JdbcUtil.sqlLogConfig().maxSqlLogLength, label);
        }

        private void assertPerfLogRestored(final String label) {
            assertEquals(priorPerfThreshold, JdbcUtil.getSqlPerfLogThresholdMillis(), label);
            assertEquals(priorMaxPerfSqlLogLength, JdbcUtil.sqlPerfLogConfig().maxSqlLogLength, label);
        }

        private <T> T inPropagation(final String propagation, final Supplier<T> action) {
            final SqlTransaction outer = propagation.equals("Mandatory") ? JdbcUtil.beginTransaction(dataSource) : null;

            try {
                return action.get();
            } finally {
                if (outer != null) {
                    outer.rollbackIfNotCommitted();
                }
            }
        }

        @Test
        void failingSetup_restoresTheAlreadyAppliedSqlLogSetting() {
            final IllegalStateException setterFailure = new IllegalStateException("perf setter failure");

            try (MockedStatic<JdbcUtil> jdbcUtil = mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
                jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(ANNO_PERF_THRESHOLD, ANNO_PERF_LENGTH), true)).thenThrow(setterFailure);
                JdbcUtil.setSqlPerfLogThresholdMillis(priorPerfThreshold, priorMaxPerfSqlLogLength);

                for (final Map.Entry<String, IntSupplier> e : counts().entrySet()) {
                    final String label = e.getKey();
                    final IllegalStateException thrown = inPropagation(label, () -> assertThrows(IllegalStateException.class, e.getValue()::getAsInt, label));

                    assertSame(setterFailure, thrown, label);
                    assertSqlLogRestored(label);
                    assertPerfLogRestored(label);
                }
            }
        }

        @Test
        void failingPerfLogRestore_stillRestoresTheSqlLogSettingAndKeepsTheMethodFailurePrimary() {
            final AtomicBoolean armed = new AtomicBoolean();

            try (MockedStatic<JdbcUtil> jdbcUtil = mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
                jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorPerfThreshold, priorMaxPerfSqlLogLength), true)).thenAnswer(inv -> {
                    if (armed.get()) {
                        throw new IllegalStateException("perf restore failure");
                    }

                    return inv.callRealMethod();
                });

                for (final String label : counts().keySet()) {
                    armed.set(true);
                    final IllegalStateException thrown = inPropagation(label,
                            () -> assertThrows(IllegalStateException.class, counts().get(label)::getAsInt, label));
                    armed.set(false);

                    assertEquals("perf restore failure", thrown.getMessage(), label);
                    assertSqlLogRestored(label);
                    JdbcUtil.setSqlPerfLogThresholdMillis(priorPerfThreshold, priorMaxPerfSqlLogLength);

                    armed.set(true);
                    final UncheckedSQLException failure = inPropagation(label,
                            () -> assertThrows(UncheckedSQLException.class, missingCounts().get(label)::getAsInt, label));
                    armed.set(false);

                    assertEquals(1, failure.getSuppressed().length, label);
                    assertEquals("perf restore failure", failure.getSuppressed()[0].getMessage(), label);
                    assertSqlLogRestored(label);
                    JdbcUtil.setSqlPerfLogThresholdMillis(priorPerfThreshold, priorMaxPerfSqlLogLength);
                }
            }
        }

        @Test
        void failedSettingsRestoreClosesUndeliveredStreams() {
            final AtomicBoolean closed = new AtomicBoolean();
            final IllegalStateException failure = new IllegalStateException("sql log restore failure");
            try (MockedStatic<JdbcUtil> jdbcUtil = mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
                jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorSqlLogEnabled, priorMaxSqlLogLength), true)).thenThrow(failure);
                assertSame(failure, assertThrows(IllegalStateException.class, () -> dao.trackedStream(closed)));
                assertTrue(closed.get());
            }
        }

        @Test
        void failingSqlLogRestore_stillRestoresThePerfLogSetting() {
            final AtomicBoolean armed = new AtomicBoolean();

            try (MockedStatic<JdbcUtil> jdbcUtil = mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
                jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorSqlLogEnabled, priorMaxSqlLogLength), true)).thenAnswer(inv -> {
                    if (armed.get()) {
                        throw new IllegalStateException("sql log restore failure");
                    }

                    return inv.callRealMethod();
                });

                for (final String label : counts().keySet()) {
                    armed.set(true);
                    final IllegalStateException thrown = inPropagation(label,
                            () -> assertThrows(IllegalStateException.class, counts().get(label)::getAsInt, label));
                    armed.set(false);

                    assertEquals("sql log restore failure", thrown.getMessage(), label);
                    assertPerfLogRestored(label);
                    JdbcUtil.setSqlLogEnabled(priorSqlLogEnabled, priorMaxSqlLogLength);
                }
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void reusedInvocationFailureDuringLogRestoreDoesNotFormASuppressionCycle(final boolean reuseOnFirstRestore) {
            final IllegalStateException methodFailure = new IllegalStateException("method");
            final IllegalStateException other = new IllegalStateException("other restore");
            try (MockedStatic<JdbcUtil> jdbcUtil = mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
                jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorPerfThreshold, priorMaxPerfSqlLogLength), true)).thenAnswer(inv -> {
                    inv.callRealMethod();
                    throw reuseOnFirstRestore ? methodFailure : other;
                });
                jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorSqlLogEnabled, priorMaxSqlLogLength), true)).thenAnswer(inv -> {
                    inv.callRealMethod();
                    throw reuseOnFirstRestore ? other : methodFailure;
                });

                assertSame(methodFailure, assertThrows(IllegalStateException.class, () -> dao.fail(methodFailure)));
                assertEquals(1, methodFailure.getSuppressed().length);
                assertSame(other, methodFailure.getSuppressed()[0]);
                assertEquals(0, other.getSuppressed().length);
                assertSqlLogRestored("reused failure");
                assertPerfLogRestored("reused failure");
            }
        }

        @Test
        void settingsApplyDuringTheCallAndAreRestoredAfterIt() {
            for (final String label : counts().keySet()) {
                assertEquals(0, inPropagation(label, () -> counts().get(label).getAsInt()), label);
                assertSqlLogRestored(label);
                assertPerfLogRestored(label);
            }

            assertEquals(ANNO_SQL_LOG_LENGTH, dao.sqlLogLengthDuringCall());
            assertEquals(ANNO_PERF_THRESHOLD, dao.perfThresholdDuringCall());
            assertSqlLogRestored("default method");
            assertPerfLogRestored("default method");
        }

        @Test
        void secondRestoreFailingWithAnUndeclaredInterruptedException_reSetsTheInterruptFlag() {
            final AtomicBoolean armed = new AtomicBoolean();
            final InterruptedException interrupted = new InterruptedException("sql log restore interrupted");

            try (MockedStatic<JdbcUtil> jdbcUtil = mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
                jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorPerfThreshold, priorMaxPerfSqlLogLength), true)).thenAnswer(inv -> {
                    inv.callRealMethod();

                    if (armed.get()) {
                        throw new IllegalStateException("perf restore failure");
                    }

                    return null;
                });
                jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorSqlLogEnabled, priorMaxSqlLogLength), true)).thenAnswer(inv -> {
                    inv.callRealMethod();

                    if (armed.get()) {
                        throw interrupted;
                    }

                    return null;
                });

                for (final String label : counts().keySet()) {
                    final boolean[] flag = new boolean[1];
                    final IllegalStateException thrown = inPropagation(label, () -> {
                        armed.set(true);

                        try {
                            return assertThrows(IllegalStateException.class, counts().get(label)::getAsInt, label);
                        } finally {
                            armed.set(false);
                            flag[0] = Thread.interrupted();
                        }
                    });

                    assertEquals("perf restore failure", thrown.getMessage(), label);
                    assertEquals(1, thrown.getSuppressed().length, label);
                    assertSame(interrupted, thrown.getSuppressed()[0], label);
                    assertTrue(flag[0], label + ": the interrupt flag must be re-set for the suppressed InterruptedException");
                    assertSqlLogRestored(label);
                    assertPerfLogRestored(label);

                    final UncheckedSQLException failure = inPropagation(label, () -> {
                        armed.set(true);

                        try {
                            return assertThrows(UncheckedSQLException.class, missingCounts().get(label)::getAsInt, label);
                        } finally {
                            armed.set(false);
                            flag[0] = Thread.interrupted();
                        }
                    });

                    assertEquals(1, failure.getSuppressed().length, label);
                    assertEquals("perf restore failure", failure.getSuppressed()[0].getMessage(), label);
                    assertTrue(flag[0], label + ": the interrupt flag must be re-set for the suppressed InterruptedException");
                    assertSqlLogRestored(label);
                    assertPerfLogRestored(label);
                }
            } finally {
                Thread.interrupted();
            }
        }

        @Test
        void restoreFailingWithAnUndeclaredInterruptedException_propagatesFromASuccessfulCallWithoutSettingTheFlag() {
            final AtomicBoolean armed = new AtomicBoolean();
            final InterruptedException interrupted = new InterruptedException("sql log restore interrupted");

            try (MockedStatic<JdbcUtil> jdbcUtil = mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
                jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorSqlLogEnabled, priorMaxSqlLogLength), true)).thenAnswer(inv -> {
                    inv.callRealMethod();

                    if (armed.get()) {
                        throw interrupted;
                    }

                    return null;
                });

                armed.set(true);
                final Throwable thrown = assertThrows(Throwable.class, dao::countSupports);
                final boolean flagAfterSuccess = Thread.interrupted();
                final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, dao::countMissingSupports);
                final boolean flagAfterFailure = Thread.interrupted();
                armed.set(false);

                assertSame(interrupted, thrown instanceof java.lang.reflect.UndeclaredThrowableException ? thrown.getCause() : thrown);
                assertEquals(false, flagAfterSuccess);

                assertSame(interrupted, failure.getSuppressed()[0]);
                assertTrue(flagAfterFailure);
                assertSqlLogRestored("interrupted restore");
                assertPerfLogRestored("interrupted restore");
            } finally {
                Thread.interrupted();
            }
        }

        @Test
        void virtualMachineErrorFromARestore_propagatesWithTheMethodFailureSuppressedAfterBothRestores() {
            final Throwable[] perfRestoreFailure = new Throwable[1];
            final Throwable[] sqlLogRestoreFailure = new Throwable[1];
            final StackOverflowError perfError = new StackOverflowError("perf restore overflow");
            final StackOverflowError sqlLogError = new StackOverflowError("sql log restore overflow");

            try (MockedStatic<JdbcUtil> jdbcUtil = mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
                jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorPerfThreshold, priorMaxPerfSqlLogLength), true)).thenAnswer(inv -> {
                    inv.callRealMethod();

                    if (perfRestoreFailure[0] != null) {
                        throw perfRestoreFailure[0];
                    }

                    return null;
                });
                jdbcUtil.when(() -> JdbcUtil.setSqlLogConfig(new SqlLogConfig(priorSqlLogEnabled, priorMaxSqlLogLength), true)).thenAnswer(inv -> {
                    inv.callRealMethod();

                    if (sqlLogRestoreFailure[0] != null) {
                        throw sqlLogRestoreFailure[0];
                    }

                    return null;
                });

                for (final String label : counts().keySet()) {
                    perfRestoreFailure[0] = perfError;
                    StackOverflowError thrown = inPropagation(label, () -> assertThrows(StackOverflowError.class, missingCounts().get(label)::getAsInt, label));
                    perfRestoreFailure[0] = null;

                    assertSame(perfError, thrown, label);
                    assertTrue(Arrays.stream(thrown.getSuppressed()).anyMatch(UncheckedSQLException.class::isInstance),
                            label + ": the method's failure must be suppressed on the error");
                    assertSqlLogRestored(label);
                    assertPerfLogRestored(label);

                    sqlLogRestoreFailure[0] = sqlLogError;
                    thrown = inPropagation(label, () -> assertThrows(StackOverflowError.class, missingCounts().get(label)::getAsInt, label));
                    sqlLogRestoreFailure[0] = null;

                    assertSame(sqlLogError, thrown, label);
                    assertTrue(Arrays.stream(thrown.getSuppressed()).anyMatch(UncheckedSQLException.class::isInstance),
                            label + ": the method's failure must be suppressed on the error");
                    assertSqlLogRestored(label);
                    assertPerfLogRestored(label);
                }

                final IllegalStateException perfFailure = new IllegalStateException("perf restore failure");
                final StackOverflowError lateError = new StackOverflowError("late sql log restore overflow");

                perfRestoreFailure[0] = perfFailure;
                sqlLogRestoreFailure[0] = lateError;
                final StackOverflowError thrown = assertThrows(StackOverflowError.class, dao::countSupports);
                perfRestoreFailure[0] = null;
                sqlLogRestoreFailure[0] = null;

                assertSame(lateError, thrown);
                assertEquals(1, thrown.getSuppressed().length);
                assertSame(perfFailure, thrown.getSuppressed()[0]);
                assertSqlLogRestored("late error");
                assertPerfLogRestored("late error");
            }
        }

        @Test
        void virtualMachineErrorFromThePerfLog_propagatesWithTheMethodFailureSuppressedAndSettingsRestored() {
            final Throwable[] loggerFailure = new Throwable[1];
            final Logger failingLogger = mock(Logger.class);
            when(failingLogger.isInfoEnabled()).thenAnswer(inv -> {
                if (loggerFailure[0] != null) {
                    throw loggerFailure[0];
                }

                return false;
            });

            final FailingLoggerDao loggerDao;

            try (MockedStatic<LoggerFactory> loggerFactory = mockStatic(LoggerFactory.class, Mockito.CALLS_REAL_METHODS)) {
                loggerFactory.when(() -> LoggerFactory.getLogger(FailingLoggerDao.class)).thenReturn(failingLogger);
                loggerDao = JdbcUtil.createDao(FailingLoggerDao.class, dataSource);
            }

            try {
                final StackOverflowError logError = new StackOverflowError("perf log overflow");
                loggerFailure[0] = logError;
                final StackOverflowError thrown = assertThrows(StackOverflowError.class, loggerDao::countMissing);

                assertSame(logError, thrown);
                assertEquals(1, thrown.getSuppressed().length);
                assertTrue(thrown.getSuppressed()[0] instanceof UncheckedSQLException);
                assertSqlLogRestored("perf log error");
                assertPerfLogRestored("perf log error");

                final InterruptedException interrupted = new InterruptedException("perf log interrupted");
                loggerFailure[0] = interrupted;
                final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, loggerDao::countMissing);
                final boolean flag = Thread.interrupted();

                assertEquals(1, failure.getSuppressed().length);
                assertSame(interrupted, failure.getSuppressed()[0]);
                assertTrue(flag);
                assertSqlLogRestored("perf log interrupted");
                assertPerfLogRestored("perf log interrupted");
            } finally {
                loggerFailure[0] = null;
                Thread.interrupted();
            }
        }
    }

    // ---- Wrap-up failures (handlers, cache refresh, ID restore, live result cleanup) ----

    @SuppressWarnings("unchecked")
    static <E extends Throwable> RuntimeException sneakyThrow(final Throwable e) throws E {
        throw (E) e;
    }

    public static final class WrapUpPlan {
        Throwable methodFailure;
        Throwable firstAfterFailure;
        Throwable lastAfterFailure;
    }

    @Handler(qualifier = "FIRST", filter = { "outer", "inner" })
    @Handler(qualifier = "LAST", filter = { "outer", "inner" })
    public interface WrapUpHandlerDao extends UncheckedCrudDao<WuRow, Long, WrapUpHandlerDao> {
        WrapUpPlanHandler FIRST = new WrapUpPlanHandler(true);
        WrapUpPlanHandler LAST = new WrapUpPlanHandler(false);

        default String outer(final WrapUpPlan plan) {
            return inner(plan);
        }

        default String inner(final WrapUpPlan plan) {
            if (plan.methodFailure != null) {
                throw sneakyThrow(plan.methodFailure);
            }

            return "ok";
        }
    }

    public static final class WrapUpPlanHandler implements Jdbc.Handler<WrapUpHandlerDao> {
        private final boolean first;

        WrapUpPlanHandler(final boolean first) {
            this.first = first;
        }

        @Override
        public void afterInvoke(final Object result, final WrapUpHandlerDao proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            final WrapUpPlan plan = (WrapUpPlan) args[0];
            final Throwable failure = first ? plan.firstAfterFailure : plan.lastAfterFailure;

            if (signature._1.getName().equals("inner") && failure != null) {
                throw sneakyThrow(failure);
            }
        }
    }

    @CacheResult(enabled = true)
    public interface WrapUpRefreshDao extends UncheckedNonUpdateCrudDao<WuRow, Long, WrapUpRefreshDao> {
        @Query("SELECT COUNT(*) FROM wu_row")
        int countRows();

        @RefreshCache
        default PreparedQuery insertAndOpenQuery(final Runnable cleanup) throws SQLException {
            prepareQuery("INSERT INTO wu_row (id, name) VALUES (1, 'first')").update();
            return prepareQuery("SELECT 1").onClose(cleanup);
        }

        @RefreshCache
        @Query("INSERT INTO wu_row (id, name) VALUES (:id, :name)")
        int insertRaw(@Bind("id") long id, @Bind("name") String name);

        @RefreshCache
        default PreparedQuery openAndRefresh(final Runnable cleanup) throws SQLException {
            return prepareQuery("SELECT 1").onClose(cleanup);
        }

        default Object getIterator() {
            return List.of(1).iterator();
        }

        default java.util.Optional<java.util.Iterator<Integer>> getWrappedIterator() {
            return java.util.Optional.of(List.of(1).iterator());
        }

        default InputStream getBytes() {
            return new ByteArrayInputStream(new byte[] { 42 });
        }

        default u.Optional<java.util.Optional<StringReader>> getText() {
            return u.Optional.of(java.util.Optional.of(new StringReader("x")));
        }

        default u.Nullable<Object> getHandle(final String kind) {
            return u.Nullable.of(switch (kind) {
                case "connection" -> mock(Connection.class);
                case "statement" -> mock(Statement.class);
                case "cursor" -> mock(ResultSet.class);
                case "blob" -> mock(java.sql.Blob.class);
                case "clob" -> mock(java.sql.Clob.class);
                case "array" -> mock(java.sql.Array.class);
                case "xml" -> mock(java.sql.SQLXML.class);
                case "ref" -> mock(java.sql.Ref.class);
                default -> throw new AssertionError(kind);
            });
        }

        @Transactional
        default u.Nullable<PreparedQuery> inTransaction(final Runnable cleanup) throws SQLException {
            return u.Nullable.of(prepareQuery("SELECT 1").onClose(cleanup));
        }

        @RefreshCache
        default u.Optional<PreparedQuery> openWrappedQuery(final Runnable cleanup) throws SQLException {
            return u.Optional.of(prepareQuery("SELECT 1").onClose(cleanup));
        }

        @Transactional
        default Object insertAndStream(final Runnable cleanup) {
            insertRaw(1L, "rolled back");
            return java.util.stream.Stream.of(1).onClose(cleanup);
        }
    }

    public interface WrapUpCachedQueryDao extends UncheckedNonUpdateCrudDao<WuRow, Long, WrapUpCachedQueryDao> {
        @CacheResult(enabled = true)
        default PreparedQuery getQuery() throws SQLException {
            return prepareQuery("SELECT 1");
        }
    }

    public interface WrapUpTransactionalQueryDao extends UncheckedNonUpdateCrudDao<WuRow, Long, WrapUpTransactionalQueryDao> {
        @Transactional
        default PreparedQuery openQuery() throws SQLException {
            return prepareQuery("SELECT 1");
        }
    }

    public interface WrapUpMandatoryQueryDao extends UncheckedCrudDao<WuRow, Long, WrapUpMandatoryQueryDao> {
        @Transactional(propagation = Propagation.MANDATORY, isolationLevel = IsolationLevel.SERIALIZABLE)
        default PreparedQuery query(final Runnable cleanup) throws SQLException {
            return prepareQuery("SELECT 1").onClose(cleanup);
        }

        @SqlLogEnabled(false)
        @Transactional(propagation = Propagation.MANDATORY, isolationLevel = IsolationLevel.SERIALIZABLE)
        default PreparedQuery loggedQuery(final Runnable cleanup) throws SQLException {
            return prepareQuery("SELECT 1").onClose(cleanup);
        }
    }

    static final class FailingUpdateCache implements Jdbc.DaoCache {
        private final Map<String, Object> store = new ConcurrentHashMap<>();
        volatile Throwable updateFailure;

        @Override
        public Object get(final String defaultCacheKey, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return store.get(defaultCacheKey);
        }

        @Override
        public boolean put(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            store.put(defaultCacheKey, result);
            return true;
        }

        @Override
        public boolean put(final String defaultCacheKey, final Object result, final long liveTime, final long maxIdleTime, final Object daoProxy,
                final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            return put(defaultCacheKey, result, daoProxy, args, methodSignature);
        }

        @Override
        public void update(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            if (updateFailure != null) {
                throw sneakyThrow(updateFailure);
            }

            store.clear();
        }
    }

    @Table("wu_row")
    public static class WuRow {
        @Id
        private Long id;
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

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @Tag("integration")
    class WrapUpFailureTests {
        private final JdbcDataSource dataSource = new JdbcDataSource();
        private Connection keeper;

        @BeforeAll
        void createDatabase() throws SQLException {
            dataSource.setURL("jdbc:h2:mem:dao_impl_wrap_up_failure_" + System.nanoTime());
            keeper = dataSource.getConnection();

            try (Statement statement = keeper.createStatement()) {
                statement.execute("CREATE TABLE wu_row (id BIGINT PRIMARY KEY, name VARCHAR(64))");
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

        @BeforeEach
        void clearBefore() throws SQLException {
            clearInterruptFlagAndRows();
        }

        @AfterEach
        void clearAfter() throws SQLException {
            clearInterruptFlagAndRows();
        }

        private void clearInterruptFlagAndRows() throws SQLException {
            Thread.interrupted();

            try (Statement statement = keeper.createStatement()) {
                statement.execute("DELETE FROM wu_row");
            }
        }

        private String invoke(final WrapUpHandlerDao dao, final boolean nested, final WrapUpPlan plan) {
            return nested ? dao.outer(plan) : dao.inner(plan);
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void afterInvokeVirtualMachineError_propagatesOverTheMethodFailure(final boolean nested) {
            final WrapUpHandlerDao dao = JdbcUtil.createDao(WrapUpHandlerDao.class, dataSource);
            final WrapUpPlan plan = new WrapUpPlan();
            plan.methodFailure = new IllegalStateException("method failed");
            plan.lastAfterFailure = new StackOverflowError("afterInvoke failed");

            final StackOverflowError thrown = assertThrows(StackOverflowError.class, () -> invoke(dao, nested, plan));

            assertSame(plan.lastAfterFailure, thrown);
            assertArrayEquals(new Throwable[] { plan.methodFailure }, thrown.getSuppressed());
            assertEquals(0, plan.methodFailure.getSuppressed().length);
            assertFalse(Thread.currentThread().isInterrupted());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void laterAfterInvokeVirtualMachineError_propagatesOverAnEarlierAfterInvokeFailure(final boolean nested) {
            final WrapUpHandlerDao dao = JdbcUtil.createDao(WrapUpHandlerDao.class, dataSource);
            final WrapUpPlan plan = new WrapUpPlan();
            plan.lastAfterFailure = new IllegalStateException("last afterInvoke failed");
            plan.firstAfterFailure = new StackOverflowError("first afterInvoke failed");

            final StackOverflowError thrown = assertThrows(StackOverflowError.class, () -> invoke(dao, nested, plan));

            assertSame(plan.firstAfterFailure, thrown);
            assertArrayEquals(new Throwable[] { plan.lastAfterFailure }, thrown.getSuppressed());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void afterInvokeInterruptedException_isSuppressedAndReassertsTheInterrupt(final boolean nested) {
            final WrapUpHandlerDao dao = JdbcUtil.createDao(WrapUpHandlerDao.class, dataSource);
            final WrapUpPlan plan = new WrapUpPlan();
            plan.methodFailure = new IllegalStateException("method failed");
            plan.lastAfterFailure = new InterruptedException("afterInvoke interrupted");

            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> invoke(dao, nested, plan));

            assertSame(plan.methodFailure, thrown);
            assertArrayEquals(new Throwable[] { plan.lastAfterFailure }, thrown.getSuppressed());
            assertTrue(Thread.interrupted(), "the interrupt request of the suppressed InterruptedException is re-asserted");
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void ordinaryAfterInvokeFailure_staysSuppressedOnTheMethodFailure(final boolean nested) {
            final WrapUpHandlerDao dao = JdbcUtil.createDao(WrapUpHandlerDao.class, dataSource);
            final WrapUpPlan plan = new WrapUpPlan();
            plan.methodFailure = new IllegalStateException("method failed");
            plan.lastAfterFailure = new IllegalArgumentException("afterInvoke failed");

            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> invoke(dao, nested, plan));

            assertSame(plan.methodFailure, thrown);
            assertArrayEquals(new Throwable[] { plan.lastAfterFailure }, thrown.getSuppressed());
            assertFalse(Thread.currentThread().isInterrupted());
        }

        @Test
        void cacheUpdateVirtualMachineError_propagatesOverTheWriteFailure() {
            final FailingUpdateCache cache = new FailingUpdateCache();
            final WrapUpRefreshDao dao = JdbcUtil.createDao(WrapUpRefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
            assertEquals(1, dao.insertRaw(1L, "first"));

            final StackOverflowError updateFailure = new StackOverflowError("cache update failed");
            cache.updateFailure = updateFailure;

            final StackOverflowError thrown = assertThrows(StackOverflowError.class, () -> dao.insertRaw(1L, "duplicate"));

            assertSame(updateFailure, thrown);
            assertEquals(1, thrown.getSuppressed().length);
            assertTrue(thrown.getSuppressed()[0] instanceof UncheckedSQLException, String.valueOf(thrown.getSuppressed()[0]));
            assertFalse(Arrays.asList(thrown.getSuppressed()[0].getSuppressed()).contains(updateFailure));
        }

        @Test
        void cacheUpdateInterruptedException_isSuppressedAndReassertsTheInterrupt() {
            final FailingUpdateCache cache = new FailingUpdateCache();
            final WrapUpRefreshDao dao = JdbcUtil.createDao(WrapUpRefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
            assertEquals(1, dao.insertRaw(1L, "first"));

            final InterruptedException updateFailure = new InterruptedException("cache update interrupted");
            cache.updateFailure = updateFailure;

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> dao.insertRaw(1L, "duplicate"));

            assertTrue(Arrays.asList(thrown.getSuppressed()).contains(updateFailure), Arrays.toString(thrown.getSuppressed()));
            assertTrue(Thread.interrupted(), "the interrupt request of the suppressed InterruptedException is re-asserted");
        }

        @Test
        void cacheUpdateFailureAfterASuccessfulWrite_propagates() {
            final FailingUpdateCache cache = new FailingUpdateCache();
            final WrapUpRefreshDao dao = JdbcUtil.createDao(WrapUpRefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
            final IllegalStateException updateFailure = new IllegalStateException("cache update failed");
            cache.updateFailure = updateFailure;

            assertSame(updateFailure, assertThrows(IllegalStateException.class, () -> dao.insertRaw(2L, "second")));
            assertFalse(Thread.currentThread().isInterrupted());
        }

        @Test
        void failedRefreshClosesTheQueryThatTheCallerCannotReceive() {
            final FailingUpdateCache cache = new FailingUpdateCache();
            final WrapUpRefreshDao dao = JdbcUtil.createDao(WrapUpRefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
            cache.updateFailure = new IllegalStateException("cache update failed");
            final IllegalStateException closeFailure = new IllegalStateException("query close failed");

            assertSame(cache.updateFailure, assertThrows(IllegalStateException.class, () -> dao.openAndRefresh(() -> {
                throw closeFailure;
            })));
            assertArrayEquals(new Throwable[] { closeFailure }, cache.updateFailure.getSuppressed());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void failedImmediateRefreshStillRegistersTheAfterCommitInvalidation(final boolean localScope) throws SQLException {
            final FailingUpdateCache cache = new FailingUpdateCache();
            final Jdbc.DaoCache shared = localScope ? Jdbc.DaoCache.createByMap() : cache;
            final WrapUpRefreshDao dao = JdbcUtil.createDao(WrapUpRefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(shared).build());

            try (JdbcUtil.DaoCacheScope ignored = localScope ? JdbcUtil.openDaoCacheScope(cache) : null) {
                assertEquals(0, dao.countRows());
                assertEquals(1, cache.store.size());
                final AtomicInteger closed = new AtomicInteger();

                try (SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource)) {
                    cache.updateFailure = new IllegalStateException("cache temporarily unavailable");
                    assertSame(cache.updateFailure, assertThrows(IllegalStateException.class, () -> dao.insertAndOpenQuery(closed::incrementAndGet)));
                    assertEquals(1, closed.get());
                    cache.updateFailure = null;
                    transaction.commit();
                }

                assertEquals(1, dao.countRows(), "the committed row must invalidate the cached count");
            }
        }

        @Test
        void neitherCacheStoresAnErasedSingleUseResult() {
            final FailingUpdateCache cache = new FailingUpdateCache();
            final WrapUpRefreshDao dao = JdbcUtil.createDao(WrapUpRefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());

            assertNotSame(dao.getIterator(), dao.getIterator());
            assertNotSame(dao.getWrappedIterator().get(), dao.getWrappedIterator().get());
            assertTrue(cache.store.isEmpty());
            try (JdbcUtil.DaoCacheScope ignored = JdbcUtil.openDaoCacheScope(cache)) {
                assertNotSame(dao.getIterator(), dao.getIterator());
                assertNotSame(dao.getWrappedIterator().get(), dao.getWrappedIterator().get());
                assertTrue(cache.store.isEmpty());
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void bothCachesLeaveEachCallerAFreshInput(final boolean local) throws IOException {
            final FailingUpdateCache cache = new FailingUpdateCache();
            final WrapUpRefreshDao dao = JdbcUtil.createDao(WrapUpRefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());

            try (JdbcUtil.DaoCacheScope ignored = local ? JdbcUtil.openDaoCacheScope(cache) : null) {
                for (int call = 0; call < 2; call++) {
                    try (InputStream bytes = dao.getBytes();
                         StringReader reader = dao.getText().get().get()) {
                        assertEquals(42, bytes.read());
                        assertEquals('x', reader.read());
                    }
                }
                assertTrue(cache.store.isEmpty());
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "connection", "statement", "cursor", "blob", "clob", "array", "xml", "ref" })
        void neitherCacheSharesAJdbcHandle(final String kind) {
            final FailingUpdateCache cache = new FailingUpdateCache();
            final WrapUpRefreshDao dao = JdbcUtil.createDao(WrapUpRefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());

            assertNotSame(dao.getHandle(kind).get(), dao.getHandle(kind).get());
            try (JdbcUtil.DaoCacheScope ignored = JdbcUtil.openDaoCacheScope(cache)) {
                assertNotSame(dao.getHandle(kind).get(), dao.getHandle(kind).get());
            }
            assertTrue(cache.store.isEmpty());
        }

        @Test
        void holderCannotHideAnUndeliveredLiveResult() {
            final FailingUpdateCache cache = new FailingUpdateCache();
            final WrapUpRefreshDao dao = JdbcUtil.createDao(WrapUpRefreshDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
            final AtomicInteger closed = new AtomicInteger();

            assertThrows(UnsupportedOperationException.class, () -> dao.inTransaction(closed::incrementAndGet));
            assertEquals(1, closed.get());

            cache.updateFailure = new IllegalStateException("cache update failed");
            assertSame(cache.updateFailure, assertThrows(IllegalStateException.class, () -> dao.openWrappedQuery(closed::incrementAndGet)));
            assertEquals(2, closed.get());
        }

        @Test
        void transactionRejectsAndClosesAnErasedLazyResultBeforeCommit() throws SQLException {
            final WrapUpRefreshDao dao = JdbcUtil.createDao(WrapUpRefreshDao.class, dataSource,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            final AtomicInteger closed = new AtomicInteger();

            assertThrows(UnsupportedOperationException.class, () -> dao.insertAndStream(closed::incrementAndGet));
            assertEquals(1, closed.get());
            try (Statement statement = keeper.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT * FROM wu_row")) {
                assertFalse(rows.next());
            }
        }

        @Test
        void aPreparedQueryCannotBeCachedOrLeaveAnInvocationOwnedTransaction() {
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(WrapUpCachedQueryDao.class, dataSource));
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(WrapUpTransactionalQueryDao.class, dataSource));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void failedNestedCommitClosesAnUndeliveredMandatoryQuery(final boolean logged) throws SQLException {
            final DataSource source = spy(dataSource);
            final WrapUpMandatoryQueryDao dao = JdbcUtil.createDao(WrapUpMandatoryQueryDao.class, source);
            final SQLException restoreFailure = new SQLException("driver rejects restoring isolation");
            final IllegalStateException closeFailure = new IllegalStateException("query close failed");
            final AtomicInteger closed = new AtomicInteger();
            final Runnable onClose = () -> {
                closed.incrementAndGet();
                throw closeFailure;
            };

            try (Connection connection = spy(dataSource.getConnection())) {
                doReturn(connection).when(source).getConnection();
                doThrow(restoreFailure).doNothing().when(connection).setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);

                try (SqlTransaction ignored = JdbcUtil.beginTransaction(source)) {
                    final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> {
                        if (logged) {
                            dao.loggedQuery(onClose);
                        } else {
                            dao.query(onClose);
                        }
                    });

                    assertSame(restoreFailure, thrown.getCause());
                    assertEquals(1, closed.get());
                    assertTrue(Arrays.asList(thrown.getSuppressed()).contains(closeFailure));
                }
            }
        }

        @Test
        void generatedIdRestoreVirtualMachineError_propagatesOverTheInsertFailure() throws Exception {
            final Method restoreGeneratedIds = restoreGeneratedIdsMethod();
            final SQLException insertFailure = new SQLException("insert failed");
            final StackOverflowError restoreFailure = new StackOverflowError("ID setter failed");

            final InvocationTargetException e = assertThrows(InvocationTargetException.class, () -> restoreGeneratedIds.invoke(null, (Runnable) () -> {
                throw restoreFailure;
            }, insertFailure));

            assertSame(restoreFailure, e.getCause());
            assertArrayEquals(new Throwable[] { insertFailure }, restoreFailure.getSuppressed());
            assertEquals(0, insertFailure.getSuppressed().length);
        }

        @Test
        void generatedIdRestoreVirtualMachineError_staysSuppressedOnAVirtualMachineError() throws Exception {
            final OutOfMemoryError insertFailure = new OutOfMemoryError("insert failed");
            final StackOverflowError restoreFailure = new StackOverflowError("ID setter failed");

            restoreGeneratedIdsMethod().invoke(null, (Runnable) () -> {
                throw restoreFailure;
            }, insertFailure);

            assertArrayEquals(new Throwable[] { restoreFailure }, insertFailure.getSuppressed());
        }

        @Test
        void generatedIdRestoreInterruptedException_isSuppressedAndReassertsTheInterrupt() throws Exception {
            final Method restoreGeneratedIds = restoreGeneratedIdsMethod();
            final SQLException insertFailure = new SQLException("insert failed");
            final InterruptedException restoreFailure = new InterruptedException("ID setter interrupted");

            restoreGeneratedIds.invoke(null, (Runnable) () -> {
                throw sneakyThrow(restoreFailure);
            }, insertFailure);

            assertArrayEquals(new Throwable[] { restoreFailure }, insertFailure.getSuppressed());
            assertTrue(Thread.interrupted(), "the interrupt request of the suppressed InterruptedException is re-asserted");

            final SQLException sameFailure = new SQLException("insert failed");

            restoreGeneratedIds.invoke(null, (Runnable) () -> {
                throw sneakyThrow(sameFailure);
            }, sameFailure);

            assertEquals(0, sameFailure.getSuppressed().length);
        }

        private Method restoreGeneratedIdsMethod() throws NoSuchMethodException {
            final Method method = DaoImpl.class.getDeclaredMethod("restoreGeneratedIds", Runnable.class, Throwable.class);
            method.setAccessible(true);
            return method;
        }
    }

    // -------------------------------------------------------------------------
    // Argument validation, perf-log failure handling, and generic-array resolution
    // -------------------------------------------------------------------------

    @Nested
    @Tag("integration")
    class ValidationAndPerfLogTests {

        private static final String INSERT_SQL = "INSERT INTO a1_rec(name, score) VALUES(:name, :score)";

        private JdbcDataSource dataSource;
        private Connection keeper;
        private RecDao dao;

        @BeforeEach
        void createDatabase() throws SQLException {
            dataSource = new JdbcDataSource();
            dataSource.setURL("jdbc:h2:mem:dao_impl_validation_" + System.nanoTime());
            keeper = dataSource.getConnection();
            JdbcUtil.executeUpdate(keeper,
                    "CREATE TABLE a1_rec(id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, name VARCHAR(40), score INT, extra INT)");
            JdbcUtil.executeUpdate(keeper, "CREATE TABLE a1_id_only(id BIGINT PRIMARY KEY)");
            JdbcUtil.executeUpdate(keeper, "CREATE TABLE a1_pair(a INT, b INT, name VARCHAR(40), PRIMARY KEY(a, b))");
            dao = JdbcUtil.createDao(RecDao.class, dataSource);
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            if (keeper != null) {
                keeper.close();
            }
        }

        private long rowCount() throws SQLException {
            return JdbcUtil.prepareQuery(keeper, "SELECT count(*) FROM a1_rec").queryForLong().orElse(0);
        }

        private static Rec rec(final String name, final int score) {
            final Rec rec = new Rec();
            rec.setName(name);
            rec.setScore(score);
            return rec;
        }

        @Test
        void insertOrSaveWithPropNames_unknownName_rejectedBeforeAnySqlAlsoForEmptyEntities() throws SQLException {
            final PlainRecDao plainDao = JdbcUtil.createDao(PlainRecDao.class, dataSource);
            final UncheckedRecDao uncheckedDao = JdbcUtil.createDao(UncheckedRecDao.class, dataSource);
            final String expectedMessage = "No property found with name: nope in class: " + Rec.class.getCanonicalName();

            for (final List<String> props : List.of(List.of("name", "nope"), List.of("extra"), List.of("nope", "name"))) {
                for (final List<Rec> entities : List.of(List.<Rec> of(), List.of(rec("a", 1)), List.of(rec("a", 1), rec("b", 2)))) {
                    final String label = props + " x " + entities.size();
                    final List<Executable> calls = List.of(() -> dao.batchInsert(entities, props), () -> dao.batchInsert(entities, props, 1),
                            () -> dao.batchSave(entities, props), () -> dao.batchSave(entities, props, 1), () -> plainDao.batchSave(entities, props),
                            () -> plainDao.batchSave(entities, props, 1), () -> uncheckedDao.batchInsert(entities, props),
                            () -> uncheckedDao.batchInsert(entities, props, 1), () -> uncheckedDao.batchSave(entities, props),
                            () -> uncheckedDao.batchSave(entities, props, 1));

                    for (final Executable call : calls) {
                        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call, label);

                        if (props.contains("nope")) {
                            assertEquals(expectedMessage, e.getMessage(), label);
                        }
                    }
                }

                final Rec single = rec("single", 3);
                assertThrows(IllegalArgumentException.class, () -> dao.insert(single, props), props::toString);
                assertThrows(IllegalArgumentException.class, () -> dao.save(single, props), props::toString);
                assertThrows(IllegalArgumentException.class, () -> plainDao.save(single, props), props::toString);
                assertThrows(IllegalArgumentException.class, () -> uncheckedDao.insert(single, props), props::toString);
                assertThrows(IllegalArgumentException.class, () -> uncheckedDao.save(single, props), props::toString);
                assertEquals(null, single.getId());
            }

            assertEquals(0, rowCount());
        }

        @Test
        void insertOrSaveWithPropNames_knownNamesInAnySpellingTheBindingResolves_stillWork() throws SQLException {
            assertTrue(dao.insert(rec("a", 1), List.of("NAME", "score")) > 0);
            dao.batchSave(List.of(rec("b", 2), rec("c", 3)), List.of("name", "Score"), 1);
            assertEquals(2, dao.batchInsert(List.of(rec("d", 4), rec("e", 5)), List.of("name", "score")).size());
            dao.batchSave(List.of(), List.of("name", "score"));
            assertEquals(List.of(), dao.batchInsert(List.of(), List.of("name", "score")));
            assertEquals(5, rowCount());
        }

        @Test
        void batchSave_nullElement_rejectedBeforeAnyRowIsWritten() throws SQLException {
            final List<Rec> withNull = Arrays.asList(rec("a", 1), rec("b", 2), null);

            assertThrows(IllegalArgumentException.class, () -> dao.batchSave(withNull, List.of("name", "score"), 1));
            assertThrows(IllegalArgumentException.class, () -> dao.batchSave(INSERT_SQL, withNull, 1));
            assertThrows(IllegalArgumentException.class, () -> dao.batchSave(Arrays.asList((Rec) null), List.of("name", "score"), 1));
            assertThrows(IllegalArgumentException.class, () -> dao.batchSave(INSERT_SQL, Arrays.asList((Rec) null), 1));
            assertEquals(0, rowCount());

            dao.batchSave(List.of(rec("a", 1), rec("b", 2)), List.of("name", "score"), 1);
            dao.batchSave(INSERT_SQL, List.of(rec("c", 3)), 1);
            assertEquals(3, rowCount());
        }

        @Test
        void batchUpdate_nullElement_rejectedBeforeAnyRowIsWrittenAlsoWithoutUpdatableProperties() throws SQLException {
            final Rec first = rec("a", 1);
            dao.insert(first);
            first.setScore(50);

            assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(Arrays.asList(first, null), 1));
            assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(Arrays.asList(first, null)));
            assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(Arrays.asList((Rec) null), 1));
            assertEquals(1, JdbcUtil.prepareQuery(keeper, "SELECT score FROM a1_rec WHERE id = ?").setLong(1, first.getId()).queryForInt().orElseThrow());

            final IdOnlyDao idOnlyDao = JdbcUtil.createDao(IdOnlyDao.class, dataSource);
            final IdOnly idOnly = new IdOnly();
            idOnly.setId(7);
            assertThrows(IllegalArgumentException.class, () -> idOnlyDao.batchUpdate(Arrays.asList(idOnly, null), 1));
            assertThrows(IllegalArgumentException.class, () -> idOnlyDao.batchUpdate(Arrays.asList((IdOnly) null)));
            assertEquals(0, idOnlyDao.batchUpdate(List.of(idOnly)));
            assertEquals(0, idOnlyDao.batchUpdate(List.of()));
            assertEquals(0, idOnlyDao.batchUpdate(null, 1));

            assertEquals(1, dao.batchUpdate(List.of(first), 1));
            assertEquals(0, dao.batchUpdate(List.of(), 1));
            assertEquals(50, JdbcUtil.prepareQuery(keeper, "SELECT score FROM a1_rec WHERE id = ?").setLong(1, first.getId()).queryForInt().orElseThrow());
        }

        @Test
        void batchUpdateWithPropNames_nullElement_rejectedBeforeAnySql() throws SQLException {
            final Rec first = rec("a", 1);
            dao.insert(first);
            first.setScore(50);
            final TrackingDataSource tracking = new TrackingDataSource(dataSource);
            final RecDao trackedDao = JdbcUtil.createDao(RecDao.class, tracking);
            final int connectionsBefore = tracking.connections.get();
            final int statementsBefore = tracking.statements.get();

            assertThrows(IllegalArgumentException.class, () -> trackedDao.batchUpdate(Arrays.asList(first, null), List.of("score"), 1));
            assertThrows(IllegalArgumentException.class, () -> trackedDao.batchUpdate(Arrays.asList(first, null), List.of("score")));
            assertThrows(IllegalArgumentException.class, () -> trackedDao.batchUpdate(Arrays.asList((Rec) null), List.of("score"), 1));
            assertEquals(connectionsBefore, tracking.connections.get(), "no connection obtained");
            assertEquals(statementsBefore, tracking.statements.get(), "no statement prepared");
            assertEquals(1, JdbcUtil.prepareQuery(keeper, "SELECT score FROM a1_rec WHERE id = ?").setLong(1, first.getId()).queryForInt().orElseThrow());

            assertEquals(1, trackedDao.batchUpdate(List.of(first), List.of("score"), 1));
            assertEquals(50, JdbcUtil.prepareQuery(keeper, "SELECT score FROM a1_rec WHERE id = ?").setLong(1, first.getId()).queryForInt().orElseThrow());
            tracking.assertAllClosed();
        }

        @Test
        void batchUpdateWithOnlyRawSetExpressions_nullElement_rejectedBeforeAnySql() throws SQLException {
            final Rec first = rec("a", 1);
            dao.insert(first);
            final TrackingDataSource tracking = new TrackingDataSource(dataSource);
            final RecDao trackedDao = JdbcUtil.createDao(RecDao.class, tracking);
            final UncheckedRecDao uncheckedDao = JdbcUtil.createDao(UncheckedRecDao.class, tracking);
            final List<String> rawOnly = List.of("score = score + 1");
            final int connectionsBefore = tracking.connections.get();
            final int statementsBefore = tracking.statements.get();

            assertThrows(IllegalArgumentException.class, () -> trackedDao.batchUpdate(Arrays.asList(first, null), rawOnly));
            assertThrows(IllegalArgumentException.class, () -> trackedDao.batchUpdate(Arrays.asList(first, null), rawOnly, 1));
            assertThrows(IllegalArgumentException.class, () -> trackedDao.batchUpdate(Arrays.asList((Rec) null), rawOnly, 10));
            assertThrows(IllegalArgumentException.class, () -> uncheckedDao.batchUpdate(Arrays.asList(null, first), rawOnly));
            assertEquals(connectionsBefore, tracking.connections.get(), "no connection obtained");
            assertEquals(statementsBefore, tracking.statements.get(), "no statement prepared");
            assertEquals(1, JdbcUtil.prepareQuery(keeper, "SELECT score FROM a1_rec WHERE id = ?").setLong(1, first.getId()).queryForInt().orElseThrow());

            assertEquals(1, trackedDao.batchUpdate(List.of(first), rawOnly));
            assertEquals(2, JdbcUtil.prepareQuery(keeper, "SELECT score FROM a1_rec WHERE id = ?").setLong(1, first.getId()).queryForInt().orElseThrow());
            tracking.assertAllClosed();
        }

        @Test
        void batchDelete_nullElement_rejectedBeforeAnySql() throws SQLException {
            final Rec a = rec("a", 1);
            final Rec b = rec("b", 2);
            dao.batchInsert(List.of(a, b));
            JdbcUtil.executeUpdate(keeper, "INSERT INTO a1_pair(a, b, name) VALUES(1, 1, 'x'), (1, 2, 'y')");
            final KeyPair pair = new KeyPair();
            pair.setA(1);
            pair.setB(1);

            final TrackingDataSource tracking = new TrackingDataSource(dataSource);
            final RecDao trackedDao = JdbcUtil.createDao(RecDao.class, tracking);
            final UncheckedRecDao uncheckedDao = JdbcUtil.createDao(UncheckedRecDao.class, tracking);
            final PairDao pairDao = JdbcUtil.createDao(PairDao.class, tracking);
            final int connectionsBefore = tracking.connections.get();
            final int statementsBefore = tracking.statements.get();

            final List<Executable> calls = List.of(() -> trackedDao.batchDelete(Arrays.asList(a, b, null), 1),
                    () -> trackedDao.batchDelete(Arrays.asList(a, null)), () -> trackedDao.batchDelete(Arrays.asList(null, a), 5),
                    () -> trackedDao.batchDelete(Arrays.asList((Rec) null), 1), () -> trackedDao.batchDelete(Arrays.asList((Rec) null)),
                    () -> uncheckedDao.batchDelete(Arrays.asList(a, null), 1), () -> uncheckedDao.batchDelete(Arrays.asList((Rec) null)),
                    () -> pairDao.batchDelete(Arrays.asList(pair, null), 1), () -> pairDao.batchDelete(Arrays.asList((KeyPair) null)),
                    () -> pairDao.batchDeleteByIds(Arrays.asList(EntityId.of("a", 1, "b", 1), EntityId.of("a", 1, "b", 2), null), 1),
                    () -> pairDao.batchDeleteByIds(Arrays.asList(EntityId.of("a", 1, "b", 1), null)),
                    () -> pairDao.batchDeleteByIds(Arrays.asList((EntityId) null), 1), () -> pairDao.batchDeleteByIds(Arrays.asList((EntityId) null)));

            for (int i = 0; i < calls.size(); i++) {
                assertThrows(IllegalArgumentException.class, calls.get(i), "call " + i);
            }

            assertEquals(connectionsBefore, tracking.connections.get(), "no connection obtained");
            assertEquals(statementsBefore, tracking.statements.get(), "no statement prepared");
            assertEquals(2, rowCount());
            assertEquals(2, JdbcUtil.prepareQuery(keeper, "SELECT count(*) FROM a1_pair").queryForInt().orElseThrow());

            assertEquals(0, trackedDao.batchDeleteByIds(Arrays.asList((Long) null), 1));
            assertEquals(1, trackedDao.batchDeleteByIds(Arrays.asList(a.getId(), null), 1));
            assertEquals(1, rowCount());

            assertEquals(1, trackedDao.batchDelete(List.of(b), 1));
            assertEquals(2, pairDao.batchDeleteByIds(List.of(EntityId.of("a", 1, "b", 1), EntityId.of("a", 1, "b", 2)), 1));
            assertEquals(0, rowCount());
            assertEquals(0, JdbcUtil.prepareQuery(keeper, "SELECT count(*) FROM a1_pair").queryForInt().orElseThrow());
            tracking.assertAllClosed();
        }

        @Test
        void updateMapById_nullOrBlankKey_rejected() throws SQLException {
            final Rec first = rec("a", 1);
            dao.insert(first);
            final Map<String, Object> nullKey = new HashMap<>();
            nullKey.put(null, 5);

            assertThrows(IllegalArgumentException.class, () -> dao.update(nullKey, first.getId()));
            assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of(" ", 5), first.getId()));
            assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of("", 5), first.getId()));
            assertEquals(1, dao.update(Map.of("score", 5), first.getId()));
        }

        @Test
        void singleParameterNamedQuery_staticSqlWithoutExactlyOneNonSystemParameter_failsDaoCreation() {
            UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(TwoParamSingleDao.class, dataSource));
            assertTrue(
                    e.getMessage().contains("collectionAsSingleParameter without @Bind requires exactly one non-system named SQL parameter, but found: [a, b]"),
                    e.getMessage());

            e = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NowNotInjectedSingleDao.class, dataSource));
            assertTrue(e.getMessage().contains("but found: [now, name]"), e.getMessage());
        }

        @Test
        void singleParameterNamedQuery_fragmentsWithoutExactlyOneNonSystemParameter_failCallAndCloseTheQuery() throws SQLException {
            dao.batchInsert(List.of(rec("a", 1), rec("b", 2)));
            final TrackingDataSource tracking = new TrackingDataSource(dataSource);
            final FragmentSingleDao fragmentDao = JdbcUtil.createDao(FragmentSingleDao.class, tracking);

            assertEquals(List.of("a"), fragmentDao.findNames("name = :n", "a"));
            assertEquals(List.of("b"), fragmentDao.findNames("name = :n OR :n IS NULL", "b"), "a repeated parameter counts once");
            assertEquals(List.of("a"), fragmentDao.findNamesAt("name = :n AND :now IS NOT NULL", "a"), "an injected system-time parameter is skipped");
            tracking.assertAllClosed();
            final int connectionsBefore = tracking.connections.get();
            final int statementsBefore = tracking.statements.get();

            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> fragmentDao.findNames("1 = 1", "a"));
            assertTrue(e.getMessage().contains("collectionAsSingleParameter without @Bind requires exactly one non-system named SQL parameter, but found: []"),
                    e.getMessage());
            tracking.assertAllClosed();

            e = assertThrows(IllegalArgumentException.class, () -> fragmentDao.findNames("name = :x OR name = :y", "a"));
            assertTrue(e.getMessage().contains("but found: [x, y]"), e.getMessage());
            tracking.assertAllClosed();

            e = assertThrows(IllegalArgumentException.class, () -> fragmentDao.findNamesAt(":now IS NOT NULL", "a"));
            assertTrue(e.getMessage().contains("but found: []"), e.getMessage());
            tracking.assertAllClosed();
            assertEquals(statementsBefore, tracking.statements.get(), "no statement prepared");
            assertEquals(connectionsBefore, tracking.connections.get(), "no connection obtained");
        }

        @Test
        void resolveBoundTypeDeeply_genericArray_matchesTheJdkTypeAndIsUsableByTypeOf() throws Exception {
            final TypeVariable<?> t = GenericArrayBase.class.getTypeParameters()[0];
            final Type mapOfLong = ReferenceTypes.class.getMethod("mapOfLong").getGenericReturnType();
            final Map<TypeVariable<?>, Type> bindings = Map.of(t, mapOfLong);

            final Type declared = GenericArrayBase.class.getMethod("getArrays", String.class).getGenericReturnType();
            final Type resolved = DaoImpl.resolveBoundTypeDeeply(declared, bindings);
            final Type jdk = ReferenceTypes.class.getMethod("listOfMapArrays").getGenericReturnType();

            assertEquals("java.util.List<java.util.Map<java.lang.String, java.lang.Long>[]>", jdk.getTypeName());
            assertEquals(jdk.getTypeName(), resolved.getTypeName());
            assertEquals(jdk.toString(), resolved.toString());

            final Type resolvedArray = ((ParameterizedType) resolved).getActualTypeArguments()[0];
            final Type jdkArray = ((ParameterizedType) jdk).getActualTypeArguments()[0];
            assertTrue(resolvedArray instanceof GenericArrayType);
            assertEquals(mapOfLong, ((GenericArrayType) resolvedArray).getGenericComponentType());
            assertEquals(jdkArray, resolvedArray);
            assertEquals(resolvedArray, jdkArray);
            assertEquals(jdkArray.hashCode(), resolvedArray.hashCode());
            assertEquals(jdk, resolved);
            assertEquals(resolved, jdk);
            assertEquals(jdk.hashCode(), resolved.hashCode());

            final Type boundToClass = DaoImpl.resolveBoundTypeDeeply(GenericArrayBase.class.getMethod("getRaw").getGenericReturnType(), Map.of(t, Rec.class));
            assertSame(Rec[].class, boundToClass);

            assertEquals(com.landawn.abacus.type.Type.of(jdk).name(), com.landawn.abacus.type.Type.of(resolved).name());
        }

        @Test
        void jsonCacheCopy_listOfGenericArraysOfABoundParameterizedType_readsTheDeclaredValueType() {
            final ArrayDao arrayDao = JdbcUtil.createDao(ArrayDao.class, dataSource);
            final Map<String, Long> value = new LinkedHashMap<>();
            value.put("a", 1L);
            @SuppressWarnings("unchecked")
            final Map<String, Long>[] array = new Map[] { value };
            final List<Map<String, Long>[]> source = new ArrayList<>(List.<Map<String, Long>[]> of(array));
            ARRAY_SOURCE.put("k", source);
            assertSame(source, arrayDao.getArrays("k"), "the method's own result");
            ARRAY_SOURCE.remove("k");

            final List<Map<String, Long>[]> copy = arrayDao.getArrays("k");
            assertFalse(copy == source, "served from the cache");
            assertEquals(1, copy.size());
            final Object a = copy.get(0)[0].get("a");
            assertEquals(Long.class, a.getClass(), "read as the declared value type, not JSON's default Integer");
            assertEquals(1L, a);
        }

        static final Map<String, Object> ARRAY_SOURCE = new ConcurrentHashMap<>();

        @Test
        void jsonCacheCopy_applicationImmutableContainers_areRebuiltAsDefaultContainers() {
            final ArrayDao arrayDao = JdbcUtil.createDao(ArrayDao.class, dataSource);
            final List<String> anonymous = new AppImmutableBase() {
                @Override
                public String get(final int index) {
                    return "a";
                }

                @Override
                public int size() {
                    return 1;
                }
            };
            final List<List<String>> elementCases = List.of(new AppImmutableList(List.of("x", "y")), new PrivateImmutableList(List.of("x", "y")), anonymous);

            for (final List<String> element : elementCases) {
                final String label = element.getClass().getName();
                final String key = "element " + label;
                final List<Object> source = new ArrayList<>(List.of(element, element));
                ARRAY_SOURCE.put(key, source);
                assertSame(source, arrayDao.getUntypedList(key), label);
                ARRAY_SOURCE.remove(key);

                final List<Object> copy = arrayDao.getUntypedList(key);
                assertEquals(List.of(List.copyOf(element), List.copyOf(element)), copy, label);
                assertEquals(ArrayList.class, copy.get(0).getClass(), label);
            }

            for (final List<String> root : List.of(new PrivateImmutableList(List.of("x")), anonymous)) {
                final String label = root.getClass().getName();
                final String key = "root " + label;
                ARRAY_SOURCE.put(key, root);
                assertSame(root, arrayDao.getStringList(key), label);
                ARRAY_SOURCE.remove(key);

                final List<String> copy = arrayDao.getStringList(key);
                assertEquals(List.copyOf(root), copy, label);
                assertEquals(ArrayList.class, copy.getClass(), label);
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "DAO-QUERY-OPERATION-PERF", "Disabled SQL logging", "Disabled SQL performance logging", "Enabled SQL logging",
                "Set SQL performance logging threshold" })
        void aFailingAppenderCannotMakeACommittedWriteLookUnsuccessful(final String message) throws SQLException {
            final PerfLogDao perfDao = JdbcUtil.createDao(PerfLogDao.class, dataSource);
            final SqlLogConfig original = JdbcUtil.sqlLogConfig();
            final SqlLogConfig originalPerf = JdbcUtil.sqlPerfLogConfig();
            final AtomicInteger failures = new AtomicInteger();

            try {
                JdbcUtil.disableSqlLog();
                JdbcUtil.setSqlPerfLogThresholdMillis(-1);
                final Class<?> logger = message.startsWith("DAO-") ? PerfLogDao.class : JdbcUtil.class;
                FailingLogAppender.withLoggerFailingOn(logger, message, failures, () -> assertEquals(1, perfDao.writeOne()));
                assertEquals(1, failures.get());
                assertEquals(1, rowCount());
                assertFalse(JdbcUtil.isSqlLogEnabled());
                assertEquals(-1, JdbcUtil.getSqlPerfLogThresholdMillis());
            } finally {
                JdbcUtil.setSqlLogEnabled(original.isEnabled, original.maxSqlLogLength);
                JdbcUtil.setSqlPerfLogThresholdMillis(originalPerf.sqlPerfLogThresholdMillis, originalPerf.maxSqlLogLength);
            }
        }

        private PerfLogDao perfDaoWithFailingLogger(final AtomicBoolean armed, final Exception failure) {
            final Logger failingLogger = Mockito.mock(Logger.class);
            Mockito.when(failingLogger.isInfoEnabled()).thenAnswer(inv -> {
                if (armed.get()) {
                    throw failure;
                }

                return false;
            });

            try (MockedStatic<LoggerFactory> loggerFactory = Mockito.mockStatic(LoggerFactory.class, Mockito.CALLS_REAL_METHODS)) {
                loggerFactory.when(() -> LoggerFactory.getLogger(PerfLogDao.class)).thenReturn(failingLogger);
                return JdbcUtil.createDao(PerfLogDao.class, dataSource);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void failingPerfLogPreservesInterruptWhetherDiscardedOrSuppressed(final boolean wrapped) {
            final InterruptedException interrupted = new InterruptedException("logger interrupted");
            final Exception diagnostic = wrapped ? new UncheckedInterruptedException(interrupted) : interrupted;
            final AtomicBoolean armed = new AtomicBoolean();
            final PerfLogDao perfDao = perfDaoWithFailingLogger(armed, diagnostic);
            armed.set(true);

            try {
                assertEquals(0, perfDao.countSupports());
                assertTrue(Thread.interrupted(), "the successful query discarded the logging interruption");

                final UncheckedSQLException primary = assertThrows(UncheckedSQLException.class, perfDao::countMissingSupports);
                assertTrue(Thread.interrupted(), "the failed query suppressed the logging interruption");
                assertArrayEquals(new Throwable[] { diagnostic }, primary.getSuppressed());
            } finally {
                Thread.interrupted();
            }
        }

        @Test
        void failingMethodPerfLog_isSuppressedOnTheMethodFailureAndSettingsAreRestoredInEveryPropagation() throws SQLException {
            final AtomicBoolean armed = new AtomicBoolean();
            final PerfLogDao perfDao = perfDaoWithFailingLogger(armed, new IllegalStateException("logger failure"));

            final boolean priorSqlLogEnabled = JdbcUtil.isSqlLogEnabled();
            final int priorMaxSqlLogLength = JdbcUtil.sqlLogConfig().maxSqlLogLength;
            final long priorPerfThreshold = JdbcUtil.getSqlPerfLogThresholdMillis();
            final int priorMaxPerfSqlLogLength = JdbcUtil.sqlPerfLogConfig().maxSqlLogLength;
            final Runnable assertRestored = () -> {
                assertEquals(priorSqlLogEnabled, JdbcUtil.isSqlLogEnabled());
                assertEquals(priorMaxSqlLogLength, JdbcUtil.sqlLogConfig().maxSqlLogLength);
                assertEquals(priorPerfThreshold, JdbcUtil.getSqlPerfLogThresholdMillis());
                assertEquals(priorMaxPerfSqlLogLength, JdbcUtil.sqlPerfLogConfig().maxSqlLogLength);
            };

            final Map<String, IntSupplier> counts = new LinkedHashMap<>();
            counts.put("Supports", perfDao::countSupports);
            counts.put("Required", perfDao::countRequired);
            counts.put("Mandatory", perfDao::countMandatory);
            counts.put("RequiresNew", perfDao::countRequiresNew);
            counts.put("NotSupported", perfDao::countNotSupported);
            final Map<String, IntSupplier> missingCounts = Map.of("Supports", perfDao::countMissingSupports, "Required", perfDao::countMissingRequired,
                    "Mandatory", perfDao::countMissingMandatory, "RequiresNew", perfDao::countMissingRequiresNew, "NotSupported",
                    perfDao::countMissingNotSupported);

            for (final boolean isArmed : new boolean[] { false, true }) {
                armed.set(isArmed);

                for (final String propagation : counts.keySet()) {
                    final String label = propagation + (isArmed ? " armed" : "");
                    final SqlTransaction outer = propagation.equals("Mandatory") ? JdbcUtil.beginTransaction(dataSource) : null;

                    try {
                        assertEquals(0, counts.get(propagation).getAsInt(), label);
                        assertRestored.run();

                        final UncheckedSQLException e = assertThrows(UncheckedSQLException.class, () -> missingCounts.get(propagation).getAsInt(), label);
                        assertEquals(isArmed ? 1 : 0, e.getSuppressed().length, label);

                        if (isArmed) {
                            assertEquals("logger failure", e.getSuppressed()[0].getMessage(), label);
                        }

                        assertRestored.run();
                    } finally {
                        if (outer != null) {
                            outer.rollbackIfNotCommitted();
                        }
                    }
                }
            }
        }

        @Test
        void failingTransactionCleanup_perfLogFailureIsSuppressedOnTheCleanupFailureAndSettingsAreRestored() throws SQLException {
            final AtomicBoolean armed = new AtomicBoolean();
            final PerfLogDao perfDao = perfDaoWithFailingLogger(armed, new IllegalStateException("logger failure"));

            final boolean priorSqlLogEnabled = JdbcUtil.isSqlLogEnabled();
            final int priorMaxSqlLogLength = JdbcUtil.sqlLogConfig().maxSqlLogLength;
            final long priorPerfThreshold = JdbcUtil.getSqlPerfLogThresholdMillis();
            final int priorMaxPerfSqlLogLength = JdbcUtil.sqlPerfLogConfig().maxSqlLogLength;
            final Map<String, IntSupplier> counts = new LinkedHashMap<>();
            counts.put("Required", perfDao::countRequired);
            counts.put("Mandatory", perfDao::countMandatory);
            counts.put("RequiresNew", perfDao::countRequiresNew);
            final AtomicInteger cleanups = new AtomicInteger();

            try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class, Mockito.CALLS_REAL_METHODS)) {
                jdbcUtil.when(() -> JdbcUtil.rollbackAfterTransactionCommand(ArgumentMatchers.any(SqlTransaction.class), ArgumentMatchers.isNull()))
                        .thenAnswer(inv -> {
                            inv.callRealMethod();
                            cleanups.incrementAndGet();
                            throw new IllegalStateException("cleanup failure");
                        });

                for (final boolean isArmed : new boolean[] { false, true }) {
                    armed.set(isArmed);

                    for (final String propagation : counts.keySet()) {
                        final String label = propagation + (isArmed ? " armed" : "");
                        final SqlTransaction outer = propagation.equals("Mandatory") ? JdbcUtil.beginTransaction(dataSource) : null;
                        final int cleanupsBefore = cleanups.get();

                        try {
                            final IllegalStateException e = assertThrows(IllegalStateException.class, () -> counts.get(propagation).getAsInt(), label);
                            assertEquals("cleanup failure", e.getMessage(), label);
                            assertEquals(cleanupsBefore + 1, cleanups.get(), label);
                            assertEquals(isArmed ? 1 : 0, e.getSuppressed().length, label);

                            if (isArmed) {
                                assertEquals("logger failure", e.getSuppressed()[0].getMessage(), label);
                            }

                            assertEquals(priorSqlLogEnabled, JdbcUtil.isSqlLogEnabled(), label);
                            assertEquals(priorMaxSqlLogLength, JdbcUtil.sqlLogConfig().maxSqlLogLength, label);
                            assertEquals(priorPerfThreshold, JdbcUtil.getSqlPerfLogThresholdMillis(), label);
                            assertEquals(priorMaxPerfSqlLogLength, JdbcUtil.sqlPerfLogConfig().maxSqlLogLength, label);
                        } finally {
                            if (outer != null) {
                                outer.rollbackIfNotCommitted();
                            }
                        }
                    }
                }
            }
        }

        static final class TrackingDataSource implements DataSource {
            final DataSource delegate;
            final AtomicInteger connections = new AtomicInteger();
            final AtomicInteger openConnections = new AtomicInteger();
            final AtomicInteger statements = new AtomicInteger();
            final AtomicInteger openStatements = new AtomicInteger();

            TrackingDataSource(final DataSource delegate) {
                this.delegate = delegate;
            }

            @Override
            public Connection getConnection() throws SQLException {
                final Connection conn = delegate.getConnection();
                connections.incrementAndGet();
                openConnections.incrementAndGet();
                final AtomicBoolean connClosed = new AtomicBoolean();

                final InvocationHandler connHandler = (proxy, method, args) -> {
                    if (method.getName().equals("close") && connClosed.compareAndSet(false, true)) {
                        openConnections.decrementAndGet();
                    }

                    final Object result = invoke(conn, method, args);

                    if (result instanceof final PreparedStatement stmt) {
                        statements.incrementAndGet();
                        openStatements.incrementAndGet();
                        final AtomicBoolean stmtClosed = new AtomicBoolean();
                        final Class<?> stmtInterface = stmt instanceof java.sql.CallableStatement ? java.sql.CallableStatement.class : PreparedStatement.class;

                        return Proxy.newProxyInstance(TrackingDataSource.class.getClassLoader(), new Class<?>[] { stmtInterface }, (p, m, a) -> {
                            if (m.getName().equals("close") && stmtClosed.compareAndSet(false, true)) {
                                openStatements.decrementAndGet();
                            } else if (m.getName().equals("getConnection")) {
                                return proxy;
                            }

                            return invoke(stmt, m, a);
                        });
                    }

                    return result;
                };

                return (Connection) Proxy.newProxyInstance(TrackingDataSource.class.getClassLoader(), new Class<?>[] { Connection.class }, connHandler);
            }

            private static Object invoke(final Object target, final Method method, final Object[] args) throws Throwable {
                try {
                    return method.invoke(target, args);
                } catch (final InvocationTargetException e) {
                    throw e.getCause();
                }
            }

            @Override
            public Connection getConnection(final String username, final String password) throws SQLException {
                throw new SQLException("not supported");
            }

            @Override
            public PrintWriter getLogWriter() throws SQLException {
                return delegate.getLogWriter();
            }

            @Override
            public void setLogWriter(final PrintWriter out) throws SQLException {
                delegate.setLogWriter(out);
            }

            @Override
            public void setLoginTimeout(final int seconds) throws SQLException {
                delegate.setLoginTimeout(seconds);
            }

            @Override
            public int getLoginTimeout() throws SQLException {
                return delegate.getLoginTimeout();
            }

            @Override
            public java.util.logging.Logger getParentLogger() {
                return java.util.logging.Logger.getGlobal();
            }

            @Override
            public <T> T unwrap(final Class<T> iface) throws SQLException {
                throw new SQLException("not a wrapper");
            }

            @Override
            public boolean isWrapperFor(final Class<?> iface) {
                return false;
            }

            void assertAllClosed() {
                assertEquals(0, openStatements.get(), "open statements");
                assertEquals(0, openConnections.get(), "open connections");
            }
        }

        public interface RecDao extends CrudDao<Rec, Long, RecDao> {
        }

        public interface PlainRecDao extends Dao<Rec, PlainRecDao> {
        }

        public interface UncheckedRecDao extends UncheckedCrudDao<Rec, Long, UncheckedRecDao> {
        }

        public interface IdOnlyDao extends CrudDao<IdOnly, Long, IdOnlyDao> {
        }

        public interface PairDao extends CrudDao<KeyPair, EntityId, PairDao> {
        }

        public interface TwoParamSingleDao extends UncheckedCrudDao<Rec, Long, TwoParamSingleDao> {
            @Query(value = "SELECT name FROM a1_rec WHERE name = :a OR name = :b", collectionAsSingleParameter = true)
            List<String> findNames(String name);
        }

        public interface NowNotInjectedSingleDao extends UncheckedCrudDao<Rec, Long, NowNotInjectedSingleDao> {
            @Query(value = "SELECT name FROM a1_rec WHERE :now IS NOT NULL AND name = :name", collectionAsSingleParameter = true)
            List<String> findNames(String name);
        }

        public interface FragmentSingleDao extends UncheckedCrudDao<Rec, Long, FragmentSingleDao> {
            @Query(value = "SELECT name FROM a1_rec WHERE {cond} ORDER BY name", collectionAsSingleParameter = true, fragmentsContainNamedParameters = true)
            List<String> findNames(@SqlFragment("cond") String cond, String name);

            @Query(value = "SELECT name FROM a1_rec WHERE {cond} ORDER BY name", collectionAsSingleParameter = true, fragmentsContainNamedParameters = true, injectCurrentTimeParameters = true)
            List<String> findNamesAt(@SqlFragment("cond") String cond, String name);
        }

        public interface GenericArrayBase<T> {
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @SuppressWarnings("unchecked")
            default List<T[]> getArrays(final String key) {
                return (List<T[]>) ARRAY_SOURCE.get(key);
            }

            default T[] getRaw() {
                return null;
            }
        }

        public interface ReferenceTypes {
            Map<String, Long> mapOfLong();

            List<Map<String, Long>[]> listOfMapArrays();
        }

        public interface ArrayDao extends NonUpdateCrudDao<Rec, Long, ArrayDao>, GenericArrayBase<Map<String, Long>> {
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @SuppressWarnings("unchecked")
            default List<Object> getUntypedList(final String key) {
                return (List<Object>) ARRAY_SOURCE.get(key);
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            @SuppressWarnings("unchecked")
            default List<String> getStringList(final String key) {
                return (List<String>) ARRAY_SOURCE.get(key);
            }
        }

        @PerfLog(sqlPerfLogThresholdMillis = 7, maxSqlLogLength = 123, daoMethodPerfLogThresholdMillis = 0)
        @SqlLogEnabled(value = true, maxSqlLogLength = 321)
        public interface PerfLogDao extends UncheckedCrudDao<Rec, Long, PerfLogDao> {
            @Transactional(propagation = Propagation.REQUIRED)
            @Query("INSERT INTO a1_rec(name, score) VALUES('committed', 7)")
            int writeOne();

            @Query("SELECT count(*) FROM a1_rec")
            int countSupports();

            @Query("SELECT count(*) FROM a1_missing")
            int countMissingSupports();

            @Transactional(propagation = Propagation.REQUIRED)
            @Query("SELECT count(*) FROM a1_rec")
            int countRequired();

            @Transactional(propagation = Propagation.REQUIRED)
            @Query("SELECT count(*) FROM a1_missing")
            int countMissingRequired();

            @Transactional(propagation = Propagation.MANDATORY)
            @Query("SELECT count(*) FROM a1_rec")
            int countMandatory();

            @Transactional(propagation = Propagation.MANDATORY)
            @Query("SELECT count(*) FROM a1_missing")
            int countMissingMandatory();

            @Transactional(propagation = Propagation.REQUIRES_NEW)
            @Query("SELECT count(*) FROM a1_rec")
            int countRequiresNew();

            @Transactional(propagation = Propagation.REQUIRES_NEW)
            @Query("SELECT count(*) FROM a1_missing")
            int countMissingRequiresNew();

            @Transactional(propagation = Propagation.NOT_SUPPORTED)
            @Query("SELECT count(*) FROM a1_rec")
            int countNotSupported();

            @Transactional(propagation = Propagation.NOT_SUPPORTED)
            @Query("SELECT count(*) FROM a1_missing")
            int countMissingNotSupported();
        }

        abstract static class AppImmutableBase extends java.util.AbstractList<String> implements Immutable {
        }

        private static final class PrivateImmutableList extends AppImmutableBase {
            private final List<String> elements;

            PrivateImmutableList(final Collection<String> elements) {
                this.elements = List.copyOf(elements);
            }

            @Override
            public String get(final int index) {
                return elements.get(index);
            }

            @Override
            public int size() {
                return elements.size();
            }
        }

        public static final class AppImmutableList extends java.util.AbstractList<String> implements Immutable {
            private final List<String> elements;

            public AppImmutableList(final Collection<String> elements) {
                this.elements = List.copyOf(elements);
            }

            @Override
            public String get(final int index) {
                return elements.get(index);
            }

            @Override
            public int size() {
                return elements.size();
            }
        }

        @Table("a1_rec")
        public static class Rec {
            @Id
            private Long id;
            private String name;
            private int score;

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

            public int getScore() {
                return score;
            }

            public void setScore(final int score) {
                this.score = score;
            }
        }

        @Table("a1_pair")
        public static class KeyPair {
            @Id
            private int a;
            @Id
            private int b;
            private String name;

            public int getA() {
                return a;
            }

            public void setA(final int a) {
                this.a = a;
            }

            public int getB() {
                return b;
            }

            public void setB(final int b) {
                this.b = b;
            }

            public String getName() {
                return name;
            }

            public void setName(final String name) {
                this.name = name;
            }
        }

        @Table("a1_id_only")
        public static class IdOnly {
            @Id
            private long id;

            public long getId() {
                return id;
            }

            public void setId(final long id) {
                this.id = id;
            }
        }
    }

    // -------------------------------------------------------------------------
    // Performance regressions: batching, nested caching, default-method dispatch, join misses
    // -------------------------------------------------------------------------

    @Nested
    @Tag("integration")
    @Tag("2025")
    class PerformanceRegressionTests {
        private static final AtomicInteger bodyCalls = new AtomicInteger();
        private static final AtomicInteger metadataCalls = new AtomicInteger();
        private static String currentValue;
        private static OuterCacheDao peer;

        @BeforeEach
        void resetCounters() {
            bodyCalls.set(0);
            metadataCalls.set(0);
            currentValue = "old";
            peer = null;
        }

        @AccessFieldByMethod
        @Table("perf_row")
        public static class Row {
            @Id
            private long id;
            private String name;
            private transient boolean accessed;

            public Row() {
            }

            Row(final long id, final String name) {
                this.id = id;
                this.name = name;
            }

            public long getId() {
                accessed = true;
                return id;
            }

            public void setId(final long id) {
                this.id = id;
            }

            public String getName() {
                accessed = true;
                return name;
            }

            public void setName(final String name) {
                this.name = name;
            }
        }

        public interface WriteDao extends CrudDao<Row, Long, WriteDao> {
        }

        private static JdbcDataSource source() {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:dao_performance_" + System.nanoTime());
            return source;
        }

        private static void createTable(final Connection connection) throws SQLException {
            JdbcUtil.executeUpdate(connection, "CREATE TABLE perf_row(id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, name VARCHAR(64) UNIQUE)");
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void mixedRunsExecuteWithinBatchSizeAndKeepInputOrder(final boolean insert) throws Exception {
            final JdbcDataSource source = source();
            try (Connection keeper = source.getConnection()) {
                createTable(keeper);
                final List<Row> rows = new ArrayList<>();
                for (int i = 1; i <= 11; i++) {
                    rows.add(new Row(10_000 + i, "row-" + i));
                }
                rows.add(new Row(0, "generated"));
                rows.add(new Row(20_000, "last"));
                final TrackingSource tracking = new TrackingSource(source, rows);
                final WriteDao dao = JdbcUtil.createDao(WriteDao.class, tracking);

                if (insert) {
                    assertEquals(13, dao.batchInsert(rows, 3).size());
                    assertTrue(rows.get(11).getId() > 0);
                } else {
                    dao.batchSave(rows, 3);
                    assertEquals(0, rows.get(11).getId());
                }

                assertEquals(3, tracking.firstExecutionProgress);
                assertEquals(List.of(3, 3, 3, 2, 1, 1), tracking.batchSizes);
                assertEquals(rows.stream().map(Row::getName).toList(), tracking.submittedNames);
                assertEquals(2, tracking.prepares, "The two SQL shapes should reuse their statements");
                assertTrue(tracking.idsUnchangedAtCommit);
                assertEquals(13, JdbcUtil.prepareQuery(keeper, "SELECT COUNT(*) FROM perf_row").queryForInt().get());
            }
        }

        @Test
        void laterMixedChunkFailureRollsBackWithoutAssigningGeneratedIds() throws Exception {
            final JdbcDataSource source = source();
            try (Connection keeper = source.getConnection()) {
                createTable(keeper);
                final List<Row> rows = new ArrayList<>();
                for (int i = 0; i < 7; i++) {
                    rows.add(new Row(0, "generated-" + i));
                }
                rows.add(new Row(10_000, "generated-0"));
                final TrackingSource tracking = new TrackingSource(source, rows);
                final WriteDao dao = JdbcUtil.createDao(WriteDao.class, tracking);

                assertThrows(SQLException.class, () -> dao.batchInsert(tracking.rows, 2));
                assertEquals(2, tracking.firstExecutionProgress);
                assertTrue(rows.subList(0, 7).stream().allMatch(row -> row.getId() == 0));
                assertEquals(0, JdbcUtil.prepareQuery(keeper, "SELECT COUNT(*) FROM perf_row").queryForInt().get());
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "matching-extra-first", "matching-fewer-first", "mismatch", "none" })
        void generatedKeyCountsAreValidatedForTheWholeRun(final String mode) throws Exception {
            final JdbcDataSource source = source();
            try (Connection keeper = source.getConnection()) {
                createTable(keeper);
                final List<Row> rows = new ArrayList<>();
                for (int i = 0; i < 5; i++) {
                    rows.add(new Row(0, "generated-" + i));
                }
                rows.add(new Row(10_000, "explicit"));
                final TrackingSource tracking = new TrackingSource(source, rows);
                tracking.generatedKeys = switch (mode) {
                    case "matching-extra-first" -> new long[][] { { 9001, 9002, 9003 }, { 9004 }, { 9005 } };
                    case "matching-fewer-first" -> new long[][] { { 9001 }, { 9002, 9003, 9004 }, { 9005 } };
                    case "none" -> new long[][] { {}, {}, {} };
                    default -> new long[][] { { 9001 }, { 9002 }, { 9003 } };
                };
                final WriteDao dao = JdbcUtil.createDao(WriteDao.class, tracking);
                dao.batchInsert(tracking.rows, 2);

                assertEquals(mode.startsWith("matching") ? List.of(9001L, 9002L, 9003L, 9004L, 9005L) : List.of(0L, 0L, 0L, 0L, 0L),
                        rows.subList(0, 5).stream().map(Row::getId).toList());
                assertTrue(tracking.idsUnchangedAtCommit);
                assertEquals(10_000, rows.get(5).getId());
            }
        }

        @Test
        void keysOfLaterRunsPairWithTheirOwnEntitiesAfterARunWithoutKeys() throws Exception {
            final JdbcDataSource source = source();
            try (Connection keeper = source.getConnection()) {
                createTable(keeper);
                final List<Row> rows = new ArrayList<>();
                for (int i = 0; i < 3; i++) {
                    rows.add(new Row(0, "unkeyed-" + i));
                }
                rows.add(new Row(10_000, "explicit"));
                rows.add(new Row(0, "keyed"));
                final TrackingSource tracking = new TrackingSource(source, rows);
                tracking.generatedKeys = new long[][] { {}, {} };
                final WriteDao dao = JdbcUtil.createDao(WriteDao.class, tracking);
                dao.batchInsert(tracking.rows, 2);

                assertEquals(List.of(0L, 0L, 0L), rows.subList(0, 3).stream().map(Row::getId).toList());
                assertEquals(10_000, rows.get(3).getId());
                assertTrue(rows.get(4).getId() > 0 && rows.get(4).getId() != 10_000, "The last run's key must reach its own entity");
                assertTrue(tracking.idsUnchangedAtCommit);
            }
        }

        @Test
        void nullKeyReturnedAheadOfItsEntityIsPairedInOrder() {
            final Logger logger = warnEnabledLogger();
            final List<Pair<Object, Object>> assignments = pairOneRun(List.of("e0", "e1", "e2", "e3"), 2, List.of(Arrays.asList(1L, 2L, null), List.of(4L)),
                    logger);

            assertEquals(List.of(Pair.of(1L, "e0"), Pair.of(2L, "e1"), Pair.of(null, "e2"), Pair.of(4L, "e3")), assignments);
            assertEquals(0, warnings(logger));
        }

        @Test
        void runWithOnlyDefaultKeysIsDiscardedWithoutWarning() {
            final Logger logger = warnEnabledLogger();

            assertTrue(pairOneRun(List.of("e0", "e1", "e2"), 2, List.of(List.of(0L, 0L), List.of(0L)), logger).isEmpty());
            assertTrue(pairOneRun(List.of("e0", "e1", "e2"), 2, List.of(List.of(0L), List.of(0L)), logger).isEmpty());
            assertTrue(pairOneRun(List.of("e0", "e1", "e2"), 2, List.of(List.of(), List.of()), logger).isEmpty());
            assertEquals(0, warnings(logger));
        }

        @Test
        void runWithMismatchedKeyCountIsDiscardedWithWarning() {
            final Logger logger = warnEnabledLogger();

            assertTrue(pairOneRun(List.of("e0", "e1", "e2"), 2, List.of(List.of(1L), List.of(2L)), logger).isEmpty());
            assertEquals(1, warnings(logger));
        }

        private static Logger warnEnabledLogger() {
            final Logger logger = mock(Logger.class);
            when(logger.isWarnEnabled()).thenReturn(true);
            return logger;
        }

        private static long warnings(final Logger logger) {
            return Mockito.mockingDetails(logger).getInvocations().stream().filter(it -> it.getMethod().getName().equals("warn")).count();
        }

        @Test
        void excessKeysFromOneRunCannotDisplaceAValidLaterRun() {
            final Logger logger = warnEnabledLogger();
            final List<Object> entities = List.of("explicit", "generated");
            final DaoImpl.DeferredIdAssignments deferred = new DaoImpl.DeferredIdAssignments(entities);

            deferred.addChunk(1, List.of(1L, 2L, 3L), id -> false);
            deferred.finishRun(logger);
            deferred.addChunk(1, List.of(4L), id -> false);
            deferred.finishRun(logger);

            final Map<Object, Object> assigned = new LinkedHashMap<>();
            final List<Object> ids = deferred.apply(true, row -> assigned.getOrDefault(row, 17L), (id, row) -> assigned.put(row, id), null);
            assertEquals(List.of(17L, 4L), ids);
            assertEquals(Map.of("generated", 4L), assigned);
            assertEquals(1, warnings(logger));
        }

        private static List<Pair<Object, Object>> pairOneRun(final List<Object> entities, final int chunkSize, final List<List<Object>> keysPerChunk,
                final Logger logger) {
            final DaoImpl.DeferredIdAssignments deferred = new DaoImpl.DeferredIdAssignments(entities);
            for (int from = 0; from < entities.size(); from += chunkSize) {
                deferred.addChunk(Math.min(chunkSize, entities.size() - from), keysPerChunk.get(from / chunkSize),
                        id -> id == null || Long.valueOf(0).equals(id));
            }
            deferred.finishRun(logger);

            final List<Pair<Object, Object>> assignments = new ArrayList<>();
            deferred.apply(false, row -> row, (id, row) -> assignments.add(Pair.of(id, row)), null);
            return assignments;
        }

        static List<Row> cachedRows() {
            bodyCalls.incrementAndGet();
            return new ArrayList<>(List.of(new Row(1, currentValue), new Row(2, currentValue)));
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        public interface LayeredCacheDao extends ReadOnlyCrudDao<Row, Long, LayeredCacheDao> {
            @Override
            default List<Row> list(final Collection<String> properties, final Condition condition) {
                return cachedRows();
            }
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON, cacheNestedResults = false)
        public interface OuterCacheDao extends NonUpdateCrudDao<Row, Long, OuterCacheDao> {
            @Override
            default List<Row> list(final Collection<String> properties, final Condition condition) {
                return cachedRows();
            }

            default String getLeaf() {
                bodyCalls.incrementAndGet();
                return currentValue;
            }

            @CacheResult(enabled = true)
            default String getExplicit() {
                bodyCalls.incrementAndGet();
                return currentValue;
            }

            @CacheResult(enabled = false)
            default String getDisabled() {
                bodyCalls.incrementAndGet();
                return currentValue;
            }

            default String getExplicitTwice() {
                return getExplicit() + getExplicit();
            }

            default String getDisabledTwice() {
                return getDisabled() + getDisabled();
            }

            @CacheResult(enabled = true)
            default String getOverrideOuter() {
                return getLeaf() + getLeaf();
            }

            default String getAcrossProxies() {
                return peer.getLeaf();
            }

            default String getFailure() {
                getLeaf();
                throw new IllegalStateException("expected");
            }

            @RefreshCache(enabled = true)
            default void saveNewValue() {
                currentValue = "new";
            }

            default String getAfterMutation() {
                saveNewValue();
                return getLeaf();
            }
        }

        private static <T extends DaoBase<?, ?>> T cachedDao(final Class<T> type, final Map<String, Object> contents) {
            return JdbcUtil.createDao(type, source(), JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap(contents)).build());
        }

        @Test
        void nestedCachingIsCompatibleByDefaultAndCanCacheOnlyTheOuterGraph() throws Exception {
            final Map<String, Object> defaults = new LinkedHashMap<>();
            final LayeredCacheDao layered = cachedDao(LayeredCacheDao.class, defaults);
            layered.batchGet(List.of(1L, 2L));
            assertEquals(4, defaults.size());
            assertEquals(1, bodyCalls.get());

            final Map<String, Object> contents = new LinkedHashMap<>();
            final OuterCacheDao outer = cachedDao(OuterCacheDao.class, contents);
            final List<Row> result = outer.batchGet(List.of(1L, 2L));
            assertEquals(1, contents.size());
            assertEquals(2, bodyCalls.get());
            assertNotSame(result.get(0), ((List<?>) contents.values().iterator().next()).get(0));
            result.get(0).setName("changed");
            assertEquals("old", outer.batchGet(List.of(1L, 2L)).get(0).getName());
            assertEquals(2, bodyCalls.get());
        }

        @Test
        void explicitMethodPoliciesOverrideOuterAndInnerClassPolicy() {
            final Map<String, Object> contents = new LinkedHashMap<>();
            final OuterCacheDao dao = cachedDao(OuterCacheDao.class, contents);
            assertEquals("oldold", dao.getExplicitTwice());
            assertEquals(1, bodyCalls.get());
            assertEquals(2, contents.size());
            contents.clear();
            bodyCalls.set(0);
            assertEquals("oldold", dao.getDisabledTwice());
            assertEquals(2, bodyCalls.get());
            assertEquals(1, contents.size());
            contents.clear();
            bodyCalls.set(0);
            assertEquals("oldold", dao.getOverrideOuter());
            assertEquals(1, bodyCalls.get());
            assertEquals(2, contents.size());
        }

        @Test
        void cacheSuppressionCrossesProxiesAndIsRemovedAfterFailure() {
            final Map<String, Object> firstContents = new LinkedHashMap<>();
            final Map<String, Object> secondContents = new LinkedHashMap<>();
            final OuterCacheDao dao = cachedDao(OuterCacheDao.class, firstContents);
            peer = cachedDao(OuterCacheDao.class, secondContents);
            assertEquals("old", dao.getAcrossProxies());
            assertEquals(1, firstContents.size());
            assertTrue(secondContents.isEmpty());
            assertEquals("old", peer.getLeaf());
            assertEquals(1, secondContents.size());
            firstContents.clear();
            assertThrows(IllegalStateException.class, dao::getFailure);
            assertTrue(firstContents.isEmpty());
            assertEquals("old", dao.getLeaf());
            assertEquals(1, firstContents.size());
        }

        @Test
        void nestedMutationStillInvalidatesCachedResults() {
            final Map<String, Object> contents = new LinkedHashMap<>();
            final OuterCacheDao dao = cachedDao(OuterCacheDao.class, contents);
            assertEquals("old", dao.getLeaf());
            assertEquals("new", dao.getAfterMutation());
            assertEquals(0, contents.size());
            assertEquals("new", dao.getLeaf());
            assertEquals(1, contents.size());
        }

        @Test
        void closingASuppliedCacheKeepsItsDaoRegisteredButUnusable() {
            final JdbcDataSource source = source();
            final Jdbc.DefaultDaoCache cache = new Jdbc.DefaultDaoCache(10, 60_000);
            final JdbcUtil.DaoCreationOptions options = JdbcUtil.DaoCreationOptions.builder().cache(cache).build();
            final OuterCacheDao dao = JdbcUtil.createDao(OuterCacheDao.class, source, options);
            assertEquals("old", dao.getLeaf());
            assertEquals("old", dao.getLeaf());
            assertEquals(1, bodyCalls.get());

            cache.close();

            assertSame(dao, JdbcUtil.createDao(OuterCacheDao.class, source, options), "closing the cache does not unregister its DAO");
            assertThrows(IllegalStateException.class, dao::getLeaf);
        }

        public interface ParentDefaults {
            @NonDBOperation
            default int inherited(final int value) {
                return value + 1;
            }
        }

        public interface DefaultDao extends Dao<Row, DefaultDao>, ParentDefaults {
            @NonDBOperation
            default void remember(final AtomicInteger value) {
                value.incrementAndGet();
            }

            @NonDBOperation
            default long primitives(final int first, final long second, final boolean add) {
                return add ? first + second : first - second;
            }

            @NonDBOperation
            default String varargs(final String prefix, final String... values) {
                return prefix + String.join(",", values);
            }

            @NonDBOperation
            default String fail(final SQLException failure) throws SQLException {
                throw failure;
            }
        }

        @Test
        void adaptedDefaultMethodDispatchPreservesSignaturesAndExceptions() {
            final DefaultDao dao = JdbcUtil.createDao(DefaultDao.class, source());
            final AtomicInteger counter = new AtomicInteger();
            dao.remember(counter);
            assertEquals(1, counter.get());
            assertEquals(8, dao.inherited(7));
            assertEquals(12, dao.primitives(5, 7L, true));
            assertEquals("prefix:a,b", dao.varargs("prefix:", "a", "b"));
            assertEquals("prefix:", dao.varargs("prefix:"));
            final SQLException failure = new SQLException("expected");
            assertSame(failure, assertThrows(SQLException.class, () -> dao.fail(failure)));
        }

        public interface CountingReadDao extends ReadOnlyDao<Row, CountingReadDao> {
            @Override
            @NonDBOperation
            default Class<Row> targetEntityClass() {
                metadataCalls.incrementAndGet();
                return Row.class;
            }
        }

        @Test
        void joinMissesAreCachedButRegistrationAndDeleteCapabilitiesAreRespected() throws Exception {
            final JdbcDataSource source = source();
            final CountingReadDao read = JdbcUtil.createDao(CountingReadDao.class, source);
            metadataCalls.set(0);
            assertSame(read, DaoImpl.getApplicableDaoForJoinEntity(String.class, source, read));
            final int firstScan = metadataCalls.get();
            assertTrue(firstScan > 0);
            assertSame(read, DaoImpl.getApplicableDaoForJoinEntity(String.class, source, read));
            assertEquals(2 * firstScan, metadataCalls.get());

            final Method resolve = DaoImpl.class.getDeclaredMethod("getApplicableDaoForJoinEntity", Class.class, DataSource.class, DaoBase.class,
                    boolean.class);
            resolve.setAccessible(true);
            assertSame(read, resolve.invoke(null, Row.class, source, read, true));
            final WriteDao write = JdbcUtil.createDao(WriteDao.class, source);
            assertSame(write, resolve.invoke(null, Row.class, source, read, true));
            final int beforeRescan = metadataCalls.get();
            assertSame(write, DaoImpl.getApplicableDaoForJoinEntity(String.class, source, write));
            assertTrue(metadataCalls.get() > beforeRescan, "Registration must invalidate earlier misses");
            assertSame(read, DaoImpl.getApplicableDaoForJoinEntity(String.class, source, read));
        }

        @Test
        void arbitraryJoinMissesHaveBoundedRetention() throws Exception {
            final CountingReadDao fallback = JdbcUtil.createDao(CountingReadDao.class, source());
            for (int i = 0; i < 300; i++) {
                assertSame(fallback, DaoImpl.getApplicableDaoForJoinEntity(String.class, source(), fallback));
            }
            final var field = DaoImpl.class.getDeclaredField("joinEntityDaoMisses");
            field.setAccessible(true);
            final Map<?, ?> misses = (Map<?, ?>) field.get(null);
            synchronized (misses) {
                assertTrue(misses.size() <= 256);
            }
        }

        private static final class TrackingSource implements DataSource {
            final JdbcDataSource delegate;
            final List<Row> rows;
            final List<Long> originalIds;
            final List<Integer> batchSizes = new ArrayList<>();
            final List<String> submittedNames = new ArrayList<>();
            int firstExecutionProgress = -1;
            int prepares;
            boolean idsUnchangedAtCommit;
            long[][] generatedKeys;

            TrackingSource(final JdbcDataSource delegate, final List<Row> rows) {
                this.delegate = delegate;
                this.rows = rows;
                originalIds = rows.stream().map(Row::getId).toList();
            }

            @Override
            public Connection getConnection() throws SQLException {
                final Connection connection = delegate.getConnection();
                return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Connection.class }, (proxy, method, args) -> {
                    if (method.getName().equals("commit")) {
                        idsUnchangedAtCommit = originalIds.equals(rows.stream().map(Row::getId).toList());
                    }
                    final Object result = invoke(method, connection, args);
                    if (method.getName().equals("prepareStatement")) {
                        if (prepares++ == 0) {
                            rows.forEach(row -> row.accessed = false);
                        }
                        return trackStatement((PreparedStatement) result, (Connection) proxy);
                    }
                    return result;
                });
            }

            private PreparedStatement trackStatement(final PreparedStatement statement, final Connection connection) {
                final Map<Integer, Object> parameters = new LinkedHashMap<>();
                final List<String> names = new ArrayList<>();
                final int[] execution = { -1 };
                return (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { PreparedStatement.class },
                        (proxy, method, args) -> {
                            final String name = method.getName();
                            if (name.equals("getConnection")) {
                                return connection;
                            } else if (name.startsWith("set") && args != null && args.length >= 2 && args[0] instanceof Integer index) {
                                parameters.put(index, args[1]);
                            } else if (name.equals("addBatch")) {
                                names.add((String) parameters.values().stream().filter(String.class::isInstance).findFirst().orElseThrow());
                            } else if (name.equals("executeBatch")) {
                                if (firstExecutionProgress < 0) {
                                    firstExecutionProgress = (int) rows.stream().filter(row -> row.accessed).count();
                                }
                                execution[0] = batchSizes.size();
                                batchSizes.add(names.size());
                                submittedNames.addAll(names);
                                names.clear();
                            } else if (name.equals("clearBatch")) {
                                names.clear();
                            }
                            final Object result = invoke(method, statement, args);
                            if (name.equals("getGeneratedKeys") && generatedKeys != null && execution[0] < generatedKeys.length) {
                                return replaceKeys((ResultSet) result, generatedKeys[execution[0]]);
                            }
                            return result;
                        });
            }

            private ResultSet replaceKeys(final ResultSet original, final long[] keys) {
                final int[] position = { -1 };
                return (ResultSet) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { ResultSet.class },
                        (proxy, method, args) -> switch (method.getName()) {
                            case "next" -> ++position[0] < keys.length;
                            case "getLong", "getObject" -> keys[position[0]];
                            case "getString" -> Long.toString(keys[position[0]]);
                            case "wasNull" -> false;
                            default -> invoke(method, original, args);
                        });
            }

            private static Object invoke(final Method method, final Object target, final Object[] args) throws Throwable {
                try {
                    return method.invoke(target, args);
                } catch (final InvocationTargetException e) {
                    throw e.getCause();
                }
            }

            @Override
            public Connection getConnection(final String user, final String password) throws SQLException {
                return getConnection();
            }

            @Override
            public PrintWriter getLogWriter() {
                return delegate.getLogWriter();
            }

            @Override
            public void setLogWriter(final PrintWriter writer) {
                delegate.setLogWriter(writer);
            }

            @Override
            public int getLoginTimeout() {
                return delegate.getLoginTimeout();
            }

            @Override
            public void setLoginTimeout(final int seconds) {
                delegate.setLoginTimeout(seconds);
            }

            @Override
            public java.util.logging.Logger getParentLogger() {
                return java.util.logging.Logger.getGlobal();
            }

            @Override
            public <T> T unwrap(final Class<T> type) throws SQLException {
                return delegate.unwrap(type);
            }

            @Override
            public boolean isWrapperFor(final Class<?> type) throws SQLException {
                return delegate.isWrapperFor(type);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Proxy dispatch, routing, and dialect-aware predicate/literal handling
    // -------------------------------------------------------------------------

    @Nested
    @Tag("2025")
    class ProxyDispatchTests {
        private static final ThreadLocal<Supplier<DataSource>> ROUTE = new ThreadLocal<>();

        @Table(name = "dispatch_item")
        public static final class Item {
            @Id
            public long id;
            public String name;
        }

        public interface ItemDao extends CrudDao<Item, Long, ItemDao> {
            @Query("SELECT {projection} WHERE {predicate}")
            int prepareQuery(@SqlFragmentList("projection") List<String> projection, @SqlFragment("predicate") Condition predicate) throws SQLException;

            @Query("SELECT {projection} WHERE {predicate}")
            int prepareNamedQuery(@SqlFragmentList("projection") List<String> projection, @SqlFragment("predicate") Condition predicate) throws SQLException;
        }

        public interface ExpressionDao extends CrudDao<Item, Long, ExpressionDao> {
            PreparedQuery prepareQuery(Collection<String> columns, SqlExpression predicate) throws SQLException;

            NamedQuery prepareNamedQuery(Collection<String> columns, SqlExpression predicate) throws SQLException;
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void specializedPrepareOverloadsUseTheSamePredicateSyntax(final boolean named) throws SQLException {
            final JdbcDataSource ds = source();
            try (Connection connection = ds.getConnection();
                 Statement statement = connection.createStatement()) {
                createSchema(statement, 11);
                statement.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2), (3)");
                final ExpressionDao dao = JdbcUtil.createDao(ExpressionDao.class, ds);
                final SqlExpression predicate = Filters.expr("id > 0 // note\n AND id = 2");
                try (AbstractQuery<?, ?> query = named ? dao.prepareNamedQuery(List.of("id"), predicate) : dao.prepareQuery(List.of("id"), predicate)) {
                    assertEquals(List.of(2L), query.list(Long.class));
                }
            }
        }

        @DaoConfig(addLimitForSingleQuery = true, callGenerateIdForInsertIfIdNotSet = true, callGenerateIdForInsertWithSqlIfIdNotSet = true)
        public interface RoutedDao extends CrudDao<Item, Long, RoutedDao> {
            @Override
            default DataSource dataSource() {
                return ROUTE.get().get();
            }

            @Override
            default Long generateId() throws SQLException {
                return prepareQuery("SELECT NEXT VALUE FOR dispatch_ids").queryForLong().get();
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(strings = { "id = 1", "id = 1 /* match */", "name <> 'a\\b'", "name <> '$'", "name <> '[x]'", "length(name) = 3",
                "length(name) = 3 AND name <> '@'", "length(name) = 3 AND name <> ':'" })
        void countingWithDialectSensitiveLiteralsResolvesOnlyOneRoute(final String predicate) throws SQLException {
            final JdbcDataSource first = source();
            final JdbcDataSource second = source();
            final AtomicInteger calls = new AtomicInteger();
            ROUTE.set(() -> calls.getAndIncrement() == 0 ? first : second);
            try (Connection conn = first.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one')");
                final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, first);
                calls.set(0);

                assertEquals(1, dao.count(Filters.expr(predicate)));
                assertEquals(1, calls.get());
                assertNull(DaoUtil.pinnedDataSource(dao));
            } finally {
                ROUTE.remove();
            }
        }

        @Test
        void invalidArgumentsFailBeforeConsultingTheRouteForLiteralSyntax() {
            final JdbcDataSource first = source();
            final AtomicInteger calls = new AtomicInteger();
            ROUTE.set(() -> {
                calls.incrementAndGet();
                return first;
            });
            try {
                final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, first);
                calls.set(0);
                final Condition condition = Filters.expr("id = 1 /* match */");
                assertThrows(IllegalArgumentException.class, () -> dao.queryForInt(" ", condition));
                assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of(), condition));
                assertThrows(IllegalArgumentException.class, () -> dao.update(new Item(), List.of(), condition));
                assertThrows(IllegalArgumentException.class, () -> dao.queryForInt("id /* projection */", (Condition) null));
                assertEquals(0, calls.get());
            } finally {
                ROUTE.remove();
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(strings = { "list", "stream", "count", "update" })
        void customComparisonOperandsAreReadOnlyWhenTheBuilderBindsThem(final String operation) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two')");
                final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source);
                final AtomicInteger calls = new AtomicInteger();
                final Condition dynamic = new Binary("id", Operator.EQUAL, 1L) {
                    @Override
                    public Object propValue() {
                        return (long) calls.incrementAndGet();
                    }
                };
                switch (operation) {
                    case "list" -> assertEquals(1L, dao.list(dynamic).get(0).id);
                    case "stream" -> assertEquals(1L, dao.stream(dynamic).first().get().id);
                    case "count" -> assertEquals(1, dao.count(Filters.and(Filters.lt("id", 2L), dynamic)));
                    default -> {
                        assertEquals(1, dao.update("name", "changed", dynamic));
                        assertEquals(List.of("changed", "two"), dao.list(Filters.orderBy("id")).stream().map(item -> item.name).toList());
                    }
                }
                assertEquals(1, calls.get());
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(strings = { "list", "stream", "update" })
        void dynamicGroupUsesTheSamePredicateForValidationAndExecution(final String operation) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two')");
                final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source);
                final AtomicInteger calls = new AtomicInteger();
                final Condition group = new Junction(Operator.OR) {
                    @Override
                    public ImmutableList<Condition> conditions() {
                        return ImmutableList.of(Filters.expr("id > 0 // note\n AND id = " + calls.incrementAndGet()));
                    }
                };
                switch (operation) {
                    case "list" -> assertEquals(List.of(1L), dao.list(group).stream().map(item -> item.id).toList());
                    case "stream" -> assertEquals(List.of(1L), dao.stream(group).map(item -> item.id).toList());
                    default -> {
                        assertEquals(1, dao.update("name", "changed", group));
                        assertEquals(List.of("changed", "two"), dao.list(Filters.orderBy("id")).stream().map(item -> item.name).toList());
                    }
                }
                assertEquals(1, calls.get());
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(strings = { "where", "junction", "expression", "wrapped" })
        void countEvaluatesUserProvidedPredicatesOnlyOnce(final String type) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one')");
                final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source);
                final AtomicInteger calls = new AtomicInteger();
                final Condition dynamicLiteral = new SqlExpression("id = 1") {
                    @Override
                    public String literal() {
                        return "id = " + calls.incrementAndGet() + " ORDER BY id LIMIT 1 OFFSET 1";
                    }
                };
                final Condition predicate = switch (type) {
                    case "where" -> new Where(Filters.eq("id", 1L)) {
                        @Override
                        public Condition condition() {
                            return Filters.eq("id", (long) calls.incrementAndGet());
                        }
                    };
                    case "junction" -> new Junction(Operator.AND) {
                        @Override
                        public ImmutableList<Condition> conditions() {
                            return ImmutableList.of(Filters.eq("id", (long) calls.incrementAndGet()));
                        }
                    };
                    case "wrapped" -> Filters.where(dynamicLiteral);
                    default -> dynamicLiteral;
                };
                calls.set(0);
                assertEquals(1, dao.count(predicate));
                assertEquals(1, calls.get());
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void rawAssignmentsRejectRealH2CommentsButKeepQuotedMarkers(final boolean configured) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two'), (3, 'three')");
                final ItemDao dao = configured
                        ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(ItemDao.class, source);
                final Item item = new Item();
                item.id = 2;
                final Condition second = Filters.expr("id = 2");

                final List<String> commented = List.of("name = 'wrong' // note");
                assertThrows(IllegalArgumentException.class, () -> dao.update(item, commented, second));
                assertThrows(IllegalArgumentException.class, () -> dao.update(item, commented));
                assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(List.of(item), commented, 1));
                assertEquals(List.of("one", "two", "three"), dao.list(Filters.orderBy("id")).stream().map(row -> row.name).toList());

                assertEquals(1, dao.update(item, List.of("name = 'a//b'"), second));
                assertEquals("a//b", dao.get(2L).get().name);
                assertEquals(1, dao.update(item, List.of("name = E'path\\' || '/* x */'")));
                assertEquals("path\\/* x */", dao.get(2L).get().name);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void assignmentExpressionsPreserveTextAndTheGeneratedWhereClause(final boolean configured) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two'), (3, 'three')");
                final ItemDao dao = configured
                        ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(ItemDao.class, source);
                final Condition second = Filters.expr("id = 2");
                final Condition value = Filters.expr("'a' // note\n || 'b'");
                final Map<String, Object> updates = Map.of("name", value);
                assertEquals(1, dao.update(updates, second));
                assertEquals(List.of("one", "ab", "three"), dao.list(Filters.orderBy("id")).stream().map(row -> row.name).toList());
                assertEquals(1, dao.update(updates, 2L));
                assertEquals(1, dao.update("name", Filters.expr("'two' /* outer /* inner */ || 'x' */"), second));
                assertEquals("two", dao.get(2L).get().name);
                assertEquals(1, dao.update("name", Filters.expr("E'path\\' || '/* x */'"), 2L));
                assertEquals("path\\/* x */", dao.get(2L).get().name);
                assertThrows(IllegalArgumentException.class, () -> dao.update("name", Filters.expr("'wrong' /* unfinished"), second));
                assertEquals(List.of("one", "path\\/* x */", "three"), dao.list(Filters.orderBy("id")).stream().map(row -> row.name).toList());
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(strings = { "map", "mapById", "raw", "rawById", "batch", "both" })
        void assignmentAndPredicateShareOneRoute(final String action) throws SQLException {
            final JdbcDataSource first = source();
            final JdbcDataSource second = source();
            final AtomicInteger calls = new AtomicInteger();
            ROUTE.set(() -> calls.getAndIncrement() == 0 ? first : second);

            try (Connection a = first.getConnection();
                 Connection b = second.getConnection();
                 Statement firstSetup = a.createStatement();
                 Statement secondSetup = b.createStatement()) {
                for (final Statement setup : List.of(firstSetup, secondSetup)) {
                    createSchema(setup, 11);
                    setup.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two')");
                }
                final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, first);
                calls.set(0);
                final Map<String, Object> updates = Map.of("name", Filters.expr("'changed' // note"));
                final List<String> raw = List.of("name = E'path\\' || '/* x */'");
                final Item item = new Item();
                item.id = 2;
                final int updated = switch (action) {
                    case "map" -> dao.update(updates, Filters.expr("id = 2"));
                    case "mapById" -> dao.update(updates, 2L);
                    case "both" -> dao.update(updates, Filters.eq("id", Filters.expr("1 // note\n + 1")));
                    case "raw" -> dao.update(item, raw, Filters.eq("id", 2L));
                    case "rawById" -> dao.update(item, raw);
                    default -> dao.batchUpdate(List.of(item), raw, 1);
                };
                assertEquals(1, updated);
                assertEquals(1, calls.get());
                assertNull(DaoUtil.pinnedDataSource(dao));
                final String expected = action.startsWith("raw") || action.equals("batch") ? "path\\/* x */" : "changed";
                assertEquals(expected, JdbcUtil.prepareQuery(a, "SELECT name FROM dispatch_item WHERE id = 2").queryForString().get());
                assertEquals("two", JdbcUtil.prepareQuery(b, "SELECT name FROM dispatch_item WHERE id = 2").queryForString().get());
            } finally {
                ROUTE.remove();
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @CsvSource({ "false,false", "true,false", "false,true", "true,true" })
        void dollarQuotedValuesAndNamedBindingsRemainIndependent(final boolean configured, final boolean postgresqlMode) throws SQLException {
            final JdbcDataSource source = source();
            if (postgresqlMode) {
                source.setURL(source.getURL() + ";MODE=PostgreSQL");
            }
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
                final ItemDao dao = configured
                        ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(ItemDao.class, source);
                final Jdbc.RowMapper<String> mapper = row -> row.getString(1) + ":" + row.getLong(2);
                final var second = Filters.eq("id", 2L);
                for (final String literal : List.of("? :id", "hi   x", "a ' ? :id", "x/**/y", "x//y", "\\path\\", "\\'a\\\\b", "END ORDER BY id LIMIT 0", "")) {
                    final Collection<String> columns = List.of("(SELECT $$" + literal + "$$) AS txt", "id");
                    final List<String> expected = List.of(literal + ":2");
                    try (var query = dao.prepareNamedQuery(columns, second)) {
                        assertEquals(expected, query.list(mapper), literal);
                    }
                    try (var rows = dao.stream(columns, second, mapper)) {
                        assertEquals(expected, rows.toList(), literal);
                    }
                    assertEquals(expected, dao.list(columns, second, mapper), literal);
                    assertEquals(literal, dao.queryForString("$$" + literal + "$$", 2L).get(), literal);
                    assertEquals(literal, dao.getOrNull(2L, List.of("$$" + literal + "$$ AS name", "ID")).name, literal);
                }
                final var matching = Filters.and(second, Filters.expr("$$a ' ? :id$$ = 'a '' ? :id' AND $$x/**/y$$ = 'x/**/y'"));
                try (var query = dao.prepareNamedQuery(matching)) {
                    assertEquals(List.of(2L), query.list(row -> row.getLong("id")));
                }
                assertEquals(1, dao.count(matching));
                assertEquals(1, dao.update("name", Filters.expr("$$a ' ? :id  /* x */$$"), matching));
                assertEquals("a ' ? :id  /* x */", dao.get(2L).get().name);
                assertNull(dao.get(1L).get().name);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void h2UnicodeEscapesDoNotConcealTheFollowingParameter(final boolean configured) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
                final ItemDao dao = configured
                        ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(ItemDao.class, source);
                for (final String expression : List.of("U&'\\005C' 'x\\' UESCAPE '$'", "U&'A!005C!0061\\' UESCAPE '!'", "U&'!005C\\' UESCAPE '!'",
                        "U&'x\\'' ? :extra' UESCAPE '!'", "U&'a\\' '\\' 'cc' UESCAPE '$'", "U&'\\0061' UESCAPE '\\'", "U&'a\\' '\\'")) {
                    final String expected;
                    try (var result = stmt.executeQuery("SELECT " + expression)) {
                        assertTrue(result.next());
                        expected = result.getString(1);
                    }
                    final Collection<String> projection = List.of(expression + " AS txt", "id");
                    try (var query = dao.prepareNamedQuery(projection, Filters.eq("id", 2L))) {
                        assertEquals(List.of(expected + ":2"), query.list(row -> row.getString(1) + ":" + row.getLong(2)), expression);
                    }
                }
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void h2TypedLiteralsStayTypedWhenAnotherValueNeedsEscaping(final boolean configured) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1)");
                final ItemDao dao = configured
                        ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(ItemDao.class, source);
                for (final String expression : List.of("DATE '2024-' '01-01'", "TIME '09:' '30:00'", "INTERVAL '1' '2' DAY", "X'41' '42' '43'",
                        "U&'a' '\\0062' 'c'")) {
                    assertEquals(1, dao.count(Filters.expr(expression + " IS NOT NULL AND length('a\\') = 2")), expression);
                }
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(strings = { "H2", "PostgreSQL", "Oracle" })
        void keywordsCanTouchTheOpeningQuoteWithoutBecomingLiteralPrefixes(final String product) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
                final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source,
                        SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of(product, "16")).build());
                for (final String expression : List.of("CASE WHEN id = 2 THEN'abc\\' ELSE 'no' END", "CASE WHEN id = 1 THEN 'no' ELSE'abc\\' END",
                        "CASE WHEN id = 2 THEN N'abc\\' ELSE 'no' END", "CASE WHEN id = 2 THEN'abc\\\\' ELSE 'no' END")) {
                    final String expected;
                    try (var rows = stmt.executeQuery("SELECT " + expression + " FROM dispatch_item WHERE id = 2")) {
                        assertTrue(rows.next());
                        expected = rows.getString(1) + "|a   b|2";
                    }
                    final Collection<String> columns = List.of(expression + " AS label", "'a   b' AS txt", "id");
                    try (var query = dao.prepareNamedQuery(columns, Filters.eq("id", 2L))) {
                        assertEquals(List.of(expected), query.list(row -> row.getString(1) + "|" + row.getString(2) + "|" + row.getLong(3)), expression);
                    }
                }
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(strings = { "PostgreSQL", "Oracle" })
        void plainAndAlternativeLiteralsRoundTripWithoutConsumingBindings(final String product) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
                final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source,
                        SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of(product, "16")).build());
                final String quoted = product.equals("Oracle") ? "q'[O'Brien]'" : "$q$O'Brien$q$";
                final Condition second = Filters.eq("id", 2L);
                for (final String value : List.of("\\", "path\\", "x\\' ? :id", "a\\\\b\\", "x\\''--?")) {
                    final String plain = "'" + value.replace("'", "''") + "'";
                    for (final String expression : List.of(plain, plain + " || " + quoted, quoted + " || " + plain)) {
                        final String expected = expression.equals(plain) ? value : expression.startsWith(plain) ? value + "O'Brien" : "O'Brien" + value;
                        final Collection<String> projection = List.of(expression + " AS label", "id");
                        try (var query = dao.prepareNamedQuery(projection, second)) {
                            assertEquals(List.of(expected + ":2"), query.list(row -> row.getString(1) + ":" + row.getLong(2)), expression);
                        }
                    }
                    try (var query = dao.prepareNamedQuery(Filters.and(Filters.expr("length(" + plain + ") > 0"), second))) {
                        assertEquals(List.of(2L), query.list(row -> row.getLong("id")), plain);
                    }
                }
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(strings = { "q", "nq" })
        void oracleQuotedTextAndFollowingBindingsRoundTripThroughPortableSql(final String prefix) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
                final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source,
                        SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("Oracle", "19")).build());
                for (final String text : List.of("path\\", "text\\' :extra", "ab\\' ? :id\\", "a\\\\'b", "O'Brien", "a\\' -- text")) {
                    final Collection<String> projection = List.of(prefix + "'[" + text + "]' AS label", "id");
                    try (var query = dao.prepareNamedQuery(projection, Filters.eq("id", 2L))) {
                        assertEquals(List.of(text + ":2"), query.list(row -> row.getString(1) + ":" + row.getLong(2)), text);
                    }
                }
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void adjacentBinaryAndUnicodeH2LiteralsKeepTheirPrefix(final boolean configured) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
                final ItemDao dao = configured
                        ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(ItemDao.class, source);
                for (final String expression : List.of("X'41' '42' '43'", "U&'a' 'b' 'c'", "U&'a' '\\0062' 'c'")) {
                    final String joined = expression + " || $$end$$";
                    final String expected;
                    try (var result = stmt.executeQuery("SELECT " + joined)) {
                        assertTrue(result.next());
                        expected = result.getString(1);
                    }
                    assertEquals(2, dao.count(Filters.expr("length(" + expression + ") = 3")), expression);
                    final Collection<String> projection = List.of(joined + " AS txt");
                    try (var query = dao.prepareNamedQuery(projection, Filters.eq("id", 2L))) {
                        assertEquals(List.of(expected), query.list(rs -> rs.getString(1)), expression);
                    }
                }
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void adjacentH2LiteralsAreDecodedTogetherAndPreserveStoredValues(final boolean configured) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
                final ItemDao dao = configured
                        ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(ItemDao.class, source);
                final Condition second = Filters.eq("id", 2L);
                for (final String expression : List.of("'a\\' 'b\\\\'", "'hi' 'res\\'", "N'a' 'b\\'", "'z\\''foo' 'bar\\\\'", "E'a\\' '\\b'", "E'\\' '\\'",
                        "'a\\'\n'b\\\\'", "'a\\' /* separator */ 'b\\\\'", "'a\\' // separator\n'b\\\\'", "'x' 'y' 'z\\'")) {
                    final String expected;
                    try (var result = stmt.executeQuery("SELECT " + expression)) {
                        assertTrue(result.next());
                        expected = result.getString(1);
                    }
                    assertEquals(1, dao.update(Map.of("name", Filters.expr(expression)), second), expression);
                    assertEquals(expected, dao.get(2L).get().name, expression);
                    assertNull(dao.get(1L).get().name);
                    assertEquals(1, dao.count(Filters.expr("id = 2 AND length(" + expression + ") = " + expected.length() + " ORDER BY id")), expression);
                    if (!expression.contains("/*") && !expression.contains("//")) {
                        final Collection<String> projection = List.of(expression + " AS txt");
                        try (var query = dao.prepareNamedQuery(projection, second)) {
                            assertEquals(List.of(expected), query.list(rs -> rs.getString(1)), expression);
                        }
                    }
                }
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @CsvSource({ "H2,false", "H2,true", "SQLite,true" })
        void backslashBeforeAQuoteNeverChangesTheFollowingNamedParameters(final String product, final boolean configured) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
                final ItemDao dao = configured
                        ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of(product, "3")).build())
                        : JdbcUtil.createDao(ItemDao.class, source);
                final var filter = Filters.and(Filters.eq("id", 2L), Filters.expr("'\\'':id' LIKE '%:id%'"));
                try (var query = dao.prepareNamedQuery(filter)) {
                    assertEquals(List.of(2L), query.list(row -> row.getLong("id")));
                }
                final var id = Filters.eq("id", 2L);
                final Jdbc.RowMapper<String> mapper = row -> row.getString(1) + ":" + row.getLong(2);
                final String longPath = "\\".repeat(1_201);
                assertEquals(longPath, dao.queryForString("'" + longPath + "'", 2L).get());
                for (final String body : List.of("path\\", "\\' :id", "a\\' /* text */", "\\' -- x", "x\\\\", "a\\\\\\'b\\", "p\\''x'", "p\\'\n\nb")) {
                    final String literal = "'" + body.replace("'", "''") + "'";
                    final Collection<String> projection = List.of(literal + " || 'a   b' AS txt", "id");
                    final List<String> expected = List.of(body + "a   b:2");
                    try (var query = dao.prepareNamedQuery(projection, id)) {
                        assertEquals(expected, query.list(mapper), body);
                    }
                    try (var rows = dao.stream(projection, id, mapper)) {
                        assertEquals(expected, rows.toList(), body);
                    }
                    assertEquals(body, dao.queryForString(literal, 2L).get(), body);
                    assertEquals(1, dao.update("name", Filters.expr(literal), filter), body);
                    assertEquals(body, dao.get(2L).get().name);
                    assertNull(dao.get(1L).get().name);
                }
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void namedSubQueriesDoNotRetokenizeDollarQuotedText(final boolean configured) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
                final ItemDao dao = configured
                        ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(ItemDao.class, source);
                final String sql = "SELECT id FROM dispatch_item WHERE $$hi   x$$ = 'hi   x' AND id = ?";
                final SubQuery raw = new SubQuery(sql, List.of(2L));
                final Condition cond = Filters.in("id", raw);
                try (var query = dao.prepareNamedQuery(cond)) {
                    assertEquals(List.of(2L), query.list(row -> row.getLong("id")));
                }
                try (var query = dao.prepareQuery(cond)) {
                    assertEquals(List.of(2L), query.list(row -> row.getLong("id")));
                }
                assertEquals(sql, raw.rawSql());
                assertEquals(List.of(2L), raw.parameters());
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void h2DollarQuotesAndEscapeStringsProtectLiteralText(final boolean configured) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
                final ItemDao dao = configured
                        ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(ItemDao.class, source);
                for (final String space : List.of("\u3000", "\u00a0")) {
                    final Condition predicate = Filters.expr("id > 0 AND 'a b' =" + space + "$$a/* outer /* inner */ */b$$");
                    assertEquals(0, dao.count(predicate));
                    assertEquals(0, dao.delete(predicate));
                }
                final Condition path = Filters.expr("id > 0 AND LENGTH(E'path\\' || '/* x */') <> 12");
                assertEquals(0, dao.delete(path));
                assertEquals(0, dao.count(path));
                final Condition spaces = Filters.expr("id > 0 AND LENGTH(e'a\\''b' || 'a    b') = 10");
                assertEquals(2, dao.list(spaces).size());
                assertEquals(2, dao.stream(spaces).count());
                assertEquals(2, dao.count(Filters.expr("id > 0")));
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void expressionInsideAnAssignmentCannotHideTheGeneratedPredicate(final boolean configured) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two'), (3, 'three')");
                final ItemDao dao = configured
                        ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(ItemDao.class, source);
                final Condition second = Filters.expr("id = 2");
                final Condition value = Filters.gt("id", Filters.expr("1 // note\n + 1"));
                assertEquals(1, dao.update("name", value, second));
                assertEquals(List.of("one", "FALSE", "three"), dao.list(Filters.orderBy("id")).stream().map(item -> item.name).toList());
                assertThrows(IllegalArgumentException.class, () -> dao.delete(Filters.gt("id", Filters.expr("1 /* incomplete"))));
                assertEquals(3, dao.count(Filters.expr("id > 0")));
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void columnExpressionsMustNotHideTheRightSideOfAPredicate(final boolean configured) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two'), (3, 'three')");
                final ItemDao dao = configured
                        ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(ItemDao.class, source);
                final String commented = "id // note\n + 1";

                assertThrows(IllegalArgumentException.class, () -> dao.delete(Filters.eq(commented, Filters.expr("3"))));
                assertThrows(IllegalArgumentException.class, () -> dao.delete(Filters.between(commented, 3, 4)));
                assertThrows(IllegalArgumentException.class, () -> dao.delete(Filters.in(commented, List.of(3, 4))));
                assertThrows(IllegalArgumentException.class, () -> dao.update("name = 'other' // note", Filters.expr("'x'"), Filters.expr("id = 1")));
                assertEquals(3, dao.count(Filters.eq("LENGTH('a//b')", 4)));
                assertEquals(List.of("one", "two", "three"), dao.list(Filters.orderBy("id")).stream().map(item -> item.name).toList());
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void groupedQueriesKeepTheCompleteHavingPredicate(final boolean configured) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2), (3)");
                final ItemDao dao = configured
                        ? JdbcUtil.createDao(ItemDao.class, source, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(ItemDao.class, source);
                final Condition cond = Criteria.builder()
                        .where("id > 0")
                        .groupBy("id")
                        .having("id > 0 /* outer /* inner */ AND id = 4 */ AND id = 2")
                        .orderBy("id")
                        .build();
                assertEquals(List.of(2L), dao.list(List.of("id"), cond).stream().map(row -> row.id).toList());
                assertEquals(1, dao.count(cond));
                assertEquals(2L, dao.findFirst(List.of("id"), cond).get().id);
                assertEquals(List.of(2L), dao.stream(List.of("id"), cond).map(row -> row.id).toList());
                try (var pages = dao.paginate(List.of("id"), cond, 1, (q, previous) -> {
                }, (Jdbc.ResultExtractor<Long>) rs -> rs.next() ? rs.getLong(1) : null)) {
                    assertEquals(2L, pages.first().get());
                }
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(strings = { "and", "or", "where", "criteria", "bound", "negated", "quoted", "twoLiterals", "binary", "between", "notBetween", "in",
                "notIn", "binaryIn", "rows", "notRows", "scalar", "subQuery", "notSubQuery", "any", "some", "all", "exists", "notExists", "raw" })
        void compositePredicatesKeepTheirLiteralsAndBoundValues(final String form) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two'), (3, 'three')");
                final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source);
                final Condition literal = Filters.expr("id > 0 // note\n AND id = 2");
                final SubQuery sub = new SubQuery("dispatch_item", "id", Filters.and(literal, Filters.lt("id", 3L)));
                final Condition cond = switch (form) {
                    case "and" -> Filters.and(literal);
                    case "or" -> Filters.or(literal);
                    case "where" -> Filters.where(Filters.and(literal));
                    case "criteria" -> Criteria.builder().where(Filters.or(literal)).build();
                    case "bound" -> Filters.and(Filters.gt("id", 1L), Filters.or(literal, Filters.eq("id", 9L)));
                    case "quoted" -> Filters.and(Filters.eq("id", 2L), Filters.not(Filters.expr("name = 'a//b'")));
                    case "twoLiterals" -> Filters.and(Filters.expr("id > 0 // note\n AND id > 1"), Filters.expr("id < 4 // note\n AND id < 3"));
                    case "binary" -> Filters.eq("id", Filters.expr("1 // note\n + 1"));
                    case "between" -> Filters.between("id", Filters.expr("1 // note\n + 1"), 2L);
                    case "notBetween" -> Filters.notBetween("id", 0L, Filters.expr("0 // note\n + 1")).and(Filters.lt("id", 3L));
                    case "in" -> Filters.in("id", List.of(4L, Filters.expr("1 // note\n + 1"), 5L));
                    case "notIn" -> Filters.notIn("id", List.of(1L, Filters.expr("2 // note\n + 1")));
                    case "binaryIn" -> Filters.binary("id", Operator.IN, List.of(4L, Filters.expr("1 // note\n + 1"), 5L));
                    case "rows" -> new In(List.of("id", "name"), List.of(List.of(4L, "four"), List.of(Filters.expr("1 // note\n + 1"), Filters.expr("name"))));
                    case "notRows" -> new NotIn(List.of("id", "name"), List.of(List.of(1L, "one"), List.of(Filters.expr("2 // note\n + 1"), "three")));
                    case "scalar" -> Filters.eq("id", new SubQuery(Item.class, "id", literal));
                    case "subQuery" -> Filters.in("id", sub);
                    case "notSubQuery" -> Filters.notIn("id", new SubQuery("dispatch_item", "id", Filters.not(literal)));
                    case "any" -> Filters.eq("id", Filters.any(sub));
                    case "some" -> Filters.eq("id", Filters.some(sub));
                    case "all" -> Filters.eq("id", Filters.all(sub));
                    case "exists" -> Filters.and(Filters.exists(sub), Filters.eq("id", 2L));
                    case "notExists" -> Filters.and(Filters.notExists(new SubQuery("dispatch_item", "id", Filters.and(literal, Filters.eq("id", 4L)))),
                            Filters.eq("id", 2L));
                    case "raw" -> Filters.in("id", new SubQuery("SELECT id FROM dispatch_item WHERE id > 0 // note\n AND id = ?", List.of(2L)));
                    default -> Filters.not(Filters.expr("id > 0 /* outer /* inner */ AND id=1 */ AND id <> 2"));
                };
                final String originalSql = cond.toString();
                final List<?> bindings = cond.parameters();
                assertEquals(1, dao.update(Map.of("name", "changed"), cond));
                assertEquals(List.of("one", "changed", "three"), dao.list(Filters.orderBy("id")).stream().map(item -> item.name).toList());
                assertEquals(1, dao.count(cond));
                assertEquals(List.of(2L), dao.stream(cond).map(item -> item.id).toList());
                assertEquals(1, dao.delete(cond));
                assertEquals(List.of(1L, 3L), dao.list(Filters.orderBy("id")).stream().map(item -> item.id).toList());
                assertEquals(originalSql, cond.toString());
                assertEquals(bindings, cond.parameters());
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void annotatedOverloadsUseTheirOwnSql(final boolean named) throws SQLException {
            final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source());
            final List<String> projection = List.of("42");
            final Condition predicate = Filters.expr("1 = 1");

            assertEquals(42, named ? dao.prepareNamedQuery(projection, predicate) : dao.prepareQuery(projection, predicate));
        }

        @Tag("integration")
        @Test
        void invalidArgumentsAreRejectedBeforeLookingUpTheDialect() throws SQLException {
            final JdbcDataSource db = source();
            final AtomicInteger calls = new AtomicInteger();
            ROUTE.set(() -> {
                calls.incrementAndGet();
                return db;
            });
            try {
                final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, db);
                calls.set(0);
                final Condition ambiguous = Filters.expr("id > 0 // comment\n AND id = 2");
                assertThrows(IllegalArgumentException.class, () -> dao.list(List.of("id // comment"), (Condition) null));
                assertThrows(IllegalArgumentException.class, () -> dao.queryForString(" ", ambiguous));
                assertThrows(IllegalArgumentException.class, () -> dao.queryForSingleValue("name", ambiguous, (Class<String>) null));
                assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of(), ambiguous));
                assertThrows(IllegalArgumentException.class, () -> dao.update((Map<String, Object>) null, ambiguous));
                assertThrows(IllegalArgumentException.class, () -> dao.update(new Item(), List.of(), ambiguous));
                assertEquals(0, calls.get());
                assertNull(DaoUtil.pinnedDataSource(dao));
            } finally {
                ROUTE.remove();
            }
        }

        @Tag("integration")
        @Test
        void positionalInsertFailsBeforeLookingUpTheRouteOrGeneratingIds() throws SQLException {
            final JdbcDataSource source = source();
            final AtomicInteger calls = new AtomicInteger();
            ROUTE.set(() -> {
                calls.incrementAndGet();
                return source;
            });

            try (Connection connection = source.getConnection();
                 Statement statement = connection.createStatement()) {
                createSchema(statement, 11);
                final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, source);
                calls.set(0);
                final Item item = new Item();
                assertThrows(IllegalArgumentException.class, () -> dao.insert("INSERT INTO dispatch_item (id) VALUES (?)", item));
                assertEquals(0, calls.get());
                assertEquals(0, item.id);
                assertEquals(11L, dao.generateId(), "An invalid statement must not consume an ID");
            } finally {
                ROUTE.remove();
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void idGeneratorsAndTheirInsertShareOneRoute(final boolean batch) throws SQLException {
            final JdbcDataSource first = source();
            final JdbcDataSource second = source();
            final AtomicInteger calls = new AtomicInteger();
            ROUTE.set(() -> calls.getAndIncrement() == 0 ? first : second);

            try (Connection a = first.getConnection();
                 Connection b = second.getConnection();
                 Statement firstSetup = a.createStatement();
                 Statement secondSetup = b.createStatement()) {
                createSchema(firstSetup, 11);
                createSchema(secondSetup, 101);
                final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, first);
                calls.set(0);
                final Item item = new Item();

                if (batch) {
                    assertEquals(List.of(11L, 12L), dao.batchInsert(List.of(item, new Item()), 1));
                } else {
                    assertEquals(11L, dao.insert(item));
                }

                assertEquals(11L, item.id);
                assertEquals(1, calls.get());
                assertNull(DaoUtil.pinnedDataSource(dao));
                assertEquals(101L, dao.generateId(), "The next invocation resolves its own route");
            } finally {
                ROUTE.remove();
            }
        }

        @Tag("integration")
        @Test
        void allPagesUseTheRouteOfTheFirstStatement() throws SQLException {
            final JdbcDataSource first = source();
            final JdbcDataSource second = source();
            final AtomicInteger calls = new AtomicInteger();
            ROUTE.set(() -> calls.getAndIncrement() == 0 ? first : second);

            try (Connection a = first.getConnection();
                 Connection b = second.getConnection();
                 Statement firstSetup = a.createStatement();
                 Statement secondSetup = b.createStatement()) {
                createSchema(firstSetup, 11);
                createSchema(secondSetup, 101);
                firstSetup.execute("INSERT INTO dispatch_item (id) VALUES (1), (2)");
                secondSetup.execute("INSERT INTO dispatch_item (id) VALUES (100)");
                final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, first);
                calls.set(0);
                final Jdbc.ResultExtractor<List<Long>> ids = rs -> rs.next() ? List.of(rs.getLong(1)) : List.of();
                try (var pages = dao.paginate(List.of("id"), Filters.expr("id > ? ORDER BY id"), 1,
                        (query, previous) -> query.setLong(1, previous == null ? 0 : previous.get(0)), ids)) {
                    assertEquals(0, calls.get(), "The stream must select its first route lazily");
                    assertEquals(List.of(List.of(1L), List.of(2L)), pages.toList());
                    assertEquals(1, calls.get(), "The final empty page must use the same route, too");
                }
                assertNull(DaoUtil.pinnedDataSource(dao));
                assertEquals(101L, dao.generateId());
            } finally {
                ROUTE.remove();
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "E'O\\'Brien'", "e'O\\'Brien'", "q'[O'Brien]'", "NQ'!O'Brien!'" })
        void paginationRecognizesTheOuterOrderByAfterAnEscapedLiteral(final String literal) throws SQLException {
            final String product = literal.startsWith("E") || literal.startsWith("e") ? "PostgreSQL" : "Oracle";
            final SqlDialect dialect = SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of(product, "19")).build();
            final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source(), dialect);

            try (var pages = dao.paginate(Filters.expr("name <> " + literal + " ORDER BY id"), 2, (query, previous) -> {
            })) {
                assertNotNull(pages);
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(strings = { "count", "pinnedCount", "quotedCount", "quotedFirst", "findFirst", "paginate", "pinned" })
        void readsKeepTheSourceUsedForDialectDetectionOrAnEnclosingScope(final String operation) throws SQLException {
            final JdbcDataSource first = source();
            final JdbcDataSource second = source();
            final AtomicInteger calls = new AtomicInteger();
            final boolean pinned = operation.startsWith("pinned");
            ROUTE.set(() -> calls.getAndIncrement() == 0 && !pinned ? first : second);

            try (Connection a = first.getConnection();
                 Connection b = second.getConnection();
                 Statement firstSetup = a.createStatement();
                 Statement secondSetup = b.createStatement()) {
                createSchema(firstSetup, 11);
                createSchema(secondSetup, 101);
                firstSetup.execute("INSERT INTO dispatch_item (id) VALUES (1), (2)");
                secondSetup.execute("INSERT INTO dispatch_item (id) VALUES (100)");
                final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, first);
                calls.set(0);

                final Condition cond = Filters.expr("id > 0 /* outer /* inner */ AND id=3 */ ORDER BY id");
                switch (operation) {
                    case "count" -> assertEquals(2, dao.count(cond));
                    case "pinnedCount" -> assertEquals(2, DaoUtil.withPinnedDataSource(dao, first, () -> dao.count(cond)).intValue());
                    case "quotedCount" -> assertEquals(2, dao.count(Filters.expr("id > 0 AND 'path\\' IS NOT NULL ORDER BY id")));
                    case "quotedFirst" -> assertEquals(1L, dao.findFirst(Filters.expr("id > 0 AND E'path\\' IS NOT NULL ORDER BY id")).get().id);
                    case "findFirst" -> assertEquals(1, dao.findFirst(cond).get().id);
                    default -> {
                        final Jdbc.ResultExtractor<Long> firstId = rs -> rs.next() ? rs.getLong(1) : null;
                        try (var pages = pinned
                                ? DaoUtil.withPinnedDataSource(dao, first, () -> dao.paginate(Filters.expr("id > 0 ORDER BY id"), 1, (q, prev) -> {
                                }, firstId))
                                : dao.paginate(cond, 1, (q, prev) -> {
                                }, firstId)) {
                            assertNull(DaoUtil.pinnedDataSource(dao));
                            assertEquals(1L, pages.first().get());
                        }
                    }
                }
                assertEquals(pinned ? 0 : 1, calls.get());
                assertNull(DaoUtil.pinnedDataSource(dao));
            } finally {
                ROUTE.remove();
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(strings = { "list", "stream", "prepare", "named", "update", "delete", "column", "streamColumn", "idColumn", "pageColumn" })
        void dialectSpecificCommentsUseOneRouteForOrdinaryReadsAndWrites(final String operation) throws SQLException {
            final JdbcDataSource first = source();
            final JdbcDataSource second = source();
            final AtomicInteger calls = new AtomicInteger();
            ROUTE.set(() -> calls.getAndIncrement() == 0 ? first : second);

            try (Connection a = first.getConnection();
                 Connection b = second.getConnection();
                 Statement firstSetup = a.createStatement();
                 Statement secondSetup = b.createStatement()) {
                createSchema(firstSetup, 11);
                createSchema(secondSetup, 101);
                firstSetup.execute("INSERT INTO dispatch_item (id) VALUES (1), (2)");
                secondSetup.execute("INSERT INTO dispatch_item (id) VALUES (100)");
                final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, first);
                calls.set(0);

                final Condition cond = Filters.expr("id > 0 /* outer /* inner */ AND id=1 */ AND id=2");
                final String column = "E'path\\' || id";
                switch (operation) {
                    case "column" -> assertEquals("path\\2", dao.queryForString(column, Filters.eq("id", 2L)).get());
                    case "idColumn" -> assertEquals("path\\2", dao.queryForString(column, 2L).get());
                    case "streamColumn" -> {
                        try (var rows = dao.stream(List.of(column), Filters.eq("id", 2L), rs -> rs.getString(1))) {
                            assertEquals(0, calls.get());
                            assertEquals(List.of("path\\2"), rows.toList());
                        }
                    }
                    case "pageColumn" -> {
                        final Jdbc.ResultExtractor<String> text = rs -> rs.next() ? rs.getString(1) : null;
                        try (var pages = dao.paginate(List.of(column), Filters.expr("id = 2 ORDER BY id"), 2, (q, previous) -> {
                        }, text)) {
                            assertEquals("path\\2", pages.first().get());
                        }
                    }
                    case "list" -> assertEquals(2, dao.list(Filters.where(cond)).get(0).id);
                    case "stream" -> {
                        try (var rows = dao.stream(cond)) {
                            assertNull(DaoUtil.pinnedDataSource(dao));
                            assertEquals(2, rows.first().get().id);
                        }
                    }
                    case "prepare" -> {
                        try (PreparedQuery query = dao.prepareQuery(List.of("id"), cond)) {
                            assertEquals(List.of(2L), query.list(Long.class));
                        }
                    }
                    case "named" -> {
                        try (NamedQuery query = dao.prepareNamedQuery(List.of("id"), cond)) {
                            assertEquals(List.of(2L), query.list(Long.class));
                        }
                    }
                    case "update" -> assertEquals(1, dao.update(Map.of("name", "two"), cond));
                    default -> assertEquals(1, dao.delete(cond));
                }
                assertEquals(1, calls.get());
                assertNull(DaoUtil.pinnedDataSource(dao));
            } finally {
                ROUTE.remove();
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void preparedQueriesPreserveTheConditionAfterASlashComment(final boolean configured) throws SQLException {
            final JdbcDataSource ds = source();
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2), (3)");
                final ItemDao dao = configured
                        ? JdbcUtil.createDao(ItemDao.class, ds, SqlDialect.builder().productInfo(JdbcUtil.getDBProductInfo(conn)).build())
                        : JdbcUtil.createDao(ItemDao.class, ds);
                final Condition cond = Filters.expr("id > 0 // comment\n AND id = 2");
                try (PreparedQuery query = dao.prepareQuery(cond);
                     NamedQuery named = dao.prepareNamedQuery(cond)) {
                    assertEquals(List.of(2L), query.list(Item.class).stream().map(item -> item.id).toList());
                    assertEquals(List.of(2L), named.list(Item.class).stream().map(item -> item.id).toList());
                }
            }
        }

        @Tag("integration")
        @Test
        void lazyStreamUsesAnEnclosingRouteAndOtherwiseResolvesOnFirstRead() throws SQLException {
            final JdbcDataSource first = source();
            final JdbcDataSource second = source();
            final AtomicInteger calls = new AtomicInteger();
            ROUTE.set(() -> {
                calls.incrementAndGet();
                return second;
            });

            try (Connection a = first.getConnection();
                 Connection b = second.getConnection();
                 Statement firstSetup = a.createStatement();
                 Statement secondSetup = b.createStatement()) {
                createSchema(firstSetup, 11);
                createSchema(secondSetup, 101);
                firstSetup.execute("INSERT INTO dispatch_item (id) VALUES (1)");
                secondSetup.execute("INSERT INTO dispatch_item (id) VALUES (2)");
                final RoutedDao dao = JdbcUtil.createDao(RoutedDao.class, first);
                calls.set(0);
                final Condition cond = Filters.expr("id > 0");
                for (final String sql : List.of("id > 0", "id > 0 // note\n AND id = 2", "id > 0 /* outer /* inner */ */", "id > 0 /* a */ /* b */",
                        "'--\nX\r\n' = '--\nY\r\n'", "id > 0 -- a\r\n AND id > 0\r\n")) {
                    dao.stream(Filters.expr(sql)).close();
                    assertEquals(0, calls.get(), "A closed, unused stream must leave the route unresolved for " + sql);
                }
                final var projection = new ArrayList<>(List.of("id"));
                final Condition filtered = Filters.expr("id > 0 // note\n AND id < 3");
                try (var rows = DaoUtil.withPinnedDataSource(dao, first, () -> dao.stream(cond));
                     var pinned = DaoUtil.withPinnedDataSource(dao, first, () -> dao.stream(projection, filtered));
                     var other = dao.stream(List.of("id"), filtered, (Jdbc.RowMapper<Long>) rs -> rs.getLong(1))) {
                    projection.set(0, "name");
                    assertNull(DaoUtil.pinnedDataSource(dao));
                    assertEquals(0, calls.get());
                    assertEquals(1, rows.first().get().id);
                    assertEquals(1, pinned.first().get().id, "A deferred query uses the projection and route selected at creation");
                    assertEquals(0, calls.get());
                    assertEquals(2L, other.first().get());
                    assertEquals(1, calls.get());
                }
            } finally {
                ROUTE.remove();
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(strings = { "\n", "\r\n", "\r" })
        void h2SlashCommentCannotHideTheWritePredicate(final String end) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id, name) VALUES (1, 'one'), (2, 'two'), (3, 'three')");
                final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source);
                final Condition cond = Filters.expr("id > 0 // note" + end + " AND id = 2");
                assertEquals(1, dao.update(Map.of("name", "changed"), cond));
                assertEquals(List.of("one", "changed", "three"), dao.list(Filters.orderBy("id")).stream().map(item -> item.name).toList());
                assertEquals(1, dao.delete(cond));
                assertEquals(List.of(1L, 3L), dao.list(Filters.orderBy("id")).stream().map(item -> item.id).toList());
            }
        }

        @Tag("integration")
        @ParameterizedTest
        @ValueSource(strings = { "id > 0 /* unclosed", "id > 0 /* outer /* inner */ AND id = 2" })
        void h2RejectsUnterminatedBlockCommentsBeforeWrites(final String predicate) throws SQLException {
            final JdbcDataSource source = source();
            try (Connection conn = source.getConnection();
                 Statement stmt = conn.createStatement()) {
                createSchema(stmt, 11);
                stmt.executeUpdate("INSERT INTO dispatch_item (id) VALUES (1), (2)");
                final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source);
                assertThrows(IllegalArgumentException.class, () -> dao.delete(Filters.expr(predicate)));
                assertEquals(2, dao.count(Filters.expr("id > 0")));
            }
        }

        @ParameterizedTest
        @CsvSource(delimiter = '|', quoteCharacter = '~', value = { "MySQL|name <> $price$", "SQLite|id IN (SELECT e'path\\' FROM t)",
                "PostgreSQL|name <> $\u2603$O'Brien$\u2603$" })
        void paginationUsesTheConfiguredIdentifierAndStringDelimiters(final String product, final String predicate) throws SQLException {
            final SqlDialect dialect = SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of(product, "1")).build();
            final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source(), dialect);
            try (var pages = dao.paginate(Filters.expr(predicate + " ORDER BY id"), 2, (query, previous) -> {
            })) {
                assertNotNull(pages);
            }
        }

        private static JdbcDataSource source() {
            final JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:dispatch_" + UUID.randomUUID());
            return source;
        }

        private static void createSchema(final Statement statement, final int firstId) throws SQLException {
            statement.execute("CREATE TABLE dispatch_item (id BIGINT PRIMARY KEY, name VARCHAR(40))");
            statement.execute("CREATE SEQUENCE dispatch_ids START WITH " + firstId);
        }
    }

    // -------------------------------------------------------------------------
    // Default cache lifecycle gate (forked JVM shutdown-hook probe)
    // -------------------------------------------------------------------------

    @Nested
    class DefaultCacheGateTests {

        @TempDir
        Path directory;

        @Test
        void testDefaultCacheCreatedOnlyForAcceptedDaosWithEnabledCacheResult() throws Exception {
            final Path output = directory.resolve("dao-cache-gate-probe.log");
            final String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
            final List<String> command = new ArrayList<>();
            command.add(Path.of(System.getProperty("java.home"), "bin", executable).toString());
            command.addAll(List.of("-Xms16m", "-Xmx256m", "-XX:+UseSerialGC", "-XX:ActiveProcessorCount=2"));
            final List<String> runtimeArguments = ManagementFactory.getRuntimeMXBean().getInputArguments();
            for (int i = 0; i < runtimeArguments.size(); i++) {
                final String argument = runtimeArguments.get(i);
                if (argument.startsWith("--add-opens=") || argument.startsWith("--add-exports=")) {
                    command.add(argument);
                } else if (argument.equals("--add-opens") || argument.equals("--add-exports")) {
                    command.add(argument);
                    command.add(runtimeArguments.get(++i));
                }
            }
            command.addAll(List.of("-cp", System.getProperty("java.class.path"), DefaultCacheGateProbe.class.getName()));

            final Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();

            try {
                assertTrue(process.waitFor(60, TimeUnit.SECONDS), "Dao cache gate probe did not finish");
                assertEquals(0, process.exitValue(), () -> readOutput(output));
                assertTrue(readOutput(output).contains("DAO CACHE GATE PROBE PASSED"), () -> readOutput(output));
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            }
        }

        private static String readOutput(final Path output) {
            try {
                return Files.readString(output);
            } catch (final IOException e) {
                return e.toString();
            }
        }
    }

    public static final class DefaultCacheGateProbe {

        static final AtomicInteger counter = new AtomicInteger();

        @FunctionalInterface
        interface Step {
            void run() throws Exception;
        }

        public static class ProbeEntity {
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

        public static final class NoCapacityConstructorCache implements Jdbc.DaoCache {
            public NoCapacityConstructorCache(final String unused) {
            }

            @Override
            public Object get(final String defaultCacheKey, final Object daoProxy, final Object[] args,
                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                return null;
            }

            @Override
            public boolean put(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                return false;
            }

            @Override
            public boolean put(final String defaultCacheKey, final Object result, final long liveTime, final long maxIdleTime, final Object daoProxy,
                    final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                return false;
            }

            @Override
            public void update(final String defaultCacheKey, final Object result, final Object daoProxy, final Object[] args,
                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            }
        }

        public interface PlainDao extends UncheckedNonUpdateDao<ProbeEntity, PlainDao> {
            default String findName() {
                return "plain-result";
            }
        }

        public interface DisabledMethodCacheDao extends UncheckedNonUpdateDao<ProbeEntity, DisabledMethodCacheDao> {
            @CacheResult(enabled = false)
            default String findName() {
                return "fresh-result";
            }
        }

        @CacheResult(enabled = false)
        public interface DisabledClassCacheDao extends UncheckedNonUpdateDao<ProbeEntity, DisabledClassCacheDao> {
            default String findName() {
                return "fresh-result";
            }
        }

        @CacheResult(enabled = true, filter = "findOptedOut")
        public interface NoEffectiveCacheDao extends UncheckedNonUpdateDao<ProbeEntity, NoEffectiveCacheDao> {
            @CacheResult(enabled = false)
            default String findOptedOut() {
                return "fresh-result";
            }
        }

        public interface DisabledMethodRefreshDao extends UncheckedNonUpdateDao<ProbeEntity, DisabledMethodRefreshDao> {
            @RefreshCache(enabled = false)
            default int addName() {
                return 1;
            }
        }

        @RefreshCache(enabled = false)
        public interface DisabledClassRefreshDao extends UncheckedNonUpdateDao<ProbeEntity, DisabledClassRefreshDao> {
            default int addName() {
                return 1;
            }
        }

        @RefreshCache
        public interface RefreshOnlyDao extends UncheckedNonUpdateDao<ProbeEntity, RefreshOnlyDao> {
            default int addName() {
                return 1;
            }
        }

        public interface InvalidEnabledCacheDao extends UncheckedNonUpdateDao<ProbeEntity, InvalidEnabledCacheDao> {
            @CacheResult(enabled = true, maxLiveTimeMillis = -1)
            default String findName() {
                return "never-created";
            }
        }

        @Cache(impl = NoCapacityConstructorCache.class)
        @CacheResult(enabled = true)
        public interface MissingCacheConstructorDao extends UncheckedNonUpdateDao<ProbeEntity, MissingCacheConstructorDao> {
            default String findName() {
                return "never-created";
            }
        }

        @CacheResult(enabled = false)
        public interface MethodEnabledUnderDisabledClassDao extends UncheckedNonUpdateDao<ProbeEntity, MethodEnabledUnderDisabledClassDao> {
            @CacheResult(enabled = true)
            default String findValue() {
                return "value-" + counter.incrementAndGet();
            }
        }

        @CacheResult(enabled = true)
        public interface EnabledClassCacheDao extends UncheckedNonUpdateDao<ProbeEntity, EnabledClassCacheDao> {
            default String findValue() {
                return "value-" + counter.incrementAndGet();
            }
        }

        public interface RacingCacheDao extends UncheckedNonUpdateDao<ProbeEntity, RacingCacheDao> {
            @CacheResult(enabled = true)
            default String findValue() {
                return "value-" + counter.incrementAndGet();
            }
        }

        public interface PlanFailureCacheDao extends UncheckedReadOnlyCrudDao<ReadOnlyJoinEntityHelperIntegrationTest.RoUser, Long, PlanFailureCacheDao>,
                UncheckedReadOnlyCrudJoinEntityHelper<ReadOnlyJoinEntityHelperIntegrationTest.RoUser, Long, PlanFailureCacheDao> {
            @CacheResult(enabled = true)
            default String findValue() {
                return "value-" + counter.incrementAndGet();
            }
        }

        @SuppressWarnings("unchecked")
        private static void checkJoinPlanFailureCreatesNoCache() throws Exception {
            final Class<ReadOnlyJoinEntityHelperIntegrationTest.RoUser> entityClass = ReadOnlyJoinEntityHelperIntegrationTest.RoUser.class;
            final String tableName = "ro_join_user";
            final Map<String, JoinInfo> joinInfo = JoinInfo.getEntityJoinInfo(PlanFailureCacheDao.class, entityClass, tableName);
            final Field builderField = JoinInfo.class.getDeclaredField("planBuilder");
            builderField.setAccessible(true);
            final Map<JoinInfo, Object> builders = new IdentityHashMap<>();

            for (final JoinInfo info : joinInfo.values()) {
                builders.put(info, builderField.get(info));
                builderField.set(info, (com.landawn.abacus.util.function.Function<Dsl, Object>) dsl -> {
                    throw new IllegalStateException("injected join plan failure");
                });
            }

            try {
                assertNoCacheCreated("a cacheable DAO whose join plans cannot be built", () -> assertRejected(IllegalStateException.class,
                        "injected join plan failure", () -> DaoImpl.createDao(PlanFailureCacheDao.class, null, mock(DataSource.class), PSC, null, null, null)));
            } finally {
                for (final Map.Entry<JoinInfo, Object> entry : builders.entrySet()) {
                    builderField.set(entry.getKey(), entry.getValue());
                }
            }

            final int before = shutdownHookCount();
            final PlanFailureCacheDao dao = DaoImpl.createDao(PlanFailureCacheDao.class, null, mock(DataSource.class), PSC, null, null, null);
            assertCreatedCaches(1, before, "a cacheable join DAO whose plans can be built");
            assertCachedResult(dao.findValue(), dao.findValue());
        }

        public static void main(final String[] args) throws Exception {
            assertEquals("plain-result", DaoImpl.createDao(PlainDao.class, null, mock(DataSource.class), PSC, null, null, null).findName());

            assertNoCacheCreated("method-level @CacheResult(enabled = false)", () -> assertEquals("fresh-result",
                    DaoImpl.createDao(DisabledMethodCacheDao.class, null, mock(DataSource.class), PSC, null, null, null).findName()));
            assertNoCacheCreated("class-level @CacheResult(enabled = false)", () -> assertEquals("fresh-result",
                    DaoImpl.createDao(DisabledClassCacheDao.class, null, mock(DataSource.class), PSC, null, null, null).findName()));
            assertNoCacheCreated("all matching methods opt out", () -> assertEquals("fresh-result",
                    DaoImpl.createDao(NoEffectiveCacheDao.class, null, mock(DataSource.class), PSC, null, null, null).findOptedOut()));
            assertNoCacheCreated("method-level @RefreshCache(enabled = false)",
                    () -> assertEquals(1, DaoImpl.createDao(DisabledMethodRefreshDao.class, null, mock(DataSource.class), PSC, null, null, null).addName()));
            assertNoCacheCreated("class-level @RefreshCache(enabled = false)",
                    () -> assertEquals(1, DaoImpl.createDao(DisabledClassRefreshDao.class, null, mock(DataSource.class), PSC, null, null, null).addName()));

            assertNoCacheCreated("a rejected @RefreshCache-only DAO",
                    () -> assertRejected(UnsupportedOperationException.class, "none of them is annotated with @CacheResult",
                            () -> DaoImpl.createDao(RefreshOnlyDao.class, null, mock(DataSource.class), PSC, null, null, null)));
            assertNoCacheCreated("a DAO rejected for an invalid @CacheResult setting", () -> assertRejected(UnsupportedOperationException.class,
                    "maxLiveTimeMillis", () -> DaoImpl.createDao(InvalidEnabledCacheDao.class, null, mock(DataSource.class), PSC, null, null, null)));
            assertNoCacheCreated("a @Cache implementation without an (int, long) constructor",
                    () -> assertRejected(IllegalArgumentException.class, "must declare a constructor (int capacity, long evictDelay)",
                            () -> DaoImpl.createDao(MissingCacheConstructorDao.class, null, mock(DataSource.class), PSC, null, null, null)));
            checkJoinPlanFailureCreatesNoCache();

            int before = shutdownHookCount();
            final MethodEnabledUnderDisabledClassDao methodEnabledDao = DaoImpl.createDao(MethodEnabledUnderDisabledClassDao.class, null,
                    mock(DataSource.class), PSC, null, null, null);
            assertCreatedCaches(1, before, "a method-level @CacheResult(enabled = true) under a disabled type-level one");
            assertCachedResult(methodEnabledDao.findValue(), methodEnabledDao.findValue());

            before = shutdownHookCount();
            final EnabledClassCacheDao classEnabledDao = DaoImpl.createDao(EnabledClassCacheDao.class, null, mock(DataSource.class), PSC, null, null, null);
            assertCreatedCaches(1, before, "a class-level @CacheResult(enabled = true)");
            assertCachedResult(classEnabledDao.findValue(), classEnabledDao.findValue());

            final DataSource racingDataSource = mock(DataSource.class);
            final SqlMapper racingMapper = mock(SqlMapper.class);
            final AtomicBoolean competitorStarted = new AtomicBoolean();
            final AtomicReference<RacingCacheDao> competitor = new AtomicReference<>();
            Mockito.when(racingMapper.copy()).thenAnswer(invocation -> {
                if (competitorStarted.compareAndSet(false, true)) {
                    competitor.set(DaoImpl.createDao(RacingCacheDao.class, null, racingDataSource, PSC, racingMapper, null, null));
                }

                return new SqlMapper();
            });

            before = shutdownHookCount();
            final RacingCacheDao racingDao = DaoImpl.createDao(RacingCacheDao.class, null, racingDataSource, PSC, racingMapper, null, null);
            assertCreatedCaches(1, before, "a proxy discarded in favor of a concurrently published one");

            if (competitor.get() == null || racingDao != competitor.get()) {
                throw new AssertionError("The concurrently published proxy must be returned, got " + racingDao + " vs " + competitor.get());
            }

            assertCachedResult(racingDao.findValue(), racingDao.findValue());

            System.out.println("DAO CACHE GATE PROBE PASSED");
        }

        private static void assertEquals(final Object expected, final Object actual) {
            if (!expected.equals(actual)) {
                throw new AssertionError("Expected '" + expected + "' but got '" + actual + "'");
            }
        }

        private static void assertCachedResult(final String first, final String second) {
            if (!first.equals(second)) {
                throw new AssertionError("The second call must be served from the DAO cache, got '" + first + "' then '" + second + "'");
            }
        }

        private static void assertRejected(final Class<? extends Throwable> expectedType, final String expectedMessagePart, final Step creation) {
            try {
                creation.run();
            } catch (final Throwable e) {
                if (expectedType.isInstance(e) && String.valueOf(e.getMessage()).contains(expectedMessagePart)) {
                    return;
                }

                throw new AssertionError("Expected " + expectedType.getSimpleName() + " containing '" + expectedMessagePart + "'", e);
            }

            throw new AssertionError("Expected " + expectedType.getSimpleName() + " containing '" + expectedMessagePart + "', but the DAO was created");
        }

        private static void assertNoCacheCreated(final String scenario, final Step creation) throws Exception {
            final int before = shutdownHookCount();
            creation.run();
            assertCreatedCaches(0, before, scenario);
        }

        private static void assertCreatedCaches(final int expected, final int before, final String scenario) throws Exception {
            final int created = shutdownHookCount() - before;

            if (created != expected) {
                throw new AssertionError(
                        "Expected " + expected + " DefaultDaoCache pool(s) (shutdown hooks) to remain registered for " + scenario + ", got " + created);
            }
        }

        private static int shutdownHookCount() throws Exception {
            final Class<?> hooksClass = Class.forName("java.lang.ApplicationShutdownHooks");
            final Field hooksField = hooksClass.getDeclaredField("hooks");
            hooksField.setAccessible(true);

            synchronized (hooksClass) {
                return ((Map<?, ?>) hooksField.get(null)).size();
            }
        }
    }

    // -------------------------------------------------------------------------
    // Cache, JSON/Kryo copy serialization, override deduplication, and proxy behavior
    // -------------------------------------------------------------------------

    @Nested
    class CacheSerializationAndProxyTests {

        private JdbcDataSource h2;
        private Connection keeper;

        @BeforeEach
        void setUp() throws SQLException {
            h2 = new JdbcDataSource();
            h2.setURL("jdbc:h2:mem:dao_cache_ser_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            keeper = h2.getConnection();
            try (Statement st = keeper.createStatement()) {
                st.execute("CREATE TABLE cs_item (id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(64), code VARCHAR(64))");
                st.execute("CREATE TABLE \"cs#hash%tbl\" (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            }
        }

        @AfterEach
        void tearDown() throws SQLException {
            if (keeper != null) {
                try (Statement st = keeper.createStatement()) {
                    st.execute("SHUTDOWN");
                } finally {
                    keeper.close();
                }
            }
        }

        @SuppressWarnings("unchecked")
        private static <E extends Throwable> void sneakyThrow(final Throwable t) throws E {
            throw (E) t;
        }

        private static CsItem csItem(final Long id, final String name, final String code) {
            final CsItem item = new CsItem();
            item.setId(id);
            item.setName(name);
            item.setCode(code);
            return item;
        }

        @Table("cs_item")
        public static class CsItem {
            @Id
            private Long id;
            private String name;
            private String code;
            @JoinedBy("id=parentId")
            private List<CsChild> children;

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

            public String getCode() {
                return code;
            }

            public void setCode(final String code) {
                this.code = code;
            }

            public List<CsChild> getChildren() {
                return children;
            }

            public void setChildren(final List<CsChild> children) {
                this.children = children;
            }
        }

        @Table("cs_child")
        public static class CsChild {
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

        @Table("cs_other")
        public static class CsOther {
            @Id
            private Long id;

            public Long getId() {
                return id;
            }

            public void setId(final Long id) {
                this.id = id;
            }
        }

        @Table("cs_special")
        public static class CsSpecial {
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

        public static class CsAnimal {
            private long id;
            private String name;

            public CsAnimal() {
            }

            CsAnimal(final long id, final String name) {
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

        public static class CsDog extends CsAnimal {
            private String bark;

            public CsDog() {
            }

            CsDog(final long id, final String name) {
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

        public static class CsCat extends CsAnimal {
            private String meow;

            public CsCat() {
            }

            CsCat(final long id, final String name) {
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

        public enum ValueAnnotatedEnum {
            FIRST, SECOND;

            @JsonXmlValue
            public String code() {
                return "SAME";
            }
        }

        public enum FieldValueAnnotatedEnum {
            FIRST, SECOND;

            @JsonXmlValue
            public final String code = "SAME";
        }

        public enum ConstantSubclassValueAnnotatedEnum {
            A {
                @JsonXmlValue
                public String code() {
                    return "SAME";
                }
            },
            B
        }

        public enum PlainEnum {
            A, B
        }

        @JsonXmlConfig
        public enum JsonConfiguredEnum {
            A, B
        }

        public static final class JsonConfiguredEnumBean {
            private JsonConfiguredEnum value;

            public JsonConfiguredEnumBean() {
            }

            public JsonConfiguredEnumBean(final JsonConfiguredEnum value) {
                this.value = value;
            }

            public JsonConfiguredEnum getValue() {
                return value;
            }

            public void setValue(final JsonConfiguredEnum value) {
                this.value = value;
            }
        }

        public enum CollidingEnum {
            FIRST, SECOND;

            @Override
            public String toString() {
                return "same";
            }
        }

        public enum BodyToStringEnum {
            X {
                @Override
                public String toString() {
                    return "same";
                }
            },
            Y {
                @Override
                public String toString() {
                    return "same";
                }
            }
        }

        public static final class PlainNonBean {
            final String v;

            PlainNonBean(final String v) {
                this.v = v;
            }
        }

        @SuppressWarnings("rawtypes")
        public static final class PolymorphicEnumBean {
            private Enum value;

            public PolymorphicEnumBean() {
            }

            public PolymorphicEnumBean(final Enum value) {
                this.value = value;
            }

            public Enum getValue() {
                return value;
            }

            public void setValue(final Enum value) {
                this.value = value;
            }
        }

        public static final class CustomToStringEnumBean {
            private CollidingEnum value;

            public CustomToStringEnumBean() {
            }

            public CustomToStringEnumBean(final CollidingEnum value) {
                this.value = value;
            }

            public CollidingEnum getValue() {
                return value;
            }

            public void setValue(final CollidingEnum value) {
                this.value = value;
            }
        }

        public static final class ConstantBodyEnumBean {
            private BodyToStringEnum value;

            public ConstantBodyEnumBean() {
            }

            public ConstantBodyEnumBean(final BodyToStringEnum value) {
                this.value = value;
            }

            public BodyToStringEnum getValue() {
                return value;
            }

            public void setValue(final BodyToStringEnum value) {
                this.value = value;
            }
        }

        public static final class SafeEnumBean {
            private PlainEnum value;

            public SafeEnumBean() {
            }

            public SafeEnumBean(final PlainEnum value) {
                this.value = value;
            }

            public PlainEnum getValue() {
                return value;
            }

            public void setValue(final PlainEnum value) {
                this.value = value;
            }
        }

        public static final class MutableImmutable implements Immutable {
            final List<String> items;

            MutableImmutable(final List<String> items) {
                this.items = items;
            }
        }

        public static final class CustomBigDecimal extends BigDecimal {
            private static final long serialVersionUID = 1L;

            CustomBigDecimal(final String val) {
                super(val);
            }
        }

        static final class SharedNode {
            String name;

            SharedNode(final String name) {
                this.name = name;
            }
        }

        static final class WrapperNode {
            SharedNode child;

            WrapperNode(final SharedNode child) {
                this.child = child;
            }
        }

        public record ExplodingRecord(String value) {
            @Override
            public String value() {
                throw new AssertionError("fatal accessor error");
            }
        }

        interface MultiplyBoundedHolder {
            <T extends CsItem & Serializable> void accept(List<T> items);
        }

        public interface CsItemCrudDao extends CrudDao<CsItem, Long, CsItemCrudDao> {
        }

        @CacheResult
        public interface DefaultEnabledCacheDao extends NonUpdateCrudDao<CsItem, Long, DefaultEnabledCacheDao> {
            AtomicInteger CALLS = new AtomicInteger();

            @CacheResult(maxLiveTimeMillis = 60_000)
            default String findWithTtlOverride(final String key) {
                return key + "#" + CALLS.incrementAndGet();
            }

            @CacheResult(enabled = false)
            default String findOptedOut(final String key) {
                return key + "#" + CALLS.incrementAndGet();
            }

            default String findInherited(final String key) {
                return key + "#" + CALLS.incrementAndGet();
            }
        }

        public interface CachedContainerRowDao extends NonUpdateCrudDao<CsOther, Long, CachedContainerRowDao> {
            @CacheResult
            default Tuple3<List<CsItem>, List<CsOther>, Integer> tuple3Result() {
                return null;
            }

            @CacheResult
            default Pair<CsItem, CsOther> pairResult() {
                return null;
            }

            @CacheResult
            default Triple<CsOther, Integer, CsItem> tripleResult() {
                return null;
            }

            @CacheResult
            default Map.Entry<Long, CsItem> entryResult() {
                return null;
            }
        }

        @Table("cs_tagged_item")
        public static class CsTaggedItem {
            @Id
            private Long id;
            private ArrayList<Long> tags;

            public Long getId() {
                return id;
            }

            public void setId(final Long id) {
                this.id = id;
            }

            public ArrayList<Long> getTags() {
                return tags;
            }

            public void setTags(final ArrayList<Long> tags) {
                this.tags = tags;
            }
        }

        interface MappedSubtypeKeyDao extends NonUpdateCrudDao<CsTaggedItem, Long, MappedSubtypeKeyDao> {
            @CacheResult(serialization = CacheSerialization.JSON)
            @MappedByKey("tags")
            @Query("SELECT * FROM cs_tagged_item")
            Map<List<Long>, CsTaggedItem> mapByTags() throws SQLException;
        }

        interface PlainCsDao extends Dao<CsItem, PlainCsDao> {
        }

        public interface NonThrowingRefreshDao extends UncheckedNonUpdateCrudDao<CsItem, Long, NonThrowingRefreshDao> {
            @CacheResult
            default String cachedRead(final String k) {
                return "val:" + k;
            }

            @RefreshCache
            default void writeWithSneakyRefresh() {
            }
        }

        public interface JsonNullTreeDao extends NonUpdateCrudDao<CsItem, Long, JsonNullTreeDao> {
            Map<String, List<Map<String, Object>>> STORE = new HashMap<>();

            @CacheResult(serialization = CacheSerialization.JSON)
            default List<Map<String, Object>> rowsWithNullAndTimestamp(final String key) {
                return STORE.get(key);
            }
        }

        @CacheResult(enabled = true)
        public interface EncodedTableCacheDao extends UncheckedNonUpdateCrudDao<CsSpecial, Long, EncodedTableCacheDao> {
            @Query("SELECT name FROM \"cs#hash%tbl\" WHERE id = :id")
            String findCachedName(@Bind("id") long id);

            @RefreshCache
            @Query("INSERT INTO \"cs#hash%tbl\" (id, name) VALUES (:id, :name)")
            int insertRaw(@Bind("id") long id, @Bind("name") String name);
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

        public interface CsAnimalJsonCacheDao extends UncheckedNonUpdateCrudDao<CsItem, Long, CsAnimalJsonCacheDao>, GenericJsonCacheBase<CsAnimal> {
            @SuppressWarnings("unchecked")
            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<CsAnimal> getCachedAnimalList(final String key) {
                return (List<CsAnimal>) JSON_CACHE_SOURCE.get(key);
            }
        }

        public interface CsPerfLogDao extends UncheckedCrudDao<CsItem, Long, CsPerfLogDao> {
            @PerfLog(sqlPerfLogThresholdMillis = 7, maxSqlLogLength = 123, daoMethodPerfLogThresholdMillis = 0)
            @SqlLogEnabled(value = true, maxSqlLogLength = 321)
            @Query("SELECT count(*) FROM cs_item")
            int countAll();
        }

        static final AtomicInteger BRIDGE_HANDLER_BEFORE = new AtomicInteger();
        static final AtomicInteger BRIDGE_HANDLER_AFTER = new AtomicInteger();

        public static final class BridgeCountingHandler implements Jdbc.Handler<Object> {
            @Override
            public void beforeInvoke(final Object proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                BRIDGE_HANDLER_BEFORE.incrementAndGet();
            }

            @Override
            public void afterInvoke(final Object result, final Object proxy, final Object[] args,
                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                BRIDGE_HANDLER_AFTER.incrementAndGet();
            }
        }

        public interface ParentTemplateDao<E> {
            E findByIdTemplate(long id) throws SQLException;
        }

        public interface ChildTemplateDao extends CrudDao<CsItem, Long, ChildTemplateDao>, ParentTemplateDao<CsItem> {
            @Override
            @Handler(impl = BridgeCountingHandler.class, externalCallsOnly = true)
            @Query("SELECT id, name, code FROM cs_item WHERE id = ?")
            CsItem findByIdTemplate(long id) throws SQLException;
        }

        public interface OverriddenBuiltInGetDao extends NonUpdateCrudDao<CsItem, Long, OverriddenBuiltInGetDao> {
            @Override
            @CacheResult(enabled = true)
            Optional<CsItem> get(Long id) throws SQLException;
        }

        @CacheResult(enabled = true, filter = { "findName" })
        @RefreshCache(enabled = true, filter = { "batch", "save", "insert" })
        public interface TypeRefreshReadQueryDao extends NonUpdateCrudDao<CsItem, Long, TypeRefreshReadQueryDao> {
            @Query("SELECT name FROM cs_item WHERE id = ?")
            String findName(long id) throws SQLException;

            @Query("SELECT id, name, code FROM cs_item ORDER BY id")
            List<CsItem> batchFindAll() throws SQLException;

            @Query("SELECT COUNT(*) FROM cs_item")
            long saveReport() throws SQLException;

            @RefreshCache(enabled = true)
            @Query("SELECT COUNT(*) FROM cs_item")
            long explicitRefreshRead() throws SQLException;
        }

        @CacheResult(enabled = true, filter = { "get", "refresh", "batchRefresh", "insert", "save", "count" })
        public interface BroadCacheRefreshDao extends NonUpdateCrudDao<CsItem, Long, BroadCacheRefreshDao> {
        }

        @CacheResult(enabled = true, filter = { "insert" })
        @RefreshCache(enabled = true, filter = { "insert" })
        public interface WriteOnlyCacheFilterWithRefreshDao extends NonUpdateCrudDao<CsItem, Long, WriteOnlyCacheFilterWithRefreshDao> {
        }

        public interface ExplicitCachedWriteMethodDao extends NonUpdateCrudDao<CsItem, Long, ExplicitCachedWriteMethodDao> {
            @CacheResult(enabled = true)
            @Query("INSERT INTO cs_item (name) VALUES (:name)")
            Long addOne(@Bind("name") String name) throws SQLException;
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON, filter = { "list" })
        public interface JsonLimitCacheDao extends ReadOnlyCrudDao<CsItem, Long, JsonLimitCacheDao> {
        }

        static final AtomicInteger JSON_DATASET_CALLS = new AtomicInteger();

        public interface JsonDatasetCacheDao extends ReadOnlyCrudDao<CsItem, Long, JsonDatasetCacheDao> {
            private static Dataset sampleDataset() {
                return new RowDataset(ImmutableList.of("id"), ImmutableList.of(ImmutableList.of(42L)));
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default List<Dataset> listDatasets() {
                JSON_DATASET_CALLS.incrementAndGet();
                return new ArrayList<>(List.of(sampleDataset()));
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Map<String, Dataset> mapDatasets() {
                JSON_DATASET_CALLS.incrementAndGet();
                final Map<String, Dataset> m = new LinkedHashMap<>();
                m.put("k", sampleDataset());
                return m;
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Map<Dataset, String> mapKeyDatasets() {
                JSON_DATASET_CALLS.incrementAndGet();
                final Map<Dataset, String> m = new LinkedHashMap<>();
                m.put(sampleDataset(), "v");
                return m;
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Map<Object, Object> mapObjectKeyDatasets() {
                JSON_DATASET_CALLS.incrementAndGet();
                final Map<Object, Object> m = new LinkedHashMap<>();
                m.put(sampleDataset(), "v");
                return m;
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Map<List<Dataset>, String> mapListKeyDatasets() {
                JSON_DATASET_CALLS.incrementAndGet();
                final Map<List<Dataset>, String> m = new LinkedHashMap<>();
                m.put(new ArrayList<>(List.of(sampleDataset())), "v");
                return m;
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Dataset[] arrayDatasets() {
                JSON_DATASET_CALLS.incrementAndGet();
                return new Dataset[] { sampleDataset() };
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default Optional<Dataset> optionalDataset() {
                JSON_DATASET_CALLS.incrementAndGet();
                return Optional.of(sampleDataset());
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default u.Nullable<Dataset> nullableDataset() {
                JSON_DATASET_CALLS.incrementAndGet();
                return u.Nullable.of(sampleDataset());
            }

            @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
            default java.util.Optional<Dataset> jdkOptionalDataset() {
                JSON_DATASET_CALLS.incrementAndGet();
                return java.util.Optional.of(sampleDataset());
            }
        }

        @CacheResult(enabled = true, filter = { "^findName$" })
        @RefreshCache(enabled = true, filter = { "save$" })
        @Handler(impl = BridgeCountingHandler.class, filter = { "^findName$" })
        public interface DollarAnchorFilterDao extends NonUpdateCrudDao<CsItem, Long, DollarAnchorFilterDao> {
            @Query("SELECT name FROM cs_item WHERE id = ?")
            String findName(long id) throws SQLException;

            @Query("SELECT name FROM cs_item WHERE id = ?")
            String findNameExtra(long id) throws SQLException;
        }

        @Test
        void cacheResultEnabledByDefaultAndOptOutWorks() throws SQLException {
            DefaultEnabledCacheDao.CALLS.set(0);
            final DefaultEnabledCacheDao dao = JdbcUtil.createDao(DefaultEnabledCacheDao.class, mockDataSourceForDaoCreation(),
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

            assertEquals("a#1", dao.findInherited("a"));
            assertEquals("a#1", dao.findInherited("a"));

            assertEquals("b#2", dao.findWithTtlOverride("b"));
            assertEquals("b#2", dao.findWithTtlOverride("b"));

            assertEquals("c#3", dao.findOptedOut("c"));
            assertEquals("c#4", dao.findOptedOut("c"));
        }

        @Test
        @SuppressWarnings("unchecked")
        void collectCachedRowTypesRecursesIntoTupleTripleAndMapEntry() throws Exception {
            final Method cachedRowTypes = DaoImpl.class.getDeclaredMethod("cachedRowTypes", Method.class, Map.class);
            cachedRowTypes.setAccessible(true);

            for (final String name : List.of("tuple3Result", "pairResult", "tripleResult", "entryResult")) {
                final Method m = CachedContainerRowDao.class.getMethod(name);
                final Set<Class<?>> types = (Set<Class<?>>) cachedRowTypes.invoke(null, m, Map.of());
                assertTrue(types.contains(CsItem.class), name + " -> " + types);
                assertFalse(types.contains(Tuple3.class), name + " -> " + types);
                assertFalse(types.contains(Pair.class), name + " -> " + types);
                assertFalse(types.contains(Triple.class), name + " -> " + types);
                assertFalse(types.contains(Map.Entry.class), name + " -> " + types);
            }
        }

        @Test
        void isSafeJsonEnumPropertyRejectsJsonXmlValueEnums() throws Exception {
            final Class<?> bindingsClass = Class.forName(DaoImpl.class.getName() + "$CacheKeyBindings");
            final Method isSafe = bindingsClass.getDeclaredMethod("isSafeJsonEnumProperty", Class.class);
            isSafe.setAccessible(true);

            assertFalse((Boolean) isSafe.invoke(null, ValueAnnotatedEnum.class));
            assertFalse((Boolean) isSafe.invoke(null, FieldValueAnnotatedEnum.class));
            assertFalse((Boolean) isSafe.invoke(null, ConstantSubclassValueAnnotatedEnum.class));
        }

        @Test
        void jsonCacheReturnTypePreservesMappedByKeyGenericArguments() throws Exception {
            final Method jsonCacheReturnType = DaoImpl.class.getDeclaredMethod("jsonCacheReturnType", Method.class, Map.class, BeanInfo.class, String.class);
            jsonCacheReturnType.setAccessible(true);

            final Method m = MappedSubtypeKeyDao.class.getMethod("mapByTags");
            final BeanInfo entityInfo = ParserUtil.getBeanInfo(CsTaggedItem.class);
            final Type resolved = (Type) jsonCacheReturnType.invoke(null, m, Map.of(), entityInfo, "id");
            final ParameterizedType mapType = assertInstanceOf(ParameterizedType.class, resolved);
            final ParameterizedType keyType = assertInstanceOf(ParameterizedType.class, mapType.getActualTypeArguments()[0]);
            assertEquals(ArrayList.class, keyType.getRawType());
            assertEquals(Long.class, keyType.getActualTypeArguments()[0]);
            assertEquals(CsTaggedItem.class, mapType.getActualTypeArguments()[1]);
        }

        @Test
        void nullAndEmptyTableNamesReuseSameDaoProxy() throws SQLException {
            final DataSource ds = mockDataSourceForDaoCreation();
            final Dao<?, ?> d1 = JdbcUtil.createDao(PlainCsDao.class, ds, JdbcUtil.DaoCreationOptions.builder().targetTableName(null).build());
            final Dao<?, ?> d2 = JdbcUtil.createDao(PlainCsDao.class, ds, JdbcUtil.DaoCreationOptions.builder().targetTableName("").build());
            assertSame(d1, d2);
        }

        @Test
        void sneakySqlExceptionFromRefreshCacheTranslatesToUncheckedSqlException() {
            final Jdbc.DaoCache failingCache = new Jdbc.DaoCache() {
                @Override
                public Object get(final String k, final Object p, final Object[] a, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                    return null;
                }

                @Override
                public boolean put(final String k, final Object r, final Object p, final Object[] a,
                        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                    return true;
                }

                @Override
                public boolean put(final String k, final Object r, final long l, final long i, final Object p, final Object[] a,
                        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                    return true;
                }

                @Override
                public void update(final String k, final Object r, final Object p, final Object[] a,
                        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                    sneakyThrow(new SQLException("boom"));
                }

                @Override
                public void clear() {
                }
            };

            final NonThrowingRefreshDao dao = JdbcUtil.createDao(NonThrowingRefreshDao.class, h2,
                    JdbcUtil.DaoCreationOptions.builder().cache(failingCache).build());
            assertThrows(UncheckedSQLException.class, dao::writeWithSneakyRefresh);
        }

        @Test
        @SuppressWarnings("unchecked")
        void factoryContainerCopySerializerPreservesAliasing() throws Exception {
            final Class<?> factoryClass = Class.forName(DaoImpl.class.getName() + "$FactoryContainerCopySerializer");
            final Method install = factoryClass.getDeclaredMethod("install", Kryo.class);
            install.setAccessible(true);

            final Kryo kryo = new Kryo();
            kryo.setRegistrationRequired(false);
            install.invoke(null, kryo);
            kryo.register(SharedNode.class, new Serializer<SharedNode>() {
                @Override
                public void write(final Kryo k, final Output o, final SharedNode v) {
                }

                @Override
                public SharedNode read(final Kryo k, final Input i, final Class<? extends SharedNode> c) {
                    return null;
                }

                @Override
                public SharedNode copy(final Kryo k, final SharedNode original) {
                    return new SharedNode(original.name);
                }
            });
            kryo.register(WrapperNode.class, new Serializer<WrapperNode>() {
                @Override
                public void write(final Kryo k, final Output o, final WrapperNode v) {
                }

                @Override
                public WrapperNode read(final Kryo k, final Input i, final Class<? extends WrapperNode> c) {
                    return null;
                }

                @Override
                public WrapperNode copy(final Kryo k, final WrapperNode original) {
                    return new WrapperNode(k.copy(original.child));
                }
            });

            final SharedNode shared = new SharedNode("s");
            final WrapperNode wrapper = new WrapperNode(shared);
            final List<WrapperNode> copiedList = kryo.copy(List.of(wrapper, wrapper));
            assertSame(copiedList.get(0), copiedList.get(1));
            assertSame(copiedList.get(0).child, copiedList.get(1).child);

            final Map<String, WrapperNode> copiedMap = kryo.copy(Map.of("a", wrapper, "b", wrapper));
            assertSame(copiedMap.get("a"), copiedMap.get("b"));

            final List<Object> copiedSingleton = kryo.copy(List.of(Collections.singletonList(wrapper), wrapper));
            final List<WrapperNode> inner = (List<WrapperNode>) copiedSingleton.get(0);
            assertSame(inner.get(0), copiedSingleton.get(1));
        }

        @Test
        void omitsBoundFieldsAllowsBuiltInMultimapOnlyInAbacusUtilPackage() throws Exception {
            final Class<?> serializerClass = Class.forName(DaoImpl.class.getName() + "$UncacheableKeySerializer");
            final Method omitsBoundFields = serializerClass.getDeclaredMethod("omitsBoundFields", FieldSerializer.class);
            omitsBoundFields.setAccessible(true);

            final Kryo kryo = new Kryo();
            kryo.setRegistrationRequired(false);
            final FieldSerializer<ListMultimap> builtInSerializer = new FieldSerializer<>(kryo, ListMultimap.class);
            assertFalse((Boolean) omitsBoundFields.invoke(null, builtInSerializer));

            final class LocalTransientBean {
                private transient String hidden;

                @SuppressWarnings("unused")
                public String getHidden() {
                    return hidden;
                }
            }
            assertTrue((Boolean) omitsBoundFields.invoke(null, new FieldSerializer<>(kryo, LocalTransientBean.class)));
        }

        @Test
        void jsonContainerTreeCopyPreservesNullValuesAndIsolatesTimestamps() throws SQLException {
            final JsonNullTreeDao dao = JdbcUtil.createDao(JsonNullTreeDao.class, mockDataSourceForDaoCreation(),
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

            final Timestamp ts = Timestamp.valueOf("2026-01-02 03:04:05.123456789");
            final Map<String, Object> row = new LinkedHashMap<>();
            row.put("ts", ts);
            row.put("empty", null);
            final List<Map<String, Object>> source = new ArrayList<>();
            source.add(row);
            source.add(null);
            JsonNullTreeDao.STORE.put("rows", source);

            final List<Map<String, Object>> first = dao.rowsWithNullAndTimestamp("rows");
            assertSame(source, first);
            ts.setTime(0L);
            row.put("empty", "mutated");

            final List<Map<String, Object>> copy = dao.rowsWithNullAndTimestamp("rows");
            assertNotSame(source, copy);
            assertEquals(2, copy.size());
            assertNull(copy.get(1));
            assertNull(copy.get(0).get("empty"));
            final Timestamp copiedTs = assertInstanceOf(Timestamp.class, copy.get(0).get("ts"));
            assertEquals(123456789, copiedTs.getNanos());
            assertNotEquals(0L, copiedTs.getTime());
        }

        @Test
        @Tag("integration")
        void encodedTableNameCacheInvalidationOutsideAndInsideTransaction() throws SQLException {
            final Jdbc.DaoCache customCache = Jdbc.DaoCache.createByMap();
            final EncodedTableCacheDao cacheDao = JdbcUtil.createDao(EncodedTableCacheDao.class, h2,
                    JdbcUtil.DaoCreationOptions.builder().targetTableName("\"cs#hash%tbl\"").cache(customCache).build());

            cacheDao.insertRaw(1L, "initial");
            assertEquals("initial", cacheDao.findCachedName(1L));
            try (Statement st = keeper.createStatement()) {
                st.execute("UPDATE \"cs#hash%tbl\" SET name = 'updated-in-db' WHERE id = 1");
            }
            assertEquals("initial", cacheDao.findCachedName(1L));

            try (SqlTransaction tran = JdbcUtil.beginTransaction(h2)) {
                cacheDao.insertRaw(2L, "second");
                tran.commit();
            }

            assertEquals("updated-in-db", cacheDao.findCachedName(1L));
            assertEquals(DaoImpl.CacheGenerations.slotOf("CS#HASH%TBL"), DaoImpl.CacheGenerations.slotOf("cs#hash%tbl"));
            assertEquals(new DaoImpl.CacheUpdateKey(customCache, "CS#HASH%TBL"), new DaoImpl.CacheUpdateKey(customCache, "cs#hash%tbl"));
            assertEquals(new DaoImpl.CacheUpdateKey(customCache, "CS#HASH%TBL").hashCode(), new DaoImpl.CacheUpdateKey(customCache, "cs#hash%tbl").hashCode());
        }

        @Test
        void jsonCacheResolvesTypeVariablesNestedInGenericReturnTypeOfIntermediateInterface() {
            final CsAnimalJsonCacheDao dao = JdbcUtil.createDao(CsAnimalJsonCacheDao.class, h2);

            JSON_CACHE_SOURCE.put("list", new ArrayList<>(List.of(new CsDog(1, "rex"), new CsCat(2, "tom"))));
            final Map<String, CsAnimal> source = new LinkedHashMap<>();
            source.put("dog", new CsDog(3, "fido"));
            source.put("cat", new CsCat(4, "kitty"));
            JSON_CACHE_SOURCE.put("map", source);

            assertSame(JSON_CACHE_SOURCE.get("list"), dao.getCachedList("list"));
            assertSame(source, dao.getCachedMap("map"));

            for (int call = 0; call < 2; call++) {
                final List<?> list = dao.getCachedList("list");
                assertNotSame(JSON_CACHE_SOURCE.get("list"), list);
                assertEquals(2, list.size());
                assertEquals(CsAnimal.class, list.get(0).getClass(), "mixed elements read as the bound type");
                assertEquals(CsAnimal.class, list.get(1).getClass(), "mixed elements read as the bound type");
                assertEquals("rex", ((CsAnimal) list.get(0)).getName());
                assertEquals(2L, ((CsAnimal) list.get(1)).getId());

                final Map<String, ?> map = dao.getCachedMap("map");
                assertEquals(List.of("dog", "cat"), List.copyOf(map.keySet()));
                assertEquals(CsAnimal.class, map.get("dog").getClass(), "mixed values read as the bound type");
                assertEquals("kitty", ((CsAnimal) map.get("cat")).getName());
            }
        }

        @Test
        void jsonCacheKeepsUniformRuntimeSubclassOfBoundTypeVariable() {
            final CsAnimalJsonCacheDao dao = JdbcUtil.createDao(CsAnimalJsonCacheDao.class, h2);

            JSON_CACHE_SOURCE.put("dogs", new ArrayList<>(List.of(new CsDog(1, "rex"), new CsDog(2, "fido"))));
            final Map<String, CsAnimal> source = new LinkedHashMap<>();
            source.put("a", new CsCat(3, "tom"));
            source.put("b", new CsCat(4, "kitty"));
            JSON_CACHE_SOURCE.put("cats", source);
            JSON_CACHE_SOURCE.put("dog", new CsDog(5, "max"));
            JSON_CACHE_SOURCE.put("animal", new CsAnimal(6, "generic"));

            assertSame(JSON_CACHE_SOURCE.get("dogs"), dao.getCachedList("dogs"));
            assertSame(source, dao.getCachedMap("cats"));
            assertSame(JSON_CACHE_SOURCE.get("dog"), dao.getCachedOptional("dog").orElseThrow());
            assertSame(JSON_CACHE_SOURCE.get("animal"), dao.getCachedOptional("animal").orElseThrow());
            assertSame(JSON_CACHE_SOURCE.get("dogs"), dao.getCachedAnimalList("dogs"));

            for (int call = 0; call < 2; call++) {
                final List<?> list = dao.getCachedList("dogs");
                assertNotSame(JSON_CACHE_SOURCE.get("dogs"), list);
                assertEquals(2, list.size());
                assertEquals(CsDog.class, list.get(0).getClass());
                assertEquals(CsDog.class, list.get(1).getClass());
                assertEquals("woof", ((CsDog) list.get(0)).getBark());
                assertEquals("fido", ((CsDog) list.get(1)).getName());

                final Map<String, ?> map = dao.getCachedMap("cats");
                assertEquals(CsCat.class, map.get("a").getClass());
                assertEquals("meow", ((CsCat) map.get("b")).getMeow());

                final Object dog = dao.getCachedOptional("dog").orElseThrow();
                assertNotSame(JSON_CACHE_SOURCE.get("dog"), dog);
                assertEquals(CsDog.class, dog.getClass());
                assertEquals("woof", ((CsDog) dog).getBark());
                assertEquals(5L, ((CsDog) dog).getId());

                assertEquals(CsAnimal.class, dao.getCachedOptional("animal").orElseThrow().getClass());
                assertEquals("generic", dao.getCachedOptional("animal").orElseThrow().getName());

                final List<CsAnimal> direct = dao.getCachedAnimalList("dogs");
                assertEquals(CsAnimal.class, direct.get(0).getClass());
                assertEquals("rex", direct.get(0).getName());
            }

            assertTrue(dao.getCachedOptional("missing").isEmpty());
        }

        @Test
        void boundTypeVariableClassesCollectsNestedBindings() throws Exception {
            final TypeVariable<?> t = GenericJsonCacheBase.class.getTypeParameters()[0];
            final Type mapOfT = GenericJsonCacheBase.class.getMethod("getCachedMap", String.class).getGenericReturnType();

            assertEquals(Set.of(CsAnimal.class), DaoImpl.boundTypeVariableClasses(mapOfT, Map.of(t, CsAnimal.class)));
            assertTrue(DaoImpl.boundTypeVariableClasses(mapOfT, Map.of()).isEmpty());
            assertEquals(Set.of(CsChild.class),
                    DaoImpl.boundTypeVariableClasses(mapOfT, Map.of(t, CsItem.class.getDeclaredField("children").getGenericType())));
            assertTrue(DaoImpl.boundTypeVariableClasses(List.class, Map.of(t, CsAnimal.class)).isEmpty());
        }

        @Test
        void resolveBoundTypeDeeplySubstitutesNestedTypeVariables() throws Exception {
            final TypeVariable<?> t = GenericJsonCacheBase.class.getTypeParameters()[0];
            final Map<TypeVariable<?>, Type> bindings = Map.of(t, CsAnimal.class);

            final Type listOfT = GenericJsonCacheBase.class.getMethod("getCachedList", String.class).getGenericReturnType();
            final Type resolved = DaoImpl.resolveBoundTypeDeeply(listOfT, bindings);
            assertTrue(resolved instanceof ParameterizedType);
            assertEquals(List.class, ((ParameterizedType) resolved).getRawType());
            assertArrayEquals(new Type[] { CsAnimal.class }, ((ParameterizedType) resolved).getActualTypeArguments());
            assertEquals("java.util.List<" + CsAnimal.class.getName() + ">", resolved.getTypeName());
            assertEquals(CsAnimal.class, com.landawn.abacus.type.Type.of(resolved).elementType().javaType());

            assertSame(listOfT, DaoImpl.resolveBoundTypeDeeply(listOfT, Map.of()));
            final Type childList = CsItem.class.getDeclaredField("children").getGenericType();
            assertSame(childList, DaoImpl.resolveBoundTypeDeeply(childList, bindings));
        }

        @Test
        @Tag("integration")
        void perfLogAndSqlLogSettingsAreRestoredWhenMethodPerfLoggingThrows() {
            final AtomicBoolean armed = new AtomicBoolean();
            final Logger failingLogger = mock(Logger.class);
            when(failingLogger.isInfoEnabled()).thenAnswer(inv -> {
                if (armed.getAndSet(false)) {
                    throw new IllegalStateException("logger failure");
                }
                return false;
            });

            final CsPerfLogDao dao;
            try (MockedStatic<LoggerFactory> loggerFactory = mockStatic(LoggerFactory.class, Mockito.CALLS_REAL_METHODS)) {
                loggerFactory.when(() -> LoggerFactory.getLogger(CsPerfLogDao.class)).thenReturn(failingLogger);
                dao = JdbcUtil.createDao(CsPerfLogDao.class, h2);
            }

            final boolean priorSqlLogEnabled = JdbcUtil.isSqlLogEnabled();
            final int priorMaxSqlLogLength = JdbcUtil.sqlLogConfig().maxSqlLogLength;
            final long priorPerfThreshold = JdbcUtil.getSqlPerfLogThresholdMillis();
            final int priorMaxPerfSqlLogLength = JdbcUtil.sqlPerfLogConfig().maxSqlLogLength;

            assertEquals(0, dao.countAll());
            armed.set(true);
            assertEquals(0, dao.countAll());
            assertFalse(armed.get(), "The failing logger must have been invoked");

            assertEquals(priorSqlLogEnabled, JdbcUtil.isSqlLogEnabled());
            assertEquals(priorMaxSqlLogLength, JdbcUtil.sqlLogConfig().maxSqlLogLength);
            assertEquals(priorPerfThreshold, JdbcUtil.getSqlPerfLogThresholdMillis());
            assertEquals(priorMaxPerfSqlLogLength, JdbcUtil.sqlPerfLogConfig().maxSqlLogLength);
        }

        @Test
        @Tag("integration")
        void overrideDeduplicationAndBridgeAliasing_avoidsDoubleInterceptionAndSupportsParentTemplates() throws SQLException {
            try (Statement st = keeper.createStatement()) {
                st.execute("INSERT INTO cs_item (id, name, code) VALUES (1, 'alpha', 'A1')");
            }

            BRIDGE_HANDLER_BEFORE.set(0);
            BRIDGE_HANDLER_AFTER.set(0);

            final ChildTemplateDao childDao = JdbcUtil.createDao(ChildTemplateDao.class, h2);
            final ParentTemplateDao<CsItem> parentRef = childDao;

            final CsItem fromChild = childDao.findByIdTemplate(1L);
            assertNotNull(fromChild);
            assertEquals("alpha", fromChild.getName());
            assertEquals(1, BRIDGE_HANDLER_BEFORE.get());
            assertEquals(1, BRIDGE_HANDLER_AFTER.get());

            final CsItem fromParent = parentRef.findByIdTemplate(1L);
            assertNotNull(fromParent);
            assertEquals("alpha", fromParent.getName());
            assertEquals(2, BRIDGE_HANDLER_BEFORE.get());
            assertEquals(2, BRIDGE_HANDLER_AFTER.get());
        }

        @Test
        @Tag("integration")
        void overrideDeduplication_abstractReDeclarationOfBuiltInGetWithCacheResultWorks() throws SQLException {
            try (Statement st = keeper.createStatement()) {
                st.execute("INSERT INTO cs_item (id, name, code) VALUES (10, 'original', 'C1')");
            }

            final OverriddenBuiltInGetDao dao = JdbcUtil.createDao(OverriddenBuiltInGetDao.class, h2,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

            assertEquals("original", dao.get(10L).get().getName());

            try (Statement st = keeper.createStatement()) {
                st.execute("UPDATE cs_item SET name = 'updated' WHERE id = 10");
            }

            assertEquals("original", dao.get(10L).get().getName());
        }

        @Test
        @Tag("integration")
        void typeLevelRefreshCache_skipsCustomReadOnlySelectQuery() throws SQLException {
            try (Statement st = keeper.createStatement()) {
                st.execute("INSERT INTO cs_item (id, name, code) VALUES (1, 'v1', 'A')");
            }

            final TypeRefreshReadQueryDao dao = JdbcUtil.createDao(TypeRefreshReadQueryDao.class, h2,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

            assertEquals("v1", dao.findName(1L));

            try (Statement st = keeper.createStatement()) {
                st.execute("UPDATE cs_item SET name = 'v2' WHERE id = 1");
            }

            assertEquals(1, dao.batchFindAll().size());
            assertEquals(1L, dao.saveReport());
            assertEquals("v1", dao.findName(1L), "Read-only custom @Query must not inherit type-level @RefreshCache");

            assertEquals(1L, dao.explicitRefreshRead());
            assertEquals("v2", dao.findName(1L));
        }

        @Test
        @Tag("integration")
        void refreshAndBatchRefresh_bypassDaoCacheAndLocalThreadCache() throws SQLException {
            try (Statement st = keeper.createStatement()) {
                st.execute("INSERT INTO cs_item (id, name, code) VALUES (1, 'v1', 'C1'), (2, 'v1', 'C2')");
            }

            final BroadCacheRefreshDao dao = JdbcUtil.createDao(BroadCacheRefreshDao.class, h2,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

            final CsItem first = dao.get(1L).get();
            final CsItem second = dao.get(2L).get();
            assertEquals("v1", first.getName());
            assertEquals("v1", second.getName());

            try (Statement st = keeper.createStatement()) {
                st.execute("UPDATE cs_item SET name = 'v2' WHERE id IN (1, 2)");
            }

            assertEquals("v1", dao.get(1L).get().getName());
            assertTrue(dao.refresh(first));
            assertEquals("v2", first.getName());

            assertEquals(1, dao.batchRefresh(List.of(second)));
            assertEquals("v2", second.getName());

            try (JdbcUtil.DaoCacheScope ignored = JdbcUtil.openDaoCacheScope()) {
                assertEquals("v2", dao.get(1L).get().getName());

                try (Statement st = keeper.createStatement()) {
                    st.execute("UPDATE cs_item SET name = 'v3' WHERE id IN (1, 2)");
                }

                assertEquals("v2", dao.get(1L).get().getName());
                assertTrue(dao.refresh(first));
                assertEquals("v3", first.getName());
                assertEquals(1, dao.batchRefresh(List.of(second)));
                assertEquals("v3", second.getName());
            }
        }

        @Test
        void cacheKeyBindings_jsonModeRejectsNonBeansAndUnsafeEnumFields() throws Exception {
            final Class<?> bindingsClass = Class.forName(DaoImpl.class.getName() + "$CacheKeyBindings");
            final Constructor<?> ctor = bindingsClass.getDeclaredConstructor(boolean.class);
            ctor.setAccessible(true);
            final Method collect = bindingsClass.getDeclaredMethod("collect", Object.class, int.class);
            collect.setAccessible(true);

            for (final Object nonBean : List.of(Pair.of("a", "b"), Tuple.of("a", 1), Holder.of("x"), new AtomicReference<>("y"), new PlainNonBean("z"))) {
                final Object bindings = ctor.newInstance(true);
                assertFalse((boolean) collect.invoke(bindings, nonBean, 0), "Non-bean must be rejected in JSON key mode: " + nonBean.getClass().getName());
            }

            assertFalse((boolean) collect.invoke(ctor.newInstance(true), new PolymorphicEnumBean(PlainEnum.A), 0));
            assertFalse((boolean) collect.invoke(ctor.newInstance(true), new JsonConfiguredEnumBean(JsonConfiguredEnum.A), 0));
            assertFalse((boolean) collect.invoke(ctor.newInstance(true), new CustomToStringEnumBean(CollidingEnum.FIRST), 0));
            assertFalse((boolean) collect.invoke(ctor.newInstance(true), new ConstantBodyEnumBean(BodyToStringEnum.X), 0));
            assertTrue((boolean) collect.invoke(ctor.newInstance(true), new SafeEnumBean(PlainEnum.A), 0));
        }

        @Test
        void isImmutableCacheValue_explicitAllowlistRejectsMutableImmutableImplementations() throws Exception {
            final Method isImmutable = DaoImpl.class.getDeclaredMethod("isImmutableCacheValue", Object.class);
            isImmutable.setAccessible(true);

            assertTrue((boolean) isImmutable.invoke(null, new Object[] { null }));
            assertTrue((boolean) isImmutable.invoke(null, "abc"));
            assertTrue((boolean) isImmutable.invoke(null, 42L));
            assertTrue((boolean) isImmutable.invoke(null, BigInteger.TEN));
            assertTrue((boolean) isImmutable.invoke(null, BigDecimal.ONE));
            assertTrue((boolean) isImmutable.invoke(null, UUID.randomUUID()));
            assertTrue((boolean) isImmutable.invoke(null, PlainEnum.A));
            assertTrue((boolean) isImmutable.invoke(null, Optional.empty()));
            assertTrue((boolean) isImmutable.invoke(null, u.Nullable.empty()));
            assertTrue((boolean) isImmutable.invoke(null, u.Nullable.of(null)));
            assertTrue((boolean) isImmutable.invoke(null, java.util.Optional.empty()));
            assertTrue((boolean) isImmutable.invoke(null, u.OptionalInt.of(7)));
            assertTrue((boolean) isImmutable.invoke(null, u.OptionalLong.of(9L)));
            assertTrue((boolean) isImmutable.invoke(null, java.util.OptionalInt.of(3)));

            assertFalse((boolean) isImmutable.invoke(null, Optional.of(new ArrayList<>(List.of("a")))));
            assertFalse((boolean) isImmutable.invoke(null, u.Nullable.of("x")));
            assertFalse((boolean) isImmutable.invoke(null, new MutableImmutable(new ArrayList<>(List.of("x")))));
            assertFalse((boolean) isImmutable.invoke(null, new CustomBigDecimal("1.0")));
        }

        @Test
        @Tag("integration")
        void typeLevelCacheResultWildcard_skipsWritesWithoutPoisoningHasCacheResult() throws SQLException {
            final BroadCacheRefreshDao dao = JdbcUtil.createDao(BroadCacheRefreshDao.class, h2,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

            final Long id1 = dao.insert(csItem(null, "n1", "c1"));
            final Long id2 = dao.insert(csItem(null, "n2", "c2"));
            assertNotEquals(id1, id2);
            dao.save(csItem(null, "n3", "c3"));
            assertEquals(3, dao.count(Filters.alwaysTrue()));

            final DataSource ds = mockDataSourceForDaoCreation();
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(WriteOnlyCacheFilterWithRefreshDao.class, ds));
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ExplicitCachedWriteMethodDao.class, ds));
        }

        @Test
        @Tag("integration")
        void jsonCacheBypassesContainerOperandsWithoutChangingTheirBindingOrder() throws SQLException {
            class NumberSet extends AbstractSet<Number> {
                private final boolean alternate;
                private int iterations;

                NumberSet(final boolean alternate) {
                    this.alternate = alternate;
                }

                @Override
                public Iterator<Number> iterator() {
                    iterations++;
                    return (alternate ? (iterations % 2 == 1 ? List.<Number> of(1, 2L) : List.<Number> of(2L, 1)) : List.<Number> of(2, 1L)).iterator();
                }

                @Override
                public int size() {
                    return 2;
                }
            }

            try (MockedStatic<ParserFactory> parserFactory = mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS);
                 Statement st = keeper.createStatement()) {
                parserFactory.when(ParserFactory::isKryoParserAvailable).thenReturn(false);
                st.execute("INSERT INTO cs_item (id, code) VALUES (1, '[1, 2]'), (2, '[2, 1]')");
                final JsonLimitCacheDao dao = JdbcUtil.createDao(JsonLimitCacheDao.class, h2,
                        JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
                final NumberSet changing = new NumberSet(true);
                final NumberSet fixed = new NumberSet(false);
                assertEquals(1L, dao.list(Filters.eq("code", changing)).getFirst().getId());
                assertEquals(2L, dao.list(Filters.eq("code", fixed)).getFirst().getId());
                assertEquals(1, changing.iterations);
                assertEquals(1, fixed.iterations);
            }
        }

        @Test
        @Tag("integration")
        void cacheKeyBindings_jsonModeAcceptsCriteriaWithLimitAndKeepsDistinctCacheKeys() throws Exception {
            final Class<?> bindingsClass = Class.forName(DaoImpl.class.getName() + "$CacheKeyBindings");
            final Constructor<?> ctor = bindingsClass.getDeclaredConstructor(boolean.class);
            ctor.setAccessible(true);
            final Method collect = bindingsClass.getDeclaredMethod("collect", Object.class, int.class);
            collect.setAccessible(true);

            final Criteria c10 = Criteria.builder().where(Filters.eq("code", "A")).orderBy("id").limit(10).build();
            final Criteria c20 = Criteria.builder().where(Filters.eq("code", "A")).orderBy("id").limit(20).build();

            assertTrue((boolean) collect.invoke(ctor.newInstance(true), c10, 0));
            assertTrue((boolean) collect.invoke(ctor.newInstance(true), c20, 0));
            try (MockedStatic<ParserFactory> parserFactory = mockStatic(ParserFactory.class, Mockito.CALLS_REAL_METHODS)) {
                parserFactory.when(ParserFactory::isKryoParserAvailable).thenReturn(false);
                final String jsonKey10 = JdbcUtil.createCacheKey("cs_item", "JsonLimitCacheDao.list", "1", new Object[] { c10 }, JdbcUtil.logger);
                final String jsonKey20 = JdbcUtil.createCacheKey("cs_item", "JsonLimitCacheDao.list", "1", new Object[] { c20 }, JdbcUtil.logger);
                assertNotNull(jsonKey10);
                assertNotNull(jsonKey20);
                assertNotEquals(jsonKey10, jsonKey20, "Criteria with different Limit counts must produce distinct JSON cache keys");

                final Criteria cB10 = Criteria.builder().where(Filters.eq("code", "B")).orderBy("id").limit(10).build();
                assertNotEquals(jsonKey10, JdbcUtil.createCacheKey("cs_item", "JsonLimitCacheDao.list", "1", new Object[] { cB10 }, JdbcUtil.logger));
                assertNotEquals(
                        JdbcUtil.createCacheKey("cs_item", "JsonLimitCacheDao.list", "1", new Object[] { Filters.and(Filters.eq("code", "A")) },
                                JdbcUtil.logger),
                        JdbcUtil.createCacheKey("cs_item", "JsonLimitCacheDao.list", "1", new Object[] { Filters.and(Filters.eq("code", "B")) },
                                JdbcUtil.logger));
                assertNotEquals(
                        JdbcUtil.createCacheKey("cs_item", "JsonLimitCacheDao.list", "1", new Object[] { Filters.in("code", List.of("A")) }, JdbcUtil.logger),
                        JdbcUtil.createCacheKey("cs_item", "JsonLimitCacheDao.list", "1", new Object[] { Filters.in("code", List.of("B")) }, JdbcUtil.logger));
                assertNotEquals(JdbcUtil.createCacheKey("cs_item", "JsonLimitCacheDao.list", "1", new Object[] { List.of(c10) }, JdbcUtil.logger),
                        JdbcUtil.createCacheKey("cs_item", "JsonLimitCacheDao.list", "1", new Object[] { List.of(c20) }, JdbcUtil.logger));
                assertNotEquals(JdbcUtil.createCacheKey("cs_item", "JsonLimitCacheDao.list", "1", new Object[] { Map.of("k", c10) }, JdbcUtil.logger),
                        JdbcUtil.createCacheKey("cs_item", "JsonLimitCacheDao.list", "1", new Object[] { Map.of("k", c20) }, JdbcUtil.logger));
                assertNotEquals(JdbcUtil.createCacheKey("cs_item", "JsonLimitCacheDao.list", "1", new Object[] { java.util.Optional.of(c10) }, JdbcUtil.logger),
                        JdbcUtil.createCacheKey("cs_item", "JsonLimitCacheDao.list", "1", new Object[] { java.util.Optional.of(c20) }, JdbcUtil.logger));
                assertNotEquals(JdbcUtil.createCacheKey("cs_item", "JsonLimitCacheDao.list", "1", new Object[] { new Object[] { c10 } }, JdbcUtil.logger),
                        JdbcUtil.createCacheKey("cs_item", "JsonLimitCacheDao.list", "1", new Object[] { new Object[] { c20 } }, JdbcUtil.logger));

                try (Statement st = keeper.createStatement()) {
                    st.execute("INSERT INTO cs_item (id, name, code) VALUES (1, 'n1', 'A'), (2, 'n2', 'A'), (3, 'n3', 'A')");
                }
                final JsonLimitCacheDao jsonKeyDao = JdbcUtil.createDao(JsonLimitCacheDao.class, h2,
                        JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
                final Criteria limit1 = Criteria.builder().where(Filters.eq("code", "A")).orderBy("id").limit(1).build();
                final Criteria limit2 = Criteria.builder().where(Filters.eq("code", "A")).orderBy("id").limit(2).build();

                assertEquals(1, jsonKeyDao.list(limit1).size());
                assertEquals(2, jsonKeyDao.list(limit2).size());

                try (Statement st = keeper.createStatement()) {
                    st.execute("DELETE FROM cs_item");
                }
                assertEquals(1, jsonKeyDao.list(limit1).size());
                assertEquals(2, jsonKeyDao.list(limit2).size());
            }

            try (Statement st = keeper.createStatement()) {
                st.execute("INSERT INTO cs_item (id, name, code) VALUES (1, 'n1', 'A'), (2, 'n2', 'A'), (3, 'n3', 'A')");
            }
            final JsonLimitCacheDao dao = JdbcUtil.createDao(JsonLimitCacheDao.class, h2,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            final Criteria limit1 = Criteria.builder().where(Filters.eq("code", "A")).orderBy("id").limit(1).build();
            final Criteria limit2 = Criteria.builder().where(Filters.eq("code", "A")).orderBy("id").limit(2).build();

            assertEquals(1, dao.list(limit1).size());
            assertEquals(2, dao.list(limit2).size());

            try (Statement st = keeper.createStatement()) {
                st.execute("DELETE FROM cs_item");
            }
            assertEquals(1, dao.list(limit1).size());
            assertEquals(2, dao.list(limit2).size());
        }

        @Test
        void jsonCacheCopy_preservesDatasetColumnTypesInsideContainersAndHolders() {
            final JsonDatasetCacheDao dao = JdbcUtil.createDao(JsonDatasetCacheDao.class, h2,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

            JSON_DATASET_CALLS.set(0);
            final List<Dataset> listFirst = dao.listDatasets();
            assertEquals(1, JSON_DATASET_CALLS.get());
            final List<Dataset> listCached = dao.listDatasets();
            assertEquals(1, JSON_DATASET_CALLS.get());
            assertNotSame(listFirst.get(0), listCached.get(0));
            assertInstanceOf(Long.class, listCached.get(0).getColumn(0).get(0));
            assertEquals(42L, listCached.get(0).getColumn(0).get(0));

            JSON_DATASET_CALLS.set(0);
            final Map<String, Dataset> mapFirst = dao.mapDatasets();
            assertEquals(1, JSON_DATASET_CALLS.get());
            final Map<String, Dataset> mapCached = dao.mapDatasets();
            assertEquals(1, JSON_DATASET_CALLS.get());
            assertNotSame(mapFirst.get("k"), mapCached.get("k"));
            assertInstanceOf(Long.class, mapCached.get("k").getColumn(0).get(0));
            assertEquals(42L, mapCached.get("k").getColumn(0).get(0));

            JSON_DATASET_CALLS.set(0);
            final Map<Dataset, String> mapKeyFirst = dao.mapKeyDatasets();
            assertEquals(1, JSON_DATASET_CALLS.get());
            final Map<Dataset, String> mapKeyCached = dao.mapKeyDatasets();
            assertEquals(1, JSON_DATASET_CALLS.get());
            final Dataset origKey = mapKeyFirst.keySet().iterator().next();
            final Dataset cachedKey = mapKeyCached.keySet().iterator().next();
            assertNotSame(origKey, cachedKey);
            assertInstanceOf(Long.class, cachedKey.getColumn(0).get(0));
            assertEquals(42L, cachedKey.getColumn(0).get(0));
            assertEquals("v", mapKeyCached.get(cachedKey));
            assertEquals("v", mapKeyCached.get(origKey));

            JSON_DATASET_CALLS.set(0);
            final Map<Object, Object> mapObjKeyFirst = dao.mapObjectKeyDatasets();
            assertEquals(1, JSON_DATASET_CALLS.get());
            final Map<Object, Object> mapObjKeyCached = dao.mapObjectKeyDatasets();
            assertEquals(1, JSON_DATASET_CALLS.get());
            final Object origObjKey = mapObjKeyFirst.keySet().iterator().next();
            final Object cachedObjKey = mapObjKeyCached.keySet().iterator().next();
            assertInstanceOf(Dataset.class, cachedObjKey);
            assertNotSame(origObjKey, cachedObjKey);
            assertInstanceOf(Long.class, ((Dataset) cachedObjKey).getColumn(0).get(0));
            assertEquals(42L, ((Dataset) cachedObjKey).getColumn(0).get(0));
            assertEquals("v", mapObjKeyCached.get(cachedObjKey));
            assertEquals("v", mapObjKeyCached.get(origObjKey));

            JSON_DATASET_CALLS.set(0);
            final Map<List<Dataset>, String> mapListKeyFirst = dao.mapListKeyDatasets();
            assertEquals(1, JSON_DATASET_CALLS.get());
            final Map<List<Dataset>, String> mapListKeyCached = dao.mapListKeyDatasets();
            assertEquals(1, JSON_DATASET_CALLS.get());
            final List<Dataset> origListKey = mapListKeyFirst.keySet().iterator().next();
            final List<Dataset> cachedListKey = mapListKeyCached.keySet().iterator().next();
            assertNotSame(origListKey, cachedListKey);
            assertNotSame(origListKey.get(0), cachedListKey.get(0));
            assertInstanceOf(Long.class, cachedListKey.get(0).getColumn(0).get(0));
            assertEquals(42L, cachedListKey.get(0).getColumn(0).get(0));
            assertEquals("v", mapListKeyCached.get(cachedListKey));
            assertEquals("v", mapListKeyCached.get(origListKey));

            JSON_DATASET_CALLS.set(0);
            final Dataset[] arrFirst = dao.arrayDatasets();
            assertEquals(1, JSON_DATASET_CALLS.get());
            final Dataset[] arrCached = dao.arrayDatasets();
            assertEquals(1, JSON_DATASET_CALLS.get());
            assertNotSame(arrFirst[0], arrCached[0]);
            assertInstanceOf(Long.class, arrCached[0].getColumn(0).get(0));
            assertEquals(42L, arrCached[0].getColumn(0).get(0));

            JSON_DATASET_CALLS.set(0);
            final Optional<Dataset> optFirst = dao.optionalDataset();
            assertEquals(1, JSON_DATASET_CALLS.get());
            final Optional<Dataset> optCached = dao.optionalDataset();
            assertEquals(1, JSON_DATASET_CALLS.get());
            assertNotSame(optFirst.get(), optCached.get());
            assertInstanceOf(Long.class, optCached.get().getColumn(0).get(0));
            assertEquals(42L, optCached.get().getColumn(0).get(0));

            JSON_DATASET_CALLS.set(0);
            final Dataset nullable = dao.nullableDataset().get();
            final Dataset nullableCopy = dao.nullableDataset().get();
            assertNotSame(nullable, nullableCopy);
            assertEquals(42L, nullableCopy.getColumn(0).get(0));
            final Dataset optional = dao.jdkOptionalDataset().orElseThrow();
            final Dataset optionalCopy = dao.jdkOptionalDataset().orElseThrow();
            assertNotSame(optional, optionalCopy);
            assertEquals(42L, optionalCopy.getColumn(0).get(0));
            assertEquals(2, JSON_DATASET_CALLS.get());
        }

        @Test
        void classOf_resolvesMultiplyBoundedTypeVariableToFirstBound() throws Exception {
            final Method m = MultiplyBoundedHolder.class.getDeclaredMethod("accept", List.class);
            final Type elemType = ((ParameterizedType) m.getGenericParameterTypes()[0]).getActualTypeArguments()[0];

            final Method classOf = DaoImpl.class.getDeclaredMethod("classOf", Type.class, Map.class);
            classOf.setAccessible(true);
            assertEquals(CsItem.class, classOf.invoke(null, elemType, Map.of()));
        }

        @Test
        @Tag("integration")
        void daoCachePutReturningFalse_doesNotTriggerInvalidationOnConcurrentBump() throws SQLException {
            final AtomicInteger updateCalls = new AtomicInteger();
            final Jdbc.DaoCache rejectingCache = new Jdbc.DaoCache() {
                @Override
                public Object get(final String k, final Object p, final Object[] a, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                    return null;
                }

                @Override
                public boolean put(final String k, final Object r, final Object p, final Object[] a,
                        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                    DaoImpl.CacheGenerations.invalidating("cs_item");
                    return false;
                }

                @Override
                public boolean put(final String k, final Object r, final long l, final long i, final Object p, final Object[] a,
                        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                    DaoImpl.CacheGenerations.invalidating("cs_item");
                    return false;
                }

                @Override
                public void update(final String k, final Object r, final Object p, final Object[] a,
                        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> s) {
                    updateCalls.incrementAndGet();
                }
            };

            try (Statement st = keeper.createStatement()) {
                st.execute("INSERT INTO cs_item (id, name, code) VALUES (1, 'v1', 'A')");
            }

            final TypeRefreshReadQueryDao dao = JdbcUtil.createDao(TypeRefreshReadQueryDao.class, h2,
                    JdbcUtil.DaoCreationOptions.builder().cache(rejectingCache).build());
            assertEquals("v1", dao.findName(1L));
            assertEquals(0, updateCalls.get(), "When DaoCache.put returns false, invalidateStoredResult must not call update");
        }

        @Test
        @Tag("integration")
        void annotationFiltersWithRegexEndAnchorDollarSignMatchProperly() throws SQLException {
            try (Statement st = keeper.createStatement()) {
                st.execute("INSERT INTO cs_item (name, code) VALUES ('v1', 'A')");
            }

            BRIDGE_HANDLER_BEFORE.set(0);
            final DollarAnchorFilterDao dao = JdbcUtil.createDao(DollarAnchorFilterDao.class, h2,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());

            assertEquals("v1", dao.findName(1L));
            assertEquals(1, BRIDGE_HANDLER_BEFORE.get());

            try (Statement st = keeper.createStatement()) {
                st.execute("UPDATE cs_item SET name = 'v2' WHERE id = 1");
            }

            assertEquals("v1", dao.findName(1L));
            assertEquals(2, BRIDGE_HANDLER_BEFORE.get());

            assertEquals("v2", dao.findNameExtra(1L));
            assertEquals(2, BRIDGE_HANDLER_BEFORE.get());

            dao.save(csItem(null, "other", "B"));
            assertEquals("v2", dao.findName(1L));
        }

        @Test
        void recordCopySerializer_rethrowsErrorCauseUnwrapped() throws Exception {
            final Class<?> serializerClass = Class.forName(DaoImpl.class.getName() + "$RecordCopySerializer");
            final Constructor<?> ctor = serializerClass.getDeclaredConstructor(Class.class);
            ctor.setAccessible(true);
            final Object serializer = ctor.newInstance(ExplodingRecord.class);
            final Method copy = serializerClass.getDeclaredMethod("copy", Kryo.class, Object.class);
            copy.setAccessible(true);

            final Kryo kryo = new Kryo();
            final ExplodingRecord input = new ExplodingRecord("boom");

            final InvocationTargetException ite = assertThrows(InvocationTargetException.class, () -> copy.invoke(serializer, kryo, input));
            assertInstanceOf(AssertionError.class, ite.getCause());
            assertEquals("fatal accessor error", ite.getCause().getMessage());
        }

        @Test
        void invocationHandler_doesNotDebugLogObjectMethods() {
            final CsItemCrudDao dao = JdbcUtil.createDao(CsItemCrudDao.class, h2);
            final List<String> logged = new ArrayList<>();
            final org.apache.logging.log4j.core.appender.AbstractAppender appender = new org.apache.logging.log4j.core.appender.AbstractAppender(
                    "dao-object-method-log-capture", null, null, true, org.apache.logging.log4j.core.config.Property.EMPTY_ARRAY) {
                @Override
                public void append(final org.apache.logging.log4j.core.LogEvent event) {
                    final String msg = event.getMessage().getFormattedMessage();
                    if (msg.contains("Invoking Dao method")) {
                        logged.add(msg);
                    }
                }
            };
            final org.apache.logging.log4j.core.Logger logger = (org.apache.logging.log4j.core.Logger) org.apache.logging.log4j.LogManager
                    .getLogger(CsItemCrudDao.class);
            final org.apache.logging.log4j.Level prevLevel = logger.getLevel();
            appender.start();
            logger.addAppender(appender);
            logger.setLevel(org.apache.logging.log4j.Level.DEBUG);

            try {
                assertNotNull(dao.toString());
                assertTrue(dao.hashCode() != 0 || dao.hashCode() == 0);
                assertTrue(dao.equals(dao));
                assertEquals(List.of(), logged, "Object.class methods (toString/hashCode/equals) must not emit DAO invocation debug logs");
            } finally {
                logger.removeAppender(appender);
                logger.setLevel(prevLevel);
                appender.stop();
            }
        }
    }

    // ---- Comprehensive C1b branch coverage: proxy setup, annotations, pool eviction, JSON & Kryo cache copying ----

    @Table("c1b_item")
    public static class C1bItem {
        @Id
        private Long id;
        private String name;
        private String code;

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

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }
    }

    private static C1bItem c1bItem(final Long id, final String name, final String code) {
        final C1bItem item = new C1bItem();
        item.setId(id);
        item.setName(name);
        item.setCode(code);
        return item;
    }

    public interface CovariantBridgeParent<R> {
        R fetchCovariant() throws SQLException;
    }

    public interface CovariantBridgeDao extends Dao<C1bItem, CovariantBridgeDao>, CovariantBridgeParent<String> {
        @Override
        @Query("SELECT 'ok'")
        String fetchCovariant() throws SQLException;

        @Query("SELECT 1")
        int anotherMethod() throws SQLException;
    }

    @Cache(capacity = 16)
    public interface SuperCachedDao extends ReadOnlyDao<C1bItem, SuperCachedDao> {
    }

    @Cache(capacity = 32)
    public interface SubCachedDao extends SuperCachedDao {
        @CacheResult
        @Query("SELECT id, name FROM c1b_item")
        List<C1bItem> findAllCached() throws SQLException;
    }

    @RefreshCache
    public interface NonCacheableRefreshOnlyDao extends Dao<C1bItem, NonCacheableRefreshOnlyDao> {
    }

    @Cache(capacity = 8)
    public interface NonCacheableCacheOnlyDao extends Dao<C1bItem, NonCacheableCacheOnlyDao> {
    }

    public interface AbstractReDeclaredUncheckedDao extends UncheckedCrudDao<C1bItem, Long, AbstractReDeclaredUncheckedDao> {
        @Override
        PreparedQuery prepareQuery(String sql);
    }

    public interface SingleQueryDefaultMethodsDao extends Dao<C1bItem, SingleQueryDefaultMethodsDao> {
        @Query("SELECT 1")
        default int zeroArgDefaultWithQuery() {
            return 1;
        }

        @Query("SELECT 1")
        default int nonStringArrayDefaultWithQuery(final int x) {
            return x + 1;
        }
    }

    public interface BuiltInNameOverloadsDao extends CrudDao<C1bItem, Long, BuiltInNameOverloadsDao> {
        @Query("SELECT 1")
        int executor(int x) throws SQLException;

        @Query("SELECT 1")
        int targetEntityClass(int x) throws SQLException;

        @Query("SELECT 1")
        int targetTableName(int x) throws SQLException;

        @Query("SELECT 1")
        int targetDaoInterface(int x) throws SQLException;

        @Query("SELECT 1")
        int dataSource(int x) throws SQLException;

        @Query("SELECT 1")
        int dsl(int x) throws SQLException;

        @Query("SELECT 1")
        int sqlMapper(int x) throws SQLException;

        @Override
        @Query("SELECT 'tbl'")
        String targetTableName();
    }

    public interface UnannotatedPrepareQueryNameMismatchDao extends Dao<C1bItem, UnannotatedPrepareQueryNameMismatchDao> {
        PreparedQuery customPrepare(Collection<String> cols, Condition cond) throws SQLException;
    }

    public interface UnannotatedPrepareNamedQueryNameMismatchDao extends Dao<C1bItem, UnannotatedPrepareNamedQueryNameMismatchDao> {
        NamedQuery customPrepareNamed(Collection<String> cols, Condition cond) throws SQLException;
    }

    public interface NonDbAbstractAndAnnotationDao extends Dao<C1bItem, NonDbAbstractAndAnnotationDao> {
        @NonDBOperation
        @Query("SELECT 1")
        int abstractNonDbNoThrows();

        @NonDBOperation
        @RefreshCache(enabled = false)
        default String nonDbWithDisabledRefresh() {
            return "ok";
        }
    }

    public interface InvalidNonDbRepeatableHandlersDao extends Dao<C1bItem, InvalidNonDbRepeatableHandlersDao> {
        Jdbc.Handler<InvalidNonDbRepeatableHandlersDao> H1 = new Jdbc.Handler<>() {
        };
        Jdbc.Handler<InvalidNonDbRepeatableHandlersDao> H2 = new Jdbc.Handler<>() {
        };

        @NonDBOperation
        @Handler(qualifier = "H1")
        @Handler(qualifier = "H2")
        default String nonDbWithTwoHandlers() {
            return "bad";
        }
    }

    public interface RepeatableMethodHandlersOnlyDao extends Dao<C1bItem, RepeatableMethodHandlersOnlyDao> {
        AtomicInteger COUNT = new AtomicInteger();
        Jdbc.Handler<RepeatableMethodHandlersOnlyDao> H1 = new Jdbc.Handler<>() {
            @Override
            public void beforeInvoke(final RepeatableMethodHandlersOnlyDao targetDao, final Object[] args,
                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                COUNT.incrementAndGet();
            }
        };
        Jdbc.Handler<RepeatableMethodHandlersOnlyDao> H2 = new Jdbc.Handler<>() {
            @Override
            public void beforeInvoke(final RepeatableMethodHandlersOnlyDao targetDao, final Object[] args,
                    final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
                COUNT.incrementAndGet();
            }
        };

        @Handler(qualifier = "H1")
        @Handler(qualifier = "H2")
        default String runHandled() {
            return "handled";
        }
    }

    public interface TransactionalReturnTypeVariantsDao extends Dao<C1bItem, TransactionalReturnTypeVariantsDao> {
        @Transactional
        default u.Optional<String> txAbacusOptional() {
            return u.Optional.of("a");
        }

        @Transactional
        default u.Nullable<String> txAbacusNullable() {
            return u.Nullable.of("b");
        }

        @Transactional
        default java.util.Optional<String> txJdkOptional() {
            return java.util.Optional.of("c");
        }

        @Transactional
        default String txFinalString() {
            return "d";
        }
    }

    public interface GenericRefreshSuper<E> {
        boolean refresh(E entity) throws SQLException;
    }

    public interface OverriddenCrudRefreshDao extends CrudDao<C1bItem, Long, OverriddenCrudRefreshDao> {
        @Override
        default boolean refresh(final C1bItem entity) throws SQLException {
            return CrudDao.super.refresh(entity);
        }
    }

    public interface NonCrudRefreshVariantsDao extends Dao<C1bItem, NonCrudRefreshVariantsDao>, GenericRefreshSuper<C1bItem> {
        @Query("SELECT 1")
        boolean refresh() throws SQLException;

        @Override
        @Query("SELECT 1 FROM c1b_item WHERE id = :id")
        boolean refresh(C1bItem entity) throws SQLException;
    }

    public interface NullDataSourceRoutedCacheDao extends ReadOnlyDao<C1bItem, NullDataSourceRoutedCacheDao> {
        @Override
        default DataSource dataSource() {
            return null;
        }

        @CacheResult
        default String cachedWithNullDataSource(final String key) {
            return "val:" + key;
        }

        @Query("SELECT 1")
        int dataSource(int x) throws SQLException;
    }

    public interface CustomProjectionSetCacheDao extends ReadOnlyDao<C1bItem, CustomProjectionSetCacheDao> {
        AtomicInteger CALLS = new AtomicInteger();

        @Override
        @CacheResult
        default List<C1bItem> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            CALLS.incrementAndGet();
            return List.of();
        }
    }

    // ---- JSON & Kryo cache serialization fixtures ----

    public static class CustomPublicList<E> extends ArrayList<E> {
        public CustomPublicList() {
        }

        public CustomPublicList(final Collection<? extends E> c) {
            super(c);
        }
    }

    public static class StringKeyMap<V> extends HashMap<String, V> {
        public StringKeyMap() {
        }
    }

    public interface TaggedMapInterface<V> {
        V tagValue();
    }

    public static class TaggedHashMap<V> extends HashMap<String, V> implements TaggedMapInterface<V> {
        public TaggedHashMap() {
        }

        @Override
        public V tagValue() {
            return get("k");
        }
    }

    public static class GenericBox<V> {
        private V value;

        public GenericBox() {
        }

        public GenericBox(final V value) {
            this.value = value;
        }

        public V getValue() {
            return value;
        }

        public void setValue(final V value) {
            this.value = value;
        }
    }

    public abstract static class AbstractBox<V> {
        private V value;

        public V getValue() {
            return value;
        }

        public void setValue(final V value) {
            this.value = value;
        }
    }

    public static class ConcreteSubBox<V> extends AbstractBox<V> {
        public ConcreteSubBox() {
        }

        public ConcreteSubBox(final V value) {
            setValue(value);
        }
    }

    public interface BoxBeanInterface<V> {
        V getValue();

        void setValue(V value);
    }

    public static class BoxBeanImpl<V> implements BoxBeanInterface<V> {
        private V value;

        public BoxBeanImpl() {
        }

        public BoxBeanImpl(final V value) {
            this.value = value;
        }

        @Override
        public V getValue() {
            return value;
        }

        @Override
        public void setValue(final V value) {
            this.value = value;
        }
    }

    public static class ComparableLongHolder implements Comparable<Long> {
        private long value;

        public ComparableLongHolder() {
        }

        public ComparableLongHolder(final long value) {
            this.value = value;
        }

        public long getValue() {
            return value;
        }

        public void setValue(final long value) {
            this.value = value;
        }

        @Override
        public int compareTo(final Long o) {
            return Long.compare(value, o);
        }
    }

    public static class CustomSqlDateSubclass extends java.util.Date {
        public CustomSqlDateSubclass(final long time) {
            super(time);
        }
    }

    public static class CustomNonJavaTimeTemporal implements java.time.temporal.TemporalAccessor {
        private int marker = 7;

        public int getMarker() {
            return marker;
        }

        public void setMarker(final int marker) {
            this.marker = marker;
        }

        @Override
        public boolean isSupported(final java.time.temporal.TemporalField field) {
            return false;
        }

        @Override
        public long getLong(final java.time.temporal.TemporalField field) {
            throw new java.time.temporal.UnsupportedTemporalTypeException("unsupported");
        }
    }

    public static class CustomPriorityQueue<E> extends java.util.PriorityQueue<E> {
        public CustomPriorityQueue() {
            super();
        }

        public CustomPriorityQueue(final java.util.Comparator<? super E> comparator) {
            super(4, comparator);
        }
    }

    public static class CustomPriorityBlockingQueue<E> extends java.util.concurrent.PriorityBlockingQueue<E> {
        public CustomPriorityBlockingQueue() {
            super();
        }

        public CustomPriorityBlockingQueue(final java.util.Comparator<? super E> comparator) {
            super(4, comparator);
        }
    }

    public static class NonConstructibleBean {
        private final String label;

        private NonConstructibleBean(final String label) {
            this.label = label;
        }

        public static NonConstructibleBean of(final String label) {
            return new NonConstructibleBean(label);
        }

        public String getLabel() {
            return label;
        }
    }

    public static class AllPrimitivesContainer {
        private boolean flag;
        private byte bVal;
        private char cVal;
        private short sVal;
        private int iVal;
        private long lVal;
        private float fVal;
        private double weight;

        public AllPrimitivesContainer() {
        }

        public void setPrimitives(final boolean flag, final byte b, final char c, final short s, final int i, final long l, final float f, final double d) {
            this.flag = flag;
            this.bVal = b;
            this.cVal = c;
            this.sVal = s;
            this.iVal = i;
            this.lVal = l;
            this.fVal = f;
            this.weight = d;
        }
    }

    public record KryoEmptyContainerRecord(String nullable, List<String> emptyList, Map<String, String> emptyMap) {
    }

    public interface BoundContainerSuperDao<C> {
        @CacheResult(serialization = CacheSerialization.JSON)
        default C getBoundContainer() {
            return null;
        }
    }

    public interface JsonCacheBranchDao extends ReadOnlyDao<C1bItem, JsonCacheBranchDao>, BoundContainerSuperDao<List<String>> {
        @Override
        @CacheResult(serialization = CacheSerialization.JSON)
        default List<String> getBoundContainer() {
            return new ArrayList<>(List.of("x", "y"));
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default Iterable<C1bItem> getIterableItems() {
            return List.of(c1bItem(1L, "it", "C"));
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default StringKeyMap<C1bItem> getSingleParamMap() {
            final StringKeyMap<C1bItem> m = new StringKeyMap<>();
            m.put("a", c1bItem(1L, "m1", "C"));
            return m;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default TaggedMapInterface<C1bItem> getTaggedMap() {
            final TaggedHashMap<C1bItem> m = new TaggedHashMap<>();
            m.put("k", c1bItem(2L, "m2", "C"));
            return m;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default GenericBox<String> getConcreteBox() {
            return new GenericBox<>("hello");
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default AbstractBox<String> getAbstractBox() {
            return new ConcreteSubBox<>("abs");
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default BoxBeanInterface<String> getInterfaceBox() {
            return new BoxBeanImpl<>("itf");
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default Comparable<Long> getComparableBox() {
            return new ComparableLongHolder(99L);
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default com.landawn.abacus.util.ImmutableCollection<String> getImmutableCollectionDeque() {
            return com.landawn.abacus.util.ImmutableCollection.wrap(new ArrayDeque<>(List.of("d1", "d2")));
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default com.landawn.abacus.util.ImmutableSet<String> getImmutableSet() {
            return com.landawn.abacus.util.ImmutableSet.of("s1", "s2");
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default CustomPublicList<String> getPublicCustomList() {
            return new CustomPublicList<>(List.of("p1"));
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default Set<String> getConcurrentKeySetView() {
            final ConcurrentHashMap<String, Boolean> map = new ConcurrentHashMap<>();
            map.put("k1", Boolean.TRUE);
            return map.keySet();
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default java.util.PriorityQueue<String> getPriorityQueue(final boolean withComp) {
            final java.util.PriorityQueue<String> pq = withComp ? new java.util.PriorityQueue<>(java.util.Comparator.reverseOrder())
                    : new java.util.PriorityQueue<>();
            pq.add("b");
            pq.add("a");
            return pq;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default java.util.concurrent.PriorityBlockingQueue<String> getPriorityBlockingQueue(final boolean withComp) {
            final java.util.concurrent.PriorityBlockingQueue<String> pbq = withComp
                    ? new java.util.concurrent.PriorityBlockingQueue<>(4, java.util.Comparator.reverseOrder())
                    : new java.util.concurrent.PriorityBlockingQueue<>();
            pbq.add("b");
            pbq.add("a");
            return pbq;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default java.util.Queue<String> getCustomPqAsQueue() {
            final CustomPriorityQueue<String> pq = new CustomPriorityQueue<>(java.util.Comparator.reverseOrder());
            pq.add("a");
            pq.add("b");
            return pq;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default java.util.Queue<String> getCustomPbqAsQueue() {
            final CustomPriorityBlockingQueue<String> pq = new CustomPriorityBlockingQueue<>(java.util.Comparator.reverseOrder());
            pq.add("a");
            pq.add("b");
            return pq;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default List<Object> getMixedRuntimeObjects() {
            final C1bItem anon = new C1bItem() {
            };
            anon.setName("anon");
            return new ArrayList<>(List.of(c1bItem(1L, "real", "C"), anon, TimeUnit.SECONDS, new StringBuilder("sb")));
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default List<Object> getNestedUntypedArrayWithTimestamp() {
            return new ArrayList<>(Collections.singletonList((Object) new Object[] { new Timestamp(1234L), c1bItem(1L, "a", "C") }));
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default List<Object[]> getNestedTypedArrayWithTimestamp() {
            final List<Object[]> list = new ArrayList<>();
            list.add(new Object[] { new Timestamp(1234L), "x" });
            return list;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default Object getRootObjectHoldingArray() {
            return new Object[] { c1bItem(1L, "r", "C"), "plain" };
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default Object[] getRootMixedArrayWithTimestamp() {
            return new Object[] { new Timestamp(1234L), "x" };
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default Timestamp[] getRootHomogeneousTimestampArray() {
            return new Timestamp[] { new Timestamp(1234L) };
        }

        @SuppressWarnings("rawtypes")
        @CacheResult(serialization = CacheSerialization.JSON)
        default u.Optional getRawOptionalList() {
            return u.Optional.of(new ArrayList<>(List.of("a")));
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default u.Optional<Object[]> getOptionalHoldingArray(final boolean withBean) {
            return u.Optional.of(withBean ? new Object[] { c1bItem(1L, "b", "C"), "s" } : new Object[] { "plain" });
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default Map<String, u.Optional<String>> getMapWithNullKeyAndNullOptionalValue() {
            final Map<String, u.Optional<String>> map = new LinkedHashMap<>();
            map.put(null, null);
            map.put("k", u.Optional.of("v"));
            return map;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default com.landawn.abacus.util.ImmutableSortedSet<String> getImmutableSortedSet() {
            final java.util.TreeSet<String> ts = new java.util.TreeSet<>(java.util.Comparator.reverseOrder());
            ts.add("a");
            ts.add("b");
            return com.landawn.abacus.util.ImmutableSortedSet.wrap(ts);
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default java.util.Queue<String> getCheckedStringQueue() {
            final java.util.Queue<String> q = Collections.checkedQueue(new ArrayDeque<>(), String.class);
            q.add("q1");
            return q;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default java.util.Queue<Object> getCheckedObjectQueue() {
            final java.util.Queue<Object> q = Collections.checkedQueue(new ArrayDeque<>(), Object.class);
            q.add("q2");
            return q;
        }

        @SuppressWarnings("rawtypes")
        @CacheResult(serialization = CacheSerialization.JSON)
        default java.util.Queue getRawCheckedQueue() {
            final java.util.Queue<String> q = Collections.checkedQueue(new ArrayDeque<>(), String.class);
            q.add("q3");
            return q;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default java.util.Queue<String> getLifoAsQueue() {
            final java.util.Queue<String> q = Collections.asLifoQueue(new ArrayDeque<>());
            q.add("a");
            q.add("b");
            return q;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default Collection<String> getLifoAsCollection() {
            final java.util.Queue<String> q = Collections.asLifoQueue(new ArrayDeque<>());
            q.add("a");
            q.add("b");
            return q;
        }

        @SuppressWarnings("rawtypes")
        @CacheResult(serialization = CacheSerialization.JSON)
        default Map getRawMapWithNullKey() {
            final Map<Object, Object> m = new LinkedHashMap<>();
            m.put(null, "v");
            return m;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default StringKeyMap<String> getSingleParamMapWithNullKey() {
            final StringKeyMap<String> m = new StringKeyMap<>();
            m.put(null, "v");
            return m;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default Map<CharSequence, Object> getCharSequenceKeyMap() {
            final Map<CharSequence, Object> m = new LinkedHashMap<>();
            m.put("cs", new Timestamp(1234L));
            return m;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default Map<java.util.Date, String> getDateKeysMap() {
            final Map<java.util.Date, String> m = new LinkedHashMap<>();
            m.put(new java.sql.Date(1000L), "sqlDate");
            m.put(new java.util.Date(1234L), "utilDate");
            m.put(new CustomSqlDateSubclass(5678L), "customDate");
            return m;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default List<Object> getDateTimeVariants() {
            final java.util.Calendar cal = java.util.Calendar.getInstance();
            return new ArrayList<>(List.of(new java.util.Date(1000L), new java.sql.Date(2000L), new java.sql.Time(3000L), new Timestamp(4000L),
                    new CustomSqlDateSubclass(5000L), cal, java.time.LocalDate.of(2025, 1, 2), java.time.Duration.ofSeconds(5), java.time.ZoneId.of("UTC"),
                    new CustomNonJavaTimeTemporal()));
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default u.Optional<Object> getOptionalNonConstructibleBean() {
            return u.Optional.of(NonConstructibleBean.of("nc"));
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default u.Optional<Collection<String>> getOptionalLinkedSet() {
            return u.Optional.of(new java.util.LinkedHashSet<>(List.of("a", "b")));
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default u.Optional<Map<String, Integer>> getOptionalLinkedMap() {
            final Map<String, Integer> m = new LinkedHashMap<>();
            m.put("a", 1);
            return u.Optional.of(m);
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default u.Optional<StringKeyMap<Integer>> getOptionalSingleParamMap() {
            final StringKeyMap<Integer> m = new StringKeyMap<>();
            m.put("a", 1);
            return u.Optional.of(m);
        }

        @SuppressWarnings("rawtypes")
        @CacheResult(serialization = CacheSerialization.JSON)
        default java.util.EnumMap getRawEnumMap() {
            final java.util.EnumMap<TimeUnit, String> m = new java.util.EnumMap<>(TimeUnit.class);
            m.put(TimeUnit.SECONDS, "s");
            return m;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default Map<TimeUnit, String> getTypedEnumMap() {
            final java.util.EnumMap<TimeUnit, String> m = new java.util.EnumMap<>(TimeUnit.class);
            m.put(TimeUnit.MILLISECONDS, "ms");
            return m;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default Object getObjectEnumMap() {
            final java.util.EnumMap<TimeUnit, String> m = new java.util.EnumMap<>(TimeUnit.class);
            m.put(TimeUnit.MINUTES, "m");
            return m;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default String cachedByEnumOrNullArg(final Object arg) {
            return "arg:" + arg;
        }

        @CacheResult(serialization = CacheSerialization.JSON)
        default Jdbc.OutParamResult getJsonOutParamResult() {
            final List<Jdbc.OutParam> params = List.of(new Jdbc.OutParam(1, "m", Types.OTHER, null, 0), new Jdbc.OutParam(2, "arr", Types.OTHER, null, 0),
                    new Jdbc.OutParam(3, "opt", Types.OTHER, null, 0));
            final Map<Object, Object> outVals = new LinkedHashMap<>();
            outVals.put(1, new LinkedHashMap<>(Map.of("k", "v")));
            outVals.put("m", outVals.get(1));
            outVals.put(2, new Object[] { "e1", "e2" });
            outVals.put("arr", outVals.get(2));
            outVals.put(3, u.Optional.of("held"));
            outVals.put("opt", outVals.get(3));
            return new Jdbc.OutParamResult(params, outVals);
        }
    }

    public interface KryoCacheBranchDao extends ReadOnlyDao<C1bItem, KryoCacheBranchDao> {
        @CacheResult(serialization = CacheSerialization.KRYO)
        default String keyWithMultimap(final Object arg) {
            return "mm:" + arg;
        }

        @CacheResult(serialization = CacheSerialization.KRYO)
        default KryoEmptyContainerRecord getEmptyContainerRecord() {
            return new KryoEmptyContainerRecord(null, Collections.emptyList(), Collections.emptyMap());
        }

        @CacheResult(serialization = CacheSerialization.KRYO)
        default List<List<String>> getTwoSubLists() {
            final List<String> base = new ArrayList<>(List.of("a", "b", "c"));
            return List.of(base.subList(0, 1), base.subList(1, 3));
        }
    }

    @Nested
    class C1bBranchCoverageTests {

        @Test
        void getOrCreateDao_coversBridgesCacheAnnotationsOverloadsNonDbHandlersAndObjectProxyMethods() throws Throwable {
            final DataSource ds = mock(DataSource.class);

            // L10061: covariant bridge on interface with multiple methods
            assertNotNull(JdbcUtil.createDao(CovariantBridgeDao.class, ds));

            // L10335: @Cache on both subinterface and superinterface
            assertNotNull(JdbcUtil.createDao(SubCachedDao.class, ds));

            // L10376: non-cacheable DAO with @RefreshCache alone and @Cache alone
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NonCacheableRefreshOnlyDao.class, ds));
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NonCacheableCacheOnlyDao.class, ds));

            // L10461: abstract re-declaration with multiple built-in aliases
            assertNotNull(JdbcUtil.createDao(AbstractReDeclaredUncheckedDao.class, ds));

            // L10520: default methods with single @Query and 0 params / non-String[] last param
            final SingleQueryDefaultMethodsDao singleDefaultDao = JdbcUtil.createDao(SingleQueryDefaultMethodsDao.class, ds);
            assertEquals(1, singleDefaultDao.zeroArgDefaultWithQuery());
            assertEquals(6, singleDefaultDao.nonStringArrayDefaultWithQuery(5));

            // L10638-10654 & L13024: built-in method name overloads + abstract @Query targetTableName without @NonDBOperation
            assertNotNull(JdbcUtil.createDao(BuiltInNameOverloadsDao.class, ds));
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(UnannotatedPrepareQueryNameMismatchDao.class, ds));
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(UnannotatedPrepareNamedQueryNameMismatchDao.class, ds));

            // L12182, L12952, L12956: @NonDBOperation abstract without throws, @RefreshCache(enabled=false), repeatable @Handlers
            final NonDbAbstractAndAnnotationDao nonDbDao = JdbcUtil.createDao(NonDbAbstractAndAnnotationDao.class, ds);
            assertEquals("ok", nonDbDao.nonDbWithDisabledRefresh());
            assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidNonDbRepeatableHandlersDao.class, ds));

            // L13687: repeatable @Handlers on method with no class-level @Handler
            RepeatableMethodHandlersOnlyDao.COUNT.set(0);
            final RepeatableMethodHandlersOnlyDao repeatableDao = JdbcUtil.createDao(RepeatableMethodHandlersOnlyDao.class, ds);
            assertEquals("handled", repeatableDao.runHandled());
            assertEquals(2, RepeatableMethodHandlersOnlyDao.COUNT.get());

            // L12993: @Transactional default methods returning u.Optional, u.Nullable, java.util.Optional, String
            final JdbcDataSource txDs = new JdbcDataSource();
            txDs.setURL("jdbc:h2:mem:c1b_tx_ret_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            try (Connection conn = txDs.getConnection();
                 Statement st = conn.createStatement()) {
                final TransactionalReturnTypeVariantsDao txDao = JdbcUtil.createDao(TransactionalReturnTypeVariantsDao.class, txDs);
                assertEquals(u.Optional.of("a"), txDao.txAbacusOptional());
                assertEquals(u.Nullable.of("b"), txDao.txAbacusNullable());
                assertEquals(java.util.Optional.of("c"), txDao.txJdkOptional());
                assertEquals("d", txDao.txFinalString());
                st.execute("SHUTDOWN");
            }

            // L13033-13034: overridden CrudDao.refresh, non-CRUD refresh(), and generic bridge refresh(CsItem)
            assertNotNull(JdbcUtil.createDao(OverriddenCrudRefreshDao.class, ds));
            assertNotNull(JdbcUtil.createDao(NonCrudRefreshVariantsDao.class, ds));

            // L13154: dataSource-overriding DAO with configured H2 dialect (limits.syntax() != null)
            final SqlDialect h2Dialect = PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("H2", "2")).build();
            assertNotNull(JdbcUtil.createDao(NullDataSourceRoutedCacheDao.class, ds, h2Dialect));

            // L13461, L13501, L13765: dataSource() returning null with @CacheResult + custom dataSource(int)
            final NullDataSourceRoutedCacheDao nullDsDao = JdbcUtil.createDao(NullDataSourceRoutedCacheDao.class, ds);
            assertEquals("val:k1", nullDsDao.cachedWithNullDataSource("k1"));
            assertEquals("val:k1", nullDsDao.cachedWithNullDataSource("k1"));
            final Connection mockConn = mock(Connection.class);
            final PreparedStatement mockPs = mock(PreparedStatement.class);
            final ResultSet mockRs = mock(ResultSet.class);
            when(ds.getConnection()).thenReturn(mockConn);
            when(mockConn.prepareStatement(ArgumentMatchers.anyString())).thenReturn(mockPs);
            when(mockPs.getConnection()).thenReturn(mockConn);
            when(mockPs.executeQuery()).thenReturn(mockRs);
            when(mockRs.next()).thenReturn(true, false);
            when(mockRs.getInt(1)).thenReturn(7);
            // custom dataSource(int) invokes proxy InvocationHandler with parameterCount != 0 (L13765)
            // Note: its workDataSource is null because dataSource() returns null, so it fails inside prepareQuery after passing L13765
            assertThrows(IllegalArgumentException.class, () -> nullDsDao.dataSource(1));

            // L13618: customProjection list(Collection, Condition) called with non-List Set
            CustomProjectionSetCacheDao.CALLS.set(0);
            final CustomProjectionSetCacheDao projDao = JdbcUtil.createDao(CustomProjectionSetCacheDao.class, ds);
            final Set<String> setProjection = new java.util.LinkedHashSet<>(List.of("id", "name"));
            assertEquals(List.of(), projDao.list(setProjection, Filters.alwaysTrue()));
            assertEquals(List.of(), projDao.list(setProjection, Filters.alwaysTrue()));
            assertEquals(1, CustomProjectionSetCacheDao.CALLS.get());

            // L13748-13749: Object.equals with null/empty args and unsupported Object.getClass via InvocationHandler
            final InvocationHandler ih = Proxy.getInvocationHandler(singleDefaultDao);
            final Method equalsMethod = Object.class.getMethod("equals", Object.class);
            assertEquals(Boolean.FALSE, ih.invoke(singleDefaultDao, equalsMethod, null));
            assertEquals(Boolean.FALSE, ih.invoke(singleDefaultDao, equalsMethod, new Object[0]));
            assertEquals(Boolean.TRUE, ih.invoke(singleDefaultDao, equalsMethod, new Object[] { singleDefaultDao }));
            assertEquals(Boolean.FALSE, ih.invoke(singleDefaultDao, equalsMethod, new Object[] { "other" }));
            assertThrows(UnsupportedOperationException.class, () -> ih.invoke(singleDefaultDao, Object.class.getMethod("getClass"), null));
        }

        @Test
        void daoPoolEviction_coversSecondChancesExhaustionMultiEvictionAndDebugLogging() {
            final org.apache.logging.log4j.core.Logger logger = (org.apache.logging.log4j.core.Logger) org.apache.logging.log4j.LogManager
                    .getLogger(SingleQueryDefaultMethodsDao.class);
            final org.apache.logging.log4j.Level prevLevel = logger.getLevel();
            final int prevCap = DaoImpl.setDaoPoolCapacity(2);
            logger.setLevel(org.apache.logging.log4j.Level.DEBUG);
            try {
                final DataSource ds1 = mock(DataSource.class);
                final DataSource ds2 = mock(DataSource.class);
                final DataSource ds3 = mock(DataSource.class);
                final DataSource ds4 = mock(DataSource.class);

                // Create 2 proxies and touch both so recentlyUsed = true on both
                final SingleQueryDefaultMethodsDao p1 = JdbcUtil.createDao(SingleQueryDefaultMethodsDao.class, ds1);
                final SingleQueryDefaultMethodsDao p2 = JdbcUtil.createDao(SingleQueryDefaultMethodsDao.class, ds2);
                assertSame(p1, JdbcUtil.createDao(SingleQueryDefaultMethodsDao.class, ds1));
                assertSame(p2, JdbcUtil.createDao(SingleQueryDefaultMethodsDao.class, ds2));

                // Creating p3 triggers eviction scan where all queued entries have recentlyUsed=true (exhausts secondChances)
                assertNotNull(JdbcUtil.createDao(SingleQueryDefaultMethodsDao.class, ds3));

                // Drop capacity to 0 so creating p4 evicts multiple entries in one pass (evicted != null on 2nd)
                DaoImpl.setDaoPoolCapacity(0);
                assertNotNull(JdbcUtil.createDao(SingleQueryDefaultMethodsDao.class, ds4));
            } finally {
                DaoImpl.setDaoPoolCapacity(prevCap);
                logger.setLevel(prevLevel);
            }
        }

        @Test
        void jsonCacheSerialization_coversContainerTreeDatesArraysHoldersAndProcedureBranches() {
            final DataSource ds = mock(DataSource.class);
            final JsonCacheBranchDao dao = JdbcUtil.createDao(JsonCacheBranchDao.class, ds);

            // Call every method twice: 1st populates cache (clone on store), 2nd reads cache (clone on hit)
            for (int round = 0; round < 2; round++) {
                assertEquals(List.of("x", "y"), dao.getBoundContainer());
                assertEquals(1, ((Collection<?>) dao.getIterableItems()).size());
                assertEquals(1, dao.getSingleParamMap().size());
                assertEquals("m2", dao.getTaggedMap().tagValue().getName());
                assertEquals("hello", dao.getConcreteBox().getValue());
                assertEquals("abs", dao.getAbstractBox().getValue());
                assertEquals("itf", dao.getInterfaceBox().getValue());
                assertEquals(0, dao.getComparableBox().compareTo(99L));
                assertEquals(List.of("d1", "d2"), new ArrayList<>(dao.getImmutableCollectionDeque()));
                assertEquals(Set.of("s1", "s2"), dao.getImmutableSet());
                assertEquals(List.of("p1"), dao.getPublicCustomList());
                assertEquals(Set.of("k1"), dao.getConcurrentKeySetView());

                assertEquals("b", dao.getPriorityQueue(true).peek());
                assertEquals("a", dao.getPriorityQueue(false).peek());
                assertEquals("b", dao.getPriorityBlockingQueue(true).peek());
                assertEquals("a", dao.getPriorityBlockingQueue(false).peek());
                assertEquals("b", dao.getCustomPqAsQueue().peek());
                assertEquals("b", dao.getCustomPbqAsQueue().peek());

                assertEquals(4, dao.getMixedRuntimeObjects().size());
                assertEquals(1, dao.getNestedUntypedArrayWithTimestamp().size());
                assertEquals(1, dao.getNestedTypedArrayWithTimestamp().size());
                assertEquals(2, ((Object[]) dao.getRootObjectHoldingArray()).length);
                assertEquals(2, dao.getRootMixedArrayWithTimestamp().length);
                assertEquals(1, dao.getRootHomogeneousTimestampArray().length);

                assertEquals(List.of("a"), dao.getRawOptionalList().get());
                assertEquals(2, dao.getOptionalHoldingArray(true).get().length);
                assertEquals(1, dao.getOptionalHoldingArray(false).get().length);

                final Map<String, u.Optional<String>> optMap = dao.getMapWithNullKeyAndNullOptionalValue();
                assertTrue(optMap.containsKey(null));
                assertEquals(u.Optional.of("v"), optMap.get("k"));

                assertEquals(List.of("b", "a"), new ArrayList<>(dao.getImmutableSortedSet()));
                assertEquals("q1", dao.getCheckedStringQueue().peek());
                assertEquals("q2", dao.getCheckedObjectQueue().peek());
                assertEquals("q3", dao.getRawCheckedQueue().peek());
                assertEquals("b", dao.getLifoAsQueue().peek());
                assertEquals(2, dao.getLifoAsCollection().size());

                assertEquals("v", dao.getRawMapWithNullKey().get(null));
                assertEquals("v", dao.getSingleParamMapWithNullKey().get(null));
                assertTrue(dao.getCharSequenceKeyMap().get("cs") instanceof Timestamp);
                assertEquals(3, dao.getDateKeysMap().size());
                assertEquals(10, dao.getDateTimeVariants().size());

                assertTrue(dao.getOptionalNonConstructibleBean().isPresent());
                assertEquals(List.of("a", "b"), new ArrayList<>(dao.getOptionalLinkedSet().get()));
                assertEquals(1, dao.getOptionalLinkedMap().get().get("a"));
                assertEquals(1, dao.getOptionalSingleParamMap().get().get("a"));

                assertEquals("s", dao.getRawEnumMap().get(TimeUnit.SECONDS));
                assertEquals("ms", dao.getTypedEnumMap().get(TimeUnit.MILLISECONDS));
                assertTrue(dao.getObjectEnumMap() instanceof java.util.EnumMap);

                assertEquals("arg:SECONDS", dao.cachedByEnumOrNullArg(TimeUnit.SECONDS));
                assertEquals("arg:null", dao.cachedByEnumOrNullArg(null));

                final Jdbc.OutParamResult outRes = dao.getJsonOutParamResult();
                assertEquals("v", ((Map<?, ?>) outRes.getOutParamValue("m")).get("k"));
                assertEquals(2, ((Object[]) outRes.getOutParamValue("arr")).length);
                assertEquals(u.Optional.of("held"), outRes.getOutParamValue("opt"));
            }
        }

        @Test
        void kryoCacheSerialization_coversMultimapEmptyContainersMultiSubListAndDoublePrimitiveField() throws Exception {
            final DataSource ds = mock(DataSource.class);
            final KryoCacheBranchDao dao = JdbcUtil.createDao(KryoCacheBranchDao.class, ds);

            final com.landawn.abacus.util.ListMultimap<String, String> stdMm = com.landawn.abacus.util.N.newListMultimap();
            stdMm.put("k", "v");

            for (int round = 0; round < 2; round++) {
                assertTrue(dao.keyWithMultimap(stdMm).startsWith("mm:"));

                final KryoEmptyContainerRecord rec = dao.getEmptyContainerRecord();
                assertNull(rec.nullable());
                assertTrue(rec.emptyList().isEmpty());
                assertTrue(rec.emptyMap().isEmpty());

                final List<List<String>> subLists = dao.getTwoSubLists();
                assertEquals(List.of("a"), subLists.get(0));
                assertEquals(List.of("b", "c"), subLists.get(1));
            }

            // Directly exercise ContainerCopyLayout / CopiedContainerField across all 8 primitive types including double (L16159)
            final Class<?> layoutClass = Class.forName(DaoImpl.class.getName() + "$ContainerCopyLayout");
            final Constructor<?> ctor = layoutClass.getDeclaredConstructor(Class.class);
            ctor.setAccessible(true);
            final Object layout = ctor.newInstance(AllPrimitivesContainer.class);
            final Method copy = layoutClass.getDeclaredMethod("copy", Kryo.class, Object.class);
            copy.setAccessible(true);

            final AllPrimitivesContainer original = new AllPrimitivesContainer();
            original.setPrimitives(true, (byte) 2, 'c', (short) 4, 5, 6L, 7.5f, 8.25d);
            final AllPrimitivesContainer copied = (AllPrimitivesContainer) copy.invoke(layout, new Kryo(), original);
            assertNotSame(original, copied);
            assertTrue(copied.flag);
            assertEquals((byte) 2, copied.bVal);
            assertEquals('c', copied.cVal);
            assertEquals((short) 4, copied.sVal);
            assertEquals(5, copied.iVal);
            assertEquals(6L, copied.lVal);
            assertEquals(7.5f, copied.fVal, 1e-6f);
            assertEquals(8.25d, copied.weight, 1e-9d);
        }
    }
}
