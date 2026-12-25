package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.ResultSet;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

public class FetchDirectionTest extends TestBase {

    private static Stream<Arguments> directionMappings() {
        return Stream.of(Arguments.of(FetchDirection.FORWARD, ResultSet.FETCH_FORWARD), Arguments.of(FetchDirection.REVERSE, ResultSet.FETCH_REVERSE),
                Arguments.of(FetchDirection.UNKNOWN, ResultSet.FETCH_UNKNOWN));
    }

    @Test
    public void testAllEnumValues() {
        final FetchDirection[] values = FetchDirection.values();
        assertEquals(3, values.length);

        assertTrue(contains(values, FetchDirection.FORWARD));
        assertTrue(contains(values, FetchDirection.REVERSE));
        assertTrue(contains(values, FetchDirection.UNKNOWN));
    }

    @ParameterizedTest
    @MethodSource("directionMappings")
    public void testValueOf_Int(final FetchDirection expected, final int jdbcValue) {
        assertEquals(expected, FetchDirection.valueOf(jdbcValue));
    }

    @ParameterizedTest
    @ValueSource(ints = { 999, -999, 123 })
    public void testValueOf_InvalidValue(final int invalidValue) {
        assertThrows(IllegalArgumentException.class, () -> FetchDirection.valueOf(invalidValue));
    }

    @ParameterizedTest
    @MethodSource("directionMappings")
    public void testIntValue(final FetchDirection direction, final int expectedJdbcValue) {
        assertEquals(expectedJdbcValue, direction.intValue());
    }

    @Test
    public void testEnumName() {
        assertEquals("FORWARD", FetchDirection.FORWARD.name());
        assertEquals("REVERSE", FetchDirection.REVERSE.name());
        assertEquals("UNKNOWN", FetchDirection.UNKNOWN.name());
    }

    @Test
    public void testEnumOrdinal() {
        assertEquals(0, FetchDirection.FORWARD.ordinal());
        assertEquals(1, FetchDirection.REVERSE.ordinal());
        assertEquals(2, FetchDirection.UNKNOWN.ordinal());
    }

    @Test
    public void testEnumToString() {
        assertEquals("FORWARD", FetchDirection.FORWARD.toString());
        assertEquals("REVERSE", FetchDirection.REVERSE.toString());
        assertEquals("UNKNOWN", FetchDirection.UNKNOWN.toString());
    }

    @Test
    public void testEnumValueOf() {
        assertEquals(FetchDirection.FORWARD, FetchDirection.valueOf("FORWARD"));
        assertEquals(FetchDirection.REVERSE, FetchDirection.valueOf("REVERSE"));
        assertEquals(FetchDirection.UNKNOWN, FetchDirection.valueOf("UNKNOWN"));

        assertThrows(IllegalArgumentException.class, () -> FetchDirection.valueOf("INVALID"));
    }

    @Test
    public void testEnumCompareTo() {
        assertTrue(FetchDirection.FORWARD.compareTo(FetchDirection.REVERSE) < 0);
        assertTrue(FetchDirection.UNKNOWN.compareTo(FetchDirection.FORWARD) > 0);
        assertEquals(0, FetchDirection.REVERSE.compareTo(FetchDirection.REVERSE));
    }

    @Test
    public void testDeclaringClass() {
        assertEquals(FetchDirection.class, FetchDirection.FORWARD.getDeclaringClass());
    }

    @Test
    public void testRoundTripIntValue() {
        for (final FetchDirection direction : FetchDirection.values()) {
            assertEquals(direction, FetchDirection.valueOf(direction.intValue()));
        }
    }

    @Test
    public void testRoundTripName() {
        for (final FetchDirection direction : FetchDirection.values()) {
            assertEquals(direction, FetchDirection.valueOf(direction.name()));
        }
    }

    private boolean contains(final FetchDirection[] values, final FetchDirection direction) {
        for (final FetchDirection value : values) {
            if (value == direction) {
                return true;
            }
        }
        return false;
    }
}
