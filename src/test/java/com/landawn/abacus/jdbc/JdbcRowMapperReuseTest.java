package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.util.IntFunctions;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;

class JdbcRowMapperReuseTest extends JdbcTestSupport {
    private static final List<String> COLUMNS = List.of("id", "name");
    private static final List<String> REVERSED = List.of("name", "id");

    @ParameterizedTest(name = "{0}")
    @MethodSource("rowMappers")
    <T> void biRowMapper_reusesMatchingLayoutsAndRebindsReorderedColumns(final Jdbc.BiRowMapper<T> mapper, final BiConsumer<ExpectedRow, T> check)
            throws SQLException {
        final ExpectedRow alice = new ExpectedRow(1L, "Alice", false);
        final ExpectedRow beth = new ExpectedRow(2L, "Beth", false);
        final ExpectedRow clara = new ExpectedRow(3L, "Clara", true);
        final ResultSet first = row(COLUMNS, alice.id(), alice.name());
        final ResultSet second = row(COLUMNS, beth.id(), beth.name());
        final ResultSet third = row(REVERSED, clara.id(), clara.name());

        assertAll("initial, reused, equivalent and reordered layouts", //
                () -> check.accept(alice, mapper.apply(first, COLUMNS)), //
                () -> check.accept(alice, mapper.apply(first, COLUMNS)), //
                () -> check.accept(beth, mapper.apply(second, new ArrayList<>(COLUMNS))), //
                () -> check.accept(clara, mapper.apply(third, REVERSED)));
    }

    private record ExpectedRow(long id, String name, boolean reversed) {
        List<Object> values() {
            return reversed ? List.of(name, id) : List.of(id, name);
        }

        void assertEntity(final TestEntity entity) {
            assertEquals(id, entity.getId());
            assertEquals(name, entity.getName());
        }
    }

    private static <T> Arguments mapping(final String name, final Jdbc.BiRowMapper<T> mapper, final BiConsumer<ExpectedRow, ? super T> check) {
        return Arguments.of(Named.of(name, mapper), check);
    }

    private static Stream<Arguments> rowMappers() {
        final var extracted = Jdbc.BiRowMapper.toMap(Jdbc.RowExtractor.forType(TestEntity.class), name -> name.toUpperCase(Locale.ROOT), IntFunctions.ofMap());
        final var converted = Jdbc.BiRowMapper.toMap(name -> name.toUpperCase(Locale.ROOT), IntFunctions.ofMap());
        final BiConsumer<ExpectedRow, Map<?, ?>> checkUpperCase = (row, result) -> assertEquals(Map.of("ID", row.id(), "NAME", row.name()), result);

        return Stream.of(
                mapping("filtered array", Jdbc.BiRowMapper.to(Object[].class, "name"::equals, null, false),
                        (row, result) -> assertArrayEquals(row.reversed() ? new Object[] { row.name(), null } : new Object[] { null, row.name() }, result)),
                mapping("filtered list", Jdbc.BiRowMapper.to(List.class, "name"::equals, null, false),
                        (row, result) -> assertEquals(List.of(row.name()), result)),
                mapping("map", Jdbc.BiRowMapper.to(Map.class), (row, result) -> assertEquals(Map.of("id", row.id(), "name", row.name()), result)),
                mapping("filtered map", Jdbc.BiRowMapper.to(Map.class, "name"::equals, null, false),
                        (row, result) -> assertEquals(Map.of("name", row.name()), result)),
                mapping("converted map", converted, checkUpperCase), mapping("extracted map", extracted, checkUpperCase),
                mapping("entity", Jdbc.BiRowMapper.to(TestEntity.class), ExpectedRow::assertEntity),
                mapping("built entity", Jdbc.BiRowMapper.builder().getString("name").to(TestEntity.class), ExpectedRow::assertEntity),
                mapping("built list", Jdbc.BiRowMapper.builder().getString("name").to(List.class), (row, result) -> assertEquals(row.values(), result)),
                mapping("disposable", Jdbc.BiRowMapper.toDisposableObjArray(TestEntity.class),
                        (row, result) -> assertEquals(row.values(), List.of(result.get(0), result.get(1)))));
    }

    @Test
    void rowMapper_readsCurrentValuesWhenTheLayoutStaysTheSame() throws SQLException {
        final ResultSet rows = row(COLUMNS, 1L, "Alice");
        when(rows.getObject(2)).thenReturn("Alice", "Beth");
        final var collection = Jdbc.RowMapper.toCollection(Jdbc.ColumnGetter.GET_OBJECT, ArrayList::new);
        final var array = Jdbc.RowMapper.builder().toArray();
        final var list = Jdbc.RowMapper.builder().toList();

        assertEquals(List.of(1L, "Alice"), collection.apply(rows));
        assertEquals(List.of(1L, "Beth"), collection.apply(rows));
        assertArrayEquals(new Object[] { 1L, "Beth" }, array.apply(rows));
        assertEquals(List.of(1L, "Beth"), list.apply(rows));

        when(rows.getObject(2)).thenReturn("Clara");
        assertArrayEquals(new Object[] { 1L, "Clara" }, array.apply(rows));
        assertEquals(List.of(1L, "Clara"), list.apply(rows));
    }

