package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.Tuple.Tuple2;

class CallableQueryD5FixesTest extends TestBase {

    public static class AliasedStreamBean {
        private final InputStream stream;

        public AliasedStreamBean(final InputStream stream) {
            this.stream = stream;
        }

        public InputStream getA() {
            return stream;
        }

        public void setA(final InputStream ignored) {
            // Bean marker setter
        }

        public InputStream getB() {
            return stream;
        }

        public void setB(final InputStream ignored) {
            // Bean marker setter
        }
    }

    @Test
    void f125_crossThreadSharedStreamDoesNotCloseTransactionalCallableQuery() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final CallableStatement stmt = mock(CallableStatement.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareCall("{call p(?, ?)}")).thenReturn(stmt);
        when(conn.getAutoCommit()).thenReturn(true);

        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
            final CallableQuery query = JdbcUtil.prepareCallableQuery(ds, "{call p(?, ?)}");
            final ByteArrayInputStream shared = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
            final AliasedStreamBean bean = new AliasedStreamBean(shared);

            final AtomicReference<Throwable> mapErr = new AtomicReference<>();
            final AtomicReference<Throwable> beanErr = new AtomicReference<>();
            final AtomicReference<Throwable> subsetErr = new AtomicReference<>();

            final Thread other = new Thread(() -> {
                mapErr.set(assertThrows(IllegalStateException.class, () -> query.setParameters(Map.of("a", shared, "b", shared))));
                beanErr.set(assertThrows(IllegalStateException.class, () -> query.setParameters(bean)));
                subsetErr.set(assertThrows(IllegalStateException.class, () -> query.setParameters(bean, List.of("a", "b"))));
            }, "callable-non-owner");
            other.start();
            other.join();

            assertTrue(mapErr.get() instanceof IllegalStateException);
            assertTrue(beanErr.get() instanceof IllegalStateException);
            assertTrue(subsetErr.get() instanceof IllegalStateException);
            assertEquals(3, shared.available());
            assertFalse(query.isClosed);
            verify(stmt, never()).close();
            verify(stmt, never()).clearParameters();

            // Owner thread can still execute cleanly.
            query.execute();
            tran.commit();
        }
    }

    @Test
    void f125_postTransactionSharedStreamKeepsReusableCallableQueryOpen() throws Exception {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final CallableStatement stmt = mock(CallableStatement.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareCall("{call p(?, ?)}")).thenReturn(stmt);
        when(conn.getAutoCommit()).thenReturn(true);

        final CallableQuery query;
        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
            query = JdbcUtil.prepareCallableQuery(ds, "{call p(?, ?)}").closeAfterExecution(false);
            tran.commit();
        }

        final ByteArrayInputStream shared = new ByteArrayInputStream(new byte[] { 4, 5 });
        assertThrows(IllegalStateException.class, () -> query.setParameters(Map.of("a", shared, "b", shared)));
        assertEquals(2, shared.available());
        assertFalse(query.isClosed);
        verify(stmt, never()).close();
    }

    @Test
    void f126_intAndLongStreamOverloadsDispatchToMatchingCallableStatementMethods() throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        final InputStream ascii = new ByteArrayInputStream(new byte[] { 65, 66 });
        final InputStream bin = new ByteArrayInputStream(new byte[] { 1, 2 });
        final Reader chars = new StringReader("hi");

        try (CallableQuery query = new CallableQuery(stmt)) {
            query.setAsciiStream("a1", ascii, 2);
            query.setAsciiStream("a2", ascii, 2L);
            query.setBinaryStream("b1", bin, 2);
            query.setBinaryStream("b2", bin, 2L);
            query.setCharacterStream("c1", chars, 2);
            query.setCharacterStream("c2", chars, 2L);
        }

        verify(stmt).setAsciiStream("a1", ascii, 2);
        verify(stmt).setAsciiStream("a2", ascii, 2L);
        verify(stmt).setBinaryStream("b1", bin, 2);
        verify(stmt).setBinaryStream("b2", bin, 2L);
        verify(stmt).setCharacterStream("c1", chars, 2);
        verify(stmt).setCharacterStream("c2", chars, 2L);
    }

    @Test
    void f127_f130_listAndGetOutParametersReturnsEmptyListWhenNoResultSet() throws SQLException {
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
    void f129_nullParameterNamesToSetClosesQueryOnce() throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        final AliasedStreamBean bean = new AliasedStreamBean(new ByteArrayInputStream(new byte[0]));
        final CallableQuery query = new CallableQuery(stmt);

        assertThrows(IllegalArgumentException.class, () -> query.setParameters(bean, (Collection<String>) null));
        verify(stmt, times(1)).close();
    }
}
