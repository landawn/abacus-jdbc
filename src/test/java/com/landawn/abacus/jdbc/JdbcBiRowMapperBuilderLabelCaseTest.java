package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * {@link Jdbc.BiRowMapper.BiRowMapperBuilder#get(String, Jdbc.ColumnGetter)} with column names differing only in case:
 * an exact label match wins, otherwise the getter configured last among the case-insensitively equal names applies.
 */
@Tag("2025") // included by AbacusJdbcTestSuite
class JdbcBiRowMapperBuilderLabelCaseTest {

    private final ResultSet rs = mock(ResultSet.class);

    private static Jdbc.ColumnGetter<String> tag(final String tag) {
        return (resultSet, columnIndex) -> tag + columnIndex;
    }

    @SuppressWarnings("rawtypes")
    private static List<?> map(final Jdbc.BiRowMapper.BiRowMapperBuilder builder, final ResultSet rs, final List<String> labels) throws SQLException {
        final Jdbc.BiRowMapper<List> mapper = builder.to(List.class);
        return mapper.apply(rs, labels);
    }

    // Regression: configuring "ID" after "id" dropped "id", so in SELECT 1 AS "id", 'x' AS "ID" both columns used the
    // "ID" getter.
    @Test
    void labelsDifferingOnlyInCaseEachUseTheirOwnGetter() throws SQLException {
        assertEquals(List.of("A1", "B2"), map(Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B")), rs, List.of("id", "ID")));
        assertEquals(List.of("A1", "B2"), map(Jdbc.BiRowMapper.builder().get("ID", tag("B")).get("id", tag("A")), rs, List.of("id", "ID")));
        assertEquals(List.of("B1", "A2"), map(Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B")), rs, List.of("ID", "id")));

        // An exact match wins over a case-insensitive one, also when the other name was configured later.
        assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B")), rs, List.of("id")));
        assertEquals(List.of("B1"), map(Jdbc.BiRowMapper.builder().get("ID", tag("B")).get("id", tag("A")), rs, List.of("ID")));

        // The built-in typed getters go through the same path.
        assertEquals(List.of("A1", "B2"),
                map(Jdbc.BiRowMapper.builder().get("id", tag("A")).getObject("ID", String.class).get("ID", tag("B")), rs, List.of("id", "ID")));
    }

    @Test
    void labelMatchingNoNameExactlyUsesTheLastConfiguredCaseInsensitiveMatch() throws SQLException {
        assertEquals(List.of("B1"), map(Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B")), rs, List.of("Id")));
        assertEquals(List.of("A1"), map(Jdbc.BiRowMapper.builder().get("ID", tag("B")).get("id", tag("A")), rs, List.of("Id")));
        assertEquals(List.of("C1", "x2"),
                map(Jdbc.BiRowMapper.builder(tag("x")).get("iD", tag("A")).get("ID", tag("B")).get("id", tag("C")), rs, List.of("Id", "other")));
    }

    @Test
    void reconfiguringANameReplacesItsGetterAndMakesItTheLastConfigured() throws SQLException {
        final Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B")).get("id", tag("C"));

        assertEquals(List.of("C1", "B2"), map(builder, rs, List.of("id", "ID")));
        assertEquals(List.of("C1"), map(builder, rs, List.of("Id")));

        // Re-configuring the other name makes it the last configured again.
        builder.get("ID", tag("D"));
        assertEquals(List.of("D1"), map(builder, rs, List.of("Id")));
        assertEquals(List.of("C1", "D2"), map(builder, rs, List.of("id", "ID")));
    }

    @Test
    void configuredNamesMatchingNoLabelEvenIgnoringCaseAreStillRejected() {
        final Jdbc.BiRowMapper.BiRowMapperBuilder builder = Jdbc.BiRowMapper.builder().get("id", tag("A")).get("ID", tag("B"));

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> map(builder, rs, List.of("name")));
        assertEquals(true, failure.getMessage().contains("[id, ID]"), failure.getMessage());
    }
}
