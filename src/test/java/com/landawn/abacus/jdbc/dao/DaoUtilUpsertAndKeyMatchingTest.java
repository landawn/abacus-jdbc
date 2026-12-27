package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.sql.Blob;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.Month;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Entity;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JsonXmlCreator;
import com.landawn.abacus.annotation.JsonXmlValue;
import com.landawn.abacus.annotation.Transient;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.type.AbstractType;
import com.landawn.abacus.type.ObjectType;
import com.landawn.abacus.type.TypeFactory;
import com.landawn.abacus.util.EnumType;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Seid;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Wrapper;
import com.landawn.abacus.util.u.Optional;

import lombok.Data;

/**
 * Tests for {@link DaoUtil}'s upsert execution, typed SQL parameter binding, match-key comparison,
 * missing-key probing, and alias/collation candidate normalization.
 */
public class DaoUtilUpsertAndKeyMatchingTest extends TestBase {

    @BeforeAll
    static void registerProbingScalarType() {
        TypeFactory.registerType(ProbingScalar.class, new ProbingScalarType());
    }

    // ==================== Missing-Key Verification ====================

    @Test
    void missingKeyChecksDiscardEmptyRangesAndCheckBothSidesOfAHiddenMatch() throws SQLException {
        final List<Integer> keys = IntStream.range(0, 64).boxed().toList();
        final List<Integer> probes = new ArrayList<>();
        final List<Integer> hits = new ArrayList<>();

        DaoUtil.verifyMissingKeys(keys, group -> {
            probes.add(group.size());
            return false;
        }, hits::add);
        assertEquals(List.of(64), probes);
        assertTrue(hits.isEmpty());

        probes.clear();
        DaoUtil.verifyMissingKeys(keys, group -> {
            probes.add(group.size());
            return group.contains(7) || group.contains(47);
        }, key -> {
            if (key == 7 || key == 47) {
                hits.add(key);
            }
        });
        assertEquals(List.of(7, 47), hits);
        assertTrue(probes.size() < keys.size() / 2);

        DaoUtil.verifyMissingKeys(List.<Integer> of(), group -> {
            throw new AssertionError("Unexpected lookup for empty input");
        }, hits::add);
        assertEquals(List.of(7, 47), hits);
    }

    @Test
    void missingKeyChecksStopAtTheFirstSqlFailure() {
        final SQLException cause = new SQLException("individual lookup");
        final List<String> lookedUp = new ArrayList<>();
        assertSame(cause, assertThrows(SQLException.class, () -> DaoUtil.verifyMissingKeys(List.of("first", "second"), group -> true, key -> {
            lookedUp.add(key);
            throw cause;
        })));
        assertEquals(List.of("first"), lookedUp);

        assertSame(cause, assertThrows(SQLException.class, () -> DaoUtil.verifyMissingKeys(List.of("third", "fourth"), group -> {
            throw cause;
        }, lookedUp::add)));
        assertEquals(List.of("first"), lookedUp);
    }

    // ==================== Match Candidate Normalization & Key Alias Hints ====================

    @Test
    void timestampPrecisionAndCollationNeedSqlConfirmationEvenForDifferentHints() {
        for (final Class<?> type : List.of(Timestamp.class, java.util.Date.class, GregorianCalendar.class, Instant.class, OffsetDateTime.class,
                ZonedDateTime.class, LocalDateTime.class, LocalTime.class, OffsetTime.class, String.class, StringBuilder.class, char.class, CharSequence.class,
                byte[].class, URI.class)) {
            assertTrue(DaoUtil.mayMatchOutsideHint(type), type.getName());
            assertTrue(DaoUtil.mayHaveKeyAliases(type), type.getName());
        }

        for (final Class<?> type : List.of(BigDecimal.class, Double.class, float.class)) {
            assertFalse(DaoUtil.mayMatchOutsideHint(type), type.getName());
            assertTrue(DaoUtil.mayHaveKeyAliases(type), type.getName());
        }

        for (final Class<?> type : List.of(int.class, Long.class, UUID.class, BigInteger.class, LocalDate.class)) {
            assertFalse(DaoUtil.mayMatchOutsideHint(type), type.getName());
            assertFalse(DaoUtil.mayHaveKeyAliases(type), type.getName());
        }
    }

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
    void sameInstantAcrossZonesKeepsItsNanosecondsInTheComparisonHint() {
        final Instant instant = Instant.parse("2025-01-15T23:59:59.123456789Z");
        final LocalDateTime expected = LocalDateTime.ofInstant(instant, ZoneId.systemDefault());

        assertEquals(expected, DaoUtil.normalizedMatchCandidate(instant.atOffset(ZoneOffset.ofHours(5))));
        assertEquals(expected, DaoUtil.normalizedMatchCandidate(instant.atZone(ZoneId.of("America/New_York"))));
        assertEquals(expected, DaoUtil.normalizedMatchCandidate(Timestamp.from(instant)));
        assertNotEquals(expected, DaoUtil.normalizedMatchCandidate(Timestamp.from(instant.minusNanos(1))));
        assertEquals(DaoUtil.normalizedMatchCandidate(Instant.ofEpochMilli(instant.toEpochMilli())),
                DaoUtil.normalizedMatchCandidate(java.util.Date.from(instant)));
    }

    @Test
    void extremeInstantsRemainComparableWithoutLocalDateOrMillisecondOverflow() {
        assertEquals(Instant.MIN, DaoUtil.normalizedMatchCandidate(Instant.MIN));
        assertEquals(Instant.MAX, DaoUtil.normalizedMatchCandidate(Instant.MAX));
    }

    @Test
    void textHintsAgreeAcrossLatinAndUnicodeKeysAndCheckHashCollisions() {
        final Object latin = DaoUtil.normalizedMatchCandidate("CA-F\u00c9 \u00e6\u00df");
        final Object unicode = DaoUtil.normalizedMatchCandidate("cafe\u0301AeSS");
        assertEquals(latin, unicode);
        assertEquals(unicode, latin);
        assertEquals(latin.hashCode(), unicode.hashCode());
        assertEquals(latin, DaoUtil.normalizedMatchCandidate("cafeaess"));
        assertEquals(DaoUtil.normalizedMatchCandidate("i"), DaoUtil.normalizedMatchCandidate('I'));

        final Object first = DaoUtil.normalizedMatchCandidate("an");
        final Object second = DaoUtil.normalizedMatchCandidate("c0");
        assertEquals(first.hashCode(), second.hashCode());
        assertNotEquals(first, second);
        final Map<Object, Integer> hints = Map.of(first, 1, second, 2);
        assertEquals(1, hints.get(DaoUtil.normalizedMatchCandidate("A-N")));
        assertEquals(2, hints.get(DaoUtil.normalizedMatchCandidate("C0")));
    }

