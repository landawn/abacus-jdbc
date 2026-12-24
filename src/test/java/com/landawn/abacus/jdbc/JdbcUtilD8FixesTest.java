package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.sql.Array;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.core.InfrastructureProxy;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.ConnectionProxy;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Pair;
import com.landawn.abacus.util.Triple;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.stream.Stream;
import com.mchange.v2.c3p0.ComboPooledDataSource;

import lombok.Data;
import oracle.jdbc.internal.OraclePreparedStatement;

/**
 * Unit tests covering the D8 (JdbcUtil) deep-review fixes and cross-domain companion fixes.
 */
class JdbcUtilD8FixesTest extends TestBase {

    @Data
    public static class CountingBean {
        private final AtomicInteger reads = new AtomicInteger();
        private String name = "ok";

        public String getName() {
            reads.incrementAndGet();
            return name;
        }
    }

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
    public static class RowEntity {
        private long id;
        private String name;
    }

    interface RowEntityDao extends Dao<RowEntity, RowEntityDao> {
    }

    interface FakeEntityTransaction {
        void setRollbackOnly();
    }

    static final class UnrelatedEntityTransactionImpl implements FakeEntityTransaction {
        @Override
        public void setRollbackOnly() {
            // no-op
        }
    }

    static class BaseHandle {
        private final Object manager;

        BaseHandle(final Object manager) {
            this.manager = manager;
        }
    }

    static final class SubHandle extends BaseHandle {
        @SuppressWarnings("unused")
        private final int count = 1;

        SubHandle(final Object manager) {
            super(manager);
        }
    }

    @Test
    void f244_oracleUrlSelectsPublicOracleDriverSubclass() throws Exception {
        final Method method = JdbcUtil.class.getDeclaredMethod("getDriverClassByUrl", String.class);
        method.setAccessible(true);
        final Class<?> driverClass = (Class<?>) method.invoke(null, "jdbc:oracle:thin:@localhost:1521/orcl");
        assertEquals("oracle.jdbc.OracleDriver", driverClass.getName());
    }

    @Test
    void f245_detachAbortedSpringConnection_detachesInnerHoldersEvenWhenOuterCloseThrowsError() throws Exception {
        final DataSource innerDs = mock(DataSource.class);
        final TransactionAwareDataSourceProxy outerDs = new TransactionAwareDataSourceProxy(innerDs);
        final Connection innerConn = mock(Connection.class);
        final ConnectionProxy outerConn = mock(ConnectionProxy.class);
        when(outerConn.getTargetConnection()).thenReturn(innerConn);
        final AssertionError outerCloseError = new AssertionError("outer close error");
        doThrow(outerCloseError).when(outerConn).close();

        final class InspectableHolder extends ConnectionHolder {
            InspectableHolder(final Connection conn) {
                super(conn);
                setSynchronizedWithTransaction(true);
            }

            boolean stillHasConnection() {
                return hasConnection();
            }
        }
        final InspectableHolder outerHolder = new InspectableHolder(outerConn);
        final InspectableHolder innerHolder = new InspectableHolder(innerConn);

        TransactionSynchronizationManager.bindResource(outerDs, outerHolder);
        TransactionSynchronizationManager.bindResource(innerDs, innerHolder);
        try {
            final AssertionError thrown = assertThrows(AssertionError.class, () -> JdbcUtil.detachAbortedSpringConnection(outerConn, outerDs, null));
            assertSame(outerCloseError, thrown);
            assertFalse(outerHolder.stillHasConnection(), "outer holder must be detached");
            assertFalse(innerHolder.stillHasConnection(), "inner holder must still be detached when outer close throws");
            verify(outerConn).close();
            verify(innerConn).close();
        } finally {
            TransactionSynchronizationManager.unbindResourceIfPossible(outerDs);
            TransactionSynchronizationManager.unbindResourceIfPossible(innerDs);
        }
    }

