package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collector;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc.BiResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.ResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.RowExtractor;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.MappedByKey;
import com.landawn.abacus.jdbc.annotation.MergedById;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Fn;
import com.landawn.abacus.util.ListMultimap;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Suppliers;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.u;
import com.landawn.abacus.util.stream.ObjIteratorEx;
import com.landawn.abacus.util.stream.Stream;

class JdbcResultExtractionTest extends JdbcTestSupport {

    public static class ChildBean {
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

    public static class ParentBean {
        private ChildBean child;

        public ChildBean getChild() {
            return child;
        }

        public void setChild(final ChildBean child) {
            this.child = child;
        }
    }

    public static class InvalidMetadataBean {
        @Column("dup")
        private String first;
        @Column("dup")
        private String second;

        public String getFirst() {
            return first;
        }

        public void setFirst(final String first) {
            this.first = first;
        }

        public String getSecond() {
            return second;
        }

        public void setSecond(final String second) {
            this.second = second;
        }
    }

    // ResultExtractor Tests
    @Test
    public void testResultExtractorToDataset() throws SQLException {
        when(mockResultSet.next()).thenReturn(false);
        Dataset result = Jdbc.ResultExtractor.TO_DATASET.apply(mockResultSet);
        assertNotNull(result);
        // No rows were returned, so the dataset should be empty
        assertTrue(result.isEmpty());
        assertEquals(0, result.size());
    }

    // BiResultExtractor Tests
    @Test
    public void testBiResultExtractorToDataset() throws SQLException {
        when(mockResultSet.next()).thenReturn(false);
        Dataset result = Jdbc.BiResultExtractor.TO_DATASET.apply(mockResultSet, Arrays.asList("col1"));
        assertNotNull(result);
        // No rows were returned, so the dataset should be empty
        assertTrue(result.isEmpty());
        assertEquals(0, result.size());
    }

    @Test
    public void testBiResultExtractorAndThen() throws SQLException {
        Jdbc.BiResultExtractor<String> extractor = (rs, cols) -> "test";
        Jdbc.BiResultExtractor<Integer> composed = extractor.andThen(String::length);
        assertEquals(4, composed.apply(mockResultSet, Arrays.asList("col1")));
    }

    @Test
    void andThen_ownedBiResultExtractor_composedExtractorDoesNotOwnHandles() {
        final BiResultExtractor<List<Object>> owned = BiResultExtractor.toList(Object.class);

        assertEquals(Jdbc.ResultShape.CELLS, Jdbc.ResultShape.forExtractor(owned, false));
        assertEquals(Jdbc.ResultShape.OTHER, Jdbc.ResultShape.forExtractor(owned.andThen(List::size), false));
        assertEquals(Jdbc.ResultShape.CELLS, Jdbc.ResultShape.forExtractor(BiResultExtractor.TO_DATASET, false));
        assertEquals(Jdbc.ResultShape.OTHER, Jdbc.ResultShape.forExtractor(BiResultExtractor.TO_DATASET.andThen(Dataset::size), false));
    }

