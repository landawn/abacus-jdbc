package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.AbstractCollection;
import java.util.AbstractList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.util.EntityId;

class JdbcUtilParameterBindingTest extends JdbcUtilTestSupport {

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2 })
    void positionalBindingReadsOnlyTheRequiredCollectionPrefix(final int count) throws SQLException {
        final List<Integer> row = new AbstractList<>() {
            @Override
            public Integer get(final int index) {
                assertTrue(index < count, "Read unused element " + index);
                return index + 5;
            }

            @Override
            public int size() {
                return 100_000;
            }
        };
        final String sql = switch (count) {
            case 0 -> "UPDATE data SET a = 5";
            case 1 -> "UPDATE data SET a = ?";
            default -> "UPDATE data SET a = ?, b = ?";
        };

        JdbcUtil.executeUpdate(mockConnection, sql, row);
        JdbcUtil.executeBatchUpdate(mockConnection, sql, List.of(row), 1);

        verify(mockPreparedStatement, times(2 * count)).setInt(anyInt(), anyInt());
        for (int i = 0; i < count; i++) {
            verify(mockPreparedStatement, times(2)).setInt(i + 1, i + 5);
        }
    }

    @Test
    void aShortOrShrinkingCollectionIsRejectedBeforeAnyValueIsBound() throws SQLException {
        final Collection<Integer> shrinking = new AbstractCollection<>() {
            @Override
            public int size() {
                return 3;
            }

            @Override
            public Iterator<Integer> iterator() {
                return List.of(5).iterator();
            }
        };
        final String sql = "UPDATE data SET a = ?, b = ?";
        for (final Collection<Integer> row : List.of(List.of(5), shrinking)) {
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.executeUpdate(mockConnection, sql, row));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.executeBatchUpdate(mockConnection, sql, List.of(row), 1));
        }
        verify(mockPreparedStatement, never()).setInt(anyInt(), anyInt());
        verify(mockPreparedStatement, never()).addBatch();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    @SuppressWarnings("unchecked")
    void namedExecutionReadsEachValueOnlyWhenBinding(final boolean entityId) throws SQLException {
        final Map<String, Object> map = mock(Map.class);
        final EntityId id = mock(EntityId.class);
        when(map.containsKey("v")).thenReturn(true);
        when(map.get("v")).thenReturn(1, 2, 3);
        when(id.containsKey("v")).thenReturn(true);
        when(id.get("v")).thenReturn(1, 2, 3);
        final Object source = entityId ? id : map;
        final String sql = "UPDATE data SET a = :v, b = :v";

        JdbcUtil.executeUpdate(mockConnection, sql, source);
        JdbcUtil.executeBatchUpdate(mockConnection, sql, List.of(source, source), 1);

        for (int value = 1; value <= 3; value++) {
            verify(mockPreparedStatement).setInt(1, value);
            verify(mockPreparedStatement).setInt(2, value);
        }
        if (entityId) {
            verify(id, times(3)).get("v");
        } else {
            verify(map, times(3)).get("v");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void defaultValuesCannotSupplyAbsentNamedParameters() throws SQLException {
        final Map<String, Object> map = mock(Map.class);
        final EntityId id = mock(EntityId.class);
        when(map.get("v")).thenReturn(42);
        when(id.get("v")).thenReturn(42);
        final String sql = "UPDATE data SET a = :v";

        for (final Object source : List.of(map, id)) {
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.executeUpdate(mockDataSource, sql, source));
            final IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                    () -> JdbcUtil.executeLargeBatchUpdate(mockDataSource, sql, List.of(Map.of("v", 1), source)));
            assertTrue(missing.getMessage().contains("index 1"));
            assertThrows(IllegalArgumentException.class, () -> JdbcUtil.setParameters(ParsedSql.parse(sql), mockPreparedStatement, new Object[] { source }));
        }

        verify(mockDataSource, never()).getConnection();
        verify(map, never()).get("v");
        verify(id, never()).get("v");
    }

    @Test
    void incompleteArrayAndCollectionParametersAreRejectedBeforeBinding() {
        final ParsedSql sql = ParsedSql.parse("SELECT ?, ?");
        for (final Object value : List.of(new Object[] { "one" }, List.of("one"))) {
            final var error = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.setParameters(sql, mockPreparedStatement, new Object[] { value }));
            assertTrue(error.getMessage().contains("requires 2"), error::getMessage);
        }
        org.mockito.Mockito.verifyNoInteractions(mockPreparedStatement);
    }

    @Test
    void parameterValidationRejectsMissingNamesAndShortValues() {
        final ParsedSql missingName = ParsedSql.parse("SELECT :missing");

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.setParameters(missingName, mockPreparedStatement, new Object[] { new TestEntity() }));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.setParameters(missingName, mockPreparedStatement, new Object[] { java.util.Map.of() }));
        assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.setParameters(missingName, mockPreparedStatement, new Object[] { com.landawn.abacus.util.EntityId.of("other", 1) }));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.setParameters(ParsedSql.parse("SELECT ?, ?"), mockPreparedStatement, new Object[] { 1 }));
    }

    @ParameterizedTest
    @ValueSource(strings = { "flat", "array", "list" })
    void insufficientPositionalValuesAreRejectedBeforeBorrowingAConnection(final String shape) throws SQLException {
        final Object[] row = { 4, "short" };
        final Object[] arguments = switch (shape) {
            case "array" -> new Object[] { row };
            case "list" -> new Object[] { List.of(row) };
            default -> row;
        };
        final String sql = "UPDATE data SET a = ?, b = ? WHERE id = ?";

        final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.executeUpdate(mockDataSource, sql, arguments));
        assertEquals("SQL requires 3 parameter(s), but only 2 specified", error.getMessage());
        final IllegalArgumentException direct = assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.setParameters(ParsedSql.parse(sql), mockPreparedStatement, arguments));
        assertEquals(error.getMessage(), direct.getMessage());
        verify(mockDataSource, never()).getConnection();
    }

    @Test
    void onePlaceholderAcceptsAnEmptyContainerAsItsValue() throws SQLException {
        final ParsedSql sql = ParsedSql.parse("SELECT ?");
        JdbcUtil.setParameters(sql, mockPreparedStatement, new Object[] { new Object[0] });
        JdbcUtil.setParameters(sql, mockPreparedStatement, new Object[] { List.of() });
        verify(mockPreparedStatement, times(2)).setString(1, "[]");
    }

    @Test
    void executeUpdate_singleArrayOrCollectionArgument_bindsItsElementsButAPrimitiveArrayAsOneValue() throws SQLException {
        final String two = "UPDATE data SET a = ?, b = ?";
        JdbcUtil.executeUpdate(mockConnection, two, (Object) new Object[] { "x", "y", "unused" });
        JdbcUtil.executeUpdate(mockConnection, two, List.of("x", "y", "unused"));
        verify(mockPreparedStatement, times(2)).setString(1, "x");
        verify(mockPreparedStatement, times(2)).setString(2, "y");
        verify(mockPreparedStatement, times(4)).setString(anyInt(), anyString());

        // The only placeholder still takes the first element, not the container.
        JdbcUtil.executeUpdate(mockConnection, "UPDATE data SET a = ?", List.of("first", "unused"));
        verify(mockPreparedStatement).setString(1, "first");

        final byte[] bytes = { 1, 2 };
        JdbcUtil.executeUpdate(mockConnection, "UPDATE data SET a = ?", bytes);
        verify(mockPreparedStatement).setBytes(1, bytes);
        final IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.executeUpdate(mockConnection, two, new int[] { 1, 2 }));
        assertEquals("SQL requires 2 parameter(s), but only 1 specified", error.getMessage());
    }

    @Test
    void emptyNestedRowsReportZeroValuesForMultiplePlaceholders() throws SQLException {
        final String sql = "UPDATE data SET a = ?, b = ?";
        for (final Object container : new Object[] { new Object[0], List.of() }) {
            final Object[] arguments = { container };
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.executeUpdate(mockDataSource, sql, arguments));
            assertEquals("SQL requires 2 parameter(s), but only 0 specified", failure.getMessage());
            assertEquals(failure.getMessage(),
                    assertThrows(IllegalArgumentException.class, () -> JdbcUtil.setParameters(ParsedSql.parse(sql), mockPreparedStatement, arguments))
                            .getMessage());
        }
        org.mockito.Mockito.verifyNoInteractions(mockDataSource, mockPreparedStatement);
    }

    @Test
    void batchParameterValidationReportsTheIndexOfAScalarAfterACompleteArray() {
        final ParsedSql sql = ParsedSql.parse("INSERT INTO data VALUES (?, ?)");
        final List<Object> rows = List.of(new Object[] { 1, 2 }, 3);

        final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.checkBatchParameters(sql, rows));
        assertTrue(error.getMessage().contains("index 1"), error::getMessage);
        assertTrue(error.getMessage().contains("only 1"), error::getMessage);
    }

    @Test
    void namedParameterSourceRequiresAnUnambiguousSingleValue() {
        final ParsedSql sql = ParsedSql.parse("SELECT :a, :b");
        final Map<String, Integer> params = Map.of("a", 1, "b", 2);
        assertTrue(JdbcUtil.isEntityOrMapParameter(sql, params));
        assertFalse(JdbcUtil.isEntityOrMapParameter(sql));
        assertFalse(JdbcUtil.isEntityOrMapParameter(sql, (Object) null));
        assertFalse(JdbcUtil.isEntityOrMapParameter(sql, params, params));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void prepareQuery_forwardsGeneratedKeyPolicyOnTheCallerConnection(final boolean generatedKeys) throws SQLException {
        final String sql = "INSERT INTO users(name) VALUES (?)";
        final int flag = generatedKeys ? Statement.RETURN_GENERATED_KEYS : Statement.NO_GENERATED_KEYS;
        when(mockConnection.prepareStatement(sql, flag)).thenReturn(mockPreparedStatement);

        try (PreparedQuery query = JdbcUtil.prepareQuery(mockConnection, sql, generatedKeys)) {
            query.setString(1, "Ada");
            verify(mockConnection).prepareStatement(sql, flag);
            verify(mockPreparedStatement).setString(1, "Ada");
        }
        verify(mockPreparedStatement).close();
        verify(mockConnection, never()).close();
    }

    @Test
    void batchParameterValidationReturnsForZeroParameters() {
        assertDoesNotThrow(() -> JdbcUtil.checkBatchParameters(ParsedSql.parse("SELECT 1"), List.of()));
    }

    @Test
    void namedQueryRejectsPositionalPlaceholder() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.prepareNamedQuery(mockConnection, ParsedSql.parse("SELECT :value, ?")));
    }

    @Test
    void freeArrayQuietlyIgnoresDriverFailure() throws Exception {
        final java.lang.reflect.Method method = JdbcUtil.class.getDeclaredMethod("freeQuietly", java.sql.Array.class);
        method.setAccessible(true);
        final java.sql.Array array = mock(java.sql.Array.class);
        doThrow(new SQLException("free failed")).when(array).free();

        assertDoesNotThrow(() -> method.invoke(null, array));
        verify(array).free();
    }

    @Test
    public void testPrepareQuery() throws SQLException {
        String sql = "SELECT * FROM users WHERE id = ?";

        PreparedQuery query = JdbcUtil.prepareQuery(mockDataSource, sql);
        assertNotNull(query);
        assertTrue(query instanceof PreparedQuery, "should return a PreparedQuery instance");
        // A connection should have been obtained from the data source
        verify(mockDataSource).getConnection();
        verify(mockConnection).prepareStatement(sql);
        query.close();
    }

    @Test
    public void testPrepareQueryWithAutoGeneratedKeys() throws SQLException {
        String sql = "INSERT INTO users (name) VALUES (?)";
        when(mockConnection.prepareStatement(anyString(), anyInt())).thenReturn(mockPreparedStatement);

        PreparedQuery query = JdbcUtil.prepareQuery(mockDataSource, sql, true);
        assertNotNull(query);
        assertTrue(query instanceof PreparedQuery, "should return a PreparedQuery instance");
        // Verify auto-generated-keys flag was forwarded to the connection
        verify(mockConnection).prepareStatement(sql, java.sql.Statement.RETURN_GENERATED_KEYS);
        query.close();
    }

    @Test
    public void testPrepareQueryWithReturnColumnIndexes() throws SQLException {
        String sql = "INSERT INTO users (name) VALUES (?)";
        int[] columnIndexes = { 1 };
        when(mockConnection.prepareStatement(sql, columnIndexes)).thenReturn(mockPreparedStatement);

        PreparedQuery query = JdbcUtil.prepareQuery(mockDataSource, sql, columnIndexes);
        assertNotNull(query);
        assertTrue(query instanceof PreparedQuery, "should return a PreparedQuery instance");
        // Verify the column-index overload was used on the connection
        verify(mockConnection).prepareStatement(sql, columnIndexes);
        query.close();
    }

    @Test
    public void testPrepareQueryWithReturnColumnNames() throws SQLException {
        String sql = "INSERT INTO users (name) VALUES (?)";
        String[] columnNames = { "id" };
        when(mockConnection.prepareStatement(sql, columnNames)).thenReturn(mockPreparedStatement);

        PreparedQuery query = JdbcUtil.prepareQuery(mockDataSource, sql, columnNames);
        assertNotNull(query);
        assertTrue(query instanceof PreparedQuery, "should return a PreparedQuery instance");
        // Verify the column-name overload was used on the connection
        verify(mockConnection).prepareStatement(sql, columnNames);
        query.close();
    }

    // Test prepareQuery with Connection overloads
    @Test
    public void testPrepareQuery_WithConnection() throws SQLException {
        PreparedQuery query = JdbcUtil.prepareQuery(mockConnection, "SELECT 1");
        assertNotNull(query);
        query.close();
    }

    @Test
    public void testPrepareQueryForLargeResult_DataSource() throws SQLException {
        PreparedQuery query = JdbcUtil.prepareQueryForLargeResult(mockDataSource, "SELECT * FROM demo");

        assertNotNull(query);
        verify(mockPreparedStatement).setFetchDirection(ResultSet.FETCH_FORWARD);
        verify(mockPreparedStatement).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
    }

    @Test
    public void testPrepareNamedQuery() throws SQLException {
        String sql = "SELECT * FROM users WHERE name = :name AND age > :age";

        NamedQuery query = JdbcUtil.prepareNamedQuery(mockDataSource, sql);
        assertNotNull(query);
        assertTrue(query instanceof NamedQuery, "should return a NamedQuery instance");
        // A connection must have been acquired to prepare the statement
        verify(mockDataSource).getConnection();
        query.close();
    }

    @Test
    public void testPrepareNamedQuery_WithConnection() throws SQLException {
        NamedQuery query = JdbcUtil.prepareNamedQuery(mockConnection, "SELECT * FROM t WHERE id = :id");
        assertNotNull(query);
        query.close();
    }

    // prepareNamedQuery with ParsedSql
    @Test
    public void testPrepareNamedQuery_WithParsedSql() throws SQLException {
        ParsedSql parsedSql = JdbcUtil.parseSql("SELECT * FROM t WHERE id = :id");
        NamedQuery query = JdbcUtil.prepareNamedQuery(mockConnection, parsedSql);
        assertNotNull(query);
        query.close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void namedQueryOnCallerConnectionForwardsGeneratedKeyFlag(final boolean generatedKeys) throws SQLException {
        final String sql = "INSERT INTO users (name) VALUES (:name)";
        final String jdbcSql = "INSERT INTO users (name) VALUES (?)";
        final int flag = generatedKeys ? Statement.RETURN_GENERATED_KEYS : Statement.NO_GENERATED_KEYS;
        when(mockConnection.prepareStatement(jdbcSql, flag)).thenReturn(mockPreparedStatement);

        try (NamedQuery query = JdbcUtil.prepareNamedQuery(mockConnection, sql, generatedKeys)) {
            query.setString("name", "Ada");
            verify(mockConnection).prepareStatement(jdbcSql, flag);
            verify(mockPreparedStatement).setString(1, "Ada");
        }

        verify(mockPreparedStatement).close();
        verify(mockConnection, never()).close();
    }

    @Test
    void namedQueryOnCallerConnectionForwardsGeneratedKeyNames() throws SQLException {
        final String sql = "INSERT INTO users (name) VALUES (:name)";
        final String jdbcSql = "INSERT INTO users (name) VALUES (?)";
        final String[] keys = { "user_id", "tenant_id" };
        when(mockConnection.prepareStatement(jdbcSql, keys)).thenReturn(mockPreparedStatement);

        try (NamedQuery query = JdbcUtil.prepareNamedQuery(mockConnection, sql, keys)) {
            query.setString("name", "Ada");
            verify(mockConnection).prepareStatement(jdbcSql, keys);
            verify(mockPreparedStatement).setString(1, "Ada");
        }

        verify(mockPreparedStatement).close();
        verify(mockConnection, never()).close();
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2 })
    void largeResultQueriesConfigureStatementAndKeepCallerConnection(final int variant) throws SQLException {
        try (AbstractQuery<?, ?> query = largeResultQuery(variant)) {
            verify(mockConnection).prepareStatement("SELECT * FROM users WHERE id = ?");
            verify(mockPreparedStatement).setFetchDirection(ResultSet.FETCH_FORWARD);
            verify(mockPreparedStatement).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
        }

        verify(mockPreparedStatement).close();
        verify(mockConnection, never()).close();
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2 })
    void largeResultConfigurationFailureClosesStatementAndKeepsCallerConnection(final int variant) throws SQLException {
        final SQLException failure = new SQLException("fetch size rejected");
        doThrow(failure).when(mockPreparedStatement).setFetchSize(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);

        assertSame(failure, assertThrows(SQLException.class, () -> largeResultQuery(variant)));

        verify(mockPreparedStatement).close();
        verify(mockConnection, never()).close();
    }

    private AbstractQuery<?, ?> largeResultQuery(final int variant) throws SQLException {
        return switch (variant) {
            case 0 -> JdbcUtil.prepareQueryForLargeResult(mockConnection, "SELECT * FROM users WHERE id = ?");
            case 1 -> JdbcUtil.prepareNamedQueryForLargeResult(mockConnection, "SELECT * FROM users WHERE id = :id");
            case 2 -> JdbcUtil.prepareNamedQueryForLargeResult(mockConnection, ParsedSql.parse("SELECT * FROM users WHERE id = :id"));
            default -> throw new AssertionError(variant);
        };
    }

    @ParameterizedTest
    @EnumSource(TransactionPreparation.class)
    void queryFactoriesReuseTransactionConnectionWithoutOwningIt(final TransactionPreparation preparation) throws SQLException {
        when(mockConnection.prepareStatement(anyString(), anyInt())).thenReturn(mockPreparedStatement);
        when(mockConnection.prepareStatement(anyString(), any(int[].class))).thenReturn(mockPreparedStatement);
        when(mockConnection.prepareStatement(anyString(), any(String[].class))).thenReturn(mockPreparedStatement);
        final SqlTransaction transaction = JdbcUtil.beginTransaction(mockDataSource, IsolationLevel.READ_COMMITTED);

        try {
            try (AbstractQuery<?, ?> query = transactionalQuery(preparation)) {
                query.setInt(1, 7);
            }
            final boolean callable = preparation == TransactionPreparation.CALLABLE || preparation == TransactionPreparation.CALLABLE_CUSTOM;
            verify(callable ? mockCallableStatement : mockPreparedStatement).setInt(1, 7);
            verify(callable ? mockCallableStatement : mockPreparedStatement).close();
            verify(mockDataSource).getConnection();
            verify(mockConnection, never()).close();
            verify(mockConnection, never()).commit();
            verify(mockConnection, never()).rollback();
        } finally {
            transaction.rollbackIfNotCommitted();
        }
        verify(mockConnection).rollback();
        verify(mockConnection).close();
    }

    private AbstractQuery<?, ?> transactionalQuery(final TransactionPreparation preparation) throws SQLException {
        final String sql = "INSERT INTO users (id) VALUES (?)";
        final String named = "INSERT INTO users (id) VALUES (:id)";
        final ParsedSql parsed = ParsedSql.parse(named);
        return switch (preparation) {
            case PREPARED_KEYS -> JdbcUtil.prepareQuery(mockDataSource, sql, true);
            case PREPARED_INDEXES -> JdbcUtil.prepareQuery(mockDataSource, sql, new int[] { 1 });
            case PREPARED_NAMES -> JdbcUtil.prepareQuery(mockDataSource, sql, new String[] { "id" });
            case PREPARED_CUSTOM -> JdbcUtil.prepareQuery(mockDataSource, sql, Connection::prepareStatement);
            case NAMED_KEYS -> JdbcUtil.prepareNamedQuery(mockDataSource, named, true);
            case NAMED_INDEXES -> JdbcUtil.prepareNamedQuery(mockDataSource, named, new int[] { 1 });
            case NAMED_NAMES -> JdbcUtil.prepareNamedQuery(mockDataSource, named, new String[] { "id" });
            case NAMED_CUSTOM -> JdbcUtil.prepareNamedQuery(mockDataSource, named, Connection::prepareStatement);
            case PARSED_KEYS -> JdbcUtil.prepareNamedQuery(mockDataSource, parsed, true);
            case PARSED_INDEXES -> JdbcUtil.prepareNamedQuery(mockDataSource, parsed, new int[] { 1 });
            case PARSED_NAMES -> JdbcUtil.prepareNamedQuery(mockDataSource, parsed, new String[] { "id" });
            case PARSED_CUSTOM -> JdbcUtil.prepareNamedQuery(mockDataSource, parsed, Connection::prepareStatement);
            case CALLABLE -> JdbcUtil.prepareCallableQuery(mockDataSource, "{call save_user(?)}");
            case CALLABLE_CUSTOM -> JdbcUtil.prepareCallableQuery(mockDataSource, "{call save_user(?)}", Connection::prepareCall);
        };
    }

    private enum TransactionPreparation {
        PREPARED_KEYS,
        PREPARED_INDEXES,
        PREPARED_NAMES,
        PREPARED_CUSTOM,
        NAMED_KEYS,
        NAMED_INDEXES,
        NAMED_NAMES,
        NAMED_CUSTOM,
        PARSED_KEYS,
        PARSED_INDEXES,
        PARSED_NAMES,
        PARSED_CUSTOM,
        CALLABLE,
        CALLABLE_CUSTOM
    }

    @Test
    public void testPrepareCallableQuery() throws SQLException {
        String sql = "{call getUserInfo(?, ?)}";

        CallableQuery query = JdbcUtil.prepareCallableQuery(mockDataSource, sql);
        assertNotNull(query);
        assertTrue(query instanceof CallableQuery, "should return a CallableQuery instance");
        // Verify prepareCall was invoked on the connection
        verify(mockConnection).prepareCall(sql);
        query.close();
    }

    @Test
    public void testPrepareCallableQuery_WithConnection() throws SQLException {
        CallableQuery query = JdbcUtil.prepareCallableQuery(mockConnection, "{call proc(?)}");
        assertNotNull(query);
        query.close();
    }

    @Test
    public void testPrepareStmtRejectsMissingRequiredParametersAndClosesStatement() throws SQLException {
        final IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.prepareStmt(mockConnection, "SELECT * FROM users WHERE id = ?"));

        assertTrue(error.getMessage().contains("requires 1 parameter"));
        verify(mockPreparedStatement).close();
        verify(mockPreparedStatement, never()).executeQuery();
    }

    @Test
    public void testPrepareCallAllowsOutOnlyParameterForLaterRegistration() throws SQLException {
        final CallableStatement result = JdbcUtil.prepareCall(mockConnection, "{? = call getUserId()}");

        assertSame(mockCallableStatement, result);
        result.registerOutParameter(1, Types.INTEGER);
        verify(mockCallableStatement).registerOutParameter(1, Types.INTEGER);
        verify(mockCallableStatement, never()).close();
    }

    @Test
    public void testStatementPreparationClosesStatementsAfterBindingErrors() throws SQLException {
        for (final boolean callable : List.of(false, true)) {
            for (final boolean batch : List.of(false, true)) {
                final Connection conn = mock(Connection.class);
                final CallableStatement stmt = mock(CallableStatement.class);
                final AssertionError failure = new AssertionError("binding failed");
                when(conn.prepareStatement(anyString())).thenReturn(stmt);
                when(conn.prepareCall(anyString())).thenReturn(stmt);
                doThrow(failure).when(stmt).setInt(1, 1);

                assertSame(failure, assertThrows(AssertionError.class, () -> {
                    if (callable) {
                        if (batch) {
                            JdbcUtil.prepareBatchCall(conn, "{call proc(?)}", List.of(1));
                        } else {
                            JdbcUtil.prepareCall(conn, "{call proc(?)}", 1);
                        }
                    } else if (batch) {
                        JdbcUtil.prepareBatchStmt(conn, "SELECT ?", List.of(1));
                    } else {
                        JdbcUtil.prepareStmt(conn, "SELECT ?", 1);
                    }
                }));
                verify(stmt).close();
                verify(conn, never()).close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "prepareStmt", "prepareCall", "prepareBatchStmt", "prepareBatchCall", "executeUpdate" })
    public void testStatementPreparationClosesStatementAfterUndeclaredCheckedBindingFailure(final String route) throws SQLException {
        final Connection conn = mock(Connection.class);
        final CallableStatement stmt = mock(CallableStatement.class);
        // A checked exception that setInt does not declare, as a sneaky-throwing Type, getter or driver throws it.
        final Exception failure = new Exception("undeclared checked binding failure");
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(conn.prepareCall(anyString())).thenReturn(stmt);
        org.mockito.Mockito.doAnswer(invocation -> {
            throw failure;
        }).when(stmt).setInt(1, 1);

        assertSame(failure, assertThrows(Exception.class, () -> {
            switch (route) {
                case "prepareStmt" -> JdbcUtil.prepareStmt(conn, "SELECT ?", 1);
                case "prepareCall" -> JdbcUtil.prepareCall(conn, "{call proc(?)}", 1);
                case "prepareBatchStmt" -> JdbcUtil.prepareBatchStmt(conn, "SELECT ?", List.of(1));
                case "prepareBatchCall" -> JdbcUtil.prepareBatchCall(conn, "{call proc(?)}", List.of(1));
                default -> JdbcUtil.executeUpdate(conn, "UPDATE account SET status = ?", 1);
            }
        }));
        verify(stmt).close();
        verify(conn, never()).close();
    }

    // BUG FIX: closeAfterPreparationFailure caught only SQL/runtime exceptions and errors from stmt.close(): a checked exception
    // the driver or a wrapper throws without declaring it replaced the binding failure. It is suppressed on that failure now.
    @ParameterizedTest
    @ValueSource(strings = { "prepareStmt", "prepareCall", "prepareBatchStmt", "prepareBatchCall", "executeUpdate" })
    public void testStatementPreparationSuppressesUndeclaredCheckedCloseFailureOnBindingFailure(final String route) throws SQLException {
        final Connection conn = mock(Connection.class);
        final CallableStatement stmt = mock(CallableStatement.class);
        final SQLException failure = new SQLException("binding failure");
        final Exception closeFailure = new Exception("undeclared checked close failure");
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(conn.prepareCall(anyString())).thenReturn(stmt);
        doThrow(failure).when(stmt).setInt(1, 1);
        org.mockito.Mockito.doAnswer(invocation -> {
            throw closeFailure;
        }).when(stmt).close();

        assertSame(failure, assertThrows(SQLException.class, () -> {
            switch (route) {
                case "prepareStmt" -> JdbcUtil.prepareStmt(conn, "SELECT ?", 1);
                case "prepareCall" -> JdbcUtil.prepareCall(conn, "{call proc(?)}", 1);
                case "prepareBatchStmt" -> JdbcUtil.prepareBatchStmt(conn, "SELECT ?", List.of(1));
                case "prepareBatchCall" -> JdbcUtil.prepareBatchCall(conn, "{call proc(?)}", List.of(1));
                default -> JdbcUtil.executeUpdate(conn, "UPDATE account SET status = ?", 1);
            }
        }));
        assertArrayEquals(new Throwable[] { closeFailure }, failure.getSuppressed());
        verify(stmt).close();
    }

    @Test
    public void testPreparationPreservesBindingFailureIdentityDuringCleanup() throws SQLException {
        final List<Supplier<Throwable>> failureFactories = List.of(() -> new SQLException("binding failed"), () -> new IllegalStateException("binding failed"),
                () -> new AssertionError("binding failed"));

        for (final boolean callable : List.of(false, true)) {
            for (final boolean batch : List.of(false, true)) {
                for (final Supplier<Throwable> failureFactory : failureFactories) {
                    for (int cleanupKind = 0; cleanupKind < 4; cleanupKind++) {
                        final Connection conn = mock(Connection.class);
                        final CallableStatement stmt = mock(CallableStatement.class);
                        final Throwable failure = failureFactory.get();
                        final Throwable closeFailure = switch (cleanupKind) {
                            case 0 -> new SQLException("close failed");
                            case 1 -> new IllegalStateException("close failed");
                            case 2 -> new AssertionError("close failed");
                            default -> failure;
                        };
                        when(conn.prepareStatement(anyString())).thenReturn(stmt);
                        when(conn.prepareCall(anyString())).thenReturn(stmt);
                        doThrow(failure).when(stmt).setInt(1, 1);
                        doThrow(closeFailure).when(stmt).close();

                        assertSame(failure, assertThrows(failure.getClass(), () -> {
                            if (callable) {
                                if (batch) {
                                    JdbcUtil.prepareBatchCall(conn, "{call proc(?)}", List.of(1));
                                } else {
                                    JdbcUtil.prepareCall(conn, "{call proc(?)}", 1);
                                }
                            } else if (batch) {
                                JdbcUtil.prepareBatchStmt(conn, "SELECT ?", List.of(1));
                            } else {
                                JdbcUtil.prepareStmt(conn, "SELECT ?", 1);
                            }
                        }));
                        assertArrayEquals(closeFailure == failure ? new Throwable[0] : new Throwable[] { closeFailure }, failure.getSuppressed());
                        verify(stmt).close();
                        verify(conn, never()).close();
                    }
                }
            }
        }
    }

    @Test
    public void testSetParameters_NamedRecordParameter() throws SQLException {
        ParsedSql parsedSql = JdbcUtil.parseSql("SELECT * FROM users WHERE first_name = :firstName AND last_name = :lastName");

        JdbcUtil.setParameters(parsedSql, mockPreparedStatement, new Object[] { new NamedRecordParameter("Ada", "Lovelace") });

        verify(mockPreparedStatement).setString(1, "Ada");
        verify(mockPreparedStatement).setString(2, "Lovelace");
    }

    @Test
    public void testSetParameters_NamedSingleValueCalendarIsBoundDirectlyNotAsBean() throws SQLException {
        // GregorianCalendar passes Beans.isBeanClass (getter/setter pairs such as getTimeInMillis/setTimeInMillis), but it is a
        // single value in the Abacus type system: with one named placeholder it must be bound directly (as with '?' SQL and
        // NamedQuery) instead of failing with "No property found with name: since".
        final ParsedSql parsedSql = JdbcUtil.parseSql("SELECT * FROM users WHERE created_at > :since");
        final java.util.GregorianCalendar since = new java.util.GregorianCalendar();
        since.setTimeInMillis(1_000L);

        JdbcUtil.setParameters(parsedSql, mockPreparedStatement, new Object[] { since });

        verify(mockPreparedStatement).setTimestamp(1, new java.sql.Timestamp(1_000L));
    }

    @Test
    public void testSetParameters_NamedSingleValueMutableBooleanIsBoundDirectlyNotAsBean() throws SQLException {
        // MutableBoolean passes Beans.isBeanClass via getValue/setValue, but it is a single value in the Abacus type system.
        // (MutableInt and the other Number subclasses are never bean classes, so they were always bound directly.)
        final ParsedSql parsedSql = JdbcUtil.parseSql("SELECT * FROM users WHERE active = :active");

        JdbcUtil.setParameters(parsedSql, mockPreparedStatement, new Object[] { com.landawn.abacus.util.MutableBoolean.of(true) });

        verify(mockPreparedStatement).setBoolean(1, true);
    }

    // Guard (passes before and after the fix): a value class is bound directly only when it is the value of exactly one
    // placeholder, and a real bean keeps the bean binding, so a property that does not exist is still reported.
    @Test
    public void testSetParameters_NamedBeanBindingKeptForRealBeansAndMultiplePlaceholders() {
        final java.util.GregorianCalendar since = new java.util.GregorianCalendar();
        final ParsedSql twoPlaceholders = JdbcUtil.parseSql("SELECT * FROM users WHERE created_at > :since AND updated_at > :since");

        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.setParameters(twoPlaceholders, mockPreparedStatement, new Object[] { since }))
                .getMessage()
                .contains("No property found with name: since"));

        final ParsedSql onePlaceholder = JdbcUtil.parseSql("SELECT * FROM users WHERE email = :email");

        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.setParameters(onePlaceholder, mockPreparedStatement, new Object[] { new TestEntity() })).getMessage()
                        .contains("No property found with name: email"));
    }

    // Guard (passes before and after the fix): with one placeholder a record is still bound property-by-property.
    @Test
    public void testSetParameters_NamedSingleParameterRecordStillBindsProperty() throws SQLException {
        final ParsedSql parsedSql = JdbcUtil.parseSql("SELECT * FROM users WHERE first_name = :firstName");

        JdbcUtil.setParameters(parsedSql, mockPreparedStatement, new Object[] { new NamedRecordParameter("Ada", "Lovelace") });

        verify(mockPreparedStatement).setString(1, "Ada");
    }

    // A non-idempotent getter is read once per name, so every occurrence binds the same value; both name-index
    // strategies (short list scan, long list map) are covered.
    @Test
    public void testSetParameters_NamedBeanReadsEachRepeatedNameOnce() throws SQLException {
        final StringBuilder longSql = new StringBuilder("SELECT * FROM t WHERE a = :p");
        for (int i = 1; i < 40; i++) {
            longSql.append(i % 10 == 0 ? " AND a = :p" : " AND b = :q");
        }

        for (final String sql : List.of("SELECT * FROM t WHERE a = :p OR b = :q OR c = :p", longSql.toString())) {
            final java.sql.PreparedStatement stmt = mock(java.sql.PreparedStatement.class);
            final ParsedSql parsedSql = JdbcUtil.parseSql(sql);
            final CountingBean bean = new CountingBean();

            JdbcUtil.setParameters(parsedSql, stmt, new Object[] { bean });

            assertEquals(1, bean.pReads);
            assertEquals(1, bean.qReads);
            for (int i = 0; i < parsedSql.parameterCount(); i++) {
                verify(stmt).setString(i + 1, parsedSql.namedParameters().get(i).equals("p") ? "p1" : "q1");
            }
        }
    }

    // Lists of 32 names or more are indexed with a map instead of the pairwise scan; both strategies must answer alike.
    @Test
    public void testFirstIndexesOfRepeatedNames_MapStrategyForLongLists() {
        for (final int size : new int[] { 31, 32, 33, 100 }) {
            final List<String> distinct = new java.util.ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                distinct.add("n" + i);
            }

            assertNull(JdbcUtil.firstIndexesOfRepeatedNames(distinct), "size " + size);

            // A late repeat of the 4th name, and a repeat of the last distinct name right after it.
            final List<String> repeated = new java.util.ArrayList<>(distinct);
            repeated.set(size - 1, "n3");
            repeated.add("n" + (size - 2));
            final int[] expected = new int[size + 1];
            for (int i = 0; i < expected.length; i++) {
                expected[i] = i;
            }
            expected[size - 1] = 3;
            expected[size] = size - 2;

            assertArrayEquals(expected, JdbcUtil.firstIndexesOfRepeatedNames(repeated), "size " + size);
        }

        // Every occurrence maps to the first one, not to the previous one.
        assertArrayEquals(new int[] { 0, 1, 0, 0, 1 }, JdbcUtil.firstIndexesOfRepeatedNames(List.of("a", "b", "a", "a", "b")));
        assertNull(JdbcUtil.firstIndexesOfRepeatedNames(List.of()));
        assertNull(JdbcUtil.firstIndexesOfRepeatedNames(List.of("a")));
    }

    // End to end through the map strategy: 40 named placeholders, two names, each bean getter read once.
    @Test
    public void testSetParameters_NamedBeanWithManyPlaceholdersReadsEachRepeatedNameOnce() throws SQLException {
        final StringBuilder sql = new StringBuilder("SELECT * FROM t WHERE a = :p");
        for (int i = 1; i < 40; i++) {
            sql.append(i % 7 == 0 ? " AND a = :p" : " AND b = :q");
        }
        final ParsedSql parsedSql = JdbcUtil.parseSql(sql.toString());
        assertEquals(40, parsedSql.parameterCount());
        final int[] firstIndexes = JdbcUtil.firstIndexesOfRepeatedNames(parsedSql.namedParameters());
        assertNotNull(firstIndexes);
        assertEquals(0, firstIndexes[7]);
        assertEquals(1, firstIndexes[39]);

        final CountingBean bean = new CountingBean();

        JdbcUtil.setParameters(parsedSql, mockPreparedStatement, new Object[] { bean });

        assertEquals(1, bean.pReads);
        assertEquals(1, bean.qReads);
        for (int i = 0; i < 40; i++) {
            verify(mockPreparedStatement).setString(i + 1, i % 7 == 0 ? "p1" : "q1");
        }
    }

    @Test
    public void testSetParameters_NamedBeanBindsNestedPropertyPaths() throws SQLException {
        final ParsedSql parsedSql = JdbcUtil.parseSql("SELECT * FROM users WHERE street = :address.street AND id = :id AND zip = :address.zip");
        final NamedQueryParameterBindingTest.NestedUser user = NamedQueryParameterBindingTest.NestedUser.of(7L, "Main", 12345);

        JdbcUtil.setParameters(parsedSql, mockPreparedStatement, new Object[] { user });

        verify(mockPreparedStatement).setString(1, "Main");
        verify(mockPreparedStatement).setLong(2, 7L);
        verify(mockPreparedStatement).setInt(3, 12345);

        // A null intermediate binds SQL NULL through the leaf property's type.
        final java.sql.PreparedStatement stmt = mock(java.sql.PreparedStatement.class);
        user.setAddress(null);

        JdbcUtil.setParameters(parsedSql, stmt, new Object[] { user });

        verify(stmt).setString(1, null);
        verify(stmt).setLong(2, 7L);
        verify(stmt).setNull(3, Types.INTEGER);
    }

    // A bean class with a registered single-value Type is bound as one value when its only placeholder names none of its
    // properties, but a single placeholder naming a nested property path binds that leaf, as NamedQuery does: the classifier
    // looked only for a direct property, so "INSERT ... VALUES (:address.street)" stored the whole bean ("10 USD").
    @Test
    public void testSingleNestedPlaceholderOfCustomTypeBeanBindsTheLeaf() throws SQLException {
        final org.h2.jdbcx.JdbcDataSource dataSource = new org.h2.jdbcx.JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:jdbcutil_custom_type_nested_" + java.util.UUID.randomUUID());

        try (Connection conn = dataSource.getConnection();
             Statement statement = conn.createStatement()) {
            statement.execute("CREATE TABLE price_row (id INT AUTO_INCREMENT PRIMARY KEY, street VARCHAR(32))");

            JdbcUtil.executeUpdate(conn, "INSERT INTO price_row (street) VALUES (:address.street)", RegisteredPrice.of("10", "Main"));
            JdbcUtil.executeBatchUpdate(conn, "INSERT INTO price_row (street) VALUES (:address.street)",
                    List.of(RegisteredPrice.of("20", "Second"), RegisteredPrice.of("30", "Third")));
            // No property is named by the placeholder: the bean is still bound as one value through its registered Type.
            JdbcUtil.executeUpdate(conn, "INSERT INTO price_row (street) VALUES (:price)", RegisteredPrice.of("40", "Fourth"));

            final List<String> streets = new java.util.ArrayList<>();

            try (ResultSet rs = statement.executeQuery("SELECT street FROM price_row ORDER BY id")) {
                while (rs.next()) {
                    streets.add(rs.getString(1));
                }
            }

            assertEquals(List.of("Main", "Second", "Third", "40 USD"), streets);
        }
    }

    @org.junit.jupiter.api.BeforeAll
    static void registerPriceType() {
        com.landawn.abacus.type.TypeFactory.registerType(RegisteredPrice.class, price -> price.getAmount() + " USD", str -> {
            final RegisteredPrice price = new RegisteredPrice();
            price.setAmount(str.substring(0, str.indexOf(' ')));
            return price;
        });
        org.junit.jupiter.api.Assertions.assertFalse(com.landawn.abacus.util.N.typeOf(RegisteredPrice.class).isBean());
    }

    // A bean class with a registered single-value Type, which also exposes a nested bean.
    public static class RegisteredPrice {
        private String amount;
        private NamedQueryParameterBindingTest.NestedAddress address;

        static RegisteredPrice of(final String amount, final String street) {
            final RegisteredPrice price = new RegisteredPrice();
            price.setAmount(amount);
            final NamedQueryParameterBindingTest.NestedAddress address = new NamedQueryParameterBindingTest.NestedAddress();
            address.setStreet(street);
            price.setAddress(address);
            return price;
        }

        public String getAmount() {
            return amount;
        }

        public void setAmount(final String amount) {
            this.amount = amount;
        }

        public NamedQueryParameterBindingTest.NestedAddress getAddress() {
            return address;
        }

        public void setAddress(final NamedQueryParameterBindingTest.NestedAddress address) {
            this.address = address;
        }
    }

    @Test
    public void testSetParameters_NamedBeanRejectsUnresolvableNestedPath() throws SQLException {
        for (final String name : List.of("address.country", "nothing.street", "addresses.street")) {
            final java.sql.PreparedStatement stmt = mock(java.sql.PreparedStatement.class);
            final ParsedSql parsedSql = JdbcUtil.parseSql("SELECT * FROM users WHERE id = :id AND street = :" + name);

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcUtil.setParameters(parsedSql, stmt, new Object[] { NamedQueryParameterBindingTest.NestedUser.of(7L, "Main", 1) }));

            assertTrue(failure.getMessage().contains("No property found with name: " + name), failure.getMessage());
            verify(stmt, never()).setLong(anyInt(), org.mockito.ArgumentMatchers.anyLong());
        }
    }

    @Test
    public void testGetNamedParameters() {
        String sql = "SELECT * FROM users WHERE name = :name AND age > :age";
        List<String> params = JdbcUtil.getNamedParameters(sql);

        assertEquals(2, params.size());
        assertTrue(params.contains("name"));
        assertTrue(params.contains("age"));
    }

    @Test
    void defaultStatementBindingUsesEachValueTypeInParameterOrder() throws SQLException {
        try (var stmt = JdbcUtil.prepareStmt(mockConnection, "SELECT ?, ?, ?", "value1", 42, true)) {
            verify(stmt).setString(1, "value1");
            verify(stmt).setInt(2, 42);
            verify(stmt).setBoolean(3, true);
        }
    }

    @Test
    void setParameters_prevalidatesBeanPropsAndBuffersRepeatedObjectTypedReader() throws Exception {
        SideEffectAndObjectPayloadBean.getterCalls.set(0);
        final SideEffectAndObjectPayloadBean bean = new SideEffectAndObjectPayloadBean();
        bean.setLabel("alpha");

        final java.sql.PreparedStatement mockStmt = mock(java.sql.PreparedStatement.class);
        assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.setParameters(ParsedSql.parse("SELECT :label, :missingProp"), mockStmt, new Object[] { bean }));
        assertEquals(0, SideEffectAndObjectPayloadBean.getterCalls.get(), "No bean getter should run when another named parameter is invalid");

        bean.setPayload(new java.io.StringReader("streamed-clob-text"));
        final java.util.List<String> boundTexts = new java.util.ArrayList<>();
        org.mockito.Mockito.doAnswer(inv -> {
            final java.io.Reader r = inv.getArgument(1);
            boundTexts.add(com.landawn.abacus.util.IOUtil.readAllToString(r));
            return null;
        }).when(mockStmt).setCharacterStream(anyInt(), org.mockito.ArgumentMatchers.any(java.io.Reader.class));

        JdbcUtil.setParameters(ParsedSql.parse("INSERT INTO t VALUES (:payload, :payload)"), mockStmt, new Object[] { bean });
        assertEquals(List.of("streamed-clob-text", "streamed-clob-text"), boundTexts);
    }

    @org.junit.jupiter.api.Tag("integration")
    @Test
    void customObjectTypeHandlerOfBeanProperty_isHonoredInSingleRepeatedAndBatchBinding() throws SQLException {
        try (java.sql.Connection conn = java.sql.DriverManager.getConnection("jdbc:h2:mem:custom_obj_type_" + System.nanoTime(), "sa", "")) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE custom_obj_type (id INT, v VARCHAR(64), w VARCHAR(64))");

            final CustomObjectTypeBean bean = new CustomObjectTypeBean();
            bean.setId(1);
            bean.setV("hello");
            JdbcUtil.executeUpdate(conn, "INSERT INTO custom_obj_type (id, v) VALUES (:id, :v)", bean);

            bean.setId(2);
            bean.setV("again");
            JdbcUtil.executeUpdate(conn, "INSERT INTO custom_obj_type (id, v, w) VALUES (:id, :v, :v)", bean);

            final CustomObjectTypeBean b3 = new CustomObjectTypeBean();
            b3.setId(3);
            b3.setV("batch");
            final CustomObjectTypeBean b4 = new CustomObjectTypeBean();
            b4.setId(4);
            b4.setV("batch2");
            JdbcUtil.executeBatchUpdate(conn, "INSERT INTO custom_obj_type (id, v, w) VALUES (:id, :v, :v)", List.of(b3, b4));

            final List<String> rows = JdbcUtil.prepareQuery(conn, "SELECT v || '|' || COALESCE(w, '') FROM custom_obj_type ORDER BY id")
                    .stream(String.class)
                    .toList();

            assertEquals(List.of("encoded:hello|", "encoded:again|encoded:again", "encoded:batch|encoded:batch", "encoded:batch2|encoded:batch2"), rows);
        }
    }

    public static class SideEffectAndObjectPayloadBean {
        static final java.util.concurrent.atomic.AtomicInteger getterCalls = new java.util.concurrent.atomic.AtomicInteger();
        private String label;
        private Object payload;

        public String getLabel() {
            getterCalls.incrementAndGet();
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }

        public Object getPayload() {
            return payload;
        }

        public void setPayload(final Object payload) {
            this.payload = payload;
        }
    }

    public static final class CustomObjectTypeBean {
        static {
            com.landawn.abacus.type.TypeFactory.registerType(new EncodingObjectType());
        }

        private int id;
        private Object v;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        @com.landawn.abacus.annotation.Type(name = "JdbcUtilParamBindingEncodingObject")
        public Object getV() {
            return v;
        }

        public void setV(final Object v) {
            this.v = v;
        }
    }

    private static final class EncodingObjectType extends com.landawn.abacus.type.AbstractType<Object> {
        EncodingObjectType() {
            super("JdbcUtilParamBindingEncodingObject");
        }

        @Override
        public Class<Object> javaType() {
            return Object.class;
        }

        @Override
        public String stringOf(final Object x) {
            return x == null ? null : "encoded:" + x;
        }

        @Override
        public Object valueOf(final String str) {
            return str;
        }

        @Override
        public void set(final java.sql.PreparedStatement stmt, final int columnIndex, final Object x) throws SQLException {
            stmt.setString(columnIndex, stringOf(x));
        }
    }

    private record NamedRecordParameter(String firstName, String lastName) {
    }

    /** Each getter call returns a new value, so a second read of a name would be visible. */
    public static class CountingBean {
        private int pReads;
        private int qReads;

        public String getP() {
            return "p" + (++pReads);
        }

        public void setP(final String p) {
            // read-only for the test
        }

        public String getQ() {
            return "q" + (++qReads);
        }

        public void setQ(final String q) {
            // read-only for the test
        }
    }

    @Test
    void setParameters_collectionCapturesBuiltInHolderAndSkipsUnwrapWhenCustomTypeConfigured() throws SQLException {
        final ParsedSql parsedSql = JdbcUtil.parseSql("INSERT INTO t (a, b) VALUES (?, ?)");
        final com.landawn.abacus.util.Holder<String> builtIn = com.landawn.abacus.util.Holder.of("alpha");
        final java.util.LinkedList<Object> params = new java.util.LinkedList<>(List.of(builtIn, "gamma"));

        JdbcUtil.setParameters(parsedSql, mockPreparedStatement, new Object[] { params });

        verify(mockPreparedStatement).setString(1, "alpha");
        verify(mockPreparedStatement).setString(2, "gamma");

        // When Jdbc.needsHolderUnwrap returns false for a Holder (e.g., custom registered Type), captureCollectionParameter keeps it as-is.
        final java.sql.PreparedStatement stmt2 = mock(java.sql.PreparedStatement.class);
        final com.landawn.abacus.util.Holder<String> custom = com.landawn.abacus.util.Holder.of("beta");
        try (org.mockito.MockedStatic<Jdbc> jdbcMock = org.mockito.Mockito.mockStatic(Jdbc.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            jdbcMock.when(() -> Jdbc.needsHolderUnwrap(org.mockito.ArgumentMatchers.same(custom), any())).thenReturn(false);
            JdbcUtil.setParameters(parsedSql, stmt2, new Object[] { new java.util.LinkedList<>(List.of(custom, "delta")) });
        }
        verify(stmt2).setString(2, "delta");
    }
}
