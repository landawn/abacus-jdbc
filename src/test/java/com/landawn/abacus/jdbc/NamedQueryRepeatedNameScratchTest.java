package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Holder;

/**
 * {@code setParameters(Map)} and {@code setParameters(EntityId)} with a repeated parameter name reuse their per-name scratch
 * arrays across calls (every {@code Map} row of {@code addBatchParameters}) instead of allocating them per call, without
 * carrying a value or presence flag from one call into the next, and stay correct for a reentrant call.
 */
class NamedQueryRepeatedNameScratchTest extends TestBase {

    private static final String SQL = "SELECT * FROM t WHERE a = :a OR b = :b OR c = :a";

    private PreparedStatement stmt;

    public record HeldValue(Holder<String> a, String b) {
    }

    @Test
    void addBatchParameters_beanHolderChangesDuringBinding_capturesItsValueOncePerRow() throws SQLException {
        final Holder<String> holder = Holder.of("first");
        final HeldValue bean = new HeldValue(holder, "title");
        doAnswer(call -> {
            holder.setValue("next");
            return null;
        }).when(stmt).setString(1, "first");

        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(SQL))) {
            query.addBatchParameters(List.of(bean, bean));
        }

        verify(stmt).setString(1, "first");
        verify(stmt).setString(3, "first");
        verify(stmt).setString(1, "next");
        verify(stmt).setString(3, "next");
    }

    @Test
    void distinctNamesBindTheBeanHolderWithoutAllocatingRepeatedNameScratch() throws Exception {
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT :b, :a"))) {
            query.setParameters(new HeldValue(Holder.of("first"), "title"));
            assertNull(field(query, "repeatedNameValues"));
        }

        verify(stmt).setString(1, "title");
        verify(stmt).setString(2, "first");
    }

    @BeforeEach
    void setUp() throws SQLException {
        stmt = mock(PreparedStatement.class);
        when(stmt.getConnection()).thenReturn(mock(Connection.class));
    }

    @Test
    void mapBatchRowsBindTheirOwnValuesAndLeaveAbsentNamesUnbound() throws SQLException {
        final Map<String, Object> row1 = Map.of("a", "x", "b", "y");
        final Map<String, Object> row2 = Map.of("b", "z"); // a absent: must not bind row 1's a again
        final Map<String, Object> row3 = Map.of("a", "w", "b", "v");

        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(SQL))) {
            query.addBatchParameters(List.of(row1, row2, row3));
        }

        verify(stmt, times(2)).setString(eq(1), anyString());
        verify(stmt, times(2)).setString(eq(3), anyString());
        verify(stmt).setString(1, "x");
        verify(stmt).setString(3, "x");
        verify(stmt).setString(1, "w");
        verify(stmt).setString(3, "w");
        verify(stmt).setString(2, "y");
        verify(stmt).setString(2, "z");
        verify(stmt).setString(2, "v");
        verify(stmt, times(3)).addBatch();
    }

    @Test
    void scratchArraysAreReusedAndRetainNoValue() throws Exception {
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(SQL))) {
            query.setParameters(Map.of("a", "x", "b", "y"));
            final Object[] values = (Object[]) field(query, "repeatedNameValues");
            final boolean[] present = (boolean[]) field(query, "repeatedNamePresent");
            assertNotNull(values);
            assertNotNull(present);
            assertNull(values[0], "the scratch array must not retain a bound value");

            query.setParameters(EntityId.of("a", "p", "b", "q"));
            assertSame(values, field(query, "repeatedNameValues"));
            assertSame(present, field(query, "repeatedNamePresent"));

            query.setParameters(Map.of("b", "r"));
            assertSame(values, field(query, "repeatedNameValues"));
        }

        verify(stmt).setString(1, "x");
        verify(stmt).setString(3, "x");
        verify(stmt).setString(1, "p");
        verify(stmt).setString(3, "p");
        verify(stmt).setString(2, "q");
        verify(stmt).setString(2, "r");
        verify(stmt, times(2)).setString(eq(1), anyString());
        verify(stmt, times(2)).setString(eq(3), anyString());
    }

    @Test
    void entityIdWithAbsentRepeatedNameLeavesItUnbound() throws SQLException {
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(SQL))) {
            query.setParameters(EntityId.of("a", "x", "b", "y"));
            query.setParameters(EntityId.of("b", "z"));
        }

        verify(stmt).setString(1, "x");
        verify(stmt).setString(3, "x");
        verify(stmt).setString(2, "z");
        verify(stmt, times(1)).setString(eq(1), anyString());
        verify(stmt, times(1)).setString(eq(3), anyString());
    }

    // A custom Map binding through the same query while the outer call runs: the outer call keeps its own slots.
    @Test
    void reentrantCallDoesNotOverwriteTheOuterCallsValues() throws SQLException {
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(SQL))) {
            final Map<String, Object> outer = new LinkedHashMap<>() {
                private boolean reentered;

                @Override
                public Object get(final Object key) {
                    if (!reentered && "b".equals(key)) {
                        reentered = true;

                        try {
                            query.setParameters(new HashMap<>(Map.of("a", "inner", "b", "innerB")));
                        } catch (final SQLException e) {
                            throw new IllegalStateException(e);
                        }
                    }

                    return super.get(key);
                }
            };
            outer.put("a", "outer");
            outer.put("b", "outerB");

            query.setParameters(outer);
        }

        verify(stmt).setString(1, "inner");
        verify(stmt).setString(3, "inner");
        verify(stmt).setString(1, "outer");
        // Read from the outer call's slot after the reentrant call returned.
        verify(stmt).setString(3, "outer");
        verify(stmt, never()).setNull(eq(3), org.mockito.ArgumentMatchers.anyInt());
    }

    // Without a repeated name no scratch array is allocated.
    @Test
    void noScratchWithoutRepeatedName() throws Exception {
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE a = :a AND b = :b"))) {
            query.setParameters(Map.of("a", "x", "b", "y"));
            assertNull(field(query, "repeatedNameValues"));
            assertNull(field(query, "repeatedNamePresent"));
        }

        verify(stmt).setString(1, "x");
        verify(stmt).setString(2, "y");
    }

    private static Object field(final Object target, final String name) throws Exception {
        final Field field = NamedQuery.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
