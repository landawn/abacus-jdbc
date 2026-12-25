package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Date;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.JsonXmlCreator;
import com.landawn.abacus.annotation.JsonXmlValue;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.util.EnumType;

@Tag("base-test")
class DaoMatchCandidateEdgeTest {

    @Test
    void sameInstantAcrossZonesKeepsItsNanosecondsInTheComparisonHint() {
        final Instant instant = Instant.parse("2025-01-15T23:59:59.123456789Z");
        final LocalDateTime expected = LocalDateTime.ofInstant(instant, ZoneId.systemDefault());

        assertEquals(expected, DaoUtil.normalizedMatchCandidate(instant.atOffset(ZoneOffset.ofHours(5))));
        assertEquals(expected, DaoUtil.normalizedMatchCandidate(instant.atZone(ZoneId.of("America/New_York"))));
        assertEquals(expected, DaoUtil.normalizedMatchCandidate(Timestamp.from(instant)));
        assertNotEquals(expected, DaoUtil.normalizedMatchCandidate(Timestamp.from(instant.minusNanos(1))));
        assertEquals(DaoUtil.normalizedMatchCandidate(Instant.ofEpochMilli(instant.toEpochMilli())), DaoUtil.normalizedMatchCandidate(Date.from(instant)));
    }

    @Test
    void extremeInstantsRemainComparableWithoutLocalDateOrMillisecondOverflow() {
        assertEquals(Instant.MIN, DaoUtil.normalizedMatchCandidate(Instant.MIN));
        assertEquals(Instant.MAX, DaoUtil.normalizedMatchCandidate(Instant.MAX));
    }

    @ParameterizedTest
    @ValueSource(strings = { "empty", "aliased" })
    void anOrdinalMappingAloneCannotRuleOutSqlAliases(final String name) {
        final PropInfo property = ParserUtil.getBeanInfo(Bindings.class).getPropInfo(name);
        assertNotNull(property);
        assertTrue(DaoUtil.mayHaveKeyAliasesFor(property));
        assertTrue(DaoUtil.mayMatchOutsideHintFor(property));
    }

    @Test
    void failedBindingFallsBackToVerifyingAgainstTheDatabase() {
        final PropInfo property = ParserUtil.getBeanInfo(Bindings.class).getPropInfo("unavailable");
        assertNotNull(property);
        // Metadata construction also reads the enum value. Simulate an outage only during JDBC binding.
        Unavailable.outage.set(true);
        try {
            assertTrue(DaoUtil.mayHaveKeyAliasesFor(property));
            assertTrue(DaoUtil.mayMatchOutsideHintFor(property));
        } finally {
            Unavailable.outage.remove();
        }
    }

    @Test
    void distinctLongBindingsAreExactEvenWhenTheirLowBitsMatch() {
        final PropInfo property = ParserUtil.getBeanInfo(Bindings.class).getPropInfo("distinct");
        assertFalse(DaoUtil.mayHaveKeyAliasesFor(property));
        assertFalse(DaoUtil.mayMatchOutsideHintFor(property));
    }

    public static class Bindings {
        @Type(enumerated = EnumType.ORDINAL)
        public Empty empty;
        @Type(enumerated = EnumType.ORDINAL)
        public Alias aliased;
        @Type(enumerated = EnumType.ORDINAL)
        public Unavailable unavailable;
        @Type(enumerated = EnumType.ORDINAL)
        public Distinct distinct;
    }

    public enum Empty {
    }

    public enum Alias {
        ORIGINAL, ALTERNATIVE;

        @JsonXmlValue
        public short code() {
            return 7;
        }

        @JsonXmlCreator
        public static Alias of(final short code) {
            return ORIGINAL;
        }
    }

    public enum Unavailable {
        UNKNOWN;

        private static final ThreadLocal<Boolean> outage = new ThreadLocal<>();

        @JsonXmlValue
        public int code() {
            if (Boolean.TRUE.equals(outage.get())) {
                throw new IllegalStateException("no mapping for this constant");
            }
            return ordinal();
        }

        @JsonXmlCreator
        public static Unavailable of(final int code) {
            return UNKNOWN;
        }
    }

    public enum Distinct {
        SMALL, LARGE;

        @JsonXmlValue
        public long code() {
            return (long) ordinal() << 32;
        }

        @JsonXmlCreator
        public static Distinct of(final long code) {
            return code == 0 ? SMALL : LARGE;
        }
    }
}
