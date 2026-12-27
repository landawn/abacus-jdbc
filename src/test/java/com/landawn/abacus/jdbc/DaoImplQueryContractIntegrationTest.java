package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.ReadOnly;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.query.SqlMapper;
import com.landawn.abacus.util.EntityId;

@Tag("integration")
public class DaoImplQueryContractIntegrationTest extends TestBase {

    @Table("dao_review_row")
    public static class ReviewRow {
        @Id
        @ReadOnly
        private long id;
        private int score;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public int getScore() {
            return score;
        }

        public void setScore(final int score) {
            this.score = score;
        }
    }

    interface ProjectionDao extends CrudDao<ReviewRow, Long, ProjectionDao> {
        record RankedEmployee(long id, long salaryRank) {
        }

        record UserProfile(long id, String profileData) {
        }

        record SearchCriteria(String status, int minAge) {
        }

        @Query("SELECT e.id, ROW_NUMBER() OVER (ORDER BY e.salary DESC, e.id) AS salary_rank "
                + "FROM employees e WHERE e.department = :dept ORDER BY salary_rank")
        List<RankedEmployee> rankEmployeesByDepartment(@Bind("dept") String department) throws SQLException;

        @Query(id = "findUsersByComplexCriteria")
        List<UserProfile> findUsers(SearchCriteria criteria) throws SQLException;
    }

    @Test
    void queryExamplesMapComputedAndJoinedColumnsIntoRecords() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:dao_query_examples");
        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE employees (id BIGINT PRIMARY KEY, salary INTEGER, department VARCHAR)");
            statement.execute("INSERT INTO employees VALUES (1, 100, 'IT'), (2, 110, 'IT'), (3, 150, 'HR')");
            statement.execute("CREATE TABLE users (id BIGINT PRIMARY KEY, status VARCHAR, age INTEGER)");
            statement.execute("INSERT INTO users VALUES (1, 'active', 26), (2, 'active', 27), (3, 'inactive', 29)");
            statement.execute("CREATE TABLE profiles (user_id BIGINT PRIMARY KEY, profile_data VARCHAR)");
            statement.execute("INSERT INTO profiles VALUES (1, 'profile one')");
            final SqlMapper mapper = new SqlMapper();
            mapper.add("findUsersByComplexCriteria", "SELECT u.id, p.profile_data FROM users u LEFT JOIN profiles p ON u.id = p.user_id "
                    + "WHERE u.status = :status AND u.age >= :minAge ORDER BY u.id");
            final ProjectionDao dao = JdbcUtil.createDao(ProjectionDao.class, ds, JdbcUtil.DaoCreationOptions.builder().sqlMapper(mapper).build());

