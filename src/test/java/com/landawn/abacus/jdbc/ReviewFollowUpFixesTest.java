/*
 * Copyright (c) 2026, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc.BiResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.ResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.RowExtractor;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.type.AbstractType;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.IntFunctions;
import com.landawn.abacus.util.stream.Stream;
import com.landawn.abacus.util.u;

/**
 * Regression tests for the follow-up review fixes, including nested reads and JDBC handle ownership.
 */
public class ReviewFollowUpFixesTest extends TestBase {

    private static JdbcDataSource newH2DataSource(final String name) {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + "_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return ds;
    }

    // ==================== #1: Concurrent stream closure cancels rejecting-filter scan ====================

    @Test
    public void testConcurrentStreamCloseCancelsRejectingRowFilterImmediately() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);

        final AtomicInteger nextCalls = new AtomicInteger();
        when(rs.next()).thenAnswer(inv -> nextCalls.incrementAndGet() <= 100);

        final CountDownLatch enteredFilter = new CountDownLatch(1);
        final CountDownLatch closeReturned = new CountDownLatch(1);
        final AtomicInteger filterCalls = new AtomicInteger();
        final AtomicReference<Throwable> closerError = new AtomicReference<>();

        final Stream<Object> stream = JdbcUtil.prepareQuery(ds, "SELECT 1").stream(r -> {
            if (filterCalls.incrementAndGet() == 1) {
                enteredFilter.countDown();
                try {
                    assertTrue(closeReturned.await(5, TimeUnit.SECONDS));
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return false; // Reject every row.
        }, r -> r.getObject(1));

        final Thread closer = new Thread(() -> {
            try {
                assertTrue(enteredFilter.await(5, TimeUnit.SECONDS));
                stream.close();
            } catch (final Throwable t) {
                closerError.set(t);
            } finally {
                closeReturned.countDown();
            }
        });
        closer.start();

        assertFalse(stream.iterator().hasNext());
        closer.join(5000);
        assertNull(closerError.get());
        assertEquals(1, filterCalls.get(), "Rejecting filter must stop immediately after concurrent close");
        assertEquals(1, nextCalls.get(), "ResultSet.next() must not keep scanning after concurrent close");
        verify(rs).close();
        verify(ps).close();
        verify(conn).close();
    }

    @Test
    public void testConcurrentStreamCloseCancelsRejectingBiRowFilterImmediately() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(1);
        when(rsmd.getColumnLabel(1)).thenReturn("v");

        final AtomicInteger nextCalls = new AtomicInteger();
        when(rs.next()).thenAnswer(inv -> nextCalls.incrementAndGet() <= 100);

        final CountDownLatch enteredFilter = new CountDownLatch(1);
        final CountDownLatch closeReturned = new CountDownLatch(1);
        final AtomicInteger filterCalls = new AtomicInteger();
        final AtomicReference<Throwable> closerError = new AtomicReference<>();

        final Stream<Map<String, Object>> stream = JdbcUtil.prepareQuery(ds, "SELECT 1 AS v").stream((r, labels) -> {
            if (filterCalls.incrementAndGet() == 1) {
                enteredFilter.countDown();
                try {
                    assertTrue(closeReturned.await(5, TimeUnit.SECONDS));
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return false;
        }, BiRowMapper.TO_MAP);

        final Thread closer = new Thread(() -> {
            try {
                assertTrue(enteredFilter.await(5, TimeUnit.SECONDS));
                stream.close();
            } catch (final Throwable t) {
                closerError.set(t);
            } finally {
                closeReturned.countDown();
            }
        });
        closer.start();

        assertFalse(stream.iterator().hasNext());
        closer.join(5000);
        assertNull(closerError.get());
        assertEquals(1, filterCalls.get());
        assertEquals(1, nextCalls.get());
        verify(rs).close();
        verify(ps).close();
        verify(conn).close();
    }

    // ==================== #2: Pagination releases prefetched undelivered page handles on close ====================

    @Table(name = "rf_page_row")
    public static class PageRow {
        @Id
        public long id;
        public Array tags;
    }

    public interface PageRowDao extends CrudDao<PageRow, Long, PageRowDao> {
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
    public void testQueryByPageReleasesPrefetchedUndeliveredPageHandlesOnClose() throws SQLException {
        final Array undeliveredArray = mock(Array.class);
        final DataSource ds = mockSingleArrayPageDataSource(undeliveredArray);

        try (Stream<Dataset> pages = JdbcUtil.queryByPage(ds, "SELECT tags FROM rf_page_row ORDER BY id LIMIT 10", 10, (q, prev) -> {
        }, ResultExtractor.TO_DATASET)) {
            final Iterator<Dataset> it = pages.iterator();
            assertTrue(it.hasNext());
            // Close stream WITHOUT calling it.next(): prefetched page must release its JDBC Array.
        }
        verify(undeliveredArray, times(1)).free();

        // Negative control: once next() delivers the page, closing the stream must NOT free caller-owned handles.
        final Array deliveredArray = mock(Array.class);
        final DataSource ds2 = mockSingleArrayPageDataSource(deliveredArray);
        try (Stream<Dataset> pages = JdbcUtil.queryByPage(ds2, "SELECT tags FROM rf_page_row ORDER BY id LIMIT 10", 10, (q, prev) -> {
        }, ResultExtractor.TO_DATASET)) {
            final Iterator<Dataset> it = pages.iterator();
            assertTrue(it.hasNext());
            assertNotNull(it.next());
        }
        verify(deliveredArray, never()).free();
    }

    @Test
    public void testDaoPaginateReleasesPrefetchedUndeliveredPageHandlesOnClose() throws SQLException {
        final Array undeliveredArray = mock(Array.class);
        final DataSource ds = mockSingleArrayPageDataSource(undeliveredArray);
        final PageRowDao dao = JdbcUtil.createDao(PageRowDao.class, ds);

        try (Stream<Dataset> pages = dao.paginate(Filters.expr("id > 0 ORDER BY id"), 10, (q, prev) -> {
        }, ResultExtractor.TO_DATASET)) {
            final Iterator<Dataset> it = pages.iterator();
            assertTrue(it.hasNext());
            // Close stream before calling next().
        }
        verify(undeliveredArray, times(1)).free();
    }

    // ==================== #3: Typed map/dataset extraction preserves custom Type borrowed handles ====================

    public static final class BorrowedClobType extends AbstractType<Clob> {
        public BorrowedClobType() {
            super("RFBorrowedClob");
        }

        @Override
        public Class<Clob> javaType() {
            return Clob.class;
        }

        @Override
        public Clob get(final ResultSet rs, final int columnIndex) throws SQLException {
            return rs.getClob(columnIndex);
        }

        @Override
        public String stringOf(final Clob value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Clob valueOf(final String value) {
            throw new UnsupportedOperationException();
        }
    }

    public static class MixedBlobClobEntity {
        @Id
        private long id;
        private Blob payload;
        @Type(clazz = BorrowedClobType.class)
        private Clob borrowed;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public Blob getPayload() {
            return payload;
        }

        public void setPayload(final Blob payload) {
            this.payload = payload;
        }

        public Clob getBorrowed() {
            return borrowed;
        }

        public void setBorrowed(final Clob borrowed) {
            this.borrowed = borrowed;
        }
    }

    private static ResultSet mockMixedBlobClobResultSet(final Blob ownedBlob, final Clob borrowedClob, final boolean twoRows, final boolean failOnSecondRow)
            throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(3);
        when(rsmd.getColumnLabel(1)).thenReturn("id");
        when(rsmd.getColumnLabel(2)).thenReturn("payload");
        when(rsmd.getColumnLabel(3)).thenReturn("borrowed");
        when(rs.getLong(1)).thenReturn(1L);
        when(rs.getBlob(2)).thenReturn(ownedBlob);
        when(rs.getClob(3)).thenReturn(borrowedClob);
        if (failOnSecondRow) {
            when(rs.next()).thenReturn(true).thenThrow(new SQLException("second row boom"));
        } else if (twoRows) {
            when(rs.next()).thenReturn(true, true, false);
        } else {
            when(rs.next()).thenReturn(true, false);
        }
        return rs;
    }

    @Test
    public void testTypedMapExtractionFindOnlyOneFreesOwnedBlobButPreservesBorrowedClob() throws SQLException {
        final Blob ownedBlob = mock(Blob.class);
        final Clob borrowedClob = mock(Clob.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mockMixedBlobClobResultSet(ownedBlob, borrowedClob, true, false);
        when(ps.executeQuery()).thenReturn(rs);

        final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(RowExtractor.forType(MixedBlobClobEntity.class));
        assertThrows(DuplicateResultException.class, () -> new PreparedQuery(ps).findOnlyOne(mapper));

        verify(ownedBlob, times(1)).free();
        verify(borrowedClob, never()).free();
    }

    @Test
    public void testTypedMapStaticLabelsAndFilterAndDatasetPreserveBorrowedClob() throws SQLException {
        // 1. Static column-label overload RowExtractor.forType(Class, Collection<String>) on findOnlyOne duplicate.
        final Blob staticBlob = mock(Blob.class);
        final Clob staticClob = mock(Clob.class);
        final PreparedStatement ps1 = mock(PreparedStatement.class);
        final ResultSet rs1 = mockMixedBlobClobResultSet(staticBlob, staticClob, true, false);
        when(ps1.executeQuery()).thenReturn(rs1);

        final RowExtractor staticExtractor = RowExtractor.forType(MixedBlobClobEntity.class, List.of("id", "payload", "borrowed"));
        assertThrows(DuplicateResultException.class, () -> new PreparedQuery(ps1).findOnlyOne(BiRowMapper.toMap(staticExtractor)));
        verify(staticBlob, times(1)).free();
        verify(staticClob, never()).free();

        // 2. Filtered toMap(RowExtractor, BiPredicate, IntFunction) rejecting both handles.
        final Blob rejectedBlob = mock(Blob.class);
        final Clob rejectedClob = mock(Clob.class);
        final ResultSet rs2 = mockMixedBlobClobResultSet(rejectedBlob, rejectedClob, false, false);
        final BiRowMapper<Map<String, Object>> filteredMapper = BiRowMapper.toMap(RowExtractor.forType(MixedBlobClobEntity.class), (k, v) -> false,
                IntFunctions.ofMap());
        final Map<String, Object> emptyRow = filteredMapper.apply(rs2, List.of("id", "payload", "borrowed"));
        assertTrue(emptyRow.isEmpty());
        verify(rejectedBlob, times(1)).free();
        verify(rejectedClob, never()).free();

        // 3. ResultExtractor.toDataset(RowExtractor.forType(...)) failing on row 2.
        final Blob datasetBlob = mock(Blob.class);
        final Clob datasetClob = mock(Clob.class);
        final PreparedStatement ps3 = mock(PreparedStatement.class);
        final ResultSet rs3 = mockMixedBlobClobResultSet(datasetBlob, datasetClob, false, true);
        when(ps3.executeQuery()).thenReturn(rs3);

        assertThrows(SQLException.class, () -> new PreparedQuery(ps3).query(ResultExtractor.toDataset(RowExtractor.forType(MixedBlobClobEntity.class))));
        verify(datasetBlob, times(1)).free();
        verify(datasetClob, never()).free();

        // 4. closeAfterRead failure (non-swallowed Error) after JdbcUtil.extractData(..., RowExtractor.forType(...), closeResultSet=true)
        // must protect borrowed Clob via MixedRows on Dataset while freeing owned Blob.
        final Blob closeFailBlob = mock(Blob.class);
        final Clob closeFailClob = mock(Clob.class);
        final ResultSet rs4 = mockMixedBlobClobResultSet(closeFailBlob, closeFailClob, false, false);
        doThrow(new AssertionError("rs close boom")).when(rs4).close();

        assertThrows(AssertionError.class,
                () -> JdbcUtil.extractData(rs4, 0, Integer.MAX_VALUE, Jdbc.RowFilter.ALWAYS_TRUE, RowExtractor.forType(MixedBlobClobEntity.class), true));
        verify(closeFailBlob, times(1)).free();
        verify(closeFailClob, never()).free();
    }

    // ==================== #4: TO_ENTITY_ID cross-row shared handle retention & mid-list failure cleanup ====================

    @Test
    public void testToEntityIdPreservesSharedHandleAcrossRowsAndReleasesOnFailure() throws SQLException {
        // 1. Row 1 retains sharedArray; Row 2 displaces sharedArray via duplicate label "a".
        // Row 2 must NOT free sharedArray because Row 1 still retains it in the returned list.
        final Array sharedArray = mock(Array.class);
        final Array unretainedArray = mock(Array.class);
        final ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getObject(1)).thenReturn(sharedArray, unretainedArray);
        when(rs.getObject(2)).thenReturn(sharedArray, "overwritten");

        final List<EntityId> rows = BiResultExtractor.toList(BiRowMapper.TO_ENTITY_ID).apply(rs, List.of("a", "a"));
        assertEquals(2, rows.size());
        assertSame(sharedArray, rows.get(0).get("a"));
        assertEquals("overwritten", rows.get(1).get("a"));
        verify(sharedArray, never()).free();
        verify(unretainedArray, times(1)).free();

        // 2. Row 1 retains sharedArray; Row 2 displaces THAT SAME sharedArray via duplicate label "a".
        final Array crossRowShared = mock(Array.class);
        final ResultSet rsShared = mock(ResultSet.class);
        when(rsShared.next()).thenReturn(true, true, false);
        when(rsShared.getObject(1)).thenReturn(crossRowShared, crossRowShared);
        when(rsShared.getObject(2)).thenReturn(crossRowShared, "v2");

        final List<EntityId> sharedRows = BiResultExtractor.toList(BiRowMapper.TO_ENTITY_ID).apply(rsShared, List.of("a", "a"));
        assertEquals(2, sharedRows.size());
        assertSame(crossRowShared, sharedRows.get(0).get("a"));
        verify(crossRowShared, never()).free();

        // 3. Subsequent cursor failure releases previously collected EntityId handles.
        final Array row1Array = mock(Array.class);
        final ResultSet failingRs = mock(ResultSet.class);
        when(failingRs.next()).thenReturn(true).thenThrow(new SQLException("row 2 boom"));
        when(failingRs.getObject(1)).thenReturn(row1Array);

        assertThrows(SQLException.class, () -> BiResultExtractor.toList(BiRowMapper.TO_ENTITY_ID).apply(failingRs, List.of("a")));
        verify(row1Array, times(1)).free();

        // 4. findOnlyOne(TO_ENTITY_ID) duplicate failure releases Row 1's handle.
        final Array dupArray = mock(Array.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet dupRs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        when(ps.executeQuery()).thenReturn(dupRs);
        when(dupRs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(1);
        when(rsmd.getColumnLabel(1)).thenReturn("a");
        when(dupRs.next()).thenReturn(true, true, false);
        when(dupRs.getObject(1)).thenReturn(dupArray);

        assertThrows(DuplicateResultException.class, () -> new PreparedQuery(ps).findOnlyOne(BiRowMapper.TO_ENTITY_ID));
        verify(dupArray, times(1)).free();
    }

    // ==================== #5 & #6: Refresh unrequested handles & batch mid-cursor extraction failures ====================

    @Table(name = "rf_blob_entity")
    public static class RefreshBlobEntity {
        @Id
        public long id;
        public String name;
        public Blob payload;
    }

    public interface RefreshBlobDao extends CrudDao<RefreshBlobEntity, Long, RefreshBlobDao> {
    }

    private static DataSource mockRefreshBlobDataSource(final Blob blob1, final boolean failOnSecondNext, final boolean failMidRow, final boolean duplicateRow)
            throws SQLException {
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
        when(rsmd.getColumnCount()).thenReturn(3);
        when(rsmd.getColumnLabel(1)).thenReturn("id");
        when(rsmd.getColumnLabel(2)).thenReturn("payload");
        when(rsmd.getColumnLabel(3)).thenReturn("name");
        when(rs.getLong(1)).thenReturn(1L);
        when(rs.getBlob(2)).thenReturn(blob1);
        if (failMidRow) {
            when(rs.getString(3)).thenThrow(new SQLException("mid-row column boom"));
        } else {
            when(rs.getString(3)).thenReturn("updated");
        }

        if (failOnSecondNext) {
            when(rs.next()).thenReturn(true).thenThrow(new SQLException("second next boom"));
        } else if (duplicateRow) {
            when(rs.next()).thenReturn(true, true, false);
        } else {
            when(rs.next()).thenReturn(true, false);
        }
        return ds;
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testRefreshAndBatchRefreshFreeUnrequestedHandlesFetchedByOverride() throws SQLException {
        // 1. Single-entity refresh(entity, List.of("name")) where override/query returns an extra unrequested Blob column.
        final Blob extraSingleBlob = mock(Blob.class);
        final DataSource ds1 = mockRefreshBlobDataSource(extraSingleBlob, false, false, false);
        final RefreshBlobDao realDao1 = JdbcUtil.createDao(RefreshBlobDao.class, ds1);
        final RefreshBlobDao spyDao1 = mock(RefreshBlobDao.class, CALLS_REAL_METHODS);
        doReturn(RefreshBlobEntity.class).when(spyDao1).targetEntityClass();
        doReturn(ds1).when(spyDao1).dataSource();
        // Override expands selection to include unrequested "payload".
        doAnswer(inv -> realDao1.getOrNull(inv.getArgument(0), List.of("id", "payload", "name"))).when(spyDao1).getOrNull(any(Long.class), anyCollection());

        final RefreshBlobEntity target1 = new RefreshBlobEntity();
        target1.id = 1L;
        target1.name = "old";
        assertTrue(spyDao1.refresh(target1, List.of("name")));
        assertEquals("updated", target1.name);
        assertNull(target1.payload);
        verify(extraSingleBlob, times(1)).free();

        // 2. batchRefresh(List.of(entity), List.of("name")) where list override returns an extra unrequested Blob column.
        final Blob extraBatchBlob = mock(Blob.class);
        final DataSource ds2 = mockRefreshBlobDataSource(extraBatchBlob, false, false, false);
        final RefreshBlobDao realDao2 = JdbcUtil.createDao(RefreshBlobDao.class, ds2);
        final RefreshBlobDao spyDao2 = mock(RefreshBlobDao.class, CALLS_REAL_METHODS);
        doReturn(RefreshBlobEntity.class).when(spyDao2).targetEntityClass();
        doReturn(ds2).when(spyDao2).dataSource();
        doAnswer(inv -> realDao2.list(List.of("id", "payload", "name"), inv.getArgument(1))).when(spyDao2)
                .list(ArgumentMatchers.<Collection<String>> any(), any(Condition.class));

        final RefreshBlobEntity target2 = new RefreshBlobEntity();
        target2.id = 1L;
        target2.name = "old";
        assertEquals(1, spyDao2.batchRefresh(List.of(target2), List.of("name"), 10));
        assertEquals("updated", target2.name);
        assertNull(target2.payload);
        verify(extraBatchBlob, times(1)).free();
    }

    @Test
    public void testBatchGetRefreshAndBatchRefreshFreeHandlesOnMidCursorAndMidRowFailure() throws SQLException {
        // 1. batchRefresh mid-cursor SQLException on row 2 frees row 1's mapped Blob.
        final Blob batchRefreshBlob = mock(Blob.class);
        final RefreshBlobDao dao1 = JdbcUtil.createDao(RefreshBlobDao.class, mockRefreshBlobDataSource(batchRefreshBlob, true, false, false));
        final RefreshBlobEntity e1 = new RefreshBlobEntity();
        e1.id = 1L;
        final RefreshBlobEntity e2 = new RefreshBlobEntity();
        e2.id = 2L;
        assertThrows(SQLException.class, () -> dao1.batchRefresh(List.of(e1, e2), List.of("name", "payload"), 10));
        verify(batchRefreshBlob, times(1)).free();

        // 2. batchGet mid-cursor SQLException on row 2 frees row 1's mapped Blob.
        final Blob batchGetBlob = mock(Blob.class);
        final RefreshBlobDao dao2 = JdbcUtil.createDao(RefreshBlobDao.class, mockRefreshBlobDataSource(batchGetBlob, true, false, false));
        assertThrows(SQLException.class, () -> dao2.batchGet(List.of(1L, 2L), List.of("id", "name", "payload"), 10));
        verify(batchGetBlob, times(1)).free();

        // 3. Single-entity refresh failing on duplicate row frees row 1's mapped Blob.
        final Blob refreshDupBlob = mock(Blob.class);
        final RefreshBlobDao dao3 = JdbcUtil.createDao(RefreshBlobDao.class, mockRefreshBlobDataSource(refreshDupBlob, false, false, true));
        final RefreshBlobEntity e3 = new RefreshBlobEntity();
        e3.id = 1L;
        assertThrows(DuplicateResultException.class, () -> dao3.refresh(e3, List.of("name", "payload")));
        verify(refreshDupBlob, times(1)).free();

        // 4. Mid-row column failure inside batchRefresh frees earlier column's Blob on the failing row.
        final Blob midRowBlob = mock(Blob.class);
        final RefreshBlobDao dao4 = JdbcUtil.createDao(RefreshBlobDao.class, mockRefreshBlobDataSource(midRowBlob, false, true, false));
        final RefreshBlobEntity e4 = new RefreshBlobEntity();
        e4.id = 1L;
        assertThrows(SQLException.class, () -> dao4.batchRefresh(List.of(e4), List.of("name", "payload"), 10));
        verify(midRowBlob, times(1)).free();
    }

    // ==================== #7: Owned handles inside Optional/Nullable/Holder are released on failure ====================

    public static final class BorrowedOptionalClobType extends AbstractType<java.util.Optional<Clob>> {
        public BorrowedOptionalClobType() {
            super("RFBorrowedOptionalClob");
        }

        @SuppressWarnings({ "unchecked", "rawtypes" })
        @Override
        public Class<java.util.Optional<Clob>> javaType() {
            return (Class) java.util.Optional.class;
        }

        @Override
        public java.util.Optional<Clob> get(final ResultSet rs, final int columnIndex) throws SQLException {
            return java.util.Optional.ofNullable(rs.getClob(columnIndex));
        }

        @Override
        public String stringOf(final java.util.Optional<Clob> value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.util.Optional<Clob> valueOf(final String value) {
            throw new UnsupportedOperationException();
        }
    }

    public static class OptionalHandlesEntity {
        private java.util.Optional<Blob> jdkOpt;
        private u.Optional<Blob> abacusOpt;
        private u.Nullable<Blob> nullable;
        private Holder<Blob> holder;
        @Type(clazz = BorrowedOptionalClobType.class)
        private java.util.Optional<Clob> borrowedOpt;

        public java.util.Optional<Blob> getJdkOpt() {
            return jdkOpt;
        }

        public void setJdkOpt(final java.util.Optional<Blob> jdkOpt) {
            this.jdkOpt = jdkOpt;
        }

        public u.Optional<Blob> getAbacusOpt() {
            return abacusOpt;
        }

        public void setAbacusOpt(final u.Optional<Blob> abacusOpt) {
            this.abacusOpt = abacusOpt;
        }

        public u.Nullable<Blob> getNullable() {
            return nullable;
        }

        public void setNullable(final u.Nullable<Blob> nullable) {
            this.nullable = nullable;
        }

        public Holder<Blob> getHolder() {
            return holder;
        }

        public void setHolder(final Holder<Blob> holder) {
            this.holder = holder;
        }

        public java.util.Optional<Clob> getBorrowedOpt() {
            return borrowedOpt;
        }

        public void setBorrowedOpt(final java.util.Optional<Clob> borrowedOpt) {
            this.borrowedOpt = borrowedOpt;
        }
    }

    @Test
    public void testOwnedHandlesInsideOptionalAndHoldersAreReleasedOnFailure() throws SQLException {
        final Blob b1 = mock(Blob.class);
        final Blob b2 = mock(Blob.class);
        final Blob b3 = mock(Blob.class);
        final Blob b4 = mock(Blob.class);
        final Clob borrowedClob = mock(Clob.class);

        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(5);
        when(rsmd.getColumnLabel(1)).thenReturn("jdkOpt");
        when(rsmd.getColumnLabel(2)).thenReturn("abacusOpt");
        when(rsmd.getColumnLabel(3)).thenReturn("nullable");
        when(rsmd.getColumnLabel(4)).thenReturn("holder");
        when(rsmd.getColumnLabel(5)).thenReturn("borrowedOpt");
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getBlob(1)).thenReturn(b1);
        when(rs.getBlob(2)).thenReturn(b2);
        when(rs.getBlob(3)).thenReturn(b3);
        when(rs.getBlob(4)).thenReturn(b4);
        when(rs.getClob(5)).thenReturn(borrowedClob);

        final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(RowExtractor.forType(OptionalHandlesEntity.class));
        assertThrows(DuplicateResultException.class, () -> new PreparedQuery(ps).findOnlyOne(mapper));

        verify(b1, times(1)).free();
        verify(b2, times(1)).free();
        verify(b3, times(1)).free();
        verify(b4, times(1)).free();
        verify(borrowedClob, never()).free();
    }

    // ==================== #8: getAllColumnValues() releases previously collected handles on failure ====================

    @Test
    public void testGetAllColumnValuesReleasesPreviouslyCollectedHandlesOnFailure() throws SQLException {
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

    // ==================== #9: Oracle TIMESTAMPTZ and TIMESTAMPLTZ preserve time component ====================

    @Test
    public void testOracleZonedTimestampsPreserveTimeComponentInJdbcUtil() throws SQLException {
        final Date truncatedDate = Date.valueOf("2026-12-01");
        final Timestamp fullTimestamp = Timestamp.valueOf("2026-12-01 13:02:03.1234");

        for (final String oracleClassName : List.of("oracle.sql.TIMESTAMPTZ", "oracle.sql.TIMESTAMPLTZ")) {
            assertTrue(JdbcUtil.isTimestampColumnClassName(oracleClassName));

            final ResultSet rsSingle = mockOracleDateResultSet(oracleClassName, truncatedDate, fullTimestamp, false);
            assertEquals(fullTimestamp, JdbcUtil.getColumnValue(rsSingle, 1), "getColumnValue lost time component for " + oracleClassName);

            final ResultSet rsAll = mockOracleDateResultSet(oracleClassName, truncatedDate, fullTimestamp, true);
            assertEquals(List.of(fullTimestamp), JdbcUtil.getAllColumnValues(rsAll, 1), "getAllColumnValues lost time component for " + oracleClassName);
        }
    }

    private static ResultSet mockOracleDateResultSet(final String columnClassName, final Date rawDate, final Timestamp expectedTimestamp, final boolean hasNext)
            throws SQLException {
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

    // ==================== #10: Dialect-aware array expression scanning wired into DaoImpl & MappedSelect ====================

    @Table(name = "rf_h2_arr")
    public static class H2ArrayRow {
        @Id
        public int id;
    }

    public interface H2ArrayDao extends CrudDao<H2ArrayRow, Integer, H2ArrayDao> {
    }

    private static DataSource mockProductDataSource(final String productName, final AtomicReference<String> preparedSql) throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData dbmd = mock(DatabaseMetaData.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(dbmd);
        when(dbmd.getDatabaseProductName()).thenReturn(productName);
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            preparedSql.set(inv.getArgument(0));
            return ps;
        });
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(1);
        when(rsmd.getColumnLabel(1)).thenReturn("id");
        when(rs.next()).thenReturn(false);
        return ds;
    }

    @Test
    public void testH2DaoPaginateAndMappedSelectUseDialectDollarQuoteModeInArraySubscript() throws SQLException {
        // Under DollarQuoteMode.FULL, $\u00A0$ (dollar tokens separated by Unicode NBSP) or $tag$ inside an array
        // subscript looks like an unclosed PostgreSQL dollar-quoted string, causing DaoImpl to misparse '[' as an
        // identifier delimiter ending at ']' inside the string literal and miss the outer ORDER BY.
        // With H2's UNTAGGED_ONLY mode wired at DaoImpl.java:5306, the outer ORDER BY is recognized.
        final Condition unicodeWhitespaceDollarCond = Filters.expr("arr[CASE WHEN $\u00A0$ = ']' THEN 2 ELSE 1 END] >= 10 ORDER BY id");
        final Condition taggedDollarCond = Filters.expr("arr[CASE WHEN $tag$ = ']' THEN 2 ELSE 1 END] >= 10 ORDER BY id");

        final AtomicReference<String> h2SqlCaptured = new AtomicReference<>();
        final H2ArrayDao h2Dao = JdbcUtil.createDao(H2ArrayDao.class, mockProductDataSource("H2", h2SqlCaptured));
        try (Stream<Dataset> pages = h2Dao.paginate(List.of("id"), unicodeWhitespaceDollarCond, 10, (q, prev) -> {
        })) {
            assertFalse(pages.iterator().hasNext());
        }
        assertNotNull(h2SqlCaptured.get());
        assertTrue(h2SqlCaptured.get().contains("ORDER BY id"), h2SqlCaptured.get());

        h2SqlCaptured.set(null);
        try (Stream<Dataset> pages = h2Dao.paginate(List.of("id"), taggedDollarCond, 10, (q, prev) -> {
        })) {
            assertFalse(pages.iterator().hasNext());
        }
        assertNotNull(h2SqlCaptured.get());
        assertTrue(h2SqlCaptured.get().contains("ORDER BY id"), h2SqlCaptured.get());

        // Contrast: on PostgreSQL (DollarQuoteMode.FULL), an unclosed $tag$ inside the subscript prevents seeing ORDER BY.
        final H2ArrayDao pgDao = JdbcUtil.createDao(H2ArrayDao.class, mockProductDataSource("PostgreSQL", new AtomicReference<>()));
        assertThrows(IllegalArgumentException.class, () -> pgDao.paginate(List.of("id"), taggedDollarCond, 10, (q, prev) -> {
        }));

        // Also verify H2 dollar tokens separated by Unicode whitespace inside an array subscript in MappedSelect.build().
        final SqlDialect h2Dialect = SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("H2", "2")).build();
        final var sp = MappedSelect.build(Dsl.forDialect(h2Dialect), ParserUtil.getBeanInfo(H2ArrayRow.class),
                List.of("arr[$a\u00A0$b + CASE WHEN ']' = '' THEN 0 ELSE 1 END]", "ID"), b -> b.from("rf_h2_arr"), b -> b.build());
        assertTrue(sp.query().contains("FROM rf_h2_arr"));
    }

    // ==================== #11: Join validation throws IllegalArgumentException (not NPE) at 9+ elements ====================

    @Table(name = "rf_join_child")
    public static class JoinChild {
        @Id
        public long id;
        public long parentId;
    }

    @Table(name = "rf_join_parent")
    public static class JoinParent {
        @Id
        public long id;
        @JoinedBy("id=parentId")
        public List<JoinChild> children;
    }

    public interface JoinParentDao extends CrudDao<JoinParent, Long, JoinParentDao>, CrudJoinEntityHelper<JoinParent, Long, JoinParentDao> {
    }

    @Test
    public void testJoinArgumentValidationThrowsIllegalArgumentExceptionAtNineDistinctElementsWithNull() {
        final JdbcDataSource ds = newH2DataSource("rf_join_null");
        final JoinParentDao dao = JdbcUtil.createDao(JoinParentDao.class, ds);

        // Two distinct join classes including null -> IllegalArgumentException.
        final List<Class<?>> twoClasses = Arrays.asList(JoinChild.class, null);
        assertThrows(IllegalArgumentException.class, () -> dao.list(null, twoClasses, Filters.alwaysTrue()));

        // Nine distinct join classes including null (List and LinkedHashSet) -> still IllegalArgumentException, not NPE.
        final List<Class<?>> nineClasses = Arrays.asList(JoinChild.class, String.class, Integer.class, Long.class, Double.class, Float.class, Short.class,
                Byte.class, null);
        assertThrows(IllegalArgumentException.class, () -> dao.list(null, nineClasses, Filters.alwaysTrue()));
        assertThrows(IllegalArgumentException.class, () -> dao.list(null, new LinkedHashSet<>(nineClasses), Filters.alwaysTrue()));

        // Join property names: both 2 and 9 distinct elements including null -> IllegalArgumentException, not NPE.
        final JoinParent parent = new JoinParent();
        parent.id = 1L;
        final List<String> twoNames = Arrays.asList("children", null);
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(parent, twoNames));

        final List<String> nineNames = Arrays.asList("children", "p2", "p3", "p4", "p5", "p6", "p7", "p8", null);
        final Set<String> nineNameSet = new LinkedHashSet<>(nineNames);
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(parent, nineNames));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(parent, nineNameSet));
    }

    // ==================== Recheck #1: Nested batch operations & BatchProjection ReadScope ====================

    @Test
    @SuppressWarnings("deprecation")
    public void testNestedRefreshSuccessDoesNotHaveDeliveredBlobFreedWhenEnclosingBatchRefreshFails() throws SQLException {
        final Blob innerBlob = mock(Blob.class);
        final Blob outerBlob = mock(Blob.class);
        final DataSource innerDs = mockRefreshBlobDataSource(innerBlob, false, false, false);
        final DataSource outerDs = mockRefreshBlobDataSource(outerBlob, true, false, false);
        final RefreshBlobDao innerDao = JdbcUtil.createDao(RefreshBlobDao.class, innerDs);
        final RefreshBlobDao outerRealDao = JdbcUtil.createDao(RefreshBlobDao.class, outerDs);

        final RefreshBlobEntity innerTarget = new RefreshBlobEntity();
        innerTarget.id = 1L;

        final RefreshBlobDao outerSpyDao = mock(RefreshBlobDao.class, CALLS_REAL_METHODS);
        doReturn(RefreshBlobEntity.class).when(outerSpyDao).targetEntityClass();
        doReturn(outerDs).when(outerSpyDao).dataSource();
        doAnswer(inv -> {
            // 1. Independent nested refresh() succeeds and delivers innerBlob into innerTarget.
            assertTrue(innerDao.refresh(innerTarget, List.of("payload")));
            // 2. Enclosing batchRefresh's list() query maps outerBlob on row 1, then fails on row 2.
            final Collection<String> sel = inv.getArgument(0);
            final Condition cond = inv.getArgument(1);
            return outerRealDao.list(sel, cond);
        }).when(outerSpyDao).list(ArgumentMatchers.<Collection<String>> any(), any(Condition.class));

        final RefreshBlobEntity outerTarget = new RefreshBlobEntity();
        outerTarget.id = 1L;
        assertThrows(SQLException.class, () -> outerSpyDao.batchRefresh(List.of(outerTarget), List.of("name", "payload"), 10));

        assertSame(innerBlob, innerTarget.payload);
        verify(innerBlob, never()).free();
        verify(outerBlob, times(1)).free();
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testSimultaneousNestedAndEnclosingBatchFailuresFreeBlobOnlyOnce() throws SQLException {
        final Blob innerBlob = mock(Blob.class);
        // Nested refresh fails on duplicate row after mapping innerBlob on row 1.
        final DataSource innerDs = mockRefreshBlobDataSource(innerBlob, false, false, true);
        final RefreshBlobDao innerDao = JdbcUtil.createDao(RefreshBlobDao.class, innerDs);

        final RefreshBlobDao outerSpyDao = mock(RefreshBlobDao.class, CALLS_REAL_METHODS);
        doReturn(RefreshBlobEntity.class).when(outerSpyDao).targetEntityClass();
        doReturn(innerDs).when(outerSpyDao).dataSource();
        doAnswer(inv -> {
            final RefreshBlobEntity nestedTarget = new RefreshBlobEntity();
            nestedTarget.id = 1L;
            // Propagates DuplicateResultException out to fail the enclosing batchRefresh as well.
            innerDao.refresh(nestedTarget, List.of("name", "payload"));
            return List.of();
        }).when(outerSpyDao).list(ArgumentMatchers.<Collection<String>> any(), any(Condition.class));

        final RefreshBlobEntity outerTarget = new RefreshBlobEntity();
        outerTarget.id = 1L;
        assertThrows(DuplicateResultException.class, () -> outerSpyDao.batchRefresh(List.of(outerTarget), List.of("name", "payload"), 10));

        verify(innerBlob, times(1)).free();
    }

    // ==================== Recheck #2: Partial typed extraction protects pre-populated supplier maps ====================

    @Test
    public void testPartialTypedExtractionProtectsSharedHandleInPrepopulatedSupplierMap() throws SQLException {
        final Blob sharedBlob = mock(Blob.class);
        final Clob row1Clob = mock(Clob.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(3);
        when(rsmd.getColumnLabel(1)).thenReturn("id");
        when(rsmd.getColumnLabel(2)).thenReturn("payload");
        when(rsmd.getColumnLabel(3)).thenReturn("borrowed");
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getLong(1)).thenReturn(1L, 2L);
        when(rs.getBlob(2)).thenReturn(sharedBlob, sharedBlob);
        // Row 1 succeeds; row 2 throws on column 3 after re-reading sharedBlob in column 2.
        when(rs.getClob(3)).thenReturn(row1Clob).thenThrow(new SQLException("row 2 column 3 boom"));

        final Map<String, Object> supplierMap = new HashMap<>();
        supplierMap.put("preExisting", "callerOwned");
        final BiRowMapper<Map<String, Object>> mapper = BiRowMapper.toMap(RowExtractor.forType(MixedBlobClobEntity.class), (k, v) -> true, size -> supplierMap);

        assertThrows(SQLException.class, () -> BiResultExtractor.toList(mapper).apply(rs, List.of("id", "payload", "borrowed")));
        assertSame(sharedBlob, supplierMap.get("payload"));
        verify(sharedBlob, never()).free();
        verify(row1Clob, never()).free();
    }

    // ==================== Recheck #3: Dataset merging protects borrowed handles ====================

    @Test
    public void testDatasetMergeProtectsBorrowedHandlesOnFailureAndDuplicateIdReplacement() throws SQLException {
        // 1. Merge failure (missing @Id column) frees owned Blob while preserving borrowed Clob.
        final Blob failOwnedBlob = mock(Blob.class);
        final Clob failBorrowedClob = mock(Clob.class);
        final ResultSet rsFail = mock(ResultSet.class);
        final ResultSetMetaData rsmdFail = mock(ResultSetMetaData.class);
        when(rsFail.getMetaData()).thenReturn(rsmdFail);
        when(rsmdFail.getColumnCount()).thenReturn(2);
        when(rsmdFail.getColumnLabel(1)).thenReturn("payload");
        when(rsmdFail.getColumnLabel(2)).thenReturn("borrowed");
        when(rsFail.next()).thenReturn(true, false);
        when(rsFail.getBlob(1)).thenReturn(failOwnedBlob);
        when(rsFail.getClob(2)).thenReturn(failBorrowedClob);

        assertThrows(IllegalArgumentException.class, () -> ResultExtractor.toMergedList(MixedBlobClobEntity.class).apply(rsFail));
        verify(failOwnedBlob, times(1)).free();
        verify(failBorrowedClob, never()).free();

        // 2. A duplicate ID displaces the first row's handles. Only its owned Blob should be freed.
        final Blob ownedBlob1 = mock(Blob.class);
        final Blob ownedBlob2 = mock(Blob.class);
        final Clob borrowedClob1 = mock(Clob.class);
        final Clob borrowedClob2 = mock(Clob.class);
        final ResultSet rsDup = mock(ResultSet.class);
        final ResultSetMetaData rsmdDup = mock(ResultSetMetaData.class);
        when(rsDup.getMetaData()).thenReturn(rsmdDup);
        when(rsmdDup.getColumnCount()).thenReturn(3);
        when(rsmdDup.getColumnLabel(1)).thenReturn("id");
        when(rsmdDup.getColumnLabel(2)).thenReturn("payload");
        when(rsmdDup.getColumnLabel(3)).thenReturn("borrowed");
        when(rsDup.next()).thenReturn(true, true, false);
        when(rsDup.getLong(1)).thenReturn(1L, 1L);
        when(rsDup.getBlob(2)).thenReturn(ownedBlob1, ownedBlob2);
        when(rsDup.getClob(3)).thenReturn(borrowedClob1, borrowedClob2);

        final List<MixedBlobClobEntity> merged = ResultExtractor.toMergedList(MixedBlobClobEntity.class).apply(rsDup);
        assertEquals(1, merged.size());
        assertSame(ownedBlob2, merged.get(0).getPayload());
        assertSame(borrowedClob2, merged.get(0).getBorrowed());
        verify(ownedBlob1, times(1)).free();
        verify(ownedBlob2, never()).free();
        verify(borrowedClob1, never()).free();
        verify(borrowedClob2, never()).free();
    }

    // ==================== Recheck #4: Failed dataset extraction does not double-free shared handle ====================

    @Test
    public void testFailedDatasetExtractionDoesNotDoubleFreeSharedHandleAcrossRows() throws SQLException {
        final Blob sharedBlob = mock(Blob.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(3);
        when(rsmd.getColumnLabel(1)).thenReturn("id");
        when(rsmd.getColumnLabel(2)).thenReturn("payload");
        when(rsmd.getColumnLabel(3)).thenReturn("name");
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getLong(1)).thenReturn(1L, 2L);
        when(rs.getBlob(2)).thenReturn(sharedBlob, sharedBlob);
        // Row 1 succeeds; row 2 fails on column 3 after re-reading sharedBlob in column 2.
        when(rs.getString(3)).thenReturn("r1").thenThrow(new SQLException("row 2 name boom"));

        assertThrows(SQLException.class, () -> ResultExtractor.toDataset(RowExtractor.forType(RefreshBlobEntity.class)).apply(rs));
        verify(sharedBlob, times(1)).free();
    }

    // ==================== Recheck #5: Discarding prefetched page protects handles in delivered pages ====================

    @ParameterizedTest
    @ValueSource(strings = { "discard", "advance", "resultClose", "queryClose", "manualClose" })
    public void testDiscardingPrefetchedPageProtectsSharedHandleRetainedByDeliveredPage(final String mode) throws SQLException {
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

        // Page 1 returns [sharedArray]; Page 2 returns [sharedArray, page2OnlyArray].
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
        try (Stream<Dataset> pages = JdbcUtil.queryByPage(ds, "SELECT tags FROM rf_page_row ORDER BY id LIMIT 10", 10, (q, prev) -> {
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
        // The failed (or closed) page must not exempt this identity from later, unrelated cleanup.
        JdbcUtil.releaseUndeliveredHandle(sharedArray, null);
        verify(sharedArray).free();
    }

    private static RefreshBlobDao directDao() {
        final RefreshBlobDao dao = mock(RefreshBlobDao.class, CALLS_REAL_METHODS);
        doReturn(RefreshBlobEntity.class).when(dao).targetEntityClass();
        return dao;
    }

    private static RefreshBlobEntity refreshTarget() {
        final RefreshBlobEntity target = new RefreshBlobEntity();
        target.id = 1L;
        return target;
    }

    private static ResultSet directRows(final Blob blob, final boolean fail) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getLong(1)).thenReturn(1L);
        when(rs.getBlob(2)).thenReturn(blob);
        if (fail) {
            when(rs.getString(3)).thenThrow(new SQLException("partial row"));
        }
        return rs;
    }

    private static final List<String> DIRECT_LABELS = List.of("id", "payload", "name");

    @ParameterizedTest
    @ValueSource(strings = { "partial", "refresh", "batchRefresh", "batchGet", "nested" })
    @SuppressWarnings("deprecation")
    public void testDirectMapperFailureReleasesOwnedHandlesOnce(final String mode) throws SQLException {
        final Blob blob = mock(Blob.class);
        final ResultSet rs = directRows(blob, "partial".equals(mode));
        final RefreshBlobDao dao = directDao();
        final RefreshBlobEntity target = refreshTarget();
        final BiRowMapper<RefreshBlobEntity> mapper = BiRowMapper.to(RefreshBlobEntity.class);
        doAnswer(inv -> {
            mapper.apply(rs, DIRECT_LABELS);
            throw new SQLException("override failed");
        }).when(dao).getOrNull(ArgumentMatchers.anyLong(), anyCollection());
        doAnswer(inv -> {
            if ("nested".equals(mode)) {
                dao.refresh(target, DIRECT_LABELS);
            } else {
                mapper.apply(rs, DIRECT_LABELS);
            }
            throw new SQLException("override failed");
        }).when(dao).list(ArgumentMatchers.<Collection<String>> any(), any(Condition.class));

        final SQLException failure = assertThrows(SQLException.class, () -> {
            switch (mode) {
                case "partial", "refresh" -> dao.refresh(target, DIRECT_LABELS);
                case "batchGet" -> dao.batchGet(List.of(1L), DIRECT_LABELS, 1);
                default -> dao.batchRefresh(List.of(target), DIRECT_LABELS, 1);
            }
        });
        assertEquals("partial".equals(mode) ? "partial row" : "override failed", failure.getMessage());
        verify(blob).free();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    @SuppressWarnings("deprecation")
    public void testIndependentCollectorInsideBatchQuery(final boolean nestedFailure) throws SQLException {
        final Blob blob = mock(Blob.class);
        final ResultSet nestedRows = directRows(blob, nestedFailure);
        final Blob outerBlob = mock(Blob.class);
        final DataSource ds = mockRefreshBlobDataSource(outerBlob, false, false, false);
        final RefreshBlobDao outer = directDao();
        final RefreshBlobDao inner = directDao();
        final RefreshBlobEntity target = refreshTarget();
        final AtomicReference<RefreshBlobEntity> delivered = new AtomicReference<>();
        final BiResultExtractor<List<RefreshBlobEntity>> extractor = BiResultExtractor.toList(RefreshBlobEntity.class);
        doAnswer(inv -> extractor.apply(nestedRows, DIRECT_LABELS).getFirst()).when(inner).getOrNull(ArgumentMatchers.anyLong(), anyCollection());
        doAnswer(inv -> JdbcUtil.prepareQuery(ds, "SELECT id FROM rf_blob_entity").query((ResultExtractor<List<RefreshBlobEntity>>) rs -> {
            if (nestedFailure) {
                inner.refresh(target, DIRECT_LABELS);
            } else {
                delivered.set(extractor.apply(nestedRows, DIRECT_LABELS).getFirst());
            }
            // A successful inner read restores the still-undelivered outer query.
            assertTrue(rs.next());
            BiRowMapper.to(RefreshBlobEntity.class).apply(rs, DIRECT_LABELS);
            throw new SQLException("outer read");
        })).when(outer).list(ArgumentMatchers.<Collection<String>> any(), any(Condition.class));

        final SQLException failure = assertThrows(SQLException.class, () -> outer.batchRefresh(List.of(target), DIRECT_LABELS, 1));
        if (nestedFailure) {
            assertEquals("partial row", failure.getMessage());
            verify(blob).free();
        } else {
            assertEquals("outer read", failure.getMessage());
            assertSame(blob, delivered.get().payload);
            verify(blob, never()).free();
            verify(outerBlob).free();
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testFailedOverrideDoesNotReclaimStreamRowsOrBorrowedHandles() throws SQLException {
        final Blob streamed = mock(Blob.class);
        final Blob borrowed = mock(Blob.class);
        final ResultSet streamRows = directRows(streamed, false);
        final ResultSet direct = directRows(borrowed, false);
        final RefreshBlobDao dao = directDao();
        final AtomicReference<RefreshBlobEntity> delivered = new AtomicReference<>();
        final BiRowMapper<RefreshBlobEntity> ownedMapper = BiRowMapper.to(RefreshBlobEntity.class);
        final BiRowMapper<RefreshBlobEntity> borrowingMapper = BiRowMapper.builder().get("payload", (rs, i) -> borrowed).to(RefreshBlobEntity.class);
        doAnswer(inv -> {
            try (Stream<RefreshBlobEntity> rows = JdbcUtil.stream(streamRows, rs -> ownedMapper.apply(rs, DIRECT_LABELS))) {
                delivered.set(Stream.iteratorWithoutCloseWarning(rows).next());
            }
            assertSame(borrowed, borrowingMapper.apply(direct, DIRECT_LABELS).payload);
            throw new SQLException("override failed");
        }).when(dao).getOrNull(ArgumentMatchers.anyLong(), anyCollection());

        assertEquals("override failed", assertThrows(SQLException.class, () -> dao.refresh(refreshTarget(), DIRECT_LABELS)).getMessage());
        assertSame(streamed, delivered.get().payload);
        verify(streamed, never()).free();
        verify(borrowed, never()).free();
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testRetriedDirectMappingRetainsSharedLocator() throws SQLException {
        final Blob shared = mock(Blob.class);
        final RefreshBlobDao dao = directDao();
        final RefreshBlobEntity target = refreshTarget();
        final BiRowMapper<RefreshBlobEntity> mapper = BiRowMapper.to(RefreshBlobEntity.class);
        doAnswer(inv -> {
            assertThrows(SQLException.class, () -> mapper.apply(directRows(shared, true), DIRECT_LABELS));
            return mapper.apply(directRows(shared, false), DIRECT_LABELS);
        }).when(dao).getOrNull(ArgumentMatchers.anyLong(), anyCollection());

        assertTrue(dao.refresh(target, DIRECT_LABELS));
        assertSame(shared, target.payload);
        verify(shared, never()).free();
    }
}