    @Test
    void collidingTextHashesDoNotMergeDifferentKeys() {
        final Object first = DaoUtil.normalizedMatchCandidate("a~");
        final Object second = DaoUtil.normalizedMatchCandidate("b_");
        assertEquals(first.hashCode(), second.hashCode());
        assertNotEquals(first, second);
        assertNotEquals(first, "a~");
        final var values = Map.of(first, 1, second, 2);
        assertEquals(1, values.get(DaoUtil.normalizedMatchCandidate("A~")));
        assertEquals(2, values.get(DaoUtil.normalizedMatchCandidate("b_")));
    }

    @Test
    void textHintsIncludeCompatibilityFormsAndLatinLettersThatDoNotDecompose() {
        for (final String alias : List.of("\u00d8", "\u00f8", "\u01ff", "\uff2f", "\u00ba")) {
            final Object exact = DaoUtil.normalizedMatchCandidate("code-o");
            final Object alternate = DaoUtil.normalizedMatchCandidate("code-" + alias);
            assertEquals(exact, alternate, alias);
            assertEquals(exact.hashCode(), alternate.hashCode(), alias);
        }

        final Object text = DaoUtil.normalizedMatchCandidate("DDHLL IJ 123");
        final Object alternate = DaoUtil.normalizedMatchCandidate("\u00d0\u0111\u0127\u0142\u013f \u0133 \u2460\u00b2\u0663");
        assertEquals(text, alternate);
        assertEquals(text.hashCode(), alternate.hashCode());
    }

    @Test
    void kanaHintsIncludeDifferencesInScriptWidthSizeAndVoicing() {
        final Object full = DaoUtil.normalizedMatchCandidate("あいうえおつやゆよわかけ");
        assertEquals(full, DaoUtil.normalizedMatchCandidate("ァィゥェォッャュョヮヵヶ"));
        assertEquals(full, DaoUtil.normalizedMatchCandidate("ｱｲｳｴｵﾂﾔﾕﾖﾜｶﾞｹﾞ"));
        assertNotEquals(full, DaoUtil.normalizedMatchCandidate("あいうえおつやゆよわかこ"));
    }

    @Test
    void collidingTextHintsHaveAnOrderingConsistentWithFoldedEquality() {
        final Map<Object, Integer> ordered = new TreeMap<>();
        final Map<Object, Integer> hashed = HashMap.newHashMap(256);
        final int hash = "an".repeat(8).hashCode();
        for (int i = 0; i < 256; i++) {
            final StringBuilder text = new StringBuilder();
            for (int bit = 0; bit < 8; bit++) {
                text.append((i & (1 << bit)) == 0 ? "AN" : "C0");
            }
            final Object hint = DaoUtil.normalizedMatchCandidate(text.toString());
            assertEquals(hash, hint.hashCode());
            assertNull(ordered.put(hint, i));
            assertNull(hashed.put(hint, i));
        }

        for (int i = 0; i < 256; i++) {
            final StringBuilder alias = new StringBuilder();
            for (int bit = 0; bit < 8; bit++) {
                alias.append((i & (1 << bit)) == 0 ? "a\u0301n" : "c-0");
            }
            final Object hint = DaoUtil.normalizedMatchCandidate(alias.toString());
            assertEquals(i, ordered.get(hint));
            assertEquals(i, hashed.get(hint));
        }
    }

