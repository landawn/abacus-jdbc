package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Time;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.Month;
import java.time.OffsetTime;
import java.time.ZoneId;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Stream;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.annotation.Transient;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.util.Seid;
import com.landawn.abacus.util.Wrapper;

import lombok.Data;

@Tag("base-test")
class DaoUtilKeyMatchingTest {

    @ParameterizedTest
    @MethodSource("equivalentCandidates")
    void normalizedMatchCandidate_equivalentValuesHaveTheSameHintAndHash(final Object left, final Object right) {
        final Object leftHint = DaoUtil.normalizedMatchCandidate(left);
        final Object rightHint = DaoUtil.normalizedMatchCandidate(right);
        assertEquals(leftHint, rightHint);
        assertEquals(leftHint.hashCode(), rightHint.hashCode());
    }

    @Test
    void floatingPointCandidates_normalizeOnlySignedZeroAndPreservePrecision() {
        for (final Number value : List.<Number> of(1.5d, 1.5f, Double.MIN_VALUE, -Float.MIN_VALUE)) {
            final Object hint = DaoUtil.normalizedMatchCandidate(value);
            assertEquals(value, hint);
            assertNotEquals(DaoUtil.normalizedMatchCandidate(0d), hint);
            assertNotEquals(DaoUtil.normalizedMatchCandidate(0f), hint);
        }
    }

    @Test
    void collidingTextHashesDoNotMergeDifferentKeys() {
        final Object first = DaoUtil.normalizedMatchCandidate("a~");
        final Object second = DaoUtil.normalizedMatchCandidate("b_");
        assertEquals(first.hashCode(), second.hashCode());
        assertNotEquals(first, second);
        assertNotEquals(first, "a~");
        final var values = java.util.Map.of(first, 1, second, 2);
        assertEquals(1, values.get(DaoUtil.normalizedMatchCandidate("A~")));
        assertEquals(2, values.get(DaoUtil.normalizedMatchCandidate("b_")));
    }

    @Test
    void keyTypes_distinguishTextComparisonsFromIdentityBasedEquality() {
        for (final Class<?> type : List.of(char.class, Character.class, String.class, StringBuilder.class, StringBuffer.class, CharSequence.class)) {
            assertTrue(DaoUtil.isTextKeyType(type), type::getName);
        }
        for (final Class<?> type : List.of(StringBuilder.class, StringBuffer.class, AtomicBoolean.class, AtomicLong.class, AtomicInteger.class)) {
            assertTrue(DaoUtil.hasIdentityKeyType(type), type::getName);
        }
        assertFalse(DaoUtil.isTextKeyType(AtomicInteger.class));
        assertFalse(DaoUtil.hasIdentityKeyType(String.class));
    }

    @ParameterizedTest
    @MethodSource("mutableScalarIds")
    void distinctIds_comparesMutableValuesButBindsTheFirstInstance(final String name, final Object first, final Object equal, final Object other) {
        final var ids = DaoUtil.distinctIds(List.of(first, equal, other), List.of(name), ParserUtil.getBeanInfo(ScalarIds.class));
        assertEquals(2, ids.size());
        final var parameters = ids.condition(0, ids.size()).parameters();
        assertEquals(2, parameters.size());
        assertSame(first, assertInstanceOf(DaoUtil.TypedParameter.class, parameters.getFirst()).value());
        assertSame(other, assertInstanceOf(DaoUtil.TypedParameter.class, parameters.getLast()).value());
    }

    private static Stream<Arguments> mutableScalarIds() {
        return Stream.of(Arguments.of("text", new StringBuilder("a"), new StringBuilder("a"), new StringBuilder("b")),
                Arguments.of("number", new AtomicInteger(3), new AtomicInteger(3), new AtomicInteger(4)),
                Arguments.of("sequence", new AtomicLong(3), new AtomicLong(3), new AtomicLong(4)),
                Arguments.of("enabled", new Flag(true), new Flag(true), new Flag(false)));
    }

