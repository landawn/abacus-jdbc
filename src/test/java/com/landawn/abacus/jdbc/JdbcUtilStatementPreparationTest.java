package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.query.ParsedSql;

class JdbcUtilStatementPreparationTest extends JdbcUtilTestSupport {

    @ParameterizedTest
    @ValueSource(strings = { "plainNames", "plainIndexes", "namedNames", "namedIndexes", "parsedNames", "parsedIndexes" })
    void generatedKeyColumnsAreCapturedBeforeConnectionAcquisition(final String variant) throws SQLException {
        final String sql = "INSERT INTO sample VALUES (?)";
        final String named = "INSERT INTO sample VALUES (:value)";
        final String[] names = { "id" };
        final int[] indexes = { 1 };
        when(mockDataSource.getConnection()).thenAnswer(call -> {
            names[0] = "version";
            indexes[0] = 2;
            return mockConnection;
        });
        when(mockConnection.prepareStatement(eq(sql), any(String[].class))).thenReturn(mockPreparedStatement);
        when(mockConnection.prepareStatement(eq(sql), any(int[].class))).thenReturn(mockPreparedStatement);

        try (var query = switch (variant) {
            case "plainNames" -> JdbcUtil.prepareQuery(mockDataSource, sql, names);
            case "plainIndexes" -> JdbcUtil.prepareQuery(mockDataSource, sql, indexes);
            case "namedNames" -> JdbcUtil.prepareNamedQuery(mockDataSource, named, names);
            case "namedIndexes" -> JdbcUtil.prepareNamedQuery(mockDataSource, named, indexes);
            case "parsedNames" -> JdbcUtil.prepareNamedQuery(mockDataSource, ParsedSql.parse(named), names);
            default -> JdbcUtil.prepareNamedQuery(mockDataSource, ParsedSql.parse(named), indexes);
        }) {
            if (variant.endsWith("Names")) {
                verify(mockConnection).prepareStatement(sql, new String[] { "id" });
            } else {
                verify(mockConnection).prepareStatement(sql, new int[] { 1 });
            }
        }
        verify(mockPreparedStatement).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void driversCannotModifyReusableGeneratedKeyColumns(final boolean parsed) throws SQLException {
        final String sql = "INSERT INTO sample VALUES (?)";
        final ParsedSql named = ParsedSql.parse("INSERT INTO sample VALUES (:value)");
        final String[] names = { "id" };
        final int[] indexes = { 1 };

        when(mockConnection.prepareStatement(sql, names)).thenAnswer(call -> {
            call.getArgument(1, String[].class)[0] = "ID";
            return mockPreparedStatement;
        });
        when(mockConnection.prepareStatement(sql, indexes)).thenAnswer(call -> {
            call.getArgument(1, int[].class)[0] = 0;
            return mockPreparedStatement;
        });

        if (parsed) {
            JdbcUtil.prepareStatement(mockConnection, named, names);
            JdbcUtil.prepareStatement(mockConnection, named, indexes);
        } else {
            JdbcUtil.prepareStatement(mockConnection, sql, names);
            JdbcUtil.prepareStatement(mockConnection, sql, indexes);
        }
        assertArrayEquals(new String[] { "id" }, names);
        assertArrayEquals(new int[] { 1 }, indexes);
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2 })
    void statementAdaptersPreserveSqlAndResultSetOptions(final int variant) throws SQLException {
        final String sql = "select ?";
        final ParsedSql parsed = ParsedSql.parse("select :value");
        final int type = ResultSet.TYPE_SCROLL_INSENSITIVE;
        final int concurrency = ResultSet.CONCUR_UPDATABLE;
        final int holdability = ResultSet.HOLD_CURSORS_OVER_COMMIT;
        when(mockConnection.prepareStatement(sql, type, concurrency, holdability)).thenReturn(mockPreparedStatement);

        final PreparedStatement result = switch (variant) {
            case 0 -> JdbcUtil.prepareStatement(mockConnection, sql, type, concurrency, holdability);
            case 1 -> JdbcUtil.prepareStatement(mockConnection, parsed, type, concurrency);
            default -> JdbcUtil.prepareStatement(mockConnection, parsed, type, concurrency, holdability);
        };

        assertSame(mockPreparedStatement, result);
        if (variant == 1) {
            verify(mockConnection).prepareStatement(sql, type, concurrency);
        } else {
            verify(mockConnection).prepareStatement(sql, type, concurrency, holdability);
        }
        verify(mockPreparedStatement, never()).close();
        verify(mockConnection, never()).close();
    }

