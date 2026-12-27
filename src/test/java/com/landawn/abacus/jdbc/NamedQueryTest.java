package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLType;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.Mockito;

import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.ImmutableList;

@Tag("2025")
class NamedQueryTest extends NamedQueryTestSupport {

    /** Two placeholders: names are found by a linear scan. */
    private static final String LINEAR_SQL = "select :a, :b";

    /** Six placeholders: names are found through the name-to-index map. */
    private static final String INDEXED_SQL = "select :a, :b, :c, :d, :e, :f";

    private static final String REPEATED_SQL = "SELECT * FROM t WHERE a = :a OR b = :b OR c = :a";

    /** The names list a getter of {@link ScratchItem} mutates while it is read, or {@code null}. */
    static List<String> namesMutatedByGetter;

    /** Number of {@link ScratchItem#getId()} calls. */
    static int idReads;

    @AfterEach
    void resetScratchTestState() {
        namesMutatedByGetter = null;
        idReads = 0;
    }

    // ============================================================================
    // Construction and metadata validation
    // ============================================================================

    @Test
    public void testConstructor_InvalidParameterCount() {
        when(mockParsedSql.namedParameters()).thenReturn(ImmutableList.of("param1"));
        when(mockParsedSql.parameterCount()).thenReturn(2);

        assertThrows(IllegalArgumentException.class, () -> new NamedQuery(mockPreparedStatement, mockParsedSql));
    }

    @Test
    public void testConstructorNullParsedSqlClosesStatement() throws SQLException {
        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> new NamedQuery(mockPreparedStatement, null));

