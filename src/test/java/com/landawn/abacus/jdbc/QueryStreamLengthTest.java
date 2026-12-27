package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.sql.CallableStatement;
import java.sql.JDBCType;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.ParsedSql;

@Tag("2025")
class QueryStreamLengthTest {

    @FunctionalInterface
    private interface Binding {
        void bind(CallableQuery query) throws SQLException;
    }

    // CallableQuery exposes both the inherited positional setters and the driver's name-based overloads.
    private static void assertRejected(final String argument, final Binding binding) throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        final CallableQuery query = new CallableQuery(statement).closeAfterExecution(false);
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> binding.bind(query));
        assertTrue(failure.getMessage().contains(argument), failure::getMessage);
        assertTrue(query.isClosed);
        verify(statement).clearParameters();
        verify(statement).close();
        verifyNoMoreInteractions(statement);
    }

    @Test
    void rejectsNegativeLengthsBeforePositionalBinding() throws SQLException {
        final InputStream bytes = InputStream.nullInputStream();
        final Reader text = Reader.nullReader();
        assertRejected("length", q -> q.setAsciiStream(1, bytes, -1));
        assertRejected("length", q -> q.setAsciiStream(1, bytes, -1L));
        assertRejected("length", q -> q.setBinaryStream(1, bytes, -1));
        assertRejected("length", q -> q.setBinaryStream(1, bytes, Long.MIN_VALUE));
        assertRejected("length", q -> q.setCharacterStream(1, text, -1));
        assertRejected("length", q -> q.setCharacterStream(1, text, -1L));
        assertRejected("length", q -> q.setNCharacterStream(1, text, -1));
        assertRejected("length", q -> q.setBlob(1, bytes, -1));
        assertRejected("length", q -> q.setClob(1, text, -1));
        assertRejected("length", q -> q.setNClob(1, null, -1));
        assertRejected("scaleOrLength", q -> q.setObject(1, bytes, Types.BLOB, -1));
        assertRejected("scaleOrLength", q -> q.setObject(1, text, JDBCType.CLOB, -1));
    }

    @Test
    void rejectsNegativeLengthsBeforeCallableBinding() throws SQLException {
        final InputStream bytes = InputStream.nullInputStream();
        final Reader text = Reader.nullReader();
        assertRejected("length", q -> q.setAsciiStream("p", bytes, -1));
        assertRejected("length", q -> q.setAsciiStream("p", bytes, -1L));
        assertRejected("length", q -> q.setBinaryStream("p", bytes, -1));
        assertRejected("length", q -> q.setBinaryStream("p", null, -1L));
        assertRejected("length", q -> q.setCharacterStream("p", text, -1));
        assertRejected("length", q -> q.setCharacterStream("p", text, Long.MIN_VALUE));
        assertRejected("length", q -> q.setNCharacterStream("p", text, -1));
        assertRejected("length", q -> q.setBlob("p", bytes, -1));
        assertRejected("length", q -> q.setClob("p", text, -1));
        assertRejected("length", q -> q.setNClob("p", text, -1));
        assertRejected("scaleOrLength", q -> q.setObject("p", text, Types.CLOB, -1));
        assertRejected("scaleOrLength", q -> q.setObject("p", bytes, JDBCType.BLOB, -1));
    }

    @Test
    void preservesParameterNameAndSqlTypeValidationOrder() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(statement, ParsedSql.parse("SELECT :p, :p"));
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> query.setObject("missing", Reader.nullReader(), Integer.MAX_VALUE, -1));
        assertTrue(failure.getMessage().contains("missing"), failure::getMessage);
        verify(statement).close();
        verifyNoMoreInteractions(statement);
        assertRejected("Invalid SQL type", q -> q.setObject(1, Reader.nullReader(), Integer.MAX_VALUE, -1));
        assertRejected("sqlType", q -> q.setObject("p", Reader.nullReader(), null, -1));
    }

    @Test
    void acceptsZeroAndLargeLengthsAndLeavesNegativeScalesAndNullsToTheDriver() throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        final InputStream bytes = InputStream.nullInputStream();
        final Reader text = Reader.nullReader();
        try (CallableQuery query = new CallableQuery(statement)) {
            query.setAsciiStream(1, bytes, 0);
            query.setClob("text", text, Long.MAX_VALUE);
            query.setObject(2, bytes, JDBCType.BINARY, 0);
            query.setObject("price", BigDecimal.TEN, Types.NUMERIC, -1);
            query.setObject(3, BigDecimal.TEN, JDBCType.DECIMAL, -1);
            query.setObject(4, null, Types.BLOB, -1);
            query.setObject("empty", null, JDBCType.CLOB, -1);
        }
        verify(statement).setAsciiStream(1, bytes, 0);
        verify(statement).setClob("text", text, Long.MAX_VALUE);
        verify(statement).setObject(2, bytes, JDBCType.BINARY, 0);
        verify(statement).setObject("price", BigDecimal.TEN, Types.NUMERIC, -1);
        verify(statement).setObject(3, BigDecimal.TEN, JDBCType.DECIMAL, -1);
        verify(statement).setNull(4, Types.BLOB);
        verify(statement).setObject("empty", null, JDBCType.CLOB, -1);
    }
}