    @Test
    void namedQuery_withGeneratedKeyIndexes_bindsRepeatedMarkersAndKeepsConnectionOpen() throws SQLException {
        final String named = "INSERT INTO sample(a, b) VALUES (:v, :v)";
        final String sql = "INSERT INTO sample(a, b) VALUES (?, ?)";
        final int[] indexes = { 1, 3 };
        when(mockConnection.prepareStatement(sql, indexes)).thenReturn(mockPreparedStatement);

        try (NamedQuery query = JdbcUtil.prepareNamedQuery(mockConnection, named, indexes)) {
            query.setString("v", "text");
        }

        verify(mockConnection).prepareStatement(sql, indexes);
        verify(mockPreparedStatement).setString(1, "text");
        verify(mockPreparedStatement).setString(2, "text");
        verify(mockPreparedStatement).close();
        verify(mockConnection, never()).close();
    }

    @Test
    void namedQuery_customCreator_seesParsedSqlAndReturnsTheStatementToBind() throws SQLException {
        try (NamedQuery query = JdbcUtil.prepareNamedQuery(mockConnection, "SELECT :id", (connection, sql) -> {
            assertSame(mockConnection, connection);
            assertEquals("SELECT ?", sql);
            return mockPreparedStatement;
        })) {
            query.setLong("id", 17L);
        }

        verify(mockPreparedStatement).setLong(1, 17L);
        verify(mockPreparedStatement).close();
        verify(mockConnection, never()).close();
    }

    @Test
    void prepareWithArguments_returnsOpenStatementsWithTypedParameters() throws SQLException {
        try (var prepared = JdbcUtil.prepareStmt(mockConnection, "SELECT ?, ?", 3, "three");
             var callable = JdbcUtil.prepareCall(mockConnection, "{call sample(?, ?)}", 4L, null)) {
            assertSame(mockPreparedStatement, prepared);
            assertSame(mockCallableStatement, callable);
            verify(prepared).setInt(1, 3);
            verify(prepared).setString(2, "three");
            verify(callable).setLong(1, 4L);
            verify(callable).setObject(2, null);
            verify(prepared, never()).close();
            verify(callable, never()).close();
        }
        verify(mockConnection, never()).close();
    }

    @Test
    void prepareCall_bindAndCloseFailures_preserveTheOriginalException() throws SQLException {
        final SQLException bind = new SQLException("cannot bind");
        final SQLException close = new SQLException("cannot close");
        doThrow(bind).when(mockCallableStatement).setLong(1, 4L);
        doThrow(close).when(mockCallableStatement).close();

        assertSame(bind, assertThrows(SQLException.class, () -> JdbcUtil.prepareCall(mockConnection, "{call sample(?)}", 4L)));
        assertSame(close, bind.getSuppressed()[0]);
        verify(mockCallableStatement).close();
        verify(mockConnection, never()).close();
    }

    @Test
    void callableCreatorReceivesParameterizedSqlAndKeepsItsException() throws SQLException {
        final ParsedSql parsed = ParsedSql.parse("{call sample(:value)}");
        assertSame(mockCallableStatement, JdbcUtil.prepareCallable(mockConnection, parsed, (connection, sql) -> {
            assertSame(mockConnection, connection);
            assertEquals("{call sample(?)}", sql);
            return mockCallableStatement;
        }));

        final SQLException failure = new SQLException("custom preparation failed");
        assertSame(failure, assertThrows(SQLException.class, () -> JdbcUtil.prepareCallable(mockConnection, parsed, (connection, sql) -> {
            throw failure;
        })));
        verify(mockCallableStatement, never()).close();
        verify(mockConnection, never()).close();
    }
}
