package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.util.ClassUtil;

/**
 * A column without a label ({@code null} in the label list) for every target kind of {@code BiRowMapper.builder().to(...)}:
 * a {@code Map} keeps it under the {@code null} key, an array or a {@code List} reads it with the default getter, a bean
 * mapper ignoring unmatched columns skips it, and a strict bean mapper rejects it as a column without a property.
 */
@Tag("2025") // included by AbacusJdbcTestSuite
class JdbcBiRowMapperBuilderNullLabelTest {

    private static final List<String> LABELS = Arrays.asList(null, "id");

    private final ResultSet rs = mock(ResultSet.class);

    @BeforeEach
    void setUp() throws SQLException {
        when(rs.getObject(1)).thenReturn("raw");
        when(rs.getLong(2)).thenReturn(5L);
        when(rs.getObject(2)).thenReturn(5L);
    }

    public static class Item {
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

    private static Map<String, Object> mapWithNullKey() {
        final Map<String, Object> expected = new HashMap<>();
        expected.put(null, "raw");
        expected.put("id", 5L);
        return expected;
    }

    private static Object itemView(final Object item) {
        return Arrays.asList(((Item) item).getId(), ((Item) item).getName());
    }

    // Name, mapper, view of the mapped row (applied to the result), and the expected view, or the expected
    // IllegalArgumentException message.
    static Stream<Arguments> buildersWithNullLabel() {
        final Function<Object, Object> same = row -> row;
        final Function<Object, Object> arrayAsList = row -> Arrays.asList((Object[]) row);
        final Function<Object, Object> itemView = JdbcBiRowMapperBuilderNullLabelTest::itemView;

        return Stream.of(Arguments.of("to(Map)", BiRowMapper.builder().to(Map.class), same, mapWithNullKey()),
                Arguments.of("to(LinkedHashMap, true)", BiRowMapper.builder().to(LinkedHashMap.class, true), same, mapWithNullKey()),
                Arguments.of("to(List)", BiRowMapper.builder().to(List.class), same, Arrays.asList("raw", 5L)),
                Arguments.of("to(Object[])", BiRowMapper.builder().to(Object[].class), arrayAsList, Arrays.asList("raw", 5L)),
                Arguments.of("to(bean, true)", BiRowMapper.builder().to(Item.class, true), itemView, Arrays.asList(5L, null)),
                Arguments.of("builder().getLong(\"id\").to(bean, true)", BiRowMapper.builder().getLong("id").to(Item.class, true), itemView,
                        Arrays.asList(5L, null)),
                Arguments.of("to(bean)", BiRowMapper.builder().to(Item.class), same,
                        new IllegalArgumentException("No property in class: " + ClassUtil.getCanonicalClassName(Item.class) + " mapping to column: null")),
                Arguments.of("to(bean, false)", BiRowMapper.builder().to(Item.class, false), same,
                        new IllegalArgumentException("No property in class: " + ClassUtil.getCanonicalClassName(Item.class) + " mapping to column: null")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("buildersWithNullLabel")
    void nullLabel(final String name, final BiRowMapper<?> mapper, final Function<Object, Object> view, final Object expected) throws SQLException {
        if (expected instanceof final IllegalArgumentException expectedFailure) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> mapper.apply(rs, LABELS), name);
            assertEquals(expectedFailure.getMessage(), failure.getMessage(), name);

            // The failed initialization is not cached: the next call fails the same way.
            assertEquals(expectedFailure.getMessage(), assertThrows(IllegalArgumentException.class, () -> mapper.apply(rs, LABELS), name).getMessage(), name);
            return;
        }

        assertEquals(expected, view.apply(mapper.apply(rs, LABELS)), name);
        // Once bound to the result set, the cached layout maps the next row the same way.
        assertEquals(expected, view.apply(mapper.apply(rs, LABELS)), name);
    }
}
