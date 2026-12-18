package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Blob;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.ColumnGetter;
import com.landawn.abacus.jdbc.Jdbc.RowMapper;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.stream.Stream;

/**
 * Getter-based mappers that create their row container ({@code toArray/toList(ColumnGetter)} and the builder's
 * {@code toArray()/toList()}) hand the whole row to the query until delivery: a duplicate row or a failed close
 * releases the handles of the completed row. Supplied collections and borrowed handles stay with their owner.
 * A mixed row transfers only the handles read by predefined, class-based, or explicitly owned getters.
 */
class AbstractQueryGetterRowOwnershipTest extends PreparedQueryTestSupport {

    private static RowMapper<?> rowMapper(final String kind) {
        return switch (kind) {
            case "toArray" -> RowMapper.toArray(ColumnGetter.GET_BLOB);
            case "toList" -> RowMapper.toList(ColumnGetter.GET_BLOB);
            case "builderToArray" -> RowMapper.builder().get(1, ColumnGetter.GET_BLOB).toArray();
            case "builderToList" -> RowMapper.builder().get(1, ColumnGetter.GET_BLOB).toList();
            default -> RowMapper.toCollection(ColumnGetter.GET_BLOB, size -> new ArrayList<>());
        };
    }

    private static BiRowMapper<?> biRowMapper(final String kind) {
        return switch (kind) {
            case "toArray" -> BiRowMapper.toArray(ColumnGetter.GET_BLOB);
            case "toList" -> BiRowMapper.toList(ColumnGetter.GET_BLOB);
            default -> BiRowMapper.toCollection(ColumnGetter.GET_BLOB, size -> new ArrayList<>());
        };
    }

