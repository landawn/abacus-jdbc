package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Types;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.NamingPolicy;

class AbstractQueryGeneratedKeyCleanupTest extends TestBase {
    private final PreparedStatement statement = mock(PreparedStatement.class);
    private final ResultSet keys = mock(ResultSet.class);
    private final PreparedQuery query = new PreparedQuery(statement);

    @BeforeEach
    void prepareKeys() throws SQLException {
        when(statement.executeUpdate()).thenReturn(1);
        when(statement.executeBatch()).thenReturn(new int[] { 1, 1 });
        when(statement.getGeneratedKeys()).thenReturn(keys);
        when(keys.next()).thenReturn(true, false);
    }

    @ParameterizedTest
    @ValueSource(strings = { "setter", "holder", "sql-type", "parameters" })
    void anEchoedParameterIsStillOwnedByTheCallerWhenKeyCloseFails(final String binding) throws SQLException {
        final SQLXML xml = mock(SQLXML.class);
        when(keys.getObject(1)).thenReturn(xml);
        final SQLException failure = new SQLException("cursor close");
        doThrow(failure).when(keys).close();

        switch (binding) {
            case "setter" -> query.setSQLXML(1, xml);
            case "holder" -> query.setObject(1, Holder.of(xml));
            case "sql-type" -> query.setObject(1, xml, Types.SQLXML);
            default -> query.setParameters(new Object[] { xml });
        }
        assertSame(failure, assertThrows(SQLException.class, () -> query.insert()));
        verify(xml, never()).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void namedAndCallableInputsSurviveACloseHandlerFailure(final boolean callable) throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        final SQLXML xml = mock(SQLXML.class);
        when(stmt.executeUpdate()).thenReturn(1);
        when(stmt.getGeneratedKeys()).thenReturn(keys);
        when(keys.getObject(1)).thenReturn(xml);

        final AbstractQuery<?, ?> insert = callable ? new CallableQuery(stmt).setSQLXML("payload", xml)
                : new NamedQuery(stmt, ParsedSql.parse("INSERT INTO docs VALUES (:payload)")).setObject("payload", xml, Types.SQLXML);
        final IllegalStateException failure = new IllegalStateException("handler");
        insert.onClose(() -> {
            throw failure;
        });
        assertSame(failure, assertThrows(IllegalStateException.class, () -> insert.insert()));
        verify(xml, never()).free();
        JdbcUtil.releaseUndeliveredHandle(xml, failure);
        verify(xml).free();
    }

    @Test
    void batchKeyFailureProtectsTheOriginalInputAndReleasesOtherKeys() throws SQLException {
        final Blob input = mock(Blob.class);
        final Blob owned = mock(Blob.class);
        when(keys.next()).thenReturn(true, true, false);
        when(keys.getBlob(1)).thenReturn(input, owned);
        final SQLException failure = new SQLException("cursor close");
        doThrow(failure).when(keys).close();
        query.setBlob(1, input).addBatch();
        query.setBlob(1, mock(Blob.class)).addBatch();

        assertSame(failure, assertThrows(SQLException.class, () -> query.batchInsert(Jdbc.Columns.ColumnOne.GET_BLOB)));
        verify(input, never()).free();
        verify(owned).free();
    }

    public static final class WithKey {
        @Id
        private Blob id;

        public Blob getId() {
            return id;
        }

        public void setId(final Blob id) {
            this.id = id;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void daoKeyReaderReleasesUndeliveredBlobKeys(final boolean batch) throws SQLException {
        final var mapper = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, WithKey.class, NamingPolicy.SNAKE_CASE, Blob.class)._1;
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(keys.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("id");
        final Blob key = mock(Blob.class);
        when(keys.getBlob(1)).thenReturn(key);
        final SQLException failure = new SQLException("cursor close");
        doThrow(failure).when(keys).close();

        assertSame(failure, assertThrows(SQLException.class, () -> {
            if (batch) {
                query.batchInsert(mapper);
            } else {
                query.insert(mapper);
            }
        }));
        verify(key).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void defaultExtractorReleasesTheKeyIfCursorCloseFails(final boolean batch) throws SQLException {
        final Array array = mock(Array.class);
        final SQLException failure = new SQLException("cursor close");
        final SQLException cleanup = new SQLException("free");
        when(keys.getObject(1)).thenReturn(array);
        doThrow(failure).when(keys).close();
        doThrow(cleanup).when(array).free();

        assertSame(failure, assertThrows(SQLException.class, () -> {
            if (batch) {
                query.batchInsert();
            } else {
                query.insert();
            }
        }));
        assertSame(cleanup, failure.getSuppressed()[0]);
        verify(array).free();
        verify(statement).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void lateAdvanceFailureReleasesARepeatedKeyOnlyOnce(final boolean batch) throws SQLException {
        final Blob key = mock(Blob.class);
        final SQLException failure = new SQLException("advance");
        when(keys.next()).thenReturn(true, true).thenThrow(failure);
        when(keys.getBlob(1)).thenReturn(key);

        assertSame(failure, assertThrows(SQLException.class, () -> {
            if (batch) {
                query.batchUpdateAndReturnGeneratedKeys(Jdbc.Columns.ColumnOne.GET_BLOB);
            } else {
                query.updateAndReturnGeneratedKeys(Jdbc.Columns.ColumnOne.GET_BLOB);
            }
        }));
        verify(key).free();
        verify(keys, never()).getMetaData();
        verify(keys).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "insert", "batchInsert", "update", "batchUpdate" })
    void failedQueryCloseReleasesOnlyOwnedColumnsOfCompositeKeys(final String operation) throws SQLException {
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(keys.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);
        when(metadata.getColumnLabel(1)).thenReturn("payload");
        when(metadata.getColumnLabel(2)).thenReturn("loan");
        final Blob owned = mock(Blob.class);
        final Blob loan = mock(Blob.class);
        when(keys.getBlob(1)).thenReturn(owned);
        final var mapper = Jdbc.BiRowMapper.builder().get("payload", Jdbc.ColumnGetter.GET_BLOB).get("loan", (rs, i) -> loan).to(Object[].class);
        final IllegalStateException failure = new IllegalStateException("handler");
        query.onClose(() -> {
            throw failure;
        });

        assertSame(failure, assertThrows(IllegalStateException.class, () -> {
            switch (operation) {
                case "insert" -> query.insert(mapper);
                case "batchInsert" -> query.batchInsert(mapper);
                case "update" -> query.updateAndReturnGeneratedKeys(mapper);
                case "batchUpdate" -> query.batchUpdateAndReturnGeneratedKeys(mapper);
                default -> throw new AssertionError(operation);
            }
        }));
        verify(owned).free();
        verify(loan, never()).free();
        verify(keys).close();
    }

    @Test
    void customExtractorRetainsItsHandleWhenTheCursorFails() throws SQLException {
        final Blob loan = mock(Blob.class);
        final SQLException failure = new SQLException("advance");
        when(keys.next()).thenReturn(true).thenThrow(failure);
        assertSame(failure, assertThrows(SQLException.class, () -> query.batchInsert(rs -> loan)));
        verify(loan, never()).free();
    }

    @Test
    void deliveredHandlesBelongToTheCaller() throws SQLException {
        final Blob key = mock(Blob.class);
        when(keys.getBlob(1)).thenReturn(key);
        final var result = query.updateAndReturnGeneratedKeys(Jdbc.Columns.ColumnOne.GET_BLOB);
        assertEquals(1, result._2.size());
        assertSame(key, result._2.get(0));
        verify(key, never()).free();
    }
}