    @Test
    void extraTextHintsApplyOnlyToBatchesWithPotentiallyEquivalentSpellings() {
        final var ascii = DaoUtil.matchHintForBatch(List.of("Y", "U"), false);
        assertNotEquals(ascii.apply("Y"), ascii.apply("U"));

        for (final Object key : List.of(Seid.of("a", 1, "b", "\u00dc"), Tuple.of(1, "\u00fc"), Wrapper.of(new Object[] { 1, "U\u0308" }),
                List.of(1, 2, 3, '\u00dc'))) {
            final var hint = DaoUtil.matchHintForBatch(List.of(key, key), true);
            assertEquals(hint.apply("Y"), hint.apply("\u00fc"));
            assertEquals(hint.apply('y'), hint.apply("U\u0308"));
            assertEquals(hint.apply(new StringBuilder("Y")), hint.apply(new StringBuffer("\u00dc")));
            assertEquals(1L, hint.apply(1L));
            assertNull(hint.apply(null));
        }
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

        for (final String spelling : List.of("Ű", "u\u030b")) {
            final var doubleAcute = DaoUtil.matchHintForBatch(List.of(spelling), false);
            assertEquals(doubleAcute.apply("Y"), doubleAcute.apply(spelling));
        }
        final var accented = DaoUtil.matchHintForBatch(List.of("Ǻ"), false);
        assertEquals(accented.apply("aa"), accented.apply("Ǻ"));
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
        // The enum's own type reads the codes once when it is created. The outage has to start after that.
        assertNotNull(N.typeOf(Unavailable.class));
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

    @Test
    void matchHintForBatch_handlesStringBuilderAndStringBuffer() {
        final var hint = DaoUtil.matchHintForBatch(List.of(new StringBuilder("ü"), new StringBuilder("y")), false);
        assertEquals(hint.apply(new StringBuilder("ü")), hint.apply(new StringBuilder("y")));

        final var bufHint = DaoUtil.matchHintForBatch(List.of(List.of(new StringBuffer("å")), List.of(new StringBuffer("aa"))), true);
        assertEquals(bufHint.apply(new StringBuffer("å")), bufHint.apply(new StringBuffer("aa")));
    }

    @Test
    void matchHintForBatch_singleKeyDiaeresisFolding() {
        final Function<Object, Object> singleUmlaut = DaoUtil.matchHintForBatch(List.of("Ü"), false);
        assertEquals(singleUmlaut.apply("Y"), singleUmlaut.apply("Ü"));
        assertEquals(singleUmlaut.apply("y"), singleUmlaut.apply("u"));

        final Function<Object, Object> singleCharUmlaut = DaoUtil.matchHintForBatch(List.of('\u00fc'), false);
        assertEquals(singleCharUmlaut.apply("Y"), singleCharUmlaut.apply("u"));

        final Function<Object, Object> singleDecomposed = DaoUtil.matchHintForBatch(List.of("U\u0308"), false);
        assertEquals(singleDecomposed.apply("Y"), singleDecomposed.apply("U"));

        final Function<Object, Object> plain = DaoUtil.matchHintForBatch(List.of("abc"), false);
        assertNotEquals(plain.apply("Y"), plain.apply("U"));
    }

    @Test
    void mayHaveKeyAliasesForAndMayMatchOutsideHintFor_respectsCustomType() {
        final BeanInfo info = ParserUtil.getBeanInfo(CustomTypedKeysBean.class);
        for (final String custom : List.of("customInt", "customLong", "customUuid", "customDate", "customDecimal")) {
            assertTrue(DaoUtil.mayHaveKeyAliasesFor(info.getPropInfo(custom)), custom);
            assertTrue(DaoUtil.mayMatchOutsideHintFor(info.getPropInfo(custom)), custom);
        }
        for (final String plain : List.of("plainInt", "plainLong", "plainUuid", "plainDate")) {
            assertFalse(DaoUtil.mayHaveKeyAliasesFor(info.getPropInfo(plain)), plain);
            assertFalse(DaoUtil.mayMatchOutsideHintFor(info.getPropInfo(plain)), plain);
        }
        assertTrue(DaoUtil.mayHaveKeyAliasesFor(info.getPropInfo("plainDecimal")));
        assertFalse(DaoUtil.mayMatchOutsideHintFor(info.getPropInfo("plainDecimal")));
    }

    @Test
    void mayHaveKeyAliasesMayMatchOutsideHintAndScalarIdAccessors() {
        // Standard exact types -> false
        for (final Class<?> exact : List.of(boolean.class, Boolean.class, byte.class, Byte.class, short.class, Short.class, int.class, Integer.class,
                long.class, Long.class, BigInteger.class, UUID.class, LocalDate.class, AtomicInteger.class, AtomicLong.class, AtomicBoolean.class)) {
            assertFalse(DaoUtil.mayHaveKeyAliases(exact), "Expected exact (no aliases) for " + exact);
        }

        // Enum names, like other text keys, are compared using the column's collation.
        for (final Class<?> aliasable : Arrays.<Class<?>> asList(byte[].class, BigDecimal.class, CustomBigDecimal.class, CustomScalarId.class, Enum.class,
                SampleEnum.class, String.class, OffsetDateTime.class, null)) {
            assertTrue(DaoUtil.mayHaveKeyAliases(aliasable), "Expected aliasable for " + aliasable);
        }

        assertTrue(DaoUtil.mayMatchOutsideHint(URI.class));
        assertTrue(DaoUtil.mayMatchOutsideHint(byte[].class));
        assertTrue(DaoUtil.mayMatchOutsideHint(CustomBigDecimal.class));
        assertTrue(DaoUtil.mayMatchOutsideHint(Enum.class));
        assertTrue(DaoUtil.mayMatchOutsideHint(null));
        assertFalse(DaoUtil.mayMatchOutsideHint(BigDecimal.class));
        assertFalse(DaoUtil.mayMatchOutsideHint(float.class));
        assertFalse(DaoUtil.mayMatchOutsideHint(Float.class));
        assertFalse(DaoUtil.mayMatchOutsideHint(double.class));
        assertFalse(DaoUtil.mayMatchOutsideHint(Double.class));

        // isScalarIdWithAccessors recognizes scalar JDBC types that also expose JavaBean accessors (Calendar & AtomicBoolean subclasses)
        assertTrue(DaoUtil.isScalarIdWithAccessors(CustomAtomicBoolean.class));
        assertTrue(DaoUtil.isScalarIdWithAccessors(AtomicBoolean.class));
        assertTrue(DaoUtil.isScalarIdWithAccessors(Calendar.class));
        assertTrue(DaoUtil.isScalarIdWithAccessors(GregorianCalendar.class));
        assertFalse(DaoUtil.isScalarIdWithAccessors(AtomicInteger.class));
        assertFalse(DaoUtil.isScalarIdWithAccessors(AtomicLong.class));
        assertFalse(DaoUtil.isScalarIdWithAccessors(StringBuilder.class));
        assertFalse(DaoUtil.isScalarIdWithAccessors(String.class));
        assertFalse(DaoUtil.isScalarIdWithAccessors(null));
    }

    // ==================== Identity Key Types, distinctIds, matchKey & mappedProperty ====================

    @Test
    void keyTypes_distinguishIdentityBasedEquality() {
        for (final Class<?> type : List.of(StringBuilder.class, StringBuffer.class, AtomicBoolean.class, AtomicLong.class, AtomicInteger.class)) {
            assertTrue(DaoUtil.hasIdentityKeyType(type), type::getName);
        }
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
    void mappedProperty_rejectsTransientValuesBeforeBuildingASqlCondition() {
        final var info = ParserUtil.getBeanInfo(TransientItem.class);
        assertEquals("code", DaoUtil.mappedProperty(info, "code").name);
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> DaoUtil.mappedProperty(info, "computed"));
        assertTrue(failure.getMessage().contains("computed"));
    }

    @Test
    void rowIdKeyMatchesMappedIdKeyForAllIdTypes() {
        final BeanInfo compInfo = ParserUtil.getBeanInfo(CompositeKeyRow.class);
        final PropInfo[] compProps = { compInfo.getPropInfo("code"), compInfo.getPropInfo("line") };
        final CompositeKeyRow compRow = new CompositeKeyRow("abc", 2, null);
        final Object rkComp = DaoUtil.rowIdKey(compRow, compProps);
        final Object mkComp = DaoUtil.mappedIdKey(new Object[] { "abc", 2 });
        assertEquals(rkComp, mkComp);
        assertEquals(rkComp.hashCode(), mkComp.hashCode());

        final BeanInfo sbInfo = ParserUtil.getBeanInfo(StringBuilderIdRow.class);
        final StringBuilderIdRow sbRow = new StringBuilderIdRow(new StringBuilder("abc"), "x");
        final Object rkSb = DaoUtil.rowIdKey(sbRow, new PropInfo[] { sbInfo.getPropInfo("id") });
        final Object mkSb = DaoUtil.mappedIdKey(new Object[] { "abc" });
        assertEquals(rkSb, mkSb);
        assertEquals(rkSb.hashCode(), mkSb.hashCode());

        final BeanInfo aiInfo = ParserUtil.getBeanInfo(AtomicIntIdRow.class);
        final AtomicIntIdRow aiRow = new AtomicIntIdRow();
        aiRow.id = new AtomicInteger(42);
        assertEquals(DaoUtil.rowIdKey(aiRow, new PropInfo[] { aiInfo.getPropInfo("id") }), DaoUtil.mappedIdKey(new Object[] { 42 }));

        final BeanInfo alInfo = ParserUtil.getBeanInfo(AtomicLongIdRow.class);
        final AtomicLongIdRow alRow = new AtomicLongIdRow();
        alRow.id = new AtomicLong(99L);
        assertEquals(DaoUtil.rowIdKey(alRow, new PropInfo[] { alInfo.getPropInfo("id") }), DaoUtil.mappedIdKey(new Object[] { 99L }));

        final BeanInfo abInfo = ParserUtil.getBeanInfo(AtomicBoolIdRow.class);
        final AtomicBoolIdRow abRow = new AtomicBoolIdRow();
        abRow.id = new AtomicBoolean(true);
        assertEquals(DaoUtil.rowIdKey(abRow, new PropInfo[] { abInfo.getPropInfo("id") }), DaoUtil.mappedIdKey(new Object[] { true }));

        final BeanInfo baInfo = ParserUtil.getBeanInfo(ByteArrayIdRow.class);
        final ByteArrayIdRow baRow = new ByteArrayIdRow();
        baRow.id = new byte[] { 1, 2, 3 };
        final Object rkBa = DaoUtil.rowIdKey(baRow, new PropInfo[] { baInfo.getPropInfo("id") });
        final Object mkBa = DaoUtil.mappedIdKey(new Object[] { new byte[] { 1, 2, 3 } });
        assertEquals(rkBa, mkBa);
        assertEquals(rkBa.hashCode(), mkBa.hashCode());
    }

    // ==================== TypedParameter & typedAllEqual ====================

    @Test
    void distinctCompositeKeysCompareTheBindingAsWellAsTheJavaValue() throws SQLException {
        final OrdinalKey byOrdinal = new OrdinalKey(4L, Code.SECOND);
        final NameKey byName = new NameKey(4L, Code.SECOND);
        final AnotherNameKey sameName = new AnotherNameKey(4L, Code.SECOND);
        final DaoUtil.LookupIds keys = DaoUtil.distinctIds(List.of(byOrdinal, byName, byOrdinal, sameName), List.of("id", "code"),
                ParserUtil.getBeanInfo(TypedRow.class));
        assertEquals(2, keys.size());

        final List<Object> params = keys.condition(0, 2).parameters();
        assertEquals(4, params.size());
        assertNotEquals(params.get(1), params.get(3));

        try (Connection connection = DriverManager.getConnection("jdbc:h2:mem:");
             PreparedStatement stmt = connection.prepareStatement("SELECT ?, ?")) {
            ((DaoUtil.TypedParameter) params.get(1)).setTo(stmt, 1);
            ((DaoUtil.TypedParameter) params.get(3)).setTo(stmt, 2);
            try (ResultSet rs = stmt.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(1, rs.getObject(1));
                assertEquals("SECOND", rs.getObject(2));
            }
        }
    }

    @Test
    void equalByteArrayContentIsEqualWithTheSameHashAndString() {
        final Object a = DaoUtil.TypedParameter.of(new byte[] { 1, 2, 3 }, prop("data"));
        final Object b = DaoUtil.TypedParameter.of(new byte[] { 1, 2, 3 }, prop("data"));

        assertTrue(a instanceof DaoUtil.TypedParameter);
        assertEquals(a, b);
        assertEquals(b, a);
        assertEquals(a.hashCode(), b.hashCode());
        assertEquals(a.toString(), b.toString());
        assertEquals(Arrays.toString(new byte[] { 1, 2, 3 }), a.toString());
    }

    @Test
    void differentByteArrayContentIsNotEqual() {
        final Object a = DaoUtil.TypedParameter.of(new byte[] { 1, 2, 3 }, prop("data"));
        final Object b = DaoUtil.TypedParameter.of(new byte[] { 1, 2, 4 }, prop("data"));

        assertNotEquals(a, b);
        assertNotEquals(a.toString(), b.toString());
    }

    @Test
    void scalarNullAndTypeAwareEquality() {
        final Object one = DaoUtil.TypedParameter.of(1L, prop("id"));

        assertEquals(one, DaoUtil.TypedParameter.of(1L, prop("id")));
        assertEquals(one.hashCode(), DaoUtil.TypedParameter.of(1L, prop("id")).hashCode());
        assertEquals("1", one.toString());
        assertNotEquals(one, DaoUtil.TypedParameter.of(2L, prop("id")));
        assertNotEquals(one, 1L);
        assertFalse(one.equals(null));
        assertEquals(one, one);

        final Object nullId = DaoUtil.TypedParameter.of(null, prop("id"));
        final Object nullCode = DaoUtil.TypedParameter.of(null, prop("code"));

        assertEquals(nullId, DaoUtil.TypedParameter.of(null, prop("id")));
        assertEquals(nullId.hashCode(), DaoUtil.TypedParameter.of(null, prop("id")).hashCode());
        assertEquals("null", nullId.toString());
        assertNotEquals(nullId, nullCode);
    }

    @Test
    void valueOfAnotherClassIsNotWrapped() {
        assertSame("x", DaoUtil.TypedParameter.of("x", prop("id")));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.TypedParameter.of(1L, null));
    }