    @ParameterizedTest
    @ValueSource(strings = { "toArray", "toList", "builderToArray", "builderToList", "toCollection" })
    void aDuplicateRowReleasesTheCompletedRowOfAMapperCreatedContainer(final String kind) throws SQLException {
        final Blob handle = mock(Blob.class);
        when(mockResultSet.next()).thenReturn(true, true);
        when(mockResultSet.getBlob(1)).thenReturn(handle);

        assertThrows(DuplicateResultException.class, () -> query.findOnlyOne(rowMapper(kind)));
        verify(handle, kind.equals("toCollection") ? never() : times(1)).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "findFirst", "findOnlyOne", "list", "stream" })
    void aFailedCloseReleasesTheCompletedRow(final String mode) throws SQLException {
        final Blob handle = mock(Blob.class);
        final IllegalStateException failure = new IllegalStateException("close");
        final PreparedQuery read = new PreparedQuery(mockPreparedStatement).onClose(() -> {
            throw failure;
        });
        when(mockPreparedStatement.executeQuery()).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getBlob(1)).thenReturn(handle);
        final RowMapper<?> mapper = RowMapper.toList(ColumnGetter.GET_BLOB);

        if (mode.equals("stream")) {
            try (Stream<?> rows = read.stream(mapper)) {
                when(mockResultSet.getBlob(1)).thenAnswer(invocation -> {
                    rows.close();
                    return handle;
                });
                assertSame(failure, assertThrows(IllegalStateException.class, rows::toList));
            }
        } else {
            assertSame(failure, assertThrows(IllegalStateException.class, () -> {
                switch (mode) {
                    case "findFirst" -> read.findFirst(mapper);
                    case "findOnlyOne" -> read.findOnlyOne(mapper);
                    default -> read.list(mapper);
                }
            }));
        }
        verify(handle).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "toArray", "toList", "toCollection" })
    void aDuplicateRowReleasesTheCompletedRowOfABiMapperCreatedContainer(final String kind) throws SQLException {
        final Blob handle = mock(Blob.class);
        when(mockResultSet.next()).thenReturn(true, true);
        when(mockResultSet.getBlob(1)).thenReturn(handle);

        assertThrows(DuplicateResultException.class, () -> query.findOnlyOne(biRowMapper(kind)));
        verify(handle, kind.equals("toCollection") ? never() : times(1)).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "default", "named", "owned", "class", "borrowedDefault", "borrowed", "exactOwned", "exactBorrowed" })
    void scalarOwnershipFollowsTheGetterForTheActualLabel(final String kind) throws SQLException {
        final Blob handle = mock(Blob.class);
        when(mockResultSet.next()).thenReturn(true, true);
        when(mockResultSet.getBlob(1)).thenReturn(handle);
        final ColumnGetter<Blob> borrowed = (rs, index) -> handle;
        final BiRowMapper<Blob> mapper = switch (kind) {
            case "default" -> BiRowMapper.builder(ColumnGetter.GET_BLOB).to(Blob.class);
            case "named" -> BiRowMapper.builder().get("name", ColumnGetter.GET_BLOB).to(Blob.class);
            case "owned" -> BiRowMapper.builder().get("name", ColumnGetter.owned(ResultSet::getBlob)).to(Blob.class);
            case "class" -> BiRowMapper.builder().getObject("name", Blob.class).to(Blob.class);
            case "borrowedDefault" -> BiRowMapper.builder(borrowed).get("NAME", ColumnGetter.GET_BLOB).to(Blob.class);
            case "exactOwned" -> BiRowMapper.builder().get("name", ColumnGetter.GET_BLOB).get("NAME", borrowed).to(Blob.class);
            case "exactBorrowed" -> BiRowMapper.builder().get("name", borrowed).get("NAME", ColumnGetter.GET_BLOB).to(Blob.class);
            default -> BiRowMapper.builder().get("name", borrowed).to(Blob.class);
        };
        assertThrows(DuplicateResultException.class, () -> query.findOnlyOne(mapper));
        verify(handle, kind.equals("borrowed") || kind.equals("exactBorrowed") ? never() : times(1)).free();
    }

    @SuppressWarnings("deprecation")
    @ParameterizedTest
    @ValueSource(strings = { "list", "adapter", "delivered" })
    void aScalarBuilderTransfersItsHandleOnlyOnDelivery(final String kind) throws SQLException {
        final Blob handle = mock(Blob.class);
        when(mockResultSet.getBlob(1)).thenReturn(handle);
        final BiRowMapper<Blob> mapper = BiRowMapper.builder().get("name", ColumnGetter.GET_BLOB).to(Blob.class);
        if (kind.equals("delivered")) {
            when(mockResultSet.next()).thenReturn(true, false);
            assertSame(handle, query.list(mapper).getFirst());
            verify(handle, never()).free();
        } else {
            final SQLException failure = new SQLException("advance");
            when(mockResultSet.next()).thenReturn(true).thenThrow(failure);
            if (kind.equals("adapter")) {
                assertSame(failure, assertThrows(SQLException.class, () -> query.list(mapper.toRowMapper())));
            } else {
                assertSame(failure, assertThrows(SQLException.class, () -> query.list(mapper)));
            }
            verify(handle).free();
        }
    }

    @Test
    void aFailedListKeepsAHandleLentByAMixedScalarBuilderGetter() throws SQLException {
        final Blob external = mock(Blob.class);
        final SQLException failure = new SQLException("next");
        when(mockResultSet.next()).thenReturn(true, true).thenThrow(failure);
        when(mockResultSet.getBlob(1)).thenReturn(mock(Blob.class));
        final ColumnGetter<Blob> borrowed = (rs, columnIndex) -> external;
        final BiRowMapper<Blob> mapper = BiRowMapper.builder().get("name", borrowed).to(Blob.class);

        assertSame(failure, assertThrows(SQLException.class, () -> query.list(mapper)));
        verify(external, never()).free();
    }

    @Test
    void aMixedScalarValueThatIsACollectionIsNotTraversedOnFailure() throws SQLException {
        final Blob external = mock(Blob.class);
        final List<Blob> value = List.of(external);
        when(mockResultSet.next()).thenReturn(true, true);
        final ColumnGetter<Object> borrowed = (rs, columnIndex) -> value;
        final BiRowMapper<Object> mapper = BiRowMapper.builder().get("name", borrowed).to(Object.class);

        assertThrows(DuplicateResultException.class, () -> query.findOnlyOne(mapper));
        verify(external, never()).free();
    }

    @Test
    void aMixedScalarBuilderReleasesAHandleFromAResolvedGetObjectGetter() throws SQLException {
        final Blob owned = mock(Blob.class);
        final Blob external = mock(Blob.class);
        when(mockResultSet.next()).thenReturn(true, true);
        when(mockResultSet.getBlob(1)).thenReturn(owned);
        final ColumnGetter<Blob> borrowedDefault = (rs, columnIndex) -> external;
        final BiRowMapper<Blob> mapper = BiRowMapper.builder(borrowedDefault).get("name", ColumnGetter.GET_OBJECT).to(Blob.class);

        assertThrows(DuplicateResultException.class, () -> query.findOnlyOne(mapper));
        verify(owned).free();
        verify(external, never()).free();
    }

    @Test
    void onlyBuildersThatMayBorrowHandlesNeedMixedCleanup() {
        for (final Class<?> type : List.of(Object[].class, List.class, Map.class)) {
            assertFalse(BiRowMapper.builder().getInt("id").to(type) instanceof Jdbc.MixedColumns);
            assertFalse(BiRowMapper.builder(ColumnGetter.GET_BLOB).to(type) instanceof Jdbc.MixedColumns);
            assertFalse(BiRowMapper.builder().get("name", ColumnGetter.owned(ResultSet::getBlob)).to(type) instanceof Jdbc.MixedColumns);
            assertTrue(BiRowMapper.builder().get("name", ResultSet::getBlob).to(type) instanceof Jdbc.MixedColumns);
            assertTrue(BiRowMapper.builder(ResultSet::getBlob).getInt("id").to(type) instanceof Jdbc.MixedColumns);
        }
    }

    // A custom getter can return a handle the caller still owns, here one that was not read from the cursor.
    private static ColumnGetter<Blob> lending(final Blob external) {
        return (rs, columnIndex) -> rs.getBlob(columnIndex) == null ? null : external;
    }

    private static RowMapper<?> customGetterRowMapper(final String kind, final ColumnGetter<?> getter) {
        return switch (kind) {
            case "toArray" -> RowMapper.toArray(getter);
            case "toList" -> RowMapper.toList(getter);
            case "builderToArray" -> RowMapper.builder().get(1, getter).toArray();
            case "builderToList" -> RowMapper.builder().get(1, getter).toList();
            case "builderDefaultToArray" -> RowMapper.builder(getter).toArray();
            case "builderDefaultToList" -> RowMapper.builder(getter).toList();
            case "biToArrayAdapter" -> BiRowMapper.toArray(getter).toRowMapper();
            default -> BiRowMapper.toList(getter).toRowMapper();
        };
    }

    private static BiRowMapper<?> customGetterBiRowMapper(final String kind, final ColumnGetter<?> getter) {
        return switch (kind) {
            case "toArray" -> BiRowMapper.toArray(getter);
            case "toList" -> BiRowMapper.toList(getter);
            case "builderToArray" -> BiRowMapper.builder().get("name", getter).to(Object[].class);
            case "builderToList" -> BiRowMapper.builder().get("name", getter).to(List.class);
            case "rowToArrayAdapter" -> RowMapper.toArray(getter).toBiRowMapper();
            default -> RowMapper.toList(getter).toBiRowMapper();
        };
    }

    @ParameterizedTest
    @ValueSource(strings = { "toArray", "toList", "builderToArray", "builderToList", "builderDefaultToArray", "builderDefaultToList", "biToArrayAdapter",
            "biToListAdapter" })
    void aDuplicateRowKeepsAHandleSuppliedByACustomGetter(final String kind) throws SQLException {
        final Blob external = mock(Blob.class);
        when(mockResultSet.next()).thenReturn(true, true);
        when(mockResultSet.getBlob(1)).thenReturn(mock(Blob.class));

        assertThrows(DuplicateResultException.class, () -> query.findOnlyOne(customGetterRowMapper(kind, lending(external))));
        verify(external, never()).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "toArray", "toList", "builderToArray", "builderToList", "rowToArrayAdapter", "rowToListAdapter" })
    void aDuplicateRowKeepsAHandleSuppliedByACustomGetterOfABiMapper(final String kind) throws SQLException {
        final Blob external = mock(Blob.class);
        when(mockResultSet.next()).thenReturn(true, true);
        when(mockResultSet.getBlob(1)).thenReturn(mock(Blob.class));

        assertThrows(DuplicateResultException.class, () -> query.findOnlyOne(customGetterBiRowMapper(kind, lending(external))));
        verify(external, never()).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "toArray", "toList", "builderToArray", "builderToList" })
    void mixedRowsReleaseOnlyTheBuiltInGettersHandles(final String kind) throws SQLException {
        // Column 1 is read by a built-in getter, column 2 by a custom one: the row mixes owned and borrowed values.
        final Blob owned = mock(Blob.class);
        final Blob external = mock(Blob.class);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("data");
        when(mockResultSet.next()).thenReturn(true, true);
        when(mockResultSet.getBlob(1)).thenReturn(owned);
        when(mockResultSet.getBlob(2)).thenReturn(mock(Blob.class));
        final ColumnGetter<Blob> custom = lending(external);
        final RowMapper<?> mapper = switch (kind) {
            case "builderToArray" -> RowMapper.builder(ColumnGetter.GET_BLOB).get(2, custom).toArray();
            case "builderToList" -> RowMapper.builder(ColumnGetter.GET_BLOB).get(2, custom).toList();
            case "toArray" -> RowMapper.toArray((rs, columnIndex) -> columnIndex == 1 ? rs.getBlob(1) : custom.get(rs, columnIndex));
            default -> RowMapper.toList((rs, columnIndex) -> columnIndex == 1 ? rs.getBlob(1) : custom.get(rs, columnIndex));
        };

        assertThrows(DuplicateResultException.class, () -> query.findOnlyOne(mapper));
        // A single custom getter owns both of its outputs. Only the builder declares column 1 as a built-in.
        verify(owned, kind.startsWith("builder") ? times(1) : never()).free();
        verify(external, never()).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "findFirst", "findOnlyOne", "list", "stream" })
    void aFailedCloseKeepsAHandleSuppliedByACustomGetter(final String mode) throws SQLException {
        final Blob external = mock(Blob.class);
        final IllegalStateException failure = new IllegalStateException("close");
        final PreparedQuery read = new PreparedQuery(mockPreparedStatement).onClose(() -> {
            throw failure;
        });
        when(mockPreparedStatement.executeQuery()).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getBlob(1)).thenReturn(mock(Blob.class));
        final RowMapper<?> mapper = RowMapper.toList(lending(external));

        if (mode.equals("stream")) {
            try (Stream<?> rows = read.stream(mapper)) {
                when(mockResultSet.getBlob(1)).thenAnswer(invocation -> {
                    rows.close();
                    return mock(Blob.class);
                });
                assertSame(failure, assertThrows(IllegalStateException.class, rows::toList));
            }
        } else {
            assertSame(failure, assertThrows(IllegalStateException.class, () -> {
                switch (mode) {
                    case "findFirst" -> read.findFirst(mapper);
                    case "findOnlyOne" -> read.findOnlyOne(mapper);
                    default -> read.list(mapper);
                }
            }));
        }
        verify(external, never()).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "findFirst", "findOnlyOne", "list", "stream", "adapter", "labelledMap", "map" })
    void aFailedCloseOfMixedRowsReleasesOnlyOwnedHandles(final String mode) throws SQLException {
        final Blob owned = mock(Blob.class);
        final Blob external = mock(Blob.class);
        final IllegalStateException failure = new IllegalStateException("close");
        final PreparedQuery read = new PreparedQuery(mockPreparedStatement).onClose(() -> {
            throw failure;
        });
        when(mockPreparedStatement.executeQuery()).thenReturn(mockResultSet);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("data");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getBlob(1)).thenReturn(owned);
        final ColumnGetter<Blob> borrowed = (rs, index) -> external;
        final RowMapper<?> mapper = RowMapper.builder().get(1, ColumnGetter.GET_BLOB).get(2, borrowed).toArray();

        assertSame(failure, assertThrows(IllegalStateException.class, () -> {
            switch (mode) {
                case "findFirst" -> read.findFirst(mapper);
                case "findOnlyOne" -> read.findOnlyOne(mapper);
                case "adapter" -> read.list(mapper.toBiRowMapper().toRowMapper());
                case "map" -> read.list(RowMapper.builder().get(1, ColumnGetter.GET_BLOB).get(2, borrowed).toMap());
                case "labelledMap" -> read.list(BiRowMapper.builder(ColumnGetter.GET_BLOB).get("data", borrowed).to(Map.class));
                case "stream" -> {
                    try (Stream<?> rows = read.stream(mapper)) {
                        when(mockResultSet.getBlob(1)).thenAnswer(invocation -> {
                            rows.close();
                            return owned;
                        });
                        rows.toList();
                    }
                }
                default -> read.list(mapper);
            }
        }));
        verify(owned).free();
        verify(external, never()).free();
    }

    @Test
    void duplicateRowsDoNotReleaseDisplacedMapHandlesTwice() throws SQLException {
        final Blob displaced = mock(Blob.class);
        final Blob retained = mock(Blob.class);
        final Blob external = mock(Blob.class);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(3);
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("name");
        when(mockResultSetMetaData.getColumnLabel(3)).thenReturn("extra");
        when(mockResultSet.next()).thenReturn(true, true);
        when(mockResultSet.getBlob(1)).thenReturn(displaced);
        when(mockResultSet.getBlob(2)).thenReturn(retained);
        final RowMapper<?> mapper = RowMapper.builder(ColumnGetter.GET_BLOB).get(3, (rs, i) -> external).toMap();

        assertThrows(DuplicateResultException.class, () -> query.findOnlyOne(mapper));
        verify(displaced).free();
        verify(retained).free();
        verify(external, never()).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "duplicate", "advance", "partial", "borrowedOnly", "overriddenDefault" })
    void mixedRowsProtectBorrowedIdentitiesAndReleaseOtherColumns(final String mode) throws SQLException {
        final Blob external = mock(Blob.class);
        final Blob owned = mock(Blob.class);
        final SQLException failure = new SQLException("read");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(3);
        when(mockResultSet.next()).thenReturn(true, true);
        when(mockResultSet.getBlob(1)).thenReturn(owned);
        when(mockResultSet.getBlob(2)).thenReturn(external);
        final ColumnGetter<Blob> borrowed = (rs, index) -> external;
        final RowMapper.RowMapperBuilder builder = RowMapper.builder(borrowed).get(1, ColumnGetter.GET_BLOB).get(2, ColumnGetter.GET_BLOB);
        switch (mode) {
            case "partial" -> {
                when(mockResultSet.getBlob(2)).thenThrow(failure);
                assertSame(failure, assertThrows(SQLException.class, () -> query.list(builder.get(1, borrowed).toList())));
            }
            case "advance", "borrowedOnly" -> {
                when(mockResultSet.next()).thenReturn(true).thenThrow(failure);
                final RowMapper<?> mapper = mode.equals("advance") ? builder.toArray() : RowMapper.toList(borrowed);
                assertSame(failure, assertThrows(SQLException.class, () -> query.list(mapper)));
            }
            case "overriddenDefault" -> {
                when(mockResultSet.getBlob(2)).thenReturn(owned);
                assertThrows(DuplicateResultException.class, () -> query.findOnlyOne(builder.getString(3).toArray()));
            }
            default -> assertThrows(DuplicateResultException.class, () -> query.findOnlyOne(builder.toList()));
        }
        verify(external, never()).free();
        verify(owned, mode.equals("partial") || mode.equals("borrowedOnly") ? never() : times(1)).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "toArray", "toList", "builderToArray", "builderToList", "biToArrayAdapter" })
    void anExplicitTypeGetterMayLendItsHandle(final String kind) throws SQLException {
        // Like ColumnOne.get(Type), a getter for an explicit Type may return a borrowed handle.
        final Blob handle = mock(Blob.class);
        when(mockResultSet.next()).thenReturn(true, true);
        when(mockResultSet.getBlob(1)).thenReturn(handle);

        assertThrows(DuplicateResultException.class, () -> query.findOnlyOne(customGetterRowMapper(kind, ColumnGetter.forType(Type.<Blob> of(Blob.class)))));
        verify(handle, never()).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "toArray", "toList", "builderToArray", "builderToList", "builderDefaultToArray", "biToArrayAdapter", "biToListAdapter",
            "builderGetObject" })
    void aDuplicateRowReleasesTheRowOfAClassBasedGetter(final String kind) throws SQLException {
        final Blob handle = mock(Blob.class);
        when(mockResultSet.next()).thenReturn(true, true);
        when(mockResultSet.getBlob(1)).thenReturn(handle);

        final RowMapper<?> mapper = kind.equals("builderGetObject") ? RowMapper.builder().getObject(1, Blob.class).toList()
                : customGetterRowMapper(kind, ColumnGetter.forType(Blob.class));
        assertThrows(DuplicateResultException.class, () -> query.findOnlyOne(mapper));
        verify(handle, times(1)).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "toArray", "toList", "rowToArrayAdapter", "rowToListAdapter" })
    void aDuplicateRowReleasesTheRowOfABuiltInGetterOfABiMapper(final String kind) throws SQLException {
        final Blob handle = mock(Blob.class);
        when(mockResultSet.next()).thenReturn(true, true);
        when(mockResultSet.getBlob(1)).thenReturn(handle);

        assertThrows(DuplicateResultException.class, () -> query.findOnlyOne(customGetterBiRowMapper(kind, ColumnGetter.GET_BLOB)));
        verify(handle, times(1)).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "toArray", "toList" })
    void aDeliveredRowIsNotReleased(final String kind) throws SQLException {
        final Blob handle = mock(Blob.class);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getBlob(1)).thenReturn(handle);

        final List<?> rows = query.list(rowMapper(kind));
        assertEquals(1, rows.size());
        verify(handle, never()).free();
    }
}
