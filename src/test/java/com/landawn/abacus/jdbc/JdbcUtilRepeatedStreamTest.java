package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.JdbcUtilStreamBindingTest.EncodedInput;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Holder;

@Tag("2025")
public class JdbcUtilRepeatedStreamTest extends TestBase {
    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void positionalRowsCaptureMutableHoldersBeforeAdvancing(final boolean batch, final boolean randomAccess) throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final InputStream first = new ByteArrayInputStream(new byte[] { 1 });
        final InputStream second = new ByteArrayInputStream(new byte[] { 2 });
        final Holder<InputStream> holder = Holder.of(first);
        class LazyRow extends AbstractList<Holder<InputStream>> {
            @Override
            public Holder<InputStream> get(final int index) {
                holder.setValue(index == 0 ? first : second);
                return holder;
            }

            @Override
            public int size() {
                return 2;
            }
        }
        class IndexedRow extends LazyRow implements RandomAccess {
        }
        final List<?> row = randomAccess ? new IndexedRow() : new LazyRow();
        final String sql = "INSERT INTO sample VALUES (?, ?)";
        if (batch) {
            final Connection connection = mock(Connection.class);
            when(connection.prepareStatement(sql)).thenReturn(stmt);
            JdbcUtil.prepareBatchStmt(connection, sql, List.of(row));
            verify(stmt).addBatch();
        } else {
            JdbcUtil.setParameters(ParsedSql.parse(sql), stmt, new Object[] { row });
        }