    @Test
    void upsertBindsEachMatchPropertyOnceAcrossAliases() {
        final TypedRow row = new TypedRow();
        row.setCode("first");
        row.setId(7L);
        final LinkedHashSet<String> matched = new LinkedHashSet<>();

        final Condition condition = DaoUtil.typedAllEqual(row, List.of("CODE", "id", "code", "id"), TypedRow.class, matched);

        assertEquals(List.of("code", "id"), List.copyOf(matched));
        assertEquals(List.of("first", 7L), condition.parameters().stream().map(parameter -> ((DaoUtil.TypedParameter) parameter).value()).toList());
    }

    @Test
    void typedAllEqualResolvesAgainstTheTargetEntityClass() {
        final SubTypedRow entity = new SubTypedRow();
        entity.setCode("c1");
        entity.setExtra("e1");

        final Condition cond = DaoUtil.typedAllEqual(entity, List.of("CODE"), TypedRow.class);
        assertTrue(cond.toString().contains("code"), cond.toString());
        assertEquals("c1", ((DaoUtil.TypedParameter) cond.parameters().get(0)).value());

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> DaoUtil.typedAllEqual(entity, List.of("extra"), TypedRow.class));
        assertTrue(failure.getMessage().contains("extra"), failure.getMessage());

        assertEquals("e1", ((DaoUtil.TypedParameter) DaoUtil.typedAllEqual(entity, List.of("extra"), null).parameters().get(0)).value());

