package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Clob;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;

import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.Jdbc.OutParamResult;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.RowDataset;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple2;

@Tag("2025")
class CallableQueryResultTest extends CallableQueryTestSupport {

    @ParameterizedTest
    @ValueSource(strings = { "single", "singleNonNull", "unique", "uniqueNonNull", "advance", "suppliedType" })
    void scalarReadFailureReleasesOnlyClassMappedHandles(final String mode) throws SQLException {
        final java.sql.Array value = mock(java.sql.Array.class);
        final ResultSet rows = resultWithHandle(value);
        final SQLException read = new SQLException("read");
        final SQLException cleanup = new SQLException("free");
        Mockito.doThrow(cleanup).when(value).free();
        stubResults(rows);

        final Throwable thrown;
        if (mode.startsWith("unique")) {
            when(rows.next()).thenReturn(true, true, false);
            thrown = assertThrows(DuplicateResultException.class, () -> {
                if (mode.equals("unique")) {
                    callableQuery.queryForUniqueValue(Object.class);
                } else {
                    callableQuery.queryForUniqueNonNull(Object.class);
                }
            });
        } else {
            if (mode.equals("advance")) {
                when(rows.next()).thenReturn(true).thenThrow(read);
            } else {
                Mockito.doThrow(read).when(rows).close();
            }
            thrown = assertThrows(SQLException.class, () -> {
                switch (mode) {
                    case "advance" -> callableQuery.queryForUniqueValue(Object.class);
                    case "single" -> callableQuery.queryForSingleValue(Object.class);
                    case "singleNonNull" -> callableQuery.queryForSingleNonNull(Object.class);
                    case "suppliedType" -> {
                        final Type<?> custom = mock(Type.class);
                        Mockito.doReturn(value).when(custom).get(rows, 1);
                        callableQuery.queryForSingleValue(custom);
                    }
                    default -> throw new AssertionError(mode);
                }
            });
            assertSame(read, thrown);
        }
        verify(rows).close();
        final boolean custom = mode.equals("suppliedType");
        verify(value, Mockito.times(custom ? 0 : 1)).free();
        assertEquals(custom ? List.of() : List.of(cleanup), List.of(thrown.getSuppressed()));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void scalarHandlesTransferOnlyAfterQueryClose(final boolean closeFails) throws SQLException {
        final SQLXML value = mock(SQLXML.class);
        stubResults(resultWithHandle(value));
        if (closeFails) {
            final IllegalStateException failure = new IllegalStateException("close");
            callableQuery.onClose(() -> {
                throw failure;
            });
            assertSame(failure, assertThrows(IllegalStateException.class, () -> callableQuery.queryForUniqueNonNull(Object.class)));
            verify(value).free();
        } else {
            assertSame(value, callableQuery.queryForSingleValue(Object.class).get());
            verify(value, never()).free();
            value.free();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "first", "firstBi", "all", "allBi", "two", "three" })
    void failedCloseWithoutOutParametersReleasesOnlyBuiltInDatasets(final String mode) throws SQLException {
        final java.sql.Array array = mock(java.sql.Array.class);
        final SQLXML xml = mock(SQLXML.class);
        final java.sql.Array callerOwned = mock(java.sql.Array.class);
        final Dataset supplied = new RowDataset(List.of("item"), List.of(List.of(callerOwned)));
        final Jdbc.BiResultExtractor<Dataset> custom = (rs, labels) -> supplied;
        final Jdbc.BiResultExtractor<Dataset> dataset = Jdbc.BiResultExtractor.TO_DATASET;
        final ResultSet first = resultWithHandle(array);
        final IllegalStateException close = new IllegalStateException("close");
        final SQLException free = new SQLException("free");
        Mockito.doThrow(free).when(array).free();
        stubResults(first, resultSetWithZeroColumns(), resultWithHandle(xml));
        callableQuery.onClose(() -> {
            throw close;
        });

        assertSame(close, assertThrows(IllegalStateException.class, () -> {
            switch (mode) {
                case "first" -> callableQuery.query();
                case "firstBi" -> callableQuery.query(dataset);
                case "all" -> callableQuery.queryAllResultSets();
                case "allBi" -> callableQuery.queryAllResultSets(dataset);
                case "two" -> callableQuery.query2ResultSets(dataset, custom);
                case "three" -> callableQuery.query3ResultSets(dataset, custom, dataset);
                default -> throw new AssertionError(mode);
            }
        }));
        assertEquals(List.of(free), List.of(close.getSuppressed()));
        verify(first).close();
        verify(array).free();
        verify(callerOwned, never()).free();
        verify(xml, Mockito.times(mode.startsWith("all") || "three".equals(mode) ? 1 : 0)).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "first", "later", "close", "reusable" })
    void failedReadWithoutOutParametersReleasesEarlierHandles(final String mode) throws SQLException {
        final SQLXML xml = mock(SQLXML.class);
        final java.sql.Array array = mock(java.sql.Array.class);
        final ResultSet first = resultWithHandle(xml);
        final SQLException failure = new SQLException(mode);
        if ("later".equals(mode)) {
            final ResultSet second = resultWithHandle(array);
            stubResults(first, second);
            when(second.getObject(2)).thenThrow(failure);
            assertSame(failure, assertThrows(SQLException.class, callableQuery::queryAllResultSets));
            verify(array).free();
            verify(second).close();
        } else {
            stubResults(first);
            if ("first".equals(mode)) {
                when(first.getObject(2)).thenThrow(failure);
            } else if ("close".equals(mode)) {
                Mockito.doThrow(failure).when(first).close();
            } else {
                callableQuery.closeAfterExecution(false);
                when(callableStatement.getMoreResults()).thenThrow(failure).thenReturn(false);
            }
            assertSame(failure, assertThrows(SQLException.class, callableQuery::query));
        }
        verify(first).close();
        verify(xml).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "first", "all", "allBi", "two", "three" })
    void deliveredDatasetWithoutOutParametersRetainsHandles(final String mode) throws SQLException {
        final SQLXML xml = mock(SQLXML.class);
        stubResults(resultWithHandle(xml));
        final Jdbc.BiResultExtractor<Dataset> dataset = Jdbc.BiResultExtractor.TO_DATASET;
        final Dataset received = switch (mode) {
            case "first" -> callableQuery.query();
            case "all" -> callableQuery.queryAllResultSets().getFirst();
            case "allBi" -> callableQuery.queryAllResultSets(dataset).getFirst();
            case "two" -> callableQuery.query2ResultSets(dataset, dataset)._1;
            case "three" -> callableQuery.query3ResultSets(dataset, dataset, dataset)._1;
            default -> throw new AssertionError(mode);
        };
        assertSame(xml, received.get(0, 0));
        verify(xml, never()).free();
        xml.free();
    }

    @Test
    void failedScalarDeliveryLeavesTheContentsOfADriverValueAlone() throws SQLException {
        final SQLXML nested = mock(SQLXML.class);
        final Dataset value = new RowDataset(List.of("item"), List.of(List.of(nested)));
        final ResultSet rows = resultWithHandle(value);
        final SQLException read = new SQLException("close");
        Mockito.doThrow(read).when(rows).close();
        stubResults(rows);

        assertSame(read, assertThrows(SQLException.class, () -> callableQuery.queryForSingleNonNull(Object.class)));
        verify(nested, never()).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "first", "firstBi", "all", "allBi", "two", "three" })
    void failedOutGetterReleasesBuiltInDatasetCells(final String mode) throws SQLException {
        final java.sql.Array array = mock(java.sql.Array.class);
        final ResultSet rows = resultWithHandle(array);
        stubResults(rows);
        final SQLException failure = new SQLException("output");
        callableQuery.registerOutParameter(1, Types.INTEGER);
        when(callableStatement.getInt(1)).thenThrow(failure);
        final Jdbc.BiResultExtractor<Dataset> dataset = Jdbc.BiResultExtractor.TO_DATASET;

        assertSame(failure, assertThrows(SQLException.class, () -> {
            switch (mode) {
                case "first" -> callableQuery.queryAndGetOutParameters();
                case "firstBi" -> callableQuery.queryAndGetOutParameters(dataset);
                case "all" -> callableQuery.queryAllResultSetsAndGetOutParameters();
                case "allBi" -> callableQuery.queryAllResultSetsAndGetOutParameters(dataset);
                case "two" -> callableQuery.query2ResultSetsAndGetOutParameters(dataset, dataset);
                case "three" -> callableQuery.query3ResultSetsAndGetOutParameters(dataset, dataset, dataset);
                default -> throw new AssertionError(mode);
            }
        }));
        verify(array).free();
        verify(rows).close();
    }

    @Test
    void incompleteLaterResultReleasesBothEarlierAndPartialRows() throws SQLException {
        final java.sql.Array array = mock(java.sql.Array.class);
        final SQLXML xml = mock(SQLXML.class);
        final ResultSet first = resultWithHandle(array);
        final ResultSet second = resultWithHandle(xml);
        stubResults(first, second);
        final SQLException failure = new SQLException("second column");
        when(second.getObject(2)).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, callableQuery::queryAllResultSetsAndGetOutParameters));
        verify(array).free();
        verify(xml).free();
        verify(first).close();
        verify(second).close();
    }

    @Test
    void failedDrainReleasesTheFirstDataset() throws SQLException {
        final SQLXML xml = mock(SQLXML.class);
        stubResults(resultWithHandle(xml));
        final SQLException failure = new SQLException("drain");
        when(callableStatement.getMoreResults()).thenThrow(failure).thenReturn(false);

        assertSame(failure, assertThrows(SQLException.class, callableQuery::queryAndGetOutParameters));
        verify(xml).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "first", "all", "two", "three" })
    void failedCloseLeavesApplicationExtractorsResultsWithTheirOwner(final String mode) throws SQLException {
        final SQLXML callerOwned = mock(SQLXML.class);
        final Dataset supplied = new RowDataset(List.of("item"), List.of(List.of(callerOwned)));
        final Jdbc.BiResultExtractor<Dataset> custom = (rs, labels) -> supplied;
        final java.sql.Array fromSecond = mock(java.sql.Array.class);
        final java.sql.Array fromThird = mock(java.sql.Array.class);
        final SQLXML output = mock(SQLXML.class);
        stubResults(resultSetWithZeroColumns(), resultWithHandle(fromSecond), resultWithHandle(fromThird));
        final IllegalStateException close = new IllegalStateException("close");
        when(callableStatement.getSQLXML(1)).thenReturn(output);
        callableQuery.registerOutParameter(1, Types.SQLXML).onClose(() -> {
            throw close;
        });

        assertSame(close, assertThrows(IllegalStateException.class, () -> {
            switch (mode) {
                case "first" -> callableQuery.queryAndGetOutParameters(rs -> supplied);
                case "all" -> callableQuery.queryAllResultSetsAndGetOutParameters(custom);
                case "two" -> callableQuery.query2ResultSetsAndGetOutParameters(custom, Jdbc.BiResultExtractor.TO_DATASET);
                case "three" -> callableQuery.query3ResultSetsAndGetOutParameters(custom, Jdbc.BiResultExtractor.TO_DATASET, Jdbc.BiResultExtractor.TO_DATASET);
                default -> throw new AssertionError(mode);
            }
        }));
        verify(callerOwned, never()).free();
        verify(output).free();
        verify(fromSecond, Mockito.times("two".equals(mode) || "three".equals(mode) ? 1 : 0)).free();
        verify(fromThird, Mockito.times("three".equals(mode) ? 1 : 0)).free();
    }

    @Test
    void deliveredBuiltInDatasetRetainsItsHandles() throws SQLException {
        final SQLXML xml = mock(SQLXML.class);
        stubResults(resultWithHandle(xml));
        when(xml.getString()).thenReturn("<ok/>");

        final SQLXML delivered = callableQuery.queryAndGetOutParameters()._1.get(0, 0);

        verify(callableStatement).close();
        verify(xml, never()).free();
        assertSame(xml, delivered);
        assertEquals("<ok/>", delivered.getString());
        delivered.free();
    }

    @ParameterizedTest
    @ValueSource(classes = { Object[].class, List.class, java.util.Map.class })
    void classMappedRowsReleaseEarlierColumnsAfterAGetterFails(final Class<?> rowType) throws SQLException {
        final java.sql.Array handle = mock(java.sql.Array.class);
        final ResultSet rows = resultWithHandle(handle);
        final SQLException read = new SQLException("read");
        final SQLException free = new SQLException("free");
        when(rows.getObject(2)).thenThrow(read);
        Mockito.doThrow(free).when(handle).free();
        stubResults(rows);

        assertSame(read, assertThrows(SQLException.class, () -> callableQuery.list(rowType)));
        assertEquals(List.of(free), List.of(read.getSuppressed()));
        verify(rows).close();
        verify(handle).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "first", "limited", "all", "out", "allOut" })
    @SuppressWarnings("deprecation")
    void classMappedListsReleaseUndeliveredScalarHandles(final String mode) throws SQLException {
        final java.sql.Array array = mock(java.sql.Array.class);
        final SQLXML xml = mock(SQLXML.class);
        final ResultSet rows = resultWithHandle(array);
        when(rows.getMetaData().getColumnCount()).thenReturn(1);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getObject(1)).thenReturn(array, xml);
        stubResults(rows);
        final IllegalStateException close = new IllegalStateException("close");
        callableQuery.onClose(() -> {
            throw close;
        });
        assertSame(close, assertThrows(IllegalStateException.class, () -> {
            switch (mode) {
                case "first" -> callableQuery.list(Object.class);
                case "limited" -> callableQuery.list(Object.class, 1);
                case "all" -> callableQuery.listAllResultSets(Object.class);
                case "out" -> callableQuery.listAndGetOutParameters(Object.class);
                case "allOut" -> callableQuery.listAllResultSetsAndGetOutParameters(Object.class);
                default -> throw new AssertionError(mode);
            }
        }));
        verify(array).free();
        verify(xml, Mockito.times("limited".equals(mode) ? 0 : 1)).free();
        verify(rows).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "find", "builder", "list", "filter", "all", "withOut", "allOut", "singleExtractor", "biExtractor", "tuple", "tupleOut" })
    void cleanupTreatsASingleColumnAsOpaqueEvenWhenItContainsACollection(final String mode) throws SQLException {
        final SQLXML nested = mock(SQLXML.class);
        final java.sql.Array direct = mock(java.sql.Array.class);
        final ResultSet rows = resultWithHandle(List.of(nested));
        when(rows.getMetaData().getColumnCount()).thenReturn(1);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getObject(1)).thenReturn(List.of(nested), direct);
        final boolean tuple = mode.startsWith("tuple");
        final SQLXML second = mock(SQLXML.class);
        if (tuple) {
            stubResults(rows, resultWithHandle(second));
        } else {
            stubResults(rows);
        }
        final IllegalStateException close = new IllegalStateException("close");
        callableQuery.onClose(() -> {
            throw close;
        });
        final var scalar = Jdbc.BiResultExtractor.toList(Object.class);
        final var mapped = Jdbc.BiResultExtractor.toList(Object[].class);
        assertSame(close, assertThrows(IllegalStateException.class, () -> {
            switch (mode) {
                case "find" -> callableQuery.findFirstOrNull(Object.class);
                case "builder" -> callableQuery.findFirst(Jdbc.BiRowMapper.builder().to(Object.class));
                case "list" -> callableQuery.list(Object.class);
                case "filter" -> callableQuery.list((rs, labels) -> true, Jdbc.BiRowMapper.to(Object.class));
                case "all" -> callableQuery.listAllResultSets(Object.class);
                case "withOut" -> callableQuery.listAndGetOutParameters(Object.class);
                case "allOut" -> callableQuery.listAllResultSetsAndGetOutParameters(Object.class);
                case "singleExtractor" -> callableQuery.query(Jdbc.ResultExtractor.toList(Object.class));
                case "biExtractor" -> callableQuery.query(Jdbc.BiResultExtractor.toList(Jdbc.BiRowMapper.to(Object.class)));
                case "tuple" -> callableQuery.query2ResultSets(scalar, mapped);
                case "tupleOut" -> callableQuery.query2ResultSetsAndGetOutParameters(scalar, mapped);
                default -> throw new AssertionError(mode);
            }
        }));
        verify(nested, never()).free();
        verify(direct, Mockito.times("find".equals(mode) || "builder".equals(mode) ? 0 : 1)).free();
        verify(second, Mockito.times(tuple ? 1 : 0)).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "advance", "close", "listRow" })
    void scalarCellsRemainOpaqueOnCursorFailures(final String stage) throws SQLException {
        final SQLXML nested = mock(SQLXML.class);
        final ResultSet rows = resultWithHandle(java.util.Map.of("nested", nested));
        when(rows.getMetaData().getColumnCount()).thenReturn(1);
        stubResults(rows);
        final SQLException failure = new SQLException(stage);
        if ("close".equals(stage)) {
            Mockito.doThrow(failure).when(rows).close();
        } else {
            when(rows.next()).thenReturn(true).thenThrow(failure);
        }
        assertSame(failure, assertThrows(SQLException.class, () -> {
            if ("listRow".equals(stage)) {
                callableQuery.list(List.class);
            } else {
                callableQuery.list(Object.class);
            }
        }));
        verify(nested, never()).free();
        verify(rows).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "row", "cursor", "drain", "out", "later" })
    void failedListReadReleasesTheCurrentAndEarlierScalarRows(final String mode) throws SQLException {
        final SQLXML xml = mock(SQLXML.class);
        final java.sql.Array array = mock(java.sql.Array.class);
        final ResultSet rows = resultWithHandle(xml);
        final ResultSet more = resultWithHandle(array);
        when(rows.getMetaData().getColumnCount()).thenReturn(1);
        when(more.getMetaData().getColumnCount()).thenReturn(1);
        stubResults(rows, more);
        final SQLException failure = new SQLException(mode);
        switch (mode) {
            case "row" -> when(rows.next()).thenReturn(true).thenThrow(failure);
            case "cursor" -> Mockito.doThrow(failure).when(rows).close();
            case "drain" -> when(callableStatement.getMoreResults()).thenThrow(failure).thenReturn(false);
            case "out" -> {
                callableQuery.registerOutParameter(1, Types.INTEGER);
                when(callableStatement.getInt(1)).thenThrow(failure);
            }
            case "later" -> when(more.next()).thenReturn(true).thenThrow(failure);
            default -> throw new AssertionError(mode);
        }
        if ("later".equals(mode)) {
            assertSame(failure, assertThrows(SQLException.class, () -> callableQuery.listAllResultSetsAndGetOutParameters(Object.class)));
            verify(array).free();
        } else {
            assertSame(failure, assertThrows(SQLException.class, () -> callableQuery.listAndGetOutParameters(Object.class)));
        }
        verify(xml).free();
        verify(rows).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "single", "labels", "all", "out", "two", "three", "twoOut", "threeOut", "default", "mapped", "converter", "filtered", "mapperOut",
            "factory" })
    void listExtractorsReleaseOnlyRowsTheyOwnOnCloseFailure(final String mode) throws SQLException {
        final java.sql.Array first = mock(java.sql.Array.class);
        final SQLXML third = mock(SQLXML.class);
        final SQLXML borrowed = mock(SQLXML.class);
        final Jdbc.BiResultExtractor<List<Object[]>> rows = Jdbc.BiResultExtractor.toList(Object[].class);
        final Jdbc.BiResultExtractor<List<SQLXML>> custom = (rs, labels) -> List.of(borrowed);
        stubResults(resultWithHandle(first), resultSetWithZeroColumns(), resultWithHandle(third));
        final IllegalStateException close = new IllegalStateException("close");
        callableQuery.onClose(() -> {
            throw close;
        });

        assertSame(close, assertThrows(IllegalStateException.class, () -> {
            switch (mode) {
                case "single" -> callableQuery.query(Jdbc.ResultExtractor.toList(Object[].class));
                case "labels" -> callableQuery.query(rows);
                case "all" -> callableQuery.queryAllResultSets(rows);
                case "out" -> callableQuery.queryAndGetOutParameters(rows);
                case "two" -> callableQuery.query2ResultSets(rows, custom);
                case "three" -> callableQuery.query3ResultSets(rows, custom, rows);
                case "twoOut" -> callableQuery.query2ResultSetsAndGetOutParameters(rows, custom);
                case "threeOut" -> callableQuery.query3ResultSetsAndGetOutParameters(rows, custom, rows);
                case "default" -> callableQuery.list();
                case "converter" -> callableQuery.list(Jdbc.BiRowMapper.toMap(key -> key));
                case "mapped" -> callableQuery.list(Jdbc.BiRowMapper.to(java.util.Map.class));
                case "filtered" -> callableQuery.list((rs, labels) -> true, Jdbc.BiRowMapper.TO_LIST);
                case "mapperOut" -> callableQuery.listAndGetOutParameters(Jdbc.BiRowMapper.TO_LINKED_HASH_MAP);
                case "factory" -> callableQuery.query(Jdbc.BiResultExtractor.toList(Jdbc.BiRowMapper.TO_ARRAY));
                default -> throw new AssertionError(mode);
            }
        }));
        verify(first).free();
        verify(third, Mockito.times(mode.equals("all") || mode.startsWith("three") ? 1 : 0)).free();
        verify(borrowed, never()).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void standaloneListExtractorsReleasePartialRowsAndTransferCompletedRows(final boolean labels) throws SQLException {
        final SQLXML partial = mock(SQLXML.class);
        final java.sql.Array complete = mock(java.sql.Array.class);
        final ResultSet failed = resultWithHandle(partial);
        final ResultSet ok = resultWithHandle(complete);
        final SQLException read = new SQLException("advance");
        when(failed.next()).thenReturn(true).thenThrow(read);
        final Jdbc.BiResultExtractor<List<Object[]>> bi = Jdbc.BiResultExtractor.toList(Object[].class);
        final Jdbc.ResultExtractor<List<Object[]>> extractor = labels ? rs -> bi.apply(rs, List.of("item", "note"))
                : Jdbc.ResultExtractor.toList(Object[].class);

        assertSame(read, assertThrows(SQLException.class, () -> extractor.apply(failed)));
        verify(partial).free();
        verify(failed, never()).close();
        assertSame(complete, extractor.apply(ok).get(0)[0]);
        verify(complete, never()).free();
        verify(ok, never()).close();
        complete.free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "cursor", "query", "free" })
    void firstFatalFailureWinsWhenMultipleSingleRowCleanupsFail(final String stage) throws SQLException {
        final SQLXML value = mock(SQLXML.class);
        final ResultSet rows = resultWithHandle(value);
        stubResults(rows);
        final InternalError fatal = new InternalError(stage);
        final SQLException read = new SQLException("advance");
        final SQLException cursor = new SQLException("cursor close");
        final IllegalStateException queryClose = new IllegalStateException("query close");
        final SQLException release = new SQLException("free");
        when(rows.next()).thenReturn(true).thenThrow(read);
        Mockito.doThrow(stage.equals("cursor") ? fatal : cursor).when(rows).close();
        Mockito.doThrow(stage.equals("free") ? fatal : release).when(value).free();
        callableQuery.onClose(() -> {
            if (stage.equals("query")) {
                throw fatal;
            }
            throw queryClose;
        });

        assertSame(fatal, assertThrows(InternalError.class, () -> callableQuery.findOnlyOneOrNull()));
        verify(value).free();
        verify(rows).close();
        // The read failure is known before both closes, so the row is released first.
        final InOrder order = Mockito.inOrder(value, rows, callableStatement);
        order.verify(value).free();
        order.verify(rows).close();
        order.verify(callableStatement).close();
        if (stage.equals("cursor")) {
            assertEquals(List.of(read, queryClose), List.of(fatal.getSuppressed()));
            assertEquals(List.of(release), List.of(read.getSuppressed()));
        } else if (stage.equals("query")) {
            assertEquals(List.of(read), List.of(fatal.getSuppressed()));
            assertEquals(List.of(release, cursor), List.of(read.getSuppressed()));
        } else {
            assertEquals(List.of(read, cursor, queryClose), List.of(fatal.getSuppressed()));
            assertEquals(List.of(), List.of(read.getSuppressed()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "duplicate", "advance", "close", "query", "filtered", "custom", "builder", "builderScalar" })
    @SuppressWarnings("deprecation")
    void singleRowFailuresReleaseOnlyUndeliveredBuiltInRows(final String mode) throws SQLException {
        final SQLXML handle = mock(SQLXML.class);
        final ResultSet rows = resultWithHandle(handle);
        final SQLException failure = new SQLException("read");
        final SQLException cleanup = new SQLException("free");
        Mockito.doThrow(cleanup).when(handle).free();
        stubResults(rows);

        final Throwable thrown;
        if (mode.equals("duplicate") || mode.equals("custom")) {
            when(rows.next()).thenReturn(true, true, false);
            final Jdbc.BiRowMapper<SQLXML> borrowed = (rs, labels) -> handle;
            thrown = assertThrows(DuplicateResultException.class, () -> {
                if (mode.equals("custom")) {
                    callableQuery.findOnlyOneOrNull(borrowed);
                } else {
                    callableQuery.findOnlyOne();
                }
            });
        } else if (mode.equals("advance")) {
            when(rows.next()).thenReturn(true).thenThrow(failure);
            thrown = assertThrows(SQLException.class, () -> callableQuery.findOnlyOneOrNull(Object[].class));
            assertSame(failure, thrown);
        } else if (mode.equals("close")) {
            Mockito.doThrow(failure).when(rows).close();
            thrown = assertThrows(SQLException.class, () -> callableQuery.findFirst(List.class));
            assertSame(failure, thrown);
        } else {
            when(rows.getMetaData().getColumnCount()).thenReturn(1);
            final IllegalStateException close = new IllegalStateException("close");
            callableQuery.onClose(() -> {
                throw close;
            });
            thrown = assertThrows(IllegalStateException.class, () -> {
                switch (mode) {
                    case "query" -> callableQuery.findFirstOrNull(Object.class);
                    case "filtered" -> callableQuery.findFirstOrNull((rs, labels) -> true, Jdbc.BiRowMapper.TO_MAP);
                    case "builder" -> callableQuery.findOnlyOne(Jdbc.BiRowMapper.builder().to(java.util.Map.class));
                    case "builderScalar" -> callableQuery.findFirst(Jdbc.BiRowMapper.builder().to(Object.class));
                    default -> throw new AssertionError(mode);
                }
            });
            assertSame(close, thrown);
        }

        verify(rows).close();
        final boolean custom = mode.equals("custom");
        verify(handle, Mockito.times(custom ? 0 : 1)).free();
        assertEquals(custom ? List.of() : List.of(cleanup), List.of(thrown.getSuppressed()));
    }

    @ParameterizedTest
    @ValueSource(strings = { "first", "only", "cursor", "custom", "customGetter" })
    void singleRowReadsPreserveDeliveredValuesAndBorrowedHandles(final String mode) throws SQLException {
        final SQLXML handle = mock(SQLXML.class);
        final ResultSet rows = resultWithHandle(handle);
        stubResults(rows);
        final ResultSet nested = mock(ResultSet.class);
        switch (mode) {
            case "first" -> assertSame(handle, callableQuery.findFirst().get().get("item"));
            case "only" -> assertSame(handle, callableQuery.findOnlyOneOrNull(Object[].class)[0]);
            case "cursor" -> {
                // Row mappers may return a separate cursor. Only result extractors reject a bare ResultSet.
                when(rows.getMetaData().getColumnCount()).thenReturn(1);
                when(rows.getObject(1)).thenReturn(nested);
                assertSame(nested, callableQuery.findFirstOrNull(Object.class));
            }
            case "custom" -> assertSame(nested, callableQuery.findFirstOrNull((rs, labels) -> nested));
            case "customGetter" -> {
                // A configured callback can return an application-owned handle.
                final Jdbc.BiRowMapper<Object[]> mapper = Jdbc.BiRowMapper.builder((rs, i) -> handle).to(Object[].class);
                when(rows.next()).thenReturn(true, true, false);
                assertThrows(DuplicateResultException.class, () -> callableQuery.findOnlyOne(mapper));
            }
            default -> throw new AssertionError(mode);
        }
        verify(rows).close();
        verify(handle, never()).free();
        verify(nested, never()).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "first", "all", "out", "allOut" })
    void customRowMappersRetainTheirScalarHandles(final String mode) throws SQLException {
        final SQLXML borrowed = mock(SQLXML.class);
        final Jdbc.BiRowMapper<SQLXML> custom = (cursor, labels) -> borrowed;
        stubResults(resultWithHandle("input"));
        final IllegalStateException close = new IllegalStateException("close");
        callableQuery.onClose(() -> {
            throw close;
        });
        assertSame(close, assertThrows(IllegalStateException.class, () -> {
            switch (mode) {
                case "first" -> callableQuery.list(custom);
                case "all" -> callableQuery.listAllResultSets(custom);
                case "out" -> callableQuery.listAndGetOutParameters(custom);
                case "allOut" -> callableQuery.listAllResultSetsAndGetOutParameters(custom);
                default -> throw new AssertionError(mode);
            }
        }));
        verify(borrowed, never()).free();
    }

    private void stubResults(final ResultSet first, final ResultSet... rest) throws SQLException {
        // Use a driver that advances with getMoreResults() even if a mock cursor reports isClosed() == false.
        final java.sql.DatabaseMetaData metadata = mock(java.sql.DatabaseMetaData.class);
        when(callableStatement.getConnection().getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("H2");
        when(metadata.supportsMultipleOpenResults()).thenReturn(false);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(first, rest);
        when(callableStatement.getMoreResults()).thenReturn(rest.length > 0, rest.length > 1, false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
    }

    private static ResultSet resultWithHandle(final Object handle) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);
        when(metadata.getColumnLabel(1)).thenReturn("item");
        when(metadata.getColumnLabel(2)).thenReturn("note");
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(handle);
        return rs;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aNullOutputPreservesAnXmlHandleInAnEarlierResult(final boolean allResults) throws SQLException {
        final SQLXML shared = mock(SQLXML.class);
        stubResults(resultWithHandle(shared));
        when(callableStatement.getSQLXML(1)).thenReturn(shared);
        when(callableStatement.wasNull()).thenReturn(true);
        callableQuery.registerOutParameter(1, Types.SQLXML);

        if (allResults) {
            final var result = callableQuery.queryAllResultSetsAndGetOutParameters();
            assertSame(shared, result._1.getFirst().get(0, 0));
            assertNull(result._2.getOutParamValue(1));
        } else {
            final var result = callableQuery.queryAndGetOutParameters();
            assertSame(shared, result._1.get(0, 0));
            assertNull(result._2.getOutParamValue(1));
        }
        verify(shared, never()).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "execute", "first", "all", "two", "three", "list" })
    void queryCloseFailureReleasesAllUndeliveredOutputHandles(final String mode) throws SQLException {
        final java.sql.Array array = mock(java.sql.Array.class);
        final SQLXML xml = mock(SQLXML.class);
        final IllegalStateException close = new IllegalStateException("close");
        final SQLException free = new SQLException("array");
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        when(callableStatement.getArray(1)).thenReturn(array);
        when(callableStatement.getSQLXML("xml")).thenReturn(xml);
        Mockito.doThrow(free).when(array).free();
        callableQuery.registerOutParameter(1, Types.ARRAY).registerOutParameter("xml", Types.SQLXML).onClose(() -> {
            throw close;
        });

        final Jdbc.BiResultExtractor<String> extractor = (rs, labels) -> "row";
        assertSame(close, assertThrows(IllegalStateException.class, () -> {
            switch (mode) {
                case "execute" -> callableQuery.executeAndGetOutParameters();
                case "first" -> callableQuery.queryAndGetOutParameters();
                case "all" -> callableQuery.queryAllResultSetsAndGetOutParameters();
                case "two" -> callableQuery.query2ResultSetsAndGetOutParameters(extractor, extractor);
                case "three" -> callableQuery.query3ResultSetsAndGetOutParameters(extractor, extractor, extractor);
                case "list" -> callableQuery.listAndGetOutParameters(String.class);
                default -> throw new AssertionError(mode);
            }
        }));
        assertEquals(List.of(free), List.of(close.getSuppressed()));
        verify(callableStatement).close();
        verify(array).free();
        verify(xml).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void fatalOutputReleaseAfterFailedClosePreservesBothFailures(final boolean withResultSet) throws SQLException {
        final SQLXML xml = mock(SQLXML.class);
        final java.sql.Array array = mock(java.sql.Array.class);
        final IllegalStateException close = new IllegalStateException("close");
        final InternalError fatal = new InternalError("free");
        if (withResultSet) {
            stubResults(resultWithHandle(array));
        } else {
            when(callableStatement.execute()).thenReturn(false);
            when(callableStatement.getUpdateCount()).thenReturn(-1);
        }
        when(callableStatement.getSQLXML(1)).thenReturn(xml);
        Mockito.doThrow(fatal).when(xml).free();
        callableQuery.registerOutParameter(1, Types.SQLXML).onClose(() -> {
            throw close;
        });

        if (withResultSet) {
            assertSame(fatal, assertThrows(InternalError.class, callableQuery::queryAndGetOutParameters));
            verify(array).free();
        } else {
            assertSame(fatal, assertThrows(InternalError.class, callableQuery::executeAndGetOutParameters));
        }
        assertEquals(List.of(close), List.of(fatal.getSuppressed()));
        verify(xml).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void deliveredOutputHandlesBelongToTheCaller(final boolean automaticClose) throws SQLException {
        final java.sql.Array array = mock(java.sql.Array.class);
        final SQLXML xml = mock(SQLXML.class);
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        when(callableStatement.getArray(1)).thenReturn(array);
        when(callableStatement.getSQLXML(2)).thenReturn(xml);
        try (CallableQuery query = callableQuery.closeAfterExecution(automaticClose)) {
            query.registerOutParameter(1, Types.ARRAY).registerOutParameter(2, Types.SQLXML);
            final Jdbc.OutParamResult outputs = query.executeAndGetOutParameters();
            assertSame(array, outputs.getOutParamValue(1));
            assertSame(xml, outputs.getOutParamValue(2));
        }
        verify(array, never()).free();
        verify(xml, never()).free();
    }

    // --- queryAndGetOutParameters() - delegation (L2414) ---

    @Test
    public void testQueryAndGetOutParameters_NoArg() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<?, Jdbc.OutParamResult> result = callableQuery.queryAndGetOutParameters();
        assertNotNull(result);
        assertNotNull(result._2);
    }

    // --- queryAndGetOutParameters(ResultExtractor): rs != null path (L2460) ---

    @Test
    public void testQueryAndGetOutParameters_ResultExtractor_WithResultSet() throws SQLException {
        ResultSet rs = Mockito.mock(ResultSet.class);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        // Real drivers return -1 once results are drained; without this stub the post-extraction
        // drainRemainingResultsForOutParams() loop hangs (Mockito's default int return is 0).
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<String, Jdbc.OutParamResult> result = callableQuery.queryAndGetOutParameters(resultSet -> "extracted");
        assertNotNull(result);
        assertEquals("extracted", result._1);
    }

    @Test
    public void testQueryAndGetOutParameters_BiResultExtractor_WithResultSet() throws SQLException {
        ResultSet rs = Mockito.mock(ResultSet.class);
        java.sql.ResultSetMetaData meta = Mockito.mock(java.sql.ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(0);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        // Real drivers return -1 once results are drained; without this stub the post-extraction
        // drainRemainingResultsForOutParams() loop hangs (Mockito's default int return is 0).
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<String, Jdbc.OutParamResult> result = callableQuery
                .queryAndGetOutParameters((resultSet, labels) -> "bi-extracted");
        assertNotNull(result);
        assertEquals("bi-extracted", result._1);
    }

    // Regression: queryAndGetOutParameters / listAndGetOutParameters used to read OUT params
    // immediately after extracting the FIRST result set. Per JDBC spec (and explicitly documented
    // for SQL Server and Oracle), OUT param values become reliably available only after ALL
    // result sets and update counts have been drained. Without draining, the OUT values may be
    // null/stale or the driver may throw. The fix drains via getMoreResults/getUpdateCount.
    @Test
    public void testQueryAndGetOutParameters_DrainsRemainingResultsBeforeReadingOutParams() throws SQLException {
        ResultSet firstRs = mock(ResultSet.class);
        ResultSetMetaData rsMd = mock(ResultSetMetaData.class);
        when(firstRs.getMetaData()).thenReturn(rsMd);
        when(rsMd.getColumnCount()).thenReturn(0);
        when(firstRs.next()).thenReturn(false);

        // First call returns the ResultSet; second call returns null then loop reads update counts.
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(firstRs);
        // Simulate two more result sets behind the first that the fix must drain past:
        // getMoreResults(): true (another RS) → true (another RS) → false (no more RS).
        // After the false return, getUpdateCount(): -1 means no more results.
        when(callableStatement.getMoreResults()).thenReturn(true, true, false);
        when(callableStatement.getUpdateCount()).thenReturn(-1).thenReturn(-1);

        callableQuery.registerOutParameter(1, Types.INTEGER);
        when(callableStatement.getInt(1)).thenReturn(42);

        com.landawn.abacus.util.Tuple.Tuple2<Long, Jdbc.OutParamResult> result = callableQuery.queryAndGetOutParameters(rs -> {
            long count = 0;
            while (rs.next()) {
                count++;
            }
            return count;
        });

        assertNotNull(result);
        assertEquals(0L, result._1);
        // Fix guarantees drain happened — verify getMoreResults was called multiple times.
        verify(callableStatement, org.mockito.Mockito.atLeast(2)).getMoreResults();
        // OUT param retrieval happens AFTER drain.
        assertEquals(Integer.valueOf(42), result._2.getOutParamValue(1));
    }

    @Test
    public void testQueryAndGetOutParametersRejectsLiveResultSetFromExtractor() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        when(callableStatement.getUpdateCount()).thenReturn(-1);

        assertThrows(UnsupportedOperationException.class, () -> callableQuery.queryAndGetOutParameters(resultSet -> resultSet));

        verify(rs).close();
        verify(callableStatement).close();
    }

    // --- queryAndGetOutParameters(ResultExtractor) - no result set path (L2459 false branch) ---

    @Test
    public void testQueryAndGetOutParameters_WithResultExtractor_NullRs() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<String, Jdbc.OutParamResult> result = callableQuery.queryAndGetOutParameters(rs -> "extracted");
        assertNotNull(result);
        org.junit.jupiter.api.Assertions.assertNull(result._1);
    }

    // --- queryAndGetOutParameters(BiResultExtractor) - no result set path ---

    @Test
    public void testQueryAndGetOutParameters_WithBiResultExtractor_NullRs() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<String, Jdbc.OutParamResult> result = callableQuery.queryAndGetOutParameters((rs, labels) -> "bi-extracted");
        assertNotNull(result);
        org.junit.jupiter.api.Assertions.assertNull(result._1);
    }

    // --- queryAllResultSetsAndGetOutParameters(ResultExtractor) with result set (L2612-2613) ---

    @Test
    public void testQueryAllResultSetsAndGetOutParameters_ResultExtractor_WithResultSet() throws SQLException {
        ResultSet rs = Mockito.mock(ResultSet.class);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        when(callableStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);

        com.landawn.abacus.util.Tuple.Tuple2<List<String>, Jdbc.OutParamResult> result = callableQuery
                .queryAllResultSetsAndGetOutParameters(rs2 -> "extracted");

        assertNotNull(result);
        assertEquals(1, result._1.size());
        assertEquals("extracted", result._1.get(0));
    }

    // --- queryAllResultSetsAndGetOutParameters(BiResultExtractor) with result set (L2685-2686) ---

    @Test
    public void testQueryAllResultSetsAndGetOutParameters_BiResultExtractor_WithResultSet() throws SQLException {
        ResultSet rs = resultSetWithZeroColumns();
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        when(callableStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);

        com.landawn.abacus.util.Tuple.Tuple2<List<String>, Jdbc.OutParamResult> result = callableQuery
                .queryAllResultSetsAndGetOutParameters((rs2, labels) -> "bi-extracted");

        assertNotNull(result);
        assertEquals(1, result._1.size());
        assertEquals("bi-extracted", result._1.get(0));
    }

    // --- queryAllResultSetsAndGetOutParameters(): empty path (L2551) ---

    @Test
    public void testQueryAllResultSetsAndGetOutParameters_Empty() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<com.landawn.abacus.util.Dataset>, Jdbc.OutParamResult> result = callableQuery
                .queryAllResultSetsAndGetOutParameters();
        assertNotNull(result);
        assertEquals(0, result._1.size());
    }

    // --- queryAllResultSetsAndGetOutParameters(ResultExtractor): empty path (L2592-2615) ---

    @Test
    public void testQueryAllResultSetsAndGetOutParameters_ResultExtractor_Empty() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<String>, Jdbc.OutParamResult> result = callableQuery.queryAllResultSetsAndGetOutParameters(rs -> "extracted");
        assertNotNull(result);
        assertEquals(0, result._1.size());
    }

    // --- queryAllResultSetsAndGetOutParameters(BiResultExtractor): empty path (L2665-2688) ---

    @Test
    public void testQueryAllResultSetsAndGetOutParameters_BiResultExtractor_Empty() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<String>, Jdbc.OutParamResult> result = callableQuery
                .queryAllResultSetsAndGetOutParameters((rs, labels) -> "bi-extracted");
        assertNotNull(result);
        assertEquals(0, result._1.size());
    }

    // --- query2ResultSetsAndGetOutParameters with one result set (L2763-2764) ---

    @Test
    public void testQuery2ResultSetsAndGetOutParameters_WithOneResultSet() throws SQLException {
        ResultSet rs = resultSetWithZeroColumns();
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        when(callableStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);

        com.landawn.abacus.util.Tuple.Tuple3<String, String, Jdbc.OutParamResult> result = callableQuery
                .query2ResultSetsAndGetOutParameters((rs2, labels) -> "r1", (rs2, labels) -> "r2");

        assertNotNull(result);
        assertEquals("r1", result._1);
        assertEquals(null, result._2);
    }

    // --- query2ResultSetsAndGetOutParameters with two result sets (L2767-2768) ---

    @Test
    public void testQuery2ResultSetsAndGetOutParameters_WithTwoResultSets() throws SQLException {
        ResultSet rs1 = resultSetWithZeroColumns();
        ResultSet rs2 = resultSetWithZeroColumns();
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs1, rs2);
        when(callableStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true, false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);

        com.landawn.abacus.util.Tuple.Tuple3<String, String, Jdbc.OutParamResult> result = callableQuery
                .query2ResultSetsAndGetOutParameters((rs, labels) -> "r1", (rs, labels) -> "r2");

        assertNotNull(result);
        assertEquals("r1", result._1);
        assertEquals("r2", result._2);
    }

    // Regression: query2ResultSetsAndGetOutParameters consumed only the first two ResultSets via
    // iterateAllResultSets; any trailing RSs/update counts remained buffered when getOutParameters
    // ran, causing stale OUT params on SQL Server / Oracle. Fix adds a drain before getOutParameters.
    @Test
    public void testQuery2ResultSetsAndGetOutParameters_DrainsTrailingResults() throws SQLException {
        ResultSet rs1 = mock(ResultSet.class);
        ResultSet rs2 = mock(ResultSet.class);
        ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(md.getColumnCount()).thenReturn(0);
        when(rs1.getMetaData()).thenReturn(md);
        when(rs2.getMetaData()).thenReturn(md);

        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs1, rs2);
        // KEEP_CURRENT_RESULT overload (called by iterator after each next()): another RS after rs1, then doesn't matter.
        when(callableStatement.getMoreResults(java.sql.Statement.KEEP_CURRENT_RESULT)).thenReturn(true, true);
        // No-arg overload (called by drain): no more results.
        when(callableStatement.getMoreResults()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);

        callableQuery.registerOutParameter(1, Types.INTEGER);
        when(callableStatement.getInt(1)).thenReturn(55);

        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(callableStatement);
        com.landawn.abacus.util.Tuple.Tuple3<String, String, Jdbc.OutParamResult> result = callableQuery.query2ResultSetsAndGetOutParameters(
                (Jdbc.BiResultExtractor<String>) (rs, labels) -> "r1", (Jdbc.BiResultExtractor<String>) (rs, labels) -> "r2");

        assertNotNull(result);
        assertEquals("r1", result._1);
        assertEquals("r2", result._2);
        assertEquals(Integer.valueOf(55), result._3.getOutParamValue(1));
        // Pre-fix, the no-arg getMoreResults() was never called; iterateAllResultSets only uses the
        // (int) overload. Post-fix, drain calls the no-arg overload at least once before getInt(1).
        inOrder.verify(callableStatement, org.mockito.Mockito.atLeast(1)).getMoreResults();
        inOrder.verify(callableStatement).getInt(1);
    }

    // --- query2ResultSetsAndGetOutParameters: empty path (L2741-2770) ---

    @Test
    public void testQuery2ResultSetsAndGetOutParameters_Empty() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple3<String, String, Jdbc.OutParamResult> result = callableQuery
                .query2ResultSetsAndGetOutParameters((rs, labels) -> "r1", (rs, labels) -> "r2");
        assertNotNull(result);
    }

    // A driver rejecting getMoreResults(KEEP_CURRENT_RESULT) (e.g. SQL Server): each result set must be extracted before
    // the deferred getMoreResults() closes it, and the trailing result must still be drained before OUT params are read.
    @Test
    public void testQuery2ResultSetsAndGetOutParameters_KeepCurrentResultRejected_ExtractsThenDrains() throws SQLException {
        final ResultSet rs1 = mock(ResultSet.class);
        final ResultSet rs2 = mock(ResultSet.class);
        final ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(md.getColumnCount()).thenReturn(0);
        when(rs1.getMetaData()).thenReturn(md);
        when(rs2.getMetaData()).thenReturn(md);

        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs1, rs2);
        when(callableStatement.getMoreResults(java.sql.Statement.KEEP_CURRENT_RESULT))
                .thenThrow(new java.sql.SQLFeatureNotSupportedException("KEEP_CURRENT_RESULT"));
        // rs1 -> rs2 (deferred advance), rs2 -> trailing rs3 (drain), then no more results.
        when(callableStatement.getMoreResults()).thenReturn(true, true, false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);

        callableQuery.registerOutParameter(1, Types.INTEGER);
        when(callableStatement.getInt(1)).thenReturn(55);

        final java.util.function.Supplier<Long> advanceCount = () -> Mockito.mockingDetails(callableStatement)
                .getInvocations()
                .stream()
                .filter(it -> it.getMethod().getName().equals("getMoreResults") && it.getArguments().length == 0)
                .count();

        final com.landawn.abacus.util.Tuple.Tuple3<Long, Long, Jdbc.OutParamResult> result = callableQuery.query2ResultSetsAndGetOutParameters(
                (Jdbc.BiResultExtractor<Long>) (rs, labels) -> advanceCount.get(), (Jdbc.BiResultExtractor<Long>) (rs, labels) -> advanceCount.get());

        assertEquals(0L, result._1, "rs1 must be extracted before the statement advances past it");
        assertEquals(1L, result._2, "rs2 must be extracted before the statement advances past it");
        assertEquals(Integer.valueOf(55), result._3.getOutParamValue(1));
        assertEquals(3L, advanceCount.get());

        final org.mockito.InOrder inOrder = Mockito.inOrder(callableStatement);
        inOrder.verify(callableStatement, Mockito.times(3)).getMoreResults();
        inOrder.verify(callableStatement).getInt(1);
    }

    // --- query3ResultSetsAndGetOutParameters with one result set (L2852-2853) ---

    @Test
    public void testQuery3ResultSetsAndGetOutParameters_WithOneResultSet() throws SQLException {
        ResultSet rs = resultSetWithZeroColumns();
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        when(callableStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);

        com.landawn.abacus.util.Tuple.Tuple4<String, String, String, Jdbc.OutParamResult> result = callableQuery
                .query3ResultSetsAndGetOutParameters((rs2, labels) -> "r1", (rs2, labels) -> "r2", (rs2, labels) -> "r3");

        assertNotNull(result);
        assertEquals("r1", result._1);
        assertEquals(null, result._2);
        assertEquals(null, result._3);
    }

    // --- query3ResultSetsAndGetOutParameters with three result sets (L2856-2857, L2860-2861) ---

    @Test
    public void testQuery3ResultSetsAndGetOutParameters_WithThreeResultSets() throws SQLException {
        ResultSet rs1 = resultSetWithZeroColumns();
        ResultSet rs2 = resultSetWithZeroColumns();
        ResultSet rs3 = resultSetWithZeroColumns();
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs1, rs2, rs3);
        when(callableStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true, true, false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);

        com.landawn.abacus.util.Tuple.Tuple4<String, String, String, Jdbc.OutParamResult> result = callableQuery
                .query3ResultSetsAndGetOutParameters((rs, labels) -> "r1", (rs, labels) -> "r2", (rs, labels) -> "r3");

        assertNotNull(result);
        assertEquals("r1", result._1);
        assertEquals("r2", result._2);
        assertEquals("r3", result._3);
    }

    // Same regression as the 2-RS variant, for the 3-RS variant.
    @Test
    public void testQuery3ResultSetsAndGetOutParameters_DrainsTrailingResults() throws SQLException {
        ResultSet rs1 = mock(ResultSet.class);
        ResultSet rs2 = mock(ResultSet.class);
        ResultSet rs3 = mock(ResultSet.class);
        ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(md.getColumnCount()).thenReturn(0);
        when(rs1.getMetaData()).thenReturn(md);
        when(rs2.getMetaData()).thenReturn(md);
        when(rs3.getMetaData()).thenReturn(md);

        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs1, rs2, rs3);
        when(callableStatement.getMoreResults(java.sql.Statement.KEEP_CURRENT_RESULT)).thenReturn(true, true, true);
        when(callableStatement.getMoreResults()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);

        callableQuery.registerOutParameter(1, Types.INTEGER);
        when(callableStatement.getInt(1)).thenReturn(77);

        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(callableStatement);
        com.landawn.abacus.util.Tuple.Tuple4<String, String, String, Jdbc.OutParamResult> result = callableQuery.query3ResultSetsAndGetOutParameters(
                (Jdbc.BiResultExtractor<String>) (rs, labels) -> "a", (Jdbc.BiResultExtractor<String>) (rs, labels) -> "b",
                (Jdbc.BiResultExtractor<String>) (rs, labels) -> "c");

        assertNotNull(result);
        assertEquals("a", result._1);
        assertEquals("b", result._2);
        assertEquals("c", result._3);
        assertEquals(Integer.valueOf(77), result._4.getOutParamValue(1));
        inOrder.verify(callableStatement, org.mockito.Mockito.atLeast(1)).getMoreResults();
        inOrder.verify(callableStatement).getInt(1);
    }

    // --- query3ResultSetsAndGetOutParameters: empty path (L2828-2863) ---

    @Test
    public void testQuery3ResultSetsAndGetOutParameters_Empty() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple4<String, String, String, Jdbc.OutParamResult> result = callableQuery
                .query3ResultSetsAndGetOutParameters((rs, labels) -> "r1", (rs, labels) -> "r2", (rs, labels) -> "r3");
        assertNotNull(result);
    }

    // --- queryAndGetOutParameters(BiResultExtractor): rs != null path (L2512) ---

    // --- listAndGetOutParameters(RowMapper): rs != null with row (L2976) ---

    @Test
    public void testListAndGetOutParameters_RowMapper_WithRow() throws SQLException {
        ResultSet rs = Mockito.mock(ResultSet.class);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        when(rs.getString(1)).thenReturn("Alice");
        // Real drivers return -1 once results are drained; without this stub the post-extraction
        // drainRemainingResultsForOutParams() loop hangs (Mockito's default int return is 0).
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<String>, Jdbc.OutParamResult> result = callableQuery.listAndGetOutParameters(r -> r.getString(1));
        assertNotNull(result);
        assertEquals(1, result._1.size());
        assertEquals("Alice", result._1.get(0));
    }

    // --- listAndGetOutParameters(RowFilter, RowMapper): rs != null with filtered row (L3030-3049) ---

    @Test
    public void testListAndGetOutParameters_RowFilter_RowMapper_WithRow() throws SQLException {
        ResultSet rs = Mockito.mock(ResultSet.class);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        when(rs.getString(1)).thenReturn("match");
        // Real drivers return -1 once results are drained; without this stub the post-extraction
        // drainRemainingResultsForOutParams() loop hangs (Mockito's default int return is 0).
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<String>, Jdbc.OutParamResult> result = callableQuery.listAndGetOutParameters(r -> true, r -> r.getString(1));
        assertNotNull(result);
        assertEquals(1, result._1.size());
        assertEquals("match", result._1.get(0));
    }

    // --- listAndGetOutParameters(BiRowMapper): rs != null with row (L3105-3108) ---

    @Test
    public void testListAndGetOutParameters_BiRowMapper_WithRow() throws SQLException {
        ResultSet rs = Mockito.mock(ResultSet.class);
        java.sql.ResultSetMetaData meta = Mockito.mock(java.sql.ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(0);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        // Real drivers return -1 once results are drained; without this stub the post-extraction
        // drainRemainingResultsForOutParams() loop hangs (Mockito's default int return is 0).
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<String>, Jdbc.OutParamResult> result = callableQuery.listAndGetOutParameters((r, labels) -> "row");
        assertNotNull(result);
        assertEquals(1, result._1.size());
        assertEquals("row", result._1.get(0));
    }

    // --- listAndGetOutParameters(BiRowFilter, BiRowMapper): rs != null with row (L3175-3196) ---

    @Test
    public void testListAndGetOutParameters_BiRowFilter_BiRowMapper_WithRow() throws SQLException {
        ResultSet rs = Mockito.mock(ResultSet.class);
        java.sql.ResultSetMetaData meta = Mockito.mock(java.sql.ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(0);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        // Real drivers return -1 once results are drained; without this stub the post-extraction
        // drainRemainingResultsForOutParams() loop hangs (Mockito's default int return is 0).
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<String>, Jdbc.OutParamResult> result = callableQuery.listAndGetOutParameters((r, labels) -> true,
                (r, labels) -> "birow");
        assertNotNull(result);
        assertEquals(1, result._1.size());
        assertEquals("birow", result._1.get(0));
    }

    @Test
    public void testListAndGetOutParameters_DrainsRemainingResultsBeforeReadingOutParams() throws SQLException {
        ResultSet firstRs = mock(ResultSet.class);
        ResultSetMetaData rsMd = mock(ResultSetMetaData.class);
        when(firstRs.getMetaData()).thenReturn(rsMd);
        when(rsMd.getColumnCount()).thenReturn(0);
        when(firstRs.next()).thenReturn(false);

        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(firstRs);
        when(callableStatement.getMoreResults()).thenReturn(true, false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);

        callableQuery.registerOutParameter(1, Types.INTEGER);
        when(callableStatement.getInt(1)).thenReturn(99);

        com.landawn.abacus.util.Tuple.Tuple2<List<String>, Jdbc.OutParamResult> result = callableQuery
                .listAndGetOutParameters((Jdbc.RowMapper<String>) rs -> "row");

        assertNotNull(result);
        assertEquals(0, result._1.size());
        // Fix guarantees drain happened — verify getMoreResults was called at least once after extraction.
        verify(callableStatement, org.mockito.Mockito.atLeast(1)).getMoreResults();
        assertEquals(Integer.valueOf(99), result._2.getOutParamValue(1));
    }

    // --- listAndGetOutParameters(Class) - delegation (L2914-2916) ---

    @Test
    public void testListAndGetOutParameters_ByClass_EmptyResultSet() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<String>, Jdbc.OutParamResult> result = callableQuery.listAndGetOutParameters(String.class);
        assertNotNull(result);
        assertEquals(0, result._1.size());
    }

    // Regression: listAndGetOutParameters(Class) built the bean row mapper before execution and outside any cleanup, so a bean
    // class with invalid property metadata threw and left the query open.
    @Test
    public void testListAndGetOutParameters_ByInvalidBeanClass_ClosesQuery() throws SQLException {
        callableQuery.registerOutParameter(1, Types.INTEGER);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> callableQuery.listAndGetOutParameters(AbstractQueryStreamTest.BlankPaddedColumnBean.class));

        assertTrue(failure.getMessage().contains("whitespace"));
        assertTrue(callableQuery.isClosed);
        verify(callableStatement, never()).execute();
        verify(callableStatement).close();
    }

    // Regression: listAllResultSetsAndGetOutParameters(Class) resolved the bean metadata only once a result set was processed, so a
    // bean class with invalid property metadata failed after the stored procedure had run (and auto-committed), and never when it
    // returned no result set. It must fail before execution, closing the query, as listAndGetOutParameters(Class) does.
    @Test
    public void testListAllResultSetsAndGetOutParameters_ByInvalidBeanClass_FailsBeforeExecutionAndClosesQuery() throws SQLException {
        callableQuery.registerOutParameter(1, Types.INTEGER);
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> callableQuery.listAllResultSetsAndGetOutParameters(AbstractQueryStreamTest.BlankPaddedColumnBean.class));

        assertTrue(failure.getMessage().contains("whitespace"));
        assertTrue(callableQuery.isClosed);
        verify(callableStatement, never()).execute();
        verify(callableStatement).close();
    }

    // --- listAndGetOutParameters(RowMapper) - empty result set path (L2974 false branch) ---

    @Test
    public void testListAndGetOutParameters_WithRowMapper_NullRs() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<String>, Jdbc.OutParamResult> result = callableQuery.listAndGetOutParameters(rs -> rs.getString(1));
        assertNotNull(result);
        assertEquals(0, result._1.size());
    }

    // listAndGetOutParameters(RowFilter, RowMapper) - empty result set (L3046 pc false branch)
    @Test
    public void testListAndGetOutParameters_RowFilter_RowMapper_NullRs() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<String>, Jdbc.OutParamResult> result = callableQuery.listAndGetOutParameters(r -> true, r -> r.getString(1));
        assertNotNull(result);
        assertEquals(0, result._1.size());
    }

    // listAndGetOutParameters(RowFilter, RowMapper) - filter returns false (L3048 pc false branch)
    @Test
    public void testListAndGetOutParameters_RowFilter_RowMapper_FilterRejects() throws SQLException {
        ResultSet rs = Mockito.mock(ResultSet.class);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        when(rs.getString(1)).thenReturn("shouldBeFiltered");
        // Real drivers return -1 once results are drained; without this stub the post-extraction
        // drainRemainingResultsForOutParams() loop hangs (Mockito's default int return is 0).
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<String>, Jdbc.OutParamResult> result = callableQuery.listAndGetOutParameters(r -> false, r -> r.getString(1));
        assertNotNull(result);
        assertEquals(0, result._1.size());
    }

    // listAndGetOutParameters(BiRowFilter, BiRowMapper) - empty result set (L3191 pc false branch)
    @Test
    public void testListAndGetOutParameters_BiRowFilter_BiRowMapper_NullRs() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<String>, Jdbc.OutParamResult> result = callableQuery.listAndGetOutParameters((r, labels) -> true,
                (r, labels) -> "row");
        assertNotNull(result);
        assertEquals(0, result._1.size());
    }

    // listAndGetOutParameters(BiRowFilter, BiRowMapper) - filter returns false (L3195 pc false branch)
    @Test
    public void testListAndGetOutParameters_BiRowFilter_BiRowMapper_FilterRejects() throws SQLException {
        ResultSet rs = Mockito.mock(ResultSet.class);
        java.sql.ResultSetMetaData meta = Mockito.mock(java.sql.ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(0);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        // Real drivers return -1 once results are drained; without this stub the post-extraction
        // drainRemainingResultsForOutParams() loop hangs (Mockito's default int return is 0).
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<String>, Jdbc.OutParamResult> result = callableQuery.listAndGetOutParameters((r, labels) -> false,
                (r, labels) -> "filtered");
        assertNotNull(result);
        assertEquals(0, result._1.size());
    }

    // --- listAllResultSetsAndGetOutParameters(Class) with result set (L3263-3264) ---

    @Test
    public void testListAllResultSetsAndGetOutParameters_ByClass_WithResultSet() throws SQLException {
        ResultSet rs = resultSetWithZeroColumns();
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        when(callableStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);

        com.landawn.abacus.util.Tuple.Tuple2<List<List<Object>>, Jdbc.OutParamResult> result = callableQuery.listAllResultSetsAndGetOutParameters(Object.class);

        assertNotNull(result);
        assertEquals(1, result._1.size());
        assertEquals(0, result._1.get(0).size());
    }

    // --- listAllResultSetsAndGetOutParameters(RowMapper) with result set (L3338-3339) ---

    @Test
    public void testListAllResultSetsAndGetOutParameters_RowMapper_WithResultSet() throws SQLException {
        ResultSet rs = Mockito.mock(ResultSet.class);
        when(rs.next()).thenReturn(false);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        when(callableStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);

        com.landawn.abacus.util.Tuple.Tuple2<List<List<String>>, Jdbc.OutParamResult> result = callableQuery
                .listAllResultSetsAndGetOutParameters(rs2 -> rs2.getString(1));

        assertNotNull(result);
        assertEquals(1, result._1.size());
        assertEquals(0, result._1.get(0).size());
    }

    // --- listAllResultSetsAndGetOutParameters(RowFilter, RowMapper) with result set (L3416-3417) ---

    @Test
    public void testListAllResultSetsAndGetOutParameters_RowFilter_RowMapper_WithResultSet() throws SQLException {
        ResultSet rs = Mockito.mock(ResultSet.class);
        when(rs.next()).thenReturn(false);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        when(callableStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);

        com.landawn.abacus.util.Tuple.Tuple2<List<List<String>>, Jdbc.OutParamResult> result = callableQuery.listAllResultSetsAndGetOutParameters(r -> true,
                rs2 -> rs2.getString(1));

        assertNotNull(result);
        assertEquals(1, result._1.size());
        assertEquals(0, result._1.get(0).size());
    }

    // --- listAllResultSetsAndGetOutParameters(BiRowMapper) with result set (L3498-3499) ---

    @Test
    public void testListAllResultSetsAndGetOutParameters_BiRowMapper_WithResultSet() throws SQLException {
        ResultSet rs = resultSetWithZeroColumns();
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        when(callableStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);

        com.landawn.abacus.util.Tuple.Tuple2<List<List<String>>, Jdbc.OutParamResult> result = callableQuery
                .listAllResultSetsAndGetOutParameters((rs2, labels) -> "row");

        assertNotNull(result);
        assertEquals(1, result._1.size());
        assertEquals(0, result._1.get(0).size());
    }

    // --- listAllResultSetsAndGetOutParameters(BiRowFilter, BiRowMapper) with result set (L3596-3597) ---

    @Test
    public void testListAllResultSetsAndGetOutParameters_BiRowFilter_BiRowMapper_WithResultSet() throws SQLException {
        ResultSet rs = resultSetWithZeroColumns();
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        when(callableStatement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);

        com.landawn.abacus.util.Tuple.Tuple2<List<List<String>>, Jdbc.OutParamResult> result = callableQuery
                .listAllResultSetsAndGetOutParameters((r, labels) -> true, (rs2, labels) -> "row");

        assertNotNull(result);
        assertEquals(1, result._1.size());
        assertEquals(0, result._1.get(0).size());
    }

    // --- listAllResultSetsAndGetOutParameters(Class): empty path (L3243-3266) ---

    @Test
    public void testListAllResultSetsAndGetOutParameters_ByClass_Empty() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<List<String>>, Jdbc.OutParamResult> result = callableQuery.listAllResultSetsAndGetOutParameters(String.class);
        assertNotNull(result);
        assertEquals(0, result._1.size());
    }

    @Test
    void listAllResultSetsAndGetOutParameters_byClass_mapsMultipleResultSetsWithDifferentColumnOrder() throws SQLException {
        final CallableStatement cs = mock(CallableStatement.class);
        final ResultSet rs1 = mockSimpleRowResultSet(false, 10, "One");
        final ResultSet rs2 = mockSimpleRowResultSet(true, 20, "Two");

        when(cs.execute()).thenReturn(true);
        when(cs.getResultSet()).thenReturn(rs1, rs2);
        when(cs.getMoreResults()).thenReturn(true, false);
        when(cs.getUpdateCount()).thenReturn(-1);
        when(cs.getInt("total")).thenReturn(2);

        final Tuple2<List<List<SimpleRow>>, OutParamResult> result = new CallableQuery(cs).registerOutParameter("total", Types.INTEGER)
                .listAllResultSetsAndGetOutParameters(SimpleRow.class);

        assertEquals(2, result._1.size());
        assertEquals(10, result._1.get(0).get(0).getId());
        assertEquals("One", result._1.get(0).get(0).getName());
        assertEquals(20, result._1.get(1).get(0).getId());
        assertEquals("Two", result._1.get(1).get(0).getName());
        assertEquals(Integer.valueOf(2), result._2.getOutParamValue("total"));
    }

    private static ResultSet mockSimpleRowResultSet(final boolean reverseColumns, final int id, final String name) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData md = mock(ResultSetMetaData.class);
        final AtomicBoolean closed = new AtomicBoolean();
        doAnswer(inv -> {
            closed.set(true);
            return null;
        }).when(rs).close();
        when(rs.isClosed()).thenAnswer(inv -> closed.get());
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(2);
        if (reverseColumns) {
            when(md.getColumnLabel(1)).thenReturn("name");
            when(md.getColumnLabel(2)).thenReturn("id");
            when(rs.getString(1)).thenReturn(name);
            when(rs.getInt(2)).thenReturn(id);
            when(rs.getObject(1)).thenReturn(name);
            when(rs.getObject(2)).thenReturn(id);
        } else {
            when(md.getColumnLabel(1)).thenReturn("id");
            when(md.getColumnLabel(2)).thenReturn("name");
            when(rs.getInt(1)).thenReturn(id);
            when(rs.getString(2)).thenReturn(name);
            when(rs.getObject(1)).thenReturn(id);
            when(rs.getObject(2)).thenReturn(name);
        }
        when(rs.next()).thenReturn(true, false);
        return rs;
    }

    public static class SimpleRow {
        private int id;
        private String name;

        public SimpleRow() {
        }

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    // --- listAllResultSetsAndGetOutParameters(RowMapper): empty path (L3318-3341) ---

    @Test
    public void testListAllResultSetsAndGetOutParameters_RowMapper_Empty() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<List<String>>, Jdbc.OutParamResult> result = callableQuery
                .listAllResultSetsAndGetOutParameters(rs -> rs.getString(1));
        assertNotNull(result);
        assertEquals(0, result._1.size());
    }

    // --- listAllResultSetsAndGetOutParameters(RowFilter, RowMapper): empty path (L3395-3419) ---

    @Test
    public void testListAllResultSetsAndGetOutParameters_RowFilter_RowMapper_Empty() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<List<String>>, Jdbc.OutParamResult> result = callableQuery.listAllResultSetsAndGetOutParameters(r -> true,
                rs -> rs.getString(1));
        assertNotNull(result);
        assertEquals(0, result._1.size());
    }

    // --- listAllResultSetsAndGetOutParameters(BiRowMapper): empty path (L3478-3501) ---

    @Test
    public void testListAllResultSetsAndGetOutParameters_BiRowMapper_Empty() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<List<String>>, Jdbc.OutParamResult> result = callableQuery
                .listAllResultSetsAndGetOutParameters((rs, labels) -> rs.getString(1));
        assertNotNull(result);
        assertEquals(0, result._1.size());
    }

    // --- listAllResultSetsAndGetOutParameters(BiRowFilter, BiRowMapper): empty path (L3575-3599) ---

    @Test
    public void testListAllResultSetsAndGetOutParameters_BiRowFilter_BiRowMapper_Empty() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        com.landawn.abacus.util.Tuple.Tuple2<List<List<String>>, Jdbc.OutParamResult> result = callableQuery
                .listAllResultSetsAndGetOutParameters((r, labels) -> true, (rs, labels) -> rs.getString(1));
        assertNotNull(result);
        assertEquals(0, result._1.size());
    }

    @Test
    public void testQueryAllResultSetsDrainsAfterExtractorFailureWhenStatementIsReusable() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final SQLException extractorFailure = new SQLException("extractor failed");
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        when(callableStatement.getMoreResults()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        callableQuery.closeAfterExecution(false);

        final SQLException thrown = assertThrows(SQLException.class, () -> callableQuery.queryAllResultSetsAndGetOutParameters(resultSet -> {
            throw extractorFailure;
        }));

        assertSame(extractorFailure, thrown);
        verify(callableStatement).getMoreResults();
        verify(callableStatement, never()).close();
    }

    @Test
    public void testQueryAllResultSetsPreservesCheckedSqlExceptionContract() throws SQLException {
        final SQLException failure = new SQLException("advance failed");
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenThrow(failure);

        final SQLException thrown = assertThrows(SQLException.class, () -> callableQuery.queryAllResultSetsAndGetOutParameters());

        assertSame(failure, thrown);
    }

    @Test
    public void testQueryForInt_ReturnsEmptyWhenProcedureHasNoResultSet() throws SQLException {
        when(callableStatement.execute()).thenReturn(false);
        when(callableStatement.getUpdateCount()).thenReturn(-1);

        assertFalse(callableQuery.queryForInt().isPresent());
    }

    @Test
    void testListAndGetOutParameters_ReusableQueryNoOutParams_ReturnsEmptyWhenNoResultSet() throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        when(stmt.execute()).thenReturn(false);
        when(stmt.getUpdateCount()).thenReturn(-1);

        try (CallableQuery query = new CallableQuery(stmt).closeAfterExecution(false)) {
            final Tuple2<List<String>, Jdbc.OutParamResult> r1 = query.listAndGetOutParameters(String.class);
            assertTrue(r1._1.isEmpty());

            final Tuple2<List<List<String>>, Jdbc.OutParamResult> r2 = query.listAllResultSetsAndGetOutParameters(String.class);
            assertTrue(r2._1.isEmpty());

            final Tuple2<List<List<String>>, Jdbc.OutParamResult> r3 = query.listAllResultSetsAndGetOutParameters(rs -> rs.getString(1));
            assertTrue(r3._1.isEmpty());

            final Tuple2<List<List<String>>, Jdbc.OutParamResult> r4 = query.listAllResultSetsAndGetOutParameters(rs -> true, rs -> rs.getString(1));
            assertTrue(r4._1.isEmpty());

            final Tuple2<List<List<String>>, Jdbc.OutParamResult> r5 = query.listAllResultSetsAndGetOutParameters((rs, labels) -> rs.getString(1));
            assertTrue(r5._1.isEmpty());

            final Tuple2<List<List<String>>, Jdbc.OutParamResult> r6 = query.listAllResultSetsAndGetOutParameters((rs, labels) -> true,
                    (rs, labels) -> rs.getString(1));
            assertTrue(r6._1.isEmpty());
        }
    }

    @Test
    void drainRemainingResultsForOutParams_nonStreamingIteratorCloseFailure_isUnwrapped() throws Exception {
        final SQLException failure = new SQLException("close failed");
        final com.landawn.abacus.util.stream.ObjIteratorEx<ResultSet> iter = new com.landawn.abacus.util.stream.ObjIteratorEx<>() {
            @Override
            public boolean hasNext() {
                return false;
            }

            @Override
            public ResultSet next() {
                throw new java.util.NoSuchElementException();
            }

            @Override
            public void closeResource() {
                throw new com.landawn.abacus.exception.UncheckedSQLException(failure);
            }
        };
        final java.lang.reflect.Method drain = CallableQuery.class.getDeclaredMethod("drainRemainingResultsForOutParams",
                com.landawn.abacus.util.stream.ObjIteratorEx.class);
        drain.setAccessible(true);

        final java.lang.reflect.InvocationTargetException thrown = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> drain.invoke(callableQuery, iter));
        assertSame(failure, thrown.getCause());
        verify(callableStatement, never()).getMoreResults();
    }

    @ParameterizedTest
    @CsvSource({ "2, 2, false", "3, 2, false", "3, 3, false", "3, 3, true" })
    void aLaterOwnedResultIsReleasedIfQueryClosePreventsDelivery(final int resultCount, final int ownedPosition, final boolean includeOutputs)
            throws SQLException {
        final Blob owned = mock(Blob.class);
        final Blob loan = mock(Blob.class);
        final ResultSet[] results = procedureWithOwnedBlob(resultCount, owned, ownedPosition, loan);
        final Jdbc.BiResultExtractor<List<Blob>> ownedRows = Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.GET_BLOB).toBiResultExtractor();
        final Jdbc.BiResultExtractor<Blob> borrowed = (rows, labels) -> rows.next() ? rows.getBlob(1) : null;
        final IllegalStateException closeFailure = new IllegalStateException("close handler failed");
        final CallableQuery query = new CallableQuery(callableStatement);
        query.onClose(() -> {
            throw closeFailure;
        });

        assertSame(closeFailure, assertThrows(IllegalStateException.class, () -> {
            if (resultCount == 2) {
                query.query2ResultSets(borrowed, ownedRows);
            } else if (includeOutputs) {
                query.query3ResultSetsAndGetOutParameters(borrowed, borrowed, ownedRows);
            } else if (ownedPosition == 2) {
                query.query3ResultSets(borrowed, ownedRows, borrowed);
            } else {
                query.query3ResultSets(borrowed, borrowed, ownedRows);
            }
        }));
        verify(owned).free();
        verify(loan, never()).free();
        for (final ResultSet result : results) {
            verify(result).close();
        }
    }

    // ============================================================================
    // Lazy column labels for BiRowMapper / BiRowFilter reads
    // ============================================================================

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2, 3, 4, 5 })
    void allResultsSkipMetadataOnlyForEmptyCursors(final int mode) throws SQLException {
        final ResultSet empty = lazyFirstResultSet(false);
        when(empty.getMetaData()).thenThrow(new SQLException("No metadata for an empty cursor"));
        final ResultSet populated = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(populated.next()).thenReturn(true, true, false);
        when(populated.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("name");
        when(populated.getString(1)).thenReturn("a", "b");
        when(callableStatement.getResultSet()).thenReturn(empty, populated);
        // Without driver metadata, iteration may use getMoreResults(KEEP_CURRENT_RESULT).
        final DatabaseMetaData driver = Mockito.mock(DatabaseMetaData.class);
        when(driver.supportsMultipleOpenResults()).thenReturn(false);
        when(callableStatement.getConnection().getMetaData()).thenReturn(driver);
        when(callableStatement.getMoreResults()).thenReturn(true, false);
        final Jdbc.BiRowMapper<String> mapper = (rs, labels) -> rs.getString(1);
        final Jdbc.BiRowFilter filter = (rs, labels) -> labels.equals(List.of("name"));

        final List<List<String>> rows = switch (mode) {
            case 0 -> callableQuery.listAllResultSets(String.class);
            case 1 -> callableQuery.listAllResultSets(mapper);
            case 2 -> callableQuery.listAllResultSets(filter, mapper);
            case 3 -> callableQuery.listAllResultSetsAndGetOutParameters(String.class)._1;
            case 4 -> callableQuery.listAllResultSetsAndGetOutParameters(mapper)._1;
            default -> callableQuery.listAllResultSetsAndGetOutParameters(filter, mapper)._1;
        };

        assertEquals(List.of(List.of(), List.of("a", "b")), rows);
        verify(empty, never()).getMetaData();
        verify(populated).getMetaData();
        if (mode >= 3) {
            verify(callableStatement).getInt(1);
        }
    }

    @Test
    void listLimitCountsAcceptedRowsAndStopsAtTheLimit() throws SQLException {
        final ResultSet rs = lazyFirstResultSet(true, true, true, false);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("name");
        when(rs.getString(1)).thenReturn("a", "b");

        assertEquals(List.of("b"), callableQuery.list((row, labels) -> "b".equals(row.getString(1)), (row, labels) -> row.getString(1), 1));
        verify(rs, times(2)).next();
        verify(rs).getMetaData();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void emptyFirstResultSetIsNotAskedForItsMetadata(final boolean withFilter) throws SQLException {
        final ResultSet rs = lazyFirstResultSet(false);
        when(rs.getMetaData()).thenThrow(new SQLException("metadata is not available"));
        final List<List<String>> labelsSeen = new ArrayList<>();

        final Tuple2<List<String>, Jdbc.OutParamResult> result = listWithLazyLabels(withFilter, labelsSeen);

        assertEquals(List.of(), result._1);
        assertEquals(Integer.valueOf(42), result._2.getOutParamValue(1));
        assertTrue(labelsSeen.isEmpty());
        verify(rs, never()).getMetaData();
        assertTrue(callableQuery.isClosed);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void labelsAreReadOnceWithTheFirstRow(final boolean withFilter) throws SQLException {
        final ResultSet rs = lazyFirstResultSet(true, true, true, false);
        final ResultSetMetaData metaData = Mockito.mock(ResultSetMetaData.class);
        when(metaData.getColumnCount()).thenReturn(1);
        when(metaData.getColumnLabel(1)).thenReturn("name");
        when(rs.getMetaData()).thenReturn(metaData);
        when(rs.getString(1)).thenReturn("a", "b", "c");
        final List<List<String>> labelsSeen = new ArrayList<>();

        final Tuple2<List<String>, Jdbc.OutParamResult> result = listWithLazyLabels(withFilter, labelsSeen);

        assertEquals(List.of("a", "b", "c"), result._1);
        assertEquals(Integer.valueOf(42), result._2.getOutParamValue(1));
        assertEquals(withFilter ? 6 : 3, labelsSeen.size());
        for (final List<String> labels : labelsSeen) {
            assertEquals(List.of("name"), labels);
            assertSame(labelsSeen.get(0), labels);
        }
        verify(rs, times(1)).getMetaData();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failingLabelReadOfANonEmptyResultSetFailsTheCall(final boolean withFilter) throws SQLException {
        final ResultSet rs = lazyFirstResultSet(true, false);
        final SQLException metadataFailure = new SQLException("metadata is not available");
        when(rs.getMetaData()).thenThrow(metadataFailure);
        final List<List<String>> labelsSeen = new ArrayList<>();

        assertSame(metadataFailure, assertThrows(SQLException.class, () -> listWithLazyLabels(withFilter, labelsSeen)));

        assertTrue(labelsSeen.isEmpty());
        assertTrue(callableQuery.isClosed);
        verify(callableStatement).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void reusableQueryStaysOpenAfterAnEmptyResult(final boolean withFilter) throws SQLException {
        final ResultSet rs = lazyFirstResultSet(false);
        callableQuery.closeAfterExecution(false);

        assertEquals(List.of(), listWithLazyLabels(withFilter, new ArrayList<>())._1);
        assertEquals(List.of(), listWithLazyLabels(withFilter, new ArrayList<>())._1);

        verify(rs, never()).getMetaData();
        assertFalse(callableQuery.isClosed);
        callableQuery.close();
    }

    // ============================================================================
    // ColumnOne.get(Class) handle ownership in OUT-parameter list methods
    // ============================================================================

    @ParameterizedTest
    @ValueSource(strings = { "list", "listFiltered", "all", "allFiltered" })
    void failedOutGetterReleasesABlobReadByColumnOneGetBlobClass(final String mode) throws SQLException {
        final Blob blob = mock(Blob.class);
        final ResultSet rows = singleColumnResult();
        when(rows.getBlob(1)).thenReturn(blob);
        stubResults(rows);
        final SQLException failure = new SQLException("output");
        callableQuery.registerOutParameter(1, Types.INTEGER);
        when(callableStatement.getInt(1)).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> invokeColumnOneOutList(mode, Jdbc.Columns.ColumnOne.get(Blob.class))));
        verify(blob).free();
        verify(rows).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "list", "listFiltered", "all", "allFiltered" })
    void failedOutGetterReleasesAClobReadByColumnOneGetClobClass(final String mode) throws SQLException {
        final Clob clob = mock(Clob.class);
        final ResultSet rows = singleColumnResult();
        when(rows.getClob(1)).thenReturn(clob);
        stubResults(rows);
        final SQLException failure = new SQLException("output");
        callableQuery.registerOutParameter(1, Types.INTEGER);
        when(callableStatement.getInt(1)).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> invokeColumnOneOutList(mode, Jdbc.Columns.ColumnOne.get(Clob.class))));
        verify(clob).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "list", "listFiltered", "all", "allFiltered" })
    void successfulCallDeliversTheBlobUnfreed(final String mode) throws SQLException {
        final Blob blob = mock(Blob.class);
        final ResultSet rows = singleColumnResult();
        when(rows.getBlob(1)).thenReturn(blob);
        stubResults(rows);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        when(callableStatement.getInt(1)).thenReturn(7);

        final Tuple2<?, Jdbc.OutParamResult> result = invokeColumnOneOutList(mode, Jdbc.Columns.ColumnOne.get(Blob.class));

        final Object rowsOrResultSets = result._1;
        final List<?> delivered = mode.startsWith("all") ? (List<?>) ((List<?>) rowsOrResultSets).get(0) : (List<?>) rowsOrResultSets;
        assertEquals(List.of(blob), delivered);
        assertEquals(Integer.valueOf(7), result._2.getOutParamValue(1));
        verify(blob, never()).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void anOutParameterCannotFreeAnArrayBorrowedByARow(final boolean allResults) throws SQLException {
        final java.sql.Array external = mock(java.sql.Array.class);
        final java.sql.Array owned = mock(java.sql.Array.class);
        final Blob blob = mock(Blob.class);
        final ResultSet rows = singleColumnResult();
        when(rows.getMetaData().getColumnCount()).thenReturn(2);
        when(rows.getBlob(2)).thenReturn(blob);
        stubResults(rows);
        callableQuery.registerOutParameter(1, Types.ARRAY).registerOutParameter(2, Types.ARRAY).registerOutParameter(3, Types.INTEGER);
        when(callableStatement.getArray(1)).thenReturn(external);
        when(callableStatement.getArray(2)).thenReturn(owned);
        final SQLException failure = new SQLException("last output");
        when(callableStatement.getInt(3)).thenThrow(failure);

        final Jdbc.RowMapper<Object[]> mapper = Jdbc.RowMapper.builder().get(1, (rs, i) -> external).get(2, Jdbc.ColumnGetter.GET_BLOB).toArray();
        if (allResults) {
            assertSame(failure, assertThrows(SQLException.class, () -> callableQuery.listAllResultSetsAndGetOutParameters(mapper)));
        } else {
            assertSame(failure, assertThrows(SQLException.class, () -> callableQuery.listAndGetOutParameters(mapper)));
        }
        verify(external, never()).free();
        verify(owned).free();
        verify(blob).free();
    }

    // ============================================================================
    // First ResultSet close propagation in OUT-parameter reads
    // ============================================================================

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void firstColumnOwnershipSurvivesAFailedOutRead(final boolean all) throws SQLException {
        for (final boolean owned : new boolean[] { true, false }) {
            final ResultSet rs = mock(ResultSet.class);
            final Blob handle = mock(Blob.class);
            when(rs.next()).thenReturn(true, false);
            when(rs.getBlob(1)).thenReturn(handle);
            final CallableStatement stmt = bufferedStatement(rs);
            final SQLException failure = new SQLException("out");
            when(stmt.getObject(1)).thenThrow(failure);
            final Jdbc.RowMapper<Blob> mapper = owned ? Jdbc.Columns.ColumnOne.get(Blob.class) : Jdbc.Columns.ColumnOne.get(Type.of(Blob.class));
            try (CallableQuery query = new CallableQuery(stmt).registerOutParameter(1, Types.JAVA_OBJECT)) {
                assertSame(failure, assertThrows(SQLException.class, () -> {
                    if (all) {
                        query.listAllResultSetsAndGetOutParameters(mapper);
                    } else {
                        query.listAndGetOutParameters(mapper);
                    }
                }));
                verify(handle, owned ? times(1) : never()).free();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "queryExtractor", "queryBiExtractor", "queryDataset", "listRowMapper" })
    void closeFailureOfTheFirstResultSetPropagates(final String operation) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(0);
        final SQLException closeFailure = new SQLException("close");
        doThrow(closeFailure).when(rs).close();
        final CallableStatement cstmt = bufferedStatement(rs);
        final CallableQuery query = new CallableQuery(cstmt);

        final SQLException thrown = assertThrows(SQLException.class, () -> {
            switch (operation) {
                case "queryExtractor" -> query.queryAndGetOutParameters(r -> "extracted");
                case "queryBiExtractor" -> query.queryAndGetOutParameters((r, labels) -> "extracted");
                case "queryDataset" -> query.queryAndGetOutParameters();
                default -> query.listAndGetOutParameters(r -> "row");
            }
        });

        assertSame(closeFailure, thrown);
        verify(rs).close();
        verify(cstmt).close();
        assertTrue(query.isClosed);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void reusableQueryStillDrainsAfterTheCloseFailure(final boolean dataset) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(0);
        final SQLException closeFailure = new SQLException("close");
        doThrow(closeFailure).when(rs).close();
        final CallableStatement cstmt = bufferedStatement(rs);

        try (CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(false)) {
            final Jdbc.ResultExtractor<?> extractor = dataset ? Jdbc.ResultExtractor.TO_DATASET : r -> "extracted";
            final SQLException thrown = assertThrows(SQLException.class, () -> query.queryAndGetOutParameters(extractor));

            assertSame(closeFailure, thrown);
            // The statement stays open for reuse, so its remaining results are discarded.
            verify(cstmt).getMoreResults();
            verify(cstmt, never()).close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void ownedResultIsReleasedWhenTheCloseFails(final boolean reusable) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final Blob blob = mock(Blob.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("DATA");
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(blob);
        when(rs.getBlob(1)).thenReturn(blob);
        final SQLException closeFailure = new SQLException("close");
        doThrow(closeFailure).when(rs).close();
        final CallableStatement cstmt = bufferedStatement(rs);

        try (CallableQuery query = new CallableQuery(cstmt).closeAfterExecution(!reusable)) {
            final SQLException thrown = assertThrows(SQLException.class,
                    () -> query.queryAndGetOutParameters(Jdbc.ResultExtractor.toList(Jdbc.Columns.ColumnOne.GET_BLOB)));

            assertSame(closeFailure, thrown);
            // The list never reaches the caller, so the query frees the handle it read.
            verify(blob).free();
        }
    }

    // ============================================================================
    // Missing initial ResultSet claim handling
    // ============================================================================

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void allResultsIncludeTheFirstRealResult(final boolean lazy) throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final CallableQuery query = procedureWithMissingFirstResult(statement, rows);
        if (lazy) {
            try (var stream = query.streamAllResultSets(CallableQueryResultTest::readId)) {
                verify(statement, never()).execute();
                assertEquals(List.of(42), stream.toList());
            }
        } else {
            assertEquals(List.of(42), query.queryAllResultSets(CallableQueryResultTest::readId));
        }
        verify(rows).close();
        verify(statement).close();
    }

    @Test
    void missingResultsDoNotOccupyTuplePositions() throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final Jdbc.BiResultExtractor<Integer> reader = (rs, labels) -> readId(rs);
        assertEquals(Tuple.of(42, null), procedureWithMissingFirstResult(statement, rows).query2ResultSets(reader, reader));
        verify(rows).close();
        verify(statement).close();
    }

    @Test
    void actualEndOfResultsIsNeverAdvanced() throws SQLException {
        final CallableStatement statement = mock(CallableStatement.class);
        when(statement.execute()).thenReturn(false);
        when(statement.getUpdateCount()).thenReturn(-1);
        assertEquals(List.of(), new CallableQuery(statement).queryAllResultSets(CallableQueryResultTest::readId));
        verify(statement, never()).getMoreResults();
        verify(statement, never()).getMoreResults(anyInt());
        verify(statement).close();
    }

    // resultSetForAllMethods helper
    private ResultSet resultSetWithZeroColumns() throws SQLException {
        ResultSet rs = Mockito.mock(ResultSet.class);
        java.sql.ResultSetMetaData meta = Mockito.mock(java.sql.ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(0);
        when(rs.next()).thenReturn(false);
        return rs;
    }

    private ResultSet[] procedureWithOwnedBlob(final int count, final Blob owned, final int ownedPosition, final Blob loan) throws SQLException {
        final ResultSet[] results = new ResultSet[count];
        for (int i = 0; i < count; i++) {
            final ResultSet result = results[i] = mock(ResultSet.class);
            final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
            when(result.getMetaData()).thenReturn(metadata);
            when(metadata.getColumnCount()).thenReturn(1);
            when(metadata.getColumnLabel(1)).thenReturn("payload");
            when(result.next()).thenReturn(true, false);
            when(result.getBlob(1)).thenReturn(i + 1 == ownedPosition ? owned : loan);
        }
        final int[] next = { 0 };
        final Answer<Boolean> advance = invocation -> ++next[0] < count;
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenAnswer(invocation -> results[next[0]]);
        when(callableStatement.getMoreResults()).thenAnswer(advance);
        when(callableStatement.getMoreResults(anyInt())).thenAnswer(advance);
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        return results;
    }

    private ResultSet lazyFirstResultSet(final boolean... nextResults) throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        Boolean[] rest = new Boolean[nextResults.length - 1];
        for (int i = 1; i < nextResults.length; i++) {
            rest[i - 1] = nextResults[i];
        }
        when(rs.next()).thenReturn(nextResults[0], rest);
        when(callableStatement.execute()).thenReturn(true);
        when(callableStatement.getResultSet()).thenReturn(rs);
        // Real drivers return -1 once the results are drained (Mockito's default 0 would never end the drain).
        when(callableStatement.getUpdateCount()).thenReturn(-1);
        when(callableStatement.getInt(1)).thenReturn(42);
        callableQuery.registerOutParameter(1, Types.INTEGER);
        return rs;
    }

    private Tuple2<List<String>, Jdbc.OutParamResult> listWithLazyLabels(final boolean withFilter, final List<List<String>> labelsSeen) throws SQLException {
        final Jdbc.BiRowMapper<String> mapper = (rs, labels) -> {
            labelsSeen.add(labels);
            return rs.getString(1);
        };

        return withFilter ? callableQuery.listAndGetOutParameters((rs, labels) -> {
            labelsSeen.add(labels);
            return true;
        }, mapper) : callableQuery.listAndGetOutParameters(mapper);
    }

    private Tuple2<?, Jdbc.OutParamResult> invokeColumnOneOutList(final String mode, final Jdbc.RowMapper<Object> mapper) throws SQLException {
        return switch (mode) {
            case "list" -> callableQuery.listAndGetOutParameters(mapper);
            case "listFiltered" -> callableQuery.listAndGetOutParameters(Jdbc.RowFilter.ALWAYS_TRUE, mapper);
            case "all" -> callableQuery.listAllResultSetsAndGetOutParameters(mapper);
            case "allFiltered" -> callableQuery.listAllResultSetsAndGetOutParameters(Jdbc.RowFilter.ALWAYS_TRUE, mapper);
            default -> throw new AssertionError(mode);
        };
    }

    private static ResultSet singleColumnResult() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("item");
        when(rs.next()).thenReturn(true, false);
        return rs;
    }

    private static CallableStatement bufferedStatement(final ResultSet rs) throws SQLException {
        final CallableStatement cstmt = mock(CallableStatement.class);
        when(cstmt.execute()).thenReturn(true);
        when(cstmt.getResultSet()).thenReturn(rs);
        when(cstmt.getMoreResults()).thenReturn(false);
        when(cstmt.getUpdateCount()).thenReturn(-1);
        return cstmt;
    }

    private static CallableQuery procedureWithMissingFirstResult(final CallableStatement statement, final ResultSet rows) throws SQLException {
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("id");
        when(rows.getMetaData()).thenReturn(metadata);
        when(rows.next()).thenReturn(true, false);
        when(rows.getInt(1)).thenReturn(42);

        // Some drivers report a result set, return null, then supply the first real result on advancement.
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(null, rows);
        when(statement.getUpdateCount()).thenReturn(-1);
        when(statement.getMoreResults()).thenReturn(true, false);
        return new CallableQuery(statement);
    }

    private static int readId(final ResultSet rs) throws SQLException {
        return rs.next() ? rs.getInt(1) : -1;
    }
}