    @Test
    void f246_createC3p0DataSource_clampsInitialPoolSizeIntoMinMaxRange() {
        final ComboPooledDataSource smallPool = (ComboPooledDataSource) JdbcUtil.createC3p0DataSource("jdbc:h2:mem:c3p0_small", "sa", "", 0, 2);
        final ComboPooledDataSource largePool = (ComboPooledDataSource) JdbcUtil.createC3p0DataSource("jdbc:h2:mem:c3p0_large", "sa", "", 5, 10);
        final ComboPooledDataSource defaultRangePool = (ComboPooledDataSource) JdbcUtil.createC3p0DataSource("jdbc:h2:mem:c3p0_mid", "sa", "", 1, 8);
        try {
            assertEquals(2, smallPool.getInitialPoolSize());
            assertEquals(5, largePool.getInitialPoolSize());
            assertEquals(3, defaultRangePool.getInitialPoolSize());
        } finally {
            smallPool.close();
            largePool.close();
            defaultRangePool.close();
        }
    }

    @Test
    void f247_defaultSqlExtractor_fallsBackToToStringWhenOracleOriginalSqlIsNull() throws Exception {
        final OraclePreparedStatement oracleStmt = mock(OraclePreparedStatement.class);
        when(oracleStmt.getOriginalSql()).thenReturn(null);
        when(oracleStmt.toString()).thenReturn("SELECT 1 FROM DUAL");

        assertEquals("SELECT 1 FROM DUAL", JdbcUtil.DEFAULT_SQL_EXTRACTOR.apply(oracleStmt));
    }

    @Test
    void f248_skip_clampsNegativeRowDeltaToZero() throws Exception {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.getType()).thenReturn(ResultSet.TYPE_SCROLL_SENSITIVE);
        when(rs.getRow()).thenReturn(5, 3);
        when(rs.absolute(7)).thenReturn(true);

