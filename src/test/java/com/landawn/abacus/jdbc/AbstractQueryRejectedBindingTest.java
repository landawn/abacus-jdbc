package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Throwables;

/**
 * A binding call that the open check rejects, because it comes from another thread than the transaction's or after the
 * transaction has completed, follows the check's own closing policy on every path: the owner thread's query stays open.
 */
@Tag("integration")
class AbstractQueryRejectedBindingTest extends TestBase {
    private JdbcDataSource ds;

    @BeforeEach
    void setUp() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:rejected_binding_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (var conn = ds.getConnection();
             var stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE t (id INT PRIMARY KEY, n INT, a VARBINARY(10), b VARBINARY(10))");
            stmt.execute("INSERT INTO t (id) VALUES (1)");
        }
    }

    @AfterEach
    void dropDatabase() throws SQLException {
        try (var conn = ds.getConnection();
             var stmt = conn.createStatement()) {
            stmt.execute("SHUTDOWN");
        }
    }

    public static class Inputs {
        private InputStream a;
        private InputStream b;

        public InputStream getA() {
            return a;
        }

        public void setA(final InputStream a) {
            this.a = a;
        }

        public InputStream getB() {
            return b;
        }

        public void setB(final InputStream b) {
            this.b = b;
        }
    }

    private record Call(String name, String sql, Throwables.BiConsumer<AbstractQuery<?, ?>, InputStream, SQLException> binding) {
        @Override
        public String toString() {
            return name;
        }
    }

    private static Call positional(final String name, final Throwables.BiConsumer<PreparedQuery, InputStream, SQLException> binding) {
        return new Call("PreparedQuery." + name, "UPDATE t SET a = ?, b = ?", (query, input) -> binding.accept((PreparedQuery) query, input));
    }

    private static Call named(final String name, final Throwables.BiConsumer<NamedQuery, InputStream, SQLException> binding) {
        return new Call("NamedQuery." + name, "UPDATE t SET a = :a, b = :b", (query, input) -> binding.accept((NamedQuery) query, input));
    }

    private static Call callable(final String name, final Throwables.BiConsumer<CallableQuery, InputStream, SQLException> binding) {
        return new Call("CallableQuery." + name, "{call CONCAT(?, ?)}", (query, input) -> binding.accept((CallableQuery) query, input));
    }

    private static Inputs inputs(final InputStream input) {
        final Inputs inputs = new Inputs();
        inputs.setA(input);
        inputs.setB(input);
        return inputs;
    }

    static List<Call> calls() {
        final List<Call> calls = new ArrayList<>();
        calls.add(positional("setParameters(Object[])", (q, in) -> q.setParameters(new Object[] { in, in })));
        calls.add(positional("setParameters(List)", (q, in) -> q.setParameters(List.of(in, in))));
        calls.add(positional("setParametersFrom", (q, in) -> q.setParametersFrom(1, new Object[] { in, in })));
        calls.add(positional("setObjectForIndices", (q, in) -> q.setObjectForIndices(in, 1, 2)));
        calls.add(positional("addBatchParameters(List)", (q, in) -> q.addBatchParameters(List.<Object> of(new Object[] { in, in }))));
        calls.add(positional("setParameters(setter)", (q, in) -> q.setParameters(stmt -> q.setParameters(new Object[] { in, in }))));
        calls.add(positional("setParameters(x, setter)", (q, in) -> q.setParameters(in, (stmt, x) -> q.setParameters(new Object[] { x, x }))));
        calls.add(positional("settParameters(setter)", (q, in) -> q.settParameters(it -> it.setParameters(new Object[] { in, in }))));
        calls.add(positional("settParameters(x, setter)", (q, in) -> q.settParameters(in, (it, x) -> it.setParameters(new Object[] { x, x }))));
        calls.add(positional("settParameters(setter wrapping the rejection)", (q, in) -> q.settParameters(it -> {
            try {
                it.setParameters(new Object[] { in, in });
            } catch (final IllegalStateException e) {
                throw new IllegalStateException("wrapped: " + e.getMessage(), e);
            }
        })));

        calls.add(named("setParameters(Map)", (q, in) -> q.setParameters(Map.of("a", in, "b", in))));
        calls.add(named("setParameters(EntityId)", (q, in) -> q.setParameters(EntityId.of("a", in, "b", in))));
        calls.add(named("setParameters((Object) Map)", (q, in) -> q.setParameters((Object) Map.of("a", in, "b", in))));
        calls.add(named("setParameters((Object) EntityId)", (q, in) -> q.setParameters((Object) EntityId.of("a", in, "b", in))));
        calls.add(named("setParameters((Object) List)", (q, in) -> q.setParameters((Object) List.of(in, in))));
        calls.add(named("setParameters((Object) Object[])", (q, in) -> q.setParameters((Object) new Object[] { in, in })));
        calls.add(named("setParameters(bean)", (q, in) -> q.setParameters(inputs(in))));
        calls.add(named("setParameters(bean, names)", (q, in) -> q.setParameters(inputs(in), List.of("a", "b"))));
        calls.add(named("setParameters(x, setter)", (q, in) -> q.setParameters(in, (sql, it, x) -> it.setParameters(Map.of("a", x, "b", x)))));
        calls.add(named("settParameters(x, setter)", (q, in) -> q.settParameters(in, (it, x) -> it.setParameters(Map.of("a", x, "b", x)))));
        calls.add(named("addBatchParameters(List)", (q, in) -> q.addBatchParameters(List.of(Map.of("a", in, "b", in)))));

        calls.add(callable("setParameters(Map)", (q, in) -> q.setParameters(Map.of("a", in, "b", in))));
        calls.add(callable("setParameters((Object) Map)", (q, in) -> q.setParameters((Object) Map.of("a", in, "b", in))));
        calls.add(callable("setParameters(bean)", (q, in) -> q.setParameters(inputs(in))));
        calls.add(callable("setParameters(bean, names)", (q, in) -> q.setParameters(inputs(in), List.of("a", "b"))));
        calls.add(callable("settParameters(x, setter)", (q, in) -> q.settParameters(in, (it, x) -> it.setParameters(Map.of("a", x, "b", x)))));
        return calls;
    }

    private AbstractQuery<?, ?> prepare(final Call call) throws SQLException {
        return call.name().startsWith("Named") ? JdbcUtil.prepareNamedQuery(ds, call.sql())
                : call.name().startsWith("Callable") ? JdbcUtil.prepareCallableQuery(ds, call.sql()) : JdbcUtil.prepareQuery(ds, call.sql());
    }

    private static Throwable failureOnAnotherThread(final Throwables.Runnable<? extends Exception> action) throws InterruptedException {
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread other = new Thread(() -> {
            try {
                action.run();
            } catch (final Throwable e) {
                failure.set(e);
            }
        }, "not-the-owner");
        other.start();
        other.join();
        return failure.get();
    }

    @ParameterizedTest
    @MethodSource("calls")
    void aCallOnAnotherThreadLeavesTheOwnersQueryOpen(final Call call) throws Exception {
        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds);
             AbstractQuery<?, ?> query = prepare(call)) {
            final ByteArrayInputStream input = new ByteArrayInputStream(new byte[] { 1, 2 });

            final Throwable failure = failureOnAnotherThread(() -> call.binding().accept(query, input));

            assertInstanceOf(IllegalStateException.class, failure);
            assertTrue(failure.getMessage().contains("cannot be used from thread 'not-the-owner'"), failure.getMessage());
            assertFalse(query.isClosed);
            assertFalse(query.stmt.isClosed());
            assertEquals(2, input.available(), "the input must not be consumed");

            if (!(query instanceof CallableQuery)) {
                assertEquals(1, query.setBytes(1, new byte[] { 3 }).setBytes(2, new byte[] { 4 }).update());
            }
            tran.commit();
        }
    }

    @ParameterizedTest
    @MethodSource("calls")
    void aCallAfterTheTransactionClosesOnlyAnAutoClosingQuery(final Call call) throws Exception {
        final AbstractQuery<?, ?> autoClosing;
        final AbstractQuery<?, ?> reusable;
        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
            autoClosing = prepare(call);
            reusable = prepare(call);
            reusable.closeAfterExecution(false);
            tran.commit();
        }
        final ByteArrayInputStream input = new ByteArrayInputStream(new byte[] { 1, 2 });

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> call.binding().accept(autoClosing, input));
        assertTrue(failure.getMessage().contains("has completed"), failure.getMessage());
        assertTrue(autoClosing.isClosed);

        final IllegalStateException reusableFailure = assertThrows(IllegalStateException.class, () -> call.binding().accept(reusable, input));
        assertEquals(failure.getMessage(), reusableFailure.getMessage());
        assertFalse(reusable.isClosed);
        assertEquals(2, input.available());
        reusable.close();
    }

    // The failure passes through one or two cleanups (of the buffering, and of each binding method around it).
    @ParameterizedTest
    @MethodSource("calls")
    void aFailedBindingOnTheOwnersThreadClosesTheQueryAndItsConnectionOnce(final Call call) throws Exception {
        final IOException readFailure = new IOException("read");
        final InputStream input = new InputStream() {
            @Override
            public int read() throws IOException {
                throw readFailure;
            }
        };

        for (final boolean closeAfterExecution : new boolean[] { true, false }) {
            final AtomicInteger closed = new AtomicInteger();
            final AbstractQuery<?, ?> query = prepare(call);
            query.closeAfterExecution(closeAfterExecution);
            query.onClose(closed::incrementAndGet);
            final Connection connection = query.stmt.getConnection();

            final Throwable failure = assertThrows(Throwable.class, () -> call.binding().accept(query, input));

            assertSame(readFailure, failure.getCause(), () -> "unexpected failure: " + failure);
            assertEquals(1, closed.get());
            assertTrue(query.stmt.isClosed());
            assertTrue(connection.isClosed());
        }

        // In a transaction, only the statement is closed: the connection belongs to the transaction.
        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
            final AbstractQuery<?, ?> query = prepare(call);
            final Connection connection = query.stmt.getConnection();

            assertThrows(Throwable.class, () -> call.binding().accept(query, input));

            assertTrue(query.stmt.isClosed());
            assertFalse(connection.isClosed());
            assertEquals(1, JdbcUtil.prepareQuery(ds, "UPDATE t SET a = NULL").update());
        }
    }

    @Test
    void aKeptRejectionDoesNotRetainTheQuery() throws Exception {
        final AtomicReference<IllegalStateException> rejection = new AtomicReference<>();
        final WeakReference<PreparedQuery> query = rejectedQuery(rejection);

        for (int i = 0; i < 50 && query.get() != null; i++) {
            System.gc();
            Thread.sleep(20);
        }

        assertTrue(rejection.get().getMessage().contains("has completed"), rejection.get().getMessage());
        assertNull(query.get());
    }

    private WeakReference<PreparedQuery> rejectedQuery(final AtomicReference<IllegalStateException> rejection) throws SQLException {
        final PreparedQuery query;
        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
            query = JdbcUtil.prepareQuery(ds, "UPDATE t SET a = ?, b = ?");
            query.closeAfterExecution(false);
            tran.commit();
        }
        final InputStream input = new ByteArrayInputStream(new byte[] { 1 });
        rejection.set(assertThrows(IllegalStateException.class, () -> query.setParameters(new Object[] { input, input })));
        assertFalse(query.isClosed);
        query.close();
        return new WeakReference<>(query);
    }

    @Test
    void theRejectionOfOneQueryClosesAnotherQueryItPassesThrough() throws Exception {
        final AtomicReference<AbstractQuery<?, ?>> passedThrough = new AtomicReference<>();
        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds);
             PreparedQuery rejecting = JdbcUtil.prepareQuery(ds, "UPDATE t SET a = ?, b = ?")) {
            final InputStream input = new ByteArrayInputStream(new byte[] { 1 });

            final Throwable failure = failureOnAnotherThread(() -> {
                final PreparedQuery outer = JdbcUtil.prepareQuery(ds, "UPDATE t SET a = ?");
                passedThrough.set(outer);
                outer.settParameters(it -> rejecting.setParameters(new Object[] { input, input }));
            });

            assertInstanceOf(IllegalStateException.class, failure);
            assertTrue(passedThrough.get().isClosed);
            assertFalse(rejecting.isClosed);
        }
    }

    // The setter itself runs on the owner thread and has failed: the query is closed as for any other failure of a setter.
    @Test
    void aSetterRethrowingItsWorkersRejectionClosesTheQuery() throws Exception {
        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
            final PreparedQuery query = JdbcUtil.prepareQuery(ds, "UPDATE t SET a = ?, b = ?");
            final InputStream input = new ByteArrayInputStream(new byte[] { 1 });
            final AtomicReference<Throwable> rejection = new AtomicReference<>();

            final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> query.settParameters(it -> {
                try {
                    rejection.set(failureOnAnotherThread(() -> it.setParameters(new Object[] { input, input })));
                } catch (final InterruptedException e) {
                    throw new AssertionError(e);
                }
                assertFalse(it.isClosed);
                throw (IllegalStateException) rejection.get();
            }));

            assertSame(rejection.get(), thrown);
            assertTrue(query.isClosed);
        }
    }

    @Test
    void theRejectionIsSerializableAndDoesNotAffectQueriesAfterwards() throws Exception {
        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
            final PreparedQuery query = JdbcUtil.prepareQuery(ds, "UPDATE t SET a = ?, b = ?");
            final InputStream input = new ByteArrayInputStream(new byte[] { 1 });
            final Throwable rejection = failureOnAnotherThread(() -> query.setParameters(new Object[] { input, input }));

            final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (var out = new ObjectOutputStream(bytes)) {
                out.writeObject(rejection);
            }
            final IllegalStateException copy;
            try (var in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
                copy = (IllegalStateException) in.readObject();
            }

            assertEquals(rejection.getMessage(), copy.getMessage());
            assertSame(copy, assertThrows(IllegalStateException.class, () -> query.settParameters(it -> {
                throw copy;
            })));
            assertTrue(query.isClosed);
        }
    }

    /** An exception class of the application's whose accessor fails. */
    private static final class BrokenCauseException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final transient Throwable accessorFailure;

        BrokenCauseException(final Throwable accessorFailure) {
            this.accessorFailure = accessorFailure;
        }

        @Override
        public synchronized Throwable getCause() {
            throw JdbcFailures.<RuntimeException> rethrow(accessorFailure);
        }
    }

    // An accessor can fail with any Throwable, for example with a NoClassDefFoundError of a missing optional dependency.
    @Test
    void aSettersExceptionWithAFailingCauseAccessorClosesTheQueryAndPropagates() throws Exception {
        for (final Throwable accessorFailure : List.of(new UnsupportedOperationException("getCause"), new NoClassDefFoundError("getCause"),
                new IOException("undeclared"))) {
            final BrokenCauseException failure = new BrokenCauseException(accessorFailure);

            assertSame(failure, failureOfAClosingSetter(failure));
            assertArrayEquals(new Throwable[] { accessorFailure }, failure.getSuppressed());
        }
    }

    @Test
    void aVmErrorOfACauseAccessorTakesPrecedenceAndTheQueryIsClosed() throws Exception {
        final OutOfMemoryError vmError = new OutOfMemoryError("getCause");
        final BrokenCauseException failure = new BrokenCauseException(vmError);

        assertSame(vmError, failureOfAClosingSetter(failure));
        assertArrayEquals(new Throwable[] { failure }, vmError.getSuppressed());
    }

    private Throwable failureOfAClosingSetter(final RuntimeException setterFailure) throws SQLException {
        final PreparedQuery query = JdbcUtil.prepareQuery(ds, "UPDATE t SET a = ?");
        final Connection connection = query.stmt.getConnection();

        final Throwable thrown = assertThrows(Throwable.class, () -> query.settParameters(it -> {
            throw setterFailure;
        }));

        assertTrue(query.isClosed);
        assertTrue(query.stmt.isClosed());
        assertTrue(connection.isClosed());
        return thrown;
    }

    public static class Row extends Inputs {
        private int n;

        public int getN() {
            return n;
        }

        public void setN(final int n) {
            this.n = n;
        }
    }

    private static Row row(final int n, final InputStream input) {
        final Row row = new Row();
        row.setN(n);
        row.setA(input);
        row.setB(input);
        return row;
    }

    private static Call positionalRow(final String name, final Throwables.BiConsumer<PreparedQuery, InputStream, SQLException> binding) {
        return new Call("PreparedQuery." + name, "UPDATE t SET n = ?, a = ?, b = ?", (query, input) -> binding.accept((PreparedQuery) query, input));
    }

    private static Call namedRow(final String name, final Throwables.BiConsumer<NamedQuery, InputStream, SQLException> binding) {
        return new Call("NamedQuery." + name, "UPDATE t SET n = :n, a = :a, b = :b", (query, input) -> binding.accept((NamedQuery) query, input));
    }

    // Each call binds the number 99 to the first parameter before it comes to the stream that two others share.
    static List<Call> rowCalls() {
        final List<Call> calls = new ArrayList<>();
        calls.add(positionalRow("setParameters(Object, Object, Object)", (q, in) -> q.setParameters(99, in, in)));
        calls.add(positionalRow("setParameters(Object[])", (q, in) -> q.setParameters(new Object[] { 99, in, in })));
        calls.add(positionalRow("setParameters(List)", (q, in) -> q.setParameters(List.of(99, in, in))));
        calls.add(positionalRow("setParameters(List, Class)", (q, in) -> q.setParameters(List.of(99, in, in), Object.class)));
        calls.add(positionalRow("setParametersFrom(Object[])", (q, in) -> q.setParametersFrom(1, new Object[] { 99, in, in })));
        calls.add(positionalRow("setParameters(setter)", (q, in) -> q.setParameters(stmt -> {
            stmt.setInt(1, 99);
            q.setObjectForIndices(in, 2, 3);
        })));
        calls.add(positionalRow("settParameters(setter)", (q, in) -> q.settParameters(it -> it.setInt(1, 99).setObjectForIndices(in, 2, 3))));
        calls.add(positionalRow("settParameters(x, setter)", (q, in) -> q.settParameters(in, (it, x) -> it.setInt(1, 99).setObjectForIndices(x, 2, 3))));

        calls.add(namedRow("setParameters(Map)", (q, in) -> q.setParameters(Map.of("n", 99, "a", in, "b", in))));
        calls.add(namedRow("setParameters((Object) Map)", (q, in) -> q.setParameters((Object) Map.of("n", 99, "a", in, "b", in))));
        calls.add(namedRow("setParameters(EntityId)", (q, in) -> q.setParameters(EntityId.of("n", 99, "a", in, "b", in))));
        calls.add(namedRow("setParameters(bean)", (q, in) -> q.setParameters(row(99, in))));
        calls.add(namedRow("setParameters(bean, names)", (q, in) -> q.setParameters(row(99, in), List.of("n", "a", "b"))));
        calls.add(namedRow("setParameters(x, setter)", (q, in) -> q.setParameters(in, (sql, it, x) -> it.setInt("n", 99).setObjectForIndices(x, 2, 3))));
        return calls;
    }

    // Not only the query must survive the rejected call but also the values the owner thread has bound: it does not bind them again.
    @ParameterizedTest
    @MethodSource("rowCalls")
    void aRejectedCallOnAnotherThreadLeavesTheOwnersValuesBound(final Call call) throws Exception {
        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds);
             AbstractQuery<?, ?> query = prepare(call)) {
            query.setInt(1, 3).setBytes(2, new byte[] { 4 }).setBytes(3, new byte[] { 5 });

            final Throwable failure = failureOnAnotherThread(() -> call.binding().accept(query, new ByteArrayInputStream(new byte[] { 9 })));

            assertInstanceOf(IllegalStateException.class, failure);
            assertTrue(failure.getMessage().contains("cannot be used from thread 'not-the-owner'"), failure.getMessage());
            assertEquals(1, query.update());
            final Object[] stored = JdbcUtil.prepareQuery(ds, "SELECT n, a, b FROM t")
                    .findOnlyOne(rs -> new Object[] { rs.getInt(1), rs.getBytes(2), rs.getBytes(3) })
                    .orElseThrow();
            assertArrayEquals(new Object[] { 3, new byte[] { 4 }, new byte[] { 5 } }, stored);
        }
    }

    // The owner thread itself is not restricted, and the same calls bind the shared stream to both of its parameters.
    @ParameterizedTest
    @MethodSource("rowCalls")
    void theSameCallOnTheOwnersThreadBindsEveryValue(final Call call) throws Exception {
        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds);
             AbstractQuery<?, ?> query = prepare(call)) {
            call.binding().accept(query, new ByteArrayInputStream(new byte[] { 9 }));

            assertEquals(1, query.update());
            final Object[] stored = JdbcUtil.prepareQuery(ds, "SELECT n, a, b FROM t")
                    .findOnlyOne(rs -> new Object[] { rs.getInt(1), rs.getBytes(2), rs.getBytes(3) })
                    .orElseThrow();
            assertArrayEquals(new Object[] { 99, new byte[] { 9 }, new byte[] { 9 } }, stored);
        }
    }

    // None of these values needs buffering, so nothing would reject the call later on.
    static List<Call> plainValueCalls() {
        final List<Call> calls = new ArrayList<>();
        calls.add(positional("setParameters(2 Strings)", (q, in) -> q.setParameters("1", "2")));
        calls.add(positional("setParameters(3 Strings)", (q, in) -> q.setParameters("1", "2", "3")));
        calls.add(positional("setParameters(4 Strings)", (q, in) -> q.setParameters("1", "2", "3", "4")));
        calls.add(positional("setParameters(5 Strings)", (q, in) -> q.setParameters("1", "2", "3", "4", "5")));
        calls.add(positional("setParameters(6 Strings)", (q, in) -> q.setParameters("1", "2", "3", "4", "5", "6")));
        calls.add(positional("setParameters(7 Strings)", (q, in) -> q.setParameters("1", "2", "3", "4", "5", "6", "7")));
        calls.add(positional("setParameters(3 Objects)", (q, in) -> q.setParameters(1, 2, 3)));
        calls.add(positional("setParameters(4 Objects)", (q, in) -> q.setParameters(1, 2, 3, 4)));
        calls.add(positional("setParameters(5 Objects)", (q, in) -> q.setParameters(1, 2, 3, 4, 5)));
        calls.add(positional("setParameters(6 Objects)", (q, in) -> q.setParameters(1, 2, 3, 4, 5, 6)));
        calls.add(positional("setParameters(7 Objects)", (q, in) -> q.setParameters(1, 2, 3, 4, 5, 6, 7)));
        calls.add(positional("setParameters(8 Objects)", (q, in) -> q.setParameters(1, 2, 3, 4, 5, 6, 7, 8)));
        calls.add(positional("setParameters(9 Objects)", (q, in) -> q.setParameters(1, 2, 3, 4, 5, 6, 7, 8, 9)));
        calls.add(positional("setParameters(int[])", (q, in) -> q.setParameters(new int[] { 1 })));
        calls.add(positional("setParameters(long[])", (q, in) -> q.setParameters(new long[] { 1 })));
        calls.add(positional("setParameters(String[])", (q, in) -> q.setParameters(new String[] { "1" })));
        calls.add(positional("setParameters(Integer[])", (q, in) -> q.setParameters(new Integer[] { 1 })));
        calls.add(positional("setParameters(List)", (q, in) -> q.setParameters(List.of(1))));
        calls.add(positional("setParameters(List, Class)", (q, in) -> q.setParameters(List.of(1), Integer.class)));
        calls.add(positional("setParametersFrom(int[])", (q, in) -> q.setParametersFrom(2, new int[] { 1 })));
        calls.add(positional("setParametersFrom(long[])", (q, in) -> q.setParametersFrom(2, new long[] { 1 })));
        calls.add(positional("setParametersFrom(String[])", (q, in) -> q.setParametersFrom(2, new String[] { "1" })));
        calls.add(positional("setParametersFrom(Integer[])", (q, in) -> q.setParametersFrom(2, new Integer[] { 1 })));
        calls.add(positional("setParametersFrom(List)", (q, in) -> q.setParametersFrom(2, List.of(1))));
        calls.add(positional("setParametersFrom(List, Class)", (q, in) -> q.setParametersFrom(2, List.of(1), Integer.class)));
        calls.add(positional("setParameters(setter)", (q, in) -> q.setParameters(stmt -> stmt.setInt(1, 1))));
        calls.add(positional("setParameters(x, setter)", (q, in) -> q.setParameters(1, (stmt, x) -> stmt.setInt(1, x))));
        calls.add(positional("settParameters(setter)", (q, in) -> q.settParameters(it -> it.setInt(1, 1))));
        calls.add(positional("settParameters(x, setter)", (q, in) -> q.settParameters(1, (it, x) -> it.setInt(1, x))));

        calls.add(named("setParameters(Map)", (q, in) -> q.setParameters(Map.of("a", 1))));
        calls.add(named("setParameters(EntityId)", (q, in) -> q.setParameters(EntityId.of("a", 1))));
        calls.add(named("setParameters(Object)", (q, in) -> q.setParameters((Object) Map.of("a", 1))));
        calls.add(named("setParameters(bean)", (q, in) -> q.setParameters(inputs(null))));
        calls.add(named("setParameters(bean, names)", (q, in) -> q.setParameters(inputs(null), List.of("a"))));
        calls.add(named("setParameters(x, setter)", (q, in) -> q.setParameters(1, (sql, it, x) -> it.setInt("a", x))));

        calls.add(callable("setParameters(Map)", (q, in) -> q.setParameters(Map.of("a", 1))));
        calls.add(callable("setParameters(Object)", (q, in) -> q.setParameters((Object) Map.of("a", 1))));
        calls.add(callable("setParameters(bean)", (q, in) -> q.setParameters(inputs(null))));
        calls.add(callable("setParameters(bean, names)", (q, in) -> q.setParameters(inputs(null), List.of("a"))));

        // An invalid argument closes the query, but not the one another thread is using.
        calls.add(positional("setParameters((Object[]) null)", (q, in) -> q.setParameters((Object[]) null)));
        calls.add(positional("setParameters((Collection) null)", (q, in) -> q.setParameters((Collection<?>) null)));
        calls.add(positional("setParametersFrom(0, int[])", (q, in) -> q.setParametersFrom(0, new int[] { 1 })));
        calls.add(positional("setParameters((setter) null)", (q, in) -> q.setParameters((Jdbc.ParametersSetter<PreparedStatement>) null)));
        calls.add(positional("settParameters((setter) null)", (q, in) -> q.settParameters((Jdbc.ParametersSetter<PreparedQuery>) null)));
        calls.add(named("setParameters((Map) null)", (q, in) -> q.setParameters((Map<String, ?>) null)));
        calls.add(named("setParameters((Object) null)", (q, in) -> q.setParameters((Object) null)));
        calls.add(named("setParameters(null, names)", (q, in) -> q.setParameters(null, List.of("a"))));
        calls.add(callable("setParameters((Map) null)", (q, in) -> q.setParameters((Map<String, ?>) null)));
        calls.add(callable("setParameters((Object) null)", (q, in) -> q.setParameters((Object) null)));
        calls.add(callable("setParameters(null, names)", (q, in) -> q.setParameters(null, List.of("a"))));
        return calls;
    }

    @ParameterizedTest
    @MethodSource("plainValueCalls")
    void aCallOnAnotherThreadIsRejectedBeforeItReachesTheStatement(final Call call) throws Exception {
        final List<String> statementCalls = Collections.synchronizedList(new ArrayList<>());
        final DataSource recording = recordingDataSource(statementCalls);

        try (SqlTransaction tran = JdbcUtil.beginTransaction(recording);
             AbstractQuery<?, ?> query = call.name().startsWith("Named") ? JdbcUtil.prepareNamedQuery(recording, call.sql())
                     : call.name().startsWith("Callable") ? JdbcUtil.prepareCallableQuery(recording, call.sql())
                             : JdbcUtil.prepareQuery(recording, call.sql())) {
            query.setObject(1, null);
            assertTrue(statementCalls.contains("setObject"), "the statement must be recorded: " + statementCalls);
            statementCalls.clear();

            final Throwable failure = failureOnAnotherThread(() -> call.binding().accept(query, null));

            assertInstanceOf(IllegalStateException.class, failure);
            assertTrue(failure.getMessage().contains("cannot be used from thread 'not-the-owner'"), failure.getMessage());
            assertEquals(List.of(), statementCalls);
            assertFalse(query.isClosed);
        }
    }

    /** Adds the name of each method called on a prepared statement of the returned data source to {@code statementCalls}. */
    private DataSource recordingDataSource(final List<String> statementCalls) {
        final BiFunction<String, Object, Object> record = (name, value) -> {
            statementCalls.add(name);
            return value;
        };

        return forward(DataSource.class, ds,
                (getter, connection) -> connection instanceof final Connection c ? forward(Connection.class, c, (method, result) -> switch (result) {
                    case final CallableStatement statement -> forward(CallableStatement.class, statement, record);
                    case final PreparedStatement statement -> forward(PreparedStatement.class, statement, record);
                    case null, default -> result;
                }) : connection);
    }

    private static <T> T forward(final Class<T> type, final T target, final BiFunction<String, Object, Object> onReturn) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, (proxy, method, args) -> {
            if (method.getName().equals("equals")) {
                return proxy == args[0];
            }
            try {
                return onReturn.apply(method.getName(), method.invoke(target, args));
            } catch (final InvocationTargetException e) {
                throw e.getCause();
            }
        }));
    }

    // Only the thread is checked. A closed query still reports itself through the statement, on every thread.
    @Test
    void aClosedQueryIsStillReportedByTheStatement() throws Exception {
        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
            final PreparedQuery query = JdbcUtil.prepareQuery(ds, "UPDATE t SET a = ?, b = ?");
            query.close();

            assertThrows(SQLException.class, () -> query.setParameters(new int[] { 1, 2 }));
            assertInstanceOf(SQLException.class, failureOnAnotherThread(() -> query.setParameters(new int[] { 1, 2 })));
        }
    }

    @Test
    void aQueryOutsideATransactionCanBeBoundOnAnotherThread() throws Exception {
        try (PreparedQuery query = JdbcUtil.prepareQuery(ds, "UPDATE t SET n = ?, a = ?, b = ?")) {
            final InputStream input = new ByteArrayInputStream(new byte[] { 9 });

            assertNull(failureOnAnotherThread(() -> query.setParameters(99, input, input)));
            assertEquals(1, query.update());
        }
    }

    // The number of exceptions a setter wraps around the rejection does not matter.
    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 14, 15, 16, 17, 1000 })
    void aRejectionIsRecognizedHoweverOftenItIsWrapped(final int wrappers) throws Exception {
        final PreparedQuery query = reusableQueryOfACompletedTransaction();
        final InputStream input = new ByteArrayInputStream(new byte[] { 1 });

        final RuntimeException failure = assertThrows(RuntimeException.class, () -> query.settParameters(it -> {
            try {
                it.setParameters(new Object[] { input, input });
            } catch (final IllegalStateException e) {
                RuntimeException wrapped = e;
                for (int i = 0; i < wrappers; i++) {
                    wrapped = new RuntimeException("wrapper", wrapped);
                }
                throw wrapped;
            }
        }));

        Throwable root = failure;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        assertTrue(root.getMessage().contains("has completed"), root.getMessage());
        assertFalse(query.isClosed);
        query.close();
    }

    // A setter may translate the rejection into a checked exception. A second call to the wrapper's
    // getCause() used to fail inside the cycle check and cause the query to close.
    @Test
    void aWrappedRejectionIsRecognizedWithASingleReadOfEachCause() throws Exception {
        try (PreparedQuery query = reusableQueryOfACompletedTransaction()) {
            final InputStream input = new ByteArrayInputStream(new byte[] { 1 });
            final AtomicInteger reads = new AtomicInteger();
            final SQLException failure = assertThrows(SQLException.class, () -> query.settParameters(it -> {
                try {
                    it.setParameters(new Object[] { input, input });
                } catch (final IllegalStateException rejection) {
                    throw new SQLException("setter", new RuntimeException(rejection)) {
                        private static final long serialVersionUID = 1L;

                        @Override
                        public synchronized Throwable getCause() {
                            if (reads.incrementAndGet() > 1) {
                                throw new IllegalStateException("cause already read");
                            }
                            return super.getCause();
                        }
                    };
                }
            }));

            assertEquals("setter", failure.getMessage());
            assertEquals(1, reads.get());
            assertEquals(0, failure.getSuppressed().length);
            assertFalse(query.isClosed);
        }
    }

    @Test
    void aNamedSetterWrappingARejectionInSQLExceptionLeavesTheReusableQueryOpen() throws Exception {
        final NamedQuery query;
        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
            query = JdbcUtil.prepareNamedQuery(ds, "UPDATE t SET a = :a, b = :b");
            query.closeAfterExecution(false);
            tran.commit();
        }
        try (query) {
            final InputStream input = new ByteArrayInputStream(new byte[] { 1 });
            final SQLException failure = assertThrows(SQLException.class, () -> query.setParameters(input, (sql, it, value) -> {
                try {
                    it.setParameters(Map.of("a", value, "b", value));
                } catch (final IllegalStateException rejection) {
                    throw new SQLException("setter", rejection);
                }
            }));
            assertTrue(failure.getCause().getMessage().contains("has completed"));
            assertFalse(query.isClosed);
        }
    }

    // Exceptions can have a cyclic cause chain, also one that is entered after some others.
    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2, 5, 20 })
    void aCyclicCauseChainWithoutARejectionClosesTheQuery(final int exceptionsBeforeTheCycle) throws Exception {
        for (final int cycleLength : new int[] { 2, 3, 7, 40 }) {
            final RuntimeException first = new RuntimeException("first of the cycle");
            RuntimeException chain = first;
            for (int i = 1; i < cycleLength; i++) {
                chain = new RuntimeException("in the cycle", chain);
            }
            first.initCause(chain);
            for (int i = 0; i < exceptionsBeforeTheCycle; i++) {
                chain = new RuntimeException("before the cycle", chain);
            }
            final RuntimeException failure = chain;

            assertSame(failure, assertTimeoutPreemptively(Duration.ofSeconds(20), () -> failureOfAClosingSetter(failure)));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 2, 3, 20 })
    void aRejectionInsideACyclicCauseChainIsRecognized(final int wrappers) throws Exception {
        final PreparedQuery query = reusableQueryOfACompletedTransaction();
        final InputStream input = new ByteArrayInputStream(new byte[] { 1 });

        assertThrows(RuntimeException.class, () -> query.settParameters(it -> {
            try {
                it.setParameters(new Object[] { input, input });
            } catch (final IllegalStateException e) {
                RuntimeException wrapped = e;
                for (int i = 0; i < wrappers; i++) {
                    wrapped = new RuntimeException("wrapper", wrapped);
                }
                e.initCause(wrapped);
                throw wrapped;
            }
        }));

        assertFalse(query.isClosed);
        query.close();
    }

    private PreparedQuery reusableQueryOfACompletedTransaction() throws SQLException {
        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
            final PreparedQuery query = JdbcUtil.prepareQuery(ds, "UPDATE t SET a = ?, b = ?");
            query.closeAfterExecution(false);
            tran.commit();
            return query;
        }
    }
}
