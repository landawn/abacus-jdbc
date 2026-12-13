package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.math.BigInteger;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.ParsedSql;

/**
 * The by-name setters of {@code NamedQuery} reject an unknown (or {@code null}) name with {@code IllegalArgumentException}, close
 * the query and bind nothing, for a {@code null} and a non-null value, and with both name-lookup strategies (a linear
 * scan below {@code MIN_PARAMETER_COUNT_FOR_INDEX_BY_MAP} placeholders, a name-to-index map from there on).
 */
class NamedQueryDelegatingSetterUnknownNameTest extends TestBase {

    /** Two placeholders: names are found by a linear scan. */
    private static final String LINEAR_SQL = "select :a, :b";

    /** Six placeholders: names are found through the name-to-index map. */
    private static final String INDEXED_SQL = "select :a, :b, :c, :d, :e, :f";

    @FunctionalInterface
    private interface NamedSetterCall {
        void bind(NamedQuery query, String name) throws SQLException;
    }

    @SuppressWarnings("deprecation")
    private static Map<String, NamedSetterCall> delegatingSetterCalls() {
        final Map<String, NamedSetterCall> calls = new LinkedHashMap<>();
        calls.put("setBoolean(String, Boolean null)", (q, name) -> q.setBoolean(name, (Boolean) null));
        calls.put("setBoolean(String, Boolean)", (q, name) -> q.setBoolean(name, Boolean.TRUE));
        calls.put("setByte(String, Byte null)", (q, name) -> q.setByte(name, (Byte) null));
        calls.put("setByte(String, Byte)", (q, name) -> q.setByte(name, Byte.valueOf((byte) 1)));
        calls.put("setShort(String, Short null)", (q, name) -> q.setShort(name, (Short) null));
        calls.put("setShort(String, Short)", (q, name) -> q.setShort(name, Short.valueOf((short) 1)));
        calls.put("setInt(String, Integer null)", (q, name) -> q.setInt(name, (Integer) null));
        calls.put("setInt(String, Integer)", (q, name) -> q.setInt(name, Integer.valueOf(1)));
        calls.put("setInt(String, char)", (q, name) -> q.setInt(name, 'c'));
        calls.put("setInt(String, Character null)", (q, name) -> q.setInt(name, (Character) null));
        calls.put("setInt(String, Character)", (q, name) -> q.setInt(name, Character.valueOf('c')));
        calls.put("setLong(String, Long null)", (q, name) -> q.setLong(name, (Long) null));
        calls.put("setLong(String, Long)", (q, name) -> q.setLong(name, Long.valueOf(1)));
        calls.put("setFloat(String, Float null)", (q, name) -> q.setFloat(name, (Float) null));
        calls.put("setFloat(String, Float)", (q, name) -> q.setFloat(name, Float.valueOf(1)));
        calls.put("setDouble(String, Double null)", (q, name) -> q.setDouble(name, (Double) null));
        calls.put("setDouble(String, Double)", (q, name) -> q.setDouble(name, Double.valueOf(1)));
        calls.put("setBigIntegerAsString(String, null)", (q, name) -> q.setBigIntegerAsString(name, null));
        calls.put("setBigIntegerAsString(String, BigInteger)", (q, name) -> q.setBigIntegerAsString(name, BigInteger.ONE));
        calls.put("setObject(String, InputStream)", (q, name) -> q.setObject(name, new ByteArrayInputStream(new byte[] { 1 })));
        calls.put("setObject(String, Reader)", (q, name) -> q.setObject(name, new StringReader("x")));
        calls.put("setString(String, char)", (q, name) -> q.setString(name, 'c'));
        calls.put("setString(String, Character null)", (q, name) -> q.setString(name, (Character) null));
        calls.put("setString(String, Character)", (q, name) -> q.setString(name, Character.valueOf('c')));
        calls.put("setString(String, BigInteger null)", (q, name) -> q.setString(name, (BigInteger) null));
        calls.put("setString(String, BigInteger)", (q, name) -> q.setString(name, BigInteger.TEN));
        return calls;
    }

    static Stream<Arguments> unknownNameCases() {
        final List<Arguments> cases = new ArrayList<>();

        for (final String sql : new String[] { LINEAR_SQL, INDEXED_SQL }) {
            for (final Map.Entry<String, NamedSetterCall> call : delegatingSetterCalls().entrySet()) {
                cases.add(Arguments.of(call.getKey(), sql, "zz", call.getValue()));
                cases.add(Arguments.of(call.getKey(), sql, null, call.getValue()));
            }
        }

        return cases.stream();
    }

