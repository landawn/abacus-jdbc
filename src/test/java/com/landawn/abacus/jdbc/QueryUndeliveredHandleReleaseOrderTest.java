package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Types;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.DuplicateResultException;

/**
 * A query that fails while reading frees the JDBC handles it cannot deliver before it closes its statement and, for a query
 * prepared from a {@link DataSource}, releases its connection. Freeing them afterwards reached a connection that was
 * already closed or back in the pool. Only a failure raised by the close itself still releases the handles after the close.
 */
class QueryUndeliveredHandleReleaseOrderTest extends TestBase {

    private Connection connection;
    private CallableStatement statement;
    private CallableQuery query;

    @BeforeEach
    void prepareDataSourceQuery() throws SQLException {
        final DataSource dataSource = mock(DataSource.class);
        connection = mock(Connection.class);
        statement = mock(CallableStatement.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.prepareCall("{call sample(?, ?)}")).thenReturn(statement);
        when(connection.getMetaData()).thenReturn(metadata);
        when(statement.getConnection()).thenReturn(connection);
        // A driver that advances with getMoreResults() even if a mock cursor reports isClosed() == false.
        when(metadata.getDatabaseProductName()).thenReturn("H2");
        when(metadata.supportsMultipleOpenResults()).thenReturn(false);
        query = JdbcUtil.prepareCallableQuery(dataSource, "{call sample(?, ?)}");
    }

    private void stubNoResults() throws SQLException {
        when(statement.execute()).thenReturn(false);
        when(statement.getUpdateCount()).thenReturn(-1);
    }

    private void stubResults(final ResultSet first, final ResultSet... rest) throws SQLException {
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(first, rest);
        when(statement.getMoreResults()).thenReturn(rest.length > 0, rest.length > 1, false);
        when(statement.getUpdateCount()).thenReturn(-1);
    }

