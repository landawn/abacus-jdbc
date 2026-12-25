package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.lang.reflect.UndeclaredThrowableException;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.AbstractQuery;
import com.landawn.abacus.jdbc.CallableQuery;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.NamedQuery;
import com.landawn.abacus.jdbc.PreparedQuery;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
import com.landawn.abacus.util.u.Optional;

public class UncheckedDaoTest extends TestBase {

    private static final String SQL = "select ?";
    private static final String NAMED_SQL = "select :value";
    private static final String CALL_SQL = "call sample(?)";

    // 0 = delegate to H2, 1 = getConnection throws SQLException, 2 = getConnection returns null
    private static final AtomicInteger ACQUISITION_MODE = new AtomicInteger();
    private static DataSource switchingDataSource;
    private static AcquisitionDao acquisitionDao;
    private static JoinParentDao joinParentDao;
    private static CheckedChildDao checkedChildDao;

    /**
     * Compile-time regression guard: this method cannot compile if the unchecked raw-SQL builder
     * inherits {@code throws SQLException} again.
     */
    @SuppressWarnings("unused")
    private static PreparedQuery prepareQueryWithoutCheckedCatch(final TestUncheckedDao dao) {
        return dao.prepareQuery("SELECT 1");
    }

    // ==================== Interface Contract ====================

    @Test
    public void testIsInterface() {
        assertTrue(UncheckedDao.class.isInterface());
    }

    @Test
    public void testExtendsDao() {
        assertTrue(Dao.class.isAssignableFrom(UncheckedDao.class));
    }

    @Test
    public void testTypeParameterCount() {
        assertEquals(2, UncheckedDao.class.getTypeParameters().length);
    }

    @Test
    public void testHasDeclaredMethods() {
        assertTrue(UncheckedDao.class.getDeclaredMethods().length > 0);
    }

    @Test
    public void testPrepareMethods_DoNotDeclareSQLException() {
        final Class<?>[] uncheckedDaoTypes = { UncheckedDao.class, UncheckedCrudDao.class, UncheckedNonUpdateDao.class, UncheckedNonUpdateCrudDao.class,
                UncheckedReadOnlyDao.class, UncheckedReadOnlyCrudDao.class };

        for (final Class<?> daoType : uncheckedDaoTypes) {
            for (final Method method : daoType.getMethods()) {
                if (method.getName().startsWith("prepare")) {
                    for (final Class<?> exceptionType : method.getExceptionTypes()) {
                        assertFalse(SQLException.class.isAssignableFrom(exceptionType),
                                () -> daoType.getSimpleName() + "." + method.getName() + " still declares " + exceptionType.getName());
                    }
                }
            }
        }
    }

    // ==================== Query Preparation & Connection Acquisition ====================

    @Test
    public void testPrepareOverloadsValidateBeforeCallingDataSource() {
        final TestUncheckedDao uDao = mock(TestUncheckedDao.class, CALLS_REAL_METHODS);
        doAnswer(inv -> {
            throw new AssertionError("dataSource() must not be invoked on invalid arguments");
        }).when(uDao).dataSource();

        assertThrows(IllegalArgumentException.class, () -> uDao.prepareNamedQuery("   "));
        assertThrows(IllegalArgumentException.class, () -> uDao.prepareQuery("SELECT 1", new int[0]));
        assertThrows(IllegalArgumentException.class, () -> uDao.prepareNamedQuery("   ", (c, s) -> null));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("preparations")
    void preparesBindsAndReleasesOwnedResources(final Preparation preparation) throws Exception {
        final CallableStatement statement = mock(CallableStatement.class);
        final Connection connection = connectionReturning(statement, null);
        when(statement.getConnection()).thenReturn(connection);
        final DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);
        final PreparationDao dao = mock(PreparationDao.class, CALLS_REAL_METHODS);
        when(dao.dataSource()).thenReturn(dataSource);

        try (AbstractQuery<?, ?> query = preparation.create.apply(dao)) {
            assertInstanceOf(preparation.queryType, query);
            query.configureStatement(actual -> assertSame(statement, actual));
            if (query instanceof NamedQuery namedQuery) {
                namedQuery.setInt("value", 42);
            } else {
                query.setInt(1, 42);
            }
            verify(statement).setInt(1, 42);
            verify(connection, never()).close();
            preparation.verifyPreparation(connection);
            if (preparation.large) {
                verify(statement).setFetchDirection(ResultSet.FETCH_FORWARD);
                verify(statement).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
            }
        }

        verify(statement).close();
        verify(connection).close();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("preparations")
    void wrapsPreparationFailureAndReleasesAcquiredConnection(final Preparation preparation) throws Exception {
        final SQLException failure = new SQLException("preparation failed", "42000", 17);
        final Connection connection = connectionReturning(null, failure);
        final DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);
        final PreparationDao dao = mock(PreparationDao.class, CALLS_REAL_METHODS);
        when(dao.dataSource()).thenReturn(dataSource);

        final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class, () -> preparation.create.apply(dao));

