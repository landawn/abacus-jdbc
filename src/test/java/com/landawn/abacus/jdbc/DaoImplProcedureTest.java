package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.sql.Array;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.DaoImplQueryContractIntegrationTest.ReviewRow;
import com.landawn.abacus.jdbc.DaoImplQueryContractIntegrationTest.ScoreRecord;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.OutParameter;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.annotation.SqlScript;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.DaoBase;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.type.AbstractType;
import com.landawn.abacus.type.TypeFactory;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.RowDataset;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.Tuple.Tuple4;
import com.landawn.abacus.util.stream.Stream;
import com.landawn.abacus.util.u;

public class DaoImplProcedureTest extends JdbcUtilTestSupport {

    private ProcedureDao dao;

    @BeforeEach
    void createProcedureDao() throws SQLException {
        when(mockCallableStatement.getConnection()).thenReturn(mockConnection);
        when(mockCallableStatement.getUpdateCount()).thenReturn(-1);
        when(mockCallableStatement.getInt(1)).thenReturn(11);
        when(mockCallableStatement.getString(2)).thenReturn("done");
        when(mockCallableStatement.getInt("count")).thenReturn(11);
        when(mockCallableStatement.getString("message")).thenReturn("done");
        dao = JdbcUtil.createDao(ProcedureDao.class, mockDataSource);
        clearInvocations(mockConnection, mockCallableStatement);
    }

