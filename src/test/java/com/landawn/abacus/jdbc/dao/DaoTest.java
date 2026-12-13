package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Executor;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.CallableQuery;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.NamedQuery;
import com.landawn.abacus.jdbc.PreparedQuery;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.u.Optional;
import com.landawn.abacus.util.stream.Stream;

public class DaoTest extends TestBase {

    interface TestDao extends Dao<TestEntity, TestDao> {
    }

    static final class TestEntity {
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

    @Test
    public void testPrepareQuery() throws SQLException {
        TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        DataSource dataSource = Mockito.mock(DataSource.class);
        Connection connection = Mockito.mock(Connection.class);
        PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        DatabaseMetaData metaData = Mockito.mock(DatabaseMetaData.class);

        when(dao.dataSource()).thenReturn(dataSource);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getDatabaseProductName()).thenReturn("MySQL");
        when(metaData.getDatabaseProductVersion()).thenReturn("8.0");
        when(connection.prepareStatement("SELECT * FROM demo")).thenReturn(stmt);

        PreparedQuery query = dao.prepareQuery("SELECT * FROM demo");

        assertNotNull(query);
        verify(connection).prepareStatement("SELECT * FROM demo");
    }

    @Test
    public void testPrepareNamedQuery() throws SQLException {
        TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        DataSource dataSource = Mockito.mock(DataSource.class);
        Connection connection = Mockito.mock(Connection.class);
        PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        DatabaseMetaData metaData = Mockito.mock(DatabaseMetaData.class);

        when(dao.dataSource()).thenReturn(dataSource);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getDatabaseProductName()).thenReturn("MySQL");
        when(metaData.getDatabaseProductVersion()).thenReturn("8.0");
        when(connection.prepareStatement("SELECT * FROM demo WHERE id = ?")).thenReturn(stmt);

        NamedQuery query = dao.prepareNamedQuery("SELECT * FROM demo WHERE id = :id");

