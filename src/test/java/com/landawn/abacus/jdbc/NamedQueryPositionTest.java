package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.StringJoiner;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.util.EntityId;

@Tag("base-test")
class NamedQueryPositionTest {

    @ParameterizedTest
    @ValueSource(strings = { "SELECT :v", "SELECT :v, :v" })
    void entityIdProxyBindsEntriesThroughObjectAndBatchOverloads(final String sql) throws SQLException {
        final EntityId id = mock(EntityId.class);
        when(id.containsKey("v")).thenReturn(true);
        when(id.get("v")).thenReturn(11, 22, 33);
        final ParsedSql parsed = ParsedSql.parse(sql);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        try (NamedQuery query = new NamedQuery(stmt, parsed)) {
            query.setParameters((Object) id);
            query.addBatchParameters(List.of(id, id));

            for (int i = 1; i <= parsed.parameterCount(); i++) {
                verify(stmt).setInt(i, 11);
                verify(stmt).setInt(i, 22);
                verify(stmt).setInt(i, 33);
            }
            verify(id, times(3)).get("v");
            verify(stmt, times(2)).addBatch();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 4, 5, 6, 257 })
    void interleavedNamesBindInSqlOrderAcrossLookupStrategies(final int count) throws SQLException {
        final StringJoiner placeholders = new StringJoiner(", ", "SELECT ", "");
        for (int i = 0; i < count; i++) {
            // Aa and BB are distinct names with identical String hash codes.
            placeholders.add(i % 2 == 0 ? ":Aa" : ":BB");
        }

        final PreparedStatement stmt = mock(PreparedStatement.class);
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(placeholders.toString()))) {
            query.setInt("Aa", 42);
            if (count > 1) {
                query.setString("BB", "value");
            }
            query.setInt("Aa", 43);

            final InOrder order = inOrder(stmt);
            for (int index = 1; index <= count; index += 2) {
                order.verify(stmt).setInt(index, 42);
            }
            for (int index = 2; index <= count; index += 2) {
                order.verify(stmt).setString(index, "value");
            }
            for (int index = 1; index <= count; index += 2) {
                order.verify(stmt).setInt(index, 43);
            }
            order.verifyNoMoreInteractions();
        }
    }

    public record Values(String name, String city) {
    }

    @Test
    void selectedPropertiesVisitEveryPositionAndLeaveUnselectedNamesAlone() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT :name, :city, :name, :other, :name, :city"))) {
            query.setParameters(new Values("Ada", "London"), List.of("city", "name"));
            final InOrder order = inOrder(stmt);
            order.verify(stmt).setString(2, "London");
            order.verify(stmt).setString(6, "London");
            order.verify(stmt).setString(1, "Ada");
            order.verify(stmt).setString(3, "Ada");
            order.verify(stmt).setString(5, "Ada");
            order.verifyNoMoreInteractions();
        }
    }

    @Test
    void allNamesAreValidatedBeforeBindingWithDistinctPositions() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT :name, :a, :b, :c, :d"));
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> query.setParameters(new Values("Ada", "London"), List.of("name", "city")));
        assertEquals("Named parameter not found: city. Available named parameters: [name, a, b, c, d]. SQL: SELECT :name, :a, :b, :c, :d",
                failure.getMessage());
        verify(stmt, never()).setString(1, "Ada");
        verify(stmt).close();
    }
}
