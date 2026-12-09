package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.jdbc.Jdbc.BiParametersSetter;
import com.landawn.abacus.jdbc.Jdbc.BiRowConsumer;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.ColumnGetter;
import com.landawn.abacus.jdbc.Jdbc.Columns.ColumnOne;
import com.landawn.abacus.jdbc.Jdbc.RowMapper;
import com.landawn.abacus.type.Type;

/**
 * The {@code RowMapper.builder()} mappers and the {@code ColumnOne.set(...)} and {@code ColumnOne.SET_*} setters reject a {@code null} result set or
 * query with {@link IllegalArgumentException} (the {@code toArray}/{@code toList}/{@code toCollection}/{@code to(Function)}
 * mappers and the setters threw {@link NullPointerException} in 4.10.0), and the documented null-safe column-name filter
 * examples accept a column without a label. The predefined {@code BiRowMapper} constants and every mapper and consumer
 * created by a {@code BiRowMapper}/{@code BiRowConsumer} factory reject a {@code null} result set and a {@code null} label
 * list with {@link IllegalArgumentException}.
 */
@Tag("2025") // included by AbacusJdbcTestSuite
class JdbcNullResultSetArgumentTest {

    @Test
    void rowMapperBuilderMappersRejectNullResultSet() {
        final List<RowMapper<?>> mappers = List.of(RowMapper.builder().toArray(), RowMapper.builder().toList(),
                RowMapper.builder().toCollection(ArrayList::new), RowMapper.builder().toMap(), RowMapper.builder().to(row -> row.length()),
                RowMapper.builder().to((labels, row) -> row.length()));

        for (final RowMapper<?> mapper : mappers) {
            assertThrows(IllegalArgumentException.class, () -> mapper.apply(null));
        }
    }

    @Test
    void columnOneSetRejectsNullQuery() {
        assertThrows(IllegalArgumentException.class, () -> ColumnOne.set(String.class).accept(null, "Bob"));
        assertThrows(IllegalArgumentException.class, () -> ColumnOne.set(Type.of(String.class)).accept(null, "Bob"));
    }

    // Every predefined ColumnOne.SET_* setter (found reflectively, so that none is missed) rejects a null query as the setters of
    // set(Class|Type) do; they threw NullPointerException.
    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    void columnOneSetConstantsRejectNullQuery() throws Exception {
        final List<String> names = new ArrayList<>();

        for (final Field field : ColumnOne.class.getFields()) {
            if (!Modifier.isStatic(field.getModifiers()) || !BiParametersSetter.class.isAssignableFrom(field.getType())) {
                continue;
            }

            names.add(field.getName());
            final BiParametersSetter<AbstractQuery, Object> setter = (BiParametersSetter) field.get(null);

            final IllegalArgumentException nullQuery = assertThrows(IllegalArgumentException.class, () -> setter.accept(null, null), field.getName());
            assertEquals("'preparedQuery' cannot be null", nullQuery.getMessage(), field.getName());
        }

        assertTrue(names.stream().allMatch(name -> name.startsWith("SET_")), names.toString());
        assertEquals(21, names.size(), names.toString());
    }

    // The check does not change what the setters bind.
    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    void columnOneSetConstantsStillBindTheFirstParameter() throws SQLException {
        final AbstractQuery query = mock(AbstractQuery.class);

        ((BiParametersSetter) ColumnOne.SET_STRING).accept(query, "Bob");
        ((BiParametersSetter) ColumnOne.SET_LONG).accept(query, 7L);
        ((BiParametersSetter) ColumnOne.SET_OBJECT).accept(query, "x");

        verify(query).setString(1, "Bob");
        verify(query).setLong(1, Long.valueOf(7L));
        verify(query).setObject(1, "x");
    }

    /** A {@code BiRowMapper.apply} or {@code BiRowConsumer.accept} call. */
    @FunctionalInterface
    interface RowCall {
        void call(ResultSet rs, List<String> columnLabels) throws SQLException;
    }

    private static Arguments mapper(final String name, final BiRowMapper<?> mapper) {
        return Arguments.of(name, (RowCall) mapper::apply);
    }

    private static Arguments consumer(final String name, final BiRowConsumer consumer) {
        return Arguments.of(name, (RowCall) consumer::accept);
    }