        assertNotNull(query);
        verify(connection).prepareStatement("SELECT * FROM demo WHERE id = ?");
    }

    @Test
    public void testPrepareCallableQuery() throws SQLException {
        TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        DataSource dataSource = Mockito.mock(DataSource.class);
        Connection connection = Mockito.mock(Connection.class);
        CallableStatement stmt = Mockito.mock(CallableStatement.class);

        when(dao.dataSource()).thenReturn(dataSource);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareCall(anyString())).thenReturn(stmt);

        CallableQuery query = dao.prepareCallableQuery("{call demo_proc(?)}");

        assertNotNull(query);
        verify(connection).prepareCall("{call demo_proc(?)}");
    }

    @Test
    public void testCallAsync_UsesCurrentDao() throws Exception {
        TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        Executor executor = Runnable::run;

        when(dao.executor()).thenReturn(executor);

        TestDao result = dao.callAsync(it -> it).getNow(null);

        assertSame(dao, result);
    }

    @Test
    public void testPrepareQuery_KeyOverloads() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final PreparedQuery generatedKeysQuery = Mockito.mock(PreparedQuery.class);
        final PreparedQuery indexedKeysQuery = Mockito.mock(PreparedQuery.class);
        final PreparedQuery namedKeysQuery = Mockito.mock(PreparedQuery.class);

        when(dao.dataSource()).thenReturn(dataSource);

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.prepareQuery(dataSource, "INSERT INTO demo(name) VALUES (?)", true)).thenReturn(generatedKeysQuery);
            jdbcUtil.when(() -> JdbcUtil.prepareQuery(dataSource, "INSERT INTO demo(name) VALUES (?)", new int[] { 1 })).thenReturn(indexedKeysQuery);
            jdbcUtil.when(() -> JdbcUtil.prepareQuery(dataSource, "INSERT INTO demo(name) VALUES (?)", new String[] { "id" })).thenReturn(namedKeysQuery);

            assertSame(generatedKeysQuery, dao.prepareQuery("INSERT INTO demo(name) VALUES (?)", true));
            assertSame(indexedKeysQuery, dao.prepareQuery("INSERT INTO demo(name) VALUES (?)", new int[] { 1 }));
            assertSame(namedKeysQuery, dao.prepareQuery("INSERT INTO demo(name) VALUES (?)", new String[] { "id" }));
        }
    }

    @Test
    public void testPrepareNamedQuery_ParsedSqlKeyOverloads() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final ParsedSql parsedSql = Mockito.mock(ParsedSql.class);
        final NamedQuery generatedKeysQuery = Mockito.mock(NamedQuery.class);
        final NamedQuery indexedKeysQuery = Mockito.mock(NamedQuery.class);
        final NamedQuery namedKeysQuery = Mockito.mock(NamedQuery.class);

        when(dao.dataSource()).thenReturn(dataSource);

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.prepareNamedQuery(dataSource, parsedSql, true)).thenReturn(generatedKeysQuery);
            jdbcUtil.when(() -> JdbcUtil.prepareNamedQuery(dataSource, parsedSql, new int[] { 1 })).thenReturn(indexedKeysQuery);
            jdbcUtil.when(() -> JdbcUtil.prepareNamedQuery(dataSource, parsedSql, new String[] { "id" })).thenReturn(namedKeysQuery);

            assertSame(generatedKeysQuery, dao.prepareNamedQuery(parsedSql, true));
            assertSame(indexedKeysQuery, dao.prepareNamedQuery(parsedSql, new int[] { 1 }));
            assertSame(namedKeysQuery, dao.prepareNamedQuery(parsedSql, new String[] { "id" }));
        }
    }

    @Test
    public void testBatchSave_DefaultOverloads() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final List<TestEntity> entities = List.of(new TestEntity());

        Mockito.doNothing().when(dao).batchSave(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
        Mockito.doNothing().when(dao).batchSave(entities, List.of("name"), JdbcUtil.DEFAULT_BATCH_SIZE);
        Mockito.doNothing().when(dao).batchSave("insertUser", entities, JdbcUtil.DEFAULT_BATCH_SIZE);

        assertDoesNotThrow(() -> dao.batchSave(entities));
        assertDoesNotThrow(() -> dao.batchSave(entities, List.of("name")));
        assertDoesNotThrow(() -> dao.batchSave("insertUser", entities));
    }

    @Test
    public void testUpsert_UpdatePath_IgnoresIdProperty() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        final Condition condition = Mockito.mock(Condition.class);
        final TestEntity entity = new TestEntity();
        entity.setId(99L);
        entity.setName("updated");
        final TestEntity dbEntity = new TestEntity();
        dbEntity.setId(1L);
        dbEntity.setName("original");

        when(dao.findOnlyOne(condition)).thenReturn(Optional.of(dbEntity));
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.update(ArgumentMatchers.same(dbEntity), ArgumentMatchers.anyCollection(), ArgumentMatchers.same(condition))).thenReturn(1);

        final TestEntity result = dao.upsert(entity, condition);

        assertSame(dbEntity, result);
        assertEquals(1L, dbEntity.getId());
        assertEquals("updated", dbEntity.getName());
    }

    @Test
    public void testRunAsync_WithExplicitExecutor() {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Executor executor = Runnable::run;
        final Object[] observed = new Object[1];

        assertDoesNotThrow(() -> dao.runAsync(it -> observed[0] = it, executor).get());
        assertSame(dao, observed[0]);
    }

    @Test
    public void testPrepareQuery_WithStmtCreator() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final PreparedQuery pq = Mockito.mock(PreparedQuery.class);
        @SuppressWarnings("unchecked")
        final Throwables.BiFunction<Connection, String, PreparedStatement, SQLException> stmtCreator = Mockito.mock(Throwables.BiFunction.class);

        when(dao.dataSource()).thenReturn(dataSource);

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.prepareQuery(dataSource, "SELECT 1", stmtCreator)).thenReturn(pq);

            assertSame(pq, dao.prepareQuery("SELECT 1", stmtCreator));
        }
    }

    @Test
    public void testPrepareQuery_ConditionDelegatesToSelectPropNamesCondition() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final PreparedQuery pq = Mockito.mock(PreparedQuery.class);

        Mockito.doReturn(pq).when(dao).prepareQuery((Collection<String>) null, cond);

        assertSame(pq, dao.prepareQuery(cond));
        verify(dao).prepareQuery((Collection<String>) null, cond);
    }

    @Test
    public void testPrepareQueryForLargeResult_SqlString() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final PreparedQuery pq = Mockito.mock(PreparedQuery.class);

        when(dao.dataSource()).thenReturn(dataSource);

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.prepareQueryForLargeResult(dataSource, "SELECT * FROM demo")).thenReturn(pq);

            assertSame(pq, dao.prepareQueryForLargeResult("SELECT * FROM demo"));
        }
    }

    @Test
    public void testPrepareQueryForLargeResult_ConditionDelegatesToNullProps() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final PreparedQuery pq = Mockito.mock(PreparedQuery.class);

        Mockito.doReturn(pq).when(dao).prepareQueryForLargeResult((Collection<String>) null, cond);

        assertSame(pq, dao.prepareQueryForLargeResult(cond));
        verify(dao).prepareQueryForLargeResult((Collection<String>) null, cond);
    }

    @Test
    public void testPrepareNamedQuery_WithGenerateKeys() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final NamedQuery nq = Mockito.mock(NamedQuery.class);

        when(dao.dataSource()).thenReturn(dataSource);

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.prepareNamedQuery(dataSource, "INSERT INTO t VALUES (:v)", true)).thenReturn(nq);

            assertSame(nq, dao.prepareNamedQuery("INSERT INTO t VALUES (:v)", true));
        }
    }

    @Test
    public void testPrepareNamedQuery_WithReturnColumnIndexes() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final NamedQuery nq = Mockito.mock(NamedQuery.class);
        final int[] indexes = { 1 };

        when(dao.dataSource()).thenReturn(dataSource);

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.prepareNamedQuery(dataSource, "INSERT INTO t VALUES (:v)", indexes)).thenReturn(nq);

            assertSame(nq, dao.prepareNamedQuery("INSERT INTO t VALUES (:v)", indexes));
        }
    }

    @Test
    public void testPrepareNamedQuery_WithReturnColumnNames() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final NamedQuery nq = Mockito.mock(NamedQuery.class);
        final String[] cols = { "id" };

        when(dao.dataSource()).thenReturn(dataSource);

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.prepareNamedQuery(dataSource, "INSERT INTO t VALUES (:v)", cols)).thenReturn(nq);

            assertSame(nq, dao.prepareNamedQuery("INSERT INTO t VALUES (:v)", cols));
        }
    }

    @Test
    public void testPrepareNamedQuery_WithStmtCreator() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final NamedQuery nq = Mockito.mock(NamedQuery.class);
        @SuppressWarnings("unchecked")
        final Throwables.BiFunction<Connection, String, PreparedStatement, SQLException> stmtCreator = Mockito.mock(Throwables.BiFunction.class);

        when(dao.dataSource()).thenReturn(dataSource);

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.prepareNamedQuery(dataSource, "SELECT * FROM t WHERE id = :id", stmtCreator)).thenReturn(nq);

            assertSame(nq, dao.prepareNamedQuery("SELECT * FROM t WHERE id = :id", stmtCreator));
        }
    }

    @Test
    public void testPrepareNamedQuery_FromParsedSql() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final ParsedSql parsedSql = Mockito.mock(ParsedSql.class);
        final NamedQuery nq = Mockito.mock(NamedQuery.class);

        when(dao.dataSource()).thenReturn(dataSource);

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.prepareNamedQuery(dataSource, parsedSql)).thenReturn(nq);

            assertSame(nq, dao.prepareNamedQuery(parsedSql));
        }
    }

    @Test
    public void testPrepareNamedQuery_FromParsedSqlWithStmtCreator() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final ParsedSql parsedSql = Mockito.mock(ParsedSql.class);
        final NamedQuery nq = Mockito.mock(NamedQuery.class);
        @SuppressWarnings("unchecked")
        final Throwables.BiFunction<Connection, String, PreparedStatement, SQLException> stmtCreator = Mockito.mock(Throwables.BiFunction.class);

        when(dao.dataSource()).thenReturn(dataSource);

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.prepareNamedQuery(dataSource, parsedSql, stmtCreator)).thenReturn(nq);

            assertSame(nq, dao.prepareNamedQuery(parsedSql, stmtCreator));
        }
    }

    @Test
    public void testPrepareNamedQuery_ConditionDelegatesToNullProps() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final NamedQuery nq = Mockito.mock(NamedQuery.class);

        Mockito.doReturn(nq).when(dao).prepareNamedQuery((Collection<String>) null, cond);

        assertSame(nq, dao.prepareNamedQuery(cond));
        verify(dao).prepareNamedQuery((Collection<String>) null, cond);
    }

    @Test
    public void testPrepareNamedQueryForLargeResult_SqlString() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final NamedQuery nq = Mockito.mock(NamedQuery.class);

        when(dao.dataSource()).thenReturn(dataSource);

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.prepareNamedQueryForLargeResult(dataSource, "SELECT * FROM t")).thenReturn(nq);

            assertSame(nq, dao.prepareNamedQueryForLargeResult("SELECT * FROM t"));
        }
    }

    @Test
    public void testPrepareNamedQueryForLargeResult_ParsedSql() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final ParsedSql parsedSql = Mockito.mock(ParsedSql.class);
        final NamedQuery nq = Mockito.mock(NamedQuery.class);

        when(dao.dataSource()).thenReturn(dataSource);

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.prepareNamedQueryForLargeResult(dataSource, parsedSql)).thenReturn(nq);

            assertSame(nq, dao.prepareNamedQueryForLargeResult(parsedSql));
        }
    }

    @Test
    public void testPrepareNamedQueryForLargeResult_ConditionDelegatesToNullProps() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final NamedQuery nq = Mockito.mock(NamedQuery.class);

        Mockito.doReturn(nq).when(dao).prepareNamedQueryForLargeResult((Collection<String>) null, cond);

        assertSame(nq, dao.prepareNamedQueryForLargeResult(cond));
        verify(dao).prepareNamedQueryForLargeResult((Collection<String>) null, cond);
    }

    @Test
    public void testUpdate_SinglePropDelegatesToUpdateMap() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);

        when(dao.update(ArgumentMatchers.anyMap(), ArgumentMatchers.same(cond))).thenReturn(5);

        assertEquals(5, dao.update("name", "Alice", cond));
        verify(dao).update(ArgumentMatchers.anyMap(), ArgumentMatchers.same(cond));
    }

    @Test
    public void testUpdate_SinglePropRejectsInvalidArguments() {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);

        assertThrows(IllegalArgumentException.class, () -> dao.update(null, "Alice", cond));
        assertThrows(IllegalArgumentException.class, () -> dao.update("", "Alice", cond));
        assertThrows(IllegalArgumentException.class, () -> dao.update("   ", "Alice", cond));
        assertThrows(IllegalArgumentException.class, () -> dao.update("name", "Alice", (Condition) null));
    }

    static final class ReadOnlyPropEntity {
        @com.landawn.abacus.annotation.Id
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

    interface ReadOnlyPropDao extends Dao<ReadOnlyPropEntity, ReadOnlyPropDao> {
    }

    @Test
    public void testUpsert_UpdatePath_IgnoresReadOnlyGetterProperty() throws SQLException {
        final ReadOnlyPropDao dao = Mockito.mock(ReadOnlyPropDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        final Condition condition = Mockito.mock(Condition.class);
        final ReadOnlyPropEntity input = new ReadOnlyPropEntity();
        input.setId(99L);
        input.setName("updated");
        final ReadOnlyPropEntity stored = new ReadOnlyPropEntity();
        stored.setId(1L);
        stored.setName("original");

        when(dao.findOnlyOne(condition)).thenReturn(Optional.of(stored));
        when(dao.targetEntityClass()).thenReturn(ReadOnlyPropEntity.class);
        when(dao.update(eq(stored), anyCollection(), any(Condition.class))).thenReturn(1);

        assertSame(stored, dao.upsert(input, condition));
        assertEquals(1L, stored.getId());
        assertEquals("updated", stored.getName());
    }

    @Test
    public void testUpsert_WithUniquePropNames() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final TestEntity entity = new TestEntity();
        entity.setName("Bob");

        Mockito.doReturn(entity).when(dao).upsert(ArgumentMatchers.same(entity), ArgumentMatchers.any(Condition.class));

        final TestEntity result = dao.upsert(entity, List.of("name"));

        assertSame(entity, result);
        verify(dao).upsert(ArgumentMatchers.same(entity), ArgumentMatchers.any(Condition.class));
    }

    @Test
    public void testRunAsync_UsesDefaultExecutor() throws Exception {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);

        when(dao.executor()).thenReturn(Runnable::run);

        final boolean[] ran = { false };
        dao.runAsync(d -> ran[0] = true).get();

        assertTrue(ran[0]);
    }

    @Test
    public void testList_SinglePropNameDelegatesToCollection() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final List<String> expected = List.of("Alice");

        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        Mockito.doReturn(expected)
                .when(dao)
                .list(ArgumentMatchers.anyList(), ArgumentMatchers.same(cond), ArgumentMatchers.<Jdbc.RowMapper<? extends Object>> any());

        final List<String> result = dao.list("name", cond);

        assertSame(expected, result);
    }

    @Test
    public void testList_SinglePropWithRowMapper() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final Jdbc.RowMapper<String> rowMapper = rs -> rs.getString(1);
        final List<String> expected = List.of("X");

        when(dao.list(ArgumentMatchers.anyList(), ArgumentMatchers.same(cond), ArgumentMatchers.same(rowMapper))).thenReturn(expected);

        assertSame(expected, dao.list("name", cond, rowMapper));
    }

    @Test
    public void testList_SinglePropWithRowFilterAndMapper() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final Jdbc.RowFilter rowFilter = rs -> true;
        final Jdbc.RowMapper<String> rowMapper = rs -> rs.getString(1);
        final List<String> expected = List.of("Y");

        when(dao.list(ArgumentMatchers.anyList(), ArgumentMatchers.same(cond), ArgumentMatchers.same(rowFilter), ArgumentMatchers.same(rowMapper)))
                .thenReturn(expected);

        assertSame(expected, dao.list("name", cond, rowFilter, rowMapper));
    }

    @Test
    public void testStream_SinglePropName_DelegatesToCollectionWithRowMapper() {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        @SuppressWarnings("unchecked")
        final Stream<String> expected = Mockito.mock(Stream.class);

        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        Mockito.doReturn(expected)
                .when(dao)
                .stream(ArgumentMatchers.anyList(), ArgumentMatchers.same(cond), ArgumentMatchers.<Jdbc.RowMapper<? extends Object>> any());

        assertSame(expected, dao.stream("name", cond));
    }

    @Test
    public void testStream_SinglePropWithRowMapper_DelegatesToCollection() {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final Jdbc.RowMapper<String> rowMapper = rs -> rs.getString(1);
        @SuppressWarnings("unchecked")
        final Stream<String> expected = Mockito.mock(Stream.class);

        Mockito.doReturn(expected).when(dao).stream(ArgumentMatchers.anyList(), ArgumentMatchers.same(cond), ArgumentMatchers.same(rowMapper));

        assertSame(expected, dao.stream("name", cond, rowMapper));
    }

    @Test
    public void testStream_SinglePropWithRowFilterAndMapper_DelegatesToCollection() {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final Jdbc.RowFilter rowFilter = rs -> true;
        final Jdbc.RowMapper<String> rowMapper = rs -> rs.getString(1);
        @SuppressWarnings("unchecked")
        final Stream<String> expected = Mockito.mock(Stream.class);

        Mockito.doReturn(expected)
                .when(dao)
                .stream(ArgumentMatchers.anyList(), ArgumentMatchers.same(cond), ArgumentMatchers.same(rowFilter), ArgumentMatchers.same(rowMapper));

        assertSame(expected, dao.stream("name", cond, rowFilter, rowMapper));
    }

    @Test
    public void testForeach_WithSelectPropsAndRowConsumer_DelegatesToForEach() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final List<String> props = List.of("id", "name");
        final java.util.function.Consumer<DisposableObjArray> rowConsumer = row -> {
        };

        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        Mockito.doNothing().when(dao).forEach(ArgumentMatchers.same(props), ArgumentMatchers.same(cond), ArgumentMatchers.any(Jdbc.RowConsumer.class));

        dao.foreach(props, cond, rowConsumer);

        verify(dao).forEach(ArgumentMatchers.same(props), ArgumentMatchers.same(cond), ArgumentMatchers.any(Jdbc.RowConsumer.class));
    }

    @Test
    public void testForeach_WithCondAndRowConsumer_DelegatesToForEach() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final java.util.function.Consumer<DisposableObjArray> rowConsumer = row -> {
        };

        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        Mockito.doNothing().when(dao).forEach(ArgumentMatchers.same(cond), ArgumentMatchers.any(Jdbc.RowConsumer.class));

        dao.foreach(cond, rowConsumer);

        verify(dao).forEach(ArgumentMatchers.same(cond), ArgumentMatchers.any(Jdbc.RowConsumer.class));
    }

    @Test
    public void testUpsert_InsertPath_WhenEntityNotFound() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        final TestEntity entity = new TestEntity();
        entity.setName("new");

        when(dao.findOnlyOne(ArgumentMatchers.any())).thenReturn(Optional.empty());

        final TestEntity result = dao.upsert(entity, Mockito.mock(Condition.class));

        assertSame(entity, result);
        verify(dao).save(entity);
    }

    // Bean class without an ID, exercising the lenient merge supported by the base Dao.
    static class NoIdEntity {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    interface NoIdDao extends Dao<NoIdEntity, NoIdDao> {
    }

    static class NoIdSubtype extends NoIdEntity {
        private String extra;

        public String getExtra() {
            return extra;
        }

        public void setExtra(final String extra) {
            this.extra = extra;
        }
    }

    @ParameterizedTest
    @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
    void noIdUpsertIgnoresUnmappedSubtypeProperties(final boolean matchByProperties, final boolean nullName) throws SQLException {
        final NoIdDao dao = Mockito.mock(NoIdDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        final NoIdSubtype input = new NoIdSubtype();
        input.setName(nullName ? null : "updated");
        input.setExtra("not stored");
        final NoIdEntity stored = new NoIdEntity();
        stored.setName("retained");
        when(dao.findOnlyOne(any(Condition.class))).thenReturn(Optional.of(stored));
        when(dao.targetEntityClass()).thenReturn(NoIdEntity.class);
        Mockito.doReturn(1).when(dao).update(ArgumentMatchers.same(stored), any(Condition.class));

        assertSame(stored, matchByProperties ? dao.upsert(input, List.of("name")) : dao.upsert(input, Mockito.mock(Condition.class)));
        assertEquals(matchByProperties || nullName ? "retained" : "updated", stored.getName());
        verify(dao).update(ArgumentMatchers.same(stored), any(Condition.class));
    }

    @Test
    public void testUpsert_UpdatePath_WhenIdPropNamesEmpty_CopiesAllFields() throws SQLException {
        final NoIdDao dao = Mockito.mock(NoIdDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        final Condition condition = Mockito.mock(Condition.class);
        final NoIdEntity entity = new NoIdEntity();
        entity.setName("updated");
        final NoIdEntity dbEntity = new NoIdEntity();
        dbEntity.setName("original");

        when(dao.findOnlyOne(condition)).thenReturn(Optional.of(dbEntity));
        when(dao.targetEntityClass()).thenReturn(NoIdEntity.class);
        Mockito.doReturn(1).when(dao).update(ArgumentMatchers.same(dbEntity), ArgumentMatchers.same(condition));

        final NoIdEntity result = dao.upsert(entity, condition);

        assertSame(dbEntity, result);
        assertEquals("updated", dbEntity.getName());
    }

    @Tag("2025")
    @DisplayName("upsert update path with id uses id-based condition not original condition")
    @Test
    public void testUpsert_UpdatePath_WithId_UsesIdConditionForUpdate() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        final Condition condition = Mockito.mock(Condition.class);
        final TestEntity entity = new TestEntity();
        entity.setId(1L);
        entity.setName("updated");
        final TestEntity dbEntity = new TestEntity();
        dbEntity.setId(1L);
        dbEntity.setName("original");

        when(dao.findOnlyOne(condition)).thenReturn(Optional.of(dbEntity));
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.update(eq(dbEntity), anyCollection(), any(Condition.class))).thenReturn(1);

        final TestEntity result = dao.upsert(entity, condition);

        assertSame(dbEntity, result);
        assertEquals("updated", dbEntity.getName());
        verify(dao).update(eq(dbEntity), anyCollection(), argThat(c -> c != condition));
    }

    @Test
    void updateEntityWithConditionUsesAllUpdatableProperties() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final TestEntity entity = new TestEntity();
        entity.setId(1L);
        entity.setName("updated");
        final Condition condition = Mockito.mock(Condition.class);
        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        when(dao.update(ArgumentMatchers.same(entity), ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.same(condition))).thenReturn(1);

        assertEquals(1, dao.update(entity, condition));

        verify(dao).update(ArgumentMatchers.same(entity), argThat(props -> props.containsAll(List.of("id", "name"))), ArgumentMatchers.same(condition));
    }

    @Test
    public void testNotExists() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);

        when(dao.exists(cond)).thenReturn(true);
        assertEquals(false, dao.notExists(cond));

        when(dao.exists(cond)).thenReturn(false);
        assertEquals(true, dao.notExists(cond));
    }

    // propInfo is null when property name does not exist on entity class,
    // covering the ColumnOne.getObject() branch
    @Test
    public void testList_SinglePropNameNonExistentProperty() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final List<Object> expected = List.of("value");

        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        Mockito.doReturn(expected)
                .when(dao)
                .list(ArgumentMatchers.anyList(), ArgumentMatchers.same(cond), ArgumentMatchers.<Jdbc.RowMapper<? extends Object>> any());

        final List<Object> result = dao.list("nonexistent", cond);

        assertSame(expected, result);
    }

    // propInfo is null when property name does not exist on entity class,
    // covering the ColumnOne.getObject() branch in stream()
    @Test
    public void testStream_SinglePropNameNonExistentProperty() {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        @SuppressWarnings("unchecked")
        final Stream<Object> expected = Mockito.mock(Stream.class);

        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        Mockito.doReturn(expected)
                .when(dao)
                .stream(ArgumentMatchers.anyList(), ArgumentMatchers.same(cond), ArgumentMatchers.<Jdbc.RowMapper<? extends Object>> any());

        assertSame(expected, dao.stream("nonexistent", cond));
    }

    @Test
    public void testPrepareCallableQuery_WithStmtCreator_DelegatesToJdbcUtil() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final CallableQuery expected = Mockito.mock(CallableQuery.class);
        @SuppressWarnings("unchecked")
        final Throwables.BiFunction<Connection, String, CallableStatement, SQLException> stmtCreator = Mockito.mock(Throwables.BiFunction.class);

        when(dao.dataSource()).thenReturn(dataSource);

        try (MockedStatic<JdbcUtil> jdbcUtil = Mockito.mockStatic(JdbcUtil.class)) {
            jdbcUtil.when(() -> JdbcUtil.prepareCallableQuery(dataSource, "{call demo_proc(?)}", stmtCreator)).thenReturn(expected);

            assertSame(expected, dao.prepareCallableQuery("{call demo_proc(?)}", stmtCreator));
        }
    }

    static class IdBaseEntity {
        @com.landawn.abacus.annotation.Id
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

    // A subclass the DAO does not persist: its extra id property and column exist only here.
    static final class IdSubEntity extends IdBaseEntity {
        @com.landawn.abacus.annotation.Id
        private Long subKey;
        private String extra;

        public Long getSubKey() {
            return subKey;
        }

        public void setSubKey(final Long subKey) {
            this.subKey = subKey;
        }

        public String getExtra() {
            return extra;
        }

        public void setExtra(final String extra) {
            this.extra = extra;
        }
    }

    interface IdBaseEntityDao extends Dao<IdBaseEntity, IdBaseEntityDao> {
    }

    // Dao.upsert(entity, matchPropNames) of an entity subclass resolves the match names against the DAO's entity class (a
    // subclass-only property is rejected before the lookup), and the update of the loaded row uses that class's id and
    // updatable properties (the subclass's extra id property and column used to decide them).
    @SuppressWarnings("unchecked")
    @Test
    public void testUpsertByMatchProperties_EntitySubclass_UsesTheDaoEntityClass() throws SQLException {
        final IdBaseEntityDao dao = Mockito.mock(IdBaseEntityDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(dao).dataSource();
        Mockito.doReturn(IdBaseEntity.class).when(dao).targetEntityClass();
        final IdSubEntity entity = new IdSubEntity();
        entity.setId(1L);
        entity.setName("new");

        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.upsert(entity, List.of("extra"))).getMessage().contains("extra"));
        verify(dao, Mockito.never()).findOnlyOne(any(Condition.class));

        // The loaded row is a subclass instance too, so the merge accepts the subclass's properties; only the class that decides
        // the id and update properties differs (its subKey is null: as an id property it would select the by-cond path).
        final IdSubEntity stored = new IdSubEntity();
        stored.setId(1L);
        stored.setName("old");
        Mockito.doReturn(Optional.of(stored)).when(dao).findOnlyOne(any(Condition.class));
        Mockito.doReturn(1).when(dao).update(ArgumentMatchers.same(stored), anyCollection(), any(Condition.class));

        assertSame(stored, dao.upsert(entity, List.of("name")));
        // Stored match property values are preserved during merge (consistent with CrudDao.batchUpsert).
        assertEquals("old", stored.getName());
        final org.mockito.ArgumentCaptor<Collection<String>> propNames = org.mockito.ArgumentCaptor.forClass(Collection.class);
        final org.mockito.ArgumentCaptor<Condition> updateCond = org.mockito.ArgumentCaptor.forClass(Condition.class);
        verify(dao).update(ArgumentMatchers.same(stored), propNames.capture(), updateCond.capture());
        // The DAO entity's updatable properties (not extra), and its id (not subKey) addresses the row.
        assertEquals(List.of("name"), List.copyOf(propNames.getValue()));
        assertEquals(List.of(1L), updateCond.getValue().parameters().stream().map(p -> p instanceof final DaoUtil.TypedParameter t ? t.value() : p).toList());
    }

    /**
     * A data source for the DAO's {@code dataSource()}: upsert and batchUpsert ask whether a transaction is active on it (they
     * run their lookup and writes in one scope inside a transaction, and batchUpsert of several entities outside one too), and
     * its connections let such a scope begin and complete.
     */
    private static javax.sql.DataSource transactionDataSource() {
        try {
            final java.sql.Connection connection = Mockito.mock(java.sql.Connection.class);
            Mockito.when(connection.getAutoCommit()).thenReturn(true);
            Mockito.when(connection.getTransactionIsolation()).thenReturn(java.sql.Connection.TRANSACTION_READ_COMMITTED);

            final javax.sql.DataSource dataSource = Mockito.mock(javax.sql.DataSource.class);
            Mockito.when(dataSource.getConnection()).thenReturn(connection);

            return dataSource;
        } catch (final java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A mocked statement whose fetch direction (initially REVERSE) and fetch size (initially 17) are tracked in the arrays. */
    static PreparedStatement fetchTrackingStatement(final int[] fetchDirection, final int[] fetchSize) throws SQLException {
        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        fetchDirection[0] = java.sql.ResultSet.FETCH_REVERSE;
        fetchSize[0] = 17;
        when(stmt.getFetchDirection()).thenAnswer(inv -> fetchDirection[0]);
        when(stmt.getFetchSize()).thenAnswer(inv -> fetchSize[0]);
        Mockito.doAnswer(inv -> {
            fetchDirection[0] = inv.getArgument(0);
            return null;
        }).when(stmt).setFetchDirection(ArgumentMatchers.anyInt());
        Mockito.doAnswer(inv -> {
            fetchSize[0] = inv.getArgument(0);
            return null;
        }).when(stmt).setFetchSize(ArgumentMatchers.anyInt());
        return stmt;
    }

    // Regression: the Condition overloads of prepare(Named)QueryForLargeResult changed the fetch direction/size directly on
    // the statement, so closing the query did not restore them and a driver/pool statement cache handed them to later
    // users of the statement; the String/ParsedSql overloads (JdbcUtil) already restored them.
    @Test
    public void testPrepareQueryForLargeResult_ConditionOverloadsRestoreFetchPropertiesOnClose() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final List<String> props = List.of("id");
        final int[] fetchDirection = new int[1];
        final int[] fetchSize = new int[1];
        final PreparedStatement stmt = fetchTrackingStatement(fetchDirection, fetchSize);
        final Connection conn = Mockito.mock(Connection.class);
        when(conn.prepareStatement(anyString())).thenReturn(stmt);

        Mockito.doReturn(JdbcUtil.prepareQuery(conn, "SELECT 1")).when(dao).prepareQuery(props, cond);
        try (PreparedQuery pq = dao.prepareQueryForLargeResult(props, cond)) {
            assertEquals(java.sql.ResultSet.FETCH_FORWARD, fetchDirection[0]);
            assertEquals(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET, fetchSize[0]);
        }
        assertEquals(java.sql.ResultSet.FETCH_REVERSE, fetchDirection[0]);
        assertEquals(17, fetchSize[0]);

        Mockito.doReturn(JdbcUtil.prepareNamedQuery(conn, "SELECT :id")).when(dao).prepareNamedQuery(props, cond);
        try (NamedQuery nq = dao.prepareNamedQueryForLargeResult(props, cond)) {
            assertEquals(java.sql.ResultSet.FETCH_FORWARD, fetchDirection[0]);
            assertEquals(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET, fetchSize[0]);
        }
        assertEquals(java.sql.ResultSet.FETCH_REVERSE, fetchDirection[0]);
        assertEquals(17, fetchSize[0]);

        // A negative driver streaming fetch size (MySQL Integer.MIN_VALUE) is preserved, and so is a larger one.
        for (final int preset : new int[] { Integer.MIN_VALUE, JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET + 1 }) {
            Mockito.doReturn(JdbcUtil.prepareQuery(conn, "SELECT 1")).when(dao).prepareQuery(props, cond);
            fetchSize[0] = preset;
            try (PreparedQuery pq = dao.prepareQueryForLargeResult(props, cond)) {
                assertEquals(preset, fetchSize[0]);
            }
        }
    }

    @Test
    public void testPrepareQueryForLargeResult_ConfigurationFailureClosesQueryAndKeepsFailure() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final List<String> props = List.of("id");
        final int[] fetchDirection = new int[1];
        final int[] fetchSize = new int[1];
        final PreparedStatement stmt = fetchTrackingStatement(fetchDirection, fetchSize);
        final SQLException failure = new SQLException("fetch size rejected");
        Mockito.doThrow(failure).when(stmt).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        final Connection conn = Mockito.mock(Connection.class);
        when(conn.prepareStatement(anyString())).thenReturn(stmt);

        final PreparedQuery pq = JdbcUtil.prepareQuery(conn, "SELECT 1");
        Mockito.doReturn(pq).when(dao).prepareQuery(props, cond);

        assertSame(failure, assertThrows(SQLException.class, () -> dao.prepareQueryForLargeResult(props, cond)));
        verify(stmt).close();
        assertEquals(java.sql.ResultSet.FETCH_REVERSE, fetchDirection[0], "the changed fetch direction is restored by the close");
    }

    // list/stream of a single property reject a blank name (they used to reject only a null or empty one).
    @Test
    public void testListAndStreamOfSingleProperty_RejectBlankName() {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);

        for (final String blank : List.of(" ", "\t")) {
            assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.list(blank, cond)).getMessage().contains("singleSelectPropName"));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.stream(blank, cond)).getMessage().contains("singleSelectPropName"));
        }
    }

    static final class NothingUpdatableEntity {
        @com.landawn.abacus.annotation.NonUpdatable
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    interface NothingUpdatableDao extends Dao<NothingUpdatableEntity, NothingUpdatableDao> {
    }

    static final class IdOnlyEntity {
        @com.landawn.abacus.annotation.Id
        private Long id;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }
    }

    interface IdOnlyDao extends Dao<IdOnlyEntity, IdOnlyDao> {
    }

    // An upsert that finds the row but has nothing to update (no updatable property, or only ID properties) issues no UPDATE.
    @Test
    public void testUpsertWithCondition_NothingToUpdate_IssuesNoUpdate() throws SQLException {
        final NothingUpdatableDao noIdDao = Mockito.mock(NothingUpdatableDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(noIdDao).dataSource();
        Mockito.doReturn(NothingUpdatableEntity.class).when(noIdDao).targetEntityClass();
        final NothingUpdatableEntity stored = new NothingUpdatableEntity();
        stored.setName("stored");
        final Condition cond = Mockito.mock(Condition.class);
        when(noIdDao.findOnlyOne(cond)).thenReturn(Optional.of(stored));

        final NothingUpdatableEntity input = new NothingUpdatableEntity();
        input.setName("input");
        assertSame(stored, noIdDao.upsert(input, cond));
        verify(noIdDao, Mockito.never()).update(any(NothingUpdatableEntity.class), any(Condition.class));
        verify(noIdDao, Mockito.never()).update(any(NothingUpdatableEntity.class), anyCollection(), any(Condition.class));

        final IdOnlyDao idOnlyDao = Mockito.mock(IdOnlyDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(idOnlyDao).dataSource();
        Mockito.doReturn(IdOnlyEntity.class).when(idOnlyDao).targetEntityClass();
        final IdOnlyEntity storedRow = new IdOnlyEntity();
        storedRow.setId(5L);
        when(idOnlyDao.findOnlyOne(cond)).thenReturn(Optional.of(storedRow));

        final IdOnlyEntity idInput = new IdOnlyEntity();
        idInput.setId(5L);
        assertSame(storedRow, idOnlyDao.upsert(idInput, cond));
        verify(idOnlyDao, Mockito.never()).update(any(IdOnlyEntity.class), any(Condition.class));
        verify(idOnlyDao, Mockito.never()).update(any(IdOnlyEntity.class), anyCollection(), any(Condition.class));
    }
}
