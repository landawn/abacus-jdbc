package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

@SuppressWarnings("deprecation")
public class IsolationLevelTest extends TestBase {

    private static Stream<Arguments> isolationMappings() {
        return Stream.of(Arguments.of(IsolationLevel.DEFAULT, -1), Arguments.of(IsolationLevel.NONE, Connection.TRANSACTION_NONE),
                Arguments.of(IsolationLevel.READ_UNCOMMITTED, Connection.TRANSACTION_READ_UNCOMMITTED),
                Arguments.of(IsolationLevel.READ_COMMITTED, Connection.TRANSACTION_READ_COMMITTED),
                Arguments.of(IsolationLevel.REPEATABLE_READ, Connection.TRANSACTION_REPEATABLE_READ),
                Arguments.of(IsolationLevel.SERIALIZABLE, Connection.TRANSACTION_SERIALIZABLE));
    }

    @Test
    public void testAllEnumValues() {
        final IsolationLevel[] values = IsolationLevel.values();
        assertEquals(6, values.length);

        assertTrue(contains(values, IsolationLevel.DEFAULT));
        assertTrue(contains(values, IsolationLevel.NONE));
        assertTrue(contains(values, IsolationLevel.READ_UNCOMMITTED));
        assertTrue(contains(values, IsolationLevel.READ_COMMITTED));
        assertTrue(contains(values, IsolationLevel.REPEATABLE_READ));
        assertTrue(contains(values, IsolationLevel.SERIALIZABLE));
    }

    @ParameterizedTest
    @MethodSource("isolationMappings")
    public void testIntValue(final IsolationLevel level, final int expectedJdbcValue) {
        assertEquals(expectedJdbcValue, level.intValue());
    }

    @ParameterizedTest
    @MethodSource("isolationMappings")
    public void testValueOf_Int(final IsolationLevel expected, final int jdbcValue) {
        assertEquals(expected, IsolationLevel.valueOf(jdbcValue));
    }

    @ParameterizedTest
    @ValueSource(ints = { 999, -999 })
    public void testValueOf_InvalidValue(final int invalidValue) {
        assertThrows(IllegalArgumentException.class, () -> IsolationLevel.valueOf(invalidValue));
    }

    @Test
    public void testEnumName() {
        assertEquals("DEFAULT", IsolationLevel.DEFAULT.name());
        assertEquals("NONE", IsolationLevel.NONE.name());
        assertEquals("READ_UNCOMMITTED", IsolationLevel.READ_UNCOMMITTED.name());
        assertEquals("READ_COMMITTED", IsolationLevel.READ_COMMITTED.name());
        assertEquals("REPEATABLE_READ", IsolationLevel.REPEATABLE_READ.name());
        assertEquals("SERIALIZABLE", IsolationLevel.SERIALIZABLE.name());
    }

    @Test
    public void testEnumOrdinal() {
        assertEquals(0, IsolationLevel.DEFAULT.ordinal());
        assertEquals(1, IsolationLevel.NONE.ordinal());
        assertEquals(2, IsolationLevel.READ_UNCOMMITTED.ordinal());
        assertEquals(3, IsolationLevel.READ_COMMITTED.ordinal());
        assertEquals(4, IsolationLevel.REPEATABLE_READ.ordinal());
        assertEquals(5, IsolationLevel.SERIALIZABLE.ordinal());
    }

    @Test
    public void testEnumValueOf() {
        assertEquals(IsolationLevel.DEFAULT, IsolationLevel.valueOf("DEFAULT"));
        assertEquals(IsolationLevel.NONE, IsolationLevel.valueOf("NONE"));
        assertEquals(IsolationLevel.READ_UNCOMMITTED, IsolationLevel.valueOf("READ_UNCOMMITTED"));
        assertEquals(IsolationLevel.READ_COMMITTED, IsolationLevel.valueOf("READ_COMMITTED"));
        assertEquals(IsolationLevel.REPEATABLE_READ, IsolationLevel.valueOf("REPEATABLE_READ"));
        assertEquals(IsolationLevel.SERIALIZABLE, IsolationLevel.valueOf("SERIALIZABLE"));
    }

    @Test
    public void testEnumToString() {
        assertEquals("DEFAULT", IsolationLevel.DEFAULT.toString());
        assertEquals("NONE", IsolationLevel.NONE.toString());
        assertEquals("READ_UNCOMMITTED", IsolationLevel.READ_UNCOMMITTED.toString());
        assertEquals("READ_COMMITTED", IsolationLevel.READ_COMMITTED.toString());
        assertEquals("REPEATABLE_READ", IsolationLevel.REPEATABLE_READ.toString());
        assertEquals("SERIALIZABLE", IsolationLevel.SERIALIZABLE.toString());
    }

    @Test
    public void testEnumCompareTo() {
        assertTrue(IsolationLevel.DEFAULT.compareTo(IsolationLevel.NONE) < 0);
        assertTrue(IsolationLevel.SERIALIZABLE.compareTo(IsolationLevel.DEFAULT) > 0);
        assertEquals(0, IsolationLevel.READ_COMMITTED.compareTo(IsolationLevel.READ_COMMITTED));
    }

    @Test
    public void testDeclaringClass() {
        assertEquals(IsolationLevel.class, IsolationLevel.DEFAULT.getDeclaringClass());
    }

    @Test
    public void testRoundTripIntValue() {
        for (final IsolationLevel level : IsolationLevel.values()) {
            assertEquals(level, IsolationLevel.valueOf(level.intValue()));
        }
    }

    @Test
    public void testRoundTripName() {
        for (final IsolationLevel level : IsolationLevel.values()) {
            assertEquals(level, IsolationLevel.valueOf(level.name()));
        }
    }

    private boolean contains(final IsolationLevel[] values, final IsolationLevel level) {
        for (final IsolationLevel value : values) {
            if (value == level) {
                return true;
            }
        }
        return false;
    }
}
