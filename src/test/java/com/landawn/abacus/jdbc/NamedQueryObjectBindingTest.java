package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.net.MalformedURLException;
import java.net.URL;
import java.sql.Array;
import java.sql.JDBCType;
import java.sql.PreparedStatement;
import java.sql.Ref;
import java.sql.RowId;
import java.sql.SQLException;
import java.sql.SQLType;
import java.sql.SQLXML;
import java.sql.Types;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.type.TypeFactory;
import com.landawn.abacus.util.EntityId;

class NamedQueryObjectBindingTest extends NamedQueryBindingTestSupport {

    @Test
    void testSetURL() throws SQLException, MalformedURLException {
        String paramName = "param1";
        URL value = new URL("http://example.com");

        NamedQuery result = namedQuery.setURL(paramName, value);

        verify(mockPreparedStatement).setURL(1, value);
        assertSame(namedQuery, result);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setURL_matchesNamedParameterPositions(final ParameterLayout layout) throws SQLException, MalformedURLException {
        final URL url = new URL("http://example.com");
        assertNamedBinding(layout, (query, parameter) -> query.setURL(parameter, url), (statement, index) -> statement.setURL(index, url));
    }

    @Test
    void testSetSQLXML() throws SQLException {
        String paramName = "param1";
        java.sql.SQLXML value = mock(java.sql.SQLXML.class);

        NamedQuery result = namedQuery.setSQLXML(paramName, value);

        verify(mockPreparedStatement).setSQLXML(1, value);
        assertSame(namedQuery, result);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setSQLXML_matchesNamedParameterPositions(final ParameterLayout layout) throws SQLException {
        final SQLXML xml = mock(SQLXML.class);
        assertNamedBinding(layout, (query, parameter) -> query.setSQLXML(parameter, xml), (statement, index) -> statement.setSQLXML(index, xml));
    }

    @Test
    void testSetRowId() throws SQLException {
        String paramName = "param1";
        java.sql.RowId value = mock(java.sql.RowId.class);

        NamedQuery result = namedQuery.setRowId(paramName, value);

        verify(mockPreparedStatement).setRowId(1, value);
        assertSame(namedQuery, result);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setRowId_matchesNamedParameterPositions(final ParameterLayout layout) throws SQLException {
        final RowId rowId = mock(RowId.class);
        assertNamedBinding(layout, (query, parameter) -> query.setRowId(parameter, rowId), (statement, index) -> statement.setRowId(index, rowId));
    }

    @Test
    void testSetRef() throws SQLException {
        String paramName = "param1";
        java.sql.Ref value = mock(java.sql.Ref.class);

        NamedQuery result = namedQuery.setRef(paramName, value);

        verify(mockPreparedStatement).setRef(1, value);
        assertSame(namedQuery, result);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setRef_matchesNamedParameterPositions(final ParameterLayout layout) throws SQLException {
        final Ref ref = mock(Ref.class);
        assertNamedBinding(layout, (query, parameter) -> query.setRef(parameter, ref), (statement, index) -> statement.setRef(index, ref));
    }

    @Test
    void testSetArray() throws SQLException {
        String paramName = "param1";
        java.sql.Array value = mock(java.sql.Array.class);

        NamedQuery result = namedQuery.setArray(paramName, value);

        verify(mockPreparedStatement).setArray(1, value);
        assertSame(namedQuery, result);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setArray_matchesNamedParameterPositions(final ParameterLayout layout) throws SQLException {
        final Array arr = mock(Array.class);
        assertNamedBinding(layout, (query, parameter) -> query.setArray(parameter, arr), (statement, index) -> statement.setArray(index, arr));
    }

    @Test
    void testSetObject() throws SQLException {
        String paramName = "param1";
        Object value = "test object";

        NamedQuery result = namedQuery.setObject(paramName, value);

        verify(mockPreparedStatement).setString(1, "test object");
        assertSame(namedQuery, result);
    }

    @Test
    void testSetObjectWithSqlType() throws SQLException {
        String paramName = "param1";
        Object value = "test";
        int sqlType = Types.VARCHAR;

        NamedQuery result = namedQuery.setObject(paramName, value, sqlType);

        verify(mockPreparedStatement).setObject(1, value, sqlType);
        assertSame(namedQuery, result);
    }

    @Test
    void testSetObjectWithSqlTypeAndScale() throws SQLException {
        String paramName = "param1";
        Object value = new BigDecimal("123.45");
        int sqlType = Types.DECIMAL;
        int scale = 2;

        NamedQuery result = namedQuery.setObject(paramName, value, sqlType, scale);

        verify(mockPreparedStatement).setObject(1, value, sqlType, scale);
        assertSame(namedQuery, result);
    }

    @Test
    void testSetObjectWithSQLType() throws SQLException {
        String paramName = "param1";
        Object value = "test";
        SQLType sqlType = mock(SQLType.class);

        NamedQuery result = namedQuery.setObject(paramName, value, sqlType);

        verify(mockPreparedStatement).setObject(1, value, sqlType);
        assertSame(namedQuery, result);
    }

    @Test
    void testSetObjectWithSQLTypeAndScale() throws SQLException {
        String paramName = "param1";
        Object value = new BigDecimal("123.45");
        SQLType sqlType = mock(SQLType.class);
        int scale = 2;

        NamedQuery result = namedQuery.setObject(paramName, value, sqlType, scale);

        verify(mockPreparedStatement).setObject(1, value, sqlType, scale);
        assertSame(namedQuery, result);
    }

    @Test
    void testSetObjectWithType() throws SQLException {
        String paramName = "param1";
        String value = "test";
        Type<String> type = TypeFactory.getType(String.class);

        NamedQuery result = namedQuery.setObject(paramName, value, type);

        // Type would handle the actual setting
        assertSame(namedQuery, result);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setObject_matchesNamedParameterPositions(final ParameterLayout layout) throws SQLException {
        assertNamedBinding(layout, (query, parameter) -> query.setObject(parameter, (Object) null),
                (statement, index) -> statement.setObject(index, (Object) null));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setObjectWithSqlType_matchesNamedParameterPositions(final ParameterLayout layout) throws SQLException {
        assertNamedBinding(layout, (query, parameter) -> query.setObject(parameter, "val", Types.VARCHAR),
                (statement, index) -> statement.setObject(index, "val", Types.VARCHAR));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setObjectWithSqlTypeScale_matchesNamedParameterPositions(final ParameterLayout layout) throws SQLException {
        assertNamedBinding(layout, (query, parameter) -> query.setObject(parameter, "9.99", Types.DECIMAL, 2),
                (statement, index) -> statement.setObject(index, "9.99", Types.DECIMAL, 2));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setObjectWithJDBCType_matchesNamedParameterPositions(final ParameterLayout layout) throws SQLException {
        assertNamedBinding(layout, (query, parameter) -> query.setObject(parameter, "val", JDBCType.VARCHAR),
                (statement, index) -> statement.setObject(index, "val", JDBCType.VARCHAR));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setObjectWithJDBCTypeScale_matchesNamedParameterPositions(final ParameterLayout layout) throws SQLException {
        assertNamedBinding(layout, (query, parameter) -> query.setObject(parameter, "9.99", JDBCType.DECIMAL, 2),
                (statement, index) -> statement.setObject(index, "9.99", JDBCType.DECIMAL, 2));
    }

    @Test
    void setObject_negativeScaleOrLength_namesScaleOrLengthAndClosesQuery() throws SQLException {
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :p, :p"));
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> nq.setObject("p", new ByteArrayInputStream(new byte[] { 1 }), Types.BINARY, -1));
            assertTrue(ex.getMessage().contains("scaleOrLength"), "Unexpected message: " + ex.getMessage());
            assertTrue(nq.isClosed);
            verify(ps).close();
        }
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :p, :p"));
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> nq.setObject("p", new StringReader("abc"), JDBCType.CLOB, -5));
            assertTrue(ex.getMessage().contains("scaleOrLength"), "Unexpected message: " + ex.getMessage());
            assertTrue(nq.isClosed);
            verify(ps).close();
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setObjectWithType_matchesNamedParameterPositions(final ParameterLayout layout) throws SQLException {
        final Type<String> type = TypeFactory.getType(String.class);
        assertNamedBinding(layout, (query, parameter) -> query.setObject(parameter, "hello", type), (statement, index) -> statement.setString(index, "hello"));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setObject_binaryStream_replaysPayloadForEachPosition(final ParameterLayout layout) throws Exception {
        assertStreamBinding(layout, (query, name, stream) -> query.setObject(name, stream, Types.VARBINARY),
                (statement, index, stream) -> statement.setObject(index, stream, eq(Types.VARBINARY)));
        assertStreamBinding(layout, (query, name, stream) -> query.setObject(name, stream, JDBCType.VARBINARY, PAYLOAD.length()),
                (statement, index, stream) -> statement.setObject(index, stream, eq(JDBCType.VARBINARY), eq(PAYLOAD.length())));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ParameterLayout.class)
    void setObject_characterStream_replaysTextForEachPosition(final ParameterLayout layout) throws Exception {
        assertReaderBinding(layout, (query, name, reader) -> query.setObject(name, reader, JDBCType.CLOB),
                (statement, index, reader) -> statement.setObject(index, reader, eq(JDBCType.CLOB)));
        assertReaderBinding(layout, (query, name, reader) -> query.setObject(name, reader, Types.CLOB, READER_PAYLOAD.length()),
                (statement, index, reader) -> statement.setObject(index, reader, eq(Types.CLOB), eq(READER_PAYLOAD.length())));
    }

    @Test
    void testSetObjectNull() throws SQLException {
        String paramName = "param1";
        Object value = null;

        NamedQuery result = namedQuery.setObject(paramName, value);

        verify(mockPreparedStatement).setObject(1, null);
        assertSame(namedQuery, result);
    }

    @Test
    void nullObject_isBoundToEveryOccurrence() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);

        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT 1 FROM t WHERE a = :a OR b = :b OR c = :a"))) {
            query.setObject("a", null);
            verify(stmt).setObject(1, null);
            verify(stmt).setObject(3, null);
            verify(stmt, never()).setObject(2, null);

            query.setObject("a", null, Types.VARCHAR).setObject("b", null, Types.DECIMAL, 2);
            verify(stmt).setNull(1, Types.VARCHAR);
            verify(stmt).setNull(3, Types.VARCHAR);
            verify(stmt).setNull(2, Types.DECIMAL);
        }
    }

    @Test
    void setObject_nullWithSqlType_routesDirectlyToSetNull() throws SQLException {
        // Single placeholders (including negative scale with null)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :a, :b"))) {
                nq.setObject("a", null, Types.VARCHAR).setObject("b", null, Types.DECIMAL, -1);
            }

            verify(ps).setNull(1, Types.VARCHAR);
            verify(ps).setNull(2, Types.DECIMAL);
            verify(ps, never()).setObject(anyInt(), any(), anyInt());
            verify(ps, never()).setObject(anyInt(), any(), anyInt(), anyInt());
        }

        // Repeated placeholders (including negative scale with null)
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :a, :a, :b, :b"))) {
                nq.setObject("a", null, Types.INTEGER).setObject("b", null, Types.BINARY, -5);
            }

            verify(ps).setNull(1, Types.INTEGER);
            verify(ps).setNull(2, Types.INTEGER);
            verify(ps).setNull(3, Types.BINARY);
            verify(ps).setNull(4, Types.BINARY);
            verify(ps, never()).setObject(anyInt(), any(), anyInt());
            verify(ps, never()).setObject(anyInt(), any(), anyInt(), anyInt());
        }
    }

    // ============================================================================
    // Map and EntityId containsKey-based binding
    // ============================================================================

    @Test
    void setParametersFromMapIgnoresKeysThatAreNotParameters() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE x = :a AND y = :b"));

        final Map<String, Object> params = new HashMap<>();
        params.put("a", "alpha");
        params.put("unknownKey", "ignored");

        query.setParameters(params);

        verify(stmt).setString(1, "alpha");
        verifyNoMoreInteractions(stmt);
        assertFalse(query.isClosed);
    }

    @Test
    void defaultingMapLeavesAbsentNameUntouched() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("select * from t where a = :a and b = :b"));

