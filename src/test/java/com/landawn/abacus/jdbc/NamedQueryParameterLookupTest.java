package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.util.Beans;

@Tag("2025")
class NamedQueryParameterLookupTest {
    private record Item(int id) {
    }

    @Test
    void failedBeanDiscoveryClosesTheStatementBeforeReadingSelectedProperties() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(statement, ParsedSql.parse("SELECT :id"));
        final IllegalArgumentException failure = new IllegalArgumentException("invalid bean");

        try (var beans = mockStatic(Beans.class)) {
            beans.when(() -> Beans.isBeanClass(Item.class)).thenThrow(failure);
            assertSame(failure, assertThrows(IllegalArgumentException.class, () -> query.setParameters(new Item(3), List.of("id"))));
        }

        verify(statement).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void failedBeanDiscoveryClosesTheCallableStatement(final boolean selectedProperties) throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        final CallableQuery query = new CallableQuery(statement);
        final IllegalArgumentException failure = new IllegalArgumentException("invalid bean");

        try (var beans = mockStatic(Beans.class)) {
            beans.when(() -> Beans.isBeanClass(Item.class)).thenThrow(failure);
            assertSame(failure, assertThrows(IllegalArgumentException.class, () -> {
                if (selectedProperties) {
                    query.setParameters(new Item(3), List.of("id"));
                } else {
                    query.setParameters(new Item(3));
                }
            }));
        }

        verify(statement).close();
    }

    @Test
    void bulkBindingPreservesTheNamedSetterWhenAllNamesAreDistinct() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        try (NamedQuery query = new NamedQuery(statement, ParsedSql.parse("SELECT :a, :b, :c, :d, :e"))) {
            query.setInt("c", 3).setParameters(Map.of("a", 1, "b", 2, "d", 4, "e", 5));
        }

        for (int index = 1; index <= 5; index++) {
            verify(statement).setInt(index, index);
        }
    }

    @Test
    void bulkBindingAfterNamedSetterUsesFirstPositionOfEachRepeatedName() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final Map<String, Integer> values = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        values.put("X", 1);
        values.put("Y", 2);
        try (NamedQuery query = new NamedQuery(statement, ParsedSql.parse("SELECT :x, :y, :x, :z, :y, :x"))) {
            query.setInt("z", 3).setParameters(values);
        }

        verify(statement).setInt(1, 1);
        verify(statement).setInt(2, 2);
        verify(statement).setInt(3, 1);
        verify(statement).setInt(4, 3);
        verify(statement).setInt(5, 2);
        verify(statement).setInt(6, 1);
    }
}
