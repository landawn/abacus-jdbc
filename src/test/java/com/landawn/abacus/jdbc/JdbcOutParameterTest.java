package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

class JdbcOutParameterTest extends JdbcTestSupport {

    @Test
    public void testOutParamOf() {
        Jdbc.OutParam param = Jdbc.OutParam.of(1, Types.VARCHAR);

        assertEquals(1, param.parameterIndex());
        assertEquals(Types.VARCHAR, param.sqlType());
    }

    // Regression: OutParam.of(0, sqlType) used to be silently accepted. Downstream
    // JdbcUtil.getOutParameters then took the name-based fallback with a null name, producing
    // an opaque driver error. The fix rejects index <= 0 with a clear IllegalArgumentException.
    @Tag("2025")
    @Test
    public void testOutParamOf_ZeroIndex_ThrowsIAE() {
        assertThrows(IllegalArgumentException.class, () -> Jdbc.OutParam.of(0, java.sql.Types.INTEGER));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.OutParam.of(-1, java.sql.Types.INTEGER));

        // Sanity: positive index still works.
        Jdbc.OutParam p = assertDoesNotThrow(() -> Jdbc.OutParam.of(1, java.sql.Types.INTEGER));
        assertEquals(1, p.parameterIndex());
        assertEquals(java.sql.Types.INTEGER, p.sqlType());
    }

    // A descriptor from a factory and the one CallableQuery records for the same registration are the same registration:
    // result.getOutParams() can be compared with, or searched for, OutParam.of(...).
    @Test
    public void of_indexOrName_equalsDescriptorRecordedByCallableQuery() throws SQLException {
        when(mockCallableStatement.execute()).thenReturn(false);
        when(mockCallableStatement.getUpdateCount()).thenReturn(-1);

        try (CallableQuery indexed = new CallableQuery(mockCallableStatement).closeAfterExecution(false)) {
            final Jdbc.OutParamResult result = indexed.registerOutParameter(2, Types.INTEGER).executeAndGetOutParameters();

            assertEquals(List.of(Jdbc.OutParam.of(2, Types.INTEGER)), result.getOutParams());
        }

        try (CallableQuery named = new CallableQuery(mockCallableStatement).closeAfterExecution(false)) {
            final Jdbc.OutParamResult result = named.registerOutParameter("status", Types.VARCHAR).executeAndGetOutParameters();

            assertEquals(List.of(Jdbc.OutParam.of("status", Types.VARCHAR)), result.getOutParams());
        }

        // A scale or a type name is part of the registration, so those descriptors stay different.
        assertNotEquals(new Jdbc.OutParam(2, null, Types.INTEGER, null, 0), Jdbc.OutParam.of(2, Types.INTEGER));
        assertEquals(new Jdbc.OutParam(2, null, Types.INTEGER, null, -1), Jdbc.OutParam.of(2, Types.INTEGER));
        assertEquals(new Jdbc.OutParam(-1, "status", Types.VARCHAR, null, -1), Jdbc.OutParam.of("status", Types.VARCHAR));
    }

    @Test
    public void testOutParamConstructors() {
        Jdbc.OutParam param2 = new Jdbc.OutParam(2, "name", Types.VARCHAR, "VARCHAR", 0);
        assertEquals(2, param2.parameterIndex());
        assertEquals("name", param2.parameterName());
        assertEquals(Types.VARCHAR, param2.sqlType());
    }

    // OutParamResult Tests
    @Test
    public void testOutParamResult() {
        List<Jdbc.OutParam> outParams = Arrays.asList(new Jdbc.OutParam(1, "result", Types.INTEGER, null, 0),
                new Jdbc.OutParam(2, "message", Types.VARCHAR, null, 0));

        Map<Object, Object> values = new HashMap<>();
        values.put(1, 100);
        values.put("message", "Success");

        Jdbc.OutParamResult result = new Jdbc.OutParamResult(outParams, values);

        assertEquals(100, (Integer) result.getOutParamValue(1));
        assertEquals("Success", result.getOutParamValue("message"));
        assertEquals(outParams, result.getOutParams());
        assertEquals(values, result.getOutParamValues());
    }

    @Test
    public void testOutParamResultSnapshotsMutableInputs() {
        final Jdbc.OutParam originalParam = new Jdbc.OutParam(1, "result", Types.INTEGER, null, 0);
        final List<Jdbc.OutParam> outParams = new ArrayList<>();
        outParams.add(originalParam);
        final Map<Object, Object> values = new HashMap<>();
        values.put(1, 100);

        final Jdbc.OutParamResult result = new Jdbc.OutParamResult(outParams, values);

        assertEquals(1, result.getOutParams().size());
        assertEquals(100, (Integer) result.getOutParamValue(1));
    }

    @Test
    public void testOutParamResultReturnsStableUnmodifiableViews() {
        final List<Jdbc.OutParam> sourceList = new ArrayList<>();
        sourceList.add(Jdbc.OutParam.of(1, Types.INTEGER));
        final Map<Object, Object> sourceMap = new LinkedHashMap<>();
        sourceMap.put(1, 99);

        final Jdbc.OutParamResult result = new Jdbc.OutParamResult(sourceList, sourceMap);
        sourceList.clear();
        sourceMap.clear();

        assertSame(result.getOutParams(), result.getOutParams());
        assertSame(result.getOutParamValues(), result.getOutParamValues());
        assertEquals(1, result.getOutParams().size());
        assertEquals(99, result.<Integer> getOutParamValue(1));
        assertThrows(UnsupportedOperationException.class, () -> result.getOutParams().clear());
        assertThrows(UnsupportedOperationException.class, () -> result.getOutParamValues().clear());
    }
}
