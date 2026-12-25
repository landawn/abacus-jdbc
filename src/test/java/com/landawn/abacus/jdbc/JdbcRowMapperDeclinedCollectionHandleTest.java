package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntFunction;

import javax.sql.rowset.serial.SerialBlob;
import javax.sql.rowset.serial.SerialException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

/**
 * The getter-based collection mappers free a JDBC handle that the supplied collection declines to add: nothing else can
 * reach it. A handle the collection holds by identity is kept.
 */
class JdbcRowMapperDeclinedCollectionHandleTest extends TestBase {

    private static ResultSet resultSet(final int columnCount) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metaData = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metaData);
        when(metaData.getColumnCount()).thenReturn(columnCount);
        return rs;
    }

    public static final class Prefixed extends ArrayList<Object> {
        private static final long serialVersionUID = 1L;

        public Prefixed() {
            add("prefix");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aConstructorPrefixDoesNotHideOwnedHandlesOnFailure(final boolean laterRow) throws SQLException {
        final ResultSet rs = resultSet(2);
        final java.sql.Array handle = mock(java.sql.Array.class);
        when(rs.getObject(1)).thenReturn(handle);
        when(rs.next()).thenReturn(true).thenThrow(new SQLException("cursor"));
        if (!laterRow) {
            when(rs.getObject(2)).thenThrow(new SQLException("column"));
        }

        final Jdbc.BiRowMapper<Prefixed> mapper = Jdbc.BiRowMapper.to(Prefixed.class);
        final SQLException failure = assertThrows(SQLException.class, () -> Jdbc.BiResultExtractor.toList(mapper).apply(rs, List.of("a", "b")));
        assertEquals(laterRow ? "cursor" : "column", failure.getMessage());
        verify(handle).free();
    }

    /** Declines every handle after the first. */
    public static final class OneHandleOnly extends ArrayList<Object> {
        private static final long serialVersionUID = 1L;

        @Override
        public boolean add(final Object value) {
            if (JdbcUtil.isResultHandle(value) && stream().anyMatch(JdbcUtil::isResultHandle)) {
                return false;
            }
            return super.add(value);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void aClassMappedListReleasesOnlyTheHandlesNoRowAccepted(final boolean filtered) throws SQLException {
        final ResultSet rs = resultSet(3);
        final java.sql.Array first = mock(java.sql.Array.class);
        final java.sql.Array next = mock(java.sql.Array.class);
        final java.sql.Array dropped = mock(java.sql.Array.class);
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getObject(1)).thenReturn(first, next);
        when(rs.getObject(2)).thenReturn("text");
        when(rs.getObject(3)).thenReturn(next, dropped);
        final Jdbc.BiRowMapper<OneHandleOnly> mapper = filtered ? Jdbc.BiRowMapper.to(OneHandleOnly.class, name -> !"skip".equals(name), null)
                : Jdbc.BiRowMapper.to(OneHandleOnly.class);

        final List<OneHandleOnly> rows = Jdbc.BiResultExtractor.toList(mapper).apply(rs, List.of("a", "skip", "b"));
        assertEquals(filtered ? List.of(List.of(first), List.of(next)) : List.of(List.of(first, "text"), List.of(next, "text")), rows);
        verify(first, never()).free();
        verify(next, never()).free();
        verify(dropped).free();
    }

    private static <C extends Collection<?>> Collection<?> map(final String factory, final ResultSet rs, final IntFunction<C> supplier) throws SQLException {
        return switch (factory) {
            case "RowMapper" -> Jdbc.RowMapper.toCollection(Jdbc.ColumnGetter.GET_OBJECT, supplier).apply(rs);
            case "BiRowMapper" -> Jdbc.BiRowMapper.toCollection(Jdbc.ColumnGetter.GET_OBJECT, supplier).apply(rs, List.of("a", "b", "c"));
            case "builder" -> Jdbc.RowMapper.builder().toCollection(supplier).apply(rs);
            default -> throw new AssertionError(factory);
        };
    }

    @ParameterizedTest
    @ValueSource(strings = { "RowMapper", "BiRowMapper", "builder" })
    void aDeclinedHandleIsFreed(final String factory) throws SQLException {
        final ResultSet rs = resultSet(3);
        final java.sql.Array kept = mock(java.sql.Array.class);
        final java.sql.Array declined = mock(java.sql.Array.class);
        when(rs.getObject(1)).thenReturn(kept);
        when(rs.getObject(2)).thenReturn(declined);
        when(rs.getObject(3)).thenReturn(3);

        final Collection<?> row = map(factory, rs, size -> new OneHandleOnly());

        assertEquals(List.of(kept, 3), row);
        // Before the fix the declined array was dropped without free().
        verify(declined).free();
        verify(kept, never()).free();
    }

    @Test
    void anEqualButDistinctSerialBlobDeclinedByASetIsFreed() throws SQLException {
        final ResultSet rs = resultSet(2);
        final SerialBlob first = new SerialBlob(new byte[] { 1, 2 });
        final SerialBlob second = new SerialBlob(new byte[] { 1, 2 });
        assertEquals(first, second);
        when(rs.getObject(1)).thenReturn(first);
        when(rs.getObject(2)).thenReturn(second);

        // GET_OBJECT would materialize the Blob. Keep the actual handles to exercise HashSet's equality check.
        final Jdbc.ColumnGetter<Object> lob = Jdbc.ColumnGetter.owned(ResultSet::getObject);
        final Set<Object> row = Jdbc.RowMapper.toCollection(lob, size -> new HashSet<Object>()).apply(rs);

        assertEquals(1, row.size());
        assertSame(first, row.iterator().next());
        assertEquals(2, first.length());
        // A freed SerialBlob rejects every further call.
        assertThrows(SerialException.class, second::length);
    }

    @Test
    void aFailedReadReleasesDeclinedAndCompletedHandlesOnceAndProtectsSuppliedCollections() throws SQLException {
        final ResultSet rs = resultSet(2);
        final java.sql.Array borrowed = mock(java.sql.Array.class);
        final java.sql.Array kept = mock(java.sql.Array.class);
        final java.sql.Array dropped = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("cursor");
        when(rs.next()).thenReturn(true, true, true).thenThrow(failure);
        when(rs.getObject(1)).thenReturn(kept, kept, borrowed);
        when(rs.getObject(2)).thenReturn(borrowed, dropped, dropped);
        final OneHandleOnly supplied = new OneHandleOnly();
        supplied.add(borrowed);
        final List<OneHandleOnly> rows = List.of(new OneHandleOnly(), new OneHandleOnly(), supplied);
        final var suppliers = rows.iterator();
        final var mapper = Jdbc.BiRowMapper.toCollection(Jdbc.ColumnGetter.GET_OBJECT, size -> suppliers.next());
        final var extractor = Jdbc.BiResultExtractor.toList(mapper);

        assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs, List.of("a", "b"))));
        verify(kept).free();
        verify(dropped).free();
        verify(borrowed, never()).free();
    }

    @ParameterizedTest
    @CsvSource({ "RowMapper,true", "RowMapper,false", "BiRowMapper,true", "BiRowMapper,false", "builder,true", "builder,false" })
    void aSetCanDeclineABlobHeldByAnotherRow(final String factory, final boolean retainedFirst) throws SQLException {
        final ResultSet rs = resultSet(2);
        final SerialBlob shared = new SerialBlob(new byte[] { 1, 2 });
        final SerialBlob equal = new SerialBlob(new byte[] { 1, 2 });
        final SerialBlob dropped = new SerialBlob(new byte[] { 1, 2 });
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getBlob(1)).thenReturn(retainedFirst ? shared : equal, retainedFirst ? equal : shared);
        when(rs.getBlob(2)).thenReturn(retainedFirst ? dropped : shared, retainedFirst ? shared : dropped);

        final IntFunction<Set<Object>> supplier = size -> new HashSet<>();
        final var getter = Jdbc.ColumnGetter.GET_BLOB;
        final List<Set<Object>> result = switch (factory) {
            case "RowMapper" -> Jdbc.ResultExtractor.toList(Jdbc.RowMapper.toCollection(getter, supplier)).apply(rs);
            case "BiRowMapper" -> Jdbc.BiResultExtractor.toList(Jdbc.BiRowMapper.toCollection(getter, supplier)).apply(rs, List.of("a", "b"));
            case "builder" -> Jdbc.ResultExtractor.toList(Jdbc.RowMapper.builder(getter).toCollection(supplier)).apply(rs);
            default -> throw new AssertionError(factory);
        };

        assertSame(shared, result.get(retainedFirst ? 0 : 1).iterator().next());
        assertSame(equal, result.get(retainedFirst ? 1 : 0).iterator().next());
        assertEquals(2, shared.length());
        assertEquals(2, equal.length());
        assertThrows(SerialException.class, dropped::length);
    }

    @Test
    void theIdenticalHandleDeclinedByASetIsKept() throws SQLException {
        final ResultSet rs = resultSet(2);
        final java.sql.Array shared = mock(java.sql.Array.class);
        when(rs.getObject(1)).thenReturn(shared);
        when(rs.getObject(2)).thenReturn(shared);

        final Set<Object> row = Jdbc.RowMapper.toCollection(Jdbc.ColumnGetter.GET_OBJECT, size -> new HashSet<Object>()).apply(rs);

        assertEquals(Set.of(shared), row);
        verify(shared, never()).free();
    }

    @Test
    void aPrePopulatedSetKeepsTheIdenticalHandleItAlreadyHolds() throws SQLException {
        final ResultSet rs = resultSet(1);
        final java.sql.Array borrowed = mock(java.sql.Array.class);
        when(rs.getObject(1)).thenReturn(borrowed);

        final Set<Object> row = Jdbc.RowMapper.toCollection(Jdbc.ColumnGetter.GET_OBJECT, size -> {
            final Set<Object> set = new HashSet<>();
            set.add(borrowed);
            return set;
        }).apply(rs);

        assertTrue(row.contains(borrowed));
        verify(borrowed, never()).free();
    }

    @Test
    void aFailedFreeOfADeclinedHandleIsReported() throws SQLException {
        final ResultSet rs = resultSet(2);
        final java.sql.Array kept = mock(java.sql.Array.class);
        final java.sql.Array declined = mock(java.sql.Array.class);
        final SQLException freeFailure = new SQLException("free");
        doThrow(freeFailure).when(declined).free();
        when(rs.getObject(1)).thenReturn(kept);
        when(rs.getObject(2)).thenReturn(declined);

        final Jdbc.RowMapper<OneHandleOnly> mapper = Jdbc.RowMapper.toCollection(Jdbc.ColumnGetter.GET_OBJECT, size -> new OneHandleOnly());

        assertSame(freeFailure, assertThrows(SQLException.class, () -> mapper.apply(rs)));
        verify(declined).free();
    }

    @Test
    void aLaterFailureAlsoFreesADeclinedHandle() throws SQLException {
        final ResultSet rs = resultSet(3);
        final java.sql.Array kept = mock(java.sql.Array.class);
        final java.sql.Array declined = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("third column");
        when(rs.getObject(1)).thenReturn(kept);
        when(rs.getObject(2)).thenReturn(declined);
        when(rs.getObject(3)).thenThrow(failure);

        final Jdbc.RowMapper<OneHandleOnly> mapper = Jdbc.RowMapper.toCollection(Jdbc.ColumnGetter.GET_OBJECT, size -> new OneHandleOnly());

        assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs)));
        verify(kept).free();
        verify(declined).free();
    }
}