        final BeanInfo rowInfo = ParserUtil.getBeanInfo(TypedRow.class);
        assertNull(rowInfo.getPropInfo("extra"));
    }

    @Test
    void typedAllEqual_deduplicatesAlternateSpellingsWhenResolvedPropNamesNull() {
        final CountingGetterRow row = new CountingGetterRow();
        final Condition cond = DaoUtil.typedAllEqual(row, List.of("CODE", "code"), CountingGetterRow.class);
        assertEquals(1, row.codeReads);
        assertEquals(1, cond.parameters().size());
    }

    @Test
    void streamOfABuiltInObjectTypedPropertyIsBoundAsAStream() throws SQLException {
        final PropInfo objectProp = streamProp("payload");
        final PropInfo closeableProp = streamProp("resource");
        final PropInfo readableProp = streamProp("text");

        assertSame(ObjectType.class, objectProp.dbType.getClass());
        assertSame(ObjectType.class, closeableProp.dbType.getClass());
        assertSame(ObjectType.class, readableProp.dbType.getClass());
        assertNotSame(objectProp.dbType, closeableProp.dbType);
        assertNotSame(objectProp.dbType, readableProp.dbType);

        final InputStream in = new ByteArrayInputStream(new byte[] { 1, 2 });
        final InputStream anonymousIn = new InputStream() {
            @Override
            public int read() {
                return -1;
            }
        };
        final Reader reader = new StringReader("text");

        for (final PropInfo propInfo : List.of(objectProp, closeableProp)) {
            for (final InputStream stream : List.of(in, anonymousIn)) {
                final Object parameter = DaoUtil.TypedParameter.of(stream, propInfo);
                final PreparedStatement stmt = bind(parameter);

                assertSame(stream, ((DaoUtil.TypedParameter) parameter).value(), propInfo.name);
                verify(stmt).setBinaryStream(3, stream);
                Mockito.verifyNoMoreInteractions(stmt);
            }
        }

        for (final PropInfo propInfo : List.of(objectProp, closeableProp, readableProp)) {
            final Object parameter = DaoUtil.TypedParameter.of(reader, propInfo);
            final PreparedStatement stmt = bind(parameter);

            assertSame(reader, ((DaoUtil.TypedParameter) parameter).value(), propInfo.name);
            verify(stmt).setCharacterStream(3, reader);
            Mockito.verifyNoMoreInteractions(stmt);
        }

        assertEquals(DaoUtil.TypedParameter.of(in, objectProp), DaoUtil.TypedParameter.of(in, closeableProp));
        assertEquals(DaoUtil.TypedParameter.of(reader, objectProp), DaoUtil.TypedParameter.of(reader, readableProp));
        assertNotEquals(DaoUtil.TypedParameter.of(in, objectProp), DaoUtil.TypedParameter.of("plain", objectProp));
    }

    @Test
    void otherValueOfABuiltInObjectTypedPropertyKeepsTheObjectBinding() throws SQLException {
        final PreparedStatement stmt = bind(DaoUtil.TypedParameter.of("plain", streamProp("payload")));

        verify(stmt).setObject(3, "plain");
        verify(stmt, Mockito.never()).setBinaryStream(ArgumentMatchers.anyInt(), ArgumentMatchers.any(InputStream.class));
        verify(stmt, Mockito.never()).setCharacterStream(ArgumentMatchers.anyInt(), ArgumentMatchers.any(Reader.class));

        assertTrue(DaoUtil.TypedParameter.of(null, streamProp("payload")) instanceof DaoUtil.TypedParameter);
        assertTrue(DaoUtil.TypedParameter.of(null, streamProp("resource")) instanceof DaoUtil.TypedParameter);
    }

    @Test
    void streamOfAPropertyWithACustomTypeKeepsTheCustomBinding() throws SQLException {
        final PropInfo encodedProp = streamProp("encoded");
        assertSame(EncodedObjectType.class, encodedProp.dbType.getClass());

        final InputStream in = new ByteArrayInputStream(new byte[] { 1 });
        PreparedStatement stmt = bind(DaoUtil.TypedParameter.of(in, encodedProp));

        verify(stmt).setString(3, "encoded:ByteArrayInputStream");
        Mockito.verifyNoMoreInteractions(stmt);

        stmt = bind(DaoUtil.TypedParameter.of(new StringReader("x"), encodedProp));

        verify(stmt).setString(3, "encoded:StringReader");
        Mockito.verifyNoMoreInteractions(stmt);
    }

    @Test
    void streamOfAStreamTypedPropertyIsBoundWithThePropertyType() throws SQLException {
        final InputStream in = new ByteArrayInputStream(new byte[] { 1 });
        final PreparedStatement stmt = bind(DaoUtil.TypedParameter.of(in, streamProp("stream")));

        verify(stmt).setBinaryStream(3, in);
        Mockito.verifyNoMoreInteractions(stmt);
    }

    // ==================== executeUpsert & mergeIgnoredPropNames ====================

    @Test
    public void singleRowUpsertRunsWithoutTransactionWhenDaoHasNoDataSource() throws SQLException {
        final NoSourceDao dao = Mockito.mock(NoSourceDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(null).when(dao).dataSource();
        final Condition cond = Mockito.mock(Condition.class);
        final UpsertItem item = new UpsertItem();
        item.setName("a");

        when(dao.findOnlyOne(cond)).thenReturn(Optional.empty());
        Mockito.doNothing().when(dao).save(item);

        assertSame(item, dao.upsert(item, cond));
        verify(dao).save(item);
    }

    @Test
    public void multiRowUpsertFailsBeforeAnyStatementWhenDaoHasNoDataSource() throws SQLException {
        final NoSourceDao dao = Mockito.mock(NoSourceDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(null).when(dao).dataSource();
        final AtomicBoolean ran = new AtomicBoolean();

        final IllegalStateException e = assertThrows(IllegalStateException.class, () -> DaoUtil.executeUpsert(dao, true, () -> {
            ran.set(true);
            return "done";
        }));
        assertTrue(e.getMessage().contains("dataSource()"), e.getMessage());
        assertFalse(ran.get());

        assertEquals("single", DaoUtil.executeUpsert(dao, false, () -> "single"));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    @SuppressWarnings("deprecation")
    public void batchUpsertOfSeveralEntitiesFailsBeforeAnyStatementWhenDaoHasNoDataSource(final boolean unchecked) {
        final CrudDao<UpsertItem, Long, ?> dao = unchecked ? Mockito.mock(NoSourceUncheckedCrudDao.class, Mockito.CALLS_REAL_METHODS)
                : Mockito.mock(NoSourceCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.doReturn(null).when(dao).dataSource();
        Mockito.doReturn(UpsertItem.class).when(dao).targetEntityClass();
        final UpsertItem first = new UpsertItem();
        first.setId(1L);
        final UpsertItem second = new UpsertItem();
        second.setId(2L);

        assertThrows(IllegalStateException.class, () -> dao.batchUpsert(List.of(first, second)));

        final Set<String> statements = Set.of("list", "exists", "findOnlyOne", "batchInsert", "batchUpdate", "update", "insert", "save");
        for (final Invocation invocation : Mockito.mockingDetails(dao).getInvocations()) {
            assertFalse(statements.contains(invocation.getMethod().getName()), invocation.toString());
        }
    }

    @Test
    public void testMergeIgnoredPropNames_IncludesReadOnlyProperties() {
        final Set<String> ignored = DaoUtil.mergeIgnoredPropNames(ReadOnlyPropEntity.class, List.of("userId"), List.of("name"));

        assertTrue(ignored.contains("userId"));
        assertTrue(ignored.contains("name"));
        assertTrue(ignored.contains("computedSummary"));
        assertTrue(ignored.contains("named"));
    }

    // ==================== Argument Sources & Helpers ====================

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

    private static Stream<Arguments> mutableScalarIds() {
        return Stream.of(Arguments.of("text", new StringBuilder("a"), new StringBuilder("a"), new StringBuilder("b")),
                Arguments.of("number", new AtomicInteger(3), new AtomicInteger(3), new AtomicInteger(4)),
                Arguments.of("sequence", new AtomicLong(3), new AtomicLong(3), new AtomicLong(4)),
                Arguments.of("enabled", new Flag(true), new Flag(true), new Flag(false)));
    }

    private static PropInfo prop(final String name) {
        return ParserUtil.getBeanInfo(TypedRow.class).getPropInfo(name);
    }

    private static PropInfo streamProp(final String name) {
        return ParserUtil.getBeanInfo(StreamRow.class).getPropInfo(name);
    }

    private static PreparedStatement bind(final Object parameter) throws SQLException {
        assertTrue(parameter instanceof DaoUtil.TypedParameter, String.valueOf(parameter));

        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        ((DaoUtil.TypedParameter) parameter).setTo(stmt, 3);
        return stmt;
    }

    // ==================== Shared Fixtures ====================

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
    public static class TransientItem {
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

    public static class Bindings {
        @Type(enumerated = EnumType.ORDINAL)
        public Empty empty;
        @Type(enumerated = EnumType.ORDINAL)
        public Alias aliased;
        @Type(enumerated = EnumType.ORDINAL)
        public Unavailable unavailable;
        @Type(enumerated = EnumType.ORDINAL)
        public Distinct distinct;
        @Type(enumerated = EnumType.ORDINAL)
        public ByteDistinct byteDistinct;
        @Type(enumerated = EnumType.ORDINAL)
        public ProbingEnum probingEnum;
        @Type(enumerated = EnumType.ORDINAL)
        public Code plainOrdinal;
        @Type(enumerated = EnumType.ORDINAL)
        public StringCodeEnum stringCode;
    }

    public enum StringCodeEnum {
        A, B;

        @JsonXmlValue
        public String code() {
            return name().toLowerCase();
        }

        @JsonXmlCreator
        public static StringCodeEnum of(final String code) {
            return "a".equals(code) ? A : B;
        }
    }

    public enum ByteDistinct {
        FIRST, SECOND;

        @JsonXmlValue
        public byte code() {
            return (byte) (ordinal() + 1);
        }

        @JsonXmlCreator
        public static ByteDistinct of(final byte code) {
            return code == 1 ? FIRST : SECOND;
        }
    }

    public static final class ProbingScalar {
        private final String value;

        public ProbingScalar(final String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }
    }

    public static final class ProbingScalarType extends AbstractType<ProbingScalar> {
        static final AtomicBoolean PROBED = new AtomicBoolean();

        public ProbingScalarType() {
            super(ProbingScalar.class.getName());
        }

        @Override
        public Class<ProbingScalar> javaType() {
            return ProbingScalar.class;
        }

        @Override
        public String stringOf(final ProbingScalar x) {
            return x == null ? null : x.value();
        }

        @Override
        public ProbingScalar valueOf(final String str) {
            return str == null ? null : new ProbingScalar(str);
        }

        @Override
        public void set(final PreparedStatement stmt, final int columnIndex, final ProbingScalar x) throws SQLException {
            // Exercise 0-arg boolean/int/long return paths and 3-arg non-integer binding on the probe proxy
            PROBED.set(true);
            assertFalse(stmt.isClosed());
            assertEquals(0, stmt.getFetchSize());
            assertEquals(0L, stmt.getLargeMaxRows());
            stmt.setObject(columnIndex, stringOf(x), Types.VARCHAR);
        }
    }

    public enum ProbingEnum {
        ONLY;

        @JsonXmlValue
        public ProbingScalar code() {
            return new ProbingScalar("only");
        }

        @JsonXmlCreator
        public static ProbingEnum of(final ProbingScalar code) {
            return ONLY;
        }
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

    public static class TypedRow {
        private Long id;
        private String code;
        private byte[] data;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }

        public byte[] getData() {
            return data;
        }

        public void setData(final byte[] data) {
            this.data = data;
        }
    }

    public static class SubTypedRow extends TypedRow {
        private String extra;

        public String getExtra() {
            return extra;
        }

        public void setExtra(final String extra) {
            this.extra = extra;
        }
    }

    public enum Code {
        FIRST, SECOND
    }

    public record OrdinalKey(Long id, @Type(enumerated = EnumType.ORDINAL) Code code) {
    }

    public record NameKey(Long id, Code code) {
    }

    public record AnotherNameKey(Long id, Code code) {
    }

    public static class StreamRow {
        static {
            TypeFactory.registerType(new EncodedObjectType());
        }

        private Object payload;
        private Closeable resource;
        private Readable text;
        private Object encoded;
        private InputStream stream;

        public Object getPayload() {
            return payload;
        }

        public void setPayload(final Object payload) {
            this.payload = payload;
        }

        public Closeable getResource() {
            return resource;
        }

        public void setResource(final Closeable resource) {
            this.resource = resource;
        }

        public Readable getText() {
            return text;
        }

        public void setText(final Readable text) {
            this.text = text;
        }

        @Type(name = "DaoUtilTypedParameterEncodedObject")
        public Object getEncoded() {
            return encoded;
        }

        public void setEncoded(final Object encoded) {
            this.encoded = encoded;
        }

        public InputStream getStream() {
            return stream;
        }

        public void setStream(final InputStream stream) {
            this.stream = stream;
        }
    }

    private static final class EncodedObjectType extends AbstractType<Object> {
        EncodedObjectType() {
            super("DaoUtilTypedParameterEncodedObject");
        }

        @Override
        public Class<Object> javaType() {
            return Object.class;
        }

        @Override
        public String stringOf(final Object x) {
            return x == null ? null : "encoded:" + x.getClass().getSimpleName();
        }

        @Override
        public Object valueOf(final String str) {
            return str;
        }

        @Override
        public void set(final PreparedStatement stmt, final int columnIndex, final Object x) throws SQLException {
            stmt.setString(columnIndex, stringOf(x));
        }
    }

    interface NoSourceDao extends Dao<UpsertItem, NoSourceDao> {
    }

    interface NoSourceCrudDao extends CrudDao<UpsertItem, Long, NoSourceCrudDao> {
    }

    interface NoSourceUncheckedCrudDao extends UncheckedCrudDao<UpsertItem, Long, NoSourceUncheckedCrudDao> {
    }

    public static final class UpsertItem {
        private Long id;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @Entity
    public static final class ReadOnlyPropEntity {
        @Id
        private Long userId;
        private String name;

        public Long getUserId() {
            return userId;
        }

        public void setUserId(final Long userId) {
            this.userId = userId;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public String getComputedSummary() {
            return userId + ":" + name;
        }

        public boolean isNamed() {
            return name != null && !name.isEmpty();
        }
    }

    enum SampleEnum {
        A, B
    }

    static final class CustomBigDecimal extends BigDecimal {
        private static final long serialVersionUID = 1L;

        CustomBigDecimal(final String val) {
            super(val);
        }
    }

    static final class CustomAtomicBoolean extends AtomicBoolean {
        private static final long serialVersionUID = 1L;

        CustomAtomicBoolean(final boolean initialValue) {
            super(initialValue);
        }
    }

    static final class CustomScalarId {
        private final String raw;

        CustomScalarId(final String raw) {
            this.raw = raw;
        }

        @Override
        public String toString() {
            return raw;
        }
    }

    public static class CustomScalarType extends AbstractType<Object> {
        public CustomScalarType() {
            super("DaoUtilUpsertCustomScalar"); // a type name must not be that of another type
        }

        @Override
        public Class<Object> javaType() {
            return Object.class;
        }

        @Override
        public Object get(final ResultSet rs, final int columnIndex) throws SQLException {
            return rs.getObject(columnIndex);
        }

        @Override
        public Object get(final ResultSet rs, final String columnLabel) throws SQLException {
            return rs.getObject(columnLabel);
        }

        @Override
        public void set(final PreparedStatement stmt, final int parameterIndex, final Object x) throws SQLException {
            stmt.setObject(parameterIndex, x);
        }

        @Override
        public String stringOf(final Object x) {
            return x == null ? null : x.toString();
        }

        @Override
        public Object valueOf(final String str) {
            return str;
        }
    }

    public static class CustomTypedKeysBean {
        @Type(clazz = CustomScalarType.class)
        public int customInt;
        public int plainInt;
        @Type(clazz = CustomScalarType.class)
        public Long customLong;
        public Long plainLong;
        @Type(clazz = CustomScalarType.class)
        public UUID customUuid;
        public UUID plainUuid;
        @Type(clazz = CustomScalarType.class)
        public LocalDate customDate;
        public LocalDate plainDate;
        @Type(clazz = CustomScalarType.class)
        public BigDecimal customDecimal;
        public BigDecimal plainDecimal;
    }

    public static class CompositeKeyRow {
        @Id
        public String code;
        @Id
        public int line;
        public Blob payload;

        public CompositeKeyRow() {
        }

        public CompositeKeyRow(final String code, final int line, final Blob payload) {
            this.code = code;
            this.line = line;
            this.payload = payload;
        }
    }

    public static class StringBuilderIdRow {
        @Id
        public StringBuilder id;
        public String name;

        public StringBuilderIdRow() {
        }

        public StringBuilderIdRow(final StringBuilder id, final String name) {
            this.id = id;
            this.name = name;
        }
    }

    public static class AtomicIntIdRow {
        @Id
        public AtomicInteger id;
        public String name;
    }

    public static class AtomicLongIdRow {
        @Id
        public AtomicLong id;
        public String name;
    }

    public static class AtomicBoolIdRow {
        @Id
        public AtomicBoolean id;
        public String name;
    }

    public static class ByteArrayIdRow {
        @Id
        public byte[] id;
        public String name;
    }

    public static class CountingGetterRow {
        int codeReads;
        private String value = "abc";

        public String getCode() {
            codeReads++;
            return value;
        }

        public void setCode(final String code) {
            this.value = code;
        }
    }

    private static final class SubAtomicInteger extends AtomicInteger {
        private static final long serialVersionUID = 1L;
    }

    private static final class SubAtomicLong extends AtomicLong {
        private static final long serialVersionUID = 1L;
    }

    private static final class SubAtomicBoolean extends AtomicBoolean {
        private static final long serialVersionUID = 1L;
    }

    @Test
    void testUpsertMatchPropNamesRequiresMatchingDaoAndCondition() throws SQLException {
        final Dao<?, ?> dao1 = Mockito.mock(Dao.class);
        final Dao<?, ?> dao2 = Mockito.mock(Dao.class);
        final Condition cond1 = Mockito.mock(Condition.class);
        final Condition cond2 = Mockito.mock(Condition.class);

        DaoUtil.withUpsertMatchPropNames(dao1, cond1, List.of("code"), () -> {
            assertEquals(List.of("code"), DaoUtil.upsertMatchPropNames(dao1, cond1));
            assertNull(DaoUtil.upsertMatchPropNames(dao2, cond1));
            assertNull(DaoUtil.upsertMatchPropNames(dao1, cond2));
            return null;
        });
        assertNull(DaoUtil.upsertMatchPropNames(dao1, cond1));
    }

    @Test
    void testTextCandidateEqualsCoversSameRefNonCandidateHashMismatchFoldedMatchAndHashCollision() {
        final Object az = DaoUtil.normalizedMatchCandidate("az");
        final Object azSame = DaoUtil.normalizedMatchCandidate("az");
        final Object azUpper = DaoUtil.normalizedMatchCandidate("AZ");
        final Object hashCollision = DaoUtil.normalizedMatchCandidate("b[");
        final Object differentHash = DaoUtil.normalizedMatchCandidate("xy");

        assertEquals(az.hashCode(), hashCollision.hashCode());
        assertTrue(az.equals(az));
        assertFalse(az.equals("az"));
        assertFalse(az.equals(null));
        assertFalse(az.equals(differentHash));
        assertTrue(az.equals(azSame));
        assertTrue(az.equals(azUpper));
        assertFalse(az.equals(hashCollision));
    }

    @Test
    void testHasIdentityKeyTypeDetectsAtomicSubclasses() {
        assertTrue(DaoUtil.hasIdentityKeyType(SubAtomicInteger.class));
        assertTrue(DaoUtil.hasIdentityKeyType(SubAtomicLong.class));
        assertTrue(DaoUtil.hasIdentityKeyType(SubAtomicBoolean.class));
        assertFalse(DaoUtil.hasIdentityKeyType(String.class));
    }

    @Test
    void testProbeDistinctIntegersCoversByteBindingsAndMultiCallNonIntegerBindings() {
        final BeanInfo info = ParserUtil.getBeanInfo(Bindings.class);
        final PropInfo ordinalProp = info.getPropInfo("plainOrdinal");
        assertFalse(DaoUtil.mayHaveKeyAliasesFor(ordinalProp));
        assertFalse(DaoUtil.mayMatchOutsideHintFor(ordinalProp));

        final PropInfo byteProp = info.getPropInfo("byteDistinct");
        assertFalse(DaoUtil.mayHaveKeyAliasesFor(byteProp));
        assertFalse(DaoUtil.mayMatchOutsideHintFor(byteProp));

        final PropInfo stringCodeProp = info.getPropInfo("stringCode");
        assertTrue(DaoUtil.mayHaveKeyAliasesFor(stringCodeProp));
        assertTrue(DaoUtil.mayMatchOutsideHintFor(stringCodeProp));

        final PropInfo probingProp = info.getPropInfo("probingEnum");
        assertTrue(DaoUtil.mayHaveKeyAliasesFor(probingProp));
        assertTrue(DaoUtil.mayMatchOutsideHintFor(probingProp));
        assertTrue(ProbingScalarType.PROBED.get());
    }

    @Test
    void testTypedEqualWithNullPropInfoLeavesValueUnwrapped() {
        final Condition cond = DaoUtil.typedEqual("name", "Alice", null);
        assertEquals("Alice", ((com.landawn.abacus.query.condition.Equal) cond).propValue());
    }

    @Test
    void testIdValuesKeyEqualsRejectsNonKeyObject() {
        final Object key = DaoUtil.valueKey(new byte[] { 1, 2 });
        assertFalse(key.equals("not-a-key"));
        assertFalse(key.equals(null));
    }

    @Test
    void testIdsToConditionRejectsMixedMapWithNonMapOrEntityId() {
        final BeanInfo info = ParserUtil.getBeanInfo(CompositeKeyRow.class);
        final List<String> idNames = List.of("code", "line");
        final Map<String, Object> validMap = Map.of("code", "a", "line", 1);
        final Object mapAndEntityId = Mockito.mock(Map.class, Mockito.withSettings().extraInterfaces(com.landawn.abacus.util.EntityId.class));

        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(Arrays.asList(validMap, mapAndEntityId), idNames, info));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.distinctIds(Arrays.asList(validMap, "not-a-map"), idNames, info));
    }

    @Test
    void testMergeIgnoredPropNamesWithNullIdAndExtraCollections() {
        final Set<String> ignored = DaoUtil.mergeIgnoredPropNames(TypedRow.class, null, null);
        assertTrue(ignored.isEmpty());
    }
}