        verify(stmt).setBinaryStream(1, first);
        verify(stmt).setBinaryStream(2, second);
    }

    @Test
    void differentNamesCanReuseAMutableHolderWithoutReplacingEarlierValues() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final InputStream first = new ByteArrayInputStream(new byte[] { 1 });
        final InputStream second = new ByteArrayInputStream(new byte[] { 2 });
        final Holder<InputStream> holder = Holder.of(first);
        final Map<String, Object> row = new java.util.HashMap<>(Map.of("a", holder, "b", holder)) {
            @Override
            public Object get(final Object key) {
                if ("b".equals(key)) {
                    holder.setValue(second);
                }
                return super.get(key);
            }
        };

        JdbcUtil.setParameters(ParsedSql.parse("select :a, :b, :a"), stmt, new Object[] { row });

        final ArgumentCaptor<InputStream> inputs = ArgumentCaptor.forClass(InputStream.class);
        verify(stmt, times(3)).setBinaryStream(anyInt(), inputs.capture());
        final List<InputStream> bound = inputs.getAllValues();
        assertEquals(1, bound.get(0).read());
        assertSame(second, bound.get(1), "The unshared value stays lazy");
        assertEquals(1, bound.get(2).read());
        assertEquals(2, second.read());
    }

    @Tag("integration")
    @Test
    void directAndBatchExecutionReplayNamedStreamsAndReaders() throws Exception {
        for (int mode = 0; mode < 3; mode++) {
            for (int kind = 0; kind < 4; kind++) {
                try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:raw_replay");
                     Statement stmt = conn.createStatement()) {
                    stmt.execute("create table t(a varbinary, b varbinary, c clob, d clob)");
                    Object parameters = parameters(kind);
                    String sql = "insert into t values (:p, :p, :r, :r)";
                    if (mode == 0) {
                        assertEquals(1, JdbcUtil.executeUpdate(conn, sql, parameters));
                    } else if (mode == 1) {
                        assertEquals(2, JdbcUtil.executeBatchUpdate(conn, sql, List.of(parameters, parameters(kind)), 1));
                    } else {
                        assertEquals(2, JdbcUtil.executeLargeBatchUpdate(conn, sql, List.of(parameters, parameters(kind)), 1));
                    }
                    try (ResultSet rows = stmt.executeQuery("select * from t")) {
                        int count = 0;
                        while (rows.next()) {
                            assertArrayEquals(new byte[] { 1, 2, 3 }, rows.getBytes(1));
                            assertArrayEquals(new byte[] { 1, 2, 3 }, rows.getBytes(2));
                            assertEquals("a\u03b2c", rows.getString(3));
                            assertEquals("a\u03b2c", rows.getString(4));
                            count++;
                        }
                        assertEquals(mode == 0 ? 1 : 2, count);
                    }
                }
            }
        }
    }

    private static Object parameters(int kind) {
        InputStream input = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        Reader reader = new StringReader("a\u03b2c");
        return switch (kind) {
            case 0 -> Map.of("p", input, "r", reader);
            case 1 -> new StreamBean(input, reader);
            case 2 -> new StreamRecord(input, reader);
            default -> EntityId.of("p", input, "r", reader);
        };
    }

    @Test
    void deferredDriverReceivesIndependentCursorsAndSingleNamesRemainLazy() throws Exception {
        PreparedStatement stmt = mock(PreparedStatement.class);
        List<InputStream> bound = new ArrayList<>();
        doAnswer(call -> {
            bound.add(call.getArgument(1));
            return null;
        }).when(stmt).setBinaryStream(anyInt(), any(InputStream.class));
        ByteArrayInputStream input = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        ByteArrayInputStream other = new ByteArrayInputStream(new byte[] { 9 });
        JdbcUtil.setParameters(ParsedSql.parse("select :p, :q, :p, :p, :q"), stmt, new Object[] { Map.of("p", input, "q", other) });
        assertEquals(5, bound.size());
        for (int i = 0; i < bound.size(); i++) {
            assertArrayEquals(i == 1 || i == 4 ? new byte[] { 9 } : new byte[] { 1, 2, 3 }, bound.get(i).readAllBytes());
        }
        bound.clear();
        ByteArrayInputStream single = new ByteArrayInputStream(new byte[] { 4 });
        JdbcUtil.setParameters(ParsedSql.parse("select :p"), stmt, new Object[] { Map.of("p", single) });
        assertSame(single, bound.get(0));
        assertEquals(1, single.available());
    }

    @Test
    void aliasesUseIdentityAndLeaveUnsharedStreamsLazy() throws Exception {
        for (final boolean named : List.of(false, true)) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final ParsedSql sql = ParsedSql.parse("select :a, :b, :scalar, :other, :b");
            final InputStream shared = new EqualStream(1);
            final InputStream single = new EqualStream(2);
            final Map<String, Object> parameters = Map.of("a", shared, "b", shared, "scalar", 42, "other", single);
            if (named) {
                try (NamedQuery query = new NamedQuery(stmt, sql)) {
                    query.setParameters(parameters);
                }
            } else {
                JdbcUtil.setParameters(sql, stmt, new Object[] { parameters });
            }

            final ArgumentCaptor<InputStream> contents = ArgumentCaptor.forClass(InputStream.class);
            verify(stmt).setInt(3, 42);
            verify(stmt, times(4)).setBinaryStream(anyInt(), contents.capture());
            final List<InputStream> streams = contents.getAllValues();
            assertSame(single, streams.get(2));
            assertEquals(1, single.available());
            for (int i = 0; i < streams.size(); i++) {
                assertEquals(i == 2 ? 2 : 1, streams.get(i).read());
            }
        }
    }

    @Test
    void lateLookupFailureLeavesSharedSourcesUnread() throws Exception {
        final ParsedSql sql = ParsedSql.parse("select :a, :b, :last");
        final ByteArrayInputStream input = new ByteArrayInputStream(new byte[] { 1, 2 });
        final IllegalStateException expected = new IllegalStateException("last value unavailable");
        final Map<String, Object> values = new java.util.HashMap<>(Map.of("a", input, "b", input, "last", 3)) {
            @Override
            public Object get(final Object key) {
                if ("last".equals(key)) {
                    throw expected;
                }

                return super.get(key);
            }
        };

        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, sql);
        assertSame(expected, assertThrows(IllegalStateException.class, () -> query.setParameters(values)));
        assertEquals(2, input.available());
        verify(stmt, never()).setBinaryStream(anyInt(), any(InputStream.class));
        verify(stmt).close();
    }

    @Test
    void closedStatementsRejectAliasedNamesWithoutReadingTheSource() throws Exception {
        final ParsedSql sql = ParsedSql.parse("select :a, :b");
        final ByteArrayInputStream input = new ByteArrayInputStream(new byte[] { 1, 2 });
        final Map<String, InputStream> values = Map.of("a", input, "b", input);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        when(stmt.isClosed()).thenReturn(true);
        assertThrows(SQLException.class, () -> JdbcUtil.setParameters(sql, stmt, new Object[] { values }));

        final NamedQuery query = new NamedQuery(stmt, sql);
        query.close();
        assertThrows(IllegalStateException.class, () -> query.setParameters(values));
        assertEquals(2, input.available());
        verify(stmt, never()).setBinaryStream(anyInt(), any(InputStream.class));
    }

    private static final class EqualStream extends ByteArrayInputStream {
        EqualStream(final int value) {
            super(new byte[] { (byte) value });
        }

        @Override
        public boolean equals(final Object obj) {
            return obj instanceof EqualStream;
        }

        @Override
        public int hashCode() {
            return 1;
        }
    }

    @Test
    void unsupportedStatementStateCheckStillAllowsIndependentReplayCursors() throws Exception {
        final byte[] bytes = { 1, 2, 3 };
        for (final Throwable unsupported : List.of(new SQLFeatureNotSupportedException(), new UnsupportedOperationException(), new AbstractMethodError())) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            when(stmt.isClosed()).thenThrow(unsupported);

            JdbcUtil.setParameters(ParsedSql.parse("select :p, :p"), stmt, new Object[] { Map.of("p", new ByteArrayInputStream(bytes)) });

            final ArgumentCaptor<InputStream> bound = ArgumentCaptor.forClass(InputStream.class);
            verify(stmt, times(2)).setBinaryStream(anyInt(), bound.capture());
            assertArrayEquals(bytes, bound.getAllValues().get(0).readAllBytes());
            assertArrayEquals(bytes, bound.getAllValues().get(1).readAllBytes());
        }
    }

    @Test
    void validationAndClosedStatementDoNotConsumeStreams() throws Exception {
        PreparedStatement stmt = mock(PreparedStatement.class);
        ByteArrayInputStream input = new ByteArrayInputStream(new byte[] { 1, 2, 3 });
        assertThrows(IllegalArgumentException.class,
                () -> JdbcUtil.setParameters(ParsedSql.parse("select :p, :p, :missing"), stmt, new Object[] { Map.of("p", input) }));
        assertEquals(3, input.available());
        when(stmt.isClosed()).thenReturn(true);
        assertThrows(SQLException.class, () -> JdbcUtil.setParameters(ParsedSql.parse("select :p, :p"), stmt, new Object[] { Map.of("p", input) }));
        assertEquals(3, input.available());
        final SQLException failure = new SQLException("connection lost");
        when(stmt.isClosed()).thenThrow(failure);
        assertSame(failure,
                assertThrows(SQLException.class, () -> JdbcUtil.setParameters(ParsedSql.parse("select :p, :p"), stmt, new Object[] { Map.of("p", input) })));
        assertEquals(3, input.available());
        verify(stmt, never()).setBinaryStream(anyInt(), any(InputStream.class));
    }

    @Tag("integration")
    @Test
    void repeatedBeanGetterIsEvaluatedOnce() throws Exception {
        CountingBean bean = new CountingBean();
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:raw_replay_getter")) {
            JdbcUtil.prepareStmt(conn, "select :p, :p", new Object[] { bean }).close();
            assertEquals(1, bean.calls);
        }
    }

    @Test
    void bufferingFailurePreservesCauseAndClosesOnlyTheStatement() throws Exception {
        IOException cause = new IOException("unreadable payload");
        InputStream input = new InputStream() {
            @Override
            public int read() throws IOException {
                throw cause;
            }

            @Override
            public void close() {
                fail("caller owns the stream");
            }
        };
        Connection conn = mock(Connection.class);
        PreparedStatement stmt = mock(PreparedStatement.class);
        when(conn.prepareStatement("select ?, ?")).thenReturn(stmt);
        SQLException thrown = assertThrows(SQLException.class, () -> JdbcUtil.prepareStmt(conn, "select :p, :p", Map.of("p", input)));
        assertSame(cause, thrown.getCause());
        verify(stmt).close();
        verify(stmt, never()).setBinaryStream(anyInt(), any(InputStream.class));
        verify(conn, never()).close();
    }

    @Test
    void customTypesReceiveTheOriginalStreamWithoutBuffering() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final ParsedSql sql = ParsedSql.parse("select :p, :p");
        try (EncodedInput input = new EncodedInput()) {
            JdbcUtil.setParameters(sql, stmt, new Object[] { Map.of("p", input) });
            verify(stmt).setString(1, "converted");
            verify(stmt).setString(2, "converted");
            assertEquals(2, input.bindings);
            assertEquals(1, input.read());
        }
    }

    public record StreamRecord(InputStream p, Reader r) {
    }

    public static class StreamBean {
        @com.landawn.abacus.annotation.Type("BinaryStream")
        private InputStream p;
        @com.landawn.abacus.annotation.Type("CharacterStream")
        private Reader r;

        public StreamBean() {
        }

        StreamBean(InputStream p, Reader r) {
            this.p = p;
            this.r = r;
        }

        public InputStream getP() {
            return p;
        }

        public void setP(InputStream p) {
            this.p = p;
        }

        public Reader getR() {
            return r;
        }

        public void setR(Reader r) {
            this.r = r;
        }
    }

    public static class CountingBean {
        private int calls;

        public InputStream getP() {
            calls++;
            return new ByteArrayInputStream(new byte[] { 1 });
        }

        public void setP(InputStream p) {
        }
    }
}