            assertEquals(List.of(new ProjectionDao.RankedEmployee(2, 1), new ProjectionDao.RankedEmployee(1, 2)), dao.rankEmployeesByDepartment("IT"));
            assertEquals(List.of(new ProjectionDao.UserProfile(1, "profile one"), new ProjectionDao.UserProfile(2, null)),
                    dao.findUsers(new ProjectionDao.SearchCriteria("active", 26)));
        }
    }

    interface ScalarDao extends CrudDao<ReviewRow, Long, ScalarDao> {
        String SCORES = "SELECT score FROM dao_review_row WHERE id >= ? ORDER BY id";

        @Query(value = SCORES, op = QueryOperation.findFirst)
        int firstScore(long id) throws SQLException;

        @Query(value = SCORES, op = QueryOperation.findFirst)
        Integer firstBoxedScore(long id) throws SQLException;

        @Query(value = SCORES, op = QueryOperation.findOnlyOne)
        int onlyScore(long id) throws SQLException;

        @Query(value = SCORES, op = QueryOperation.findOnlyOne)
        Integer onlyBoxedScore(long id) throws SQLException;
    }

    @Test
    void automaticScalarMappingKeepsPrimitiveDefaultsAndCardinality() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:dao_mapped_scalar");
        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE dao_review_row (id BIGINT PRIMARY KEY, score INTEGER)");
            statement.execute("INSERT INTO dao_review_row VALUES (1, 10), (2, 20)");
            final ScalarDao dao = JdbcUtil.createDao(ScalarDao.class, ds);

            assertEquals(0, dao.firstScore(3));
            assertNull(dao.firstBoxedScore(3));
            assertEquals(0, dao.onlyScore(3));
            assertNull(dao.onlyBoxedScore(3));
            assertEquals(20, dao.onlyScore(2));
            assertEquals(20, dao.onlyBoxedScore(2));
            assertEquals(10, dao.firstScore(1));
            assertEquals(10, dao.firstBoxedScore(1));
            assertThrows(DuplicateResultException.class, () -> dao.onlyScore(1));
            assertThrows(DuplicateResultException.class, () -> dao.onlyBoxedScore(1));

            statement.execute("UPDATE dao_review_row SET score = NULL WHERE id = 2");
            assertEquals(0, dao.onlyScore(2));
            assertNull(dao.onlyBoxedScore(2));
        }
    }

    // With QueryOperation.DEFAULT the method name decides whether a Collection-returning SELECT reads one row or all rows.
    interface NamedCollectionDao extends CrudDao<ReviewRow, Long, NamedCollectionDao> {
        String IDS = "SELECT id FROM dao_review_row ORDER BY id";
        String ROWS = "SELECT id, score FROM dao_review_row ORDER BY id";

        @Query(IDS)
        List<Long> listIds() throws SQLException;

        @Query(IDS)
        List<Long> getids() throws SQLException;

        @Query(value = IDS, op = QueryOperation.list)
        List<Long> getIdsOfAllRows() throws SQLException;

        @Query(ROWS)
        List<Long> getIds() throws SQLException;

        @Query(ROWS)
        List<Long> hasIds() throws SQLException;

        @Query(ROWS)
        List<Long> findOnlyOneId() throws SQLException;
    }

    @Test
    void collectionReturn_singleResultNamePrefix_readsOneRowAsItsColumnValues() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:dao_named_collection");
        try (Connection connection = ds.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE dao_review_row (id BIGINT PRIMARY KEY, score INTEGER)");
            statement.execute("INSERT INTO dao_review_row VALUES (1, 10), (2, 20)");
            final NamedCollectionDao dao = JdbcUtil.createDao(NamedCollectionDao.class, ds);

            // Other names, and a prefix not followed by an upper-case letter, read every row: one element per row.
            assertEquals(List.of(1L, 2L), dao.listIds());
            assertEquals(List.of(1L, 2L), dao.getids());
            assertEquals(List.of(1L, 2L), dao.getIdsOfAllRows());

            // A single-result prefix reads one row and returns its column values, whatever element type is declared.
            final List<?> firstRow = dao.getIds();
            assertEquals(2, firstRow.size());
            assertEquals(1L, ((Number) firstRow.get(0)).longValue());
            assertEquals(10, ((Number) firstRow.get(1)).intValue());
            assertEquals(firstRow, dao.hasIds());
            assertThrows(DuplicateResultException.class, dao::findOnlyOneId);

            statement.execute("DELETE FROM dao_review_row WHERE id = 2");
            assertEquals(firstRow, dao.findOnlyOneId());
        }
    }

    interface ScalarBatchDao extends CrudDao<ReviewRow, Long, ScalarBatchDao> {
        @Query(value = "INSERT INTO dao_review_row (score) VALUES (?)", batch = true, collectionAsSingleParameter = true)
        void insertScores(List<Integer> scores, int batchSize) throws SQLException;

        @Query(value = "UPDATE dao_review_row SET score = score + 1 WHERE id = ?", batch = true, collectionAsSingleParameter = true)
        int incrementScores(List<Long> ids, int batchSize) throws SQLException;
    }

    // SELECTs run only for their side effect (row lock, sequence advance): the result must be discarded.
    interface VoidSelectDao extends CrudDao<ReviewRow, Long, VoidSelectDao> {
        @Query("SELECT score FROM dao_review_row WHERE id = ? FOR UPDATE")
        void lockRow(long id) throws SQLException;

        @Query("SELECT NEXT VALUE FOR dao_review_seq")
        void advanceSequence() throws SQLException;

        @Query("SELECT NEXT VALUE FOR dao_review_seq")
        Void advanceSequenceBoxed() throws SQLException;
    }

    interface VoidSelectMockDao extends CrudDao<ReviewRow, Long, VoidSelectMockDao> {
        @Query("SELECT id FROM dao_review_row WHERE score > ? FOR UPDATE")
        void lockRows(int minScore) throws SQLException;

        @Query(value = "SELECT id FROM dao_review_row WHERE id = ? FOR UPDATE", op = QueryOperation.findOnlyOne)
        void lockOnlyRow(long id) throws SQLException;

        @Query("SELECT * INTO dao_review_archive FROM dao_review_row")
        void archiveRows() throws SQLException;
    }

    interface SharedInputDao extends CrudDao<ReviewRow, Long, SharedInputDao> {
        @Query("UPDATE inputs SET a = :a, b = :b, c = :a, score = :score")
        int update(@Bind("a") Object first, @Bind("score") int score, @Bind("b") Object second) throws SQLException;

        @Query(value = "UPDATE inputs SET a = :a, b = {source}, c = :a, score = :score", fragmentsContainNamedParameters = true)
        int update(@Bind("a") Object first, @SqlFragment("source") String source, @Bind("score") int score, @Bind("b") Object second) throws SQLException;

        @Query(value = "{call update_inputs(?, ?, ?)}", procedure = true, op = QueryOperation.update)
        int call(@Bind("a") Object first, @Bind("score") int score, @Bind("b") Object second) throws SQLException;
    }

    interface ProcedureMapDao extends CrudDao<ReviewRow, Long, ProcedureMapDao> {
        @Query(value = "{call update_score(?)}", procedure = true, op = QueryOperation.update)
        int updateScore(Map<String, Object> parameters) throws SQLException;
    }

    interface ProcedureTwoNamesMapDao extends CrudDao<ReviewRow, Long, ProcedureTwoNamesMapDao> {
        @Query(value = "{call update_score(?, ?)}", procedure = true, op = QueryOperation.update)
        int updateScore(Map<String, Object> parameters) throws SQLException;
    }

    interface PositionalMapDao extends CrudDao<ReviewRow, Long, PositionalMapDao> {
        @Query(value = "UPDATE dao_review_row SET score = ?")
        int updateScore(Map<String, Object> parameters) throws SQLException;
    }

    interface ProcedureBeanDao extends CrudDao<ReviewRow, Long, ProcedureBeanDao> {
        @Query(value = "{call update_score(?)}", procedure = true, op = QueryOperation.update)
        int updateScore(ReviewRow parameters) throws SQLException;
    }

    interface ProcedureEntityIdDao extends CrudDao<ReviewRow, Long, ProcedureEntityIdDao> {
        @Query(value = "{call update_score(?)}", procedure = true, op = QueryOperation.update)
        int updateScore(EntityId parameters) throws SQLException;
    }

    public record ScoreRecord(int score) {
    }

    interface ProcedureRecordDao extends CrudDao<ReviewRow, Long, ProcedureRecordDao> {
        @Query(value = "{call update_score(?)}", procedure = true, op = QueryOperation.update)
        int updateScore(ScoreRecord parameters) throws SQLException;
    }

    @Test
    void scalarBatchAcceptsAnExplicitBatchSizeForInsertAndUpdate() throws SQLException {
        final JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:dao_review_scalar_batch");

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE dao_review_row (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, score INTEGER)");
            final ScalarBatchDao dao = JdbcUtil.createDao(ScalarBatchDao.class, dataSource);

            dao.insertScores(List.of(10, 20, 30), 2);
            assertEquals(3, dao.count(com.landawn.abacus.query.Filters.alwaysTrue()));
            assertEquals(3, dao.incrementScores(List.of(1L, 2L, 3L), 2));
            assertEquals(11, dao.getOrNull(1L).getScore());
            assertEquals(31, dao.getOrNull(3L).getScore());

            dao.insertScores(List.of(40), 0);
            assertEquals(1, dao.incrementScores(List.of(4L), 10));
            assertEquals(41, dao.getOrNull(4L).getScore());
            assertThrows(IllegalArgumentException.class, () -> dao.incrementScores(List.of(1L), -1));
        }
    }

    // A void SELECT used to be read as a single value and failed every call with
    // "IllegalArgumentException: Conversion returned java.lang.Long for void".
    @Test
    void voidSelectExecutesTheStatementAndDiscardsTheResult() throws SQLException {
        final JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:dao_review_void_select");

        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE dao_review_row (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, score INTEGER)");
            statement.execute("INSERT INTO dao_review_row (score) VALUES (10)");
            statement.execute("CREATE SEQUENCE dao_review_seq START WITH 1");
            final VoidSelectDao dao = JdbcUtil.createDao(VoidSelectDao.class, dataSource);

            dao.advanceSequence();
            dao.advanceSequence();
            assertNull(dao.advanceSequenceBoxed());

            try (ResultSet rs = statement.executeQuery("SELECT NEXT VALUE FOR dao_review_seq")) {
                rs.next();
                assertEquals(4L, rs.getLong(1)); // each void call really executed its SELECT
            }

            final SqlTransaction tran = JdbcUtil.beginTransaction(dataSource);

            try {
                dao.lockRow(1L);

                // The row lock taken by the void SELECT ... FOR UPDATE is held until the transaction ends.
                statement.execute("SET LOCK_TIMEOUT 100");
                assertThrows(SQLException.class, () -> statement.executeUpdate("UPDATE dao_review_row SET score = 20 WHERE id = 1"));
            } finally {
                tran.rollback();
            }

            assertEquals(1, statement.executeUpdate("UPDATE dao_review_row SET score = 20 WHERE id = 1"));
        }
    }

    // The rows of a void SELECT are read to the end, not only executed: a driver fetching through a cursor (e.g. PostgreSQL
    // with a fetch size in a transaction) runs the query, and locks its rows, only as far as rows are fetched.
    @Test
    void voidSelectReadsAllRowsBeforeClosingTheStatement() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final ResultSet resultSet = mock(ResultSet.class);
        final VoidSelectMockDao dao = JdbcUtil.createDao(VoidSelectMockDao.class, mockDataSourceFor(statement));
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, true, true, false);

        dao.lockRows(5);

        verify(statement).setInt(1, 5);
        verify(statement).execute();
        verify(resultSet, times(4)).next();
        verify(resultSet).close();
        verify(statement).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "same", "distinct", "close only" })
    void voidSelectPreservesCursorFailuresAndClosesTheStatement(final String mode) throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final VoidSelectMockDao dao = JdbcUtil.createDao(VoidSelectMockDao.class, mockDataSourceFor(statement));
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(rows);

        final SQLException read = new SQLException("fetch");
        final SQLException close = mode.equals("same") ? read : new SQLException("close");
        if (!mode.equals("close only")) {
            when(rows.next()).thenThrow(read);
        }
        doThrow(close).when(rows).close();

        final SQLException failure = assertThrows(SQLException.class, () -> dao.lockRows(5));
        assertSame(mode.equals("close only") ? close : read, failure);
        assertEquals(mode.equals("distinct") ? List.of(close) : List.of(), List.of(failure.getSuppressed()));
        verify(rows).close();
        verify(statement).close();
    }

    // A SELECT that returns no result set (e.g. SELECT ... INTO a table) is only executed.
    @Test
    void voidSelectWithoutResultSetIsOnlyExecuted() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final VoidSelectMockDao dao = JdbcUtil.createDao(VoidSelectMockDao.class, mockDataSourceFor(statement));
        when(statement.execute()).thenReturn(false);

        dao.archiveRows();

        verify(statement).execute();
        verify(statement, never()).getResultSet();
        verify(statement).close();
    }

    // A void SELECT declared with findOnlyOne (or queryForUnique) still rejects more than one row, like every other
    // single-result dispatch, instead of silently ignoring the declared uniqueness contract.
    @Test
    void voidFindOnlyOneSelectRejectsMoreThanOneRow() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final ResultSet resultSet = mock(ResultSet.class);
        final VoidSelectMockDao dao = JdbcUtil.createDao(VoidSelectMockDao.class, mockDataSourceFor(statement));
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(resultSet);

        when(resultSet.next()).thenReturn(true, false);
        dao.lockOnlyRow(1L);

        when(resultSet.next()).thenReturn(true, true, false);
        assertThrows(DuplicateResultException.class, () -> dao.lockOnlyRow(1L));

        verify(statement, times(2)).execute();
        verify(statement, times(2)).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void annotatedNamesShareOneReadAcrossRepeatedAndDistinctMarkers(final boolean dynamic) throws Exception {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:bind_inputs_" + System.nanoTime());
        try (Connection conn = source.getConnection();
             Statement statement = conn.createStatement()) {
            statement.execute("CREATE TABLE inputs (a VARCHAR, b VARCHAR, c VARCHAR, score INT)");
            statement.execute("INSERT INTO inputs (score) VALUES (0)");
            final SharedInputDao dao = JdbcUtil.createDao(SharedInputDao.class, source);
            final Reader input = new StringReader("shared text");
            assertEquals(1, dynamic ? dao.update(input, ":b", 7, input) : dao.update(input, 7, input));
            assertEquals(-1, input.read());
            try (ResultSet rs = statement.executeQuery("SELECT a, b, c, score FROM inputs")) {
                rs.next();
                assertEquals("shared text", rs.getString(1));
                assertEquals("shared text", rs.getString(2));
                assertEquals("shared text", rs.getString(3));
                assertEquals(7, rs.getInt(4));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void annotatedProcedureAndSqlBindIndependentStreamsForDeferredDrivers(final boolean procedure) throws Exception {
        final CallableStatement statement = mock(CallableStatement.class);
        final DataSource source = mockDataSourceFor(statement);
        when(statement.getConnection().prepareCall(anyString())).thenReturn(statement);
        when(statement.executeUpdate()).thenReturn(1);
        final SharedInputDao dao = JdbcUtil.createDao(SharedInputDao.class, source);
        final InputStream input = new ByteArrayInputStream(new byte[] { 7, 8 });
        final ArgumentCaptor<InputStream> streams = ArgumentCaptor.forClass(InputStream.class);
        if (procedure) {
            assertEquals(1, dao.call(input, 42, input));
            verify(statement).setBinaryStream(eq("a"), streams.capture());
            verify(statement).setBinaryStream(eq("b"), streams.capture());
            verify(statement).setInt("score", 42);
        } else {
            assertEquals(1, dao.update(input, 42, input));
            verify(statement, times(3)).setBinaryStream(anyInt(), streams.capture());
            verify(statement).setInt(4, 42);
        }
        for (final InputStream copy : streams.getAllValues()) {
            assertArrayEquals(new byte[] { 7, 8 }, copy.readAllBytes());
        }
        verify(statement).close();
    }

    @Test
    void annotatedProcedureKeepsUnsharedInputsLazyAndClosesOnBufferFailure() throws Exception {
        final CallableStatement statement = mock(CallableStatement.class);
        final DataSource source = mockDataSourceFor(statement);
        when(statement.getConnection().prepareCall(anyString())).thenReturn(statement);
        final SharedInputDao dao = JdbcUtil.createDao(SharedInputDao.class, source);
        final Reader reader = new StringReader("original");
        dao.call(reader, 1, null);
        verify(statement).setCharacterStream("a", reader);
        verify(statement).setObject("b", null);
        final StringWriter contents = new StringWriter();
        reader.transferTo(contents);
        assertEquals("original", contents.toString());
        final IOException failure = new IOException("input");
        final InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw failure;
            }
        };
        assertSame(failure, assertThrows(SQLException.class, () -> dao.call(broken, 2, broken)).getCause());
        verify(statement).executeUpdate();
        verify(statement, times(2)).close();
    }

    private static DataSource mockDataSourceFor(final PreparedStatement statement) throws SQLException {
        final DataSource dataSource = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("H2");
        when(metadata.getDatabaseProductVersion()).thenReturn("2");
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(connection.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(statement);
        when(statement.getConnection()).thenReturn(connection);

        return dataSource;
    }

    @Test
    void procedureMapsBindByCallableParameterName() throws SQLException {
        final DataSource dataSource = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        final CallableStatement statement = mock(CallableStatement.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("H2");
        when(metadata.getDatabaseProductVersion()).thenReturn("2");
        when(connection.prepareCall("{call update_score(?)}")).thenReturn(statement);
        when(statement.executeUpdate()).thenReturn(1);

        final ProcedureMapDao dao = JdbcUtil.createDao(ProcedureMapDao.class, dataSource);
        assertEquals(1, dao.updateScore(Map.of("score", 42)));
        verify(statement).setInt("score", 42);
        verify(statement).close();

        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(PositionalMapDao.class, dataSource));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ProcedureBeanDao.class, dataSource));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ProcedureEntityIdDao.class, dataSource));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ProcedureRecordDao.class, dataSource));
    }

    @Test
    void aSingleProcedureMapBindsMultipleDriverParameterNames() throws SQLException {
        final DataSource dataSource = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        final CallableStatement statement = mock(CallableStatement.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("H2");
        when(metadata.getDatabaseProductVersion()).thenReturn("2");
        when(connection.prepareCall("{call update_score(?, ?)}")).thenReturn(statement);
        when(statement.executeUpdate()).thenReturn(1);

        final ProcedureTwoNamesMapDao dao = JdbcUtil.createDao(ProcedureTwoNamesMapDao.class, dataSource);
        assertEquals(1, dao.updateScore(Map.of("score", 42, "employee_id", 7L)));
        verify(statement).setInt("score", 42);
        verify(statement).setLong("employee_id", 7L);
        verify(statement).close();
    }
}