    private static ResultSet resultWithHandle(final Object handle) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);
        when(metadata.getColumnLabel(1)).thenReturn("item");
        when(metadata.getColumnLabel(2)).thenReturn("note");
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(handle);
        return rs;
    }

    private Object readOutputs(final String mode) throws SQLException {
        final Jdbc.BiResultExtractor<String> extractor = (rs, labels) -> "row";
        return switch (mode) {
            case "execute" -> query.executeAndGetOutParameters();
            case "first" -> query.queryAndGetOutParameters();
            case "all" -> query.queryAllResultSetsAndGetOutParameters();
            case "two" -> query.query2ResultSetsAndGetOutParameters(extractor, extractor);
            case "three" -> query.query3ResultSetsAndGetOutParameters(extractor, extractor, extractor);
            case "list" -> query.listAndGetOutParameters(String.class);
            case "listAll" -> query.listAllResultSetsAndGetOutParameters(String.class);
            default -> throw new AssertionError(mode);
        };
    }

    // The ARRAY OUT value read first is freed before the statement closes and the pooled connection is released.
    @ParameterizedTest
    @ValueSource(strings = { "execute", "first", "all", "two", "three", "list", "listAll" })
    void failedOutGetterFreesEarlierOutputsBeforeClosingStatementAndConnection(final String mode) throws SQLException {
        final java.sql.Array array = mock(java.sql.Array.class);
        final SQLException read = new SQLException("getInt");
        stubNoResults();
        when(statement.getArray(1)).thenReturn(array);
        when(statement.getInt(2)).thenThrow(read);
        query.registerOutParameter(1, Types.ARRAY).registerOutParameter(2, Types.INTEGER);

        assertSame(read, assertThrows(SQLException.class, () -> readOutputs(mode)));

        final InOrder order = inOrder(array, statement, connection);
        order.verify(array).free();
        order.verify(statement).close();
        order.verify(connection).close();
        assertEquals(List.of(), List.of(read.getSuppressed()));
    }

    // Handles in built-in result rows are freed before the close as well.
    @ParameterizedTest
    @ValueSource(strings = { "first", "all" })
    void failedOutGetterFreesResultRowsBeforeClosingStatementAndConnection(final String mode) throws SQLException {
        final java.sql.Array array = mock(java.sql.Array.class);
        final ResultSet rows = resultWithHandle(array);
        final SQLException read = new SQLException("getInt");
        stubResults(rows);
        when(statement.getInt(1)).thenThrow(read);
        query.registerOutParameter(1, Types.INTEGER);

        assertSame(read, assertThrows(SQLException.class, () -> readOutputs(mode)));

        final InOrder order = inOrder(array, statement, connection);
        order.verify(array).free();
        order.verify(statement).close();
        order.verify(connection).close();
        verify(rows).close();
    }

    // Without OUT parameters, a later result that fails releases the datasets read before it, also before the close.
    @Test
    void failedLaterResultFreesEarlierDatasetsBeforeClosingStatementAndConnection() throws SQLException {
        final java.sql.Array array = mock(java.sql.Array.class);
        final SQLXML xml = mock(SQLXML.class);
        final ResultSet first = resultWithHandle(array);
        final ResultSet second = resultWithHandle(xml);
        final SQLException read = new SQLException("second column");
        stubResults(first, second);
        when(second.getObject(2)).thenThrow(read);

        assertSame(read, assertThrows(SQLException.class, query::queryAllResultSets));

        final InOrder order = inOrder(array, statement, connection);
        order.verify(array).free();
        order.verify(statement).close();
        order.verify(connection).close();
        verify(xml).free();
    }

    // A single-value read that fails its duplicate-row check frees the value before both closes.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void duplicateSingleValueIsFreedBeforeClosingStatementAndConnection(final boolean nonNull) throws SQLException {
        final java.sql.Array array = mock(java.sql.Array.class);
        final ResultSet rows = resultWithHandle(array);
        when(rows.next()).thenReturn(true, true, false);
        stubResults(rows);

        assertThrows(DuplicateResultException.class, () -> {
            if (nonNull) {
                query.queryForUniqueNonNull(Object.class);
            } else {
                query.queryForUniqueValue(Object.class);
            }
        });

        final InOrder order = inOrder(array, rows, statement, connection);
        order.verify(array).free();
        order.verify(rows).close();
        order.verify(statement).close();
        order.verify(connection).close();
    }

    // A failing free, even with a VirtualMachineError, cannot leave the statement or the connection open. The VM error
    // takes precedence; the read failure and a later close failure are suppressed on it.
    @Test
    void fatalFreeBeforeCloseStillClosesStatementAndConnection() throws SQLException {
        final java.sql.Array array = mock(java.sql.Array.class);
        final SQLException read = new SQLException("getInt");
        final InternalError fatal = new InternalError("free");
        final IllegalStateException close = new IllegalStateException("close handler");
        stubNoResults();
        when(statement.getArray(1)).thenReturn(array);
        when(statement.getInt(2)).thenThrow(read);
        doThrow(fatal).when(array).free();
        query.registerOutParameter(1, Types.ARRAY).registerOutParameter(2, Types.INTEGER).onClose(() -> {
            throw close;
        });

        assertSame(fatal, assertThrows(InternalError.class, query::executeAndGetOutParameters));

        final InOrder order = inOrder(array, statement, connection);
        order.verify(array).free();
        order.verify(statement).close();
        order.verify(connection).close();
        assertEquals(List.of(read, close), List.of(fatal.getSuppressed()));
    }

    // An ordinary free failure is suppressed on the read failure; the other handle is still freed and both closes run.
    @Test
    void ordinaryFreeFailureBeforeCloseIsSuppressedAndClosesStillRun() throws SQLException {
        final java.sql.Array array = mock(java.sql.Array.class);
        final SQLXML xml = mock(SQLXML.class);
        final SQLException read = new SQLException("getInt");
        final SQLException free = new SQLException("free");
        stubNoResults();
        when(statement.getArray(1)).thenReturn(array);
        when(statement.getSQLXML(2)).thenReturn(xml);
        when(statement.getInt(3)).thenThrow(read);
        doThrow(free).when(array).free();
        query.registerOutParameter(1, Types.ARRAY).registerOutParameter(2, Types.SQLXML).registerOutParameter(3, Types.INTEGER);

        assertSame(read, assertThrows(SQLException.class, query::executeAndGetOutParameters));

        final InOrder order = inOrder(array, xml, statement, connection);
        order.verify(array).free();
        order.verify(xml).free();
        order.verify(statement).close();
        order.verify(connection).close();
        assertEquals(List.of(free), List.of(read.getSuppressed()));
    }

    // One JDBC handle returned both as a result cell and as an OUT value is freed once.
    @Test
    void handleSharedByResultRowAndOutValueIsFreedOnceBeforeClose() throws SQLException {
        final java.sql.Array shared = mock(java.sql.Array.class);
        final SQLException read = new SQLException("getInt");
        stubResults(resultWithHandle(shared));
        when(statement.getArray(1)).thenReturn(shared);
        when(statement.getInt(2)).thenThrow(read);
        query.registerOutParameter(1, Types.ARRAY).registerOutParameter(2, Types.INTEGER);

        assertSame(read, assertThrows(SQLException.class, query::queryAndGetOutParameters));

        verify(shared, times(1)).free();
        final InOrder order = inOrder(shared, statement, connection);
        order.verify(shared).free();
        order.verify(statement).close();
        order.verify(connection).close();
    }

    // When only the close fails, the handles the query read are released after it: the failure is not known earlier.
    @ParameterizedTest
    @ValueSource(strings = { "execute", "first", "list" })
    void closeFailureStillReleasesOutputsAfterTheClose(final String mode) throws SQLException {
        final java.sql.Array array = mock(java.sql.Array.class);
        final IllegalStateException close = new IllegalStateException("close handler");
        stubNoResults();
        when(statement.getArray(1)).thenReturn(array);
        query.registerOutParameter(1, Types.ARRAY).onClose(() -> {
            throw close;
        });

        assertSame(close, assertThrows(IllegalStateException.class, () -> readOutputs(mode)));

        final InOrder order = inOrder(array, statement);
        order.verify(statement).close();
        order.verify(array).free();
        verify(connection).close();
    }

    // The same holds for a single value whose query close fails after a successful read.
    @Test
    void closeFailureStillReleasesSingleValueAfterTheClose() throws SQLException {
        final SQLXML xml = mock(SQLXML.class);
        final IllegalStateException close = new IllegalStateException("close handler");
        stubResults(resultWithHandle(xml));
        query.onClose(() -> {
            throw close;
        });

        assertSame(close, assertThrows(IllegalStateException.class, () -> query.queryForSingleValue(Object.class)));

        final InOrder order = inOrder(xml, statement);
        order.verify(statement).close();
        order.verify(xml).free();
    }
}