    @Test
    void rowMapper_rebindsMetadataAndFinisherLabelsAcrossCursors() throws SQLException {
        final var map = Jdbc.RowMapper.builder().toMap();
        final Jdbc.RowMapper<String> formatted = Jdbc.RowMapper.builder().to((labels, values) -> labels.getFirst() + "=" + values.get(0));
        final Jdbc.RowMapper<DisposableObjArray> typed = Jdbc.RowMapper.toDisposableObjArray(TestEntity.class);

        for (final List<String> labels : List.of(COLUMNS, COLUMNS, REVERSED)) {
            final ResultSet rows = row(labels, 5L, "Eve");
            assertEquals(Map.of("id", 5L, "name", "Eve"), map.apply(rows));
            assertEquals(labels.equals(COLUMNS) ? "id=5" : "name=Eve", formatted.apply(rows));
            assertEquals(5L, typed.apply(rows).get(labels.indexOf("id")));
            final DisposableObjArray values = typed.apply(rows);
            assertEquals(5L, values.get(labels.indexOf("id")));
            assertEquals("Eve", values.get(labels.indexOf("name")));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void rowExtractor_rejectsShortBuffersAndCanStillReadTheNextCursor(final boolean typed) throws SQLException {
        final Jdbc.RowExtractor extractor = typed ? Jdbc.RowExtractor.forType(TestEntity.class) : Jdbc.RowExtractor.builder().build();
        final Object[] output = new Object[2];
        final ResultSet first = row(COLUMNS, 1L, "Alice");
        final ResultSet second = row(COLUMNS, 2L, "Beth");

        extractor.accept(first, output);
        assertArrayEquals(new Object[] { 1L, "Alice" }, output);
        assertThrows(IllegalArgumentException.class, () -> extractor.accept(first, new Object[1]));
        extractor.accept(second, output);
        assertArrayEquals(new Object[] { 2L, "Beth" }, output);
    }

    @Test
    void rowConsumers_readFreshValuesThroughRepeatedAndEquivalentLayouts() throws SQLException {
        final List<String> names = new ArrayList<>();
        final Jdbc.RowConsumer untyped = Jdbc.RowConsumer.forDisposableObjArray(values -> names.add((String) values.get(1)));
        final Jdbc.RowConsumer typed = Jdbc.RowConsumer.forDisposableObjArray(TestEntity.class, values -> names.add((String) values.get(1)));
        final Jdbc.BiRowConsumer labeled = Jdbc.BiRowConsumer.forDisposableObjArray(TestEntity.class,
                (labels, values) -> names.add((String) values.get(labels.indexOf("name"))));
        final ResultSet first = row(COLUMNS, 1L, "Alice");
        final ResultSet second = row(COLUMNS, 2L, "Beth");

        for (final ResultSet cursor : List.of(first, second)) {
            untyped.accept(cursor);
            typed.accept(cursor);
            labeled.accept(cursor, new ArrayList<>(COLUMNS));
        }

        assertEquals(List.of("Alice", "Alice", "Alice", "Beth", "Beth", "Beth"), names);
    }

    @Test
    void scalarBuilder_reusesTheNamedGetterOnAnEquivalentCursor() throws SQLException {
        final Jdbc.BiRowMapper<String> mapper = Jdbc.BiRowMapper.builder().getString("name").to(String.class);
        final List<String> labels = List.of("name");
        final ResultSet second = mock(ResultSet.class);
        when(mockResultSet.getString(1)).thenReturn("first", "next");
        when(second.getString(1)).thenReturn("last");

        assertEquals("first", mapper.apply(mockResultSet, labels));
        assertEquals("next", mapper.apply(mockResultSet, labels));
        assertEquals("last", mapper.apply(second, new ArrayList<>(labels)));
        verify(second).getString(1);
    }

    private static ResultSet row(final List<String> labels, final long id, final String name) throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(labels.size());
        for (int i = 0; i < labels.size(); i++) {
            when(metadata.getColumnLabel(i + 1)).thenReturn(labels.get(i));
        }
        when(rows.getObject(labels.indexOf("id") + 1)).thenReturn(id);
        when(rows.getObject(labels.indexOf("name") + 1)).thenReturn(name);
        when(rows.getString(labels.indexOf("name") + 1)).thenReturn(name);
        return rows;
    }
}
