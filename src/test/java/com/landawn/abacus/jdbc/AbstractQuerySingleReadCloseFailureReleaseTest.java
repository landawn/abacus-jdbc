package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Blob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.Jdbc.Columns.ColumnOne;
import com.landawn.abacus.type.Type;

/**
 * A single-value read whose result-set close fails (a streaming drain, for example) knows the failure before the query
 * closes. The query frees the handle it cannot deliver before it closes its statement, and so before a DataSource query
 * returns its connection, as it already did for a read failure.
 */
class AbstractQuerySingleReadCloseFailureReleaseTest extends TestBase {

    private PreparedStatement statement;
    private ResultSet rows;
    private Blob blob;
    private SQLException drain;

    @BeforeEach
    void prepare() throws SQLException {
        statement = mock(PreparedStatement.class);
        rows = mock(ResultSet.class);
        blob = mock(Blob.class);
        drain = new SQLException("drain");
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getBlob(1)).thenReturn(blob);
        when(rows.getObject(1)).thenReturn(blob);
        doThrow(drain).when(rows).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "singleValue", "singleNonNull", "uniqueValue", "uniqueNonNull", "findFirst", "findOnlyOne" })
    void ownedHandleIsFreedBeforeTheStatementCloses(final String mode) throws SQLException {
        final PreparedQuery query = new PreparedQuery(statement);

        assertSame(drain, assertThrows(SQLException.class, () -> {
            switch (mode) {
                case "singleValue" -> query.queryForSingleValue(Blob.class);
                case "singleNonNull" -> query.queryForSingleNonNull(Blob.class);
                case "uniqueValue" -> query.queryForUniqueValue(Blob.class);
                case "uniqueNonNull" -> query.queryForUniqueNonNull(Blob.class);
                case "findFirst" -> query.findFirst(ColumnOne.GET_BLOB);
                default -> query.findOnlyOne(ColumnOne.get(Blob.class));
            }
        }));

        final InOrder order = inOrder(rows, blob, statement);
        order.verify(rows).close();
        order.verify(blob).free();
        order.verify(statement).close();
        verify(blob, times(1)).free();
    }

    @Test
    void explicitTypeHandlerKeepsItsHandle() throws SQLException {
        final PreparedQuery query = new PreparedQuery(statement);

        assertSame(drain, assertThrows(SQLException.class, () -> query.queryForSingleValue(Type.of(Blob.class))));

        verify(blob, never()).free();
        verify(statement).close();
    }
}