        assertEquals(0, JdbcUtil.skip(rs, 2));
    }

    @Test
    void f249_getDBProductInfo_throwsUncheckedSqlExceptionOnNullMetaData() throws Exception {
        final Connection conn = mock(Connection.class);
        when(conn.getMetaData()).thenReturn(null);

        assertThrows(UncheckedSQLException.class, () -> JdbcUtil.getDBProductInfo(conn));
    }

    @Test
    void f250_getAllColumnValues_cachesOracleDateColumnMetadataAcrossRows() throws Exception {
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
    void f251_createCloseHandler_tracksIntermediateTransactionAwareProxyBindings() throws Exception {
        final DataSource realDs = mock(DataSource.class);
        final TransactionAwareDataSourceProxy innerProxy = new TransactionAwareDataSourceProxy(realDs);
        final TransactionAwareDataSourceProxy outerProxy = new TransactionAwareDataSourceProxy(innerProxy);
        final Connection conn = mock(Connection.class);

        final ConnectionHolder outerHolder = new ConnectionHolder(conn);
        outerHolder.setSynchronizedWithTransaction(true);
        final ConnectionHolder innerHolder1 = new ConnectionHolder(conn);
        innerHolder1.setSynchronizedWithTransaction(true);
        final ConnectionHolder innerHolder2 = new ConnectionHolder(mock(Connection.class));
        innerHolder2.setSynchronizedWithTransaction(true);
        final ConnectionHolder realHolder = new ConnectionHolder(conn);
        realHolder.setSynchronizedWithTransaction(true);

        TransactionSynchronizationManager.bindResource(outerProxy, outerHolder);
        TransactionSynchronizationManager.bindResource(innerProxy, innerHolder1);
        TransactionSynchronizationManager.bindResource(realDs, realHolder);
        try {
            final Runnable closeHandler = JdbcUtil.createCloseHandler(conn, outerProxy);
            assertNotNull(closeHandler);

            // Replace only the intermediate proxy's binding (simulating REQUIRES_NEW suspension on that layer).
            TransactionSynchronizationManager.unbindResource(innerProxy);
            TransactionSynchronizationManager.bindResource(innerProxy, innerHolder2);

            closeHandler.run();
            verify(conn, never()).close();
        } finally {
            TransactionSynchronizationManager.unbindResourceIfPossible(outerProxy);
            TransactionSynchronizationManager.unbindResourceIfPossible(innerProxy);
            TransactionSynchronizationManager.unbindResourceIfPossible(realDs);
        }
    }

    @Test
    void f254_prepareBatchStmtAndCall_validateAllRowsBeforePreparingStatement() throws Exception {
        final Connection conn = mock(Connection.class);
        when(conn.prepareStatement(anyString())).thenThrow(new SQLException("should not prepare"));
        when(conn.prepareCall(anyString())).thenThrow(new SQLException("should not prepare"));

        final CountingBean validRow = new CountingBean();
        final List<Object> rows = List.of(validRow, Map.of("other", "x"));

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.prepareBatchStmt(conn, "UPDATE t SET name = :name", rows));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.prepareBatchCall(conn, "{call p(:name)}", rows));
        assertEquals(0, validRow.reads.get(), "row 0 getter must not be invoked when a later row fails upfront validation");
        verify(conn, never()).prepareStatement(anyString());
        verify(conn, never()).prepareCall(anyString());
    }

    @Test
    void f255_executeQuery_closesRawResultSetIfResultSetProxyWrapThrows() throws Exception {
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
    void f256_closeUndeliveredResults_preservesPrimaryFailureWhenIterateThrows() throws Exception {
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

        // A VirtualMachineError thrown while creating/closing the result iterator must take precedence
        // and preserve the original primary failure as a suppressed exception.
        final Throwable thrown = assertThrows(Throwable.class, () -> {
            try {
                method.invoke(null, stmt, true, false, primary);
            } catch (final java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            }
        });
        assertSame(oom, thrown);
        assertEquals(List.of(primary), List.of(oom.getSuppressed()));
    }

    @Test
    void f261_queryByPage_and_daoPaginate_releaseOwnedHandlesWhenQueryCloseFails() throws Exception {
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
    void f261_daoPaginate_releasesOwnedHandlesWhenQueryCloseFails() throws Exception {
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

        final RowEntityDao dao = JdbcUtil.createDao(RowEntityDao.class, ds);
        try (Stream<Dataset> pages = dao.paginate(Filters.orderBy("id"), 1, (q, prev) -> {
        })) {
            final AssertionError thrown = assertThrows(AssertionError.class, pages::toList);
            assertSame(closeError, thrown);
        }

        verify(handle).free();
    }

    @Test
    void f263_discardRemainingResults_stopsOnFalseSubsequentResultSetClaimWhenUpdateCountIsMinusOne() throws Exception {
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
    void f264_supportsMultipleOpenResults_handlesUndeclaredInterruptedExceptionAndRestoresFlag() throws Exception {
        final Statement stmt = mock(Statement.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        when(stmt.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(meta);
        doAnswer(inv -> sneakyThrow(new InterruptedException("probe interrupted"))).when(meta).supportsMultipleOpenResults();

        final Method method = JdbcUtil.class.getDeclaredMethod("supportsMultipleOpenResults", Statement.class);
        method.setAccessible(true);
        try {
            final boolean result = (boolean) method.invoke(null, stmt);
            assertTrue(result);
            assertTrue(Thread.currentThread().isInterrupted(), "interrupt flag must be restored");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void f265_extractDataUnlessCancelled_checksCancelledBeforeMetaDataAndStatement() throws Exception {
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
    void f267_runWithTableProbeSavepoint_checksGetAutoCommitOnlyOnceInTransaction() throws Exception {
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        final Savepoint sp = mock(Savepoint.class);
        when(conn.getAutoCommit()).thenReturn(false);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(conn.setSavepoint()).thenReturn(sp);

        final String out = JdbcUtil.runWithTableProbeSavepoint(conn, () -> "ok");
        assertEquals("ok", out);
        verify(conn, times(1)).getAutoCommit();
        verify(conn, times(1)).setSavepoint();
    }

    @Test
    void f268_parseH2SchemaSearchPath_requiresWhitespaceBoundary() {
        assertEquals(List.of(), JdbcUtil.parseH2SchemaSearchPath("SET SCHEMA_SEARCH_PATH_EXTRA foo"));
        assertEquals(List.of("PUBLIC", "APP"), JdbcUtil.parseH2SchemaSearchPath("SET SCHEMA_SEARCH_PATH PUBLIC, APP"));
    }

    @Test
    void f269_resolvePluralPrefix_detectsAliasedOrNormalizedExistingPrefixes() {
        final BeanInfo beanInfo = ParserUtil.getBeanInfo(OrderBean.class);

        final List<String> labels1 = Arrays.asList("orderItems.id", "order_item.name");
        assertEquals("order_item.name", JdbcUtil.checkPrefix(beanInfo, "order_item.name", null, labels1));

        final List<String> labels2 = Arrays.asList("order_items.id", "orderItem.name");
        assertEquals("orderItem.name", JdbcUtil.checkPrefix(beanInfo, "orderItem.name", null, labels2));

        final List<String> singularOnly = Arrays.asList("order_item.name");
        assertEquals("orderItems.name", JdbcUtil.checkPrefix(beanInfo, "order_item.name", null, singularOnly));
    }

    @Test
    void f270_readOutParameter_doesNotCloseEchoedResultSetInput() throws Exception {
        final CallableStatement cstmt = mock(CallableStatement.class);
        final ResultSet echoedRs = mock(ResultSet.class);
        final ResultSetMetaData rsMeta = mock(ResultSetMetaData.class);
        when(echoedRs.getMetaData()).thenReturn(rsMeta);
        when(rsMeta.getColumnCount()).thenReturn(1);
        when(rsMeta.getColumnLabel(1)).thenReturn("v");
        when(rsMeta.getColumnType(1)).thenReturn(Types.VARCHAR);
        when(echoedRs.next()).thenReturn(true, false);
        when(echoedRs.getObject(1)).thenReturn("hello");
        when(cstmt.getObject(1)).thenReturn(echoedRs);

        final Jdbc.OutParam outParam = new Jdbc.OutParam(1, null, Types.REF_CURSOR, null, 0);

        final Dataset ds;
        final Object previous = DaoImpl.BoundInputs.enter(new Object[] { echoedRs });
        try {
            DaoImpl.BoundInputs.observe(echoedRs);
            final Jdbc.OutParamResult outResult = JdbcUtil.getOutParameters(cstmt, List.of(outParam));
            ds = outResult.getOutParamValue(1);
        } finally {
            DaoImpl.BoundInputs.restore(previous);
        }

        assertEquals(1, ds.size());
        assertEquals("hello", ds.get(0, 0));
        verify(echoedRs, never()).close();
    }

    @Test
    void f271_toQualifiedSqlIdentifier_handlesNullDatabaseMetaDataWithoutNpe() throws Exception {
        final Connection conn = mock(Connection.class);
        when(conn.getMetaData()).thenReturn(null);

        assertEquals("users", JdbcUtil.toQualifiedSqlIdentifier(conn, "users", "tableName"));
    }

    @Test
    void f273_recoverRowCells_isolatesFailuresAcrossNonListCollectionElements() {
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

    @Test
    void f274_dropTableIfExists_readsMetaDataOnceForIdentifierAndTableExists() throws Exception {
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        final ResultSet emptyTables = mock(ResultSet.class);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.storesUpperCaseIdentifiers()).thenReturn(true);
        when(meta.supportsSchemasInTableDefinitions()).thenReturn(true);
        when(conn.getSchema()).thenReturn("PUBLIC");
        when(meta.getSearchStringEscape()).thenReturn("\\");
        when(meta.getTables(any(), any(), any(), any())).thenReturn(emptyTables);
        when(emptyTables.next()).thenReturn(false);
        when(conn.prepareStatement(anyString())).thenThrow(new SQLException("Table not found", "42S02"));

        assertFalse(JdbcUtil.dropTableIfExists(conn, "missing_table"));
        verify(conn, times(1)).getMetaData();
        verify(meta, times(1)).storesUpperCaseIdentifiers();
    }

    @Test
    void f277_mayRunInTransaction_catchesIllegalStateExceptionFromCyclicProxy() {
        final TransactionAwareDataSourceProxy proxyA = new TransactionAwareDataSourceProxy();
        final TransactionAwareDataSourceProxy proxyB = new TransactionAwareDataSourceProxy(proxyA);
        proxyA.setTargetDataSource(proxyB);

        final DataSource otherDs = mock(DataSource.class);
        final ConnectionHolder holder = new ConnectionHolder(mock(Connection.class));
        holder.setSynchronizedWithTransaction(true);
        TransactionSynchronizationManager.bindResource(otherDs, holder);
        try {
            // While a Spring suspension on another DataSource is active, isSpringTransactionalUsed(proxyA)
            // triggers unwrapSpringDataSource(proxyA) -> IllegalStateException, which mayRunInTransaction must
            // catch and conservatively return true instead of throwing.
            assertTrue(JdbcUtil.callOutsideTransaction(otherDs, () -> JdbcUtil.mayRunInTransaction(proxyA)));
        } finally {
            TransactionSynchronizationManager.unbindResourceIfPossible(otherDs);
        }
    }

    @Test
    void f278_watchCompletion_handlesSyncClearedDuringProxyUnwrap() {
        final DataSource realDs = mock(DataSource.class);
        final ConnectionHolder holder = new ConnectionHolder(mock(Connection.class));
        holder.setSynchronizedWithTransaction(true);
        final DataSource clearingProxy = mock(DataSource.class, org.mockito.Mockito.withSettings().extraInterfaces(InfrastructureProxy.class));
        when(((InfrastructureProxy) clearingProxy).getWrappedObject()).thenAnswer(inv -> {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.clearSynchronization();
            }
            return realDs;
        });

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.bindResource(realDs, holder);
        try {
            assertDoesNotThrow(() -> JdbcUtil.SpringRollbackActions.watchCompletion(clearingProxy));
        } finally {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.clearSynchronization();
            }
            TransactionSynchronizationManager.unbindResourceIfPossible(realDs);
        }
    }

    @Test
    void f280_and_f281_entityTransactionTypeAndRefersToCacheFields() throws Exception {
        final Class<?> actionsClass = Class.forName("com.landawn.abacus.jdbc.JdbcUtil$SpringRollbackActions");

        final Method entityTxType = actionsClass.getDeclaredMethod("entityTransactionType", Class.class);
        entityTxType.setAccessible(true);
        assertThrows(NoSuchMethodException.class, () -> {
            try {
                entityTxType.invoke(null, UnrelatedEntityTransactionImpl.class);
            } catch (final java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            }
        });

        final Method refersTo = actionsClass.getDeclaredMethod("refersTo", Object.class, Object.class);
        refersTo.setAccessible(true);
        final Object em = new Object();
        final SubHandle handle = new SubHandle(em);
        assertTrue((boolean) refersTo.invoke(null, handle, em));
        assertTrue((boolean) refersTo.invoke(null, handle, em));
        assertFalse((boolean) refersTo.invoke(null, handle, new Object()));
    }

    @Test
    void f218_batchProjectionContainsRows_descendsIntoTuple3TripleAndPair() {
        final BeanInfo beanInfo = ParserUtil.getBeanInfo(RowEntity.class);
        final PropInfo idProp = beanInfo.getPropInfo("id");
        final RowEntity row = new RowEntity();
        row.setId(42L);
        final Dao<?, ?> dao = mock(Dao.class);

        try (BatchProjection ignored = new BatchProjection(dao, beanInfo, new PropInfo[] { idProp }, new BatchProjection.Handles())) {
            assertTrue(BatchProjection.containsRows(Tuple.of("a", 1, row)));
            assertTrue(BatchProjection.containsRows(Triple.of("a", row, "c")));
            assertTrue(BatchProjection.containsRows(Pair.of("k", row)));
            assertTrue(BatchProjection.containsRows(Map.entry(row, "v")));
            assertFalse(BatchProjection.containsRows(Tuple.of("a", 1, "b")));
            assertFalse(BatchProjection.containsRows(Triple.of("a", "b", "c")));
            assertFalse(BatchProjection.containsRows(Pair.of("k", "v")));
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> Object sneakyThrow(final Throwable t) throws E {
        throw (E) t;
    }
}