    @Test
    void distinctIds_requiresACompatibleMappingForScalarIdsThatHaveBeanAccessors() {
        final List<Flag> flags = List.of(new Flag(true));
        final var info = ParserUtil.getBeanInfo(ScalarIds.class);
        assertTrue(DaoUtil.hasIdentityKeyType(Flag.class));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(flags, List.of("enabled"), null));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(flags, List.of("text"), info));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(flags, List.of("time"), info));
    }

    @Test
    void distinctIds_doesNotEquateTypedAndUntypedBindingsForTheSameCompositeValues() {
        final Key key = new Key(new StringBuilder("A"), new AtomicInteger(1));
        final List<String> names = List.of("code", "version");
        final var typed = DaoUtil.distinctIds(List.of(key), names, ParserUtil.getBeanInfo(Key.class));
        final var untyped = DaoUtil.distinctIds(List.of(key), names, null);

        assertEquals(1, typed.size());
        assertEquals(1, untyped.size());
        assertNotEquals(typed, untyped);
        assertNotEquals(untyped, typed);
    }

    @Test
    void matchKey_keepsOriginalBindingsButComparesSnapshotsOfMutableComponents() {
        final var info = ParserUtil.getBeanInfo(Key.class);
        final PropInfo[] props = { info.getPropInfo("code"), info.getPropInfo("version") };
        final StringBuilder code = new StringBuilder("Müller");
        final AtomicInteger version = new AtomicInteger(7);
        final Object key = DaoUtil.matchKey(new Key(code, version), props);
        final Object same = DaoUtil.matchKey(new Key(new StringBuilder("Müller"), new AtomicInteger(7)), props.clone());
        assertEquals("[Müller, 7]", key.toString());
        assertSame(code, DaoUtil.matchValue(key, 0));
        assertSame(version, DaoUtil.matchValue(key, 1));

        code.append('x');
        version.incrementAndGet();
        assertEquals(same, key);
        assertEquals(same.hashCode(), key.hashCode());
        assertNotEquals(key, DaoUtil.matchKey(new Key(code, version), props));

        final Function<Object, Object> hint = DaoUtil.matchHintForBatch(List.of(key), true);
        assertEquals(hint.apply("Müller"), hint.apply("Myller"));
        assertNotEquals(DaoUtil.normalizedMatchCandidate("Müller"), DaoUtil.normalizedMatchCandidate("Myller"));
    }

    @Test
    @SuppressWarnings("deprecation")
    void compositeId_copiesOnlyMutableComponentsAndNormalizesInPropertyOrder() {
        final StringBuffer code = new StringBuffer("Œuf");
        final AtomicLong version = new AtomicLong(5);
        final Seid id = Seid.of("item").set("version", version).set("code", code);
        final Seid copy = (Seid) DaoUtil.valueKey(id);
        assertNotSame(id, copy);
        assertSame(code, id.get("code"));
        assertSame(version, id.get("version"));
        code.setLength(0);
        version.incrementAndGet();
        assertEquals("Œuf", copy.get("code"));
        assertEquals(5L, (Object) copy.get("version"));
        assertSame(copy, DaoUtil.valueKey(copy));

        final List<String> names = List.of("code", "version");
        final var info = ParserUtil.getBeanInfo(Key.class);
        final Object row = DaoUtil.matchKey(new Key(new StringBuilder("oeuf"), new AtomicLong(5)),
                new PropInfo[] { info.getPropInfo("code"), info.getPropInfo("version") });
        assertEquals(DaoUtil.normalizedMatchKey(copy, names, DaoUtil::normalizedMatchCandidate),
                DaoUtil.normalizedMatchKey(row, names, DaoUtil::normalizedMatchCandidate));
    }

    @Test
    void enumKeys_useTheirDeclaredNamesEvenWithOverriddenToString() {
        for (final Enum<?> key : List.of(Label.GRÜN, Color.GRÜN)) {
            final Function<Object, Object> hint = DaoUtil.matchHintForBatch(List.of(key), false);
            assertTrue(DaoUtil.mayMatchOutsideHint(key.getDeclaringClass()));
            assertTrue(DaoUtil.mayHaveKeyAliases(key.getClass()));
            assertEquals(hint.apply("GRYN"), hint.apply(key));
            assertNotEquals(hint.apply(key.toString()), hint.apply(key));
        }

        assertTrue(DaoUtil.mayHaveKeyAliases(Enum.class));
        assertEquals(DaoUtil.normalizedMatchCandidate("monday"), DaoUtil.normalizedMatchCandidate(DayOfWeek.MONDAY));
        assertEquals(DaoUtil.normalizedMatchCandidate("april"), DaoUtil.normalizedMatchCandidate(Month.APRIL));
    }

    @Test
    void diaeresisFolding_appliesOnlyWhenPresentInTheKeys() {
        final var character = DaoUtil.matchHintForBatch(List.of('Ü'), false);
        assertEquals(character.apply('Y'), character.apply('U'));
        final Function<Object, Object> plain = DaoUtil.matchHintForBatch(List.of(DayOfWeek.MONDAY), false);
        assertNotEquals(plain.apply("GRYN"), plain.apply(Label.GRÜN));
        final var nonComposite = DaoUtil.matchHintForBatch(List.of(Wrapper.of("Ü"), 1L), true);
        assertNotEquals(nonComposite.apply("Y"), nonComposite.apply("U"));
    }

    @Test
    void nordicHintsHandleOverlappingSpellingsOnlyForTheAffectedKeys() {
        final var plain = DaoUtil.matchHintForBatch(List.of("aa", "ae", "a"), false);
        assertNotEquals(plain.apply("a"), plain.apply("aa"));
        assertNotEquals(plain.apply("a"), plain.apply("ae"));

        final var ring = DaoUtil.matchHintForBatch(List.of(List.of("A\u030a", 3)), true);
        assertEquals(ring.apply("Åalborg"), ring.apply("Aaalborg"));
        assertNotEquals(ring.apply("a"), ring.apply("ae"));
        assertNotEquals(ring.apply("Y"), ring.apply("U"));

        final var diaeresis = DaoUtil.matchHintForBatch(List.of('Ä'), false);
        assertEquals(diaeresis.apply("a\u0308"), diaeresis.apply('Æ'));
        assertNotEquals(diaeresis.apply("a"), diaeresis.apply("aa"));
        final var both = DaoUtil.matchHintForBatch(List.of("Ä", "Å", "Ü"), false);
        assertEquals(both.apply("Æ Å Y"), both.apply("Ä AA Ü"));

        // Both decomposed and precomposed spellings can occur in the same batch.
        for (final String spelling : List.of("Ű", "u\u030b")) {
            final var doubleAcute = DaoUtil.matchHintForBatch(List.of(spelling), false);
            assertEquals(doubleAcute.apply("Y"), doubleAcute.apply(spelling));
        }
        final var accented = DaoUtil.matchHintForBatch(List.of("Ǻ"), false);
        assertEquals(accented.apply("aa"), accented.apply("Ǻ"));
    }

    @Test
    void mappedProperty_rejectsTransientValuesBeforeBuildingASqlCondition() {
        final var info = ParserUtil.getBeanInfo(Item.class);
        assertEquals("code", DaoUtil.mappedProperty(info, "code").name);
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> DaoUtil.mappedProperty(info, "computed"));
        assertTrue(failure.getMessage().contains("computed"));
    }

    private static Stream<Arguments> equivalentCandidates() {
        final Instant time = Instant.parse("2025-05-09T01:23:45.123Z");
        return Stream.of(Arguments.of("Œuf", "oeuf"), Arguments.of("α\u0345", "α"), Arguments.of("L·L", "ll"), Arguments.of("カタカナ", "かたかな"),
                Arguments.of("Vienas", "Wienas"), Arguments.of('i', "Y"), Arguments.of("V", "ŵ"), Arguments.of("ȳ", 'I'), Arguments.of("ヵヶ", "かけ"),
                Arguments.of("Ａ−٤", "a4"), Arguments.of("1\u20DD", "1"), Arguments.of("क\u093E", "क"), Arguments.of('A', "a"),
                Arguments.of("\uD83D\uDDD3\uFE0F", "\uD83D\uDDD3"), Arguments.of(Label.GRÜN, "grun"), Arguments.of(new AtomicInteger(4), 4),
                Arguments.of(new AtomicLong(4L), 4L), Arguments.of(new AtomicBoolean(true), true), Arguments.of(new BigDecimal("14.00"), new BigDecimal("14")),
                Arguments.of(-0.0d, 0.0d), Arguments.of(-0.0f, 0.0f), Arguments.of(OffsetTime.parse("01:15:00+03:00"), LocalTime.of(22, 15)),
                Arguments.of(GregorianCalendar.from(time.atZone(ZoneId.of("Asia/Tokyo"))), time),
                Arguments.of(Date.valueOf("2024-02-29"), LocalDate.of(2024, 2, 29)), Arguments.of(Time.valueOf("23:59:00"), LocalTime.of(23, 59)));
    }

    public record ScalarIds(StringBuilder text, AtomicInteger number, AtomicLong sequence, AtomicBoolean enabled, GregorianCalendar time) {
    }

    public static class Flag extends AtomicBoolean {
        private static final long serialVersionUID = 1L;

        public Flag() {
        }

        Flag(final boolean enabled) {
            super(enabled);
        }

        public boolean isEnabled() {
            return get();
        }

        public void setEnabled(final boolean enabled) {
            set(enabled);
        }
    }

    public record Key(StringBuilder code, Number version) {
    }

    @Data
    public static class Item {
        private String code;
        @Transient
        private String computed;
    }

    private enum Color {
        GRÜN {
            @Override
            public String toString() {
                return "green";
            }
        }
    }

    private enum Label implements CharSequence {
        GRÜN;

        @Override
        public int length() {
            return name().length();
        }

        @Override
        public char charAt(final int index) {
            return name().charAt(index);
        }

        @Override
        public CharSequence subSequence(final int start, final int end) {
            return name().subSequence(start, end);
        }

        @Override
        public String toString() {
            return "green";
        }
    }
}