    // Two columns "a" and "b". The first row is complete; the second returns its first column and fails on the second.
    private static ResultSet secondRowFailsAfterItsFirstColumn(final java.sql.Array completed, final java.sql.Array partial, final SQLException failure)
            throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metaData = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metaData);
        when(metaData.getColumnCount()).thenReturn(2);
        when(metaData.getColumnLabel(1)).thenReturn("a");
        when(metaData.getColumnLabel(2)).thenReturn("b");
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getInt(3)).thenReturn(1, 2);
        when(rs.getObject(1)).thenReturn(completed, partial);
        when(rs.getObject(2)).thenReturn("x").thenThrow(failure);
        return rs;
    }

    @Test
    void mapAndGroupingBiResultExtractors_failedExtraction_releaseOnlyTheIncompleteRow() throws SQLException {
        final Jdbc.BiRowMapper<Integer> key = (rs, labels) -> rs.getInt(3);
        final Jdbc.BiRowMapper<Object[]> value = Jdbc.BiRowMapper.TO_ARRAY;
        final List<BiResultExtractor<?>> extractors = List.of(BiResultExtractor.toMap(key, value), BiResultExtractor.toMultimap(key, value),
                BiResultExtractor.groupTo(key, value), BiResultExtractor.groupTo(key, value, Collectors.toList()));

        for (final BiResultExtractor<?> extractor : extractors) {
            final java.sql.Array completed = mock(java.sql.Array.class);
            final java.sql.Array partial = mock(java.sql.Array.class);
            final SQLException failure = new SQLException("second row");
            final ResultSet rs = secondRowFailsAfterItsFirstColumn(completed, partial, failure);

            assertEquals(Jdbc.ResultShape.OTHER, Jdbc.ResultShape.forExtractor(extractor, false));
            assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs, List.of("a", "b"))));
            // The built-in value mapper releases the row it could not complete. Nothing tracks the row already in the result.
            verify(partial).free();
            verify(completed, never()).free();
        }
    }

    @Test
    void listAndDatasetBiResultExtractors_failedExtraction_releaseCompletedAndIncompleteRows() throws SQLException {
        final List<BiResultExtractor<?>> extractors = List.of(BiResultExtractor.TO_DATASET, BiResultExtractor.toList(Jdbc.BiRowMapper.TO_ARRAY),
                BiResultExtractor.toList(Object[].class));

        for (final BiResultExtractor<?> extractor : extractors) {
            final java.sql.Array completed = mock(java.sql.Array.class);
            final java.sql.Array partial = mock(java.sql.Array.class);
            final SQLException failure = new SQLException("second row");
            final ResultSet rs = secondRowFailsAfterItsFirstColumn(completed, partial, failure);

            assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs, List.of("a", "b"))));
            verify(completed).free();
            verify(partial).free();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void groupingUsesTheSuppliedComparatorBeforeFinishing(final boolean withLabels) throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, true, false);
        when(mockResultSet.getString(1)).thenReturn("A", "B", "a");
        when(mockResultSet.getString(2)).thenReturn("one", "two", "three");
        final List<String> labels = List.of("category", "value");
        final Map<String, String> supplied = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

        final Map<String, String> result;
        if (withLabels) {
            result = Jdbc.BiResultExtractor.groupTo((rs, columns) -> {
                assertSame(labels, columns);
                return rs.getString(1);
            }, (rs, columns) -> rs.getString(2), Collectors.joining(","), () -> supplied).apply(mockResultSet, labels);
        } else {
            result = Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1), rs -> rs.getString(2), Collectors.joining(","), () -> supplied).apply(mockResultSet);
        }

        assertSame(supplied, result);
        assertEquals(Map.of("A", "one,three", "B", "two"), result);
        verify(mockResultSet, never()).getMetaData();
    }

    @Test
    void identityCollectorPreservesTheSuppliedMapsKeyEquivalenceAndRowOrder() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, true, false);
        when(mockResultSet.getString(1)).thenReturn("A", "B", "a");
        when(mockResultSet.getInt(2)).thenReturn(1, 2, 3);
        final Map<String, List<Integer>> supplied = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        final Map<String, List<Integer>> result = Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1), rs -> rs.getInt(2), Collectors.toList(), () -> supplied)
                .apply(mockResultSet);

        assertSame(supplied, result);
        assertEquals(Map.of("A", List.of(1, 3), "B", List.of(2)), result);
    }

    @Test
    public void testResultExtractorGroupingFinishesConcurrentSkipListMap() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, true, false);
        when(mockResultSet.getString(1)).thenReturn("b", "a", "b");
        when(mockResultSet.getInt(2)).thenReturn(3, 5, 7);
        final Jdbc.ResultExtractor<java.util.concurrent.ConcurrentSkipListMap<String, Integer>> extractor = Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1),
                rs -> rs.getInt(2), Collectors.summingInt(Integer::intValue), java.util.concurrent.ConcurrentSkipListMap::new);

        final Map<String, Integer> result = extractor.apply(mockResultSet);
        assertEquals(Map.of("a", 5, "b", 10), result);
        assertEquals(List.of("a", "b"), new ArrayList<>(result.keySet()));
    }

    @Test
    public void testBiResultExtractorGroupingFinishesConcurrentSkipListMap() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, true, false);
        when(mockResultSet.getString(1)).thenReturn("b", "a", "b");
        when(mockResultSet.getInt(2)).thenReturn(3, 5, 7);
        final Jdbc.BiResultExtractor<java.util.concurrent.ConcurrentSkipListMap<String, Integer>> extractor = Jdbc.BiResultExtractor.groupTo(
                (rs, labels) -> rs.getString(1), (rs, labels) -> rs.getInt(2), Collectors.summingInt(Integer::intValue),
                java.util.concurrent.ConcurrentSkipListMap::new);

        final Map<String, Integer> result = extractor.apply(mockResultSet, List.of("category", "value"));
        assertEquals(Map.of("a", 5, "b", 10), result);
        assertEquals(List.of("a", "b"), new ArrayList<>(result.keySet()));
    }

    @Test
    public void testResultExtractorGroupTo() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString("category")).thenReturn("A", "A");
        when(mockResultSet.getInt("value")).thenReturn(10, 20);

        Jdbc.ResultExtractor<Map<String, List<Integer>>> extractor = Jdbc.ResultExtractor.groupTo(rs -> rs.getString("category"), rs -> rs.getInt("value"));

        Map<String, List<Integer>> result = extractor.apply(mockResultSet);
        assertEquals(1, result.size());
        assertEquals(Arrays.asList(10, 20), result.get("A"));
    }

    @Test
    public void testResultExtractorGroupToWithCollector() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString("category")).thenReturn("A", "A");
        when(mockResultSet.getDouble("value")).thenReturn(10.0, 20.0);

        Jdbc.ResultExtractor<Map<String, Double>> extractor = Jdbc.ResultExtractor.groupTo(rs -> rs.getString("category"), rs -> rs.getDouble("value"),
                Collectors.summingDouble(Double::doubleValue));

        Map<String, Double> result = extractor.apply(mockResultSet);
        assertEquals(1, result.size());
        assertEquals(30.0, result.get("A"), 0.001);
    }

    @Test
    public void testBiResultExtractorGroupTo() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString(1)).thenReturn("A", "A");
        when(mockResultSet.getInt(2)).thenReturn(10, 20);

        List<String> columnLabels = Arrays.asList("category", "value");

        Jdbc.BiResultExtractor<Map<String, List<Integer>>> extractor = Jdbc.BiResultExtractor.groupTo((rs, cols) -> rs.getString(1),
                (rs, cols) -> rs.getInt(2));

        Map<String, List<Integer>> result = extractor.apply(mockResultSet, columnLabels);
        assertEquals(1, result.size());
        assertEquals(Arrays.asList(10, 20), result.get("A"));
    }

    @Test
    public void testBiResultExtractorGroupToWithCollector_DefaultSupplier() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString(1)).thenReturn("A", "A");
        when(mockResultSet.getInt(2)).thenReturn(2, 3);

        Jdbc.BiResultExtractor<Map<String, Integer>> extractor = Jdbc.BiResultExtractor.groupTo((rs, cols) -> rs.getString(1), (rs, cols) -> rs.getInt(2),
                Collectors.summingInt(Integer::intValue));

        Map<String, Integer> result = extractor.apply(mockResultSet, Arrays.asList("category", "amount"));

        assertEquals(1, result.size());
        assertEquals(5, result.get("A"));
    }

    @Test
    public void testResultExtractorAndThen() throws SQLException {
        Jdbc.ResultExtractor<String> extractor = rs -> "test";
        Jdbc.ResultExtractor<Integer> composed = extractor.andThen(String::length);
        assertEquals(4, composed.apply(mockResultSet));
    }

    // The interface documents which factories release undelivered JDBC handles. A composed extractor is not one of them.
    @Test
    void andThen_ownedExtractor_composedExtractorDoesNotOwnHandles() {
        final ResultExtractor<List<Object>> owned = ResultExtractor.toList(Object.class);

        assertEquals(Jdbc.ResultShape.CELLS, Jdbc.ResultShape.forExtractor(owned, false));
        assertEquals(Jdbc.ResultShape.OTHER, Jdbc.ResultShape.forExtractor(owned.andThen(List::size), false));
        assertEquals(Jdbc.ResultShape.CELLS, Jdbc.ResultShape.forExtractor(ResultExtractor.TO_DATASET, false));
        assertEquals(Jdbc.ResultShape.OTHER, Jdbc.ResultShape.forExtractor(ResultExtractor.toDatasetAndThen(Dataset::size), false));
    }

    @Test
    void mapAndGroupingExtractors_failedExtraction_leaveHandlesWithTheirCallbacks() throws SQLException {
        final Jdbc.RowMapper<Integer> key = rs -> rs.getInt(2);
        final Jdbc.RowMapper<java.sql.Blob> value = Jdbc.Columns.ColumnOne.GET_BLOB;
        final List<ResultExtractor<?>> extractors = List.of(ResultExtractor.toMap(key, value), ResultExtractor.toMultimap(key, value),
                ResultExtractor.groupTo(key, value), ResultExtractor.groupTo(key, value, Collectors.toList()));

        for (final ResultExtractor<?> extractor : extractors) {
            final java.sql.Blob blob = mock(java.sql.Blob.class);
            final SQLException failure = new SQLException("second row");
            final ResultSet rs = mock(ResultSet.class);
            when(rs.next()).thenReturn(true, true, false);
            when(rs.getInt(2)).thenReturn(1).thenThrow(failure);
            when(rs.getBlob(1)).thenReturn(blob);

            assertEquals(Jdbc.ResultShape.OTHER, Jdbc.ResultShape.forExtractor(extractor, false));
            assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(rs)));
            verify(blob, never()).free();
        }
    }

    @Test
    public void testResultExtractorToBiResultExtractor() throws SQLException {
        Jdbc.ResultExtractor<String> extractor = rs -> "test";
        Jdbc.BiResultExtractor<String> biExtractor = extractor.toBiResultExtractor();
        assertEquals("test", biExtractor.apply(mockResultSet, Arrays.asList("col1")));
    }

    @Test
    public void testResultExtractorToDataset_WithEntityClass() throws SQLException {
        when(mockResultSet.next()).thenReturn(false);

        Jdbc.ResultExtractor<Dataset> extractor = Jdbc.ResultExtractor.toDataset(TestEntity.class);
        assertNotNull(extractor);

        Dataset result = extractor.apply(mockResultSet);
        assertNotNull(result);
        assertEquals(0, result.size());
    }

    @Test
    public void testResultExtractorToDataset_WithEntityClassAndPrefixMap() throws SQLException {
        when(mockResultSet.next()).thenReturn(false);

        Jdbc.ResultExtractor<Dataset> extractor = Jdbc.ResultExtractor.toDataset(TestEntity.class, new HashMap<>());
        assertNotNull(extractor);

        Dataset result = extractor.apply(mockResultSet);
        assertNotNull(result);
        assertEquals(0, result.size());
    }

    @Test
    public void testResultExtractorToDataset_WithRowFilter() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(1L);
        when(mockResultSet.getObject(2)).thenReturn("Alice");
        when(mockResultSet.getObject(3)).thenReturn(30);

        Jdbc.ResultExtractor<Dataset> extractor = Jdbc.ResultExtractor.toDataset(rs -> true);
        assertNotNull(extractor);

        Dataset result = extractor.apply(mockResultSet);
        assertNotNull(result);
        assertEquals(1, result.size());
    }

    @Test
    public void testResultExtractorToDataset_WithRowExtractor() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(1L);
        when(mockResultSet.getObject(2)).thenReturn("Bob");
        when(mockResultSet.getObject(3)).thenReturn(25);

        final Jdbc.RowExtractor noopExtractor = (rs, output) -> {
        };
        Jdbc.ResultExtractor<Dataset> extractor = Jdbc.ResultExtractor.toDataset(noopExtractor);
        assertNotNull(extractor);

        Dataset result = extractor.apply(mockResultSet);
        assertNotNull(result);
    }

    @Test
    public void testResultExtractorToDataset_WithRowFilterAndExtractor() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(2L);
        when(mockResultSet.getObject(2)).thenReturn("Carol");
        when(mockResultSet.getObject(3)).thenReturn(28);

        final Jdbc.RowExtractor noopExtractor = (rs, output) -> {
        };
        Jdbc.ResultExtractor<Dataset> extractor = Jdbc.ResultExtractor.toDataset(rs -> true, noopExtractor);
        assertNotNull(extractor);

        Dataset result = extractor.apply(mockResultSet);
        assertNotNull(result);
    }

    @Test
    public void testResultExtractorToDatasetAndThen() throws SQLException {
        when(mockResultSet.next()).thenReturn(false);

        Jdbc.ResultExtractor<Integer> extractor = Jdbc.ResultExtractor.toDatasetAndThen(ds -> ds.size());
        assertNotNull(extractor);

        Integer result = extractor.apply(mockResultSet);
        assertEquals(0, result);
    }

    @Test
    public void testResultExtractorToDatasetAndThen_NullAfterThrowsImmediately() {
        assertThrows(IllegalArgumentException.class, () -> Jdbc.ResultExtractor.toDatasetAndThen(null));
    }

    @Test
    public void testResultExtractorToList() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString("name")).thenReturn("John", "Jane");

        Jdbc.ResultExtractor<List<String>> extractor = Jdbc.ResultExtractor.toList(rs -> rs.getString("name"));

        List<String> result = extractor.apply(mockResultSet);
        assertEquals(Arrays.asList("John", "Jane"), result);
    }

    @Test
    public void testResultExtractorToListWithFilter() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, true, false);
        when(mockResultSet.getInt("age")).thenReturn(20, 15, 25);
        when(mockResultSet.getString("name")).thenReturn("John", "Jane", "Bob");

        Jdbc.ResultExtractor<List<String>> extractor = Jdbc.ResultExtractor.toList(rs -> {
            int age = rs.getInt("age");
            if (age < 18) {
                N.println(rs.getString("name"));
            }
            return age >= 18;
        }, rs -> rs.getString("name"));

        List<String> result = extractor.apply(mockResultSet);
        assertEquals(Arrays.asList("John", "Bob"), result);
    }

    @Test
    public void testResultExtractorToListWithClass() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getLong(1)).thenReturn(1L);
        when(mockResultSet.getString(2)).thenReturn("John");
        when(mockResultSet.getInt(3)).thenReturn(25);

        Jdbc.ResultExtractor<List<TestEntity>> extractor = Jdbc.ResultExtractor.toList(TestEntity.class);

        List<TestEntity> result = extractor.apply(mockResultSet);
        assertEquals(1, result.size());
    }

    @Test
    public void testBiResultExtractorToList() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString(1)).thenReturn("John", "Jane");

        List<String> columnLabels = Arrays.asList("name");

        Jdbc.BiResultExtractor<List<String>> extractor = Jdbc.BiResultExtractor.toList((rs, cols) -> rs.getString(1));

        List<String> result = extractor.apply(mockResultSet, columnLabels);
        assertEquals(Arrays.asList("John", "Jane"), result);
    }

    @Test
    public void testBiResultExtractorToListWithFilter() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, true, false);
        when(mockResultSet.getInt(1)).thenReturn(20, 15, 25);
        when(mockResultSet.getString(2)).thenReturn("John", "Jane", "Bob");

        List<String> columnLabels = Arrays.asList("age", "name");

        Jdbc.BiResultExtractor<List<String>> extractor = Jdbc.BiResultExtractor.toList((rs, cols) -> {
            int age = rs.getInt(1);
            if (age < 18) {
                N.println(rs.getString(2));
            }
            return age >= 18;
        }, (rs, cols) -> rs.getString(2));

        List<String> result = extractor.apply(mockResultSet, columnLabels);
        assertEquals(Arrays.asList("John", "Bob"), result);
    }

    @Test
    public void testBiResultExtractorToListWithTargetClass() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getLong(1)).thenReturn(1L);
        when(mockResultSet.getString(2)).thenReturn("John");
        when(mockResultSet.getInt(3)).thenReturn(25);

        Jdbc.BiResultExtractor<List<TestEntity>> extractor = Jdbc.BiResultExtractor.toList(TestEntity.class);

        List<TestEntity> result = extractor.apply(mockResultSet, Arrays.asList("id", "name", "age"));

        assertEquals(1, result.size());
        assertEquals("John", result.get(0).getName());
    }

    @Test
    public void testResultExtractorToMap() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getInt("id")).thenReturn(1, 2);
        when(mockResultSet.getString("name")).thenReturn("John", "Jane");

        Jdbc.ResultExtractor<Map<Integer, String>> extractor = Jdbc.ResultExtractor.toMap(rs -> rs.getInt("id"), rs -> rs.getString("name"));

        Map<Integer, String> result = extractor.apply(mockResultSet);
        assertEquals(2, result.size());
        assertEquals("John", result.get(1));
        assertEquals("Jane", result.get(2));
    }

    @Test
    public void testResultExtractorToMapWithSupplier() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getInt("id")).thenReturn(1);
        when(mockResultSet.getString("name")).thenReturn("John");

        Jdbc.ResultExtractor<Map<Integer, String>> extractor = Jdbc.ResultExtractor.toMap(rs -> rs.getInt("id"), rs -> rs.getString("name"),
                Suppliers.ofLinkedHashMap());

        Map<Integer, String> result = extractor.apply(mockResultSet);
        assertEquals(1, result.size());
        assertEquals("John", result.get(1));
    }

    @Test
    public void testResultExtractorToMapWithMergeFunction() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString("category")).thenReturn("A", "A");
        when(mockResultSet.getInt("value")).thenReturn(10, 20);

        Jdbc.ResultExtractor<Map<String, Integer>> extractor = Jdbc.ResultExtractor.toMap(rs -> rs.getString("category"), rs -> rs.getInt("value"),
                Integer::sum);

        Map<String, Integer> result = extractor.apply(mockResultSet);
        assertEquals(1, result.size());
        assertEquals(30, result.get("A"));
    }

    @SuppressWarnings("deprecation")
    @Test
    public void testResultExtractorToMap_WithCollector_Deprecated() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString("category")).thenReturn("A", "A");
        when(mockResultSet.getInt("value")).thenReturn(5, 7);

        // 3-arg deprecated toMap delegates to 4-arg toMap which delegates to groupTo
        Jdbc.ResultExtractor<Map<String, Integer>> extractor = Jdbc.ResultExtractor.toMap(rs -> rs.getString("category"), rs -> rs.getInt("value"),
                Collectors.summingInt(Integer::intValue));

        Map<String, Integer> result = extractor.apply(mockResultSet);
        assertEquals(1, result.size());
        assertEquals(12, result.get("A"));
    }

    @SuppressWarnings("deprecation")
    @Test
    public void testResultExtractorToMap_WithCollectorAndSupplier_Deprecated() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getString("key")).thenReturn("X");
        when(mockResultSet.getInt("val")).thenReturn(99);

        // 4-arg deprecated toMap delegates to groupTo
        Jdbc.ResultExtractor<LinkedHashMap<String, Integer>> extractor = Jdbc.ResultExtractor.toMap(rs -> rs.getString("key"), rs -> rs.getInt("val"),
                Collectors.summingInt(Integer::intValue), LinkedHashMap::new);

        LinkedHashMap<String, Integer> result = extractor.apply(mockResultSet);
        assertTrue(result instanceof LinkedHashMap);
        assertEquals(1, result.size());
        assertEquals(99, result.get("X"));
    }

    @Test
    public void testBiResultExtractorToMap() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getInt(1)).thenReturn(1);
        when(mockResultSet.getString(2)).thenReturn("John");

        List<String> columnLabels = Arrays.asList("id", "name");

        Jdbc.BiResultExtractor<Map<Integer, String>> extractor = Jdbc.BiResultExtractor.toMap((rs, cols) -> rs.getInt(1), (rs, cols) -> rs.getString(2));

        Map<Integer, String> result = extractor.apply(mockResultSet, columnLabels);
        assertEquals(1, result.size());
        assertEquals("John", result.get(1));
    }

    @Test
    public void testBiResultExtractorToMapWithMergeFunction_DefaultSupplier() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString(1)).thenReturn("A", "A");
        when(mockResultSet.getInt(2)).thenReturn(10, 20);

        Jdbc.BiResultExtractor<Map<String, Integer>> extractor = Jdbc.BiResultExtractor.toMap((rs, cols) -> rs.getString(1), (rs, cols) -> rs.getInt(2),
                Integer::sum);

        Map<String, Integer> result = extractor.apply(mockResultSet, Arrays.asList("category", "amount"));

        assertEquals(1, result.size());
        assertEquals(30, result.get("A"));
    }

    @Test
    public void testBiResultExtractorToMapWithCollector_DefaultSupplier() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString(1)).thenReturn("A", "A");
        when(mockResultSet.getInt(2)).thenReturn(10, 20);

        Jdbc.BiResultExtractor<Map<String, Integer>> extractor = Jdbc.BiResultExtractor.toMap((rs, cols) -> rs.getString(1), (rs, cols) -> rs.getInt(2),
                Collectors.summingInt(Integer::intValue));

        Map<String, Integer> result = extractor.apply(mockResultSet, Arrays.asList("category", "amount"));

        assertEquals(1, result.size());
        assertEquals(30, result.get("A"));
    }

    @Test
    public void testBiResultExtractorToMapWithCollectorAndSupplier() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString(1)).thenReturn("B", "A");
        when(mockResultSet.getInt(2)).thenReturn(5, 7);

        Jdbc.BiResultExtractor<LinkedHashMap<String, Integer>> extractor = Jdbc.BiResultExtractor.toMap((rs, cols) -> rs.getString(1),
                (rs, cols) -> rs.getInt(2), Collectors.summingInt(Integer::intValue), LinkedHashMap::new);

        LinkedHashMap<String, Integer> result = extractor.apply(mockResultSet, Arrays.asList("category", "amount"));

        assertEquals(2, result.size());
        assertEquals(Arrays.asList("B", "A"), new ArrayList<>(result.keySet()));
        assertEquals(5, result.get("B"));
        assertEquals(7, result.get("A"));
    }

    @SuppressWarnings("deprecation")
    @Test
    public void testResultExtractorToMergedList_WithIdPropName() throws SQLException {
        when(mockResultSet.next()).thenReturn(false);

        Jdbc.ResultExtractor<List<TestEntity>> extractor = Jdbc.ResultExtractor.toMergedList(TestEntity.class, "id");
        assertNotNull(extractor);

        List<TestEntity> result = extractor.apply(mockResultSet);
        assertNotNull(result);
        assertTrue(result.isEmpty());
    }

    @SuppressWarnings("deprecation")
    @Test
    public void testResultExtractorToMergedList_WithIdPropNames() throws SQLException {
        when(mockResultSet.next()).thenReturn(false);

        Jdbc.ResultExtractor<List<TestEntity>> extractor = Jdbc.ResultExtractor.toMergedList(TestEntity.class, Arrays.asList("id", "name"));
        assertNotNull(extractor);

        List<TestEntity> result = extractor.apply(mockResultSet);
        assertNotNull(result);
        assertTrue(result.isEmpty());
    }

    @SuppressWarnings("deprecation")
    @Test
    public void testResultExtractorToMergedListCopiesIdPropNames() throws SQLException {
        final List<String> idPropNames = new ArrayList<>(List.of("id"));
        final Jdbc.ResultExtractor<List<TestEntity>> extractor = Jdbc.ResultExtractor.toMergedList(TestEntity.class, idPropNames);
        idPropNames.set(0, "missing");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getLong(1)).thenReturn(1L);
        when(mockResultSet.getString(2)).thenReturn("John");
        when(mockResultSet.getInt(3)).thenReturn(25);
        when(mockResultSet.getObject(1)).thenReturn(1L);
        when(mockResultSet.getObject(2)).thenReturn("John");
        when(mockResultSet.getObject(3)).thenReturn(25);

        final List<TestEntity> result = extractor.apply(mockResultSet);

        assertEquals(1, result.size());
    }

    @SuppressWarnings("deprecation")
    @Test
    public void testResultExtractorToMergedList_EmptyResultSet() throws SQLException {
        when(mockResultSet.next()).thenReturn(false);

        Jdbc.ResultExtractor<List<TestEntity>> extractor = Jdbc.ResultExtractor.toMergedList(TestEntity.class);
        assertNotNull(extractor);

        List<TestEntity> result = extractor.apply(mockResultSet);
        assertNotNull(result);
        assertTrue(result.isEmpty());
    }

    @SuppressWarnings("deprecation")
    @Test
    public void testResultExtractorToMergedList_NullArgThrows() {
        assertThrows(IllegalArgumentException.class, () -> Jdbc.ResultExtractor.toMergedList(null));
    }

    @Test
    public void testResultExtractorToMultimap() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString("category")).thenReturn("A", "A");
        when(mockResultSet.getInt("value")).thenReturn(10, 20);

        Jdbc.ResultExtractor<ListMultimap<String, Integer>> extractor = Jdbc.ResultExtractor.toMultimap(rs -> rs.getString("category"),
                rs -> rs.getInt("value"));

        ListMultimap<String, Integer> result = extractor.apply(mockResultSet);
        assertEquals(2, result.get("A").size());
        assertTrue(result.get("A").contains(10));
        assertTrue(result.get("A").contains(20));
    }

    @Test
    public void testBiResultExtractorToMultimap() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString(1)).thenReturn("A", "A");
        when(mockResultSet.getInt(2)).thenReturn(10, 20);

        List<String> columnLabels = Arrays.asList("category", "value");

        Jdbc.BiResultExtractor<ListMultimap<String, Integer>> extractor = Jdbc.BiResultExtractor.toMultimap((rs, cols) -> rs.getString(1),
                (rs, cols) -> rs.getInt(2));

        ListMultimap<String, Integer> result = extractor.apply(mockResultSet, columnLabels);
        assertEquals(2, result.get("A").size());
    }

    // Validation, failure atomicity, prefix snapshots, and null labels

    @Test
    void resultExtractorSnapshotsPrefixMapValidatesNullRsBeforeSupplierAndWidensToDatasetAndThen() throws SQLException {
        final Map<String, String> prefixes = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        prefixes.put("c", "child");
        final ResultExtractor<Dataset> datasetExtractor = ResultExtractor.toDataset(ParentBean.class, prefixes);
        prefixes.clear();

        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(1);
        when(meta.getColumnLabel(1)).thenReturn("C.id");
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn("42");

        final Dataset ds = datasetExtractor.apply(rs);
        assertEquals(1, ds.size());
        assertEquals(Long.valueOf(42L), ds.get(0, 0));

        final List<String> labels = new ArrayList<>(List.of("C.id"));
        final Map<String, String> rowPrefixes = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        rowPrefixes.put("c", "child");
        final RowExtractor eagerExtractor = RowExtractor.forType(ParentBean.class, labels, rowPrefixes);
        labels.set(0, "unknown");
        rowPrefixes.clear();
        final ResultSet rowRs = mock(ResultSet.class);
        when(rowRs.getObject(1)).thenReturn("99");
        final Object[] rowOut = new Object[1];
        eagerExtractor.accept(rowRs, rowOut);
        assertEquals(99L, rowOut[0]);

        final Throwables.Function<Object, String, SQLException> widenedAfter = obj -> obj instanceof Dataset ? "ok" : "other";
        final ResultExtractor<CharSequence> transformed = ResultExtractor.toDatasetAndThen(widenedAfter);
        assertEquals("ok", transformed.apply(null));

        final AtomicInteger supplierCalls = new AtomicInteger();
        final java.util.function.Supplier<Map<String, String>> countingMap = () -> {
            supplierCalls.incrementAndGet();
            return new HashMap<>();
        };
        final java.util.function.Supplier<Map<String, List<String>>> countingGroupMap = () -> {
            supplierCalls.incrementAndGet();
            return new HashMap<>();
        };
        final java.util.function.Supplier<ListMultimap<String, String>> countingMultimap = () -> {
            supplierCalls.incrementAndGet();
            return Suppliers.<String, String> ofListMultimap().get();
        };

        assertThrows(IllegalArgumentException.class, () -> ResultExtractor.toMap(r -> "k", r -> "v", Fn.replacingMerger(), countingMap).apply(null));
        assertThrows(IllegalArgumentException.class, () -> ResultExtractor.toMultimap(r -> "k", r -> "v", countingMultimap).apply(null));
        assertThrows(IllegalArgumentException.class, () -> ResultExtractor.groupTo(r -> "k", r -> "v", countingGroupMap).apply(null));
        assertThrows(IllegalArgumentException.class, () -> ResultExtractor.groupTo(r -> "k", r -> "v", Collectors.toList(), countingGroupMap).apply(null));
        assertThrows(IllegalArgumentException.class, () -> ResultExtractor.toList(r -> "v").apply(null));
        assertThrows(IllegalArgumentException.class, () -> ResultExtractor.toList(r -> true, r -> "v").apply(null));
        assertThrows(IllegalArgumentException.class, () -> ResultExtractor.toList(ChildBean.class).apply(null));

        final List<String> colLabels = List.of("id");
        assertThrows(IllegalArgumentException.class,
                () -> BiResultExtractor.toMap((r, l) -> "k", (r, l) -> "v", Fn.replacingMerger(), countingMap).apply(null, colLabels));
        assertThrows(IllegalArgumentException.class, () -> BiResultExtractor.toMultimap((r, l) -> "k", (r, l) -> "v", countingMultimap).apply(null, colLabels));
        assertThrows(IllegalArgumentException.class, () -> BiResultExtractor.groupTo((r, l) -> "k", (r, l) -> "v", countingGroupMap).apply(null, colLabels));
        assertThrows(IllegalArgumentException.class,
                () -> BiResultExtractor.groupTo((r, l) -> "k", (r, l) -> "v", Collectors.toList(), countingGroupMap).apply(null, colLabels));
        assertThrows(IllegalArgumentException.class, () -> BiResultExtractor.toList((r, l) -> "v").apply(null, colLabels));
        assertThrows(IllegalArgumentException.class, () -> BiResultExtractor.toList((r, l) -> true, (r, l) -> "v").apply(null, colLabels));
        assertThrows(IllegalArgumentException.class, () -> BiResultExtractor.toList(ChildBean.class).apply(null, colLabels));

        assertEquals(0, supplierCalls.get(), "Supplier must not be invoked when ResultSet is null");
    }

    @Test
    void toListClassChecksRsNullAndSkipsMapperOnEmptyResultSet() throws SQLException {
        final IllegalArgumentException reNull = assertThrows(IllegalArgumentException.class,
                () -> ResultExtractor.toList(InvalidMetadataBean.class).apply(null));
        final IllegalArgumentException beNull = assertThrows(IllegalArgumentException.class,
                () -> BiResultExtractor.toList(InvalidMetadataBean.class).apply(null, List.of("dup")));
        assertEquals(beNull.getMessage(), reNull.getMessage());

        final ResultSet empty = mock(ResultSet.class);
        when(empty.next()).thenReturn(false);
        assertEquals(List.of(), ResultExtractor.toList(InvalidMetadataBean.class).apply(empty));
        assertEquals(List.of(), BiResultExtractor.toList(InvalidMetadataBean.class).apply(empty, List.of("dup")));
    }

    @Test
    public void testResultExtractorToDatasetWithEntityClassAndNullLabel() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(2);
        when(md.getColumnLabel(1)).thenReturn(null);
        when(md.getColumnName(1)).thenReturn(null);
        when(md.getColumnLabel(2)).thenReturn("name");
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn("raw");
        when(rs.getString(2)).thenReturn("John");

        final Dataset dataset = Jdbc.ResultExtractor.toDataset(TestEntity.class).apply(rs);
        assertEquals(1, dataset.size());
        assertEquals("raw", dataset.get(0, 0));
        assertEquals("John", dataset.get(0, 1));
    }

    @Test
    public void testResultExtractorGroupToDoesNotLeaveEmptyGroupWhenValueExtractorThrows() throws SQLException {
        when(mockResultSet.next()).thenReturn(true);
        when(mockResultSet.getString(1)).thenReturn("groupA");

        final Map<String, List<String>> capturedMap = new LinkedHashMap<>();

        final Jdbc.ResultExtractor<Map<String, List<String>>> extractor = Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1), rs -> {
            throw new SQLException("value read failed");
        }, () -> capturedMap);

        assertThrows(SQLException.class, () -> extractor.apply(mockResultSet));
        assertTrue(capturedMap.isEmpty());
    }

    @Test
    public void testBiResultExtractorGroupToCollectorPreservesCaseInsensitiveMapAndHandlesThrowingExtractor() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getString(1)).thenReturn("Alpha", "alpha");
        when(mockResultSet.getInt(2)).thenReturn(10, 20);

        final Jdbc.BiResultExtractor<Map<String, Integer>> summingExtractor = Jdbc.BiResultExtractor.groupTo((rs, cols) -> rs.getString(1),
                (rs, cols) -> rs.getInt(2), Collectors.summingInt(Integer::intValue), () -> new TreeMap<>(String.CASE_INSENSITIVE_ORDER));

        final Map<String, Integer> summed = summingExtractor.apply(mockResultSet, List.of("k", "v"));
        assertEquals(1, summed.size());
        assertEquals(30, summed.get("ALPHA"));

        final Map<String, List<Integer>> capturedMap = new LinkedHashMap<>();
        when(mockResultSet.next()).thenReturn(true);
        when(mockResultSet.getString(1)).thenReturn("k1");

        final Jdbc.BiResultExtractor<Map<String, List<Integer>>> failingExtractor = Jdbc.BiResultExtractor.groupTo((rs, cols) -> rs.getString(1),
                (rs, cols) -> {
                    throw new SQLException("boom");
                }, Collectors.toList(), () -> capturedMap);

        assertThrows(SQLException.class, () -> failingExtractor.apply(mockResultSet, List.of("k", "v")));
        assertTrue(capturedMap.isEmpty());
    }

    private static ResultSet threeGroupedRows() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(true, true, true, false);
        when(rs.getString(1)).thenReturn("a", "a", "b");
        when(rs.getInt(2)).thenReturn(1, 2, 3);
        return rs;
    }

    private static Integer valueFailingOnThirdRow(final ResultSet rs, final SQLException failure) throws SQLException {
        final int value = rs.getInt(2);
        if (value == 3) {
            throw failure;
        }
        return value;
    }

    @Test
    public void testGroupToListKeepsEarlierGroupsInSuppliedMapWhenValueExtractorFailsOnLaterRow() throws SQLException {
        final SQLException failure = new SQLException("value read failed on row 3");

        final Map<String, List<Integer>> captured = new LinkedHashMap<>();
        final Jdbc.ResultExtractor<Map<String, List<Integer>>> extractor = Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1),
                rs -> valueFailingOnThirdRow(rs, failure), () -> captured);

        assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(threeGroupedRows())));
        assertEquals(Map.of("a", List.of(1, 2)), captured);

        final Map<String, List<Integer>> biCaptured = new LinkedHashMap<>();
        final Jdbc.BiResultExtractor<Map<String, List<Integer>>> biExtractor = Jdbc.BiResultExtractor.groupTo((rs, cols) -> rs.getString(1),
                (rs, cols) -> valueFailingOnThirdRow(rs, failure), () -> biCaptured);

        assertSame(failure, assertThrows(SQLException.class, () -> biExtractor.apply(threeGroupedRows(), List.of("k", "v"))));
        assertEquals(Map.of("a", List.of(1, 2)), biCaptured);
    }

    @Test
    @SuppressWarnings({ "unchecked", "rawtypes" })
    public void testGroupToCollectorLeavesEarlierUnfinishedContainersInSuppliedMapWhenValueExtractorFailsOnLaterRow() throws SQLException {
        final SQLException failure = new SQLException("value read failed on row 3");
        final Collector<Integer, StringBuilder, String> joining = Collector.of(StringBuilder::new, (sb, v) -> sb.append(v), (l, r) -> l.append(r),
                StringBuilder::toString);

        final Map<String, String> captured = new LinkedHashMap<>();
        final Jdbc.ResultExtractor<Map<String, String>> extractor = Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1),
                rs -> valueFailingOnThirdRow(rs, failure), joining, () -> captured);

        assertSame(failure, assertThrows(SQLException.class, () -> extractor.apply(threeGroupedRows())));
        assertEquals(List.of("a"), new ArrayList<>(captured.keySet()));
        final Object unfinished = ((Map) captured).get("a");
        assertTrue(unfinished instanceof StringBuilder, String.valueOf(unfinished));
        assertEquals("12", unfinished.toString());

        final Map<String, String> biCaptured = new LinkedHashMap<>();
        final Jdbc.BiResultExtractor<Map<String, String>> biExtractor = Jdbc.BiResultExtractor.groupTo((rs, cols) -> rs.getString(1),
                (rs, cols) -> valueFailingOnThirdRow(rs, failure), joining, () -> biCaptured);

        assertSame(failure, assertThrows(SQLException.class, () -> biExtractor.apply(threeGroupedRows(), List.of("k", "v"))));
        assertEquals(List.of("a"), new ArrayList<>(biCaptured.keySet()));
        final Object biUnfinished = ((Map) biCaptured).get("a");
        assertTrue(biUnfinished instanceof StringBuilder, String.valueOf(biUnfinished));
        assertEquals("12", biUnfinished.toString());

        final Jdbc.ResultExtractor<Map<String, String>> finishingExtractor = Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1), rs -> rs.getInt(2), joining,
                () -> new LinkedHashMap<>());
        assertEquals(Map.of("a", "12", "b", "3"), finishingExtractor.apply(threeGroupedRows()));

        final Map<String, List<Integer>> identityCaptured = new LinkedHashMap<>();
        final Jdbc.ResultExtractor<Map<String, List<Integer>>> identityExtractor = Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1),
                rs -> valueFailingOnThirdRow(rs, failure), Collectors.toList(), () -> identityCaptured);

        assertSame(failure, assertThrows(SQLException.class, () -> identityExtractor.apply(threeGroupedRows())));
        assertEquals(Map.of("a", List.of(1, 2)), identityCaptured);
    }

    private static Collector<Integer, List<Integer>, String> listCollectorFailingOn(final int failingValue, final RuntimeException failure) {
        return Collector.of(ArrayList::new, (list, value) -> {
            if (value == failingValue) {
                throw failure;
            }
            list.add(value);
        }, (left, right) -> {
            left.addAll(right);
            return left;
        }, Object::toString);
    }

    @Test
    public void testGroupToCollectorAddsNoContainerWhenAccumulatorFailsOnFirstRowOfNewGroup() throws SQLException {
        final IllegalStateException failure = new IllegalStateException("accumulator failed");
        final Collector<Integer, List<Integer>, String> failingOnThree = listCollectorFailingOn(3, failure);

        final Map<String, String> captured = new LinkedHashMap<>();
        final Jdbc.ResultExtractor<Map<String, String>> extractor = Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1), rs -> rs.getInt(2), failingOnThree,
                () -> captured);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> extractor.apply(threeGroupedRows())));
        assertEquals(Map.of("a", List.of(1, 2)), captured);

        final Map<String, String> biCaptured = new LinkedHashMap<>();
        final Jdbc.BiResultExtractor<Map<String, String>> biExtractor = Jdbc.BiResultExtractor.groupTo((rs, cols) -> rs.getString(1),
                (rs, cols) -> rs.getInt(2), failingOnThree, () -> biCaptured);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> biExtractor.apply(threeGroupedRows(), List.of("k", "v"))));
        assertEquals(Map.of("a", List.of(1, 2)), biCaptured);

        final Collector<Integer, List<Integer>, String> failingOnOne = listCollectorFailingOn(1, failure);
        final Map<String, String> firstRowCaptured = new LinkedHashMap<>();
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1), rs -> rs.getInt(2), failingOnOne, () -> firstRowCaptured).apply(threeGroupedRows())));
        assertTrue(firstRowCaptured.isEmpty(), firstRowCaptured.toString());

        final Map<String, String> biFirstRowCaptured = new LinkedHashMap<>();
        assertSame(failure,
                assertThrows(IllegalStateException.class,
                        () -> Jdbc.BiResultExtractor.groupTo((rs, cols) -> rs.getString(1), (rs, cols) -> rs.getInt(2), failingOnOne, () -> biFirstRowCaptured)
                                .apply(threeGroupedRows(), List.of("k", "v"))));
        assertTrue(biFirstRowCaptured.isEmpty(), biFirstRowCaptured.toString());

        final Collector<Integer, List<Integer>, String> failingOnTwo = listCollectorFailingOn(2, failure);
        final Map<String, String> existingGroupCaptured = new LinkedHashMap<>();
        assertSame(failure,
                assertThrows(IllegalStateException.class,
                        () -> Jdbc.ResultExtractor.groupTo(rs -> rs.getString(1), rs -> rs.getInt(2), failingOnTwo, () -> existingGroupCaptured)
                                .apply(threeGroupedRows())));
        assertEquals(Map.of("a", List.of(1)), existingGroupCaptured);

        final int[] supplierCalls = { 0 };
        final Collector<Integer, List<Integer>, String> supplierFailingOnSecondGroup = Collector.of(() -> {
            if (++supplierCalls[0] == 2) {
                throw failure;
            }
            return new ArrayList<>();
        }, List::add, (left, right) -> {
            left.addAll(right);
            return left;
        }, Object::toString);
        final Map<String, String> supplierCaptured = new LinkedHashMap<>();
        assertSame(failure,
                assertThrows(IllegalStateException.class,
                        () -> Jdbc.BiResultExtractor
                                .groupTo((rs, cols) -> rs.getString(1), (rs, cols) -> rs.getInt(2), supplierFailingOnSecondGroup, () -> supplierCaptured)
                                .apply(threeGroupedRows(), List.of("k", "v"))));
        assertEquals(Map.of("a", List.of(1, 2)), supplierCaptured);
    }

    @Test
    public void testToMergedListRejectsNullOrEmptyIdPropertyElement() {
        assertThrows(IllegalArgumentException.class, () -> Jdbc.ResultExtractor.toMergedList(TestEntity.class, Arrays.asList("id", null)));
        assertThrows(IllegalArgumentException.class, () -> Jdbc.ResultExtractor.toMergedList(TestEntity.class, Arrays.asList("id", "")));
    }

    // Row collector limit tests

    private static ResultSet singleRowResultSet() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metaData = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metaData);
        when(metaData.getColumnCount()).thenReturn(1);
        when(metaData.getColumnLabel(1)).thenReturn("id");
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(1);
        return rs;
    }

    @Test
    void biRowMapperCollectorWithNegativeLimitReadsNothing() throws SQLException {
        final ResultSet rs = singleRowResultSet();

        final List<Object> rows = Jdbc.rowCollector(Jdbc.BiRowFilter.ALWAYS_TRUE, (r, labels) -> r.getObject(1), -1).apply(rs);

        assertTrue(rows.isEmpty());
        verify(rs, never()).next();
    }

    @Test
    void rowMapperCollectorWithNegativeLimitReadsNothing() throws SQLException {
        final ResultSet rs = singleRowResultSet();

        final List<Object> rows = Jdbc.rowCollector(Jdbc.RowFilter.ALWAYS_TRUE, r -> r.getObject(1), -1).apply(rs);

        assertTrue(rows.isEmpty());
        verify(rs, never()).next();
    }

    @Test
    void positiveLimitStillReadsTheRows() throws SQLException {
        final List<Object> rows = Jdbc.rowCollector(Jdbc.BiRowFilter.ALWAYS_TRUE, (r, labels) -> r.getObject(1), 5).apply(singleRowResultSet());

        assertEquals(List.of(1), rows);
    }

    @Test
    void zeroLimitDoesNotAdvanceTheCursor() throws SQLException {
        final ResultSet rs = singleRowResultSet();
        final ResultSet biRs = singleRowResultSet();

        assertTrue(Jdbc.rowCollector(Jdbc.RowFilter.ALWAYS_TRUE, r -> r.getObject(1), 0).apply(rs).isEmpty());
        assertTrue(Jdbc.rowCollector(Jdbc.BiRowFilter.ALWAYS_TRUE, (r, labels) -> r.getObject(1), 0).apply(biRs).isEmpty());
        verify(rs, never()).next();
        verify(biRs, never()).next();
    }

    @Test
    void rowsRejectedByTheFilterDoNotConsumeTheLimit() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final AtomicInteger row = new AtomicInteger();
        when(rs.next()).thenAnswer(invocation -> row.incrementAndGet() <= 3);
        when(rs.getInt(1)).thenAnswer(invocation -> row.get());

        final List<Integer> rows = Jdbc.rowCollector(r -> r.getInt(1) % 2 == 0, r -> r.getInt(1) * 10, 1).apply(rs);

        assertEquals(List.of(20), rows);
        assertEquals(2, row.get());
    }

    // Row traversal cancellation tests

    @Test
    void missingResultSetProducesAnEmptyDatasetWithoutPollingCancellation() throws SQLException {
        final var dataset = JdbcUtil.extractDataUnlessCancelled(null, () -> {
            throw new AssertionError("No cursor to traverse");
        });
        assertTrue(dataset.columnNames().isEmpty());
        assertEquals(0, dataset.size());
    }

    @ParameterizedTest
    @ValueSource(strings = { "count", "label", "name" })
    void cancellationInsideMetadataLookupStopsBeforeTheNextDriverCall(final String step) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getMetaData()).thenReturn(metadata);
        final ObjIteratorEx<String> rows = JdbcUtil.iterate(rs, (row, labels) -> {
            throw new AssertionError("Filter saw incomplete labels");
        }, (row, labels) -> row.getString(1));
        when(metadata.getColumnCount()).thenAnswer(call -> {
            if ("count".equals(step)) {
                JdbcUtil.cancelRows(rows);
            }
            return 2;
        });
        when(metadata.getColumnLabel(1)).thenAnswer(call -> {
            if ("label".equals(step)) {
                JdbcUtil.cancelRows(rows);
            }
            return "";
        });
        when(metadata.getColumnName(1)).thenAnswer(call -> {
            JdbcUtil.cancelRows(rows);
            return "id";
        });

        assertFalse(rows.hasNext());
        assertThrows(NoSuchElementException.class, rows::next);
        if ("count".equals(step)) {
            verify(metadata, never()).getColumnLabel(1);
        }
        if ("name".equals(step)) {
            verify(metadata).getColumnName(1);
        } else {
            verify(metadata, never()).getColumnName(1);
        }
        verify(metadata, never()).getColumnLabel(2);
        verify(rs, never()).getString(1);
        verify(rs).next();
    }

    @ParameterizedTest
    @ValueSource(strings = { "hasNext", "advance", "count", "next" })
    void cancellationDropsLookaheadWithoutTakingOwnershipOfTheCursor(final String operation) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final AtomicInteger closes = new AtomicInteger();
        final ObjIteratorEx<String> rows = JdbcUtil.iterate(rs, row -> row.getString(1), closes::incrementAndGet);
        when(rs.next()).thenReturn(true, true, false);
        assertTrue(rows.hasNext());
        JdbcUtil.cancelRows(rows);
        switch (operation) {
            case "hasNext" -> assertFalse(rows.hasNext());
            case "advance" -> rows.advance(1);
            case "count" -> assertEquals(0, rows.count());
            case "next" -> assertThrows(NoSuchElementException.class, rows::next);
            default -> throw new AssertionError(operation);
        }
        assertFalse(rows.hasNext());
        assertEquals(0, closes.get());
        rows.closeResource();
        rows.closeResource();
        assertEquals(1, closes.get());
        verify(rs).next();
        verify(rs, never()).getString(1);
        verify(rs, never()).close();
    }

    @Test
    void discardingOnlyConsumesAnAlreadyAcceptedRow() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final AtomicInteger position = new AtomicInteger();
        when(rs.next()).thenAnswer(call -> position.incrementAndGet() <= 4);
        final ObjIteratorEx<Integer> rows = JdbcUtil.iterate(rs, row -> position.get() % 2 == 0, row -> position.get(), null);
        assertFalse(JdbcUtil.discardPrefetchedRow(rows, true));
        assertEquals(0, position.get());
        assertTrue(rows.hasNext());
        assertFalse(JdbcUtil.discardPrefetchedRow(rows, false));
        assertTrue(JdbcUtil.discardPrefetchedRow(rows, true));
        assertFalse(JdbcUtil.discardPrefetchedRow(rows, true));
        assertEquals(2, position.get());
        assertEquals(4, rows.next());
        assertFalse(rows.hasNext());
        assertFalse(JdbcUtil.discardPrefetchedRow(rows, true));
    }

    // Page iterator lifecycle tests

    @Nested
    class PageIteratorLifecycleTests {
        private DataSource pageDataSource;
        private Connection pageConnection;
        private PreparedStatement pageStatement;
        private ResultSet pageResultSet;

        @BeforeEach
        void setUpPageMocks() throws SQLException {
            pageDataSource = mock(DataSource.class);
            pageConnection = mock(Connection.class);
            pageStatement = mock(PreparedStatement.class);
            pageResultSet = mock(ResultSet.class);
            final DatabaseMetaData dbMetaData = mock(DatabaseMetaData.class);
            final ResultSetMetaData rsMetaData = mock(ResultSetMetaData.class);

            when(pageDataSource.getConnection()).thenReturn(pageConnection);
            when(dbMetaData.getDatabaseProductName()).thenReturn("MySQL");
            when(dbMetaData.getDatabaseProductVersion()).thenReturn("8");
            when(pageConnection.getMetaData()).thenReturn(dbMetaData);
            when(pageConnection.prepareStatement(anyString())).thenReturn(pageStatement);
            when(pageConnection.prepareStatement(anyString(), anyInt(), anyInt())).thenReturn(pageStatement);
            when(pageStatement.executeQuery()).thenReturn(pageResultSet);
            when(pageResultSet.getMetaData()).thenReturn(rsMetaData);
        }

        @Test
        void closingAnUnusedPageStreamPreventsConnectionAcquisition() throws SQLException {
            final Iterator<List<Integer>> iterator;
            try (Stream<List<Integer>> pages = pages()) {
                iterator = Stream.iteratorWithoutCloseWarning(pages);
            }

            assertFalse(iterator.hasNext());
            assertThrows(NoSuchElementException.class, iterator::next);
            verify(pageDataSource, never()).getConnection();
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void closeDiscardsPrefetchedPagesAndPreventsRestartingTheQuery(final boolean consume) throws SQLException {
            final Iterator<List<Integer>> iterator;
            try (Stream<List<Integer>> pages = pages()) {
                iterator = Stream.iteratorWithoutCloseWarning(pages);
                assertTrue(iterator.hasNext());
                assertTrue(iterator.hasNext());
                verify(pageStatement).close();
                if (consume) {
                    assertEquals(List.of(1), iterator.next());
                }
            }

            assertThrows(NoSuchElementException.class, iterator::next);
            assertFalse(iterator.hasNext());
            verify(pageStatement).executeQuery();
            verify(pageConnection).close();
        }

        @ParameterizedTest
        @ValueSource(strings = { "prepare", "fetchSize", "parameters" })
        void closingBeforeExecutionStopsThePageAndReleasesTheQuery(final String phase) throws SQLException {
            final AtomicReference<Stream<List<Integer>>> current = new AtomicReference<>();
            final String sql = "SELECT id FROM items WHERE id > ? LIMIT 1";
            if ("prepare".equals(phase)) {
                when(pageConnection.prepareStatement(sql)).thenAnswer(invocation -> {
                    current.get().close();
                    return pageStatement;
                });
            } else if ("fetchSize".equals(phase)) {
                when(pageStatement.getFetchSize()).thenAnswer(invocation -> {
                    current.get().close();
                    return 0;
                });
            }

            try (Stream<List<Integer>> pages = JdbcUtil.queryByPage(pageDataSource, sql, 1, (query, previous) -> {
                query.closeAfterExecution(false).setInt(1, 0);
                current.get().close();
            }, rows -> List.of(1))) {
                current.set(pages);
                final Iterator<List<Integer>> iterator = Stream.iteratorWithoutCloseWarning(pages);
                assertFalse(iterator.hasNext());
                assertThrows(NoSuchElementException.class, iterator::next);
            }

            verify(pageStatement, "parameters".equals(phase) ? times(1) : never()).setInt(1, 0);
            verify(pageStatement, never()).executeQuery();
            verify(pageStatement).close();
            verify(pageConnection).close();
        }

        @Test
        @SuppressWarnings("unchecked")
        void closeDuringExtractionDiscardsThePageAndReleasesTheQuery() throws SQLException {
            final List<Integer> discarded = mock(List.class);
            final AtomicReference<Stream<List<Integer>>> current = new AtomicReference<>();
            try (Stream<List<Integer>> pages = JdbcUtil.queryByPage(pageDataSource, "SELECT id FROM items LIMIT 1", 1, (query, previous) -> {
            }, rows -> {
                current.get().close();
                return discarded;
            })) {
                current.set(pages);
                final Iterator<List<Integer>> iterator = Stream.iteratorWithoutCloseWarning(pages);
                assertFalse(iterator.hasNext());
                assertThrows(NoSuchElementException.class, iterator::next);
            }

            verifyNoInteractions(discarded);
            verify(pageStatement).executeQuery();
            verify(pageStatement).close();
            verify(pageConnection).close();
        }

        @Test
        void closingWhileCheckingEmptinessCannotPublishThePage() {
            final AtomicReference<Stream<Iterable<Integer>>> current = new AtomicReference<>();
            final Iterable<Integer> page = () -> {
                current.get().close();
                return List.of(1).iterator();
            };
            try (Stream<Iterable<Integer>> pages = JdbcUtil.queryByPage(pageDataSource, "SELECT id FROM items LIMIT 1", 1, (query, previous) -> {
            }, rows -> page)) {
                current.set(pages);
                final Iterator<Iterable<Integer>> iterator = Stream.iteratorWithoutCloseWarning(pages);
                assertFalse(iterator.hasNext());
                assertThrows(NoSuchElementException.class, iterator::next);
            }
        }

        @Test
        void aFailedPageCannotRestartIterationAtTheFirstPage() throws SQLException {
            final SQLException failure = new SQLException("page two");
            when(pageStatement.executeQuery()).thenReturn(pageResultSet).thenThrow(failure);
            try (Stream<List<Integer>> pages = pages()) {
                final Iterator<List<Integer>> iterator = Stream.iteratorWithoutCloseWarning(pages);
                assertEquals(List.of(1), iterator.next());
                assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::hasNext).getCause());
                assertFalse(iterator.hasNext());
                assertThrows(NoSuchElementException.class, iterator::next);
            }

            verify(pageStatement).setInt(1, 0);
            verify(pageStatement).setInt(1, 1);
            verify(pageStatement, times(2)).close();
        }

        private Stream<List<Integer>> pages() {
            return JdbcUtil.queryByPage(pageDataSource, "SELECT id FROM items WHERE id > ? ORDER BY id LIMIT 1", 1,
                    (query, previous) -> query.setInt(1, previous == null ? 0 : previous.getFirst()), rows -> List.of(1));
        }
    }

    // Merged list nested id column tests

    @Table("ml_dept")
    public static class MlDept {
        @Id
        private Long id;
        private String name;
        private List<MlEmp> emps;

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

        public List<MlEmp> getEmps() {
            return emps;
        }

        public void setEmps(final List<MlEmp> emps) {
            this.emps = emps;
        }
    }

    @Table("ml_emp")
    public static class MlEmp {
        @Id
        @Column("emp_id")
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

    private static final String JOIN_SELECT = "SELECT d.id, d.name, e.emp_id AS \"";
    private static final String JOIN_FROM = "\", e.name AS \"emps.name\" FROM ml_dept d LEFT JOIN ml_emp e ON e.dept_id = d.id";
    private static final String COLUMN_NAMED_ID_JOIN = JOIN_SELECT + "emps.emp_id" + JOIN_FROM;
    private static final String PROPERTY_NAMED_ID_JOIN = JOIN_SELECT + "emps.id" + JOIN_FROM;
    static final String COLUMN_NAMED_ID_SQL = COLUMN_NAMED_ID_JOIN + " UNION ALL " + COLUMN_NAMED_ID_JOIN + " ORDER BY 1, 3";
    static final String PROPERTY_NAMED_ID_SQL = PROPERTY_NAMED_ID_JOIN + " UNION ALL " + PROPERTY_NAMED_ID_JOIN + " ORDER BY 1, 3";

    private static String duplicatedJoin(final String nestedIdLabel) {
        final String join = JOIN_SELECT + nestedIdLabel + JOIN_FROM;
        return join + " UNION ALL " + join + " ORDER BY 1, 3";
    }

    public interface MlDeptDao extends CrudDao<MlDept, Long, MlDeptDao> {
        @Query(COLUMN_NAMED_ID_SQL)
        @MergedById
        List<MlDept> listMergedWithColumnNamedNestedId() throws SQLException;

        @Query(PROPERTY_NAMED_ID_SQL)
        @MergedById
        List<MlDept> listMergedWithPropertyNamedNestedId() throws SQLException;

        @Query(COLUMN_NAMED_ID_JOIN + " WHERE d.id = :id UNION ALL " + COLUMN_NAMED_ID_JOIN + " WHERE d.id = :id ORDER BY 1, 3")
        @MergedById("id")
        u.Optional<MlDept> findMergedWithColumnNamedNestedId(@Bind("id") long id) throws SQLException;

        @Query(COLUMN_NAMED_ID_SQL)
        @MappedByKey("id")
        Map<Long, MlDept> mapMergedWithColumnNamedNestedId() throws SQLException;
    }

    @Nested
    @TestInstance(Lifecycle.PER_CLASS)
    class MergedListNestedIdColumnTests {
        private JdbcDataSource ds;

        @BeforeAll
        void initDb() throws SQLException {
            ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:jdbc_merged_list_nested_id_column;DB_CLOSE_DELAY=-1");

            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE ml_dept (id BIGINT PRIMARY KEY, name VARCHAR(32))");
                st.execute("CREATE TABLE ml_emp (emp_id BIGINT PRIMARY KEY, name VARCHAR(32), dept_id BIGINT)");
                st.execute("INSERT INTO ml_dept VALUES (1, 'd1'), (2, 'd2'), (3, 'd3')");
                st.execute("INSERT INTO ml_emp VALUES (10, 'e10', 1), (11, 'e11', 1), (12, 'e12', 2)");
            }
        }

        @AfterAll
        void shutdownDb() throws SQLException {
            try (Connection conn = ds.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("SHUTDOWN");
            }
        }

        private static List<String> describe(final Collection<MlEmp> emps) {
            final List<String> result = new ArrayList<>();
            for (final MlEmp emp : emps) {
                result.add(emp.getId() + ":" + emp.getName());
            }
            return result;
        }

        private static void assertDept(final MlDept dept, final long id, final String name, final String... emps) {
            assertEquals(id, dept.getId());
            assertEquals(name, dept.getName());

            if (emps.length == 0) {
                assertNull(dept.getEmps());
            } else {
                assertEquals(Arrays.asList(emps), describe(dept.getEmps()));
            }
        }

        private static void assertMergedOnce(final List<MlDept> depts) {
            assertEquals(3, depts.size());
            assertDept(depts.get(0), 1L, "d1", "10:e10", "11:e11");
            assertDept(depts.get(1), 2L, "d2", "12:e12");
            assertDept(depts.get(2), 3L, "d3");
        }

        @Test
        void toMergedListMergesNestedEntitiesWhoseIdIsLabelledWithItsColumnName() throws SQLException {
            assertMergedOnce(JdbcUtil.prepareQuery(ds, COLUMN_NAMED_ID_SQL).query(Jdbc.ResultExtractor.toMergedList(MlDept.class)));
            assertMergedOnce(JdbcUtil.prepareQuery(ds, COLUMN_NAMED_ID_SQL).query(Jdbc.ResultExtractor.toMergedList(MlDept.class, "id")));
            assertMergedOnce(JdbcUtil.prepareQuery(ds, COLUMN_NAMED_ID_SQL).query(Jdbc.ResultExtractor.toMergedList(MlDept.class, Arrays.asList("id"))));
        }

        @Test
        void toMergedListMergesNestedEntitiesWhoseIdIsLabelledWithItsPropertyName() throws SQLException {
            assertMergedOnce(JdbcUtil.prepareQuery(ds, PROPERTY_NAMED_ID_SQL).query(Jdbc.ResultExtractor.toMergedList(MlDept.class)));
            assertMergedOnce(JdbcUtil.prepareQuery(ds, PROPERTY_NAMED_ID_SQL).query(Jdbc.ResultExtractor.toMergedList(MlDept.class, "id")));
            assertMergedOnce(JdbcUtil.prepareQuery(ds, PROPERTY_NAMED_ID_SQL).query(Jdbc.ResultExtractor.toMergedList(MlDept.class, Arrays.asList("id"))));
        }

        @Test
        void toMergedListMergesNestedEntitiesWhoseIdLabelDiffersInCaseOnly() throws SQLException {
            assertMergedOnce(JdbcUtil.prepareQuery(ds, duplicatedJoin("emps.EMP_ID")).query(Jdbc.ResultExtractor.toMergedList(MlDept.class)));
            assertMergedOnce(JdbcUtil.prepareQuery(ds, duplicatedJoin("emps.ID")).query(Jdbc.ResultExtractor.toMergedList(MlDept.class)));
        }

        @Test
        void mergedByIdDaoMethodMergesNestedEntitiesWhoseIdIsLabelledWithItsColumnName() throws SQLException {
            final MlDeptDao dao = JdbcUtil.createDao(MlDeptDao.class, ds);

            assertMergedOnce(dao.listMergedWithColumnNamedNestedId());
            assertMergedOnce(dao.listMergedWithPropertyNamedNestedId());

            assertDept(dao.findMergedWithColumnNamedNestedId(1L).orElseThrow(), 1L, "d1", "10:e10", "11:e11");
            assertDept(dao.findMergedWithColumnNamedNestedId(3L).orElseThrow(), 3L, "d3");
        }

        @Test
        void mappedByKeyDaoMethodMergesNestedEntitiesWhoseIdIsLabelledWithItsColumnName() throws SQLException {
            final MlDeptDao dao = JdbcUtil.createDao(MlDeptDao.class, ds);
            final Map<Long, MlDept> byId = dao.mapMergedWithColumnNamedNestedId();

            assertEquals(3, byId.size());
            assertDept(byId.get(1L), 1L, "d1", "10:e10", "11:e11");
            assertDept(byId.get(2L), 2L, "d2", "12:e12");
            assertDept(byId.get(3L), 3L, "d3");
        }
    }

    @Test
    void skippableRowAndBiResultExtractorsCollectAndSkipRows() throws SQLException {
        // ResultExtractor.toList(RowFilter, RowMapper) with SkippableMapper (non-owned) exercises L712 & L2908
        final ResultSet rs1 = mock(ResultSet.class);
        final ResultSetMetaData md1 = mock(ResultSetMetaData.class);
        when(rs1.getMetaData()).thenReturn(md1);
        when(md1.getColumnCount()).thenReturn(1);
        when(rs1.next()).thenReturn(true, false);
        when(rs1.getObject(1)).thenReturn("v1");

        final ResultExtractor<List<com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray>> rowExtractor = ResultExtractor
                .toList(Jdbc.RowFilter.ALWAYS_TRUE, Jdbc.RowMapper.toDisposableObjArray());
        final List<com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray> collectedRows = rowExtractor.apply(rs1);
        assertEquals(1, collectedRows.size());
        assertEquals("v1", collectedRows.get(0).get(0));

        // BiResultExtractor.toList(BiRowFilter, BiRowMapper) with SkippableMapper (bean mapper) exercises L3903-3904 & L3912
        final BiResultExtractor<List<ChildBean>> biExtractor = BiResultExtractor.toList(Jdbc.BiRowFilter.ALWAYS_TRUE, Jdbc.BiRowMapper.to(ChildBean.class));
        final ResultSet rsNonEmpty = mock(ResultSet.class);
        when(rsNonEmpty.next()).thenReturn(true, false);
        when(rsNonEmpty.getObject(1)).thenReturn(7L);
        when(rsNonEmpty.getLong(1)).thenReturn(7L);
        when(rsNonEmpty.getString(2)).thenReturn("ada");
        final List<ChildBean> beans = biExtractor.apply(rsNonEmpty, List.of("id", "name"));
        assertEquals(1, beans.size());
        assertEquals(7L, beans.get(0).getId());
        assertEquals("ada", beans.get(0).getName());

        final ResultSet rsEmpty = mock(ResultSet.class);
        when(rsEmpty.next()).thenReturn(false);
        assertTrue(biExtractor.apply(rsEmpty, List.of("id", "name")).isEmpty());

        // BiResultExtractor.toList(Class) skipped via QueryIterator.count() exercises L3952 skip=true
        final ResultSet skippedRs = mock(ResultSet.class);
        final ResultSetMetaData skippedMd = mock(ResultSetMetaData.class);
        when(skippedRs.getMetaData()).thenReturn(skippedMd);
        when(skippedMd.getColumnCount()).thenReturn(2);
        when(skippedMd.getColumnLabel(1)).thenReturn("id");
        when(skippedMd.getColumnLabel(2)).thenReturn("name");
        when(skippedRs.next()).thenReturn(true, false);

        assertEquals(1L, AbstractQuery.extractResults(Stream.of(skippedRs), BiResultExtractor.toList(ChildBean.class)).count());
        verify(skippedRs, never()).getLong(anyInt());
        verify(skippedRs, never()).getString(anyInt());
    }

    @Test
    void toDatasetWithOwnedRowExtractorWrapsAsOwnedDatasetExtractor() throws SQLException {
        final Jdbc.OwnedRowExtractor ownedExtractor = (rs, out) -> out[0] = rs.getObject(1);
        final ResultExtractor<Dataset> unfiltered = ResultExtractor.toDataset(ownedExtractor);
        final ResultExtractor<Dataset> filtered = ResultExtractor.toDataset(Jdbc.RowFilter.ALWAYS_TRUE, ownedExtractor);

        assertTrue(unfiltered instanceof Jdbc.OwnedDatasetExtractor);
        assertTrue(filtered instanceof Jdbc.OwnedDatasetExtractor);

        final ResultSet rs1 = mock(ResultSet.class);
        final ResultSetMetaData md1 = mock(ResultSetMetaData.class);
        when(rs1.getMetaData()).thenReturn(md1);
        when(md1.getColumnCount()).thenReturn(1);
        when(md1.getColumnLabel(1)).thenReturn("val");
        when(rs1.next()).thenReturn(true, false);
        when(rs1.getObject(1)).thenReturn("a");
        assertEquals(1, unfiltered.apply(rs1).size());

        final ResultSet rs2 = mock(ResultSet.class);
        final ResultSetMetaData md2 = mock(ResultSetMetaData.class);
        when(rs2.getMetaData()).thenReturn(md2);
        when(md2.getColumnCount()).thenReturn(1);
        when(md2.getColumnLabel(1)).thenReturn("val");
        when(rs2.next()).thenReturn(true, false);
        when(rs2.getObject(1)).thenReturn("b");
        assertEquals(1, filtered.apply(rs2).size());
    }
}
