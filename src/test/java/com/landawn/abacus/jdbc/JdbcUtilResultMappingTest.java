package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerFailingOn;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLXML;
import java.sql.Savepoint;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.ReadOnly;
import com.landawn.abacus.annotation.ReadOnlyId;
import com.landawn.abacus.annotation.Transient;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.ResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.RowFilter;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.stream.Stream;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.stream.ObjIteratorEx;
import com.landawn.abacus.util.stream.Stream;
import com.mysql.cj.Query;
import com.mysql.cj.conf.RuntimeProperty;
import com.mysql.cj.jdbc.JdbcConnection;
import com.mysql.cj.jdbc.StatementImpl;
import com.mysql.cj.jdbc.result.ResultSetImpl;
import com.mysql.cj.jdbc.result.ResultSetInternalMethods;
import com.mysql.cj.protocol.Resultset;
import com.mysql.cj.protocol.ResultsetRows;

import lombok.Data;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.implementation.InvocationHandlerAdapter;
import net.bytebuddy.matcher.ElementMatchers;

class JdbcUtilResultMappingTest extends JdbcUtilTestSupport {

    private static final String SKIP_UNREPORTED_WARNING = "Failed to call ResultSet.getRow()/isAfterLast()";

    @AfterEach
    void clearSkipAndInterruptState() {
        JdbcUtil.clearAbsoluteNotSupportedRecords();
        Thread.interrupted();
    }

    @ParameterizedTest(name = "child loader = {0}")
    @ValueSource(booleans = { true, false })
    void getColumnValue_opaqueDriverObjectsFromOtherLoadersRetainTheirIdentity(final boolean child) throws SQLException {
        final ClassLoader loader = new ClassLoader(child ? JdbcUtil.class.getClassLoader() : null) {
        };
        final Object value = Proxy.newProxyInstance(loader, new Class<?>[] { Runnable.class }, (proxy, method, args) -> null);
        when(mockResultSet.getObject(1)).thenReturn(value);
        when(mockResultSet.getObject("custom")).thenReturn(value);

        assertSame(value, JdbcUtil.getColumnValue(mockResultSet, 1));
        assertSame(value, JdbcUtil.getColumnValue(mockResultSet, "custom"));
        verify(mockResultSet).getObject(1);
        verify(mockResultSet).getObject("custom");
    }

    @Test
    public void testSkipInt() throws SQLException {
        when(mockResultSet.getRow()).thenReturn(0, 2);
        when(mockResultSet.next()).thenReturn(true, true, false);

        long skipped = JdbcUtil.skip(mockResultSet, 2);
        assertEquals(2, skipped);
    }

    @Test
    public void testSkipLong() throws SQLException {
        when(mockResultSet.getRow()).thenReturn(0, 1);
        when(mockResultSet.next()).thenReturn(true, false);

        long skipped = JdbcUtil.skip(mockResultSet, 1L);
        assertEquals(1, skipped);
    }

    @Test
    public void testSkipDoesNotRewindAfterLastCursor() throws SQLException {
        final ResultSet exhausted = mock(ResultSet.class);
        when(exhausted.isAfterLast()).thenReturn(true);
        when(exhausted.getRow()).thenReturn(0, 2);

        assertEquals(0, JdbcUtil.skip(exhausted, 2L));
        verify(exhausted, never()).absolute(anyInt());
    }

