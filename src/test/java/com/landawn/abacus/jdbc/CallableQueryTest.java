package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;

class CallableQueryTest extends CallableQueryTestSupport {

    @Test
    public void testConstructorRejectsNullStatement() {
        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> new CallableQuery(null));

        assertTrue(thrown.getMessage().contains("stmt"));
    }

    // ============================================================================
    // emptyResultSet() proxy
    // Reached via executeQuery() when the procedure produces no result set.
    // ============================================================================

    // The no-result fallback has valid empty-cursor characteristics but no current row.
    @Test
    public void testEmptyResultSetProxy_EmptyCursorContract() throws SQLException {
        ResultSet rs = emptyResultSetProxy();
        assertFalse(rs.next());
        assertSame(callableStatement, rs.getStatement());
        assertEquals(ResultSet.TYPE_FORWARD_ONLY, rs.getType());
        assertEquals(ResultSet.CONCUR_READ_ONLY, rs.getConcurrency());
        assertEquals(ResultSet.CLOSE_CURSORS_AT_COMMIT, rs.getHoldability());
        assertEquals(ResultSet.FETCH_FORWARD, rs.getFetchDirection());
        assertEquals(0, rs.getFetchSize());
        assertEquals(0, rs.getRow());
        assertFalse(rs.isBeforeFirst());
        assertFalse(rs.isAfterLast());
        assertNull(rs.getWarnings());
        rs.clearWarnings();

        assertThrows(SQLException.class, rs::wasNull);
        assertThrows(SQLException.class, () -> rs.getBoolean(1));
        assertThrows(SQLException.class, () -> rs.getInt(1));
        assertThrows(SQLException.class, () -> rs.updateInt(1, 1));

        assertFalse(rs.isClosed());
        rs.close();
        assertTrue(rs.isClosed());
        assertThrows(SQLException.class, rs::next);
    }

    @Test
    public void testEmptyResultSetProxy_UnwrapAndWrapper() throws SQLException {
        ResultSet rs = emptyResultSetProxy();
        assertTrue(rs.isWrapperFor(ResultSet.class));
        assertFalse(rs.isWrapperFor(String.class));
        assertSame(rs, rs.unwrap(ResultSet.class));
        assertThrows(SQLException.class, () -> rs.unwrap(String.class));
    }

    @Test
    public void testEmptyResultSetProxy_UnhandledMethodThrows() throws SQLException {
        ResultSet rs = emptyResultSetProxy();
        SQLException ex = assertThrows(SQLException.class, () -> rs.getString(1));
        assertTrue(ex.getMessage().contains("did not return a ResultSet"));
    }

    @Test
    public void testEmptyResultSetMetaDataProxy() throws SQLException {
        ResultSet rs = emptyResultSetProxy();
        ResultSetMetaData md = rs.getMetaData();
        assertNotNull(md);
        assertEquals(0, md.getColumnCount());
        assertTrue(md.isWrapperFor(ResultSetMetaData.class));
        assertFalse(md.isWrapperFor(String.class));
        assertSame(md, md.unwrap(ResultSetMetaData.class));
        assertThrows(SQLException.class, () -> md.unwrap(String.class));
        // There is no valid column index in zero-column metadata.
        assertThrows(SQLException.class, () -> md.isAutoIncrement(1));
        assertThrows(SQLException.class, () -> md.getColumnType(1));
        assertTrue(md.toString().contains("Empty ResultSet metadata"));
        assertEquals(System.identityHashCode(md), md.hashCode());
        assertTrue(md.equals(md));
        SQLException ex = assertThrows(SQLException.class, () -> md.getColumnName(1));
        assertTrue(ex.getMessage().contains("Empty ResultSet metadata has no columns"));
    }

    @Test
    void emptyResultSet_columnAccessFailsButTheCursorRemainsUsable() throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        when(statement.getUpdateCount()).thenReturn(-1);
        try (CallableQuery query = new CallableQuery(statement)) {
            final String message = query.query(rs -> {
                final SQLException failure = assertThrows(SQLException.class, () -> rs.getString(1));
                assertFalse(rs.equals(null));
                assertFalse(rs.next());
                assertSame(statement, rs.getStatement());
                return failure.getMessage();
            });
            assertEquals("The stored procedure did not return a ResultSet", message);
        }
    }

    // Whether a procedure returns a result set must not decide if an extractor may set its fetch hints.
    @Test
    void emptyResultSet_acceptsFetchHintsOfAnExtractor() throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        when(statement.getUpdateCount()).thenReturn(-1);
        try (CallableQuery query = new CallableQuery(statement)) {
            final Boolean hasRows = query.query(rs -> {
                rs.setFetchSize(500);
                rs.setFetchDirection(ResultSet.FETCH_FORWARD);
                assertThrows(SQLException.class, () -> rs.setFetchSize(-1));
                assertThrows(SQLException.class, () -> rs.setFetchDirection(ResultSet.FETCH_REVERSE));
                final boolean hasRow = rs.next();
                rs.close();
                assertThrows(SQLException.class, () -> rs.setFetchSize(500));
                return hasRow;
            });
            assertFalse(hasRows);
        }
    }

    @Test
    void emptyResultSet_unwrapAndIsWrapperFor_handleNullAndValidClassesPerJdbcContract() throws Exception {
        final CallableStatement statement = mock(CallableStatement.class);
        when(statement.execute()).thenReturn(false);
        when(statement.getUpdateCount()).thenReturn(-1);

        try (CallableQuery query = new CallableQuery(statement).closeAfterExecution(false)) {
            final ResultSetMetaData firstMeta = query.query(rs -> {
                assertFalse(rs.isWrapperFor(null));
                assertThrows(SQLException.class, () -> rs.unwrap(null));
                assertEquals(rs, rs.unwrap(ResultSet.class));
                final ResultSetMetaData meta = rs.getMetaData();
                assertFalse(meta.isWrapperFor(null));
                assertThrows(SQLException.class, () -> meta.unwrap(null));
                assertSame(meta, meta.unwrap(ResultSetMetaData.class));
                return meta;
            });

            final ResultSetMetaData secondMeta = query.query(ResultSet::getMetaData);
            assertSame(firstMeta, secondMeta);
        }
    }

    @Test
    void emptyResultSetHandler_closeClearsProducingStatement() throws Exception {
        final CallableStatement cs = mock(CallableStatement.class);
        when(cs.execute()).thenReturn(false);
        when(cs.getUpdateCount()).thenReturn(-1);

        final CallableQuery cq = new CallableQuery(cs);
        final ResultSet rs = cq.executeQuery();

        final Object handler = Proxy.getInvocationHandler(rs);
        final Class<?> handlerClass = handler.getClass();
        assertEquals("EmptyResultSetHandler", handlerClass.getSimpleName());

        final Field stmtField = handlerClass.getDeclaredField("producingStatement");
        assertTrue(Modifier.isVolatile(stmtField.getModifiers()), "producingStatement must be volatile");
        stmtField.setAccessible(true);
        assertSame(cs, stmtField.get(handler));

        assertFalse(rs.isClosed());
        assertSame(cs, rs.getStatement());

        rs.close();
        assertTrue(rs.isClosed());
        assertNull(stmtField.get(handler), "producingStatement must be cleared on close for GC");
        assertThrows(SQLException.class, rs::getStatement);
        // Repeated close is idempotent
        rs.close();
        assertTrue(rs.isClosed());

        cq.close();
    }

    @Test
    public void testExecutionFailureRemainsPrimaryWhenAutomaticCloseHandlerFails() throws SQLException {
        final SQLException executionFailure = new SQLException("call failed");
        final RuntimeException closeFailure = new RuntimeException("close handler failed");
        when(callableStatement.execute()).thenThrow(executionFailure);
        callableQuery.onClose(() -> {
            throw closeFailure;
        });

        final SQLException thrown = assertThrows(SQLException.class, callableQuery::executeAndGetOutParameters);

        assertSame(executionFailure, thrown);
        assertArrayEquals(new Throwable[] { closeFailure }, thrown.getSuppressed());
    }

    private ResultSet emptyResultSetProxy() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        return callableQuery.executeQuery();
    }
}
