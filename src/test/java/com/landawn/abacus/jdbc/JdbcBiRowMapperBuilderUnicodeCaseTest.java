package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * {@link Jdbc.BiRowMapper.BiRowMapperBuilder#get(String, Jdbc.ColumnGetter)} matches a label to a configured name as
 * {@link String#equalsIgnoreCase(String)} does. Lower-casing both (as 4.10.0 did) tells apart names equal ignoring
 * case, such as the Greek capital sigma and the final sigma.
 */
@Tag("2025") // included by AbacusJdbcTestSuite
class JdbcBiRowMapperBuilderUnicodeCaseTest {

    private static final String CAPITAL_SIGMA = "Σ";
    private static final String SMALL_SIGMA = "σ";
    private static final String FINAL_SIGMA = "ς";

    /** "ODOS" in Greek capitals; its lower case ends with the final sigma. */
    private static final String UPPER_WORD = "ΟΔΟΣ";
    private static final String LOWER_WORD_FINAL_SIGMA = "οδος";
    private static final String LOWER_WORD_SMALL_SIGMA = "οδοσ";

    private final ResultSet rs = mock(ResultSet.class);

    private static Jdbc.ColumnGetter<String> tag(final String tag) {
        return (resultSet, columnIndex) -> tag + columnIndex;
    }

    @SuppressWarnings("rawtypes")
    private static List<?> map(final Jdbc.BiRowMapper.BiRowMapperBuilder builder, final ResultSet rs, final List<String> labels) throws SQLException {
        final Jdbc.BiRowMapper<List> mapper = builder.to(List.class);
        return mapper.apply(rs, labels);
    }

    @Test
    void theNamesOfThisTestAreEqualIgnoringCaseButNotWhenLowerCased() {
        assertTrue(CAPITAL_SIGMA.equalsIgnoreCase(FINAL_SIGMA));
        assertFalse(CAPITAL_SIGMA.toLowerCase(Locale.ROOT).equals(FINAL_SIGMA.toLowerCase(Locale.ROOT)));
        assertTrue(UPPER_WORD.equalsIgnoreCase(LOWER_WORD_SMALL_SIGMA));
        assertFalse(UPPER_WORD.toLowerCase(Locale.ROOT).equals(LOWER_WORD_SMALL_SIGMA));
    }

    // Regression: each of these threw IllegalArgumentException "ColumnGetters for [...] are not found".
    @Test
    void capitalSigmaAndFinalSigmaMatchEachOther() throws SQLException {
        assertEquals(List.of("A1", "x2"), map(Jdbc.BiRowMapper.builder(tag("x")).get(CAPITAL_SIGMA, tag("A")), rs, List.of(FINAL_SIGMA, "other")));
        assertEquals(List.of("A1", "x2"), map(Jdbc.BiRowMapper.builder(tag("x")).get(FINAL_SIGMA, tag("A")), rs, List.of(CAPITAL_SIGMA, "other")));
        assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get(SMALL_SIGMA, tag("A")), rs, List.of(FINAL_SIGMA)));
        assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get(FINAL_SIGMA, tag("A")), rs, List.of(SMALL_SIGMA)));
    }

    @Test
    void wordEndingInSigmaMatchesInEitherCaseAndWithEitherLowerCaseSigma() throws SQLException {
        // Regression: the upper-case word lower-cases to the final-sigma form only.
        assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get(UPPER_WORD, tag("A")), rs, List.of(LOWER_WORD_SMALL_SIGMA)));
        assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get(LOWER_WORD_SMALL_SIGMA, tag("A")), rs, List.of(UPPER_WORD)));
        assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get(LOWER_WORD_SMALL_SIGMA, tag("A")), rs, List.of(LOWER_WORD_FINAL_SIGMA)));

        // These matched in 4.10.0 too.
        assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get(UPPER_WORD, tag("A")), rs, List.of(LOWER_WORD_FINAL_SIGMA)));
        assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get(LOWER_WORD_FINAL_SIGMA, tag("A")), rs, List.of(UPPER_WORD)));
    }

    @Test
    void exactMatchIsPreferredAmongTheSigmaForms() throws SQLException {
        final Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder().get(CAPITAL_SIGMA, tag("A")).get(FINAL_SIGMA, tag("B"));

        assertEquals(List.of("A1", "B2"), map(builder, rs, List.of(CAPITAL_SIGMA, FINAL_SIGMA)));
        assertEquals(List.of("B1", "A2"), map(builder, rs, List.of(FINAL_SIGMA, CAPITAL_SIGMA)));
        assertEquals(List.of("A1"), map(builder, rs, List.of(CAPITAL_SIGMA)));
        assertEquals(List.of("B1"), map(builder, rs, List.of(FINAL_SIGMA)));
    }

    @Test
    void lastConfiguredWinsAmongTheSigmaFormsForALabelMatchingNoneExactly() throws SQLException {
        assertEquals(List.of("B1"), map(Jdbc.BiRowMapper.builder().get(CAPITAL_SIGMA, tag("A")).get(FINAL_SIGMA, tag("B")), rs, List.of(SMALL_SIGMA)));
        assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get(FINAL_SIGMA, tag("B")).get(CAPITAL_SIGMA, tag("A")), rs, List.of(SMALL_SIGMA)));

        // Re-configuring a name makes it the last configured.
        final Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder()
                .get(CAPITAL_SIGMA, tag("A"))
                .get(FINAL_SIGMA, tag("B"))
                .get(CAPITAL_SIGMA, tag("C"));
        assertEquals(List.of("C1"), map(builder, rs, List.of(SMALL_SIGMA)));
        assertEquals(List.of("C1", "B2"), map(builder, rs, List.of(CAPITAL_SIGMA, FINAL_SIGMA)));
    }

    @Test
    void asciiCaseInsensitiveMatchingIsUnchanged() throws SQLException {
        assertEquals(List.of("A1", "B2", "x3"),
                map(Jdbc.BiRowMapper.builder(tag("x")).get("user_id", tag("A")).get("NAME", tag("B")), rs, List.of("USER_ID", "name", "other")));
        assertEquals(List.of("B1"), map(Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B")), rs, List.of("Id")));
        assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get("ID", tag("B")).get("id", tag("A")), rs, List.of("Id")));
        assertEquals(List.of("A1", "B2"), map(Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B")), rs, List.of("id", "ID")));
        assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B")), rs, List.of("id")));
    }

    @Test
    void namesNotEqualIgnoringCaseDoNotMatch() {
        // Sharp s is not equal to "SS"/"ss" ignoring case (nor was it when lower-cased).
        final IllegalArgumentException sharpS = assertThrows(IllegalArgumentException.class,
                () -> map(Jdbc.BiRowMapper.builder().get("straße", tag("A")), rs, List.of("STRASSE")));
        assertEquals("ColumnGetters for [straße] are not found in ResultSet columns: [STRASSE]", sharpS.getMessage());

        final IllegalArgumentException other = assertThrows(IllegalArgumentException.class,
                () -> map(Jdbc.BiRowMapper.builder().get(CAPITAL_SIGMA, tag("A")), rs, List.of("Τ")));
        assertEquals("ColumnGetters for [" + CAPITAL_SIGMA + "] are not found in ResultSet columns: [Τ]", other.getMessage());
    }

    @Test
    void unmatchedNamesAreReportedInConfigurationOrder() {
        final Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder()
                .get("zeta", tag("A"))
                .get(CAPITAL_SIGMA, tag("B"))
                .get("Alpha", tag("C"))
                .get("ID", tag("D"));

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> map(builder, rs, List.of("id", "name")));
        assertEquals("ColumnGetters for [zeta, " + CAPITAL_SIGMA + ", Alpha] are not found in ResultSet columns: [id, name]", failure.getMessage());
    }

    @Test
    void nullLabelUsesTheDefaultGetter() throws SQLException {
        assertEquals(List.of("x1", "A2"), map(Jdbc.BiRowMapper.builder(tag("x")).get(CAPITAL_SIGMA, tag("A")), rs, Arrays.asList(null, FINAL_SIGMA)));
    }

    // Without configured getters every column, also a null label and labels equal ignoring case, takes the default
    // getter; no label is collected or compared for the "not found" check.
    @Test
    void withoutConfiguredGettersEveryColumnUsesTheDefaultGetter() throws SQLException {
        assertEquals(List.of("x1", "x2", "x3", "x4"), map(Jdbc.BiRowMapper.builder(tag("x")), rs, Arrays.asList("id", "ID", null, FINAL_SIGMA)));
        assertEquals(List.of(), map(Jdbc.BiRowMapper.builder(tag("x")), rs, List.of()));
    }

    // Names equal ignoring case are all reported when no label matches them, and none once one label does.
    @Test
    void caseEqualConfiguredNamesAreMatchedOrReportedTogether() throws SQLException {
        final Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder(tag("x")).get("id", tag("A")).get("ID", tag("B")).get("name", tag("C"));

        assertEquals(List.of("B1", "C2"), map(builder, rs, List.of("Id", "NAME")));

        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> map(builder, rs, List.of("NAME", "other")));
        assertTrue(ex.getMessage().startsWith("ColumnGetters for [id, ID] are not found in ResultSet columns: "), ex.getMessage());
    }
}