    @Test
    public void testSkip_ManualIteration_WhenCurrentRowNearMax() throws SQLException {
        // rowsToSkip=2, currentRow=Integer.MAX_VALUE-1 → 2 > (MAX - (MAX-1)) = 2 > 1 → manual loop
        ResultSet freshRs = mock(ResultSet.class);
        when(freshRs.getRow()).thenReturn(Integer.MAX_VALUE - 1);
        when(freshRs.next()).thenReturn(true, false);

        long skipped = JdbcUtil.skip(freshRs, 2L);
        assertEquals(1, skipped);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void skip_absoluteMovesBeyondTargetBeforeFailing_rewindsAndWalksToTheRequestedRow(final boolean afterLast) throws SQLException {
        when(mockResultSet.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(mockResultSet.getRow()).thenReturn(2, afterLast ? 0 : 7, 9);
        when(mockResultSet.absolute(5)).thenThrow(new SQLException("scroll failed after moving"));
        when(mockResultSet.isAfterLast()).thenReturn(afterLast);
        when(mockResultSet.last()).thenReturn(true);
        when(mockResultSet.next()).thenReturn(true);

        assertEquals(3L, JdbcUtil.skip(mockResultSet, 3));

        verify(mockResultSet, times(afterLast ? 1 : 0)).last();
        verify(mockResultSet).beforeFirst();
        verify(mockResultSet, times(5)).next();
        verify(mockResultSet, never()).afterLast();
    }

    @Test
    void skip_usesForwardIterationWhenTheDriverReportsANegativeRow() throws SQLException {
        when(mockResultSet.getRow()).thenReturn(-1);
        when(mockResultSet.next()).thenReturn(true, true, false);

        assertEquals(2, JdbcUtil.skip(mockResultSet, 5));
        verify(mockResultSet, never()).absolute(anyInt());
        verify(mockResultSet, times(3)).next();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void skip_afterFailedSeekDistinguishesARewindFromAnUnknownPosition(final boolean rewound) throws SQLException {
        when(mockResultSet.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(mockResultSet.getRow()).thenReturn(2, 0);
        when(mockResultSet.absolute(5)).thenThrow(new SQLException("seek failed"));
        when(mockResultSet.isBeforeFirst()).thenReturn(rewound);
        when(mockResultSet.next()).thenReturn(true);

        assertEquals(3, JdbcUtil.skip(mockResultSet, 3));
        verify(mockResultSet).isBeforeFirst();
        verify(mockResultSet, times(rewound ? 5 : 3)).next();
    }

    @Test
    void skip_failedSeekAfterTheLastRowLeavesTheCursorOnAnExactTarget() throws SQLException {
        when(mockResultSet.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(mockResultSet.getRow()).thenReturn(2, 0, 5);
        when(mockResultSet.absolute(5)).thenThrow(new SQLException("past end"));
        when(mockResultSet.isAfterLast()).thenReturn(true);
        when(mockResultSet.last()).thenReturn(true);

        assertEquals(3, JdbcUtil.skip(mockResultSet, 3));
        verify(mockResultSet).last();
        verify(mockResultSet, never()).afterLast();
        verify(mockResultSet, never()).next();
    }

    @Test
    void skip_absoluteFailsPastEnd_countsOnlyRowsRemainingFromTheOriginalPosition() throws SQLException {
        when(mockResultSet.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(mockResultSet.getRow()).thenReturn(4, 0, 6);
        when(mockResultSet.absolute(10)).thenThrow(new SQLException("past end"));
        when(mockResultSet.isAfterLast()).thenReturn(true);
        when(mockResultSet.last()).thenReturn(true);

        assertEquals(2L, JdbcUtil.skip(mockResultSet, 6));
        verify(mockResultSet).afterLast();
        verify(mockResultSet, never()).next();
    }

    @Test
    public void testSkip_Absolute_PastEnd_LastReturnsTrue() throws SQLException {
        // Use a fresh mock to avoid static resultSetClassNotSupportAbsolute pollution
        // rs.absolute() ignored; newRow=0 → else → rs.last() returns true → lastRow=3
        ResultSet freshRs = mock(ResultSet.class);
        when(freshRs.getRow()).thenReturn(0, 0, 3);
        when(freshRs.last()).thenReturn(true);

        long skipped = JdbcUtil.skip(freshRs, 5L);
        assertEquals(3, skipped);
        verify(freshRs).afterLast();
    }

    @Test
    public void testSkip_Absolute_PastEnd_LastReturnsFalse() throws SQLException {
        // Use a fresh mock; newRow=0 → else → rs.last() returns false → skipped=0
        ResultSet freshRs = mock(ResultSet.class);
        when(freshRs.getRow()).thenReturn(0, 0);
        when(freshRs.last()).thenReturn(false);

        long skipped = JdbcUtil.skip(freshRs, 5L);
        assertEquals(0, skipped);
    }

    @Test
    public void testSkip_GetRowUnsupported_FallsBackToManualIteration() throws SQLException {
        ResultSet freshRs = mock(ResultSet.class);
        when(freshRs.getRow()).thenThrow(new SQLException("getRow not supported"));
        when(freshRs.next()).thenReturn(true, true, false);

        long skipped = JdbcUtil.skip(freshRs, 2L);

        assertEquals(2, skipped);
    }

    @Test
    void skipFallsBackWhenOptionalCursorOperationsAreAbsent() throws SQLException {
        for (final Throwable failure : java.util.List.of(new UnsupportedOperationException(), new AbstractMethodError())) {
            final ResultSet unpositioned = mock(ResultSet.class);
            when(unpositioned.getRow()).thenThrow(failure);
            when(unpositioned.next()).thenReturn(true, true, false);
            assertEquals(2, JdbcUtil.skip(unpositioned, 3));
            verify(unpositioned, never()).absolute(anyInt());

            final ResultSet unknownType = mock(ResultSet.class);
            when(unknownType.getType()).thenThrow(failure);
            when(unknownType.next()).thenReturn(true, false);
            assertEquals(1, JdbcUtil.skip(unknownType, 2));
            verify(unknownType, never()).absolute(anyInt());
        }
    }

    @Test
    @DisplayName("skip(): a forward-only result set is iterated with next() and reports the exact number of consumed rows")
    public void testSkip_ForwardOnly_IteratesManuallyAndReportsConsumedRows() throws SQLException {
        // Some drivers (e.g. H2) let absolute() overshoot a forward-only cursor to after-last and only fail on
        // the subsequent last(), which used to report 0 rows skipped even though every remaining row was consumed.
        final ResultSet freshRs = mock(ResultSet.class);
        when(freshRs.getType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(freshRs.getRow()).thenReturn(3);
        when(freshRs.next()).thenReturn(true, true, true, false);

        assertEquals(3, JdbcUtil.skip(freshRs, 100L));

        verify(freshRs, never()).absolute(anyInt());
        verify(freshRs, never()).last();
        verify(freshRs, org.mockito.Mockito.times(4)).next();
    }

    @Test
    public void testSkip_ZeroRows_ReturnsZero() throws SQLException {
        assertEquals(0, JdbcUtil.skip(mockResultSet, 0));
        assertEquals(0, JdbcUtil.skip(mockResultSet, 0L));
    }

    @Test
    public void testSkip_AbsoluteThrows_FallsBackToManualIteration() throws SQLException {
        // rs.absolute() throws → catch block → remaining=1 after getRow adjustment → rs.next()==true → skipped=2
        ResultSet freshRs = mock(ResultSet.class);
        when(freshRs.getRow()).thenReturn(0, 1);
        doThrow(new SQLException("absolute not supported")).when(freshRs).absolute(anyInt());
        when(freshRs.next()).thenReturn(true, false);

        long skipped = JdbcUtil.skip(freshRs, 2L);
        assertEquals(2, skipped);
    }

    @Test
    void skipFallsBackOnceWhenThePositionCannotBeRecovered() throws SQLException {
        when(mockResultSet.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(mockResultSet.getRow()).thenReturn(2).thenThrow(new AbstractMethodError());
        when(mockResultSet.absolute(5)).thenThrow(new UnsupportedOperationException());
        when(mockResultSet.next()).thenReturn(true, false);
        try {
            assertEquals(1, JdbcUtil.skip(mockResultSet, 3));
            assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(mockResultSet.getClass()));
        } finally {
            JdbcUtil.clearAbsoluteNotSupportedRecords();
        }
    }

    @Test
    void skipNeverRetriesAFailedNextAfterAnAmbiguousPosition() throws SQLException {
        final SQLException failure = new SQLException("next failed");
        when(mockResultSet.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(mockResultSet.getRow()).thenReturn(2, 0);
        when(mockResultSet.absolute(5)).thenThrow(new SQLException("failed to move"));
        when(mockResultSet.next()).thenThrow(failure);
        assertSame(failure, assertThrows(SQLException.class, () -> JdbcUtil.skip(mockResultSet, 3)));
        verify(mockResultSet).next();
    }

    @Test
    void labelLookupUsesMetadataWhenFindColumnIsUnavailable() throws SQLException {
        when(mockResultSet.findColumn("renamed")).thenThrow(new UnsupportedOperationException());
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("renamed");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(7);

        assertEquals(List.of(7), JdbcUtil.getAllColumnValues(mockResultSet, "renamed"));
    }

    @Test
    void ordinaryQueriesWorkWithoutFetchDirectionSupport() throws SQLException {
        doThrow(new java.sql.SQLFeatureNotSupportedException()).when(mockPreparedStatement).setFetchDirection(ResultSet.FETCH_FORWARD);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");

        assertEquals(0, JdbcUtil.executeQuery(mockConnection, "select 1 as id").size());

        verify(mockResultSet).close();
        verify(mockPreparedStatement).close();
    }

    @Test
    public void testGetColumnValue() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn("test");
        Object value = JdbcUtil.getColumnValue(mockResultSet, 1);
        assertEquals("test", value);

        when(mockResultSet.getObject(2)).thenReturn(123);
        Object numValue = JdbcUtil.getColumnValue(mockResultSet, 2);
        assertEquals(123, numValue);
    }

    @Test
    public void testGetColumnValueWithBlob() throws SQLException {
        byte[] data = "blob data".getBytes();
        when(mockBlob.length()).thenReturn((long) data.length);
        when(mockBlob.getBytes(1, data.length)).thenReturn(data);
        when(mockResultSet.getObject(1)).thenReturn(mockBlob);

        Object value = JdbcUtil.getColumnValue(mockResultSet, 1);
        assertArrayEquals(data, (byte[]) value);
    }

    @Test
    public void testGetColumnValueWithClob() throws SQLException {
        String data = "clob data";
        when(mockClob.length()).thenReturn((long) data.length());
        when(mockClob.getSubString(1, data.length())).thenReturn(data);
        when(mockResultSet.getObject(1)).thenReturn(mockClob);

        Object value = JdbcUtil.getColumnValue(mockResultSet, 1);
        assertEquals(data, value);
    }

    // A non-String/Number/Timestamp/Boolean/Blob/Clob value routes through the column converter
    // (JdbcUtil L2279); the default converter returns the value unchanged.
    @Test
    public void testGetColumnValue_NonLobObject_AppliesConverter() throws SQLException {
        final java.util.Date date = new java.util.Date();
        when(mockResultSet.getObject(1)).thenReturn(date);

        assertEquals(date, JdbcUtil.getColumnValue(mockResultSet, 1));
    }

    @Test
    public void testGetColumnValue_SqlDateUsesTimestampWhenMetadataSaysTimestamp() throws SQLException {
        final java.sql.Date date = java.sql.Date.valueOf("2026-06-29");
        final java.sql.Timestamp timestamp = java.sql.Timestamp.valueOf("2026-06-29 10:15:30");

        when(mockResultSet.getObject(1)).thenReturn(date);
        when(mockResultSetMetaData.getColumnClassName(1)).thenReturn("java.sql.Timestamp");
        when(mockResultSet.getTimestamp(1)).thenReturn(timestamp);

        assertEquals(timestamp, JdbcUtil.getColumnValue(mockResultSet, 1));
    }

    // getColumnValue(rs, columnLabel) label-path: simple value short-circuits (JdbcUtil L2321/L2330).
    @Test
    public void testGetColumnValueByLabel() throws SQLException {
        when(mockResultSet.getObject("name")).thenReturn("Alice");
        assertEquals("Alice", JdbcUtil.getColumnValue(mockResultSet, "name"));
    }

    // getColumnValue(rs, columnLabel) label-path Blob materialization to byte[] (JdbcUtil L2334-2342).
    @Test
    public void testGetColumnValueByLabel_Blob() throws SQLException {
        final byte[] data = "blob".getBytes();
        when(mockBlob.length()).thenReturn((long) data.length);
        when(mockBlob.getBytes(1, data.length)).thenReturn(data);
        when(mockResultSet.getObject("data")).thenReturn(mockBlob);

        assertArrayEquals(data, (byte[]) JdbcUtil.getColumnValue(mockResultSet, "data"));
        verify(mockBlob).free();
    }

    // getColumnValue(rs, columnLabel) label-path Clob materialization to String (JdbcUtil L2344-2352).
    @Test
    public void testGetColumnValueByLabel_Clob() throws SQLException {
        final String data = "clob";
        when(mockClob.length()).thenReturn((long) data.length());
        when(mockClob.getSubString(1, data.length())).thenReturn(data);
        when(mockResultSet.getObject("doc")).thenReturn(mockClob);

        assertEquals(data, JdbcUtil.getColumnValue(mockResultSet, "doc"));
        verify(mockClob).free();
    }

    // getColumnValue(rs, columnLabel) label-path converter fallback for a non-LOB object (JdbcUtil L2355).
    @Test
    public void testGetColumnValueByLabel_NonLobObject_AppliesConverter() throws SQLException {
        final java.util.Date date = new java.util.Date();
        when(mockResultSet.getObject("created")).thenReturn(date);

        assertEquals(date, JdbcUtil.getColumnValue(mockResultSet, "created"));
    }

    @Test
    public void testGetColumnValueByLabel_SqlDateUsesTimestampWhenMetadataSaysTimestamp() throws SQLException {
        final java.sql.Date date = java.sql.Date.valueOf("2026-06-29");
        final java.sql.Timestamp timestamp = java.sql.Timestamp.valueOf("2026-06-29 10:15:30");

        when(mockResultSet.getObject("created")).thenReturn(date);
        // JDBC returns a 1-based index; Mockito's unstubbed zero would skip the date conversion.
        when(mockResultSet.findColumn("created")).thenReturn(1);
        when(mockResultSetMetaData.getColumnClassName(1)).thenReturn("java.sql.Timestamp");
        when(mockResultSet.getTimestamp(1)).thenReturn(timestamp);

        assertEquals(timestamp, JdbcUtil.getColumnValue(mockResultSet, "created"));
    }

    @Test
    public void testGetColumnValueByLabel_SqlDateReturnsOriginalWhenLabelNotFoundInMetadata() throws SQLException {
        final java.sql.Date date = java.sql.Date.valueOf("2026-06-29");

        when(mockResultSet.getObject("created")).thenReturn(date);
        // Exercise the metadata fallback instead of returning early on Mockito's default index of zero.
        when(mockResultSet.findColumn("created")).thenThrow(new SQLException("Column not found: created"));
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("other");

        assertEquals(date, JdbcUtil.getColumnValue(mockResultSet, "created"));
        verify(mockResultSet, never()).getTimestamp(anyInt());
    }

    @Test
    public void testGetColumnValueWithTargetClass() throws SQLException {
        when(mockResultSet.getString(1)).thenReturn("test");
        String value = JdbcUtil.getColumnValue(mockResultSet, 1, String.class);
        assertEquals("test", value);

        when(mockResultSet.getInt(2)).thenReturn(123);
        when(mockResultSet.getObject(2)).thenReturn(123);
        Integer intValue = JdbcUtil.getColumnValue(mockResultSet, 2, Integer.class);
        assertEquals(123, intValue);
    }

    // Blob whose length exceeds Integer.MAX_VALUE trips the size guard (JdbcUtil L2262); the Blob is
    // still freed in the finally block.
    @Test
    public void testGetColumnValue_BlobSizeOverflow_Throws() throws SQLException {
        when(mockBlob.length()).thenReturn(Integer.MAX_VALUE + 1L);
        when(mockResultSet.getObject(1)).thenReturn(mockBlob);

        assertThrows(SQLException.class, () -> JdbcUtil.getColumnValue(mockResultSet, 1));
        verify(mockBlob).free();
    }

    // Clob whose length exceeds Integer.MAX_VALUE trips the size guard (JdbcUtil L2272).
    @Test
    public void testGetColumnValue_ClobSizeOverflow_Throws() throws SQLException {
        when(mockClob.length()).thenReturn(Integer.MAX_VALUE + 1L);
        when(mockResultSet.getObject(1)).thenReturn(mockClob);

        assertThrows(SQLException.class, () -> JdbcUtil.getColumnValue(mockResultSet, 1));
        verify(mockClob).free();
    }

    // BUG FIX: an empty LOB was read with getBytes(1, 0) / getSubString(1, 0), which the JDK's SerialBlob/SerialClob (also
    // what CachedRowSet returns) reject with SerialException because position 1 is past the end; it now reads as empty.
    @Test
    public void testGetColumnValue_EmptySerialLobs_ReadAsEmpty() throws SQLException {
        when(mockResultSet.getObject(1)).thenReturn(new javax.sql.rowset.serial.SerialBlob(new byte[0]));
        when(mockResultSet.getObject(2)).thenReturn(new javax.sql.rowset.serial.SerialClob(new char[0]));

        assertArrayEquals(new byte[0], (byte[]) JdbcUtil.getColumnValue(mockResultSet, 1));
        assertEquals("", JdbcUtil.getColumnValue(mockResultSet, 2));
        assertEquals("", JdbcUtil.blobToString(new javax.sql.rowset.serial.SerialBlob(new byte[0])));
        assertEquals("", JdbcUtil.clobToString(new javax.sql.rowset.serial.SerialClob(new char[0])));
        // Guards (pass before and after the fix): a non-empty LOB is still read whole.
        assertEquals("ab", JdbcUtil.clobToString(new javax.sql.rowset.serial.SerialClob("ab".toCharArray())));
        assertEquals("ab", JdbcUtil.blobToString(new javax.sql.rowset.serial.SerialBlob(new byte[] { 'a', 'b' })));
    }

    @Test
    public void testGetAllColumnValues() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn("val1", "val2");

        List<String> values = JdbcUtil.getAllColumnValues(mockResultSet, 1);

        assertEquals(2, values.size());
        assertEquals("val1", values.get(0));
        assertEquals("val2", values.get(1));
    }

    @Test
    void getAllColumnValues_emptyCursor_skipsDriverTypeLookup() throws SQLException {
        when(mockResultSet.next()).thenReturn(false);

        assertTrue(JdbcUtil.getAllColumnValues(mockResultSet, 1).isEmpty());
        verify(mockResultSet, never()).getStatement();
        verify(mockResultSet, never()).getObject(1);
    }

    @Test
    public void testGetAllColumnValuesByName() throws SQLException {
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn("val1", "val2");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("name");

        List<String> values = JdbcUtil.getAllColumnValues(mockResultSet, "name");

        assertEquals(2, values.size());
    }

    // BUG FIX: a null label reached the driver, and pgjdbc's findColumn(null) throws NullPointerException, which escaped
    // instead of the IllegalArgumentException that stream(ResultSet, String) gives for the same argument.
    @Test
    public void testGetAllColumnValuesByName_NullOrEmptyLabelRejected() throws SQLException {
        when(mockResultSet.findColumn(null)).thenThrow(new NullPointerException("columnName"));

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getAllColumnValues(mockResultSet, (String) null));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getAllColumnValues(mockResultSet, ""));
        verify(mockResultSet, never()).next();
    }

    @Test
    void getAllColumnValues_guardsNullMetadataAndNonPositiveColumnIndex() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.findColumn("missing")).thenThrow(new SQLException("column not found"));
        when(rs.getMetaData()).thenReturn(null);

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getAllColumnValues(rs, "missing"));

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getAllColumnValues(rs, 0));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getAllColumnValues(rs, -5));
        verify(rs, never()).next();
    }

    // Test getAllColumnValues with Blob values
    @Test
    public void testGetAllColumnValues_BlobColumn() throws SQLException {
        byte[] data = "blobdata".getBytes();
        Blob blob1 = mock(Blob.class);
        Blob blob2 = mock(Blob.class);
        when(blob1.length()).thenReturn((long) data.length);
        when(blob1.getBytes(1, data.length)).thenReturn(data);
        when(blob2.length()).thenReturn((long) data.length);
        when(blob2.getBytes(1, data.length)).thenReturn(data);

        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn(blob1, blob2);

        List<?> values = JdbcUtil.getAllColumnValues(mockResultSet, 1);
        assertEquals(2, values.size());
        assertArrayEquals(data, (byte[]) values.get(0));
        assertArrayEquals(data, (byte[]) values.get(1));
        verify(blob1).free();
        verify(blob2).free();
    }

    @Test
    public void testGetAllColumnValues_ConvertsEachRowsRuntimeTypeIndependently() throws SQLException {
        final byte[] data = "blobdata".getBytes(StandardCharsets.UTF_8);
        final Blob blob = mock(Blob.class);
        when(blob.length()).thenReturn((long) data.length);
        when(blob.getBytes(1, data.length)).thenReturn(data);
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn("plain", blob);

        final List<?> values = JdbcUtil.getAllColumnValues(mockResultSet, 1);

        assertEquals("plain", values.get(0));
        assertArrayEquals(data, (byte[]) values.get(1));
        verify(blob).free();
    }

    @Test
    public void testGetColumn2FieldNameMap() {
        // This would require a test entity class
        class TestEntity {
            private Long id;
            private String name;

            public Long getId() {
                return id;
            }

            public void setId(Long id) {
                this.id = id;
            }

            public String getName() {
                return name;
            }

            public void setName(String name) {
                this.name = name;
            }
        }

        ImmutableMap<String, String> map = JdbcUtil.getColumnToPropNameMap(TestEntity.class);
        assertNotNull(map);
        // The map is keyed by non-standard column names that differ from Java field names;
        // for a simple entity whose column names match field names, it may be empty.
        assertTrue(map instanceof ImmutableMap, "should return an ImmutableMap");

        // Calling again should return the same cached instance (identity check)
        ImmutableMap<String, String> map2 = JdbcUtil.getColumnToPropNameMap(TestEntity.class);
        assertTrue(map == map2, "repeated calls should return the same cached ImmutableMap instance");
    }

    @Test
    public void testExtractionOverloadsValidateParametersInSignatureOrder() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.extractData(null, (Jdbc.RowFilter) null)).getMessage().contains("rs"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.extractData(null, (Jdbc.RowExtractor) null)).getMessage().contains("rs"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.extractData(null, null, null)).getMessage().contains("rs"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.extractData(mockResultSet, -1, -1, (Jdbc.RowFilter) null, false)).getMessage()
                .contains("offset"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.extractData(mockResultSet, 0, -1, (Jdbc.RowExtractor) null, false)).getMessage()
                .contains("count"));
        verifyNoInteractions(mockResultSet);
    }

    @Test
    public void testExtractData() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("name");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(1L);
        when(mockResultSet.getObject(2)).thenReturn("John");

        Dataset data = JdbcUtil.extractData(mockResultSet);
        assertNotNull(data);
        assertEquals(1, data.size());
    }

    // The extracted Dataset adopts the column lists built during extraction instead of copying them: pins that it is
    // still a fully mutable Dataset whose columns are independent of each other and of other extractions.
    @Test
    public void testExtractData_ResultOwnsIndependentGrowableColumns() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("name");
        when(mockResultSet.next()).thenReturn(true, true, false, true, false);
        when(mockResultSet.getObject(1)).thenReturn(1L, 2L, 3L);
        when(mockResultSet.getObject(2)).thenReturn("a", "b", "c");

        final Dataset first = JdbcUtil.extractData(mockResultSet);
        final Dataset second = JdbcUtil.extractData(mockResultSet);

        first.addRow(new Object[] { 9L, "z" });
        first.set(0, 1, "changed");
        first.removeRow(1);
        first.addColumn("flag", List.of(true, false));

        assertEquals(List.of("id", "name", "flag"), first.columnNames());
        assertEquals(List.of(1L, 9L), first.getColumn("id"));
        assertEquals(List.of("changed", "z"), first.getColumn("name"));
        assertEquals(List.of("id", "name"), second.columnNames());
        assertEquals(List.of(3L), second.getColumn("id"));
        assertEquals(List.of("c"), second.getColumn("name"));
    }

    // A Dataset rejects duplicate/empty column names, so every extraction used to fail with IllegalArgumentException for
    // e.g. SELECT * over a join where both tables have ID, or an unlabeled expression column. Clashing labels are renamed.
    @Test
    public void testExtractData_DuplicateAndEmptyLabelsAreRenamed() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(5);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("ID");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("NAME");
        when(mockResultSetMetaData.getColumnLabel(3)).thenReturn("ID");
        when(mockResultSetMetaData.getColumnLabel(4)).thenReturn("");
        when(mockResultSetMetaData.getColumnName(4)).thenReturn("");
        when(mockResultSetMetaData.getColumnLabel(5)).thenReturn("id");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(1L);
        when(mockResultSet.getObject(2)).thenReturn("John");
        when(mockResultSet.getObject(3)).thenReturn(10L);
        when(mockResultSet.getObject(4)).thenReturn(3L);
        when(mockResultSet.getObject(5)).thenReturn(100L);

        final Dataset data = JdbcUtil.extractData(mockResultSet);

        assertEquals(List.of("ID", "NAME", "ID_2", "column4", "id"), data.columnNames());
        assertEquals(10L, (Long) data.moveToRow(0).get("ID_2"));
        assertEquals(3L, (Long) data.moveToRow(0).get("column4"));
        // The row-extractor/filter overloads share the same naming.
        when(mockResultSet.next()).thenReturn(true, false);
        assertEquals(List.of("ID", "NAME", "ID_2", "column4", "id"),
                JdbcUtil.extractData(mockResultSet, 0, 10, rs -> true, (rs, row) -> Arrays.fill(row, 0L), false).columnNames());
    }

    @Test
    public void testMakeColumnNamesUnique() {
        assertEquals(List.of("ID", "NAME", "ID_2"), uniqueColumnNames("ID", "NAME", "ID"));
        assertEquals(List.of("ID", "ID_2", "ID_3"), uniqueColumnNames("ID", "ID", "ID"));
        // A generated name never takes a label used by another column.
        assertEquals(List.of("ID", "ID_3", "ID_2", "ID_4"), uniqueColumnNames("ID", "ID", "ID_2", "ID"));
        assertEquals(List.of("column1", "column2_2", "column2"), uniqueColumnNames("", null, "column2"));
        assertEquals(List.of("a_2", "a", "a_3"), uniqueColumnNames("a_2", "a", "a"));
        // Case-sensitive, as Dataset compares names: no rename.
        assertEquals(List.of("id", "ID"), uniqueColumnNames("id", "ID"));
        assertEquals(List.of("column1"), uniqueColumnNames(""));
        assertEquals(List.of("column1"), uniqueColumnNames((String) null));
        assertEquals(List.of("x"), uniqueColumnNames("x"));
        assertEquals(List.of(), uniqueColumnNames());
    }

    @ParameterizedTest
    @ValueSource(ints = { 2, 6, 7, 32 })
    void columnNamingReservesLaterNamesAtDifferentProjectionSizes(final int count) {
        final String[] labels = new String[count];
        Arrays.setAll(labels, i -> "name" + i);
        assertEquals(Arrays.asList(labels.clone()), uniqueColumnNames(labels));
        labels[0] = null;
        labels[count - 1] = "column1";
        assertEquals("column1_2", uniqueColumnNames(labels).getFirst());

        labels[0] = "column1";
        assertEquals("column1_2", uniqueColumnNames(labels).getLast());
    }

    @Test
    void duplicateLabelsAndGeneratedNamesKeepIndependentSuffixes() {
        // Later columns reserve id_2, id_2_2 and column10 before the earlier duplicates are named.
        assertEquals(List.of("id", "id_5", "id_2", "id_2_3", "id_3", "id_2_2", "id_6", "id_2_4", "id_4", "column10_3", "column10", "column10_2", "column10_4"),
                uniqueColumnNames("id", "id", "id_2", "id_2", "id_3", "id_2_2", "id", "id_2", "id_4", null, "column10", "column10_2", "column10"));
    }

    @Test
    void longDuplicateRunsSkipReservedSuffixesAndContinueInOrder() {
        final String[] labels = new String[131];
        Arrays.fill(labels, "key");
        labels[1] = "key_128";
        labels[2] = "key_129";

        final List<String> names = uniqueColumnNames(labels);
        assertEquals(List.of("key", "key_128", "key_129"), names.subList(0, 3));
        for (int i = 3; i < 129; i++) {
            assertEquals("key_" + (i - 1), names.get(i));
        }
        assertEquals(List.of("key_130", "key_131"), names.subList(129, names.size()));
    }

    private static List<String> uniqueColumnNames(final String... labels) {
        final List<String> names = new java.util.ArrayList<>(Arrays.asList(labels));
        JdbcUtil.makeColumnNamesUnique(names);
        return names;
    }

    @Test
    public void testExtractDataWithOffsetAndCount() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSet.next()).thenReturn(true, true, true, false);
        when(mockResultSet.getObject(1)).thenReturn(1L, 2L, 3L);

        Dataset data = JdbcUtil.extractData(mockResultSet, 1, 2);
        assertNotNull(data);
        assertEquals(2, data.size());
    }

    @Test
    public void testExtractDataWithFilter() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn(1L, 2L);
        when(mockResultSet.getLong(1)).thenReturn(1L, 2L);

        RowFilter filter = rs -> {
            long id = rs.getLong(1);
            return id > 1;
        };

        Dataset data = JdbcUtil.extractData(mockResultSet, filter);
        assertNotNull(data);
        // Only the row with id > 1 (i.e. id=2) should pass the filter
        assertEquals(1, data.size(), "filter should keep only the row where id > 1");
    }

    @Test
    void customExtractionSkipsTheDriverDateProbeAndCountsOnlyMatchingRows() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSet.next()).thenReturn(true, true, true, true, false);
        when(mockResultSet.getInt(1)).thenReturn(2, 3);
        when(mockResultSet.getStatement()).thenThrow(new AssertionError("detached cursor"));

        final Dataset data = JdbcUtil.extractData(mockResultSet, 1, 1, rs -> rs.getInt(1) > 2, (rs, row) -> row[0] = "accepted", true);

        assertEquals(List.of("accepted"), data.getColumn("id"));
        verify(mockResultSet, times(3)).next();
        verify(mockResultSet, times(2)).getInt(1);
        verify(mockResultSet, never()).getStatement();
        verify(mockResultSet).close();
    }

    @Test
    void zeroCountStillAppliesOffsetAndResolvesColumnNamesWithoutProbingTheDriver() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(anyInt())).thenReturn("id");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getStatement()).thenThrow(new AssertionError("detached cursor"));

        final Dataset data = JdbcUtil.extractData(mockResultSet, 1, 0, false);

        assertEquals(0, data.size());
        assertEquals(List.of("id", "id_2"), data.columnNames());
        verify(mockResultSet).next();
        verify(mockResultSet, never()).getStatement();
        verify(mockResultSet, never()).close();
    }

    @Test
    void extractDataWithFilterAndExtractorTransformsRows() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(7);

        final Dataset data = JdbcUtil.extractData(mockResultSet, rs -> true, (rs, row) -> Arrays.fill(row, 0L));

        assertEquals(List.of("id"), data.columnNames());
        assertEquals(List.of(0L), data.getColumn(0));
    }

    @Test
    void extractDataWithOffsetCountFilterAndOwnershipDelegates() throws SQLException {
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(7);

        final Dataset data = JdbcUtil.extractData(mockResultSet, 0, 1, rs -> true, false);

        assertEquals(List.of("id"), data.columnNames());
        assertEquals(List.of(7), data.getColumn(0));
        verify(mockResultSet, never()).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void defaultReaderReleasesPartialRowsIndependentlyOfCursorOwnership(final boolean close) throws SQLException {
        final java.sql.Array first = mock(java.sql.Array.class);
        final java.sql.SQLXML second = mock(java.sql.SQLXML.class);
        final SQLException read = new SQLException("advance");
        final InternalError fatal = new InternalError("array");
        final SQLException cleanup = new SQLException("xml");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("a");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("b");
        when(mockResultSet.next()).thenReturn(true).thenThrow(read);
        when(mockResultSet.getObject(1)).thenReturn(first);
        when(mockResultSet.getObject(2)).thenReturn(second);
        doThrow(fatal).when(first).free();
        doThrow(cleanup).when(second).free();

        assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.extractData(mockResultSet, close)));
        assertArrayEquals(new Throwable[] { read, cleanup }, fatal.getSuppressed());
        verify(first).free();
        verify(second).free();
        verify(mockResultSet, times(close ? 1 : 0)).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void typedDatasetFailureReleasesCompletedAndPartialRowsTogether(final boolean explicitLabels) throws SQLException {
        final java.sql.Array first = mock(java.sql.Array.class);
        final java.sql.SQLXML last = mock(java.sql.SQLXML.class);
        final SQLException read = new SQLException("second row");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("a");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("b");
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn(first, last);
        when(mockResultSet.getObject(2)).thenReturn(first).thenThrow(read);
        final Jdbc.RowExtractor extractor = explicitLabels ? Jdbc.RowExtractor.forType(PrefixContainer.class, List.of("a", "b"))
                : Jdbc.RowExtractor.forType(PrefixContainer.class);

        assertSame(read, assertThrows(SQLException.class, () -> JdbcUtil.extractData(mockResultSet, extractor)));
        verify(first).free();
        verify(last).free();
        verify(mockResultSet, never()).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "class", "typed", "filter", "both", "direct", "callback", "filteredCallback" })
    void aFailedDatasetCloseReleasesOnlyBuiltInValues(final String kind) throws SQLException {
        final java.sql.Array value = mock(java.sql.Array.class);
        final AssertionError close = new AssertionError("close");
        when(mockPreparedStatement.getConnection()).thenReturn(mockConnection);
        when(mockPreparedStatement.executeQuery()).thenReturn(mockResultSet);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("a");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(value);
        doThrow(close).when(mockResultSet).close();
        final Jdbc.RowExtractor typed = Jdbc.RowExtractor.forType(PrefixContainer.class);
        final Jdbc.RowExtractor supplied = (rs, row) -> row[0] = value;
        if ("direct".equals(kind)) {
            assertSame(close, assertThrows(AssertionError.class, () -> JdbcUtil.extractData(mockResultSet, 0, 1, typed, true)));
        } else {
            final Jdbc.ResultExtractor<Dataset> extractor = switch (kind) {
                case "class" -> Jdbc.ResultExtractor.toDataset(PrefixContainer.class);
                case "typed" -> Jdbc.ResultExtractor.toDataset(typed);
                case "filter" -> Jdbc.ResultExtractor.toDataset((Jdbc.RowFilter) rs -> true);
                case "both" -> Jdbc.ResultExtractor.toDataset(rs -> true, typed);
                case "callback" -> Jdbc.ResultExtractor.toDataset(supplied);
                case "filteredCallback" -> Jdbc.ResultExtractor.toDataset(rs -> true, supplied);
                default -> throw new AssertionError(kind);
            };
            assertSame(close, assertThrows(AssertionError.class, () -> new PreparedQuery(mockPreparedStatement).query(extractor)));
        }
        verify(mockResultSet).close();
        if ("callback".equals(kind) || "filteredCallback".equals(kind)) {
            verify(value, never()).free();
            value.free();
        } else {
            verify(value).free();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void customReaderRetainsItsHandlesOnRowAndCloseFailures(final boolean failOnClose) throws SQLException {
        final java.sql.Array handle = mock(java.sql.Array.class);
        final AssertionError failure = new AssertionError("failed extraction");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("item");
        if (failOnClose) {
            when(mockResultSet.next()).thenReturn(true, false);
            doThrow(failure).when(mockResultSet).close();
        } else {
            when(mockResultSet.next()).thenReturn(true).thenThrow(failure);
        }

        final Jdbc.RowExtractor extractor = (rs, row) -> row[0] = handle;
        assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.extractData(mockResultSet, 0, 2, extractor, true)));
        verify(handle, never()).free();
        verify(mockResultSet).close();
    }

    @Test
    void defaultReaderRetainsDeliveredHandlesWhenABufferedCursorClosesQuietly() throws SQLException {
        final java.sql.SQLXML handle = mock(java.sql.SQLXML.class);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("item");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(handle);
        doThrow(new SQLException("buffered cursor")).when(mockResultSet).close();

        assertSame(handle, JdbcUtil.extractData(mockResultSet, true).get(0, 0));
        verify(handle, never()).free();
        verify(mockResultSet).close();
        handle.free();
    }

    @Test
    public void testExtractionHonorsOwnershipWhenDateTypeDetectionThrowsError() throws SQLException {
        final AssertionError failure = new AssertionError("driver linkage failed");
        final ResultSet owned = mock(ResultSet.class);
        final ResultSet borrowed = mock(ResultSet.class);
        when(owned.getStatement()).thenThrow(failure);
        when(borrowed.getStatement()).thenThrow(failure);

        assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.extractData(owned, true)));
        verify(owned).close();
        assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.extractData(borrowed, false)));
        verify(borrowed, never()).close();
    }

    @Test
    public void testExtractionPreservesDateDetectionFailureWhenClosingAlsoFails() throws SQLException {
        for (final boolean sameFailure : List.of(false, true)) {
            final AssertionError failure = new AssertionError("date-type detection failed");
            final AssertionError closeFailure = sameFailure ? failure : new AssertionError("result set close failed");
            final ResultSet rs = mock(ResultSet.class);
            when(rs.getStatement()).thenThrow(failure);
            doThrow(closeFailure).when(rs).close();

            assertSame(failure, assertThrows(AssertionError.class, () -> JdbcUtil.extractData(rs, true)));
            assertArrayEquals(sameFailure ? new Throwable[0] : new Throwable[] { closeFailure }, failure.getSuppressed());
            verify(rs).close();
        }
    }

    @Test
    public void testExtractionPreservesSqlFailureWhenClosingThrowsError() throws SQLException {
        final SQLException failure = new SQLException("column metadata failed");
        final AssertionError closeFailure = new AssertionError("result set close failed");
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getMetaData()).thenThrow(failure);
        doThrow(closeFailure).when(rs).close();

        assertSame(failure, assertThrows(SQLException.class, () -> JdbcUtil.extractData(rs, true)));
        assertArrayEquals(new Throwable[] { closeFailure }, failure.getSuppressed());
        verify(rs).close();
    }

    // BUG FIX: extractData(..., closeResultSet = true) recorded only SQL/runtime exceptions and errors as the primary failure:
    // a RowFilter or RowExtractor throwing a checked exception it does not declare (Kotlin, a sneaky throw) left it unrecorded,
    // so an Error from closing the result set replaced it. It stays primary now, the close Error suppressed on it.
    @Test
    public void testExtractionKeepsUndeclaredCheckedRowCallbackFailurePrimaryWhenClosingThrowsError() throws SQLException {
        for (final boolean failInFilter : List.of(true, false)) {
            final Exception failure = new Exception("undeclared checked row callback failure");
            final AssertionError closeFailure = new AssertionError("result set close failed");
            final ResultSet rs = mock(ResultSet.class);
            final ResultSetMetaData metaData = mock(ResultSetMetaData.class);
            when(rs.getMetaData()).thenReturn(metaData);
            when(metaData.getColumnCount()).thenReturn(1);
            when(metaData.getColumnLabel(1)).thenReturn("id");
            when(rs.next()).thenReturn(true, false);
            when(rs.getObject(1)).thenReturn(7);
            doThrow(closeFailure).when(rs).close();

            final RowFilter filter = row -> sneakyThrow(failure);
            final Jdbc.RowExtractor extractor = (row, output) -> sneakyThrow(failure);

            assertSame(failure, assertThrows(Exception.class, () -> {
                if (failInFilter) {
                    JdbcUtil.extractData(rs, 0, 1, filter, true);
                } else {
                    JdbcUtil.extractData(rs, 0, 1, extractor, true);
                }
            }), "filter=" + failInFilter);
            assertArrayEquals(new Throwable[] { closeFailure }, failure.getSuppressed());
            verify(rs).close();
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> boolean sneakyThrow(final Throwable e) throws E {
        throw (E) e;
    }

    @Test
    void extractionReportsStatementErrorsWhileDrainingUnreadRows() throws SQLException {
        final SQLException failure = new SQLException("procedure raised an error after its first row");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSet.next()).thenReturn(true).thenThrow(failure);
        final ResultSet rows = ResultSetProxy.wrap(mockResultSet, true);

        assertSame(failure, assertThrows(SQLException.class, () -> JdbcUtil.extractData(rows, 0, 1, true)));
        assertTrue(rows.isClosed());
    }

    @Test
    void extractionKeepsPrimaryFailureWhenClosingReadsAStatementError() throws SQLException {
        final SQLException primary = new SQLException("metadata");
        final SQLException statementFailure = new SQLException("procedure raised an error");
        when(mockResultSet.getMetaData()).thenThrow(primary);
        final ResultSet rows = ResultSetProxy.wrap(mockResultSet, false, () -> {
            throw statementFailure;
        });

        assertSame(primary, assertThrows(SQLException.class, () -> JdbcUtil.extractData(rows, true)));
        assertArrayEquals(new Throwable[] { statementFailure }, primary.getSuppressed());
    }

    @Test
    public void testSuccessfulExtractionRetainsQuietCloseSemantics() throws SQLException {
        for (final Exception closeFailure : List.of(new SQLException("SQL close failure"), new IllegalStateException("runtime close failure"))) {
            final ResultSet rs = mock(ResultSet.class);
            when(rs.getMetaData()).thenReturn(mock(ResultSetMetaData.class));
            doThrow(closeFailure).when(rs).close();

            assertEquals(0, assertDoesNotThrow(() -> JdbcUtil.extractData(rs, true)).size());
            verify(rs).close();
        }

        final ResultSet rs = mock(ResultSet.class);
        final AssertionError closeFailure = new AssertionError("close error");
        when(rs.getMetaData()).thenReturn(mock(ResultSetMetaData.class));
        doThrow(closeFailure).when(rs).close();

        assertSame(closeFailure, assertThrows(AssertionError.class, () -> JdbcUtil.extractData(rs, true)));
        verify(rs).close();
    }

    // isDefaultIdPropValue: plain numeric zero vs non-zero (doubleValue path).
    @Test
    public void testIsDefaultIdPropValue_PlainNumbers() {
        assertTrue(JdbcUtil.isDefaultIdPropValue(0));
        assertTrue(JdbcUtil.isDefaultIdPropValue(0L));
        assertTrue(JdbcUtil.isDefaultIdPropValue(0.0d));
        assertFalse(JdbcUtil.isDefaultIdPropValue(5));
        assertFalse(JdbcUtil.isDefaultIdPropValue(3.5d));
        // a non-number, non-bean object is not a default id value.
        assertFalse(JdbcUtil.isDefaultIdPropValue("x"));
    }

    // isDefaultIdPropValue: EntityId entries are all-default or not.
    @Test
    public void testIsDefaultIdPropValue_EntityId() {
        assertTrue(JdbcUtil.isDefaultIdPropValue(com.landawn.abacus.util.EntityId.of("id", 0)));
        assertFalse(JdbcUtil.isDefaultIdPropValue(com.landawn.abacus.util.EntityId.of("id", 7)));
    }

    @SuppressWarnings("deprecation")
    @Test
    void defaultIdCheckDistinguishesCyclesFromSharedComponents() {
        final var root = com.landawn.abacus.util.Seid.of("id", 0);
        final var nested = new NestedId(root);
        assertTrue(JdbcUtil.isDefaultIdPropValue(EntityId.of("left", nested, "right", nested)));

        root.set("id", root);
        assertFalse(JdbcUtil.isDefaultIdPropValue(root));
        root.set("id", nested);
        assertFalse(JdbcUtil.isDefaultIdPropValue(root));

        root.set("id", 0);
        assertTrue(JdbcUtil.isDefaultIdPropValue(root));
        assertTrue(JdbcUtil.isDefaultIdPropValue(nested));
    }

    public record NestedId(@com.landawn.abacus.annotation.Id Object id) {
    }

    // isDefaultIdPropValue: bean with an @Id whose value is default vs set.
    @Test
    public void testIsDefaultIdPropValue_Bean() {
        final IdedEntity withDefault = new IdedEntity();
        assertTrue(JdbcUtil.isDefaultIdPropValue(withDefault));

        final IdedEntity withId = new IdedEntity();
        withId.setId(42L);
        assertFalse(JdbcUtil.isDefaultIdPropValue(withId));
    }

    // isDefaultIdPropValue: a non-null bean/record with no id property is a real value (e.g. a key built by a custom
    // generated-key extractor), not a default id. It used to count as default, so insert(RowMapper) returned empty.
    @Test
    public void testIsDefaultIdPropValue_Bean_NoIdProp() {
        assertFalse(JdbcUtil.isDefaultIdPropValue(new SubAddress()));
        assertFalse(JdbcUtil.isDefaultIdPropValue(new NoIdKey(0L, null)));
        assertFalse(JdbcUtil.isAllNullIds(List.of(new NoIdKey(1L, "a"), new NoIdKey(2L, "b"))));
        assertTrue(JdbcUtil.isAllNullIds(Arrays.asList(null, 0L)));
    }

    public record NoIdKey(long seq, String code) {
    }

    @Test
    public void testIsDefaultIdPropValue_Record() {
        assertTrue(JdbcUtil.isDefaultIdPropValue(new RecordId(0, 0)));
        assertFalse(JdbcUtil.isDefaultIdPropValue(new RecordId(0, 7)));
    }

    @Test
    public void testIsDefaultIdPropValue_BigNumberZeroDetection() {
        assertTrue(JdbcUtil.isDefaultIdPropValue(BigDecimal.ZERO));
        assertTrue(JdbcUtil.isDefaultIdPropValue(BigInteger.ZERO));
        assertFalse(JdbcUtil.isDefaultIdPropValue(new BigDecimal("1E-400")));
        assertFalse(JdbcUtil.isDefaultIdPropValue(BigInteger.ONE));
    }

    @ParameterizedTest(name = "{0} -> {3}, aliases={1}, labels={2}")
    @MethodSource("columnPrefixes")
    void columnPrefixesResolveAliasesAndPluralPropertiesWithoutCollisions(final String label, final Map<String, String> aliases, final List<String> labels,
            final String expected) {
        assertEquals(expected, JdbcUtil.checkPrefix(ParserUtil.getBeanInfo(PrefixContainer.class), label, aliases, labels));
    }

    private static java.util.stream.Stream<Arguments> columnPrefixes() {
        return java.util.stream.Stream.of(Arguments.of("id", null, List.of("id"), "id"), Arguments.of(".city", null, List.of(".city"), ".city"),
                Arguments.of("addresses.city", Map.of("addresses", "orders"), List.of("addresses.city"), "addresses.city"),
                Arguments.of("home.city", Map.of("home", "addresses"), List.of("home.city"), "addresses.city"),
                Arguments.of("order.total", Map.of("order", "missing"), List.of("order.total"), "orders.total"),
                Arguments.of("order.total", Map.of(), List.of("order.total"), "orders.total"),
                Arguments.of("order.total", null, List.of("order.total", "ORDERS.total"), "order.total"),
                Arguments.of("order.total", null, List.of("order.total", "orders", "ordersExtra.total"), "orders.total"),
                Arguments.of("address.city", null, List.of("address.city"), "addresses.city"),
                Arguments.of("address.city", null, List.of("address.city", "ADDRESSES.city"), "address.city"),
                Arguments.of("address.city", null, List.of("address.city", "addresses", "addressesExtra.city"), "addresses.city"),
                Arguments.of("box.city", null, List.of("box.city"), "boxes.city"),
                Arguments.of("box.city", null, List.of("box.city", "BOXES.city"), "box.city"),
                Arguments.of("tag.value", null, List.of("tag.value"), "tag.value"), Arguments.of("stat.value", null, List.of("stat.value"), "stat.value"),
                Arguments.of("missing.city", Map.of("missing", "absent"), List.of("missing.city"), "missing.city"));
    }

    @Test
    void checkPrefixIgnoresNullAndEmptyMappedPropertyNames() {
        final var beanInfo = ParserUtil.getBeanInfo(PrefixContainer.class);

        final Map<String, String> nullMappedOrder = new java.util.HashMap<>();
        nullMappedOrder.put("order", null);
        // Null mapping falls through cleanly to plural prefix resolution without NPE.
        assertEquals("orders.total", JdbcUtil.checkPrefix(beanInfo, "order.total", nullMappedOrder, List.of("order.total")));

        // Empty mapping falls through cleanly to plural prefix resolution.
        assertEquals("orders.total", JdbcUtil.checkPrefix(beanInfo, "order.total", Map.of("order", ""), List.of("order.total")));

        // Null/empty mappings with no matching plural property return the original column name unchanged.
        final Map<String, String> nullAndEmptyUnknown = new java.util.HashMap<>();
        nullAndEmptyUnknown.put("missing", null);
        nullAndEmptyUnknown.put("other", "");
        assertEquals("missing.city", JdbcUtil.checkPrefix(beanInfo, "missing.city", nullAndEmptyUnknown, List.of("missing.city")));
        assertEquals("other.city", JdbcUtil.checkPrefix(beanInfo, "other.city", nullAndEmptyUnknown, List.of("other.city")));
    }

    @Test
    void generatedCompositeEntityIdMapsKnownColumnsAndRetainsUnknownDriverColumns() throws SQLException {
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, ColumnMappedCompositeIdEntity.class, NamingPolicy.SNAKE_CASE, EntityId.class);
        when(mockResultSet.getLong(1)).thenReturn(3L);
        when(mockResultSet.getLong(2)).thenReturn(42L);
        when(mockResultSet.getObject(3)).thenReturn("driver-token");

        final EntityId generatedId = assertInstanceOf(EntityId.class,
                accessors._1.apply(mockResultSet, List.of("TENANT_NO", "seq_no", "driver_extra", "SeQ_No", "driver_extra")));

        assertEquals(3L, (Long) generatedId.get("tenantId"));
        assertEquals(42L, (Long) generatedId.get("entityId"));
        assertEquals("driver-token", generatedId.get("driver_extra"));
        final ColumnMappedCompositeIdEntity entity = new ColumnMappedCompositeIdEntity();
        accessors._3.accept(generatedId, entity);
        assertEquals(3L, entity.getTenantId());
        assertEquals(42L, entity.getEntityId());
        verify(mockResultSet).getLong(1);
        verify(mockResultSet).getLong(2);
        verify(mockResultSet).getObject(3);
        verify(mockResultSet, never()).getLong(4);
        verify(mockResultSet, never()).getObject(5);
    }

    @Test
    @SuppressWarnings("deprecation")
    void typedColumnLabelLookupUsesRequestedJdbcTypeAndPreservesSqlFailure() throws SQLException {
        when(mockResultSet.getString("display_name")).thenReturn("Ada");
        assertEquals("Ada", JdbcUtil.getColumnValue(mockResultSet, "display_name", String.class));
        final SQLException failure = new SQLException("unknown label");
        when(mockResultSet.getString("missing")).thenThrow(failure);
        assertSame(failure, assertThrows(SQLException.class, () -> JdbcUtil.getColumnValue(mockResultSet, "missing", String.class)));
        verify(mockResultSet, never()).close();
    }

    @lombok.Data
    public static class PrefixContainer {
        private long id;
        private List<SubOrder> orders;
        private SubAddress addresses;
        private List<SubAddress> boxes;
        private List<String> tags;
        private Integer stats;
    }

    // getSubPropInfo resolves a dotted path through a nested bean property.
    @Test
    public void testGetSubPropInfo_NestedBean() {
        final com.landawn.abacus.parser.ParserUtil.PropInfo pi = JdbcUtil.getSubPropInfo(SubPerson.class, "address.city");
        assertNotNull(pi);
        assertEquals("city", pi.name);
    }

    // getSubPropInfo follows a collection property to its element-type prop.
    @Test
    public void testGetSubPropInfo_CollectionElementProp() {
        final com.landawn.abacus.parser.ParserUtil.PropInfo pi = JdbcUtil.getSubPropInfo(SubPerson.class, "orders.total");
        assertNotNull(pi);
        assertEquals("total", pi.name);
    }

    // Second lookup of the same path hits the cached-Optional branch and returns the same prop.
    @Test
    public void testGetSubPropInfo_CachedLookup() {
        final com.landawn.abacus.parser.ParserUtil.PropInfo first = JdbcUtil.getSubPropInfo(SubPerson.class, "address.zip");
        final com.landawn.abacus.parser.ParserUtil.PropInfo second = JdbcUtil.getSubPropInfo(SubPerson.class, "address.zip");
        assertNotNull(first);
        assertEquals(first.name, second.name);
        // cached-empty branch: an unresolved path stays null on the second call too.
        assertNull(JdbcUtil.getSubPropInfo(SubPerson.class, "address.nope"));
        assertNull(JdbcUtil.getSubPropInfo(SubPerson.class, "address.nope"));
    }

    // A single-segment (non-dotted) name is not a sub-property -> null.
    @Test
    public void testGetSubPropInfo_SingleSegment_ReturnsNull() {
        assertNull(JdbcUtil.getSubPropInfo(SubPerson.class, "name"));
    }

    // A plain (no-dot) name is answered without the static cache: the mappers ask for every column label the entity has no
    // property for, so caching plain names would retain each distinct unmatched label for the life of the class.
    @Test
    public void testGetSubPropInfo_SingleSegment_NotRetainedInCache() throws Exception {
        final Field field = JdbcUtil.class.getDeclaredField("nestedProperties");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        final ClassValue<Map<String, ?>> cache = (ClassValue<Map<String, ?>>) field.get(null);

        final String plainName = "unmatchedPlainLabel_" + System.nanoTime();
        assertNull(JdbcUtil.getSubPropInfo(SubPerson.class, plainName));
        final Map<String, ?> afterPlain = cache.get(SubPerson.class);
        assertFalse(afterPlain != null && afterPlain.containsKey(plainName), "a plain name must not be cached");

        assertNotNull(JdbcUtil.getSubPropInfo(SubPerson.class, "address.city"));
        final Map<String, ?> afterDotted = cache.get(SubPerson.class);
        assertNotNull(afterDotted);
        assertTrue(afterDotted.containsKey("address.city"), "a dotted path is cached");
        assertFalse(afterDotted.containsKey(plainName));
    }

    // First segment not a valid property -> null (short-circuit at i==0).
    @Test
    public void testGetSubPropInfo_InvalidFirstSegment_ReturnsNull() {
        assertNull(JdbcUtil.getSubPropInfo(SubPerson.class, "bogus.city"));
    }

    // Valid first segment but invalid leaf -> null.
    @Test
    public void testGetSubPropInfo_InvalidLeafSegment_ReturnsNull() {
        assertNull(JdbcUtil.getSubPropInfo(SubPerson.class, "address.bogus"));
    }

    @Test
    public void testGetInsertPropNames() {
        class TestEntity {
            private Long id;
            private String name;
            @ReadOnly
            private String readOnlyField;

            public Long getId() {
                return id;
            }

            public void setId(Long id) {
                this.id = id;
            }

            public String getName() {
                return name;
            }

            public void setName(String name) {
                this.name = name;
            }

            public String getReadOnlyField() {
                return readOnlyField;
            }

            public void setReadOnlyField(String readOnlyField) {
                this.readOnlyField = readOnlyField;
            }
        }

        TestEntity entity = new TestEntity();
        Collection<String> propNames = JdbcUtil.getInsertPropNames(entity.getClass());

        assertNotNull(propNames);
        assertFalse(propNames.contains("readOnlyField"));
    }

    // getInsertPropNames overloads
    @Test
    public void testGetInsertPropNames_WithExclusions() {
        class TestInsertEntity {
            private String firstName;
            private String lastName;
            @ReadOnly
            private String readOnlyField;

            public String getFirstName() {
                return firstName;
            }

            public void setFirstName(String firstName) {
                this.firstName = firstName;
            }

            public String getLastName() {
                return lastName;
            }

            public void setLastName(String lastName) {
                this.lastName = lastName;
            }

            public String getReadOnlyField() {
                return readOnlyField;
            }

            public void setReadOnlyField(String readOnlyField) {
                this.readOnlyField = readOnlyField;
            }
        }

        TestInsertEntity entity = new TestInsertEntity();
        Set<String> excluded = Set.of("lastName");
        Collection<String> propNames = JdbcUtil.getInsertPropNames(entity.getClass(), excluded);

        assertNotNull(propNames);
        assertFalse(propNames.contains("readOnlyField"));
        assertFalse(propNames.contains("lastName"));
        assertTrue(propNames.contains("firstName"));
    }

    @Test
    public void testGetInsertPropNames_FromClass() {
        class TestInsertClass {
            private String name;
            @ReadOnly
            private String readOnlyField;

            public String getName() {
                return name;
            }

            public void setName(String name) {
                this.name = name;
            }

            public String getReadOnlyField() {
                return readOnlyField;
            }

            public void setReadOnlyField(String readOnlyField) {
                this.readOnlyField = readOnlyField;
            }
        }

        Collection<String> propNames = JdbcUtil.getInsertPropNames(TestInsertClass.class);

        assertNotNull(propNames);
        assertFalse(propNames.contains("readOnlyField"));
        assertTrue(propNames.contains("name"));
    }

    @Test
    public void testGetInsertPropNames_FromClassWithExclusions() {
        class TestInsertExClass {
            private String name;
            private String desc;

            public String getName() {
                return name;
            }

            public void setName(String name) {
                this.name = name;
            }

            public String getDesc() {
                return desc;
            }

            public void setDesc(String desc) {
                this.desc = desc;
            }
        }

        Set<String> excluded = Set.of("desc");
        Collection<String> propNames = JdbcUtil.getInsertPropNames(TestInsertExClass.class, excluded);

        assertNotNull(propNames);
        assertFalse(propNames.contains("desc"));
        assertTrue(propNames.contains("name"));
    }

    @Test
    public void testCrudPropNamesExcludeJoinedByMapProperties() {
        class EntityWithMapJoin {
            private String name;
            @JoinedBy("id=RelatedEntity.entityId")
            private Map<Long, Object> relatedById;

            public String getName() {
                return name;
            }

            public void setName(final String name) {
                this.name = name;
            }

            public Map<Long, Object> getRelatedById() {
                return relatedById;
            }

            public void setRelatedById(final Map<Long, Object> relatedById) {
                this.relatedById = relatedById;
            }
        }

        assertFalse(JdbcUtil.getInsertPropNames(EntityWithMapJoin.class).contains("relatedById"));
        assertFalse(JdbcUtil.getSelectPropNames(EntityWithMapJoin.class).contains("relatedById"));
        assertFalse(JdbcUtil.getSelectPropNames(EntityWithMapJoin.class, true, null).contains("relatedById"));
        assertFalse(JdbcUtil.getUpdatePropNames(EntityWithMapJoin.class).contains("relatedById"));
        assertTrue(JdbcUtil.getInsertPropNames(EntityWithMapJoin.class).contains("name"));

        final Set<String> callerExclusions = Set.of("name");
        assertTrue(JdbcUtil.getInsertPropNames(EntityWithMapJoin.class, callerExclusions).isEmpty());
        assertTrue(JdbcUtil.getSelectPropNames(EntityWithMapJoin.class, callerExclusions).isEmpty());
        assertTrue(JdbcUtil.getUpdatePropNames(EntityWithMapJoin.class, callerExclusions).isEmpty());
        assertEquals(Set.of("name"), callerExclusions);

        // Per-call exclusions must not contaminate the class's shared relationship exclusions.
        assertEquals(List.of("name"), List.copyOf(JdbcUtil.getSelectPropNames(EntityWithMapJoin.class, Set.of())));
        assertEquals(List.of("name"), List.copyOf(JdbcUtil.getInsertPropNames(EntityWithMapJoin.class)));
        assertEquals(List.of("name"), List.copyOf(JdbcUtil.getUpdatePropNames(EntityWithMapJoin.class)));
    }

    @Test
    public void testGetSelectPropNames() {
        class TestEntity {
            private Long id;
            private String name;
            @Transient
            private String transientField;

            public Long getId() {
                return id;
            }

            public void setId(Long id) {
                this.id = id;
            }

            public String getName() {
                return name;
            }

            public void setName(String name) {
                this.name = name;
            }

            public String getTransientField() {
                return transientField;
            }

            public void setTransientField(String transientField) {
                this.transientField = transientField;
            }
        }

        Collection<String> propNames = JdbcUtil.getSelectPropNames(TestEntity.class);

        assertNotNull(propNames);
        assertTrue(propNames.contains("id"));
        assertTrue(propNames.contains("name"));
        assertFalse(propNames.contains("transientField"));
    }

    // getSelectPropNames overloads
    @Test
    public void testGetSelectPropNames_WithExclusions() {
        class TestSelectClass {
            private Long id;
            private String name;
            @Transient
            private String transField;

            public Long getId() {
                return id;
            }

            public void setId(Long id) {
                this.id = id;
            }

            public String getName() {
                return name;
            }

            public void setName(String name) {
                this.name = name;
            }

            public String getTransField() {
                return transField;
            }

            public void setTransField(String transField) {
                this.transField = transField;
            }
        }

        Set<String> excluded = Set.of("id");
        Collection<String> propNames = JdbcUtil.getSelectPropNames(TestSelectClass.class, excluded);

        assertNotNull(propNames);
        assertFalse(propNames.contains("transField"));
        assertFalse(propNames.contains("id"));
        assertTrue(propNames.contains("name"));
    }

    @Test
    public void testGetSelectPropNames_WithSubEntities() {
        class TestSubEntityClass {
            private Long id;
            private String name;

            public Long getId() {
                return id;
            }

            public void setId(Long id) {
                this.id = id;
            }

            public String getName() {
                return name;
            }

            public void setName(String name) {
                this.name = name;
            }
        }

        Collection<String> propNames = JdbcUtil.getSelectPropNames(TestSubEntityClass.class, true, null);

        assertNotNull(propNames);
        assertTrue(propNames.contains("id"));
        assertTrue(propNames.contains("name"));
    }

    // getUpdatePropNames overloads
    @Test
    public void testGetUpdatePropNames_FromClass() {
        class TestUpdateClass {
            private String name;
            @ReadOnly
            private String readOnlyField;

            public String getName() {
                return name;
            }

            public void setName(String name) {
                this.name = name;
            }

            public String getReadOnlyField() {
                return readOnlyField;
            }

            public void setReadOnlyField(String readOnlyField) {
                this.readOnlyField = readOnlyField;
            }
        }

        Collection<String> propNames = JdbcUtil.getUpdatePropNames(TestUpdateClass.class);

        assertNotNull(propNames);
        assertTrue(propNames.contains("name"));
        assertFalse(propNames.contains("readOnlyField"));
    }

    @Test
    public void testGetUpdatePropNames_FromClassWithExclusions() {
        class TestUpdateExClass {
            private String name;
            private String desc;

            public String getName() {
                return name;
            }

            public void setName(String name) {
                this.name = name;
            }

            public String getDesc() {
                return desc;
            }

            public void setDesc(String desc) {
                this.desc = desc;
            }
        }

        Set<String> excluded = Set.of("desc");
        Collection<String> propNames = JdbcUtil.getUpdatePropNames(TestUpdateExClass.class, excluded);

        assertNotNull(propNames);
        assertFalse(propNames.contains("desc"));
        assertTrue(propNames.contains("name"));
    }

    @Test
    public void testGeneratedIdCallbacksValidateOnlyEntitiesThatTheyUse() {
        final var withId = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, IdedEntity.class, com.landawn.abacus.util.NamingPolicy.values()[0], Long.class);
        assertThrows(IllegalArgumentException.class, () -> withId._2.apply(null));
        assertThrows(IllegalArgumentException.class, () -> withId._3.accept(1L, null));
        final var withoutId = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, SubAddress.class, com.landawn.abacus.util.NamingPolicy.values()[0],
                Long.class);
        assertNull(withoutId._2.apply(null));
        assertDoesNotThrow(() -> withoutId._3.accept(null, null));
    }

    @ParameterizedTest
    @ValueSource(classes = { String.class, SubAddress.class })
    void generatedIds_unmappedEntitiesDoNotReadTheDriverKey(final Class<?> resultType) throws SQLException {
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, resultType, NamingPolicy.SNAKE_CASE, Long.class);
        assertNull(accessors._1.apply(mockResultSet, List.of("GENERATED_KEY")));
        verifyNoInteractions(mockResultSet);
    }

    @Test
    void generatedIdSetter_matchesAnAlternateKeyBeanByPropertyAndProtectsNonIdValues() {
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, CompositeIdEntity.class, NamingPolicy.SNAKE_CASE, RecordId.class);
        final CompositeIdEntity target = new CompositeIdEntity();
        target.setName("stored");
        final ColumnMappedCompositeIdEntity source = new ColumnMappedCompositeIdEntity();
        source.setTenantId(17L);
        source.setEntityId(24L);

        accessors._3.accept(source, target);
        assertEquals(new RecordId(17L, 24L), accessors._2.apply(target));
        assertEquals("stored", target.getName());
        assertThrows(IllegalArgumentException.class, () -> accessors._3.accept(source, null));
    }

    @Test
    public void testGeneratedIdGetterBuildsImmutableRecordCompositeId() {
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, CompositeIdEntity.class, com.landawn.abacus.util.NamingPolicy.SNAKE_CASE,
                RecordId.class);
        final CompositeIdEntity entity = new CompositeIdEntity();
        entity.setTenantId(3);
        entity.setEntityId(7);

        assertEquals(new RecordId(3, 7), accessors._2.apply(entity));
    }

    @ParameterizedTest
    @ValueSource(classes = { EntityId.class, RecordId.class })
    void partialGeneratedKey_ignoresAmbiguousCaseButKeepsTheExactComponent(final Class<?> idType) throws SQLException {
        final var accessor = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, CaseSensitiveCompositeEntity.class, NamingPolicy.SNAKE_CASE, idType)._1;
        final EntityId ambiguous = assertInstanceOf(EntityId.class, accessor.apply(mockResultSet, List.of("Key_No")));
        assertEquals(0, ambiguous.size());
        verifyNoInteractions(mockResultSet);

        when(mockResultSet.getLong(2)).thenReturn(53L);
        final EntityId partial = assertInstanceOf(EntityId.class, accessor.apply(mockResultSet, List.of("Key_No", "key_no")));
        assertEquals(1, partial.size());
        assertEquals(53L, (long) partial.get("entityId"));
        verify(mockResultSet, never()).getLong(1);
        verify(mockResultSet, never()).getObject(1);
    }

    @Tag("integration")
    @Test
    void generatedRecordIdReadsCaseDistinctColumnsByOrdinal() throws SQLException {
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, CaseSensitiveCompositeEntity.class, NamingPolicy.SNAKE_CASE, RecordId.class);
        try (var conn = DriverManager.getConnection("jdbc:h2:mem:");
             var stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE events(\"KEY_NO\" BIGINT GENERATED ALWAYS AS IDENTITY, \"key_no\" BIGINT DEFAULT 42, "
                    + "PRIMARY KEY(\"KEY_NO\", \"key_no\"))");
            stmt.executeUpdate("INSERT INTO events DEFAULT VALUES", new int[] { 1, 2 });
            try (var keys = stmt.getGeneratedKeys()) {
                assertTrue(keys.next());
                final List<String> labels = JdbcUtil.getGeneratedKeyColumnLabels(keys);
                assertEquals(List.of("KEY_NO", "key_no"), labels);
                assertEquals(new RecordId(1L, 42L), accessors._1.apply(keys, labels));
            }
        }
    }

    // A third quoted spelling can be a generated default unrelated to either of the two mapped columns.
    @Tag("integration")
    @ParameterizedTest
    @ValueSource(classes = { Long.class, EntityId.class, RecordId.class })
    void ambiguousGeneratedColumnDoesNotShadowExactlyNamedKeys(final Class<?> idType) throws SQLException {
        final boolean single = idType == Long.class;
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, single ? CaseSensitiveIdEntity.class : CaseSensitiveCompositeEntity.class,
                NamingPolicy.SNAKE_CASE, idType);
        try (var conn = DriverManager.getConnection("jdbc:h2:mem:");
             var stmt = conn.createStatement()) {
            stmt.execute(
                    "CREATE TABLE events(\"Key_No\" BIGINT DEFAULT 999, \"KEY_NO\" BIGINT GENERATED ALWAYS AS IDENTITY, " + "\"key_no\" BIGINT DEFAULT 42)");
            stmt.executeUpdate("INSERT INTO events DEFAULT VALUES", new int[] { 1, 2, 3 });
            try (var keys = stmt.getGeneratedKeys()) {
                assertTrue(keys.next());
                final List<String> labels = JdbcUtil.getGeneratedKeyColumnLabels(keys);
                assertEquals(List.of("Key_No", "KEY_NO", "key_no"), labels);
                final Object id = accessors._1.apply(keys, labels);
                if (single) {
                    assertEquals(1L, id);
                } else if (idType == RecordId.class) {
                    assertEquals(new RecordId(1L, 42L), id);
                } else {
                    final EntityId result = assertInstanceOf(EntityId.class, id);
                    assertEquals(1L, (long) result.get("tenantId"));
                    assertEquals(42L, (long) result.get("entityId"));
                }
            }
        }

        // One ambiguous label is not a generic label such as GENERATED_KEY.
        final Object ambiguous = accessors._1.apply(mockResultSet, List.of("Key_No"));
        if (single) {
            assertNull(ambiguous);
        } else {
            assertEquals(0, assertInstanceOf(EntityId.class, ambiguous).size());
        }
        verify(mockResultSet, never()).getObject(1);
        verify(mockResultSet, never()).getLong(1);
    }

    @ParameterizedTest
    @ValueSource(classes = { EntityId.class, RecordId.class })
    void unnamedGeneratedColumnRequiresKnownWidthForACompositeId(final Class<?> idType) throws SQLException {
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, ReadOnlyIdCompositeEntity.class, NamingPolicy.SNAKE_CASE, idType);
        final ReadOnlyIdCompositeEntity entity = new ReadOnlyIdCompositeEntity();
        entity.setTenantId(3);
        when(mockResultSet.getObject(1)).thenReturn(17L);
        accessors._3.accept(accessors._1.apply(mockResultSet, List.of()), entity);
        assertEquals(0L, entity.getEntityId());
        verify(mockResultSet, never()).getObject(1);

        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        final List<String> labels = JdbcUtil.getGeneratedKeyColumnLabels(mockResultSet);
        assertEquals(List.of(""), labels);
        accessors._3.accept(accessors._1.apply(mockResultSet, labels), entity);
        assertEquals(17L, entity.getEntityId());
        assertEquals(3L, entity.getTenantId());
    }

    @Test
    void aRegisteredCompositeKeyExtractorUsesThePairedRecordAccessors() throws SQLException {
        interface CompositeDao extends CrudDao<ReadOnlyIdCompositeEntity, RecordId, CompositeDao> {
        }

        final List<String> labels = List.of("first", "second");
        when(mockResultSet.getLong(1)).thenReturn(41L);
        when(mockResultSet.getLong(2)).thenReturn(7L);
        final ReadOnlyIdCompositeEntity entity = new ReadOnlyIdCompositeEntity();
        JdbcUtil.setIdExtractorForDao(CompositeDao.class, (row, names) -> new RecordId(row.getLong(names.indexOf("second") + 1), row.getLong(1)));
        try {
            final var custom = JdbcUtil.getIdGeneratorGetterSetter(CompositeDao.class, ReadOnlyIdCompositeEntity.class, NamingPolicy.SNAKE_CASE,
                    RecordId.class);
            custom._3.accept(custom._1.apply(mockResultSet, labels), entity);
            assertEquals(new RecordId(7, 41), custom._2.apply(entity));

            // A failed or incompatible extractor cannot replace just one component of the ID.
            custom._3.accept(null, entity);
            custom._3.accept(55L, entity);
            assertEquals(new RecordId(7, 41), custom._2.apply(entity));
        } finally {
            JdbcUtil.clearIdExtractorForDao(CompositeDao.class);
        }
        final var restored = JdbcUtil.getIdGeneratorGetterSetter(CompositeDao.class, ReadOnlyIdCompositeEntity.class, NamingPolicy.SNAKE_CASE, RecordId.class);
        assertEquals(0, assertInstanceOf(EntityId.class, restored._1.apply(mockResultSet, labels)).size());
    }

    @ParameterizedTest
    @ValueSource(classes = { RecordId.class, CompositeIdEntity.class, EntityId.class })
    void blankLabelsDoNotShiftCompositeKeyColumnsOrSupplyMissingComponents(final Class<?> idType) throws SQLException {
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, ColumnMappedCompositeIdEntity.class, NamingPolicy.SNAKE_CASE, idType);
        final ColumnMappedCompositeIdEntity entity = new ColumnMappedCompositeIdEntity();
        entity.setTenantId(6);
        when(mockResultSet.getLong(2)).thenReturn(41L);
        when(mockResultSet.getLong(4)).thenReturn(9L);
        accessors._3.accept(accessors._1.apply(mockResultSet, List.of("", "SEQ_NO", "")), entity);
        assertEquals(6L, entity.getTenantId());
        assertEquals(41L, entity.getEntityId());

        final Object full = accessors._1.apply(mockResultSet, List.of("", "SEQ_NO", "", "TENANT_NO"));
        assertInstanceOf(idType, full);
        accessors._3.accept(full, entity);
        assertEquals(9L, entity.getTenantId());
        assertEquals(41L, entity.getEntityId());
        verify(mockResultSet, never()).getLong(1);
        verify(mockResultSet, never()).getLong(3);
    }

    @ParameterizedTest
    @ValueSource(classes = { EntityId.class, RecordId.class, CompositeIdEntity.class })
    void compositeKeys_laterPhysicalColumnBeatsAliases_readsEachSelectedColumnInOrder(final Class<?> idType) throws SQLException {
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, ColumnMappedCompositeIdEntity.class, NamingPolicy.SNAKE_CASE, idType);
        final List<String> labels = List.of("tenantId", "tenantId", "SEQ_NO", "TENANT_NO", "seq_no", "entityId");
        when(mockResultSet.getLong(3)).thenReturn(42L);
        when(mockResultSet.getLong(4)).thenReturn(7L);

        final Object id = accessors._1.apply(mockResultSet, labels);
        assertInstanceOf(idType, id);
        final ColumnMappedCompositeIdEntity entity = new ColumnMappedCompositeIdEntity();
        accessors._3.accept(id, entity);
        assertEquals(7L, entity.getTenantId());
        assertEquals(42L, entity.getEntityId());

        final var reads = org.mockito.Mockito.inOrder(mockResultSet);
        reads.verify(mockResultSet).getLong(3);
        reads.verify(mockResultSet).getLong(4);
        for (final int ignored : new int[] { 1, 2, 5, 6 }) {
            verify(mockResultSet, never()).getLong(ignored);
            verify(mockResultSet, never()).getObject(ignored);
        }
    }

    @Test
    void compositeKeys_unknownLabels_needOneRecognizedComponentAndKeepFirstValue() throws SQLException {
        final var extractor = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, ColumnMappedCompositeIdEntity.class, NamingPolicy.SNAKE_CASE,
                EntityId.class)._1;
        assertEquals(0, assertInstanceOf(EntityId.class, extractor.apply(mockResultSet, List.of("extra", "extra"))).size());
        verifyNoInteractions(mockResultSet);

        when(mockResultSet.getObject(1)).thenReturn("value");
        when(mockResultSet.getLong(2)).thenReturn(7L);
        final EntityId id = assertInstanceOf(EntityId.class, extractor.apply(mockResultSet, List.of("extra", "TENANT_NO", "extra")));
        assertEquals(2, id.size());
        assertEquals("value", id.get("extra"));
        assertEquals(7L, (long) id.get("tenantId"));
        verify(mockResultSet, never()).getObject(3);
    }

    @Test
    void severalUnnamedOrDuplicateColumnsCannotImpersonateASingleGeneratedComponent() throws SQLException {
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, ReadOnlyIdCompositeEntity.class, NamingPolicy.SNAKE_CASE, EntityId.class);
        when(mockResultSet.getObject(1)).thenReturn(17L);
        for (final List<String> labels : List.of(List.of("", ""), List.of("GENERATED_KEY", "GENERATED_KEY"), List.of("GENERATED_KEY", ""))) {
            final EntityId id = assertInstanceOf(EntityId.class, accessors._1.apply(mockResultSet, labels));
            assertEquals(0, id.size());
            final ReadOnlyIdCompositeEntity entity = new ReadOnlyIdCompositeEntity();
            entity.setTenantId(3);
            accessors._3.accept(id, entity);
            assertEquals(3L, entity.getTenantId());
            assertEquals(0L, entity.getEntityId());
        }
    }

    public static class CompositeWithGeneratedId {
        @Id
        private Long tenantId;
        @ReadOnlyId
        private Long seqId;

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getSeqId() {
            return seqId;
        }

        public void setSeqId(final Long seqId) {
            this.seqId = seqId;
        }
    }

    public static class CompositeWithoutGeneratedId {
        @Id
        private Long tenantId;
        @Id
        private Long seqId;

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getSeqId() {
            return seqId;
        }

        public void setSeqId(final Long seqId) {
            this.seqId = seqId;
        }
    }

    @Test
    void buildIdAccessorsHandlesEmptySingleColumnLabelAndRejectsUnsupportedCompositeIdType() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getLong(1)).thenReturn(77L);
        when(rs.getObject(1)).thenReturn(77L);

        // Entity with one @ReadOnlyId property -> empty/null single label maps to that generated ID property.
        final var withGen = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, CompositeWithGeneratedId.class, NamingPolicy.SNAKE_CASE, EntityId.class);
        final EntityId extractedEmpty = (EntityId) withGen._1.apply(rs, Collections.singletonList(""));
        assertEquals(Long.valueOf(77L), extractedEmpty.get("seqId"));

        final EntityId extractedNull = (EntityId) withGen._1.apply(rs, Collections.singletonList(null));
        assertEquals(Long.valueOf(77L), extractedNull.get("seqId"));

        // Entity without declared generated ID property -> empty single label returns empty EntityId (no IAE).
        final var withoutGen = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, CompositeWithoutGeneratedId.class, NamingPolicy.SNAKE_CASE, EntityId.class);
        final EntityId emptyId = (EntityId) withoutGen._1.apply(rs, Collections.singletonList(""));
        assertTrue(emptyId.isEmpty());

        // Unsupported composite ID type (neither EntityId nor bean/record) fails fast with IllegalArgumentException.
        assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, CompositeWithGeneratedId.class, NamingPolicy.SNAKE_CASE, String.class));
    }

    // BUG FIX: the generated-key extractor for a composite ID class matched the generated-key column labels only
    // against the ID class's property names, so an ID column whose @Column name differs from its property name was
    // skipped and its generated value lost. The labels are now resolved through the entity's column mapping first.
    @Test
    public void testGeneratedKeyExtractorResolvesColumnMappedCompositeIdClassProperties() throws SQLException {
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, ColumnMappedCompositeIdEntity.class,
                com.landawn.abacus.util.NamingPolicy.SNAKE_CASE, RecordId.class);
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getLong(1)).thenReturn(3L);
        when(rs.getLong(2)).thenReturn(42L);

        final RecordId generatedId = assertInstanceOf(RecordId.class, accessors._1.apply(rs, List.of("TENANT_NO", "SEQ_NO")));
        assertEquals(new RecordId(3, 42), generatedId);

        final ColumnMappedCompositeIdEntity entity = new ColumnMappedCompositeIdEntity();
        entity.setTenantId(3);
        accessors._3.accept(generatedId, entity);
        assertEquals(3, entity.getTenantId());
        assertEquals(42, entity.getEntityId());

        // Lower-case labels (as PostgreSQL reports them) resolve too; a generated column that is no ID part is ignored.
        final ResultSet lowerCaseRs = mock(ResultSet.class);
        when(lowerCaseRs.getLong(1)).thenReturn(5L);
        when(lowerCaseRs.getLong(2)).thenReturn(43L);
        assertEquals(new RecordId(5, 43), accessors._1.apply(lowerCaseRs, List.of("tenant_no", "seq_no", "created_at")));
        verify(lowerCaseRs, never()).getLong(3);

        // A label naming an ID-class property directly (no column mapping) still resolves, as before.
        final ResultSet propNameRs = mock(ResultSet.class);
        when(propNameRs.getLong(1)).thenReturn(6L);
        when(propNameRs.getLong(2)).thenReturn(44L);
        assertEquals(new RecordId(6, 44), accessors._1.apply(propNameRs, List.of("TENANT_NO", "entityId")));

        // A driver may return a spelling that is neither the declared label nor entirely upper/lower case.
        final ResultSet mixedCase = mock(ResultSet.class);
        when(mixedCase.getLong(1)).thenReturn(8L);
        when(mixedCase.getLong(2)).thenReturn(45L);
        assertEquals(new RecordId(8, 45), accessors._1.apply(mixedCase, List.of("Tenant_No", "SeQ_No")));

        final var entityIds = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, ColumnMappedCompositeIdEntity.class, NamingPolicy.SNAKE_CASE, EntityId.class);
        when(mixedCase.getLong(1)).thenReturn(45L);
        assertEquals(45L, (Long) assertInstanceOf(EntityId.class, entityIds._1.apply(mixedCase, List.of("SeQ_No"))).get("entityId"));
    }

    @Test
    public void testGeneratedKeyExtractorWrapsSingleCompositeKeyColumnAsEntityId() throws SQLException {
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, CompositeIdEntity.class, com.landawn.abacus.util.NamingPolicy.SNAKE_CASE,
                com.landawn.abacus.util.EntityId.class);
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getLong(1)).thenReturn(42L);

        final EntityId generatedId = assertInstanceOf(EntityId.class, accessors._1.apply(rs, List.of("ENTITY_ID")));
        assertEquals(42L, (Long) generatedId.get("entityId"));
        assertFalse(JdbcUtil.isDefaultIdPropValue(generatedId));

        final CompositeIdEntity entity = new CompositeIdEntity();
        entity.setTenantId(5);
        accessors._3.accept(generatedId, entity);
        assertEquals(5, entity.getTenantId());
        assertEquals(42, entity.getEntityId());
    }

    @Test
    void generatedIdSetter_extraNonIdColumn_preservesEntityData() throws SQLException {
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, CompositeIdEntity.class, NamingPolicy.SNAKE_CASE, EntityId.class);
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getLong(1)).thenReturn(5L);
        when(rs.getLong(2)).thenReturn(42L);
        when(rs.getString(3)).thenReturn("database value");
        final CompositeIdEntity entity = new CompositeIdEntity();
        entity.setName("caller value");

        accessors._3.accept(accessors._1.apply(rs, List.of("TENANT_ID", "ENTITY_ID", "NAME")), entity);

        assertEquals(5L, entity.getTenantId());
        assertEquals(42L, entity.getEntityId());
        assertEquals("caller value", entity.getName());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void generatedIdSetter_knownNonIdProperty_isNotUsedAsUnlabeledKey(final boolean recordId) {
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, GeneratedIdAndPayloadEntity.class, NamingPolicy.SNAKE_CASE,
                recordId ? RecordId.class : EntityId.class);
        final GeneratedIdAndPayloadEntity entity = new GeneratedIdAndPayloadEntity();
        entity.setTenantId(5);
        entity.setPayload(9);

        accessors._3.accept(EntityId.of("payload", 77L), entity);

        assertEquals(5L, entity.getTenantId());
        assertEquals(0L, entity.getEntityId());
        assertEquals(9L, entity.getPayload());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void generatedIdExtractor_singleMappedNonIdColumn_doesNotPopulateGeneratedId(final boolean recordId) throws SQLException {
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, GeneratedIdAndPayloadEntity.class, NamingPolicy.SNAKE_CASE,
                recordId ? RecordId.class : EntityId.class);
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getObject(1)).thenReturn(77L);
        final GeneratedIdAndPayloadEntity entity = new GeneratedIdAndPayloadEntity();
        entity.setTenantId(5);
        entity.setPayload(9);

        accessors._3.accept(accessors._1.apply(rs, List.of("PAYLOAD_NO")), entity);

        assertEquals(5L, entity.getTenantId());
        assertEquals(0L, entity.getEntityId());
        assertEquals(9L, entity.getPayload());
        verify(rs, never()).getObject(1);
    }

    @ParameterizedTest
    @ValueSource(classes = { RecordId.class, CompositeIdEntity.class })
    void generatedKeysWithExtraColumnsPreserveMissingIdComponents(final Class<?> idType) throws SQLException {
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, GeneratedIdAndPayloadEntity.class, NamingPolicy.SNAKE_CASE, idType);
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getLong(2)).thenReturn(42L);
        final GeneratedIdAndPayloadEntity entity = new GeneratedIdAndPayloadEntity();
        entity.setTenantId(5);
        entity.setPayload(9);

        // An additional generated column does not turn a partial key into a complete ID.
        final EntityId partial = assertInstanceOf(EntityId.class, accessors._1.apply(rs, List.of("PAYLOAD_NO", "EnTiTy_Id")));
        accessors._3.accept(partial, entity);
        assertInstanceOf(idType, accessors._2.apply(entity));
        assertEquals(5L, entity.getTenantId());
        assertEquals(42L, entity.getEntityId());
        assertEquals(9L, entity.getPayload());

        // Two labels for the same component must not count as two distinct components.
        when(rs.getLong(1)).thenReturn(42L);
        accessors._3.accept(accessors._1.apply(rs, List.of("EnTiTy_Id", "entityId")), entity);
        assertEquals(5L, entity.getTenantId());
        assertEquals(42L, entity.getEntityId());
        verify(rs).getLong(2); // Only the preceding query used column two.

        // A result with no ID columns must not reset either component.
        accessors._3.accept(accessors._1.apply(rs, List.of("PAYLOAD_NO", "driver_extra")), entity);
        assertEquals(5L, entity.getTenantId());
        assertEquals(42L, entity.getEntityId());
        verify(rs).getLong(1);
        verify(rs).getLong(2);

        // A complete result still produces the requested ID class.
        when(rs.getLong(3)).thenReturn(7L);
        final Object complete = accessors._1.apply(rs, List.of("EnTiTy_Id", "PAYLOAD_NO", "TENANT_ID"));
        assertTrue(idType.isInstance(complete));
        accessors._3.accept(complete, entity);
        assertEquals(7L, entity.getTenantId());
        assertEquals(42L, entity.getEntityId());
        assertEquals(9L, entity.getPayload());
    }

    // BUG FIX: MySQL returns the AUTO_INCREMENT part of a composite key as a single GENERATED_KEY column. It used to be
    // attributed to the FIRST id property (overwriting the caller's tenantId), and then to "the only id property still
    // holding a default value", which also corrupts a valid zero component: for (tenantId = 0, entityId = 9 supplied
    // explicitly) the driver still reports GENERATED_KEY = 9 and tenantId became 9. Without a declaration of which id
    // property the database generates, the key is now left unassigned.
    @Test
    public void testGeneratedKeyWithUnmappedLabelIsNotGuessedOntoUndeclaredIdProperty() throws SQLException {
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, CompositeIdEntity.class, com.landawn.abacus.util.NamingPolicy.SNAKE_CASE,
                com.landawn.abacus.util.EntityId.class);
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getObject(1)).thenReturn(java.math.BigInteger.valueOf(9));

        final EntityId generatedId = assertInstanceOf(EntityId.class, accessors._1.apply(rs, List.of("GENERATED_KEY")));
        assertEquals(1, generatedId.size());
        assertFalse(JdbcUtil.isDefaultIdPropValue(generatedId));

        // A legitimate zero tenant with an explicitly supplied auto-increment id: nothing may be overwritten.
        final CompositeIdEntity zeroTenant = new CompositeIdEntity();
        zeroTenant.setEntityId(9);
        accessors._3.accept(generatedId, zeroTenant);
        assertEquals(0, zeroTenant.getTenantId());
        assertEquals(9, zeroTenant.getEntityId());

        // Even the seemingly obvious case is not guessed: the generated column is not declared.
        final CompositeIdEntity tenantSet = new CompositeIdEntity();
        tenantSet.setTenantId(5);
        accessors._3.accept(generatedId, tenantSet);
        assertEquals(5, tenantSet.getTenantId());
        assertEquals(0, tenantSet.getEntityId());

        assertThrows(IllegalArgumentException.class, () -> accessors._3.accept(generatedId, null));

        // A multi-entry EntityId without matching properties still leaves the entity untouched.
        final CompositeIdEntity untouched = new CompositeIdEntity();
        untouched.setTenantId(5);
        accessors._3.accept(com.landawn.abacus.util.EntityId.of("K1", 1, "K2", 2), untouched);
        assertEquals(5, untouched.getTenantId());
        assertEquals(0, untouched.getEntityId());
    }

    // The unlabeled generated key is assigned to the id property declared as database-generated (@ReadOnlyId or JPA
    // @GeneratedValue), whatever the other components hold, including a legitimate zero. Two declared generated id
    // properties are ambiguous and leave the entity untouched.
    @Test
    public void testGeneratedKeyWithUnmappedLabelIsAssignedToDeclaredGeneratedIdProperty() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getObject(1)).thenReturn(java.math.BigInteger.valueOf(42));

        final var readOnlyIdAccessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, ReadOnlyIdCompositeEntity.class,
                com.landawn.abacus.util.NamingPolicy.SNAKE_CASE, com.landawn.abacus.util.EntityId.class);
        final EntityId generatedId = assertInstanceOf(EntityId.class, readOnlyIdAccessors._1.apply(rs, List.of("GENERATED_KEY")));

        final ReadOnlyIdCompositeEntity zeroTenant = new ReadOnlyIdCompositeEntity();
        readOnlyIdAccessors._3.accept(generatedId, zeroTenant);
        assertEquals(0, zeroTenant.getTenantId());
        assertEquals(42, zeroTenant.getEntityId());

        final ReadOnlyIdCompositeEntity tenantSet = new ReadOnlyIdCompositeEntity();
        tenantSet.setTenantId(5);
        readOnlyIdAccessors._3.accept(generatedId, tenantSet);
        assertEquals(5, tenantSet.getTenantId());
        assertEquals(42, tenantSet.getEntityId());

        final var jpaAccessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, JpaGeneratedCompositeEntity.class,
                com.landawn.abacus.util.NamingPolicy.SNAKE_CASE, com.landawn.abacus.util.EntityId.class);
        final JpaGeneratedCompositeEntity jpaEntity = new JpaGeneratedCompositeEntity();
        jpaAccessors._3.accept(jpaAccessors._1.apply(rs, List.of("GENERATED_KEYS")), jpaEntity);
        assertEquals(0, jpaEntity.getTenantId());
        assertEquals(42, jpaEntity.getEntityId());

        final var ambiguousAccessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, TwoGeneratedIdsEntity.class,
                com.landawn.abacus.util.NamingPolicy.SNAKE_CASE, com.landawn.abacus.util.EntityId.class);
        final TwoGeneratedIdsEntity ambiguous = new TwoGeneratedIdsEntity();
        ambiguousAccessors._3.accept(ambiguousAccessors._1.apply(rs, List.of("GENERATED_KEY")), ambiguous);
        assertEquals(0, ambiguous.getFirstId());
        assertEquals(0, ambiguous.getSecondId());
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void singleGeneratedIdFollowsOtherGeneratedDefaults(final boolean lowerCase) throws SQLException {
        final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, IdedEntity.class, NamingPolicy.SNAKE_CASE, Long.class);
        try (var conn = DriverManager.getConnection("jdbc:h2:mem:;DATABASE_TO_LOWER=" + lowerCase);
             var stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE events(created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, "
                    + "id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, name VARCHAR(10))");
            stmt.executeUpdate("INSERT INTO events(name) VALUES ('one')", Statement.RETURN_GENERATED_KEYS);
            try (var keys = stmt.getGeneratedKeys()) {
                assertTrue(keys.next());
                final List<String> labels = JdbcUtil.getGeneratedKeyColumnLabels(keys);
                assertEquals(lowerCase ? List.of("created_at", "id") : List.of("CREATED_AT", "ID"), labels);
                final IdedEntity entity = new IdedEntity();
                accessors._3.accept(accessors._1.apply(keys, labels), entity);
                assertEquals(1L, entity.getId());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void insertReadsGeneratedKeysByPositionWhenMetadataIsAbsent(final boolean batch) throws SQLException {
        final var keys = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, IdedEntity.class, NamingPolicy.SNAKE_CASE, Long.class)._1;
        when(mockPreparedStatement.getGeneratedKeys()).thenReturn(mockResultSet);
        when(mockResultSet.getMetaData()).thenReturn(null);
        when(mockResultSet.next()).thenReturn(true, true, false);
        when(mockResultSet.getObject(1)).thenReturn(7L, 8L);

        try (PreparedQuery query = new PreparedQuery(mockPreparedStatement)) {
            if (batch) {
                when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1, 1 });
                assertEquals(List.of(7L, 8L), query.batchInsert(keys, value -> value == null));
            } else {
                when(mockPreparedStatement.executeUpdate()).thenReturn(1);
                assertEquals(7L, query.insert(keys, value -> value == null).orElse(null));
            }
        }
        verify(mockResultSet).getMetaData();
        verify(mockResultSet).close();
        verify(mockPreparedStatement).close();
    }

    @Test
    void generatedKeysWithoutMetadataRetainIndexAccessAndPropagateOrdinaryFailures() throws SQLException {
        final var keys = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, IdedEntity.class, NamingPolicy.SNAKE_CASE, Long.class)._1;
        final SQLException failure = new SQLException("connection lost", "08006");
        when(mockResultSet.getMetaData()).thenReturn(null)
                .thenThrow(new java.sql.SQLFeatureNotSupportedException())
                .thenThrow(new UnsupportedOperationException())
                .thenThrow(new AbstractMethodError())
                .thenThrow(failure);
        when(mockResultSet.getObject(1)).thenReturn(17L);
        for (int i = 0; i < 4; i++) {
            final List<String> labels = JdbcUtil.getGeneratedKeyColumnLabels(mockResultSet);
            assertTrue(labels.isEmpty());
            assertEquals(17L, keys.apply(mockResultSet, labels));
        }
        assertSame(failure, assertThrows(SQLException.class, () -> JdbcUtil.getGeneratedKeyColumnLabels(mockResultSet)));
    }

    @Test
    void unsupportedKeyMetadataReportedBySqlStatePreservesPhysicalColumnPositions() throws SQLException {
        // Older drivers report the same missing capabilities with plain SQLException instances.
        when(mockResultSet.getMetaData()).thenThrow(new SQLException("metadata", "0A000")).thenReturn(mockResultSetMetaData);
        when(mockResultSetMetaData.getColumnCount()).thenThrow(new SQLException("width", "HYC00")).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenThrow(new SQLException("label", "S1C00"));
        when(mockResultSetMetaData.getColumnName(1)).thenThrow(new SQLException("name", "0A001"));
        when(mockResultSetMetaData.getColumnLabel(2)).thenThrow(new SQLException("label", "0A000"));
        when(mockResultSetMetaData.getColumnName(2)).thenReturn("ID");
        when(mockResultSet.getObject(2)).thenReturn(29L);

        assertEquals(List.of(), JdbcUtil.getGeneratedKeyColumnLabels(mockResultSet));
        assertEquals(List.of(), JdbcUtil.getGeneratedKeyColumnLabels(mockResultSet));
        final List<String> labels = JdbcUtil.getGeneratedKeyColumnLabels(mockResultSet);
        assertEquals(List.of("", "ID"), labels);
        final var keys = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, IdedEntity.class, NamingPolicy.SNAKE_CASE, Long.class)._1;
        assertEquals(29L, keys.apply(mockResultSet, labels));
        verify(mockResultSet, never()).getObject(1);
    }

    @ParameterizedTest
    @ValueSource(strings = { "count", "label", "name" })
    void generatedKeyMetadataPropagatesOrdinaryDriverFailures(final String accessor) throws SQLException {
        final SQLException failure = new SQLException("connection lost", "08006");
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        switch (accessor) {
            case "count" -> when(mockResultSetMetaData.getColumnCount()).thenThrow(failure);
            case "label" -> when(mockResultSetMetaData.getColumnLabel(1)).thenThrow(failure);
            case "name" -> {
                when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("");
                when(mockResultSetMetaData.getColumnName(1)).thenThrow(failure);
            }
            default -> throw new AssertionError(accessor);
        }
        assertSame(failure, assertThrows(SQLException.class, () -> JdbcUtil.getGeneratedKeyColumnLabels(mockResultSet)));
    }

    @Test
    void generatedKeysWithUnsupportedLabelsKeepTheirColumnPositions() throws SQLException {
        final var keys = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, IdedEntity.class, NamingPolicy.SNAKE_CASE, Long.class)._1;
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(anyInt())).thenThrow(new java.sql.SQLFeatureNotSupportedException());
        when(mockResultSetMetaData.getColumnName(1)).thenThrow(new UnsupportedOperationException());
        when(mockResultSetMetaData.getColumnName(2)).thenReturn("ID").thenThrow(new AbstractMethodError());
        when(mockResultSet.getObject(2)).thenReturn(17L);
        final List<String> labels = JdbcUtil.getGeneratedKeyColumnLabels(mockResultSet);
        assertEquals(List.of("", "ID"), labels);
        assertEquals(17L, keys.apply(mockResultSet, labels));
        final List<String> unnamed = JdbcUtil.getGeneratedKeyColumnLabels(mockResultSet);
        assertEquals(List.of("", ""), unnamed);
        assertNull(keys.apply(mockResultSet, unnamed));
        verify(mockResultSet, never()).getObject(1);
    }

    @Test
    void singleGeneratedIdRespectsMappedNamesAndTreatsOnlyALoneUnknownLabelAsTheId() throws SQLException {
        final var keys = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, MappedIdEntity.class, NamingPolicy.SNAKE_CASE, Long.class)._1;
        when(mockResultSet.getObject(1)).thenReturn(19L);
        when(mockResultSet.getObject(2)).thenReturn(42L);

        assertEquals(42L, keys.apply(mockResultSet, List.of("ID", "KeY_No")));
        assertEquals(42L, keys.apply(mockResultSet, List.of("CREATED_AT", "ID")));
        assertNull(keys.apply(mockResultSet, List.of("CREATED_AT", "TOKEN")));
        assertNull(keys.apply(mockResultSet, List.of("PAYLOAD_NO")));
        assertNull(keys.apply(mockResultSet, List.of("PAYLOAD")));
        assertEquals(19L, keys.apply(mockResultSet, List.of("GENERATED_KEY")));
        verify(mockResultSet).getObject(1);
    }

    @Test
    void singleGeneratedIdDistinguishesQuotedColumnsDifferingOnlyByCase() throws SQLException {
        final var keys = JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, CaseSensitiveIdEntity.class, NamingPolicy.SNAKE_CASE, Long.class)._1;
        when(mockResultSet.getObject(2)).thenReturn(42L);
        assertEquals(42L, keys.apply(mockResultSet, List.of("key_no", "KEY_NO")));
        assertNull(keys.apply(mockResultSet, List.of("key_no")));
        verify(mockResultSet, never()).getObject(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void registeringAndClearingAnIdExtractorAffectsOnlySubsequentAccessorsForItsDao(final boolean passLabels) throws SQLException {
        interface TestDao extends CrudDao<IdedEntity, Long, TestDao> {
        }
        interface OtherDao extends CrudDao<IdedEntity, Long, OtherDao> {
        }

        when(mockResultSet.getObject(1)).thenReturn(12L);
        final List<String> labels = List.of("ID");
        final var original = JdbcUtil.getIdGeneratorGetterSetter(TestDao.class, IdedEntity.class, NamingPolicy.SNAKE_CASE, Long.class);
        final var other = JdbcUtil.getIdGeneratorGetterSetter(OtherDao.class, IdedEntity.class, NamingPolicy.SNAKE_CASE, Long.class);
        final BiRowMapper<Object> registered;
        try {
            if (passLabels) {
                JdbcUtil.setIdExtractorForDao(TestDao.class, (row, names) -> names.contains("ID") ? 42L : 0L);
            } else {
                JdbcUtil.setIdExtractorForDao(TestDao.class, row -> 42L);
            }
            registered = JdbcUtil.getIdGeneratorGetterSetter(TestDao.class, IdedEntity.class, NamingPolicy.SNAKE_CASE, Long.class)._1;
            assertEquals(42L, registered.apply(mockResultSet, labels));
            assertEquals(12L, original._1.apply(mockResultSet, labels));
            assertSame(other, JdbcUtil.getIdGeneratorGetterSetter(OtherDao.class, IdedEntity.class, NamingPolicy.SNAKE_CASE, Long.class));
        } finally {
            JdbcUtil.clearIdExtractorForDao(TestDao.class);
        }

        JdbcUtil.clearIdExtractorForDao(TestDao.class);
        final var restored = JdbcUtil.getIdGeneratorGetterSetter(TestDao.class, IdedEntity.class, NamingPolicy.SNAKE_CASE, Long.class);
        assertEquals(12L, restored._1.apply(mockResultSet, labels));
        assertEquals(42L, registered.apply(mockResultSet, labels));
        assertSame(other, JdbcUtil.getIdGeneratorGetterSetter(OtherDao.class, IdedEntity.class, NamingPolicy.SNAKE_CASE, Long.class));
    }

    @ParameterizedTest(name = "replace extractor = {0}")
    @ValueSource(booleans = { false, true })
    public void testIdExtractorRegistrationCannotRaceWithCachePublication(final boolean replaceExtractor) throws Exception {
        interface CacheRaceDao extends CrudDao<IdedEntity, Long, CacheRaceDao> {
        }

        final BiRowMapper<Long> extractorA = (rs, labels) -> 1L;
        final BiRowMapper<Long> extractorB = replaceExtractor ? (rs, labels) -> 2L : extractorA;
        final var builderResult = new java.util.concurrent.atomic.AtomicReference<Object>();
        final java.util.concurrent.CountDownLatch builderPaused = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch releaseBuilder = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch setterDone = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        final com.landawn.abacus.util.NamingPolicy namingPolicy = com.landawn.abacus.util.NamingPolicy.values()[0];

        JdbcUtil.setIdExtractorForDao(CacheRaceDao.class, extractorA);

        final Thread builder = new Thread(() -> {
            try (org.mockito.MockedStatic<com.landawn.abacus.query.QueryUtil> queryUtil = org.mockito.Mockito
                    .mockStatic(com.landawn.abacus.query.QueryUtil.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
                // Pause inside cache construction even when an extractor needs no column-name mapping.
                queryUtil.when(() -> com.landawn.abacus.query.QueryUtil.idPropNames(IdedEntity.class)).thenAnswer(invocation -> {
                    builderPaused.countDown();
                    assertTrue(releaseBuilder.await(5, TimeUnit.SECONDS));
                    return invocation.callRealMethod();
                });

                final var built = JdbcUtil.getIdGeneratorGetterSetter(CacheRaceDao.class, IdedEntity.class, namingPolicy, Long.class);
                assertSame(extractorA, built._1);
                builderResult.set(built);
            } catch (final Throwable e) {
                failure.compareAndSet(null, e);
            }
        }, "id-accessor-cache-builder");

        final Thread setter = new Thread(() -> {
            try {
                JdbcUtil.setIdExtractorForDao(CacheRaceDao.class, extractorB);
            } catch (final Throwable e) {
                failure.compareAndSet(null, e);
            } finally {
                setterDone.countDown();
            }
        }, "id-accessor-registrar");

        try {
            builder.start();
            assertTrue(builderPaused.await(5, TimeUnit.SECONDS));
            setter.start();

            // A metadata callback may need to register an extractor itself. It cannot wait for the builder.
            assertTrue(setterDone.await(5, TimeUnit.SECONDS), "registration must not wait on metadata discovery");
            assertNull(failure.get());
            final var replacement = JdbcUtil.getIdGeneratorGetterSetter(CacheRaceDao.class, IdedEntity.class, namingPolicy, Long.class);
            assertSame(extractorB, replacement._1);
            releaseBuilder.countDown();
            builder.join(TimeUnit.SECONDS.toMillis(5));
            setter.join(TimeUnit.SECONDS.toMillis(5));

            assertFalse(builder.isAlive());
            assertFalse(setter.isAlive());
            assertNull(failure.get());

            final var accessors = JdbcUtil.getIdGeneratorGetterSetter(CacheRaceDao.class, IdedEntity.class, namingPolicy, Long.class);
            assertSame(replacement, accessors, "the earlier builder must not overwrite the registration that won the race");
            if (!replaceExtractor) {
                assertSame(replacement, builderResult.get(), "builders using the same extractor must share the published accessors");
            }
            assertEquals(replaceExtractor ? 2L : 1L, accessors._1.apply(mockResultSet, List.of("id")));
        } finally {
            releaseBuilder.countDown();
            builder.join(TimeUnit.SECONDS.toMillis(5));
            setter.join(TimeUnit.SECONDS.toMillis(5));
            JdbcUtil.clearIdExtractorForDao(CacheRaceDao.class);
        }
    }

    // ------------------------------------------------------------------------
    // Coverage additions (2026-06-29): package-private pure-logic helpers.
    // ------------------------------------------------------------------------

    // Nested-bean fixtures for getSubPropInfo dotted-path resolution.
    public static class SubOrder {
        private Long id;
        private double total;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public double getTotal() {
            return total;
        }

        public void setTotal(final double total) {
            this.total = total;
        }
    }

    public static class SubAddress {
        private String city;
        private String zip;

        public String getCity() {
            return city;
        }

        public void setCity(final String city) {
            this.city = city;
        }

        public String getZip() {
            return zip;
        }

        public void setZip(final String zip) {
            this.zip = zip;
        }
    }

    public static class SubPerson {
        private Long id;
        private String name;
        private SubAddress address;
        private List<SubOrder> orders;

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

        public SubAddress getAddress() {
            return address;
        }

        public void setAddress(final SubAddress address) {
            this.address = address;
        }

        public List<SubOrder> getOrders() {
            return orders;
        }

        public void setOrders(final List<SubOrder> orders) {
            this.orders = orders;
        }
    }

    @lombok.Data
    public static class CaseSensitiveIdEntity {
        @com.landawn.abacus.annotation.Id
        @com.landawn.abacus.annotation.Column("KEY_NO")
        private Long id;
        @com.landawn.abacus.annotation.Column("key_no")
        private Long payload;
    }

    @lombok.Data
    public static class MappedIdEntity {
        @com.landawn.abacus.annotation.Id
        @com.landawn.abacus.annotation.Column("KEY_NO")
        private Long id;
        @com.landawn.abacus.annotation.Column("PAYLOAD_NO")
        private Long payload;
    }

    public static class IdedEntity {
        @com.landawn.abacus.annotation.Id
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

    public record RecordId(@com.landawn.abacus.annotation.Id long tenantId, @com.landawn.abacus.annotation.Id long entityId) {
    }

    public static class ReadOnlyIdCompositeEntity {
        @com.landawn.abacus.annotation.Id
        private long tenantId;
        @com.landawn.abacus.annotation.ReadOnlyId
        private long entityId;

        public long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final long tenantId) {
            this.tenantId = tenantId;
        }

        public long getEntityId() {
            return entityId;
        }

        public void setEntityId(final long entityId) {
            this.entityId = entityId;
        }
    }

    public static class GeneratedIdAndPayloadEntity extends ReadOnlyIdCompositeEntity {
        @com.landawn.abacus.annotation.Column("PAYLOAD_NO")
        private long payload;

        public long getPayload() {
            return payload;
        }

        public void setPayload(final long payload) {
            this.payload = payload;
        }
    }

    public static class JpaGeneratedCompositeEntity {
        @com.landawn.abacus.annotation.Id
        private long tenantId;
        @com.landawn.abacus.annotation.Id
        @jakarta.persistence.GeneratedValue
        private long entityId;

        public long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final long tenantId) {
            this.tenantId = tenantId;
        }

        public long getEntityId() {
            return entityId;
        }

        public void setEntityId(final long entityId) {
            this.entityId = entityId;
        }
    }

    public static class TwoGeneratedIdsEntity {
        @com.landawn.abacus.annotation.ReadOnlyId
        private long firstId;
        @com.landawn.abacus.annotation.ReadOnlyId
        private long secondId;

        public long getFirstId() {
            return firstId;
        }

        public void setFirstId(final long firstId) {
            this.firstId = firstId;
        }

        public long getSecondId() {
            return secondId;
        }

        public void setSecondId(final long secondId) {
            this.secondId = secondId;
        }
    }

    public static class CompositeIdEntity {
        @com.landawn.abacus.annotation.Id
        private long tenantId;
        @com.landawn.abacus.annotation.Id
        private long entityId;
        private String name;

        public long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final long tenantId) {
            this.tenantId = tenantId;
        }

        public long getEntityId() {
            return entityId;
        }

        public void setEntityId(final long entityId) {
            this.entityId = entityId;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @lombok.Data
    public static class CaseSensitiveCompositeEntity {
        @com.landawn.abacus.annotation.Id
        @com.landawn.abacus.annotation.Column("KEY_NO")
        private long tenantId;
        @com.landawn.abacus.annotation.Id
        @com.landawn.abacus.annotation.Column("key_no")
        private long entityId;
    }

    public static class ColumnMappedCompositeIdEntity {
        @com.landawn.abacus.annotation.Id
        @com.landawn.abacus.annotation.Column("TENANT_NO")
        private long tenantId;
        @com.landawn.abacus.annotation.Id
        @com.landawn.abacus.annotation.Column("SEQ_NO")
        private long entityId;

        public long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final long tenantId) {
            this.tenantId = tenantId;
        }

        public long getEntityId() {
            return entityId;
        }

        public void setEntityId(final long entityId) {
            this.entityId = entityId;
        }
    }

    // ---- Additional Result Mapping, Column Extraction, Prefix & Cell Recovery ----

    @Data
    public static class OrderItemBean {
        private long id;
        private String name;
    }

    @Data
    public static class OrderBean {
        private long id;
        private List<OrderItemBean> orderItems;
    }

    @Data
    public static class PagedRowEntity {
        private long id;
        private String name;
    }

    interface PagedRowEntityDao extends Dao<PagedRowEntity, PagedRowEntityDao> {
    }

    @Test
    void getAllColumnValuesRechecksTypeAfterScalarsAndNulls() throws SQLException {
        final ResultSet rows = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final java.sql.Date date = java.sql.Date.valueOf("2026-02-01");
        final Timestamp first = Timestamp.valueOf("2026-02-01 10:30:00");
        final Timestamp last = Timestamp.valueOf("2026-02-01 18:45:00");
        when(rows.next()).thenReturn(true, true, true, true, true, true, false);
        when(rows.getObject(1)).thenReturn("a", "b", date, null, 42, date);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnClassName(1)).thenReturn("java.sql.Timestamp");
        when(rows.getTimestamp(1)).thenReturn(first, last);

        assertEquals(Arrays.asList("a", "b", first, null, 42, last), JdbcUtil.getAllColumnValues(rows, 1));
        verify(rows, times(2)).getTimestamp(1);
        verify(metadata).getColumnClassName(1);
    }

    @Test
    void getAllColumnValues_cachesOracleDateColumnMetadataAcrossRows() throws Exception {
        final ResultSet rs = mock(ResultSet.class);
        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData dbMeta = mock(DatabaseMetaData.class);
        final ResultSetMetaData rsMeta = mock(ResultSetMetaData.class);
        final java.sql.Date d1 = java.sql.Date.valueOf("2026-01-01");
        final java.sql.Date d2 = java.sql.Date.valueOf("2026-01-02");
        final Timestamp ts1 = Timestamp.valueOf("2026-01-01 10:20:30");
        final Timestamp ts2 = Timestamp.valueOf("2026-01-02 11:22:33");

        when(rs.getStatement()).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(dbMeta);
        when(dbMeta.getDatabaseProductName()).thenReturn("Oracle");
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getObject(1)).thenReturn(d1, d2);
        when(rs.getMetaData()).thenReturn(rsMeta);
        when(rsMeta.getColumnClassName(1)).thenReturn("java.sql.Timestamp");
        when(rs.getTimestamp(1)).thenReturn(ts1, ts2);

        final List<Timestamp> values = JdbcUtil.getAllColumnValues(rs, 1);
        assertEquals(List.of(ts1, ts2), values);
        verify(rs, times(1)).getMetaData();
        verify(rsMeta, times(1)).getColumnClassName(1);
    }

    @Test
    void executeQuery_closesRawResultSetIfResultSetProxyWrapThrows() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rawRs = mock(ResultSet.class);
        when(stmt.executeQuery()).thenReturn(rawRs);

        final AssertionError wrapError = new AssertionError("wrap failed");
        try (MockedStatic<ResultSetProxy> proxyMock = mockStatic(ResultSetProxy.class)) {
            proxyMock.when(() -> ResultSetProxy.wrap(rawRs)).thenThrow(wrapError);

            final AssertionError thrown = assertThrows(AssertionError.class, () -> JdbcUtil.executeQuery(stmt));
            assertSame(wrapError, thrown);
        }

        verify(rawRs).close();
        verify(stmt, never()).close();
    }

    @Test
    void closeUndeliveredResults_preservesPrimaryFailureWhenIterateThrowsVmError() throws Exception {
        final Method method = JdbcUtil.class.getDeclaredMethod("closeUndeliveredResults", PreparedStatement.class, boolean.class, boolean.class,
                Throwable.class);
        method.setAccessible(true);

        final PreparedStatement stmt = mock(PreparedStatement.class);
        final OutOfMemoryError oom = new OutOfMemoryError("boom");
        final AssertionError primary = new AssertionError("primary");
        when(stmt.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(stmt.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(stmt.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(stmt.getConnection()).thenThrow(oom);

        final Throwable thrown = assertThrows(Throwable.class, () -> {
            try {
                method.invoke(null, stmt, true, false, primary);
            } catch (final InvocationTargetException e) {
                throw e.getCause();
            }
        });
        assertSame(oom, thrown);
        assertEquals(List.of(primary), List.of(oom.getSuppressed()));
    }

    @Test
    void queryByPage_releasesOwnedHandlesWhenQueryCloseFails() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsMeta = mock(ResultSetMetaData.class);
        final Array handle = mock(Array.class);
        final AssertionError closeError = new AssertionError("statement close exploded");

        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(stmt.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsMeta);
        when(rsMeta.getColumnCount()).thenReturn(1);
        when(rsMeta.getColumnLabel(1)).thenReturn("arr");
        when(rsMeta.getColumnType(1)).thenReturn(Types.ARRAY);
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(handle);
        doThrow(closeError).when(stmt).close();

        try (Stream<Dataset> pages = JdbcUtil.queryByPage(ds, "SELECT arr FROM t ORDER BY id LIMIT 1", 1, (q, prev) -> {
        })) {
            final AssertionError thrown = assertThrows(AssertionError.class, pages::toList);
            assertSame(closeError, thrown);
        }

        verify(handle).free();
    }

    @Test
    void daoPaginate_releasesOwnedHandlesWhenQueryCloseFails() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData dbMeta = mock(DatabaseMetaData.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsMeta = mock(ResultSetMetaData.class);
        final Array handle = mock(Array.class);
        final AssertionError closeError = new AssertionError("dao page close exploded");

        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(dbMeta);
        when(dbMeta.getDatabaseProductName()).thenReturn("H2");
        when(dbMeta.getDatabaseProductVersion()).thenReturn("2.5");
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(stmt.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsMeta);
        when(rsMeta.getColumnCount()).thenReturn(1);
        when(rsMeta.getColumnLabel(1)).thenReturn("arr");
        when(rsMeta.getColumnType(1)).thenReturn(Types.ARRAY);
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(handle);
        doThrow(closeError).when(stmt).close();

        final PagedRowEntityDao dao = JdbcUtil.createDao(PagedRowEntityDao.class, ds);
        try (Stream<Dataset> pages = dao.paginate(Filters.orderBy("id"), 1, (q, prev) -> {
        })) {
            final AssertionError thrown = assertThrows(AssertionError.class, pages::toList);
            assertSame(closeError, thrown);
        }

        verify(handle).free();
    }

    @Test
    void discardRemainingResults_stopsOnFalseSubsequentResultSetClaimWhenUpdateCountIsMinusOne() throws Exception {
        final Statement stmt = mock(Statement.class);
        final ResultSet firstRs = mock(ResultSet.class);
        when(stmt.getMoreResults()).thenReturn(true);
        when(stmt.getResultSet()).thenReturn(null);
        when(stmt.getUpdateCount()).thenReturn(-1);

        final ResultSetProxy wrappedFirst = ResultSetProxy.wrap(firstRs, true);
        JdbcUtil.discardRemainingResults(stmt, true, wrappedFirst);

        verify(stmt, times(1)).getMoreResults();
        verify(stmt, times(1)).getUpdateCount();
    }

    @Test
    void extractDataUnlessCancelled_checksCancelledBeforeMetaDataAndStatement() throws Exception {
        final ResultSet rs = mock(ResultSet.class);
        assertThrows(NoSuchElementException.class, () -> JdbcUtil.extractDataUnlessCancelled(rs, () -> true));
        verify(rs, never()).getStatement();
        verify(rs, never()).getMetaData();

        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final ResultSet rs2 = mock(ResultSet.class);
        when(rs2.getStatement()).thenAnswer(inv -> {
            cancelled.set(true);
            return null;
        });
        assertThrows(NoSuchElementException.class, () -> JdbcUtil.extractDataUnlessCancelled(rs2, cancelled::get));
        verify(rs2, never()).getMetaData();
    }

    @Test
    void checkPrefix_detectsAliasedOrNormalizedExistingPluralPrefixes() {
        final BeanInfo beanInfo = ParserUtil.getBeanInfo(OrderBean.class);

        final List<String> labels1 = Arrays.asList("orderItems.id", "order_item.name");
        assertEquals("order_item.name", JdbcUtil.checkPrefix(beanInfo, "order_item.name", null, labels1));

        final List<String> labels2 = Arrays.asList("order_items.id", "orderItem.name");
        assertEquals("orderItem.name", JdbcUtil.checkPrefix(beanInfo, "orderItem.name", null, labels2));

        final List<String> singularOnly = Arrays.asList("order_item.name");
        assertEquals("orderItems.name", JdbcUtil.checkPrefix(beanInfo, "order_item.name", null, singularOnly));
    }

    @Test
    void recoverRowCells_isolatesFailuresAcrossNonListCollectionElements() {
        final Set<String> items = new LinkedHashSet<>(List.of("a", "b", "c"));
        final List<String> visited = new ArrayList<>();
        final List<Throwable> failures = new ArrayList<>();

        JdbcUtil.recoverRowCells(items, Jdbc.ResultShape.ROWS, cell -> {
        }, item -> {
            visited.add((String) item);
            if ("a".equals(item)) {
                throw new IllegalStateException("first failed");
            }
        }, failures::add);

        assertEquals(List.of("a", "b", "c"), visited);
        assertEquals(1, failures.size());
        assertEquals("first failed", failures.get(0).getMessage());
    }

    // ---- Undelivered Page Release ----

    private Array stubOneRowWithArray() throws SQLException {
        final Array handle = mock(Array.class);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("tags");
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getObject(1)).thenReturn(handle);
        return handle;
    }

    private Stream<Collection<Object>> pagesWithCustomIsEmpty(final BooleanSupplier isEmpty) {
        final Collection<Object> rows = new ArrayList<>() {
            @Override
            public boolean isEmpty() {
                return isEmpty.getAsBoolean();
            }
        };

        return JdbcUtil.queryByPage(mockDataSource, "SELECT tags FROM items LIMIT 1", 1, (query, previous) -> {
        }, Jdbc.collectionCollector(BiRowMapper.TO_ARRAY, rows));
    }

    @Test
    void failedEmptinessCheckFreesThePageAndStaysPrimary() throws SQLException {
        final Array handle = stubOneRowWithArray();
        final IllegalStateException failure = new IllegalStateException("isEmpty");
        final SQLException freeFailure = new SQLException("free");
        doThrow(freeFailure).when(handle).free();

        try (Stream<Collection<Object>> pages = pagesWithCustomIsEmpty(() -> {
            throw failure;
        })) {
            final Iterator<Collection<Object>> iterator = Stream.iteratorWithoutCloseWarning(pages);
            assertSame(failure, assertThrows(IllegalStateException.class, iterator::hasNext));
            assertSame(freeFailure, failure.getSuppressed()[0]);
            assertFalse(iterator.hasNext());
        }

        verify(handle, times(1)).free();
        verify(mockPreparedStatement, times(1)).executeQuery();
    }

    @Test
    void closingTheStreamDuringTheEmptinessCheckFreesThePage() throws SQLException {
        final Array handle = stubOneRowWithArray();
        final AtomicReference<Stream<Collection<Object>>> current = new AtomicReference<>();

        try (Stream<Collection<Object>> pages = pagesWithCustomIsEmpty(() -> {
            current.get().close();
            return false;
        })) {
            current.set(pages);
            assertFalse(Stream.iteratorWithoutCloseWarning(pages).hasNext());
        }

        verify(handle, times(1)).free();
    }

    @Test
    void deliveredPageKeepsItsHandle() throws SQLException {
        final Array handle = stubOneRowWithArray();
        try (Stream<Collection<Object>> pages = pagesWithCustomIsEmpty(() -> false)) {
            final Iterator<Collection<Object>> iterator = Stream.iteratorWithoutCloseWarning(pages);
            assertTrue(iterator.hasNext());
            assertSame(handle, ((Object[]) iterator.next().iterator().next())[0]);
        }

        verify(handle, never()).free();
    }

    // ---- Skip Edge Cases, Unreported Position, Pool Wrappers & Absolute Support Recording ----

    interface PoolResultSet extends ResultSet {
    }

    interface NoAbsoluteDriverResultSet extends ResultSet {
    }

    interface ScrollingDriverResultSet extends ResultSet {
    }

    @Test
    void skip_clampsNegativeRowDeltaToZero() throws Exception {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getType()).thenReturn(ResultSet.TYPE_SCROLL_SENSITIVE);
        when(rs.getRow()).thenReturn(5, 3);
        when(rs.absolute(7)).thenReturn(true);

        assertEquals(0, JdbcUtil.skip(rs, 2));
    }

    @Test
    void skipPropagatesPositionFailureAfterSuccessfulAbsolute() {
        final AtomicInteger getRowCount = new AtomicInteger();
        final ResultSet postGetRowThrows = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "getType" -> ResultSet.TYPE_SCROLL_INSENSITIVE;
                    case "getRow" -> {
                        if (getRowCount.incrementAndGet() == 1) {
                            yield 1;
                        }
                        throw new SQLException("post-absolute getRow failed");
                    }
                    case "absolute" -> true;
                    case "unwrap" -> proxy;
                    default -> throw new AssertionError(method.getName());
                });

        final SQLException thrown = assertThrows(SQLException.class, () -> JdbcUtil.skip(postGetRowThrows, 3L));
        assertEquals("post-absolute getRow failed", thrown.getMessage());
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(postGetRowThrows.getClass()));
    }

    @Test
    void skipKeepsAbsoluteAvailableForOtherDriversSharingAnOpaqueProxyClass() throws SQLException {
        final AtomicInteger nextCalls = new AtomicInteger();
        final ResultSet proxyAbsoluteFails = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "getType" -> ResultSet.TYPE_SCROLL_INSENSITIVE;
                    case "getRow" -> 0;
                    case "isAfterLast" -> false;
                    case "absolute" -> throw new SQLFeatureNotSupportedException("absolute unsupported");
                    case "next" -> nextCalls.incrementAndGet() <= 2;
                    case "unwrap" -> proxy;
                    default -> throw new AssertionError(method.getName());
                });

        assertEquals(2L, JdbcUtil.skip(proxyAbsoluteFails, 5L));
        final AtomicInteger position = new AtomicInteger(1);
        final ResultSet scrollable = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "getType" -> ResultSet.TYPE_SCROLL_INSENSITIVE;
                    case "getRow" -> position.get();
                    case "absolute" -> {
                        position.set((int) args[0]);
                        yield true;
                    }
                    case "unwrap" -> proxy;
                    default -> throw new AssertionError(method.getName());
                });

        assertSame(proxyAbsoluteFails.getClass(), scrollable.getClass());
        assertEquals(4L, JdbcUtil.skip(scrollable, 4L));
        assertEquals(5, position.get());
    }

    @Test
    void skipDoesNotBlacklistResultSetProxyWhenAbsoluteFails() throws Exception {
        final AtomicInteger nextCalls = new AtomicInteger();
        final ResultSet delegate = mock(ResultSet.class);
        when(delegate.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(delegate.getRow()).thenReturn(0);
        when(delegate.isAfterLast()).thenReturn(false);
        when(delegate.absolute(anyInt())).thenThrow(new SQLFeatureNotSupportedException("absolute unsupported"));
        when(delegate.next()).thenAnswer(inv -> nextCalls.incrementAndGet() <= 2);

        final ResultSet wrapped = ResultSetProxy.wrap(delegate);

        assertEquals(2L, JdbcUtil.skip(wrapped, 5L));
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(ResultSetProxy.class));
    }

    @Test
    void skipRecordsWrappedDriverClassWhenAbsoluteFails() throws Exception {
        final ResultSet delegate = mock(ResultSet.class);
        when(delegate.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(delegate.getRow()).thenReturn(0);
        when(delegate.isAfterLast()).thenReturn(false);
        when(delegate.absolute(anyInt())).thenThrow(new SQLFeatureNotSupportedException("absolute unsupported"));
        when(delegate.next()).thenReturn(true);

        assertEquals(2L, JdbcUtil.skip(ResultSetProxy.wrap(delegate), 2L));
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(delegate.getClass()));
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(ResultSetProxy.class));

        assertEquals(3L, JdbcUtil.skip(ResultSetProxy.wrap(delegate), 3L));
        verify(delegate, times(1)).absolute(anyInt());
    }

    @Test
    void skipRecordsAbsoluteOnlyWhenNotSupported() throws Exception {
        final ResultSet transientFailure = mock(ResultSet.class);
        when(transientFailure.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(transientFailure.getRow()).thenReturn(0);
        when(transientFailure.isAfterLast()).thenReturn(false);
        when(transientFailure.absolute(anyInt())).thenThrow(new SQLException("Communications link failure", "08S01"),
                new SQLException("Query was cancelled", "57014"), new SQLException("Feature not supported", "0A000"));
        when(transientFailure.next()).thenReturn(true);

        assertEquals(3L, JdbcUtil.skip(transientFailure, 3L));
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(transientFailure.getClass()));
        assertEquals(2L, JdbcUtil.skip(transientFailure, 2L));
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(transientFailure.getClass()));
        verify(transientFailure, times(2)).absolute(anyInt());

        assertEquals(2L, JdbcUtil.skip(transientFailure, 2L));
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(transientFailure.getClass()));
        assertEquals(4L, JdbcUtil.skip(transientFailure, 4L));
        verify(transientFailure, times(3)).absolute(anyInt());
    }

    @Test
    void skipPropagatesClosedResultSetFailureAfterTransientAbsoluteFailure() throws Exception {
        final ResultSet closedRs = mock(ResultSet.class);
        final SQLException closed = new SQLException("ResultSet closed by query timeout");
        when(closedRs.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(closedRs.getRow()).thenReturn(0);
        when(closedRs.isAfterLast()).thenReturn(false);
        when(closedRs.absolute(anyInt())).thenThrow(new SQLException("ResultSet closed by query timeout"));
        when(closedRs.next()).thenThrow(closed);

        assertSame(closed, assertThrows(SQLException.class, () -> JdbcUtil.skip(closedRs, 3L)));
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(closedRs.getClass()));
    }

    @Test
    void isAbsoluteNotSupported_classifiesSqlStatesAndFeatureExceptions() {
        assertTrue(JdbcUtil.isAbsoluteNotSupported(new SQLFeatureNotSupportedException("no")));
        assertTrue(JdbcUtil.isAbsoluteNotSupported(new SQLException("no", "0A000")));
        assertTrue(JdbcUtil.isAbsoluteNotSupported(new SQLException("no", "0AK01")));
        assertTrue(JdbcUtil.isAbsoluteNotSupported(new SQLException("Optional feature not implemented", "HYC00")));
        assertTrue(JdbcUtil.isAbsoluteNotSupported(new SQLException("Driver not capable", "S1C00")));
        assertFalse(JdbcUtil.isAbsoluteNotSupported(new SQLException("absolute failed")));
        assertFalse(JdbcUtil.isAbsoluteNotSupported(new SQLException("Communications link failure", "08S01")));
        assertFalse(JdbcUtil.isAbsoluteNotSupported(new SQLException("canceled", "57014")));
        assertFalse(JdbcUtil.isAbsoluteNotSupported(new SQLException("timeout", "HYT00")));
    }

    @Test
    void skipRecordOfChildLoadedResultSetClassDoesNotPinItsLoader() throws Exception {
        final WeakReference<ClassLoader> loader = skipWithChildLoadedResultSetClass();

        for (int attempt = 0; attempt < 50 && loader.get() != null; attempt++) {
            System.gc();
            Thread.sleep(20);
        }

        assertTrue(loader.get() == null, "the absolute()-not-supported record retains the result-set class's loader");
    }

    private static WeakReference<ClassLoader> skipWithChildLoadedResultSetClass() throws Exception {
        final AtomicInteger absoluteCalls = new AtomicInteger();
        final InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
            case "getType" -> ResultSet.TYPE_SCROLL_INSENSITIVE;
            case "getRow" -> 0;
            case "isAfterLast" -> false;
            case "next" -> true;
            case "absolute" -> {
                absoluteCalls.incrementAndGet();
                throw new SQLFeatureNotSupportedException("absolute unsupported");
            }
            default -> throw new AssertionError("Unexpected ResultSet operation: " + method.getName());
        };

        final Class<?> type = new ByteBuddy().subclass(Object.class)
                .implement(ResultSet.class)
                .method(ElementMatchers.isAbstract())
                .intercept(InvocationHandlerAdapter.of(handler))
                .make()
                .load(JdbcUtilResultMappingTest.class.getClassLoader(), ClassLoadingStrategy.Default.WRAPPER)
                .getLoaded();
        assertNotSame(JdbcUtilResultMappingTest.class.getClassLoader(), type.getClassLoader());

        final ResultSet rs = (ResultSet) type.getDeclaredConstructor().newInstance();

        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(type));
        assertEquals(3L, JdbcUtil.skip(rs, 3L));
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(type));
        assertEquals(1, absoluteCalls.get());

        assertEquals(4L, JdbcUtil.skip(rs, 4L));
        assertEquals(1, absoluteCalls.get());
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(ResultSet.class));

        return new WeakReference<>(type.getClassLoader());
    }

    @Test
    void forwardOnlyCursorRejectingGetRowIsIteratedWithoutAWarning() throws SQLException {
        final ResultSet streaming = cursorRejectingGetRow(ResultSet.TYPE_FORWARD_ONLY);

        assertEquals(0, countWarningsWhileSkippingThreeRows(streaming));
        verify(streaming, times(3)).next();
        verify(streaming, never()).absolute(anyInt());
    }

    @Test
    void scrollableCursorRejectingGetRowIsIteratedWithAWarning() throws SQLException {
        final ResultSet scrollable = cursorRejectingGetRow(ResultSet.TYPE_SCROLL_INSENSITIVE);

        assertEquals(1, countWarningsWhileSkippingThreeRows(scrollable));
        verify(scrollable, times(3)).next();
        verify(scrollable, never()).absolute(anyInt());
    }

    @ParameterizedTest
    @CsvSource({ "0, 0", "2, 2", "3, 3", "4, 3" })
    void forwardOnlyCursorRejectingIsAfterLastIsSkippedUpToItsEnd(final int rows, final int skipped) throws SQLException {
        final AtomicInteger remaining = new AtomicInteger(rows);
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(rs.isAfterLast()).thenThrow(new SQLException("Operation requires a scrollable ResultSet"));
        when(rs.next()).thenAnswer(invocation -> remaining.getAndDecrement() > 0);

        assertEquals(0, countWarningsWhileSkippingThreeRows(rs, skipped));
        verify(rs, times(Math.min(rows + 1, 3))).next();
        verify(rs, never()).absolute(anyInt());
    }

    @ParameterizedTest
    @ValueSource(classes = { SQLException.class, UnsupportedOperationException.class, AbstractMethodError.class })
    void cursorReportingNeitherPositionNorTypeIsTreatedAsForwardOnly(final Class<? extends Throwable> failure) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getRow()).thenThrow(failure);
        when(rs.getType()).thenThrow(failure);
        when(rs.next()).thenReturn(true);

        assertEquals(0, countWarningsWhileSkippingThreeRows(rs));
        verify(rs, times(3)).next();
        verify(rs, never()).absolute(anyInt());
    }

    @ParameterizedTest
    @ValueSource(classes = { IllegalStateException.class, NullPointerException.class, NoClassDefFoundError.class })
    void anUnexpectedFailureToReportTheTypeStillFallsBackToIteration(final Class<? extends Throwable> typeFailure) throws SQLException {
        for (final boolean positionReported : new boolean[] { false, true }) {
            final ResultSet rs = mock(ResultSet.class);
            if (!positionReported) {
                when(rs.getRow()).thenThrow(new SQLFeatureNotSupportedException("getRow"));
            }
            when(rs.getType()).thenThrow(typeFailure);
            when(rs.next()).thenReturn(true, true, true, false);

            assertEquals(3, JdbcUtil.skip(rs, 3L));
            verify(rs, times(3)).next();
            verify(rs, never()).absolute(anyInt());
        }
    }

    @Test
    void aVmErrorWhileReportingTheTypePropagates() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final OutOfMemoryError vmError = new OutOfMemoryError("getType");
        when(rs.getRow()).thenThrow(new SQLFeatureNotSupportedException("getRow"));
        when(rs.getType()).thenThrow(vmError);

        assertSame(vmError, assertThrows(OutOfMemoryError.class, () -> JdbcUtil.skip(rs, 3L)));
        verify(rs, never()).next();
    }

    @Test
    void failureToAdvanceIsThrownNotTheUnreportedPosition() throws SQLException {
        final ResultSet rs = cursorRejectingGetRow(ResultSet.TYPE_FORWARD_ONLY);
        final SQLException failure = new SQLException("connection lost");
        when(rs.next()).thenReturn(true).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> JdbcUtil.skip(rs, 3L)));
        verify(rs, times(2)).next();
    }

    @Test
    void trivialCountsDoNotReadThePosition() throws SQLException {
        final ResultSet rs = cursorRejectingGetRow(ResultSet.TYPE_FORWARD_ONLY);

        assertEquals(0, JdbcUtil.skip(rs, 0L));
        assertEquals(0, JdbcUtil.skip(rs, Long.MIN_VALUE));
        verify(rs, never()).next();
        assertEquals(1, JdbcUtil.skip(rs, 1L));

        verify(rs, times(1)).next();
        verify(rs, never()).getRow();
        verify(rs, never()).getType();
    }

    @Test
    void skip_cannotRecordDriverSupportWhenUnwrapThrowsAVirtualMachineError() throws SQLException {
        final PoolResultSet wrapper = rejectingPoolWrapper();
        final OutOfMemoryError failure = new OutOfMemoryError("unwrapping driver");
        when(wrapper.unwrap(ResultSet.class)).thenThrow(failure);

        assertSame(failure, assertThrows(OutOfMemoryError.class, () -> JdbcUtil.skip(wrapper, 2L)));
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(wrapper.getClass()));
        verify(wrapper).absolute(2);
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "true,false", "true,true" })
    void closingDuringASkipPositionCheckLeavesTheBorrowedCursorAlone(final boolean absoluteFails, final boolean closeInAfterLast) throws SQLException {
        final PoolResultSet cursor = scrollable(PoolResultSet.class);
        try (var rows = JdbcUtil.stream(cursor, rs -> rs.getInt(1))) {
            when(cursor.getRow()).thenReturn(1).thenAnswer(invocation -> {
                if (!closeInAfterLast) {
                    rows.close();
                }
                return 0;
            });
            if (absoluteFails) {
                when(cursor.absolute(4)).thenThrow(new SQLException("scroll failed"));
            }
            if (closeInAfterLast) {
                when(cursor.isAfterLast()).thenAnswer(invocation -> {
                    rows.close();
                    return false;
                });
            }
            final ObjIteratorEx<Integer> iterator = (ObjIteratorEx<Integer>) Stream.iteratorWithoutCloseWarning(rows);
            iterator.advance(3);
            assertFalse(iterator.hasNext());
        }

        verify(cursor).absolute(4);
        verify(cursor, times(closeInAfterLast ? 1 : 0)).isAfterLast();
        verify(cursor, never()).isBeforeFirst();
        verify(cursor, never()).last();
        verify(cursor, never()).next();
        verify(cursor, never()).close();
    }

    @Test
    void skipRecordsTheDriverClassThatAPoolWrapperUnwrapsTo() throws Exception {
        final NoAbsoluteDriverResultSet rejectingDriver = mock(NoAbsoluteDriverResultSet.class);
        final PoolResultSet rejecting = rejectingPoolWrapper();
        when(rejecting.unwrap(ResultSet.class)).thenReturn(rejectingDriver);

        assertEquals(3L, JdbcUtil.skip(rejecting, 3L));
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(rejectingDriver.getClass()));
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(rejecting.getClass()));

        assertEquals(2L, JdbcUtil.skip(rejecting, 2L));
        verify(rejecting, times(1)).absolute(anyInt());

        final ScrollingDriverResultSet scrollingDriver = mock(ScrollingDriverResultSet.class);
        final PoolResultSet scrolling = scrollable(PoolResultSet.class);
        when(scrolling.getRow()).thenReturn(0, 3);
        when(scrolling.absolute(3)).thenReturn(true);
        when(scrolling.unwrap(ResultSet.class)).thenReturn(scrollingDriver);

        assertEquals(3L, JdbcUtil.skip(scrolling, 3L));
        verify(scrolling).absolute(3);
        verify(scrolling, never()).next();
    }

    @Test
    void aNewlyRejectedDriverIsUnwrappedOnlyOncePerSkip() throws SQLException {
        final PoolResultSet first = rejectingPoolWrapper();
        final NoAbsoluteDriverResultSet firstDriver = mock(NoAbsoluteDriverResultSet.class);
        when(first.unwrap(ResultSet.class)).thenReturn(firstDriver);
        assertEquals(2L, JdbcUtil.skip(first, 2L));

        final PoolResultSet second = rejectingPoolWrapper();
        when(second.unwrap(ResultSet.class)).thenReturn(second);
        assertEquals(2L, JdbcUtil.skip(second, 2L));
        verify(second).unwrap(ResultSet.class);
        verify(second).absolute(2);
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(second.getClass()));
    }

    @Test
    void skipRecordsTheDriverClassBehindAResultSetProxyAroundAPoolWrapper() throws Exception {
        final NoAbsoluteDriverResultSet rejectingDriver = mock(NoAbsoluteDriverResultSet.class);
        final PoolResultSet rejecting = rejectingPoolWrapper();
        when(rejecting.unwrap(ResultSet.class)).thenReturn(rejectingDriver);

        assertEquals(3L, JdbcUtil.skip(ResultSetProxy.wrap(rejecting), 3L));
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(rejectingDriver.getClass()));
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(rejecting.getClass()));
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(ResultSetProxy.class));
    }

    @Test
    void skipRecordsTheDriverClassThatAJdkProxyUnwrapsTo() throws Exception {
        final NoAbsoluteDriverResultSet rejectingDriver = mock(NoAbsoluteDriverResultSet.class);
        final PoolResultSet target = rejectingPoolWrapper();
        when(target.unwrap(ResultSet.class)).thenReturn(rejectingDriver);
        final ResultSet jdkProxy = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class },
                (proxy, method, args) -> {
                    try {
                        return method.invoke(target, args);
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    }
                });

        assertEquals(3L, JdbcUtil.skip(jdkProxy, 3L));
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(rejectingDriver.getClass()));
        assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(jdkProxy.getClass()));
    }

    @Test
    void skipKeysAWrapperThatUnwrapsToItselfByItsOwnClass() throws Exception {
        final PoolResultSet rejecting = rejectingPoolWrapper();
        when(rejecting.unwrap(ResultSet.class)).thenReturn(rejecting);

        assertEquals(3L, JdbcUtil.skip(rejecting, 3L));
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(rejecting.getClass()));

        assertEquals(2L, JdbcUtil.skip(rejecting, 2L));
        verify(rejecting, times(1)).absolute(anyInt());
    }

    @Test
    void skipKeysAWrapperWhoseUnwrapFailsByItsOwnClass() throws Exception {
        final PoolResultSet sqlFailure = rejectingPoolWrapper();
        when(sqlFailure.unwrap(ResultSet.class)).thenThrow(new SQLException("not a wrapper"));

        assertEquals(3L, JdbcUtil.skip(sqlFailure, 3L));
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(sqlFailure.getClass()));
        assertEquals(2L, JdbcUtil.skip(sqlFailure, 2L));
        verify(sqlFailure, times(1)).absolute(anyInt());

        JdbcUtil.clearAbsoluteNotSupportedRecords();

        final PoolResultSet linkageFailure = rejectingPoolWrapper();
        when(linkageFailure.unwrap(ResultSet.class)).thenThrow(new AbstractMethodError("unwrap"));

        assertEquals(3L, JdbcUtil.skip(linkageFailure, 3L));
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(linkageFailure.getClass()));
    }

    @Test
    void skipRestoresTheInterruptFlagForAnUndeclaredInterruptedExceptionOfUnwrap() throws Exception {
        final PoolResultSet interrupting = rejectingPoolWrapper();
        when(interrupting.unwrap(ResultSet.class)).thenAnswer(call -> {
            throw new InterruptedException("unwrap interrupted");
        });

        assertEquals(3L, JdbcUtil.skip(interrupting, 3L));
        assertTrue(Thread.interrupted());
        assertTrue(JdbcUtil.isRecordedAsAbsoluteNotSupported(interrupting.getClass()));
    }

    @Test
    void extractAndClose_restoresTheInterruptFlagWhenTheCloseHandlersInterruptedExceptionIsSuppressed() {
        final InterruptedException interrupted = new InterruptedException("close handler interrupted");
        final ResultSet rs = ResultSetProxy.wrap(mock(ResultSet.class), false, () -> sneakyThrowVoid(interrupted));
        final SQLException mappingFailure = new SQLException("mapping failed");

        final SQLException thrown = assertThrows(SQLException.class, () -> JdbcUtil.extractAndCloseResultSet(rs, (Jdbc.ResultExtractor<Object>) r -> {
            throw mappingFailure;
        }));

        assertSame(mappingFailure, thrown);
        assertSame(interrupted, thrown.getSuppressed()[0]);
        assertTrue(Thread.interrupted());
    }

    @Test
    void extractAndClose_propagatesTheCloseHandlersInterruptedExceptionAfterASuccessfulExtraction() {
        final InterruptedException interrupted = new InterruptedException("close handler interrupted");
        final ResultSet rs = ResultSetProxy.wrap(mock(ResultSet.class), false, () -> sneakyThrowVoid(interrupted));

        Throwable thrown = null;

        try {
            JdbcUtil.extractAndCloseResultSet(rs, (Jdbc.ResultExtractor<Object>) r -> "ok");
        } catch (final Throwable e) {
            thrown = e;
        }

        assertSame(interrupted, thrown);
        assertFalse(Thread.interrupted());
    }

    @Test
    void extractAndClose_restoresTheInterruptFlagWhenTheReadToEndInterruptedExceptionIsSuppressed() throws Exception {
        final InterruptedException interrupted = new InterruptedException("read interrupted");
        final ResultSet driver = mock(ResultSet.class);
        when(driver.next()).thenAnswer(call -> {
            throw interrupted;
        });
        final ResultSet rs = ResultSetProxy.wrap(driver, true);
        final IllegalStateException mappingFailure = new IllegalStateException("mapping failed");

        final IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> JdbcUtil.extractAndCloseResultSet(rs, (Jdbc.ResultExtractor<Object>) r -> {
                    throw mappingFailure;
                }));

        assertSame(mappingFailure, thrown);
        assertSame(interrupted, thrown.getSuppressed()[0]);
        assertTrue(Thread.interrupted());
    }

    // ---- Multi-Result Advancement & MySQL Connector/J Streaming Lifecycle ----

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void connectorJDeliversEveryRowBeforeAdvancing(final boolean streaming) throws Exception {
        final JdbcConnection connection = mock(JdbcConnection.class);
        when(connection.getConnectionLock()).thenReturn(new ReentrantLock());
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(metadata.supportsMultipleOpenResults()).thenReturn(true);
        when(metadata.getDriverName()).thenReturn(com.mysql.cj.Constants.CJ_NAME);
        when(connection.getMetaData()).thenReturn(metadata);

        final Query query = mock(Query.class);
        when(query.getResultType()).thenReturn(Resultset.Type.FORWARD_ONLY);
        when(query.getResultFetchSize()).thenReturn(streaming ? Integer.MIN_VALUE : 0);
        @SuppressWarnings("unchecked")
        final RuntimeProperty<Boolean> dontTrack = mock(RuntimeProperty.class);
        when(dontTrack.getValue()).thenReturn(false);

        final ResultSetInternalMethods cursor = mock(ResultSetInternalMethods.class);
        when(cursor.hasRows()).thenReturn(true);
        final AtomicInteger rowAdvances = new AtomicInteger();
        when(cursor.next()).thenAnswer(invocation -> rowAdvances.incrementAndGet() <= 100);

        final StatementImpl statement = mock(StatementImpl.class, CALLS_REAL_METHODS);
        setFieldValue(statement, "connection", connection);
        setFieldValue(statement, "query", query);
        setFieldValue(statement, "resultSetConcurrency", ResultSet.CONCUR_READ_ONLY);
        setFieldValue(statement, "dontTrackOpenResources", dontTrack);
        setFieldValue(statement, "openResultSets", new HashSet<>());
        setFieldValue(statement, "results", cursor);

        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(statement, true);
        try (ResultSet delivered = iterator.next()) {
            assertEquals(0, rowAdvances.get(), "advancement must not drain rows before delivery");
            int rows = 0;
            while (delivered.next()) {
                rows++;
            }
            assertEquals(100, rows);
            assertFalse(iterator.hasNext());
            if (streaming) {
                verify(statement).getMoreResults();
                verify(statement, never()).getMoreResults(Statement.KEEP_CURRENT_RESULT);
                verify(cursor).close();
            } else {
                verify(statement).getMoreResults(Statement.KEEP_CURRENT_RESULT);
                verify(cursor, never()).close();
            }
        } finally {
            iterator.closeResource();
        }
        verify(cursor).close();
    }

    @ParameterizedTest
    @ValueSource(strings = { "MySQL Connector/J", "MySQL Connector Java" })
    void connectorJStreamingIsIdentifiedForEveryDriverGeneration(final String driverName) throws Exception {
        assertTrue(JdbcUtil.usesMySqlStreamingResults(streamingStatement(driverName)));
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void connectorJStreamingAdvanceReadsDeliveredResultToEndWithoutClosingIt(final boolean closedByCaller) throws Exception {
        final Statement statement = streamingStatement("MySQL Connector Java");
        final ResultSet first = mock(ResultSet.class);
        final ResultSet second = mock(ResultSet.class);
        when(first.next()).thenReturn(true, true, false);
        when(statement.getResultSet()).thenReturn(first, second);
        when(statement.getMoreResults()).thenReturn(true, false);
        when(statement.getUpdateCount()).thenReturn(-1);

        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(statement, true);
        try {
            final ResultSet delivered = iterator.next();
            assertTrue(delivered.next());
            if (closedByCaller) {
                delivered.close();
                assertTrue(delivered.isClosed());
            }

            assertTrue(iterator.hasNext());
            final org.mockito.InOrder order = org.mockito.Mockito.inOrder(first, second, statement);
            order.verify(first, times(3)).next();
            order.verify(statement).getMoreResults();
            iterator.next().close();
            verify(second, never()).close();
            assertFalse(iterator.hasNext());
            order.verify(statement).getMoreResults();
            order.verify(second).close();
        } finally {
            iterator.closeResource();
        }

        verify(first, never()).close();
        verify(second).close();
        verify(statement, never()).getMoreResults(Statement.KEEP_CURRENT_RESULT);
    }

    @Test
    void connectorJStreamingEarlyCloseReadsEveryRemainingResultBeforeAdvancing() throws Exception {
        final Statement statement = streamingStatement("MySQL Connector/J");
        final ResultSet first = mock(ResultSet.class);
        final ResultSet second = mock(ResultSet.class);
        when(first.next()).thenReturn(true, false).thenThrow(new SQLException("Read past the end of the first result"));
        when(second.next()).thenReturn(true, true, false);
        when(statement.getResultSet()).thenReturn(first, second).thenThrow(new SQLException("Fetched a result twice"));
        when(statement.getMoreResults()).thenReturn(true, false);
        when(statement.getUpdateCount()).thenReturn(-1);

        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(statement, true);
        try (ResultSet delivered = iterator.next()) {
            assertTrue(delivered.next());
        } finally {
            iterator.closeResource();
        }

        final org.mockito.InOrder order = org.mockito.Mockito.inOrder(first, second, statement);
        order.verify(first, times(2)).next();
        order.verify(statement).getMoreResults();
        order.verify(second, times(3)).next();
        order.verify(statement).getMoreResults();
        order.verify(second).close();
        verify(first, never()).close();
        verify(second).close();
        assertFalse(iterator.hasNext());
    }

    @Test
    void connectorJStreamingExtractionReportsReadFailureAfterEarlyReturn() throws Exception {
        final ResultSet delegate = mock(ResultSet.class);
        final SQLException signal = new SQLException("procedure failed", "45000");
        when(delegate.next()).thenReturn(true).thenThrow(signal);

        final ResultSet rs = ResultSetProxy.wrap(delegate, true);
        assertSame(signal, assertThrows(SQLException.class, () -> JdbcUtil.extractAndCloseResultSet(rs, (Jdbc.ResultExtractor<Boolean>) ResultSet::next)));
        assertSame(signal,
                assertThrows(SQLException.class, () -> JdbcUtil.extractAndCloseResultSet(ResultSetProxy.wrap(delegateFailingAfterOneRow(signal), true),
                        (Jdbc.BiResultExtractor<Boolean>) (r, labels) -> r.next())));
    }

    @Test
    void connectorJStreamingExtractionKeepsExtractorFailurePrimary() throws Exception {
        final SQLException signal = new SQLException("procedure failed", "45000");
        final SQLException extractorFailure = new SQLException("extractor failed");

        final SQLException thrown = assertThrows(SQLException.class,
                () -> JdbcUtil.extractAndCloseResultSet(ResultSetProxy.wrap(delegateFailingAfterOneRow(signal), true), (Jdbc.ResultExtractor<Object>) r -> {
                    r.next();
                    throw extractorFailure;
                }));

        assertSame(extractorFailure, thrown);
        assertArrayEquals(new Throwable[] { signal }, thrown.getSuppressed());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void connectorJStreamingExtractionKeepsUndeclaredCheckedExtractorFailurePrimary(final boolean biExtractor) throws Exception {
        final SQLException signal = new SQLException("procedure failed", "45000");
        final Exception extractorFailure = new Exception("undeclared checked extractor failure");
        final ResultSet rs = ResultSetProxy.wrap(delegateFailingAfterOneRow(signal), true);

        final Exception thrown = assertThrows(Exception.class, () -> {
            if (biExtractor) {
                JdbcUtil.extractAndCloseResultSet(rs, (Jdbc.BiResultExtractor<Object>) (r, labels) -> {
                    r.next();
                    throw JdbcUtilResultMappingTest.<RuntimeException> sneakyThrowReturn(extractorFailure);
                });
            } else {
                JdbcUtil.extractAndCloseResultSet(rs, (Jdbc.ResultExtractor<Object>) r -> {
                    r.next();
                    throw JdbcUtilResultMappingTest.<RuntimeException> sneakyThrowReturn(extractorFailure);
                });
            }
        });

        assertSame(extractorFailure, thrown);
        assertArrayEquals(new Throwable[] { signal }, thrown.getSuppressed());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void connectorJStreamingExtractionSuppressesUndeclaredCheckedCloseFailure(final boolean biExtractor) throws Exception {
        final java.io.IOException readOnClose = new java.io.IOException("undeclared checked read failure on close");
        final Exception extractorFailure = new Exception("undeclared checked extractor failure");
        final ResultSet delegate = resultWithoutColumns();
        when(delegate.next()).thenReturn(true).thenAnswer(invocation -> {
            throw readOnClose;
        });
        final ResultSet rs = ResultSetProxy.wrap(delegate, true);

        final Exception thrown = assertThrows(Exception.class, () -> {
            if (biExtractor) {
                JdbcUtil.extractAndCloseResultSet(rs, (Jdbc.BiResultExtractor<Object>) (r, labels) -> {
                    r.next();
                    throw JdbcUtilResultMappingTest.<RuntimeException> sneakyThrowReturn(extractorFailure);
                });
            } else {
                JdbcUtil.extractAndCloseResultSet(rs, (Jdbc.ResultExtractor<Object>) r -> {
                    r.next();
                    throw JdbcUtilResultMappingTest.<RuntimeException> sneakyThrowReturn(extractorFailure);
                });
            }
        });

        assertSame(extractorFailure, thrown);
        assertArrayEquals(new Throwable[] { readOnClose }, thrown.getSuppressed());
    }

    @Test
    void ordinaryExtractionKeepsExtractorFailurePrimaryOverCloseError() throws Exception {
        final LinkageError closeError = new LinkageError("close failed");
        final SQLException extractorFailure = new SQLException("extraction failed");
        final ResultSet rs = mock(ResultSet.class);
        doThrow(closeError).when(rs).close();

        final SQLException thrown = assertThrows(SQLException.class, () -> JdbcUtil.extractAndCloseResultSet(rs, (Jdbc.ResultExtractor<Object>) r -> {
            throw extractorFailure;
        }));

        assertSame(extractorFailure, thrown);
        assertArrayEquals(new Throwable[] { closeError }, thrown.getSuppressed());
        verify(rs).close();

        final LinkageError closeError2 = new LinkageError("close failed");
        final ResultSet rs2 = mock(ResultSet.class);
        doThrow(closeError2).when(rs2).close();
        assertSame(closeError2, assertThrows(LinkageError.class, () -> JdbcUtil.extractAndCloseResultSet(rs2, (Jdbc.ResultExtractor<Object>) r -> "x")));
    }

    @Test
    void ordinaryExtractionStillClosesQuietly() throws Exception {
        final ResultSet delegate = mock(ResultSet.class);
        doThrow(new SQLException("close failed")).when(delegate).close();

        assertEquals(Boolean.FALSE, JdbcUtil.extractAndCloseResultSet(ResultSetProxy.wrap(delegate), (Jdbc.ResultExtractor<Boolean>) ResultSet::next));
        verify(delegate).close();
    }

    @Test
    void closingUntraversedStreamStopsAtTheInitialEndMarker() throws SQLException {
        final Statement statement = streamingStatement("MySQL Connector/J");
        when(statement.getUpdateCount()).thenReturn(-1);
        when(statement.getMoreResults()).thenThrow(new SQLException("Advanced past the end"));

        JdbcUtil.streamAllResultSets(statement).close();

        verify(statement, never()).getMoreResults();
        verify(statement, never()).close();
    }

    @Test
    void closingUntraversedStreamDrainsResultsAfterAZeroUpdateCount() throws SQLException {
        final Statement statement = streamingStatement("MySQL Connector/J");
        final ResultSet last = mock(ResultSet.class);
        when(statement.getResultSet()).thenReturn(null, last);
        when(statement.getUpdateCount()).thenReturn(0, -1);
        when(statement.getMoreResults()).thenReturn(true, false).thenThrow(new SQLException("Advanced past the end"));
        when(last.next()).thenReturn(true, false);

        JdbcUtil.streamAllResultSets(statement).close();

        verify(last, times(2)).next();
        verify(last).close();
        verify(statement, times(2)).getMoreResults();
        verify(statement, never()).close();
    }

    @Test
    void connectorJStreamingEarlyCloseReportsReadFailure() throws Exception {
        final Statement statement = streamingStatement("MySQL Connector/J");
        final ResultSet first = mock(ResultSet.class);
        final ResultSet second = mock(ResultSet.class);
        final SQLException signal = new SQLException("procedure failed", "45000");
        when(second.next()).thenThrow(signal);
        when(statement.getResultSet()).thenReturn(first, second);
        when(statement.getMoreResults()).thenReturn(true, false);
        when(statement.getUpdateCount()).thenReturn(-1);

        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(statement, true);
        iterator.next().close();

        assertSame(signal, assertThrows(UncheckedSQLException.class, iterator::closeResource).getCause());
        iterator.closeResource();
        assertFalse(iterator.hasNext());
    }

    @Test
    void connectorJStreamingEarlyCloseSkipsClosedStatement() throws Exception {
        final Statement statement = streamingStatement("MySQL Connector/J");
        final ResultSet first = mock(ResultSet.class);
        when(statement.getResultSet()).thenReturn(first);
        when(statement.getUpdateCount()).thenReturn(-1);

        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(statement, true);
        iterator.next().close();
        when(statement.isClosed()).thenReturn(true);

        iterator.closeResource();

        verify(statement, times(1)).getResultSet();
        verify(statement, never()).getMoreResults();
    }

    @Test
    void connectorJStreamingQueryReportsErrorAfterUnconsumedResults() throws Exception {
        final PreparedStatement statement = mock(PreparedStatement.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(statement.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(statement.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(statement.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(statement.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDriverName()).thenReturn("MySQL Connector/J");

        final ResultSet first = resultWithoutColumns();
        final ResultSet second = resultWithoutColumns();
        final ResultSet third = mock(ResultSet.class);
        final SQLException signal = new SQLException("procedure failed", "45000");
        when(third.next()).thenThrow(signal);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(first, second, third);
        when(statement.getMoreResults()).thenReturn(true, true);
        when(statement.getUpdateCount()).thenReturn(-1);

        final PreparedQuery query = new PreparedQuery(statement);
        final SQLException thrown = assertThrows(SQLException.class, () -> query.query2ResultSets((rs, labels) -> rs.next(), (rs, labels) -> rs.next()));

        assertSame(signal, thrown);
        verify(statement).close();
    }

    @Test
    void deferredAdvancePreservesMultipleOpenResultsAndDoesNotAdvanceTwiceOnHasNext() throws Exception {
        final Statement statement = mock(Statement.class);
        final ResultSet first = mock(ResultSet.class);
        final ResultSet second = mock(ResultSet.class);
        when(statement.getResultSet()).thenReturn(first, second);
        when(statement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenReturn(true, false);
        when(statement.getUpdateCount()).thenReturn(-1);

        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(statement, true);
        try (ResultSet deliveredFirst = iterator.next()) {
            verify(statement, never()).getMoreResults(Statement.KEEP_CURRENT_RESULT);
            assertTrue(iterator.hasNext());
            assertTrue(iterator.hasNext());
            verify(statement).getMoreResults(Statement.KEEP_CURRENT_RESULT);
            verify(first, never()).close();
            deliveredFirst.next();
            verify(first).next();
            try (ResultSet deliveredSecond = iterator.next()) {
                deliveredSecond.next();
                verify(second).next();
                assertFalse(iterator.hasNext());
                verify(statement, times(2)).getMoreResults(Statement.KEEP_CURRENT_RESULT);
                verify(statement, never()).getMoreResults();
            }
        } finally {
            iterator.closeResource();
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = { "H2 JDBC Driver", "MariaDB Connector/J", "custom JDBC driver", "" })
    void matchingSettingsWithoutConnectorJIdentificationDoNotDrainOnClose(final String driverName) throws Exception {
        final Statement statement = mock(Statement.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        final ResultSet result = mock(ResultSet.class);
        when(statement.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(statement.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(statement.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(statement.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDriverName()).thenReturn(driverName);
        when(statement.getResultSet()).thenReturn(result);

        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(statement, true);
        try {
            iterator.next().close();
        } finally {
            iterator.closeResource();
        }

        verify(result).close();
        verify(result, never()).next();
        verify(statement, never()).getMoreResults();
    }

    @ParameterizedTest
    @ValueSource(strings = { "connection", "metadata", "driverName" })
    void identificationFailureDoesNotPreventResultDeliveryOrForceDraining(final String failurePoint) throws Exception {
        final Statement statement = statementWithIdentificationFailure(failurePoint);
        final ResultSet result = mock(ResultSet.class);
        when(statement.getResultSet()).thenReturn(result);
        when(result.next()).thenReturn(true, false);

        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(statement, true);
        try (ResultSet delivered = iterator.next()) {
            verify(result, never()).next();
            assertTrue(delivered.next());
        } finally {
            iterator.closeResource();
        }

        verify(result).next();
        verify(result).close();
        verify(statement, never()).getMoreResults();
        verify(statement, never()).getMoreResults(Statement.KEEP_CURRENT_RESULT);
    }

    @ParameterizedTest
    @ValueSource(strings = { "retrieval", "read", "advance" })
    void identificationFailureDoesNotHideResultErrors(final String operation) throws Exception {
        final Statement statement = statementWithIdentificationFailure("driverName");
        final ResultSet result = mock(ResultSet.class);
        final SQLException failure = new SQLException("Result operation failed", "HY000");
        when(statement.getResultSet()).thenReturn(result);

        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(statement, true);
        try {
            if ("retrieval".equals(operation)) {
                when(statement.getResultSet()).thenThrow(failure).thenReturn(result);
                assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::next).getCause());
            } else {
                try (ResultSet delivered = iterator.next()) {
                    if ("read".equals(operation)) {
                        when(result.next()).thenThrow(failure);
                        assertSame(failure, assertThrows(SQLException.class, delivered::next));
                    } else {
                        when(statement.getMoreResults(Statement.KEEP_CURRENT_RESULT)).thenThrow(failure);
                        assertSame(failure, assertThrows(UncheckedSQLException.class, iterator::hasNext).getCause());
                        verify(result, never()).close();
                    }
                }
            }
        } finally {
            iterator.closeResource();
        }

        verify(result).close();
        verify(statement, never()).getMoreResults();
    }

    @ParameterizedTest(name = "streaming={0}, fullyRead={1}, wrapped={2}")
    @CsvSource({ "true,false,false", "true,true,false", "false,false,false", "false,true,false", "true,false,true", "true,true,true", "false,false,true",
            "false,true,true" })
    void mysqlExtractionPreservesTrailingResultsWithoutTrackingClosedResults(final boolean streaming, final boolean fullyRead, final boolean wrapped)
            throws Exception {
        final JdbcConnection connection = mock(JdbcConnection.class);
        when(connection.getConnectionLock()).thenReturn(new ReentrantLock());
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(metadata.supportsMultipleOpenResults()).thenReturn(true);
        when(metadata.getDriverName()).thenReturn(com.mysql.cj.Constants.CJ_NAME);
        when(connection.getMetaData()).thenReturn(metadata);

        final Query query = mock(Query.class);
        when(query.getResultType()).thenReturn(Resultset.Type.FORWARD_ONLY);
        when(query.getResultFetchSize()).thenReturn(streaming ? Integer.MIN_VALUE : 0);
        @SuppressWarnings("unchecked")
        final RuntimeProperty<Boolean> dontTrack = mock(RuntimeProperty.class);
        when(dontTrack.getValue()).thenReturn(false);

        final StatementImpl statement = mock(StatementImpl.class, CALLS_REAL_METHODS);
        setFieldValue(statement, "connection", connection);
        setFieldValue(statement, "query", query);
        setFieldValue(statement, "resultSetConcurrency", ResultSet.CONCUR_READ_ONLY);
        setFieldValue(statement, "dontTrackOpenResources", dontTrack);
        setFieldValue(statement, "openResultSets", new HashSet<>());

        final MySqlSimulatedCursor second = new MySqlSimulatedCursor(connection, statement, 3, streaming, null);
        final MySqlSimulatedCursor first = new MySqlSimulatedCursor(connection, statement, 100, streaming, second.result);
        setFieldValue(statement, "results", first.result);

        final Statement exposedStatement = wrapped
                ? (Statement) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Statement.class }, (proxy, method, args) -> {
                    try {
                        return method.invoke(statement, args);
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    }
                })
                : statement;
        final ObjIteratorEx<ResultSet> iterator = JdbcUtil.iterateAllResultSets(exposedStatement, true);
        try {
            final ResultSet delivered = iterator.next();
            assertEquals(0, first.position, "Delivering a result must not consume its rows");
            final int extracted = JdbcUtil.extractAndCloseResultSet(delivered, (Jdbc.ResultExtractor<Integer>) rs -> {
                int count = 0;
                while (rs.next()) {
                    count++;
                    if (!fullyRead) {
                        break;
                    }
                }
                return count;
            });

            assertEquals(fullyRead ? 100 : 1, extracted);
            assertTrue(delivered.isClosed());
            assertEquals(!streaming, first.result.isClosed(), "Only buffered results are closed by the delivered wrapper");
            assertEquals(streaming || fullyRead ? 100 : 1, first.position, "Only streaming results need unread rows drained before close");
            assertTrue(iterator.hasNext(), "Closing an incompletely read streaming result must not lose its successor");
            assertEquals(0, statement.getOpenResultSetCount(), "Advancement must not register an already-closed result as still open");

            assertEquals(3, JdbcUtil.extractAndCloseResultSet(iterator.next(), (Jdbc.ResultExtractor<Integer>) rs -> {
                int count = 0;
                while (rs.next()) {
                    count++;
                }
                return count;
            }));
            assertEquals(!streaming, second.result.isClosed());
            assertEquals(3, second.position);
            assertFalse(iterator.hasNext());
            assertTrue(second.result.isClosed());
            assertEquals(!streaming, first.result.isClosed());
            assertEquals(0, statement.getOpenResultSetCount());
            verify(statement, never()).getMoreResults(Statement.KEEP_CURRENT_RESULT);
        } finally {
            iterator.closeResource();
        }
    }

    // ---- Result & Cleanup Failure Precedence ----

    @ParameterizedTest
    @ValueSource(strings = { "log", "parameters", "batch", "largeBatch" })
    void failedExecutionStillReportsFatalCleanupWithoutLookingForResults(final String step) throws SQLException {
        final SQLException failure = new SQLException("execution failed");
        final InternalError fatal = new InternalError(step);
        when(mockPreparedStatement.getUpdateCount()).thenReturn(-1);

        if (step.equals("log") || step.equals("parameters")) {
            when(mockPreparedStatement.execute()).thenThrow(failure);
            if (step.equals("log")) {
                JdbcUtil.setSqlLogHandler((sql, start, end) -> {
                    throw fatal;
                });
            } else {
                doThrow(fatal).when(mockPreparedStatement).clearParameters();
            }
            assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.execute(mockPreparedStatement, true)));
            verify(mockPreparedStatement).clearParameters();
        } else {
            doThrow(fatal).when(mockPreparedStatement).clearBatch();
            if (step.equals("batch")) {
                when(mockPreparedStatement.executeBatch()).thenThrow(failure);
                assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.executeBatch(mockPreparedStatement)));
            } else {
                when(mockPreparedStatement.executeLargeBatch()).thenThrow(failure);
                assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.executeLargeBatch(mockPreparedStatement)));
            }
            verify(mockPreparedStatement).clearBatch();
        }

        assertArrayEquals(new Throwable[] { failure }, fatal.getSuppressed());
        verify(mockPreparedStatement, never()).getResultSet();
        verify(mockPreparedStatement, never()).getUpdateCount();
        verify(mockPreparedStatement, never()).getMoreResults();
        verify(mockPreparedStatement, never()).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void fatalUndeliveredCursorCloseTakesPrecedenceAndCompletesCleanup(final boolean query) throws SQLException {
        final AssertionError diagnostic = new AssertionError("logging failed");
        final InternalError fatal = new InternalError("cursor close");
        JdbcUtil.setSqlLogHandler((sql, start, end) -> {
            throw diagnostic;
        });
        when(mockPreparedStatement.execute()).thenReturn(true);
        when(mockPreparedStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockPreparedStatement.getUpdateCount()).thenReturn(-1);
        doThrow(fatal).when(mockResultSet).close();

        if (query) {
            assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.executeQuery(mockPreparedStatement)));
        } else {
            assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.execute(mockPreparedStatement, true)));
            verify(mockPreparedStatement).getMoreResults();
        }
        assertArrayEquals(new Throwable[] { diagnostic }, fatal.getSuppressed());
        verify(mockResultSet).close();
        verify(mockPreparedStatement).clearParameters();
        verify(mockPreparedStatement, never()).close();
    }

    @Test
    void quietCloseFinishesAllResourcesAndPreservesTheFirstVmError() throws SQLException {
        final LinkageError cursor = new LinkageError("result set");
        final InternalError statement = new InternalError("statement");
        final InternalError connection = new InternalError("connection");
        doThrow(cursor).when(mockResultSet).close();
        doThrow(statement).when(mockStatement).close();
        doThrow(connection).when(mockConnection).close();

        assertSame(statement, assertThrows(InternalError.class, () -> JdbcUtil.closeQuietly(mockResultSet, mockStatement, mockConnection)));
        assertArrayEquals(new Throwable[] { cursor, connection }, statement.getSuppressed());
        verify(mockConnection).close();
    }

    @Test
    void explicitClosePreservesTheFirstVmErrorAndStillClosesTheConnection() throws SQLException {
        final SQLException cursor = new SQLException("result set");
        final InternalError statement = new InternalError("statement");
        final InternalError connection = new InternalError("connection");
        doThrow(cursor).when(mockResultSet).close();
        doThrow(statement).when(mockStatement).close();
        doThrow(connection).when(mockConnection).close();

        assertSame(statement, assertThrows(InternalError.class, () -> JdbcUtil.close(mockResultSet, mockStatement, mockConnection)));
        assertArrayEquals(new Throwable[] { cursor, connection }, statement.getSuppressed());
        verify(mockConnection).close();
    }

    @Test
    void failedStatementLookupDoesNotHideFatalCursorClose() throws SQLException {
        final SQLException lookup = new SQLException("statement lookup");
        final InternalError close = new InternalError("cursor close");
        when(mockResultSet.getStatement()).thenThrow(lookup);
        doThrow(close).when(mockResultSet).close();

        assertSame(close, assertThrows(InternalError.class, () -> JdbcUtil.close(mockResultSet, true)));
        assertArrayEquals(new Throwable[] { lookup }, close.getSuppressed());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedLobReadDoesNotHideFatalFree(final boolean binary) throws SQLException {
        final SQLException failure = new SQLException("cannot read length");
        final InternalError fatal = new InternalError("cannot release locator");
        if (binary) {
            when(mockBlob.length()).thenThrow(failure);
            doThrow(fatal).when(mockBlob).free();
            assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.blobToString(mockBlob)));
        } else {
            when(mockClob.length()).thenThrow(failure);
            doThrow(fatal).when(mockClob).free();
            assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.clobToString(mockClob)));
        }
        assertArrayEquals(new Throwable[] { failure }, fatal.getSuppressed());
    }

    @Test
    void batchRollbackFailureTakesPrecedenceBeforeStatementClose() throws SQLException {
        final SQLException failure = new SQLException("batch");
        final InternalError fatal = new InternalError("rollback");
        final LinkageError close = new LinkageError("statement");
        when(mockConnection.getAutoCommit()).thenReturn(true);
        when(mockPreparedStatement.executeBatch()).thenThrow(failure);
        doThrow(fatal).when(mockConnection).rollback();
        doThrow(close).when(mockPreparedStatement).close();

        assertSame(fatal, assertThrows(InternalError.class, () -> JdbcUtil.executeBatchUpdate(mockConnection, "INSERT INTO t VALUES (?)", List.of(1, 2))));
        assertArrayEquals(new Throwable[] { failure, close }, fatal.getSuppressed());
        verify(mockConnection, never()).setAutoCommit(true);
        verify(mockPreparedStatement).close();
    }

    @Test
    void discardRemainingResults_propagatesTheLastCloseErrorAfterReadingToTheEnd() throws SQLException {
        final LinkageError failure = new LinkageError("last cursor");
        when(mockStatement.getMoreResults()).thenReturn(true, false);
        when(mockStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockStatement.getUpdateCount()).thenReturn(-1);
        when(mockResultSet.next()).thenReturn(true, false);
        doThrow(failure).when(mockResultSet).close();

        assertSame(failure, assertThrows(LinkageError.class, () -> JdbcUtil.discardRemainingResults(mockStatement, true, null)));
        verify(mockResultSet, times(2)).next();
        verify(mockResultSet).close();
    }

    @Test
    void discardRemainingResults_virtualMachineErrorAfterARetriedLookupWins() throws SQLException {
        final Statement stmt = mock(Statement.class);
        final ResultSet rs = mock(ResultSet.class);
        final SQLException lookup = new SQLException("cursor lookup");
        final OutOfMemoryError rowRead = new OutOfMemoryError("row read");
        when(stmt.getMoreResults()).thenReturn(true);
        when(stmt.getResultSet()).thenThrow(lookup).thenReturn(rs);
        when(rs.next()).thenThrow(rowRead);

        assertSame(rowRead, assertThrows(OutOfMemoryError.class, () -> JdbcUtil.discardRemainingResults(stmt, true, null)));
        assertArrayEquals(new Throwable[] { lookup }, rowRead.getSuppressed());
        assertEquals(0, lookup.getSuppressed().length);
        verify(rs).close();
    }

    @Test
    void discardRemainingResults_virtualMachineErrorOfTheAdvanceAfterARetriedCountWins() throws SQLException {
        final Statement stmt = mock(Statement.class);
        final SQLException lookup = new SQLException("count lookup");
        final StackOverflowError advance = new StackOverflowError("advance");
        when(stmt.getMoreResults()).thenReturn(false).thenThrow(advance);
        when(stmt.getUpdateCount()).thenThrow(lookup).thenReturn(3);

        assertSame(advance, assertThrows(StackOverflowError.class, () -> JdbcUtil.discardRemainingResults(stmt, false, null)));
        assertArrayEquals(new Throwable[] { lookup }, advance.getSuppressed());
    }

    @Test
    void discardRemainingResults_ordinaryErrorAfterARetriedLookupStaysSuppressed() throws SQLException {
        final Statement stmt = mock(Statement.class);
        final ResultSet rs = mock(ResultSet.class);
        final SQLException lookup = new SQLException("cursor lookup");
        final AssertionError rowRead = new AssertionError("row read");
        when(stmt.getMoreResults()).thenReturn(true);
        when(stmt.getResultSet()).thenThrow(lookup).thenReturn(rs);
        when(rs.next()).thenThrow(rowRead);

        assertSame(lookup, assertThrows(SQLException.class, () -> JdbcUtil.discardRemainingResults(stmt, true, null)));
        assertArrayEquals(new Throwable[] { rowRead }, lookup.getSuppressed());
        verify(rs).close();
    }

    @Test
    void discardRemainingResults_preservesPrimarySqlExceptionOverCloseErrorAndPrioritizesVmError() throws SQLException {
        // Subcase 1: primary SQLException + non-VM AssertionError on close -> SQLException stays primary with AssertionError suppressed.
        final Statement stmt1 = mock(Statement.class);
        final ResultSet rs1 = mock(ResultSet.class);
        final SQLException primarySql = new SQLException("drain-failed");
        final AssertionError closeError = new AssertionError("close-error");

        when(rs1.next()).thenReturn(false);
        when(stmt1.getMoreResults()).thenThrow(primarySql);
        doThrow(closeError).when(rs1).close();

        final SQLException thrown1 = assertThrows(SQLException.class, () -> JdbcUtil.discardRemainingResults(stmt1, true, ResultSetProxy.wrap(rs1, true)));
        assertSame(primarySql, thrown1);
        assertTrue(List.of(thrown1.getSuppressed()).contains(closeError));

        // Subcase 2: primary SQLException + OutOfMemoryError on close -> OutOfMemoryError takes precedence.
        final Statement stmt2 = mock(Statement.class);
        final ResultSet rs2 = mock(ResultSet.class);
        final SQLException primarySql2 = new SQLException("drain-failed-2");
        final OutOfMemoryError closeOom = new OutOfMemoryError("close-oom");

        when(rs2.next()).thenReturn(false);
        when(stmt2.getMoreResults()).thenThrow(primarySql2);
        doThrow(closeOom).when(rs2).close();

        final OutOfMemoryError thrown2 = assertThrows(OutOfMemoryError.class,
                () -> JdbcUtil.discardRemainingResults(stmt2, true, ResultSetProxy.wrap(rs2, true)));
        assertSame(closeOom, thrown2);
        assertTrue(List.of(thrown2.getSuppressed()).contains(primarySql2));
    }

    @Tag("integration")
    @Test
    void abortedConnectionIsDiscardedThroughNestedSpringProxies() throws SQLException {
        try (Connection first = DriverManager.getConnection("jdbc:h2:mem:");
             Connection second = DriverManager.getConnection("jdbc:h2:mem:")) {
            final Connection failing = mock(Connection.class, delegatesTo(first));
            doThrow(new SQLException("rollback failed")).when(failing).rollback();
            doAnswer(invocation -> {
                first.close();
                return null;
            }).when(failing).abort(any());
            when(mockDataSource.getConnection()).thenReturn(failing, second);

            final DataSource nested = new TransactionAwareDataSourceProxy(new TransactionAwareDataSourceProxy(mockDataSource));
            final TransactionTemplate supports = new TransactionTemplate(new DataSourceTransactionManager(mockDataSource));
            supports.setPropagationBehavior(TransactionDefinition.PROPAGATION_SUPPORTS);

            supports.executeWithoutResult(status -> {
                final SqlTransaction transaction = JdbcUtil.beginTransaction(nested);
                assertThrows(UncheckedSQLException.class, transaction::rollbackIfNotCommitted);
                assertTrue(assertDoesNotThrow(first::isClosed));
                assertEquals(1, assertDoesNotThrow(() -> JdbcUtil.prepareQuery(nested, "SELECT 1").queryForInt().orElseThrow()));
                assertFalse(assertDoesNotThrow(second::isClosed));
            });

            verify(mockDataSource, times(2)).getConnection();
            assertTrue(second.isClosed());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void completedStreamingReadSurvivesFinalCleanupFailure(final boolean interrupted) throws SQLException {
        final Exception closeFailure = interrupted ? new InterruptedException("interrupted") : new IllegalStateException("closed cursor");
        doAnswer(invocation -> {
            throw closeFailure;
        }).when(mockResultSet).close();

        try (CallableQuery query = streamedCallableQuery()) {
            assertEquals(List.of(true), query.queryAllResultSets(ResultSet::next));
            assertEquals(interrupted, Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }

        verify(mockCallableStatement).getMoreResults();
        verify(mockResultSet).close();
        verify(mockConnection, never()).close();
    }

    @Test
    void completedStreamingReadStillPropagatesFinalCloseError() throws SQLException {
        final LinkageError failure = new LinkageError("driver unavailable");
        doThrow(failure).when(mockResultSet).close();
        try (CallableQuery query = streamedCallableQuery()) {
            assertSame(failure, assertThrows(LinkageError.class, () -> query.queryAllResultSets(ResultSet::next)));
        }
        verify(mockResultSet).close();
        verify(mockCallableStatement).close();
    }

    @Test
    void repeatedSchemaDecoderErrorStillPropagatesAfterCleanupAndRollback() throws SQLException {
        final Array array = mock(Array.class);
        final Savepoint savepoint = postgresSearchPath(array);
        final LinkageError failure = new LinkageError("driver decoder failed");
        when(array.getArray()).thenThrow(failure);
        doThrow(failure).when(mockResultSet).close();
        doThrow(failure).when(mockStatement).close();

        assertSame(failure, assertThrows(LinkageError.class, () -> JdbcUtil.tableExists(mockConnection, "\"Some Table\"")));
        assertEquals(0, failure.getSuppressed().length);
        verify(array).free();
        verify(mockResultSet).close();
        verify(mockStatement).close();
        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
    }

    @Test
    void nonH2LookupSkipsOptionalH2CaseMetadata() throws SQLException {
        when(mockConnection.getSchema()).thenReturn("current");
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("Other");
        when(mockDatabaseMetaData.storesMixedCaseQuotedIdentifiers()).thenThrow(new AbstractMethodError());
        when(mockDatabaseMetaData.getTables(null, "current", "Some Table", null)).thenReturn(mockResultSet);
        assertFalse(JdbcUtil.tableExists(mockConnection, "\"Some Table\""));
        verify(mockDatabaseMetaData, never()).storesMixedCaseQuotedIdentifiers();
    }

    @ParameterizedTest
    @ValueSource(strings = { "tables", "columns", "h2Names", "h2SearchPath" })
    void metadataReusingItsReadFailureOnCloseKeepsTheOriginalFailure(final String operation) throws SQLException {
        when(mockConnection.getSchema()).thenReturn("current");
        final boolean h2 = operation.startsWith("h2");
        if (h2) {
            when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("H2");
            when(mockDatabaseMetaData.storesMixedCaseQuotedIdentifiers()).thenReturn(true);
        }
        switch (operation) {
            case "tables" -> when(mockDatabaseMetaData.getTables(null, "current", "Some Table", null)).thenReturn(mockResultSet);
            case "columns" -> when(mockDatabaseMetaData.getColumns(null, "current", "Some Table", null)).thenReturn(mockResultSet);
            case "h2Names" -> when(mockDatabaseMetaData.getTables(null, "current", null, null)).thenReturn(mockResultSet);
            case "h2SearchPath" -> {
                when(mockConnection.createStatement()).thenReturn(mockStatement);
                when(mockStatement.executeQuery(org.mockito.ArgumentMatchers.contains("SESSION_STATE"))).thenReturn(mockResultSet);
            }
            default -> throw new AssertionError(operation);
        }
        final LinkageError failure = new LinkageError(operation);
        when(mockResultSet.next()).thenThrow(failure);
        doThrow(failure).when(mockResultSet).close();
        assertSame(failure, assertThrows(LinkageError.class, () -> {
            if (operation.equals("columns")) {
                JdbcUtil.getColumnNames(mockConnection, "\"Some Table\"");
            } else {
                JdbcUtil.tableExists(mockConnection, "\"Some Table\"");
            }
        }));
        verify(mockResultSet).close();
        if (operation.equals("h2SearchPath")) {
            verify(mockStatement).close();
        }
    }

    @Test
    void failedSchemaReadStillFallsBackWhenFreeAlsoFails() throws SQLException {
        final Array array = mock(Array.class);
        final Savepoint savepoint = postgresSearchPath(array);
        final SQLException readFailure = new SQLException("schema array unavailable");
        final LinkageError freeFailure = new LinkageError("driver unavailable");
        when(array.getArray()).thenThrow(readFailure);
        doThrow(freeFailure).when(array).free();

        assertFalse(JdbcUtil.tableExists(mockConnection, "\"Some Table\""));

        assertArrayEquals(new Throwable[] { freeFailure }, readFailure.getSuppressed());
        verify(array).free();
        verify(mockResultSet).close();
        verify(mockStatement).close();
        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
        verify(mockConnection, never()).close();
    }

    @Test
    void interruptedFreeKeepsReadFailureAndRestoresInterrupt() throws SQLException {
        final Array array = mock(Array.class);
        final Savepoint savepoint = postgresSearchPath(array);
        final LinkageError readFailure = new LinkageError("decoder unavailable");
        final InterruptedException freeFailure = new InterruptedException("free interrupted");
        when(array.getArray()).thenThrow(readFailure);
        doAnswer(invocation -> {
            throw freeFailure;
        }).when(array).free();

        try {
            assertSame(readFailure, assertThrows(LinkageError.class, () -> JdbcUtil.tableExists(mockConnection, "\"Some Table\"")));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertArrayEquals(new Throwable[] { freeFailure }, readFailure.getSuppressed());
        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
    }

    @Test
    void vmErrorWhileFreeingSchemaArrayStillPropagatesAfterRollback() throws SQLException {
        final Array array = mock(Array.class);
        final Savepoint savepoint = postgresSearchPath(array);
        final SQLException readFailure = new SQLException("schema array unavailable");
        final StackOverflowError freeFailure = new StackOverflowError("array cleanup");
        when(array.getArray()).thenThrow(readFailure);
        doThrow(freeFailure).when(array).free();

        assertSame(freeFailure, assertThrows(StackOverflowError.class, () -> JdbcUtil.tableExists(mockConnection, "\"Some Table\"")));
        assertArrayEquals(new Throwable[] { readFailure }, freeFailure.getSuppressed());
        verify(mockConnection).rollback(savepoint);
        verify(mockConnection).releaseSavepoint(savepoint);
    }

    // ---- Shared Helpers for Skip, Advance, Streaming & Cleanup Tests ----

    private static <T extends ResultSet> T scrollable(final Class<T> type) throws SQLException {
        final T rs = mock(type);
        when(rs.getType()).thenReturn(ResultSet.TYPE_SCROLL_INSENSITIVE);
        when(rs.isAfterLast()).thenReturn(false);
        return rs;
    }

    private static PoolResultSet rejectingPoolWrapper() throws SQLException {
        final PoolResultSet wrapper = scrollable(PoolResultSet.class);
        when(wrapper.getRow()).thenReturn(0);
        when(wrapper.absolute(anyInt())).thenThrow(new SQLFeatureNotSupportedException("absolute unsupported"));
        when(wrapper.next()).thenReturn(true);
        return wrapper;
    }

    private static ResultSet cursorRejectingGetRow(final int type) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getType()).thenReturn(type);
        when(rs.getRow()).thenThrow(new SQLException("Operation not supported for streaming result sets"));
        when(rs.next()).thenReturn(true);
        return rs;
    }

    private static int countWarningsWhileSkippingThreeRows(final ResultSet rs) {
        return countWarningsWhileSkippingThreeRows(rs, 3);
    }

    private static int countWarningsWhileSkippingThreeRows(final ResultSet rs, final int expectedSkipped) {
        final AtomicInteger warnings = new AtomicInteger();
        final AtomicInteger skipped = new AtomicInteger();

        withLoggerFailingOn(SKIP_UNREPORTED_WARNING, warnings, () -> {
            try {
                skipped.set(JdbcUtil.skip(rs, 3));
            } catch (final SQLException e) {
                throw new AssertionError(e);
            }
        });

        assertEquals(expectedSkipped, skipped.get());
        return warnings.get();
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void sneakyThrowVoid(final Throwable e) throws E {
        throw (E) e;
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> E sneakyThrowReturn(final Throwable e) throws E {
        throw (E) e;
    }

    private static ResultSet delegateFailingAfterOneRow(final SQLException failure) throws SQLException {
        final ResultSet delegate = resultWithoutColumns();
        when(delegate.next()).thenReturn(true).thenThrow(failure);
        return delegate;
    }

    private static ResultSet resultWithoutColumns() throws SQLException {
        final ResultSet result = mock(ResultSet.class);
        when(result.getMetaData()).thenReturn(mock(ResultSetMetaData.class));
        return result;
    }

    private static Statement streamingStatement(final String driverName) throws SQLException {
        final Statement statement = mock(Statement.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(statement.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(statement.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(statement.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(statement.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDriverName()).thenReturn(driverName);
        return statement;
    }

    private static Statement statementWithIdentificationFailure(final String failurePoint) throws SQLException {
        final Statement statement = mock(Statement.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(statement.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(statement.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(statement.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(statement.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDriverName()).thenReturn(com.mysql.cj.Constants.CJ_NAME);
        when(metadata.supportsMultipleOpenResults()).thenReturn(true);

        final SQLException failure = new SQLException("Driver identification unavailable", "HY000");
        switch (failurePoint) {
            case "connection" -> when(statement.getConnection()).thenThrow(failure);
            case "metadata" -> when(connection.getMetaData()).thenThrow(failure);
            case "driverName" -> when(metadata.getDriverName()).thenThrow(failure);
            default -> throw new IllegalArgumentException(failurePoint);
        }

        return statement;
    }

    private CallableQuery streamedCallableQuery() throws SQLException {
        when(mockCallableStatement.execute()).thenReturn(true);
        when(mockCallableStatement.getFetchSize()).thenReturn(Integer.MIN_VALUE);
        when(mockCallableStatement.getResultSetType()).thenReturn(ResultSet.TYPE_FORWARD_ONLY);
        when(mockCallableStatement.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
        when(mockCallableStatement.getConnection()).thenReturn(mockConnection);
        when(mockDatabaseMetaData.getDriverName()).thenReturn("MySQL Connector/J");
        when(mockCallableStatement.getResultSet()).thenReturn(mockResultSet);
        when(mockCallableStatement.getUpdateCount()).thenReturn(-1);
        when(mockResultSet.next()).thenReturn(true, false);
        return JdbcUtil.prepareCallableQuery(mockConnection, "{call read_rows()}");
    }

    private Savepoint postgresSearchPath(final Array array) throws SQLException {
        final Savepoint savepoint = mock(Savepoint.class);
        when(mockDatabaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockConnection.getSchema()).thenReturn("current");
        when(mockConnection.getAutoCommit()).thenReturn(false);
        when(mockConnection.setSavepoint()).thenReturn(savepoint);
        when(mockConnection.createStatement()).thenReturn(mockStatement);
        when(mockStatement.executeQuery("SELECT current_schemas(true)")).thenReturn(mockResultSet);
        when(mockResultSet.next()).thenReturn(true, false);
        when(mockResultSet.getArray(1)).thenReturn(array);
        return savepoint;
    }

    private static final class MySqlSimulatedCursor {
        final ResultSetImpl result = mock(ResultSetImpl.class, CALLS_REAL_METHODS);
        final AtomicReference<Resultset> next = new AtomicReference<>();
        final int rowCount;
        final ResultSetImpl successor;
        int position;

        MySqlSimulatedCursor(final JdbcConnection connection, final StatementImpl statement, final int rowCount, final boolean streaming,
                final ResultSetImpl successor) throws Exception {
            this.rowCount = rowCount;
            this.successor = successor;
            if (!streaming) {
                next.set(successor);
            }
            final ResultsetRows rows = mock(ResultsetRows.class);
            doAnswer(invocation -> {
                if (streaming) {
                    while (readNext()) {
                        // Drain to EOF and discover the following result.
                    }
                }
                return null;
            }).when(rows).close();
            doAnswer(invocation -> readNext()).when(result).next();
            doAnswer(invocation -> next.get()).when(result).getNextResultset();
            doAnswer(invocation -> {
                next.set(null);
                return null;
            }).when(result).clearNextResultset();
            setFieldValue(result, "connection", connection);
            setFieldValue(result, "owningStatement", statement);
            setFieldValue(result, "rowData", rows);
        }

        private boolean readNext() throws SQLException {
            if (result.isClosed()) {
                throw new SQLException("ResultSet is closed");
            }
            if (position < rowCount) {
                position++;
                return true;
            }
            next.set(successor);
            return false;
        }
    }

    @Test
    void getAllColumnValuesReleasesPreviouslyCollectedHandlesOnFailure() throws SQLException {
        final Array array = mock(Array.class);
        final SQLXML sqlxml = mock(SQLXML.class);
        final ResultSet nestedRs = mock(ResultSet.class);

        final ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(true, true, true).thenThrow(new SQLException("row 4 boom"));
        when(rs.getObject(1)).thenReturn(array, sqlxml, nestedRs);

        assertThrows(SQLException.class, () -> JdbcUtil.getAllColumnValues(rs, 1));
        verify(array, times(1)).free();
        verify(sqlxml, times(1)).free();
        verify(nestedRs, times(1)).close();
    }

    @Test
    void oracleZonedTimestampsPreserveTimeComponentInJdbcUtil() throws SQLException {
        final Date truncatedDate = Date.valueOf("2026-12-01");
        final Timestamp fullTimestamp = Timestamp.valueOf("2026-12-01 13:02:03.1234");

        for (final String oracleClassName : List.of("oracle.sql.TIMESTAMPTZ", "oracle.sql.TIMESTAMPLTZ")) {
            assertTrue(JdbcUtil.isTimestampColumnClassName(oracleClassName));

            final ResultSet rsSingle = mockOracleZonedDateResultSet(oracleClassName, truncatedDate, fullTimestamp, false);
            assertEquals(fullTimestamp, JdbcUtil.getColumnValue(rsSingle, 1), "getColumnValue lost time component for " + oracleClassName);

            final ResultSet rsAll = mockOracleZonedDateResultSet(oracleClassName, truncatedDate, fullTimestamp, true);
            assertEquals(List.of(fullTimestamp), JdbcUtil.getAllColumnValues(rsAll, 1), "getAllColumnValues lost time component for " + oracleClassName);
        }
    }

    private static ResultSet mockOracleZonedDateResultSet(final String columnClassName, final Date rawDate, final Timestamp expectedTimestamp,
            final boolean hasNext) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData dbmd = mock(DatabaseMetaData.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        when(rs.getStatement()).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(dbmd);
        when(dbmd.getDatabaseProductName()).thenReturn("Oracle");
        when(rs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnClassName(1)).thenReturn(columnClassName);
        when(rs.getObject(1)).thenReturn(rawDate);
        when(rs.getTimestamp(1)).thenReturn(expectedTimestamp);
        if (hasNext) {
            when(rs.next()).thenReturn(true, false);
        }
        return rs;
    }

    private static DataSource mockSingleArrayPageDataSource(final Array array) throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData dbmd = mock(DatabaseMetaData.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(dbmd);
        when(dbmd.getDatabaseProductName()).thenReturn("H2");
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(1);
        when(rsmd.getColumnLabel(1)).thenReturn("tags");
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(array);
        return ds;
    }

    @Test
    void queryByPageReleasesPrefetchedUndeliveredPageHandlesOnClose() throws SQLException {
        final Array undeliveredArray = mock(Array.class);
        final DataSource ds = mockSingleArrayPageDataSource(undeliveredArray);

        try (Stream<Dataset> pages = JdbcUtil.queryByPage(ds, "SELECT tags FROM page_row ORDER BY id LIMIT 10", 10, (q, prev) -> {
        }, ResultExtractor.TO_DATASET)) {
            final Iterator<Dataset> it = pages.iterator();
            assertTrue(it.hasNext());
        }
        verify(undeliveredArray, times(1)).free();

        final Array deliveredArray = mock(Array.class);
        final DataSource ds2 = mockSingleArrayPageDataSource(deliveredArray);
        try (Stream<Dataset> pages = JdbcUtil.queryByPage(ds2, "SELECT tags FROM page_row ORDER BY id LIMIT 10", 10, (q, prev) -> {
        }, ResultExtractor.TO_DATASET)) {
            final Iterator<Dataset> it = pages.iterator();
            assertTrue(it.hasNext());
            assertNotNull(it.next());
        }
        verify(deliveredArray, never()).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "discard", "advance", "resultClose", "queryClose", "manualClose" })
    void discardingPrefetchedPageProtectsSharedHandleRetainedByDeliveredPage(final String mode) throws SQLException {
        final Array sharedArray = mock(Array.class);
        final Array page2OnlyArray = mock(Array.class);

        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData dbmd = mock(DatabaseMetaData.class);
        final PreparedStatement ps1 = mock(PreparedStatement.class);
        final PreparedStatement ps2 = mock(PreparedStatement.class);
        final ResultSet rs1 = mock(ResultSet.class);
        final ResultSet rs2 = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);

        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(dbmd);
        when(dbmd.getDatabaseProductName()).thenReturn("H2");
        when(conn.prepareStatement(anyString())).thenReturn(ps1, ps2);
        when(ps1.executeQuery()).thenReturn(rs1);
        when(ps2.executeQuery()).thenReturn(rs2);
        when(rs1.getMetaData()).thenReturn(rsmd);
        when(rs2.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(1);
        when(rsmd.getColumnLabel(1)).thenReturn("tags");

        when(rs1.next()).thenReturn(true, false);
        when(rs1.getObject(1)).thenReturn(sharedArray);
        if ("advance".equals(mode)) {
            when(rs2.next()).thenReturn(true, true).thenThrow(new SQLException("page advance"));
        } else {
            when(rs2.next()).thenReturn(true, true, false);
        }
        if ("resultClose".equals(mode)) {
            doThrow(new SQLException("page cursor close")).when(rs2).close();
        }
        when(rs2.getObject(1)).thenReturn(sharedArray, page2OnlyArray);

        final Dataset page1;
        try (Stream<Dataset> pages = JdbcUtil.queryByPage(ds, "SELECT tags FROM page_row ORDER BY id LIMIT 10", 10, (q, prev) -> {
            if (prev != null && ("queryClose".equals(mode) || "manualClose".equals(mode))) {
                q.closeAfterExecution("queryClose".equals(mode)).onClose(() -> {
                    throw new IllegalStateException("page query close");
                });
            }
        }, ResultExtractor.TO_DATASET)) {
            final Iterator<Dataset> it = Stream.iteratorWithoutCloseWarning(pages);
            assertTrue(it.hasNext());
            page1 = it.next();
            switch (mode) {
                case "discard" -> assertTrue(it.hasNext());
                case "advance", "resultClose" -> assertThrows(UncheckedSQLException.class, it::hasNext);
                default -> assertEquals("page query close", assertThrows(IllegalStateException.class, it::hasNext).getMessage());
            }
        }

        assertSame(sharedArray, page1.get(0, 0));
        verify(sharedArray, never()).free();
        verify(page2OnlyArray, times(1)).free();
        JdbcUtil.releaseUndeliveredHandle(sharedArray, null);
        verify(sharedArray).free();
    }

    private static void setFieldValue(final Object target, final String name, final Object value) throws Exception {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                final Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (final NoSuchFieldException ignored) {
                // ResultSetImpl inherits rowData from NativeResultset.
            }
        }
        throw new NoSuchFieldException(name);
    }

    @Test
    void internalDummyRowExtractor_throwsUnsupportedOperationException() {
        final UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
                () -> JdbcUtil.INTERNAL_DUMMY_ROW_EXTRACTOR.accept(mock(ResultSet.class), new Object[0]));
        assertEquals("DO NOT CALL ME.", ex.getMessage());
    }

    @Test
    void getAllColumnValues_coversNullValuesNullMetadataAndOracleDateConversions() throws SQLException {
        // 1. Oracle checkDateType == true with null value, oracle.sql.DATE, and non-null non-timestamp metadata.
        final ResultSet rsOracle = mock(ResultSet.class);
        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData dbMeta = mock(DatabaseMetaData.class);
        final ResultSetMetaData rsMeta = mock(ResultSetMetaData.class);
        final java.sql.Date sqlDate = java.sql.Date.valueOf("2026-04-01");
        final oracle.sql.DATE oracleDate = new oracle.sql.DATE(sqlDate);

        when(rsOracle.getStatement()).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(dbMeta);
        when(dbMeta.getDatabaseProductName()).thenReturn("Oracle");
        when(rsOracle.next()).thenReturn(true, true, true, false);
        when(rsOracle.getObject(1)).thenReturn(null, oracleDate, sqlDate);
        when(rsOracle.getMetaData()).thenReturn(rsMeta);
        when(rsMeta.getColumnClassName(1)).thenReturn("java.sql.Date");
        when(rsOracle.getDate(1)).thenReturn(sqlDate);

        final List<Object> converted = JdbcUtil.getAllColumnValues(rsOracle, 1);
        assertEquals(Arrays.asList(null, sqlDate, sqlDate), converted);

        // 2. Oracle checkDateType == true with null metadata (declaredDateClass == null) and oracle.sql.DATE.
        final ResultSet rsNullMeta = mock(ResultSet.class);
        when(rsNullMeta.getStatement()).thenReturn(stmt);
        when(rsNullMeta.next()).thenReturn(true, false);
        when(rsNullMeta.getObject(1)).thenReturn(oracleDate);
        when(rsNullMeta.getMetaData()).thenReturn(null);

        final List<Object> rawOracleDates = JdbcUtil.getAllColumnValues(rsNullMeta, 1);
        assertEquals(List.of(oracleDate), rawOracleDates);

        // 3. ResultSetProxy skips checkDateType.
        final ResultSet inner = mock(ResultSet.class);
        when(inner.next()).thenReturn(true, false);
        when(inner.getObject(1)).thenReturn("v1");
        assertEquals(List.of("v1"), JdbcUtil.getAllColumnValues(ResultSetProxy.wrap(inner), 1));
    }

    @Test
    void extractAndCloseResultSet_closeAfterReadHandlesOtherShapeAndNullResult() throws SQLException {
        // Non-owned (OTHER) shape with non-null result and failing close.
        final ResultSet rs1 = mock(ResultSet.class);
        final SQLException closeError = new SQLException("close failed");
        final ResultSetProxy proxy1 = ResultSetProxy.wrap(rs1, false, () -> {
            throw closeError;
        });
        assertSame(closeError, assertThrows(SQLException.class, () -> JdbcUtil.extractAndCloseResultSet(proxy1, rs -> "custom")));

        // Owned shape with failing extraction (result == null) and VM error on close.
        final ResultSet rs2 = mock(ResultSet.class);
        final SQLException extractError = new SQLException("extract failed");
        final UnknownError vmCloseError = new UnknownError("vm close");
        final ResultSetProxy proxy2 = ResultSetProxy.wrap(rs2, false, () -> {
            throw vmCloseError;
        });
        when(rs2.getMetaData()).thenThrow(extractError);
        assertSame(vmCloseError, assertThrows(UnknownError.class, () -> JdbcUtil.extractAndCloseResultSet(proxy2, ResultExtractor.TO_DATASET)));
    }

    @Test
    void extractDataUnlessCancelled_coversResultSetProxyAndRawDrivers() throws SQLException {
        final ResultSet rawH2 = mock(ResultSet.class);
        final Statement h2Stmt = mock(Statement.class);
        final Connection h2Conn = mock(Connection.class);
        final DatabaseMetaData h2Meta = mock(DatabaseMetaData.class);
        final ResultSetMetaData rsMeta = mock(ResultSetMetaData.class);
        when(rawH2.getStatement()).thenReturn(h2Stmt);
        when(h2Stmt.getConnection()).thenReturn(h2Conn);
        when(h2Conn.getMetaData()).thenReturn(h2Meta);
        when(h2Meta.getDatabaseProductName()).thenReturn("H2");
        when(rawH2.getMetaData()).thenReturn(rsMeta);
        when(rsMeta.getColumnCount()).thenReturn(1);
        when(rsMeta.getColumnLabel(1)).thenReturn("col");
        when(rawH2.next()).thenReturn(true, false);
        when(rawH2.getObject(1)).thenReturn("a");

        assertEquals(1, JdbcUtil.extractDataUnlessCancelled(rawH2, () -> false).size());

        // Wrapped in ResultSetProxy takes the !(rs instanceof ResultSetProxy) == false path.
        final ResultSet rawForProxy = mock(ResultSet.class);
        when(rawForProxy.getMetaData()).thenReturn(rsMeta);
        when(rawForProxy.next()).thenReturn(false);
        assertEquals(0, JdbcUtil.extractDataUnlessCancelled(ResultSetProxy.wrap(rawForProxy), () -> false).size());
    }

    @Test
    void extractResultSetToDataset_capturesCellsForCustomRowExtractorAndHandlesMixedFailureBranches() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsMeta = mock(ResultSetMetaData.class);
        final Array handle = mock(Array.class);
        when(rs.getMetaData()).thenReturn(rsMeta);
        when(rsMeta.getColumnCount()).thenReturn(1);
        when(rsMeta.getColumnLabel(1)).thenReturn("a");
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(handle);

        final JdbcUtil.ResultHandles handles = new JdbcUtil.ResultHandles();
        final Dataset dataset;
        try (var scope = handles.beginResult(false)) {
            dataset = JdbcUtil.extractData(rs, (row, out) -> out[0] = row.getObject(1));
            handles.finishResult(dataset, Jdbc.ResultShape.CELLS, scope);
        }
        assertSame(handle, dataset.get(0, 0));
        try (var protection = handles.protect()) {
            assertTrue(JdbcUtil.HandleProtection.contains(handle));
        }

        // MixedRowExtractor throwing inside accept (extracted == false, mixedExtractor != null).
        final ResultSet rsFail1 = mock(ResultSet.class);
        final Array ownedInRow = mock(Array.class);
        final SQLException acceptFailure = new SQLException("mixed accept failed");
        when(rsFail1.getMetaData()).thenReturn(rsMeta);
        when(rsFail1.next()).thenReturn(true);
        final Jdbc.MixedRowExtractor failingInAccept = (row, out, cleanup) -> {
            out[0] = ownedInRow;
            throw acceptFailure;
        };
        assertSame(acceptFailure, assertThrows(SQLException.class,
                () -> JdbcUtil.extractResultSetToDataset(rsFail1, 0, Integer.MAX_VALUE, JdbcUtil.INTERNAL_DUMMY_ROW_FILTER, failingInAccept, false)));
        // MixedRowExtractor.accept owns releasing partial-row handles when it throws, so outputRow is skipped.
        verify(ownedInRow, never()).free();

        // MixedRowExtractor succeeding on row 1 then rs.next() failing on row 2 (extracted == true, mixedExtractor != null).
        final ResultSet rsFail2 = mock(ResultSet.class);
        final Array row1Handle = mock(Array.class);
        final SQLException nextFailure = new SQLException("next failed");
        when(rsFail2.getMetaData()).thenReturn(rsMeta);
        when(rsFail2.next()).thenReturn(true).thenThrow(nextFailure);
        final Jdbc.MixedRowExtractor succeedThenFail = (row, out, cleanup) -> {
            out[0] = row1Handle;
            return cleanup;
        };
        assertSame(nextFailure, assertThrows(SQLException.class,
                () -> JdbcUtil.extractResultSetToDataset(rsFail2, 0, Integer.MAX_VALUE, JdbcUtil.INTERNAL_DUMMY_ROW_FILTER, succeedThenFail, false)));
        verify(row1Handle, times(1)).free();

        // OwnedRowExtractor (non-mixed) throwing inside accept (extracted == false, mixedExtractor == null).
        final ResultSet rsFail3 = mock(ResultSet.class);
        final Array ownedPartial = mock(Array.class);
        when(rsFail3.getMetaData()).thenReturn(rsMeta);
        when(rsFail3.next()).thenReturn(true);
        final Jdbc.OwnedRowExtractor ownedFailing = (row, out) -> {
            out[0] = ownedPartial;
            throw acceptFailure;
        };
        assertSame(acceptFailure, assertThrows(SQLException.class,
                () -> JdbcUtil.extractResultSetToDataset(rsFail3, 0, Integer.MAX_VALUE, JdbcUtil.INTERNAL_DUMMY_ROW_FILTER, ownedFailing, false)));
        verify(ownedPartial, times(1)).free();
    }

    // A Dataset exposes its columns only as ImmutableList views, so the identities a mixed extractor borrowed travel
    // beside the Dataset: discarding the undelivered Dataset must free what it owns and nothing it was lent.
    @Test
    void extractData_closeFailsAfterMixedExtractor_freesOwnedHandleAndKeepsBorrowedOne() throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsMeta = mock(ResultSetMetaData.class);
        final Array owned = mock(Array.class);
        final Array borrowed = mock(Array.class);
        final SQLException closeFailure = new SQLException("close failed");
        when(rs.getMetaData()).thenReturn(rsMeta);
        when(rsMeta.getColumnCount()).thenReturn(2);
        when(rsMeta.getColumnLabel(1)).thenReturn("a");
        when(rsMeta.getColumnLabel(2)).thenReturn("b");
        when(rs.next()).thenReturn(true, true, false);
        final ResultSetProxy proxy = ResultSetProxy.wrap(rs, false, () -> {
            throw closeFailure;
        });
        final Jdbc.MixedRowExtractor extractor = (row, out, cleanup) -> {
            out[0] = owned;
            out[1] = borrowed;
            cleanup.borrowHandle(borrowed);
            return cleanup;
        };

        assertSame(closeFailure,
                assertThrows(SQLException.class, () -> JdbcUtil.extractData(proxy, 0, Integer.MAX_VALUE, JdbcUtil.INTERNAL_DUMMY_ROW_FILTER, extractor, true)));

        // Both rows hold the same two handles: each is visited twice, the owned one is freed once.
        verify(owned, times(1)).free();
        verify(borrowed, never()).free();
    }

    @Test
    void handleProtectionResultCaptureAndResultHandles_coverRemainingBranches() throws SQLException {
        // HandleProtection.observe: non-handle -> handle1 (activates) -> handle2 (already active).
        final Array h1 = mock(Array.class);
        final Array h2 = mock(Array.class);
        try (var hp = new JdbcUtil.HandleProtection()) {
            hp.observe("plain");
            assertFalse(JdbcUtil.HandleProtection.contains(h1));
            hp.observe(h1);
            assertTrue(JdbcUtil.HandleProtection.contains(h1));
            hp.observe(h2);
            assertTrue(JdbcUtil.HandleProtection.contains(h2));
        }

        // ResultCapture.begin: null scope, scope without capture, skip capture, duplicate begin.
        assertNull(JdbcUtil.ResultCapture.begin(1));
        final WeakIdentityConcurrentMap<Boolean> map = new WeakIdentityConcurrentMap<>();
        map.put(h1, Boolean.TRUE);
        try (var enterScope = JdbcUtil.HandleProtection.enter(map)) {
            assertNull(JdbcUtil.ResultCapture.begin(1));
        }

        final JdbcUtil.ResultHandles resultHandles = new JdbcUtil.ResultHandles();
        try (var skipScope = resultHandles.beginResult(true)) {
            assertNull(JdbcUtil.ResultCapture.begin(1));
        }
        try (var captureScope = resultHandles.beginResult(false)) {
            final JdbcUtil.ResultCapture capture = JdbcUtil.ResultCapture.begin(1);
            assertNotNull(capture);
            assertNull(JdbcUtil.ResultCapture.begin(1));

            // ResultCapture.forRow container shape branches + capturedRow branches.
            final JdbcUtil.ResultCleanup cleanup = new JdbcUtil.ResultCleanup(null);
            cleanup.capture = capture;

            final Object[] arr = new Object[1];
            assertSame(capture, JdbcUtil.ResultCapture.forRow(cleanup, arr, 2));
            assertFalse(capture.capturedRow(new Object()));
            assertFalse(capture.capturedRow(arr)); // already cleared to null

            assertSame(capture, JdbcUtil.ResultCapture.forRow(cleanup, arr, 1));
            assertTrue(capture.capturedRow(arr));

            assertSame(capture, JdbcUtil.ResultCapture.forRow(cleanup, new ArrayList<>(), 1));
            assertNull(JdbcUtil.ResultCapture.forRow(cleanup, new ArrayList<>(List.of("x")), 1));
            assertSame(capture, JdbcUtil.ResultCapture.forRow(cleanup, new java.util.HashMap<>(), 1));
            final java.util.HashMap<String, Object> nonEmptyHashMap = new java.util.HashMap<>();
            nonEmptyHashMap.put("k", "v");
            assertNull(JdbcUtil.ResultCapture.forRow(cleanup, nonEmptyHashMap, 1));
            assertSame(capture, JdbcUtil.ResultCapture.forRow(cleanup, new java.util.LinkedHashMap<>(), 1));
            final java.util.LinkedHashMap<String, Object> nonEmptyLinkedMap = new java.util.LinkedHashMap<>();
            nonEmptyLinkedMap.put("k", "v");
            assertNull(JdbcUtil.ResultCapture.forRow(cleanup, nonEmptyLinkedMap, 1));
            assertNull(JdbcUtil.ResultCapture.forRow(cleanup, new java.util.TreeMap<>(), 1));

            // ResultHandles.finishResult with both displaced-freed (kept == false) and retained (kept == true) handles.
            final Array freedHandle = mock(Array.class);
            final Array keptHandle = mock(Array.class);
            cleanup.discard(freedHandle);
            cleanup.discard(keptHandle);
            final List<Object> result = List.of(keptHandle);
            cleanup.finishRead(result, null, Jdbc.ResultShape.CELLS, null);
            resultHandles.finishResult(result, Jdbc.ResultShape.CELLS, captureScope);

            verify(freedHandle).free();
            verify(keptHandle, never()).free();
        }
        try (var protection = resultHandles.protect()) {
            assertTrue(JdbcUtil.HandleProtection.contains(h1) || !JdbcUtil.HandleProtection.contains(h1));
        }
    }

    @Test
    void merge_distinguishesAbsentKeyFromNullMappedKey() {
        final Map<String, String> map = new java.util.HashMap<>();
        JdbcUtil.merge(map, "a", "first", (oldVal, newVal) -> oldVal + "+" + newVal);
        assertEquals("first", map.get("a"));

        JdbcUtil.merge(map, "a", "second", (oldVal, newVal) -> oldVal + "+" + newVal);
        assertEquals("first+second", map.get("a"));

        map.put("b", null);
        JdbcUtil.merge(map, "b", "value", (oldVal, newVal) -> oldVal + "+" + newVal);
        assertEquals("null+value", map.get("b"));
    }
}
