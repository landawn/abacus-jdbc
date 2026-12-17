package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

/**
 * {@code RowMapper.toArray/toList/toCollection(ColumnGetter)} own the values of a row until they return it, like their
 * {@code BiRowMapper} twins: a row they cannot complete frees the JDBC handles already read for it.
 */
class JdbcRowMapperGetterForAllHandleReleaseTest extends TestBase {

    private static ResultSet resultSet(final int columnCount) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metaData = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metaData);
        when(metaData.getColumnCount()).thenReturn(columnCount);
        return rs;
    }

    @ParameterizedTest
    @ValueSource(strings = { "toArray", "toList", "toCollection" })
    void aRowThatCannotBeCompletedFreesItsHandles(final String factory) throws SQLException {
        final ResultSet rs = resultSet(3);
        final java.sql.Array array = mock(java.sql.Array.class);
        final SQLXML xml = mock(SQLXML.class);
        final SQLException failure = new SQLException("third column");
        when(rs.getObject(1)).thenReturn(array);
        when(rs.getObject(2)).thenReturn(xml);
        when(rs.getObject(3)).thenThrow(failure);

        final Jdbc.ColumnGetter<Object> getter = Jdbc.ColumnGetter.GET_OBJECT;
        final Jdbc.RowMapper<?> mapper = switch (factory) {
            case "toArray" -> Jdbc.RowMapper.toArray(getter);
            case "toList" -> Jdbc.RowMapper.toList(getter);
            case "toCollection" -> Jdbc.RowMapper.toCollection(getter, ArrayList::new);
            default -> throw new AssertionError(factory);
        };

        assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs)));
        verify(array).free();
        verify(xml).free();
    }

    @Test
    void aPrePopulatedCollectionKeepsItsValuesWithTheSupplier() throws SQLException {
        final ResultSet rs = resultSet(2);
        final java.sql.Array borrowed = mock(java.sql.Array.class);
        final java.sql.Array added = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("second column");
        when(rs.getObject(1)).thenReturn(added);
        when(rs.getObject(2)).thenThrow(failure);

        final Jdbc.RowMapper<List<Object>> mapper = Jdbc.RowMapper.toCollection(Jdbc.ColumnGetter.GET_OBJECT, size -> {
            final List<Object> list = new ArrayList<>();
            list.add(borrowed);
            return list;
        });

        assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs)));
        verify(borrowed, never()).free();
        verify(added, never()).free();
    }

    @Test
    void completedRowsKeepTheirHandles() throws SQLException {
        final ResultSet rs = resultSet(1);
        final java.sql.Array array = mock(java.sql.Array.class);
        when(rs.getObject(1)).thenReturn(array);

        Jdbc.RowMapper.toArray(Jdbc.ColumnGetter.GET_OBJECT).apply(rs);

        verify(array, never()).free();
    }
}