        assertTrue(thrown.getMessage().contains("namedSql"));
        verify(mockPreparedStatement).close();
    }

    @Test
    void constructorClosesStatementWhenParameterMetadataIsInconsistent() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ParsedSql parsedSql = mock(ParsedSql.class);
        when(parsedSql.namedParameters()).thenReturn(ImmutableList.of("a", "b"));
        when(parsedSql.parameterCount()).thenReturn(1);
        when(parsedSql.originalSql()).thenReturn("SELECT * FROM t WHERE x = :a");

        assertThrows(IllegalArgumentException.class, () -> new NamedQuery(stmt, parsedSql));
        verify(stmt).close();
    }

    @Test
    void constructorRejectsNullParameterNamesEvenWhenCountIsZeroAndSuppressesCloseFailure() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final Error closeFailure = new AssertionError("close failed");
        doThrow(closeFailure).when(stmt).close();

        final ParsedSql parsedSql = mock(ParsedSql.class);
        when(parsedSql.namedParameters()).thenReturn(null);
        when(parsedSql.parameterCount()).thenReturn(0);
        when(parsedSql.originalSql()).thenReturn("SELECT 1");

        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> new NamedQuery(stmt, parsedSql));
        verify(stmt).close();
        assertEquals(1, thrown.getSuppressed().length);
        assertSame(closeFailure, thrown.getSuppressed()[0]);
    }

    @Test
    void constructorRejectsNullElementInParameterNamesAndClosesStatement() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ParsedSql parsedSql = mock(ParsedSql.class);
        when(parsedSql.namedParameters()).thenReturn(ImmutableList.wrap(Arrays.asList("a", null)));
        when(parsedSql.parameterCount()).thenReturn(2);
        when(parsedSql.originalSql()).thenReturn("SELECT * FROM t WHERE x = :a AND y = :b");

        assertThrows(IllegalArgumentException.class, () -> new NamedQuery(stmt, parsedSql));
        verify(stmt).close();
    }

    // ============================================================================
    // Parameter lookup, validation order, and position ordering
    // ============================================================================

    @Test
    public void testEntityTypeCheckPrecedesParameterNamesNullCheck() throws SQLException {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> namedQuery.setParameters("not an entity", (Collection<String>) null));

        assertTrue(failure.getMessage().contains("Unsupported parameter type: java.lang.String"));
        verify(mockPreparedStatement, times(1)).close();
    }

    @Test
    public void testMissingNameIsCheckedBeforeBigIntegerOverflowInBothLookupStrategies() throws SQLException {
        for (final String sql : List.of("SELECT :param1, :param2", "SELECT :param1, :param2, :param3, :param4, :param5")) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(sql));

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> query.setLong("missing", BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)));

            assertTrue(failure.getMessage().contains("Named parameter not found: missing"));
            verify(stmt, times(1)).close();
            verify(stmt, never()).setLong(anyInt(), anyLong());
        }
    }

    @Test
    public void testBigIntegerDriverFailureLeavesQueryOpenInBothLookupStrategies() throws SQLException {
        for (final String sql : List.of("SELECT :param1, :param2", "SELECT :param1, :param2, :param3, :param4, :param5")) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final SQLException driverFailure = new SQLException("rejected");
            doThrow(driverFailure).when(stmt).setLong(1, 42L);
            final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(sql));

            assertSame(driverFailure, assertThrows(SQLException.class, () -> query.setLong("param1", BigInteger.valueOf(42L))));
            verify(stmt, never()).close();
        }

        // Guard: SQL NULL for a null value also keeps the plain-setter behavior (no close on driver failure).
        final PreparedStatement stmt = mock(PreparedStatement.class);
        doThrow(new SQLException("rejected")).when(stmt).setNull(1, Types.BIGINT);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT :param1"));

        assertThrows(SQLException.class, () -> query.setLong("param1", (BigInteger) null));
        verify(stmt, never()).close();
    }

    @Test
    public void testNamedParameterNotFoundListsEachNameOnce() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT :p, :other, :p, :p"));

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> query.setString("missing", "x"));

        assertTrue(failure.getMessage().contains("Available named parameters: [p, other]. SQL:"), failure.getMessage());
    }

    @Test
    public void testMissingNameIsCheckedBeforeCharSequenceConversionInBothLookupStrategies() throws SQLException {
        final CharSequence value = mock(CharSequence.class);
        when(value.toString()).thenThrow(new AssertionError("The value must not be converted before validating the name"));

        for (final String sql : List.of("SELECT :param1, :param2", "SELECT :param1, :param2, :param3, :param4, :param5")) {
            for (final boolean national : List.of(false, true)) {
                final PreparedStatement stmt = mock(PreparedStatement.class);
                final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(sql));

                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> {
                    if (national) {
                        query.setNString("missing", value);
                    } else {
                        query.setString("missing", value);
                    }
                });

                assertTrue(failure.getMessage().contains("Named parameter not found: missing"));
                verify(stmt, times(1)).close();
            }
        }
    }

    @Test
    public void testMissingNameIsCheckedBeforeSqlTypeInBothLookupStrategies() throws SQLException {
        for (final String sql : List.of("SELECT :param1, :param2", "SELECT :param1, :param2, :param3, :param4, :param5")) {
            for (final boolean withScale : List.of(false, true)) {
                final PreparedStatement stmt = mock(PreparedStatement.class);
                final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(sql));

                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> {
                    if (withScale) {
                        query.setObject("missing", null, (SQLType) null, 0);
                    } else {
                        query.setObject("missing", null, (SQLType) null);
                    }
                });

                assertTrue(failure.getMessage().contains("Named parameter not found: missing"));
                verify(stmt, times(1)).close();
            }
        }
    }

    @Test
    public void testMissingNameIsCheckedBeforeTypeHandlerInBothLookupStrategies() throws SQLException {
        for (final String sql : List.of("SELECT :param1, :param2", "SELECT :param1, :param2, :param3, :param4, :param5")) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(sql));

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> query.setObject("missing", null, (Type<Object>) null));

            assertTrue(failure.getMessage().contains("Named parameter not found: missing"));
            verify(stmt, times(1)).close();
        }
    }

    @Test
    public void testMultipleFrequencyOfParameter() throws SQLException {
        when(mockParsedSql.namedParameters()).thenReturn(ImmutableList.of("id", "id", "name"));
        when(mockParsedSql.parameterCount()).thenReturn(3);
        namedQuery = new NamedQuery(mockPreparedStatement, mockParsedSql);

        NamedQuery result = namedQuery.setInt("id", 123);

        verify(mockPreparedStatement).setInt(1, 123);
        verify(mockPreparedStatement).setInt(2, 123);
        assertSame(namedQuery, result);
    }

    @Test
    public void testNonEntityTypeIsRejected() throws SQLException {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> namedQuery.setParameters("not an entity", List.of("param1")));

        assertTrue(failure.getMessage().contains("Unsupported parameter type: java.lang.String"));
        verify(mockPreparedStatement, times(1)).close();
    }

    @Test
    void setParametersObjectClosesOnUnsupportedType() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE a = :a AND b = :b"));
        assertThrows(IllegalArgumentException.class, () -> query.setParameters("not-a-bean"));
        verify(stmt, never()).setString(anyInt(), anyString());
        verify(stmt).close();
    }

    @Test
    void bindArgumentsValidatesParameterNameBeforeBinding() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE a = :a"));
        assertThrows(IllegalArgumentException.class, () -> query.bindArguments(new Object[] { Holder.of("x") }, new int[] { 0 }, new String[] { "missing" }));
        verify(stmt).close();
    }

    @Test
    void failedBeanDiscoveryClosesTheStatementBeforeReadingSelectedProperties() throws SQLException {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(statement, ParsedSql.parse("SELECT :id"));
        final IllegalArgumentException failure = new IllegalArgumentException("invalid bean");

        try (var beans = mockStatic(Beans.class)) {
            beans.when(() -> Beans.isBeanClass(LookupItem.class)).thenThrow(failure);
            assertSame(failure, assertThrows(IllegalArgumentException.class, () -> query.setParameters(new LookupItem(3), List.of("id"))));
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

    // ============================================================================
    // Delegating by-name setters: unknown name rejection and repeated bindings
    // ============================================================================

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
            verify(nullBigIntegerStmt, never()).setString(ArgumentMatchers.anyInt(), ArgumentMatchers.any());
        }
    }

    // ============================================================================
    // Bean names snapshot and repeated-name scratch buffer reuse
    // ============================================================================

    @Test
    void namesOfAnImmutableListViewAreFixedAtTheCall() throws SQLException {
        final PreparedStatement stmt = newPreparedStatementMock();
        final List<String> backing = new ArrayList<>(List.of("id"));
        namesMutatedByGetter = backing;

        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET name = :name WHERE id = :id"))) {
            query.setParameters(new ScratchItem("1", "n"), ImmutableList.wrap(backing));
        }

        assertEquals(List.of("id", "name"), backing);
        verify(stmt).setString(2, "1");
        verify(stmt, never()).setString(eq(1), anyString());
    }

    @Test
    void namesOfAnUnmodifiedImmutableListAreBound() throws SQLException {
        final PreparedStatement stmt = newPreparedStatementMock();
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET name = :name WHERE id = :id"))) {
            query.setParameters(new ScratchItem("1", "n"), ImmutableList.of("name", "id"));
        }

        verify(stmt).setString(1, "n");
        verify(stmt).setString(2, "1");
    }

    @Test
    void beanWithRepeatedNameReusesTheScratchValueArray() throws Exception {
        final PreparedStatement stmt = newPreparedStatementMock();
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE a = :id OR b = :name OR c = :id"))) {
            query.setParameters(new ScratchItem("x", "y"));
            final Object[] values = (Object[]) readNamedQueryField(query, "repeatedNameValues");
            assertNotNull(values);
            assertNull(values[0], "the scratch array must not retain a bound value");
            assertNull(readNamedQueryField(query, "repeatedNamePresent"), "a bean call borrows no presence flags");

            query.setParameters(new ScratchItem("p", "q"));
            assertSame(values, readNamedQueryField(query, "repeatedNameValues"));
            assertNull(values[0]);

            // Shared with setParameters(Map).
            query.setParameters(Map.of("id", "m", "name", "k"));
            assertSame(values, readNamedQueryField(query, "repeatedNameValues"));
        }

        // Each bean's getter is read once per call, its value bound at both occurrences.
        assertEquals(2, idReads);
        verify(stmt).setString(1, "x");
        verify(stmt).setString(3, "x");
        verify(stmt).setString(2, "y");
        verify(stmt).setString(1, "p");
        verify(stmt).setString(3, "p");
        verify(stmt).setString(2, "q");
        verify(stmt).setString(1, "m");
        verify(stmt).setString(3, "m");
        verify(stmt, times(3)).setString(eq(1), anyString());
        verify(stmt, times(3)).setString(eq(3), anyString());
    }

    @Test
    void beanWithRepeatedNameKeepsTheScratchArrayAfterAFailure() throws Exception {
        final PreparedStatement stmt = newPreparedStatementMock();
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE a = :id OR b = :name OR c = :id"));
        query.setParameters(new ScratchItem("x", "y"));
        final Object[] values = (Object[]) readNamedQueryField(query, "repeatedNameValues");

        doThrow(new SQLException("bind failed")).when(stmt).setString(2, "q");

        assertThrows(SQLException.class, () -> query.setParameters(new ScratchItem("p", "q")));

        assertSame(values, readNamedQueryField(query, "repeatedNameValues"));
        assertNull(values[0], "the scratch array must not retain a bound value");
    }

    @Test
    void addBatchParameters_beanHolderChangesDuringBinding_capturesItsValueOncePerRow() throws SQLException {
        final PreparedStatement stmt = newPreparedStatementMock();
        final Holder<String> holder = Holder.of("first");
        final HeldValue bean = new HeldValue(holder, "title");
        doAnswer(call -> {
            holder.setValue("next");
            return null;
        }).when(stmt).setString(1, "first");

        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(REPEATED_SQL))) {
            query.addBatchParameters(List.of(bean, bean));
        }

        verify(stmt).setString(1, "first");
        verify(stmt).setString(3, "first");
        verify(stmt).setString(1, "next");
        verify(stmt).setString(3, "next");
    }

    @Test
    void distinctNamesBindTheBeanHolderWithoutAllocatingRepeatedNameScratch() throws Exception {
        final PreparedStatement stmt = newPreparedStatementMock();
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT :b, :a"))) {
            query.setParameters(new HeldValue(Holder.of("first"), "title"));
            assertNull(readNamedQueryField(query, "repeatedNameValues"));
        }

        verify(stmt).setString(1, "title");
        verify(stmt).setString(2, "first");
    }

    @Test
    void mapBatchRowsBindTheirOwnValuesAndLeaveAbsentNamesUnbound() throws SQLException {
        final PreparedStatement stmt = newPreparedStatementMock();
        final Map<String, Object> row1 = Map.of("a", "x", "b", "y");
        final Map<String, Object> row2 = Map.of("b", "z"); // a absent: must not bind row 1's a again
        final Map<String, Object> row3 = Map.of("a", "w", "b", "v");

        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(REPEATED_SQL))) {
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
        final PreparedStatement stmt = newPreparedStatementMock();
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(REPEATED_SQL))) {
            query.setParameters(Map.of("a", "x", "b", "y"));
            final Object[] values = (Object[]) readNamedQueryField(query, "repeatedNameValues");
            final boolean[] present = (boolean[]) readNamedQueryField(query, "repeatedNamePresent");
            assertNotNull(values);
            assertNotNull(present);
            assertNull(values[0], "the scratch array must not retain a bound value");

            query.setParameters(EntityId.of("a", "p", "b", "q"));
            assertSame(values, readNamedQueryField(query, "repeatedNameValues"));
            assertSame(present, readNamedQueryField(query, "repeatedNamePresent"));

            query.setParameters(Map.of("b", "r"));
            assertSame(values, readNamedQueryField(query, "repeatedNameValues"));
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
        final PreparedStatement stmt = newPreparedStatementMock();
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(REPEATED_SQL))) {
            query.setParameters(EntityId.of("a", "x", "b", "y"));
            query.setParameters(EntityId.of("b", "z"));
        }

        verify(stmt).setString(1, "x");
        verify(stmt).setString(3, "x");
        verify(stmt).setString(2, "z");
        verify(stmt, times(1)).setString(eq(1), anyString());
        verify(stmt, times(1)).setString(eq(3), anyString());
    }

    @Test
    void reentrantCallDoesNotOverwriteTheOuterCallsValues() throws SQLException {
        final PreparedStatement stmt = newPreparedStatementMock();
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse(REPEATED_SQL))) {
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
        verify(stmt, never()).setNull(eq(3), anyInt());
    }

    @Test
    void noScratchWithoutRepeatedName() throws Exception {
        final PreparedStatement stmt = newPreparedStatementMock();
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE a = :a AND b = :b"))) {
            query.setParameters(Map.of("a", "x", "b", "y"));
            assertNull(readNamedQueryField(query, "repeatedNameValues"));
            assertNull(readNamedQueryField(query, "repeatedNamePresent"));
        }

        verify(stmt).setString(1, "x");
        verify(stmt).setString(2, "y");
    }

    @Test
    void clearParametersAndClearBatch_fluentClosedAndFailureLifecycle() throws SQLException {
        final PreparedStatement ps = mock(PreparedStatement.class);
        final NamedQuery nq = new NamedQuery(ps, ParsedSql.parse("SELECT :a"));
        assertSame(nq, nq.clearParameters().clearBatch());
        verify(ps, times(1)).clearParameters();
        verify(ps, times(1)).clearBatch();

        nq.close();
        assertThrows(IllegalStateException.class, nq::clearParameters);
        assertThrows(IllegalStateException.class, nq::clearBatch);

        final PreparedStatement failingPs1 = mock(PreparedStatement.class);
        final SQLException sqlEx1 = new SQLException("nq clearParameters failed");
        final RuntimeException closeEx1 = new RuntimeException("nq close failed 1");
        doThrow(sqlEx1).when(failingPs1).clearParameters();
        final NamedQuery failingNq1 = new NamedQuery(failingPs1, ParsedSql.parse("SELECT :a")).onClose(() -> {
            throw closeEx1;
        });
        final SQLException thrown1 = assertThrows(SQLException.class, failingNq1::clearParameters);
        assertSame(sqlEx1, thrown1);
        assertArrayEquals(new Throwable[] { closeEx1 }, thrown1.getSuppressed());
        assertTrue(failingNq1.isClosed);
        verify(failingPs1).close();

        final PreparedStatement failingPs2 = mock(PreparedStatement.class);
        final SQLException sqlEx2 = new SQLException("nq clearBatch failed");
        final RuntimeException closeEx2 = new RuntimeException("nq close failed 2");
        doThrow(sqlEx2).when(failingPs2).clearBatch();
        final NamedQuery failingNq2 = new NamedQuery(failingPs2, ParsedSql.parse("SELECT :a")).onClose(() -> {
            throw closeEx2;
        });
        final SQLException thrown2 = assertThrows(SQLException.class, failingNq2::clearBatch);
        assertSame(sqlEx2, thrown2);
        assertArrayEquals(new Throwable[] { closeEx2 }, thrown2.getSuppressed());
        assertTrue(failingNq2.isClosed);
        verify(failingPs2).close();
    }

    @Test
    void repeatedNameTypesScratchReusedAndCleared() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE a = :a AND b = :b AND c = :a"))) {
            query.setParameters(Map.of("a", Holder.of("hello"), "b", 7));
            final Object[] types = (Object[]) readNamedQueryField(query, "repeatedNameTypes");
            assertNotNull(types);
            assertNull(types[0], "scratch type array must be cleared after call");
            assertNull(types[1]);
            assertNull(types[2]);

            query.setParameters(EntityId.of("a", "world", "b", 8));
            assertSame(types, readNamedQueryField(query, "repeatedNameTypes"));
        }

        verify(stmt).setString(1, "hello");
        verify(stmt).setString(3, "hello");
        verify(stmt).setInt(2, 7);
        verify(stmt).setString(1, "world");
        verify(stmt).setString(3, "world");
        verify(stmt).setInt(2, 8);
    }

    @Test
    void beanRepeatedNameDoesNotAllocateRepeatedNameTypes() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NameOnlyBean bean = new NameOnlyBean();
        bean.setName("alice");
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE a = :name AND b = :name"))) {
            query.setParameters(bean);
            assertNull(readNamedQueryField(query, "repeatedNameTypes"));
            assertNull(readNamedQueryField(query, "repeatedNamePresent"));
            assertNotNull(readNamedQueryField(query, "repeatedNameValues"));
        }
        verify(stmt).setString(1, "alice");
        verify(stmt).setString(2, "alice");
    }

    private static PreparedStatement newPreparedStatementMock() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.getConnection()).thenReturn(mock(Connection.class));
        return stmt;
    }

    private static Object readNamedQueryField(final Object target, final String name) throws ReflectiveOperationException {
        final Field f = NamedQuery.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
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

    @FunctionalInterface
    private interface NamedSetterCall {
        void bind(NamedQuery query, String name) throws SQLException;
    }

    private record LookupItem(int id) {
    }

    public record Values(String name, String city) {
    }

    public record HeldValue(Holder<String> a, String b) {
    }

    public static class NameOnlyBean {
        private String rawName;

        public String getName() {
            return rawName;
        }

        public void setName(final String name) {
            rawName = name;
        }
    }

    public static class ScratchItem {
        // WHY no field named id: a property backed by a field may be read from the field, bypassing the getter.
        private String key;
        private String name;

        public ScratchItem() {
        }

        ScratchItem(final String id, final String name) {
            this.key = id;
            this.name = name;
        }

        public String getId() {
            idReads++;

            if (namesMutatedByGetter != null) {
                namesMutatedByGetter.add("name");
            }

            return key;
        }

        public void setId(final String id) {
            this.key = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }
}