        query.setParameters(Map.of("a", 1, "b", 2));

        final DefaultingMap partial = new DefaultingMap();
        partial.put("a", 10);
        query.setParameters(partial);

        verify(stmt).setInt(1, 1);
        verify(stmt).setInt(1, 10);
        verify(stmt).setInt(2, 2);
        // The absent "b" keeps its earlier binding instead of being overwritten with the map's default.
        verify(stmt, never()).setString(anyInt(), anyString());
    }

    @Test
    void defaultingMapLeavesAbsentRepeatedNameUntouched() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("select * from t where a = :id or b = :id or c = :c"));

        final DefaultingMap partial = new DefaultingMap();
        partial.put("c", 3);
        query.setParameters(partial);

        verify(stmt).setInt(3, 3);
        verify(stmt, never()).setString(anyInt(), anyString());
    }

    @Test
    void entityIdWithRepeatedPlaceholderAbsentKeyLeavesBothUnbound() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("select * from t where a = :id or b = :id"));
        final EntityId entityId = mock(EntityId.class);
        when(entityId.containsKey("id")).thenReturn(false);
        when(entityId.get("id")).thenReturn("default");

        query.setParameters(entityId);

        verify(entityId, never()).get("id");
        verifyNoInteractions(stmt);
    }

    @Test
    void entityIdWithRepeatedPlaceholderPresentKeyBindsBothWithSingleRead() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("select * from t where a = :id or b = :id"));
        final EntityId entityId = mock(EntityId.class);
        when(entityId.containsKey("id")).thenReturn(true);
        when(entityId.get("id")).thenReturn(7);

        query.setParameters(entityId);

        verify(entityId, times(1)).containsKey("id");
        verify(entityId, times(1)).get("id");
        verify(stmt).setInt(1, 7);
        verify(stmt).setInt(2, 7);
    }

    @Test
    void mapWithRepeatedPlaceholderReadsEachDistinctNameOnce() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("select * from t where a = :id or b = :id"));
        @SuppressWarnings("unchecked")
        final Map<String, Object> parameters = mock(Map.class);
        when(parameters.containsKey("id")).thenReturn(true);
        when(parameters.get("id")).thenReturn(5);

        query.setParameters(parameters);

        verify(parameters, times(1)).containsKey("id");
        verify(parameters, times(1)).get("id");
        verify(stmt).setInt(1, 5);
        verify(stmt).setInt(2, 5);
    }

    // ============================================================================
    // Selective bean binding validation
    // ============================================================================

    @Test
    void selectiveBeanBindingRejectsListedNameThatIsNotASqlParameter() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE x = :name"));

        final SimpleNameBean bean = new SimpleNameBean();
        bean.setName("n");

        assertThrows(IllegalArgumentException.class, () -> query.setParameters(bean, List.of("age")));
        assertTrue(query.isClosed);
        verify(stmt).close();
    }

    @Test
    void selectiveBeanBindingRejectsNullParameterNameAndClosesQuery() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE x = :name"));

        final SimpleNameBean bean = new SimpleNameBean();
        bean.setName("n");

        assertThrows(IllegalArgumentException.class, () -> query.setParameters(bean, Arrays.asList((String) null)));
        assertTrue(query.isClosed);
        verify(stmt).close();
    }

    @Test
    void selectiveBeanBindingClosesQueryWhenBeanMetadataIsInvalid() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE x = :name"));

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> query.setParameters(new AbstractQueryStreamTest.BlankPaddedColumnBean(), List.of("name")));

        assertTrue(failure.getMessage().contains("whitespace"));
        assertTrue(query.isClosed);
        verify(stmt).close();
    }

    // ============================================================================
    // Mixed bean batch validation and compatibility
    // ============================================================================

    @Test
    void repeatedNestedPath_acceptsSiblingDeclaringTheFirstPropertyOfThePath() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);

        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET a = :address.street, b = :address.street"))) {
            query.addBatchParameters(List.of(at(new Person(), "Main"), at(new Company(), "Oak"), at(new Party(), "Elm")));
        }

        for (final String street : List.of("Main", "Oak", "Elm")) {
            verify(stmt).setString(1, street);
            verify(stmt).setString(2, street);
        }
        verify(stmt, times(3)).addBatch();
    }

    @Test
    void siblingMissingOneProperty_isRejectedBeforeBindingTheNestedPathItHas() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET a = :address.street, b = :nick"));

        final ClassCastException e = assertThrows(ClassCastException.class,
                () -> query.addBatchParameters(List.of(at(new Person(), "Main"), at(new Company(), "Oak"))));

        assertEquals("Cannot cast " + Company.class.getCanonicalName() + " to " + Person.class.getCanonicalName(), e.getMessage());
        verify(stmt, never()).setString(1, "Oak");
        verify(stmt, times(1)).addBatch();
        verify(stmt).close();
    }

    @Test
    void reservedOnlyPlaceholders_rejectRowOfAnotherClass() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET a = :now, b = :sysTime"));

        assertThrows(ClassCastException.class, () -> query.addBatchParameters(List.of(new Person(), new Company())));

        verify(stmt, times(1)).addBatch();
        verify(stmt).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "SELECT 1", "SELECT :now", "SELECT :sysTime", "SELECT :sysDate" })
    void addBatchParameters_zeroAndReservedOnlyPlaceholders_enforceBeanTypeCompatibility(final String sql) throws SQLException {
        // Sibling subclasses (ExtendedRow -> SiblingRow) fail exact-class check when hasBeanProperty == false
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final NamedQuery nq = new NamedQuery(ps, ParsedSql.parse(sql));
            final List<Object> siblingRows = List.of(new ExtendedRow(1, "a"), new SiblingRow(2, "b"));

            assertThrows(ClassCastException.class, () -> nq.addBatchParameters(siblingRows.iterator()));
            assertTrue(nq.isClosed);
            verify(ps).close();
        }

        // Unrelated type rejected on zero-placeholder and reserved-only queries
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final NamedQuery nq = new NamedQuery(ps, ParsedSql.parse(sql));
            final List<Object> mixedRows = List.of(new SimpleRow(1, "a"), "unrelated");

            assertThrows(ClassCastException.class, () -> nq.addBatchParameters(mixedRows.iterator()));
            assertTrue(nq.isClosed);
            verify(ps).close();
        }

        // Compatible subclass row succeeds
        {
            final PreparedStatement ps = mock(PreparedStatement.class);
            final List<Object> compatibleRows = List.of(new SimpleRow(1, "a"), new ExtendedRow(2, "b"));
            try (NamedQuery nq = new NamedQuery(ps, ParsedSql.parse(sql))) {
                nq.addBatchParameters(compatibleRows.iterator());
            }
            verify(ps, times(2)).addBatch();
        }
    }

    @Test
    void recordBatch_rejectsAnArrayRow() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET a = :name"));

        assertThrows(ClassCastException.class, () -> query.addBatchParameters(List.of(new Label("x"), new Object[] { "y" })));

        verify(stmt).setString(1, "x");
        verify(stmt, never()).setString(1, "y");
        verify(stmt).close();
    }

    @Test
    void methodBackedBeanRejectsIncompatibleRowsWithClassCastException() throws SQLException {
        final MethodBackedBean first = new MethodBackedBean();
        first.setName("alice");

        for (final Object badRow : new Object[] { Map.of("name", "bob"), "bob", new UnrelatedBean() }) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET name = :name"));
            assertThrows(ClassCastException.class, () -> query.addBatchParameters(List.of(first, badRow)));
            verify(stmt, times(1)).setString(1, "alice");
            verify(stmt, times(1)).addBatch();
            verify(stmt).close();
        }
    }

    @Test
    void methodBackedNestedPathRejectsIncompatibleRowWithClassCastException() throws SQLException {
        final Address addr = new Address();
        addr.setStreet("Main");
        final MethodBackedNestedBean first = new MethodBackedNestedBean();
        first.setAddress(addr);

        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET street = :address.street"));
        assertThrows(ClassCastException.class, () -> query.addBatchParameters(List.of(first, Map.of("address.street", "Oak"))));
        verify(stmt, times(1)).setString(1, "Main");
        verify(stmt, times(1)).addBatch();
        verify(stmt).close();
    }

    @Test
    void siblingSubclassRejectedBeforeBindingBaseProperty() throws SQLException {
        final SubA subA = new SubA();
        subA.setId(1);
        subA.setSubProp("alpha");
        final SubB subB = new SubB();
        subB.setId(2);
        subB.setOther("beta");

        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("INSERT INTO t (id, sub_prop) VALUES (:id, :subProp)"));
        assertThrows(ClassCastException.class, () -> query.addBatchParameters(List.of(subA, subB)));

        verify(stmt, times(1)).setInt(1, 1);
        verify(stmt, times(1)).setString(2, "alpha");
        verify(stmt, never()).setInt(1, 2);
        verify(stmt).close();
    }

    @Test
    void siblingSubclassAcceptedWhenSqlReadsOnlyBaseProperties() throws SQLException {
        final SubA subA = new SubA();
        subA.setId(1);
        final SubB subB = new SubB();
        subB.setId(2);

        final PreparedStatement stmt = mock(PreparedStatement.class);
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET id = :id"))) {
            query.addBatchParameters(List.of(subA, subB));
        }

        verify(stmt).setInt(1, 1);
        verify(stmt).setInt(1, 2);
        verify(stmt, times(2)).addBatch();
    }

    // ============================================================================
    // Bean parameter plan caching and concurrent close race
    // ============================================================================

    @Test
    void cachedBeanParameterPlanFieldIsVolatile() throws NoSuchFieldException {
        final Field field = NamedQuery.class.getDeclaredField("cachedBeanParameterPlan");
        assertTrue(Modifier.isVolatile(field.getModifiers()), "cachedBeanParameterPlan must be volatile for safe publication");
    }

    @Test
    void beanParameterPlanIsReusedPerClassAndDroppedOnClose() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("INSERT INTO t (id, name) VALUES (:id, :name)"));

        query.setParameters(new PlanBeanA(1, "a1"));
        verify(stmt).setInt(1, 1);
        verify(stmt).setString(2, "a1");
        final Object planA = cachedBeanPlan(query);

        query.setParameters(new PlanBeanA(2, "a2"));
        verify(stmt).setInt(1, 2);
        assertSame(planA, cachedBeanPlan(query));

        query.setParameters(new PlanBeanB("b-1", "b1"));
        verify(stmt).setString(1, "b-1");
        verify(stmt).setString(2, "b1");
        final Object planB = cachedBeanPlan(query);
        assertFalse(planA == planB);

        query.addBatchParameters(Arrays.asList(new PlanBeanA(3, "a3"), new PlanBeanA(4, "a4")).iterator());
        verify(stmt).setInt(1, 3);
        verify(stmt).setInt(1, 4);
        verify(stmt).setString(2, "a4");

        query.addBatchParameters(Arrays.asList(new PlanBeanB("b-2", "b2")).iterator());
        verify(stmt).setString(1, "b-2");

        query.setParameters(new PlanBeanA(5, "a5"));
        verify(stmt).setInt(1, 5);
        verify(stmt).setString(2, "a5");
        final Object planA2 = cachedBeanPlan(query);
        assertSame(planA2, cachedBeanPlan(query));

        query.close();
        assertNull(cachedBeanPlan(query));
        verify(stmt).close();
    }

    @Test
    void beanBoundAfterCloseIsNotCachedOnTheClosedQuery() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("INSERT INTO t (id, name) VALUES (:id, :name)"));

        query.close();

        // The mock statement accepts binding after close, as some drivers do; a closing driver would fail the bind instead.
        query.setParameters(new PlanBeanA(1, "a1"));
        verify(stmt).setInt(1, 1);
        assertNull(cachedBeanPlan(query));

        // A second bind of the same class resolves again rather than finding a cached plan.
        query.setParameters(new PlanBeanA(2, "a2"));
        verify(stmt).setInt(1, 2);
        assertNull(cachedBeanPlan(query));

        // An open query still caches.
        final NamedQuery open = new NamedQuery(mock(PreparedStatement.class), ParsedSql.parse("INSERT INTO t (id, name) VALUES (:id, :name)"));
        open.setParameters(new PlanBeanA(3, "a3"));
        assertTrue(cachedBeanPlan(open) != null);
        open.close();
    }

    @Test
    void planResolvedWhileTheQueryClosesIsNotCached() throws Exception {
        // Warm-up on another query: the bean metadata is loaded before the race, so the binder blocks on nothing but the store.
        try (NamedQuery warmUp = new NamedQuery(mock(PreparedStatement.class), ParsedSql.parse("INSERT INTO t (id, name) VALUES (:id, :name)"))) {
            warmUp.setParameters(new PlanBeanA(0, "a0"));
        }

        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("INSERT INTO t (id, name) VALUES (:id, :name)"));
        final AtomicReference<Throwable> bindFailure = new AtomicReference<>();
        final Thread binder = new Thread(() -> {
            try {
                query.setParameters(new PlanBeanA(1, "a1"));
            } catch (final Throwable e) {
                bindFailure.set(e);
            }
        }, "bean-binder");

        synchronized (query) {
            binder.start();

            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);

            while (binder.getState() != Thread.State.BLOCKED && binder.isAlive() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }

            assertTrue(binder.getState() == Thread.State.BLOCKED, "the store of the resolved plan must wait for the query's lock");

            // Reentrant: close() takes the same lock, sets isClosed and drops the cache before the binder can store.
            query.close();
        }

        binder.join(TimeUnit.SECONDS.toMillis(10));

        assertNull(bindFailure.get());
        assertNull(cachedBeanPlan(query));
        // The mock statement accepts binding after close, as some drivers do.
        verify(stmt).setInt(1, 1);
        verify(stmt).close();
    }

    private static Object cachedBeanPlan(final NamedQuery query) throws Exception {
        final java.lang.reflect.Field field = NamedQuery.class.getDeclaredField("cachedBeanParameterPlan");
        field.setAccessible(true);
        return field.get(query);
    }

    private static <T extends Party> T at(final T party, final String street) {
        final Street address = new Street();
        address.setStreet(street);
        party.setAddress(address);
        return party;
    }

    private static final class DefaultingMap extends HashMap<String, Object> {
        private static final long serialVersionUID = 1L;

        @Override
        public Object get(final Object key) {
            final Object value = super.get(key);
            return value == null && !containsKey(key) ? "default" : value;
        }
    }

    public static class SimpleNameBean {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public static class Street {
        private String street;

        public String getStreet() {
            return street;
        }

        public void setStreet(final String street) {
            this.street = street;
        }
    }

    public static class Party {
        private Street address;

        public Street getAddress() {
            return address;
        }

        public void setAddress(final Street address) {
            this.address = address;
        }
    }

    public static class Person extends Party {
        private String nick;

        public String getNick() {
            return nick;
        }

        public void setNick(final String nick) {
            this.nick = nick;
        }
    }

    public static class Company extends Party {
    }

    public record Label(String name) {
    }

    public static class MethodBackedBean {
        private String rawName;

        public String getName() {
            return rawName;
        }

        public void setName(final String name) {
            rawName = name;
        }
    }

    public static class Address {
        private String street;

        public String getStreet() {
            return street;
        }

        public void setStreet(final String street) {
            this.street = street;
        }
    }

    public static class MethodBackedNestedBean {
        private Address rawAddress;

        public Address getAddress() {
            return rawAddress;
        }

        public void setAddress(final Address address) {
            rawAddress = address;
        }
    }

    public static class BaseBean {
        private int id;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }
    }

    public static class SubA extends BaseBean {
        private String subProp;

        public String getSubProp() {
            return subProp;
        }

        public void setSubProp(final String subProp) {
            this.subProp = subProp;
        }
    }

    public static class SubB extends BaseBean {
        private String other;

        public String getOther() {
            return other;
        }

        public void setOther(final String other) {
            this.other = other;
        }
    }

    public static class UnrelatedBean {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public static class PlanBeanA {
        private int id;
        private String name;

        public PlanBeanA() {
        }

        PlanBeanA(final int id, final String name) {
            this.id = id;
            this.name = name;
        }

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public static class PlanBeanB {
        private String name;
        private String id;

        public PlanBeanB() {
        }

        PlanBeanB(final String id, final String name) {
            this.id = id;
            this.name = name;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public String getId() {
            return id;
        }

        public void setId(final String id) {
            this.id = id;
        }
    }

    public static class SimpleRow {
        private int id;
        private String name;

        public SimpleRow() {
        }

        public SimpleRow(final int id, final String name) {
            this.id = id;
            this.name = name;
        }

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public static class ExtendedRow extends SimpleRow {
        public ExtendedRow(final int id, final String name) {
            super(id, name);
        }
    }

    public static class SiblingRow extends SimpleRow {
        public SiblingRow(final int id, final String name) {
            super(id, name);
        }
    }

    public static class RawValueBean {
        private Object val;

        public RawValueBean() {
        }

        RawValueBean(final Object val) {
            this.val = val;
        }

        public Object getVal() {
            return val;
        }

        public void setVal(final Object val) {
            this.val = val;
        }
    }

    @Test
    void setParametersBeanWithRepeatedRawUnwrappedParameterReplaysExactInstance() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ParsedSql parsedSql = ParsedSql.parse("SELECT * FROM t WHERE a = :val AND b = :val");
        final Jdbc.UnwrappedParameter raw = new Jdbc.UnwrappedParameter("raw-value", Type.of(String.class));
        final RawValueBean bean = new RawValueBean(raw);

        try (NamedQuery nq = new NamedQuery(stmt, parsedSql)) {
            assertSame(nq, nq.setParameters(bean));
        }

        verify(stmt).setObject(1, raw);
        verify(stmt).setObject(2, raw);
    }
}