    @Test
    void scalarProcedureOutputsRemainCacheable() throws SQLException {
        try (var scope = JdbcUtil.openDaoCacheScope()) {
            assertEquals(11, (Integer) dao.getScalarOutput().getOutParamValue(1));
            assertEquals(11, (Integer) dao.getScalarOutput().getOutParamValue(1));
        }
        verify(mockCallableStatement).execute();
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void cachedOutputsPreserveTypesAndIsolateMutableValues(final boolean json, final boolean tuple) throws SQLException {
        final Timestamp time = Timestamp.valueOf("2026-01-23 01:02:03.456789123");
        final byte[] bytes = { 1, 2 };
        when(mockCallableStatement.getObject(1)).thenReturn(bytes);
        when(mockCallableStatement.getTimestamp(2)).thenReturn(time);
        if (tuple) {
            stubSingleStringResultSet();
        }
        final OutputCacheDao cached = JdbcUtil.createDao(OutputCacheDao.class, mockDataSource);
        final Jdbc.OutParamResult first = cachedOutputs(cached, json, tuple);
        first.<byte[]> getOutParamValue(1)[0] = 42;
        first.<Timestamp> getOutParamValue(2).setNanos(0);
        for (int i = 0; i < 2; i++) {
            final Jdbc.OutParamResult next = cachedOutputs(cached, json, tuple);
            assertEquals(first.getOutParams(), next.getOutParams());
            assertArrayEquals(new byte[] { 1, 2 }, next.<byte[]> getOutParamValue(1));
            assertEquals(456789123, next.<Timestamp> getOutParamValue(2).getNanos());
            next.<byte[]> getOutParamValue(1)[0] = 43;
            next.<Timestamp> getOutParamValue(2).setNanos(1);
        }
        verify(mockCallableStatement).execute();
    }

    private static Jdbc.OutParamResult cachedOutputs(final OutputCacheDao cached, final boolean json, final boolean tuple) throws SQLException {
        final Object result = json ? cached.getJson(tuple) : cached.getKryo(tuple);
        if (tuple) {
            final Tuple2<?, ?> pair = assertInstanceOf(Tuple2.class, result);
            assertEquals(1, assertInstanceOf(Dataset.class, pair._1).size());
            return assertInstanceOf(Jdbc.OutParamResult.class, pair._2);
        }
        return assertInstanceOf(Jdbc.OutParamResult.class, result);
    }

    @ParameterizedTest
    @ValueSource(strings = { "list", "lists", "datasets", "none" })
    void jsonCachePreservesRowsPairedWithProcedureOutputs(final String shape) throws SQLException {
        if (!"none".equals(shape)) {
            stubSingleStringResultSet();
        }
        final OutputCacheDao cached = JdbcUtil.createDao(OutputCacheDao.class, mockDataSource);
        for (int i = 0; i < 2; i++) {
            final Tuple2<?, Jdbc.OutParamResult> result = cached.getJsonRows(shape);
            assertEquals(11, (Integer) result._2.getOutParamValue(1));
            switch (shape) {
                case "list" -> assertEquals(List.of("one"), result._1);
                case "lists" -> assertEquals(List.of(List.of("one")), result._1);
                case "datasets" -> {
                    final List<?> datasets = assertInstanceOf(List.class, result._1);
                    final Dataset dataset = assertInstanceOf(Dataset.class, datasets.getFirst());
                    assertEquals(List.of("one"), dataset.getColumn(0));
                }
                case "none" -> assertNull(result._1);
                default -> throw new AssertionError(shape);
            }
        }
        verify(mockCallableStatement).execute();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void jsonCacheKeepsTheDeclaredTypeOfRowsPairedWithOutputs(final boolean multiple) throws SQLException {
        stubSingleStringResultSet();
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.BIGINT);
        when(mockResultSet.getObject(1)).thenReturn(42L);
        when(mockResultSet.getLong(1)).thenReturn(42L);
        final OutputCacheDao cached = JdbcUtil.createDao(OutputCacheDao.class, mockDataSource);

        // Small BIGINT values fit in an Integer, but a cache hit must still return a Long.
        for (int i = 0; i < 3; i++) {
            final List<Long> rows = multiple ? cached.getResultSets()._1.getFirst() : cached.getRows()._1;
            assertEquals(List.of(42L), rows);
            rows.clear();
        }
        verify(mockCallableStatement).execute();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void cacheCopiesOptionalProcedureOutputs(final boolean json) throws SQLException {
        when(mockCallableStatement.getObject(1)).thenReturn(new byte[] { 1, 2 });
        final OutputCacheDao cached = JdbcUtil.createDao(OutputCacheDao.class, mockDataSource);
        for (int i = 0; i < 3; i++) {
            final Jdbc.OutParamResult result = (json ? cached.getOptionalOutputs() : cached.getKryoOptionalOutputs()).orElseThrow();
            assertArrayEquals(new byte[] { 1, 2 }, result.<byte[]> getOutParamValue(1));
            result.<byte[]> getOutParamValue(1)[0] = 0;
        }
        verify(mockCallableStatement).execute();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void procedureHandlesAreTransferredToTheCallerAndNeverCached(final boolean tuple) throws SQLException {
        final Array array = mock(Array.class);
        final SQLXML xml = mock(SQLXML.class);
        final SQLXML next = mock(SQLXML.class);
        // Return just one handle per call to check that either type alone prevents caching.
        when(mockCallableStatement.getArray(2)).thenReturn(array).thenReturn(null);
        when(mockCallableStatement.getSQLXML(3)).thenReturn(null, xml, next);

        try (var scope = JdbcUtil.openDaoCacheScope()) {
            assertSame(array, handles(tuple, false).getOutParamValue(2));
            verify(array, never()).free();
            array.free();
            assertSame(xml, handles(tuple, false).getOutParamValue(3));
            verify(xml, never()).free();
            xml.free();
            assertSame(next, handles(tuple, false).getOutParamValue(3));
        }
        verify(mockCallableStatement, times(3)).execute();
        verify(array).free();
        verify(xml).free();
        verify(next, never()).free();
        next.free();
    }

    @Test
    void procedureReferenceOutputsAreNeverCached() throws SQLException {
        final java.sql.Ref first = mock(java.sql.Ref.class);
        final java.sql.Ref second = mock(java.sql.Ref.class);
        when(mockCallableStatement.getRef(1)).thenReturn(first, second);
        try (var scope = JdbcUtil.openDaoCacheScope()) {
            assertSame(first, dao.getReference().getOutParamValue(1));
            assertSame(second, dao.getReference().getOutParamValue(1));
        }
        verify(mockCallableStatement, times(2)).execute();
    }

    @ParameterizedTest
    @ValueSource(ints = { 2, 3 })
    void handlesInTheLastTupleComponentAreNeitherCachedNorLost(final int count) throws SQLException {
        final OutputCacheDao cached = JdbcUtil.createDao(OutputCacheDao.class, mockDataSource);
        final Array first = mock(Array.class);
        final Array second = mock(Array.class);
        final Array rejected = mock(Array.class);
        when(mockCallableStatement.getArray(1)).thenReturn(first, second, rejected);

        for (final Array expected : List.of(first, second)) {
            final Object result = cached.getSeveralHandles(false, count);
            final Object outputs = count == 2 ? assertInstanceOf(Tuple3.class, result)._3 : assertInstanceOf(Tuple4.class, result)._4;
            assertSame(expected, assertInstanceOf(Jdbc.OutParamResult.class, outputs).getOutParamValue(1));
            verify(expected, never()).free();
            expected.free();
        }

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> cached.getSeveralHandles(true, count));
        assertEquals("rejected", failure.getMessage());
        verify(rejected).free();
        verify(mockCallableStatement, times(3)).execute();
    }

    @ParameterizedTest
    @CsvSource({ "2,1", "2,2", "3,1", "3,2", "3,3" })
    void handlesInAnyResultListBypassEvenANoCopyCache(final int resultCount, final int withHandle) throws SQLException {
        final OutputCacheDao cached = JdbcUtil.createDao(OutputCacheDao.class, mockDataSource);
        when(mockCallableStatement.execute()).thenReturn(true);
        when(mockCallableStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true);

        for (int i = 0; i < 2; i++) {
            final SQLXML xml = mock(SQLXML.class);
            when(mockCallableStatement.getMoreResults()).thenReturn(true, resultCount == 3, false);
            when(mockResultSet.getSQLXML(1)).thenReturn(xml);
            final Object result = cached.getLiveRows(resultCount, withHandle);
            final Object rows = assertInstanceOf(com.landawn.abacus.util.Tuple.class, result).toArray()[withHandle - 1];
            assertEquals(List.of(List.of(xml)), rows);
            verify(xml, never()).free();
            xml.free();
        }
        verify(mockCallableStatement, times(2)).execute();
    }

    @ParameterizedTest
    @ValueSource(ints = { 2, 3 })
    void cachedProcedureTuplesKeepEachResultTypeAndCopyTheirOutputs(final int count) throws SQLException {
        final OutputCacheDao cached = JdbcUtil.createDao(OutputCacheDao.class, mockDataSource);
        final ResultSet next = mock(ResultSet.class);
        final ResultSet last = mock(ResultSet.class);
        when(next.getMetaData()).thenReturn(mockResultSetMetaData);
        when(last.getMetaData()).thenReturn(mockResultSetMetaData);
        when(mockCallableStatement.execute()).thenReturn(true);
        when(mockCallableStatement.getResultSet()).thenReturn(mockResultSet, next, last);
        // Each extractor closes its cursor before advancing, so the driver needs no KEEP_CURRENT_RESULT.
        when(mockCallableStatement.getMoreResults()).thenReturn(true, count == 3, false);
        when(mockCallableStatement.getObject(1)).thenReturn(new byte[] { 7 });

        for (int i = 0; i < 3; i++) {
            final Jdbc.OutParamResult outputs;
            if (count == 2) {
                final var result = cached.getTwoResults();
                assertEquals(List.of(1L), result._1);
                assertEquals(List.of(2.5), result._2);
                outputs = result._3;
            } else {
                final var result = cached.getThreeResults();
                assertEquals(List.of(1L), result._1);
                assertEquals(List.of(2.5), result._2);
                assertEquals(List.of(List.of(3L)), result._3);
                outputs = result._4;
            }
            assertArrayEquals(new byte[] { 7 }, outputs.<byte[]> getOutParamValue(1));
            outputs.<byte[]> getOutParamValue(1)[0] = 0;
        }
        verify(mockCallableStatement).execute();
    }

    @Test
    void jsonCacheKeepsMutableVendorOutputTypes() throws SQLException {
        final java.util.Calendar calendar = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Tokyo"));
        calendar.setTimeInMillis(1_711_111_111_123L);
        when(mockCallableStatement.getObject(1)).thenReturn(calendar);
        when(mockCallableStatement.getObject(2)).thenReturn(new int[] { 2, 3 });
        final OutputCacheDao cached = JdbcUtil.createDao(OutputCacheDao.class, mockDataSource);
        for (int i = 0; i < 3; i++) {
            final Jdbc.OutParamResult outputs = cached.getOtherOutputs();
            final java.util.Calendar time = outputs.getOutParamValue(1);
            final int[] numbers = outputs.getOutParamValue(2);
            assertEquals(1_711_111_111_123L, time.getTimeInMillis());
            assertEquals("Asia/Tokyo", time.getTimeZone().getID());
            assertArrayEquals(new int[] { 2, 3 }, numbers);
            time.setTimeInMillis(0);
            numbers[0] = 0;
        }
        verify(mockCallableStatement).execute();
    }

    @Test
    void jsonCacheKeepsSqlDateAndTimeOutputsIndependent() throws SQLException {
        final long millis = 1_746_221_234_567L;
        when(mockCallableStatement.getDate(1)).thenReturn(new java.sql.Date(millis));
        when(mockCallableStatement.getTime(2)).thenReturn(new java.sql.Time(millis));
        final OutputCacheDao cached = JdbcUtil.createDao(OutputCacheDao.class, mockDataSource);
        for (int i = 0; i < 3; i++) {
            final Jdbc.OutParamResult outputs = cached.getDateAndTime();
            final java.sql.Date date = outputs.getOutParamValue(1);
            final java.sql.Time time = outputs.getOutParamValue(2);
            assertEquals(millis, date.getTime());
            assertEquals(millis, time.getTime());
            date.setTime(0);
            time.setTime(0);
        }
        verify(mockCallableStatement).execute();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedAfterInvokeReleasesAllUndeliveredProcedureHandles(final boolean tuple) throws SQLException {
        final Array array = mock(Array.class);
        final SQLXML xml = mock(SQLXML.class);
        final SQLException freeFailure = new SQLException("free array");
        when(mockCallableStatement.getArray(2)).thenReturn(array);
        when(mockCallableStatement.getSQLXML(3)).thenReturn(xml);
        doThrow(freeFailure).when(array).free();

        final IllegalStateException rejected = assertThrows(IllegalStateException.class, () -> handles(tuple, true));

        assertEquals("rejected", rejected.getMessage());
        assertEquals(List.of(freeFailure), List.of(rejected.getSuppressed()));
        verify(mockCallableStatement).close();
        verify(array).free();
        verify(xml).free();
    }

    private Jdbc.OutParamResult handles(final boolean tuple, final boolean reject) throws SQLException {
        return tuple ? dao.getDatasetAndHandles(reject)._2 : dao.getHandles(reject);
    }

    @Test
    void rejectionOfWrappedOutputsFreesOnlyUndeliveredHandles() throws SQLException {
        final SQLXML xml = mock(SQLXML.class);
        when(mockCallableStatement.getSQLXML(3)).thenReturn(xml);
        final Optional<Jdbc.OutParamResult> callerOwned = Optional.of(dao.getHandles(false));
        assertThrows(IllegalStateException.class, () -> dao.wrapOutputs(true, callerOwned));
        verify(xml, never()).free();
        xml.free();

        final SQLXML undelivered = mock(SQLXML.class);
        when(mockCallableStatement.getSQLXML(3)).thenReturn(undelivered);
        assertThrows(IllegalStateException.class, () -> dao.wrapOutputs(true, Optional.empty()));
        verify(undelivered).free();
    }

    @Test
    void rejectionOfACallerSuppliedOutputDoesNotFreeItsHandles() throws SQLException {
        final Array array = mock(Array.class);
        when(mockCallableStatement.getArray(2)).thenReturn(array);
        final Jdbc.OutParamResult original = dao.getHandles(false);

        assertThrows(IllegalStateException.class, () -> dao.returnOutputs(true, original));
        verify(array, never()).free();
        array.free();
    }

    @Test
    void aRejectedDefaultMethodPreservesAnInputReturnedAsOneOfSeveralOutputs() throws SQLException {
        final Array input = mock(Array.class);
        final SQLXML created = mock(SQLXML.class);
        when(mockCallableStatement.getArray(2)).thenReturn(input);
        when(mockCallableStatement.getSQLXML(3)).thenReturn(created);

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> dao.getBorrowedOutput(input));
        assertEquals("rejected", failure.getMessage());
        verify(input, never()).free();
        verify(created).free();
        input.free();
    }

    @Test
    void anAfterHandlerCannotTransferOutputOwnershipByReplacingAnArgument() throws SQLException {
        final Array caller = mock(Array.class);
        final Array created = mock(Array.class);
        when(mockCallableStatement.getArray(2)).thenReturn(caller, created);
        final Jdbc.OutParamResult original = dao.getHandles(false);

        assertThrows(IllegalStateException.class, () -> dao.getOrReturnHandles(original));
        verify(caller, never()).free();
        caller.free();
        assertThrows(IllegalStateException.class, () -> dao.getOrReturnHandles(null));
        verify(created).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void detachedCursorCellsStayTypedAndIndependentAcrossCacheHits(final boolean json) throws SQLException {
        final OutputCacheDao cached = JdbcUtil.createDao(OutputCacheDao.class, mockDataSource);
        when(mockCallableStatement.getObject(2)).thenReturn(mockResultSet);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("amount");
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.BIGINT);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(7L);

        try (var scope = JdbcUtil.openDaoCacheScope()) {
            for (int i = 0; i < 3; i++) {
                final Dataset cursor = (json ? cached.getOtherOutputs() : dao.getCursorOutputs(false)).getOutParamValue(2);
                assertEquals(List.of(7L), cursor.getColumn(0));
                cursor.set(0, 0, 99L);
            }
        }
        verify(mockCallableStatement).execute();
        verify(mockResultSet).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void handlesInProcedureResultSetsAlsoBypassTheCache(final boolean multiple) throws SQLException {
        final OutputCacheDao cached = JdbcUtil.createDao(OutputCacheDao.class, mockDataSource);
        final Array first = mock(Array.class);
        final Array second = mock(Array.class);
        stubSingleStringResultSet();
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.next()).thenReturn(true, false, true, false);
        when(mockResultSet.getObject(1)).thenReturn(first, second);

        for (final Array expected : List.of(first, second)) {
            final Object rows = cached.getJsonRows(multiple ? "datasets" : "none")._1;
            final Dataset result = assertInstanceOf(Dataset.class, multiple ? ((List<?>) rows).getFirst() : rows);
            assertSame(expected, result.getColumn(0).getFirst());
            verify(expected, never()).free();
            expected.free();
        }
        verify(mockCallableStatement, times(2)).execute();
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "true,false", "false,true", "true,true" })
    void procedureDatasetsBelongToTheCallerOnlyAfterSuccessfulDelivery(final boolean multiple, final boolean outputs) throws SQLException {
        final Array first = mock(Array.class);
        final Array second = mock(Array.class);
        final Array rejected = mock(Array.class);
        stubSingleStringResultSet();
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.next()).thenReturn(true, false, true, false, true, false);
        when(mockResultSet.getObject(1)).thenReturn(first, second, rejected);

        try (var scope = JdbcUtil.openDaoCacheScope()) {
            for (final Array expected : List.of(first, second)) {
                final Dataset result = procedureDataset(multiple, outputs, false);
                assertSame(expected, result.getColumn(0).getFirst());
                verify(expected, never()).free();
                expected.free();
            }
        }

        final SQLXML out = mock(SQLXML.class);
        when(mockCallableStatement.getSQLXML(3)).thenReturn(out);
        final SQLException cleanup = new SQLException("free cell");
        doThrow(cleanup).when(rejected).free();
        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> procedureDataset(multiple, outputs, true));
        assertEquals("rejected", failure.getMessage());
        assertEquals(List.of(cleanup), List.of(failure.getSuppressed()));
        verify(rejected).free();
        verify(out, times(outputs ? 1 : 0)).free();
        verify(mockCallableStatement, times(3)).execute();
    }

    private Dataset procedureDataset(final boolean multiple, final boolean outputs, final boolean reject) throws SQLException {
        if (outputs) {
            return multiple ? dao.getAllDatasetsAndHandles(reject)._1.getFirst() : dao.getDatasetAndHandles(reject)._1;
        }
        return multiple ? dao.getDatasets(reject).getFirst() : dao.getDataset(reject);
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "true,false", "false,true", "true,true" })
    void generatedProcedureListRowsStayOwnedUntilDelivery(final boolean multiple, final boolean outputs) throws SQLException {
        final Array first = mock(Array.class);
        final Array second = mock(Array.class);
        final Array rejected = mock(Array.class);
        stubSingleStringResultSet();
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.next()).thenReturn(true, false, true, false, true, false);
        when(mockResultSet.getObject(1)).thenReturn(first, second, rejected);

        try (var scope = JdbcUtil.openDaoCacheScope()) {
            for (final Array expected : List.of(first, second)) {
                assertSame(expected, procedureListRows(multiple, outputs, false).getFirst());
                verify(expected, never()).free();
                expected.free();
            }
        }

        final SQLXML out = mock(SQLXML.class);
        when(mockCallableStatement.getSQLXML(3)).thenReturn(out);
        final SQLException cleanup = new SQLException("free row");
        doThrow(cleanup).when(rejected).free();
        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> procedureListRows(multiple, outputs, true));
        assertEquals("rejected", failure.getMessage());
        verify(rejected).free();
        verify(out, times(outputs ? 1 : 0)).free();
        assertEquals(List.of(cleanup), List.of(failure.getSuppressed()));
        verify(mockCallableStatement, times(3)).execute();
    }

    private List<Object> procedureListRows(final boolean multiple, final boolean outputs, final boolean reject) throws SQLException {
        if (outputs) {
            return multiple ? dao.getAllRowsAndHandles(reject)._1.getFirst() : dao.getRowsAndHandles(reject)._1;
        }
        return multiple ? dao.getAllRows(reject).getFirst() : dao.getRows(reject);
    }

    @ParameterizedTest
    @ValueSource(strings = { "array", "list", "map" })
    void procedureRowsWithoutDriverHandlesAreCachedAndCopied(final String shape) throws SQLException {
        stubSingleStringResultSet();
        try (var scope = JdbcUtil.openDaoCacheScope()) {
            // Change a cell in the delivered row. A cache hit must use its own copy of that row.
            switch (shape) {
                case "array" -> dao.getArrayRows(false).getFirst()[0] = "changed";
                case "list" -> dao.getListRows(false).getFirst().getFirst().set(0, "changed");
                case "map" -> dao.getMapRows(false)._1.getFirst().put("value", "changed");
                default -> throw new AssertionError(shape);
            }
            assertEquals("one", procedureRowCell(shape, false));
        }
        verify(mockCallableStatement).execute();
    }

    @ParameterizedTest
    @ValueSource(strings = { "array", "list", "map" })
    void generatedRowContainersWithHandlesBypassCachingAndAreReleasedOnRejection(final String shape) throws SQLException {
        final Array first = mock(Array.class);
        final Array second = mock(Array.class);
        final Array rejected = mock(Array.class);
        stubSingleStringResultSet();
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.next()).thenReturn(true, false, true, false, true, false);
        when(mockResultSet.getObject(1)).thenReturn(first, second, rejected);

        try (var scope = JdbcUtil.openDaoCacheScope()) {
            for (final Array expected : List.of(first, second)) {
                assertSame(expected, procedureRowCell(shape, false));
                verify(expected, never()).free();
                expected.free();
            }
        }

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> procedureRowCell(shape, true));
        assertEquals("rejected", failure.getMessage());
        verify(rejected).free();
        verify(mockCallableStatement, times(3)).execute();
    }

    private Object procedureRowCell(final String shape, final boolean reject) throws SQLException {
        return switch (shape) {
            case "array" -> dao.getArrayRows(reject).getFirst()[0];
            case "list" -> dao.getListRows(reject).getFirst().getFirst().getFirst();
            case "map" -> dao.getMapRows(reject)._1.getFirst().get("value");
            default -> throw new AssertionError(shape);
        };
    }

    @Test
    void rejectedDefaultMethodKeepsCallerDatasetCellsButReleasesItsNewOutputs() throws SQLException {
        final Array borrowed = mock(Array.class);
        final SQLXML created = mock(SQLXML.class);
        final Dataset caller = new com.landawn.abacus.util.RowDataset(List.of("items"), List.of(List.of(borrowed)));
        when(mockCallableStatement.getSQLXML(3)).thenReturn(created);

        assertThrows(IllegalStateException.class, () -> dao.combine(true, caller));
        verify(created).free();
        verify(borrowed, never()).free();
        borrowed.free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "scalar", "nullable", "map", "array", "select", "selectMap", "selectList", "selectSet", "selectDataset", "optionalMap" })
    void aRejectedQueryResultReleasesHandlesBeforeTheyReachTheCaller(final String shape) throws SQLException {
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        final Array items = mock(Array.class);
        when(mockResultSet.getObject(1)).thenReturn(items);

        final SQLException cleanup = new SQLException("release row");
        doThrow(cleanup).when(items).free();
        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> queryCell(shape, true));
        assertEquals("rejected", failure.getMessage());
        verify(items).free();
        assertEquals(List.of(cleanup), List.of(failure.getSuppressed()));
    }

    @ParameterizedTest
    @ValueSource(strings = { "scalar", "nullable", "map", "array", "select", "selectMap", "selectList", "selectSet", "selectDataset", "optionalMap" })
    void liveQueryCellsBelongToTheCallerAndCannotBeReusedFromTheCache(final String shape) throws SQLException {
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        final Array first = mock(Array.class);
        final Array second = mock(Array.class);
        when(mockResultSet.getObject(1)).thenReturn(first, second);

        try (var scope = JdbcUtil.openDaoCacheScope()) {
            for (final Array expected : List.of(first, second)) {
                // A findFirst read can leave the end-of-cursor marker unconsumed.
                when(mockResultSet.next()).thenReturn(true, false);
                assertSame(expected, queryCell(shape, false));
                verify(expected, never()).free();
                expected.free();
            }
        }
    }

    private Object queryCell(final String shape, final boolean reject) throws SQLException {
        return switch (shape) {
            case "scalar" -> dao.getCell(reject);
            case "nullable" -> dao.getNullableCell(reject).orElseNull();
            case "map" -> dao.getMapRow(reject).get("value");
            case "array" -> dao.getArrayRow(reject)[0];
            case "select" -> dao.getSelectedCell(reject);
            case "selectMap" -> dao.getSelectedMap(reject).get("value");
            case "selectList" -> dao.getSelectedList(reject).getFirst();
            case "selectSet" -> dao.getSelectedSet(reject).iterator().next();
            case "selectDataset" -> dao.getSelectedDataset(reject).getColumn(0).getFirst();
            case "optionalMap" -> dao.getOptionalMap(reject).get().get("value");
            default -> throw new AssertionError(shape);
        };
    }

    @ParameterizedTest
    @ValueSource(strings = { "select", "selectMap", "selectList", "selectDataset", "procedure", "multiple", "outputs", "multipleOutputs" })
    void aColumnContainerCanHideALiveHandleFromTheCache(final String shape) throws SQLException {
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        try (var scope = JdbcUtil.openDaoCacheScope()) {
            for (int i = 0; i < 2; i++) {
                final SQLXML xml = mock(SQLXML.class);
                when(mockResultSet.next()).thenReturn(true, false);
                when(mockResultSet.getObject(1)).thenReturn(List.of(xml));
                final Object column = switch (shape) {
                    case "procedure" -> dao.getRows(false).getFirst();
                    case "multiple" -> dao.getAllRows(false).getFirst().getFirst();
                    case "outputs" -> dao.getRowsAndHandles(false)._1.getFirst();
                    case "multipleOutputs" -> dao.getAllRowsAndHandles(false)._1.getFirst().getFirst();
                    default -> queryCell(shape, false);
                };
                assertSame(xml, ((List<?>) column).getFirst());
                verify(xml, never()).free();
                xml.free();
            }
        }
        verify(mockResultSet, times(2)).getObject(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aHandlerCannotTransferOwnershipByEditingReturnedCells(final boolean cursor) throws SQLException {
        final Array original = mock(Array.class);
        final Array replacement = mock(Array.class);
        stubSingleStringResultSet();
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.getObject(1)).thenReturn(original);
        when(mockCallableStatement.getObject(2)).thenReturn(mockResultSet);

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> {
            if (cursor) {
                dao.getEditableCursor(replacement);
            } else {
                dao.getEditableRows(replacement);
            }
        });
        assertEquals("replaced", failure.getMessage());
        verify(original).free();
        verify(replacement, never()).free();
        replacement.free();
    }

    @Test
    void aReturnedCellCanAliasAHandleBoundByTheCaller() throws SQLException {
        final Array input = mock(Array.class);
        stubSingleStringResultSet();
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.getObject(1)).thenReturn(input);

        assertEquals("replaced", assertThrows(IllegalStateException.class, () -> dao.getEditableRows(input)).getMessage());
        verify(input, never()).free();
        input.free();
    }

    @ParameterizedTest
    @CsvSource({ "false,direct", "true,direct", "false,wrapped", "true,wrapped", "false,distinct", "true,distinct" })
    void rejectedNamedQueriesKeepCallerOwnedHandles(final boolean list, final String kind) throws SQLException {
        final Array input = mock(Array.class);
        final Array returned = "distinct".equals(kind) ? mock(Array.class) : input;
        final Map<String, Object> bindings = Map.of("item", "wrapped".equals(kind) ? Holder.of(Optional.of(input)) : input);
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.getObject(1)).thenReturn(returned);

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> {
            if (list) {
                dao.getNamedCells(bindings);
            } else {
                dao.getNamedCell(bindings);
            }
        });
        assertEquals("rejected", failure.getMessage());
        verify(input, never()).free();
        if (returned != input) {
            verify(returned).free();
        }
        input.free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "list", "array", "record", "bean", "map", "holder", "named", "positional" })
    void cleanupKeepsTheHandlesActuallyBoundBeforeTheDriverChangedTheInput(final String kind) throws SQLException {
        final Array input = mock(Array.class);
        final Array other = mock(Array.class);
        final List<Object> values = new java.util.ArrayList<>(List.of(input));
        final Object[] array = { input };
        final Map<String, Object> map = new java.util.HashMap<>(Map.of("item", input));
        final Holder<Object> holder = Holder.of(input);
        final ItemBean bean = new ItemBean();
        bean.setItem(input);
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.getObject(1)).thenAnswer(invocation -> {
            // A JDBC callback can replace an input after binding but before afterInvoke.
            values.set(0, other);
            array[0] = other;
            map.put("item", other);
            bean.setItem(other);
            holder.setValue(other);
            return input;
        });

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> {
            switch (kind) {
                case "list" -> dao.getListInput(values);
                case "array" -> dao.getArrayInput(array);
                case "record" -> dao.getRecordInput(new ItemInput(input));
                case "bean" -> dao.getBeanInput(bean);
                case "map" -> dao.getNamedCell(map);
                case "holder" -> dao.getNamedCells(Map.of("item", holder));
                case "named" -> dao.getBoundCell(holder);
                case "positional" -> dao.getPositionalCell(holder);
                default -> throw new AssertionError(kind);
            }
        });
        assertEquals("rejected", failure.getMessage());
        assertEquals("bean".equals(kind) ? 1 : 0, bean.reads);
        verify(other, never()).free();
        verify(input, never()).free();
        input.free();
        other.free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "positional", "named", "list", "map", "procedure" })
    @SuppressWarnings("unchecked")
    void inputTrackingAndBindingUseOneReadOfAMutableHolder(final String kind) throws SQLException {
        final Holder<Object> holder = mock(Holder.class);
        final Array first = mock(Array.class);
        final Array second = mock(Array.class);
        when(holder.value()).thenReturn(first, second);
        stubSingleStringResultSet();
        when(mockCallableStatement.execute()).thenReturn(false);
        when(mockCallableStatement.getArray("response")).thenReturn(first);
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.getObject(1)).thenReturn(first);

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> {
            switch (kind) {
                case "positional" -> dao.getPositionalCell(holder);
                case "named" -> dao.getBoundCell(holder);
                case "list" -> dao.getListInput(List.of(holder));
                case "map" -> dao.getNamedCell(Map.of("item", holder));
                case "procedure" -> dao.getEchoedOutput(holder);
                default -> throw new AssertionError(kind);
            }
        });
        assertEquals("rejected", failure.getMessage());
        verify(holder).value();
        if ("procedure".equals(kind)) {
            verify(mockCallableStatement).setObject("item", first);
        } else {
            verify(mockPreparedStatement).setArray(1, first);
        }
        verify(first, never()).free();
        verify(second, never()).free();
        first.free();
        second.free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void commitFailureReleasesOnlyUnreturnedHandlesCreatedByTheQuery(final boolean echoed) throws SQLException {
        final Array input = mock(Array.class);
        final Array result = echoed ? input : mock(Array.class);
        stubSingleStringResultSet();
        when(mockConnection.getAutoCommit()).thenReturn(true);
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.getObject(1)).thenReturn(result);
        final SQLException commit = new SQLException("commit failed");
        final SQLException cleanup = new SQLException("failed to free result");
        doThrow(commit).when(mockConnection).commit();
        if (!echoed) {
            doThrow(cleanup).when(result).free();
        }

        final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, () -> dao.getTransactionalCells(Map.of("item", input)));
        assertSame(commit, failure.getCause());
        assertEquals(echoed ? List.of() : List.of(cleanup), List.of(failure.getSuppressed()));
        verify(mockConnection).rollback();
        verify(input, never()).free();
        if (!echoed) {
            verify(result).free();
        }
        input.free();
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "true,false", "false,true", "true,true" })
    void aFailedRowInspectionCannotTransferOwnershipToCleanup(final boolean echoed, final boolean transactional) throws SQLException {
        final Array input = mock(Array.class);
        final Array output = echoed ? input : mock(Array.class);
        final SQLXML replacement = mock(SQLXML.class);
        final Map<String, Object> params = Map.of("item", input, "replacement", replacement);
        stubSingleStringResultSet();
        when(mockConnection.getAutoCommit()).thenReturn(true);
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.getObject(1)).thenReturn(output);

        if (transactional) {
            final SQLException commit = new SQLException("commit failed");
            doThrow(commit).when(mockConnection).commit();
            final UncheckedSQLException failure = assertThrows(UncheckedSQLException.class, () -> dao.getTransactionalRow(params));
            assertSame(commit, failure.getCause());
            assertEquals(1, failure.getSuppressed().length);
            assertEquals("row scan", failure.getSuppressed()[0].getMessage());
        } else {
            assertEquals("row scan", assertThrows(IllegalStateException.class, () -> dao.getEditableRow(params)).getMessage());
        }

        verify(input, never()).free();
        verify(replacement, never()).free();
        if (!echoed) {
            verify(output).free();
        }
        input.free();
        replacement.free();
    }

    @Test
    void aCacheInspectionFailureDoesNotStrandTheReturnedRow() throws SQLException {
        final OutputCacheDao cached = JdbcUtil.createDao(OutputCacheDao.class, mockDataSource);
        final Array result = mock(Array.class);
        final SQLException cleanup = new SQLException("free failed");
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.getObject(1)).thenReturn(result);
        doThrow(cleanup).when(result).free();

        final IllegalStateException failure = assertThrows(IllegalStateException.class, cached::getFailingRow);
        assertEquals("row scan", failure.getMessage());
        verify(result).free();
        assertEquals(List.of(cleanup), List.of(failure.getSuppressed()));
    }

    @Test
    void aLocalCacheFailurePreservesTheHandleActuallyBoundToTheQuery() throws SQLException {
        try (var scope = JdbcUtil.openDaoCacheScope()) {
            checkCacheInputOwnership(dao::getFailingRow);
        }
    }

    @Test
    void aSharedCacheFailurePreservesTheHandleActuallyBoundToTheQuery() throws SQLException {
        checkCacheInputOwnership(JdbcUtil.createDao(OutputCacheDao.class, mockDataSource)::getFailingRow);
    }

    private void checkCacheInputOwnership(final com.landawn.abacus.util.Throwables.Function<Map<String, Object>, FailingRow, SQLException> query)
            throws SQLException {
        final Array input = mock(Array.class);
        final Map<String, Object> bindings = new java.util.HashMap<>(Map.of("item", "key"));
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        // The handle is present only while JDBC binds the parameter, after computing the key.
        when(mockDataSource.getConnection()).thenAnswer(invocation -> {
            bindings.put("item", input);
            return mockConnection;
        });
        when(mockResultSet.getObject(1)).thenAnswer(invocation -> bindings.put("item", "changed"));

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> query.apply(bindings));
        assertEquals("row scan", failure.getMessage());
        verify(mockPreparedStatement).setArray(1, input);
        verify(input, never()).free();
        input.free();
    }

    @Test
    void inspectionFailuresAreIsolatedPerRowAndRepeatedHandlesAreReleasedOnce() throws SQLException {
        final Array input = mock(Array.class);
        final Array first = mock(Array.class);
        final Array last = mock(Array.class);
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.next()).thenReturn(true, true, true, true, false);
        when(mockResultSet.getObject(1)).thenReturn(first, input, first, last);

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> dao.getFailingRows(Map.of("item", input)));
        assertEquals("row scan", failure.getMessage());
        verify(input, never()).free();
        verify(first).free();
        verify(last).free();
        assertEquals(3, failure.getSuppressed().length);
        for (final Throwable suppressed : failure.getSuppressed()) {
            assertEquals("row scan", suppressed.getMessage());
        }
        input.free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aBrokenIteratorKeepsEarlierCellsAndSkipsRetryOnVmFailure(final boolean fatal) throws SQLException {
        final Array first = mock(Array.class);
        final Throwable problem = fatal ? new InternalError("fatal") : new IllegalStateException("first scan");
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("problem");
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSetMetaData.getColumnType(2)).thenReturn(Types.OTHER);
        when(mockResultSet.getObject(1)).thenReturn(first);
        when(mockResultSet.getObject(2)).thenReturn(problem);

        final Throwable failure = assertThrows(problem.getClass(), () -> dao.getBrokenLists(Map.of("item", "one")));
        assertSame(problem, failure);
        assertEquals(fatal ? 0 : 1, failure.getSuppressed().length);
        if (!fatal) {
            assertEquals("retry", failure.getSuppressed()[0].getMessage());
        }
        verify(first).free();
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void aFailingListIteratorCannotStrandLaterCells(final boolean readFails, final boolean echoLast) throws SQLException {
        final Array first = mock(Array.class);
        final SQLXML last = mock(SQLXML.class);
        final IllegalStateException scan = new IllegalStateException("row scan");
        final SQLException read = new SQLException("fourth column");
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(4);
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("problem");
        when(mockResultSetMetaData.getColumnLabel(3)).thenReturn("last");
        when(mockResultSetMetaData.getColumnLabel(4)).thenReturn("extra");
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSetMetaData.getColumnType(2)).thenReturn(Types.OTHER);
        when(mockResultSetMetaData.getColumnType(3)).thenReturn(Types.SQLXML);
        when(mockResultSet.getObject(1)).thenReturn(first);
        when(mockResultSet.getObject(2)).thenReturn(scan);
        when(mockResultSet.getObject(3)).thenReturn(last);
        if (readFails) {
            when(mockResultSet.getObject(4)).thenThrow(read);
        }

        final Throwable expected = readFails ? read : scan;
        assertSame(expected, assertThrows(expected.getClass(), () -> dao.getBrokenLists(Map.of("item", echoLast ? last : "one"))));
        assertEquals(readFails ? 2 : 1, expected.getSuppressed().length);
        if (readFails) {
            assertSame(scan, read.getSuppressed()[0]);
        }
        assertEquals("retry", expected.getSuppressed()[readFails ? 1 : 0].getMessage());
        verify(first).free();
        if (echoLast) {
            verify(last, never()).free();
            last.free();
        } else {
            verify(last).free();
        }
    }

    @Test
    void aFailedReadBeforeAnyHandlerPreservesTheBoundInput() throws SQLException {
        final Array input = mock(Array.class);
        final Array owned = mock(Array.class);
        final SQLException read = new SQLException("advance");
        final Map<String, Object> params = new java.util.HashMap<>(Map.of("item", input));
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.next()).thenReturn(true, true, true).thenThrow(read);
        // The argument map no longer identifies the bound handle by the time cleanup runs.
        when(mockResultSet.getObject(1)).thenAnswer(invocation -> params.put("item", owned)).thenReturn(owned, owned);

        assertSame(read, assertThrows(SQLException.class, () -> dao.getPlainCells(params)));
        verify(mockPreparedStatement).setArray(1, input);
        verify(owned).free();
        verify(input, never()).free();
        input.free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void trackingEndsAfterTheInvocationEvenWithSeveralHandles(final boolean fail) throws SQLException {
        final Array first = mock(Array.class);
        final SQLXML second = mock(SQLXML.class);
        final SQLException read = new SQLException("advance");
        final List<Object> params = List.of(first, second);
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.OTHER);
        when(mockResultSet.getObject(1)).thenReturn(first, second);
        if (fail) {
            when(mockResultSet.next()).thenReturn(true, true).thenThrow(read);
            assertSame(read, assertThrows(SQLException.class, () -> dao.getTwoInputs(params)));
        } else {
            when(mockResultSet.next()).thenReturn(true, true, false);
            assertEquals(params, dao.getTwoInputs(params));
        }
        verify(first, never()).free();
        verify(second, never()).free();

        // A subsequent independent read on the same thread has no borrowed inputs.
        final ResultSet other = mock(ResultSet.class);
        final SQLException later = new SQLException("third column");
        when(other.getObject(1)).thenReturn(first);
        when(other.getObject(2)).thenReturn(second);
        when(other.getObject(3)).thenThrow(later);
        final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.to(List.class);
        assertSame(later, assertThrows(SQLException.class, () -> mapper.apply(other, List.of("a", "b", "c"))));
        verify(first).free();
        verify(second).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aFailedOutputReadReleasesOnlyNewHandles(final boolean echoed) throws SQLException {
        final Array input = mock(Array.class);
        final Array output = echoed ? input : mock(Array.class);
        final SQLException read = new SQLException("wasNull");
        when(mockCallableStatement.execute()).thenReturn(false);
        when(mockCallableStatement.getArray("response")).thenReturn(output);
        when(mockCallableStatement.wasNull()).thenThrow(read);

        assertSame(read, assertThrows(SQLException.class, () -> dao.getEchoedOutput(input)));
        verify(input, never()).free();
        if (!echoed) {
            verify(output).free();
        }
        input.free();
    }

    public static final class BrokenList extends java.util.ArrayList<Object> {
        private static final long serialVersionUID = 1L;

        @Override
        public Object get(final int index) {
            final Object cell = super.get(index);
            if (cell instanceof Throwable) {
                throw new IllegalArgumentException("retry");
            }
            return cell;
        }

        @Override
        public java.util.Iterator<Object> iterator() {
            return stream().map(cell -> {
                if (cell instanceof final Error error) {
                    throw error;
                }
                if (cell instanceof final RuntimeException failure) {
                    throw failure;
                }
                return cell;
            }).iterator();
        }
    }

    public static final class FailingRow extends java.util.LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1L;
        private boolean inspected;

        @Override
        public java.util.Collection<Object> values() {
            if (!inspected) {
                inspected = true;
                throw new IllegalStateException("row scan");
            }
            return super.values();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aRejectedNestedProcedureRestoresTheOuterQuerysBoundInputs(final boolean echoed) throws SQLException {
        final Array outer = mock(Array.class);
        final Array inner = mock(Array.class);
        final Array returned = echoed ? inner : mock(Array.class);
        stubSingleStringResultSet();
        when(mockCallableStatement.execute()).thenReturn(false);
        when(mockCallableStatement.getArray("response")).thenReturn(returned);
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.getObject(1)).thenAnswer(invocation -> {
            assertEquals("rejected", assertThrows(IllegalStateException.class, () -> dao.getEchoedOutput(inner)).getMessage());
            return outer;
        });

        assertEquals("rejected", assertThrows(IllegalStateException.class, () -> dao.getNamedCell(Map.of("item", outer))).getMessage());
        verify(mockCallableStatement).getArray("response");
        verify(outer, never()).free();
        verify(inner, never()).free();
        if (!echoed) {
            verify(returned).free();
        }
        outer.free();
        inner.free();
    }

    public record ItemInput(Object item) {
    }

    public static final class ItemBean {
        private Object storedValue;
        int reads;

        public Object getItem() {
            reads++;
            return storedValue;
        }

        public void setItem(final Object item) {
            storedValue = item;
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "direct", "optional", "nullable", "alias", "list", "set", "multiple", "tuple", "tuples" })
    void scalarResultsDoNotTransferOwnershipOfInputsOrNestedDriverValues(final String shape) throws SQLException {
        final SQLXML borrowed = mock(SQLXML.class);
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSet.getObject(1)).thenReturn("alias".equals(shape) ? borrowed : List.of(borrowed));
        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> {
            switch (shape) {
                case "direct" -> dao.getSelectedCell(true);
                case "optional" -> dao.getOptionalCell(true);
                case "nullable" -> dao.getNullableCell(true);
                case "alias" -> dao.getInputCell(true, borrowed);
                case "list" -> dao.getSelectedList(true);
                case "set" -> dao.getSelectedSet(true);
                case "multiple" -> dao.getAllRows(true);
                case "tuple" -> dao.getRowsAndHandles(true);
                case "tuples" -> dao.getAllRowsAndHandles(true);
                default -> throw new AssertionError(shape);
            }
        });
        assertEquals("rejected", failure.getMessage());
        verify(borrowed, never()).free();
        borrowed.free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void daoCachesCheckQueryCellsBeforeCopyingOrSharing(final boolean json) throws SQLException {
        final OutputCacheDao cached = JdbcUtil.createDao(OutputCacheDao.class, mockDataSource);
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        final SQLXML xml = mock(SQLXML.class);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.SQLXML);
        when(mockResultSet.getObject(1)).thenReturn(xml, "plain");
        when(mockResultSet.next()).thenReturn(true, false, true, false);

        // Once there are no live handles, the same query must populate and hit the cache.
        assertSame(xml, (json ? cached.getJsonCells() : cached.getSharedCells()).getFirst());
        verify(xml, never()).free();
        xml.free();
        for (int i = 0; i < 2; i++) {
            assertEquals(List.of("plain"), json ? cached.getJsonCells() : cached.getSharedCells());
        }
        verify(mockPreparedStatement, times(2)).executeQuery();
    }

    @Test
    void rejectedResultReleasesASharedRowAndOutputHandleOnlyOnce() throws SQLException {
        stubSingleStringResultSet();
        final Array shared = mock(Array.class);
        final SQLXML xml = mock(SQLXML.class);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.getObject(1)).thenReturn(shared);
        when(mockCallableStatement.getArray(2)).thenReturn(shared);
        when(mockCallableStatement.getSQLXML(3)).thenReturn(xml);
        final SQLException first = new SQLException("first");
        final SQLException second = new SQLException("second");
        doThrow(first).when(shared).free();
        doThrow(second).when(xml).free();

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> dao.getDatasetAndHandles(true));
        assertEquals(List.of(first, second), List.of(failure.getSuppressed()));
        verify(shared).free();
        verify(xml).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "dataset", "datasets", "rows", "rowSets" })
    void aFailedOutputGetterDoesNotFreeAnEarlierRowHandleTwice(final String shape) throws SQLException {
        stubSingleStringResultSet();
        final Array shared = mock(Array.class);
        final SQLException read = new SQLException("third output");
        final SQLException cleanup = new SQLException("shared");
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.getObject(1)).thenReturn(shared);
        when(mockCallableStatement.getArray(2)).thenReturn(shared);
        when(mockCallableStatement.getSQLXML(3)).thenThrow(read);
        doThrow(cleanup).when(shared).free();

        assertSame(read, assertThrows(SQLException.class, () -> {
            switch (shape) {
                case "dataset" -> dao.getDatasetAndHandles(false);
                case "datasets" -> dao.getAllDatasetsAndHandles(false);
                case "rows" -> dao.getRowsAndHandles(false);
                case "rowSets" -> dao.getAllRowsAndHandles(false);
                default -> throw new AssertionError(shape);
            }
        }));
        verify(shared).free();
        assertEquals(List.of(cleanup), List.of(read.getSuppressed()));
    }

    @ParameterizedTest
    @ValueSource(strings = { "selectSet", "selectList", "selectDataset" })
    void aFailedCursorAdvanceReleasesRowsAlreadyCollectedByTheDao(final String shape) throws SQLException {
        stubSingleStringResultSet();
        final Array first = mock(Array.class);
        final SQLException read = new SQLException("advance");
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.next()).thenReturn(true, true).thenThrow(read);
        when(mockResultSet.getObject(1)).thenReturn(first);

        assertSame(read, assertThrows(SQLException.class, () -> queryCell(shape, false)));
        verify(first).free();
        verify(mockResultSet).close();
        verify(mockPreparedStatement).close();
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void aFailedOuterIteratorReleasesLaterRowsWithoutDescendingIntoColumnValues(final boolean list, final boolean readFails) throws SQLException {
        final Array first = mock(Array.class);
        final Array input = mock(Array.class);
        final SQLXML nested = mock(SQLXML.class);
        final SQLXML last = mock(SQLXML.class);
        final IllegalStateException scan = new IllegalStateException("outer iterator");
        final SQLException read = new SQLException("advance");
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.OTHER);
        when(mockResultSet.getObject(1)).thenReturn(first, scan, input, List.of(nested), last);
        if (readFails) {
            when(mockResultSet.next()).thenReturn(true, true, true, true, true).thenThrow(read);
        } else {
            // The handler inspects the completed result before it can be returned.
            when(mockResultSet.next()).thenReturn(true, true, true, true, true, false);
        }

        final Throwable expected = readFails ? read : scan;
        assertSame(expected, assertThrows(expected.getClass(), () -> {
            if (list) {
                dao.getOuterRows(input);
            } else {
                dao.getOuterValues(input);
            }
        }));
        assertEquals((readFails ? 1 : 0) + (list ? 1 : 0), expected.getSuppressed().length);
        if (readFails) {
            assertSame(scan, read.getSuppressed()[0]);
        }
        if (list) {
            // Indexed recovery must continue past an unreadable row.
            assertEquals("indexed retry", expected.getSuppressed()[readFails ? 1 : 0].getMessage());
        }
        verify(first).free(); // Seen by both the original iterator and the fallback.
        verify(last).free();
        verify(input, never()).free();
        verify(nested, never()).free();
        input.free();
        nested.free();
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void aFailedOuterSetScanPreservesEarlierCellsAndSkipsRetryOnVmErrors(final boolean fatal, final boolean readFails) throws SQLException {
        final Array first = mock(Array.class);
        final Throwable scan = fatal ? new InternalError("outer iterator") : new IllegalArgumentException("outer iterator");
        final SQLException read = new SQLException("advance");
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.OTHER);
        when(mockResultSet.getObject(1)).thenReturn(first, scan);
        if (readFails) {
            when(mockResultSet.next()).thenReturn(true, true).thenThrow(read);
        } else {
            when(mockResultSet.next()).thenReturn(true, true, false);
        }

        final Throwable expected = fatal || !readFails ? scan : read;
        assertSame(expected, assertThrows(expected.getClass(), () -> dao.getOuterValues(1)));
        assertEquals((readFails ? 1 : 0) + (fatal ? 0 : 1), expected.getSuppressed().length);
        if (readFails) {
            assertSame(fatal ? read : scan, expected.getSuppressed()[0]);
        }
        if (!fatal) {
            assertEquals("array retry", expected.getSuppressed()[readFails ? 1 : 0].getMessage());
        }
        verify(first).free();
    }

    // Simulate a custom result collection whose iterator fails partway through otherwise readable rows.
    private static <T> java.util.Iterator<T> failingIterator(final java.util.Iterator<T> source) {
        return new java.util.Iterator<>() {
            @Override
            public boolean hasNext() {
                return source.hasNext();
            }

            @Override
            public T next() {
                final T element = source.next();
                final Object value = element instanceof final Object[] row ? row[0] : element;
                if (value instanceof final Error error) {
                    throw error;
                }
                if (value instanceof final RuntimeException failure) {
                    throw failure;
                }
                return element;
            }
        };
    }

    public static final class BrokenRows<T> extends java.util.ArrayList<T> {
        private static final long serialVersionUID = 1L;

        @Override
        public java.util.Iterator<T> iterator() {
            return failingIterator(super.iterator());
        }

        @Override
        public T get(final int index) {
            if (index == 1) {
                throw new IllegalArgumentException("indexed retry");
            }
            return super.get(index);
        }
    }

    public static final class BrokenValues<T> extends java.util.LinkedHashSet<T> {
        private static final long serialVersionUID = 1L;

        @Override
        public java.util.Iterator<T> iterator() {
            return failingIterator(super.iterator());
        }

        @Override
        public Object[] toArray() {
            final Object[] values = super.toArray();
            // The IllegalStateException marker permits recovery. Other markers fail both scans.
            if (values.length > 1 && !(values[1] instanceof IllegalStateException)) {
                throw new IllegalStateException("array retry");
            }
            return values;
        }
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void aSetWithEqualSortKeysRetainsOnlyTheReturnedHandles(final boolean sameHandle, final boolean fail) throws SQLException {
        final OrderedArray first = mock(OrderedArray.class);
        final OrderedArray later = sameHandle ? first : mock(OrderedArray.class);
        when(later.compareTo(first)).thenReturn(0);
        final SQLException read = new SQLException("advance");
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.getObject(1)).thenReturn(first, later);
        if (fail) {
            when(mockResultSet.next()).thenReturn(true, true).thenThrow(read);
            assertSame(read, assertThrows(SQLException.class, () -> dao.getSortedValues(1)));
            verify(first).free();
        } else {
            when(mockResultSet.next()).thenReturn(true, true, false);
            final java.util.SortedSet<Object> rows = dao.getSortedValues(1);
            assertEquals(1, rows.size());
            assertSame(first, rows.getFirst());
            verify(first, never()).free();
            first.free();
        }
        if (!sameHandle) {
            verify(later).free();
        }
    }

    interface OrderedArray extends Array, Comparable<OrderedArray> {
    }

    @ParameterizedTest
    @ValueSource(strings = { "retained", "discarded", "freeFails" })
    void sortedRowsDecideOwnershipAfterLaterRowsHaveArrived(final String mode) throws SQLException {
        final SQLXML first = mock(SQLXML.class);
        final SQLXML dropped = mock(SQLXML.class);
        final SQLXML last = "retained".equals(mode) ? dropped : mock(SQLXML.class);
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("xml");
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.INTEGER);
        when(mockResultSetMetaData.getColumnType(2)).thenReturn(Types.SQLXML);
        when(mockResultSet.next()).thenReturn(true, true, true, false);
        when(mockResultSet.getObject(1)).thenReturn(1, 1, 2);
        when(mockResultSet.getObject(2)).thenReturn(first, dropped, last);

        if ("freeFails".equals(mode)) {
            final SQLException cleanup = new SQLException("discarded row");
            final SQLException secondary = new SQLException("retained row");
            doThrow(cleanup).when(dropped).free();
            doThrow(secondary).when(first).free();
            assertSame(cleanup, assertThrows(SQLException.class, dao::getSortedCells));
            assertEquals(List.of(secondary), List.of(cleanup.getSuppressed()));
            verify(first).free();
            verify(last).free();
        } else {
            final java.util.SortedSet<OrderedRow> rows = dao.getSortedCells();
            assertEquals(2, rows.size());
            assertSame(first, rows.getFirst().get(1));
            assertSame(last, rows.getLast().get(1));
            verify(first, never()).free();
            verify(last, never()).free();
            first.free();
            last.free();
        }
        if (last != dropped) {
            verify(dropped).free();
        }
    }

    public static final class OrderedRow extends java.util.ArrayList<Object> implements Comparable<OrderedRow> {
        private static final long serialVersionUID = 1L;

        @Override
        public int compareTo(final OrderedRow other) {
            return Integer.compare((int) getFirst(), (int) other.getFirst());
        }
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void aFailedCollectionInsertionReleasesOnlyQueryOwnedValues(final boolean row, final boolean echo) throws SQLException {
        final Array input = mock(Array.class);
        final Array value = echo ? input : mock(Array.class);
        final SQLException free = new SQLException("rejected element");
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.getObject(1)).thenReturn(value);
        if (!echo) {
            doThrow(free).when(value).free();
        }

        // Neither a driver Array nor an Object[] row has a natural ordering.
        final ClassCastException failure = assertThrows(ClassCastException.class, () -> {
            if (row) {
                dao.getSortedRows(input);
            } else {
                dao.getSortedValues(input);
            }
        });
        assertEquals(echo ? List.of() : List.of(free), List.of(failure.getSuppressed()));
        verify(input, never()).free();
        if (!echo) {
            verify(value).free();
        }
        input.free();
        verify(mockPreparedStatement).close();
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void aDeferredRowRetainsOnlyTheOwnershipOfBoundHandles(final boolean echo, final boolean otherThread) throws Exception {
        final Array input = mock(Array.class);
        final Array first = echo ? input : mock(Array.class);
        final SQLException read = new SQLException("second column");
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("later");
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.ARRAY);
        when(mockResultSet.getObject(1)).thenReturn(first);
        when(mockResultSet.getObject(2)).thenThrow(read);
        final Map<String, Object> bindings = new java.util.HashMap<>(Map.of("item", input));

        try (var stream = dao.streamCells(bindings)) {
            bindings.clear();
            verify(mockResultSet, never()).next();
            if (otherThread) {
                try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
                    assertSame(read, pool.submit(() -> assertThrows(UncheckedSQLException.class, stream::toList).getCause()).get());
                }
            } else {
                assertSame(read, assertThrows(UncheckedSQLException.class, stream::toList).getCause());
            }
        }
        verify(input, never()).free();
        if (!echo) {
            verify(first).free();
        }
        input.free();
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "true,false", "false,true", "true,true" })
    void materializingALocatorPreservesEchoedProcedureInputs(final boolean binary, final boolean fail) throws SQLException {
        final java.sql.Blob blob = mock(java.sql.Blob.class);
        final java.sql.Clob clob = mock(java.sql.Clob.class);
        final Object input = binary ? blob : clob;
        final SQLException read = new SQLException("length");
        stubSingleStringResultSet();
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(binary ? Types.BLOB : Types.CLOB);
        when(mockResultSet.getObject(1)).thenReturn(input);
        if (fail) {
            when(blob.length()).thenThrow(read);
            when(clob.length()).thenThrow(read);
            assertSame(read, assertThrows(SQLException.class, () -> dao.getEditableRows(input)));
        } else {
            assertEquals("replaced", assertThrows(IllegalStateException.class, () -> dao.getEditableRows(input)).getMessage());
        }
        verify(blob, never()).free();
        verify(clob, never()).free();
        if (binary) {
            verify(blob).length();
            blob.free();
        } else {
            verify(clob).length();
            clob.free();
        }
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void aStreamCreatedByAnIndependentStatementDoesNotRetainTheEnclosingDaoInputs(final boolean nestedDao, final boolean immediate) throws SQLException {
        final Array value = mock(Array.class);
        final java.sql.PreparedStatement statement = nestedDao ? mockPreparedStatement : mock(java.sql.PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final java.sql.ResultSetMetaData labels = mock(java.sql.ResultSetMetaData.class);
        final SQLException read = new SQLException("second column");
        when(statement.getConnection()).thenReturn(mockConnection);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.getMetaData()).thenReturn(labels);
        when(labels.getColumnCount()).thenReturn(2);
        when(labels.getColumnLabel(1)).thenReturn("first");
        when(labels.getColumnLabel(2)).thenReturn("second");
        when(rows.next()).thenReturn(true, false);
        when(rows.getObject(1)).thenReturn(value);
        when(rows.getObject(2)).thenThrow(read);

        final List<com.landawn.abacus.util.stream.Stream<Object[]>> nested = new java.util.ArrayList<>();
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSet.getObject(1)).thenAnswer(invocation -> {
            nested.add(nestedDao ? dao.streamUnboundCells() : new PreparedQuery(statement).stream(Jdbc.BiRowMapper.TO_ARRAY));
            if (immediate) {
                try (var stream = nested.getFirst()) {
                    assertSame(read, assertThrows(UncheckedSQLException.class, stream::toList).getCause());
                }
                verify(value).free();
            }
            return "one";
        });
        if (nestedDao) {
            // Neither this detached read nor a zero-argument nested query has an argument array.
            try (var outer = dao.streamBoundDatasets(value)) {
                assertEquals(List.of("one"), outer.toList().getFirst().getColumn(0));
            }
            verify(mockCallableStatement).setArray(1, value);
        } else {
            assertEquals(List.of("one"), dao.getPlainCells(Map.of("item", value)));
            verify(mockPreparedStatement).setArray(1, value);
        }
        // The second query has no input parameters. The same identity is now its own result.
        if (!immediate) {
            verify(value, never()).free();
            try (var stream = nested.getFirst()) {
                assertSame(read, assertThrows(UncheckedSQLException.class, stream::toList).getCause());
            }
        }
        verify(value).free();
        verify(statement).close();
    }

    @Test
    void aDeferredProcedureDatasetBorrowsTheInputLocatorUntilDelivery() throws SQLException {
        final java.sql.Blob input = mock(java.sql.Blob.class);
        stubSingleStringResultSet();
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.BLOB);
        when(mockResultSet.getObject(1)).thenReturn(input);
        when(input.length()).thenReturn(2L);
        when(input.getBytes(1, 2)).thenReturn(new byte[] { 65, 66 });
        try (var stream = dao.streamBoundDatasets(input)) {
            verify(mockCallableStatement, never()).execute();
            final Dataset result = stream.toList().getFirst();
            assertArrayEquals(new byte[] { 65, 66 }, result.<byte[]> getColumn(0).getFirst());
        }
        verify(input, never()).free();
        assertEquals("AB", JdbcUtil.blobToString(input));
        verify(input).free();
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void aNestedStreamFilterUsesItsOwnInputsDuringHasNext(final boolean withLabels, final boolean fail) throws SQLException {
        final java.sql.Blob value = mock(java.sql.Blob.class);
        final java.sql.PreparedStatement statement = mock(java.sql.PreparedStatement.class);
        final ResultSet rows = mock(ResultSet.class);
        final SQLException read = new SQLException("locator");
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(statement.getConnection()).thenReturn(mockConnection);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getMetaData()).thenReturn(mockResultSetMetaData);
        when(rows.getObject(1)).thenReturn(value);
        if (fail) {
            when(value.length()).thenThrow(read);
        }
        when(mockResultSet.getObject(1)).thenAnswer(invocation -> {
            final PreparedQuery query = new PreparedQuery(statement);
            final Jdbc.RowFilter filter = rs -> {
                assertArrayEquals(new byte[0], (byte[]) JdbcUtil.getColumnValue(rs, 1));
                return false;
            };
            try (var stream = withLabels ? query.stream((rs, labels) -> filter.test(rs), Jdbc.BiRowMapper.TO_ARRAY)
                    : query.stream(filter, rs -> new Object[0])) {
                // No row is mapped. The filter alone reads the nested statement's locator.
                final var iterator = com.landawn.abacus.util.stream.Stream.iteratorWithoutCloseWarning(stream);
                if (fail) {
                    assertSame(read, assertThrows(UncheckedSQLException.class, iterator::hasNext).getCause());
                } else {
                    assertFalse(iterator.hasNext());
                }
            }
            verify(value).free();
            return "one";
        });

        assertEquals(List.of("one"), dao.getPlainCells(Map.of("item", value)));
        verify(statement).close();
        verify(rows).close();
        verify(value).free();
    }

    @Test
    void aSetWithDuplicateKeysKeepsTheFirstOrdinaryRow() throws SQLException {
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("text");
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.INTEGER);
        when(mockResultSetMetaData.getColumnType(2)).thenReturn(Types.VARCHAR);
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn(1);
        when(mockResultSet.getObject(2)).thenReturn("first", "later");
        final java.util.SortedSet<OrderedRow> rows = dao.getSortedCells();
        assertEquals(1, rows.size());
        assertEquals(List.of(1, "first"), rows.getFirst());
    }

    @Test
    void skippingAnExternalOnlyHandlerAlsoSkipsItsRowInspection() throws SQLException {
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);

        assertEquals(0, dao.getNestedRow(false).inspections);
        when(mockResultSet.next()).thenReturn(true, false);
        assertEquals(1, dao.getExternalRow(false).inspections);
        verify(mockPreparedStatement, times(2)).executeQuery();
    }

    @Test
    void rowsAboveTheCacheLimitAreReturnedWithoutInspectingTheirCells() throws SQLException {
        final OutputCacheDao cached = JdbcUtil.createDao(OutputCacheDao.class, mockDataSource);
        stubSingleStringResultSet();
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockResultSet.next()).thenReturn(true, true, false, true, false);

        final List<CountingRow> large = cached.getLimitedCells();
        assertEquals(2, large.size());
        assertEquals(0, large.getFirst().inspections);
        assertEquals(0, large.getLast().inspections);
        // The same method must scan cells when its size bound permits a cache entry.
        assertEquals(1, cached.getLimitedCells().getFirst().inspections);
        verify(mockPreparedStatement, times(2)).executeQuery();
    }

    @Test
    void outputsWithLiveCursorCellsSkipCachingAndAreReleasedIfRejected() throws SQLException {
        final Array first = mock(Array.class);
        final Array second = mock(Array.class);
        final Array rejected = mock(Array.class);
        when(mockCallableStatement.getObject(2)).thenReturn(mockResultSet);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("items");
        when(mockResultSet.next()).thenReturn(true, false, true, false, true, false);
        when(mockResultSet.getObject(1)).thenReturn(first, second, rejected);

        try (var scope = JdbcUtil.openDaoCacheScope()) {
            for (final Array expected : List.of(first, second)) {
                final Dataset cursor = dao.getCursorOutputs(false).getOutParamValue(2);
                assertSame(expected, cursor.getColumn(0).getFirst());
                verify(expected, never()).free();
                expected.free();
            }
        }
        assertThrows(IllegalStateException.class, () -> dao.getCursorOutputs(true));
        verify(rejected).free();
        verify(mockCallableStatement, times(3)).execute();
    }

    @Test
    void executesProcedureAndReadsIndexedAndNamedOutputs() throws SQLException {
        final Jdbc.OutParamResult positional = dao.outputs();

        assertEquals(11, (Integer) positional.getOutParamValue(1));
        assertEquals("done", positional.getOutParamValue(2));
        verify(mockCallableStatement).registerOutParameter(1, Types.INTEGER);
        verify(mockCallableStatement).registerOutParameter(2, Types.VARCHAR);
        verify(mockCallableStatement).setFetchSize(17);
        verify(mockCallableStatement).setQueryTimeout(9);
        verify(mockCallableStatement).execute();
        verify(mockCallableStatement).close();
        verify(mockConnection).close();

        clearInvocations(mockConnection, mockCallableStatement);

        final Jdbc.OutParamResult named = dao.namedOutputs();

        assertEquals(11, (Integer) named.getOutParamValue("count"));
        assertEquals("done", named.getOutParamValue("message"));
        verify(mockCallableStatement).registerOutParameter("count", Types.INTEGER);
        verify(mockCallableStatement).registerOutParameter("message", Types.VARCHAR);
        verify(mockCallableStatement).execute();
        verify(mockCallableStatement).close();
        verify(mockConnection).close();
    }

    @Test
    void rejectsMixedNamedAndPositionalOutParametersAtCreation() {
        final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
                () -> JdbcUtil.createDao(MixedOutParameterProcedureDao.class, mockDataSource));
        assertTrue(ex.getMessage().contains("Cannot mix named and positional @OutParameter"), ex.getMessage());
    }

    interface MixedOutParameterProcedureDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, MixedOutParameterProcedureDao> {
        @Query(value = "{call sample(?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 1, sqlType = Types.INTEGER)
        @OutParameter(name = "message", sqlType = Types.VARCHAR)
        Jdbc.OutParamResult outputs() throws SQLException;
    }

    // Regression: a zero-argument procedure whose named markers are all OUT parameters (registered by name through
    // @OutParameter) failed DAO creation with "Missing bindings", although the same markers were accepted as soon as
    // the procedure had one or more IN parameters.
    @Test
    void zeroArgNamedProcedureWithOnlyOutParametersIsAccepted() throws SQLException {
        final NamedOutputsProcedureDao namedOutputsDao = JdbcUtil.createDao(NamedOutputsProcedureDao.class, mockDataSource);
        clearInvocations(mockConnection, mockCallableStatement);

        final Jdbc.OutParamResult outputs = namedOutputsDao.outputs();

        assertEquals("done", outputs.getOutParamValue("message"));
        verify(mockConnection).prepareCall("{call sample(:message)}");
        verify(mockCallableStatement).registerOutParameter("message", Types.VARCHAR);
        verify(mockCallableStatement).execute();
        verify(mockCallableStatement).close();
    }

    interface NamedOutputsProcedureDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, NamedOutputsProcedureDao> {
        @Query(value = "{call sample(:message)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(name = "message", sqlType = Types.VARCHAR)
        Jdbc.OutParamResult outputs() throws SQLException;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void queryAllMapsDatasetsAndOptionallyReturnsOutputs(final boolean withOutputs) throws SQLException {
        when(mockCallableStatement.execute()).thenReturn(true);
        when(mockCallableStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("value");
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.INTEGER);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(7);
        final List<Dataset> results;

        if (withOutputs) {
            final Tuple2<List<Dataset>, Jdbc.OutParamResult> result = dao.datasetsWithOutputs();
            results = result._1;
            assertEquals(11, (Integer) result._2.getOutParamValue(1));
            assertEquals("done", result._2.getOutParamValue(2));
        } else {
            results = dao.datasets();
        }

        assertEquals(1, results.size());
        assertEquals(List.of("value"), results.get(0).columnNames());
        assertEquals(List.of(7), results.get(0).getColumn(0));
        verify(mockResultSet).close();
        verify(mockCallableStatement).close();
        verify(mockConnection).close();
    }

    @ParameterizedTest
    @EnumSource(Binding.class)
    void procedureInputsHonorBindingMode(final Binding binding) throws SQLException {
        final Jdbc.OutParamResult result = switch (binding) {
            case NAMED -> dao.namedInputs(7, "seven");
            case POSITIONAL -> dao.positionalInputs(7, "seven");
            case COLLECTION -> dao.collectionInputs(List.of(7, "seven"));
            case ARRAY -> dao.arrayInputs(new Object[] { 7, "seven" });
        };

        assertTrue(result.getOutParamValues().isEmpty());
        if (binding == Binding.NAMED) {
            verify(mockCallableStatement).setInt("left", 7);
            verify(mockCallableStatement).setString("right", "seven");
        } else {
            verify(mockCallableStatement).setInt(1, 7);
            verify(mockCallableStatement).setString(2, "seven");
        }
        verify(mockCallableStatement).execute();
        verify(mockCallableStatement).close();
        verify(mockConnection).close();
    }

    @Test
    void collectionAsSingleParameterBindsScalarProcedureInput() throws SQLException {
        final Jdbc.OutParamResult result = dao.singleInput(7);

        assertTrue(result.getOutParamValues().isEmpty());
        verify(mockCallableStatement).setInt(1, 7);
        verify(mockCallableStatement).execute();
        verify(mockCallableStatement).close();
        verify(mockConnection).close();
    }

    @Test
    void procedureFragmentParametersBindByPosition() throws SQLException {
        final Jdbc.OutParamResult result = dao.positionalWithFragment("?", 7, "seven");

        assertTrue(result.getOutParamValues().isEmpty());
        verify(mockCallableStatement).setInt(1, 7);
        verify(mockCallableStatement).setString(2, "seven");
        verify(mockCallableStatement).execute();
        verify(mockCallableStatement).close();
        verify(mockConnection).close();
    }

    interface MappedTimeDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, MappedTimeDao> {
        @SqlScript(id = "mappedClock")
        String MAPPED_CLOCK = "{call sample(:now, {other})}";

        @Query(id = "mappedClock", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true, fragmentsContainNamedParameters = true)
        Jdbc.OutParamResult mapped(@SqlFragment("other") String other) throws SQLException;

        @Query(value = MAPPED_CLOCK, procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true, fragmentsContainNamedParameters = true)
        Jdbc.OutParamResult inline(@SqlFragment("other") String other) throws SQLException;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void procedureFragmentsPreserveStaticAndDynamicTimeBindings(final boolean mapped) throws SQLException {
        final MappedTimeDao calls = JdbcUtil.createDao(MappedTimeDao.class, mockDataSource);
        if (mapped) {
            calls.mapped(":sysTime");
            verify(mockConnection).prepareCall("{call sample(?, ?)}");
        } else {
            calls.inline(":sysTime");
            verify(mockConnection).prepareCall("{call sample(:now, :sysTime)}");
        }

        final ArgumentCaptor<Timestamp> now = ArgumentCaptor.forClass(Timestamp.class);
        verify(mockCallableStatement).setTimestamp(org.mockito.ArgumentMatchers.eq("now"), now.capture());
        verify(mockCallableStatement).setTimestamp("sysTime", now.getValue());
        verify(mockCallableStatement).execute();
    }

    @Test
    void listAllMapsScalarResultSets() throws SQLException {
        stubSingleStringResultSet();

        final List<List<String>> results = dao.allScalarLists();

        assertEquals(List.of(List.of("one")), results);
        verify(mockResultSet).close();
        verify(mockCallableStatement).close();
        verify(mockConnection).close();
    }

    @Test
    void listAllMapsScalarResultSetsAndReturnsOutputs() throws SQLException {
        stubSingleStringResultSet();

        final Tuple2<List<List<String>>, Jdbc.OutParamResult> result = dao.allScalarListsWithOutputs();

        assertEquals(List.of(List.of("one")), result._1);
        assertEquals(11, (Integer) result._2.getOutParamValue(1));
        verify(mockResultSet).close();
        verify(mockCallableStatement).close();
        verify(mockConnection).close();
    }

    @Test
    void streamAllMapsDatasets() throws SQLException {
        stubSingleStringResultSet();

        final List<Dataset> results;
        try (com.landawn.abacus.util.stream.Stream<Dataset> stream = dao.streamDatasets()) {
            results = stream.toList();
        }

        assertEquals(1, results.size());
        assertEquals(List.of("value"), results.get(0).columnNames());
        assertEquals(List.of("one"), results.get(0).getColumn(0));
        verify(mockResultSet).close();
        verify(mockCallableStatement).close();
        verify(mockConnection).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void queryMapsDatasetAndReturnsOutputs(final boolean declareObject) throws SQLException {
        stubSingleStringResultSet();

        final Tuple2<?, Jdbc.OutParamResult> result = declareObject ? dao.objectWithOutputs() : dao.datasetWithOutputs();
        final Dataset data = assertInstanceOf(Dataset.class, result._1);
        assertEquals(List.of("value"), data.columnNames());
        assertEquals(List.of("one"), data.getColumn(0));
        assertEquals(11, (Integer) result._2.getOutParamValue(1));
        verify(mockResultSet).close();
        verify(mockCallableStatement).close();
        verify(mockConnection).close();
    }

    @Test
    void listMapsScalarsAndReturnsOutputs() throws SQLException {
        stubSingleStringResultSet();

        final Tuple2<List<String>, Jdbc.OutParamResult> result = dao.scalarsWithOutputs();

        assertEquals(List.of("one"), result._1);
        assertEquals(11, (Integer) result._2.getOutParamValue(1));
        verify(mockResultSet).close();
        verify(mockCallableStatement).close();
        verify(mockConnection).close();
    }

    private void stubSingleStringResultSet() throws SQLException {
        when(mockCallableStatement.execute()).thenReturn(true);
        when(mockCallableStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockCallableStatement.getMoreResults(java.sql.Statement.KEEP_CURRENT_RESULT)).thenReturn(false);
        when(mockCallableStatement.getMoreResults()).thenReturn(false);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("value");
        when(mockResultSetMetaData.getColumnType(1)).thenReturn(Types.VARCHAR);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getString(1)).thenReturn("one");
        when(mockResultSet.getObject(1)).thenReturn("one");
    }

    private enum Binding {
        NAMED, POSITIONAL, COLLECTION, ARRAY
    }

    public static final class CountingRow extends java.util.LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1L;
        int inspections;

        @Override
        public java.util.Collection<Object> values() {
            inspections++;
            return super.values();
        }
    }

    interface OutputCacheDao extends ReadOnlyDao<DaoImplQueryContractIntegrationTest.ReviewRow, OutputCacheDao> {
        @CacheResult(enabled = true, serialization = CacheSerialization.NONE)
        @Query(value = "SELECT value FROM sample", op = QueryOperation.findFirst)
        FailingRow getFailingRow() throws SQLException;

        @CacheResult(enabled = true, serialization = CacheSerialization.NONE)
        @Query(value = "SELECT :item AS value", op = QueryOperation.findFirst)
        FailingRow getFailingRow(Map<String, Object> bindings) throws SQLException;

        @CacheResult(enabled = true, serialization = CacheSerialization.NONE)
        @Query(value = "SELECT value FROM sample", op = QueryOperation.list)
        List<Object> getSharedCells() throws SQLException;

        @CacheResult(enabled = true, maxSize = 1, serialization = CacheSerialization.NONE)
        @Query(value = "SELECT value FROM sample", op = QueryOperation.list)
        List<CountingRow> getLimitedCells() throws SQLException;

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        @Query(value = "SELECT value FROM sample", op = QueryOperation.list)
        List<Object> getJsonCells() throws SQLException;

        Jdbc.Handler<OutputCacheDao> CHECK_HANDLES = Jdbc.HandlerFactory.createForAfterInvoke((result, proxy, args, signature) -> {
            if (result != null && Boolean.TRUE.equals(args[0])) {
                throw new IllegalStateException("rejected");
            }
        });

        @Handler(qualifier = "CHECK_HANDLES")
        @CacheResult(enabled = true, serialization = CacheSerialization.NONE)
        default Object getSeveralHandles(final boolean reject, final int count) throws SQLException {
            try (CallableQuery query = JdbcUtil.prepareCallableQuery(dataSource(), "{call sample(?)}").registerOutParameter(1, Types.ARRAY)) {
                final Jdbc.BiResultExtractor<String> extractor = (rs, labels) -> "value";
                return count == 2 ? query.query2ResultSetsAndGetOutParameters(extractor, extractor)
                        : query.query3ResultSetsAndGetOutParameters(extractor, extractor, extractor);
            }
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.NONE)
        default Object getLiveRows(final int count, final int withHandle) throws SQLException {
            try (CallableQuery query = JdbcUtil.prepareCallableQuery(dataSource(), "{call sample(?)}").registerOutParameter(1, Types.INTEGER)) {
                final Jdbc.BiResultExtractor<Object> live = (rs, labels) -> rs.next() ? List.of(List.of(rs.getSQLXML(1))) : List.of();
                final Jdbc.BiResultExtractor<Object> detached = (rs, labels) -> List.of("plain");
                final var first = withHandle == 1 ? live : detached;
                final var second = withHandle == 2 ? live : detached;
                return count == 2 ? query.query2ResultSetsAndGetOutParameters(first, second)
                        : query.query3ResultSetsAndGetOutParameters(first, second, withHandle == 3 ? live : detached);
            }
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Tuple3<List<Long>, List<Double>, Jdbc.OutParamResult> getTwoResults() throws SQLException {
            try (CallableQuery query = JdbcUtil.prepareCallableQuery(dataSource(), "{call sample(?)}").registerOutParameter(1, Types.VARBINARY)) {
                return query.query2ResultSetsAndGetOutParameters((rs, labels) -> List.of(1L), (rs, labels) -> List.of(2.5));
            }
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Tuple4<List<Long>, List<Double>, List<List<Long>>, Jdbc.OutParamResult> getThreeResults() throws SQLException {
            try (CallableQuery query = JdbcUtil.prepareCallableQuery(dataSource(), "{call sample(?)}").registerOutParameter(1, Types.VARBINARY)) {
                return query.query3ResultSetsAndGetOutParameters((rs, labels) -> List.of(1L), (rs, labels) -> List.of(2.5),
                        (rs, labels) -> List.of(List.of(3L)));
            }
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Object getJson(final boolean tuple) throws SQLException {
            return outputs(tuple);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default Object getKryo(final boolean tuple) throws SQLException {
            return outputs(tuple);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Tuple2<?, Jdbc.OutParamResult> getJsonRows(final String shape) throws SQLException {
            try (CallableQuery query = JdbcUtil.prepareCallableQuery(dataSource(), "{call sample(?)}").registerOutParameter(1, Types.INTEGER)) {
                return switch (shape) {
                    case "list" -> query.listAndGetOutParameters(String.class);
                    case "lists" -> query.listAllResultSetsAndGetOutParameters(String.class);
                    case "datasets" -> query.queryAllResultSetsAndGetOutParameters();
                    case "none" -> query.queryAndGetOutParameters();
                    default -> throw new AssertionError(shape);
                };
            }
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Tuple2<List<Long>, Jdbc.OutParamResult> getRows() throws SQLException {
            try (CallableQuery query = JdbcUtil.prepareCallableQuery(dataSource(), "{call sample(?)}").registerOutParameter(1, Types.INTEGER)) {
                return query.listAndGetOutParameters(Long.class);
            }
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Tuple2<List<List<Long>>, Jdbc.OutParamResult> getResultSets() throws SQLException {
            try (CallableQuery query = JdbcUtil.prepareCallableQuery(dataSource(), "{call sample(?)}").registerOutParameter(1, Types.INTEGER)) {
                return query.listAllResultSetsAndGetOutParameters(Long.class);
            }
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Jdbc.OutParamResult getOtherOutputs() throws SQLException {
            try (CallableQuery query = JdbcUtil.prepareCallableQuery(dataSource(), "{call sample(?, ?)}")
                    .registerOutParameter(1, Types.OTHER)
                    .registerOutParameter(2, Types.OTHER)) {
                return query.executeAndGetOutParameters();
            }
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Jdbc.OutParamResult getDateAndTime() throws SQLException {
            try (CallableQuery query = JdbcUtil.prepareCallableQuery(dataSource(), "{call sample(?, ?)}")
                    .registerOutParameter(1, Types.DATE)
                    .registerOutParameter(2, Types.TIME)) {
                return query.executeAndGetOutParameters();
            }
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Optional<Jdbc.OutParamResult> getOptionalOutputs() throws SQLException {
            return Optional.of((Jdbc.OutParamResult) outputs(false));
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.KRYO)
        default Optional<Jdbc.OutParamResult> getKryoOptionalOutputs() throws SQLException {
            return Optional.of((Jdbc.OutParamResult) outputs(false));
        }

        private Object outputs(final boolean tuple) throws SQLException {
            try (CallableQuery query = JdbcUtil.prepareCallableQuery(dataSource(), "{call sample(?, ?)}")
                    .registerOutParameter(1, Types.VARBINARY)
                    .registerOutParameter(2, Types.TIMESTAMP)) {
                return tuple ? query.queryAndGetOutParameters() : query.executeAndGetOutParameters();
            }
        }
    }

    interface ProcedureDao extends Dao<DaoImplQueryContractIntegrationTest.ReviewRow, ProcedureDao> {
        Jdbc.Handler<ProcedureDao> REPLACE_ARGUMENT = Jdbc.HandlerFactory.createForAfterInvoke((result, proxy, args, signature) -> {
            if (result != null) {
                args[0] = args[0] == null ? result : null;
                throw new IllegalStateException("rejected");
            }
        });

        @Handler(qualifier = "REPLACE_ARGUMENT")
        default Jdbc.OutParamResult getOrReturnHandles(final Jdbc.OutParamResult input) throws SQLException {
            return input == null ? getHandles(false) : input;
        }

        @Handler(qualifier = "REPLACE_ARGUMENT")
        default Jdbc.OutParamResult getBorrowedOutput(final Array input) throws SQLException {
            return getHandles(false);
        }

        @Query(value = "SELECT :item AS value", op = QueryOperation.findFirst)
        FailingRow getFailingRow(Map<String, Object> bindings) throws SQLException;

        @Handler(qualifier = "REPLACE_ARGUMENT")
        @Query(value = "SELECT :item AS value", op = QueryOperation.queryForSingle)
        Object getNamedCell(Map<String, Object> bindings) throws SQLException;

        @Handler(qualifier = "REPLACE_ARGUMENT")
        @Query(value = "SELECT :item AS value", op = QueryOperation.list)
        List<Object> getNamedCells(Map<String, Object> bindings) throws SQLException;

        @Transactional
        @Query(value = "SELECT :item AS value", op = QueryOperation.list)
        List<Object> getTransactionalCells(Map<String, Object> bindings) throws SQLException;

        Jdbc.Handler<ProcedureDao> EDIT_ROW = Jdbc.HandlerFactory.createForAfterInvoke((result, proxy, args, signature) -> {
            if (result instanceof final FailingRow row) {
                row.put("value", ((Map<?, ?>) args[0]).get("replacement"));
            }
        });

        @Handler(qualifier = "EDIT_ROW")
        @Query(value = "SELECT :item AS value", op = QueryOperation.findFirst)
        FailingRow getEditableRow(Map<String, Object> bindings) throws SQLException;

        @Transactional
        @Query(value = "SELECT :item AS value", op = QueryOperation.findFirst)
        FailingRow getTransactionalRow(Map<String, Object> bindings) throws SQLException;

        @Handler(qualifier = "EDIT_ROW")
        @Query(value = "SELECT :item AS value", op = QueryOperation.list)
        List<FailingRow> getFailingRows(Map<String, Object> bindings) throws SQLException;

        @Handler(qualifier = "EDIT_ROW")
        @Query(value = "SELECT :item AS value, sample.* FROM sample", op = QueryOperation.list)
        List<BrokenList> getBrokenLists(Map<String, Object> bindings) throws SQLException;

        @Handler(qualifier = "EDIT_ROW")
        @Query(value = "SELECT ? AS value FROM sample", op = QueryOperation.list)
        BrokenRows<Object[]> getOuterRows(Object input) throws SQLException;

        @Handler(qualifier = "EDIT_ROW")
        @Query(value = "SELECT ? AS value FROM sample", op = QueryOperation.list)
        BrokenValues<Object> getOuterValues(Object input) throws SQLException;

        @Query(value = "SELECT :item AS value FROM sample", op = QueryOperation.list)
        List<Object> getPlainCells(Map<String, Object> bindings) throws SQLException;

        @Query(value = "SELECT ? AS value UNION ALL SELECT ? AS value", op = QueryOperation.list)
        List<Object> getTwoInputs(List<Object> bindings) throws SQLException;

        @Query("SELECT :item AS value, 1 AS later")
        com.landawn.abacus.util.stream.Stream<Object[]> streamCells(Map<String, Object> bindings);

        @Query("SELECT first_value, second_value FROM sample")
        com.landawn.abacus.util.stream.Stream<Object[]> streamUnboundCells();

        @Query(value = "SELECT ? AS value", op = QueryOperation.list)
        java.util.SortedSet<Object> getSortedValues(Object input) throws SQLException;

        @Query(value = "SELECT ? AS value", op = QueryOperation.list)
        java.util.SortedSet<Object[]> getSortedRows(Object input) throws SQLException;

        @Query(value = "SELECT sort_key, xml FROM sample", op = QueryOperation.list)
        java.util.SortedSet<OrderedRow> getSortedCells() throws SQLException;

        @Handler(qualifier = "REPLACE_ARGUMENT")
        @Query(value = "SELECT ? AS value", op = QueryOperation.queryForSingle)
        Object getListInput(List<Object> bindings) throws SQLException;

        @Handler(qualifier = "REPLACE_ARGUMENT")
        @Query(value = "SELECT ? AS value", op = QueryOperation.queryForSingle)
        Object getArrayInput(Object[] bindings) throws SQLException;

        @Handler(qualifier = "REPLACE_ARGUMENT")
        @Query(value = "SELECT :item AS value", op = QueryOperation.queryForSingle)
        Object getRecordInput(ItemInput bindings) throws SQLException;

        @Handler(qualifier = "REPLACE_ARGUMENT")
        @Query(value = "SELECT :item AS value", op = QueryOperation.queryForSingle)
        Object getBeanInput(ItemBean bindings) throws SQLException;

        @Handler(qualifier = "REPLACE_ARGUMENT")
        @Query(value = "SELECT :item AS value", op = QueryOperation.queryForSingle)
        Object getBoundCell(@Bind("item") Object input) throws SQLException;

        @Handler(qualifier = "REPLACE_ARGUMENT")
        @Query(value = "SELECT ? AS value", op = QueryOperation.queryForSingle)
        Object getPositionalCell(Object input) throws SQLException;

        @Handler(qualifier = "REPLACE_ARGUMENT")
        @Query(value = "{call sample(?, ?)}", procedure = true)
        @OutParameter(name = "response", sqlType = Types.ARRAY)
        Jdbc.OutParamResult getEchoedOutput(@Bind("item") Object input) throws SQLException;

        Jdbc.Handler<ProcedureDao> CHECK_OUTPUTS = Jdbc.HandlerFactory.createForAfterInvoke((result, proxy, args, signature) -> {
            if (result != null && Boolean.TRUE.equals(args[0])) {
                throw new IllegalStateException("rejected");
            }
        });

        @Query(value = "{call sample(?)}", procedure = true)
        @OutParameter(position = 1, sqlType = Types.INTEGER)
        Jdbc.OutParamResult getScalarOutput() throws SQLException;

        @Query(value = "{call sample(?)}", procedure = true)
        @OutParameter(position = 1, sqlType = Types.REF)
        Jdbc.OutParamResult getReference() throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        default CountingRow getNestedRow(final boolean reject) throws SQLException {
            return getExternalRow(reject);
        }

        @Handler(qualifier = "CHECK_OUTPUTS", externalCallsOnly = true)
        @Query(value = "SELECT ? AS value", op = QueryOperation.findFirst)
        CountingRow getExternalRow(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "{call sample(?, ?)}", procedure = true)
        @OutParameter(position = 2, sqlType = Types.REF_CURSOR)
        Jdbc.OutParamResult getCursorOutputs(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "{call sample(?, ?, ?)}", procedure = true)
        @OutParameter(position = 2, sqlType = Types.ARRAY)
        @OutParameter(position = 3, sqlType = Types.SQLXML)
        Jdbc.OutParamResult getHandles(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "{call sample(?, ?, ?)}", procedure = true)
        @OutParameter(position = 2, sqlType = Types.ARRAY)
        @OutParameter(position = 3, sqlType = Types.SQLXML)
        Tuple2<Dataset, Jdbc.OutParamResult> getDatasetAndHandles(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "{call sample(?, ?, ?)}", procedure = true, op = QueryOperation.queryAll)
        @OutParameter(position = 2, sqlType = Types.ARRAY)
        @OutParameter(position = 3, sqlType = Types.SQLXML)
        Tuple2<List<Dataset>, Jdbc.OutParamResult> getAllDatasetsAndHandles(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "{call sample(?)}", procedure = true)
        Dataset getDataset(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "{call sample(?)}", procedure = true, op = QueryOperation.queryForSingle)
        Object getCell(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "{call sample(?)}", procedure = true, op = QueryOperation.queryForUnique)
        u.Nullable<Object> getNullableCell(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "{call sample(?)}", procedure = true, op = QueryOperation.findFirst)
        Map<String, Object> getMapRow(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "{call sample(?)}", procedure = true, op = QueryOperation.findOnlyOne)
        Object[] getArrayRow(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "SELECT ? AS value", op = QueryOperation.queryForSingle)
        Object getSelectedCell(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "SELECT ? AS value", op = QueryOperation.findFirst)
        Map<String, Object> getSelectedMap(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "SELECT ? AS value", op = QueryOperation.list)
        List<Object> getSelectedList(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "SELECT ? AS value", op = QueryOperation.list)
        Set<Object> getSelectedSet(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query("SELECT ? AS value")
        Dataset getSelectedDataset(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "SELECT ? AS value", op = QueryOperation.findOnlyOne)
        u.Optional<Map<String, Object>> getOptionalMap(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "SELECT ? AS value", op = QueryOperation.findFirst)
        u.Optional<Object> getOptionalCell(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "SELECT ? AS value WHERE ? IS NOT NULL", op = QueryOperation.queryForSingle)
        Object getInputCell(boolean reject, Object input) throws SQLException;

        Jdbc.Handler<ProcedureDao> REPLACE_CELL = Jdbc.HandlerFactory.createForAfterInvoke((result, proxy, args, signature) -> {
            if (result instanceof final Jdbc.OutParamResult outputs) {
                outputs.<Dataset> getOutParamValue(2).set(0, 0, args[0]);
            } else if (result instanceof final List<?> rows) {
                ((Object[]) rows.getFirst())[0] = args[0];
            } else {
                return;
            }
            throw new IllegalStateException("replaced");
        });

        @Handler(qualifier = "REPLACE_CELL")
        @Query(value = "{call sample(?, ?)}", procedure = true)
        @OutParameter(position = 2, sqlType = Types.REF_CURSOR)
        Jdbc.OutParamResult getEditableCursor(Object replacement) throws SQLException;

        @Handler(qualifier = "REPLACE_CELL")
        @Query(value = "{call sample(?)}", procedure = true, op = QueryOperation.list)
        List<Object[]> getEditableRows(Object replacement) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "{call sample(?)}", procedure = true, op = QueryOperation.queryAll)
        List<Dataset> getDatasets(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "{call sample(?, ?, ?)}", procedure = true, op = QueryOperation.list)
        @OutParameter(position = 2, sqlType = Types.ARRAY)
        @OutParameter(position = 3, sqlType = Types.SQLXML)
        Tuple2<List<Object>, Jdbc.OutParamResult> getRowsAndHandles(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "{call sample(?, ?, ?)}", procedure = true, op = QueryOperation.listAll)
        @OutParameter(position = 2, sqlType = Types.ARRAY)
        @OutParameter(position = 3, sqlType = Types.SQLXML)
        Tuple2<List<List<Object>>, Jdbc.OutParamResult> getAllRowsAndHandles(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "{call sample(?)}", procedure = true, op = QueryOperation.list)
        List<Object> getRows(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "{call sample(?)}", procedure = true, op = QueryOperation.listAll)
        List<List<Object>> getAllRows(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "{call sample(?)}", procedure = true, op = QueryOperation.list)
        List<Object[]> getArrayRows(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "{call sample(?)}", procedure = true, op = QueryOperation.listAll)
        List<List<List<Object>>> getListRows(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        @Query(value = "{call sample(?, ?)}", procedure = true, op = QueryOperation.list)
        @OutParameter(position = 2, sqlType = Types.INTEGER)
        Tuple2<List<Map<String, Object>>, Jdbc.OutParamResult> getMapRows(boolean reject) throws SQLException;

        @Handler(qualifier = "CHECK_OUTPUTS")
        default Tuple2<Dataset, Jdbc.OutParamResult> combine(final boolean reject, final Dataset caller) throws SQLException {
            return com.landawn.abacus.util.Tuple.of(caller, getHandles(false));
        }

        @Handler(qualifier = "CHECK_OUTPUTS")
        default Jdbc.OutParamResult returnOutputs(final boolean reject, final Jdbc.OutParamResult outputs) {
            return outputs;
        }

        @Handler(qualifier = "CHECK_OUTPUTS")
        default u.Nullable<Optional<Jdbc.OutParamResult>> wrapOutputs(final boolean reject, final Optional<Jdbc.OutParamResult> outputs) throws SQLException {
            return u.Nullable.of(outputs.isPresent() ? outputs : Optional.of(getHandles(false)));
        }

        @Query(value = "{call sample(?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, fetchSize = 17, queryTimeoutSeconds = 9)
        @OutParameter(position = 1, sqlType = Types.INTEGER)
        @OutParameter(position = 2, sqlType = Types.VARCHAR)
        Jdbc.OutParamResult outputs() throws SQLException;

        @Query(value = "{call sample(?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(name = "count", sqlType = Types.INTEGER)
        @OutParameter(name = "message", sqlType = Types.VARCHAR)
        Jdbc.OutParamResult namedOutputs() throws SQLException;

        @Query(value = "{call sample()}", procedure = true, op = QueryOperation.queryAll)
        List<Dataset> datasets() throws SQLException;

        @Query(value = "{call sample(?, ?)}", procedure = true, op = QueryOperation.queryAll)
        @OutParameter(position = 1, sqlType = Types.INTEGER)
        @OutParameter(position = 2, sqlType = Types.VARCHAR)
        Tuple2<List<Dataset>, Jdbc.OutParamResult> datasetsWithOutputs() throws SQLException;

        @Query(value = "{call sample()}", procedure = true, op = QueryOperation.listAll)
        List<List<String>> allScalarLists() throws SQLException;

        @Query(value = "{call sample()}", procedure = true, op = QueryOperation.listAll)
        @OutParameter(position = 1, sqlType = Types.INTEGER)
        Tuple2<List<List<String>>, Jdbc.OutParamResult> allScalarListsWithOutputs() throws SQLException;

        @Query(value = "{call sample()}", procedure = true, op = QueryOperation.streamAll)
        com.landawn.abacus.util.stream.Stream<Dataset> streamDatasets();

        @Query(value = "{call sample(?)}", procedure = true, op = QueryOperation.streamAll)
        com.landawn.abacus.util.stream.Stream<Dataset> streamBoundDatasets(Object input);

        @Query(value = "{call sample()}", procedure = true, op = QueryOperation.query)
        @OutParameter(position = 1, sqlType = Types.INTEGER)
        Tuple2<Dataset, Jdbc.OutParamResult> datasetWithOutputs() throws SQLException;

        @Query(value = "{call sample()}", procedure = true, op = QueryOperation.query)
        @OutParameter(position = 1, sqlType = Types.INTEGER)
        Tuple2<Object, Jdbc.OutParamResult> objectWithOutputs() throws SQLException;

        @Query(value = "{call sample()}", procedure = true, op = QueryOperation.list)
        @OutParameter(position = 1, sqlType = Types.INTEGER)
        Tuple2<List<String>, Jdbc.OutParamResult> scalarsWithOutputs() throws SQLException;

        @Query(value = "{call bind_values(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, collectionAsSingleParameter = true)
        Jdbc.OutParamResult singleInput(int value) throws SQLException;

        @Query(value = "{call bind_values({column}, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        Jdbc.OutParamResult positionalWithFragment(@SqlFragment("column") String column, int first, String second) throws SQLException;

        @Query(value = "{call bind_values(?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        Jdbc.OutParamResult namedInputs(@Bind("left") int first, @Bind("right") String second) throws SQLException;

        @Query(value = "{call bind_values(?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        Jdbc.OutParamResult positionalInputs(int first, String second) throws SQLException;

        @Query(value = "{call bind_values(?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        Jdbc.OutParamResult collectionInputs(List<Object> values) throws SQLException;

        @Query(value = "{call bind_values(?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        Jdbc.OutParamResult arrayInputs(Object[] values) throws SQLException;
    }

    // ---- Procedure system-time parameter binding validation ----

    interface DuplicateNamedProcedureDao extends Dao<ReviewRow, DuplicateNamedProcedureDao> {
        @Query(value = "{call p(:a, :b)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        Jdbc.OutParamResult run(@Bind("a") String first, @Bind("a") String second) throws SQLException;
    }

    interface DuplicatePositionalProcedureDao extends Dao<ReviewRow, DuplicatePositionalProcedureDao> {
        @Query(value = "{call p(?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        Jdbc.OutParamResult run(@Bind("a") String first, @Bind("a") String second) throws SQLException;
    }

    interface SingleReservedBindProcedureDao extends Dao<ReviewRow, SingleReservedBindProcedureDao> {
        @Query(value = "{call p(:now)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(@Bind("now") Timestamp now) throws SQLException;
    }

    interface MultiReservedNowBindProcedureDao extends Dao<ReviewRow, MultiReservedNowBindProcedureDao> {
        @Query(value = "{call p(:now, :a)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(@Bind("now") Timestamp now, @Bind("a") String a) throws SQLException;
    }

    interface MultiReservedSysDateBindProcedureDao extends Dao<ReviewRow, MultiReservedSysDateBindProcedureDao> {
        @Query(value = "{call p(:a, :sysDate)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(@Bind("a") String a, @Bind("sysDate") java.sql.Date sysDate) throws SQLException;
    }

    interface NoInjectionProcedureDao extends Dao<ReviewRow, NoInjectionProcedureDao> {
        @Query(value = "{call p(:now)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        Jdbc.OutParamResult runSingle(@Bind("now") Timestamp now) throws SQLException;

        @Query(value = "{call p(:sysTime, :a)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        Jdbc.OutParamResult runMulti(@Bind("sysTime") Timestamp sysTime, @Bind("a") String a) throws SQLException;
    }

    interface InjectionWithOtherBindsProcedureDao extends Dao<ReviewRow, InjectionWithOtherBindsProcedureDao> {
        @Query(value = "{call p(:now, :a)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult runSingle(@Bind("a") String a) throws SQLException;

        @Query(value = "{call p(:a, :b, :sysTime)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult runMulti(@Bind("a") String a, @Bind("b") String b) throws SQLException;
    }

    interface PositionalReservedNameProcedureDao extends Dao<ReviewRow, PositionalReservedNameProcedureDao> {
        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(@Bind("now") Timestamp now) throws SQLException;
    }

    @Nested
    class SysTimeBindTests {
        @Test
        void singleParameterProcedureBindingReservedSysTimeIsRejected() {
            final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
                    () -> JdbcUtil.createDao(SingleReservedBindProcedureDao.class, mockDataSource));
            assertTrue(ex.getMessage().contains("injectCurrentTimeParameters"), ex.getMessage());
            assertTrue(ex.getMessage().contains("run"), ex.getMessage());
        }

        @SuppressWarnings({ "rawtypes", "unchecked" })
        @Test
        void multiParameterProcedureBindingReservedSysTimeIsRejected() {
            for (final Class<?> daoClass : new Class<?>[] { MultiReservedNowBindProcedureDao.class, MultiReservedSysDateBindProcedureDao.class }) {
                final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
                        () -> JdbcUtil.createDao((Class) daoClass, mockDataSource), daoClass.getSimpleName());
                assertTrue(ex.getMessage().contains("injectCurrentTimeParameters"), ex.getMessage());
            }
        }

        @Test
        void reservedSysTimeBindWithoutInjectionIsAcceptedAndBindsTheCallerValue() throws SQLException {
            final NoInjectionProcedureDao localDao = JdbcUtil.createDao(NoInjectionProcedureDao.class, mockDataSource);
            clearInvocations(mockCallableStatement);
            final Timestamp ts = Timestamp.valueOf("2001-02-03 04:05:06");

            localDao.runSingle(ts);
            verify(mockCallableStatement).setTimestamp("now", ts);
            verify(mockCallableStatement).execute();
            clearInvocations(mockCallableStatement);

            localDao.runMulti(ts, "x");
            verify(mockCallableStatement).setTimestamp("sysTime", ts);
            verify(mockCallableStatement).setString("a", "x");
            verify(mockCallableStatement).execute();
        }

        @Test
        void injectionWithOtherBindNamesIsAcceptedAndInjectsTheCurrentTime() throws SQLException {
            final InjectionWithOtherBindsProcedureDao localDao = JdbcUtil.createDao(InjectionWithOtherBindsProcedureDao.class, mockDataSource);
            clearInvocations(mockCallableStatement);

            localDao.runSingle("x");
            verify(mockCallableStatement).setString("a", "x");
            verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
            clearInvocations(mockCallableStatement);

            localDao.runMulti("x", "y");
            verify(mockCallableStatement).setString("a", "x");
            verify(mockCallableStatement).setString("b", "y");
            verify(mockCallableStatement).setTimestamp(eq("sysTime"), any(Timestamp.class));
        }

        @Test
        void positionalProcedureWithReservedBindNameIsAcceptedUnderInjection() throws SQLException {
            final PositionalReservedNameProcedureDao localDao = JdbcUtil.createDao(PositionalReservedNameProcedureDao.class, mockDataSource);
            clearInvocations(mockCallableStatement);
            final Timestamp ts = Timestamp.valueOf("2001-02-03 04:05:06");

            localDao.run(ts);
            verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
            verify(mockCallableStatement).setTimestamp("now", ts);
            verify(mockCallableStatement).execute();
        }

        @Test
        void twoProcedureArgumentsCannotSetTheSameDriverParameter() {
            for (final Class<? extends Dao<?, ?>> type : List.of(DuplicateNamedProcedureDao.class, DuplicatePositionalProcedureDao.class)) {
                final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(type, mockDataSource));
                assertTrue(failure.getMessage().contains("same named parameter"), failure.getMessage());
            }
        }
    }

    // ---- Procedure system-time positional input & variable-width batch validation ----

    public static final class HandlerVisibleArgument implements Jdbc.Handler<DaoBase<?, ?>> {
        static volatile Object afterArgument;

        @Override
        public void afterInvoke(final Object result, final DaoBase<?, ?> proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            afterArgument = args[0];
            if (args[0] instanceof final Set<?> inputs) {
                @SuppressWarnings("unchecked")
                final Set<String> strings = (Set<String>) inputs;
                strings.add("after");
            }
        }
    }

    @Handler(impl = HandlerVisibleArgument.class, filter = "run")
    interface TrailingNowSetDao extends Dao<ReviewRow, TrailingNowSetDao> {
        @Query(value = "{call p(:a, :now)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(Set<String> inputs) throws SQLException;
    }

    interface VariableFragmentDao extends Dao<ReviewRow, VariableFragmentDao> {
        @Query(value = "{call p({args})}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true, fragmentsContainNamedParameters = true)
        Jdbc.OutParamResult run(List<String> values, @SqlFragment("args") String fragment) throws SQLException;
    }

    interface FragmentDao extends Dao<ReviewRow, FragmentDao> {
        @Query(value = "{call p({args})}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true, fragmentsContainNamedParameters = true)
        Jdbc.OutParamResult run(String value, @SqlFragment("args") String fragment) throws SQLException;
    }

    interface PositionalOutDao extends Dao<ReviewRow, PositionalOutDao> {
        @OutParameter(position = 3, sqlType = Types.VARCHAR)
        @Query(value = "{call p(:a, :now, :result)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(List<String> inputs) throws SQLException;
    }

    interface NamedOutDao extends Dao<ReviewRow, NamedOutDao> {
        @OutParameter(name = "result", sqlType = Types.VARCHAR)
        @Query(value = "{call p(:a, :now, :result)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(Object[] inputs) throws SQLException;
    }

    interface VariableBatchDao extends Dao<ReviewRow, VariableBatchDao> {
        @Query(value = "{call p(:a, :now)}", procedure = true, batch = true, op = QueryOperation.update, injectCurrentTimeParameters = true)
        int run(List<Object> rows) throws SQLException;

        @Query(value = "{call p(:a, :now)}", procedure = true, batch = true, op = QueryOperation.update, injectCurrentTimeParameters = true)
        int run(List<Object> rows, int batchSize) throws SQLException;
    }

    interface LeadingNowListDao extends Dao<ReviewRow, LeadingNowListDao> {
        @Query(value = "{call p(:now, :a)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(List<String> inputs) throws SQLException;
    }

    interface LeadingNowArrayDao extends Dao<ReviewRow, LeadingNowArrayDao> {
        @Query(value = "{call p(:now, :a)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(Object[] inputs) throws SQLException;
    }

    interface MiddleSysTimeListDao extends Dao<ReviewRow, MiddleSysTimeListDao> {
        @Query(value = "{call p(:a, :sysTime, :b)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(List<String> inputs) throws SQLException;
    }

    interface LeadingNowBatchDao extends Dao<ReviewRow, LeadingNowBatchDao> {
        @Query(value = "{call p(:now, :a)}", procedure = true, batch = true, op = QueryOperation.update, injectCurrentTimeParameters = true)
        int run(List<String> rows) throws SQLException;
    }

    interface MiddleSysDateBatchDao extends Dao<ReviewRow, MiddleSysDateBatchDao> {
        @Query(value = "{call p(:a, :sysDate, :b)}", procedure = true, batch = true, op = QueryOperation.update, injectCurrentTimeParameters = true)
        int run(List<List<String>> rows) throws SQLException;
    }

    interface LeadingNowBoundBatchDao extends Dao<ReviewRow, LeadingNowBoundBatchDao> {
        @Query(value = "{call p(:now, :a)}", procedure = true, batch = true, op = QueryOperation.update, injectCurrentTimeParameters = true)
        int run(@Bind("a") List<String> rows) throws SQLException;
    }

    interface TrailingNowListDao extends Dao<ReviewRow, TrailingNowListDao> {
        @Query(value = "{call p(:a, :b, :now)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(List<String> inputs) throws SQLException;
    }

    interface TrailingNowArrayDao extends Dao<ReviewRow, TrailingNowArrayDao> {
        @Query(value = "{call p(:a, :now)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(Object[] inputs) throws SQLException;
    }

    interface TrailingNowBatchDao extends Dao<ReviewRow, TrailingNowBatchDao> {
        @Query(value = "{call p(:a, :now)}", procedure = true, batch = true, op = QueryOperation.update, injectCurrentTimeParameters = true)
        int run(List<String> rows) throws SQLException;
    }

    interface LeadingNowMapDao extends Dao<ReviewRow, LeadingNowMapDao> {
        @Query(value = "{call p(:now, :a)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(Map<String, Object> inputs) throws SQLException;
    }

    static final class ProcedureBatchLabels extends ArrayList<String> {
        private static final long serialVersionUID = 1L;

        static {
            TypeFactory.registerType(ProcedureBatchLabels.class.getCanonicalName(), new AbstractType<ProcedureBatchLabels>("ProcedureBatchLabels") {
                @Override
                public Class<ProcedureBatchLabels> javaType() {
                    return ProcedureBatchLabels.class;
                }

                @Override
                public String stringOf(final ProcedureBatchLabels labels) {
                    return "encoded-" + labels.getFirst();
                }

                @Override
                public ProcedureBatchLabels valueOf(final String value) {
                    return new ProcedureBatchLabels(value);
                }

                @Override
                public void set(final PreparedStatement stmt, final int index, final ProcedureBatchLabels labels) throws SQLException {
                    stmt.setString(index, stringOf(labels));
                }
            });
        }

        ProcedureBatchLabels(final String value) {
            add(value);
        }
    }

    interface EncodedBatchDao extends Dao<ReviewRow, EncodedBatchDao> {
        @Query(value = "{call p(?)}", procedure = true, batch = true, collectionAsSingleParameter = true, op = QueryOperation.update)
        int plain(List<ProcedureBatchLabels> rows) throws SQLException;

        @Query(value = "{call p(:a, :now)}", procedure = true, batch = true, batchSize = 1, collectionAsSingleParameter = true, op = QueryOperation.update, injectCurrentTimeParameters = true)
        int timed(List<ProcedureBatchLabels> rows) throws SQLException;

        @Query(value = "INSERT INTO t(v) VALUES (?)", batch = true, collectionAsSingleParameter = true)
        void insertPlain(List<ProcedureBatchLabels> rows) throws SQLException;
    }

    interface SingleValueBatchDao extends Dao<ReviewRow, SingleValueBatchDao> {
        @Query(value = "{call p(:a, :now, :b)}", procedure = true, batch = true, collectionAsSingleParameter = true, op = QueryOperation.update, injectCurrentTimeParameters = true)
        int run(List<String> rows) throws SQLException;
    }

    interface FixedInputBeforeNowAndOutDao extends Dao<ReviewRow, FixedInputBeforeNowAndOutDao> {
        @Query(value = "{call p(:a, :now, :out)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(String a) throws SQLException;
    }

    interface LeadingNowDao extends Dao<ReviewRow, LeadingNowDao> {
        @Query(value = "{call p(:now, :a)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(String a) throws SQLException;
    }

    interface MiddleSysDateDao extends Dao<ReviewRow, MiddleSysDateDao> {
        @Query(value = "{call p(:a, :sysDate, :b)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(String a, String b) throws SQLException;
    }

    interface TrailingNowDao extends Dao<ReviewRow, TrailingNowDao> {
        @Query(value = "{call p(:a, :now)}", procedure = true, op = QueryOperation.executeAndGetOutParameters, injectCurrentTimeParameters = true)
        Jdbc.OutParamResult run(String a) throws SQLException;
    }

    @Nested
    class SysTimePositionalInputTests {
        @Test
        void aSystemTimeMarkerAmongThePositionalInputsIsRejectedAtCreation() {
            for (final Class<? extends Dao<?, ?>> type : List.of(LeadingNowDao.class, MiddleSysDateDao.class)) {
                final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(type, mockDataSource),
                        type.getSimpleName());
                assertTrue(failure.getMessage().contains("@Bind"), failure.getMessage());
                assertTrue(failure.getMessage().contains("run"), failure.getMessage());
            }
        }

        @Test
        void systemTimeMarkersAfterThePositionalInputsStillWork() throws SQLException {
            final TrailingNowDao localDao = JdbcUtil.createDao(TrailingNowDao.class, mockDataSource);
            clearInvocations(mockCallableStatement);

            localDao.run("x");
            verify(mockCallableStatement).setString(1, "x");
            verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
            verify(mockCallableStatement).execute();
        }

        @Test
        void aSystemTimeMarkerBeforeAnotherMarkerIsRejectedForVariableSizeInputsAndBatches() {
            for (final Class<? extends Dao<?, ?>> type : List.of(LeadingNowListDao.class, LeadingNowArrayDao.class, MiddleSysTimeListDao.class,
                    LeadingNowBatchDao.class, MiddleSysDateBatchDao.class)) {
                final UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(type, mockDataSource),
                        type.getSimpleName());
                assertTrue(failure.getMessage().contains("system-time"), failure.getMessage());
                assertTrue(failure.getMessage().contains("run"), failure.getMessage());
            }

            final UnsupportedOperationException boundBatchFailure = assertThrows(UnsupportedOperationException.class,
                    () -> JdbcUtil.createDao(LeadingNowBoundBatchDao.class, mockDataSource), LeadingNowBoundBatchDao.class.getSimpleName());
            assertTrue(boundBatchFailure.getMessage().contains("@Bind is not supported on batch method"), boundBatchFailure.getMessage());
        }

        @Test
        void variableSizeInputsBeforeTrailingSystemTimeMarkersStillWork() throws SQLException {
            final TrailingNowListDao listDao = JdbcUtil.createDao(TrailingNowListDao.class, mockDataSource);
            final TrailingNowArrayDao arrayDao = JdbcUtil.createDao(TrailingNowArrayDao.class, mockDataSource);
            clearInvocations(mockCallableStatement);

            listDao.run(List.of("x", "y"));
            verify(mockCallableStatement).setString(1, "x");
            verify(mockCallableStatement).setString(2, "y");
            verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
            verify(mockCallableStatement).execute();

            clearInvocations(mockCallableStatement);
            arrayDao.run(new Object[] { "z" });
            verify(mockCallableStatement).setString(1, "z");
            verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
        }

        @Test
        void aBatchWithTrailingSystemTimeMarkersStillWorks() throws SQLException {
            when(mockCallableStatement.executeBatch()).thenReturn(new int[] { 1, 1 });
            final TrailingNowBatchDao localDao = JdbcUtil.createDao(TrailingNowBatchDao.class, mockDataSource);
            clearInvocations(mockCallableStatement);

            localDao.run(List.of("x", "y"));
            verify(mockCallableStatement).setString(1, "x");
            verify(mockCallableStatement).setString(1, "y");
            verify(mockCallableStatement, times(2)).setTimestamp(eq("now"), any(Timestamp.class));
            verify(mockCallableStatement, times(2)).addBatch();
        }

        @Test
        void layoutsThatCannotReceiveAPositionalInputAreStillAccepted() throws SQLException {
            final LeadingNowMapDao mapDao = JdbcUtil.createDao(LeadingNowMapDao.class, mockDataSource);
            JdbcUtil.createDao(SingleValueBatchDao.class, mockDataSource);
            JdbcUtil.createDao(FixedInputBeforeNowAndOutDao.class, mockDataSource);
            clearInvocations(mockCallableStatement);

            mapDao.run(Map.of("a", "x"));
            verify(mockCallableStatement, never()).setString(anyInt(), any());
            verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
        }

        @Test
        void variableInputsMayEndBeforeAClockAndRegisteredOutput() throws SQLException {
            final PositionalOutDao positional = JdbcUtil.createDao(PositionalOutDao.class, mockDataSource);
            final NamedOutDao named = JdbcUtil.createDao(NamedOutDao.class, mockDataSource);
            clearInvocations(mockCallableStatement);

            positional.run(List.of("x"));
            named.run(new Object[] { "y" });
            verify(mockCallableStatement).registerOutParameter(3, Types.VARCHAR);
            verify(mockCallableStatement).registerOutParameter("result", Types.VARCHAR);
            verify(mockCallableStatement, times(2)).setTimestamp(eq("now"), any(Timestamp.class));
            verify(mockCallableStatement, times(2)).execute();
        }

        @Test
        void actualArgumentAndBatchRowWidthsAreCheckedBeforeBinding() {
            final TrailingNowListDao list = JdbcUtil.createDao(TrailingNowListDao.class, mockDataSource);
            final TrailingNowArrayDao array = JdbcUtil.createDao(TrailingNowArrayDao.class, mockDataSource);
            final VariableBatchDao batch = JdbcUtil.createDao(VariableBatchDao.class, mockDataSource);
            clearInvocations(mockCallableStatement);

            assertThrows(IllegalArgumentException.class, () -> list.run(List.of("x", "y", "z")));
            assertThrows(IllegalArgumentException.class, () -> array.run(new Object[] { "x", "y" }));
            assertThrows(IllegalArgumentException.class, () -> batch.run(List.of(List.of("x"), List.of("y", "z"))));
            assertThrows(IllegalArgumentException.class, () -> batch.run(List.of(new Object[] { "x" }, new Object[] { "y", "z" })));
            verifyNoInteractions(mockCallableStatement);
        }

        @Test
        void validationUsesTheSameBatchSnapshotAsTheDriver() {
            final VariableBatchDao localDao = JdbcUtil.createDao(VariableBatchDao.class, mockDataSource);
            final List<Object> rows = new ArrayList<>() {
                @Override
                public Object[] toArray() {
                    final Object[] snapshot = super.toArray();
                    clear();
                    return snapshot;
                }
            };
            rows.add(List.of("a", "would overwrite now"));
            clearInvocations(mockCallableStatement);

            assertThrows(IllegalArgumentException.class, () -> localDao.run(rows));
            assertTrue(rows.isEmpty());
            verifyNoInteractions(mockCallableStatement);
        }

        @Test
        void preparationCannotGrowABatchRowIntoTheTimePosition() throws SQLException {
            final VariableBatchDao localDao = JdbcUtil.createDao(VariableBatchDao.class, mockDataSource);
            final List<String> row = new ArrayList<>(List.of("second"));
            when(mockConnection.prepareCall(anyString())).thenAnswer(invocation -> {
                row.add("overlap");
                return mockCallableStatement;
            });
            when(mockCallableStatement.executeBatch()).thenReturn(new int[] { 1, 1 });

            localDao.run(List.of(List.of("first"), row));

            assertTrue(row.contains("overlap"));
            verify(mockCallableStatement).setString(1, "first");
            verify(mockCallableStatement).setString(1, "second");
            verify(mockCallableStatement, never()).setString(eq(2), anyString());
            verify(mockCallableStatement, times(2)).setTimestamp(eq("now"), any(Timestamp.class));
            verify(mockCallableStatement, times(2)).addBatch();
        }

        @ParameterizedTest
        @ValueSource(ints = { 1, 2, 3 })
        void laterMutableProcedureRowsAreSnapshottedAlongsideAnEarlierScalar(final int batchSize) throws SQLException {
            final VariableBatchDao localDao = JdbcUtil.createDao(VariableBatchDao.class, mockDataSource);
            final List<String> list = new ArrayList<>(List.of("second"));
            final Object[] array = { "third" };
            when(mockConnection.prepareCall(anyString())).thenAnswer(invocation -> {
                list.set(0, "changed");
                array[0] = "changed";
                return mockCallableStatement;
            });
            when(mockCallableStatement.executeBatch())
                    .thenReturn(batchSize == 1 ? new int[] { 1 } : batchSize == 2 ? new int[] { 1, 1 } : new int[] { 1, 1, 1 }, new int[] { 1 });

            assertEquals(3, localDao.run(List.of("first", list, array), batchSize));
            assertEquals("changed", list.get(0));
            assertEquals("changed", array[0]);
            verify(mockCallableStatement).setString(1, "first");
            verify(mockCallableStatement).setString(1, "second");
            verify(mockCallableStatement).setString(1, "third");
            verify(mockCallableStatement, never()).setString(1, "changed");
            verify(mockCallableStatement, times(3)).setTimestamp(eq("now"), any(Timestamp.class));
        }

        @Test
        void collectionAndArrayFirstChunksAcceptScalarAndNullRows() throws SQLException {
            final VariableBatchDao localDao = JdbcUtil.createDao(VariableBatchDao.class, mockDataSource);
            when(mockCallableStatement.executeBatch()).thenReturn(new int[] { 1, 1 });
            assertEquals(4, localDao.run(java.util.Arrays.asList(List.of("one"), "two", new String[] { "three" }, null), 2));
            verify(mockCallableStatement).setString(1, "one");
            verify(mockCallableStatement).setString(1, "two");
            verify(mockCallableStatement).setString(1, "three");
            verify(mockCallableStatement).setObject(1, null);
            verify(mockCallableStatement, times(4)).setTimestamp(eq("now"), any(Timestamp.class));
        }

        @Test
        void preparationCannotGrowASingleCallIntoTheTimePosition() throws SQLException {
            final TrailingNowListDao localDao = JdbcUtil.createDao(TrailingNowListDao.class, mockDataSource);
            final List<String> inputs = new ArrayList<>(List.of("first", "second"));
            when(mockConnection.prepareCall(anyString())).thenAnswer(invocation -> {
                inputs.add("overlap");
                return mockCallableStatement;
            });

            localDao.run(inputs);

            assertTrue(inputs.contains("overlap"));
            verify(mockCallableStatement).setString(1, "first");
            verify(mockCallableStatement).setString(2, "second");
            verify(mockCallableStatement, never()).setString(eq(3), anyString());
            verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
        }

        @Test
        void variableInputsFollowTheClockPositionInEachExpandedFragment() throws SQLException {
            final VariableFragmentDao localDao = JdbcUtil.createDao(VariableFragmentDao.class, mockDataSource);
            clearInvocations(mockCallableStatement);

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> localDao.run(List.of("x"), ":a, :now, :b"));
            assertTrue(failure.getMessage().contains("marker 2"), failure.getMessage());
            verifyNoInteractions(mockCallableStatement);

            localDao.run(List.of("x", "y"), ":a, :b");
            verify(mockCallableStatement).setString(1, "x");
            verify(mockCallableStatement).setString(2, "y");
            verify(mockCallableStatement, never()).setTimestamp(anyString(), any(Timestamp.class));
            verify(mockCallableStatement).execute();
        }

        @Test
        void theExpandedSqlDeterminesTheTimeMarkerPosition() throws SQLException {
            final FragmentDao localDao = JdbcUtil.createDao(FragmentDao.class, mockDataSource);
            clearInvocations(mockCallableStatement);
            assertThrows(IllegalArgumentException.class, () -> localDao.run("x", ":now, :value"));
            verifyNoInteractions(mockCallableStatement);

            localDao.run("x", ":value, :now");
            verify(mockCallableStatement).setString(1, "x");
            verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
        }

        @Test
        void theSnapshotUsedForBindingDoesNotReplaceTheHandlerVisibleArgument() throws SQLException {
            HandlerVisibleArgument.afterArgument = null;
            final TrailingNowSetDao localDao = JdbcUtil.createDao(TrailingNowSetDao.class, mockDataSource);
            final Set<String> inputs = new LinkedHashSet<>(List.of("x"));
            clearInvocations(mockCallableStatement);

            localDao.run(inputs);

            assertTrue(HandlerVisibleArgument.afterArgument == inputs);
            assertTrue(inputs.contains("after"));
            verify(mockCallableStatement).setString(1, "x");
            verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void aCollectionBoundAsOneParameterKeepsItsRegisteredJdbcType(final boolean timed) throws SQLException {
            final List<ProcedureBatchLabels> rows = List.of(new ProcedureBatchLabels("alpha"), new ProcedureBatchLabels("beta"));
            final EncodedBatchDao localDao = JdbcUtil.createDao(EncodedBatchDao.class, mockDataSource);
            when(mockCallableStatement.executeBatch()).thenReturn(timed ? new int[] { 1 } : new int[] { 1, 1 });
            assertEquals(2, timed ? localDao.timed(rows) : localDao.plain(rows));
            verify(mockCallableStatement).setString(1, "encoded-alpha");
            verify(mockCallableStatement).setString(1, "encoded-beta");
            verify(mockCallableStatement, times(timed ? 2 : 0)).setTimestamp(eq("now"), any(Timestamp.class));
            verify(mockCallableStatement, times(2)).addBatch();
            verify(mockCallableStatement, times(timed ? 2 : 1)).executeBatch();
            verify(mockCallableStatement).close();
        }

        @Test
        void aCollectionBoundAsOneParameterKeepsItsRegisteredJdbcTypeInBatchInsert() throws SQLException {
            final List<ProcedureBatchLabels> rows = List.of(new ProcedureBatchLabels("alpha"), new ProcedureBatchLabels("beta"));
            final EncodedBatchDao localDao = JdbcUtil.createDao(EncodedBatchDao.class, mockDataSource);
            when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });
            localDao.insertPlain(rows);
            verify(mockPreparedStatement).setString(1, "encoded-alpha");
            verify(mockPreparedStatement).setString(1, "encoded-beta");
            verify(mockPreparedStatement, times(2)).addBatch();
            verify(mockPreparedStatement).executeBatch();
            verify(mockPreparedStatement).close();
        }

        @Test
        void aSingleValueProcedureBatchSkipsEmptyInputAndClosesOnBindingFailure() throws SQLException {
            final EncodedBatchDao localDao = JdbcUtil.createDao(EncodedBatchDao.class, mockDataSource);
            assertEquals(0, localDao.plain(null));
            assertEquals(0, localDao.timed(List.of()));
            verify(mockConnection, never()).prepareCall(anyString());

            final SQLException failure = new SQLException("binding failed");
            doThrow(failure).when(mockCallableStatement).setString(1, "encoded-bad");
            assertSame(failure, assertThrows(SQLException.class, () -> localDao.plain(List.of(new ProcedureBatchLabels("bad")))));
            verify(mockCallableStatement, never()).executeBatch();
            verify(mockCallableStatement).close();
        }

        @Test
        void aRegisteredCollectionStillSuppliesPositionsWhenDecompositionIsEnabled() throws SQLException {
            final VariableBatchDao localDao = JdbcUtil.createDao(VariableBatchDao.class, mockDataSource);
            when(mockCallableStatement.executeBatch()).thenReturn(new int[] { 1 });
            assertEquals(1, localDao.run(List.of(new ProcedureBatchLabels("alpha"))));
            verify(mockCallableStatement).setString(1, "alpha");
            verify(mockCallableStatement).setTimestamp(eq("now"), any(Timestamp.class));
            verify(mockCallableStatement).close();
        }
    }

    // ---- Procedure entity parameter binding rules ----

    interface PositionalBoundBeanDao extends CrudDao<ReviewRow, Long, PositionalBoundBeanDao> {
        @Query(value = "{call update_score(?)}", procedure = true, op = QueryOperation.update)
        int updateScore(@Bind("score") ReviewRow row) throws SQLException;
    }

    interface PositionalBoundRecordDao extends CrudDao<ReviewRow, Long, PositionalBoundRecordDao> {
        @Query(value = "{call update_score(?)}", procedure = true, op = QueryOperation.update)
        int updateScore(@Bind("score") ScoreRecord score) throws SQLException;
    }

    interface PositionalBoundEntityIdDao extends CrudDao<ReviewRow, Long, PositionalBoundEntityIdDao> {
        @Query(value = "{call update_score(?)}", procedure = true, op = QueryOperation.update)
        int updateScore(@Bind("score") EntityId score) throws SQLException;
    }

    interface PositionalSingleValueBeanDao extends CrudDao<ReviewRow, Long, PositionalSingleValueBeanDao> {
        @Query(value = "{call update_score(?)}", procedure = true, op = QueryOperation.update, collectionAsSingleParameter = true)
        int updateScore(ReviewRow row) throws SQLException;
    }

    interface PositionalBoundMapDao extends CrudDao<ReviewRow, Long, PositionalBoundMapDao> {
        @Query(value = "{call update_score(?)}", procedure = true, op = QueryOperation.update)
        int updateScore(@Bind("score") Map<String, Object> score) throws SQLException;
    }

    interface NamedBoundBeanDao extends CrudDao<ReviewRow, Long, NamedBoundBeanDao> {
        @Query(value = "{call update_score(:score)}", procedure = true, op = QueryOperation.update)
        int updateScore(@Bind("score") ReviewRow row) throws SQLException;
    }

    interface NamedUnboundBeanDao extends CrudDao<ReviewRow, Long, NamedUnboundBeanDao> {
        @Query(value = "{call update_score(:id, :score)}", procedure = true, op = QueryOperation.update)
        int updateScore(ReviewRow row) throws SQLException;
    }

    interface NamedUnboundRecordDao extends CrudDao<ReviewRow, Long, NamedUnboundRecordDao> {
        @Query(value = "{call update_score(:score)}", procedure = true, op = QueryOperation.update)
        int updateScore(ScoreRecord score) throws SQLException;
    }

    interface NamedUnboundEntityIdDao extends CrudDao<ReviewRow, Long, NamedUnboundEntityIdDao> {
        @Query(value = "{call update_score(:score)}", procedure = true, op = QueryOperation.update)
        int updateScore(EntityId score) throws SQLException;
    }

    interface NamedSingleValueBeanDao extends CrudDao<ReviewRow, Long, NamedSingleValueBeanDao> {
        @Query(value = "{call update_score(:score)}", procedure = true, op = QueryOperation.update, collectionAsSingleParameter = true)
        int updateScore(ReviewRow row) throws SQLException;
    }

    interface NamedUnboundMapDao extends CrudDao<ReviewRow, Long, NamedUnboundMapDao> {
        @Query(value = "{call update_score(:score)}", procedure = true, op = QueryOperation.update)
        int updateScore(Map<String, Object> score) throws SQLException;
    }

    @Nested
    @SuppressWarnings({ "rawtypes", "unchecked" })
    class EntityParameterBindingTests {
        private DataSource dataSource;
        private CallableStatement statement;

        @BeforeEach
        void setUp() throws SQLException {
            dataSource = mock(DataSource.class);
            final Connection connection = mock(Connection.class);
            final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
            statement = mock(CallableStatement.class);
            when(dataSource.getConnection()).thenReturn(connection);
            when(connection.getMetaData()).thenReturn(metadata);
            when(metadata.getDatabaseProductName()).thenReturn("H2");
            when(metadata.getDatabaseProductVersion()).thenReturn("2");
            when(connection.prepareCall(anyString())).thenReturn(statement);
            when(statement.executeUpdate()).thenReturn(1);
        }

        @Test
        void positionalProcedureRejectsBoundEntityParameters() {
            for (final Class<?> daoClass : new Class<?>[] { PositionalBoundBeanDao.class, PositionalBoundRecordDao.class, PositionalBoundEntityIdDao.class,
                    PositionalSingleValueBeanDao.class }) {
                final UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class,
                        () -> JdbcUtil.createDao((Class) daoClass, dataSource), daoClass.getSimpleName());
                assertTrue(e.getMessage().contains("positional procedure call"), e.getMessage());
                assertTrue(e.getMessage().contains("pass a Map"), e.getMessage());
            }
        }

        @Test
        void positionalProcedureStillAcceptsABoundMap() throws SQLException {
            final PositionalBoundMapDao localDao = JdbcUtil.createDao(PositionalBoundMapDao.class, dataSource);
            assertEquals(1, localDao.updateScore(Map.of("score", 42)));
            verify(statement).executeUpdate();
        }

        @Test
        void namedProcedureBindsABoundBeanAsOneValue() throws SQLException {
            final NamedBoundBeanDao localDao = JdbcUtil.createDao(NamedBoundBeanDao.class, dataSource);
            final ReviewRow row = new ReviewRow();
            row.setScore(7);
            assertEquals(1, localDao.updateScore(row));
            assertTrue(mockingDetails(statement).getInvocations()
                    .stream()
                    .anyMatch(call -> call.getMethod().getName().startsWith("set") && call.getArguments().length == 2 && "score".equals(call.getArgument(0))),
                    mockingDetails(statement).getInvocations().toString());
            verify(statement).executeUpdate();
        }

        @Test
        void namedProcedureRejectsAnUnboundEntityParameterAtCreation() {
            for (final Class<?> daoClass : new Class<?>[] { NamedUnboundBeanDao.class, NamedUnboundRecordDao.class, NamedUnboundEntityIdDao.class }) {
                final UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class,
                        () -> JdbcUtil.createDao((Class) daoClass, dataSource), daoClass.getSimpleName());
                assertTrue(e.getMessage().contains("cannot supply the parameters of a procedure call"), e.getMessage());
                assertTrue(e.getMessage().contains("@Bind"), e.getMessage());
                assertTrue(e.getMessage().contains("collectionAsSingleParameter"), e.getMessage());
            }
        }

        @Test
        void namedProcedureStillBindsABeanAsOneValueWithCollectionAsSingleParameter() throws SQLException {
            final NamedSingleValueBeanDao localDao = JdbcUtil.createDao(NamedSingleValueBeanDao.class, dataSource);
            final ReviewRow row = new ReviewRow();
            assertEquals(1, localDao.updateScore(row));
            verify(statement).setString(eq(1), anyString());
            verify(statement).executeUpdate();
        }

        @Test
        void namedProcedureStillAcceptsAnUnboundMap() throws SQLException {
            final NamedUnboundMapDao localDao = JdbcUtil.createDao(NamedUnboundMapDao.class, dataSource);
            assertEquals(1, localDao.updateScore(Map.of("score", 42)));
            verify(statement).executeUpdate();
        }
    }

    // ---- Procedure Tuple2<List<T>, OutParamResult> with QueryOperation.query ----

    @Table("proc_tuple_row")
    public static class ProcTupleRow {
        private String v;

        public String getV() {
            return v;
        }

        public void setV(final String v) {
            this.v = v;
        }
    }

    public interface ProcTupleRowsDao extends Dao<ProcTupleRow, ProcTupleRowsDao> {
        @Query(value = "{call proc_tuple_rows()}", procedure = true, op = QueryOperation.query)
        Tuple2<List<String>, Jdbc.OutParamResult> rows() throws SQLException;

        @Query(value = "{call proc_tuple_rows()}", procedure = true)
        Tuple2<List<String>, Jdbc.OutParamResult> rowsByDefault() throws SQLException;
    }

    public static ResultSet procTupleRows(final Connection connection) throws SQLException {
        return connection.createStatement().executeQuery("SELECT 'a' AS v UNION ALL SELECT 'b'");
    }

    @Nested
    class TupleQueryListTests {
        private Connection keeper;
        private JdbcDataSource ds;

        @BeforeEach
        void setUp() throws SQLException {
            ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:proc_tuple_query_list;DB_CLOSE_DELAY=-1");
            keeper = ds.getConnection();
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("CREATE ALIAS proc_tuple_rows FOR 'com.landawn.abacus.jdbc.DaoImplProcedureTest.procTupleRows'");
            }
        }

        @AfterEach
        void tearDown() throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("SHUTDOWN");
            } finally {
                keeper.close();
            }
        }

        @Test
        void queryOperationWithAListTypedFirstElementReadsTheRows() throws SQLException {
            final ProcTupleRowsDao localDao = JdbcUtil.createDao(ProcTupleRowsDao.class, ds);

            assertEquals(List.of("a", "b"), localDao.rows()._1);
            assertEquals(localDao.rowsByDefault()._1, localDao.rows()._1);
        }
    }

    // ---- @OutParameter validation, scale/typeName, and procedure dispatch ----

    public interface NegativeOutPositionDao extends Dao<ProcTupleRow, NegativeOutPositionDao> {
        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = -2, sqlType = Types.INTEGER)
        Jdbc.OutParamResult call() throws SQLException;
    }

    public interface NegativePositionWithNameOutDao extends Dao<ProcTupleRow, NegativePositionWithNameOutDao> {
        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(name = "x", position = -2, sqlType = Types.INTEGER)
        Jdbc.OutParamResult call() throws SQLException;
    }

    public interface MixedStyleOutDao extends Dao<ProcTupleRow, MixedStyleOutDao> {
        @Query(value = "{call p(?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 1, sqlType = Types.INTEGER)
        @OutParameter(name = "msg", sqlType = Types.VARCHAR)
        Jdbc.OutParamResult call() throws SQLException;
    }

    public interface InvalidScaleOutDao extends Dao<ProcTupleRow, InvalidScaleOutDao> {
        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 1, sqlType = Types.DECIMAL, scale = -2)
        Jdbc.OutParamResult call() throws SQLException;
    }

    public interface BlankTypeNameOutDao extends Dao<ProcTupleRow, BlankTypeNameOutDao> {
        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 1, sqlType = Types.STRUCT, typeName = "  ")
        Jdbc.OutParamResult call() throws SQLException;
    }

    public interface BothScaleAndTypeNameOutDao extends Dao<ProcTupleRow, BothScaleAndTypeNameOutDao> {
        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 1, sqlType = Types.DECIMAL, scale = 2, typeName = "MY_TYPE")
        Jdbc.OutParamResult call() throws SQLException;
    }

    public interface ZeroScaleAndTypeNameOutDao extends Dao<ProcTupleRow, ZeroScaleAndTypeNameOutDao> {
        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 1, sqlType = Types.DECIMAL, scale = 0, typeName = "MY_TYPE")
        Jdbc.OutParamResult call() throws SQLException;
    }

    public interface ScaleAndTypeNameOutDao extends Dao<ProcTupleRow, ScaleAndTypeNameOutDao> {
        @Query(value = "{call p(?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 1, sqlType = Types.DECIMAL, scale = 2)
        @OutParameter(position = 2, sqlType = Types.STRUCT, typeName = "SCHEMA.ADDR")
        Jdbc.OutParamResult positionalOut() throws SQLException;

        @Query(value = "{call p(?, ?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(name = "amount", sqlType = Types.NUMERIC, scale = 4)
        @OutParameter(name = "payload", sqlType = Types.ARRAY, typeName = "SCHEMA.IDS")
        Jdbc.OutParamResult namedOut() throws SQLException;

        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(position = 1, sqlType = Types.DECIMAL, scale = 0)
        Jdbc.OutParamResult positionalZeroScaleOut() throws SQLException;

        @Query(value = "{call p(?)}", procedure = true, op = QueryOperation.executeAndGetOutParameters)
        @OutParameter(name = "whole", sqlType = Types.NUMERIC, scale = 0)
        Jdbc.OutParamResult namedZeroScaleOut() throws SQLException;
    }

    public interface ValidProcedureEnhancementsDao extends Dao<ProcTupleRow, ValidProcedureEnhancementsDao> {
        @Query(value = "{call p(?)}", procedure = true)
        @OutParameter(position = 1, sqlType = Types.INTEGER)
        Jdbc.OutParamResult defaultOutParamResult() throws SQLException;

        @Query(value = "{call p()}", procedure = true, op = QueryOperation.listAll)
        Collection<List<String>> listAllAsCollection() throws SQLException;

        @Query(value = "{call p()}", procedure = true, op = QueryOperation.queryAll)
        Collection<Dataset> queryAllAsCollection() throws SQLException;

        @Query(value = "{call p()}", procedure = true, op = QueryOperation.queryAll)
        List<RowDataset> queryAllAsRowDataset() throws SQLException;

        @Query(value = "{call p()}", procedure = true, op = QueryOperation.queryAll)
        List<Object> queryAllAsObject() throws SQLException;

        @Query(value = "{call p()}", procedure = true, op = QueryOperation.queryAll)
        Tuple2<List<Object>, Jdbc.OutParamResult> queryAllTupleAsObject() throws SQLException;

        @Query(value = "{call p()}", procedure = true, op = QueryOperation.streamAll)
        Stream<Object> streamAllAsObject();

        @Query(value = "{call p()}", procedure = true, op = QueryOperation.query)
        Tuple2<Object, Jdbc.OutParamResult> queryTupleAsObject() throws SQLException;

        @Query(value = "{call p()}", procedure = true, op = QueryOperation.query)
        Tuple2<Cloneable, Jdbc.OutParamResult> queryTupleAsCloneable() throws SQLException;
    }

    public interface InvalidNonDatasetQueryAllDao extends Dao<ProcTupleRow, InvalidNonDatasetQueryAllDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.queryAll)
        List<String> bad() throws SQLException;
    }

    public interface InvalidNonDatasetQueryAllTupleDao extends Dao<ProcTupleRow, InvalidNonDatasetQueryAllTupleDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.queryAll)
        Tuple2<List<String>, Jdbc.OutParamResult> bad() throws SQLException;
    }

    public interface InvalidNonDatasetStreamAllDao extends Dao<ProcTupleRow, InvalidNonDatasetStreamAllDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.streamAll)
        Stream<String> bad();
    }

    public interface InvalidNonDatasetTupleDao extends Dao<ProcTupleRow, InvalidNonDatasetTupleDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.query)
        Tuple2<String, Jdbc.OutParamResult> bad() throws SQLException;
    }

    public interface InvalidTupleListWithDatasetDao extends Dao<ProcTupleRow, InvalidTupleListWithDatasetDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.list)
        Tuple2<Dataset, Jdbc.OutParamResult> bad() throws SQLException;
    }

    public interface TupleQueryWithListDao extends Dao<ProcTupleRow, TupleQueryWithListDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.query)
        Tuple2<List<String>, Jdbc.OutParamResult> rows() throws SQLException;
    }

    public interface InvalidSetListAllDao extends Dao<ProcTupleRow, InvalidSetListAllDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.listAll)
        Set<List<String>> bad() throws SQLException;
    }

    public interface InvalidQueueListAllDao extends Dao<ProcTupleRow, InvalidQueueListAllDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.listAll)
        Queue<List<String>> bad() throws SQLException;
    }

    public interface InvalidSetQueryAllDao extends Dao<ProcTupleRow, InvalidSetQueryAllDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.queryAll)
        Set<Dataset> bad() throws SQLException;
    }

    public interface InvalidQueueQueryAllDao extends Dao<ProcTupleRow, InvalidQueueQueryAllDao> {
        @Query(value = "{call p()}", procedure = true, op = QueryOperation.queryAll)
        Queue<Dataset> bad() throws SQLException;
    }

    private static DataSource mockProcedureMetaDataSource() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn("H2");
        when(meta.getDatabaseProductVersion()).thenReturn("2.2");
        return ds;
    }

    @Test
    void negativeOutParameterPositionReportsGreaterThanZero() throws SQLException {
        final DataSource ds = mockProcedureMetaDataSource();
        final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NegativeOutPositionDao.class, ds));
        assertTrue(ex.getMessage().contains("must be greater than 0"), ex.getMessage());
    }

    @Test
    void outParameter_validationAndScaleTypeNameRegistration() throws SQLException {
        final DataSource metaDs = mockProcedureMetaDataSource();

        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(NegativePositionWithNameOutDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(MixedStyleOutDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidScaleOutDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(BlankTypeNameOutDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(BothScaleAndTypeNameOutDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(ZeroScaleAndTypeNameOutDao.class, metaDs));

        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final CallableStatement cs = mock(CallableStatement.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareCall(anyString())).thenReturn(cs);
        when(cs.getConnection()).thenReturn(conn);
        when(cs.getUpdateCount()).thenReturn(-1);

        final ScaleAndTypeNameOutDao scaleDao = JdbcUtil.createDao(ScaleAndTypeNameOutDao.class, ds);
        scaleDao.positionalOut();
        verify(cs).registerOutParameter(1, Types.DECIMAL, 2);
        verify(cs).registerOutParameter(2, Types.STRUCT, "SCHEMA.ADDR");

        scaleDao.namedOut();
        verify(cs).registerOutParameter("amount", Types.NUMERIC, 4);
        verify(cs).registerOutParameter("payload", Types.ARRAY, "SCHEMA.IDS");

        scaleDao.positionalZeroScaleOut();
        verify(cs).registerOutParameter(1, Types.DECIMAL, 0);

        scaleDao.namedZeroScaleOut();
        verify(cs).registerOutParameter("whole", Types.NUMERIC, 0);
    }

    @Test
    void procedureDispatch_defaultOutParamResultCollectionReturnsAndInvertedDatasetChecks() throws SQLException {
        final DataSource metaDs = mockProcedureMetaDataSource();

        assertDoesNotThrow(() -> JdbcUtil.createDao(ValidProcedureEnhancementsDao.class, metaDs));

        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidNonDatasetQueryAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidNonDatasetQueryAllTupleDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidNonDatasetStreamAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidNonDatasetTupleDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidTupleListWithDatasetDao.class, metaDs));
        assertDoesNotThrow(() -> JdbcUtil.createDao(TupleQueryWithListDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidSetListAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidQueueListAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidSetQueryAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidQueueQueryAllDao.class, metaDs));

        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final CallableStatement cs = mock(CallableStatement.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareCall(anyString())).thenReturn(cs);
        when(cs.getConnection()).thenReturn(conn);
        when(cs.getUpdateCount()).thenReturn(-1);
        when(cs.getInt(1)).thenReturn(99);

        final ValidProcedureEnhancementsDao enhancementDao = JdbcUtil.createDao(ValidProcedureEnhancementsDao.class, ds);
        final Jdbc.OutParamResult out = enhancementDao.defaultOutParamResult();
        assertEquals(99, (Integer) out.getOutParamValue(1));
    }

    // ---- Additional procedure return-type validation, input checks & batch snapshot branches ----

    public interface InvalidTupleWildcardFirstListAllDao extends Dao<ReviewRow, InvalidTupleWildcardFirstListAllDao> {
        @Query(value = "{call sp_la()}", procedure = true, op = QueryOperation.listAll)
        Tuple2<?, Jdbc.OutParamResult> call() throws SQLException;
    }

    public interface InvalidTupleSetFirstListAllDao extends Dao<ReviewRow, InvalidTupleSetFirstListAllDao> {
        @Query(value = "{call sp_la()}", procedure = true, op = QueryOperation.listAll)
        Tuple2<Set<List<String>>, Jdbc.OutParamResult> call() throws SQLException;
    }

    public interface InvalidTupleWildcardInnerListAllDao extends Dao<ReviewRow, InvalidTupleWildcardInnerListAllDao> {
        @Query(value = "{call sp_la()}", procedure = true, op = QueryOperation.listAll)
        Tuple2<List<?>, Jdbc.OutParamResult> call() throws SQLException;
    }

    public interface InvalidTupleSetInnerListAllDao extends Dao<ReviewRow, InvalidTupleSetInnerListAllDao> {
        @Query(value = "{call sp_la()}", procedure = true, op = QueryOperation.listAll)
        Tuple2<List<Set<String>>, Jdbc.OutParamResult> call() throws SQLException;
    }

    public interface InvalidWildcardListAllDao extends Dao<ReviewRow, InvalidWildcardListAllDao> {
        @Query(value = "{call sp_la()}", procedure = true, op = QueryOperation.listAll)
        List<?> call() throws SQLException;
    }

    public interface InvalidSetInnerListAllDao extends Dao<ReviewRow, InvalidSetInnerListAllDao> {
        @Query(value = "{call sp_la()}", procedure = true, op = QueryOperation.listAll)
        List<Set<String>> call() throws SQLException;
    }

    public interface InvalidTupleWildcardFirstQueryAllDao extends Dao<ReviewRow, InvalidTupleWildcardFirstQueryAllDao> {
        @Query(value = "{call sp_qa()}", procedure = true, op = QueryOperation.queryAll)
        Tuple2<?, Jdbc.OutParamResult> call() throws SQLException;
    }

    public interface InvalidTupleSetFirstQueryAllDao extends Dao<ReviewRow, InvalidTupleSetFirstQueryAllDao> {
        @Query(value = "{call sp_qa()}", procedure = true, op = QueryOperation.queryAll)
        Tuple2<Set<Dataset>, Jdbc.OutParamResult> call() throws SQLException;
    }

    public interface InvalidTupleWildcardInnerQueryAllDao extends Dao<ReviewRow, InvalidTupleWildcardInnerQueryAllDao> {
        @Query(value = "{call sp_qa()}", procedure = true, op = QueryOperation.queryAll)
        Tuple2<List<?>, Jdbc.OutParamResult> call() throws SQLException;
    }

    public interface InvalidNonCollectionQueryAllDao extends Dao<ReviewRow, InvalidNonCollectionQueryAllDao> {
        @Query(value = "{call sp_qa()}", procedure = true, op = QueryOperation.queryAll)
        String call() throws SQLException;
    }

    public interface InvalidWildcardQueryAllDao extends Dao<ReviewRow, InvalidWildcardQueryAllDao> {
        @Query(value = "{call sp_qa()}", procedure = true, op = QueryOperation.queryAll)
        List<?> call() throws SQLException;
    }

    public interface InvalidWildcardStreamAllDao extends Dao<ReviewRow, InvalidWildcardStreamAllDao> {
        @Query(value = "{call sp_sa()}", procedure = true, op = QueryOperation.streamAll)
        Stream<?> call() throws SQLException;
    }

    public interface ProcedureEdgeFeaturesDao extends Dao<ReviewRow, ProcedureEdgeFeaturesDao> {
        @Query(value = "{call sp_lu(?)}", procedure = true, op = QueryOperation.largeUpdate)
        long callLargeUpdate(int id) throws SQLException;

        @Query(value = "{call sp_map(:val, :now)}", procedure = true, injectCurrentTimeParameters = true, collectionAsSingleParameter = true)
        int callMapAsSingleParam(Map<String, Object> val) throws SQLException;

        @Query(value = "{call sp_frag(:a, :now)}", procedure = true, injectCurrentTimeParameters = true, fragmentsContainNamedParameters = true)
        int callDynamicFlagWithoutFragments(String a) throws SQLException;

        @Query(value = "{call sp_notime(:a)}", procedure = true, injectCurrentTimeParameters = true)
        int callNamedWithoutTimeMarker(String a) throws SQLException;

        @Query(value = "{call sp_out_after_now(:a, :now, :outVal)}", procedure = true, injectCurrentTimeParameters = true)
        @OutParameter(name = "outVal", sqlType = Types.INTEGER)
        Jdbc.OutParamResult callListWithNamedTrailingOut(List<Object> inputs) throws SQLException;

        @Query(value = "{call sp_out_pos(:a, :now, :outVal)}", procedure = true, injectCurrentTimeParameters = true)
        @OutParameter(position = 3, sqlType = Types.INTEGER)
        Jdbc.OutParamResult callListWithPositionalTrailingOut(List<Object> inputs) throws SQLException;

        @Query(value = "{call sp_batch_single(?)}", procedure = true, batch = true, collectionAsSingleParameter = true, op = QueryOperation.update)
        int callBatchSingleParam(List<List<String>> rows) throws SQLException;

        @Query(value = "{call sp_batch_mixed(?, ?)}", procedure = true, batch = true, op = QueryOperation.update)
        int callBatchMixed(List<Object> rows) throws SQLException;
    }

    @Test
    void procedureReturnTypeValidation_andInputCheckAndBatchSnapshotBranches() throws Exception {
        final DataSource metaDs = mockProcedureMetaDataSource();

        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidTupleWildcardFirstListAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidTupleSetFirstListAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidTupleWildcardInnerListAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidTupleSetInnerListAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidWildcardListAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidSetInnerListAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidTupleWildcardFirstQueryAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidTupleSetFirstQueryAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidTupleWildcardInnerQueryAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidNonCollectionQueryAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidWildcardQueryAllDao.class, metaDs));
        assertThrows(UnsupportedOperationException.class, () -> JdbcUtil.createDao(InvalidWildcardStreamAllDao.class, metaDs));

        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final CallableStatement cs = mock(CallableStatement.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareCall(anyString())).thenReturn(cs);
        when(cs.getConnection()).thenReturn(conn);
        when(cs.executeLargeUpdate()).thenReturn(42L);
        when(cs.executeUpdate()).thenReturn(1);
        when(cs.executeBatch()).thenReturn(new int[] { 1, 1 });
        when(cs.getUpdateCount()).thenReturn(-1);
        when(cs.getInt("outVal")).thenReturn(5);
        when(cs.getInt(3)).thenReturn(6);

        final ProcedureEdgeFeaturesDao dao = JdbcUtil.createDao(ProcedureEdgeFeaturesDao.class, ds);
        assertEquals(42L, dao.callLargeUpdate(1));
        assertEquals(1, dao.callMapAsSingleParam(Map.of("k", "v")));
        assertEquals(1, dao.callDynamicFlagWithoutFragments("x"));
        assertEquals(1, dao.callNamedWithoutTimeMarker("y"));
        assertEquals(5, (Integer) dao.callListWithNamedTrailingOut(List.of("a")).getOutParamValue("outVal"));
        assertEquals(6, (Integer) dao.callListWithPositionalTrailingOut(List.of("a")).getOutParamValue(3));
        assertEquals(2, dao.callBatchSingleParam(List.of(List.of("a"), List.of("b"))));

        // Mixed batch with pre-snapshotted row keeps snapshot == null until the mixed branch allocates it (L3344-3345)
        final List<Object> mixedRows = List.of(1, com.landawn.abacus.jdbc.dao.DaoUtil.snapshotArguments(List.of(2, 3)));
        assertEquals(2, dao.callBatchMixed(mixedRows));

        // Direct check for defensive blank-name guard in procedureParametersSetter (L3399-3400)
        final Class<?> queryInfoClass = Class.forName("com.landawn.abacus.jdbc.DaoImpl$QueryInfo");
        final Method setterMethod = DaoImpl.class.getDeclaredMethod("procedureParametersSetter", queryInfoClass, String.class, int[].class, String[].class);
        setterMethod.setAccessible(true);
        final var ex = assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> setterMethod.invoke(null, null, "m", new int[] { 0 }, new String[] { "   " }));
        assertInstanceOf(UnsupportedOperationException.class, ex.getCause());
    }
}
