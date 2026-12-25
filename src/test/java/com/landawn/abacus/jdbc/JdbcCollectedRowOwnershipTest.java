package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

class JdbcCollectedRowOwnershipTest extends TestBase {
    private final ResultSet rows = mock(ResultSet.class);

    private void columns(final String... names) throws SQLException {
        final ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(rows.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(names.length);
        for (int i = 0; i < names.length; i++) {
            when(meta.getColumnLabel(i + 1)).thenReturn(names[i]);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void scalarSetRejectingEqualKeysReleasesOnlyUnretainedOwnedHandles(final boolean owned) throws SQLException {
        final Array retained = mock(Array.class);
        final Array duplicate = mock(Array.class);
        columns("payload");
        when(rows.next()).thenReturn(true, true, true, false);
        when(rows.getObject(1)).thenReturn(retained, retained, duplicate);
        final Jdbc.BiRowMapper<Object> reader = owned ? Jdbc.Columns.ColumnOne.GET_OBJECT.toBiRowMapper() : (rs, labels) -> rs.getObject(1);
        // Every row has the same sort key. The second row also shares the first row's handle.
        final Collection<Object> set = new TreeSet<>((left, right) -> 0);
        assertSame(set, Jdbc.collectionCollector(reader, set).apply(rows));
        assertEquals(List.of(retained), List.copyOf(set));
        verify(retained, never()).free();
        verify(duplicate, owned ? times(1) : never()).free();
    }

    @Test
    void duplicateRowCanShareAHandleWithALaterAcceptedRow() throws SQLException {
        final Array first = mock(Array.class);
        final Array shared = mock(Array.class);
        final Array discarded = mock(Array.class);
        columns("id", "payload");
        when(rows.next()).thenReturn(true, true, true, true, false);
        when(rows.getObject(1)).thenReturn(1, 1, 1, 2);
        when(rows.getObject(2)).thenReturn(first, discarded, shared, shared);
        final Collection<Object> set = new TreeSet<>(Comparator.comparingInt(row -> (int) ((Object[]) row)[0]));

        Jdbc.collectionCollector(Jdbc.BiRowMapper.TO_ARRAY, set).apply(rows);
        assertEquals(List.of(first, shared), set.stream().map(row -> ((Object[]) row)[1]).toList());
        verify(first, never()).free();
        verify(shared, never()).free();
        verify(discarded).free();
    }

    @Test
    void emptyCursorKeepsTheSuppliedCollectionAndDoesNotNeedLabels() throws SQLException {
        final Collection<Object> result = new ArrayList<>(List.of("existing"));
        assertSame(result, Jdbc.collectionCollector(Jdbc.BiRowMapper.TO_ARRAY, result).apply(rows));
        assertEquals(List.of("existing"), result);
        verify(rows, never()).getMetaData();
    }

    @Test
    void adaptingASuppliedMapPreservesLoansAndReleasesFilteredColumns() throws SQLException {
        final Array owned = mock(Array.class);
        final Array borrowed = mock(Array.class);
        columns("owned", "borrowed");
        when(rows.getObject(1)).thenReturn(owned);
        final Jdbc.RowExtractor extractor = Jdbc.RowExtractor.builder().get(2, (rs, i) -> borrowed).build();
        final var mapper = Jdbc.BiRowMapper.toMap(extractor, (name, value) -> false, HashMap::new).toRowMapper().toBiRowMapper();

        assertTrue(mapper.apply(rows, List.of("owned", "borrowed")).isEmpty());
        verify(owned).free();
        verify(borrowed, never()).free();
    }

    @Test
    void mapReaderReleasesAnOwnedValueWhenTheEntryFilterDeclinesIt() throws SQLException {
        final Array value = mock(Array.class);
        when(rows.getArray(1)).thenReturn(value);
        final Jdbc.OwnedRowExtractor extractor = (rs, output) -> output[0] = rs.getArray(1);
        final var mapper = Jdbc.BiRowMapper.toMap(extractor, (name, item) -> false, HashMap::new);
        assertTrue(mapper.apply(rows, List.of("payload")).isEmpty());
        verify(value).free();
    }

    public record Projection(String code, Detail detail) {
    }

    public record Detail(long id) {
    }

    @Test
    void unresolvedNestedLabelsFallBackToObjectReadsWithoutShiftingMappedColumns() throws SQLException {
        final List<String> names = List.of("code.child", "detail.unknown.child", "other.id", "detail.id");
        final var mapper = Jdbc.BiRowMapper.toMap(Jdbc.RowExtractor.forType(Projection.class, names));
        when(rows.getObject(1)).thenReturn("a");
        when(rows.getObject(2)).thenReturn("b");
        when(rows.getObject(3)).thenReturn("c");
        when(rows.getLong(4)).thenReturn(92L);

        assertEquals(java.util.Map.of("code.child", "a", "detail.unknown.child", "b", "other.id", "c", "detail.id", 92L), mapper.apply(rows, names));
    }
}