    @ParameterizedTest(name = "{0} with name {2} on [{1}]")
    @MethodSource("unknownNameCases")
    void unknownNameIsRejectedTheQueryIsClosedAndNothingIsBound(final String description, final String sql, final String unknownName,
            final NamedSetterCall call) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(sql));
        final int[] handlerRuns = { 0 };
        query.onClose(() -> handlerRuns[0]++);

        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> call.bind(query, unknownName));

        assertTrue(thrown.getMessage().contains("Named parameter not found: " + unknownName), thrown.getMessage());
        assertTrue(query.isClosed);
        assertEquals(1, handlerRuns[0]);
        verify(stmt).close();
        assertEquals(List.of(),
                Mockito.mockingDetails(stmt)
                        .getInvocations()
                        .stream()
                        .map(invocation -> invocation.getMethod().getName())
                        .filter(methodName -> methodName.startsWith("set") || methodName.equals("clearParameters"))
                        .toList());
    }

    @ParameterizedTest
    @ValueSource(strings = { LINEAR_SQL, INDEXED_SQL })
    void unknownNameIsRejectedBeforeBigIntegerConversion(final String sql) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(sql));
        final BigInteger value = new BigInteger("42") {
            private static final long serialVersionUID = 1L;

            @Override
            public String toString(final int radix) {
                throw new AssertionError("No conversion is needed for an unknown name");
            }
        };

        assertThrows(IllegalArgumentException.class, () -> query.setString("missing", value));
        assertTrue(query.isClosed);
        verify(stmt).close();
    }

    // Bind every occurrence of a known name with both lookup strategies.
    @ParameterizedTest
    @ValueSource(strings = { "select :a, :b, :a", "select :a, :b, :c, :d, :e, :a" })
    void stringSettersForCharCharacterAndBigIntegerBindEveryOccurrenceOfAKnownName(final String sql) throws SQLException {
        final int lastIndex = ParsedSql.parse(sql).parameterCount();

        final PreparedStatement charStmt = mock(PreparedStatement.class);
        try (NamedQuery query = new NamedQuery(charStmt, ParsedSql.parse(sql))) {
            assertSame(query, query.setString("a", 'c'));
            verify(charStmt).setString(1, "c");
            verify(charStmt).setString(lastIndex, "c");
            assertFalse(query.isClosed);
        }

        final PreparedStatement characterStmt = mock(PreparedStatement.class);
        try (NamedQuery query = new NamedQuery(characterStmt, ParsedSql.parse(sql))) {
            assertSame(query, query.setString("a", Character.valueOf('Z')));
            verify(characterStmt).setString(1, "Z");
            verify(characterStmt).setString(lastIndex, "Z");
        }

        final PreparedStatement nullCharacterStmt = mock(PreparedStatement.class);
        try (NamedQuery query = new NamedQuery(nullCharacterStmt, ParsedSql.parse(sql))) {
            assertSame(query, query.setString("a", (Character) null));
            verify(nullCharacterStmt).setString(1, null);
            verify(nullCharacterStmt).setString(lastIndex, null);
        }

        final PreparedStatement bigIntegerStmt = mock(PreparedStatement.class);
        try (NamedQuery query = new NamedQuery(bigIntegerStmt, ParsedSql.parse(sql))) {
            assertSame(query, query.setString("a", new BigInteger("123456789012345678901234567890")));
            verify(bigIntegerStmt).setString(1, "123456789012345678901234567890");
            verify(bigIntegerStmt).setString(lastIndex, "123456789012345678901234567890");
        }

        final PreparedStatement nullBigIntegerStmt = mock(PreparedStatement.class);
        try (NamedQuery query = new NamedQuery(nullBigIntegerStmt, ParsedSql.parse(sql))) {
            assertSame(query, query.setString("a", (BigInteger) null));
            verify(nullBigIntegerStmt).setNull(1, Types.VARCHAR);
            verify(nullBigIntegerStmt).setNull(lastIndex, Types.VARCHAR);
            verify(nullBigIntegerStmt, never()).setString(Mockito.anyInt(), Mockito.any());
        }
    }
}
