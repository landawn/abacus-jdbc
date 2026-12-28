package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import javax.sql.DataSource;
import javax.sql.rowset.serial.SerialBlob;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.NonUpdatable;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.CallableQuery;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.jdbc.NamedQuery;
import com.landawn.abacus.jdbc.PreparedQuery;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.jdbc.annotation.BindList;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.annotation.SqlFragmentList;
import com.landawn.abacus.jdbc.dao.CrudDaoTest.IdAnnotatedCrudDao;
import com.landawn.abacus.jdbc.dao.CrudDaoTest.IdAnnotatedEntity;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.ContinuableFuture;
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

    // ==================== Query Preparation (DaoBase) ====================

    @Test
    public void testPrepareQuery() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final Connection connection = Mockito.mock(Connection.class);
        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        final DatabaseMetaData metaData = Mockito.mock(DatabaseMetaData.class);

        when(dao.dataSource()).thenReturn(dataSource);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getDatabaseProductName()).thenReturn("MySQL");
        when(metaData.getDatabaseProductVersion()).thenReturn("8.0");
        when(connection.prepareStatement("SELECT * FROM demo")).thenReturn(stmt);

        final PreparedQuery query = dao.prepareQuery("SELECT * FROM demo");

        assertNotNull(query);
        verify(connection).prepareStatement("SELECT * FROM demo");
    }

    @Test
    public void testPrepareOverloadsValidateBeforeCallingDataSource() {
        final TestDao dao = mock(TestDao.class, CALLS_REAL_METHODS);
        doAnswer(inv -> {
            throw new AssertionError("dataSource() must not be invoked on invalid arguments");
        }).when(dao).dataSource();

        final ParsedSql parsed = ParsedSql.parse("SELECT 1");

        assertThrows(IllegalArgumentException.class, () -> dao.prepareQuery((String) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareQuery(""));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareQueryForLargeResult((String) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareQueryForLargeResult(""));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery((String) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery("   "));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery((ParsedSql) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQueryForLargeResult((String) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQueryForLargeResult("   "));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQueryForLargeResult((ParsedSql) null));

        assertThrows(IllegalArgumentException.class, () -> dao.prepareQuery("", true));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareQuery("SELECT 1", (int[]) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareQuery("SELECT 1", new int[0]));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareQuery("SELECT 1", (String[]) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareQuery("SELECT 1", new String[0]));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery("   ", true));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery("SELECT 1", (int[]) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery("SELECT 1", new int[0]));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery("SELECT 1", (String[]) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery("SELECT 1", new String[0]));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery((ParsedSql) null, true));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(parsed, (int[]) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(parsed, new int[0]));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(parsed, (String[]) null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery(parsed, new String[0]));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareNamedQuery("   ", (c, s) -> null));
        assertThrows(IllegalArgumentException.class, () -> dao.prepareCallableQuery(""));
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
            assertEquals(ResultSet.FETCH_FORWARD, fetchDirection[0]);
            assertEquals(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET, fetchSize[0]);
        }
        assertEquals(ResultSet.FETCH_REVERSE, fetchDirection[0]);
        assertEquals(17, fetchSize[0]);

        Mockito.doReturn(JdbcUtil.prepareNamedQuery(conn, "SELECT :id")).when(dao).prepareNamedQuery(props, cond);
        try (NamedQuery nq = dao.prepareNamedQueryForLargeResult(props, cond)) {
            assertEquals(ResultSet.FETCH_FORWARD, fetchDirection[0]);
            assertEquals(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET, fetchSize[0]);
        }
        assertEquals(ResultSet.FETCH_REVERSE, fetchDirection[0]);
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
        assertEquals(ResultSet.FETCH_REVERSE, fetchDirection[0], "the changed fetch direction is restored by the close");
    }

    @Test
    public void testPrepareNamedQuery() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final Connection connection = Mockito.mock(Connection.class);
        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        final DatabaseMetaData metaData = Mockito.mock(DatabaseMetaData.class);

        when(dao.dataSource()).thenReturn(dataSource);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metaData);
        when(metaData.getDatabaseProductName()).thenReturn("MySQL");
        when(metaData.getDatabaseProductVersion()).thenReturn("8.0");
        when(connection.prepareStatement("SELECT * FROM demo WHERE id = ?")).thenReturn(stmt);

        final NamedQuery query = dao.prepareNamedQuery("SELECT * FROM demo WHERE id = :id");

        assertNotNull(query);
        verify(connection).prepareStatement("SELECT * FROM demo WHERE id = ?");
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
    public void testPrepareCallableQuery() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final DataSource dataSource = Mockito.mock(DataSource.class);
        final Connection connection = Mockito.mock(Connection.class);
        final CallableStatement stmt = Mockito.mock(CallableStatement.class);

        when(dao.dataSource()).thenReturn(dataSource);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareCall(anyString())).thenReturn(stmt);

        final CallableQuery query = dao.prepareCallableQuery("{call demo_proc(?)}");

        assertNotNull(query);
        verify(connection).prepareCall("{call demo_proc(?)}");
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

    // ==================== Insert / Save ====================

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

    // ==================== Read Defaults ====================

    @Test
    public void testNotExists() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);

        when(dao.exists(cond)).thenReturn(true);
        assertEquals(false, dao.notExists(cond));

        when(dao.exists(cond)).thenReturn(false);
        assertEquals(true, dao.notExists(cond));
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

    // propInfo is null when property name does not exist on entity class, covering the ColumnOne.getObject() branch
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

    // propInfo is null when property name does not exist on entity class, covering the ColumnOne.getObject() branch in stream()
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
    public void testListAndStreamOfSingleProperty_RejectBlankName() {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);

        for (final String blank : List.of(" ", "\t")) {
            assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.list(blank, cond)).getMessage().contains("singleSelectPropName"));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.stream(blank, cond)).getMessage().contains("singleSelectPropName"));
        }
    }

    @Test
    public void testForeach_WithSelectPropsAndRowConsumer_DelegatesToForEach() throws SQLException {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Condition cond = Mockito.mock(Condition.class);
        final List<String> props = List.of("id", "name");
        final Consumer<DisposableObjArray> rowConsumer = row -> {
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
        final Consumer<DisposableObjArray> rowConsumer = row -> {
        };

        when(dao.targetEntityClass()).thenReturn(TestEntity.class);
        Mockito.doNothing().when(dao).forEach(ArgumentMatchers.same(cond), ArgumentMatchers.any(Jdbc.RowConsumer.class));

        dao.foreach(cond, rowConsumer);

        verify(dao).forEach(ArgumentMatchers.same(cond), ArgumentMatchers.any(Jdbc.RowConsumer.class));
    }

    // ==================== Update & Upsert ====================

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

    // Dao.upsert(entity, matchPropNames) of an entity subclass resolves the match names against the DAO's entity class (a
    // subclass-only property is rejected before the lookup), and the update of the loaded row uses that class's id and
    // updatable properties.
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
        verify(dao, never()).findOnlyOne(any(Condition.class));

        final IdSubEntity stored = new IdSubEntity();
        stored.setId(1L);
        stored.setName("old");
        Mockito.doReturn(Optional.of(stored)).when(dao).findOnlyOne(any(Condition.class));
        Mockito.doReturn(1).when(dao).update(ArgumentMatchers.same(stored), anyCollection(), any(Condition.class));

        assertSame(stored, dao.upsert(entity, List.of("name")));
        // Stored match property values are preserved during merge (consistent with CrudDao.batchUpsert).
        assertEquals("old", stored.getName());
        final ArgumentCaptor<Collection<String>> propNames = ArgumentCaptor.forClass(Collection.class);
        final ArgumentCaptor<Condition> updateCond = ArgumentCaptor.forClass(Condition.class);
        verify(dao).update(ArgumentMatchers.same(stored), propNames.capture(), updateCond.capture());
        // The DAO entity's updatable properties (not extra), and its id (not subKey) addresses the row.
        assertEquals(List.of("name"), List.copyOf(propNames.getValue()));
        assertEquals(List.of(1L), updateCond.getValue().parameters().stream().map(p -> p instanceof final DaoUtil.TypedParameter t ? t.value() : p).toList());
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
        verify(noIdDao, never()).update(any(NothingUpdatableEntity.class), any(Condition.class));
        verify(noIdDao, never()).update(any(NothingUpdatableEntity.class), anyCollection(), any(Condition.class));

        final IdOnlyDao idOnlyDao = Mockito.mock(IdOnlyDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(transactionDataSource()).when(idOnlyDao).dataSource();
        Mockito.doReturn(IdOnlyEntity.class).when(idOnlyDao).targetEntityClass();
        final IdOnlyEntity storedRow = new IdOnlyEntity();
        storedRow.setId(5L);
        when(idOnlyDao.findOnlyOne(cond)).thenReturn(Optional.of(storedRow));

        final IdOnlyEntity idInput = new IdOnlyEntity();
        idInput.setId(5L);
        assertSame(storedRow, idOnlyDao.upsert(idInput, cond));
        verify(idOnlyDao, never()).update(any(IdOnlyEntity.class), any(Condition.class));
        verify(idOnlyDao, never()).update(any(IdOnlyEntity.class), anyCollection(), any(Condition.class));
    }

    @SuppressWarnings("unchecked")
    @Test
    public void testUpdateWithConditionFallsBackToEntityClassWhenTargetEntityClassIsNull() throws SQLException {
        final UpsertItemDao checkedDao = mock(UpsertItemDao.class, CALLS_REAL_METHODS);
        doReturn(null).when(checkedDao).targetEntityClass();

        final Condition cond = Filters.eq("id", 1L);
        final UpsertItem entity = new UpsertItem(1L, "alice");
        doReturn(1).when(checkedDao).update(eq(entity), anyCollection(), eq(cond));

        assertEquals(1, checkedDao.update(entity, cond));

        final ArgumentCaptor<Collection<String>> checkedProps = ArgumentCaptor.forClass(Collection.class);
        verify(checkedDao).update(eq(entity), checkedProps.capture(), eq(cond));
        assertTrue(checkedProps.getValue().contains("name"));
    }

    @Test
    public void testUpsertThrowsDuplicateResultOnMultiRowUpdateAndPreservesStoredMatchValues() throws SQLException {
        // Part 1a: no-ID entity path where update(row, cond) updates > 1 row -> DuplicateResultException
        final NoIdUpsertDao noIdDao = mock(NoIdUpsertDao.class, CALLS_REAL_METHODS);
        doReturn(mock(DataSource.class)).when(noIdDao).dataSource();
        doReturn(NoIdUpsertItem.class).when(noIdDao).targetEntityClass();
        final Condition noIdCond = Filters.eq("code", "A");
        final NoIdUpsertItem existingNoId = new NoIdUpsertItem("A", "old");
        doReturn(Optional.of(existingNoId)).when(noIdDao).findOnlyOne(noIdCond);
        doReturn(2).when(noIdDao).update(any(NoIdUpsertItem.class), eq(noIdCond));

        assertThrows(DuplicateResultException.class, () -> noIdDao.upsert(new NoIdUpsertItem("A", "new"), noIdCond));

        // Part 1b: nullable-ID entity path where existing row has null ID and update(row, cols, cond) updates > 1 row
        final UpsertItemDao idDao = mock(UpsertItemDao.class, CALLS_REAL_METHODS);
        doReturn(mock(DataSource.class)).when(idDao).dataSource();
        doReturn(UpsertItem.class).when(idDao).targetEntityClass();
        final Condition idCond = Filters.eq("name", "dup");
        final UpsertItem existingNullId = new UpsertItem(null, "dup");
        doReturn(Optional.of(existingNullId)).when(idDao).findOnlyOne(idCond);
        doReturn(2).when(idDao).update(any(UpsertItem.class), anyCollection(), eq(idCond));

        assertThrows(DuplicateResultException.class, () -> idDao.upsert(new UpsertItem(null, "newName"), idCond));

        // Part 2: H2 integration for Dao.upsert(entity, matchPropNames) preserving stored match spelling
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:dao_upsert_preserve_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection()) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE no_id_upsert_item (code VARCHAR_IGNORECASE(32), val VARCHAR(64))");
            JdbcUtil.executeUpdate(conn, "INSERT INTO no_id_upsert_item VALUES ('ABC', 'old')");

            final NoIdUpsertDao h2Dao = JdbcUtil.createDao(NoIdUpsertDao.class, ds);
            final NoIdUpsertItem updated = h2Dao.upsert(new NoIdUpsertItem("abc", "new"), List.of("code"));
            assertEquals("ABC", updated.getCode(), "stored match column value must be preserved during upsert merge");
            assertEquals("new", updated.getVal());

            final NoIdUpsertItem stored = h2Dao.findOnlyOne(Filters.eq("code", "abc")).orElseThrow();
            assertEquals("ABC", stored.getCode());
            assertEquals("new", stored.getVal());
        }
    }

    // ==================== Async Helpers ====================

    @Test
    public void testCallAsync_UsesCurrentDao() throws Exception {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Executor executor = Runnable::run;

        when(dao.executor()).thenReturn(executor);

        final TestDao result = dao.callAsync(it -> it).getNow(null);

        assertSame(dao, result);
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
    public void testRunAsync_WithExplicitExecutor() {
        final TestDao dao = Mockito.mock(TestDao.class, Mockito.CALLS_REAL_METHODS);
        final Executor executor = Runnable::run;
        final Object[] observed = new Object[1];

        assertDoesNotThrow(() -> dao.runAsync(it -> observed[0] = it, executor).get());
        assertSame(dao, observed[0]);
    }

    // The documented failure contract of the async helpers on generated DAOs: a failure of the action, a checked
    // SQLException included, stays in the returned future, while a rejected submission and an invalid argument are
    // thrown by the call itself.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    public void asyncHelpers_failingActionOrRejectedSubmission_reportTheFailureAsDocumented(final boolean unchecked) throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:dao_async_contract_" + UUID.randomUUID());

        try (Connection keeper = ds.getConnection();
             Statement stmt = keeper.createStatement()) {
            stmt.execute("CREATE TABLE select_row(id BIGINT PRIMARY KEY, name VARCHAR)");
            stmt.execute("INSERT INTO select_row VALUES(1,'a')");

            if (unchecked) {
                final ReadOpsTest.UncheckedSelectRowDao dao = JdbcUtil.createDao(ReadOpsTest.UncheckedSelectRowDao.class, ds);
                assertAsyncFailureContract(dao);

                // An unchecked DAO passed to the action reports its own SQL failures unchecked.
                final ContinuableFuture<Integer> failedCount = dao.callAsync(d -> d.count(Filters.expr("no_such_column = 1")), Runnable::run);
                assertInstanceOf(UncheckedSQLException.class, assertThrows(ExecutionException.class, failedCount::get).getCause());
            } else {
                final ReadOpsTest.SelectRowDao dao = JdbcUtil.createDao(ReadOpsTest.SelectRowDao.class, ds);
                assertAsyncFailureContract(dao);

                final ContinuableFuture<Integer> failedCount = dao.callAsync(d -> d.count(Filters.expr("no_such_column = 1")), Runnable::run);
                assertInstanceOf(SQLException.class, assertThrows(ExecutionException.class, failedCount::get).getCause());
            }
        }
    }

    private static <TD extends DaoBase<ReadOpsTest.SelectRow, TD>> void assertAsyncFailureContract(final TD dao) throws Exception {
        final Executor inline = Runnable::run;
        final SQLException failure = new SQLException("boom", "S0001");

        assertSame(dao, dao.callAsync(d -> d, inline).get());
        assertEquals(Integer.valueOf(1), dao.callAsync(d -> 1, inline).get());

        final ContinuableFuture<Object> failedCall = dao.callAsync(d -> {
            throw failure;
        }, inline);
        assertSame(failure, assertThrows(ExecutionException.class, failedCall::get).getCause());

        final ContinuableFuture<Void> failedRun = dao.runAsync(d -> {
            throw failure;
        }, inline);
        assertSame(failure, assertThrows(ExecutionException.class, failedRun::get).getCause());

        final RejectedExecutionException rejection = new RejectedExecutionException("full");
        final Executor rejecting = task -> {
            throw rejection;
        };
        assertSame(rejection, assertThrows(RejectedExecutionException.class, () -> dao.callAsync(d -> 1, rejecting)));
        assertSame(rejection, assertThrows(RejectedExecutionException.class, () -> dao.runAsync(d -> {
        }, rejecting)));

        assertThrows(IllegalArgumentException.class, () -> dao.callAsync(null));
        assertThrows(IllegalArgumentException.class, () -> dao.callAsync(null, inline));
        assertThrows(IllegalArgumentException.class, () -> dao.callAsync(d -> 1, null));
        assertThrows(IllegalArgumentException.class, () -> dao.runAsync(null));
        assertThrows(IllegalArgumentException.class, () -> dao.runAsync(null, inline));
        assertThrows(IllegalArgumentException.class, () -> dao.runAsync(d -> {
        }, null));
    }

    // ==================== Forwarded Selection Observer ====================

    @Nested
    class ForwardedSelectionObserverTests {
        @Test
        void reentrantListCallsClaimTheirOwnSelectionOnce() {
            final Object proxy = new Object();
            final List<Selection> reports = new ArrayList<>();
            final Object outer = DaoUtil.observeForwardedArgument(proxy, (columns, after) -> reports.add(new Selection("outer", columns, after)));
            try {
                final Object inner = DaoUtil.observeForwardedArgument(proxy, (columns, after) -> reports.add(new Selection("inner", columns, after)));
                try {
                    assertNull(DaoUtil.claimForwardedArgumentObserver(proxy, "ItemDao.findFirst"));
                    final Object innerCall = DaoUtil.claimForwardedArgumentObserver(proxy, "ItemDao.list");
                    assertSame(inner, innerCall);
                    DaoUtil.reportForwardedArgument(innerCall, List.of("name"), false);
                } finally {
                    DaoUtil.stopObservingForwardedArgument(inner);
                }

                final Object outerCall = DaoUtil.claimForwardedArgumentObserver(proxy, "ItemDao.list");
                assertSame(outer, outerCall);
                assertNull(DaoUtil.claimForwardedArgumentObserver(proxy, "ItemDao.list"));
                DaoUtil.reportForwardedArgument(outerCall, List.of("id", "name"), true);
            } finally {
                DaoUtil.stopObservingForwardedArgument(outer);
            }

            assertEquals(List.of(new Selection("inner", List.of("name"), false), new Selection("outer", List.of("id", "name"), true)), reports);
        }

        @Test
        void abandoningANestedCallPreservesTheObservationForAnEqualButDistinctProxy() {
            final ProxyKey outer = new ProxyKey("items");
            final ProxyKey inner = new ProxyKey("items");
            final List<Selection> reports = new ArrayList<>();
            final Object pending = DaoUtil.observeForwardedArgument(outer, (columns, after) -> reports.add(new Selection("outer", columns, after)));
            try {
                final Object abandoned = DaoUtil.observeForwardedArgument(inner, (columns, after) -> fail("nested call was never dispatched"));
                try {
                    final Object unrelated = DaoUtil.claimForwardedArgumentObserver(outer, "ItemDao.list");
                    assertNull(unrelated);
                    DaoUtil.reportForwardedArgument(unrelated, List.of("wrong"), true);
                } finally {
                    DaoUtil.stopObservingForwardedArgument(abandoned);
                }
                assertNull(DaoUtil.claimForwardedArgumentObserver(inner, "ItemDao.list"));
                DaoUtil.reportForwardedArgument(DaoUtil.claimForwardedArgumentObserver(outer, "ItemDao.list"), null, false);
            } finally {
                DaoUtil.stopObservingForwardedArgument(pending);
            }

            assertEquals(List.of(new Selection("outer", null, false)), reports);
        }
    }

    // ==================== DAO Invocation Metadata & Annotations ====================

    @Nested
    class InvocationMetadataTests {
        private final JdbcDataSource dataSource = new JdbcDataSource();

        @BeforeEach
        void configureDatabase() {
            dataSource.setURL("jdbc:h2:mem:dao_invocation_" + System.nanoTime());
        }

        @Test
        void sharedCacheSeparatesOverloadsWithIdenticalBoxedArguments() throws SQLException {
            final Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap();
            final OverloadedDao dao = JdbcUtil.createDao(OverloadedDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());

            assertEquals(4, dao.findValue(3));
            assertEquals(13, dao.findValue(Integer.valueOf(3)));
            assertEquals(4, dao.findValue(3));
            assertEquals(13, dao.findValue(Integer.valueOf(3)));
        }

        @Test
        void localCacheSeparatesOverloadsWithIdenticalBoxedArguments() throws SQLException {
            final OverloadedDao dao = JdbcUtil.createDao(OverloadedDao.class, dataSource);
            try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
                assertEquals(13, dao.findValue(Integer.valueOf(3)));
                assertEquals(4, dao.findValue(3));
            }
        }

        @Test
        @SuppressWarnings("deprecation")
        void resolvesEntityAtCrudInterfaceRegardlessOfIntermediateTypeVariableNames() {
            final ReorderedDao dao = JdbcUtil.createDao(ReorderedDao.class, dataSource);
            assertEquals(MetadataRow.class, dao.targetEntityClass());
        }

        @Test
        void genericStatementParameterUsesBoundTypeAlsoInDaoPackage() throws SQLException {
            final ProbeDao dao = JdbcUtil.createDao(ProbeDao.class, dataSource);
            final MetadataRow probe = new MetadataRow();
            probe.setId(17);
            assertEquals(18, dao.findByProbe(probe));
        }

        @Test
        void substitutesOnlyTokensInOriginalSql() throws SQLException {
            final FragmentDao dao = JdbcUtil.createDao(FragmentDao.class, dataSource);
            assertEquals("{b}2{b}", dao.combine("'{b}'", "2"));
            assertEquals("a{end}3", dao.combineList(List.of("'a'", "'{end}'"), "3"));
            assertEquals("123", dao.combineNumbers(new int[] { 1, 2, 3 }));
        }

        @Test
        void bindListsAdvanceIndexAcrossArraysCollectionsAndScalars() throws SQLException {
            final FragmentDao dao = JdbcUtil.createDao(FragmentDao.class, dataSource);
            assertEquals(31, dao.score(10, new int[] { 1, 2 }, List.of(3, 4, 5), 20));
            assertEquals(30, dao.score(10, new int[] { 2 }, List.of(5), 20));
        }
    }

    // ==================== Transaction Scope Rollback Failure ====================

    /**
     * A DAO operation that opens its own transaction scope keeps its failure when the rollback ending that scope throws a
     * checked exception without declaring it (Kotlin, a sneaky throw by the driver): it is suppressed on the operation's
     * failure, and a suppressed {@link InterruptedException} re-sets the thread's interrupt flag.
     */
    @Nested
    class ScopeRollbackFailureTests {

        @AfterEach
        void clearInterruptFlag() {
            Thread.interrupted();
        }

        @Test
        void helperDoesNothingWithoutScopeAndWhenRollbackSucceeds() {
            assertDoesNotThrow(() -> DaoUtil.rollbackIfNotCommitted(null, null));
            assertDoesNotThrow(() -> DaoUtil.rollbackIfNotCommitted(null, new IllegalStateException("primary")));

            final SqlTransaction tran = mock(SqlTransaction.class);
            final IllegalStateException primary = new IllegalStateException("primary");

            DaoUtil.rollbackIfNotCommitted(tran, null);
            DaoUtil.rollbackIfNotCommitted(tran, primary);

            verify(tran, Mockito.times(2)).rollbackIfNotCommitted();
            assertEquals(0, primary.getSuppressed().length);
            assertFalse(Thread.currentThread().isInterrupted());
        }

        @Test
        void helperRethrowsRollbackFailureAsItselfWithoutPrimaryFailure() {
            for (final Throwable rollbackFailure : new Throwable[] { new UncheckedSQLException(new SQLException("rollback failed")),
                    new IllegalStateException("rollback failed"), new AssertionError("rollback failed"), new IOException("rollback failed"),
                    new InterruptedException("rollback interrupted") }) {
                final SqlTransaction tran = sneakyFailingTransaction(rollbackFailure);

                assertSame(rollbackFailure, assertThrows(Throwable.class, () -> DaoUtil.rollbackIfNotCommitted(tran, null)));
                // Propagating as itself, the InterruptedException still tells the caller about the interrupt.
                assertFalse(Thread.currentThread().isInterrupted());
            }
        }

        @Test
        void helperSuppressesRollbackFailureOnPrimaryFailure() {
            for (final Throwable rollbackFailure : new Throwable[] { new UncheckedSQLException(new SQLException("rollback failed")),
                    new IllegalStateException("rollback failed"), new AssertionError("rollback failed"), new IOException("rollback failed") }) {
                final SQLException primary = new SQLException("primary");

                DaoUtil.rollbackIfNotCommitted(sneakyFailingTransaction(rollbackFailure), primary);

                assertSuppressed(primary, rollbackFailure);
                assertFalse(Thread.currentThread().isInterrupted());
            }

            final SQLException primary = new SQLException("primary");
            final InterruptedException interrupted = new InterruptedException("rollback interrupted");

            DaoUtil.rollbackIfNotCommitted(sneakyFailingTransaction(interrupted), primary);

            assertSuppressed(primary, interrupted);
            assertTrue(Thread.interrupted());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void helperRestoresWrappedInterruptOnlyWhenSuppressed(final boolean fatalRollback) {
            final UncheckedInterruptedException interrupt = new UncheckedInterruptedException(new InterruptedException("interrupted"));
            if (fatalRollback) {
                final StackOverflowError fatal = new StackOverflowError("rollback");
                final SqlTransaction tran = sneakyFailingTransaction(fatal);
                assertSame(fatal, assertThrows(StackOverflowError.class, () -> DaoUtil.rollbackIfNotCommitted(tran, interrupt)));
                assertSuppressed(fatal, interrupt);
            } else {
                final SQLException primary = new SQLException("operation");
                DaoUtil.rollbackIfNotCommitted(sneakyFailingTransaction(interrupt), primary);
                assertSuppressed(primary, interrupt);
            }
            assertTrue(Thread.interrupted());

            final SqlTransaction failing = sneakyFailingTransaction(interrupt);
            assertSame(interrupt, assertThrows(UncheckedInterruptedException.class, () -> DaoUtil.rollbackIfNotCommitted(failing, null)));
            assertFalse(Thread.interrupted());
        }

        @Test
        void helperDoesNotSuppressPrimaryFailureOnItself() {
            final IllegalStateException primary = new IllegalStateException("operation and rollback failure");

            DaoUtil.rollbackIfNotCommitted(sneakyFailingTransaction(primary), primary);

            assertEquals(0, primary.getSuppressed().length);
        }

        @Test
        void helperRethrowsVirtualMachineErrorOfRollbackOverOperationFailureThatIsNone() {
            for (final Throwable primary : new Throwable[] { new SQLException("primary"), new IllegalStateException("primary"), new AssertionError("primary"),
                    new IOException("primary") }) {
                final StackOverflowError rollbackFailure = new StackOverflowError("rollback");

                final SqlTransaction tran = sneakyFailingTransaction(rollbackFailure);

                assertSame(rollbackFailure, assertThrows(StackOverflowError.class, () -> DaoUtil.rollbackIfNotCommitted(tran, primary)));
                assertSuppressed(rollbackFailure, primary);
                assertEquals(0, primary.getSuppressed().length);
                assertFalse(Thread.currentThread().isInterrupted());
            }

            // Suppressed now, an undeclared InterruptedException of the operation re-sets the interrupt flag.
            final InterruptedException interrupted = new InterruptedException("operation interrupted");
            final OutOfMemoryError rollbackFailure = new OutOfMemoryError("rollback");

            final SqlTransaction tran = sneakyFailingTransaction(rollbackFailure);

            assertSame(rollbackFailure, assertThrows(OutOfMemoryError.class, () -> DaoUtil.rollbackIfNotCommitted(tran, interrupted)));
            assertSuppressed(rollbackFailure, interrupted);
            assertTrue(Thread.interrupted());

            final OutOfMemoryError primary = new OutOfMemoryError("operation");
            final StackOverflowError laterVmError = new StackOverflowError("rollback");

            DaoUtil.rollbackIfNotCommitted(sneakyFailingTransaction(laterVmError), primary);

            assertSuppressed(primary, laterVmError);
        }

        @ParameterizedTest(name = "unchecked={0}, collection={1}, byType={2}, interrupted={3}")
        @CsvSource({ "false, false, false, true", "false, false, true, true", "false, true, false, true", "false, true, true, true", "true, false, false, true",
                "true, false, true, true", "true, true, false, true", "true, true, true, true", "false, false, false, false", "false, false, true, false",
                "false, true, false, false", "false, true, true, false", "true, false, false, false", "true, false, true, false", "true, true, false, false",
                "true, true, true, false" })
        void failedJoinDeleteKeepsItsFailureWhenRollbackThrowsUndeclaredCheckedException(final boolean unchecked, final boolean collection,
                final boolean byType, final boolean interrupted) throws SQLException {
            final JoinDeleteFixture fixture = new JoinDeleteFixture(unchecked);
            final IllegalStateException primary = new IllegalStateException("delete failed");
            final Exception rollbackFailure = interrupted ? new InterruptedException("rollback interrupted") : new IOException("rollback failed");
            doAnswer(invocation -> {
                throw rollbackFailure;
            }).when(fixture.connection).rollback();

            if (collection) {
                doThrow(primary).when(fixture.dao).deleteJoinEntities(fixture.parents, "orders");
            } else {
                doThrow(primary).when(fixture.dao).deleteJoinEntities(fixture.parent, "orders");
            }

            try (MockedStatic<DaoUtil> metadata = fixture.mockMetadata();
                 MockedStatic<JoinInfo> joinInfo = mockStatic(JoinInfo.class)) {
                assertSame(primary, assertThrows(IllegalStateException.class, () -> fixture.delete(collection, byType)));
            }

            assertSuppressed(primary, rollbackFailure);
            assertEquals(interrupted, Thread.interrupted());
            verify(fixture.connection).rollback();
            verify(fixture.connection, never()).commit();
        }

        @ParameterizedTest(name = "unchecked={0}, collection={1}, byType={2}")
        @CsvSource({ "false, false, false", "false, false, true", "false, true, false", "false, true, true", "true, false, false", "true, false, true",
                "true, true, false", "true, true, true" })
        void successfulJoinDeleteCommitsWithoutRollback(final boolean unchecked, final boolean collection, final boolean byType) throws SQLException {
            final JoinDeleteFixture fixture = new JoinDeleteFixture(unchecked);

            for (final String property : fixture.properties) {
                if (collection) {
                    doReturn(2).when(fixture.dao).deleteJoinEntities(fixture.parents, property);
                } else {
                    doReturn(2).when(fixture.dao).deleteJoinEntities(fixture.parent, property);
                }
            }

            try (MockedStatic<DaoUtil> metadata = fixture.mockMetadata();
                 MockedStatic<JoinInfo> joinInfo = mockStatic(JoinInfo.class)) {
                assertEquals(4, fixture.delete(collection, byType));
            }

            verify(fixture.connection).commit();
            verify(fixture.connection, never()).rollback();
            assertFalse(Thread.currentThread().isInterrupted());
        }

        @ParameterizedTest(name = "interrupted={0}")
        @CsvSource({ "true", "false" })
        void failedDaoUpsertKeepsItsFailureWhenRollbackThrowsUndeclaredCheckedException(final boolean interrupted) throws SQLException {
            final TestDao dao = mock(TestDao.class, CALLS_REAL_METHODS);
            final DataSource dataSource = mock(DataSource.class);
            final Condition cond = mock(Condition.class);
            final SQLException primary = new SQLException("lookup failed");
            final Exception rollbackFailure = interrupted ? new InterruptedException("rollback interrupted") : new IOException("rollback failed");
            final SqlTransaction tran = sneakyFailingTransaction(rollbackFailure);
            doReturn(dataSource).when(dao).dataSource();
            doThrow(primary).when(dao).findOnlyOne(cond);

            try (MockedStatic<JdbcUtil> jdbcUtil = mockScope(dataSource, tran)) {
                assertSame(primary, assertThrows(SQLException.class, () -> dao.upsert(new TestEntity(), cond)));
            }

            assertSuppressed(primary, rollbackFailure);
            assertEquals(interrupted, Thread.interrupted());
            verify(tran, never()).commit();
        }

        @Test
        void successfulDaoUpsertCommitsItsScope() throws SQLException {
            final TestDao dao = mock(TestDao.class, CALLS_REAL_METHODS);
            final DataSource dataSource = mock(DataSource.class);
            final Condition cond = mock(Condition.class);
            final SqlTransaction tran = mock(SqlTransaction.class);
            final TestEntity entity = new TestEntity();
            doReturn(dataSource).when(dao).dataSource();
            doReturn(Optional.empty()).when(dao).findOnlyOne(cond);
            Mockito.doNothing().when(dao).save(entity);

            try (MockedStatic<JdbcUtil> jdbcUtil = mockScope(dataSource, tran)) {
                assertSame(entity, dao.upsert(entity, cond));
            }

            verify(tran).commit();
            verify(tran).rollbackIfNotCommitted();
        }

        @ParameterizedTest(name = "interrupted={0}")
        @CsvSource({ "true", "false" })
        void failedCrudDaoUpsertKeepsItsFailureWhenRollbackThrowsUndeclaredCheckedException(final boolean interrupted) throws SQLException {
            final IdAnnotatedCrudDao dao = mock(IdAnnotatedCrudDao.class, CALLS_REAL_METHODS);
            final DataSource dataSource = mock(DataSource.class);
            final Condition cond = mock(Condition.class);
            final SQLException primary = new SQLException("lookup failed");
            final Exception rollbackFailure = interrupted ? new InterruptedException("rollback interrupted") : new IOException("rollback failed");
            final SqlTransaction tran = sneakyFailingTransaction(rollbackFailure);
            doReturn(dataSource).when(dao).dataSource();
            doThrow(primary).when(dao).findOnlyOne(cond);

            try (MockedStatic<JdbcUtil> jdbcUtil = mockScope(dataSource, tran)) {
                assertSame(primary, assertThrows(SQLException.class, () -> dao.upsert(new IdAnnotatedEntity(), cond)));
            }

            assertSuppressed(primary, rollbackFailure);
            assertEquals(interrupted, Thread.interrupted());
            verify(tran, never()).commit();
        }

        @Test
        void successfulCrudDaoUpsertCommitsItsScope() throws SQLException {
            final IdAnnotatedCrudDao dao = mock(IdAnnotatedCrudDao.class, CALLS_REAL_METHODS);
            final DataSource dataSource = mock(DataSource.class);
            final Condition cond = mock(Condition.class);
            final SqlTransaction tran = mock(SqlTransaction.class);
            final IdAnnotatedEntity entity = new IdAnnotatedEntity();
            doReturn(dataSource).when(dao).dataSource();
            doReturn(Optional.empty()).when(dao).findOnlyOne(cond);
            doReturn(1L).when(dao).insert(entity);

            try (MockedStatic<JdbcUtil> jdbcUtil = mockScope(dataSource, tran)) {
                assertSame(entity, dao.upsert(entity, cond));
            }

            verify(tran).commit();
            verify(tran).rollbackIfNotCommitted();
        }

        @ParameterizedTest(name = "interrupted={0}")
        @CsvSource({ "true", "false" })
        void failedCrudDaoBatchUpsertKeepsItsFailureWhenRollbackThrowsUndeclaredCheckedException(final boolean interrupted) throws SQLException {
            final IdAnnotatedCrudDao dao = mock(IdAnnotatedCrudDao.class, CALLS_REAL_METHODS);
            final IdAnnotatedEntity toUpdate = new IdAnnotatedEntity();
            toUpdate.setId(1L);
            toUpdate.setName("existing");
            final IdAnnotatedEntity toInsert = new IdAnnotatedEntity();
            toInsert.setId(2L);
            toInsert.setName("new");
            final IdAnnotatedEntity dbEntity = new IdAnnotatedEntity();
            dbEntity.setId(1L);
            dbEntity.setName("existing");

            final DataSource dataSource = mock(DataSource.class);
            final SQLException primary = new SQLException("batch insert failed");
            final Exception rollbackFailure = interrupted ? new InterruptedException("rollback interrupted") : new IOException("rollback failed");
            final SqlTransaction tran = sneakyFailingTransaction(rollbackFailure);
            doReturn(List.of(dbEntity)).when(dao).list(ArgumentMatchers.any(Condition.class));
            doReturn(Optional.empty()).when(dao).findOnlyOne(ArgumentMatchers.any(Condition.class));
            doReturn(dataSource).when(dao).dataSource();
            doThrow(primary).when(dao).batchInsert(ArgumentMatchers.anyCollection(), ArgumentMatchers.anyInt());

            try (MockedStatic<JdbcUtil> jdbcUtil = mockScope(dataSource, tran)) {
                assertSame(primary, assertThrows(SQLException.class, () -> dao.batchUpsert(List.of(toUpdate, toInsert), List.of("name"), 10)));
            }

            assertSuppressed(primary, rollbackFailure);
            assertEquals(interrupted, Thread.interrupted());
            verify(tran, never()).commit();
        }

        private void assertSuppressed(final Throwable primary, final Throwable rollbackFailure) {
            assertEquals(1, primary.getSuppressed().length);
            assertSame(rollbackFailure, primary.getSuppressed()[0]);
        }

        private SqlTransaction sneakyFailingTransaction(final Throwable failure) {
            final SqlTransaction tran = mock(SqlTransaction.class);
            doAnswer(invocation -> {
                throw failure;
            }).when(tran).rollbackIfNotCommitted();
            return tran;
        }

        private MockedStatic<JdbcUtil> mockScope(final DataSource dataSource, final SqlTransaction tran) {
            // Do not cache Mockito's empty metadata for the entity if this rollback test runs first.
            final var columns = JdbcUtil.getSelectPropNames(IdAnnotatedEntity.class);
            final MockedStatic<JdbcUtil> jdbcUtil = mockStatic(JdbcUtil.class);
            jdbcUtil.when(() -> JdbcUtil.getSelectPropNames(IdAnnotatedEntity.class)).thenReturn(columns);
            jdbcUtil.when(() -> JdbcUtil.isInTransaction(dataSource)).thenReturn(true);
            jdbcUtil.when(() -> JdbcUtil.beginTransaction(dataSource)).thenReturn(tran);
            return jdbcUtil;
        }
    }

    // ==================== Upsert Merge & Update Integration (H2) ====================

    /** How an upsert merges into the loaded row and which rows its UPDATE addresses. */
    @Nested
    @Tag("integration")
    class UpsertMergeAndUpdateIntegrationTests {
        private JdbcDataSource ds;
        private Connection keeper;

        @BeforeEach
        void openDatabase() throws SQLException {
            ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:upsert_merge_" + UUID.randomUUID());
            keeper = ds.getConnection();
        }

        @AfterEach
        void closeDatabase() throws SQLException {
            keeper.close();
        }

        private void execute(final String sql) throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute(sql);
            }
        }

        @ParameterizedTest
        @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
        void entityWithoutIdMergesTheKnownPropertiesAndUpdatesByTheCondition(final boolean unchecked, final boolean byMatchPropNames) throws SQLException {
            execute("CREATE TABLE log_line(code VARCHAR_IGNORECASE(10), text VARCHAR(10))");
            execute("INSERT INTO log_line VALUES('ABC','old'),('x','other')");
            final Dao<LogLine, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedLogLineDao.class, ds) : JdbcUtil.createDao(LogLineDao.class, ds);
            final TaggedLogLine input = new TaggedLogLine();
            input.setCode("abc");
            input.setText("new");

            final LogLine saved = byMatchPropNames ? dao.upsert(input, List.of("code")) : dao.upsert(input, Filters.eq("code", "abc"));

            // Only matching by property names keeps the stored spelling. A condition doesn't say which properties it matched.
            final String expectedCode = byMatchPropNames ? "ABC" : "abc";
            assertEquals(expectedCode + "/new", saved.getCode() + "/" + saved.getText());
            assertEquals(List.of(expectedCode + "/new", "x/other"),
                    dao.list(Filters.expr("1 = 1 ORDER BY code")).stream().map(it -> it.getCode() + "/" + it.getText()).toList());
        }

        @ParameterizedTest
        @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
        void updateOfSeveralRowsSharingTheLoadedIdIsRejected(final boolean unchecked, final boolean crud) throws SQLException {
            execute("CREATE TABLE item(id BIGINT, name VARCHAR(10))");
            execute("INSERT INTO item VALUES(1,'a'),(1,'b')");
            final Dao<UpsertItem, ?> dao = crud ? crudDao(unchecked)
                    : unchecked ? JdbcUtil.createDao(UncheckedUpsertItemDao.class, ds) : JdbcUtil.createDao(UpsertItemDao.class, ds);

            final DuplicateResultException failure = assertThrows(DuplicateResultException.class,
                    () -> dao.upsert(new UpsertItem(null, "new"), Filters.eq("name", "a")));

            assertTrue(failure.getMessage().contains("ID properties [id]"), failure.getMessage());
        }

        // The merge drops the loaded locator, or a failed write drops the whole loaded row: only upsert can release it.
        @ParameterizedTest
        @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
        void upsertReleasesOnlyTheLoadedHandlesItDoesNotReturn(final boolean unchecked, final boolean crud) throws SQLException {
            execute("CREATE TABLE photo(id BIGINT, content BLOB, version INT CHECK (version < 10))");
            execute("INSERT INTO photo VALUES(1, X'0102', 1)");
            final List<AtomicInteger> frees = new ArrayList<>();
            final DataSource tracked = countingBlobFrees(DataSource.class, ds, frees);
            final Dao<Photo, ?> dao = crud
                    ? unchecked ? JdbcUtil.createDao(UncheckedPhotoCrudDao.class, tracked) : JdbcUtil.createDao(PhotoCrudDao.class, tracked)
                    : unchecked ? JdbcUtil.createDao(UncheckedPhotoDao.class, tracked) : JdbcUtil.createDao(PhotoDao.class, tracked);

            // The transaction keeps the loaded locator valid for the update, which writes it back.
            try (var tran = JdbcUtil.beginTransaction(tracked)) {
                final Photo saved = dao.upsert(new Photo(1L, null, 2), List.of("id"));
                assertEquals(List.of(0), frees.stream().map(AtomicInteger::get).toList());
                assertEquals(2, saved.content.length());
                tran.commit();
            }

            frees.clear();
            final Blob replacement = new SerialBlob(new byte[] { 3 });
            assertSame(replacement, dao.upsert(new Photo(1L, replacement, 3), List.of("id")).content);
            assertEquals(List.of(1), frees.stream().map(AtomicInteger::get).toList());

            frees.clear();
            final Class<? extends Exception> expected = unchecked ? UncheckedSQLException.class : SQLException.class;
            assertThrows(expected, () -> dao.upsert(new Photo(1L, replacement, 10), Filters.eq("id", 1L)));
            assertEquals(List.of(1), frees.stream().map(AtomicInteger::get).toList());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void batchUpsertReleasesOnlyTheLoadedHandlesItDoesNotReturn(final boolean unchecked) throws SQLException {
            execute("CREATE TABLE photo(id BIGINT, content BLOB, version INT CHECK (version < 10))");
            execute("INSERT INTO photo VALUES(1, X'0102', 1), (2, X'0304', 1)");
            final List<AtomicInteger> frees = new ArrayList<>();
            final DataSource tracked = countingBlobFrees(DataSource.class, ds, frees);
            final CrudDao<Photo, Long, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedPhotoCrudDao.class, tracked)
                    : JdbcUtil.createDao(PhotoCrudDao.class, tracked);
            final Blob replacement = new SerialBlob(new byte[] { 3 });
            final Blob inserted = new SerialBlob(new byte[] { 4 });

            // The first loaded locator is replaced, the second one belongs to the returned entity.
            try (var tran = JdbcUtil.beginTransaction(tracked)) {
                final List<Photo> saved = dao.batchUpsert(List.of(new Photo(1L, replacement, 2), new Photo(2L, null, 2), new Photo(3L, inserted, 2)));
                assertEquals(List.of(1, 0), frees.stream().map(AtomicInteger::get).toList());
                assertSame(replacement, saved.get(0).content);
                assertEquals(2, saved.get(1).content.length());
                assertSame(inserted, saved.get(2).content);
                tran.commit();
            }

            frees.clear();
            final Class<? extends Exception> expected = unchecked ? UncheckedSQLException.class : SQLException.class;
            assertThrows(expected, () -> dao.batchUpsert(List.of(new Photo(1L, replacement, 10), new Photo(2L, null, 10))));
            assertEquals(List.of(1, 1), frees.stream().map(AtomicInteger::get).toList());
        }

        // A DAO that delegates to another one can report no entity class.
        @Test
        void upsertOfADaoWithoutAnEntityClassReleasesTheLoadedHandles() throws SQLException {
            execute("CREATE TABLE photo(id BIGINT, content BLOB, version INT CHECK (version < 10))");
            execute("INSERT INTO photo VALUES(1, X'0102', 1)");
            final List<AtomicInteger> frees = new ArrayList<>();
            final PhotoDao target = JdbcUtil.createDao(PhotoDao.class, countingBlobFrees(DataSource.class, ds, frees));
            final PhotoDao dao = (PhotoDao) Proxy.newProxyInstance(DaoTest.class.getClassLoader(), new Class<?>[] { PhotoDao.class }, (proxy, method, args) -> {
                if ("targetEntityClass".equals(method.getName())) {
                    return null;
                } else if ("upsert".equals(method.getName())) {
                    return InvocationHandler.invokeDefault(proxy, method, args);
                }
                method.setAccessible(true);
                try {
                    return method.invoke(target, args);
                } catch (final InvocationTargetException e) {
                    throw e.getTargetException();
                }
            });
            final Blob replacement = new SerialBlob(new byte[] { 3 });

            assertSame(replacement, dao.upsert(new Photo(1L, replacement, 2), Filters.eq("id", 1L)).content);
            assertEquals(List.of(1), frees.stream().map(AtomicInteger::get).toList());

            frees.clear();
            assertThrows(SQLException.class, () -> dao.upsert(new Photo(1L, replacement, 10), Filters.eq("id", 1L)));
            assertEquals(List.of(1), frees.stream().map(AtomicInteger::get).toList());
        }

        // The database matches ABC to the stored abc. A second lookup confirms it and reads the row, with its locator, again.
        @Test
        void batchUpsertReleasesTheHandlesOfItsVerificationLookups() throws SQLException {
            execute("CREATE TABLE coded_photo(code VARCHAR_IGNORECASE(10), content BLOB, version INT)");
            execute("INSERT INTO coded_photo VALUES('abc', X'0102', 1), ('xyz', X'0304', 1)");
            final List<AtomicInteger> frees = new ArrayList<>();
            final DataSource tracked = countingBlobFrees(DataSource.class, ds, frees);
            final CodedPhotoDao dao = JdbcUtil.createDao(CodedPhotoDao.class, tracked);

            try (var tran = JdbcUtil.beginTransaction(tracked)) {
                final List<CodedPhoto> saved = dao.batchUpsert(List.of(new CodedPhoto("ABC", 2), new CodedPhoto("xyz", 2)));

                assertEquals(List.of(2L, 2L), List.of(saved.get(0).content.length(), saved.get(1).content.length()));
                assertEquals(List.of(0, 0, 1), frees.stream().map(AtomicInteger::get).toList());
                tran.commit();
            }
        }

        // The write has been committed, so a locator that cannot be freed afterwards must not make it look failed.
        @ParameterizedTest
        @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
        void upsertSucceedsIfAReplacedHandleCannotBeReleased(final boolean unchecked, final boolean batch) throws SQLException {
            execute("CREATE TABLE photo(id BIGINT, content BLOB, version INT CHECK (version < 10))");
            execute("INSERT INTO photo VALUES(1, X'0102', 1), (2, X'0304', 1)");
            final List<AtomicInteger> frees = new ArrayList<>();
            final DataSource tracked = countingBlobFrees(DataSource.class, ds, frees, new SQLException("connection closed"));
            final CrudDao<Photo, Long, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedPhotoCrudDao.class, tracked)
                    : JdbcUtil.createDao(PhotoCrudDao.class, tracked);
            final Blob replacement = new SerialBlob(new byte[] { 3 });

            if (batch) {
                try (var tran = JdbcUtil.beginTransaction(tracked)) {
                    final List<Photo> saved = dao.batchUpsert(List.of(new Photo(1L, replacement, 2), new Photo(2L, null, 2)));
                    assertEquals(List.of(1, 0), frees.stream().map(AtomicInteger::get).toList());
                    assertEquals(2, saved.get(1).content.length());
                    tran.commit();
                }
            } else {
                assertSame(replacement, dao.upsert(new Photo(1L, replacement, 2)).content);
                assertEquals(List.of(1), frees.stream().map(AtomicInteger::get).toList());
            }

            assertEquals(2, dao.queryForInt("version", 1L).getAsInt());
        }

        private <T> T countingBlobFrees(final Class<T> type, final Object target, final List<AtomicInteger> frees) {
            return countingBlobFrees(type, target, frees, null);
        }

        // Wraps the JDBC objects reached from the data source, and counts free() per Blob read from a result set.
        private <T> T countingBlobFrees(final Class<T> type, final Object target, final List<AtomicInteger> frees, final SQLException freeFailure) {
            final AtomicInteger count = new AtomicInteger();

            if (type == Blob.class) {
                frees.add(count);
            }

            return type.cast(Proxy.newProxyInstance(DaoTest.class.getClassLoader(), new Class<?>[] { type }, (proxy, method, args) -> {
                if ("free".equals(method.getName())) {
                    count.incrementAndGet();

                    if (freeFailure != null) {
                        throw freeFailure;
                    }
                }

                final Object result;

                try {
                    result = method.invoke(target, args);
                } catch (final InvocationTargetException e) {
                    throw e.getTargetException();
                }

                for (final Class<?> wrapped : List.of(Connection.class, PreparedStatement.class, ResultSet.class, Blob.class)) {
                    if (wrapped.isInstance(result)) {
                        return countingBlobFrees(wrapped, result, frees, freeFailure);
                    }
                }

                return result;
            }));
        }

        private CrudDao<UpsertItem, Long, ?> crudDao(final boolean unchecked) {
            return unchecked ? JdbcUtil.createDao(UncheckedUpsertItemCrudDao.class, ds) : JdbcUtil.createDao(UpsertItemCrudDao.class, ds);
        }
    }

    // ==================== Shared Helpers & Fixtures ====================

    /**
     * A data source for the DAO's {@code dataSource()}: upsert and batchUpsert ask whether a transaction is active on it (they
     * run their lookup and writes in one scope inside a transaction, and batchUpsert of several entities outside one too), and
     * its connections let such a scope begin and complete.
     */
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

    /** A mocked statement whose fetch direction (initially REVERSE) and fetch size (initially 17) are tracked in the arrays. */
    static PreparedStatement fetchTrackingStatement(final int[] fetchDirection, final int[] fetchSize) throws SQLException {
        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        fetchDirection[0] = ResultSet.FETCH_REVERSE;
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

    static final class ReadOnlyPropEntity {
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

    interface ReadOnlyPropDao extends Dao<ReadOnlyPropEntity, ReadOnlyPropDao> {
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

    static class IdBaseEntity {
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

    // A subclass the DAO does not persist: its extra id property and column exist only here.
    static final class IdSubEntity extends IdBaseEntity {
        @Id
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

    static final class NothingUpdatableEntity {
        @NonUpdatable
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
        @Id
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

    private record ProxyKey(String table) {
    }

    private record Selection(String caller, Object columns, boolean afterInvoke) {
    }

    public static class MetadataRow {
        @Id
        private int id;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }
    }

    interface OverloadedDao extends ReadOnlyDao<MetadataRow, OverloadedDao> {
        @CacheResult(enabled = true)
        @Query("SELECT ? + 1")
        int findValue(int value) throws SQLException;

        @CacheResult(enabled = true)
        @Query("SELECT ? + 10")
        int findValue(Integer value) throws SQLException;
    }

    interface GenericRead<P> {
        @Query("SELECT :id + 1")
        int findByProbe(P probe) throws SQLException;
    }

    interface ProbeDao extends ReadOnlyDao<MetadataRow, ProbeDao>, GenericRead<MetadataRow> {
    }

    interface Intermediate<X, ID, T, D extends ReadOnlyCrudDao<T, ID, D>> extends ReadOnlyCrudDao<T, ID, D> {
    }

    interface ReorderedDao extends Intermediate<String, Integer, MetadataRow, ReorderedDao> {
    }

    interface FragmentDao extends ReadOnlyDao<MetadataRow, FragmentDao> {
        @Query("SELECT {a} || {b} || {a}")
        String combine(@SqlFragment("a") String first, @SqlFragment("b") String second) throws SQLException;

        @Query("SELECT CONCAT({parts}, {end})")
        String combineList(@SqlFragmentList("parts") List<String> parts, @SqlFragment("end") String end) throws SQLException;

        @Query("SELECT CONCAT({numbers})")
        String combineNumbers(@SqlFragmentList("numbers") int[] numbers) throws SQLException;

        @Query("SELECT ? + CASE WHEN 2 IN ({a}) AND 4 IN ({b}) THEN 1 ELSE 0 END + ?")
        int score(int start, @BindList("a") int[] first, @BindList("b") List<Integer> second, int end) throws SQLException;
    }

    private static final class JoinDeleteFixture {
        final JoinEntityDeleteOps<Parent, ?> dao;
        final Connection connection = mock(Connection.class);
        final Parent parent = new Parent();
        final List<Parent> parents = List.of(parent);
        final List<String> properties = List.of("orders", "addresses");

        @SuppressWarnings("unchecked")
        JoinDeleteFixture(final boolean unchecked) throws SQLException {
            dao = unchecked ? mock(UncheckedParentDao.class, CALLS_REAL_METHODS) : mock(CheckedParentDao.class, CALLS_REAL_METHODS);
            final DataSource dataSource = mock(DataSource.class);
            when(((DaoBase<Parent, ?>) dao).dataSource()).thenReturn(dataSource);
            when(dataSource.getConnection()).thenReturn(connection);
            when(connection.getAutoCommit()).thenReturn(true);
        }

        // The deletes of several names check every name against the join metadata (JoinInfo) first; this mocked DAO has none,
        // so the check is stubbed out.
        MockedStatic<DaoUtil> mockMetadata() {
            return mockStatic(DaoUtil.class,
                    invocation -> invocation.getMethod().getName().equals("getJoinEntityPropNamesByType") ? properties : CALLS_REAL_METHODS.answer(invocation));
        }

        int delete(final boolean collection, final boolean byType) throws SQLException {
            if (collection) {
                return byType ? dao.deleteJoinEntities(parents, Object.class) : dao.deleteJoinEntities(parents, properties);
            }

            return byType ? dao.deleteJoinEntities(parent, Object.class) : dao.deleteJoinEntities(parent, properties);
        }
    }

    private interface CheckedParentDao extends Dao<Parent, CheckedParentDao>, JoinEntityHelper<Parent, CheckedParentDao> {
    }

    private interface UncheckedParentDao extends UncheckedDao<Parent, UncheckedParentDao>, UncheckedJoinEntityHelper<Parent, UncheckedParentDao> {
    }

    private static final class Parent {
    }

    @Table("photo")
    public static class Photo {
        @Id
        public Long id;
        public Blob content;
        public Integer version;

        public Photo() {
        }

        Photo(final Long id, final Blob content, final Integer version) {
            this.id = id;
            this.content = content;
            this.version = version;
        }
    }

    public interface PhotoDao extends Dao<Photo, PhotoDao> {
    }

    @Table("coded_photo")
    public static class CodedPhoto {
        @Id
        public String code;
        public Blob content;
        public Integer version;

        public CodedPhoto() {
        }

        CodedPhoto(final String code, final Integer version) {
            this.code = code;
            this.version = version;
        }
    }

    public interface CodedPhotoDao extends CrudDao<CodedPhoto, String, CodedPhotoDao> {
    }

    public interface UncheckedPhotoDao extends UncheckedDao<Photo, UncheckedPhotoDao> {
    }

    public interface PhotoCrudDao extends CrudDao<Photo, Long, PhotoCrudDao> {
    }

    public interface UncheckedPhotoCrudDao extends UncheckedCrudDao<Photo, Long, UncheckedPhotoCrudDao> {
    }

    @Table("log_line")
    public static class LogLine {
        private String code;
        private String text;

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }

        public String getText() {
            return text;
        }

        public void setText(final String text) {
            this.text = text;
        }
    }

    /** Adds a stored-nowhere property and a computed getter to the DAO's entity class. */
    public static class TaggedLogLine extends LogLine {
        private String tag = "tag";

        public String getTag() {
            return tag;
        }

        public void setTag(final String tag) {
            this.tag = tag;
        }

        public String getLabel() {
            return getCode() + ":" + tag;
        }
    }

    public interface LogLineDao extends Dao<LogLine, LogLineDao> {
    }

    public interface UncheckedLogLineDao extends UncheckedDao<LogLine, UncheckedLogLineDao> {
    }

    @Table("item")
    public static class UpsertItem {
        @Id
        private Long id;
        private String name;

        public UpsertItem() {
        }

        UpsertItem(final Long id, final String name) {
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

    public interface UpsertItemDao extends Dao<UpsertItem, UpsertItemDao> {
    }

    public interface UncheckedUpsertItemDao extends UncheckedDao<UpsertItem, UncheckedUpsertItemDao> {
    }

    public interface UpsertItemCrudDao extends CrudDao<UpsertItem, Long, UpsertItemCrudDao> {
    }

    public interface UncheckedUpsertItemCrudDao extends UncheckedCrudDao<UpsertItem, Long, UncheckedUpsertItemCrudDao> {
    }

    @Table("no_id_upsert_item")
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

    public interface NoIdUpsertDao extends Dao<NoIdUpsertItem, NoIdUpsertDao> {
    }
}
