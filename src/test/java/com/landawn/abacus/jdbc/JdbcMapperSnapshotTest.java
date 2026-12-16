package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.anyMap;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.AbstractList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;

@Tag("2025")
class JdbcMapperSnapshotTest {
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void layoutComparisonRejectsBothShortAndLongLabelSequences(final boolean grow) throws SQLException {
        final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.to(Map.class);
        final List<String> shorter = List.of("id");
        final List<String> longer = List.of("id", "name");
        final List<String> initial = grow ? shorter : longer;
        final List<String> current = grow ? longer : shorter;
        final List<String> labels = new AbstractList<>() {
            private boolean first = true;

            @Override
            public int size() {
                // A live view can be resized between the size check and the first label read.
                if (first) {
                    first = false;
                    return initial.size();
                }
                return current.size();
            }

            @Override
            public String get(final int index) {
                return current.get(index);
            }
        };
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getObject(1)).thenReturn(1);
        when(rs.getObject(2)).thenReturn("one");
        mapper.apply(rs, initial);

        final Map<String, Object> expected = grow ? Map.of("id", 1, "name", "one") : Map.of("id", 1);
        assertEquals(expected, mapper.apply(rs, labels));
        assertEquals(expected, mapper.apply(rs, labels));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void nestedMappingWhileCopyingLabelsCannotReplaceBuilderGetters(final boolean custom) throws SQLException {
        // Keep exercising the getter plan as well as the default mapper's direct read.
        final Jdbc.BiRowMapper<?> mapper = custom ? Jdbc.BiRowMapper.builder(JdbcUtil::getColumnValue).to(Map.class) : Jdbc.BiRowMapper.builder().to(Map.class);
        final ResultSet inner = mock(ResultSet.class);
        final ResultSet outer = mock(ResultSet.class);
        when(inner.getObject(1)).thenReturn("inner");
        when(outer.getObject(1)).thenReturn(1);
        when(outer.getObject(2)).thenReturn("one");
        final List<String> labels = new AbstractList<>() {
            @Override
            public int size() {
                return 2;
            }

            @Override
            public String get(final int index) {
                if (index == 0) {
                    try {
                        assertEquals(Map.of("key", "inner"), mapper.apply(inner, List.of("key")));
                    } catch (final SQLException e) {
                        throw new AssertionError(e);
                    }
                    return "id";
                }
                return "name";
            }
        };

        assertEquals(Map.of("id", 1, "name", "one"), mapper.apply(outer, labels));
        assertEquals(Map.of("id", 1, "name", "one"), mapper.apply(outer, labels));
    }

    @ParameterizedTest
    @ValueSource(strings = { "array", "list", "map", "converter", "custom", "bean", "disposable" })
    void columnPlansAndCacheUseTheSameLabelSnapshot(final String target) throws SQLException {
        final Jdbc.BiRowMapper<?> mapper = switch (target) {
            case "array" -> Jdbc.BiRowMapper.to(Object[].class, name -> true, null);
            case "list" -> Jdbc.BiRowMapper.to(List.class, name -> true, null);
            case "map" -> Jdbc.BiRowMapper.to(Map.class, name -> true, null);
            case "converter" -> Jdbc.BiRowMapper.toMap(name -> "out_" + name);
            case "custom" -> Jdbc.BiRowMapper.builder().get("value", Jdbc.ColumnGetter.GET_OBJECT).to(Map.class);
            case "bean" -> Jdbc.BiRowMapper.builder().to(Payload.class);
            case "disposable" -> Jdbc.BiRowMapper.toDisposableObjArray(Payload.class);
            default -> throw new AssertionError(target);
        };
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getObject(1)).thenReturn("one");
        final CountingLabels labels = new CountingLabels("value");

