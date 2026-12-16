package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.ReadOnly;
import com.landawn.abacus.annotation.Transient;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.RowFilter;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.NamingPolicy;

class JdbcUtilResultMappingTest extends JdbcUtilTestSupport {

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
}
