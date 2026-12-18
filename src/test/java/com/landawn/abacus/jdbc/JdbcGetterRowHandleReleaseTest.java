package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.IntFunctions;

/**
 * Row mappers built from {@code ColumnGetter}s (the {@code RowMapper} builder, {@code BiRowMapper.toArray/toCollection}
 * and the {@code BiRowMapper} builder's array, list and map targets) own the values of a row until they return it.
 * A row they cannot complete must free the JDBC handles already read for it, like the built-in {@code BiRowMapper}s.
 */
class JdbcGetterRowHandleReleaseTest extends TestBase {

    private static ResultSet resultSet(final String... labels) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metaData = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metaData);
        when(metaData.getColumnCount()).thenReturn(labels.length);
        for (int i = 0; i < labels.length; i++) {
            when(metaData.getColumnLabel(i + 1)).thenReturn(labels[i]);
        }
        return rs;
    }

    @ParameterizedTest
    @ValueSource(strings = { "toArray", "toList", "toCollection", "toMap", "toMapSupplier", "toFinisher", "toBiFinisher" })
    void aRowMapperBuilderRowThatCannotBeCompletedFreesItsHandles(final String terminal) throws SQLException {
        final ResultSet rs = resultSet("id", "arr", "xml", "bad");
        final java.sql.Array array = mock(java.sql.Array.class);
        final SQLXML xml = mock(SQLXML.class);
        final SQLException failure = new SQLException("fourth column");
        when(rs.getInt(1)).thenReturn(1);
        when(rs.getObject(2)).thenReturn(array);
        when(rs.getObject(3)).thenReturn(xml);
        when(rs.getObject(4)).thenThrow(failure);

        final Jdbc.RowMapper.RowMapperBuilder builder = Jdbc.RowMapper.builder().getInt(1);
        final Jdbc.RowMapper<?> mapper = switch (terminal) {
            case "toArray" -> builder.toArray();
            case "toList" -> builder.toList();
            case "toCollection" -> builder.toCollection(ArrayList::new);
            case "toMap" -> builder.toMap();
            case "toMapSupplier" -> builder.toMap(IntFunctions.ofLinkedHashMap());
            case "toFinisher" -> builder.to(row -> row.copy());
            case "toBiFinisher" -> builder.to((labels, row) -> row.copy());
            default -> throw new AssertionError(terminal);
        };

        assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs)));
        verify(array).free();
        verify(xml).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "array", "list", "map", "collection", "typedMap", "finisher" })
    void failedRowsReleaseOnlyOwnedHandles(final String kind) throws SQLException {
        final ResultSet rs = resultSet("owned", "lent", "bad");
        final java.sql.Array owned = mock(java.sql.Array.class);
        final SQLXML lent = mock(SQLXML.class);
        final SQLException failure = new SQLException("third column");
        when(rs.getObject(1)).thenReturn(owned);
        when(rs.getObject(3)).thenThrow(failure);

        final Jdbc.RowMapper.RowMapperBuilder builder = Jdbc.RowMapper.builder().get(2, (r, i) -> lent);
        final Jdbc.RowMapper<?> mapper = switch (kind) {
            case "array" -> builder.toArray();
            case "list" -> builder.toList();
            case "collection" -> builder.toCollection(ArrayList::new);
            case "map" -> builder.toMap();
            case "typedMap" -> Jdbc.BiRowMapper.builder().get("lent", (r, i) -> lent).to(Map.class).toRowMapper();
            default -> builder.to(row -> row.copy());
        };

        assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs)));
        verify(owned).free();
        verify(lent, never()).free();
    }

    @Test
    void aBorrowedGetterDoesNotExposeTheSuppliersExistingHandlesOnFailure() throws SQLException {
        final ResultSet rs = resultSet("borrowed", "bad");
        final java.sql.Array supplied = mock(java.sql.Array.class);
        final SQLXML lent = mock(SQLXML.class);
        final List<Object> row = new ArrayList<>(List.of(supplied));
        when(rs.getObject(2)).thenThrow(new SQLException("second column"));

        assertThrows(SQLException.class, () -> Jdbc.RowMapper.builder().get(1, (r, i) -> lent).toCollection(n -> row).apply(rs));
        verify(supplied, never()).free();
        verify(lent, never()).free();
    }

    @Test
    void aFinisherFailureLeavesTheValuesItSawToTheFinisher() throws SQLException {
        final ResultSet rs = resultSet("arr");
        final java.sql.Array array = mock(java.sql.Array.class);
        when(rs.getObject(1)).thenReturn(array);
        final IllegalStateException failure = new IllegalStateException("finisher");

        final Jdbc.RowMapper<Object> mapper = Jdbc.RowMapper.builder().to(row -> {
            throw failure;
        });

        assertSame(failure, assertThrows(IllegalStateException.class, () -> mapper.apply(rs)));
        verify(array, never()).free();
    }

    @Test
    void aRowMapperBuilderMapFreesAHandleDisplacedByARepeatedLabel() throws SQLException {
        final ResultSet rs = resultSet("a", "a", "b");
        final java.sql.Array displaced = mock(java.sql.Array.class);
        final SQLXML kept = mock(SQLXML.class);
        when(rs.getObject(1)).thenReturn(displaced);
        when(rs.getObject(2)).thenReturn(kept);
        when(rs.getObject(3)).thenReturn(kept);

        final Map<String, Object> row = Jdbc.RowMapper.builder().toMap().apply(rs);

        assertEquals(Map.of("a", kept, "b", kept), row);
        verify(displaced).free();
        verify(kept, never()).free();
    }

    @Test
    void aPrePopulatedCollectionKeepsItsValuesWithTheSupplier() throws SQLException {
        final ResultSet rs = resultSet("arr", "bad");
        final java.sql.Array borrowed = mock(java.sql.Array.class);
        final java.sql.Array added = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("second column");
        when(rs.getObject(1)).thenReturn(added);
        when(rs.getObject(2)).thenThrow(failure);

        final Jdbc.RowMapper<List<Object>> mapper = Jdbc.RowMapper.builder().toCollection(size -> {
            final List<Object> list = new ArrayList<>();
            list.add(borrowed);
            return list;
        });

        assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs)));
        verify(borrowed, never()).free();
        verify(added, never()).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "toArray", "toList", "toCollection" })
    void aBiRowMapperGetterRowThatCannotBeCompletedFreesItsHandles(final String factory) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array array = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("second column");
        when(rs.getObject(1)).thenReturn(array);
        when(rs.getObject(2)).thenThrow(failure);

        final Jdbc.ColumnGetter<Object> getter = Jdbc.ColumnGetter.GET_OBJECT;
        final Jdbc.BiRowMapper<?> mapper = switch (factory) {
            case "toArray" -> Jdbc.BiRowMapper.toArray(getter);
            case "toList" -> Jdbc.BiRowMapper.toList(getter);
            case "toCollection" -> Jdbc.BiRowMapper.toCollection(getter, ArrayList::new);
            default -> throw new AssertionError(factory);
        };

        assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("a", "b"))));
        verify(array).free();
    }

    @ParameterizedTest
    @ValueSource(classes = { Object[].class, List.class, Map.class })
    void aBiRowMapperBuilderRowWithCustomGettersThatCannotBeCompletedFreesItsHandles(final Class<?> target) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array array = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("third column");
        when(rs.getInt(1)).thenReturn(1);
        when(rs.getObject(2)).thenReturn(array);
        when(rs.getObject(3)).thenThrow(failure);

        final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.builder().getInt("id").to(target);

        assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("id", "arr", "bad"))));
        verify(array).free();
    }

    @Test
    void aBiRowMapperBuilderMapWithCustomGettersFreesAHandleDisplacedByARepeatedLabel() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array displaced = mock(java.sql.Array.class);
        when(rs.getInt(1)).thenReturn(1);
        when(rs.getObject(2)).thenReturn(displaced);
        when(rs.getObject(3)).thenReturn(3);

        final Map<?, ?> row = Jdbc.BiRowMapper.builder().getInt("id").to(Map.class).apply(rs, List.of("id", "a", "a"));

        assertEquals(Map.of("id", 1, "a", 3), row);
        verify(displaced).free();
    }

    @Test
    void anArrayStoreFailureFreesThePendingHandle() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array array = mock(java.sql.Array.class);
        when(rs.getString(1)).thenReturn("x");
        when(rs.getArray(2)).thenReturn(array);

        final Jdbc.BiRowMapper<String[]> mapper = Jdbc.BiRowMapper.builder().get("b", Jdbc.ColumnGetter.owned(ResultSet::getArray)).to(String[].class);

        assertThrows(ArrayStoreException.class, () -> mapper.apply(rs, List.of("a", "b")));
        verify(array).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aDisplacedHandleCanStillBelongToAnotherRow(final boolean biMapper) throws SQLException {
        final ResultSet rs = resultSet("a", "a");
        final java.sql.Array earlier = mock(java.sql.Array.class);
        final java.sql.Array later = mock(java.sql.Array.class);
        final java.sql.Array discarded = mock(java.sql.Array.class);
        when(rs.next()).thenReturn(true, true, true, false);
        when(rs.getObject(1)).thenReturn(later, earlier, discarded);
        when(rs.getObject(2)).thenReturn(earlier, "other", later);

        final List<? extends Map> rows = biMapper
                ? Jdbc.BiResultExtractor.toList(Jdbc.BiRowMapper.builder(Jdbc.ColumnGetter.owned(ResultSet::getObject)).to(Map.class))
                        .apply(rs, List.of("a", "a"))
                : Jdbc.ResultExtractor.toList(Jdbc.RowMapper.builder().toMap()).apply(rs);

        assertSame(earlier, rows.get(0).get("a"));
        assertSame(later, rows.get(2).get("a"));
        verify(earlier, never()).free();
        verify(later, never()).free();
        verify(discarded).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "array", "builderArray", "builderMap", "builderList", "biArray", "biBuilderArray", "biBuilderMap", "biBuilderList" })
    void laterFailureReleasesCompletedAndPartialRowsOnce(final String kind) throws SQLException {
        final ResultSet rs = resultSet("a", "b", "c");
        final java.sql.Array shared = mock(java.sql.Array.class);
        final SQLXML first = mock(SQLXML.class);
        final SQLException failure = new SQLException("second row");
        when(rs.next()).thenReturn(true, true);
        when(rs.getObject(1)).thenReturn(shared);
        when(rs.getObject(2)).thenReturn(first).thenThrow(failure);
        final Jdbc.ColumnGetter<Object> getter = Jdbc.ColumnGetter.owned(ResultSet::getObject);
        final var single = Jdbc.RowMapper.builder(getter);
        final var bi = Jdbc.BiRowMapper.builder(getter);
        final Jdbc.ResultExtractor<?> extractor = switch (kind) {
            case "array" -> Jdbc.ResultExtractor.toList(Jdbc.RowMapper.toArray(getter));
            case "builderArray" -> Jdbc.ResultExtractor.toList(single.toArray());
            case "builderMap" -> Jdbc.ResultExtractor.toList(single.toMap());
            case "builderList" -> Jdbc.ResultExtractor.toList(single.toList());
            default -> {
                final Jdbc.BiRowMapper<?> mapper = switch (kind) {
                    case "biArray" -> Jdbc.BiRowMapper.toArray(getter);
                    case "biBuilderArray" -> bi.to(Object[].class);
                    case "biBuilderMap" -> bi.to(Map.class);
                    case "biBuilderList" -> bi.to(List.class);
                    default -> throw new AssertionError(kind);
                };
                yield r -> Jdbc.BiResultExtractor.toList(mapper).apply(r, List.of("a", "b", "c"));
            }
        };

        assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs)));
        verify(first).free();
        verify(shared).free();
    }

    @Test
    void suppliedMapProtectsItsOverwrittenAndRetainedHandlesOnFailure() throws SQLException {
        final ResultSet rs = resultSet("a", "b");
        final java.sql.Array overwritten = mock(java.sql.Array.class);
        final SQLXML retained = mock(SQLXML.class);
        final Map<String, Object> borrowed = new HashMap<>();
        borrowed.put("a", overwritten);
        final SQLException failure = new SQLException("cursor");
        when(rs.next()).thenReturn(true, true).thenThrow(failure);
        when(rs.getObject(1)).thenReturn(overwritten, "replacement");
        when(rs.getObject(2)).thenReturn(retained);
        final var maps = List.of(new HashMap<String, Object>(), borrowed).iterator();
        final var extractor = Jdbc.ResultExtractor.toList(Jdbc.RowMapper.builder().toMap(size -> maps.next()));

        assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs)));
        verify(overwritten, never()).free();
        verify(retained, never()).free();
    }

    @Test
    void completedRowsKeepTheirHandles() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array array = mock(java.sql.Array.class);
        when(rs.getObject(1)).thenReturn(array);

        final Object[] row = Jdbc.BiRowMapper.toArray(Jdbc.ColumnGetter.GET_OBJECT).apply(rs, List.of("a"));

        assertArrayEquals(new Object[] { array }, row);
        verify(array, never()).free();
    }
}