        mapper.apply(rs, labels);
        mapper.apply(rs, labels);
        assertEquals(1, labels.reads, "One snapshot must supply both the column plan and the cached layout");
    }

    @ParameterizedTest
    @ValueSource(classes = { Object[].class, List.class, Map.class })
    void filteredRowsReleaseOnlyTheCellsReadBeforeFailure(final Class<?> target) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.SQLXML handle = mock(java.sql.SQLXML.class);
        final SQLException failure = new SQLException("third");
        when(rs.getObject(2)).thenReturn(handle);
        when(rs.getObject(3)).thenThrow(failure);
        final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.to(target, name -> !"skip".equals(name), null);

        assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("skip", "handle", "bad"))));
        verify(rs, never()).getObject(1);
        verify(handle).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "typed", "builder", "converted", "default", "ordered", "converter" })
    void duplicateKeysReleaseOnlyHandlesMissingFromTheFinishedRow(final String mode) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array discarded = mock(java.sql.Array.class);
        final java.sql.SQLXML kept = mock(java.sql.SQLXML.class);
        when(rs.getObject(1)).thenReturn(discarded);
        when(rs.getObject(2)).thenReturn(kept);
        when(rs.getObject(3)).thenReturn(7);
        when(rs.getObject(4)).thenReturn(kept);
        final Jdbc.BiRowMapper<?> mapper = mapMapper(mode);
        final List<String> labels = mode.startsWith("convert") ? List.of("a1", "a2", "a3", "b4") : List.of("a", "a", "a", "b");
        // Exercise sequential labels as well as the random-access path.
        final List<String> inputs = mode.equals("ordered") ? new java.util.LinkedList<>(labels) : labels;

        // The driver can return the same handle again under another key, after a collision.
        assertEquals(Map.of("a", 7, "b", kept), mapper.apply(rs, inputs));
        verify(discarded).free();
        verify(kept, never()).free();
        kept.free();
    }

    private static Jdbc.BiRowMapper<?> mapMapper(final String mode) {
        return switch (mode) {
            case "typed" -> Jdbc.BiRowMapper.to(Map.class);
            case "builder" -> Jdbc.BiRowMapper.builder().to(Map.class);
            case "converted" -> Jdbc.BiRowMapper.to(Map.class, null, key -> key.substring(0, 1));
            case "default" -> Jdbc.BiRowMapper.TO_MAP;
            case "ordered" -> Jdbc.BiRowMapper.TO_LINKED_HASH_MAP;
            case "converter" -> Jdbc.BiRowMapper.toMap(key -> key.substring(0, 1));
            default -> throw new AssertionError(mode);
        };
    }

    @ParameterizedTest
    @ValueSource(strings = { "typed", "builder", "converted", "default", "ordered", "converter" })
    void aMapCollisionPreservesHandlesUsedByEarlierAndLaterRows(final String mode) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array earlier = mock(java.sql.Array.class);
        final java.sql.SQLXML later = mock(java.sql.SQLXML.class);
        final java.sql.Array lost = mock(java.sql.Array.class);
        when(rs.next()).thenReturn(true, true, true, true, false);
        when(rs.getObject(1)).thenReturn(lost, earlier, later, lost);
        when(rs.getObject(2)).thenReturn(earlier, 2, 3, later);

        final List<String> labels = mode.startsWith("convert") ? List.of("a1", "a2") : List.of("a", "a");
        final List<?> rows = Jdbc.BiResultExtractor.toList(mapMapper(mode)).apply(rs, labels);
        assertEquals(List.of(Map.of("a", earlier), Map.of("a", 2), Map.of("a", 3), Map.of("a", later)), rows);
        verify(lost).free();
        verify(earlier, never()).free();
        verify(later, never()).free();
        earlier.free();
        later.free();
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void discardedMapHandlesShareCleanupWithCompleteAndPartialRows(final boolean partial, final boolean retained) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array displaced = mock(java.sql.Array.class);
        final java.sql.SQLXML other = mock(java.sql.SQLXML.class);
        final SQLException read = new SQLException("read");
        final SQLException cleanup = new SQLException("discarded");
        when(rs.getObject(1)).thenReturn(displaced, displaced);
        when(rs.getObject(2)).thenReturn(retained ? displaced : other, other);
        if (partial) {
            when(rs.next()).thenReturn(true, true);
            when(rs.getObject(3)).thenReturn(other).thenThrow(read);
        } else {
            when(rs.next()).thenReturn(true, true).thenThrow(read);
            when(rs.getObject(3)).thenReturn(other);
        }
        doThrow(cleanup).when(displaced).free();
        final Jdbc.BiResultExtractor<?> extractor = Jdbc.BiResultExtractor.toList(Jdbc.BiRowMapper.TO_MAP);
        assertSame(read, assertThrows(SQLException.class, () -> extractor.apply(rs, List.of("key", "key", "other"))));
        assertEquals(List.of(cleanup), List.of(read.getSuppressed()));
        verify(displaced).free();
        verify(other).free();
    }

    @Test
    void aFailedFreeOfADiscardedMapHandlePreventsTheWholeDelivery() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array lost = mock(java.sql.Array.class);
        final java.sql.SQLXML kept = mock(java.sql.SQLXML.class);
        final SQLException free = new SQLException("discarded");
        final SQLException secondary = new SQLException("kept");
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getObject(1)).thenReturn(lost);
        when(rs.getObject(2)).thenReturn(1, kept);
        doThrow(free).when(lost).free();
        doThrow(secondary).when(kept).free();

        final Jdbc.BiResultExtractor<?> extractor = Jdbc.BiResultExtractor.toList(Jdbc.BiRowMapper.TO_LINKED_HASH_MAP);
        assertSame(free, assertThrows(SQLException.class, () -> extractor.apply(rs, List.of("key", "key"))));
        assertEquals(List.of(secondary), List.of(free.getSuppressed()));
        verify(lost).free();
        verify(kept).free();
    }

    @Test
    void aFailedImmutableMapWrapperReleasesBothDisplacedAndRetainedValues() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array displaced = mock(java.sql.Array.class);
        final java.sql.SQLXML retained = mock(java.sql.SQLXML.class);
        final IllegalStateException wrapping = new IllegalStateException("wrap map");
        final SQLException cleanup = new SQLException("free");
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(displaced);
        when(rs.getObject(2)).thenReturn(retained);
        when(rs.getObject(3)).thenReturn(retained);
        doThrow(cleanup).when(retained).free();

        // The buffer is complete, but the final wrapper prevents delivery to the collector.
        final Jdbc.BiResultExtractor<?> extractor = Jdbc.BiResultExtractor.toList(Jdbc.BiRowMapper.to(ImmutableMap.class));
        try (var maps = mockStatic(ImmutableMap.class, CALLS_REAL_METHODS)) {
            maps.when(() -> ImmutableMap.wrap(anyMap())).thenThrow(wrapping);
            assertSame(wrapping, assertThrows(IllegalStateException.class, () -> extractor.apply(rs, List.of("key", "key", "other"))));
        }
        assertEquals(List.of(cleanup), List.of(wrapping.getSuppressed()));
        verify(displaced).free();
        verify(retained).free();
    }

    @Test
    void mappingInAFilterDoesNotTransferOwnershipToTheOuterCollection() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSet nested = mock(ResultSet.class);
        final java.sql.Array discarded = mock(java.sql.Array.class);
        final java.sql.SQLXML outer = mock(java.sql.SQLXML.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(outer);
        when(nested.getObject(1)).thenReturn(discarded);
        when(nested.getObject(2)).thenReturn(1);
        final Jdbc.BiResultExtractor<?> extractor = Jdbc.BiResultExtractor.toList((cursor, labels) -> {
            assertEquals(Map.of("x", 1), Jdbc.BiRowMapper.TO_MAP.apply(nested, List.of("x", "x")));
            verify(discarded).free();
            return true;
        }, Jdbc.BiRowMapper.TO_MAP);

        assertEquals(List.of(Map.of("key", outer)), extractor.apply(rs, List.of("key")));
        verify(discarded).free();
        verify(outer, never()).free();
        outer.free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "map", "ordered", "converter", "array", "list", "builderArray", "builderList", "builderMap" })
    void builtInMappersFreeEarlierCellsOnReadFailure(final String mode) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array handle = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("read");
        when(rs.getObject(1)).thenReturn(handle);
        when(rs.getObject(2)).thenThrow(failure);
        final Jdbc.BiRowMapper<?> mapper = switch (mode) {
            case "map" -> Jdbc.BiRowMapper.TO_MAP;
            case "ordered" -> Jdbc.BiRowMapper.TO_LINKED_HASH_MAP;
            case "converter" -> Jdbc.BiRowMapper.toMap(key -> key);
            case "array" -> Jdbc.BiRowMapper.TO_ARRAY;
            case "list" -> Jdbc.BiRowMapper.TO_LIST;
            case "builderArray" -> Jdbc.BiRowMapper.builder().to(Object[].class);
            case "builderList" -> Jdbc.BiRowMapper.builder().to(List.class);
            case "builderMap" -> Jdbc.BiRowMapper.builder().to(Map.class);
            default -> throw new AssertionError(mode);
        };

        assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("a", "b"))));
        verify(handle).free();
    }

    @Test
    void convertedMapSupplierRetainsOwnershipOfExistingEntries() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array existing = mock(java.sql.Array.class);
        final Map<String, Object> supplied = new java.util.HashMap<>();
        supplied.put("a", existing);
        when(rs.getObject(1)).thenReturn(42);
        final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.toMap(key -> key, size -> supplied);

        assertSame(supplied, mapper.apply(rs, List.of("a")));
        assertEquals(42, supplied.get("a"));
        verify(existing, never()).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void duplicateKeyCleanupPreservesEarlierReadFailureAndReleasesRemainingCells(final boolean failRead) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array discarded = mock(java.sql.Array.class);
        final java.sql.SQLXML live = mock(java.sql.SQLXML.class);
        final SQLException read = new SQLException("read");
        final SQLException free = new SQLException("free");
        when(rs.getObject(1)).thenReturn(discarded);
        when(rs.getObject(2)).thenReturn(live);
        if (failRead) {
            when(rs.getObject(3)).thenThrow(read);
        }
        doThrow(free).when(discarded).free();
        final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.to(Map.class);

        final SQLException thrown = assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("key", "key", "other")));
        assertSame(failRead ? read : free, thrown);
        assertEquals(failRead ? List.of(free) : List.of(), List.of(thrown.getSuppressed()));
        verify(discarded).free();
        verify(live).free();
    }

    @Test
    void readFailureCanRecoverHandlesEvenWhenTheMapValuesViewIsBroken() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array first = mock(java.sql.Array.class);
        final java.sql.SQLXML second = mock(java.sql.SQLXML.class);
        final SQLException read = new SQLException("third column");
        final IllegalStateException scan = new IllegalStateException("values");
        final SQLException cleanup = new SQLException("first handle");
        when(rs.getObject(1)).thenReturn(first);
        when(rs.getObject(2)).thenReturn(second);
        when(rs.getObject(3)).thenThrow(read);
        doThrow(cleanup).when(first).free();
        final Map<String, Object> row = new java.util.LinkedHashMap<>() {
            @Override
            public java.util.Collection<Object> values() {
                throw scan;
            }
        };
        final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.toMap(key -> key, count -> row);

        assertSame(read, assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("a", "b", "c"))));
        assertEquals(List.of(scan, cleanup), List.of(read.getSuppressed()));
        verify(first).free();
        verify(second).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aBrokenEntryDoesNotHideTheRemainingReadableMapCells(final boolean fatal) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.SQLXML last = mock(java.sql.SQLXML.class);
        final SQLException read = new SQLException("third column");
        final IllegalStateException scan = new IllegalStateException("values");
        final Throwable entryFailure = fatal ? new InternalError("entry") : new IllegalStateException("entry");
        @SuppressWarnings("unchecked")
        final Map.Entry<String, Object> first = mock(Map.Entry.class);
        when(first.getValue()).thenThrow(entryFailure);
        when(rs.getObject(1)).thenReturn("unreadable");
        when(rs.getObject(2)).thenReturn(last);
        when(rs.getObject(3)).thenThrow(read);
        final Map<String, Object> row = new java.util.LinkedHashMap<>() {
            @Override
            public java.util.Collection<Object> values() {
                throw scan;
            }

            @Override
            public java.util.Set<Map.Entry<String, Object>> entrySet() {
                return new java.util.LinkedHashSet<>(List.of(first, Map.entry("b", get("b"))));
            }
        };

        final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.toMap(key -> key, count -> row);
        final Throwable expected = fatal ? entryFailure : read;
        assertSame(expected, assertThrows(expected.getClass(), () -> mapper.apply(rs, List.of("a", "b", "c"))));
        assertEquals(fatal ? List.of(scan) : List.of(scan, entryFailure), List.of(read.getSuppressed()));
        if (fatal) {
            assertEquals(List.of(read), List.of(entryFailure.getSuppressed()));
        }
        verify(last, fatal ? never() : times(1)).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aFailingValuesIteratorDoesNotReleaseEarlierHandlesAgain(final boolean fatal) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array first = mock(java.sql.Array.class);
        final SQLException read = new SQLException("third column");
        final IllegalStateException scan = new IllegalStateException("values");
        final InternalError vm = new InternalError("values");
        when(rs.getObject(1)).thenReturn(first);
        when(rs.getObject(2)).thenReturn("plain");
        when(rs.getObject(3)).thenThrow(read);
        final Map<String, Object> row = new java.util.LinkedHashMap<>() {
            @Override
            public java.util.Collection<Object> values() {
                return new java.util.ArrayList<>(super.values()) {
                    @Override
                    public java.util.Iterator<Object> iterator() {
                        return stream().map(cell -> {
                            if (cell == first) {
                                return cell;
                            }
                            if (fatal) {
                                throw vm;
                            }
                            throw scan;
                        }).iterator();
                    }
                };
            }
        };
        final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.toMap(key -> key, count -> row);

        final Throwable expected = fatal ? vm : read;
        assertSame(expected, assertThrows(expected.getClass(), () -> mapper.apply(rs, List.of("a", "b", "c"))));
        assertEquals(List.of(fatal ? read : scan), List.of(expected.getSuppressed()));
        verify(first).free();
    }

    @ParameterizedTest
    @ValueSource(classes = { Object[].class, List.class, Map.class, java.util.TreeMap.class })
    void aPartiallyReadRowCanShareAHandleWithACompletedRow(final Class<?> type) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final java.sql.Array shared = mock(java.sql.Array.class);
        final java.sql.SQLXML other = mock(java.sql.SQLXML.class);
        final SQLException read = new SQLException("second row");
        final SQLException cleanup = new SQLException("shared");
        final ResultSet nested = mock(ResultSet.class);
        when(nested.getMetaData()).thenReturn(metadata);
        when(nested.next()).thenReturn(true, false);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);
        when(metadata.getColumnLabel(1)).thenReturn("a");
        when(metadata.getColumnLabel(2)).thenReturn("b");
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getObject(1)).thenReturn(shared);
        when(rs.getObject(2)).thenReturn(other).thenAnswer(invocation -> {
            // A nested collection read must restore the outer mapper's cleanup scope.
            assertEquals(1, Jdbc.ResultExtractor.toList(Object[].class).apply(nested).size());
            throw read;
        });
        doThrow(cleanup).when(shared).free();

        assertSame(read, assertThrows(SQLException.class, () -> Jdbc.ResultExtractor.toList(type).apply(rs)));
        verify(shared).free();
        verify(other).free();
        assertEquals(List.of(cleanup), List.of(read.getSuppressed()));
    }

    @ParameterizedTest
    @ValueSource(classes = { Object[].class, List.class, Map.class, java.util.TreeMap.class })
    void aRepeatedHandleIsFreedOnceWhenReadingOrInsertingAColumnFails(final Class<?> target) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array shared = mock(java.sql.Array.class);
        final SQLException read = new SQLException("read");
        final SQLException cleanup = new SQLException("free");
        when(rs.getObject(1)).thenReturn(shared);
        when(rs.getObject(2)).thenReturn(shared);
        when(rs.getObject(3)).thenThrow(read);
        doThrow(cleanup).when(shared).free();
        final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.to(target);

        final Throwable thrown;
        if (target == java.util.TreeMap.class) {
            // The rejected value also appears under a key that the map accepted.
            thrown = assertThrows(NullPointerException.class, () -> mapper.apply(rs, java.util.Arrays.asList("a", null)));
        } else {
            thrown = assertThrows(SQLException.class, () -> mapper.apply(rs, List.of("a", "b", "c")));
            assertSame(read, thrown);
        }
        verify(shared).free();
        assertEquals(List.of(cleanup), List.of(thrown.getSuppressed()));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedMapInspectionReleasesBothDisplacedAndRetainedHandles(final boolean readFails) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSet displaced = mock(ResultSet.class);
        final java.sql.SQLXML retained = mock(java.sql.SQLXML.class);
        final SQLException read = new SQLException("third column");
        when(rs.getObject(1)).thenReturn(displaced);
        when(rs.getObject(2)).thenReturn(retained);
        when(rs.getObject(3)).thenThrow(read);
        final IllegalStateException failure = new IllegalStateException("values");
        final java.util.concurrent.atomic.AtomicInteger scans = new java.util.concurrent.atomic.AtomicInteger();
        final Map<String, Object> row = new java.util.HashMap<>() {
            @Override
            public java.util.Collection<Object> values() {
                scans.incrementAndGet();
                throw failure;
            }
        };
        final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.toMap(key -> key, count -> row);

        final Throwable expected = readFails ? read : failure;
        final List<String> labels = readFails ? List.of("same", "same", "third") : List.of("same", "same");
        assertSame(expected, assertThrows(expected.getClass(), () -> mapper.apply(rs, labels)));
        assertEquals(1, scans.get());
        assertEquals(readFails ? List.of(failure) : List.of(), List.of(expected.getSuppressed()));
        verify(displaced).close();
        verify(retained).free();
    }

    @Test
    void rejectedMapKeyReleasesBothEarlierCellsAndThePendingValue() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.Array first = mock(java.sql.Array.class);
        final java.sql.SQLXML rejected = mock(java.sql.SQLXML.class);
        when(rs.getObject(1)).thenReturn(first);
        when(rs.getObject(2)).thenReturn(rejected);
        final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.to(java.util.TreeMap.class);

        // A natural-order TreeMap cannot insert a null column label.
        assertThrows(NullPointerException.class, () -> mapper.apply(rs, java.util.Arrays.asList("key", null)));
        verify(first).free();
        verify(rejected).free();
    }

    @Test
    void aRepeatedReferenceSurvivesAKeyCollision() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final java.sql.SQLXML retained = mock(java.sql.SQLXML.class);
        when(rs.getObject(1)).thenReturn(retained);
        when(rs.getObject(2)).thenReturn(retained);
        final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.to(Map.class);

        assertEquals(Map.of("item", retained), mapper.apply(rs, List.of("item", "item")));
        verify(retained, never()).free();
        retained.free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void mapKeysAndLayoutUseOneLabelSnapshot(final boolean builder) throws SQLException {
        final Jdbc.BiRowMapper<?> mapper = builder ? Jdbc.BiRowMapper.builder(JdbcUtil::getColumnValue).to(Map.class) : Jdbc.BiRowMapper.to(Map.class);
        final CountingLabels labels = new CountingLabels("id", "name");
        final ResultSet first = mock(ResultSet.class);
        when(first.getObject(1)).thenReturn(1, 2);
        when(first.getObject(2)).thenReturn("one", "two");

        assertEquals(Map.of("id", 1, "name", "one"), mapper.apply(first, labels));
        assertEquals(Map.of("id", 2, "name", "two"), mapper.apply(first, labels));
        assertEquals(labels.size(), labels.reads, "Copy each label once when the layout is first bound");

        final ResultSet second = mock(ResultSet.class);
        when(second.getObject(1)).thenReturn(3);
        when(second.getObject(2)).thenReturn("three");
        labels.names[0] = "number";
        assertEquals(Map.of("number", 3, "name", "three"), mapper.apply(second, labels));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void beanMapper_readsEachLabelOnceWhenBindingAFlatLayout(final boolean prefixed) throws SQLException {
        final Jdbc.BiRowMapper<Payload> mapper = prefixed ? Jdbc.BiRowMapper.to(Payload.class, Map.of("p", "value")) : Jdbc.BiRowMapper.to(Payload.class);
        final CountingLabels labels = new CountingLabels("value");
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getObject(1)).thenReturn("one", "two");

        assertEquals(new Payload("one"), mapper.apply(rs, labels));
        assertEquals(new Payload("two"), mapper.apply(rs, labels));
        assertEquals(1, labels.reads);
    }

    @Test
    void nestedMappingDuringLabelComparisonCannotReplaceTheOuterLayout() throws SQLException {
        final Jdbc.BiRowMapper<Envelope> mapper = Jdbc.BiRowMapper.to(Envelope.class, Map.of("p", "payload"));
        final ResultSet outer = mock(ResultSet.class);
        final ResultSet inner = mock(ResultSet.class);
        when(outer.getObject(1)).thenReturn("first", "second", "third");
        when(inner.getObject(1)).thenReturn("nested");
        final var labels = new AbstractList<String>() {
            boolean reenter;

            @Override
            public int size() {
                if (reenter) {
                    reenter = false;
                    try {
                        assertEquals("nested", mapper.apply(inner, List.of("p.value")).payload.value);
                    } catch (final SQLException e) {
                        throw new AssertionError(e);
                    }
                }
                return 1;
            }

            @Override
            public String get(final int index) {
                return "key";
            }
        };

        assertEquals("first", mapper.apply(outer, List.of("key")).key);
        labels.reenter = true; // Compare a different list with the cached labels.
        assertEquals("second", mapper.apply(outer, labels).key);
        labels.reenter = true; // Check the fast path for the same list and result set.
        assertEquals("third", mapper.apply(outer, labels).key);
    }

    @Test
    void beanMapper_nestedReadKeepsOuterPropertyPathsWhenTheInnerLayoutIsFlat() throws SQLException {
        final Jdbc.BiRowMapper<Envelope> mapper = Jdbc.BiRowMapper.to(Envelope.class, Map.of("p", "payload"));
        final ResultSet outer = mock(ResultSet.class);
        final ResultSet inner = mock(ResultSet.class);
        when(inner.getObject(1)).thenReturn("inner");
        when(outer.getObject(1)).thenAnswer(call -> {
            assertEquals("inner", mapper.apply(inner, List.of("key")).key);
            return "outer";
        });
        when(outer.getObject(2)).thenReturn("body");

        final Envelope result = mapper.apply(outer, List.of("key", "p.value"));
        assertEquals("outer", result.key);
        assertEquals("body", result.payload.value);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void metadataFailureReleasesPreviousRowAndAllowsRetry(final boolean typed) throws SQLException {
        final Jdbc.RowMapper<DisposableObjArray> mapper = typed ? Jdbc.RowMapper.toDisposableObjArray(Payload.class) : Jdbc.RowMapper.toDisposableObjArray();
        final ResultSet first = mock(ResultSet.class);
        final ResultSet second = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final SQLException failure = new SQLException("cannot read the new result layout");
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("value");
        when(first.getMetaData()).thenReturn(metadata);
        when(second.getMetaData()).thenThrow(failure).thenReturn(metadata);
        final Object payload = new Object();
        when(first.getObject(1)).thenReturn(payload);
        when(second.getObject(1)).thenReturn("next");

        final DisposableObjArray view = mapper.apply(first);
        assertSame(payload, view.get(0));
        assertSame(failure, assertThrows(SQLException.class, () -> mapper.apply(second)));
        // The mapper reuses this buffer. Inspect it directly to avoid GC-dependent assertions.
        assertNull(view.get(0));
        assertEquals("next", mapper.apply(second).get(0));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void toDisposableObjArray_unreadableLabels_clearBufferAndRecover(final boolean typed) throws SQLException {
        final Jdbc.BiRowMapper<DisposableObjArray> mapper = typed ? Jdbc.BiRowMapper.toDisposableObjArray(Payload.class)
                : Jdbc.BiRowMapper.toDisposableObjArray();
        final ResultSet rs = mock(ResultSet.class);
        final List<String> labels = List.of("value");
        final Object payload = new Object();
        when(rs.getObject(1)).thenReturn(payload, "next");
        final IllegalStateException failure = new IllegalStateException("cannot read the new layout");
        final List<String> unreadable = new AbstractList<>() {
            @Override
            public String get(final int index) {
                throw failure;
            }

            @Override
            public int size() {
                throw failure;
            }
        };

        final DisposableObjArray view = mapper.apply(rs, labels);
        assertSame(payload, view.get(0));
        assertSame(failure, assertThrows(IllegalStateException.class, () -> mapper.apply(rs, unreadable)));
        assertNull(view.get(0));
        assertEquals("next", mapper.apply(rs, labels).get(0));
    }

    record Payload(Object value) {
    }

    public static class Envelope {
        public Object key;
        public Body payload;
    }

    public static class Body {
        public Object value;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void nestedMappingDuringAColumnReadKeepsTheOuterLayout(final boolean typed) throws SQLException {
        final Jdbc.BiRowMapper<DisposableObjArray> mapper = typed ? Jdbc.BiRowMapper.toDisposableObjArray(Payload.class)
                : Jdbc.BiRowMapper.toDisposableObjArray();
        final ResultSet outer = mock(ResultSet.class);
        final ResultSet inner = mock(ResultSet.class);
        final List<String> labels = List.of("value", "other");
        when(inner.getObject(1)).thenReturn("inner");
        when(outer.getObject(1)).thenAnswer(call -> {
            assertEquals(List.of("inner"), mapper.apply(inner, List.of("value")).toList());
            return "first";
        }).thenReturn("next");
        when(outer.getObject(2)).thenReturn("second", "again");

        final DisposableObjArray view = mapper.apply(outer, labels);
        assertEquals(List.of("first", "second"), view.toList());
        assertSame(view, mapper.apply(outer, labels));
        assertEquals(List.of("next", "again"), view.toList());
    }

    private static final class CountingLabels extends AbstractList<String> {
        private final String[] names;
        private int reads;

        CountingLabels(final String... names) {
            this.names = names;
        }

        @Override
        public String get(final int index) {
            reads++;
            return names[index];
        }

        @Override
        public int size() {
            return names.length;
        }
    }
}