    // Every BiRowMapper constant, every target kind (reference array, List, Map, bean, single-column scalar) of every
    // BiRowMapper.to(...)/builder().to(...) overload with and without column-name filtering/conversion, the remaining
    // BiRowMapper factories, and every BiRowConsumer factory. combine(...) and andThen(...) only pass their arguments on, so
    // they reject what the mappers/consumers they compose reject.
    @SuppressWarnings("deprecation")
    static Stream<Arguments> biRowMappersAndConsumers() {
        final Map<String, String> prefixMap = Map.of("r", "row");

        return Stream.of(mapper("TO_ARRAY", BiRowMapper.TO_ARRAY), mapper("TO_LIST", BiRowMapper.TO_LIST), mapper("TO_MAP", BiRowMapper.TO_MAP),
                mapper("TO_LINKED_HASH_MAP", BiRowMapper.TO_LINKED_HASH_MAP), mapper("TO_ENTITY_ID", BiRowMapper.TO_ENTITY_ID),

                mapper("to(Object[])", BiRowMapper.to(Object[].class)), mapper("to(String[])", BiRowMapper.to(String[].class)),
                mapper("to(List)", BiRowMapper.to(List.class)), mapper("to(ArrayList)", BiRowMapper.to(ArrayList.class)),
                mapper("to(Map)", BiRowMapper.to(Map.class)), mapper("to(LinkedHashMap)", BiRowMapper.to(LinkedHashMap.class)),
                mapper("to(bean)", BiRowMapper.to(Row.class)), mapper("to(scalar)", BiRowMapper.to(String.class)),

                mapper("to(Object[], true)", BiRowMapper.to(Object[].class, true)), mapper("to(List, true)", BiRowMapper.to(List.class, true)),
                mapper("to(Map, true)", BiRowMapper.to(Map.class, true)), mapper("to(bean, true)", BiRowMapper.to(Row.class, true)),
                mapper("to(scalar, true)", BiRowMapper.to(String.class, true)),

                mapper("to(Object[], filter, converter)", BiRowMapper.to(Object[].class, s -> true, s -> s)),
                mapper("to(List, filter, converter)", BiRowMapper.to(List.class, s -> true, s -> s)),
                mapper("to(Map, filter, converter)", BiRowMapper.to(Map.class, s -> true, s -> s)),
                mapper("to(bean, filter, converter)", BiRowMapper.to(Row.class, s -> true, s -> s)),
                mapper("to(scalar, null, null)", BiRowMapper.to(String.class, null, null)),

                mapper("to(Object[], filter, converter, true)", BiRowMapper.to(Object[].class, s -> true, s -> s, true)),
                mapper("to(List, filter, converter, true)", BiRowMapper.to(List.class, s -> true, s -> s, true)),
                mapper("to(Map, filter, converter, true)", BiRowMapper.to(Map.class, s -> true, s -> s, true)),
                mapper("to(bean, filter, converter, true)", BiRowMapper.to(Row.class, s -> true, s -> s, true)),
                mapper("to(bean, filter, null, false)", BiRowMapper.to(Row.class, s -> true, null, false)),
                mapper("to(bean, null, converter, false)", BiRowMapper.to(Row.class, null, s -> s, false)),
                mapper("to(scalar, null, null, true)", BiRowMapper.to(String.class, null, null, true)),

                mapper("to(bean, prefixMap)", BiRowMapper.to(RowHolder.class, prefixMap)),
                mapper("to(bean, prefixMap, true)", BiRowMapper.to(RowHolder.class, prefixMap, true)),
                mapper("to(bean, emptyPrefixMap)", BiRowMapper.to(RowHolder.class, Map.of())),
                mapper("to(bean, nullPrefixMap, true)", BiRowMapper.to(RowHolder.class, (Map<String, String>) null, true)),

                mapper("toMap(entryFilter, mapSupplier)", BiRowMapper.toMap((key, value) -> true, size -> new HashMap<String, Object>())),
                mapper("toMap(rowExtractor, entryFilter, mapSupplier)", BiRowMapper.toMap((rs, row) -> {
                }, (key, value) -> true, size -> new HashMap<String, Object>())), mapper("toMap(converter)", BiRowMapper.toMap(label -> label)),
                mapper("toMap(converter, mapSupplier)", BiRowMapper.toMap(label -> label, size -> new HashMap<String, Object>())),
                mapper("toMap(rowExtractor)", BiRowMapper.toMap((rs, row) -> {
                })), mapper("toMap(rowExtractor, converter, mapSupplier)", BiRowMapper.toMap((rs, row) -> {
                }, label -> label, size -> new HashMap<String, Object>())),

                mapper("toArray(columnGetter)", BiRowMapper.toArray(ColumnGetter.GET_OBJECT)),
                mapper("toList(columnGetter)", BiRowMapper.toList(ColumnGetter.GET_OBJECT)),
                mapper("toCollection(columnGetter, supplier)", BiRowMapper.toCollection(ColumnGetter.GET_OBJECT, size -> new ArrayList<Object>(size))),
                mapper("toDisposableObjArray()", BiRowMapper.toDisposableObjArray()),
                mapper("toDisposableObjArray(Class)", BiRowMapper.toDisposableObjArray(Row.class)),

                mapper("builder().to(Object[])", BiRowMapper.builder().to(Object[].class)), mapper("builder().to(List)", BiRowMapper.builder().to(List.class)),
                mapper("builder().to(Map)", BiRowMapper.builder().to(Map.class)), mapper("builder().to(bean)", BiRowMapper.builder().to(Row.class)),
                mapper("builder().to(scalar)", BiRowMapper.builder().to(String.class)),
                mapper("builder().to(Object[], true)", BiRowMapper.builder().to(Object[].class, true)),
                mapper("builder().to(List, true)", BiRowMapper.builder().to(List.class, true)),
                mapper("builder().to(Map, true)", BiRowMapper.builder().to(Map.class, true)),
                mapper("builder().to(bean, true)", BiRowMapper.builder().to(Row.class, true)),
                mapper("builder().to(scalar, true)", BiRowMapper.builder().to(String.class, true)),
                mapper("builder(columnGetter).getString(name).to(bean)", BiRowMapper.builder(ColumnGetter.GET_STRING).getString("name").to(Row.class)),

                mapper("combine(TO_ARRAY, TO_LIST)", BiRowMapper.combine(BiRowMapper.TO_ARRAY, BiRowMapper.TO_LIST)),
                mapper("combine(TO_ARRAY, TO_LIST, TO_MAP)", BiRowMapper.combine(BiRowMapper.TO_ARRAY, BiRowMapper.TO_LIST, BiRowMapper.TO_MAP)),
                mapper("TO_ARRAY.andThen(...)", BiRowMapper.TO_ARRAY.andThen(row -> row.length)),

                consumer("forEachColumn", BiRowConsumer.forEachColumn((rs, columnIndex) -> {
                })), consumer("forDisposableObjArray(consumer)", BiRowConsumer.forDisposableObjArray((labels, row) -> {
                })), consumer("forDisposableObjArray(Class, consumer)", BiRowConsumer.forDisposableObjArray(Row.class, (labels, row) -> {
                })), consumer("forEachColumn(...).andThen(...)", BiRowConsumer.forEachColumn((rs, columnIndex) -> {
                }).andThen((rs, labels) -> {
                })));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("biRowMappersAndConsumers")
    void biRowMappersAndConsumersRejectNullResultSetAndNullLabelList(final String name, final RowCall call) {
        final IllegalArgumentException nullResultSet = assertThrows(IllegalArgumentException.class, () -> call.call(null, List.of("a")), name);
        assertEquals("'rs' cannot be null", nullResultSet.getMessage(), name);

        final IllegalArgumentException nullLabels = assertThrows(IllegalArgumentException.class, () -> call.call(mock(ResultSet.class), null), name);
        assertTrue(Arrays.asList("'columnLabels' cannot be null", "'columnLabelList' cannot be null").contains(nullLabels.getMessage()),
                name + ": " + nullLabels.getMessage());
    }

    public static class RowHolder {
        private Row row;

        public Row getRow() {
            return row;
        }

        public void setRow(final Row row) {
            this.row = row;
        }
    }

    public static class Row {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    // The javadoc examples of BiRowMapper.to(Class, Predicate, Function) and toMap(BiPredicate, IntFunction): a column without
    // a label (null) is tested by the filter, and the null-safe filters skip it.
    @Test
    void documentedColumnFiltersAcceptColumnWithoutLabel() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metaData = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metaData);
        when(metaData.getColumnCount()).thenReturn(3);
        when(rs.getObject(1)).thenReturn("Bob");
        when(rs.getString(1)).thenReturn("Bob");
        when(rs.getObject(2)).thenReturn("x");
        when(rs.getObject(3)).thenReturn("y");
        final List<String> labels = Arrays.asList("NAME", null, "temp_value");

        final BiRowMapper<Row> mapper = BiRowMapper.to(Row.class, colName -> colName != null && !colName.startsWith("temp_"),
                colName -> colName.toLowerCase(Locale.ROOT));
        assertEquals("Bob", mapper.apply(rs, labels).getName());

        final BiRowMapper<Map<String, Object>> mapMapper = BiRowMapper.toMap((key, value) -> key != null && !key.startsWith("_") && value != null,
                size -> new TreeMap<>());
        assertEquals(Map.of("NAME", "Bob", "temp_value", "y"), mapMapper.apply(rs, labels));
    }
}