        assertSame(failure, thrown.getCause());
        preparation.verifyPreparation(connection);
        verify(connection).close();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("preparations")
    void mapsConnectionAcquisitionFailures(final Preparation preparation) throws Exception {
        final SQLException failure = new SQLException("no connection", "08001");
        final DataSource failingDataSource = mock(DataSource.class);
        when(failingDataSource.getConnection()).thenThrow(failure);
        final PreparationDao failingDao = mock(PreparationDao.class, CALLS_REAL_METHODS);
        when(failingDao.dataSource()).thenReturn(failingDataSource);

        final UncheckedSQLException translated = assertThrows(UncheckedSQLException.class, () -> preparation.create.apply(failingDao));
        assertSame(failure, translated.getCause());

        final DataSource nullDataSource = mock(DataSource.class);
        final PreparationDao nullDao = mock(PreparationDao.class, CALLS_REAL_METHODS);
        when(nullDao.dataSource()).thenReturn(nullDataSource);

        assertInstanceOf(IllegalStateException.class, assertThrows(CannotGetJdbcConnectionException.class, () -> preparation.create.apply(nullDao)).getCause());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conditionPreparations")
    void mapsConnectionAcquisitionFailuresOfConditionPreparations(final ConditionPreparation preparation) throws Exception {
        final AcquisitionDao dao = acquisitionDao();

        try (AbstractQuery<?, ?> query = preparation.create.apply(dao)) {
            assertInstanceOf(preparation.queryType, query);
        }

        try {
            ACQUISITION_MODE.set(1);
            final UncheckedSQLException translated = assertThrows(UncheckedSQLException.class, () -> preparation.create.apply(dao));
            assertInstanceOf(SQLException.class, translated.getCause());
            assertEquals("08001", ((SQLException) translated.getCause()).getSQLState());

            ACQUISITION_MODE.set(2);
            assertInstanceOf(IllegalStateException.class, assertThrows(CannotGetJdbcConnectionException.class, () -> preparation.create.apply(dao)).getCause());
        } finally {
            ACQUISITION_MODE.set(0);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("daoOperations")
    void mapsConnectionAcquisitionFailuresOfDaoOperations(final DaoOperation operation) throws Exception {
        final AcquisitionDao dao = acquisitionDao();

        try {
            ACQUISITION_MODE.set(1);
            final RuntimeException thrown = assertThrows(RuntimeException.class, () -> operation.call.accept(dao));
            final Class<? extends RuntimeException> expected = operation.translated ? UncheckedSQLException.class : CannotGetJdbcConnectionException.class;
            assertInstanceOf(expected, thrown);
            assertInstanceOf(SQLException.class, thrown.getCause());

            ACQUISITION_MODE.set(2);
            assertInstanceOf(IllegalStateException.class, assertThrows(CannotGetJdbcConnectionException.class, () -> operation.call.accept(dao)).getCause());
        } finally {
            ACQUISITION_MODE.set(0);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("joinDaoOperations")
    void mapsConnectionAcquisitionFailuresOfJoinOperations(final JoinDaoOperation operation) throws Exception {
        final JoinParentDao dao = joinParentDao();

        operation.call.accept(dao);

        try {
            ACQUISITION_MODE.set(1);
            final RuntimeException thrown = assertThrows(RuntimeException.class, () -> operation.call.accept(dao));
            final Class<? extends RuntimeException> expected = operation.translated ? UncheckedSQLException.class : CannotGetJdbcConnectionException.class;
            assertInstanceOf(expected, thrown);
            assertInstanceOf(SQLException.class, thrown.getCause());
            assertEquals("08001", ((SQLException) thrown.getCause()).getSQLState());

            ACQUISITION_MODE.set(2);
            assertInstanceOf(IllegalStateException.class, assertThrows(CannotGetJdbcConnectionException.class, () -> operation.call.accept(dao)).getCause());
        } finally {
            ACQUISITION_MODE.set(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void dialectLookupAndPreparationPreserveTheSameSqlFailure(final boolean wrapped) throws SQLException {
        final SQLException sql = new SQLException("connection unavailable", "08001");
        final var acquisition = new CannotGetJdbcConnectionException("connection failed", sql);
        final var cleanup = new IllegalStateException("cleanup");
        acquisition.addSuppressed(cleanup);
        final RuntimeException failure = wrapped ? new UndeclaredThrowableException(acquisition) : acquisition;
        final DataSource source = mock(DataSource.class);
        final AcquisitionDao dao = JdbcUtil.createDao(AcquisitionDao.class, source);
        when(source.getConnection()).thenThrow(failure);

        final var predicate = Filters.expr("id > 0 // note\n AND id = 2");
        assertSame(sql, assertThrows(UncheckedSQLException.class, () -> dao.list(predicate)).getCause());
        assertEquals(List.of(cleanup), List.of(sql.getSuppressed()));
        assertSame(sql, assertThrows(UncheckedSQLException.class, () -> dao.count(predicate)).getCause());
        assertEquals(List.of(cleanup), List.of(sql.getSuppressed()));
        assertSame(sql, assertThrows(UncheckedSQLException.class, () -> dao.prepareQuery(SQL)).getCause());
        assertEquals(List.of(cleanup), List.of(sql.getSuppressed()));
    }

    @Test
    void checkedDaoOperationsPropagateSpringAcquisitionFailures() throws Exception {
        final DataSource ds = switchingDataSource();
        final CheckedAcquisitionDao dao = JdbcUtil.createDao(CheckedAcquisitionDao.class, ds);
        final CheckedParentDao parent = JdbcUtil.createDao(CheckedParentDao.class, ds);
        try {
            for (final int mode : new int[] { 1, 2 }) {
                ACQUISITION_MODE.set(mode);
                final Class<? extends Throwable> cause = mode == 1 ? SQLException.class : IllegalStateException.class;
                assertInstanceOf(cause, assertThrows(CannotGetJdbcConnectionException.class, () -> dao.prepareQuery("SELECT 1")).getCause());
                assertInstanceOf(cause, assertThrows(CannotGetJdbcConnectionException.class, () -> dao.insert(acquisitionEntity(null))).getCause());
                assertInstanceOf(cause,
                        assertThrows(CannotGetJdbcConnectionException.class, () -> dao.batchInsert(List.of(acquisitionEntity(null), acquisitionEntity(null))))
                                .getCause());
                assertInstanceOf(cause, assertThrows(CannotGetJdbcConnectionException.class, () -> dao.deleteById(1L)).getCause());
                assertInstanceOf(cause, assertThrows(CannotGetJdbcConnectionException.class, () -> dao.upsert(acquisitionEntity(1L))).getCause());
                assertInstanceOf(cause,
                        assertThrows(CannotGetJdbcConnectionException.class, () -> dao.batchUpsert(List.of(acquisitionEntity(1L), acquisitionEntity(2L))))
                                .getCause());
                assertInstanceOf(cause, assertThrows(CannotGetJdbcConnectionException.class, () -> dao.update("name", "b", Filters.eq("id", 1L))).getCause());
                assertInstanceOf(cause, assertThrows(CannotGetJdbcConnectionException.class, () -> dao.update("name", "b", 1L)).getCause());
                assertInstanceOf(cause,
                        assertThrows(CannotGetJdbcConnectionException.class, () -> parent.loadJoinEntities(joinParent(1L), "ownChildren")).getCause());
                assertInstanceOf(cause, assertThrows(CannotGetJdbcConnectionException.class, () -> parent.get(1L, OwnChild.class)).getCause());
                assertInstanceOf(cause, assertThrows(CannotGetJdbcConnectionException.class, () -> dao.stream(Filters.eq("name", "a")).count()).getCause());
                assertInstanceOf(cause,
                        assertThrows(CannotGetJdbcConnectionException.class, () -> dao.stream(Filters.expr("id > 0 // note\n AND id = 2")).count()).getCause());
                assertInstanceOf(cause,
                        assertThrows(CannotGetJdbcConnectionException.class, () -> dao.paginate(Filters.expr("1 = 1 ORDER BY id"), 10, (q, page) -> {
                        }).first()).getCause());
            }
        } finally {
            ACQUISITION_MODE.set(0);
        }
    }

    @Test
    public void testPrepareQueryForLargeResult_ConditionOverloadsRestoreFetchPropertiesOnClose() throws SQLException {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final List<String> props = List.of("name");
        final int[] fetchDirection = new int[1];
        final int[] fetchSize = new int[1];
        final PreparedStatement stmt = DaoTest.fetchTrackingStatement(fetchDirection, fetchSize);
        final Connection conn = Mockito.mock(Connection.class);
        when(conn.prepareStatement(ArgumentMatchers.anyString())).thenReturn(stmt);

        doReturn(JdbcUtil.prepareQuery(conn, "SELECT 1")).when(dao).prepareQuery(props, cond);
        try (PreparedQuery pq = dao.prepareQueryForLargeResult(props, cond)) {
            assertEquals(ResultSet.FETCH_FORWARD, fetchDirection[0]);
            assertEquals(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET, fetchSize[0]);
        }
        assertEquals(ResultSet.FETCH_REVERSE, fetchDirection[0]);
        assertEquals(17, fetchSize[0]);

        doReturn(JdbcUtil.prepareNamedQuery(conn, "SELECT :id")).when(dao).prepareNamedQuery(props, cond);
        try (NamedQuery nq = dao.prepareNamedQueryForLargeResult(props, cond)) {
            assertEquals(ResultSet.FETCH_FORWARD, fetchDirection[0]);
            assertEquals(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET, fetchSize[0]);
        }
        assertEquals(ResultSet.FETCH_REVERSE, fetchDirection[0]);
        assertEquals(17, fetchSize[0]);

        doReturn(JdbcUtil.prepareQuery(conn, "SELECT 1")).when(dao).prepareQuery(props, cond);
        fetchSize[0] = Integer.MIN_VALUE;
        try (PreparedQuery pq = dao.prepareQueryForLargeResult(props, cond)) {
            assertEquals(Integer.MIN_VALUE, fetchSize[0]);
        }

        final SQLException failure = new SQLException("fetch size rejected");
        fetchSize[0] = 17;
        Mockito.doThrow(failure).when(stmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        Mockito.clearInvocations(stmt);
        doReturn(JdbcUtil.prepareNamedQuery(conn, "SELECT :id")).when(dao).prepareNamedQuery(props, cond);
        assertSame(failure, assertThrows(UncheckedSQLException.class, () -> dao.prepareNamedQueryForLargeResult(props, cond)).getCause());
        verify(stmt).close();
        assertEquals(ResultSet.FETCH_REVERSE, fetchDirection[0]);
    }

    // ==================== Insert / Save ====================

    @Test
    public void testBatchSave_DefaultOverloads() {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());

        doNothing().when(dao).batchSave(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
        doNothing().when(dao).batchSave(entities, List.of("name"), JdbcUtil.DEFAULT_BATCH_SIZE);
        doNothing().when(dao).batchSave("insertUser", entities, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertDoesNotThrow(() -> dao.batchSave(entities));
        assertDoesNotThrow(() -> dao.batchSave(entities, List.of("name")));
        assertDoesNotThrow(() -> dao.batchSave("insertUser", entities));

        verify(dao).batchSave(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
        verify(dao).batchSave(entities, List.of("name"), JdbcUtil.DEFAULT_BATCH_SIZE);
        verify(dao).batchSave("insertUser", entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    // ==================== Read Defaults ====================

    @Test
    public void testNotExists_AndListSingleProperty() {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition condition = Mockito.mock(Condition.class);

        when(dao.exists(condition)).thenReturn(false);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        Mockito.doReturn(List.of("alice")).when(dao).list(eq(List.of("name")), same(condition), ArgumentMatchers.<Jdbc.RowMapper<?>> any());

        assertTrue(dao.notExists(condition));
        assertEquals(List.of("alice"), dao.list("name", condition));
    }

    @Test
    public void testNotExists_WhenExistsReturnsTrue() {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition condition = Mockito.mock(Condition.class);

        when(dao.exists(condition)).thenReturn(true);

        assertFalse(dao.notExists(condition));
    }

    @Test
    public void testList_UnknownProperty_UsesObjectRowMapper() {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition condition = Mockito.mock(Condition.class);

        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.list(eq(List.of("unknownProp")), same(condition), ArgumentMatchers.<Jdbc.RowMapper<Object>> any())).thenReturn(List.of("raw"));

        assertEquals(List.of("raw"), dao.list("unknownProp", condition));
    }

    @Test
    public void testList_AndForeach_ConvenienceOverloads() {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition condition = Mockito.mock(Condition.class);
        final Jdbc.RowMapper<String> rowMapper = rs -> "mapped";
        final Jdbc.RowFilter rowFilter = rs -> true;
        final Consumer<DisposableObjArray> consumer = row -> {
        };
        final List<String> expected = List.of("mapped");

        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.list(eq(List.of("name")), same(condition), same(rowMapper))).thenReturn(expected);
        when(dao.list(eq(List.of("name")), same(condition), same(rowFilter), same(rowMapper))).thenReturn(expected);

        assertEquals(expected, dao.list("name", condition, rowMapper));
        assertEquals(expected, dao.list("name", condition, rowFilter, rowMapper));

        dao.foreach(condition, consumer);
        dao.foreach(List.of("name"), condition, consumer);

        final ArgumentCaptor<Jdbc.RowConsumer> rowConsumerCaptor = ArgumentCaptor.forClass(Jdbc.RowConsumer.class);
        final ArgumentCaptor<Jdbc.RowConsumer> selectRowConsumerCaptor = ArgumentCaptor.forClass(Jdbc.RowConsumer.class);

        verify(dao).forEach(same(condition), rowConsumerCaptor.capture());
        verify(dao).forEach(eq(List.of("name")), same(condition), selectRowConsumerCaptor.capture());

        assertNotNull(rowConsumerCaptor.getValue());
        assertNotNull(selectRowConsumerCaptor.getValue());
    }

    @Test
    public void testListOfSingleProperty_RejectsBlankName() {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);

        for (final String blank : List.of(" ", "\t")) {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> dao.list(blank, cond));
            assertTrue(e.getMessage().contains("singleSelectPropName"), e.getMessage());
        }
    }

    // ==================== Update & Upsert ====================

    @Test
    @SuppressWarnings("unchecked")
    public void testUpdate_ConvenienceOverloads() {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition condition = Mockito.mock(Condition.class);
        final TestEntity entity = new TestEntity();
        entity.setName("updated");
        entity.setStatus("active");

        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.update(anyMap(), same(condition))).thenReturn(2);
        when(dao.update(same(entity), ArgumentMatchers.<Collection<String>> any(), same(condition))).thenReturn(3);

        assertEquals(2, dao.update("status", "active", condition));
        assertEquals(3, dao.update(entity, condition));

        final ArgumentCaptor<Map<String, Object>> updatePropsCaptor = ArgumentCaptor.forClass(Map.class);
        final ArgumentCaptor<Collection<String>> propNamesCaptor = ArgumentCaptor.forClass(Collection.class);

        verify(dao).update(updatePropsCaptor.capture(), same(condition));
        verify(dao).update(same(entity), propNamesCaptor.capture(), same(condition));

        assertEquals("active", updatePropsCaptor.getValue().get("status"));
        assertTrue(propNamesCaptor.getValue().contains("name"));
    }

    @Test
    public void testUpdate_SinglePropRejectsInvalidArguments() {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);

        assertThrows(IllegalArgumentException.class, () -> dao.update(null, "active", cond));
        assertThrows(IllegalArgumentException.class, () -> dao.update("", "active", cond));
        assertThrows(IllegalArgumentException.class, () -> dao.update("   ", "active", cond));
        assertThrows(IllegalArgumentException.class, () -> dao.update("status", "active", (Condition) null));
    }

    @Test
    public void testUpsert_UniquePropertiesBuildsCondition() {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        final TestEntity entity = new TestEntity();
        entity.setName("alice");

        doReturn(entity).when(dao).upsert(same(entity), any(Condition.class));

        assertSame(entity, dao.upsert(entity, List.of("name")));
    }

    @Test
    public void testUpsert_Condition_InsertAndUpdatePaths() {
        final TestUncheckedDao insertDao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(insertDao).dataSource();
        final Condition insertCondition = Mockito.mock(Condition.class);
        final TestEntity entityToInsert = new TestEntity();
        entityToInsert.setName("inserted");

        when(insertDao.findOnlyOne(insertCondition)).thenReturn(Optional.empty());
        doNothing().when(insertDao).save(entityToInsert);

        assertSame(entityToInsert, insertDao.upsert(entityToInsert, insertCondition));
        verify(insertDao).save(entityToInsert);

        final TestUncheckedDao updateDao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(updateDao).dataSource();
        final Condition updateCondition = Mockito.mock(Condition.class);
        final TestEntity entityToMerge = new TestEntity();
        entityToMerge.setName("new-name");
        entityToMerge.setStatus("active");
        final TestEntity dbEntity = new TestEntity();
        dbEntity.setName("old-name");
        dbEntity.setStatus("inactive");

        when(updateDao.targetEntityClass()).thenReturn(TestEntity.class);
        when(updateDao.findOnlyOne(updateCondition)).thenReturn(Optional.of(dbEntity));
        when(updateDao.update(same(dbEntity), ArgumentMatchers.<Collection<String>> any(), same(updateCondition))).thenReturn(1);

        final TestEntity result = updateDao.upsert(entityToMerge, updateCondition);

        assertSame(dbEntity, result);
        assertEquals("new-name", dbEntity.getName());
        assertEquals("active", dbEntity.getStatus());
    }

    @Test
    public void testUpsert_Condition_IgnoresIdProperties() {
        final IdentifiedUncheckedDao dao = Mockito.mock(IdentifiedUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        final Condition condition = Mockito.mock(Condition.class);
        final IdentifiedEntity entityToMerge = new IdentifiedEntity();
        entityToMerge.setId(99L);
        entityToMerge.setName("new-name");
        final IdentifiedEntity dbEntity = new IdentifiedEntity();
        dbEntity.setId(1L);
        dbEntity.setName("old-name");

        when(dao.findOnlyOne(condition)).thenReturn(Optional.of(dbEntity));
        when(dao.targetEntityClass()).thenReturn(IdentifiedEntity.class);
        when(dao.update(same(dbEntity), ArgumentMatchers.anyCollection(), any(Condition.class))).thenReturn(1);

        final IdentifiedEntity result = dao.upsert(entityToMerge, condition);

        assertSame(dbEntity, result);
        assertEquals(1L, dbEntity.getId());
        assertEquals("new-name", dbEntity.getName());
    }

    @Test
    public void testUpsert_Condition_WithIdProps_UpdatesByIdCondition() {
        final IdentifiedUncheckedDao dao = Mockito.mock(IdentifiedUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        final Condition lookupCondition = Mockito.mock(Condition.class);
        final IdentifiedEntity entityToMerge = new IdentifiedEntity();
        entityToMerge.setId(99L);
        entityToMerge.setName("new-name");
        final IdentifiedEntity dbEntity = new IdentifiedEntity();
        dbEntity.setId(1L);
        dbEntity.setName("old-name");

        when(dao.findOnlyOne(lookupCondition)).thenReturn(Optional.of(dbEntity));
        when(dao.targetEntityClass()).thenReturn(IdentifiedEntity.class);
        when(dao.update(same(dbEntity), ArgumentMatchers.anyCollection(), any(Condition.class))).thenReturn(1);

        final IdentifiedEntity result = dao.upsert(entityToMerge, lookupCondition);

        assertSame(dbEntity, result);

        final ArgumentCaptor<Condition> condCaptor = ArgumentCaptor.forClass(Condition.class);
        verify(dao).update(same(dbEntity), ArgumentMatchers.<Collection<String>> any(), condCaptor.capture());

        final Condition usedCond = condCaptor.getValue();
        assertNotSame(lookupCondition, usedCond);
        final String condStr = usedCond.toString();
        assertTrue(condStr.contains("id"), "Expected id-based condition but was: " + condStr);
        assertTrue(condStr.contains("1"), "Expected condition bound to db entity id (1) but was: " + condStr);
    }

    @Test
    public void testUpsert_Condition_IgnoresReadOnlyGetterProperty() {
        final ReadOnlyPropUncheckedDao dao = Mockito.mock(ReadOnlyPropUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        final Condition condition = Mockito.mock(Condition.class);
        final ReadOnlyPropIdentifiedEntity input = new ReadOnlyPropIdentifiedEntity();
        input.setId(99L);
        input.setName("updated");
        final ReadOnlyPropIdentifiedEntity stored = new ReadOnlyPropIdentifiedEntity();
        stored.setId(1L);
        stored.setName("original");

        when(dao.findOnlyOne(condition)).thenReturn(Optional.of(stored));
        when(dao.targetEntityClass()).thenReturn(ReadOnlyPropIdentifiedEntity.class);
        when(dao.update(same(stored), ArgumentMatchers.anyCollection(), any(Condition.class))).thenReturn(1);

        assertSame(stored, dao.upsert(input, condition));
        assertEquals(1L, stored.getId());
        assertEquals("updated", stored.getName());
    }

    @Test
    void noIdUpsertIgnoresUnmappedSubtypePropertiesAndRetainsNullTargets() {
        final TestUncheckedDao dao = Mockito.mock(TestUncheckedDao.class, Mockito.CALLS_REAL_METHODS);
        doReturn(transactionDataSource()).when(dao).dataSource();
        final Condition condition = Mockito.mock(Condition.class);
        final ExtraPropertyEntity input = new ExtraPropertyEntity();
        input.setName("new name");
        input.setExtra("not stored");
        final TestEntity stored = new TestEntity();
        stored.setName("old name");
        stored.setStatus("retained");
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.findOnlyOne(condition)).thenReturn(Optional.of(stored));
        when(dao.update(same(stored), ArgumentMatchers.<Collection<String>> any(), same(condition))).thenReturn(1);

        assertSame(stored, dao.upsert(input, condition));
        assertEquals("new name", stored.getName());
        assertEquals("retained", stored.getStatus());
        verify(dao).update(same(stored), ArgumentMatchers.<Collection<String>> any(), same(condition));
    }

    @SuppressWarnings("unchecked")
    @Test
    public void testUpdateWithConditionFallsBackToEntityClassWhenTargetEntityClassIsNull() {
        final TestUncheckedDao uncheckedDao = mock(TestUncheckedDao.class, CALLS_REAL_METHODS);
        doReturn(null).when(uncheckedDao).targetEntityClass();

        final Condition cond = Filters.eq("id", 1L);
        final TestEntity entity = new TestEntity();
        entity.setName("alice");
        doReturn(1).when(uncheckedDao).update(eq(entity), anyCollection(), eq(cond));

        assertEquals(1, uncheckedDao.update(entity, cond));

        final ArgumentCaptor<Collection<String>> uncheckedProps = ArgumentCaptor.forClass(Collection.class);
        verify(uncheckedDao).update(eq(entity), uncheckedProps.capture(), eq(cond));
        assertTrue(uncheckedProps.getValue().contains("name"));
    }

    @Test
    public void testUpsertMultiRowUpdateThrowsDuplicateResultAndPreservesStoredMatchValues() throws SQLException {
        final Condition codeCond = Filters.eq("code", "A");

        // Non-CRUD no-ID multi-row update -> DuplicateResultException.
        final NoIdUncheckedUpsertDao uncheckedNoIdDao = mock(NoIdUncheckedUpsertDao.class, CALLS_REAL_METHODS);
        doReturn(mock(DataSource.class)).when(uncheckedNoIdDao).dataSource();
        doReturn(NoIdUpsertItem.class).when(uncheckedNoIdDao).targetEntityClass();
        doReturn(Optional.of(new NoIdUpsertItem("A", "old"))).when(uncheckedNoIdDao).findOnlyOne(codeCond);
        doReturn(2).when(uncheckedNoIdDao).update(any(NoIdUpsertItem.class), eq(codeCond));
        assertThrows(DuplicateResultException.class, () -> uncheckedNoIdDao.upsert(new NoIdUpsertItem("A", "new"), codeCond));

        // Non-CRUD nullable-ID multi-row update -> DuplicateResultException.
        final SimpleIdUncheckedDao uncheckedNullableIdDao = mock(SimpleIdUncheckedDao.class, CALLS_REAL_METHODS);
        doReturn(mock(DataSource.class)).when(uncheckedNullableIdDao).dataSource();
        doReturn(SimpleIdEntity.class).when(uncheckedNullableIdDao).targetEntityClass();
        final Condition nameCond = Filters.eq("name", "dup");
        doReturn(Optional.of(new SimpleIdEntity(null, "dup"))).when(uncheckedNullableIdDao).findOnlyOne(nameCond);
        doReturn(2).when(uncheckedNullableIdDao).update(any(SimpleIdEntity.class), anyCollection(), eq(nameCond));
        assertThrows(DuplicateResultException.class, () -> uncheckedNullableIdDao.upsert(new SimpleIdEntity(null, "newName"), nameCond));

        // H2 integration: no-ID upsert(entity, matchPropNames) preserves stored match spelling.
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:unchecked_dao_upsert_preserve_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection()) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE no_id_unchecked_upsert_item (code VARCHAR_IGNORECASE(32), val VARCHAR(64))");
            JdbcUtil.executeUpdate(conn, "INSERT INTO no_id_unchecked_upsert_item VALUES ('ABC', 'old')");

            final NoIdUncheckedUpsertDao h2UncheckedDao = JdbcUtil.createDao(NoIdUncheckedUpsertDao.class, ds);
            final NoIdUpsertItem updated = h2UncheckedDao.upsert(new NoIdUpsertItem("abc", "new"), List.of("code"));
            assertEquals("ABC", updated.getCode(), "stored match column value must be preserved by UncheckedDao.upsert");
            assertEquals("new", updated.getVal());
            assertEquals("ABC", h2UncheckedDao.findOnlyOne(Filters.eq("code", "abc")).orElseThrow().getCode());
        }
    }

    // ==================== Argument Sources & Shared Helpers ====================

    private static Stream<Preparation> preparations() {
        final ParsedSql parsed = ParsedSql.parse(NAMED_SQL);
        return Stream.of(new Preparation("prepared", dao -> dao.prepareQuery(SQL), PreparedQuery.class, 0, false),
                new Preparation("prepared keys", dao -> dao.prepareQuery(SQL, true), PreparedQuery.class, 1, false),
                new Preparation("prepared key indexes", dao -> dao.prepareQuery(SQL, new int[] { 1 }), PreparedQuery.class, 2, false),
                new Preparation("prepared key names", dao -> dao.prepareQuery(SQL, new String[] { "id" }), PreparedQuery.class, 3, false),
                new Preparation("prepared creator", dao -> dao.prepareQuery(SQL, Connection::prepareStatement), PreparedQuery.class, 0, false),
                new Preparation("prepared large", dao -> dao.prepareQueryForLargeResult(SQL), PreparedQuery.class, 0, true),
                new Preparation("named", dao -> dao.prepareNamedQuery(NAMED_SQL), NamedQuery.class, 0, false),
                new Preparation("named keys", dao -> dao.prepareNamedQuery(NAMED_SQL, true), NamedQuery.class, 1, false),
                new Preparation("named key indexes", dao -> dao.prepareNamedQuery(NAMED_SQL, new int[] { 1 }), NamedQuery.class, 2, false),
                new Preparation("named key names", dao -> dao.prepareNamedQuery(NAMED_SQL, new String[] { "id" }), NamedQuery.class, 3, false),
                new Preparation("named creator", dao -> dao.prepareNamedQuery(NAMED_SQL, Connection::prepareStatement), NamedQuery.class, 0, false),
                new Preparation("named large", dao -> dao.prepareNamedQueryForLargeResult(NAMED_SQL), NamedQuery.class, 0, true),
                new Preparation("parsed", dao -> dao.prepareNamedQuery(parsed), NamedQuery.class, 0, false),
                new Preparation("parsed keys", dao -> dao.prepareNamedQuery(parsed, true), NamedQuery.class, 1, false),
                new Preparation("parsed key indexes", dao -> dao.prepareNamedQuery(parsed, new int[] { 1 }), NamedQuery.class, 2, false),
                new Preparation("parsed key names", dao -> dao.prepareNamedQuery(parsed, new String[] { "id" }), NamedQuery.class, 3, false),
                new Preparation("parsed creator", dao -> dao.prepareNamedQuery(parsed, Connection::prepareStatement), NamedQuery.class, 0, false),
                new Preparation("parsed large", dao -> dao.prepareNamedQueryForLargeResult(parsed), NamedQuery.class, 0, true),
                new Preparation("callable", dao -> dao.prepareCallableQuery(CALL_SQL), CallableQuery.class, 0, false),
                new Preparation("callable creator", dao -> dao.prepareCallableQuery(CALL_SQL, Connection::prepareCall), CallableQuery.class, 0, false));
    }

    private static Stream<ConditionPreparation> conditionPreparations() {
        return Stream.of(new ConditionPreparation("prepared by condition", dao -> dao.prepareQuery(Filters.eq("name", "a")), PreparedQuery.class),
                new ConditionPreparation("prepared props by condition", dao -> dao.prepareQuery(List.of("id"), Filters.eq("name", "a")), PreparedQuery.class),
                new ConditionPreparation("prepared large by condition", dao -> dao.prepareQueryForLargeResult(Filters.eq("name", "a")), PreparedQuery.class),
                new ConditionPreparation("prepared props large by condition", dao -> dao.prepareQueryForLargeResult(List.of("id"), Filters.eq("name", "a")),
                        PreparedQuery.class),
                new ConditionPreparation("named by condition", dao -> dao.prepareNamedQuery(Filters.eq("name", "a")), NamedQuery.class),
                new ConditionPreparation("named props by condition", dao -> dao.prepareNamedQuery(List.of("id"), Filters.eq("name", "a")), NamedQuery.class),
                new ConditionPreparation("named large by condition", dao -> dao.prepareNamedQueryForLargeResult(Filters.eq("name", "a")), NamedQuery.class),
                new ConditionPreparation("named props large by condition", dao -> dao.prepareNamedQueryForLargeResult(List.of("id"), Filters.eq("name", "a")),
                        NamedQuery.class));
    }

    private static Stream<DaoOperation> daoOperations() {
        return Stream.of(new DaoOperation("list", dao -> dao.list(Filters.eq("name", "a")), true),
                new DaoOperation("list with dialect lookup", dao -> dao.list(Filters.expr("id > 0 // note\n AND id = 2")), true),
                new DaoOperation("stream with dialect lookup", dao -> dao.stream(Filters.expr("id > 0 // note\n AND id = 2")).count(), true),
                new DaoOperation("update with dialect lookup", dao -> dao.update("name", "b", Filters.expr("id > 0 // note\n AND id = 2")), true),
                new DaoOperation("delete with dialect lookup", dao -> dao.delete(Filters.expr("id > 0 // note\n AND id = 2")), true),
                new DaoOperation("count with dialect lookup", dao -> dao.count(Filters.expr("id > 0 // note\n AND id = 2")), true),
                new DaoOperation("paginate with dialect lookup", dao -> dao.paginate(Filters.expr("id > 0 // note\n ORDER BY id"), 2, (q, page) -> {
                }).first(), true), new DaoOperation("update property", dao -> dao.update("name", "b", Filters.eq("id", 1L)), true),
                new DaoOperation("update by ID", dao -> dao.update("name", "b", 1L), true),
                new DaoOperation("save", dao -> dao.save(acquisitionEntity(null)), true),
                new DaoOperation("batchSave of one entity", dao -> dao.batchSave(List.of(acquisitionEntity(null)), 10), true),
                new DaoOperation(
                        "batchSave of two entities in one batch", dao -> dao.batchSave(List.of(acquisitionEntity(null), acquisitionEntity(null)), 10), false),
                new DaoOperation("batchDelete of one entity", dao -> dao.batchDelete(List.of(acquisitionEntity(1L)), 10), true),
                new DaoOperation("batchDelete of two entities in one batch", dao -> dao.batchDelete(List.of(acquisitionEntity(1L), acquisitionEntity(2L)), 10),
                        false),
                new DaoOperation("batchDeleteByIds of two IDs in one batch", dao -> dao.batchDeleteByIds(List.of(1L, 2L), 10), false),
                new DaoOperation("batchUpdate of one entity", dao -> dao.batchUpdate(List.of(acquisitionEntity(1L)), 10), true),
                new DaoOperation("insert", dao -> dao.insert(acquisitionEntity(null)), false),
                new DaoOperation("batchInsert in one batch", dao -> dao.batchInsert(List.of(acquisitionEntity(null)), 10), false),
                new DaoOperation("batchUpdate of two entities in one batch", dao -> dao.batchUpdate(List.of(acquisitionEntity(1L), acquisitionEntity(2L)), 10),
                        false),
                new DaoOperation("batchUpdate across batches", dao -> dao.batchUpdate(List.of(acquisitionEntity(1L), acquisitionEntity(2L)), 1), false),
                new DaoOperation("upsert", dao -> dao.upsert(acquisitionEntity(1L)), true),
                new DaoOperation("batchUpsert of one entity", dao -> dao.batchUpsert(List.of(acquisitionEntity(1L))), true),
                new DaoOperation("batchUpsert of two entities", dao -> dao.batchUpsert(List.of(acquisitionEntity(1L), acquisitionEntity(2L))), false),
                new DaoOperation("stream", dao -> dao.stream(Filters.eq("name", "a")).count(), true),
                new DaoOperation("stream of selected properties", dao -> dao.stream(List.of("id"), Filters.eq("name", "a")).count(), true),
                new DaoOperation("paginate", dao -> dao.paginate(Filters.expr("1 = 1 ORDER BY id"), 10, (q, page) -> {
                }).first(), true),
                new DaoOperation("paginate of selected properties", dao -> dao.paginate(List.of("id"), Filters.expr("1 = 1 ORDER BY id"), 10, (q, page) -> {
                }).first(), true));
    }

    private static Stream<JoinDaoOperation> joinDaoOperations() {
        final Executor executor = Runnable::run;

        return Stream.of(
                new JoinDaoOperation("loadJoinEntities of one entity through this DAO", dao -> dao.loadJoinEntities(joinParent(1L), "ownChildren"), true),
                new JoinDaoOperation("loadJoinEntities of two entities through this DAO",
                        dao -> dao.loadJoinEntities(List.of(joinParent(1L), joinParent(2L)), "ownChildren"), true),
                new JoinDaoOperation("loadJoinEntities by class through this DAO", dao -> dao.loadJoinEntities(joinParent(1L), OwnChild.class), true),
                new JoinDaoOperation("sequential loadJoinEntities of one property through this DAO",
                        dao -> dao.loadJoinEntities(joinParent(1L), List.of("ownChildren")), true),
                new JoinDaoOperation("deleteJoinEntities of one entity through this DAO", dao -> dao.deleteJoinEntities(joinParent(1L), "ownChildren"), true),
                new JoinDaoOperation("deleteJoinEntities of a one-entity collection through this DAO",
                        dao -> dao.deleteJoinEntities(List.of(joinParent(1L)), "ownChildren"), true),
                new JoinDaoOperation("loadJoinEntities of one entity through the checked join DAO",
                        dao -> dao.loadJoinEntities(joinParent(1L), "checkedChildren"), false),
                new JoinDaoOperation("loadJoinEntities of two entities through the checked join DAO",
                        dao -> dao.loadJoinEntities(List.of(joinParent(1L), joinParent(2L)), "checkedChildren"), false),
                new JoinDaoOperation("sequential loadJoinEntities of one property through the checked join DAO",
                        dao -> dao.loadJoinEntities(joinParent(1L), List.of("checkedChildren")), false),
                new JoinDaoOperation("deleteJoinEntities of one entity through the checked join DAO",
                        dao -> dao.deleteJoinEntities(joinParent(1L), "checkedChildren"), false),
                new JoinDaoOperation("deleteJoinEntities of two entities through this DAO (transaction)",
                        dao -> dao.deleteJoinEntities(List.of(joinParent(1L), joinParent(2L)), "ownChildren"), false),
                new JoinDaoOperation("deleteJoinEntities of two properties (transaction)",
                        dao -> dao.deleteJoinEntities(joinParent(1L), List.of("ownChildren", "checkedChildren")), false),
                new JoinDaoOperation("deleteJoinEntities of two entities and two properties (transaction)",
                        dao -> dao.deleteJoinEntities(List.of(joinParent(1L), joinParent(2L)), List.of("ownChildren", "checkedChildren")), false),
                new JoinDaoOperation("deleteAllJoinEntities (transaction)", dao -> dao.deleteAllJoinEntities(joinParent(1L)), false),
                new JoinDaoOperation("loadJoinEntities through the checked join DAO with an Executor",
                        dao -> dao.loadJoinEntities(joinParent(1L), List.of("checkedChildren"), executor), true),
                new JoinDaoOperation("loadJoinEntities of two entities through the checked join DAO with an Executor",
                        dao -> dao.loadJoinEntities(List.of(joinParent(1L), joinParent(2L)), List.of("checkedChildren"), executor), true),
                new JoinDaoOperation("loadAllJoinEntities with an Executor", dao -> dao.loadAllJoinEntities(joinParent(1L), executor), true),
                new JoinDaoOperation("deleteJoinEntities through the checked join DAO with an Executor",
                        dao -> dao.deleteJoinEntities(joinParent(1L), List.of("checkedChildren"), executor), true),
                new JoinDaoOperation("deleteJoinEntities of two entities through this DAO with an Executor",
                        dao -> dao.deleteJoinEntities(List.of(joinParent(1L), joinParent(2L)), List.of("ownChildren"), executor), true),
                new JoinDaoOperation("deleteAllJoinEntities with an Executor", dao -> dao.deleteAllJoinEntities(joinParent(1L), executor), true));
    }

    private static Connection connectionReturning(final PreparedStatement statement, final SQLException failure) {
        return mock(Connection.class, call -> {
            if (call.getMethod().getName().equals("prepareStatement") || call.getMethod().getName().equals("prepareCall")) {
                if (failure != null) {
                    throw failure;
                }
                return statement;
            }
            return RETURNS_DEFAULTS.answer(call);
        });
    }

    private static synchronized AcquisitionDao acquisitionDao() throws SQLException {
        if (acquisitionDao == null) {
            acquisitionDao = JdbcUtil.createDao(AcquisitionDao.class, switchingDataSource());
        }

        return acquisitionDao;
    }

    private static synchronized JoinParentDao joinParentDao() throws SQLException {
        if (joinParentDao == null) {
            final DataSource switching = switchingDataSource();

            checkedChildDao = JdbcUtil.createDao(CheckedChildDao.class, switching);
            joinParentDao = JdbcUtil.createDao(JoinParentDao.class, switching);
        }

        return joinParentDao;
    }

    private static synchronized DataSource switchingDataSource() throws SQLException {
        if (switchingDataSource == null) {
            final DataSource h2 = JdbcUtil.createHikariDataSource("jdbc:h2:mem:unchecked_acquisition;DB_CLOSE_DELAY=-1", "sa", "");

            try (Connection conn = h2.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE IF NOT EXISTS unchecked_acquisition (id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(32))");
                stmt.execute("CREATE TABLE IF NOT EXISTS unchecked_acquisition_parent (id BIGINT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(32))");
                stmt.execute("CREATE TABLE IF NOT EXISTS unchecked_acquisition_own_child (id BIGINT AUTO_INCREMENT PRIMARY KEY, parent_id BIGINT)");
                stmt.execute("CREATE TABLE IF NOT EXISTS unchecked_acquisition_checked_child (id BIGINT AUTO_INCREMENT PRIMARY KEY, parent_id BIGINT)");
            }

            switchingDataSource = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class },
                    (proxy, method, args) -> {
                        if (method.getName().equals("getConnection") && ACQUISITION_MODE.get() != 0) {
                            if (ACQUISITION_MODE.get() == 1) {
                                throw new SQLException("no connection", "08001");
                            }
                            return null;
                        }
                        try {
                            return method.invoke(h2, args);
                        } catch (final InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }

        return switchingDataSource;
    }

    private static JoinParent joinParent(final Long id) {
        final JoinParent entity = new JoinParent();
        entity.setId(id);
        entity.setName("p");
        return entity;
    }

    private static AcquisitionEntity acquisitionEntity(final Long id) {
        final AcquisitionEntity entity = new AcquisitionEntity();
        entity.setId(id);
        entity.setName("a");
        return entity;
    }

    private static DataSource transactionDataSource() {
        try {
            final Connection connection = Mockito.mock(Connection.class);
            Mockito.when(connection.getAutoCommit()).thenReturn(true);
            Mockito.when(connection.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);

            final DataSource dataSource = Mockito.mock(DataSource.class);
            Mockito.when(dataSource.getConnection()).thenReturn(connection);

            return dataSource;
        } catch (final SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    // ==================== Shared Fixtures ====================

    private record Preparation(String name, Function<PreparationDao, AbstractQuery<?, ?>> create, Class<?> queryType, int keys, boolean large) {
        void verifyPreparation(final Connection connection) throws SQLException {
            if (queryType == CallableQuery.class) {
                verify(connection).prepareCall(CALL_SQL);
            } else {
                switch (keys) {
                    case 0 -> verify(connection).prepareStatement(SQL);
                    case 1 -> verify(connection).prepareStatement(SQL, Statement.RETURN_GENERATED_KEYS);
                    case 2 -> verify(connection).prepareStatement(SQL, new int[] { 1 });
                    case 3 -> verify(connection).prepareStatement(SQL, new String[] { "id" });
                    default -> throw new AssertionError("Unknown generated-key mode: " + keys);
                }
            }
        }

        @Override
        public String toString() {
            return name;
        }
    }

    private record ConditionPreparation(String name, Function<AcquisitionDao, AbstractQuery<?, ?>> create, Class<?> queryType) {
        @Override
        public String toString() {
            return name;
        }
    }

    private record DaoOperation(String name, Consumer<AcquisitionDao> call, boolean translated) {
        @Override
        public String toString() {
            return name;
        }
    }

    private record JoinDaoOperation(String name, Consumer<JoinParentDao> call, boolean translated) {
        @Override
        public String toString() {
            return name;
        }
    }

    private interface TestUncheckedDao extends UncheckedDao<TestEntity, TestUncheckedDao> {
    }

    private interface PreparationDao extends UncheckedDao<TestEntity, PreparationDao> {
    }

    public static class TestEntity {
        private String name;
        private String status;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public String getStatus() {
            return status;
        }

        public void setStatus(final String status) {
            this.status = status;
        }
    }

    public static final class IdentifiedEntity {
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

    private interface IdentifiedUncheckedDao extends UncheckedDao<IdentifiedEntity, IdentifiedUncheckedDao> {
    }

    public static class ExtraPropertyEntity extends TestEntity {
        private String extra;

        public String getExtra() {
            return extra;
        }

        public void setExtra(final String extra) {
            this.extra = extra;
        }
    }

    public static final class ReadOnlyPropIdentifiedEntity {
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

        public String getDisplayLabel() {
            return id + ":" + name;
        }
    }

    private interface ReadOnlyPropUncheckedDao extends UncheckedDao<ReadOnlyPropIdentifiedEntity, ReadOnlyPropUncheckedDao> {
    }

    @Table("unchecked_acquisition")
    public static class AcquisitionEntity {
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

    public interface AcquisitionDao extends UncheckedCrudDao<AcquisitionEntity, Long, AcquisitionDao> {
    }

    public interface CheckedAcquisitionDao extends CrudDao<AcquisitionEntity, Long, CheckedAcquisitionDao> {
    }

    public interface CheckedParentDao extends CrudDao<JoinParent, Long, CheckedParentDao>, CrudJoinEntityHelper<JoinParent, Long, CheckedParentDao> {
    }

    @Table("unchecked_acquisition_parent")
    public static class JoinParent {
        @Id
        private Long id;
        private String name;
        @JoinedBy("id=OwnChild.parentId")
        private List<OwnChild> ownChildren;
        @JoinedBy("id=CheckedChild.parentId")
        private List<CheckedChild> checkedChildren;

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

        public List<OwnChild> getOwnChildren() {
            return ownChildren;
        }

        public void setOwnChildren(final List<OwnChild> ownChildren) {
            this.ownChildren = ownChildren;
        }

        public List<CheckedChild> getCheckedChildren() {
            return checkedChildren;
        }

        public void setCheckedChildren(final List<CheckedChild> checkedChildren) {
            this.checkedChildren = checkedChildren;
        }
    }

    @Table("unchecked_acquisition_own_child")
    public static class OwnChild {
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

    @Table("unchecked_acquisition_checked_child")
    public static class CheckedChild {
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

    public interface JoinParentDao extends UncheckedDao<JoinParent, JoinParentDao>, UncheckedJoinEntityHelper<JoinParent, JoinParentDao> {
    }

    public interface CheckedChildDao extends CrudDao<CheckedChild, Long, CheckedChildDao> {
    }

    public static class SimpleIdEntity {
        @Id
        private Long id;
        private String name;

        public SimpleIdEntity() {
        }

        public SimpleIdEntity(final Long id, final String name) {
            this.id = id;
            this.name = name;
        }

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

    public interface SimpleIdUncheckedDao extends UncheckedDao<SimpleIdEntity, SimpleIdUncheckedDao> {
    }

    @Table("no_id_unchecked_upsert_item")
    public static class NoIdUpsertItem {
        private String code;
        private String val;

        public NoIdUpsertItem() {
        }

        public NoIdUpsertItem(final String code, final String val) {
            this.code = code;
            this.val = val;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }

        public String getVal() {
            return val;
        }

        public void setVal(final String val) {
            this.val = val;
        }
    }

    public interface NoIdUncheckedUpsertDao extends UncheckedDao<NoIdUpsertItem, NoIdUncheckedUpsertDao> {
    }
}
