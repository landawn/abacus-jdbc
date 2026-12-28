/*
 * Copyright (c) 2019, Haiyang Li.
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

import java.io.InputStream;
import java.io.Reader;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URL;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLType;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.annotation.LazyEvaluation;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc.BiResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.BiRowConsumer;
import com.landawn.abacus.jdbc.Jdbc.BiRowFilter;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.ResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.ResultShape;
import com.landawn.abacus.jdbc.Jdbc.RowConsumer;
import com.landawn.abacus.jdbc.Jdbc.RowFilter;
import com.landawn.abacus.jdbc.Jdbc.RowMapper;
import com.landawn.abacus.logging.Logger;
import com.landawn.abacus.logging.LoggerFactory;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.AsyncExecutor;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.ContinuableFuture;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NoCachingNoUpdating.DisposableObjArray;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.u.Nullable;
import com.landawn.abacus.util.u.Optional;
import com.landawn.abacus.util.u.OptionalBoolean;
import com.landawn.abacus.util.u.OptionalByte;
import com.landawn.abacus.util.u.OptionalChar;
import com.landawn.abacus.util.u.OptionalDouble;
import com.landawn.abacus.util.u.OptionalFloat;
import com.landawn.abacus.util.u.OptionalInt;
import com.landawn.abacus.util.u.OptionalLong;
import com.landawn.abacus.util.u.OptionalShort;
import com.landawn.abacus.util.stream.ObjIteratorEx;
import com.landawn.abacus.util.stream.Stream;

/**
 * Abstract base class for JDBC query operations that provides a fluent API for executing SQL queries
 * and updates with PreparedStatement. This class handles parameter setting, result set processing,
 * batch operations, and resource management.
 *
 * <p>For large results, use {@link #forEach(Jdbc.RowConsumer)} or {@link #stream(Jdbc.RowMapper)}
 * to process rows without building a list. {@link #setFetchSize(int)} is a driver hint and does
 * not limit the total number of rows returned.</p>
 *
 * <p>Free any {@link java.sql.Array} or {@link java.sql.SQLXML} handles returned directly or
 * in a dataset, array, list or map row after use, as well as any {@link java.sql.Blob} or {@link java.sql.Clob}
 * a single-value read (such as {@code queryForSingleValue(Blob.class)}) returns directly. Built-in readers release handles they cannot
 * deliver after a read or close failure. For beans this has one exception: if another thread closes a stream while it maps
 * a bean, and that close fails, the handles in that bean are not released. A handle bound through the query before execution remains
 * with the caller if the driver returns that same object, including when binding after creating
 * a lazy stream. Cleanup stops at each column, even when a driver returns
 * a container as one column. Custom types, getters, row mappers and extractors manage any
 * resources they supply.</p>
 *
 * <p>By default, the underlying {@code PreparedStatement} or {@code CallableStatement} is closed
 * after a materializing execution completes or fails (such as {@code query},
 * {@code queryForInt}, {@code queryForLong}, {@code findFirst}, {@code findOnlyOne},
 * {@code list}, {@code execute}, and similar). Argument validation may happen before execution;
 * its cleanup behavior is specified by the individual method. To keep the statement open after execution, invoke
 * {@code closeAfterExecution(false)}. A try-with-resources block is still recommended when binding
 * parameters before execution: a binding failure can prevent the execution method from being reached,
 * and individual JDBC setters do not generally close the query when they fail.</p>
 *
 * <p>Stream setters with an explicit length reject a negative length and close the query, even for a
 * {@code null} stream or reader. Use the overload without a length when the size is unknown.
 * For {@code setObject}, this length check applies only when the value is an {@link InputStream}
 * or {@link Reader}. A numeric scale can be negative.</p>
 *
 * <p>Single-result reads and generated-key reads close their cursor even if the query is reusable.
 * Generated-key reads follow the same ownership rules as ordinary queries. The default reader
 * and built-in scalar, array, list, map and bean readers release undelivered handles if reading the
 * keys or closing the cursor or query fails. Custom key extractors manage their own handles.
 * A close failure after a successful read propagates on its own. When both an operation and cleanup
 * fail, the first failure propagates with later distinct failures suppressed. One rule overrides this
 * and every other description of suppressed cleanup failures: the first {@link VirtualMachineError} takes
 * precedence, with any earlier failure suppressed on it.</p>
 *
 * <p>Direct {@code setTimestamp} and {@code setDate(..., LocalDate)} calls reject conversions outside
 * the range of {@link Timestamp} and {@link java.sql.Date}, respectively, with {@link IllegalArgumentException}
 * and close the query on overflow. Overflow in a direct {@code setObject} call leaves cleanup to
 * the caller. An extreme {@link LocalDateTime} or {@link LocalDate} can still be bound natively
 * through {@link #setObject(int, Object)} when the driver supports it. Custom {@link Type}
 * implementations control their own conversions.</p>
 *
 * <p>The {@code stream(...)}/{@code streamAllResultSets(...)} and {@code callAsync}/{@code runAsync} families are
 * exceptions to the close-immediately rule. A stream retains its JDBC resources until it is closed and therefore
 * must be used in a try-with-resources block. Finish using any iterator obtained from the stream
 * before closing it. Closing a query stream also invalidates any prefetched row.
 * A synchronous close during a driver callback stops subsequent filtering, mapping or extraction.
 * JDBC cleanup waits for the in-progress operation to return so it can release the cursor safely.
 * When reading whole results with a built-in dataset or list extractor, a close during a row
 * read discards the unfinished result and ends terminal traversal. Calling {@code next()}
 * directly for the cancelled result throws {@link NoSuchElementException}.
 * An asynchronous action follows the same automatic closing
 * rules as synchronous code. With automatic closing enabled, task completion or cancellation before
 * the task starts also closes a still-open query. The returned future needs no cleanup.</p>
 *
 * <p>If the query's own stream traversal fails while executing, reading, filtering, mapping, or extracting results,
 * its stream is closed before the failure propagates. An ordinary close-handler or result-drain failure is suppressed on
 * the traversal failure. The statement remains open when {@code closeAfterExecution(false)} is configured.</p>
 *
 * <p>In general, do not cache or reuse instances of this class unless
 * {@code closeAfterExecution(false)} has been explicitly called.</p>
 *
 * <p>A query prepared from a data source while a {@code JdbcUtil} transaction is active for it on the current thread runs on
 * the transaction's connection, and only on the transaction's thread. Its execution methods, and the other methods that
 * check whether it is closed (such as {@code setFetchSize}, {@code configureStatement}, {@code addBatchParameters} and
 * {@code onClose}), throw {@link IllegalStateException}:</p>
 * <ul>
 * <li>when called on another thread; the query is left open.</li>
 * <li>once the transaction has completed and released its connection. For a transaction participating in a Spring-managed
 *     one, whose connection Spring keeps, this is once its required tracker reports that the Spring-managed transaction has
 *     begun to commit or roll back. The query is then closed, unless {@code closeAfterExecution(false)} is set.</li>
 * </ul>
 *
 * <p>The {@code setParameters}, {@code settParameters} and {@code setParametersFrom} methods reject a call on another thread in
 * the same way, before they bind a value or run a parameter setter: the owner thread may be about to execute the query, which must
 * not run with some of the other thread's values. The setters of one value ({@code setInt}, {@code setObject},
 * {@code setIntForIndices} and the like) do not check the thread, except that a repeated stream or reader is not buffered on
 * another one.</p>
 *
 * <p>Buffering a repeated input also checks whether the transaction has completed. A rejected call that leaves
 * this query open (for example, after completion with {@code closeAfterExecution(false)}) still leaves it open
 * when a parameter setter propagates or wraps the rejection on the same thread. Other setter callback failures
 * close the query.</p>
 *
 * <p>{@code callAsync}/{@code runAsync} reject such a query, whatever the executor. The deferred execution of a stream it
 * returned is checked only for the transaction's completion, so that a parallel stream's worker threads can run it while the
 * owner thread waits for the stream: don't hand such a stream to another thread.</p>
 *
 * <p>Query construction does not inspect Spring connection ownership. A query without an associated {@code JdbcUtil}
 * transaction is not rejected by {@code callAsync}/{@code runAsync} merely because its connection belongs to Spring,
 * whether or not a tracker is registered. This does not propagate Spring's thread-bound transaction or guarantee that
 * the connection remains usable when the task runs. The caller is responsible for connection lifetime and exclusive use.
 * For transactional asynchronous work, start the transaction and create the query inside the worker task, using a
 * connection owned by that task.</p>
 *
 * <p>The lifecycle checks above apply to queries associated with a {@code JdbcUtil} transaction. Statement execution has
 * no general guard against using a completing Spring transaction, including for result-producing SQL that can also write.
 * Database work in Spring's {@code afterCommit} and {@code afterCompletion} callbacks must use an independent transaction
 * such as {@code REQUIRES_NEW}. See {@link JdbcUtil} for the callback contract and Spring's guidance.</p>
 *
 * <p>Remember: parameter/column index in {@code PreparedStatement/ResultSet} starts from 1, not 0.</p>
 *
 * <p>Most parameter-binding methods validate their arguments without checking whether this query has been closed.
 * When a binding reaches the underlying JDBC statement, that statement reports a closed-statement failure
 * through {@link SQLException}. A valid empty binding operation may return without accessing the statement.
 * Custom parameter setters are invoked directly and retain their own validation and exception behavior.</p>
 *
 * <p>When a single positional {@code setParameters} or {@code setParametersFrom} call uses the same
 * {@link InputStream} or {@link Reader} instance more than once with built-in stream bindings, the input
 * is buffered once in memory and each position receives a fresh cursor. This also applies within a batch
 * row. A failure while buffering closes the query. The caller owns the original inputs.
 * Use separate inputs to stream large values without buffering. Custom type handlers and separate
 * setter calls manage their own reads.</p>
 *
 * <p>Before buffering a repeated stream or reader, these methods, {@link #setObjectForIndices(Object, int...)}
 * and the named bindings in {@link NamedQuery} and {@link CallableQuery} reject a closed query with
 * {@link IllegalStateException} without consuming that input. They reject a query prepared in a transaction on
 * another thread, or after the transaction has completed, in the same way; whether the query is then closed follows
 * the list above, also when a parameter setter passes the exception on. Batch parameter methods also check closed
 * state before consuming their input.</p>
 *
 * <p><b>{@code setParameters} vs {@code settParameters} (double "t"):</b> these are two distinct,
 * intentionally similar method families &mdash; the extra {@code t} is not a typo, and because both
 * compile, the compiler will not flag a wrong choice:</p>
 * <ul>
 * <li>{@code setParameters(...)} binds values onto the underlying {@code PreparedStatement} (the
 *     {@code Stmt}). Its functional overloads accept a {@link Jdbc.ParametersSetter ParametersSetter} /
 *     {@link Jdbc.BiParametersSetter BiParametersSetter} that operate directly on the {@code Stmt}.</li>
 * <li>{@code settParameters(...)} instead hands you <i>this</i> query ({@code This}), giving the
 *     setter access to the full fluent API (e.g. {@code q.setString(1, ...).setInt(2, ...)}) rather
 *     than the raw statement.</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * try (PreparedQuery query = JdbcUtil.prepareQuery(connection, "SELECT * FROM users WHERE age > ?")) {
 *     List<User> users = query.setInt(1, 18).list(User.class);
 * }
 * }</pre>
 *
 * @param <Stmt> the type of PreparedStatement (PreparedStatement or CallableStatement)
 * @param <This> the concrete query type for method chaining (enables fluent API)
 *
 * @see <a href="https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/Connection.html">Connection</a>
 * @see <a href="https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/Statement.html">Statement</a>
 * @see <a href="https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/PreparedStatement.html">PreparedStatement</a>
 * @see <a href="https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/ResultSet.html">ResultSet</a>
 */
@SuppressWarnings("resource")
public abstract class AbstractQuery<Stmt extends PreparedStatement, This extends AbstractQuery<Stmt, This>> implements AutoCloseable {

    /**
     * Logger for this class. Used to report non-fatal cleanup failures (statement close, reset of captured
     * statement defaults, close-handler failures) that must not replace the primary execution failure.
     */
    static final Logger logger = LoggerFactory.getLogger(AbstractQuery.class);

    /**
     * The set of non-primitive parameter types accepted by the two-argument
     * {@code PreparedStatement.setXxx(int, T)} setters (excluding {@code Object}, including {@code byte[]}),
     * plus the eight primitive wrapper types. Used by {@link #setParametersFrom(int, Object[])} to decide
     * whether a reference array's elements should be bound through a single component {@link Type} rather
     * than per-element runtime type lookup.
     */
    private static final Set<Class<?>> stmtParameterClasses;

    /**
     * The set of standard {@code java.sql.Types} / {@link java.sql.JDBCType} vendor type numbers.
     * Used to validate the {@code sqlType} argument of {@link #setObject(int, Object, int)} and its
     * int-{@code sqlType} overloads so an invalid type is rejected up front with a clear
     * {@link IllegalArgumentException} rather than a driver-level failure. Vendor-specific type codes
     * outside this standard set are not accepted by those overloads.
     */
    static final Set<Integer> VALID_SQL_TYPES;

    static {
        final Set<Class<?>> paramClasses = new HashSet<>();
        final Method[] methods = PreparedStatement.class.getDeclaredMethods();

        for (final Method m : methods) {
            if (Modifier.isPublic(m.getModifiers()) && m.getName().startsWith("set") && m.getParameterCount() == 2) {
                final Class<?>[] parameterTypes = m.getParameterTypes();
                if (parameterTypes[0] == int.class && !parameterTypes[1].isPrimitive()) {
                    paramClasses.add(parameterTypes[1]);
                }
            }
        }

        paramClasses.add(Boolean.class);
        paramClasses.add(Character.class);
        paramClasses.add(Byte.class);
        paramClasses.add(Short.class);
        paramClasses.add(Integer.class);
        paramClasses.add(Long.class);
        paramClasses.add(Float.class);
        paramClasses.add(Double.class);

        paramClasses.remove(Object.class);
        stmtParameterClasses = Set.copyOf(paramClasses);

        final Set<Integer> validSqlTypes = new HashSet<>();

        for (final java.sql.JDBCType t : java.sql.JDBCType.values()) {
            validSqlTypes.add(t.getVendorTypeNumber());
        }

        VALID_SQL_TYPES = Set.copyOf(validSqlTypes);
    }

    /**
     * The default action performed by {@link #addBatch()}: delegates to {@link PreparedStatement#addBatch()}.
     */
    static final Throwables.BiConsumer<AbstractQuery<?, ?>, PreparedStatement, SQLException> defaultAddBatchAction = (q, s) -> s.addBatch();

    /**
     * The action performed by {@link #addBatch()} on this query. Defaults to {@link #defaultAddBatchAction}
     * and is reset to it when this query is closed.
     */
    Throwables.BiConsumer<? super This, ? super Stmt, SQLException> addBatchAction = defaultAddBatchAction;

    /**
     * The underlying JDBC statement wrapped by this query; never {@code null}.
     */
    final Stmt stmt;

    // Set only while a generated DAO binds inputs whose ownership can matter during cleanup.
    Consumer<Object> bindingObserver;
    WeakIdentityConcurrentMap<Boolean> boundHandles;

    final void observeBinding(final Object value) {
        if (bindingObserver != null) {
            bindingObserver.accept(value);
        } else {
            // Direct queries have no DAO invocation scope. The driver can return the same
            // handle from any row of a batch, even after clearing its parameter slots.
            boundHandles = JdbcUtil.HandleProtection.remember(boundHandles, value);
        }
    }

    // Close the scope in the execution's finally block, after cursor and query cleanup.
    // Either close can prevent delivery, even after close() has cleared the query fields.
    final JdbcUtil.HandleProtection protectInputs() {
        return JdbcUtil.HandleProtection.enter(boundHandles);
    }

    /** A transfer's binding query borrows a statement whose lifetime is managed by the transfer or its caller. */
    private final boolean ownsStatement;

    /**
     * Whether a fetch direction was chosen explicitly, configured during preparation, or already requested
     * implicitly on a previous execution. A read that finds the statement fetching forward already, or requests
     * the optional {@code FETCH_FORWARD} hint, sets this to {@code true} even when the driver rejects the hint
     * as unsupported, so reusable queries do not repeatedly re-probe it.
     */
    boolean isFetchDirectionSet = false;

    /**
     * Whether this query (and its statement) is closed automatically after each execution. Defaults to
     * {@code true}; set it to {@code false} to reuse the statement across executions and close it manually.
     */
    boolean isCloseAfterExecution = true;

    /**
     * Whether this query has been closed. Execution and other guarded operations reject this state;
     * most parameter-binding methods leave closed-statement checks to JDBC. The field is {@code volatile}
     * so asynchronous executions observe the state without locking.
     */
    volatile boolean isClosed = false;

    /**
     * The task registered via {@link #onClose(Runnable)} to run after this query is closed, or {@code null} if
     * none is registered. Multiple registrations are grouped into a single iterative handler; read and cleared in
     * {@link #close()}.
     */
    volatile Runnable closeHandler;

    /**
     * The transaction on whose connection this query was prepared (from a data source), or {@code null}. The query then runs
     * only on the transaction's thread, and only until the transaction completes (for one participating in a Spring-managed
     * transaction: until that Spring-managed transaction starts completing). Set by {@code JdbcUtil}.
     *
     * <p>{@link #close()} clears this field after setting {@link #isClosed}, so that a closed query does not keep its
     * transaction reachable. Checks read this field before {@code isClosed}: otherwise a concurrent {@code close()} could make
     * the query look like one prepared outside a transaction.</p>
     */
    volatile TransactionContext transaction;

    // Accessed only while holding synchronized (this) during onClose(Runnable) so assertNotClosed()
    // defers closing a transaction-expired query until after the monitor is released.
    private boolean deferTransactionClose;
    private IllegalStateException deferredTransactionFailure;

    /**
     * Creates a query that owns the supplied JDBC statement.
     *
     * @param stmt the statement to wrap; must not be {@code null}
     * @throws IllegalArgumentException if {@code stmt} is {@code null}
     */
    AbstractQuery(final Stmt stmt) throws IllegalArgumentException {
        this(stmt, true);
    }

    /**
     * Creates a query with the specified statement ownership. Closing a borrowing query still restores
     * statement settings and invokes close handlers, including when parameter validation fails.
     *
     * @param stmt the statement to wrap
     * @param ownsStatement whether closing this query also closes the statement
     * @throws IllegalArgumentException if {@code stmt} is {@code null}
     */
    AbstractQuery(final Stmt stmt, final boolean ownsStatement) throws IllegalArgumentException {
        this.stmt = N.checkArgNotNull(stmt, cs.stmt);
        this.ownsStatement = ownsStatement;
    }

    // The constructor is package-private and every concrete query supplies its own class as This.
    @SuppressWarnings("unchecked")
    private This self() {
        return (This) this;
    }

    /**
     * Sets whether the PreparedStatement should be closed after execution.
     * By default, the statement is closed after execution to prevent resource leaks.
     *
     * <p>Set to {@code false} if you want to reuse the statement for multiple executions,
     * but ensure you manually close it when done.</p>
     *
     * <p>This flag controls automatic statement closing, not parameter retention. For ordinary prepared
     * statements, non-batch execution clears the bound parameters, so bind all required parameters
     * again before the next execution. Callable statements retain their parameters between executions
     * to preserve OUT-parameter registrations. Result sets consumed by materializing operations are
     * closed even when this flag is {@code false}; streams must still be closed by their caller.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * PreparedQuery query = JdbcUtil.prepareQuery(connection, sql)
     *     .closeAfterExecution(false);
     * try {
     *     List<Map<String, Object>> result1 = query.setInt(1, 10).list();
     *     List<Map<String, Object>> result2 = query.setInt(1, 20).list();
     * } finally {
     *     query.close();
     * }
     * }</pre>
     *
     * @param closeAfterExecution if {@code true}, the statement will be closed after execution. Default is {@code true}.
     * @return this AbstractQuery instance for method chaining
     */
    public This closeAfterExecution(final boolean closeAfterExecution) {
        isCloseAfterExecution = closeAfterExecution;

        return self();
    }

    /**
     * Registers a callback to be executed when this query is closed.
     * Multiple handlers can be registered and will be executed in reverse order of registration.
     *
     * <p>Every registered handler runs even if another handler throws. The first failure in execution order
     * propagates from {@link #close()}, except that the first {@link VirtualMachineError} takes precedence.
     * Other failures are suppressed. Handlers are invoked iteratively, so registering many handlers does not
     * consume a corresponding number of stack frames during cleanup.</p>
     *
     * <p>This is useful for cleaning up resources that were created for this query.</p>
     *
     * <p>Registration is atomic with respect to other registrations and {@link #close()}: a handler
     * accepted by this method is guaranteed to be included in the close chain. This guarantee only
     * covers lifecycle coordination; the query and its JDBC statement are otherwise not designed for
     * concurrent parameter binding or execution.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.onClose(() -> System.out.println("Query closed"))
     *      .onClose(() -> releaseResources());
     * }</pre>
     *
     * @param closeHandler a task to execute after this query is closed
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query is already closed, or it was prepared in a {@code JdbcUtil} transaction and is
     *         called on another thread or after that transaction has completed (see the class documentation); the handler is not
     *         registered then
     * @throws IllegalArgumentException if {@code closeHandler} is {@code null}; this query is then closed (running the handlers
     *         already registered) before the exception is thrown
     */
    @SuppressWarnings("hiding")
    public This onClose(final Runnable closeHandler) throws IllegalStateException, IllegalArgumentException {
        assertNotClosed();

        // checkArgNotNull closes the query before throwing. Run that cleanup outside the
        // monitor: close handlers are user code and may call lifecycle methods from another
        // thread, which would otherwise deadlock waiting for this method's monitor.
        // Repeat assertNotClosed() inside the synchronized block so registration cannot race
        // past close() (see AbstractQueryLifecycleTest#testOnCloseRegistrationCannotRacePastClose),
        // while deferring any transaction-expiration close until after the monitor is released.
        checkArgNotNull(closeHandler, cs.closeHandler);

        IllegalStateException txFailure = null;

        synchronized (this) {
            deferTransactionClose = true;
            try {
                assertNotClosed();

                if (this.closeHandler == null) {
                    this.closeHandler = closeHandler;
                } else if (this.closeHandler instanceof final CloseHandlers handlers) {
                    handlers.add(closeHandler);
                } else {
                    this.closeHandler = new CloseHandlers(this.closeHandler, closeHandler);
                }
            } catch (final IllegalStateException e) {
                if (deferredTransactionFailure == e) {
                    txFailure = e;
                } else {
                    throw e;
                }
            } finally {
                deferTransactionClose = false;
                deferredTransactionFailure = null;
            }
        }

        if (txFailure != null) {
            // The outcome assertNotClosed() has outside the monitor. A query kept open for reuse stays open, and the
            // rejection must say so: a plain IllegalStateException would close that query after all when this call is
            // made from a parameter setter (see closeAfterFailedBinding).
            if (!isCloseAfterExecution) {
                throw new RejectedCallException(this, txFailure.getMessage());
            }

            closeSuppressingFailure(txFailure);
            throw txFailure;
        }

        return self();
    }

    /** Stores cleanup callbacks without building a recursive chain that can overflow before releasing the connection. */
    private static final class CloseHandlers implements Runnable {
        private final List<Runnable> handlers = new ArrayList<>(2);

        CloseHandlers(final Runnable first, final Runnable second) {
            handlers.add(first);
            handlers.add(second);
        }

        void add(final Runnable handler) {
            handlers.add(handler);
        }

        @Override
        public void run() {
            Throwable primaryFailure = null;

            // close() detaches this group under the query monitor before invoking it. No registration
            // can mutate it now; removing each callback also releases its captures as soon as it runs.
            for (int i = handlers.size() - 1; i >= 0; i--) {
                final Runnable handler = handlers.remove(i);

                try {
                    handler.run();
                } catch (final Throwable failure) { // NOSONAR
                    // Throwable: even an undeclared checked exception (Kotlin, sneaky throw) must not skip the older handlers,
                    // such as the one that releases a data-source query's connection.
                    primaryFailure = JdbcFailures.mergePreservingVmError(primaryFailure, failure);
                }
            }

            if (primaryFailure != null) {
                throw JdbcFailures.rethrow(primaryFailure);
            }
        }
    }

    /**
     * Sets a SQL {@code NULL} value for the specified parameter.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setNull(1, Types.VARCHAR)
     *      .setNull(2, Types.INTEGER);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param sqlType the SQL type code defined in {@link java.sql.Types}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement,
     *         the statement is closed, or the driver fails to bind the value
     * @see java.sql.Types
     */
    public This setNull(final int parameterIndex, final int sqlType) throws SQLException {
        stmt.setNull(parameterIndex, sqlType);

        return self();
    }

    /**
     * Sets a SQL {@code NULL} value for the specified parameter with a type name.
     * This method is used for user-defined types and REF types.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setNull(1, Types.STRUCT, "MY_TYPE");
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param sqlType the SQL type code defined in {@link java.sql.Types}
     * @param typeName the fully-qualified name of an SQL user-defined type
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement,
     *         the statement is closed, or the driver fails to bind the value
     */
    public This setNull(final int parameterIndex, final int sqlType, final String typeName) throws SQLException {
        stmt.setNull(parameterIndex, sqlType, typeName);

        return self();
    }

    /**
     * Sets a boolean parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setBoolean(1, true)
     *      .setBoolean(2, false);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the boolean value to set
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setBoolean(final int parameterIndex, final boolean value) throws SQLException {
        stmt.setBoolean(parameterIndex, value);

        return self();
    }

    /**
     * Sets a Boolean parameter value, handling {@code null} values.
     * If the value is {@code null}, sets the parameter to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Boolean value = getOptionalBoolean();
     * query.setBoolean(1, value);   // handles null automatically
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Boolean value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setBoolean(final int parameterIndex, final Boolean value) throws SQLException {
        if (value == null) {
            stmt.setNull(parameterIndex, java.sql.Types.BOOLEAN);
        } else {
            stmt.setBoolean(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets a Boolean parameter value with a default value for {@code null}.
     * If the value is {@code null}, uses the specified default value instead of SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setBoolean(1, nullableBoolean, false);   // use false if null
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Boolean value to set, or {@code null} to use the default value
     * @param defaultValueForNull the boolean value to use if {@code value} is {@code null}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    @Beta
    public This setBoolean(final int parameterIndex, final Boolean value, final boolean defaultValueForNull) throws SQLException {
        if (value == null) {
            stmt.setBoolean(parameterIndex, defaultValueForNull);
        } else {
            stmt.setBoolean(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets a byte parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setByte(1, (byte)127);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the byte value to set
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setByte(final int parameterIndex, final byte value) throws SQLException {
        stmt.setByte(parameterIndex, value);

        return self();
    }

    /**
     * Sets a Byte parameter value, handling {@code null} values.
     * If the value is {@code null}, sets the parameter to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Byte value = getOptionalByte();
     * query.setByte(1, value);   // handles null automatically
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Byte value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setByte(final int parameterIndex, final Byte value) throws SQLException {
        if (value == null) {
            stmt.setNull(parameterIndex, java.sql.Types.TINYINT);
        } else {
            stmt.setByte(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets a Byte parameter value with a default value for {@code null}.
     * If the value is {@code null}, uses the specified default value instead of SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setByte(1, nullableByte, (byte)0);   // use 0 if null
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Byte value to set, or {@code null} to use the default value
     * @param defaultValueForNull the byte value to use if {@code value} is {@code null}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    @Beta
    public This setByte(final int parameterIndex, final Byte value, final byte defaultValueForNull) throws SQLException {
        if (value == null) {
            stmt.setByte(parameterIndex, defaultValueForNull);
        } else {
            stmt.setByte(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets a short parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setShort(1, (short)1000);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the short value to set
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setShort(final int parameterIndex, final short value) throws SQLException {
        stmt.setShort(parameterIndex, value);

        return self();
    }

    /**
     * Sets a Short parameter value, handling {@code null} values.
     * If the value is {@code null}, sets the parameter to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Short value = getOptionalShort();
     * query.setShort(1, value);   // handles null automatically
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Short value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setShort(final int parameterIndex, final Short value) throws SQLException {
        if (value == null) {
            stmt.setNull(parameterIndex, java.sql.Types.SMALLINT);
        } else {
            stmt.setShort(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets a Short parameter value with a default value for {@code null}.
     * If the value is {@code null}, uses the specified default value instead of SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setShort(1, nullableShort, (short)0);   // use 0 if null
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Short value to set, or {@code null} to use the default value
     * @param defaultValueForNull the short value to use if {@code value} is {@code null}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    @Beta
    public This setShort(final int parameterIndex, final Short value, final short defaultValueForNull) throws SQLException {
        if (value == null) {
            stmt.setShort(parameterIndex, defaultValueForNull);
        } else {
            stmt.setShort(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets an int parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setInt(1, 42)
     *      .setInt(2, userId);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the int value to set
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setInt(final int parameterIndex, final int value) throws SQLException {
        stmt.setInt(parameterIndex, value);

        return self();
    }

    /**
     * Sets an Integer parameter value, handling {@code null} values.
     * If the value is {@code null}, sets the parameter to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Integer age = user.getAge();   // might be null
     * query.setInt(1, age);          // handles null automatically
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Integer value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setInt(final int parameterIndex, final Integer value) throws SQLException {
        if (value == null) {
            stmt.setNull(parameterIndex, java.sql.Types.INTEGER);
        } else {
            stmt.setInt(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets an Integer parameter value with a default value for {@code null}.
     * If the value is {@code null}, uses the specified default value instead of SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setInt(1, nullableCount, 0);   // use 0 if null
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Integer value to set, or {@code null} to use the default value
     * @param defaultValueForNull the int value to use if {@code value} is {@code null}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    @Beta
    public This setInt(final int parameterIndex, final Integer value, final int defaultValueForNull) throws SQLException {
        if (value == null) {
            stmt.setInt(parameterIndex, defaultValueForNull);
        } else {
            stmt.setInt(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets a {@code char} parameter value as an integer.
     * The character is stored as the numeric value of its UTF-16 code unit. For a supplementary
     * Unicode character represented by a surrogate pair, each {@code char} is only one half of the
     * pair; use a {@code String} when the complete character must be preserved.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setInt(1, 'A');   // stores 65
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the char value to set as an integer
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     * @deprecated Generally, {@code char} should be saved as {@code String} in the database
     * @see #setString(int, char)
     */
    @Deprecated
    @Beta
    public This setInt(final int parameterIndex, final char value) throws SQLException {
        stmt.setInt(parameterIndex, value);

        return self();
    }

    /**
     * Sets a {@link Character} parameter value as an integer, handling {@code null} values.
     * A non-null character is stored as the numeric value of its UTF-16 code unit. For a
     * supplementary Unicode character represented by a surrogate pair, each {@code Character}
     * is only one half of the pair; use a {@code String} when the complete character must be preserved.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Character grade = getGrade();   // might be null
     * query.setInt(1, grade);         // stores as integer or NULL
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Character value to set as an integer, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     * @deprecated Generally, {@code char} should be saved as {@code String} in the database
     * @see #setString(int, Character)
     */
    @Deprecated
    @Beta
    public This setInt(final int parameterIndex, final Character value) throws SQLException {
        if (value == null) {
            stmt.setNull(parameterIndex, java.sql.Types.INTEGER);
        } else {
            stmt.setInt(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets a long parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setLong(1, System.currentTimeMillis())
     *      .setLong(2, recordId);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the long value to set
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setLong(final int parameterIndex, final long value) throws SQLException {
        stmt.setLong(parameterIndex, value);

        return self();
    }

    /**
     * Sets a Long parameter value, handling {@code null} values.
     * If the value is {@code null}, sets the parameter to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Long timestamp = getOptionalTimestamp();
     * query.setLong(1, timestamp);   // handles null automatically
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Long value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setLong(final int parameterIndex, final Long value) throws SQLException {
        if (value == null) {
            stmt.setNull(parameterIndex, java.sql.Types.BIGINT);
        } else {
            stmt.setLong(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets a Long parameter value with a default value for {@code null}.
     * If the value is {@code null}, uses the specified default value instead of SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setLong(1, nullableId, -1L);   // use -1 if null
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Long value to set, or {@code null} to use the default value
     * @param defaultValueForNull the long value to use if {@code value} is {@code null}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    @Beta
    public This setLong(final int parameterIndex, final Long value, final long defaultValueForNull) throws SQLException {
        if (value == null) {
            stmt.setLong(parameterIndex, defaultValueForNull);
        } else {
            stmt.setLong(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets a {@link BigInteger} parameter value, converting it to a {@code long} via
     * {@link BigInteger#longValueExact()}.
     *
     * <p>The supplied {@code BigInteger} must fit within the range
     * {@code [Long.MIN_VALUE, Long.MAX_VALUE]}. If it does not, an
     * {@link ArithmeticException} is thrown and this query is closed before the
     * exception is propagated.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * BigInteger bigValue = new BigInteger("123456789");
     * query.setLong(1, bigValue);   // stored as a SQL BIGINT
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the BigInteger value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws ArithmeticException if {@code value} is non-{@code null} and does not fit in a {@code long}
     *         (i.e., is outside {@code [Long.MIN_VALUE, Long.MAX_VALUE]}); the conversion happens before binding,
     *         and this query is closed before the exception is thrown
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setLong(final int parameterIndex, final BigInteger value) throws ArithmeticException, SQLException {
        if (value == null) {
            stmt.setNull(parameterIndex, java.sql.Types.BIGINT);
        } else {
            stmt.setLong(parameterIndex, checkedLong(value));
        }

        return self();
    }

    // Keep the driver call outside this conversion. Conversion failures close the query, driver setter failures leave it open.
    final long checkedLong(final BigInteger value) {
        try {
            return value.longValueExact();
        } catch (final Throwable e) { // NOSONAR - a BigInteger subclass can throw an undeclared checked exception
            closeSuppressingFailure(e);
            throw e;
        }
    }

    /**
     * Sets a float parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setFloat(1, 3.14f)
     *      .setFloat(2, temperature);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the float value to set
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setFloat(final int parameterIndex, final float value) throws SQLException {
        stmt.setFloat(parameterIndex, value);

        return self();
    }

    /**
     * Sets a Float parameter value, handling {@code null} values.
     * If the value is {@code null}, sets the parameter to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Float percentage = calculatePercentage();   // might return null
     * query.setFloat(1, percentage);              // handles null automatically
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Float value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setFloat(final int parameterIndex, final Float value) throws SQLException {
        if (value == null) {
            // JDBC maps Java float to SQL REAL (spec Appendix B.4). SQL FLOAT is double precision, which strict drivers
            // can reject for a REAL column.
            stmt.setNull(parameterIndex, java.sql.Types.REAL);
        } else {
            stmt.setFloat(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets a Float parameter value with a default value for {@code null}.
     * If the value is {@code null}, uses the specified default value instead of SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setFloat(1, nullableRating, 0.0f);   // use 0.0 if null
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Float value to set, or {@code null} to use the default value
     * @param defaultValueForNull the float value to use if {@code value} is {@code null}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    @Beta
    public This setFloat(final int parameterIndex, final Float value, final float defaultValueForNull) throws SQLException {
        if (value == null) {
            stmt.setFloat(parameterIndex, defaultValueForNull);
        } else {
            stmt.setFloat(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets a double parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setDouble(1, 3.14159)
     *      .setDouble(2, price);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the double value to set
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setDouble(final int parameterIndex, final double value) throws SQLException {
        stmt.setDouble(parameterIndex, value);

        return self();
    }

    /**
     * Sets a Double parameter value, handling {@code null} values.
     * If the value is {@code null}, sets the parameter to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Double amount = calculateAmount();   // might return null
     * query.setDouble(1, amount);          // handles null automatically
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Double value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setDouble(final int parameterIndex, final Double value) throws SQLException {
        if (value == null) {
            stmt.setNull(parameterIndex, java.sql.Types.DOUBLE);
        } else {
            stmt.setDouble(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets a Double parameter value with a default value for {@code null}.
     * If the value is {@code null}, uses the specified default value instead of SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setDouble(1, nullablePrice, 0.0);   // use 0.0 if null
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Double value to set, or {@code null} to use the default value
     * @param defaultValueForNull the double value to use if {@code value} is {@code null}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    @Beta
    public This setDouble(final int parameterIndex, final Double value, final double defaultValueForNull) throws SQLException {
        if (value == null) {
            stmt.setDouble(parameterIndex, defaultValueForNull);
        } else {
            stmt.setDouble(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets a BigDecimal parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * BigDecimal price = new BigDecimal("19.99");
     * query.setBigDecimal(1, price);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the BigDecimal value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setBigDecimal(final int parameterIndex, final BigDecimal value) throws SQLException {
        stmt.setBigDecimal(parameterIndex, value);

        return self();
    }

    /**
     * Sets a BigInteger parameter value as a BigDecimal.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * BigInteger bigInt = new BigInteger("123456789012345678901234567890");
     * query.setBigDecimal(1, bigInt);   // converts to BigDecimal
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the BigInteger value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setBigDecimal(final int parameterIndex, final BigInteger value) throws SQLException {
        if (value == null) {
            stmt.setNull(parameterIndex, Types.DECIMAL);
        } else {
            stmt.setBigDecimal(parameterIndex, new BigDecimal(value));
        }

        return self();
    }

    /**
     * Sets a String parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setString(1, "John Doe")
     *      .setString(2, email);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the String value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setString(final int parameterIndex, final String value) throws SQLException {
        stmt.setString(parameterIndex, value);

        return self();
    }

    /**
     * Sets a CharSequence parameter value as a String.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * StringBuilder sb = new StringBuilder("Hello World");
     * query.setString(1, sb);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the CharSequence value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setString(final int parameterIndex, final CharSequence value) throws SQLException {
        stmt.setString(parameterIndex, value == null ? null : value.toString());

        return self();
    }

    /**
     * Sets a char parameter value as a String.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setString(1, 'A');   // stores as "A"
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the char value to set as a String
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setString(final int parameterIndex, final char value) throws SQLException {
        stmt.setString(parameterIndex, N.stringOf(value));

        return self();
    }

    /**
     * Sets a Character parameter value as a String, handling {@code null} values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Character initial = user.getMiddleInitial();   // might be null
     * query.setString(1, initial);                   // handles null automatically
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Character value to set as a String, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setString(final int parameterIndex, final Character value) throws SQLException {
        stmt.setString(parameterIndex, value == null ? null : N.stringOf(value.charValue()));

        return self();
    }

    /**
     * Sets a BigInteger parameter value as a String.
     * This is useful for databases that don't have native support for arbitrarily large integers.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * BigInteger largeNumber = new BigInteger("99999999999999999999999999999");
     * query.setString(1, largeNumber);   // stores as string
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the BigInteger value to set as a String, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     * @see #setBigIntegerAsString(int, BigInteger)
     */
    @Beta
    public This setString(final int parameterIndex, final BigInteger value) throws SQLException {
        if (value == null) {
            stmt.setNull(parameterIndex, Types.VARCHAR);
        } else {
            stmt.setString(parameterIndex, value.toString(10));
        }

        return self();
    }

    /**
     * Sets a BigInteger parameter value as a String.
     * This is useful for databases that don't have native support for arbitrarily large integers.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * BigInteger largeNumber = new BigInteger("99999999999999999999999999999");
     * query.setBigIntegerAsString(1, largeNumber);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the BigInteger value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     * @see #setString(int, BigInteger)
     */
    @Beta
    public This setBigIntegerAsString(final int parameterIndex, final BigInteger value) throws SQLException {
        return setString(parameterIndex, value);
    }

    /**
     * Sets a national character set String (NCHAR, NVARCHAR, LONGNVARCHAR) parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setNString(1, "こんにちは");   // Japanese text
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the String value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setNString(final int parameterIndex, final String value) throws SQLException {
        stmt.setNString(parameterIndex, value);

        return self();
    }

    /**
     * Sets a national character set CharSequence (NCHAR, NVARCHAR, LONGNVARCHAR) parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * StringBuilder text = new StringBuilder("世界");
     * query.setNString(1, text);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the CharSequence value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setNString(final int parameterIndex, final CharSequence value) throws SQLException {
        stmt.setNString(parameterIndex, value == null ? null : value.toString());

        return self();
    }

    /**
     * Sets a java.sql.Date parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.sql.Date date = java.sql.Date.valueOf("2023-12-25");
     * query.setDate(1, date);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Date value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setDate(final int parameterIndex, final java.sql.Date value) throws SQLException {
        stmt.setDate(parameterIndex, value);

        return self();
    }

    /**
     * Sets a java.util.Date parameter value as a SQL Date.
     * The driver receives a {@code java.sql.Date} with the same millisecond value. Whether the time
     * component is preserved depends on the driver and the target column type.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.util.Date utilDate = new java.util.Date();
     * query.setDate(1, utilDate);   // converts to SQL Date
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Date value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setDate(final int parameterIndex, final java.util.Date value) throws SQLException {
        stmt.setDate(parameterIndex, value == null ? null : (value instanceof final java.sql.Date d ? d : new java.sql.Date(value.getTime())));

        return self();
    }

    /**
     * Sets a SQL Date parameter value using a Calendar for timezone conversion.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
     * query.setDate(1, sqlDate, cal);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Date value to set, or {@code null} to set SQL {@code NULL}
     * @param cal the Calendar object to use for timezone conversion
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setDate(final int parameterIndex, final java.sql.Date value, final Calendar cal) throws SQLException {
        stmt.setDate(parameterIndex, value, cal);

        return self();
    }

    /**
     * Sets a LocalDate parameter value as a SQL Date.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LocalDate today = LocalDate.now();
     * query.setDate(1, today);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the LocalDate value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code value} is outside the range of {@link java.sql.Date}; this query is closed before the exception is thrown
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setDate(final int parameterIndex, final LocalDate value) throws IllegalArgumentException, SQLException {
        stmt.setDate(parameterIndex, value == null ? null : checkedDate(value));

        return self();
    }

    /**
     * Sets a java.sql.Time parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.sql.Time time = java.sql.Time.valueOf("14:30:00");
     * query.setTime(1, time);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Time value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setTime(final int parameterIndex, final java.sql.Time value) throws SQLException {
        stmt.setTime(parameterIndex, value);

        return self();
    }

    /**
     * Sets a java.util.Date parameter value as a SQL Time.
     * The driver receives a {@code java.sql.Time} with the same millisecond value. Whether the date
     * component is preserved depends on the driver and the target column type.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.util.Date utilDate = new java.util.Date();
     * query.setTime(1, utilDate);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Date value to set as Time, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setTime(final int parameterIndex, final java.util.Date value) throws SQLException {
        stmt.setTime(parameterIndex, value == null ? null : (value instanceof final java.sql.Time t ? t : new java.sql.Time(value.getTime())));

        return self();
    }

    /**
     * Sets a SQL Time parameter value using a Calendar for timezone conversion.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
     * query.setTime(1, sqlTime, cal);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Time value to set, or {@code null} to set SQL {@code NULL}
     * @param cal the Calendar object to use for timezone conversion
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setTime(final int parameterIndex, final java.sql.Time value, final Calendar cal) throws SQLException {
        stmt.setTime(parameterIndex, value, cal);

        return self();
    }

    /**
     * Sets a LocalTime parameter value as a SQL Time.
     * Fractional seconds are discarded by {@link java.sql.Time#valueOf(LocalTime)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LocalTime now = LocalTime.now();
     * query.setTime(1, now);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the LocalTime value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setTime(final int parameterIndex, final LocalTime value) throws SQLException {
        stmt.setTime(parameterIndex, value == null ? null : java.sql.Time.valueOf(value));

        return self();
    }

    /**
     * Sets a java.sql.Timestamp parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Timestamp ts = new Timestamp(System.currentTimeMillis());
     * query.setTimestamp(1, ts);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Timestamp value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setTimestamp(final int parameterIndex, final java.sql.Timestamp value) throws SQLException {
        stmt.setTimestamp(parameterIndex, value);

        return self();
    }

    /**
     * Sets a java.util.Date parameter value as a SQL Timestamp.
     * A {@link Timestamp} is bound unchanged, keeping its nanoseconds; any other {@code Date} (including
     * {@code java.sql.Date} and {@code java.sql.Time}) is converted by its millisecond value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.util.Date date = new java.util.Date();
     * query.setTimestamp(1, date);   // converts to Timestamp
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Date value to set as Timestamp, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if the value is outside the range of {@link Timestamp}; this query is closed before the
     *         exception is thrown
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setTimestamp(final int parameterIndex, final java.util.Date value) throws IllegalArgumentException, SQLException {
        stmt.setTimestamp(parameterIndex, checkedTimestamp(value));

        return self();
    }

    /**
     * Sets a SQL Timestamp parameter value using a Calendar for timezone conversion.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
     * query.setTimestamp(1, timestamp, cal);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Timestamp value to set, or {@code null} to set SQL {@code NULL}
     * @param cal the Calendar object to use for timezone conversion
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setTimestamp(final int parameterIndex, final java.sql.Timestamp value, final Calendar cal) throws SQLException {
        stmt.setTimestamp(parameterIndex, value, cal);

        return self();
    }

    /**
     * Sets a LocalDateTime parameter value as a SQL Timestamp.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LocalDateTime now = LocalDateTime.now();
     * query.setTimestamp(1, now);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the LocalDateTime value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if the value is outside the range of {@link Timestamp}; this query is closed before the
     *         exception is thrown
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setTimestamp(final int parameterIndex, final LocalDateTime value) throws IllegalArgumentException, SQLException {
        stmt.setTimestamp(parameterIndex, value == null ? null : checkedTimestamp(value));

        return self();
    }

    /**
     * Sets a ZonedDateTime parameter value as a SQL Timestamp.
     * The ZonedDateTime is converted to its corresponding instant in time. Its zone is not passed to the driver:
     * the {@code Timestamp} is bound without a {@code Calendar}, so a driver that needs a local date-time (for
     * example, for a {@code TIMESTAMP} column without time zone) derives it in the JVM default time zone.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ZonedDateTime zonedNow = ZonedDateTime.now();
     * query.setTimestamp(1, zonedNow);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the ZonedDateTime value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if the instant is outside the range of {@link Timestamp}; this query is closed before the
     *         exception is thrown
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setTimestamp(final int parameterIndex, final ZonedDateTime value) throws IllegalArgumentException, SQLException {
        stmt.setTimestamp(parameterIndex, value == null ? null : checkedTimestamp(value.toInstant()));

        return self();
    }

    /**
     * Sets an OffsetDateTime parameter value as a SQL Timestamp.
     * The OffsetDateTime is converted to its corresponding instant in time. Its offset is not passed to the driver:
     * the {@code Timestamp} is bound without a {@code Calendar}, so a driver that needs a local date-time (for
     * example, for a {@code TIMESTAMP} column without time zone) derives it in the JVM default time zone.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OffsetDateTime offsetNow = OffsetDateTime.now();
     * query.setTimestamp(1, offsetNow);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the OffsetDateTime value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if the instant is outside the range of {@link Timestamp}; this query is closed before the
     *         exception is thrown
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setTimestamp(final int parameterIndex, final OffsetDateTime value) throws IllegalArgumentException, SQLException {
        stmt.setTimestamp(parameterIndex, value == null ? null : checkedTimestamp(value.toInstant()));

        return self();
    }

    /**
     * Sets an Instant parameter value as a SQL Timestamp.
     * The {@code Timestamp} is bound without a {@code Calendar}, so a driver that needs a local date-time (for
     * example, for a {@code TIMESTAMP} column without time zone) derives it in the JVM default time zone.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Instant now = Instant.now();
     * query.setTimestamp(1, now);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Instant value to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if the instant is outside the range of {@link Timestamp}; this query is closed before the
     *         exception is thrown
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setTimestamp(final int parameterIndex, final Instant value) throws IllegalArgumentException, SQLException {
        stmt.setTimestamp(parameterIndex, value == null ? null : checkedTimestamp(value));

        return self();
    }

    final java.sql.Date checkedDate(final LocalDate value) {
        checkArgument(Jdbc.inSqlDateRange(value), "LocalDate is outside the range of java.sql.Date");
        return java.sql.Date.valueOf(value);
    }

    final Timestamp checkedTimestamp(final Instant value) {
        checkArgument(Jdbc.inTimestampRange(value), "Instant is outside the range of java.sql.Timestamp");
        return Timestamp.from(value);
    }

    final Timestamp checkedTimestamp(final LocalDateTime value) {
        checkArgument(Jdbc.inTimestampRange(value), "LocalDateTime is outside the range of java.sql.Timestamp");
        return Timestamp.valueOf(value);
    }

    final Timestamp checkedTimestamp(final java.util.Date value) {
        if (value == null) {
            return null;
        }
        if (value instanceof final Timestamp ts) {
            return ts;
        }

        final long millis = value.getTime();
        checkArgument(millis >= Jdbc.MIN_TIMESTAMP_MILLIS, "Date is outside the range of java.sql.Timestamp");
        return new Timestamp(millis);
    }

    /**
     * Sets a byte array parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * byte[] imageData = loadImageData();
     * query.setBytes(1, imageData);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the byte array to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setBytes(final int parameterIndex, final byte[] value) throws SQLException {
        stmt.setBytes(parameterIndex, value);

        return self();
    }

    final void checkStreamLength(final long length, final String argName) {
        if (length < 0) {
            checkArgument(false, "'" + argName + "' can't be negative: " + length);
        }
    }

    final void checkScaleOrLength(final Object value, final int scaleOrLength) {
        // Negative numeric scales are valid. Only streams and readers use this argument as a length.
        if (scaleOrLength < 0 && (value instanceof InputStream || value instanceof Reader)) {
            checkStreamLength(scaleOrLength, "scaleOrLength");
        }
    }

    /**
     * Sets an ASCII stream parameter value.
     * The JDBC driver will read the data from the stream as needed until end-of-file is reached.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (InputStream asciiStream = new FileInputStream("data.txt")) {
     *     query.setAsciiStream(1, asciiStream).execute();
     * }
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the input stream containing ASCII data, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setAsciiStream(final int parameterIndex, final InputStream value) throws SQLException {
        stmt.setAsciiStream(parameterIndex, value);

        return self();
    }

    /**
     * Sets an ASCII stream parameter value with a specified length.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * File file = new File("data.txt");
     * int length = Math.toIntExact(file.length());
     * try (InputStream asciiStream = new FileInputStream(file)) {
     *     query.setAsciiStream(1, asciiStream, length).execute();
     * }
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the input stream containing ASCII data, or {@code null} to set SQL {@code NULL}
     * @param length the number of bytes in the stream
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setAsciiStream(final int parameterIndex, final InputStream value, final int length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setAsciiStream(parameterIndex, value, length);

        return self();
    }

    /**
     * Sets an ASCII stream parameter value with a specified length.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * File file = new File("large_file.txt");
     * try (InputStream asciiStream = new FileInputStream(file)) {
     *     query.setAsciiStream(1, asciiStream, file.length()).execute();
     * }
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the input stream containing ASCII data, or {@code null} to set SQL {@code NULL}
     * @param length the number of bytes in the stream
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setAsciiStream(final int parameterIndex, final InputStream value, final long length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setAsciiStream(parameterIndex, value, length);

        return self();
    }

    /**
     * Sets a binary stream parameter value.
     * The JDBC driver will read the data from the stream as needed until end-of-file is reached.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (InputStream binaryStream = new FileInputStream("image.jpg")) {
     *     query.setBinaryStream(1, binaryStream).execute();
     * }
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the input stream containing binary data, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setBinaryStream(final int parameterIndex, final InputStream value) throws SQLException {
        stmt.setBinaryStream(parameterIndex, value);

        return self();
    }

    /**
     * Sets a binary stream parameter value with a specified length.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * File file = new File("document.pdf");
     * int length = Math.toIntExact(file.length());
     * try (InputStream binaryStream = new FileInputStream(file)) {
     *     query.setBinaryStream(1, binaryStream, length).execute();
     * }
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the input stream containing binary data, or {@code null} to set SQL {@code NULL}
     * @param length the number of bytes in the stream
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setBinaryStream(final int parameterIndex, final InputStream value, final int length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setBinaryStream(parameterIndex, value, length);

        return self();
    }

    /**
     * Sets a binary stream parameter value with a specified length.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * File file = new File("large_file.bin");
     * try (InputStream binaryStream = new FileInputStream(file)) {
     *     query.setBinaryStream(1, binaryStream, file.length()).execute();
     * }
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the input stream containing binary data, or {@code null} to set SQL {@code NULL}
     * @param length the number of bytes in the stream
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setBinaryStream(final int parameterIndex, final InputStream value, final long length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setBinaryStream(parameterIndex, value, length);

        return self();
    }

    /**
     * Sets a character stream parameter value.
     * The JDBC driver will read the data from the reader as needed until end-of-file is reached.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Reader reader = new FileReader("text.txt", StandardCharsets.UTF_8)) {
     *     query.setCharacterStream(1, reader).execute();
     * }
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the reader containing character data, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setCharacterStream(final int parameterIndex, final Reader value) throws SQLException {
        stmt.setCharacterStream(parameterIndex, value);

        return self();
    }

    /**
     * Sets a character stream parameter value with a specified length.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * StringReader reader = new StringReader("Hello World");
     * query.setCharacterStream(1, reader, 11).execute();
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the reader containing character data, or {@code null} to set SQL {@code NULL}
     * @param length the number of characters in the stream
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setCharacterStream(final int parameterIndex, final Reader value, final int length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setCharacterStream(parameterIndex, value, length);

        return self();
    }

    /**
     * Sets a character stream parameter value with a specified length.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String text = Files.readString(Path.of("large_text.txt"), StandardCharsets.UTF_8);
     * try (Reader reader = new StringReader(text)) {
     *     query.setCharacterStream(1, reader, (long) text.length()).execute();   // the cast selects this overload
     * }
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the reader containing character data, or {@code null} to set SQL {@code NULL}
     * @param length the number of characters in the stream
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setCharacterStream(final int parameterIndex, final Reader value, final long length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setCharacterStream(parameterIndex, value, length);

        return self();
    }

    /**
     * Sets a national character stream parameter value.
     * Used for NCHAR, NVARCHAR and LONGNVARCHAR columns.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * StringReader reader = new StringReader("Unicode テキスト");
     * query.setNCharacterStream(1, reader).execute();
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the reader containing national character data, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setNCharacterStream(final int parameterIndex, final Reader value) throws SQLException {
        stmt.setNCharacterStream(parameterIndex, value);

        return self();
    }

    /**
     * Sets a national character stream parameter value with a specified length.
     * Used for NCHAR, NVARCHAR and LONGNVARCHAR columns.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String text = "Unicode 文字列";
     * StringReader reader = new StringReader(text);
     * query.setNCharacterStream(1, reader, text.length()).execute();
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the reader containing national character data, or {@code null} to set SQL {@code NULL}
     * @param length the number of characters in the stream
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setNCharacterStream(final int parameterIndex, final Reader value, final long length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setNCharacterStream(parameterIndex, value, length);

        return self();
    }

    /**
     * Sets a Blob parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Blob blob = connection.createBlob();
     * try {
     *     blob.setBytes(1, imageData);
     *     query.setBlob(1, blob).execute();
     * } finally {
     *     blob.free();
     * }
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Blob object, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setBlob(final int parameterIndex, final java.sql.Blob value) throws SQLException {
        observeBinding(value);
        stmt.setBlob(parameterIndex, value);

        return self();
    }

    /**
     * Sets a Blob parameter value from an InputStream.
     * The data will be read from the stream as needed.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (InputStream imageStream = new FileInputStream("photo.jpg")) {
     *     query.setBlob(1, imageStream).execute();
     * }
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the input stream containing the data for the Blob, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setBlob(final int parameterIndex, final InputStream value) throws SQLException {
        stmt.setBlob(parameterIndex, value);

        return self();
    }

    /**
     * Sets a Blob parameter value from an InputStream with a specified length.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * File file = new File("video.mp4");
     * try (InputStream videoStream = new FileInputStream(file)) {
     *     query.setBlob(1, videoStream, file.length()).execute();
     * }
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the input stream containing the data for the Blob, or {@code null} to set SQL {@code NULL}
     * @param length the number of bytes in the stream
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setBlob(final int parameterIndex, final InputStream value, final long length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setBlob(parameterIndex, value, length);

        return self();
    }

    /**
     * Sets a Clob parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Clob clob = connection.createClob();
     * try {
     *     clob.setString(1, largeText);
     *     query.setClob(1, clob).execute();
     * } finally {
     *     clob.free();
     * }
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Clob object, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setClob(final int parameterIndex, final java.sql.Clob value) throws SQLException {
        observeBinding(value);
        stmt.setClob(parameterIndex, value);
        return self();
    }

    /**
     * Sets a Clob parameter value from a Reader.
     * The data will be read from the reader as needed.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Reader textReader = new FileReader("document.txt", StandardCharsets.UTF_8)) {
     *     query.setClob(1, textReader).execute();
     * }
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the reader containing the data for the Clob, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setClob(final int parameterIndex, final Reader value) throws SQLException {
        stmt.setClob(parameterIndex, value);
        return self();
    }

    /**
     * Sets a Clob parameter value from a Reader with a specified length.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * StringReader textReader = new StringReader(largeText);
     * query.setClob(1, textReader, largeText.length()).execute();
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the reader containing the data for the Clob, or {@code null} to set SQL {@code NULL}
     * @param length the number of characters in the stream
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setClob(final int parameterIndex, final Reader value, final long length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setClob(parameterIndex, value, length);

        return self();
    }

    /**
     * Sets an NClob parameter value.
     * Used for storing large amounts of national character data.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NClob nclob = connection.createNClob();
     * try {
     *     nclob.setString(1, unicodeText);
     *     query.setNClob(1, nclob).execute();
     * } finally {
     *     nclob.free();
     * }
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the NClob object, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setNClob(final int parameterIndex, final java.sql.NClob value) throws SQLException {
        observeBinding(value);
        stmt.setNClob(parameterIndex, value);

        return self();
    }

    /**
     * Sets an NClob parameter value from a Reader.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * StringReader unicodeReader = new StringReader("大きなテキスト");
     * query.setNClob(1, unicodeReader).execute();
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the reader containing the national character data, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setNClob(final int parameterIndex, final Reader value) throws SQLException {
        stmt.setNClob(parameterIndex, value);

        return self();
    }

    /**
     * Sets an NClob parameter value from a Reader with a specified length.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * StringReader unicodeReader = new StringReader(largeUnicodeText);
     * query.setNClob(1, unicodeReader, largeUnicodeText.length()).execute();
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the reader containing the national character data, or {@code null} to set SQL {@code NULL}
     * @param length the number of characters in the stream
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setNClob(final int parameterIndex, final Reader value, final long length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setNClob(parameterIndex, value, length);

        return self();
    }

    /**
     * Sets a URL parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * URL website = URI.create("https://example.com").toURL();
     * query.setURL(1, website);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the URL object, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setURL(final int parameterIndex, final URL value) throws SQLException {
        stmt.setURL(parameterIndex, value);

        return self();
    }

    /**
     * Sets an Array parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Array array = connection.createArrayOf("VARCHAR", new String[] {"A", "B", "C"});
     * try {
     *     query.setArray(1, array).execute();
     * } finally {
     *     array.free();
     * }
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Array object, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setArray(final int parameterIndex, final java.sql.Array value) throws SQLException {
        observeBinding(value);
        stmt.setArray(parameterIndex, value);

        return self();
    }

    /**
     * Sets a SQLXML parameter value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SQLXML xml = connection.createSQLXML();
     * try {
     *     xml.setString("<data>value</data>");
     *     query.setSQLXML(1, xml).execute();
     * } finally {
     *     xml.free();
     * }
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the SQLXML object, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setSQLXML(final int parameterIndex, final java.sql.SQLXML value) throws SQLException {
        observeBinding(value);
        stmt.setSQLXML(parameterIndex, value);

        return self();
    }

    /**
     * Sets a Ref parameter value.
     * A Ref is a reference to an SQL structured type value in the database.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Ref ref = resultSet.getRef("ref_column");
     * query.setRef(1, ref).execute();
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the Ref object, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setRef(final int parameterIndex, final java.sql.Ref value) throws SQLException {
        stmt.setRef(parameterIndex, value);

        return self();
    }

    /**
     * Sets a RowId parameter value.
     * A RowId is a unique identifier for a row in a database table.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * RowId rowId = resultSet.getRowId("ROWID");
     * query.setRowId(1, rowId).execute();
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the RowId object, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setRowId(final int parameterIndex, final java.sql.RowId value) throws SQLException {
        stmt.setRowId(parameterIndex, value);

        return self();
    }

    /**
     * Sets an Object parameter value.
     * If the value is {@code null}, it is set as SQL {@code NULL}; otherwise the value is set
     * using the Abacus {@link Type} resolved from its runtime class, which maps it to an
     * appropriate SQL type. Note that a bean/entity value is not expanded into columns: it is bound as
     * its JSON string via {@code setString}. Input streams and readers use the built-in stream handlers
     * unless the runtime class has a registered conversion. A {@code java.util.Optional}, {@link Optional},
     * {@link Nullable} or {@code Holder} value is unwrapped and its content bound; an empty one binds SQL {@code NULL}.
     *
     * <p>A {@code null} value is passed to {@code PreparedStatement.setObject(parameterIndex, null)} without a SQL type.
     * Not all drivers accept an untyped {@code NULL}; for portability use {@link #setNull(int, int)} or
     * {@link #setObject(int, Object, int)} instead.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setObject(1, "John")
     *      .setObject(2, LocalDate.now())
     *      .setObject(3, BigDecimal.valueOf(123.45));
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the object to set, or {@code null} to set SQL {@code NULL}
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if a built-in conversion to {@link Timestamp} would overflow (this query is not closed)
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed, or
     *         the driver fails to bind the {@code value}
     */
    public This setObject(final int parameterIndex, final Object value) throws SQLException {
        if (value == null) {
            stmt.setObject(parameterIndex, value);
        } else {
            bindTypedParameter(parameterIndex, JdbcUtil.runtimeParameterType(value), value);
        }

        return self();
    }

    // Resolve a mutable holder once so tracking and the driver see the same identity.
    final void bindTypedParameter(final int index, final Type<?> type, final Object value) throws SQLException {
        if (Jdbc.needsHolderUnwrap(value, type)) {
            final Jdbc.UnwrappedParameter resolved = Jdbc.unwrapBuiltInHolder(value, type);
            observeBinding(resolved.value());
            Jdbc.setUnwrappedTypedParameter(stmt, index, resolved.type(), resolved.value());
        } else {
            observeBinding(value);
            Jdbc.setUnwrappedTypedParameter(stmt, index, type, value);
        }
    }

    /**
     * Sets an Object parameter value with a specified SQL type.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setObject(1, "123", Types.INTEGER);   // passes "123" with target SQL type INTEGER (driver may coerce)
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the object to set, or {@code null} to set a typed SQL {@code NULL}
     * @param sqlType the SQL type to use (from {@link java.sql.Types})
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code sqlType} is not a standard {@code java.sql.Types} constant; this query is closed before the exception is thrown
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed,
     *         the driver does not support {@code sqlType} (typically reported as a {@code SQLFeatureNotSupportedException}), or the driver fails
     *         to bind the {@code value}
     * @see java.sql.Types
     */
    public This setObject(final int parameterIndex, final Object value, final int sqlType) throws IllegalArgumentException, SQLException {
        checkSqlType(sqlType);

        if (value == null) {
            // Route null through the dedicated setNull path: some drivers handle setObject(i, null, sqlType)
            // inconsistently, while setNull(i, sqlType) is the spec'd way to write a typed SQL NULL.
            stmt.setNull(parameterIndex, sqlType);
        } else {
            observeBinding(value);
            stmt.setObject(parameterIndex, value, sqlType);
        }

        return self();
    }

    /**
     * Sets an Object parameter value with a specified SQL type and scale or length.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setObject(1, 123.456, Types.DECIMAL, 2);   // 2 decimal places
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the object to set, or {@code null} to set a typed SQL {@code NULL}
     * @param sqlType the SQL type to use (from {@link java.sql.Types})
     * @param scaleOrLength for DECIMAL/NUMERIC types, the number of decimal places; for an
     *                      {@link InputStream} or {@link Reader}, the data length; otherwise ignored
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code sqlType} is not a standard {@code java.sql.Types} constant, or if {@code value} is a stream
     *         or reader and {@code scaleOrLength} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed,
     *         the driver does not support {@code sqlType} (typically reported as a {@code SQLFeatureNotSupportedException}), or the driver fails
     *         to bind the {@code value}
     * @see java.sql.Types
     */
    public This setObject(final int parameterIndex, final Object value, final int sqlType, final int scaleOrLength)
            throws IllegalArgumentException, SQLException {
        checkSqlType(sqlType);

        if (value == null) {
            // scale/length is irrelevant for a SQL NULL, so route to the dedicated setNull path (see setObject(int, Object, int)).
            stmt.setNull(parameterIndex, sqlType);
        } else {
            checkScaleOrLength(value, scaleOrLength);
            observeBinding(value);
            stmt.setObject(parameterIndex, value, sqlType, scaleOrLength);
        }

        return self();
    }

    /**
     * Sets an Object parameter value with a specified SQL type.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SQLType jsonType = JDBCType.OTHER;
     * query.setObject(1, jsonString, jsonType);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the object to set, or {@code null} to set a typed SQL {@code NULL}
     * @param sqlType the SQL type to use
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code sqlType} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed,
     *         the driver does not support {@code sqlType} (typically reported as a {@code SQLFeatureNotSupportedException}), or the driver fails
     *         to bind the {@code value}
     */
    public This setObject(final int parameterIndex, final Object value, final SQLType sqlType) throws IllegalArgumentException, SQLException {
        checkArgNotNull(sqlType, cs.sqlType);

        // PreparedStatement has no setNull(int, SQLType), so a null value is passed through to
        // setObject(int, Object, SQLType). Supporting drivers handle the SQLType and SQL NULL;
        // the JDBC default implementation throws SQLFeatureNotSupportedException.
        observeBinding(value);
        stmt.setObject(parameterIndex, value, sqlType);

        return self();
    }

    /**
     * Sets an Object parameter value with a specified SQL type and scale or length.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setObject(1, 123.456, JDBCType.DECIMAL, 2);
     * }</pre>
     *
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the object to set, or {@code null} to set a typed SQL {@code NULL}
     * @param sqlType the SQL type to use
     * @param scaleOrLength for DECIMAL/NUMERIC types, the number of decimal places; for an
     *                      {@link InputStream} or {@link Reader}, the data length; otherwise ignored
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code sqlType} is {@code null}, or if {@code value} is a stream or reader and
     *         {@code scaleOrLength} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if {@code parameterIndex} does not correspond to a parameter marker in the SQL statement, the statement is closed,
     *         the driver does not support {@code sqlType} (typically reported as a {@code SQLFeatureNotSupportedException}), or the driver fails
     *         to bind the {@code value}
     */
    public This setObject(final int parameterIndex, final Object value, final SQLType sqlType, final int scaleOrLength)
            throws IllegalArgumentException, SQLException {
        checkArgNotNull(sqlType, cs.sqlType);
        checkScaleOrLength(value, scaleOrLength);

        // See setObject(int, Object, SQLType): there is no setNull(int, SQLType), so a null value is passed
        // through to the driver's implementation, which must support the JDBC 4.2 overload.
        observeBinding(value);
        stmt.setObject(parameterIndex, value, sqlType, scaleOrLength);

        return self();
    }

    /**
     * Sets an Object parameter value using a custom Type handler.
     * This allows for custom serialization/deserialization logic.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Type<MyCustomType> customType = Type.of(MyCustomType.class);
     * query.setObject(1, myCustomObject, customType);
     * }</pre>
     *
     * @param <T> the type of the object being set as a parameter
     * @param parameterIndex the 1-based index of the parameter to set
     * @param value the object passed to the type handler; the handler determines how {@code null} is bound
     * @param type the Type handler for custom serialization. Must not be {@code null}.
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code type} is {@code null} (closing the query) or a built-in
     *         conversion to {@link Timestamp} would overflow (leaving the query open)
     * @throws SQLException if {@code type} fails to bind the {@code value}, for example because {@code parameterIndex} does not correspond to a
     *         parameter marker in the SQL statement or the statement is closed
     */
    public <T> This setObject(final int parameterIndex, final T value, final Type<T> type) throws IllegalArgumentException, SQLException {
        checkArgNotNull(type, cs.type);

        bindTypedParameter(parameterIndex, type, value);

        return self();
    }

    /**
     * Sets two String parameters starting from index 1.
     * Convenience method for queries with exactly two String parameters.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setParameters("John", "Doe")
     *      .list();   // SELECT * FROM users WHERE first_name = ? AND last_name = ?
     * }</pre>
     *
     * @param param1 the first String parameter
     * @param param2 the second String parameter
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed)
     * @throws SQLException if the SQL statement has fewer than two parameter markers, the statement is closed, or the driver
     *         fails to bind one of the values
     */
    public This setParameters(final String param1, final String param2) throws SQLException {
        checkOwnerThread();

        stmt.setString(1, param1);
        stmt.setString(2, param2);

        return self();
    }

    /**
     * Sets three String parameters starting from index 1.
     * Convenience method for queries with exactly three String parameters.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setParameters("John", "Doe", "john@example.com")
     *      .update();   // UPDATE users SET first_name = ?, last_name = ? WHERE email = ?
     * }</pre>
     *
     * @param param1 the first String parameter
     * @param param2 the second String parameter
     * @param param3 the third String parameter
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed)
     * @throws SQLException if the SQL statement has fewer than three parameter markers, the statement is closed, or the driver
     *         fails to bind one of the values
     */
    public This setParameters(final String param1, final String param2, final String param3) throws SQLException {
        checkOwnerThread();

        stmt.setString(1, param1);
        stmt.setString(2, param2);
        stmt.setString(3, param3);

        return self();
    }

    /**
     * Sets four String parameters starting from index 1.
     * Convenience method for queries with exactly four String parameters.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setParameters("John", "Doe", "john@example.com", "USA")
     *      .insert();
     * }</pre>
     *
     * @param param1 the first String parameter
     * @param param2 the second String parameter
     * @param param3 the third String parameter
     * @param param4 the fourth String parameter
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed)
     * @throws SQLException if the SQL statement has fewer than four parameter markers, the statement is closed, or the driver
     *         fails to bind one of the values
     */
    public This setParameters(final String param1, final String param2, final String param3, final String param4) throws SQLException {
        checkOwnerThread();

        stmt.setString(1, param1);
        stmt.setString(2, param2);
        stmt.setString(3, param3);
        stmt.setString(4, param4);

        return self();
    }

    /**
     * Sets five String parameters starting from index 1.
     * Convenience method for queries with exactly five String parameters.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setParameters("John", "Doe", "john@example.com", "123-456-7890", "New York")
     *      .execute();
     * }</pre>
     *
     * @param param1 the first String parameter
     * @param param2 the second String parameter
     * @param param3 the third String parameter
     * @param param4 the fourth String parameter
     * @param param5 the fifth String parameter
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed)
     * @throws SQLException if the SQL statement has fewer than five parameter markers, the statement is closed, or the driver
     *         fails to bind one of the values
     */
    public This setParameters(final String param1, final String param2, final String param3, final String param4, final String param5) throws SQLException {
        checkOwnerThread();

        stmt.setString(1, param1);
        stmt.setString(2, param2);
        stmt.setString(3, param3);
        stmt.setString(4, param4);
        stmt.setString(5, param5);

        return self();
    }

    /**
     * Sets six String parameters starting from index 1.
     * Convenience method for queries with exactly six String parameters.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setParameters("John", "Doe", "john@example.com", "123-456-7890", "New York", "USA")
     *      .execute();
     * }</pre>
     *
     * @param param1 the first String parameter
     * @param param2 the second String parameter
     * @param param3 the third String parameter
     * @param param4 the fourth String parameter
     * @param param5 the fifth String parameter
     * @param param6 the sixth String parameter
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed)
     * @throws SQLException if the SQL statement has fewer than six parameter markers, the statement is closed, or the driver
     *         fails to bind one of the values
     */
    public This setParameters(final String param1, final String param2, final String param3, final String param4, final String param5, final String param6)
            throws SQLException {
        checkOwnerThread();

        stmt.setString(1, param1);
        stmt.setString(2, param2);
        stmt.setString(3, param3);
        stmt.setString(4, param4);
        stmt.setString(5, param5);
        stmt.setString(6, param6);

        return self();
    }

    /**
     * Sets seven String parameters starting from index 1.
     * Convenience method for queries with exactly seven String parameters.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setParameters("John", "Doe", "john@example.com", "123-456-7890", "New York", "USA", "10001")
     *      .execute();
     * }</pre>
     *
     * @param param1 the first String parameter
     * @param param2 the second String parameter
     * @param param3 the third String parameter
     * @param param4 the fourth String parameter
     * @param param5 the fifth String parameter
     * @param param6 the sixth String parameter
     * @param param7 the seventh String parameter
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed)
     * @throws SQLException if the SQL statement has fewer than seven parameter markers, the statement is closed, or the driver
     *         fails to bind one of the values
     */
    public This setParameters(final String param1, final String param2, final String param3, final String param4, final String param5, final String param6,
            final String param7) throws SQLException {
        checkOwnerThread();

        stmt.setString(1, param1);
        stmt.setString(2, param2);
        stmt.setString(3, param3);
        stmt.setString(4, param4);
        stmt.setString(5, param5);
        stmt.setString(6, param6);
        stmt.setString(7, param7);

        return self();
    }

    /**
     * Sets three Object parameters starting from index 1.
     * Convenience method for queries with exactly three parameters of any type.
     * Each value is bound as by {@link #setObject(int, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setParameters("John", 25, LocalDate.now())
     *      .list();
     * }</pre>
     *
     * @param param1 the first parameter
     * @param param2 the second parameter
     * @param param3 the third parameter
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if a built-in conversion to {@link Timestamp} would overflow (this query is not closed)
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if a repeated stream or reader needs buffering and the query is closed or its transaction has completed
     * @throws SQLException if the SQL statement has fewer than three parameter markers, the statement is closed,
     *         the driver fails to bind a value, or buffering a repeated input fails (closing this query)
     */
    public This setParameters(final Object param1, final Object param2, final Object param3) throws SQLException {
        checkOwnerThread();

        final PositionalBindings bindings = new PositionalBindings(this, 1);
        bindings.add(param1);
        bindings.add(param2);
        bindings.add(param3);
        bindings.finish();
        return self();
    }

    /**
     * Sets four Object parameters starting from index 1.
     * Convenience method for queries with exactly four parameters of any type.
     * Each value is bound as by {@link #setObject(int, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setParameters("John Doe", 25, LocalDate.now(), true)
     *      .list(User.class);
     * }</pre>
     *
     * @param param1 the first parameter
     * @param param2 the second parameter
     * @param param3 the third parameter
     * @param param4 the fourth parameter
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if a built-in conversion to {@link Timestamp} would overflow (this query is not closed)
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if a repeated stream or reader needs buffering and the query is closed or its transaction has completed
     * @throws SQLException if the SQL statement has fewer than four parameter markers, the statement is closed,
     *         the driver fails to bind a value, or buffering a repeated input fails (closing this query)
     */
    public This setParameters(final Object param1, final Object param2, final Object param3, final Object param4) throws SQLException {
        checkOwnerThread();

        final PositionalBindings bindings = new PositionalBindings(this, 1);
        bindings.add(param1);
        bindings.add(param2);
        bindings.add(param3);
        bindings.add(param4);
        bindings.finish();
        return self();
    }

    /**
     * Sets five Object parameters starting from index 1.
     * Convenience method for queries with exactly five parameters of any type.
     * Each value is bound as by {@link #setObject(int, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setParameters("John Doe", 25, LocalDate.now(), true, new BigDecimal("50000.00"))
     *      .list(Employee.class);
     * }</pre>
     *
     * @param param1 the first parameter
     * @param param2 the second parameter
     * @param param3 the third parameter
     * @param param4 the fourth parameter
     * @param param5 the fifth parameter
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if a built-in conversion to {@link Timestamp} would overflow (this query is not closed)
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if a repeated stream or reader needs buffering and the query is closed or its transaction has completed
     * @throws SQLException if the SQL statement has fewer than five parameter markers, the statement is closed,
     *         the driver fails to bind a value, or buffering a repeated input fails (closing this query)
     */
    public This setParameters(final Object param1, final Object param2, final Object param3, final Object param4, final Object param5) throws SQLException {
        checkOwnerThread();

        final PositionalBindings bindings = new PositionalBindings(this, 1);
        bindings.add(param1);
        bindings.add(param2);
        bindings.add(param3);
        bindings.add(param4);
        bindings.add(param5);
        bindings.finish();
        return self();
    }

    /**
     * Sets six Object parameters starting from index 1.
     * Convenience method for queries with exactly six parameters of any type.
     * Each value is bound as by {@link #setObject(int, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setParameters("John Doe", 25, LocalDate.now(), true, new BigDecimal("50000.00"), "IT")
     *      .list(Employee.class);
     * }</pre>
     *
     * @param param1 the first parameter
     * @param param2 the second parameter
     * @param param3 the third parameter
     * @param param4 the fourth parameter
     * @param param5 the fifth parameter
     * @param param6 the sixth parameter
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if a built-in conversion to {@link Timestamp} would overflow (this query is not closed)
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if a repeated stream or reader needs buffering and the query is closed or its transaction has completed
     * @throws SQLException if the SQL statement has fewer than six parameter markers, the statement is closed,
     *         the driver fails to bind a value, or buffering a repeated input fails (closing this query)
     */
    public This setParameters(final Object param1, final Object param2, final Object param3, final Object param4, final Object param5, final Object param6)
            throws SQLException {
        checkOwnerThread();

        final PositionalBindings bindings = new PositionalBindings(this, 1);
        bindings.add(param1);
        bindings.add(param2);
        bindings.add(param3);
        bindings.add(param4);
        bindings.add(param5);
        bindings.add(param6);
        bindings.finish();
        return self();
    }

    /**
     * Sets seven Object parameters starting from index 1.
     * Convenience method for queries with exactly seven parameters of any type.
     * Each value is bound as by {@link #setObject(int, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setParameters("John", "Doe", 25, LocalDate.now(), true, new BigDecimal("50000.00"), "IT")
     *      .list(Employee.class);
     * }</pre>
     *
     * @param param1 the first parameter
     * @param param2 the second parameter
     * @param param3 the third parameter
     * @param param4 the fourth parameter
     * @param param5 the fifth parameter
     * @param param6 the sixth parameter
     * @param param7 the seventh parameter
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if a built-in conversion to {@link Timestamp} would overflow (this query is not closed)
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if a repeated stream or reader needs buffering and the query is closed or its transaction has completed
     * @throws SQLException if the SQL statement has fewer than seven parameter markers, the statement is closed,
     *         the driver fails to bind a value, or buffering a repeated input fails (closing this query)
     */
    public This setParameters(final Object param1, final Object param2, final Object param3, final Object param4, final Object param5, final Object param6,
            final Object param7) throws SQLException {
        checkOwnerThread();

        final PositionalBindings bindings = new PositionalBindings(this, 1);
        bindings.add(param1);
        bindings.add(param2);
        bindings.add(param3);
        bindings.add(param4);
        bindings.add(param5);
        bindings.add(param6);
        bindings.add(param7);
        bindings.finish();
        return self();
    }

    /**
     * Sets eight Object parameters starting from index 1.
     * Convenience method for queries with exactly eight parameters of any type.
     * Each value is bound as by {@link #setObject(int, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setParameters("John", "Doe", 25, LocalDate.now(), true, new BigDecimal("50000.00"), "IT", "Manager")
     *      .list(Employee.class);
     * }</pre>
     *
     * @param param1 the first parameter
     * @param param2 the second parameter
     * @param param3 the third parameter
     * @param param4 the fourth parameter
     * @param param5 the fifth parameter
     * @param param6 the sixth parameter
     * @param param7 the seventh parameter
     * @param param8 the eighth parameter
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if a built-in conversion to {@link Timestamp} would overflow (this query is not closed)
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if a repeated stream or reader needs buffering and the query is closed or its transaction has completed
     * @throws SQLException if the SQL statement has fewer than eight parameter markers, the statement is closed,
     *         the driver fails to bind a value, or buffering a repeated input fails (closing this query)
     */
    public This setParameters(final Object param1, final Object param2, final Object param3, final Object param4, final Object param5, final Object param6,
            final Object param7, final Object param8) throws SQLException {
        checkOwnerThread();

        final PositionalBindings bindings = new PositionalBindings(this, 1);
        bindings.add(param1);
        bindings.add(param2);
        bindings.add(param3);
        bindings.add(param4);
        bindings.add(param5);
        bindings.add(param6);
        bindings.add(param7);
        bindings.add(param8);
        bindings.finish();
        return self();
    }

    /**
     * Sets nine Object parameters starting from index 1.
     * Convenience method for queries with exactly nine parameters of any type.
     * Each value is bound as by {@link #setObject(int, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setParameters("John", "Doe", 25, LocalDate.now(), true, new BigDecimal("50000.00"), "IT", "Manager", LocalDateTime.now())
     *      .list(Employee.class);
     * }</pre>
     *
     * @param param1 the first parameter
     * @param param2 the second parameter
     * @param param3 the third parameter
     * @param param4 the fourth parameter
     * @param param5 the fifth parameter
     * @param param6 the sixth parameter
     * @param param7 the seventh parameter
     * @param param8 the eighth parameter
     * @param param9 the ninth parameter
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if a built-in conversion to {@link Timestamp} would overflow (this query is not closed)
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if a repeated stream or reader needs buffering and the query is closed or its transaction has completed
     * @throws SQLException if the SQL statement has fewer than nine parameter markers, the statement is closed,
     *         the driver fails to bind a value, or buffering a repeated input fails (closing this query)
     */
    public This setParameters(final Object param1, final Object param2, final Object param3, final Object param4, final Object param5, final Object param6,
            final Object param7, final Object param8, final Object param9) throws SQLException {
        checkOwnerThread();

        final PositionalBindings bindings = new PositionalBindings(this, 1);
        bindings.add(param1);
        bindings.add(param2);
        bindings.add(param3);
        bindings.add(param4);
        bindings.add(param5);
        bindings.add(param6);
        bindings.add(param7);
        bindings.add(param8);
        bindings.add(param9);
        bindings.finish();
        return self();
    }

    /**
     * Sets multiple int parameters starting from index 1.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setParameters(new int[] {10, 20, 30})
     *      .list();   // SELECT * FROM table WHERE col1 = ? AND col2 = ? AND col3 = ?
     * }</pre>
     *
     * @param parameters the array of int values to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameters} is {@code null}; this query is closed before the exception is thrown
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed)
     * @throws SQLException if the SQL statement has fewer parameter markers than {@code parameters} has elements, the statement
     *         is closed, or the driver fails to bind one of the values
     */
    public This setParameters(final int[] parameters) throws IllegalArgumentException, SQLException {
        return setParametersFrom(1, parameters);
    }

    /**
     * Sets multiple long parameters starting from index 1.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setParameters(new long[] {1000L, 2000L, 3000L})
     *      .list();
     * }</pre>
     *
     * @param parameters the array of long values to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameters} is {@code null}; this query is closed before the exception is thrown
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed)
     * @throws SQLException if the SQL statement has fewer parameter markers than {@code parameters} has elements, the statement
     *         is closed, or the driver fails to bind one of the values
     */
    public This setParameters(final long[] parameters) throws IllegalArgumentException, SQLException {
        return setParametersFrom(1, parameters);
    }

    /**
     * Sets multiple String parameters starting from index 1.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setParameters(new String[] {"John", "Doe", "USA"})
     *      .insert();
     * }</pre>
     *
     * @param parameters the array of String values to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameters} is {@code null}; this query is closed before the exception is thrown
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed)
     * @throws SQLException if the SQL statement has fewer parameter markers than {@code parameters} has elements, the statement
     *         is closed, or the driver fails to bind one of the values
     */
    public This setParameters(final String[] parameters) throws IllegalArgumentException, SQLException {
        return setParametersFrom(1, parameters);
    }

    /**
     * Sets multiple parameters of the same type starting from index 1.
     * The values are bound as by {@link #setParametersFrom(int, Object[])}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LocalDate[] dates = {LocalDate.now(), LocalDate.now().plusDays(7)};
     * query.setParameters(dates)
     *      .list();
     * }</pre>
     *
     * @param <T> the type of elements in the parameters array
     * @param parameters the array of values to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameters} is {@code null} (this query is closed before the exception is thrown),
     *         or if a built-in conversion to {@link Timestamp} would overflow (this query is not closed)
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if a repeated stream or reader needs buffering and the query is closed or its transaction has completed
     * @throws SQLException if the SQL statement has fewer parameter markers than {@code parameters} has elements, the statement
     *         is closed, a value cannot be bound, or a repeated input cannot be buffered (closing this query)
     */
    public <T> This setParameters(final T[] parameters) throws IllegalArgumentException, SQLException {
        return setParametersFrom(1, parameters);
    }

    /**
     * Sets multiple parameters from a Collection starting from index 1.
     * The values are bound as by {@link #setParametersFrom(int, Collection)}. The caller retains ownership
     * if iteration or a JDBC setter fails.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> names = Arrays.asList("Alice", "Bob", "Charlie");
     * query.setParameters(names)
     *      .list();   // SELECT * FROM users WHERE name IN (?, ?, ?)
     * }</pre>
     *
     * @param parameters the collection of values to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameters} is {@code null} (this query is closed before the exception is thrown),
     *         or if a built-in conversion to {@link Timestamp} would overflow (this query is not closed)
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if a repeated stream or reader needs buffering and the query is closed or its transaction has completed
     * @throws SQLException if the SQL statement has fewer parameter markers than {@code parameters} has elements, the statement
     *         is closed, a value cannot be bound, or a repeated input cannot be buffered (closing this query)
     */
    public This setParameters(final Collection<?> parameters) throws IllegalArgumentException, SQLException {
        return setParametersFrom(1, parameters);
    }

    /**
     * Sets multiple parameters from a typed Collection starting from index 1.
     * Every element, including a {@code null} one, is bound through the Abacus {@link Type} of {@code type},
     * not the type of the element's runtime class.
     * The caller retains ownership if iteration or a JDBC setter fails.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<LocalDate> dates = getDates();
     * query.setParameters(dates, LocalDate.class)
     *      .list();
     * }</pre>
     *
     * @param <T> the type of elements in the parameters collection
     * @param parameters the collection of values to set
     * @param type the class type of the parameters
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameters} or {@code type} is {@code null} (this query is closed before the exception is thrown),
     *         or if a built-in conversion to {@link Timestamp} would overflow (this query is not closed)
     * @throws RuntimeException if {@link Type#of(Class)} fails for {@code type}, for example because of a malformed custom type handler,
     *         also for an empty collection; whatever it throws is rethrown after closing this query, before any value is bound
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if a repeated stream or reader needs buffering and the query is closed or its transaction has completed
     * @throws SQLException if the SQL statement has fewer parameter markers than {@code parameters} has elements, the statement
     *         is closed, a value cannot be bound, or a repeated input cannot be buffered (closing this query)
     */
    public <T> This setParameters(final Collection<? extends T> parameters, final Class<T> type) throws IllegalArgumentException, SQLException {
        return setParametersFrom(1, parameters, type);
    }

    /**
     * Sets parameters using a custom ParametersSetter.
     * This allows for complex parameter setting logic.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setParameters(stmt -> {
     *     stmt.setString(1, user.getName());
     *     stmt.setInt(2, user.getAge());
     *     if (user.getEmail() != null) {
     *         stmt.setString(3, user.getEmail());
     *     } else {
     *         stmt.setNull(3, Types.VARCHAR);
     *     }
     * }).list();
     * }</pre>
     *
     * @param parametersSetter the function to set parameters on the PreparedStatement
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parametersSetter} is {@code null}. The query closes before throwing the exception.
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed)
     * @throws SQLException if {@code parametersSetter} throws {@code SQLException}, for example because it binds a parameter
     *         index that does not correspond to a parameter marker in the SQL statement. The query closes unless the
     *         exception wraps a rejection of this query on this thread that left it open.
     */
    public This setParameters(final Jdbc.ParametersSetter<? super Stmt> parametersSetter) throws IllegalArgumentException, SQLException {
        checkOwnerThread();
        checkArgNotNull(parametersSetter, cs.parametersSetter);

        try {
            parametersSetter.accept(stmt);
        } catch (final Throwable e) { // NOSONAR
            // Throwable: a setter can also throw an undeclared checked exception (Kotlin, sneaky throw).
            closeAfterFailedBinding(e);
            throw e;
        }

        return self();
    }

    /**
     * Sets parameters using a BiParametersSetter with additional context.
     * This allows passing additional data along with the statement for parameter setting.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getUser();
     * query.setParameters(user, (stmt, u) -> {
     *     stmt.setString(1, u.getName());
     *     stmt.setInt(2, u.getAge());
     *     stmt.setString(3, u.getEmail());
     * }).update();
     * }</pre>
     *
     * @param <T> the type of the additional parameter object
     * @param parameters the additional data to use when setting parameters
     * @param parametersSetter the function to set parameters on the PreparedStatement
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parametersSetter} is {@code null}. The query closes before throwing the exception.
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed)
     * @throws SQLException if {@code parametersSetter} throws {@code SQLException}, for example because it binds a parameter
     *         index that does not correspond to a parameter marker in the SQL statement. The query closes unless the
     *         exception wraps a rejection of this query on this thread that left it open.
     */
    public <T> This setParameters(final T parameters, final Jdbc.BiParametersSetter<? super Stmt, ? super T> parametersSetter)
            throws IllegalArgumentException, SQLException {
        checkOwnerThread();
        checkArgNotNull(parametersSetter, cs.parametersSetter);

        try {
            parametersSetter.accept(stmt, parameters);
        } catch (final Throwable e) { // NOSONAR - as in setParameters(ParametersSetter)
            closeAfterFailedBinding(e);
            throw e;
        }

        return self();
    }

    /**
     * Sets multiple int parameters starting from the specified index.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setString(1, "Active")
     *      .setParametersFrom(2, new int[] {10, 20, 30})
     *      .list();   // WHERE status = ? AND id IN (?, ?, ?)
     * }</pre>
     *
     * @param startParameterIndex the starting parameter index (1-based)
     * @param parameters the array of int values to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code startParameterIndex} is not positive, {@code parameters} is {@code null},
     *         or {@code startParameterIndex + parameters.length - 1} overflows {@code int} (this query is closed before the exception is thrown)
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed)
     * @throws SQLException if the SQL statement has no parameter marker at one of the positions filled from {@code startParameterIndex}
     *         onward, the statement is closed, or the driver fails to bind one of the values
     */
    public This setParametersFrom(int startParameterIndex, final int[] parameters) throws IllegalArgumentException, SQLException {
        checkOwnerThread();
        checkArgPositive(startParameterIndex, cs.startParameterIndex);
        checkArgNotNull(parameters, cs.parameters);
        checkArgument(parameters.length == 0 || startParameterIndex <= Integer.MAX_VALUE - (parameters.length - 1),
                "'startParameterIndex' + parameters.length overflows int");

        for (final int param : parameters) {
            stmt.setInt(startParameterIndex++, param);
        }

        return self();
    }

    /**
     * Sets multiple long parameters starting from the specified index.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setString(1, "Premium")
     *      .setParametersFrom(2, new long[] {1000L, 2000L, 3000L})
     *      .list();
     * }</pre>
     *
     * @param startParameterIndex the starting parameter index (1-based)
     * @param parameters the array of long values to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code startParameterIndex} is not positive, {@code parameters} is {@code null},
     *         or {@code startParameterIndex + parameters.length - 1} overflows {@code int} (this query is closed before the exception is thrown)
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed)
     * @throws SQLException if the SQL statement has no parameter marker at one of the positions filled from {@code startParameterIndex}
     *         onward, the statement is closed, or the driver fails to bind one of the values
     */
    public This setParametersFrom(int startParameterIndex, final long[] parameters) throws IllegalArgumentException, SQLException {
        checkOwnerThread();
        checkArgPositive(startParameterIndex, cs.startParameterIndex);
        checkArgNotNull(parameters, cs.parameters);
        checkArgument(parameters.length == 0 || startParameterIndex <= Integer.MAX_VALUE - (parameters.length - 1),
                "'startParameterIndex' + parameters.length overflows int");

        for (final long param : parameters) {
            stmt.setLong(startParameterIndex++, param);
        }

        return self();
    }

    /**
     * Sets multiple String parameters starting from the specified index.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setInt(1, 2023)
     *      .setParametersFrom(2, new String[] {"Q1", "Q2", "Q3", "Q4"})
     *      .list();
     * }</pre>
     *
     * @param startParameterIndex the starting parameter index (1-based)
     * @param parameters the array of String values to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code startParameterIndex} is not positive, {@code parameters} is {@code null},
     *         or {@code startParameterIndex + parameters.length - 1} overflows {@code int} (this query is closed before the exception is thrown)
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed)
     * @throws SQLException if the SQL statement has no parameter marker at one of the positions filled from {@code startParameterIndex}
     *         onward, the statement is closed, or the driver fails to bind one of the values
     */
    public This setParametersFrom(int startParameterIndex, final String[] parameters) throws IllegalArgumentException, SQLException {
        checkOwnerThread();
        checkArgPositive(startParameterIndex, cs.startParameterIndex);
        checkArgNotNull(parameters, cs.parameters);
        checkArgument(parameters.length == 0 || startParameterIndex <= Integer.MAX_VALUE - (parameters.length - 1),
                "'startParameterIndex' + parameters.length overflows int");

        for (final String param : parameters) {
            stmt.setString(startParameterIndex++, param);
        }

        return self();
    }

    /**
     * Sets multiple parameters of the same type starting from the specified index.
     * If the array's component type is a boxed primitive type or a non-primitive type (other than {@code Object}) accepted by a
     * 2-argument {@code PreparedStatement.setXxx(int, T)} setter (for example {@code Integer[]}, {@code BigDecimal[]}, or {@code byte[][]}),
     * every element, including a {@code null} one, is bound through the Abacus {@link Type} of that component type, so a {@code null} element
     * becomes a typed SQL {@code NULL}. Otherwise (for example {@code Object[]} or {@code LocalDate[]}) each element is bound as by
     * {@link #setObject(int, Object)}, where a {@code null} element is passed to the driver as an untyped {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * BigDecimal[] amounts = {new BigDecimal("100.50"), new BigDecimal("200.75")};
     * query.setString(1, "USD")
     *      .setParametersFrom(2, amounts)
     *      .list();
     * }</pre>
     *
     * @param <T> the type of elements in the parameters array
     * @param startParameterIndex the starting parameter index (1-based)
     * @param parameters the array of values to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code startParameterIndex} is not positive, {@code parameters} is {@code null},
     *         or {@code startParameterIndex + parameters.length - 1} overflows {@code int} (this query is closed before the exception is thrown),
     *         or if a built-in conversion to {@link Timestamp} would overflow (this query is not closed)
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if a repeated stream or reader needs buffering and the query is closed or its transaction has completed
     * @throws SQLException if the SQL statement has no parameter marker at one of the positions filled from {@code startParameterIndex}
     *         onward, the statement is closed, a value cannot be bound, or a repeated input cannot be buffered (closing this query)
     */
    public <T> This setParametersFrom(final int startParameterIndex, final T[] parameters) throws IllegalArgumentException, SQLException {
        checkOwnerThread();
        checkArgPositive(startParameterIndex, cs.startParameterIndex);
        checkArgNotNull(parameters, cs.parameters);
        checkArgument(parameters.length == 0 || startParameterIndex <= Integer.MAX_VALUE - (parameters.length - 1),
                "'startParameterIndex' + parameters.length overflows int");

        if (parameters.length == 0) {
            return self();
        }

        final Class<?> componentType = parameters.getClass().getComponentType();
        final PositionalBindings bindings = new PositionalBindings(this, startParameterIndex);

        if (stmtParameterClasses.contains(componentType)) {
            final Type<?> eleType = typeOrClose(componentType);

            for (final T param : parameters) {
                bindings.add(param, eleType);
            }
        } else {
            for (final Object param : parameters) {
                bindings.add(param);
            }
        }

        bindings.finish();
        return self();
    }

    /**
     * Sets multiple parameters from a Collection starting from the specified index.
     * Each element is bound as by {@link #setObject(int, Object)}, so a {@code null} element is passed to the driver as
     * an untyped {@code NULL}; use {@link #setParametersFrom(int, Collection, Class)} to bind every element, including
     * {@code null}, through one declared type.
     *
     * <p>Invalid arguments, parameter index overflow, and failures while buffering a repeated stream or reader close the query.
     * If iteration or a JDBC setter fails, earlier parameters may already be bound. Close the query or rebind all parameters before execution.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> categories = Arrays.asList("Electronics", "Books", "Clothing");
     * query.setDate(1, startDate)
     *      .setParametersFrom(2, categories)
     *      .list();
     * }</pre>
     *
     * @param startParameterIndex the starting parameter index (1-based)
     * @param parameters the collection of values to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code startParameterIndex} is not positive, {@code parameters} is {@code null},
     *         or {@code startParameterIndex + parameters.size() - 1} overflows {@code int} (this query is closed before the exception is thrown),
     *         or if a built-in conversion to {@link Timestamp} would overflow (this query is not closed)
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if a repeated stream or reader needs buffering and the query is closed or its transaction has completed
     * @throws SQLException if the SQL statement has no parameter marker at one of the positions filled from {@code startParameterIndex}
     *         onward, the statement is closed, a value cannot be bound, or a repeated input cannot be buffered (closing this query)
     */
    public This setParametersFrom(final int startParameterIndex, final Collection<?> parameters) throws IllegalArgumentException, SQLException {
        checkOwnerThread();
        checkArgPositive(startParameterIndex, cs.startParameterIndex);
        checkArgNotNull(parameters, cs.parameters);
        return bindCollection(startParameterIndex, parameters, null);
    }

    /**
     * Sets multiple parameters from a typed Collection starting from the specified index.
     * Every element, including a {@code null} one, is bound through the Abacus {@link Type} of {@code type},
     * not the type of the element's runtime class.
     *
     * <p>Invalid arguments, parameter index overflow, failure to resolve the declared type, and failures while buffering a repeated stream or reader
     * close the query. If iteration or a JDBC setter fails, close the query or rebind all parameters before execution.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Set<UUID> userIds = getUserIds();
     * query.setString(1, "Active")
     *      .setParametersFrom(2, userIds, UUID.class)
     *      .list();
     * }</pre>
     *
     * @param <T> the type of elements in the parameters collection
     * @param startParameterIndex the starting parameter index (1-based)
     * @param parameters the collection of values to set
     * @param type the class type of the parameters
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code startParameterIndex} is not positive, if {@code parameters} or {@code type} is {@code null},
     *         or if {@code startParameterIndex + parameters.size() - 1} overflows {@code int} (this query is closed before the exception is thrown),
     *         or if a built-in conversion to {@link Timestamp} would overflow (this query is not closed)
     * @throws RuntimeException if {@link Type#of(Class)} fails for {@code type}, for example because of a malformed custom type handler,
     *         also for an empty collection; whatever it throws is rethrown after closing this query, before any value is bound
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if a repeated stream or reader needs buffering and the query is closed or its transaction has completed
     * @throws SQLException if the SQL statement has no parameter marker at one of the positions filled from {@code startParameterIndex}
     *         onward, the statement is closed, a value cannot be bound, or a repeated input cannot be buffered (closing this query)
     */
    public <T> This setParametersFrom(final int startParameterIndex, final Collection<? extends T> parameters, final Class<T> type)
            throws IllegalArgumentException, SQLException {
        checkOwnerThread();
        checkArgPositive(startParameterIndex, cs.startParameterIndex);
        checkArgNotNull(parameters, cs.parameters);
        checkArgNotNull(type, cs.type);
        return bindCollection(startParameterIndex, parameters, type);
    }

    private <T> This bindCollection(final int startParameterIndex, final Collection<? extends T> parameters, final Class<T> type) throws SQLException {
        final int size = parameters.size();
        checkArgument(size == 0 || startParameterIndex <= Integer.MAX_VALUE - (size - 1), "'startParameterIndex' + parameters.size() overflows int");

        final Type<T> declaredType = type == null ? null : typeOrClose(type);

        if (size == 0) {
            return self();
        }

        final PositionalBindings bindings = new PositionalBindings(this, startParameterIndex);

        // Like positional array setters, leave a partially bound statement with its caller on driver failure.
        for (final T param : parameters) {
            // A live collection can grow between size() and traversal.
            checkArgument(bindings.nextIndex() > 0, "'startParameterIndex' + parameters.size() overflows int");

            if (declaredType != null) {
                bindings.add(param, declaredType);
            } else {
                bindings.add(param);
            }
        }

        bindings.finish();
        return self();
    }

    /**
     * Sets parameters using a custom ParametersSetter that operates on this query instance.
     * This provides access to all the parameter setting methods of this class.
     *
     * <p><b>Note:</b> The method name {@code settParameters} (with double "t") is intentional
     * to avoid conflict with {@code setParameters}, which sets parameters via a
     * {@code PreparedStatement}-based setter. This method instead operates on the
     * {@code AbstractQuery} instance itself, providing access to the full fluent API.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.settParameters(q -> {
     *     q.setString(1, "John")
     *      .setInt(2, 25)
     *      .setDate(3, LocalDate.now());
     * }).list();
     * }</pre>
     *
     * @param parametersSetter the function to set parameters on this query
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parametersSetter} is {@code null}. The query closes before throwing the exception.
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed)
     * @throws SQLException if {@code parametersSetter} throws {@code SQLException}, for example because it binds a parameter
     *         index that does not correspond to a parameter marker in the SQL statement. The query closes unless the
     *         exception wraps a rejection of this query on this thread that left it open.
     */
    @Beta
    public This settParameters(final Jdbc.ParametersSetter<? super This> parametersSetter) throws IllegalArgumentException, SQLException {
        checkOwnerThread();
        checkArgNotNull(parametersSetter, cs.parametersSetter);

        try {
            parametersSetter.accept(self());
        } catch (final Throwable e) { // NOSONAR - as in setParameters(ParametersSetter)
            closeAfterFailedBinding(e);
            throw e;
        }

        return self();
    }

    /**
     * Sets parameters using a BiParametersSetter that operates on this query instance with additional context.
     *
     * <p><b>Note:</b> The method name {@code settParameters} (with double "t") is intentional
     * to avoid conflict with {@code setParameters}, which sets parameters via a
     * {@code PreparedStatement}-based setter. This method instead operates on the
     * {@code AbstractQuery} instance itself, providing access to the full fluent API.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * UserFilter filter = getUserFilter();
     * query.settParameters(filter, (q, f) -> {
     *     q.setString(1, f.getName());
     *     if (f.getMinAge() != null) {
     *         q.setInt(2, f.getMinAge());
     *     } else {
     *         q.setNull(2, Types.INTEGER);
     *     }
     * }).list();
     * }</pre>
     *
     * @param <T> the type of the additional parameter object
     * @param parameters the additional data to use when setting parameters
     * @param parametersSetter the function to set parameters on this query
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parametersSetter} is {@code null}. The query closes before throwing the exception.
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed)
     * @throws SQLException if {@code parametersSetter} throws {@code SQLException}, for example because it binds a parameter
     *         index that does not correspond to a parameter marker in the SQL statement. The query closes unless the
     *         exception wraps a rejection of this query on this thread that left it open.
     */
    @Beta
    public <T> This settParameters(final T parameters, final Jdbc.BiParametersSetter<? super This, ? super T> parametersSetter)
            throws IllegalArgumentException, SQLException {
        checkOwnerThread();
        checkArgNotNull(parametersSetter, cs.parametersSetter);

        try {
            parametersSetter.accept(self(), parameters);
        } catch (final Throwable e) { // NOSONAR - as in setParameters(ParametersSetter)
            closeAfterFailedBinding(e);
            throw e;
        }

        return self();
    }

    /**
     * Sets the same SQL {@code NULL} value to multiple parameter positions.
     * Useful when multiple parameters should be NULL with the same SQL type.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Set positions 2, 4, and 6 to NULL (VARCHAR)
     * query.setString(1, "Active")
     *      .setNullForIndices(Types.VARCHAR, 2, 4, 6)
     *      .setInt(3, 100)
     *      .setDate(5, LocalDate.now());
     * }</pre>
     *
     * @param sqlType the SQL type to set, as defined in {@link java.sql.Types}
     * @param parameterIndices the parameter positions to set to NULL
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameterIndices} is null/empty or contains a non-positive index (this query is closed
     *         before the exception is thrown)
     * @throws SQLException if an index in {@code parameterIndices} does not correspond to a parameter marker in the SQL statement,
     *         the statement is closed, or the driver fails to bind the value
     * @see java.sql.Types
     */
    @Beta
    public This setNullForIndices(final int sqlType, final int... parameterIndices) throws IllegalArgumentException, SQLException {
        checkParameterIndices(parameterIndices);

        for (final int parameterIndex : parameterIndices) {
            setNull(parameterIndex, sqlType);
        }

        return self();
    }

    /**
     * Sets the same Boolean value to multiple parameter positions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setBooleanForIndices(true, 1, 3, 5, 7);
     * }</pre>
     *
     * @param value the Boolean value to set, or {@code null} to set SQL {@code NULL}
     * @param parameterIndices the parameter positions to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameterIndices} is null/empty or contains a non-positive index (this query is closed
     *         before the exception is thrown)
     * @throws SQLException if an index in {@code parameterIndices} does not correspond to a parameter marker in the SQL statement, the statement
     *         is closed, or the driver fails to bind the {@code value}
     */
    @Beta
    public This setBooleanForIndices(final Boolean value, final int... parameterIndices) throws IllegalArgumentException, SQLException {
        checkParameterIndices(parameterIndices);

        for (final int parameterIndex : parameterIndices) {
            setBoolean(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets the same Integer value to multiple parameter positions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Set default status code to multiple positions
     * query.setIntForIndices(0, 2, 5, 8);
     * }</pre>
     *
     * @param value the Integer value to set, or {@code null} to set SQL {@code NULL}
     * @param parameterIndices the parameter positions to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameterIndices} is null/empty or contains a non-positive index (this query is closed
     *         before the exception is thrown)
     * @throws SQLException if an index in {@code parameterIndices} does not correspond to a parameter marker in the SQL statement, the statement
     *         is closed, or the driver fails to bind the {@code value}
     */
    @Beta
    public This setIntForIndices(final Integer value, final int... parameterIndices) throws IllegalArgumentException, SQLException {
        checkParameterIndices(parameterIndices);

        for (final int parameterIndex : parameterIndices) {
            setInt(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets the same Long value to multiple parameter positions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setLongForIndices(System.currentTimeMillis(), 2, 4, 6);
     * }</pre>
     *
     * @param value the Long value to set, or {@code null} to set SQL {@code NULL}
     * @param parameterIndices the parameter positions to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameterIndices} is null/empty or contains a non-positive index (this query is closed
     *         before the exception is thrown)
     * @throws SQLException if an index in {@code parameterIndices} does not correspond to a parameter marker in the SQL statement, the statement
     *         is closed, or the driver fails to bind the {@code value}
     */
    @Beta
    public This setLongForIndices(final Long value, final int... parameterIndices) throws IllegalArgumentException, SQLException {
        checkParameterIndices(parameterIndices);

        for (final int parameterIndex : parameterIndices) {
            setLong(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets the same Double value to multiple parameter positions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setDoubleForIndices(0.0, 1, 3, 5, 7);
     * }</pre>
     *
     * @param value the Double value to set, or {@code null} to set SQL {@code NULL}
     * @param parameterIndices the parameter positions to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameterIndices} is null/empty or contains a non-positive index (this query is closed
     *         before the exception is thrown)
     * @throws SQLException if an index in {@code parameterIndices} does not correspond to a parameter marker in the SQL statement, the statement
     *         is closed, or the driver fails to bind the {@code value}
     */
    @Beta
    public This setDoubleForIndices(final Double value, final int... parameterIndices) throws IllegalArgumentException, SQLException {
        checkParameterIndices(parameterIndices);

        for (final int parameterIndex : parameterIndices) {
            setDouble(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets the same String value to multiple parameter positions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setStringForIndices("N/A", 2, 4, 6, 8);
     * }</pre>
     *
     * @param value the String value to set, or {@code null} to set SQL {@code NULL}
     * @param parameterIndices the parameter positions to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameterIndices} is null/empty or contains a non-positive index (this query is closed
     *         before the exception is thrown)
     * @throws SQLException if an index in {@code parameterIndices} does not correspond to a parameter marker in the SQL statement, the statement
     *         is closed, or the driver fails to bind the {@code value}
     */
    @Beta
    public This setStringForIndices(final String value, final int... parameterIndices) throws IllegalArgumentException, SQLException {
        checkParameterIndices(parameterIndices);

        for (final int parameterIndex : parameterIndices) {
            setString(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets the same Date value to multiple parameter positions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.sql.Date today = new java.sql.Date(System.currentTimeMillis());
     * query.setDateForIndices(today, 1, 3, 5);
     * }</pre>
     *
     * @param value the Date value to set, or {@code null} to set SQL {@code NULL}
     * @param parameterIndices the parameter positions to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameterIndices} is null/empty or contains a non-positive index (this query is closed
     *         before the exception is thrown)
     * @throws SQLException if an index in {@code parameterIndices} does not correspond to a parameter marker in the SQL statement, the statement
     *         is closed, or the driver fails to bind the {@code value}
     */
    @Beta
    public This setDateForIndices(final java.sql.Date value, final int... parameterIndices) throws IllegalArgumentException, SQLException {
        checkParameterIndices(parameterIndices);

        for (final int parameterIndex : parameterIndices) {
            setDate(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets the same java.util.Date value to multiple parameter positions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.util.Date now = new java.util.Date();
     * query.setDateForIndices(now, 2, 4, 6);
     * }</pre>
     *
     * @param value the Date value to set, or {@code null} to set SQL {@code NULL}
     * @param parameterIndices the parameter positions to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameterIndices} is null/empty or contains a non-positive index (this query is closed
     *         before the exception is thrown)
     * @throws SQLException if an index in {@code parameterIndices} does not correspond to a parameter marker in the SQL statement, the statement
     *         is closed, or the driver fails to bind the {@code value}
     */
    @Beta
    public This setDateForIndices(final java.util.Date value, final int... parameterIndices) throws IllegalArgumentException, SQLException {
        checkParameterIndices(parameterIndices);

        final java.sql.Date sqlDate = value == null ? null : (value instanceof java.sql.Date d ? d : new java.sql.Date(value.getTime()));

        for (final int parameterIndex : parameterIndices) {
            setDate(parameterIndex, sqlDate);
        }

        return self();
    }

    /**
     * Sets the same Time value to multiple parameter positions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.sql.Time noon = java.sql.Time.valueOf("12:00:00");
     * query.setTimeForIndices(noon, 1, 3, 5);
     * }</pre>
     *
     * @param value the Time value to set, or {@code null} to set SQL {@code NULL}
     * @param parameterIndices the parameter positions to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameterIndices} is null/empty or contains a non-positive index (this query is closed
     *         before the exception is thrown)
     * @throws SQLException if an index in {@code parameterIndices} does not correspond to a parameter marker in the SQL statement, the statement
     *         is closed, or the driver fails to bind the {@code value}
     */
    @Beta
    public This setTimeForIndices(final java.sql.Time value, final int... parameterIndices) throws IllegalArgumentException, SQLException {
        checkParameterIndices(parameterIndices);

        for (final int parameterIndex : parameterIndices) {
            setTime(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets the same java.util.Date value as Time to multiple parameter positions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.util.Date time = new java.util.Date();
     * query.setTimeForIndices(time, 2, 4, 6);
     * }</pre>
     *
     * @param value the Date value to set as Time, or {@code null} to set SQL {@code NULL}
     * @param parameterIndices the parameter positions to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameterIndices} is null/empty or contains a non-positive index (this query is closed
     *         before the exception is thrown)
     * @throws SQLException if an index in {@code parameterIndices} does not correspond to a parameter marker in the SQL statement, the statement
     *         is closed, or the driver fails to bind the {@code value}
     */
    @Beta
    public This setTimeForIndices(final java.util.Date value, final int... parameterIndices) throws IllegalArgumentException, SQLException {
        checkParameterIndices(parameterIndices);

        final java.sql.Time sqlTime = value == null ? null : (value instanceof java.sql.Time t ? t : new java.sql.Time(value.getTime()));

        for (final int parameterIndex : parameterIndices) {
            setTime(parameterIndex, sqlTime);
        }

        return self();
    }

    /**
     * Sets the same Timestamp value to multiple parameter positions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Timestamp ts = new Timestamp(System.currentTimeMillis());
     * query.setTimestampForIndices(ts, 1, 3, 5, 7);
     * }</pre>
     *
     * @param value the Timestamp value to set, or {@code null} to set SQL {@code NULL}
     * @param parameterIndices the parameter positions to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if {@code parameterIndices} is null/empty or contains a non-positive index (this query is closed
     *         before the exception is thrown)
     * @throws SQLException if an index in {@code parameterIndices} does not correspond to a parameter marker in the SQL statement, the statement
     *         is closed, or the driver fails to bind the {@code value}
     */
    @Beta
    public This setTimestampForIndices(final java.sql.Timestamp value, final int... parameterIndices) throws IllegalArgumentException, SQLException {
        checkParameterIndices(parameterIndices);

        for (final int parameterIndex : parameterIndices) {
            setTimestamp(parameterIndex, value);
        }

        return self();
    }

    /**
     * Sets the same java.util.Date value as Timestamp to multiple parameter positions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.util.Date now = new java.util.Date();
     * query.setTimestampForIndices(now, 2, 4, 6, 8);
     * }</pre>
     *
     * @param value the Date value to set as Timestamp, or {@code null} to set SQL {@code NULL}
     * @param parameterIndices the parameter positions to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalArgumentException if the positions are absent or non-positive, or the date is outside the range of
     *         {@link Timestamp}. This closes the query
     * @throws SQLException if an index in {@code parameterIndices} does not correspond to a parameter marker in the SQL statement, the statement
     *         is closed, or the driver fails to bind the {@code value}
     */
    @Beta
    public This setTimestampForIndices(final java.util.Date value, final int... parameterIndices) throws IllegalArgumentException, SQLException {
        checkParameterIndices(parameterIndices);

        final Timestamp sqlTimestamp = checkedTimestamp(value);

        for (final int parameterIndex : parameterIndices) {
            setTimestamp(parameterIndex, sqlTimestamp);
        }

        return self();
    }

    /**
     * Sets the same Object value to multiple parameter positions.
     *
     * <p>Built-in stream and reader types are buffered in memory when multiple indices are supplied,
     * with an independent cursor for every binding. A single index and custom type handlers retain
     * their normal binding behavior. The caller owns the original stream or reader; it is not closed.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * UUID defaultId = UUID.randomUUID();
     * query.setObjectForIndices(defaultId, 1, 3, 5, 7);
     * }</pre>
     *
     * @param value the Object value to set as by {@link #setObject(int, Object)}, or {@code null} to set SQL {@code NULL}
     * @param parameterIndices the parameter positions to set
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if a built-in stream or reader needs buffering and this query is closed, or was prepared in a
     *         {@code JdbcUtil} transaction and is called on another thread or after that transaction has completed (see the class
     *         documentation)
     * @throws IllegalArgumentException if {@code parameterIndices} is {@code null}, empty, or contains a non-positive index
     *         (this query is closed before the exception is thrown), or if a built-in conversion to {@link Timestamp}
     *         would overflow (this query is not closed)
     * @throws SQLException if an index in {@code parameterIndices} does not correspond to a parameter marker in the SQL statement, the statement
     *         is closed, or the driver fails to bind the {@code value}; also if buffering fails, in which case this query is closed
     */
    @Beta
    public This setObjectForIndices(final Object value, final int... parameterIndices) throws IllegalStateException, IllegalArgumentException, SQLException {
        checkParameterIndices(parameterIndices);

        if (value == null) {
            for (final int parameterIndex : parameterIndices) {
                stmt.setObject(parameterIndex, null);
            }
        } else {
            // Resolve the type and unwrap built-in holders once for all indices, so that a stream or reader inside a holder
            // is buffered like a direct one. A value that is not in a built-in holder is returned as is, with its own type.
            final Jdbc.UnwrappedParameter resolved = Jdbc.unwrapBuiltInHolder(value, JdbcUtil.runtimeParameterType(value));
            final Object effectiveValue = resolved.value();
            final Type<Object> effectiveType = resolved.type();
            observeBinding(effectiveValue);

            if (parameterIndices.length > 1 && JdbcUtil.usesBuiltInStreamBinding(effectiveValue, effectiveType)) {
                final Supplier<?> copies = bufferInput(effectiveValue);
                for (final int parameterIndex : parameterIndices) {
                    effectiveType.set(stmt, parameterIndex, copies.get());
                }
            } else {
                for (final int parameterIndex : parameterIndices) {
                    Jdbc.setUnwrappedTypedParameter(stmt, parameterIndex, effectiveType, effectiveValue);
                }
            }
        }

        return self();
    }

    /**
     * Validates that {@code parameterIndices} is neither {@code null} nor empty and that every index is
     * positive (parameter indices are 1-based). Consistent with the other argument checks in this class,
     * a failed validation closes this query before throwing.
     *
     * @param parameterIndices the parameter indices to validate
     * @throws IllegalArgumentException if {@code parameterIndices} is {@code null}/empty or contains a non-positive index
     */
    private void checkParameterIndices(final int... parameterIndices) throws IllegalArgumentException {
        checkArgument(N.notEmpty(parameterIndices), "'parameterIndices' can't be null or empty");

        for (final int parameterIndex : parameterIndices) {
            if (parameterIndex <= 0) {
                checkArgument(false, "'parameterIndices' must all be positive. It can't be: " + N.toString(parameterIndices));
            }
        }
    }

    final Supplier<?> bufferInput(final Object value) throws SQLException {
        return bufferInput(value, Long.MAX_VALUE);
    }

    final <T> Supplier<T> bufferInput(final T value, final long length) throws SQLException {
        assertNotClosed();
        try {
            return JdbcUtil.bufferForRepeatedBinding(value, length);
        } catch (final Throwable e) { // NOSONAR - the caller's stream or reader may throw an undeclared checked exception
            // Inputs can already be partially consumed. Release the statement and any connection held by this query.
            closeSuppressingFailure(e);
            throw e;
        }
    }

    // A later position or name can refer to the same input. Once we see a stream, collect the rest of this
    // row in binding order so an eager driver cannot exhaust the input before we discover aliases.
    // K is a JDBC position or a procedure parameter name.
    static final class PendingBindings<K> {
        // Sentinel marking a stream seen once so only a second (aliased) sight triggers buffering.
        private static final Supplier<?> UNBUFFERED = () -> {
            throw new AssertionError("Unbuffered stream sentinel should never be invoked");
        };

        private record Binding<K>(K key, Object value, Type<Object> type, boolean stream) {
        }

        private final Throwables.TriConsumer<K, Object, Type<Object>, SQLException> setter;
        private final Throwables.Function<Object, Supplier<?>, SQLException> buffer;
        private final List<Binding<K>> bindings = new ArrayList<>(4);
        private int streamCount;
        private Object sharedInput;

        PendingBindings(final Throwables.TriConsumer<K, Object, Type<Object>, SQLException> setter,
                final Throwables.Function<Object, Supplier<?>, SQLException> buffer) {
            this.setter = setter;
            this.buffer = buffer;
        }

        void add(final K key, final Object value, final Type<Object> type, final boolean stream) {
            bindings.add(new Binding<>(key, value, type, stream));
            if (stream) {
                if (streamCount++ == 0) {
                    sharedInput = value;
                } else if (sharedInput != value) {
                    sharedInput = null;
                }
            }
        }

        void bind() throws SQLException {
            // Buffer only after every lookup succeeds. A single use passes the original input to the driver.
            // A repeated named parameter commonly refers to just one input. Avoid a map and another pass in that case.
            final Supplier<?> sharedReplay = streamCount > 1 && sharedInput != null ? buffer.apply(sharedInput) : null;
            final IdentityHashMap<Object, Supplier<?>> replays = streamCount > 1 && sharedInput == null ? new IdentityHashMap<>(2) : null;
            if (replays != null) {
                for (final Binding<K> binding : bindings) {
                    if (binding.stream()) {
                        final Object source = binding.value();
                        // The first sight stores UNBUFFERED, the second buffers the stream; later ones find the copies.
                        if (replays.putIfAbsent(source, UNBUFFERED) == UNBUFFERED) {
                            replays.put(source, buffer.apply(source));
                        }
                    }
                }
            }

            for (final Binding<K> binding : bindings) {
                final Supplier<?> copy = binding.stream() ? (replays == null ? sharedReplay : replays.get(binding.value())) : null;
                setter.accept(binding.key(), copy == null || copy == UNBUFFERED ? binding.value() : copy.get(), binding.type());
            }
        }
    }

    /**
     * Adds multiple sets of parameters for batch execution.
     * Each element in the collection represents one batch row. All rows must have the same shape:
     * {@code Collection}, {@code Object[]}, or a single value bound at position 1. Collection and
     * array rows replace the complete parameter set; single-value rows leave any parameters already
     * bound at positions 2 and above unchanged. The first row determines the shape: a {@code null}
     * first row makes this a single-value batch, so later rows are then each bound as one value at position 1.
     * On {@link CallableQuery}, replacing the complete parameter set also clears tracked OUT registrations.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<List<Object>> batchData = Arrays.asList(
     *     Arrays.asList("John", 25, "john@email.com"),
     *     Arrays.asList("Jane", 30, "jane@email.com"),
     *     Arrays.asList("Bob", 35, "bob@email.com")
     * );
     * query.addBatchParameters(batchData).batchInsert();
     * }</pre>
     *
     * @param batchParameters Collection where each element is one batch row. All rows must have the same shape:
     *                        {@code Collection}, {@code Object[]}, or a single value bound at position 1 (with
     *                        any pre-bound positions 2 and above retained).
     *                        An empty collection adds no batch rows and returns this query unchanged.
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed, or was prepared in a {@code JdbcUtil} transaction and is called on
     *         another thread or after that transaction has completed
     * @throws IllegalArgumentException if {@code batchParameters} is {@code null}, its {@code iterator()} returns {@code null},
     *         a collection/array batch contains a {@code null} row, or a built-in conversion to {@link Timestamp} would overflow
     *         (this query is closed before the exception is thrown)
     * @throws SQLException if clearing the bound parameters, binding a row's values, or adding a row to the batch fails
     *         (for example, because a row has more values than the SQL statement has parameter markers); this query
     *         is closed before the exception is rethrown
     * @throws ClassCastException if the first row is a collection or reference array and a later non-null row is not of the same kind;
     *         this query is closed before the exception is thrown
     */
    @Beta
    public This addBatchParameters(final Collection<?> batchParameters)
            throws IllegalStateException, IllegalArgumentException, SQLException, ClassCastException {
        assertNotClosed();

        checkArgNotNull(batchParameters, cs.batchParameters);

        final Iterator<?> iter = batchIteratorOrClose(batchParameters);

        if (iter == null) {
            return self();
        }

        return addBatchParameters(iter);
    }

    /**
     * Returns the iterator of the batch parameters passed to an {@code addBatchParameters(Collection, ...)} overload,
     * closing this query if the collection fails.
     *
     * @param <E> the element type
     * @param batchParameters the batch parameters, not {@code null}
     * @return the iterator of {@code batchParameters}, or {@code null} if it is empty
     * @throws IllegalArgumentException if {@code batchParameters.iterator()} returns {@code null} (this query is closed first)
     */
    final <E> Iterator<E> batchIteratorOrClose(final Collection<E> batchParameters) {
        try {
            if (batchParameters.isEmpty()) {
                return null;
            }

            final Iterator<E> iter = batchParameters.iterator();

            if (iter == null) {
                throw new IllegalArgumentException("'batchParameters.iterator()' can't be null");
            }

            return iter;
        } catch (final Throwable e) { // NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            // A custom Collection runs its own code in isEmpty()/iterator(), before the iterator overload's cleanup applies.
            closeSuppressingFailure(e);
            throw e;
        }
    }

    /**
     * Adds multiple sets of typed parameters for batch execution.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> names = Arrays.asList("Alice", "Bob", "Charlie");
     * query.addBatchParameters(names, String.class).batchUpdate();
     * // Each name becomes a single parameter in a batch
     * }</pre>
     *
     * @param <T> the type of elements in the batch parameters collection
     * @param batchParameters Collection of parameters; each element is bound at position 1 of one batch row.
     *                        Parameters already bound at positions 2 and above are retained. An empty collection
     *                        adds no batch rows and returns this query unchanged.
     * @param type the class type of the parameters
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed, or was prepared in a {@code JdbcUtil} transaction and is called on
     *         another thread or after that transaction has completed
     * @throws IllegalArgumentException if {@code batchParameters} or {@code type} is {@code null}, {@code batchParameters.iterator()}
     *         returns {@code null}, or a built-in conversion to {@link Timestamp} would overflow (this query is closed before the
     *         exception is thrown)
     * @throws RuntimeException if {@link Type#of(Class)} fails for {@code type}, for example because of a malformed custom type handler,
     *         also for an empty collection; whatever it throws is rethrown after closing this query, before any row is bound
     * @throws SQLException if binding an element at position 1 or adding a row to the batch fails; this query is closed before
     *         the exception is rethrown
     */
    @Beta
    public <T> This addBatchParameters(final Collection<? extends T> batchParameters, final Class<T> type)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(batchParameters, cs.batchParameters);
        checkArgNotNull(type, cs.type);

        // WHY: Resolve declared type eagerly before the empty check, matching addBatchParameters(Iterator, Class)
        // and setParametersFrom(int, Collection, Class).
        final Type<T> declaredType = typeOrClose(type);
        final Iterator<? extends T> iter = batchIteratorOrClose(batchParameters);

        if (iter == null) {
            return self();
        }

        return addBatchParameters(iter, declaredType);
    }

    /**
     * Adds multiple sets of parameters for batch execution using an iterator.
     * Each element is one batch row. All rows must have the same shape: {@code Collection},
     * {@code Object[]}, or a single value bound at position 1. Collection and array rows replace
     * the complete parameter set; single-value rows retain pre-bound positions 2 and above. The first
     * row determines the shape: a {@code null} first row makes this a single-value batch, so later rows
     * are then each bound as one value at position 1.
     * On {@link CallableQuery}, replacing the complete parameter set also clears tracked OUT registrations.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Iterator<Object[]> dataIterator = getLargeDataset();
     * query.addBatchParameters(dataIterator).batchUpdate();
     * }</pre>
     *
     * @param batchParameters Iterator over batch rows. All rows must have the same shape: {@code Collection},
     *                        {@code Object[]}, or a single value bound at position 1 (with any pre-bound positions
     *                        2 and above retained).
     *                        An empty iterator adds no batch rows and returns this query unchanged.
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed, or was prepared in a {@code JdbcUtil} transaction and is called on
     *         another thread or after that transaction has completed
     * @throws IllegalArgumentException if {@code batchParameters} is {@code null}, a collection/array batch contains a {@code null} row,
     *         or a built-in conversion to {@link Timestamp} would overflow (this query is closed before the exception is thrown)
     * @throws SQLException if clearing the bound parameters, binding a row's values, or adding a row to the batch fails
     *         (for example, because a row has more values than the SQL statement has parameter markers); this query
     *         is closed before the exception is rethrown
     * @throws ClassCastException if the first row is a collection or reference array and a later non-null row is not of the same kind;
     *         this query is closed before the exception is thrown
     */
    @Beta
    public This addBatchParameters(final Iterator<?> batchParameters) throws IllegalStateException, IllegalArgumentException, SQLException, ClassCastException {
        assertNotClosed();

        checkArgNotNull(batchParameters, cs.batchParameters);

        try {
            if (!batchParameters.hasNext()) {
                return self();
            }

            final Object first = batchParameters.next();

            if (first instanceof final Collection<?> row) {
                // Clear before every row (including the first) so no row can inherit positions bound
                // earlier via setXxx or by a previous, longer row. Use the query's clearParameters()
                // for both row shapes so CallableQuery also drops invalidated OUT registrations.
                clearParameters();
                setParameters(row);
                addBatch();

                while (batchParameters.hasNext()) {
                    final Collection<?> nextRow = (Collection<?>) batchParameters.next();
                    clearParameters();
                    setParameters(nextRow);

                    addBatch();
                }
            } else if (first instanceof final Object[] row) {
                clearParameters();
                setParameters(row);
                addBatch();

                while (batchParameters.hasNext()) {
                    final Object[] nextRow = (Object[]) batchParameters.next();
                    clearParameters();
                    setParameters(nextRow);

                    addBatch();
                }
            } else { // single-value rows bind only position 1; parameters pre-bound at other positions are intentionally retained (not cleared) across rows
                Class<?> lastClass = null;
                Type<Object> lastType = null;
                Object val = first;

                while (true) {
                    if (val == null) {
                        stmt.setObject(1, null);
                    } else {
                        final Class<?> cls = val.getClass();

                        if (cls != lastClass) {
                            lastType = JdbcUtil.runtimeParameterType(val);
                            lastClass = cls;
                        }

                        bindTypedParameter(1, lastType, val);
                    }

                    addBatch();

                    if (!batchParameters.hasNext()) {
                        break;
                    }

                    val = batchParameters.next();
                }
            }

        } catch (final Throwable e) { // NOSONAR - the iterator or a custom Type may throw an undeclared checked exception
            closeSuppressingFailure(e);
            throw e;
        }

        return self();
    }

    /**
     * Adds multiple sets of typed parameters for batch execution using an iterator.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Iterator<LocalDate> dates = getDateRange();
     * query.addBatchParameters(dates, LocalDate.class).batchUpdate();
     * }</pre>
     *
     * @param <T> the type of elements produced by the {@code batchParameters} iterator
     * @param batchParameters Iterator over parameters; each element is bound at position 1 of one batch row.
     *                        Parameters already bound at positions 2 and above are retained. An empty iterator adds
     *                        no batch rows and returns this query unchanged.
     * @param type the class type of the parameters
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed, or was prepared in a {@code JdbcUtil} transaction and is called on
     *         another thread or after that transaction has completed
     * @throws IllegalArgumentException if {@code batchParameters} or {@code type} is {@code null}, or a built-in conversion to
     *         {@link Timestamp} would overflow (this query is closed before the exception is thrown)
     * @throws RuntimeException if {@link Type#of(Class)} fails for {@code type}, for example because of a malformed custom type handler,
     *         also for an empty iterator; whatever it throws is rethrown after closing this query, before any row is bound
     * @throws SQLException if binding an element at position 1 or adding a row to the batch fails; this query is closed before
     *         the exception is rethrown
     */
    @Beta
    public <T> This addBatchParameters(final Iterator<? extends T> batchParameters, final Class<T> type)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(batchParameters, cs.batchParameters);
        checkArgNotNull(type, cs.type);

        return addBatchParameters(batchParameters, typeOrClose(type));
    }

    private <T> This addBatchParameters(final Iterator<? extends T> batchParameters, final Type<T> setter) throws SQLException {
        try {
            while (batchParameters.hasNext()) {
                bindTypedParameter(1, setter, batchParameters.next());
                addBatch();
            }
        } catch (final Throwable e) { // NOSONAR - the iterator or a custom Type may throw an undeclared checked exception
            closeSuppressingFailure(e);
            throw e;
        }

        return self();
    }

    /**
     * Adds multiple sets of parameters for batch execution using a custom parameter setter.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getUsers();
     * query.addBatchParameters(users, (q, user) -> {
     *     q.setString(1, user.getName())
     *      .setInt(2, user.getAge())
     *      .setString(3, user.getEmail());
     * }).batchInsert();
     * }</pre>
     *
     * @param <T> the type of elements in the batch parameters collection
     * @param batchParameters Collection of parameter objects
     * @param parametersSetter Function to set parameters for each object. Parameters are not cleared between rows;
     *                         the setter must assign every position whose value can vary from the preceding row.
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed, or was prepared in a {@code JdbcUtil} transaction and is called on
     *         another thread or after that transaction has completed
     * @throws IllegalArgumentException if {@code batchParameters} or {@code parametersSetter} is null, or {@code batchParameters.iterator()}
     *         returns {@code null} (this query is closed before the exception is thrown)
     * @throws SQLException if {@code parametersSetter} throws {@code SQLException} or adding a row to the batch fails; this query
     *         is closed before the exception is rethrown
     */
    @Beta
    public <T> This addBatchParameters(final Collection<? extends T> batchParameters, final Jdbc.BiParametersSetter<? super This, ? super T> parametersSetter)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(batchParameters, cs.batchParameters);
        checkArgNotNull(parametersSetter, cs.parametersSetter);

        final Iterator<? extends T> iter = batchIteratorOrClose(batchParameters);

        if (iter == null) {
            return self();
        }

        return addBatchParameters(iter, parametersSetter);
    }

    /**
     * Adds multiple sets of parameters for batch execution using a custom parameter setter and iterator.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Iterator<Product> products = getProductIterator();
     * query.addBatchParameters(products, (q, product) -> {
     *     q.setString(1, product.getName())
     *      .setBigDecimal(2, product.getPrice())
     *      .setInt(3, product.getStock());
     * }).batchUpdate();
     * }</pre>
     *
     * @param <T> the type of elements produced by the {@code batchParameters} iterator
     * @param batchParameters Iterator over parameter objects
     * @param parametersSetter Function to set parameters for each object. Parameters are not cleared between rows;
     *                         the setter must assign every position whose value can vary from the preceding row.
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed, or was prepared in a {@code JdbcUtil} transaction and is called on
     *         another thread or after that transaction has completed
     * @throws IllegalArgumentException if {@code batchParameters} or {@code parametersSetter} is null (this query is closed before the
     *         exception is thrown)
     * @throws SQLException if {@code parametersSetter} throws {@code SQLException} or adding a row to the batch fails; this query
     *         is closed before the exception is rethrown
     */
    @Beta
    public <T> This addBatchParameters(final Iterator<? extends T> batchParameters, final Jdbc.BiParametersSetter<? super This, ? super T> parametersSetter)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(batchParameters, cs.batchParameters);
        checkArgNotNull(parametersSetter, cs.parametersSetter);

        final This it = self();
        try {
            while (batchParameters.hasNext()) {
                parametersSetter.accept(it, batchParameters.next());
                addBatch();
            }

        } catch (final Throwable e) { // NOSONAR - the iterator or setter may throw an undeclared checked exception
            closeSuppressingFailure(e);
            throw e;
        }

        return it;
    }

    /**
     * Adds multiple sets of parameters for batch execution using a TriConsumer parameter setter.
     * This provides access to both the query instance and the underlying statement.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<ComplexObject> objects = getComplexObjects();
     * query.addBatchParameters(objects, (q, stmt, obj) -> {
     *     q.setString(1, obj.getName());
     *     // Direct statement access for special cases
     *     stmt.setObject(2, obj.getCustomType(), Types.OTHER);
     *     q.setTimestamp(3, obj.getTimestamp());
     * }).batchInsert();
     * }</pre>
     *
     * @param <T> the type of elements in the batch parameters collection
     * @param batchParameters Collection of parameter objects
     * @param parametersSetter Function to set parameters with access to query and statement. Parameters are not
     *                         cleared between rows; the setter must assign every position whose value can vary from
     *                         the preceding row.
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed, or was prepared in a {@code JdbcUtil} transaction and is called on
     *         another thread or after that transaction has completed
     * @throws IllegalArgumentException if {@code batchParameters} or {@code parametersSetter} is null, or {@code batchParameters.iterator()}
     *         returns {@code null} (this query is closed before the exception is thrown)
     * @throws SQLException if {@code parametersSetter} throws {@code SQLException} or adding a row to the batch fails; this query
     *         is closed before the exception is rethrown
     */
    @Beta
    public <T> This addBatchParameters(final Collection<? extends T> batchParameters,
            final Throwables.TriConsumer<? super This, ? super Stmt, ? super T, ? extends SQLException> parametersSetter)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(batchParameters, cs.batchParameters);
        checkArgNotNull(parametersSetter, cs.parametersSetter);

        final Iterator<? extends T> iter = batchIteratorOrClose(batchParameters);

        if (iter == null) {
            return self();
        }

        return addBatchParameters(iter, parametersSetter);
    }

    /**
     * Adds multiple sets of parameters for batch execution using a TriConsumer parameter setter and iterator.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Iterator<DataRecord> records = getBigDataIterator();
     * List<java.sql.Array> arrays = new ArrayList<>();
     * try {
     *     query.addBatchParameters(records, (q, stmt, record) -> {
     *         // Keep every driver-created Array alive until the batch has executed.
     *         java.sql.Array tags = createSqlArray(record.getTags());
     *         arrays.add(tags);
     *         q.setString(1, record.getId());
     *         stmt.setArray(2, tags);
     *         q.setTimestamp(3, record.getCreatedAt());
     *     }).batchUpdate();
     * } finally {
     *     for (java.sql.Array array : arrays) {
     *         array.free();
     *     }
     * }
     * }</pre>
     *
     * @param <T> the type of elements produced by the {@code batchParameters} iterator
     * @param batchParameters Iterator over parameter objects
     * @param parametersSetter Function to set parameters with access to query and statement. Parameters are not
     *                         cleared between rows; the setter must assign every position whose value can vary from
     *                         the preceding row.
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed, or was prepared in a {@code JdbcUtil} transaction and is called on
     *         another thread or after that transaction has completed
     * @throws IllegalArgumentException if {@code batchParameters} or {@code parametersSetter} is null (this query is closed before the
     *         exception is thrown)
     * @throws SQLException if {@code parametersSetter} throws {@code SQLException} or adding a row to the batch fails; this query
     *         is closed before the exception is rethrown
     */
    @Beta
    public <T> This addBatchParameters(final Iterator<? extends T> batchParameters,
            final Throwables.TriConsumer<? super This, ? super Stmt, ? super T, ? extends SQLException> parametersSetter)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(batchParameters, cs.batchParameters);
        checkArgNotNull(parametersSetter, cs.parametersSetter);

        final This it = self();
        try {
            while (batchParameters.hasNext()) {
                parametersSetter.accept(it, stmt, batchParameters.next());
                addBatch();
            }

        } catch (final Throwable e) { // NOSONAR - the iterator or setter may throw an undeclared checked exception
            closeSuppressingFailure(e);
            throw e;
        }

        return it;
    }

    /**
     * Adds the current set of parameters to this statement's batch of commands.
     * Call this after setting all parameters for one row/record.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setString(1, "John").setInt(2, 25).addBatch();
     * query.setString(1, "Jane").setInt(2, 30).addBatch();
     * query.setString(1, "Bob").setInt(2, 35).addBatch();
     * int[] results = query.batchUpdate();
     * }</pre>
     *
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed, or was prepared in a {@code JdbcUtil} transaction and is called on
     *         another thread or after that transaction has completed
     * @throws SQLException if the driver fails to add the current set of parameters to the batch; this query is closed before
     *         the exception is rethrown
     * @see java.sql.PreparedStatement#addBatch()
     */
    public This addBatch() throws IllegalStateException, SQLException {
        assertNotClosed();

        try {
            addBatchAction.accept(self(), stmt);
        } catch (final Throwable e) { // NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            closeSuppressingFailure(e);
            throw e;
        }

        return self();
    }

    /**
     * Clears the current parameter values of the underlying statement immediately.
     *
     * <p>This is useful when discarding partially bound parameters before rebinding a different
     * subset of parameters (for example, before constructing a new batch row or rebinding a reused query).</p>
     *
     * <p><b>Note:</b> On {@link CallableQuery}, this method also clears the query's tracked OUT-parameter
     * registrations because JDBC {@link java.sql.CallableStatement#clearParameters()} clears or invalidates
     * OUT-parameter registrations on many drivers; re-register any required OUT parameters before executing
     * the procedure again.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setString(1, "draft")
     *      .setInt(2, 42);
     * if (useAlternativeBindings) {
     *     query.clearParameters()
     *          .setString(1, "final")
     *          .setNull(2, Types.INTEGER);
     * }
     * query.addBatch();
     * }</pre>
     *
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws SQLException if the driver fails to clear the statement's parameters; this query is closed before
     *         the exception is rethrown
     * @see java.sql.PreparedStatement#clearParameters()
     */
    @Beta
    public This clearParameters() throws IllegalStateException, SQLException {
        assertNotClosed();

        try {
            stmt.clearParameters();
        } catch (final Throwable e) { // NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            closeSuppressingFailure(e);
            throw e;
        }

        return self();
    }

    /**
     * Empties the underlying statement's current list of batch commands.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setString(1, "draft").addBatch();
     * if (shouldAbortBatch) {
     *     query.clearBatch();
     * }
     * }</pre>
     *
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws SQLException if the driver fails to clear the statement's batch; this query is closed before
     *         the exception is rethrown
     * @see java.sql.Statement#clearBatch()
     */
    @Beta
    public This clearBatch() throws IllegalStateException, SQLException {
        assertNotClosed();

        try {
            stmt.clearBatch();
        } catch (final Throwable e) { // NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            closeSuppressingFailure(e);
            throw e;
        }

        return self();
    }

    /**
     * Replaces the action performed by {@link #addBatch()} on this query.
     *
     * <p>The action is reset to the default ({@link PreparedStatement#addBatch()}) when this query is closed.</p>
     *
     * @param addBatchAction the custom add-batch action; must not be {@code null}
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code addBatchAction} is {@code null}; this query is closed before the exception is thrown
     */
    This configAddBatchAction(final Throwables.BiConsumer<? super This, ? super Stmt, SQLException> addBatchAction)
            throws IllegalStateException, IllegalArgumentException {
        assertNotClosed();
        checkArgNotNull(addBatchAction, cs.addBatchAction);

        this.addBatchAction = addBatchAction;

        return self();
    }

    /**
     * The statement's original fetch direction, captured before this query first changes it (explicitly via
     * {@link #setFetchDirection(FetchDirection)} or through the implicit {@code FETCH_FORWARD} applied by
     * {@link #executeQuery()}) and restored by {@link #closeStatement()}. {@code -1} means "not captured yet".
     */
    int defaultFetchDirection = -1;
    /**
     * The statement's original fetch size, captured before {@link #setFetchSize(int)} first changes it and
     * restored by {@link #closeStatement()}; only valid when {@link #isFetchSizeCaptured} is {@code true}.
     */
    int defaultFetchSize = -1;
    /** Whether the original fetch size was captured. MySQL streaming can use a negative size, so a sentinel would be ambiguous. */
    boolean isFetchSizeCaptured = false;
    /**
     * The statement's original query timeout in seconds, captured before {@link #setQueryTimeout(int)} first
     * changes it and restored by {@link #closeStatement()}. {@code -1} means "not captured yet".
     */
    int defaultQueryTimeout = -1;
    /**
     * The statement's original maximum field size, captured before {@link #setMaxFieldSize(int)} first
     * changes it and restored by {@link #closeStatement()}. {@code -1} means "not captured yet".
     */
    int defaultMaxFieldSize = -1;
    /**
     * The statement's original maximum row count, captured when {@link #setMaxRows(int)} is the first
     * row-limit setter used and restored by {@link #closeStatement()}. {@code -1} means "not captured here".
     */
    int defaultMaxRows = -1;
    /**
     * The statement's original large maximum row count, captured when {@link #setLargeMaxRows(long)} is the first
     * row-limit setter used (and the driver accepted the call) and restored by {@link #closeStatement()}.
     * {@code -1} means "not captured here".
     */
    long defaultLargeMaxRows = -1L;
    private boolean rowLimitReduced;

    private boolean isReducedRowLimit(final long max) {
        final long original = defaultMaxRows >= 0 ? defaultMaxRows : defaultLargeMaxRows;
        return max > 0 && (original == 0 || max < original);
    }

    /**
     * Sets the direction for fetching rows from database tables.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Stream<Map<String, Object>> rows = query
     *         .setFetchDirection(FetchDirection.FORWARD)
     *         .setFetchSize(1000)
     *         .stream()) {
     *     rows.forEach(this::processRow);
     * }
     * }</pre>
     *
     * @param direction one of {@link FetchDirection#FORWARD}, {@link FetchDirection#REVERSE},
     *                  or {@link FetchDirection#UNKNOWN}
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code direction} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if reading the statement's current fetch direction (captured on the first call so it can be restored on
     *         close) or setting the new {@code direction} fails; this query is closed before the exception is rethrown
     * @see FetchDirection
     * @see java.sql.Statement#setFetchDirection(int)
     */
    public This setFetchDirection(final FetchDirection direction) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(direction, cs.direction);

        try {
            applyFetchDirection(direction.intValue());
        } catch (final Throwable e) { // NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            closeSuppressingFailure(e);
            throw e;
        }

        isFetchDirectionSet = true;

        return self();
    }

    private void applyFetchDirection(final int direction) throws SQLException {
        // Record the original direction only after a successful change. A pooled statement must be
        // restored on close, but a driver that rejected the hint must not receive a second setter call.
        if (defaultFetchDirection < 0) {
            final int originalFetchDirection = stmt.getFetchDirection();
            stmt.setFetchDirection(direction);
            defaultFetchDirection = originalFetchDirection;
        } else {
            stmt.setFetchDirection(direction);
        }
    }

    /**
     * Sets the fetch direction to FORWARD.
     * This is a convenience method equivalent to {@code setFetchDirection(FetchDirection.FORWARD)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setFetchDirectionToForward()
     *      .setFetchSize(500)
     *      .list();
     * }</pre>
     *
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws SQLException if reading the statement's current fetch direction (captured on the first call so it can be restored on close)
     *         or setting the new direction fails; this query is closed before the exception is rethrown
     * @see #setFetchDirection(FetchDirection)
     */
    public This setFetchDirectionToForward() throws IllegalStateException, SQLException {
        return setFetchDirection(FetchDirection.FORWARD);
    }

    /**
     * Configures a query for large results on behalf of {@link JdbcUtil} and the DAO implementations.
     * Requests forward fetching unless a direction was set and raises a smaller nonnegative fetch size
     * toward {@link JdbcUtil#DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET}, subject to the statement's row limit.
     * A larger size or a negative streaming size (such as MySQL's {@code Integer.MIN_VALUE}) is preserved.
     * A driver can decline a hint with {@link SQLFeatureNotSupportedException}, SQLState class
     * {@code 0A}, {@code HYC00} or {@code S1C00}. Changed settings are restored on close.
     *
     * @return this query for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws SQLException if a supported operation fails. The query is closed before the exception is rethrown
     */
    @Internal
    public final This configureForLargeResult() throws IllegalStateException, SQLException {
        return configureFetchHint(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET, true);
    }

    final This configureForStream() throws SQLException {
        return configureFetchHint(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_STREAM, true);
    }

    /** A library-selected fetch size for a single row, a uniqueness check, or a page. */
    final This setFetchSizeHint(final int size) throws SQLException {
        return configureFetchHint(size, false);
    }

    /** Called during preparation, with the caller responsible for closing the query on failure. */
    final void configureDefaultFetchDirection() throws SQLException {
        setForwardFetchDirectionIfUnset();
    }

    private This configureFetchHint(final int preferredSize, final boolean largeResult) throws SQLException {
        assertNotClosed();

        try {
            if (largeResult) {
                configureDefaultFetchDirection();
            }

            final OptionalInt previous = applyAutomaticFetchSize(stmt, preferredSize, largeResult, true);
            if (previous.isPresent()) {
                captureFetchSize(previous.getAsInt());
            }
        } catch (final Throwable e) { // NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            closeSuppressingFailure(e);
            throw e;
        }

        return self();
    }

    /**
     * Applies a library-selected fetch size to a query or transfer statement. Large-result hints leave
     * larger sizes intact. Negative streaming sizes are retained unless a copy has to issue inserts
     * on this same connection, which is incompatible with an active Connector/J streaming cursor.
     *
     * @return the previous size after a successful change, or {@link OptionalInt#empty()} if no change was made
     */
    static OptionalInt applyAutomaticFetchSize(final PreparedStatement stmt, final int preferredSize, final boolean largeResult,
            final boolean preserveStreaming) throws SQLException {
        int current = 0;
        try {
            current = stmt.getFetchSize();
            if ((!preserveStreaming || current >= 0) && (!largeResult || current < preferredSize)) {
                // Some pools supply a positive row limit. H2 rejects even an automatic hint above it.
                final int size = cappedFetchSize(stmt, preferredSize);
                if (current != size && (!largeResult || current < size)) {
                    stmt.setFetchSize(size);
                    return OptionalInt.of(current);
                }
            }
        } catch (final SQLException | UnsupportedOperationException | AbstractMethodError e) {
            // Disabling a known streaming cursor is required before copying on the same connection.
            // Ordinary automatic tuning is optional. Explicit setters still report unsupported operations.
            if (current < 0 || !JdbcFailures.isFeatureNotSupported(e)) {
                throw e;
            }
        }
        return OptionalInt.empty();
    }

    private static int cappedFetchSize(final PreparedStatement stmt, final int requested) throws SQLException {
        if (requested > 1) {
            try {
                final int maxRows = stmt.getMaxRows();
                if (maxRows > 0) {
                    return Math.min(requested, maxRows);
                }
            } catch (final SQLException | UnsupportedOperationException | AbstractMethodError e) {
                // The size hint may still be supported when the driver cannot report a row limit.
                if (!JdbcFailures.isFeatureNotSupported(e)) {
                    throw e;
                }
            }
        }
        return requested;
    }

    private void captureFetchSize(final int originalFetchSize) {
        // Record the first successful change only. A failed setter must not trigger a reset on close.
        if (!isFetchSizeCaptured) {
            defaultFetchSize = originalFetchSize;
            isFetchSizeCaptured = true;
        }
    }

    /**
     * Sets the number of rows that should be fetched from the database when more rows are needed.
     * This is a hint to the JDBC driver and may be ignored.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // For large result sets
     * try (Stream<Map<String, Object>> rows = query.setFetchSize(1000).stream()) {
     *     rows.forEach(this::processRow); // 1000 is a driver fetch-size hint
     * }
     * }</pre>
     *
     * @param fetchSize the number of rows to fetch. Use 0 to let the JDBC driver choose. Most drivers reject a
     *        negative value with a {@code SQLException}; MySQL/MariaDB accept {@code Integer.MIN_VALUE} to enable
     *        row-by-row streaming.
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws SQLException if reading the statement's current fetch size (captured on the first call so it can be restored on close) or
     *         setting the new value fails, including when the driver rejects a negative {@code fetchSize}; this query is closed
     *         before the exception is rethrown
     * @see java.sql.Statement#setFetchSize(int)
     */
    public This setFetchSize(final int fetchSize) throws IllegalStateException, SQLException {
        assertNotClosed();

        try {
            final int original = isFetchSizeCaptured ? defaultFetchSize : stmt.getFetchSize();
            stmt.setFetchSize(fetchSize);
            captureFetchSize(original);
        } catch (final Throwable e) { // NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            closeSuppressingFailure(e);
            throw e;
        }

        return self();
    }

    /**
     * Sets the maximum number of bytes that can be returned for character and binary column values.
     * This limit applies only to BINARY, VARBINARY, LONGVARBINARY, CHAR, VARCHAR, NCHAR, NVARCHAR,
     * LONGNVARCHAR and LONGVARCHAR columns.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setMaxFieldSize(1024 * 1024)  // 1MB limit
     *      .list();
     * }</pre>
     *
     * @param max the new column size limit in bytes; zero means there is no limit. A negative value is rejected by the JDBC driver with a {@code SQLException}.
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws SQLException if reading the statement's current maximum field size (captured on the first call so it can be restored on close)
     *         or setting the new value fails, including when the driver rejects a negative {@code max}; this query is closed before the
     *         exception is rethrown
     * @see java.sql.Statement#setMaxFieldSize(int)
     */
    public This setMaxFieldSize(final int max) throws IllegalStateException, SQLException {
        assertNotClosed();

        try {
            if (defaultMaxFieldSize < 0) {
                final int originalMaxFieldSize = stmt.getMaxFieldSize();
                stmt.setMaxFieldSize(max);
                defaultMaxFieldSize = originalMaxFieldSize;
            } else {
                stmt.setMaxFieldSize(max);
            }
        } catch (final Throwable e) { // NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            closeSuppressingFailure(e);
            throw e;
        }

        return self();
    }

    /**
     * Sets the maximum number of rows that this query can return.
     * If the limit is exceeded, the excess rows are silently dropped.
     * The original limit is captured on the first call to this method or
     * {@link #setLargeMaxRows(long)} and restored when the query closes.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setMaxRows(100)  // Return at most 100 rows
     *      .list();
     * }</pre>
     *
     * @param max the new max rows limit; zero means there is no limit. A negative value is rejected by the JDBC driver with a {@code SQLException}.
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws SQLException if reading the statement's current maximum row count (captured on the first row-limit call so it can be restored on
     *         close) or setting the new value fails, including when the driver rejects a negative {@code max}; this query is closed before the
     *         exception is rethrown
     * @see java.sql.Statement#setMaxRows(int)
     */
    public This setMaxRows(final int max) throws IllegalStateException, SQLException {
        assertNotClosed();

        try {
            if (defaultMaxRows < 0 && defaultLargeMaxRows < 0) {
                final int originalMaxRows = stmt.getMaxRows();
                stmt.setMaxRows(max);
                defaultMaxRows = originalMaxRows;
            } else {
                stmt.setMaxRows(max);
            }
            rowLimitReduced = isReducedRowLimit(max);
        } catch (final Throwable e) { // NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            closeSuppressingFailure(e);
            throw e;
        }

        return self();
    }

    /**
     * Sets the maximum number of rows that this query can return (for large row counts).
     * If the limit is exceeded, the excess rows are silently dropped.
     * The original limit is captured on the first call to this method or
     * {@link #setMaxRows(int)} and restored when the query closes.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Stream<Map<String, Object>> rows = query
     *         .setLargeMaxRows(1_000_000L)
     *         .stream()) {
     *     rows.forEach(this::processRow); // Return at most 1 million rows
     * }
     * }</pre>
     *
     * @param max the new max rows limit; zero means there is no limit. A negative value is rejected by the JDBC driver with a {@code SQLException}.
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws SQLException if reading the statement's current large maximum row count (captured on the first row-limit call so it can be restored
     *         on close) or setting the new value fails, including when the driver rejects a negative {@code max}; this query is closed before
     *         the exception is rethrown
     * @throws UnsupportedOperationException if the JDBC driver does not implement
     *         {@link java.sql.Statement#setLargeMaxRows(long)} (the JDBC 4.2 default implementation throws it); this query is closed
     *         before the exception is rethrown, so use {@link #setMaxRows(int)} instead with such a driver
     * @see java.sql.Statement#setLargeMaxRows(long)
     */
    public This setLargeMaxRows(final long max) throws IllegalStateException, SQLException, UnsupportedOperationException {
        assertNotClosed();

        try {
            if (defaultMaxRows < 0 && defaultLargeMaxRows < 0) {
                final long originalLargeMaxRows = stmt.getLargeMaxRows();

                stmt.setLargeMaxRows(max);

                // Record the original only once the driver has accepted the call: a driver without
                // setLargeMaxRows support throws UnsupportedOperationException, and closeStatement()
                // must then not replay setLargeMaxRows (the UOE would only be logged as a failed reset).
                defaultLargeMaxRows = originalLargeMaxRows;
            } else {
                stmt.setLargeMaxRows(max);
            }
            rowLimitReduced = isReducedRowLimit(max);
        } catch (final Throwable e) { // NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            closeSuppressingFailure(e);
            throw e;
        }

        return self();
    }

    /**
     * Sets the number of seconds the driver will wait for a Statement to execute.
     * If the limit is exceeded, a SQLException is thrown.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setQueryTimeout(30)  // 30 seconds timeout
     *      .list();
     * }</pre>
     *
     * @param seconds the new query timeout limit in seconds; zero means there is no limit. A negative value is rejected by the JDBC driver with a {@code SQLException}.
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws SQLException if reading the statement's current query timeout (captured on the first call so it can be restored on close) or
     *         setting the new value fails, including when the driver rejects a negative {@code seconds}; this query is closed before
     *         the exception is rethrown
     * @see java.sql.Statement#setQueryTimeout(int)
     */
    public This setQueryTimeout(final int seconds) throws IllegalStateException, SQLException {
        assertNotClosed();

        try {
            if (defaultQueryTimeout < 0) {
                final int originalQueryTimeout = stmt.getQueryTimeout();
                stmt.setQueryTimeout(seconds);
                defaultQueryTimeout = originalQueryTimeout;
            } else {
                stmt.setQueryTimeout(seconds);
            }
        } catch (final Throwable e) { // NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            closeSuppressingFailure(e);
            throw e;
        }

        return self();
    }

    /**
     * Configures this statement using a custom configuration function.
     * This allows for advanced statement configuration not covered by other methods.
     *
     * <p>When this query is closed, it restores only the statement properties it changed through its own setters
     * (such as {@link #setFetchSize(int)} and {@link #setQueryTimeout(int)}). A property changed only through
     * {@code stmtSetter} keeps its new value, which a driver or pool that caches statements may carry over to
     * later users of the same statement.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * final Throwables.Consumer<PreparedStatement, SQLException> commonConfig = stmt -> {
     *     stmt.setFetchSize(100);
     *     stmt.setQueryTimeout(60);
     *     stmt.setPoolable(false);
     * };
     *
     * query.configureStatement(commonConfig)
     *      .setParameters(params)
     *      .list();
     * }</pre>
     *
     * @param stmtSetter the function to configure the statement
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code stmtSetter} is null; this query is closed before the exception is thrown
     * @throws SQLException if {@code stmtSetter} throws {@code SQLException}; this query is closed before the exception is rethrown
     */
    @Beta
    public This configureStatement(final Throwables.Consumer<? super Stmt, ? extends SQLException> stmtSetter)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(stmtSetter, cs.stmtSetter);

        try {
            stmtSetter.accept(stmt);
        } catch (final Throwable e) { // NOSONAR - as in setParameters(ParametersSetter)
            closeSuppressingFailure(e);
            throw e;
        }

        return self();
    }

    /**
     * Configures this statement using a BiConsumer that has access to both the query and statement.
     *
     * <p>Statement properties changed through this query's setters (as {@code q.setFetchSize(100)} below) are restored
     * when this query is closed; a property changed only directly on the statement argument keeps its new value.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.configureStatement((q, stmt) -> {
     *     q.setFetchSize(100).setQueryTimeout(60);
     *     // Additional direct statement configuration
     *     stmt.setPoolable(false);
     * })
     * .setParameters(params)
     * .list();
     * }</pre>
     *
     * @param stmtSetter the function to configure the statement
     * @return this AbstractQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code stmtSetter} is null; this query is closed before the exception is thrown
     * @throws SQLException if {@code stmtSetter} throws {@code SQLException}; this query is closed before the exception is rethrown
     */
    @Beta
    public This configureStatement(final Throwables.BiConsumer<? super This, ? super Stmt, ? extends SQLException> stmtSetter)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(stmtSetter, cs.stmtSetter);

        try {
            stmtSetter.accept(self(), stmt);
        } catch (final Throwable e) { // NOSONAR - as in setParameters(ParametersSetter)
            closeSuppressingFailure(e);
            throw e;
        }

        return self();
    }

    /** Runs {@code action}, then closes this query if automatic closing is enabled. A failure of {@code action} stays primary. */
    final <R> R executeAndClose(final Throwables.Callable<R, SQLException> action) throws SQLException {
        Throwable primaryFailure = null;
        try {
            return action.call();
        } catch (final Throwable failure) { // NOSONAR - preserve undeclared checked failures from the driver and callbacks
            primaryFailure = failure;
            throw failure;
        } finally {
            closeAfterExecutionIfAllowed(primaryFailure);
        }
    }

    final void executeAndClose(final Throwables.Runnable<SQLException> action) throws SQLException {
        executeAndClose(() -> {
            action.run();
            return null;
        });
    }

    private <R> R readResultSet(final Jdbc.ResultExtractor<? extends R> reader) throws SQLException {
        return executeAndClose(() -> JdbcFailures.useAndClose(executeQuery(), reader));
    }

    /**
     * Executes this query and returns the first column of the first row as a boolean value.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code OptionalBoolean.empty()} is returned <i>only</i> when
     * the query produces no rows. If a row exists but the column is SQL {@code NULL}, the returned
     * {@code OptionalBoolean} is <i>present</i> and holds the JDBC primitive default {@code false}
     * (matching {@link ResultSet#getBoolean(int)} which maps SQL {@code NULL} to {@code false}). Use
     * {@link #queryForSingleValue(Class)} with {@code Boolean.class} if you need to distinguish SQL
     * {@code NULL} from a real {@code false}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalBoolean isActive = query
     *     .setString(1, userId)
     *     .queryForBoolean();   // SELECT is_active FROM users WHERE id = ?
     * }</pre>
     *
     * @return a <i>present</i> {@code OptionalBoolean} holding the column value (or {@code false} for
     *         SQL {@code NULL}) when at least one row is returned; {@code OptionalBoolean.empty()}
     *         when the query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first column of the first row fails; also if closing a consumed result set
     *         fails
     */
    public OptionalBoolean queryForBoolean() throws IllegalStateException, SQLException {
        assertNotClosed();

        return readResultSet(rs -> rs.next() ? OptionalBoolean.of(rs.getBoolean(1)) : OptionalBoolean.empty());
    }

    /**
     * Cached {@code char} type handler used by {@link #queryForChar()} to read the first column of the
     * first row.
     */
    private static final Type<Character> CHAR_TYPE = Type.of(char.class);

    /**
     * Executes this query and returns the first column of the first row as a char value.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.
     * The column is read with {@link ResultSet#getString(int)} and the first character of that string is
     * returned, so a numeric column is not treated as a character code (for example, {@code 65} yields
     * {@code '6'}, not {@code 'A'}).</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code OptionalChar.empty()} is returned <i>only</i> when the
     * query produces no rows. If a row exists but the column is SQL {@code NULL} or an empty string, the returned
     * {@code OptionalChar} is <i>present</i> and holds the JDBC primitive default {@code (char) 0} — the
     * NUL character, equivalent to the default {@code char} value. Use {@link #queryForSingleValue(Class)}
     * with {@code Character.class} if you need to distinguish SQL {@code NULL} or empty string from a real {@code (char) 0}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalChar grade = query
     *     .setString(1, studentId)
     *     .queryForChar();   // SELECT grade FROM students WHERE id = ?
     * }</pre>
     *
     * @return a <i>present</i> {@code OptionalChar} holding the column value (or the default {@code char}
     *         for SQL {@code NULL} or empty string) when at least one row is returned; {@code OptionalChar.empty()} when
     *         the query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first column of the first row fails; also if closing a consumed result set
     *         fails
     */
    public OptionalChar queryForChar() throws IllegalStateException, SQLException {
        assertNotClosed();

        return readResultSet(rs -> rs.next() ? OptionalChar.of(CHAR_TYPE.get(rs, 1)) : OptionalChar.empty());
    }

    /**
     * Executes this query and returns the first column of the first row as a byte value.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code OptionalByte.empty()} is returned <i>only</i> when the
     * query produces no rows. If a row exists but the column is SQL {@code NULL}, the returned
     * {@code OptionalByte} is <i>present</i> and holds the JDBC primitive default {@code (byte) 0}
     * (matching {@link ResultSet#getByte(int)} which maps SQL {@code NULL} to {@code 0}). Use
     * {@link #queryForSingleValue(Class)} with {@code Byte.class} if you need to distinguish SQL
     * {@code NULL} from a real {@code 0}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalByte status = query
     *     .setInt(1, recordId)
     *     .queryForByte();   // SELECT status_code FROM records WHERE id = ?
     * }</pre>
     *
     * @return a <i>present</i> {@code OptionalByte} holding the column value (or {@code 0} for SQL
     *         {@code NULL}) when at least one row is returned; {@code OptionalByte.empty()} when the
     *         query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first column of the first row fails; also if closing a consumed result set
     *         fails
     */
    public OptionalByte queryForByte() throws IllegalStateException, SQLException {
        assertNotClosed();

        return readResultSet(rs -> rs.next() ? OptionalByte.of(rs.getByte(1)) : OptionalByte.empty());
    }

    /**
     * Executes this query and returns the first column of the first row as a short value.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code OptionalShort.empty()} is returned <i>only</i> when the
     * query produces no rows. If a row exists but the column is SQL {@code NULL}, the returned
     * {@code OptionalShort} is <i>present</i> and holds the JDBC primitive default {@code (short) 0}
     * (matching {@link ResultSet#getShort(int)} which maps SQL {@code NULL} to {@code 0}). Use
     * {@link #queryForSingleValue(Class)} with {@code Short.class} if you need to distinguish SQL
     * {@code NULL} from a real {@code 0}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalShort year = query
     *     .setString(1, movieId)
     *     .queryForShort();   // SELECT release_year FROM movies WHERE id = ?
     * }</pre>
     *
     * @return a <i>present</i> {@code OptionalShort} holding the column value (or {@code 0} for SQL
     *         {@code NULL}) when at least one row is returned; {@code OptionalShort.empty()} when the
     *         query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first column of the first row fails; also if closing a consumed result set
     *         fails
     */
    public OptionalShort queryForShort() throws IllegalStateException, SQLException {
        assertNotClosed();

        return readResultSet(rs -> rs.next() ? OptionalShort.of(rs.getShort(1)) : OptionalShort.empty());
    }

    /**
     * Executes this query and returns the first column of the first row as an int value.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.
     * Commonly used for COUNT queries.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code OptionalInt.empty()} is returned <i>only</i> when the
     * query produces no rows. If a row exists but the column is SQL {@code NULL}, the returned
     * {@code OptionalInt} is <i>present</i> and holds the JDBC primitive default {@code 0} (matching
     * {@link ResultSet#getInt(int)} which maps SQL {@code NULL} to {@code 0}). Use
     * {@link #queryForSingleValue(Class)} with {@code Integer.class} if you need to distinguish SQL
     * {@code NULL} from a real {@code 0}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalInt count = query
     *     .setString(1, "Active")
     *     .queryForInt();   // SELECT COUNT(*) FROM users WHERE status = ?
     *
     * int totalUsers = count.orElse(0);
     * }</pre>
     *
     * @return a <i>present</i> {@code OptionalInt} holding the column value (or {@code 0} for SQL
     *         {@code NULL}) when at least one row is returned; {@code OptionalInt.empty()} when the
     *         query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first column of the first row fails; also if closing a consumed result set
     *         fails
     */
    public OptionalInt queryForInt() throws IllegalStateException, SQLException {
        assertNotClosed();

        return readResultSet(rs -> rs.next() ? OptionalInt.of(rs.getInt(1)) : OptionalInt.empty());
    }

    /**
     * Executes this query and returns the first column of the first row as a long value.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code OptionalLong.empty()} is returned <i>only</i> when the
     * query produces no rows. If a row exists but the column is SQL {@code NULL} (for example, an aggregate
     * such as {@code SUM(amount)} over zero matching rows), the returned {@code OptionalLong} is
     * <i>present</i> and holds the JDBC primitive default {@code 0L} (matching
     * {@link ResultSet#getLong(int)} which maps SQL {@code NULL} to {@code 0}). Use
     * {@link #queryForSingleValue(Class)} with {@code Long.class} if you need to distinguish SQL
     * {@code NULL} from a real {@code 0L}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalLong totalRevenue = query
     *     .setInt(1, year)
     *     .queryForLong();   // SELECT SUM(amount) FROM sales WHERE year = ?
     * }</pre>
     *
     * @return a <i>present</i> {@code OptionalLong} holding the column value (or {@code 0L} for SQL
     *         {@code NULL}) when at least one row is returned; {@code OptionalLong.empty()} when the
     *         query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first column of the first row fails; also if closing a consumed result set
     *         fails
     */
    public OptionalLong queryForLong() throws IllegalStateException, SQLException {
        assertNotClosed();

        return readResultSet(rs -> rs.next() ? OptionalLong.of(rs.getLong(1)) : OptionalLong.empty());
    }

    /**
     * Executes this query and returns the first column of the first row as a float value.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code OptionalFloat.empty()} is returned <i>only</i> when the
     * query produces no rows. If a row exists but the column is SQL {@code NULL}, the returned
     * {@code OptionalFloat} is <i>present</i> and holds the JDBC primitive default {@code 0.0f} (matching
     * {@link ResultSet#getFloat(int)} which maps SQL {@code NULL} to {@code 0.0f}). Use
     * {@link #queryForSingleValue(Class)} with {@code Float.class} if you need to distinguish SQL
     * {@code NULL} from a real {@code 0.0f}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalFloat rating = query
     *     .setString(1, productId)
     *     .queryForFloat();   // SELECT avg_rating FROM products WHERE id = ?
     * }</pre>
     *
     * @return a <i>present</i> {@code OptionalFloat} holding the column value (or {@code 0.0f} for SQL
     *         {@code NULL}) when at least one row is returned; {@code OptionalFloat.empty()} when the
     *         query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first column of the first row fails; also if closing a consumed result set
     *         fails
     */
    public OptionalFloat queryForFloat() throws IllegalStateException, SQLException {
        assertNotClosed();

        return readResultSet(rs -> rs.next() ? OptionalFloat.of(rs.getFloat(1)) : OptionalFloat.empty());
    }

    /**
     * Executes this query and returns the first column of the first row as a double value.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code OptionalDouble.empty()} is returned <i>only</i> when the
     * query produces no rows. If a row exists but the column is SQL {@code NULL} (for example, an aggregate
     * such as {@code AVG(salary)} over zero matching rows), the returned {@code OptionalDouble} is
     * <i>present</i> and holds the JDBC primitive default {@code 0.0d} (matching
     * {@link ResultSet#getDouble(int)} which maps SQL {@code NULL} to {@code 0.0d}). Use
     * {@link #queryForSingleValue(Class)} with {@code Double.class} if you need to distinguish SQL
     * {@code NULL} from a real {@code 0.0d}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalDouble average = query
     *     .setString(1, department)
     *     .queryForDouble();   // SELECT AVG(salary) FROM employees WHERE dept = ?
     * }</pre>
     *
     * @return a <i>present</i> {@code OptionalDouble} holding the column value (or {@code 0.0d} for SQL
     *         {@code NULL}) when at least one row is returned; {@code OptionalDouble.empty()} when the
     *         query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first column of the first row fails; also if closing a consumed result set
     *         fails
     */
    public OptionalDouble queryForDouble() throws IllegalStateException, SQLException {
        assertNotClosed();

        return readResultSet(rs -> rs.next() ? OptionalDouble.of(rs.getDouble(1)) : OptionalDouble.empty());
    }

    /**
     * Executes this query and returns the first column of the first row as a string value.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code Nullable.empty()} is returned <i>only</i> when the
     * query produces no rows. If a row exists but the column is SQL {@code NULL}, the returned
     * {@code Nullable} is <i>present-but-null</i> ({@code Nullable.of(null)}). {@link Nullable} preserves
     * this distinction: callers can use {@link Nullable#isPresent()} to check for "row found" and
     * {@link Nullable#isNotNull()} to check for a non-null value.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<String> name = query
     *     .setInt(1, userId)
     *     .queryForString();   // SELECT name FROM users WHERE id = ?
     *
     * String userName = name.orElseIfNull("Unknown");   // orElse("Unknown") would return null for a SQL NULL name
     * }</pre>
     *
     * @return a <i>present</i> {@code Nullable<String>} holding the column value (possibly {@code null}
     *         for SQL {@code NULL}) when at least one row is returned; {@code Nullable.empty()} when the
     *         query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first column of the first row fails; also if closing a consumed result set
     *         fails
     */
    public Nullable<String> queryForString() throws IllegalStateException, SQLException {
        assertNotClosed();

        return readResultSet(rs -> rs.next() ? Nullable.of(rs.getString(1)) : Nullable.empty());
    }

    /**
     * Cached {@link BigInteger} type handler used by {@link #queryForBigInteger()} to read the first column
     * of the first row.
     */
    private static final Type<BigInteger> BIG_INTEGER_TYPE = Type.of(BigInteger.class);

    /**
     * Executes this query and returns the first column of the first row as a BigInteger value.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code Nullable.empty()} is returned <i>only</i> when the
     * query produces no rows. If a row exists but the column is SQL {@code NULL} (or, since the value is read
     * as a string, an empty string), the returned {@code Nullable} is <i>present-but-null</i>
     * ({@code Nullable.of(null)}), preserving the distinction between "no row matched" and "row matched but
     * value is null".</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<BigInteger> largeNumber = query
     *     .setString(1, accountId)
     *     .queryForBigInteger();   // SELECT total_bytes FROM accounts WHERE id = ? (a scaled value such as 12.50 throws NumberFormatException)
     * }</pre>
     *
     * @return a <i>present</i> {@code Nullable<BigInteger>} holding the column value (possibly {@code null}
     *         for SQL {@code NULL}) when at least one row is returned; {@code Nullable.empty()} when the
     *         query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first column of the first row fails; also if closing a consumed result set
     *         fails
     * @throws NumberFormatException if the first column of the first row contains a nonempty string that is not a valid decimal integer after trimming
     */
    @Beta
    public Nullable<BigInteger> queryForBigInteger() throws IllegalStateException, SQLException, NumberFormatException {
        assertNotClosed();

        return readResultSet(rs -> rs.next() ? Nullable.of(BIG_INTEGER_TYPE.get(rs, 1)) : Nullable.empty());
    }

    /**
     * Executes this query and returns the first column of the first row as a BigDecimal value.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code Nullable.empty()} is returned <i>only</i> when the
     * query produces no rows. If a row exists but the column is SQL {@code NULL}, the returned
     * {@code Nullable} is <i>present-but-null</i> ({@code Nullable.of(null)}), preserving the distinction
     * between "no row matched" and "row matched but value is null".</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<BigDecimal> price = query
     *     .setString(1, productCode)
     *     .queryForBigDecimal();   // SELECT price FROM products WHERE code = ?
     * }</pre>
     *
     * @return a <i>present</i> {@code Nullable<BigDecimal>} holding the column value (possibly {@code null}
     *         for SQL {@code NULL}) when at least one row is returned; {@code Nullable.empty()} when the
     *         query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first column of the first row fails; also if closing a consumed result set
     *         fails
     */
    @Beta
    public Nullable<BigDecimal> queryForBigDecimal() throws IllegalStateException, SQLException {
        assertNotClosed();

        return readResultSet(rs -> rs.next() ? Nullable.of(rs.getBigDecimal(1)) : Nullable.empty());
    }

    /**
     * Executes this query and returns the first column of the first row as a Date value.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code Nullable.empty()} is returned <i>only</i> when the
     * query produces no rows. If a row exists but the column is SQL {@code NULL}, the returned
     * {@code Nullable} is <i>present-but-null</i> ({@code Nullable.of(null)}), preserving the distinction
     * between "no row matched" and "row matched but value is null".</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<java.sql.Date> birthDate = query
     *     .setString(1, employeeId)
     *     .queryForDate();   // SELECT birth_date FROM employees WHERE id = ?
     * }</pre>
     *
     * @return a <i>present</i> {@code Nullable<java.sql.Date>} holding the column value (possibly
     *         {@code null} for SQL {@code NULL}) when at least one row is returned; {@code Nullable.empty()}
     *         when the query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first column of the first row fails; also if closing a consumed result set
     *         fails
     */
    public Nullable<java.sql.Date> queryForDate() throws IllegalStateException, SQLException {
        assertNotClosed();

        return readResultSet(rs -> rs.next() ? Nullable.of(rs.getDate(1)) : Nullable.empty());
    }

    /**
     * Executes this query and returns the first column of the first row as a Time value.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code Nullable.empty()} is returned <i>only</i> when the
     * query produces no rows. If a row exists but the column is SQL {@code NULL}, the returned
     * {@code Nullable} is <i>present-but-null</i> ({@code Nullable.of(null)}), preserving the distinction
     * between "no row matched" and "row matched but value is null".</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<java.sql.Time> startTime = query
     *     .setString(1, eventId)
     *     .queryForTime();   // SELECT start_time FROM events WHERE id = ?
     * }</pre>
     *
     * @return a <i>present</i> {@code Nullable<java.sql.Time>} holding the column value (possibly
     *         {@code null} for SQL {@code NULL}) when at least one row is returned; {@code Nullable.empty()}
     *         when the query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first column of the first row fails; also if closing a consumed result set
     *         fails
     */
    public Nullable<java.sql.Time> queryForTime() throws IllegalStateException, SQLException {
        assertNotClosed();

        return readResultSet(rs -> rs.next() ? Nullable.of(rs.getTime(1)) : Nullable.empty());
    }

    /**
     * Executes this query and returns the first column of the first row as a Timestamp value.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code Nullable.empty()} is returned <i>only</i> when the
     * query produces no rows. If a row exists but the column is SQL {@code NULL}, the returned
     * {@code Nullable} is <i>present-but-null</i> ({@code Nullable.of(null)}), preserving the distinction
     * between "no row matched" and "row matched but value is null".</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<Timestamp> lastLogin = query
     *     .setString(1, username)
     *     .queryForTimestamp();   // SELECT last_login FROM users WHERE username = ?
     * }</pre>
     *
     * @return a <i>present</i> {@code Nullable<java.sql.Timestamp>} holding the column value (possibly
     *         {@code null} for SQL {@code NULL}) when at least one row is returned; {@code Nullable.empty()}
     *         when the query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first column of the first row fails; also if closing a consumed result set
     *         fails
     */
    public Nullable<java.sql.Timestamp> queryForTimestamp() throws IllegalStateException, SQLException {
        assertNotClosed();

        return readResultSet(rs -> rs.next() ? Nullable.of(rs.getTimestamp(1)) : Nullable.empty());
    }

    /**
     * Executes this query and returns the first column of the first row as a byte[] value.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code Nullable.empty()} is returned <i>only</i> when the
     * query produces no rows. If a row exists but the column is SQL {@code NULL}, the returned
     * {@code Nullable} is <i>present-but-null</i> ({@code Nullable.of(null)}), preserving the distinction
     * between "no row matched" and "row matched but value is null".</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<byte[]> avatar = query
     *     .setInt(1, userId)
     *     .queryForBytes();   // SELECT avatar_data FROM users WHERE id = ?
     * }</pre>
     *
     * @return a <i>present</i> {@code Nullable<byte[]>} holding the column value (possibly {@code null}
     *         for SQL {@code NULL}) when at least one row is returned; {@code Nullable.empty()} when the
     *         query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first column of the first row fails; also if closing a consumed result set
     *         fails
     */
    public Nullable<byte[]> queryForBytes() throws IllegalStateException, SQLException {
        assertNotClosed();

        return readResultSet(rs -> rs.next() ? Nullable.of(rs.getBytes(1)) : Nullable.empty());
    }

    /**
     * Executes this query and returns the first column of the first row as the specified type.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.</p>
     *
     * <p>Release returned JDBC handles after use. The query frees a JDBC array, SQLXML or LOB
     * if a read or close failure prevents delivery.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code Nullable.empty()} is returned <i>only</i> when the
     * query produces no rows. Otherwise the returned {@code Nullable} holds the value produced by
     * {@link Type#of(Class)} for the requested class, including a possible Java {@code null}.
     * SQL {@code NULL} handling depends on that type handler: wrapper types preserve {@code null}, while
     * primitive types such as {@code int.class} use their primitive default value. Use a wrapper
     * type to distinguish "row matched but value is null" from a non-null value.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<LocalDate> date = query
     *     .setString(1, orderId)
     *     .queryForSingleValue(LocalDate.class);   // SELECT order_date FROM orders WHERE id = ?
     * }</pre>
     *
     * @param <V> the type of the single result value to be returned
     * @param targetValueType the class of the desired result type
     * @return a <i>present</i> {@code Nullable<V>} holding the column value (possibly {@code null} for
     *         SQL {@code NULL}) when at least one row is returned; {@code Nullable.empty()} when the
     *         query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code targetValueType} is null; this query is closed before the exception is thrown
     * @throws RuntimeException if {@link Type#of(Class)} fails for {@code targetValueType}, for example because of a malformed custom type
     *         handler; whatever it throws is rethrown after closing this query, before the statement runs; also if the type handler cannot convert
     *         the value, for example with {@code NumberFormatException}
     * @throws SQLException if executing the query or reading the first column of the first row fails; also if closing a consumed result set
     *         fails
     */
    public <V> Nullable<V> queryForSingleValue(final Class<? extends V> targetValueType) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();
        checkArgNotNull(targetValueType, cs.targetValueType);

        return readColumn(typeOrClose(targetValueType), false, Nullable.empty(), Nullable::of, true);
    }

    /**
     * Executes the query and returns the first value from the result set using a custom Type handler.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.
     * A JDBC array, LOB or SQLXML returned by the type handler is not freed by this query, even if a later
     * failure prevents its delivery.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code Nullable.empty()} is returned <i>only</i> when the
     * query produces no rows. Otherwise the returned {@code Nullable} holds the value produced by
     * the supplied type handler, including a possible Java {@code null}. The handler determines
     * how SQL {@code NULL} is represented.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Type<MyCustomType> customType = Type.of(MyCustomType.class);
     * Nullable<MyCustomType> result = query
     *     .setInt(1, id)
     *     .queryForSingleValue(customType);
     * }</pre>
     *
     * @param <V> the type of the single result value to be returned
     * @param targetValueType the Type handler for converting the result
     * @return a <i>present</i> {@code Nullable<V>} holding the column value (possibly {@code null} for
     *         SQL {@code NULL}) when at least one row is returned; {@code Nullable.empty()} when the
     *         query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code targetValueType} is null; this query is closed before the exception is thrown
     * @throws RuntimeException if {@code targetValueType} cannot convert the value, for example with {@code NumberFormatException}
     * @throws SQLException if executing the query or reading the first row fails, or {@code targetValueType} throws {@code SQLException} while
     *         reading the first column; also if closing a consumed result set fails
     */
    public <V> Nullable<V> queryForSingleValue(final Type<? extends V> targetValueType) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();
        checkArgNotNull(targetValueType, cs.targetValueType);

        return readColumn(targetValueType, false, Nullable.empty(), Nullable::of, false);
    }

    /**
     * Executes the query and returns the first column of the first row as the specified type, wrapped
     * in an {@link Optional} that is guaranteed to be non-null when present.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.</p>
     *
     * <p>Release returned JDBC handles after use. The query frees a JDBC array, SQLXML or LOB
     * if a read or close failure prevents delivery.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code Optional.empty()} is returned <i>only</i> when the
     * query produces no rows. Otherwise the returned {@code Optional} holds the value produced by
     * the requested type's handler. A Java {@code null} result causes {@link NullPointerException}.
     * SQL {@code NULL} handling depends on the handler; primitive types can produce a non-null default
     * value. Use {@link #queryForSingleValue(Class)} with a wrapper type to preserve SQL {@code NULL}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<String> email = query
     *     .setInt(1, userId)
     *     .queryForSingleNonNull(String.class);   // SELECT email FROM users WHERE id = ? (a SQL NULL email throws NullPointerException)
     *
     * email.ifPresent(e -> sendNotification(e));   // empty only when no user has the id
     * }</pre>
     *
     * @param <V> the type of the single result value to be returned
     * @param targetValueType the class of the desired result type
     * @return a <i>present</i> {@code Optional<V>} holding the (non-null) column value when at least
     *         one row is returned with a non-null value; {@code Optional.empty()} when the query
     *         returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code targetValueType} is null; this query is closed before the exception is thrown
     * @throws RuntimeException if {@link Type#of(Class)} fails for {@code targetValueType}, for example because of a malformed custom type
     *         handler; whatever it throws is rethrown after closing this query, before the statement runs; also if the type handler cannot convert
     *         the value, for example with {@code NumberFormatException}
     * @throws SQLException if executing the query or reading the first column of the first row fails; also if closing a consumed result set
     *         fails
     * @throws NullPointerException if a row is found but its type handler returns Java {@code null}
     */
    public <V> Optional<V> queryForSingleNonNull(final Class<? extends V> targetValueType)
            throws IllegalStateException, IllegalArgumentException, SQLException, NullPointerException {
        assertNotClosed();
        checkArgNotNull(targetValueType, cs.targetValueType);

        return readColumn(typeOrClose(targetValueType), false, Optional.empty(), Optional::of, true);
    }

    /**
     * Executes the query and returns the first column of the first row using a custom Type handler,
     * wrapped in an {@link Optional} that is guaranteed to be non-null when present.
     *
     * <p>Only the first column of the first row is read; any remaining rows or columns are ignored.
     * A JDBC array, LOB or SQLXML returned by the type handler is not freed by this query, even if a later
     * failure prevents its delivery.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code Optional.empty()} is returned <i>only</i> when the
     * query produces no rows. Otherwise the returned {@code Optional} holds the value produced by
     * the supplied type handler. A Java {@code null} result causes {@link NullPointerException}; the
     * handler determines how SQL {@code NULL} is represented. Use {@link #queryForSingleValue(Type)}
     * when the handler can return {@code null}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Type<UUID> uuidType = Type.of(UUID.class);
     * Optional<UUID> sessionId = query
     *     .setString(1, token)
     *     .queryForSingleNonNull(uuidType);
     * }</pre>
     *
     * @param <V> the type of the single result value to be returned
     * @param targetValueType the Type handler for converting the result
     * @return a <i>present</i> {@code Optional<V>} holding the (non-null) column value when at least
     *         one row is returned with a non-null value; {@code Optional.empty()} when the query
     *         returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code targetValueType} is null; this query is closed before the exception is thrown
     * @throws RuntimeException if {@code targetValueType} cannot convert the value, for example with {@code NumberFormatException}
     * @throws SQLException if executing the query or reading the first row fails, or {@code targetValueType} throws {@code SQLException} while
     *         reading the first column; also if closing a consumed result set fails
     * @throws NullPointerException if a row is found but its type handler returns Java {@code null}
     */
    public <V> Optional<V> queryForSingleNonNull(final Type<? extends V> targetValueType)
            throws IllegalStateException, IllegalArgumentException, SQLException, NullPointerException {
        assertNotClosed();
        checkArgNotNull(targetValueType, cs.targetValueType);

        return readColumn(targetValueType, false, Optional.empty(), Optional::of, false);
    }

    /**
     * Executes the query and returns the first column of the unique result row as the specified type.
     * Throws {@link DuplicateResultException} if more than one row is found.
     *
     * <p>Only the first column of the result row is read; any remaining columns are ignored.</p>
     *
     * <p>Release returned JDBC handles after use. The query frees a JDBC array, SQLXML or LOB
     * if a duplicate, read error or close failure prevents delivery.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code Nullable.empty()} is returned <i>only</i> when the
     * query produces no rows. If exactly one row is found, the returned {@code Nullable} is
     * <i>present</i> and holds the converted value, including a possible Java {@code null}. As with
     * {@link #queryForSingleValue(Class)}, the requested type's handler determines how SQL {@code NULL}
     * is represented; use a wrapper type to preserve {@code null}. If two or more rows are found,
     * {@link DuplicateResultException} is thrown instead of returning a result.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<String> username = query
     *     .setString(1, email)
     *     .queryForUniqueValue(String.class);   // SELECT username FROM users WHERE email = ?
     * // Throws DuplicateResultException if multiple users have the same email
     * }</pre>
     *
     * @param <V> the type of the single result value to be returned
     * @param targetValueType the class of the desired result type
     * @return a <i>present</i> {@code Nullable<V>} holding the column value (possibly {@code null}
     *         for SQL {@code NULL}) when exactly one row is returned; {@code Nullable.empty()} when
     *         the query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code targetValueType} is null; this query is closed before the exception is thrown
     * @throws RuntimeException if {@link Type#of(Class)} fails for {@code targetValueType}, for example because of a malformed custom type
     *         handler; whatever it throws is rethrown after closing this query, before the statement runs; also if the type handler cannot convert
     *         the value, for example with {@code NumberFormatException}. The first row is converted before a second one is looked for,
     *         so this failure takes precedence over {@code DuplicateResultException}
     * @throws SQLException if executing the query, reading the first column of the first row, or advancing to check for a second row fails; also
     *         if closing a consumed result set fails
     * @throws DuplicateResultException if more than one row is found
     */
    public <V> Nullable<V> queryForUniqueValue(final Class<? extends V> targetValueType)
            throws IllegalStateException, IllegalArgumentException, SQLException, DuplicateResultException {
        assertNotClosed();
        checkArgNotNull(targetValueType, cs.targetValueType);

        return readColumn(typeOrClose(targetValueType), true, Nullable.empty(), Nullable::of, true);
    }

    /**
     * Executes the query and returns the first column of the unique result row using a custom Type
     * handler. Throws {@link DuplicateResultException} if more than one row is found.
     *
     * <p>Only the first column of the result row is read; any remaining columns are ignored.
     * A JDBC array, LOB or SQLXML returned by the type handler is not freed by this query, even if a duplicate
     * row or a later failure prevents its delivery.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code Nullable.empty()} is returned <i>only</i> when the
     * query produces no rows. If exactly one row is found, the returned {@code Nullable} is
     * <i>present</i> and holds the value produced by the supplied type handler, including a possible
     * Java {@code null}. The handler determines how SQL {@code NULL} is represented.
     * If two or more rows are found, {@link DuplicateResultException} is
     * thrown instead of returning a result.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Type<BigDecimal> moneyType = Type.of(BigDecimal.class);
     * Nullable<BigDecimal> balance = query
     *     .setString(1, accountNumber)
     *     .queryForUniqueValue(moneyType);   // SELECT balance FROM accounts WHERE account_no = ?
     * }</pre>
     *
     * @param <V> the type of the single result value to be returned
     * @param targetValueType the Type handler for converting the result
     * @return a <i>present</i> {@code Nullable<V>} holding the column value (possibly {@code null}
     *         for SQL {@code NULL}) when exactly one row is returned; {@code Nullable.empty()} when
     *         the query returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code targetValueType} is null; this query is closed before the exception is thrown
     * @throws RuntimeException if {@code targetValueType} cannot convert the value, for example with {@code NumberFormatException}. The first row is
     *         converted before a second one is looked for, so this failure takes precedence over {@code DuplicateResultException}
     * @throws SQLException if executing the query or advancing to check for a second row fails, or {@code targetValueType} throws {@code
     *         SQLException} while reading the first column; also if closing a consumed result set fails
     * @throws DuplicateResultException if more than one row is found
     */
    public <V> Nullable<V> queryForUniqueValue(final Type<? extends V> targetValueType)
            throws IllegalStateException, IllegalArgumentException, SQLException, DuplicateResultException {
        assertNotClosed();
        checkArgNotNull(targetValueType, cs.targetValueType);

        return readColumn(targetValueType, true, Nullable.empty(), Nullable::of, false);
    }

    /**
     * Executes the query and returns the first column of the unique result row as the specified type,
     * wrapped in an {@link Optional} that is guaranteed to be non-null when present.
     * Throws {@link DuplicateResultException} if more than one row is found.
     *
     * <p>Only the first column of the result row is read; any remaining columns are ignored.</p>
     *
     * <p>Release returned JDBC handles after use. The query frees a JDBC array, SQLXML or LOB
     * if a duplicate, read error or close failure prevents delivery.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code Optional.empty()} is returned <i>only</i> when the
     * query produces no rows. If exactly one row is found and the column value is non-null, the
     * returned {@code Optional} is <i>present</i> and holds that value. If exactly one row is found
     * but the type handler returns Java {@code null}, this method throws {@link NullPointerException}.
     * Primitive type handlers can instead return a default value for SQL {@code NULL}. If two or more rows are found,
     * {@link DuplicateResultException} is thrown instead. Use {@link #queryForUniqueValue(Class)}
     * (returns {@link Nullable}) when SQL {@code NULL} is a legitimate value.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<Integer> userId = query
     *     .setString(1, sessionToken)
     *     .queryForUniqueNonNull(Integer.class);   // SELECT user_id FROM sessions WHERE token = ?
     * // Throws DuplicateResultException if multiple sessions exist for the token
     * }</pre>
     *
     * @param <V> the type of the single result value to be returned
     * @param targetValueType the class of the desired result type
     * @return a <i>present</i> {@code Optional<V>} holding the (non-null) column value when exactly
     *         one row is returned with a non-null value; {@code Optional.empty()} when the query
     *         returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code targetValueType} is null; this query is closed before the exception is thrown
     * @throws RuntimeException if {@link Type#of(Class)} fails for {@code targetValueType}, for example because of a malformed custom type
     *         handler; whatever it throws is rethrown after closing this query, before the statement runs; also if the type handler cannot convert
     *         the value, for example with {@code NumberFormatException}. The first row is converted before a second one is looked for,
     *         so this failure takes precedence over {@code DuplicateResultException}
     * @throws SQLException if executing the query, reading the first column of the first row, or advancing to check for a second row fails; also
     *         if closing a consumed result set fails
     * @throws DuplicateResultException if more than one row is found
     * @throws NullPointerException if exactly one row is found and its type handler returns Java {@code null}
     */
    public <V> Optional<V> queryForUniqueNonNull(final Class<? extends V> targetValueType)
            throws IllegalStateException, IllegalArgumentException, SQLException, DuplicateResultException, NullPointerException {
        assertNotClosed();
        checkArgNotNull(targetValueType, cs.targetValueType);

        return readColumn(typeOrClose(targetValueType), true, Optional.empty(), Optional::of, true);
    }

    /**
     * Executes the query and returns the first column of the unique result row using a custom Type
     * handler, wrapped in an {@link Optional} that is guaranteed to be non-null when present.
     * Throws {@link DuplicateResultException} if more than one row is found.
     *
     * <p>Only the first column of the result row is read; any remaining columns are ignored.
     * A JDBC array, LOB or SQLXML returned by the type handler is not freed by this query, even if a duplicate
     * row or a later failure prevents its delivery.</p>
     *
     * <p><b>Empty vs. present semantics:</b> {@code Optional.empty()} is returned <i>only</i> when the
     * query produces no rows. If exactly one row is found and the column value is non-null, the
     * returned {@code Optional} is <i>present</i> and holds that value. If exactly one row is found
     * but the type handler returns Java {@code null}, this method throws {@link NullPointerException}.
     * The handler determines how SQL {@code NULL} is represented. If two or more rows are found,
     * {@link DuplicateResultException} is thrown instead. Use {@link #queryForUniqueValue(Type)}
     * (returns {@link Nullable}) when SQL {@code NULL} is a legitimate value.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Type<CustomId> idType = Type.of(CustomId.class);
     * Optional<CustomId> id = query
     *     .setString(1, externalRef)
     *     .queryForUniqueNonNull(idType);
     * }</pre>
     *
     * @param <V> the type of the single result value to be returned
     * @param targetValueType the Type handler for converting the result
     * @return a <i>present</i> {@code Optional<V>} holding the (non-null) column value when exactly
     *         one row is returned with a non-null value; {@code Optional.empty()} when the query
     *         returns no rows
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code targetValueType} is null; this query is closed before the exception is thrown
     * @throws RuntimeException if {@code targetValueType} cannot convert the value, for example with {@code NumberFormatException}. The first row is
     *         converted before a second one is looked for, so this failure takes precedence over {@code DuplicateResultException}
     * @throws SQLException if executing the query or advancing to check for a second row fails, or {@code targetValueType} throws {@code
     *         SQLException} while reading the first column; also if closing a consumed result set fails
     * @throws DuplicateResultException if more than one row is found
     * @throws NullPointerException if exactly one row is found and its type handler returns Java {@code null}
     */
    public <V> Optional<V> queryForUniqueNonNull(final Type<? extends V> targetValueType)
            throws IllegalStateException, IllegalArgumentException, SQLException, DuplicateResultException, NullPointerException {
        assertNotClosed();
        checkArgNotNull(targetValueType, cs.targetValueType);

        return readColumn(targetValueType, true, Optional.empty(), Optional::of, false);
    }

    private <V, R> R readColumn(final Type<? extends V> type, final boolean unique, final R empty, final Function<? super V, R> present,
            final boolean classMapped) throws SQLException {
        ResultSet rs = null;
        V value = null;
        Throwable failure = null;
        final var protection = protectInputs();
        try {
            rs = executeQuery();
            if (!rs.next()) {
                return empty;
            }

            value = type.get(rs, 1);
            // Check for duplicates before Optional rejects a null first value.
            if (unique && rs.next()) {
                throw new DuplicateResultException("Expected at most one row, but the query returned multiple rows");
            }
            return present.apply(value);
        } catch (final Throwable e) { // NOSONAR - includes undeclared getter and driver failures
            failure = e;
            throw e;
        } finally {
            // An explicitly supplied Type can return a borrowed handle.
            try (protection) {
                closeAfterSingleRead(rs, failure, classMapped ? value : null, true, null, null);
            }
        }
    }

    // The value belongs to the caller only after both closes succeed. Keep it in a local variable so
    // reading a single value needs neither a stateful extractor nor a separate holder on the hot path.
    private void closeAfterSingleRead(final ResultSet rs, final Throwable primary, final Object ownedValue, final boolean singleColumn,
            final Jdbc.MixedRead mixed, final JdbcUtil.ResultCapture bean) {
        final boolean holdsValue = ownedValue != null || bean != null;
        Throwable failure = primary;
        if (primary != null && holdsValue) {
            // A read failure (such as the duplicate-row check) is known before the close. Releasing the value after the
            // close freed it through a connection that a DataSource query had already returned to the pool.
            try {
                releaseSingleRead(ownedValue, primary, singleColumn, mixed, bean);
            } catch (final Throwable releaseFailure) { // NOSONAR - only a VM error that took precedence; both closes still run
                failure = releaseFailure;
            }
        }

        failure = JdbcFailures.closeAndMerge(rs, failure);
        boolean released = primary != null;
        if (!released && failure != null && holdsValue) {
            // A failed result-set close (a streaming drain, for example) is also known before the query closes. Release the
            // value now, while the statement and a DataSource query's connection are still held, as for a read failure.
            released = true;
            try {
                releaseSingleRead(ownedValue, failure, singleColumn, mixed, bean);
            } catch (final Throwable releaseFailure) { // NOSONAR - only a VM error that took precedence; the query close still runs
                failure = releaseFailure;
            }
        }

        try {
            closeAfterExecutionIfAllowed(failure);
        } catch (final Throwable closeFailure) { // NOSONAR - the query already merged any earlier failure
            failure = closeFailure;
        }

        if (!released && failure != null && holdsValue) {
            releaseSingleRead(ownedValue, failure, singleColumn, mixed, bean);
        }
        if (failure == null && bean != null) {
            bean.deliverBeans();
        }
        if (failure != primary) {
            throw JdbcFailures.rethrow(failure);
        }
    }

    private static void releaseSingleRead(final Object ownedValue, final Throwable failure, final boolean singleColumn, final Jdbc.MixedRead mixed,
            final JdbcUtil.ResultCapture bean) {
        if (bean != null) {
            bean.releaseBeans(failure);
        } else if (mixed != null) {
            mixed.release(ownedValue, failure);
        } else if (singleColumn) {
            JdbcUtil.releaseUndeliveredHandle(ownedValue, failure);
        } else {
            JdbcUtil.releaseUndeliveredRow(ownedValue, null, failure, null);
        }
    }

    /**
     * Retrieves the first {@code ResultSet} and converts it to a {@code Dataset}.
     *
     * <p>This method executes the query and returns all results in a Dataset, which provides
     * a flexible, in-memory representation of the result set data. The Dataset can be used
     * for further data manipulation and transformation.</p>
     *
     * <p>Free any {@link java.sql.Array} or {@link java.sql.SQLXML} handles in the returned dataset after use.
     * If extraction or cleanup prevents delivery, the query frees the handles it has read. This also applies
     * to eager multi-result queries using {@link ResultExtractor#TO_DATASET} or {@link BiResultExtractor#TO_DATASET}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = preparedQuery.query();
     * dataset.forEach(row -> System.out.println(row));
     * }</pre>
     *
     * <p><b>Note:</b> The underlying statement will be closed after execution unless
     * {@link #closeAfterExecution(boolean)} has been set to {@code false}.</p>
     *
     * @return A {@code Dataset} containing all rows from the query result
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the result set into the {@code Dataset} fails; also if closing a consumed result
     *         set fails
     * @see Dataset
     */
    public Dataset query() throws IllegalStateException, SQLException {
        return query(Jdbc.ResultExtractor.TO_DATASET);
    }

    private <R> R readExtractedResult(final ResultExtractor<? extends R> extractor) throws SQLException {
        return readExtractedResult(extractor, JdbcUtil.ResultCapture.forBeans(extractor));
    }

    /**
     * Reads one page of a paging stream. The stream keeps {@code beans}, the receiver of a bean collector or {@code null},
     * because it can still lose the page after this query has closed.
     */
    final <R> R queryPage(final ResultExtractor<? extends R> extractor, final JdbcUtil.ResultCapture beans) throws IllegalStateException, SQLException {
        assertNotClosed();

        return readExtractedResult(extractor, beans);
    }

    private <R> R readExtractedResult(final ResultExtractor<? extends R> extractor, final JdbcUtil.ResultCapture beans) throws SQLException {
        final ResultShape shape = ResultShape.forExtractor(extractor, false);
        BatchProjection.ReadScope batchRead = null;
        R result = null;
        Throwable primaryFailure = null;

        final var protection = protectInputs();
        try {
            final ResultSet rs = executeQuery();
            batchRead = shape == ResultShape.OTHER ? BatchProjection.beginRead(rs) : null;
            result = JdbcUtil.readAndCloseFirstResult(rs, extractor, beans);
            return result;
        } catch (final Throwable failure) { // NOSONAR - also undeclared driver failures
            primaryFailure = failure;
            throw failure;
        } finally {
            Throwable finalFailure = primaryFailure;
            try (protection) {
                closeAfterExtraction(null, null, primaryFailure, result, shape, beans);
            } catch (final Throwable closeFailure) { // NOSONAR - closeAfterExtraction already merged primaryFailure
                finalFailure = closeFailure;
                throw closeFailure;
            } finally {
                if (batchRead != null) {
                    batchRead.finish(finalFailure);
                }
            }
        }
    }

    /**
     * Retrieves the first {@code ResultSet} and maps it to a {@code Dataset} using the specified entity class.
     *
     * <p>The entity class is used to determine how to map columns from the result set to the Dataset.
     * This provides type information for better data handling and conversion.</p>
     *
     * <p>Free {@link java.sql.Array}, {@link java.sql.SQLXML} and LOB handles mapped by built-in readers
     * after use. If extraction or cleanup prevents delivery, the query frees those handles.
     * Handles lent by custom {@link com.landawn.abacus.type.Type} implementations remain with those types.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = preparedQuery.query(User.class);
     * // Dataset will use User class metadata for column mapping
     * }</pre>
     *
     * <p><b>Note:</b> The underlying statement will be closed after execution unless
     * {@link #closeAfterExecution(boolean)} has been set to {@code false}.</p>
     *
     * @param entityClassForExtractor the class used to provide metadata for mapping columns in the result set; must not be {@code null}
     * @return A {@code Dataset} containing the results with entity-aware column mapping
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code entityClassForExtractor} is {@code null}, is not a bean/entity class, or is a bean
     *         class with invalid property metadata; this query is closed before the exception is thrown (and before the statement
     *         runs), also when {@code closeAfterExecution(false)} is set
     * @throws SQLException if executing the query or reading the result set into the {@code Dataset} fails; also if closing a consumed result
     *         set fails
     * @see Jdbc.ResultExtractor#toDataset(Class)
     */
    public Dataset query(final Class<?> entityClassForExtractor) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();
        checkArgNotNull(entityClassForExtractor, cs.entityClassForExtractor);

        return query(datasetExtractorOrClose(entityClassForExtractor));
    }

    /**
     * Creates a single-use dataset extractor for a {@code Class}-based {@code Dataset} method,
     * closing this query if that fails.
     *
     * @param entityClassForExtractor the class used to provide metadata for column mapping; must not be {@code null}
     * @return the result extractor
     * @throws IllegalArgumentException if {@code entityClassForExtractor} is not a bean/entity class, or is a bean class with
     *         invalid property metadata; this query is then closed, and a close failure is attached as suppressed
     */
    final Jdbc.ResultExtractor<Dataset> datasetExtractorOrClose(final Class<?> entityClassForExtractor) throws IllegalArgumentException {
        try {
            // Resolve property metadata before SQL can run (including a procedure's writes). This extractor
            // serves one execution, so reuse the validated row extractor when processing the result.
            return Jdbc.ResultExtractor.toDataset(Jdbc.RowExtractor.forType(entityClassForExtractor));
        } catch (final Throwable primaryFailure) { // NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            closeSuppressingFailure(primaryFailure);
            throw primaryFailure;
        }
    }

    /**
     * Executes the query and extracts the result using the provided {@code ResultExtractor}.
     *
     * <p>This is a flexible method that allows custom result extraction logic. The ResultExtractor
     * receives the entire ResultSet and can process it in any way needed, returning a custom result.</p>
     *
     * <p>For {@link ResultExtractor#TO_DATASET}, the built-in {@code ResultExtractor.toDataset(...)} overloads
     * (including owned {@link Jdbc.RowExtractor}s such as {@link Jdbc.RowExtractor#forType(Class)}),
     * {@link ResultExtractor#toList(Class)}, and {@link ResultExtractor#toList(RowMapper)} /
     * {@link ResultExtractor#toList(RowFilter, RowMapper)} (when using owned row mappers), the handle ownership
     * rules of {@link #query()} and {@link #list(Class)} apply. Other custom extractors manage their own resources.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Extract to a custom summary object
     * Summary summary = preparedQuery.query(rs -> {
     *     Summary s = new Summary();
     *     while (rs.next()) {
     *         s.addValue(rs.getDouble("amount"));
     *     }
     *     return s;
     * });
     * }</pre>
     *
     * <p><b>Note:</b> The underlying statement will be closed after execution unless
     * {@link #closeAfterExecution(boolean)} has been set to {@code false}.</p>
     *
     * @param <R> the type of the result extracted by the extractor function
     * @param resultExtractor the extractor used to process the {@code ResultSet} and produce the result.
     *                        The ResultSet will be automatically closed after this call.
     * @return The result extracted from the {@code ResultSet}
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code resultExtractor} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query fails or {@code resultExtractor} throws {@code SQLException}; also if closing a consumed
     *         result set fails
     * @throws UnsupportedOperationException if an invoked result extractor returns a {@link ResultSet}
     */
    public <R> R query(final Jdbc.ResultExtractor<? extends R> resultExtractor)
            throws IllegalStateException, IllegalArgumentException, SQLException, UnsupportedOperationException {
        assertNotClosed();

        checkArgNotNull(resultExtractor, cs.resultExtractor);

        return readExtractedResult(resultExtractor);
    }

    /**
     * Executes the query and extracts the result using the provided {@code BiResultExtractor}.
     *
     * <p>Similar to {@link #query(ResultExtractor)}, but the BiResultExtractor also receives
     * the column labels list, which can be useful for dynamic column processing.</p>
     *
     * <p>For {@link BiResultExtractor#TO_DATASET} and {@link BiResultExtractor#toList(Class)},
     * the handle ownership rules of {@link #query()} and {@link #list(Class)} apply.
     * {@link BiResultExtractor#toList(BiRowMapper)} and {@link BiResultExtractor#toList(BiRowFilter, BiRowMapper)}
     * also preserve the mapper's cleanup, including handles borrowed by custom getters in a mixed row.
     * Other custom extractors manage their own resources.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Extract with column labels awareness
     * Map<String, List<Object>> columnData = preparedQuery.query((rs, labels) -> {
     *     Map<String, List<Object>> result = new HashMap<>();
     *     for (String label : labels) {
     *         result.put(label, new ArrayList<>());
     *     }
     *     while (rs.next()) {
     *         for (String label : labels) {
     *             result.get(label).add(rs.getObject(label));
     *         }
     *     }
     *     return result;
     * });
     * }</pre>
     *
     * @param <R> the type of the result extracted by the extractor function
     * @param resultExtractor the extractor that receives both ResultSet and column labels.
     *                        The ResultSet will be automatically closed after this call.
     * @return The result extracted from the {@code ResultSet}
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code resultExtractor} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query or reading the column labels fails, or {@code resultExtractor} throws {@code SQLException};
     *         also if closing a consumed result set fails
     * @throws UnsupportedOperationException if an invoked result extractor returns a {@link ResultSet}
     */
    public <R> R query(final Jdbc.BiResultExtractor<? extends R> resultExtractor)
            throws IllegalStateException, IllegalArgumentException, SQLException, UnsupportedOperationException {
        assertNotClosed();

        checkArgNotNull(resultExtractor, cs.resultExtractor);

        return readExtractedResult(asResultExtractor(resultExtractor));
    }

    /**
     * Retrieves at most two {@code ResultSets} from a stored procedure or multi-result query.
     *
     * <p>This method is typically used with stored procedures that return multiple result sets.
     * It extracts the first two result sets using the provided extractors.</p>
     *
     * <p>For {@link BiResultExtractor#TO_DATASET} and {@link BiResultExtractor#toList(Class)},
     * the handle ownership rules of {@link #query()} and {@link #list(Class)} apply.
     * {@link BiResultExtractor#toList(BiRowMapper)} and {@link BiResultExtractor#toList(BiRowFilter, BiRowMapper)}
     * also preserve the mapper's cleanup, including handles borrowed by custom getters in a mixed row.
     * Other custom extractors manage their own resources.</p>
     *
     * <p><b>Note:</b> When {@code closeAfterExecution(false)} has been set, any trailing results beyond
     * the two consumed here are drained before this method returns so the statement can be safely
     * reused. With MySQL Connector/J's forward-only, read-only streaming ({@code fetchSize = Integer.MIN_VALUE}),
     * unread rows and trailing results are also read when the statement will be closed after execution.
     * A drain failure propagates after success or if it is the first {@link VirtualMachineError}.
     * Otherwise it is suppressed on the query failure.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Tuple2<List<User>, List<Order>> results = callableQuery.query2ResultSets(
     *     Jdbc.BiResultExtractor.toList(User.class),
     *     Jdbc.BiResultExtractor.toList(Order.class)
     * );
     * List<User> users = results._1;
     * List<Order> orders = results._2;
     * }</pre>
     *
     * @param <R1> the type of result extracted from the first {@code ResultSet}
     * @param <R2> the type of result extracted from the second {@code ResultSet}
     * @param resultExtractor1 the extractor for the first {@code ResultSet}. ResultSet will be closed after extraction.
     * @param resultExtractor2 the extractor for the second {@code ResultSet}. ResultSet will be closed after extraction.
     * @return A {@code Tuple2} containing the results from both ResultSets (may contain {@code null} if ResultSet not available)
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code resultExtractor1} or {@code resultExtractor2} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the statement, retrieving a result set or its column labels, or draining the remaining results
     *         fails, or a result extractor throws {@code SQLException}
     * @throws UnsupportedOperationException if an invoked result extractor returns a {@link ResultSet}
     */
    @Beta
    public <R1, R2> Tuple2<R1, R2> query2ResultSets(final Jdbc.BiResultExtractor<? extends R1> resultExtractor1,
            final Jdbc.BiResultExtractor<? extends R2> resultExtractor2)
            throws IllegalStateException, IllegalArgumentException, SQLException, UnsupportedOperationException {
        assertNotClosed();

        checkArgNotNull(resultExtractor1, cs.resultExtractor1);
        checkArgNotNull(resultExtractor2, cs.resultExtractor2);

        ObjIteratorEx<ResultSet> iter = null;
        final List<Object> owned = JdbcUtil.ownsQueryResult(resultExtractor1) || JdbcUtil.ownsQueryResult(resultExtractor2) ? new ArrayList<>(2) : null;
        final JdbcUtil.ResultCapture beans = JdbcUtil.ResultCapture.forBeans(resultExtractor1, resultExtractor2);
        Throwable primaryFailure = null;

        final var protection = protectInputs();
        try {
            iter = executeForResultSets();

            R1 result1 = null;
            R2 result2 = null;

            if (JdbcUtil.hasNextResultSet(iter)) {
                result1 = extractTupleResult(JdbcUtil.nextResultSet(iter), resultExtractor1, owned, beans);

                if (JdbcUtil.hasNextResultSet(iter)) {
                    result2 = extractTupleResult(JdbcUtil.nextResultSet(iter), resultExtractor2, owned, beans);
                }
            }

            return Tuple.of(result1, result2);
        } catch (final Throwable e) { // NOSONAR - keep any failure primary over cleanup, also an undeclared checked one (Kotlin, sneaky throw)
            primaryFailure = e;
            throw e;
        } finally {
            try (protection) {
                closeAfterExtraction(iter, null, primaryFailure, owned, ResultShape.RESULT_SETS, beans);
            }
        }
    }

    /**
     * Retrieves at most three {@code ResultSets} from a stored procedure or multi-result query.
     *
     * <p>This method is typically used with stored procedures that return multiple result sets.
     * It extracts the first three result sets using the provided extractors.</p>
     *
     * <p>For {@link BiResultExtractor#TO_DATASET} and {@link BiResultExtractor#toList(Class)},
     * the handle ownership rules of {@link #query()} and {@link #list(Class)} apply.
     * {@link BiResultExtractor#toList(BiRowMapper)} and {@link BiResultExtractor#toList(BiRowFilter, BiRowMapper)}
     * also preserve the mapper's cleanup, including handles borrowed by custom getters in a mixed row.
     * Other custom extractors manage their own resources.</p>
     *
     * <p><b>Note:</b> When {@code closeAfterExecution(false)} has been set, any trailing results beyond
     * the three consumed here are drained before this method returns so the statement can be safely
     * reused. With MySQL Connector/J's forward-only, read-only streaming ({@code fetchSize = Integer.MIN_VALUE}),
     * unread rows and trailing results are also read when the statement will be closed after execution.
     * A drain failure propagates after success or if it is the first {@link VirtualMachineError}.
     * Otherwise it is suppressed on the query failure.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Tuple3<List<User>, List<Order>, Summary> results = callableQuery.query3ResultSets(
     *     Jdbc.BiResultExtractor.toList(User.class),
     *     Jdbc.BiResultExtractor.toList(Order.class),
     *     (rs, columnLabels) -> rs.next() ? new Summary(rs.getInt(1), rs.getDouble(2)) : null
     * );
     * }</pre>
     *
     * @param <R1> the type of result extracted from the first {@code ResultSet}
     * @param <R2> the type of result extracted from the second {@code ResultSet}
     * @param <R3> the type of result extracted from the third {@code ResultSet}
     * @param resultExtractor1 the extractor for the first {@code ResultSet}. ResultSet will be closed after extraction.
     * @param resultExtractor2 the extractor for the second {@code ResultSet}. ResultSet will be closed after extraction.
     * @param resultExtractor3 the extractor for the third {@code ResultSet}. ResultSet will be closed after extraction.
     * @return A {@code Tuple3} containing the results from all three ResultSets (may contain {@code null} if ResultSet not available)
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code resultExtractor1}, {@code resultExtractor2}, or {@code resultExtractor3} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the statement, retrieving a result set or its column labels, or draining the remaining results
     *         fails, or a result extractor throws {@code SQLException}
     * @throws UnsupportedOperationException if an invoked result extractor returns a {@link ResultSet}
     */
    @Beta
    public <R1, R2, R3> Tuple3<R1, R2, R3> query3ResultSets(final Jdbc.BiResultExtractor<? extends R1> resultExtractor1,
            final Jdbc.BiResultExtractor<? extends R2> resultExtractor2, final Jdbc.BiResultExtractor<? extends R3> resultExtractor3)
            throws IllegalStateException, IllegalArgumentException, SQLException, UnsupportedOperationException {
        assertNotClosed();

        checkArgNotNull(resultExtractor1, cs.resultExtractor1);
        checkArgNotNull(resultExtractor2, cs.resultExtractor2);
        checkArgNotNull(resultExtractor3, cs.resultExtractor3);

        ObjIteratorEx<ResultSet> iter = null;
        final List<Object> owned = JdbcUtil.ownsQueryResult(resultExtractor1) || JdbcUtil.ownsQueryResult(resultExtractor2)
                || JdbcUtil.ownsQueryResult(resultExtractor3) ? new ArrayList<>(3) : null;
        final JdbcUtil.ResultCapture beans = JdbcUtil.ResultCapture.forBeans(resultExtractor1, resultExtractor2, resultExtractor3);
        Throwable primaryFailure = null;

        final var protection = protectInputs();
        try {
            iter = executeForResultSets();

            R1 result1 = null;
            R2 result2 = null;
            R3 result3 = null;

            if (JdbcUtil.hasNextResultSet(iter)) {
                result1 = extractTupleResult(JdbcUtil.nextResultSet(iter), resultExtractor1, owned, beans);

                if (JdbcUtil.hasNextResultSet(iter)) {
                    result2 = extractTupleResult(JdbcUtil.nextResultSet(iter), resultExtractor2, owned, beans);

                    if (JdbcUtil.hasNextResultSet(iter)) {
                        result3 = extractTupleResult(JdbcUtil.nextResultSet(iter), resultExtractor3, owned, beans);
                    }
                }
            }

            return Tuple.of(result1, result2, result3);
        } catch (final Throwable e) { // NOSONAR - keep any failure primary over cleanup, also an undeclared checked one (Kotlin, sneaky throw)
            primaryFailure = e;
            throw e;
        } finally {
            try (protection) {
                closeAfterExtraction(iter, null, primaryFailure, owned, ResultShape.RESULT_SETS, beans);
            }
        }
    }

    /**
     * Retrieves all {@code ResultSets} and converts them to a list of {@code Dataset}.
     *
     * <p>This method is useful for stored procedures that return multiple result sets.
     * Each result set is converted to a separate Dataset in the returned list.
     * As with {@link #query()}, free any JDBC array or SQLXML handles after use. If a later result
     * or query cleanup fails, the query frees the handles in all undelivered datasets.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Call a stored procedure that returns multiple result sets
     * List<Dataset> allResults = callableQuery.queryAllResultSets();
     * Dataset firstResultSet = allResults.get(0);
     * Dataset secondResultSet = allResults.get(1);
     * }</pre>
     *
     * @return A list of {@code Dataset} objects, one for each ResultSet returned by the query
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the statement, retrieving any of its result sets, or reading one into a {@code Dataset} fails, or
     *         draining the remaining results fails
     * @see #queryAllResultSets(ResultExtractor)
     * @see #streamAllResultSets()
     */
    public List<Dataset> queryAllResultSets() throws IllegalStateException, SQLException {
        return queryAllResultSets(ResultExtractor.TO_DATASET);
    }

    /**
     * Retrieves all {@code ResultSets} and processes them with the specified {@code ResultExtractor}.
     *
     * <p>This method allows custom processing of each result set returned by a stored procedure
     * or multi-result query.</p>
     *
     * <p>For {@link ResultExtractor#TO_DATASET}, the built-in {@code ResultExtractor.toDataset(...)} overloads
     * (including owned {@link Jdbc.RowExtractor}s such as {@link Jdbc.RowExtractor#forType(Class)}),
     * {@link ResultExtractor#toList(Class)}, and {@link ResultExtractor#toList(RowMapper)} /
     * {@link ResultExtractor#toList(RowFilter, RowMapper)} (when using owned row mappers), the handle ownership
     * rules of {@link #query()} and {@link #list(Class)} apply. Other custom extractors manage their own resources.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Extract row counts from all result sets
     * List<Integer> rowCounts = callableQuery.queryAllResultSets(rs -> {
     *     int count = 0;
     *     while (rs.next()) count++;
     *     return count;
     * });
     * }</pre>
     *
     * @param <R> the type of result extracted from each {@code ResultSet}
     * @param resultExtractor the extractor to process each {@code ResultSet}. Each ResultSet will be closed after extraction.
     * @return A list containing the extracted results from all ResultSets
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code resultExtractor} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the statement or retrieving any of its result sets fails, {@code resultExtractor} throws
     *         {@code SQLException}, or draining the remaining results fails
     * @throws UnsupportedOperationException if an invoked result extractor returns a {@link ResultSet}
     * @see #streamAllResultSets(ResultExtractor)
     */
    public <R> List<R> queryAllResultSets(final Jdbc.ResultExtractor<? extends R> resultExtractor)
            throws IllegalStateException, IllegalArgumentException, SQLException, UnsupportedOperationException {
        assertNotClosed();

        checkArgNotNull(resultExtractor, cs.resultExtractor);

        return extractAllResultSets(resultExtractor);
    }

    /**
     * Retrieves all {@code ResultSets} and processes them with the specified {@code BiResultExtractor}.
     *
     * <p>Similar to {@link #queryAllResultSets(ResultExtractor)}, but the extractor also receives
     * the column labels for each result set.</p>
     *
     * <p>For {@link BiResultExtractor#TO_DATASET} and {@link BiResultExtractor#toList(Class)},
     * the handle ownership rules of {@link #query()} and {@link #list(Class)} apply.
     * {@link BiResultExtractor#toList(BiRowMapper)} and {@link BiResultExtractor#toList(BiRowFilter, BiRowMapper)}
     * also preserve the mapper's cleanup, including handles borrowed by custom getters in a mixed row.
     * Other custom extractors manage their own resources.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Extract column metadata (JDBC class names) from all result sets
     * List<Map<String, String>> metadata = callableQuery.queryAllResultSets((rs, labels) -> {
     *     Map<String, String> types = new HashMap<>();
     *     for (String label : labels) {
     *         types.put(label, rs.getMetaData().getColumnClassName(rs.findColumn(label)));
     *     }
     *     return types;
     * });
     * }</pre>
     *
     * @param <R> the type of result extracted from each {@code ResultSet}
     * @param resultExtractor the extractor that receives ResultSet and column labels. Each ResultSet will be closed after extraction.
     * @return A list containing the extracted results from all ResultSets
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code resultExtractor} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the statement or retrieving any of its result sets or their column labels fails,
     *         {@code resultExtractor} throws {@code SQLException}, or draining the remaining results fails
     * @throws UnsupportedOperationException if an invoked result extractor returns a {@link ResultSet}
     * @see #streamAllResultSets(BiResultExtractor)
     */
    public <R> List<R> queryAllResultSets(final Jdbc.BiResultExtractor<? extends R> resultExtractor)
            throws IllegalStateException, IllegalArgumentException, SQLException, UnsupportedOperationException {
        assertNotClosed();

        checkArgNotNull(resultExtractor, cs.resultExtractor);

        return extractAllResultSets(asResultExtractor(resultExtractor));
    }

    private <R> List<R> extractAllResultSets(final ResultExtractor<? extends R> extractor) throws SQLException {
        ObjIteratorEx<ResultSet> iter = null;
        List<R> result = null;
        final JdbcUtil.ResultCapture beans = JdbcUtil.ResultCapture.forBeans(extractor);
        Throwable primaryFailure = null;

        final var protection = protectInputs();
        try {
            iter = executeForResultSets();
            result = new ArrayList<>();

            while (JdbcUtil.hasNextResultSet(iter)) {
                result.add(JdbcUtil.extractAndCloseResultSet(JdbcUtil.nextResultSet(iter), extractor, beans));
            }

            return result;
        } catch (final Throwable e) { // NOSONAR - keep any failure primary over cleanup, also an undeclared checked one (Kotlin, sneaky throw)
            primaryFailure = e;
            throw e;
        } finally {
            try (protection) {
                closeAfterExtraction(iter, null, primaryFailure, result, ResultShape.forExtractor(extractor, true), beans);
            }
        }
    }

    final void closeAfterExtraction(final ObjIteratorEx<ResultSet> iter, final Map<?, ?> outputs, final Throwable primaryFailure, final Object result,
            final ResultShape shape) {
        closeAfterExtraction(iter, outputs, primaryFailure, result, shape, null);
    }

    // The shape of a bean list says nothing about the handles in it. Its mapper has reported them to the capture instead.
    final void closeAfterExtraction(final ObjIteratorEx<ResultSet> iter, final Map<?, ?> outputs, final Throwable primaryFailure, final Object result,
            final ResultShape shape, final JdbcUtil.ResultCapture beans) {
        final boolean holdsOutputs = outputs != null || beans != null || result != null && shape != ResultShape.OTHER;

        if (primaryFailure != null) {
            // A read failure is known before the close. Releasing the undelivered handles after the close freed them
            // through a statement and connection that were already closed or, for a DataSource query, back in the pool
            // (where another thread may have borrowed it). Release them first; the close runs in finally, so a failed
            // release, even a VirtualMachineError from free(), cannot leave the statement or connection open.
            Throwable failure = primaryFailure;
            try {
                if (holdsOutputs) {
                    // One call, so that a handle shared by an OUT value and a result row is freed only once.
                    JdbcUtil.releaseUndeliveredOutputs(outputs == null ? List.of() : outputs.values(), primaryFailure, result, shape, beans);
                }
            } catch (final Throwable releaseFailure) { // NOSONAR - only a VM error that took precedence over primaryFailure
                failure = releaseFailure;
                throw releaseFailure;
            } finally {
                // A VM error raised by the release stays primary: the close suppresses its own failures on it.
                closeAllResultsAndQueryIfAllowed(iter, failure);
            }
            return;
        }

        // Without a read failure, ownership transfers only after the result and query finish closing.
        // If closing or draining iter fails, release undelivered handles right away while stmt and any
        // pooled DataSource connection are still open, matching closeAfterSingleRead.
        Throwable failure = closeAllResults(iter, null);
        boolean released = false;

        if (failure != null && holdsOutputs) {
            released = true;
            try {
                JdbcUtil.releaseUndeliveredOutputs(outputs == null ? List.of() : outputs.values(), failure, result, shape, beans);
            } catch (final Throwable releaseFailure) { // NOSONAR - only a VM error that took precedence; the query close still runs
                failure = releaseFailure;
            }
        }

        try {
            closeAfterExecutionIfAllowed(failure);
        } catch (final Throwable closeFailure) { // NOSONAR - the query already merged any earlier failure
            failure = closeFailure;
        }

        if (!released && failure != null && holdsOutputs) {
            JdbcUtil.releaseUndeliveredOutputs(outputs == null ? List.of() : outputs.values(), failure, result, shape, beans);
        }
        if (failure != null) {
            throw JdbcFailures.rethrow(failure);
        }
        if (beans != null) {
            beans.deliverBeans();
        }
    }

    // Preserve ownership when adapting built-in extractors. TO_DATASET reads its own metadata,
    // so building a second list of labels would duplicate the driver's work.
    @SuppressWarnings("unchecked")
    static <R> ResultExtractor<R> asResultExtractor(final BiResultExtractor<? extends R> extractor) {
        if (extractor == BiResultExtractor.TO_DATASET) {
            return (ResultExtractor<R>) ResultExtractor.TO_DATASET;
        }
        if (extractor instanceof final Jdbc.BiListReader<? extends R> reader) {
            return Jdbc.asListReader(reader, true);
        }
        if (extractor instanceof Jdbc.OwnedBiDatasetExtractor) {
            return (ResultExtractor<R>) (Jdbc.OwnedDatasetExtractor) rs -> (Dataset) extractor.apply(rs, JdbcUtil.getColumnLabels(rs));
        }
        if (extractor instanceof Jdbc.SingleColumn) {
            return (Jdbc.SingleColumnOwnedResultExtractor<R>) rs -> extractor.apply(rs, JdbcUtil.getColumnLabels(rs));
        }
        if (extractor instanceof Jdbc.OwnedBiResultExtractor<?>) {
            return (Jdbc.OwnedResultExtractor<R>) rs -> extractor.apply(rs, JdbcUtil.getColumnLabels(rs));
        }
        return rs -> extractor.apply(rs, JdbcUtil.getColumnLabels(rs));
    }

    @SuppressWarnings("unchecked")
    static <R> R extractTupleResult(final ResultSet rs, final BiResultExtractor<? extends R> extractor, final List<Object> owned,
            final JdbcUtil.ResultCapture beans) throws SQLException {
        final R result;
        try (var scope = JdbcUtil.HandleProtection.collectBeans(beans, extractor)) {
            result = extractor == BiResultExtractor.TO_DATASET ? (R) JdbcUtil.extractData(rs, true) : JdbcUtil.extractAndCloseResultSet(rs, extractor);
        }
        if (JdbcUtil.ownsQueryResult(extractor)) {
            // Each tuple component can have a different extractor. Keep just one reference
            // per component and leave the result returned to the caller unchanged.
            owned.add(extractor instanceof Jdbc.SingleColumn && result instanceof final List<?> cells ? new JdbcUtil.ScalarCells(cells) : result);
        }
        return result;
    }

    /**
     * Executes a query and applies a function to the resulting {@code Dataset}.
     *
     * <p>This method combines query execution with result transformation in a single operation,
     * useful for chaining operations on the query result.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Calculate average from query result
     * Double average = preparedQuery.queryThenApply(dataset ->
     *     dataset.<Number>stream("amount").mapToDouble(Number::doubleValue).average().orElse(0.0)
     * );
     * }</pre>
     *
     * @param <R> the type of result produced by the transformation function
     * @param <E> the type of exception that may be thrown by the function
     * @param func the function to apply to the {@code Dataset} resulting from the query
     * @return The result produced by applying the function to the {@code Dataset}
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code func} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query or reading the result set into the {@code Dataset} fails; also if closing a consumed result
     *         set fails
     * @throws E if the function throws an exception
     */
    @Beta
    public <R, E extends Exception> R queryThenApply(final Throwables.Function<? super Dataset, ? extends R, E> func)
            throws IllegalStateException, IllegalArgumentException, SQLException, E {
        assertNotClosed();

        checkArgNotNull(func, cs.func);

        return func.apply(query());
    }

    /**
     * Executes a query and applies a function to the resulting {@code Dataset}, using the specified entity class.
     *
     * <p>Similar to {@link #queryThenApply(Throwables.Function)}, but uses an entity class
     * for better type-aware column mapping in the Dataset.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process User entities from query
     * List<String> names = preparedQuery.queryThenApply(User.class, dataset ->
     *     dataset.<String>stream("name").toList()
     * );
     * }</pre>
     *
     * @param <R> the type of result produced by the transformation function
     * @param <E> the type of exception that may be thrown by the function
     * @param entityClassForExtractor the class used to provide metadata for column mapping
     * @param func the function to apply to the {@code Dataset} resulting from the query
     * @return The result produced by applying the function to the {@code Dataset}
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code entityClassForExtractor} is {@code null}, is not a bean/entity class, or is a bean class with
     *         invalid property metadata, or if {@code func} is {@code null}; this query is closed before the exception is thrown (and before
     *         the statement runs), also when {@code closeAfterExecution(false)} is set
     * @throws SQLException if executing the query or reading the result set into the {@code Dataset} fails; also if closing a consumed result
     *         set fails
     * @throws E if the function throws an exception
     * @see Jdbc.ResultExtractor#toDataset(Class)
     */
    @Beta
    public <R, E extends Exception> R queryThenApply(final Class<?> entityClassForExtractor, final Throwables.Function<? super Dataset, ? extends R, E> func)
            throws IllegalStateException, IllegalArgumentException, SQLException, E {
        assertNotClosed();

        checkArgNotNull(entityClassForExtractor, cs.entityClassForExtractor);
        checkArgNotNull(func, cs.func);

        return func.apply(query(entityClassForExtractor));
    }

    /**
     * Executes a query and applies a consumer action to the resulting {@code Dataset}.
     *
     * <p>This method is useful when you need to perform side effects with the query results
     * without returning a value.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Print all results
     * preparedQuery.queryThenAccept(dataset ->
     *     dataset.forEach(row -> System.out.println(row))
     * );
     * }</pre>
     *
     * @param <E> the type of exception that may be thrown by the consumer
     * @param consumer the consumer to apply to the {@code Dataset} resulting from the query
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code consumer} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query or reading the result set into the {@code Dataset} fails; also if closing a consumed result
     *         set fails
     * @throws E if the {@code consumer} action throws an exception
     */
    @Beta
    public <E extends Exception> void queryThenAccept(final Throwables.Consumer<? super Dataset, E> consumer)
            throws IllegalStateException, IllegalArgumentException, SQLException, E {
        assertNotClosed();

        checkArgNotNull(consumer, cs.consumer);

        consumer.accept(query());
    }

    /**
     * Executes a query and applies a consumer action to the resulting {@code Dataset}, using the specified entity class.
     *
     * <p>Similar to {@link #queryThenAccept(Throwables.Consumer)}, but uses an entity class
     * for better type-aware column mapping in the Dataset.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process User entities and save to file
     * preparedQuery.queryThenAccept(User.class, dataset -> {
     *     try (Writer writer = new FileWriter("users.csv")) {
     *         dataset.toCsv(writer);
     *     }
     * });
     * }</pre>
     *
     * @param <E> the type of exception that may be thrown by the consumer
     * @param entityClassForExtractor the class used to provide metadata for column mapping
     * @param consumer the consumer to apply to the {@code Dataset} resulting from the query
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code entityClassForExtractor} is {@code null}, is not a bean/entity class, or is a bean class with
     *         invalid property metadata, or if {@code consumer} is {@code null}; this query is closed before the exception is thrown (and
     *         before the statement runs), also when {@code closeAfterExecution(false)} is set
     * @throws SQLException if executing the query or reading the result set into the {@code Dataset} fails; also if closing a consumed result
     *         set fails
     * @throws E if the {@code consumer} action throws an exception
     * @see Jdbc.ResultExtractor#toDataset(Class)
     */
    @Beta
    public <E extends Exception> void queryThenAccept(final Class<?> entityClassForExtractor, final Throwables.Consumer<? super Dataset, E> consumer)
            throws IllegalStateException, IllegalArgumentException, SQLException, E {
        assertNotClosed();

        checkArgNotNull(entityClassForExtractor, cs.entityClassForExtractor);
        checkArgNotNull(consumer, cs.consumer);

        consumer.accept(query(entityClassForExtractor));
    }

    /**
     * Executes a query and returns an {@code Optional} containing a map of column names to values
     * if exactly one record is found.
     *
     * <p>If the query returns no rows, the result is an empty {@code Optional}. If the query returns
     * more than one row, {@link DuplicateResultException} is thrown.</p>
     *
     * <p>Free JDBC arrays or SQLXML handles in a returned row after use. The query releases handles
     * if a duplicate, cursor error or close failure prevents the row from being returned.</p>
     *
     * <p><b>Terminology:</b> across this class the words <i>first</i>, <i>single</i>, <i>onlyOne</i> and
     * <i>unique</i> pick the row/value returned. {@code findFirst}/{@code queryForSingle*} return the
     * <i>first</i> matching row/value and silently ignore any extra rows; {@code findOnlyOne}/{@code queryForUnique*}
     * require <i>at most one</i> match and throw {@link DuplicateResultException} when more than one row is found.
     * The {@code find*} methods return whole rows/entities, whereas the {@code queryFor*} methods return a single
     * column value.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Find exactly one user by ID
     * Optional<Map<String, Object>> user = preparedQuery
     *     .setLong(1, userId)
     *     .findOnlyOne();
     *
     * user.ifPresent(u -> System.out.println("Found user: " + u.get("name")));
     * }</pre>
     *
     * @return An {@code Optional} containing a map of column names to values if exactly one record is found, otherwise empty
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query, reading the first row, or advancing to check for a second row fails; also if closing a
     *         consumed result set fails
     * @throws DuplicateResultException if the query finds more than one record
     * @see #queryForUniqueValue(Class)
     * @see #queryForUniqueNonNull(Class)
     */
    public Optional<Map<String, Object>> findOnlyOne() throws IllegalStateException, SQLException, DuplicateResultException {
        return findOnlyOne(Jdbc.BiRowMapper.TO_MAP);
    }

    /**
     * Executes a query and returns an {@code Optional} containing a single result of the specified type if exactly one record is found.
     *
     * <p>This method maps the single result row to an instance of the specified class using
     * reflection-based mapping.</p>
     * <p>For scalar, array, list and map rows, handle ownership follows {@link #findOnlyOne()}. A scalar
     * {@code Blob}, {@code Clob} or {@code Object} target can also return a LOB handle: free it after use.
     * The query frees it if a duplicate, cursor error or close failure prevents its delivery.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Find exactly one user by email
     * Optional<User> user = preparedQuery
     *     .setString(1, email)
     *     .findOnlyOne(User.class);
     *
     * User foundUser = user.orElseThrow(() -> new NotFoundException("User not found"));
     * }</pre>
     *
     * @param <T> the type of entity to be retrieved from the result set
     * @param targetType the class to map the result row to
     * @return An {@code Optional} containing the mapped object if exactly one record is found, otherwise empty
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code targetType} is {@code null} or is a bean class with invalid property metadata (this query is
     *         then closed before the statement runs, also when {@code closeAfterExecution(false)} is set); also, once a row is found, if
     *         the row has an unmapped bean column or a scalar target has other than one column
     * @throws SQLException if executing the query, reading the column labels or values of the first row, or advancing to check for a second row
     *         fails; also if closing a consumed result set fails
     * @throws DuplicateResultException if the query finds more than one record
     * @throws NullPointerException if exactly one row is found and the mapped object is {@code null}
     * @see #queryForUniqueValue(Class)
     * @see #queryForUniqueNonNull(Class)
     */
    public <T> Optional<T> findOnlyOne(final Class<? extends T> targetType)
            throws IllegalStateException, IllegalArgumentException, SQLException, DuplicateResultException, NullPointerException {
        return Optional.ofNullable(findOnlyOneOrNull(targetType));
    }

    /**
     * Executes a query and returns an {@code Optional} containing a single result extracted by the specified {@code RowMapper} if exactly one record is found.
     *
     * <p>With {@link Jdbc.Columns.ColumnOne#GET_BLOB}, {@link Jdbc.Columns.ColumnOne#GET_CLOB},
     * {@link Jdbc.Columns.ColumnOne#GET_OBJECT} or {@link Jdbc.Columns.ColumnOne#get(Class)}, the query
     * releases undelivered handles on failure. Free returned arrays, LOBs and SQLXML after use and close
     * returned result sets. Explicit {@link Jdbc.Columns.ColumnOne#get(Type)} handlers and custom mappers
     * manage their own resources until delivery. Getter-based array, collection and map mappers release the handles
     * they own if a row cannot be completed. For mapper-created arrays, lists and maps, the query also releases
     * those handles if a later failure prevents delivery. A supplied container keeps its values with its supplier.
     * Borrowed handles remain with the getter even in a mixed row. See {@link Jdbc.RowMapper#toArray(Jdbc.ColumnGetter)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Custom mapping for a single result
     * Optional<UserSummary> summary = preparedQuery
     *     .setLong(1, userId)
     *     .findOnlyOne(rs -> new UserSummary(
     *         rs.getString("name"),
     *         rs.getInt("post_count")
     *     ));
     * }</pre>
     *
     * @param <T> the type of entity to be retrieved from the result set
     * @param rowMapper the {@code RowMapper} used to map the result set to the result object
     * @return An {@code Optional} containing the mapped object if exactly one record is found, otherwise empty
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query or advancing to the first or a second row fails, or {@code rowMapper} throws {@code
     *         SQLException}; also if closing a consumed result set fails
     * @throws DuplicateResultException if the query finds more than one record
     * @throws NullPointerException if exactly one row is found and the mapped object is {@code null}
     */
    public <T> Optional<T> findOnlyOne(final Jdbc.RowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException, DuplicateResultException, NullPointerException {
        return Optional.ofNullable(findOnlyOneOrNull(rowMapper));
    }

    /**
     * Executes a query and returns an {@code Optional} containing a single result extracted by the specified {@code BiRowMapper} if exactly one record is found.
     *
     * <p>Similar to {@link #findOnlyOne(Jdbc.RowMapper)}, but the mapper also receives the column labels.</p>
     * <p>Built-in scalar, array, list and map mappers follow the handle ownership rules of
     * {@link #findOnlyOne()}. Custom mappers manage their own resources.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Map with column labels awareness
     * Optional<CustomObject> result = preparedQuery
     *     .setLong(1, id)
     *     .findOnlyOne((rs, labels) -> {
     *         CustomObject obj = new CustomObject();
     *         for (String label : labels) {
     *             obj.setProperty(label, rs.getObject(label));
     *         }
     *         return obj;
     *     });
     * }</pre>
     *
     * @param <T> the type of entity to be retrieved from the result set
     * @param rowMapper the {@code BiRowMapper} used to map the result set to the result object
     * @return An {@code Optional} containing the mapped object if exactly one record is found, otherwise empty
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query, advancing to the first or a second row, or reading the column labels fails, or
     *         {@code rowMapper} throws {@code SQLException}; also if closing a consumed result set fails
     * @throws DuplicateResultException if the query finds more than one record
     * @throws NullPointerException if exactly one row is found and the mapped object is {@code null}
     */
    public <T> Optional<T> findOnlyOne(final Jdbc.BiRowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException, DuplicateResultException, NullPointerException {
        return Optional.ofNullable(findOnlyOneOrNull(rowMapper));
    }

    /**
     * Executes a query and returns a single result as a {@code Map<String, Object>} if exactly one record is found.
     *
     * <p>Similar to {@link #findOnlyOne()}, but returns {@code null} instead of an empty Optional when no record is found.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, Object> user = preparedQuery
     *     .setLong(1, userId)
     *     .findOnlyOneOrNull();
     *
     * if (user != null) {
     *     System.out.println("Found user: " + user.get("name"));
     * }
     * }</pre>
     *
     * @return A {@code Map<String, Object>} containing the result if exactly one record is found, otherwise {@code null}
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query, reading the first row, or advancing to check for a second row fails; also if closing a
     *         consumed result set fails
     * @throws DuplicateResultException if the query finds more than one record
     */
    public Map<String, Object> findOnlyOneOrNull() throws IllegalStateException, SQLException, DuplicateResultException {
        return findOnlyOneOrNull(Jdbc.BiRowMapper.TO_MAP);
    }

    /**
     * Executes a query and returns a single result of the specified type if exactly one record is found.
     *
     * <p>Similar to {@link #findOnlyOne(Class)}, but returns {@code null} instead of an empty Optional when no record is found.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = preparedQuery
     *     .setString(1, email)
     *     .findOnlyOneOrNull(User.class);
     *
     * if (user == null) {
     *     throw new NotFoundException("User not found");
     * }
     * }</pre>
     *
     * @param <T> the type of entity to be retrieved from the result set
     * @param targetType the class to map the result row to
     * @return The mapped object if exactly one record is found, otherwise {@code null}
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code targetType} is {@code null} or is a bean class with invalid property metadata (this query is
     *         then closed before the statement runs, also when {@code closeAfterExecution(false)} is set); also, once a row is found, if
     *         the row has an unmapped bean column or a scalar target has other than one column
     * @throws SQLException if executing the query, reading the column labels or values of the first row, or advancing to check for a second row
     *         fails; also if closing a consumed result set fails
     * @throws DuplicateResultException if the query finds more than one record
     * @throws NullPointerException if exactly one row is found and the mapped object is {@code null}
     */
    public <T> T findOnlyOneOrNull(final Class<? extends T> targetType)
            throws IllegalStateException, IllegalArgumentException, SQLException, DuplicateResultException, NullPointerException {
        assertNotClosed();
        checkArgNotNull(targetType, cs.targetType);

        return findOnlyOneOrNull(rowMapperOrClose(targetType));
    }

    /**
     * Executes a query and returns a single result extracted by the specified {@code RowMapper} if exactly one record is found.
     *
     * <p>Similar to {@link #findOnlyOne(Jdbc.RowMapper)}, but returns {@code null} instead of an empty Optional when no record is found.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * UserDTO user = preparedQuery
     *     .setLong(1, userId)
     *     .findOnlyOneOrNull(rs -> new UserDTO(
     *         rs.getLong("id"),
     *         rs.getString("username")
     *     ));
     * }</pre>
     *
     * @param <T> the type of entity to be retrieved from the result set
     * @param rowMapper the {@code RowMapper} used to map the result set to the result object
     * @return The mapped object if exactly one record is found, otherwise {@code null}
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query or advancing to the first or a second row fails, or {@code rowMapper} throws {@code
     *         SQLException}; also if closing a consumed result set fails
     * @throws DuplicateResultException if the query finds more than one record
     * @throws NullPointerException if exactly one row is found and the mapped object is {@code null}
     */
    public <T> T findOnlyOneOrNull(final Jdbc.RowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException, DuplicateResultException, NullPointerException {
        assertNotClosed();

        checkArgNotNull(rowMapper, cs.rowMapper);

        return readMappedRow(Jdbc.RowFilter.ALWAYS_TRUE, rowMapper, true);
    }

    /**
     * Executes a query and returns a single result extracted by the specified {@code BiRowMapper} if exactly one record is found.
     *
     * <p>Similar to {@link #findOnlyOne(Jdbc.BiRowMapper)}, but returns {@code null} instead of an empty Optional when no record is found.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * CustomResult result = preparedQuery
     *     .setLong(1, id)
     *     .findOnlyOneOrNull((rs, labels) -> {
     *         // Custom mapping with column labels
     *         return new CustomResult(rs, labels);
     *     });
     * }</pre>
     *
     * @param <T> the type of entity to be retrieved from the result set
     * @param rowMapper the {@code BiRowMapper} used to map the result set to the result object
     * @return The mapped object if exactly one record is found, otherwise {@code null}
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query, advancing to the first or a second row, or reading the column labels fails, or
     *         {@code rowMapper} throws {@code SQLException}; also if closing a consumed result set fails
     * @throws DuplicateResultException if the query finds more than one record
     * @throws NullPointerException if exactly one row is found and the mapped object is {@code null}
     */
    public <T> T findOnlyOneOrNull(final Jdbc.BiRowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException, DuplicateResultException, NullPointerException {
        assertNotClosed();

        checkArgNotNull(rowMapper, cs.rowMapper);

        return readMappedRow(Jdbc.BiRowFilter.ALWAYS_TRUE, rowMapper, true);
    }

    /**
     * Executes a query and returns the first result as an {@code Optional} containing a {@code Map<String, Object>}.
     *
     * <p>Unlike {@link #findOnlyOne()}, this method doesn't throw an exception if multiple rows are found;
     * it simply returns the first row.</p>
     *
     * <p>Free JDBC arrays or SQLXML handles in a returned row after use. The query releases handles
     * if a cursor error or close failure prevents the row from being returned.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get the first matching user
     * Optional<Map<String, Object>> firstUser = preparedQuery
     *     .setString(1, "active")
     *     .findFirst();
     *
     * firstUser.ifPresent(user -> System.out.println("First user: " + user.get("name")));
     * }</pre>
     *
     * <p><b>Note:</b> The underlying statement will be closed after execution unless
     * {@link #closeAfterExecution(boolean)} has been set to {@code false}.</p>
     *
     * @return An {@code Optional} containing the first result as a map, or empty if no result is found
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first row fails; also if closing a consumed result set fails
     */
    public Optional<Map<String, Object>> findFirst() throws IllegalStateException, SQLException {
        return findFirst(Jdbc.BiRowMapper.TO_MAP);
    }

    /**
     * Executes a query and returns the first result as an {@code Optional} containing an object of the specified type.
     *
     * <p>This method maps the first result row to an instance of the specified class.</p>
     * <p>For scalar, array, list and map rows, handle ownership follows {@link #findFirst()}. A scalar
     * {@code Blob}, {@code Clob} or {@code Object} target can also return a LOB handle: free it after use.
     * The query frees it if a close failure prevents its delivery.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get the first active user
     * Optional<User> firstUser = preparedQuery
     *     .setString(1, "active")
     *     .findFirst(User.class);
     *
     * firstUser.ifPresent(user -> System.out.println("First active user: " + user.getName()));
     * }</pre>
     *
     * @param <T> the type of entity to be retrieved from the result set
     * @param targetType the class to map the result row to
     * @return An {@code Optional} containing the first result, or empty if no result is found
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code targetType} is {@code null} or is a bean class with invalid property metadata (this query is
     *         then closed before the statement runs, also when {@code closeAfterExecution(false)} is set); also, once a row is found, if
     *         the row has an unmapped bean column or a scalar target has other than one column
     * @throws SQLException if executing the query or reading the column labels or values of the first row fails; also if closing a consumed
     *         result set fails
     * @throws NullPointerException if the mapped object for the found row is {@code null}
     */
    public <T> Optional<T> findFirst(final Class<? extends T> targetType)
            throws IllegalStateException, IllegalArgumentException, SQLException, NullPointerException {
        return Optional.ofNullable(findFirstOrNull(targetType));
    }

    /**
     * Executes a query and returns the first result as an {@code Optional} containing an object extracted by the specified {@code RowMapper}.
     *
     * <p>With {@link Jdbc.Columns.ColumnOne#GET_BLOB}, {@link Jdbc.Columns.ColumnOne#GET_CLOB},
     * {@link Jdbc.Columns.ColumnOne#GET_OBJECT} or {@link Jdbc.Columns.ColumnOne#get(Class)}, the query
     * releases undelivered handles on failure. Free returned arrays, LOBs and SQLXML after use and close
     * returned result sets. Explicit {@link Jdbc.Columns.ColumnOne#get(Type)} handlers and custom mappers
     * manage their own resources until delivery. Getter-based array, collection and map mappers release the handles
     * they own if a row cannot be completed. For mapper-created arrays, lists and maps, the query also releases
     * those handles if a later failure prevents delivery. A supplied container keeps its values with its supplier.
     * Borrowed handles remain with the getter even in a mixed row. See {@link Jdbc.RowMapper#toArray(Jdbc.ColumnGetter)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Custom mapping for the first result
     * Optional<String> firstName = preparedQuery
     *     .setString(1, "active")
     *     .findFirst(rs -> rs.getString("first_name") + " " + rs.getString("last_name"));
     * }</pre>
     *
     * @param <T> the type of entity to be retrieved from the result set
     * @param rowMapper the {@code RowMapper} used to map the result set to an object
     * @return An {@code Optional} containing the first result, or empty if no result is found
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query or advancing to the first row fails, or {@code rowMapper} throws {@code SQLException}; also
     *         if closing a consumed result set fails
     * @throws NullPointerException if the mapped object for the found row is {@code null}
     */
    public <T> Optional<T> findFirst(final Jdbc.RowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException, NullPointerException {
        return Optional.ofNullable(findFirstOrNull(rowMapper));
    }

    /**
     * Executes a query with the specified {@code RowFilter} and {@code RowMapper}, and returns the first matching result as an {@code Optional}.
     *
     * <p>This method filters rows and maps the first matching row.
     * Handle ownership follows {@link #findFirst(Jdbc.RowMapper)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Find first premium user
     * Optional<User> firstPremium = preparedQuery
     *     .findFirst(
     *         rs -> rs.getBoolean("is_premium"),
     *         rs -> new User(rs.getLong("id"), rs.getString("name"))
     *     );
     * }</pre>
     *
     * @param <T> the type of entity to be retrieved from the result set
     * @param rowFilter the {@code RowFilter} used to filter the rows in the result set
     * @param rowMapper the {@code RowMapper} used to map the result set to an object
     * @return An {@code Optional} containing the first matching result, or empty if no match is found
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query or advancing through the rows fails, or {@code rowFilter} or {@code rowMapper} throws {@code
     *         SQLException}; also if closing a consumed result set fails
     * @throws NullPointerException if the mapped object for the first matching row is {@code null}
     * @deprecated Use {@code stream(RowFilter, RowMapper).findFirst()} in try-with-resources instead
     */
    @Deprecated
    public <T> Optional<T> findFirst(final Jdbc.RowFilter rowFilter, final Jdbc.RowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException, NullPointerException {
        return Optional.ofNullable(findFirstOrNull(rowFilter, rowMapper));
    }

    /**
     * Executes a query and returns the first result as an {@code Optional} containing an object extracted by the specified {@code BiRowMapper}.
     *
     * <p>Similar to {@link #findFirst(Jdbc.RowMapper)}, but the mapper also receives the column labels.</p>
     * <p>Built-in scalar, array, list and map mappers follow the handle ownership rules of
     * {@link #findFirst()}. Custom mappers manage their own resources.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Map first result with column awareness
     * Optional<Map<String, Object>> first = preparedQuery
     *     .findFirst((rs, labels) -> {
     *         Map<String, Object> row = new HashMap<>();
     *         for (String label : labels) {
     *             row.put(label.toLowerCase(), rs.getObject(label));
     *         }
     *         return row;
     *     });
     * }</pre>
     *
     * @param <T> the type of entity to be retrieved from the result set
     * @param rowMapper the {@code BiRowMapper} used to map the result set to an object
     * @return An {@code Optional} containing the first result, or empty if no result is found
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query, advancing to the first row or reading the column labels fails, or {@code rowMapper} throws
     *         {@code SQLException}; also if closing a consumed result set fails
     * @throws NullPointerException if the mapped object for the found row is {@code null}
     */
    public <T> Optional<T> findFirst(final Jdbc.BiRowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException, NullPointerException {
        return Optional.ofNullable(findFirstOrNull(rowMapper));
    }

    /**
     * Executes a query with the specified {@code BiRowFilter} and {@code BiRowMapper}, and returns the first matching result as an {@code Optional}.
     *
     * <p>This method filters rows using column labels and maps the first matching row.
     * Handle ownership follows {@link #findFirst(Jdbc.BiRowMapper)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Find first row where the "role" column contains "admin"
     * Optional<User> firstAdmin = preparedQuery
     *     .findFirst(
     *         (rs, labels) -> rs.getString("role").contains("admin"),
     *         (rs, labels) -> new User(rs)
     *     );
     * }</pre>
     *
     * @param <T> the type of entity to be retrieved from the result set
     * @param rowFilter the {@code BiRowFilter} used to filter the rows in the result set
     * @param rowMapper the {@code BiRowMapper} used to map the result set to an object
     * @return An {@code Optional} containing the first matching result, or empty if no match is found
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query, reading the column labels, or advancing through the rows fails, or {@code rowFilter} or
     *         {@code rowMapper} throws {@code SQLException}; also if closing a consumed result set fails
     * @throws NullPointerException if the mapped object for the first matching row is {@code null}
     * @deprecated Use {@code stream(BiRowFilter, BiRowMapper).findFirst()} in try-with-resources instead
     */
    @Deprecated
    public <T> Optional<T> findFirst(final Jdbc.BiRowFilter rowFilter, final Jdbc.BiRowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException, NullPointerException {
        return Optional.ofNullable(findFirstOrNull(rowFilter, rowMapper));
    }

    /**
     * Executes a query and returns the first result as a {@code Map<String, Object>}.
     *
     * <p>Similar to {@link #findFirst()}, but returns {@code null} instead of an empty Optional when no result is found.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, Object> firstRow = preparedQuery.findFirstOrNull();
     * if (firstRow != null) {
     *     System.out.println("Found: " + firstRow);
     * }
     * }</pre>
     *
     * @return A {@code Map<String, Object>} containing the first result, or {@code null} if no result is found
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first row fails; also if closing a consumed result set fails
     */
    public Map<String, Object> findFirstOrNull() throws IllegalStateException, SQLException {
        return findFirstOrNull(Jdbc.BiRowMapper.TO_MAP);
    }

    /**
     * Executes a query and returns the first result of the specified type.
     *
     * <p>Similar to {@link #findFirst(Class)}, but returns {@code null} instead of an empty Optional when no result is found.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User firstUser = preparedQuery
     *     .setString(1, "active")
     *     .findFirstOrNull(User.class);
     *
     * if (firstUser != null) {
     *     processUser(firstUser);
     * }
     * }</pre>
     *
     * @param <T> the type of entity to be retrieved from the result set
     * @param targetType the class to map the result row to
     * @return The first result mapped to the specified type, or {@code null} if no result is found
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code targetType} is {@code null} or is a bean class with invalid property metadata (this query is
     *         then closed before the statement runs, also when {@code closeAfterExecution(false)} is set); also, once a row is found, if
     *         the row has an unmapped bean column or a scalar target has other than one column
     * @throws SQLException if executing the query or reading the column labels or values of the first row fails; also if closing a consumed
     *         result set fails
     * @throws NullPointerException if the mapped object for the found row is {@code null}
     */
    public <T> T findFirstOrNull(final Class<? extends T> targetType)
            throws IllegalStateException, IllegalArgumentException, SQLException, NullPointerException {
        assertNotClosed();
        checkArgNotNull(targetType, cs.targetType);

        return findFirstOrNull(rowMapperOrClose(targetType));
    }

    /**
     * Executes a query and returns the first result extracted by the specified {@code RowMapper}.
     *
     * <p>Similar to {@link #findFirst(Jdbc.RowMapper)}, but returns {@code null} instead of an empty Optional when no result is found.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String name = preparedQuery
     *     .setLong(1, userId)
     *     .findFirstOrNull(rs -> rs.getString("name"));
     * }</pre>
     *
     * @param <T> the type of entity to be retrieved from the result set
     * @param rowMapper the {@code RowMapper} used to map the result set to an object
     * @return The first result mapped by the rowMapper, or {@code null} if no result is found
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query or advancing to the first row fails, or {@code rowMapper} throws {@code SQLException}; also
     *         if closing a consumed result set fails
     * @throws NullPointerException if the mapped object for the found row is {@code null}
     */
    public <T> T findFirstOrNull(final Jdbc.RowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException, NullPointerException {
        assertNotClosed();

        checkArgNotNull(rowMapper, cs.rowMapper);

        return readMappedRow(Jdbc.RowFilter.ALWAYS_TRUE, rowMapper, false);
    }

    /**
     * Executes a query with filtering and returns the first matching result extracted by the specified {@code RowMapper}.
     *
     * <p>This method applies the filter to each row and returns the first row that matches.
     * Handle ownership follows {@link #findFirst(Jdbc.RowMapper)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User firstActiveUser = preparedQuery
     *     .findFirstOrNull(
     *         rs -> rs.getString("status").equals("ACTIVE"),
     *         rs -> new User(rs.getLong("id"), rs.getString("name"))
     *     );
     * }</pre>
     *
     * @param <T> the type of entity to be retrieved from the result set
     * @param rowFilter the {@code RowFilter} used to filter rows
     * @param rowMapper the {@code RowMapper} used to map the result set to an object
     * @return The first matching result, or {@code null} if no match is found
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query or advancing through the rows fails, or {@code rowFilter} or {@code rowMapper} throws {@code
     *         SQLException}; also if closing a consumed result set fails
     * @throws NullPointerException if the mapped object for the first matching row is {@code null}
     * @deprecated Use {@code stream(RowFilter, RowMapper).findFirst().orElseNull()} in try-with-resources instead
     */
    @Deprecated
    public <T> T findFirstOrNull(final Jdbc.RowFilter rowFilter, final Jdbc.RowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException, NullPointerException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);
        checkArgNotNull(rowMapper, cs.rowMapper);

        return readMappedRow(rowFilter, rowMapper, false);
    }

    /**
     * Executes a query and returns the first result extracted by the specified {@code BiRowMapper}.
     *
     * <p>Similar to {@link #findFirst(Jdbc.BiRowMapper)}, but returns {@code null} instead of an empty Optional when no result is found.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * CustomObject first = preparedQuery
     *     .findFirstOrNull((rs, labels) -> {
     *         CustomObject obj = new CustomObject();
     *         obj.populateFrom(rs, labels);
     *         return obj;
     *     });
     * }</pre>
     *
     * @param <T> the type of entity to be retrieved from the result set
     * @param rowMapper the {@code BiRowMapper} used to map the result set to an object
     * @return The first result mapped by the rowMapper, or {@code null} if no result is found
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query, advancing to the first row or reading the column labels fails, or {@code rowMapper} throws
     *         {@code SQLException}; also if closing a consumed result set fails
     * @throws NullPointerException if the mapped object for the found row is {@code null}
     */
    public <T> T findFirstOrNull(final Jdbc.BiRowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException, NullPointerException {
        assertNotClosed();

        checkArgNotNull(rowMapper, cs.rowMapper);

        return readMappedRow(Jdbc.BiRowFilter.ALWAYS_TRUE, rowMapper, false);
    }

    /**
     * Executes a query with filtering and returns the first matching result extracted by the specified {@code BiRowMapper}.
     *
     * <p>This method applies the filter with column labels awareness and returns the first matching row.
     * Handle ownership follows {@link #findFirst(Jdbc.BiRowMapper)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Product firstExpensive = preparedQuery
     *     .findFirstOrNull(
     *         (rs, labels) -> rs.getDouble("price") > 1000,
     *         (rs, labels) -> new Product(rs, labels)
     *     );
     * }</pre>
     *
     * @param <T> the type of entity to be retrieved from the result set
     * @param rowFilter the {@code BiRowFilter} used to filter rows
     * @param rowMapper the {@code BiRowMapper} used to map the result set to an object
     * @return The first matching result, or {@code null} if no match is found
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query, reading the column labels, or advancing through the rows fails, or {@code rowFilter} or
     *         {@code rowMapper} throws {@code SQLException}; also if closing a consumed result set fails
     * @throws NullPointerException if the mapped object for the first matching row is {@code null}
     * @deprecated Use {@code stream(BiRowFilter, BiRowMapper).findFirst().orElseNull()} in try-with-resources instead
     */
    @Deprecated
    public <T> T findFirstOrNull(final Jdbc.BiRowFilter rowFilter, final Jdbc.BiRowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException, NullPointerException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);
        checkArgNotNull(rowMapper, cs.rowMapper);

        return readMappedRow(rowFilter, rowMapper, false);
    }

    private <T> T readMappedRow(final Jdbc.BiRowFilter filter, final Jdbc.BiRowMapper<? extends T> mapper, final boolean unique) throws SQLException {
        final Jdbc.MixedRead mixed = mapper instanceof Jdbc.MixedColumns ? new Jdbc.MixedRead() : null;
        final JdbcUtil.ResultCapture bean = mapper instanceof Jdbc.BeanMapper ? JdbcUtil.ResultCapture.eager() : null;
        BatchProjection.ReadScope batchRead = null;
        ResultSet rs = null;
        T row = null;
        Throwable failure = null;
        final var protection = protectInputs();
        try {
            final ResultSet cursor = executeQuery();
            rs = cursor;
            batchRead = mapper instanceof Jdbc.OwnedRowMapper<?> ? null : BatchProjection.beginRead(rs);
            if (!rs.next()) {
                return null;
            }

            final List<String> labels = JdbcUtil.getColumnLabels(rs);
            do {
                if (filter.test(rs, labels)) {
                    row = bean != null ? bean.readBean(rs, () -> mapper.apply(cursor, labels))
                            : mixed == null ? mapper.apply(rs, labels) : mixed.read(rs, labels, mapper);
                    // The uniqueness check can fail after the first row acquired JDBC handles.
                    if (unique && rs.next()) {
                        throw new DuplicateResultException("Expected at most one row, but the query returned multiple rows");
                    }
                    return Objects.requireNonNull(row);
                }
            } while (rs.next());
            return null;
        } catch (final Throwable e) { // NOSONAR - preserve any mapping failure through both closes
            failure = e;
            throw e;
        } finally {
            Throwable finalFailure = failure;
            try (protection) {
                closeAfterSingleRead(rs, failure, mapper instanceof Jdbc.OwnedRowMapper<?> ? row : null, mapper instanceof Jdbc.SingleColumn, mixed, bean);
            } catch (final Throwable closeFailure) { // NOSONAR - closeAfterSingleRead already merged failure
                finalFailure = closeFailure;
                throw closeFailure;
            } finally {
                if (batchRead != null) {
                    batchRead.finish(finalFailure);
                }
            }
        }
    }

    // Class-based ColumnOne readers and the handle-returning constants transfer ownership until delivery.
    // An explicit Type or user mapper may return borrowed data. Row callbacks need no column labels.
    private <T> T readMappedRow(final Jdbc.RowFilter filter, final Jdbc.RowMapper<? extends T> mapper, final boolean unique) throws SQLException {
        final Jdbc.MixedRead mixed = mapper instanceof Jdbc.MixedColumns ? new Jdbc.MixedRead() : null;
        final boolean ownedRow = mapper instanceof Jdbc.OwnedCollectionRowMapper;
        final JdbcUtil.ResultCapture bean = mapper instanceof Jdbc.BeanMapper ? JdbcUtil.ResultCapture.eager() : null;
        BatchProjection.ReadScope batchRead = null;
        ResultSet rs = null;
        T row = null;
        Throwable failure = null;
        final var protection = protectInputs();
        try {
            final ResultSet cursor = executeQuery();
            rs = cursor;
            batchRead = mapper instanceof Jdbc.OwnedColumnMapper || ownedRow ? null : BatchProjection.beginRead(rs);
            while (rs.next()) {
                if (filter.test(rs)) {
                    row = bean != null ? bean.readBean(rs, () -> mapper.apply(cursor)) : mixed == null ? mapper.apply(rs) : mixed.read(rs, mapper);
                    if (unique && rs.next()) {
                        throw new DuplicateResultException("Expected at most one row, but the query returned multiple rows");
                    }
                    return Objects.requireNonNull(row);
                }
            }
            return null;
        } catch (final Throwable e) { // NOSONAR - preserve any mapping failure through both closes
            failure = e;
            throw e;
        } finally {
            Throwable finalFailure = failure;
            try (protection) {
                closeAfterSingleRead(rs, failure, mapper instanceof Jdbc.OwnedColumnMapper || ownedRow ? row : null, !ownedRow, mixed, bean);
            } catch (final Throwable closeFailure) { // NOSONAR - closeAfterSingleRead already merged failure
                finalFailure = closeFailure;
                throw closeFailure;
            } finally {
                if (batchRead != null) {
                    batchRead.finish(finalFailure);
                }
            }
        }
    }

    /**
     * Lists all rows in the first {@code ResultSet} as maps of column names to values.
     *
     * <p>The last value wins for repeated labels. Free any returned JDBC arrays or SQLXML handles
     * after use. The query releases handles in rows lost to a read or close failure.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Map<String, Object>> users = preparedQuery
     *     .setString(1, "active")
     *     .list();
     *
     * for (Map<String, Object> user : users) {
     *     System.out.println(user.get("name") + ": " + user.get("email"));
     * }
     * }</pre>
     *
     * <p><b>Note:</b> The underlying statement will be closed after execution unless
     * {@link #closeAfterExecution(boolean)} has been set to {@code false}.</p>
     *
     * @return A list of maps, where each map represents a row with column names as keys
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the rows fails; also if closing a consumed result set fails
     */
    public List<Map<String, Object>> list() throws IllegalStateException, SQLException {
        return query(Jdbc.MAP_ROWS);
    }

    /**
     * Lists the rows in the first ResultSet and maps them to the specified target type.
     * Supports bean, reference-array, {@code Map}, {@code List}, and single-column scalar targets
     * as described by {@link Jdbc.BiRowMapper#to(Class)}.
     *
     * <p><b>Bean Mapping Rules:</b></p>
     * <ul>
     *   <li>Column names are matched to field/property names (case-insensitive)</li>
     *   <li>Underscores in column names are converted to camelCase (e.g., user_name → userName)</li>
     *   <li>Fields can be set via public fields or setter methods</li>
     *   <li>For records, match column labels to the record component names</li>
     *   <li>Type conversion is automatic for common types</li>
     * </ul>
     *
     * <p>Free any {@link java.sql.Array} or {@link java.sql.SQLXML} handles returned as scalar rows or
     * as cells in array, list or map rows, the LOB handles a scalar {@code Blob}, {@code Clob} or
     * {@code Object} target returns, and any handle held by a bean. If reading or cleanup prevents delivery, the query frees these handles.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * public record User(long id, String name, int age) {
     * }
     *
     * static List<User> adults(DataSource dataSource, int minimumAge) throws SQLException {
     *     String sql = "SELECT id, name, age FROM users WHERE age >= ? ORDER BY id";
     *     try (PreparedQuery query = JdbcUtil.prepareQuery(dataSource, sql)) {
     *         return query.setInt(1, minimumAge).list(User.class);
     *     }
     * }
     * }</pre>
     *
     * @param <T> the type of entities in the returned list
     * @param targetType the class of the type to map the rows to. Must not be {@code null}.
     * @return A list of objects of the specified type, where each object represents a row in the result set.
     *         Returns an empty list if no rows are found.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code targetType} is null or a bean class with invalid property metadata (this query is then
     *         closed); also if a returned row has an unmapped bean column or a scalar target has other than one column
     * @throws SQLException if executing the query or reading the column labels or row values fails; also if closing a consumed result set fails
     * @see #list(Jdbc.RowMapper)
     * @see #stream(Class)
     * @see Jdbc.BiRowMapper#to(Class)
     */
    public <T> List<T> list(final Class<? extends T> targetType) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();
        checkArgNotNull(targetType, cs.targetType);

        return list(rowMapperOrClose(targetType));
    }

    /**
     * Lists the rows in the first ResultSet and maps them to the specified target type with a maximum result limit.
     * The handle ownership rules of {@link #list(Class)} also apply.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Deprecated: Prefer using SQL LIMIT clause instead
     * List<User> users = query.list(User.class, 10);
     * // Better: Use LIMIT in SQL: "SELECT * FROM users LIMIT 10"
     * }</pre>
     *
     * @param <T> the type of entities in the returned list
     * @param targetType the class of the type to map the rows to
     * @param maxResult the maximum number of results to return
     * @return A list of objects of the specified type, limited by maxResult
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code targetType} is {@code null} or a bean class with invalid property metadata, or
     *         {@code maxResult} is negative (this query is then closed); also if a returned row has an unmapped bean column or a scalar
     *         target has other than one column
     * @throws SQLException if executing the query or reading the column labels or row values fails; also if closing a consumed result set fails
     * @deprecated The result size should be limited on the database server side by SQL scripts (e.g., LIMIT clause).
     *             Use SQL's LIMIT/TOP/ROWNUM instead for better performance.
     */
    @Deprecated
    public <T> List<T> list(final Class<? extends T> targetType, final int maxResult) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();
        checkArgNotNull(targetType, cs.targetType);
        checkMaxResult(maxResult);

        return list(rowMapperOrClose(targetType), maxResult);
    }

    /**
     * Lists the rows in the first ResultSet using the provided row mapper.
     * This method provides complete control over how each row is converted to an object.
     * Handle ownership follows {@link Jdbc.ResultExtractor#toList(Jdbc.RowMapper)}. Getter-based array, collection
     * and map mappers release owned handles on extraction failure. Class-based first-column readers,
     * {@code GET_BLOB}, {@code GET_CLOB} and {@code GET_OBJECT}, and getter-based mappers that create their rows
     * (arrays, lists and maps) also release owned handles if closing fails before delivery.
     * See {@link Jdbc.RowMapper#toArray(Jdbc.ColumnGetter)} for the ownership of each getter's values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Custom mapping for complex logic
     * List<UserDTO> users = preparedQuery
     *     .setString(1, "active")
     *     .list(rs -> {
     *         UserDTO dto = new UserDTO();
     *         dto.setId(rs.getLong("id"));
     *         dto.setFullName(rs.getString("first_name") + " " + rs.getString("last_name"));
     *         dto.setActive(rs.getBoolean("is_active"));
     *         return dto;
     *     });
     *
     * // Using a predefined mapper
     * RowMapper<Product> productMapper = rs -> new Product(
     *     rs.getLong("id"),
     *     rs.getString("name"),
     *     rs.getBigDecimal("price")
     * );
     * List<Product> products = query.list(productMapper);
     * }</pre>
     *
     * @param <T> the type of entities in the returned list
     * @param rowMapper the row mapper to map each row of the ResultSet to an object. Must not be {@code null}.
     * @return A list of objects of the specified type, where each object represents a row in the result set
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query or advancing through the rows fails, or {@code rowMapper} throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @see Jdbc.RowMapper
     * @see #list(Jdbc.BiRowMapper)
     */
    public <T> List<T> list(final Jdbc.RowMapper<? extends T> rowMapper) throws IllegalStateException, IllegalArgumentException, SQLException {
        return list(Jdbc.RowFilter.ALWAYS_TRUE, rowMapper, Integer.MAX_VALUE);
    }

    /**
     * Lists the rows in the first ResultSet using the provided row mapper with a maximum result limit.
     * Handle ownership follows {@link #list(Jdbc.RowMapper)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Deprecated: Prefer using SQL LIMIT clause instead
     * List<User> users = query.list(rs -> new User(rs.getLong("id"), rs.getString("name")), 10);
     * // Better: Use LIMIT in SQL: "SELECT * FROM users LIMIT 10"
     * }</pre>
     *
     * @param <T> the type of entities in the returned list
     * @param rowMapper the row mapper to map each row to an object
     * @param maxResult the maximum number of results to return
     * @return A list of mapped objects, limited by maxResult
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}, or {@code maxResult} is negative; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query or advancing through the rows fails, or {@code rowMapper} throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @deprecated The result size should be limited on the database server side by SQL scripts (e.g., LIMIT clause).
     *             Use SQL's LIMIT/TOP/ROWNUM instead for better performance.
     */
    @Deprecated
    public <T> List<T> list(final Jdbc.RowMapper<? extends T> rowMapper, final int maxResult)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        return list(Jdbc.RowFilter.ALWAYS_TRUE, rowMapper, maxResult);
    }

    /**
     * Lists the rows in the first ResultSet that match the specified row filter and maps them using the provided row mapper.
     * Handle ownership follows {@link #list(Jdbc.RowMapper)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Filter rows based on a condition before mapping
     * List<User> activeUsers = preparedQuery
     *     .list(
     *         rs -> rs.getBoolean("is_active"),  // Row filter
     *         rs -> new User(                    // Row mapper
     *             rs.getLong("id"),
     *             rs.getString("name")
     *         )
     *     );
     *
     * // More complex filtering
     * List<Order> largeOrders = query
     *     .list(
     *         rs -> rs.getBigDecimal("total").compareTo(new BigDecimal("1000")) > 0,
     *         rs -> mapToOrder(rs)
     *     );
     * }</pre>
     *
     * @param <T> the type of entities in the returned list
     * @param rowFilter the filter to apply to each row of the ResultSet. Must not be {@code null}.
     * @param rowMapper the row mapper to map each row of the ResultSet to an object. Must not be {@code null}.
     * @return A list of objects that passed the filter, mapped by the row mapper
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query or advancing through the rows fails, or {@code rowFilter} or {@code rowMapper} throws {@code
     *         SQLException}; also if closing a consumed result set fails
     * @see Jdbc.RowFilter
     * @see Jdbc.RowMapper
     */
    public <T> List<T> list(final Jdbc.RowFilter rowFilter, final Jdbc.RowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        return list(rowFilter, rowMapper, Integer.MAX_VALUE);
    }

    /**
     * Lists the rows in the first ResultSet that match the specified row filter and maps them using the provided row mapper,
     * with a maximum result limit.
     *
     * <p>This method processes rows sequentially, applying the filter first and only mapping rows that pass the filter.
     * Processing stops when either the ResultSet is exhausted or maxResult mapped objects have been created.
     * Handle ownership follows {@link #list(Jdbc.RowMapper)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get top 10 high-value orders
     * List<Order> topOrders = preparedQuery
     *     .list(
     *         rs -> rs.getBigDecimal("total").compareTo(new BigDecimal("1000")) > 0,
     *         rs -> new Order(rs.getLong("id"), rs.getBigDecimal("total")),
     *         10
     *     );
     * }</pre>
     *
     * @param <T> the type of entities in the returned list
     * @param rowFilter the filter to apply to each row. Must not be {@code null}.
     * @param rowMapper the row mapper to map filtered rows to objects. Must not be {@code null}.
     * @param maxResult the maximum number of results to return. Must be non-negative.
     * @return A list of objects that passed the filter, limited by maxResult
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}, or {@code maxResult} is negative; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query or advancing through the rows fails, or {@code rowFilter} or {@code rowMapper} throws {@code
     *         SQLException}; also if closing a consumed result set fails
     */
    public <T> List<T> list(final Jdbc.RowFilter rowFilter, final Jdbc.RowMapper<? extends T> rowMapper, final int maxResult)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);
        checkArgNotNull(rowMapper, cs.rowMapper);
        checkMaxResult(maxResult);

        return readExtractedResult(Jdbc.rowCollector(rowFilter, rowMapper, maxResult));
    }

    /**
     * Lists the rows in the first ResultSet and maps them using the provided BiRowMapper.
     * BiRowMapper receives both the ResultSet and column labels, providing more context for mapping.
     * Built-in scalar, array, list and map mappers follow the handle ownership rules of {@link #list(Class)}.
     * Custom mappers manage their own resources.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Map with access to column labels
     * List<Map<String, Object>> results = preparedQuery
     *     .list((rs, columnLabels) -> {
     *         Map<String, Object> row = new HashMap<>();
     *         for (String label : columnLabels) {
     *             row.put(label.toLowerCase(), rs.getObject(label));
     *         }
     *         return row;
     *     });
     *
     * // Dynamic mapping based on available columns
     * List<FlexibleDTO> dtos = query
     *     .list((rs, columnLabels) -> {
     *         FlexibleDTO dto = new FlexibleDTO();
     *         if (columnLabels.contains("name")) {
     *             dto.setName(rs.getString("name"));
     *         }
     *         if (columnLabels.contains("description")) {
     *             dto.setDescription(rs.getString("description"));
     *         }
     *         return dto;
     *     });
     * }</pre>
     *
     * @param <T> the type of entities in the returned list
     * @param rowMapper the BiRowMapper to map each row. Receives ResultSet and column labels. Must not be {@code null}.
     * @return A list of objects mapped by the BiRowMapper
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query, reading the column labels, or advancing through the rows fails, or {@code rowMapper} throws
     *         {@code SQLException}; also if closing a consumed result set fails
     * @see Jdbc.BiRowMapper
     * @see #list(Jdbc.RowMapper)
     */
    public <T> List<T> list(final Jdbc.BiRowMapper<? extends T> rowMapper) throws IllegalStateException, IllegalArgumentException, SQLException {
        return list(Jdbc.BiRowFilter.ALWAYS_TRUE, rowMapper, Integer.MAX_VALUE);
    }

    /**
     * Lists the rows in the first ResultSet using a BiRowMapper with a maximum result limit.
     * Handle ownership follows {@link #list(Jdbc.BiRowMapper)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Deprecated: Prefer using SQL LIMIT clause instead
     * List<User> users = query.list((rs, labels) -> new User(rs.getLong("id"), rs.getString("name")), 10);
     * // Better: Use LIMIT in SQL: "SELECT * FROM users LIMIT 10"
     * }</pre>
     *
     * @param <T> the type of entities in the returned list
     * @param rowMapper the BiRowMapper to map each row
     * @param maxResult the maximum number of results to return
     * @return A list of mapped objects, limited by maxResult
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}, or {@code maxResult} is negative; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query, reading the column labels, or advancing through the rows fails, or {@code rowMapper} throws
     *         {@code SQLException}; also if closing a consumed result set fails
     * @deprecated The result size should be limited on the database server side by SQL scripts (e.g., LIMIT clause).
     *             Use SQL's LIMIT/TOP/ROWNUM instead for better performance.
     */
    @Deprecated
    public <T> List<T> list(final Jdbc.BiRowMapper<? extends T> rowMapper, final int maxResult)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        return list(Jdbc.BiRowFilter.ALWAYS_TRUE, rowMapper, maxResult);
    }

    /**
     * Lists the rows in the first ResultSet that match the specified BiRowFilter and maps them using the provided BiRowMapper.
     * Both the filter and mapper receive the ResultSet and column labels for maximum flexibility.
     * Handle ownership follows {@link #list(Jdbc.BiRowMapper)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Filter based on column existence and values
     * List<Product> products = preparedQuery
     *     .list(
     *         (rs, labels) -> labels.contains("price") && rs.getBigDecimal("price").compareTo(BigDecimal.ZERO) > 0,
     *         (rs, labels) -> new Product(rs.getLong("id"), rs.getString("name"), rs.getBigDecimal("price"))
     *     );
     * }</pre>
     *
     * @param <T> the type of entities in the returned list
     * @param rowFilter the BiRowFilter to test each row. Must not be {@code null}.
     * @param rowMapper the BiRowMapper to map filtered rows. Must not be {@code null}.
     * @return A list of objects that passed the filter
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query, reading the column labels, or advancing through the rows fails, or {@code rowFilter} or
     *         {@code rowMapper} throws {@code SQLException}; also if closing a consumed result set fails
     * @see Jdbc.BiRowFilter
     * @see Jdbc.BiRowMapper
     */
    public <T> List<T> list(final Jdbc.BiRowFilter rowFilter, final Jdbc.BiRowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        return list(rowFilter, rowMapper, Integer.MAX_VALUE);
    }

    /**
     * Lists the rows in the first ResultSet that match the specified BiRowFilter and maps them using the provided BiRowMapper,
     * with a maximum result limit.
     *
     * <p>This method provides the most flexible row processing, with both filtering and mapping having access to
     * the ResultSet and column metadata. Processing stops when either the ResultSet is exhausted or maxResult mapped objects
     * have been created. Handle ownership follows {@link #list(Jdbc.BiRowMapper)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Complex filtering and mapping with result limit
     * List<OrderSummary> summaries = preparedQuery
     *     .list(
     *         (rs, labels) -> {
     *             // Only include orders with all required fields
     *             return labels.containsAll(Arrays.asList("id", "total", "status")) &&
     *                    "COMPLETED".equals(rs.getString("status"));
     *         },
     *         (rs, labels) -> {
     *             OrderSummary summary = new OrderSummary();
     *             summary.setId(rs.getLong("id"));
     *             summary.setTotal(rs.getBigDecimal("total"));
     *             // Include optional fields if present
     *             if (labels.contains("customer_name")) {
     *                 summary.setCustomerName(rs.getString("customer_name"));
     *             }
     *             return summary;
     *         },
     *         100  // Limit to 100 results
     *     );
     * }</pre>
     *
     * @param <T> the type of entities in the returned list
     * @param rowFilter the BiRowFilter to test each row. Must not be {@code null}.
     * @param rowMapper the BiRowMapper to map filtered rows. Must not be {@code null}.
     * @param maxResult the maximum number of results to return. Must be non-negative.
     * @return A list of objects that passed the filter, limited by maxResult
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}, or {@code maxResult} is negative; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query, reading the column labels, or advancing through the rows fails, or {@code rowFilter} or
     *         {@code rowMapper} throws {@code SQLException}; also if closing a consumed result set fails
     */
    public <T> List<T> list(final Jdbc.BiRowFilter rowFilter, final Jdbc.BiRowMapper<? extends T> rowMapper, final int maxResult)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);
        checkArgNotNull(rowMapper, cs.rowMapper);
        checkMaxResult(maxResult);

        return readExtractedResult(Jdbc.rowCollector(rowFilter, rowMapper, maxResult));
    }

    private void checkMaxResult(final int maxResult) {
        if (maxResult < 0) {
            checkArgument(false, "'maxResult' can't be negative: " + maxResult);
        }
    }

    /**
     * Lists all the ResultSets returned by the query (typically from stored procedures).
     * Each ResultSet is converted to a list of objects of the specified type.
     * An empty result set contributes an empty list without requiring column metadata.
     *
     * <p>This method is primarily used when executing stored procedures that return multiple ResultSets.
     * Each ResultSet is processed independently and mapped to a list of the target type.</p>
     *
     * <p>Free any {@link java.sql.Array} or {@link java.sql.SQLXML} handles returned as scalar rows or
     * as cells in array, list or map rows, the LOB handles a scalar {@code Blob}, {@code Clob} or
     * {@code Object} target returns, and any handle held by a bean. If reading or cleanup prevents delivery, the query frees these handles.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Use specific type when all result sets share the same type
     * try (CallableQuery orderQuery = JdbcUtil.prepareCallableQuery(connection, "{call getRegionalOrders(?)}")) {
     *     List<List<Order>> orderResults = orderQuery.setInt(1, regionId)
     *             .listAllResultSets(Order.class);
     * }
     *
     * // Use Map for heterogeneous result sets
     * try (CallableQuery mixedQuery = JdbcUtil.prepareCallableQuery(connection, "{call getOrdersAndCustomers(?)}")) {
     *     List<List<Map>> allResults = mixedQuery.setInt(1, regionId)
     *             .listAllResultSets(Map.class);
     *     List<Map> orderMaps = allResults.get(0);
     *     List<Map> customerMaps = allResults.get(1);
     * }
     * }</pre>
     *
     * @param <T> the type of entities extracted from each result set
     * @param targetType the class to map each row to. Must not be {@code null}.
     * @return A list of lists, where each inner list represents one ResultSet
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code targetType} is null or a bean class with invalid property metadata (this query is then
     *         closed); also if a returned row has an unmapped bean column or a scalar target has other than one column
     * @throws SQLException if executing the statement, retrieving any of its result sets, or reading their column labels or row values fails,
     *         or draining the remaining results fails
     * @see #listAllResultSets(Jdbc.RowMapper)
     */
    public <T> List<List<T>> listAllResultSets(final Class<? extends T> targetType) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();
        checkArgNotNull(targetType, cs.targetType);
        // WHY: Validate bean metadata eagerly before the statement runs (matching list(Class)), and reuse the
        // resulting BiRowMapper across every ResultSet (BiRowMapper.to(Class) refreshes column layouts per ResultSet).
        return listAllResultSets(rowMapperOrClose(targetType));
    }

    /**
     * Lists all the ResultSets using the provided row mapper.
     * Handle ownership follows {@link #list(Jdbc.RowMapper)} for each result set.
     *
     * <p>The same {@code rowMapper} instance is applied to every ResultSet. A custom mapper that caches column metadata
     * must therefore refresh it for each ResultSet when the ResultSets have different columns; the stateful mappers
     * created by {@link Jdbc.RowMapper} factories (e.g. {@link Jdbc.RowMapper#toArray(Jdbc.ColumnGetter)}) and builders
     * already re-initialize themselves for a ResultSet with a different column layout.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Custom mapping for each result set
     * List<List<CustomDTO>> allResults = callableQuery
     *     .listAllResultSets(rs -> {
     *         CustomDTO dto = new CustomDTO();
     *         dto.setId(rs.getLong("id"));
     *         dto.setData(rs.getString("data"));
     *         return dto;
     *     });
     * }</pre>
     *
     * @param <T> the type of entities extracted from each result set
     * @param rowMapper the row mapper to apply to each row in all ResultSets. Must not be {@code null}.
     * @return A list of lists, where each inner list represents one ResultSet
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the statement or retrieving or advancing through any of its result sets fails, {@code rowMapper}
     *         throws {@code SQLException}, or draining the remaining results fails
     * @see Jdbc.RowMapper
     */
    public <T> List<List<T>> listAllResultSets(final Jdbc.RowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        return listAllResultSets(Jdbc.RowFilter.ALWAYS_TRUE, rowMapper);
    }

    /**
     * Lists the matching rows from every ResultSet using the specified row filter and row mapper.
     * Each ResultSet contributes one inner list, including an empty list when no rows pass the filter.
     * Handle ownership follows {@link #list(Jdbc.RowMapper)} for each result set.
     *
     * <p>The same {@code rowFilter} and {@code rowMapper} instances are applied to every ResultSet. A custom filter or
     * mapper that caches column metadata must therefore refresh it for each ResultSet when the ResultSets have different
     * columns; the stateful mappers created by {@link Jdbc.RowMapper} factories (e.g.
     * {@link Jdbc.RowMapper#toArray(Jdbc.ColumnGetter)}) and builders already re-initialize themselves for a ResultSet with
     * a different column layout.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process multiple result sets with filtering
     * List<List<ActiveRecord>> activeRecords = callableQuery
     *     .listAllResultSets(
     *         rs -> rs.getBoolean("is_active"),
     *         rs -> new ActiveRecord(rs.getLong("id"), rs.getString("name"))
     *     );
     * }</pre>
     *
     * @param <T> the type of entities extracted from each result set
     * @param rowFilter the filter to apply to each row. Must not be {@code null}.
     * @param rowMapper the row mapper for filtered rows. Must not be {@code null}.
     * @return A list of lists, where each inner list contains filtered and mapped rows from one ResultSet
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the statement or retrieving or advancing through any of its result sets fails, {@code rowFilter}
     *         or {@code rowMapper} throws {@code SQLException}, or draining the remaining results fails
     */
    public <T> List<List<T>> listAllResultSets(final Jdbc.RowFilter rowFilter, final Jdbc.RowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);
        checkArgNotNull(rowMapper, cs.rowMapper);

        return queryAllResultSets(Jdbc.rowCollector(rowFilter, rowMapper, Integer.MAX_VALUE));
    }

    /**
     * Lists all the ResultSets and maps them using the provided BiRowMapper.
     * The BiRowMapper receives both ResultSet and column labels for flexible mapping.
     * Handle ownership follows {@link #list(Jdbc.BiRowMapper)} for each result set.
     *
     * <p>The same {@code rowMapper} instance is applied to every ResultSet. A custom mapper that caches column metadata
     * must therefore refresh it for each ResultSet when the ResultSets have different columns; the stateful mappers
     * created by {@link Jdbc.BiRowMapper} factories (e.g. {@link Jdbc.BiRowMapper#to(Class)}) and builders already
     * re-initialize themselves for a ResultSet with different column labels.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Map multiple result sets with column awareness
     * List<List<FlexibleDTO>> allResults = callableQuery
     *     .listAllResultSets((rs, labels) -> {
     *         FlexibleDTO dto = new FlexibleDTO();
     *         dto.setAvailableColumns(labels);
     *         for (String label : labels) {
     *             dto.addValue(label, rs.getObject(label));
     *         }
     *         return dto;
     *     });
     * }</pre>
     *
     * @param <T> the type of entities extracted from each result set
     * @param rowMapper the BiRowMapper to apply to each row. Must not be {@code null}.
     * @return A list of lists, where each inner list represents one ResultSet
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the statement, retrieving any of its result sets or their column labels, or advancing through
     *         their rows fails, {@code rowMapper} throws {@code SQLException}, or draining the remaining results fails
     * @see Jdbc.BiRowMapper
     */
    public <T> List<List<T>> listAllResultSets(final Jdbc.BiRowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        return listAllResultSets(Jdbc.BiRowFilter.ALWAYS_TRUE, rowMapper);
    }

    /**
     * Lists the matching rows from every ResultSet using the specified BiRowFilter and BiRowMapper.
     * Both filter and mapper receive ResultSet and column labels for maximum flexibility.
     * Each ResultSet contributes one inner list, including an empty list when no rows pass the filter.
     * Handle ownership follows {@link #list(Jdbc.BiRowMapper)} for each result set.
     *
     * <p>The same {@code rowFilter} and {@code rowMapper} instances are applied to every ResultSet. A custom filter or
     * mapper that caches column metadata must therefore refresh it for each ResultSet when the ResultSets have different
     * columns; the stateful mappers created by {@link Jdbc.BiRowMapper} factories (e.g. {@link Jdbc.BiRowMapper#to(Class)})
     * and builders already re-initialize themselves for a ResultSet with different column labels.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process multiple result sets with column-aware filtering and mapping
     * List<List<ProcessedRecord>> results = callableQuery
     *     .listAllResultSets(
     *         (rs, labels) -> labels.contains("process_flag") && rs.getBoolean("process_flag"),
     *         (rs, labels) -> {
     *             ProcessedRecord record = new ProcessedRecord();
     *             record.setId(rs.getLong("id"));
     *             if (labels.contains("metadata")) {
     *                 record.setMetadata(rs.getString("metadata"));
     *             }
     *             return record;
     *         }
     *     );
     * }</pre>
     *
     * @param <T> the type of entities extracted from each result set
     * @param rowFilter the BiRowFilter to test each row. Must not be {@code null}.
     * @param rowMapper the BiRowMapper for filtered rows. Must not be {@code null}.
     * @return A list of lists with filtered and mapped rows from each ResultSet
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the statement, retrieving any of its result sets or their column labels, or advancing through
     *         their rows fails, {@code rowFilter} or {@code rowMapper} throws {@code SQLException}, or draining the remaining results fails
     */
    public <T> List<List<T>> listAllResultSets(final Jdbc.BiRowFilter rowFilter, final Jdbc.BiRowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);
        checkArgNotNull(rowMapper, cs.rowMapper);

        return queryAllResultSets(Jdbc.rowCollector(rowFilter, rowMapper, Integer.MAX_VALUE));
    }

    /**
     * Retrieves query results as a list and applies the specified function to transform them.
     * This method combines querying and transformation in a single operation.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Convert list to a map indexed by ID
     * Map<Long, User> userMap = preparedQuery
     *     .setString(1, "active")
     *     .listThenApply(User.class, users ->
     *         users.stream().collect(Collectors.toMap(User::getId, Function.identity()))
     *     );
     *
     * // Calculate statistics from results
     * Statistics stats = query
     *     .listThenApply(Order.class, orders -> {
     *         Statistics s = new Statistics();
     *         s.count = orders.size();
     *         s.totalAmount = orders.stream()
     *             .map(Order::getAmount)
     *             .reduce(BigDecimal.ZERO, BigDecimal::add);
     *         return s;
     *     });
     * }</pre>
     *
     * @param <T> the type of entities in the list result
     * @param <R> the type of result after applying the transformation function
     * @param <E> the type of exception that may be thrown by the function
     * @param targetType the class to map each row to. Must not be {@code null}.
     * @param func the function to apply to the list. Must not be {@code null}.
     * @return The result of applying the function to the list
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code targetType} or {@code func} is {@code null}, or {@code targetType} is a bean class with invalid
     *         property metadata (in all of these cases, this query is closed before the exception is thrown); also if a returned row has an
     *         unmapped bean column or a scalar target has other than one column
     * @throws SQLException if executing the query or reading the result set fails, or mapping a row throws {@code SQLException}; also if closing
     *         a consumed result set fails
     * @throws E if the function throws an exception
     * @see #list(Class)
     * @see #listThenAccept(Class, Throwables.Consumer)
     */
    @Beta
    public <T, R, E extends Exception> R listThenApply(final Class<? extends T> targetType, final Throwables.Function<? super List<T>, ? extends R, E> func)
            throws IllegalStateException, IllegalArgumentException, SQLException, E {
        assertNotClosed();

        checkArgNotNull(targetType, cs.targetType);
        checkArgNotNull(func, cs.func);

        return func.apply(list(targetType));
    }

    /**
     * Retrieves query results using a row mapper and applies the specified function to transform them.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Extract specific data from custom-mapped results
     * Set<String> uniqueCategories = preparedQuery
     *     .listThenApply(
     *         rs -> rs.getString("category"),
     *         categories -> new HashSet<>(categories)
     *     );
     *
     * // Generate a summary from mapped results
     * String summary = query
     *     .listThenApply(
     *         rs -> new OrderInfo(rs.getLong("id"), rs.getBigDecimal("total")),
     *         orders -> orders.stream()
     *             .map(o -> o.getId() + ": $" + o.getTotal())
     *             .collect(Collectors.joining(", "))
     *     );
     * }</pre>
     *
     * @param <T> the type of entities in the list result
     * @param <R> the type of result after applying the transformation function
     * @param <E> the type of exception that may be thrown by the function
     * @param rowMapper the row mapper to use. Must not be {@code null}.
     * @param func the function to apply to the list. Must not be {@code null}.
     * @return The result of applying the function to the list
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} or {@code func} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query or reading the result set fails, or the row mapper throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @throws E if the function throws an exception
     */
    @Beta
    public <T, R, E extends Exception> R listThenApply(final Jdbc.RowMapper<? extends T> rowMapper,
            final Throwables.Function<? super List<T>, ? extends R, E> func) throws IllegalStateException, IllegalArgumentException, SQLException, E {
        assertNotClosed();

        checkArgNotNull(rowMapper, cs.rowMapper);
        checkArgNotNull(func, cs.func);

        return func.apply(list(rowMapper));
    }

    /**
     * Retrieves query results using a BiRowMapper and applies the specified function to transform them.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process results with column awareness and transform
     * JsonArray jsonResult = preparedQuery
     *     .listThenApply(
     *         (rs, labels) -> {
     *             JsonObject obj = new JsonObject();
     *             for (String label : labels) {
     *                 obj.add(label, rs.getObject(label));
     *             }
     *             return obj;
     *         },
     *         list -> {
     *             JsonArray array = new JsonArray();
     *             list.forEach(array::add);
     *             return array;
     *         }
     *     );
     * }</pre>
     *
     * @param <T> the type of entities in the list result
     * @param <R> the type of result after applying the transformation function
     * @param <E> the type of exception that may be thrown by the function
     * @param rowMapper the BiRowMapper to use. Must not be {@code null}.
     * @param func the function to apply to the list. Must not be {@code null}.
     * @return The result of applying the function to the list
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} or {@code func} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the query or reading the result set fails, or the row mapper throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @throws E if the function throws an exception
     */
    @Beta
    public <T, R, E extends Exception> R listThenApply(final Jdbc.BiRowMapper<? extends T> rowMapper,
            final Throwables.Function<? super List<T>, ? extends R, E> func) throws IllegalStateException, IllegalArgumentException, SQLException, E {
        assertNotClosed();

        checkArgNotNull(rowMapper, cs.rowMapper);
        checkArgNotNull(func, cs.func);

        return func.apply(list(rowMapper));
    }

    /**
     * Retrieves query results as a list and processes them with the specified consumer.
     * This method is useful for side effects like logging, caching, or batch processing.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Log all results
     * preparedQuery
     *     .setInt(1, departmentId)
     *     .listThenAccept(Employee.class, employees -> {
     *         logger.info("Found {} employees", employees.size());
     *         employees.forEach(emp -> logger.debug("Employee: {}", emp));
     *     });
     *
     * // Cache results
     * productQuery.listThenAccept(Product.class, products -> {
     *     products.forEach(p -> cache.put(p.getId(), p));
     * });
     *
     * // Send batch notifications
     * userQuery.listThenAccept(User.class, users -> {
     *     List<String> emails = users.stream()
     *         .map(User::getEmail)
     *         .collect(Collectors.toList());
     *     emailService.sendBulkNotification(emails);
     * });
     * }</pre>
     *
     * @param <T> the type of entities in the list result
     * @param <E> the type of exception that may be thrown by the consumer
     * @param targetType the class to map each row to. Must not be {@code null}.
     * @param consumer the consumer to process the list. Must not be {@code null}.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code targetType} or {@code consumer} is {@code null}, or {@code targetType} is a bean class with invalid
     *         property metadata (in all of these cases, this query is closed before the exception is thrown); also if a returned row has an
     *         unmapped bean column or a scalar target has other than one column
     * @throws SQLException if executing the query or reading the result set fails, or mapping a row throws {@code SQLException}; also if closing
     *         a consumed result set fails
     * @throws E if the {@code consumer} throws an exception
     * @see #list(Class)
     * @see #listThenApply(Class, Throwables.Function)
     */
    @Beta
    public <T, E extends Exception> void listThenAccept(final Class<? extends T> targetType, final Throwables.Consumer<? super List<T>, E> consumer)
            throws IllegalStateException, IllegalArgumentException, SQLException, E {
        assertNotClosed();

        checkArgNotNull(targetType, cs.targetType);
        checkArgNotNull(consumer, cs.consumer);

        consumer.accept(list(targetType));
    }

    /**
     * Retrieves query results using a RowMapper and processes them with the specified consumer.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process custom-mapped results
     * preparedQuery
     *     .listThenAccept(
     *         rs -> new EventLog(rs.getTimestamp("time"), rs.getString("message")),
     *         logs -> {
     *             logs.forEach(log -> auditService.record(log));
     *             logger.info("Processed {} audit logs", logs.size());
     *         }
     *     );
     * }</pre>
     *
     * @param <T> the type of entities in the list result
     * @param <E> the type of exception that may be thrown by the consumer
     * @param rowMapper the RowMapper to use. Must not be {@code null}.
     * @param consumer the consumer to process the list. Must not be {@code null}.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} or {@code consumer} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the result set fails, or the row mapper throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @throws E if the {@code consumer} throws an exception
     */
    @Beta
    public <T, E extends Exception> void listThenAccept(final Jdbc.RowMapper<? extends T> rowMapper, final Throwables.Consumer<? super List<T>, E> consumer)
            throws IllegalStateException, IllegalArgumentException, SQLException, E {
        assertNotClosed();

        checkArgNotNull(rowMapper, cs.rowMapper);
        checkArgNotNull(consumer, cs.consumer);

        consumer.accept(list(rowMapper));
    }

    /**
     * Retrieves query results using a BiRowMapper and processes them with the specified consumer.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process results with column metadata
     * preparedQuery
     *     .listThenAccept(
     *         (rs, labels) -> {
     *             Map<String, Object> row = new HashMap<>();
     *             for (String label : labels) {
     *                 row.put(label, rs.getObject(label));
     *             }
     *             return row;
     *         },
     *         results -> {
     *             // Export to CSV or other format
     *             csvExporter.export(results);
     *         }
     *     );
     * }</pre>
     *
     * @param <T> the type of entities in the list result
     * @param <E> the type of exception that may be thrown by the consumer
     * @param rowMapper the BiRowMapper to use. Must not be {@code null}.
     * @param consumer the consumer to process the list. Must not be {@code null}.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowMapper} or {@code consumer} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the result set fails, or the row mapper throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @throws E if the {@code consumer} throws an exception
     */
    @Beta
    public <T, E extends Exception> void listThenAccept(final Jdbc.BiRowMapper<? extends T> rowMapper, final Throwables.Consumer<? super List<T>, E> consumer)
            throws IllegalStateException, IllegalArgumentException, SQLException, E {
        assertNotClosed();

        checkArgNotNull(rowMapper, cs.rowMapper);
        checkArgNotNull(consumer, cs.consumer);

        consumer.accept(list(rowMapper));
    }

    /**
     * Returns the rows of the first {@code ResultSet} as a lazily-evaluated stream of maps.
     * Each {@code Map} uses column labels as keys, including SQL aliases.
     * Repeated labels and JDBC array or SQLXML handles follow the rules of {@link #list()}.
     * You are responsible for handles in each row once the stream has delivered it.
     *
     * <p>On single-result streams, a direct {@code count()} still invokes custom row mappers but can
     * bypass built-in mappers that acquire JDBC handles. This includes bean, disposable and
     * builder mappers, so their column getters, even custom ones, may not run for a row that is only
     * counted. Do not rely on side effects in a getter. Downstream operations such as
     * {@code skip} and {@code filter} can discard already mapped rows without
     * freeing their handles. When mapping live JDBC handles, apply offsets and filters in SQL or
     * use a row filter before mapping.</p>
     *
     * <p>All single-result {@code stream} overloads defer execution until traversal begins.
     * Checking for another row past the end closes the cursor and can report a trailing
     * statement error. Always close the stream to release the query's remaining resources,
     * even after exhausting its iterator. With {@code closeAfterExecution(false)}, the
     * caller keeps the query open for reuse.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process each qualifying email address as its row arrives
     * try (Stream<Map<String, Object>> rows = preparedQuery.stream()) {
     *     rows.filter(row -> (Integer) row.get("age") > 21)
     *         .map(row -> (String) row.get("email"))
     *         .forEach(this::sendNewsletter);
     * }
     *
     * // With a separately prepared query:
     * long activeCount;
     * try (Stream<Map<String, Object>> rows = countQuery.stream()) {
     *     activeCount = rows.filter(row -> "active".equals(row.get("status"))).count();
     * }
     * }</pre>
     *
     * @return a lazy {@code Stream} of {@code Map<String, Object>} rows from the first result set
     * @throws IllegalStateException if this query is closed when the stream is created or before its deferred execution begins
     * @throws UncheckedSQLException if executing or traversing the returned stream fails with a database access error,
     *         or closing it (also before all rows are read) reads an error a stored procedure raised after its first result:
     *         for a MySQL Connector/J streaming call, or for a reusable {@link CallableQuery} ({@code closeAfterExecution(false)})
     *         whose remaining results are read on close
     * @see #list()
     * @see #stream(Class)
     * @see Stream
     */
    @LazyEvaluation
    public Stream<Map<String, Object>> stream() throws IllegalStateException, UncheckedSQLException {
        return stream(Jdbc.BiRowMapper.TO_MAP);
    }

    /**
     * Streams the rows in the first ResultSet, mapping each row to the specified target type.
     * Rows are mapped on demand. The driver may still buffer rows, and downstream operations
     * such as sorting or collecting the entire stream can retain all mapped objects.
     *
     * <p>The query executes when traversal begins, including traversal through an iterator.
     * Close the stream even after the cursor is exhausted, as described in {@link #stream()}.</p>
     *
     * <p>Free JDBC arrays and SQLXML handles in scalar, array, list or map rows, and the LOB handles a scalar
     * {@code Blob}, {@code Clob} or {@code Object} target returns, after use. The query releases the current
     * row's handles if a deferred close fails before the row can be delivered. Handles in a bean also belong to you after
     * use. The query releases those of a bean it cannot complete, but not those of a complete bean lost to a failed
     * deferred close.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process active users as their rows arrive
     * try (Stream<User> userStream = preparedQuery.stream(User.class)) {
     *     userStream.filter(user -> user.isActive())
     *               .map(User::getEmail)
     *               .forEach(email -> emailService.send(email));
     * }
     *
     * // Collect results from a separate customer query
     * List<Customer> premiumCustomers;
     * try (Stream<Customer> customers = customerQuery.stream(Customer.class)) {
     *     premiumCustomers = customers
     *         .filter(c -> c.getTier() == CustomerTier.PREMIUM)
     *         .collect(Collectors.toList());
     * }
     * }</pre>
     *
     * @param <T> the type of entities in the stream result
     * @param targetType the class to map each row to. Must not be {@code null}.
     * @return A lazy-evaluated Stream of the specified type
     * @throws IllegalStateException if this query is closed when the stream is created or before its deferred execution begins
     * @throws IllegalArgumentException if {@code targetType} is {@code null} or a bean class with invalid property metadata
     *         (this query is then closed), or if stream consumption encounters an unmapped bean column or a scalar target
     *         with other than one column
     * @throws UncheckedSQLException if executing or traversing the returned stream fails with a database access error,
     *         or mapping a row throws {@code SQLException},
     *         or closing it (also before all rows are read) reads an error a stored procedure raised after its first result:
     *         for a MySQL Connector/J streaming call, or for a reusable {@link CallableQuery} ({@code closeAfterExecution(false)})
     *         whose remaining results are read on close
     * @see #stream(Jdbc.RowMapper)
     * @see #list(Class)
     */
    @LazyEvaluation
    public <T> Stream<T> stream(final Class<? extends T> targetType) throws IllegalStateException, IllegalArgumentException, UncheckedSQLException {
        assertNotClosed();
        checkArgNotNull(targetType, cs.targetType);

        return stream(rowMapperOrClose(targetType));
    }

    /**
     * Creates the {@link Jdbc.BiRowMapper#to(Class)} row mapper for a {@code Class}-based result method, closing this query
     * if that fails.
     *
     * @param <T> the target type
     * @param targetType the class to map each row to
     * @return the row mapper
     * @throws IllegalArgumentException if {@code targetType} is a bean class with invalid property metadata; this query is then closed,
     *         and a close failure is attached as suppressed
     */
    final <T> Jdbc.BiRowMapper<T> rowMapperOrClose(final Class<? extends T> targetType) throws IllegalArgumentException {
        try {
            // Resolves bean metadata eagerly: an invalid bean class fails here, before execution (and before any stream exists
            // that the caller could close), so release the query as for any other invalid argument.
            return Jdbc.BiRowMapper.to(targetType);
        } catch (final Throwable primaryFailure) { // NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            closeSuppressingFailure(primaryFailure);
            throw primaryFailure;
        }
    }

    /**
     * Resolves the Abacus {@link Type} for {@code targetValueType}, closing this query before rethrowing if
     * type resolution fails (for example from a malformed custom type handler).
     *
     * @param <V> the value type
     * @param targetValueType the class to resolve; must not be {@code null}
     * @return the resolved {@link Type}
     * @throws RuntimeException (an {@code IllegalArgumentException}, for example) if resolving the type fails; this query is then
     *         closed, and a close failure is attached as suppressed. An {@code Error} or a checked exception a custom type handler
     *         throws undeclared is rethrown the same way.
     */
    final <V> Type<V> typeOrClose(final Class<V> targetValueType) throws RuntimeException {
        try {
            return Type.of(targetValueType);
        } catch (final Throwable primaryFailure) { // NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            closeSuppressingFailure(primaryFailure);
            throw primaryFailure;
        }
    }

    /**
     * Streams the rows in the first ResultSet using the provided RowMapper.
     * The mapper runs lazily. See {@link #stream()} for how counting and discarding rows affect mapping.
     * <p>With {@link Jdbc.Columns.ColumnOne#GET_BLOB}, {@link Jdbc.Columns.ColumnOne#GET_CLOB},
     * {@link Jdbc.Columns.ColumnOne#GET_OBJECT} or {@link Jdbc.Columns.ColumnOne#get(Class)}, the query
     * releases undelivered handles on failure. Free returned arrays, LOBs and SQLXML after use and close
     * returned result sets. Explicit {@link Jdbc.Columns.ColumnOne#get(Type)} handlers and custom mappers
     * manage their own resources until delivery. Getter-based array, collection and map mappers release the handles
     * they own if a row cannot be completed. For mapper-created arrays, lists and maps, the query also releases
     * those handles if a later failure prevents delivery. A supplied container keeps its values with its supplier.
     * Borrowed handles remain with the getter even in a mixed row. See {@link Jdbc.RowMapper#toArray(Jdbc.ColumnGetter)}.</p>
     *
     * <p><b>Important:</b> The stream is lazy-evaluated and holds database resources open.
     * Always close the stream or use try-with-resources to ensure proper cleanup.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // The SQL query already orders customers by total_purchases DESC
     * try (Stream<CustomerDTO> stream = preparedQuery.stream(rs -> {
     *     CustomerDTO dto = new CustomerDTO();
     *     dto.setId(rs.getLong("customer_id"));
     *     dto.setFullName(rs.getString("first_name") + " " + rs.getString("last_name"));
     *     dto.setTotalPurchases(rs.getBigDecimal("total_purchases"));
     *     return dto;
     * })) {
     *     stream.limit(10).forEach(System.out::println);
     * }
     *
     * // Stop a separate query early while still releasing its cursor
     * try (Stream<CustomerDTO> stream = anotherPreparedQuery.stream(rowMapper)) {
     *     Optional<CustomerDTO> firstMatch = stream
     *         .filter(this::matchesCriteria)
     *         .findFirst();
     * }
     * }</pre>
     *
     * @param <T> the type of entities in the stream result
     * @param rowMapper the RowMapper to transform each row. Must not be {@code null}.
     * @return A lazy-evaluated Stream of mapped objects
     * @throws IllegalStateException if this query is closed when the stream is created or before its deferred execution begins
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws UncheckedSQLException if executing or traversing the returned stream fails with a database access error,
     *         or the row mapper throws {@code SQLException},
     *         or closing it (also before all rows are read) reads an error a stored procedure raised after its first result:
     *         for a MySQL Connector/J streaming call, or for a reusable {@link CallableQuery} ({@code closeAfterExecution(false)})
     *         whose remaining results are read on close
     * @see Jdbc.RowMapper
     * @see #stream(Jdbc.BiRowMapper)
     */
    @LazyEvaluation
    public <T> Stream<T> stream(final Jdbc.RowMapper<? extends T> rowMapper) throws IllegalStateException, IllegalArgumentException, UncheckedSQLException {
        assertNotClosed();

        checkArgNotNull(rowMapper, cs.rowMapper);

        final Jdbc.MixedRead mixed = rowMapper instanceof Jdbc.MixedColumns ? new Jdbc.MixedRead() : null;
        final Jdbc.RowMapper<? extends T> reader = mixed == null ? rowMapper : rs -> mixed.read(rs, rowMapper);
        return streamRows(rs -> JdbcUtil.iterate(rs, reader), columnShape(rowMapper), mixed);
    }

    /**
     * Streams the rows in the first ResultSet using the provided BiRowMapper.
     * The mapper receives the result set and its column labels. See {@link #stream()} for how
     * counting and discarding rows affect mapping.
     * With a built-in scalar, array, list or map mapper, handle ownership follows {@link #stream(Class)}.
     * Custom mappers manage their own resources.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Stream with column-aware mapping
     * try (Stream<FlexibleRecord> stream = preparedQuery.stream((rs, labels) -> {
     *     FlexibleRecord record = new FlexibleRecord();
     *     for (String label : labels) {
     *         if (!label.startsWith("internal_")) {  // Skip internal columns
     *             record.addField(label, rs.getObject(label));
     *         }
     *     }
     *     return record;
     * })) {
     *     stream.forEach(record -> processRecord(record));
     * }
     * }</pre>
     *
     * @param <T> the type of entities in the stream result
     * @param rowMapper the BiRowMapper receiving ResultSet and column labels. Must not be {@code null}.
     * @return A lazy-evaluated Stream of mapped objects
     * @throws IllegalStateException if this query is closed when the stream is created or before its deferred execution begins
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws UncheckedSQLException if executing or traversing the returned stream fails with a database access error,
     *         or the row mapper throws {@code SQLException},
     *         or closing it (also before all rows are read) reads an error a stored procedure raised after its first result:
     *         for a MySQL Connector/J streaming call, or for a reusable {@link CallableQuery} ({@code closeAfterExecution(false)})
     *         whose remaining results are read on close
     * @see Jdbc.BiRowMapper
     */
    @LazyEvaluation
    public <T> Stream<T> stream(final Jdbc.BiRowMapper<? extends T> rowMapper) throws IllegalStateException, IllegalArgumentException, UncheckedSQLException {
        assertNotClosed();

        checkArgNotNull(rowMapper, cs.rowMapper);

        final Jdbc.MixedRead mixed = rowMapper instanceof Jdbc.MixedColumns ? new Jdbc.MixedRead() : null;
        final Jdbc.BiRowMapper<? extends T> reader = mixed == null ? rowMapper : (rs, labels) -> mixed.read(rs, labels, rowMapper);
        return streamRows(rs -> JdbcUtil.iterate(rs, reader), ResultShape.forMapper(rowMapper), mixed);
    }

    /**
     * Streams the rows in the first ResultSet, filtering with RowFilter and mapping with RowMapper.
     * A direct {@code count()} still evaluates the filter. Mapper invocation follows {@link #stream()}.
     * Handle ownership follows {@link #stream(Jdbc.RowMapper)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Stream with filtering and mapping
     * try (Stream<Order> stream = preparedQuery.stream(
     *     rs -> rs.getBigDecimal("amount").compareTo(minAmount) >= 0,    // Filter
     *     rs -> new Order(rs.getLong("id"), rs.getBigDecimal("amount"))  // Mapper
     * )) {
     *     BigDecimal total = stream
     *         .map(Order::getAmount)
     *         .reduce(BigDecimal.ZERO, BigDecimal::add);
     * }
     * }</pre>
     *
     * @param <T> the type of entities in the stream result
     * @param rowFilter the filter to test each row. Must not be {@code null}.
     * @param rowMapper the mapper for rows that pass the filter. Must not be {@code null}.
     * @return A lazy-evaluated Stream of filtered and mapped objects
     * @throws IllegalStateException if this query is closed when the stream is created or before its deferred execution begins
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws UncheckedSQLException if executing or traversing the returned stream fails with a database access error,
     *         or the row filter or mapper throws {@code SQLException},
     *         or closing it (also before all rows are read) reads an error a stored procedure raised after its first result:
     *         for a MySQL Connector/J streaming call, or for a reusable {@link CallableQuery} ({@code closeAfterExecution(false)})
     *         whose remaining results are read on close
     * @see Jdbc.RowFilter
     * @see Jdbc.RowMapper
     */
    @LazyEvaluation
    public <T> Stream<T> stream(final Jdbc.RowFilter rowFilter, final Jdbc.RowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, UncheckedSQLException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);
        checkArgNotNull(rowMapper, cs.rowMapper);

        final Jdbc.MixedRead mixed = rowMapper instanceof Jdbc.MixedColumns ? new Jdbc.MixedRead() : null;
        final Jdbc.RowMapper<? extends T> reader = mixed == null ? rowMapper : rs -> mixed.read(rs, rowMapper);
        return streamRows(rs -> JdbcUtil.iterate(rs, rowFilter, reader), columnShape(rowMapper), mixed);
    }

    /**
     * Streams the rows in the first ResultSet, filtering with BiRowFilter and mapping with BiRowMapper.
     * The filter and mapper share the column labels. A direct {@code count()} still evaluates the
     * filter. Mapper invocation follows {@link #stream()}.
     * Handle ownership follows {@link #stream(Jdbc.BiRowMapper)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Advanced streaming with column-aware filtering and mapping
     * try (Stream<Report> stream = preparedQuery.stream(
     *     (rs, labels) -> labels.contains("published") && rs.getBoolean("published"),
     *     (rs, labels) -> {
     *         Report report = new Report();
     *         report.setId(rs.getLong("id"));
     *         // Only set optional fields if they exist
     *         if (labels.contains("author")) {
     *             report.setAuthor(rs.getString("author"));
     *         }
     *         return report;
     *     }
     * )) {
     *     stream.forEach(report -> publishReport(report));
     * }
     * }</pre>
     *
     * @param <T> the type of entities in the stream result
     * @param rowFilter the BiRowFilter to test each row. Must not be {@code null}.
     * @param rowMapper the BiRowMapper for filtered rows. Must not be {@code null}.
     * @return A lazy-evaluated Stream of filtered and mapped objects
     * @throws IllegalStateException if this query is closed when the stream is created or before its deferred execution begins
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws UncheckedSQLException if executing or traversing the returned stream fails with a database access error,
     *         or the row filter or mapper throws {@code SQLException},
     *         or closing it (also before all rows are read) reads an error a stored procedure raised after its first result:
     *         for a MySQL Connector/J streaming call, or for a reusable {@link CallableQuery} ({@code closeAfterExecution(false)})
     *         whose remaining results are read on close
     * @see Jdbc.BiRowFilter
     * @see Jdbc.BiRowMapper
     */
    @LazyEvaluation
    public <T> Stream<T> stream(final Jdbc.BiRowFilter rowFilter, final Jdbc.BiRowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, UncheckedSQLException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);
        checkArgNotNull(rowMapper, cs.rowMapper);

        final Jdbc.MixedRead mixed = rowMapper instanceof Jdbc.MixedColumns ? new Jdbc.MixedRead() : null;
        final Jdbc.BiRowMapper<? extends T> reader = mixed == null ? rowMapper : (rs, labels) -> mixed.read(rs, labels, rowMapper);
        return streamRows(rs -> JdbcUtil.iterate(rs, rowFilter, reader), ResultShape.forMapper(rowMapper), mixed);
    }

    // A built-in ColumnOne getter hands its handle to the query until delivery, like a single-column BiRowMapper.to(Class);
    // mapper-created containers transfer their owned columns. MixedRead protects borrowed values on a failed close.
    private static ResultShape columnShape(final Jdbc.RowMapper<?> rowMapper) {
        return rowMapper instanceof Jdbc.OwnedColumnMapper ? ResultShape.COLUMN
                : rowMapper instanceof Jdbc.OwnedCollectionRowMapper ? ResultShape.CELLS : ResultShape.OTHER;
    }

    @SuppressWarnings("resource")
    private <T> Stream<T> streamRows(final Function<ResultSet, ObjIteratorEx<T>> iterate, final ResultShape shape, final Jdbc.MixedRead mixed) {
        final QueryIterator<T> traversal = new QueryIterator<>(shape, this, mixed);
        final QueryRows<T> rows = new QueryRows<>(this, traversal, iterate);
        return traversal.wrap(Stream.of(rows).onClose(rows::closeResource));
    }

    // A single-result query only opens one cursor. Keep it separate from the row
    // iterator, which forgets the ResultSet at EOF and when a callback cancels.
    private static final class QueryRows<T> extends ObjIteratorEx<T> {
        private final AbstractQuery<?, ?> query;
        private final QueryIterator<T> traversal;
        private Function<ResultSet, ObjIteratorEx<T>> iterate;
        private Stream<T> cursor;
        private ObjIteratorEx<T> rows;

        QueryRows(final AbstractQuery<?, ?> query, final QueryIterator<T> traversal, final Function<ResultSet, ObjIteratorEx<T>> iterate) {
            this.query = query;
            this.traversal = traversal;
            this.iterate = iterate;
        }

        private boolean open() {
            final Function<ResultSet, ObjIteratorEx<T>> factory = iterate;
            if (factory == null) {
                return false; // A driver callback re-entered the iterator during execution.
            }
            iterate = null;
            final ResultSet rs = N.checkArgNotNull(query.executeDeferred(AbstractQuery::executeQuery), cs.rs);
            try {
                rows = factory.apply(rs);
                // Exhaustion and early close must both run the stream's close policy, including
                // checked exception conversion and restoring the interrupt flag.
                cursor = Stream.of(rows).onClose(() -> {
                    rows.closeResource();
                    try {
                        closeStreamedResultSet(rs);
                    } catch (final Throwable failure) { // NOSONAR - the cursor can throw an undeclared checked exception
                        // Give a VM error while closing the query precedence over an ordinary cursor failure.
                        query.closeAfterExecutionIfAllowed(failure);
                        throw failure;
                    }
                });
            } catch (final Throwable failure) { // NOSONAR - the cursor has no owner if iterator setup fails
                throw JdbcFailures.rethrow(JdbcFailures.closeAndMerge(rs, failure));
            }
            traversal.attachRows(rows);
            return true;
        }

        @Override
        public boolean hasNext() {
            if (rows == null && !open()) {
                return false;
            }
            if (rows.hasNext()) {
                return true;
            }
            closeCursor();
            return false;
        }

        @Override
        public T next() {
            // A direct next() at EOF must report a trailing statement failure first.
            if (!hasNext()) {
                throw new NoSuchElementException("No further query result");
            }
            return rows.next();
        }

        private void closeCursor() {
            final Stream<T> source = cursor;
            if (source != null) {
                cursor = null; // Draining a streaming driver can re-enter a close callback.
                source.close();
            }
        }

        @Override
        public void closeResource() {
            closeCursor();
            query.closeAfterExecutionIfAllowed();
        }
    }

    /**
     * Returns all result sets produced by this query as a lazy stream of {@link Dataset} objects.
     * Each element in the stream corresponds to one {@code ResultSet}.
     *
     * <p><b>Important:</b> This is intended for statements or stored procedures that return
     * multiple result sets. Each result set is fully consumed before moving to the next and
     * resources are released when the stream is closed. Closing the stream during a cursor or metadata lookup
     * releases the pending cursor without reading any rows. Free any JDBC array and SQLXML handles in
     * each dataset you receive. If a cursor or deferred close fails before the current dataset is delivered,
     * the stream frees its handles. A direct {@code count()} also frees discarded handles.
     * Handles already delivered in an earlier result remain with the caller.</p>
     *
     * <p>The iterator's {@code hasNext()} may read one complete dataset. Closing the stream during
     * a row read or after a lookahead discards the undelivered dataset and stops terminal traversal.
     * A direct {@code next()} for the cancelled dataset throws {@link NoSuchElementException}.
     * A driver failure while draining the statement still propagates.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Print row counts from each returned result set
     * try (Stream<Dataset> resultSets = callableQuery.streamAllResultSets()) {
     *     resultSets.forEach(dataset -> {
     *         System.out.println("Result set rows: " + dataset.size());
     *         dataset.forEach(this::processRow);
     *     });
     * }
     * }</pre>
     *
     * @return a lazy {@code Stream} of {@link Dataset} objects, one per result set
     * @throws IllegalStateException if this query is closed when the stream is created or before its deferred execution begins
     * @throws UncheckedSQLException if executing the statement or reading a result set fails while the returned stream is consumed,
     *         or draining the remaining results fails when it is closed
     * @see #queryAllResultSets()
     * @see Dataset
     */
    @Beta
    @LazyEvaluation
    public Stream<Dataset> streamAllResultSets() throws IllegalStateException, UncheckedSQLException {
        return streamAllResultSets(ResultExtractor.TO_DATASET);
    }

    /**
     * Streams all ResultSets using the specified ResultExtractor to process each ResultSet.
     *
     * <p>This method is typically used when executing stored procedures that return multiple result sets.
     * Each ResultSet is processed by the provided ResultExtractor to produce a result of type R.</p>
     *
     * <p><b>Important:</b> The ResultExtractor should not save or return the ResultSet reference,
     * as it will be automatically closed after processing.</p>
     *
     * <p>Closing this stream before traversal does not execute the statement or advance its results.
     * The query is still closed unless {@code closeAfterExecution(false)} has been set. If a driver
     * callback closes the stream during cursor lookup, that result is released without extraction.</p>
     *
     * <p>For {@link ResultExtractor#TO_DATASET} and {@code ResultExtractor.toList(...)} the iterator's
     * {@code hasNext()} may read a whole result, including its filter and mapper callbacks. Closing during
     * a row read stops that traversal and discards the partial result. A direct {@code next()} for the
     * cancelled result throws {@link NoSuchElementException}. A driver failure while draining the statement
     * still propagates. A custom result extractor controls its own row loop.</p>
     *
     * <p>With built-in dataset and list extractors, release returned JDBC handles such as {@link java.sql.Blob},
     * {@link java.sql.Array} and {@link java.sql.SQLXML} after use. The stream releases owned handles, including
     * those mapped to bean properties, if the result is skipped, lost to a read or close failure, or
     * abandoned by closing after {@code hasNext()} and before {@code next()}. Bound inputs, borrowed
     * handles and handles delivered in earlier results stay with the caller. Counting a built-in list
     * of beans or disposable views runs the filter without mapping rows. Custom extractors and row
     * mappers manage their own resources.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Extract summary information from each result set
     * try (Stream<List<Summary>> summaries = callableQuery.streamAllResultSets(
     *         ResultExtractor.toList(rs -> new Summary(
     *             rs.getString("name"),
     *             rs.getInt("count"),
     *             rs.getDouble("total")
     *         )))) {
     *     summaries.forEach(this::processSummaries);
     * }
     * }</pre>
     *
     * @param <R> the type of result extracted from each ResultSet
     * @param resultExtractor the extractor used to process each ResultSet and produce a result.
     *                        Must not be {@code null}. The ResultSet will be closed after extraction.
     * @return A stream of R extracted from all ResultSets returned by the executed procedure
     * @throws IllegalStateException if this query is closed when the stream is created or before its deferred execution begins
     * @throws IllegalArgumentException if {@code resultExtractor} is {@code null}; this query is then closed
     * @throws UncheckedSQLException if executing the statement or reading a result set fails while the returned stream is consumed,
     *         or draining the remaining results fails when it is closed, or the result extractor throws {@code SQLException}
     * @throws UnsupportedOperationException if an invoked result extractor returns a {@link ResultSet} during stream consumption
     * @see #queryAllResultSets(ResultExtractor)
     * @see ResultExtractor
     */
    @Beta
    @LazyEvaluation
    public <R> Stream<R> streamAllResultSets(final Jdbc.ResultExtractor<? extends R> resultExtractor)
            throws IllegalStateException, IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        assertNotClosed();

        checkArgNotNull(resultExtractor, cs.resultExtractor);

        return extractResults(resultSetStream(), resultExtractor, this);
    }

    /**
     * Streams all ResultSets using the specified BiResultExtractor to process each ResultSet.
     *
     * <p>This method is typically used when executing stored procedures that return multiple result sets.
     * Each ResultSet is processed by the provided BiResultExtractor which receives both the ResultSet
     * and column labels for flexible processing.</p>
     *
     * <p><b>Important:</b> The BiResultExtractor should not save or return the ResultSet reference,
     * as it will be automatically closed after processing.</p>
     *
     * <p>Closing this stream before traversal does not execute the statement or advance its results.
     * The query is still closed unless {@code closeAfterExecution(false)} has been set. If a driver
     * callback closes the stream during cursor or column-label lookup, the cursor is released
     * without invoking the extractor.</p>
     *
     * <p>For {@link BiResultExtractor#TO_DATASET} and {@code BiResultExtractor.toList(...)} the iterator's
     * {@code hasNext()} may read a whole result, including its filter and mapper callbacks. Closing during
     * a row read stops that traversal and discards the partial result. A direct {@code next()} for the
     * cancelled result throws {@link NoSuchElementException}. A driver failure while draining the statement
     * still propagates. A custom result extractor controls its own row loop.</p>
     *
     * <p>With built-in dataset and list extractors, release returned JDBC handles such as {@link java.sql.Blob},
     * {@link java.sql.Array} and {@link java.sql.SQLXML} after use. The stream releases owned handles, including
     * those mapped to bean properties, if the result is skipped, lost to a read or close failure, or
     * abandoned by closing after {@code hasNext()} and before {@code next()}. Bound inputs, borrowed
     * handles and handles delivered in earlier results stay with the caller. Counting a built-in list
     * of beans or disposable views runs the filter without mapping rows. Custom extractors and row
     * mappers manage their own resources.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Extract data with column-aware processing
     * try (Stream<List<Report>> reports = callableQuery.streamAllResultSets(
     *         (rs, columnLabels) -> {
     *         List<Report> list = new ArrayList<>();
     *         while (rs.next()) {
     *             Report report = new Report();
     *             // Process based on available columns
     *             if (columnLabels.contains("status")) {
     *                 report.setStatus(rs.getString("status"));
     *             }
     *             list.add(report);
     *         }
     *         return list;
     *     })) {
     *     reports.forEach(this::processReports);
     * }
     * }</pre>
     *
     * @param <R> the type of result extracted from each ResultSet
     * @param resultExtractor the extractor used to process each ResultSet with column labels.
     *                        Must not be {@code null}. The ResultSet will be closed after extraction.
     * @return A stream of R extracted from all ResultSets returned by the executed procedure
     * @throws IllegalStateException if this query is closed when the stream is created or before its deferred execution begins
     * @throws IllegalArgumentException if {@code resultExtractor} is {@code null}; this query is then closed
     * @throws UncheckedSQLException if executing the statement or reading a result set fails while the returned stream is consumed,
     *         or draining the remaining results fails when it is closed, or the result extractor throws {@code SQLException}
     * @throws UnsupportedOperationException if an invoked result extractor returns a {@link ResultSet} during stream consumption
     * @see #queryAllResultSets(BiResultExtractor)
     * @see BiResultExtractor
     */
    @Beta
    @LazyEvaluation
    public <R> Stream<R> streamAllResultSets(final Jdbc.BiResultExtractor<? extends R> resultExtractor)
            throws IllegalStateException, IllegalArgumentException, UncheckedSQLException, UnsupportedOperationException {
        assertNotClosed();

        checkArgNotNull(resultExtractor, cs.resultExtractor);

        return extractResults(resultSetStream(), resultExtractor, this);
    }

    @SuppressWarnings("resource")
    private Stream<ResultSet> resultSetStream() {
        return Stream.just(this).flatMap(query -> {
            final ObjIteratorEx<ResultSet> iter = query.executeDeferred(AbstractQuery::executeForResultSets);
            // A callback can close the outer stream during execute(). flatMap closes a child
            // it can no longer accept, so the child must already own the result iterator.
            return wrapResultSetIterator(iter);
        }).onClose(this::closeAfterExecutionIfAllowed);
    }

    Stream<ResultSet> wrapResultSetIterator(final ObjIteratorEx<ResultSet> iter) {
        try {
            return Stream.of(iter).onClose(() -> closeAllResultsAndQueryIfAllowed(iter, null));
        } catch (final Throwable failure) { // NOSONAR - ensure iter is closed and drained if wrapping fails
            closeAllResultsAndQueryIfAllowed(iter, failure);
            throw failure;
        }
    }

    static <R> Stream<R> extractResults(final Stream<ResultSet> results, final Jdbc.ResultExtractor<? extends R> extractor) {
        return extractResults(results, extractor, null);
    }

    private static <R> Stream<R> extractResults(final Stream<ResultSet> results, final Jdbc.ResultExtractor<? extends R> extractor,
            final AbstractQuery<?, ?> query) {
        final QueryIterator<R> traversal = new QueryIterator<>(ResultShape.forExtractor(extractor, false), query);
        if (extractor == ResultExtractor.TO_DATASET) {
            return wrapDatasetExtraction(results, traversal);
        }
        if (extractor instanceof final Jdbc.ListReader<? extends R> reader) {
            if (reader instanceof Jdbc.SkippableResultExtractor<?>) {
                // Bean lists are opaque to ResultShape. Their built-in mappers record handle ownership
                // directly, while count() can still drain the cursor without constructing any beans.
                traversal.priorResults = new JdbcUtil.ResultHandles();
                traversal.inputs = DaoImpl.BoundInputs.forStream(query);
            }
            final BooleanSupplier cancelled = () -> traversal.iterator == null;
            return traversal.wrapBuiltIn(results.mapE(rs -> JdbcUtil.readAndCloseList(rs, reader, cancelled, traversal.skipping)));
        }
        return traversal.wrap(results.mapE(rs -> JdbcUtil.extractAndCloseResultSet(rs, extractor)));
    }

    static <R> Stream<R> extractResults(final Stream<ResultSet> results, final Jdbc.BiResultExtractor<? extends R> extractor) {
        return extractResults(results, extractor, null);
    }

    private static <R> Stream<R> extractResults(final Stream<ResultSet> results, final Jdbc.BiResultExtractor<? extends R> extractor,
            final AbstractQuery<?, ?> query) {
        if (extractor instanceof final Jdbc.BiListReader<? extends R> reader) {
            return extractResults(results, Jdbc.asListReader(reader, true), query);
        }
        final QueryIterator<R> traversal = new QueryIterator<>(ResultShape.forExtractor(extractor, false), query);
        if (extractor == BiResultExtractor.TO_DATASET) {
            return wrapDatasetExtraction(results, traversal);
        }
        final BooleanSupplier cancelled = () -> traversal.iterator == null;
        return traversal.wrap(results.mapE(rs -> JdbcUtil.extractAndCloseResultSet(rs, extractor, cancelled)));
    }

    @SuppressWarnings("unchecked")
    private static <R> Stream<R> wrapDatasetExtraction(final Stream<ResultSet> results, final QueryIterator<R> traversal) {
        // TO_DATASET reads its own metadata: reading the column labels first doubled the metadata calls per result set.
        // Check cancellation during both metadata and row reads so a close does not buffer the rest of the cursor.
        final BooleanSupplier cancelled = () -> traversal.iterator == null;
        final ResultExtractor<?> toDataset = (Jdbc.OwnedDatasetExtractor) rs -> JdbcUtil.extractDataUnlessCancelled(rs, cancelled);
        return traversal.wrapBuiltIn(results.mapE(rs -> (R) JdbcUtil.extractAndCloseResultSet(rs, toDataset)));
    }

    /**
     * Preserves failures from the query's own lazy traversal when closing its source stream also fails.
     * The source already owns result-set cleanup and the query's automatic-close policy. Closing it
     * before rethrowing a traversal failure prevents a terminal operation's cleanup from replacing
     * that failure. Operations subsequently attached by the caller retain their normal stream behavior.
     *
     * <p>A checked exception thrown without being declared (by a Kotlin or sneaky-throwing row mapper, extractor or
     * driver, or by a close handler) is handled as any other failure.</p>
     *
     * <p>A close while a driver call of the traversal is in progress (from one of its callbacks, or from another thread)
     * cancels the row callbacks at once and leaves the physical close to the traversal, which performs it as soon as the
     * driver call returns. A close from another thread is never lost: the traversal announces itself before it reads the
     * iterator, so either the close sees the traversal, or the traversal sees the close and closes the source itself
     * without starting another driver call. A call after the close releases the source if it is still open.</p>
     *
     * @param <T> the stream element type
     */
    private static final class QueryIterator<T> extends ObjIteratorEx<T> {
        // The close handshake runs across threads: with a stale traversal marker or a stale iterator, a close from another
        // thread could be left to a traversal that has already finished, and nobody would close the source.
        private final AtomicReference<Stream<T>> source = new AtomicReference<>();
        private final ResultShape shape;
        private final Jdbc.MixedRead mixed;
        private volatile DaoImpl.BoundInputs inputs;
        private volatile AbstractQuery<?, ?> pendingQuery;
        private volatile WeakIdentityConcurrentMap<Boolean> directInputs;
        private volatile JdbcUtil.ResultHandles priorResults;
        private boolean skipping;
        private boolean lookAhead;
        private volatile T buffered;
        private volatile Iterator<T> iterator;
        private volatile ObjIteratorEx<T> activeRows;
        // The thread inside a driver call or callback of the traversal, or null.
        private volatile Thread traversingThread;

        QueryIterator(final ResultShape shape, final AbstractQuery<?, ?> query) {
            this(shape, query, null);
            // Only streams of whole, mapper-owned results need to track aliases across cursors.
            if (shape != ResultShape.OTHER) {
                priorResults = new JdbcUtil.ResultHandles();
            }
        }

        QueryIterator(final ResultShape shape, final AbstractQuery<?, ?> query, final Jdbc.MixedRead mixed) {
            this.shape = shape;
            this.mixed = mixed;
            inputs = shape == ResultShape.OTHER ? null : DaoImpl.BoundInputs.forStream(query);
            pendingQuery = query;
        }

        private JdbcUtil.HandleProtection protectInputs() {
            // Binding the first handle creates the table. Capture it at traversal, just before
            // deferred execution, and retain it through cleanup even if the query closes first.
            final AbstractQuery<?, ?> query = pendingQuery;
            if (query != null) {
                directInputs = query.boundHandles;
                pendingQuery = null;
            }
            return JdbcUtil.HandleProtection.enter(directInputs);
        }

        Stream<T> wrapBuiltIn(final Stream<T> source) {
            // Terminal loops call hasNext() before next(). Only a complete built-in result
            // can be advertised, as cancellation may still discard one during a row read.
            // Arbitrary result extractors must keep their original next()-only timing.
            lookAhead = true;
            return wrap(source);
        }

        Stream<T> wrap(final Stream<T> source) {
            this.source.set(source);
            iterator = Stream.iteratorWithoutCloseWarning(source);
            return Stream.of(this).onClose(this::closeResource);
        }

        void attachRows(final ObjIteratorEx<T> rows) {
            activeRows = rows;
            if (iterator == null) {
                // The driver closed the stream during execute(), before there was a cursor.
                rows.closeResource();
            }
        }

        @Override
        public boolean hasNext() {
            if (!lookAhead) {
                return hasNextCursor();
            }
            if (buffered != null) {
                return iterator != null;
            }
            return consumeNext(false, true) != null;
        }

        private boolean hasNextCursor() {
            // A filter can read and materialize a locator here, even if no row reaches next().
            final DaoImpl.BoundInputs borrowed = inputs;
            final Object previous = DaoImpl.BoundInputs.enter(borrowed);
            try (var protection = protectInputs()) {
                return checkNext();
            } catch (final Throwable primaryFailure) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                closeAfterFailure(primaryFailure);
                throw primaryFailure;
            } finally {
                if (previous != borrowed) {
                    DaoImpl.BoundInputs.restore(previous);
                }
            }
        }

        private boolean checkNext() {
            // Announce the traversal before reading the iterator. A concurrent close then either sees it and defers the
            // physical close, or has already cleared the iterator, so no driver call starts after the source closed.
            // A call from a callback of the traversal keeps the outer traversal's marker.
            final Thread outer = traversingThread;
            traversingThread = Thread.currentThread();
            final boolean present;
            try {
                final Iterator<T> current = iterator;
                present = current != null && current.hasNext();
            } finally {
                traversingThread = outer;
            }
            if (iterator == null) {
                // A close during traversal leaves the source open for the reader to close.
                // This also covers a close that ran before the current call.
                closeResource();
                return false;
            }
            return present;
        }

        @Override
        public void advance(final long n) {
            skipValues(n);
        }

        @Override
        public long count() {
            return skipValues(Long.MAX_VALUE);
        }

        private long skipValues(final long limit) {
            long skipped = 0;
            while (skipped < limit && (buffered != null || hasNextCursor())) {
                // Bypass lookahead so counting a bean list still drains without mapping it.
                if (consumeNext(true, false) == null && lookAhead) {
                    break;
                }
                skipped++;
            }
            return skipped;
        }

        @Override
        public T next() {
            return consumeNext(false, false);
        }

        private T consumeNext(final boolean skip, final boolean prefetch) {
            // The mapper can run after the DAO returns or on another thread. A null
            // scope also matters here. It masks an unrelated DAO reading a nested stream.
            final DaoImpl.BoundInputs borrowed = inputs;
            final Object previous = DaoImpl.BoundInputs.enter(borrowed);
            final JdbcUtil.ResultHandles prior = priorResults;
            final boolean ready = buffered != null;
            try (var protection = protectInputs();
                 var earlier = prior == null ? null : ready ? prior.protect() : prior.beginResult(skip)) {
                // Finish a cursor lookup before extraction even for a direct next(). Once a
                // row iterator is attached, its own next() already checks for closure.
                if (!ready && activeRows == null && !checkNext()) {
                    if (prefetch || skip && lookAhead) {
                        return null;
                    }
                    throw new NoSuchElementException(iterator == null ? "Query stream is closed" : "No further query result");
                }
                final Thread outer = traversingThread;
                traversingThread = Thread.currentThread();
                final Iterator<T> current;
                final T value;
                final boolean previousSkip = skipping;
                skipping = skip;
                try {
                    current = iterator;
                    // Preserve custom mapper callbacks. Skip built-in row readers before they fetch handles.
                    if (ready && current != null) {
                        value = buffered;
                        buffered = null;
                    } else if (skip && current != null && JdbcUtil.discardPrefetchedRow(activeRows, shape != ResultShape.OTHER)) {
                        value = null;
                    } else {
                        value = current == null ? null : current.next();
                    }
                    if (prefetch && value != null) {
                        if (prior != null) {
                            prior.buffer(earlier);
                        }
                        buffered = value;
                    }
                } catch (final Throwable failure) { // NOSONAR - a later row or cursor close may strand earlier mapped handles
                    if (shape == ResultShape.OTHER && prior != null && !ready) {
                        prior.failBeans(earlier, failure);
                    }
                    throw failure;
                } finally {
                    skipping = previousSkip;
                    traversingThread = outer;
                }
                if (prefetch) {
                    if (iterator == null) {
                        closeResource();
                        return null;
                    }
                    return value;
                }
                if (iterator == null) {
                    try {
                        closeResource();
                    } catch (final Throwable failure) { // NOSONAR - deferred close prevented delivery of the value just read
                        if (mixed != null && value != null) {
                            mixed.release(value, failure);
                        } else if (shape != ResultShape.OTHER && value != null) {
                            JdbcUtil.releaseUndeliveredOutputs(List.of(), failure, value, shape);
                        } else if (prior != null && value != null) {
                            prior.failBeans(earlier, failure);
                        }
                        throw failure;
                    }
                    if (current == null) {
                        if (skip && lookAhead) {
                            return null;
                        }
                        throw new NoSuchElementException("Query stream is closed");
                    }
                }
                // A failed deferred close above already releases the undelivered value.
                if (prior != null && value != null) {
                    if (ready) {
                        prior.finishBuffered(value, shape, skip);
                    } else {
                        prior.finishResult(value, shape, earlier);
                    }
                }
                return value;
            } catch (final Throwable primaryFailure) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                final boolean cancelled = primaryFailure instanceof JdbcUtil.ResultReadCancelled && iterator == null;
                closeAfterFailure(primaryFailure);
                if (cancelled && (prefetch || skip) && primaryFailure.getSuppressed().length == 0) {
                    return null;
                }
                throw primaryFailure;
            } finally {
                if (mixed != null) {
                    mixed.delivered();
                }
                if (previous != borrowed) {
                    DaoImpl.BoundInputs.restore(previous);
                }
            }
        }

        private void discardBuffered() {
            final T value = buffered;
            buffered = null;
            final JdbcUtil.ResultHandles prior = priorResults;
            if (prior == null) {
                return;
            }
            // A peek transfers no handles. Restore both bound-input and earlier
            // result protection before discarding, even when another thread closes.
            final DaoImpl.BoundInputs borrowed = inputs;
            final Object previous = DaoImpl.BoundInputs.enter(borrowed);
            try (var protection = protectInputs();
                 var earlier = prior.protect()) {
                prior.finishBuffered(value, shape, true);
            } finally {
                if (previous != borrowed) {
                    DaoImpl.BoundInputs.restore(previous);
                }
            }
        }

        @Override
        public void closeResource() {
            iterator = null;
            final Thread traverser = traversingThread;
            if (traverser != null) {
                // Cancel row callbacks now, but defer the physical close. Connector/J drains
                // unread results on close and cannot safely re-enter next() or getResultSet().
                // Only the traversing thread may call rows.closeResource(): the row iterator's fields are
                // unsynchronized. Another thread sets its volatile cancellation flag instead, which also stops
                // a scan whose filter rejects every row. The traversal closes the source once it sees the
                // cleared iterator.
                if (Thread.currentThread() == traverser) {
                    final ObjIteratorEx<T> rows = activeRows;
                    if (rows != null) {
                        rows.closeResource();
                    }
                } else {
                    JdbcUtil.cancelRows(activeRows);
                }
            } else {
                // Claimed once: the traversal and a closing thread can both get here.
                final Stream<T> owned = source.getAndSet(null);
                if (owned != null) {
                    Throwable failure = null;
                    try {
                        if (buffered != null) {
                            discardBuffered();
                        }
                    } catch (final Throwable discardFailure) { // NOSONAR - the source must still be closed
                        failure = discardFailure;
                    } finally {
                        activeRows = null;
                        inputs = null;
                        pendingQuery = null;
                        directInputs = null;
                        priorResults = null;
                        failure = JdbcFailures.closeAndMerge(owned, failure);
                    }
                    if (failure != null) {
                        throw JdbcFailures.rethrow(failure);
                    }
                }
            }
        }

        private void closeAfterFailure(final Throwable primaryFailure) {
            try {
                closeResource();
            } catch (final Throwable closeFailure) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                if (primaryFailure instanceof JdbcUtil.ResultReadCancelled) {
                    // Cancellation is a traversal signal. Keep a genuine deferred close failure visible to the caller.
                    JdbcFailures.addSuppressed(closeFailure, primaryFailure);
                    throw closeFailure;
                }
                JdbcFailures.propagateCleanupFailure(primaryFailure, closeFailure);
            }
        }
    }

    /**
     * Closes the result set read by a {@code stream(...)} overload. A MySQL Connector/J streaming wrapper (see
     * {@link ResultSetProxy#wrap(ResultSet, boolean)}, such as the first result of a {@link CallableQuery}) reads the rest of
     * the statement's results on close, and that read can meet an error the statement raised after the rows read (a stored
     * procedure's {@code SIGNAL} after its first {@code SELECT}). That failure is thrown, as by {@code list(...)}, instead of
     * only being logged: a failed statement must not look successful. So is the failure of a wrapper that reads the
     * statement's remaining results on close (the first result of a reusable {@code CallableQuery}, see
     * {@link ResultSetProxy#reportsStatementErrorOnClose()}). Other result sets are closed quietly.
     *
     * <p>If closing the cursor fails, its handler still applies the query's automatic-close policy,
     * releasing a data-source query's connection. An ordinary close failure is suppressed on a traversal failure.
     * The first {@link VirtualMachineError} takes precedence (see {@link QueryIterator}).</p>
     *
     * @param rs the result set to close
     * @throws UncheckedSQLException if closing a result set that reports its statement's errors on close fails: a MySQL
     *         Connector/J streaming wrapper reading the rest of the results, or the first result of a reusable
     *         {@code CallableQuery} reading the statement's remaining results
     */
    private static void closeStreamedResultSet(final ResultSet rs) throws UncheckedSQLException {
        if (!(rs instanceof final ResultSetProxy proxy && proxy.reportsStatementErrorOnClose())) {
            JdbcUtil.closeQuietly(rs);
            return;
        }

        try {
            rs.close();
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Checks the query at first traversal and preserves the execution failure if automatic cleanup also fails.
     *
     * @param <T> a cursor or an iterator over the statement's results
     * @param execute the JDBC operation to run
     * @return the cursor or iterator produced by the deferred execution
     * @throws IllegalStateException if this query has been closed, or its transaction has completed
     * @throws UncheckedSQLException if the driver reports an SQL failure
     */
    private <T> T executeDeferred(final Throwables.Function<AbstractQuery<?, ?>, T, SQLException> execute) {
        assertNotClosedForDeferredExecution();

        try {
            return execute.apply(this);
        } catch (final SQLException e) {
            final UncheckedSQLException primaryFailure = new UncheckedSQLException(e);
            closeAfterExecutionIfAllowed(primaryFailure);
            throw primaryFailure;
        } catch (final Throwable primaryFailure) { //NOSONAR - drivers can also throw undeclared checked exceptions
            closeAfterExecutionIfAllowed(primaryFailure);
            throw primaryFailure;
        }
    }

    /**
     * Closes the result-set iterator and drains any trailing results when the still-open statement will be reused. The query
     * itself stays open: see {@link #closeAllResultsAndQueryIfAllowed(ObjIteratorEx, Throwable)}. Nothing is drained if
     * {@code iter} is {@code null} (iteration never started, e.g. because the execution failed), if the iterator already found
     * the end of the statement's results, if the statement reports itself closed (see {@link #isStatementKnownClosed()}), or if
     * closing the iterator read the remaining results to their end as MySQL Connector/J streamed results.
     *
     * <p>A failure of the streaming detection itself (a runtime exception, an {@code Error} other than a
     * {@code VirtualMachineError}, or an undeclared checked exception of the driver or pool proxy) is no cleanup failure: it is
     * only logged, and the results count as not streamed.</p>
     *
     * @param iter the iterator over the query's result sets, or {@code null} if iteration never started
     * @param primaryFailure the pending execution failure, or {@code null} if there is none
     * @return the failure to propagate, or {@code null} if there is none: the first one, with later failures suppressed on it,
     *         except that the first {@link VirtualMachineError} takes precedence
     */
    private Throwable closeAllResults(final ObjIteratorEx<ResultSet> iter, final Throwable primaryFailure) {
        Throwable cleanupPrimary = primaryFailure;

        try {
            if (iter != null) {
                iter.closeResource();
            }
        } catch (final UncheckedSQLException cleanupFailure) {
            // Reading the remaining MySQL streaming results failed; unwrapped like JdbcUtil.hasNextResultSet.
            cleanupPrimary = JdbcFailures.mergePreservingVmError(cleanupPrimary, JdbcFailures.sqlCause(cleanupFailure));
        } catch (final Throwable cleanupFailure) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            cleanupPrimary = JdbcFailures.mergePreservingVmError(cleanupPrimary, cleanupFailure);
        } finally {
            try {
                // Only drain when execution succeeded and produced a result iterator.
                // Draining a statement after execute() failed triggers spurious driver errors.
                // WHY the end-of-results test: such a statement has nothing left to drain, and the streaming decision of an
                // iterator that never saw a result set would be a fresh detection (up to six JDBC calls, from getFetchSize()
                // to getDriverName()) after a completed read.
                // WHY the streaming check: iter.closeResource() read every remaining MySQL Connector/J streamed result to its
                // end, and such a statement must not be advanced again (see CallableQuery.drainRemainingResultsForOutParams).
                // The iterator's own decision is used, so that a second detection cannot disagree with it. It was cached by
                // iter.closeResource() above, which decides it for an iterator that has not found the end of the results (a
                // failed detection counts as not streamed), so this call runs no JDBC call and cannot fail.
                if (iter != null && !isCloseAfterExecution && !isClosed && !JdbcUtil.hasReachedEndOfResults(iter) && !JdbcUtil.streamsMySqlResults(iter)) {
                    JdbcUtil.discardBufferedResults(stmt, iter);
                }
            } catch (final Throwable cleanupFailure) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                cleanupPrimary = JdbcFailures.mergePreservingVmError(cleanupPrimary, cleanupFailure);
            }
        }

        return cleanupPrimary;
    }

    /**
     * Closes the results as {@link #closeAllResults(ObjIteratorEx, Throwable)} does, and then this query if automatic closing is
     * enabled. Returns normally if {@code primaryFailure} remains the failure to propagate: the caller rethrows it. Otherwise the
     * new failure is thrown as is, also a checked {@code SQLException}, which {@code Stream.close()} converts for a stream.
     *
     * @param iter the iterator over the query's result sets, or {@code null} if iteration never started
     * @param primaryFailure the pending execution failure, or {@code null} if there is none
     */
    final void closeAllResultsAndQueryIfAllowed(final ObjIteratorEx<ResultSet> iter, final Throwable primaryFailure) {
        final Throwable cleanupPrimary = closeAllResults(iter, primaryFailure);
        // Pass on a promoted VM error so that a later close failure cannot displace it.
        closeAfterExecutionIfAllowed(cleanupPrimary);

        if (cleanupPrimary != primaryFailure) {
            throw JdbcFailures.rethrow(cleanupPrimary);
        }
    }

    /**
     * Drains all remaining result sets and update counts from the statement when it will be kept open
     * ({@code isCloseAfterExecution == false}), so the statement can be executed again safely. Does nothing
     * when the statement will be closed anyway, when this query has already been closed (closing the
     * statement already released its results), or when the statement reports itself closed (see
     * {@link #isStatementKnownClosed()}; a failure of that check counts as "not closed", so the drain is attempted).
     * A drain failure propagates if there is no primary failure or if it is the first {@link VirtualMachineError}.
     * Otherwise it is suppressed on {@code primaryFailure}. Suppressing an undeclared {@link InterruptedException}
     * restores the thread's interrupt status.
     *
     * @param primaryFailure the pending failure, or {@code null} if there is none
     * @throws SQLException if draining the remaining results fails and {@code primaryFailure} is {@code null}
     */
    final void discardRemainingResultsIfStatementWillBeReused(final Throwable primaryFailure) throws SQLException {
        // A query closed by the caller before its stream is closed has no reusable statement left: draining
        // it would only make Stream.close() fail with the driver's "statement is closed" SQLException.
        if (!isCloseAfterExecution && !isClosed) {
            try {
                if (!isStatementKnownClosed()) {
                    JdbcUtil.discardRemainingResults(stmt, false, null);
                }
            } catch (final Throwable cleanupFailure) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                JdbcFailures.propagateCleanupFailure(primaryFailure, cleanupFailure);
            }
        }
    }

    /**
     * Tests whether the statement reports itself closed, so that its remaining results need no drain. A failure of the
     * observation itself (an older driver or pool proxy throwing {@code SQLFeatureNotSupportedException} or
     * {@code AbstractMethodError}, or an undeclared checked exception) counts as "not closed", so the drain is attempted
     * as before the check existed; a {@link VirtualMachineError} is rethrown, and the thread's interrupt status is restored
     * for an {@link InterruptedException}.
     *
     * @return {@code true} only if {@code stmt.isClosed()} returned {@code true}
     */
    final boolean isStatementKnownClosed() {
        // WHY a failure is not propagated: the check only spares a drain of a closed statement, so it must not make
        // query2ResultSets(...) or the close of streamAllResultSets(...) fail where the drain itself succeeds.
        return JdbcUtil.isStatementKnownClosed(stmt);
    }

    /**
     * Checks whether the query returns at least one row.
     *
     * <p>This method executes the supplied SQL and checks only whether the cursor advances.
     * For example, {@code SELECT COUNT(*) FROM users} returns one row even when the table
     * is empty, so {@code exists()} returns {@code true} for that query.</p>
     *
     * <p>Driver buffering and result-set cleanup may still fetch additional rows.
     * Limit the SQL result itself when reducing database work is important.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (PreparedQuery query = JdbcUtil.prepareQuery(conn, "SELECT 1 FROM users WHERE email = ?")) {
     *     boolean userExists = query.setString(1, "john@example.com").exists();
     * }
     * }</pre>
     *
     * @return {@code true} if there is at least one record found, {@code false} otherwise
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first row fails; also if closing a consumed result set fails
     * @see #notExists()
     * @see #count()
     */
    public boolean exists() throws IllegalStateException, SQLException {
        assertNotClosed();

        return readResultSet(ResultSet::next);
    }

    /**
     * Checks whether the query returns no rows. This is the inverse of {@link #exists()}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (PreparedQuery query = JdbcUtil.prepareQuery(conn, "SELECT 1 FROM users WHERE email = ?")) {
     *     boolean emailAvailable = query.setString(1, "newuser@example.com").notExists();
     * }
     * }</pre>
     *
     * @return {@code true} if there are no records found, {@code false} if at least one record exists
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the first row fails; also if closing a consumed result set fails
     * @see #exists()
     */
    @Beta
    public boolean notExists() throws IllegalStateException, SQLException {
        return !exists();
    }

    /**
     * Executes the given RowConsumer if a record exists in the result set.
     *
     * <p>This method combines existence checking with conditional processing.
     * If at least one row is found, the consumer is called with the first row's ResultSet.</p>
     *
     * <p><b>Note:</b> Only the first row is processed even if multiple rows exist.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process user if found
     * JdbcUtil.prepareQuery(conn, "SELECT * FROM users WHERE id = ?")
     *     .setLong(1, userId)
     *     .ifExists(rs -> {
     *         String name = rs.getString("name");
     *         String email = rs.getString("email");
     *         sendWelcomeEmail(name, email);
     *     });
     * }</pre>
     *
     * @param rowConsumer the consumer to process the first row if it exists. Must not be {@code null}.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowConsumer} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the first row fails, or the row consumer throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @see #ifExistsOrElse(RowConsumer, Throwables.Runnable)
     */
    public void ifExists(final Jdbc.RowConsumer rowConsumer) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowConsumer, cs.rowConsumer);

        readResultSet(rs -> {
            if (rs.next()) {
                rowConsumer.accept(rs);
            }
            return null;
        });
    }

    /**
     * Executes the given BiRowConsumer if a record exists in the result set.
     *
     * <p>This method is similar to {@link #ifExists(RowConsumer)} but provides access
     * to column labels along with the ResultSet, enabling column-aware processing.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process user with dynamic column handling
     * JdbcUtil.prepareQuery(conn, "SELECT * FROM users WHERE id = ?")
     *     .setLong(1, userId)
     *     .ifExists((rs, labels) -> {
     *         User user = new User();
     *         user.setId(rs.getLong("id"));
     *
     *         // Only process columns that exist
     *         if (labels.contains("middle_name")) {
     *             user.setMiddleName(rs.getString("middle_name"));
     *         }
     *         processUser(user);
     *     });
     * }</pre>
     *
     * @param rowConsumer the consumer to process the first row with column labels if it exists. Must not be {@code null}.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowConsumer} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the first row fails, or the row consumer throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @see #ifExistsOrElse(BiRowConsumer, Throwables.Runnable)
     */
    public void ifExists(final Jdbc.BiRowConsumer rowConsumer) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowConsumer, cs.rowConsumer);

        readResultSet(rs -> {
            if (rs.next()) {
                rowConsumer.accept(rs, JdbcUtil.getColumnLabels(rs));
            }
            return null;
        });
    }

    /**
     * Executes the given RowConsumer if a record exists, otherwise executes the orElseAction.
     *
     * <p>This method provides a complete conditional execution pattern: process the first row
     * if it exists, or execute an alternative action if no rows are found.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Load user or create default
     * JdbcUtil.prepareQuery(conn, "SELECT * FROM users WHERE id = ?")
     *     .setLong(1, userId)
     *     .ifExistsOrElse(
     *         rs -> {
     *             // User found - load data
     *             currentUser = new User(
     *                 rs.getLong("id"),
     *                 rs.getString("name"),
     *                 rs.getString("email")
     *             );
     *         },
     *         () -> {
     *             // User not found - create default
     *             currentUser = User.createDefault(userId);
     *             saveUser(currentUser);
     *         }
     *     );
     * }</pre>
     *
     * @param rowConsumer the consumer to process the first row if it exists. Must not be {@code null}.
     * @param orElseAction the action to execute if no record exists (invoked after the empty {@code ResultSet}, and this query unless
     *        {@code closeAfterExecution(false)} is set, has been closed). Must not be {@code null}.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowConsumer} or {@code orElseAction} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the first row fails, or the row consumer or alternative action throws {@code
     *         SQLException}; also if closing a consumed result set fails
     */
    public void ifExistsOrElse(final Jdbc.RowConsumer rowConsumer, final Throwables.Runnable<SQLException> orElseAction)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowConsumer, cs.rowConsumer);
        checkArgNotNull(orElseAction, cs.orElseAction);

        final boolean found = readResultSet(rs -> {
            if (rs.next()) {
                rowConsumer.accept(rs);
                return true;
            }
            return false;
        });
        if (!found) {
            // Run orElseAction only after closing the empty ResultSet (and this query, unless closeAfterExecution(false))
            // so fallback DB writes do not deadlock on a held connection or fail on an open streaming cursor.
            orElseAction.run();
        }
    }

    /**
     * Executes the given BiRowConsumer if a record exists, otherwise executes the orElseAction.
     *
     * <p>This method is similar to {@link #ifExistsOrElse(RowConsumer, Throwables.Runnable)}
     * but provides access to column labels for column-aware processing.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Load configuration or use defaults
     * JdbcUtil.prepareQuery(conn, "SELECT * FROM config WHERE app_id = ?")
     *     .setString(1, appId)
     *     .ifExistsOrElse(
     *         (rs, labels) -> {
     *             // Load existing configuration
     *             config = new Config();
     *             config.setAppId(rs.getString("app_id"));
     *
     *             // Handle optional columns
     *             if (labels.contains("custom_settings")) {
     *                 config.setCustomSettings(rs.getString("custom_settings"));
     *             }
     *         },
     *         () -> {
     *             // Create default configuration
     *             config = Config.createDefault(appId);
     *             insertDefaultConfig(config);
     *         }
     *     );
     * }</pre>
     *
     * @param rowConsumer the consumer to process the first row with column labels if it exists. Must not be {@code null}.
     * @param orElseAction the action to execute if no record exists (invoked after the empty {@code ResultSet}, and this query unless
     *        {@code closeAfterExecution(false)} is set, has been closed). Must not be {@code null}.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowConsumer} or {@code orElseAction} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the first row fails, or the row consumer or alternative action throws {@code
     *         SQLException}; also if closing a consumed result set fails
     */
    public void ifExistsOrElse(final Jdbc.BiRowConsumer rowConsumer, final Throwables.Runnable<SQLException> orElseAction)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowConsumer, cs.rowConsumer);
        checkArgNotNull(orElseAction, cs.orElseAction);

        final boolean found = readResultSet(rs -> {
            if (rs.next()) {
                rowConsumer.accept(rs, JdbcUtil.getColumnLabels(rs));
                return true;
            }
            return false;
        });
        if (!found) {
            orElseAction.run();
        }
    }

    /**
     * Counts all records returned by the query by iterating through the entire result set.
     *
     * <p><b>Warning:</b> This method is deprecated because it can be inefficient and may be misused.
     * It retrieves and counts ALL rows from the database, which can be very slow for large result sets.
     * Consider using {@code SELECT COUNT(*) FROM ...} queries instead for better performance.</p>
     *
     * <p><b>Alternative Approach:</b></p>
     * <pre>{@code
     * // Better: Use COUNT(*) query
     * int count = JdbcUtil.prepareQuery(conn, "SELECT COUNT(*) FROM users WHERE status = ?")
     *     .setString(1, "active")
     *     .queryForInt()
     *     .orElse(0);
     *
     * // Instead of:
     * int materializedCount = JdbcUtil.prepareQuery(conn, "SELECT * FROM users WHERE status = ?")
     *     .setString(1, "active")
     *     .count();   // Inefficient!
     * }</pre>
     *
     * @return The total number of records in the result set
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the query or reading the result set fails; also if closing a consumed result set fails
     * @throws ArithmeticException if the row count exceeds {@link Integer#MAX_VALUE}
     * @see #queryForInt()
     * @see #count(RowFilter)
     * @deprecated This method is inefficient for large result sets. Use {@code SELECT COUNT(*)} queries instead.
     */
    @Deprecated
    public int count() throws IllegalStateException, SQLException, ArithmeticException {
        assertNotClosed();

        return readResultSet(rs -> {
            int cnt = 0;

            while (rs.next()) {
                cnt = Math.incrementExact(cnt);
            }

            return cnt;
        });
    }

    /**
     * Counts the number of rows that match the given row filter.
     *
     * <p>This method iterates through all rows in the result set and counts only those
     * that satisfy the provided filter condition. While more flexible than {@link #count()},
     * it still requires fetching all rows and can be inefficient for large result sets.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Count premium users from a user query
     * int premiumCount = JdbcUtil.prepareQuery(conn, "SELECT * FROM users WHERE created_date > ?")
     *     .setDate(1, lastMonth)
     *     .count(rs -> rs.getBoolean("is_premium") && rs.getDouble("balance") > 0);
     *
     * System.out.println("Premium users with positive balance: " + premiumCount);
     * }</pre>
     *
     * @param rowFilter the filter to apply to each row. Only rows where this returns {@code true} are counted. Must not be {@code null}.
     * @return The count of rows that match the filter
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the result set fails, or the row filter throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @throws ArithmeticException if the matching row count exceeds {@link Integer#MAX_VALUE}
     * @see #count(BiRowFilter)
     * @see #anyMatch(RowFilter)
     */
    @Beta
    public int count(final Jdbc.RowFilter rowFilter) throws IllegalStateException, IllegalArgumentException, SQLException, ArithmeticException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);

        return readResultSet(rs -> {
            int cnt = 0;

            while (rs.next()) {
                if (rowFilter.test(rs)) {
                    cnt = Math.incrementExact(cnt);
                }
            }

            return cnt;
        });
    }

    /**
     * Counts the number of rows that match the given BiRowFilter.
     *
     * <p>This method provides column-aware counting, where the filter has access to both
     * the ResultSet and the column labels. This allows for dynamic filtering based on
     * which columns are present in the result set.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Count rows with specific conditions based on available columns
     * int validCount = JdbcUtil.prepareQuery(conn, "SELECT * FROM products")
     *     .count((rs, labels) -> {
     *         // Always check required fields
     *         if (rs.getDouble("price") <= 0) return false;
     *
     *         // Additional check only if column exists
     *         if (labels.contains("discontinued")) {
     *             return !rs.getBoolean("discontinued");
     *         }
     *         return true;
     *     });
     * }</pre>
     *
     * @param rowFilter the filter to apply to each row with column labels. Must not be {@code null}.
     * @return The count of rows that match the filter
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the result set fails, or the row filter throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @throws ArithmeticException if the matching row count exceeds {@link Integer#MAX_VALUE}
     * @see #count(RowFilter)
     */
    @Beta
    public int count(final Jdbc.BiRowFilter rowFilter) throws IllegalStateException, IllegalArgumentException, SQLException, ArithmeticException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);

        return readResultSet(rs -> {
            List<String> columnLabels = null;
            int cnt = 0;

            while (rs.next()) {
                if (columnLabels == null) {
                    columnLabels = JdbcUtil.getColumnLabels(rs);
                }

                if (rowFilter.test(rs, columnLabels)) {
                    cnt = Math.incrementExact(cnt);
                }
            }

            return cnt;
        });
    }

    /**
     * Checks if any row in the result set matches the given row filter.
     *
     * <p>This method short-circuits and returns {@code true} as soon as a matching row is found,
     * making it efficient for checking existence of records matching specific criteria.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Check if any order is pending
     * boolean hasPendingOrders = JdbcUtil.prepareQuery(conn,
     *         "SELECT * FROM orders WHERE customer_id = ? AND date >= ?")
     *     .setLong(1, customerId)
     *     .setDate(2, startDate)
     *     .anyMatch(rs -> "PENDING".equals(rs.getString("status")));
     *
     * if (hasPendingOrders) {
     *     notifyCustomer("You have pending orders");
     * }
     * }</pre>
     *
     * @param rowFilter the filter to test each row. Must not be {@code null}.
     * @return {@code true} if any row matches the filter, {@code false} if no rows match or result set is empty
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the result set fails, or the row filter throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @see #allMatch(RowFilter)
     * @see #noneMatch(RowFilter)
     */
    public boolean anyMatch(final Jdbc.RowFilter rowFilter) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);

        return readResultSet(rs -> {
            while (rs.next()) {
                if (rowFilter.test(rs)) {
                    return true;
                }
            }

            return false;
        });
    }

    /**
     * Checks if any row in the result set matches the given BiRowFilter.
     *
     * <p>This method provides column-aware matching with short-circuit evaluation.
     * It returns {@code true} as soon as a matching row is found.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Check if any product has invalid data considering available columns
     * boolean hasInvalidProducts = JdbcUtil.prepareQuery(conn, "SELECT * FROM products")
     *     .anyMatch((rs, labels) -> {
     *         // Check price
     *         if (rs.getDouble("price") < 0) return true;
     *
     *         // Check optional validation
     *         if (labels.contains("min_quantity") && rs.getInt("min_quantity") < 0) {
     *             return true;
     *         }
     *
     *         return false;
     *     });
     * }</pre>
     *
     * @param rowFilter the filter to test each row with column labels. Must not be {@code null}.
     * @return {@code true} if any row matches the filter, {@code false} if no rows match or result set is empty
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the result set fails, or the row filter throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @see #anyMatch(RowFilter)
     */
    public boolean anyMatch(final Jdbc.BiRowFilter rowFilter) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);

        return readResultSet(rs -> {
            List<String> columnLabels = null;

            while (rs.next()) {
                if (columnLabels == null) {
                    columnLabels = JdbcUtil.getColumnLabels(rs);
                }

                if (rowFilter.test(rs, columnLabels)) {
                    return true;
                }
            }

            return false;
        });
    }

    /**
     * Checks if all rows in the result set match the given RowFilter.
     *
     * <p>This method returns {@code true} only if every row in the result set satisfies
     * the filter condition. It short-circuits and returns {@code false} as soon as a
     * non-matching row is found. An empty result set returns {@code true}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Verify all items in order are in stock
     * boolean allInStock = JdbcUtil.prepareQuery(conn,
     *         "SELECT * FROM order_items WHERE order_id = ?")
     *     .setLong(1, orderId)
     *     .allMatch(rs -> rs.getInt("quantity") <= rs.getInt("stock_available"));
     *
     * if (allInStock) {
     *     processOrder(orderId);
     * } else {
     *     notifyOutOfStock(orderId);
     * }
     * }</pre>
     *
     * @param rowFilter the filter to test each row. Must not be {@code null}.
     * @return {@code true} if all rows match the filter or result set is empty, {@code false} otherwise
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the result set fails, or the row filter throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @see #anyMatch(RowFilter)
     * @see #noneMatch(RowFilter)
     */
    public boolean allMatch(final Jdbc.RowFilter rowFilter) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);

        return readResultSet(rs -> {
            while (rs.next()) {
                if (!rowFilter.test(rs)) {
                    return false;
                }
            }

            return true;
        });
    }

    /**
     * Checks if all rows in the result set match the given BiRowFilter.
     *
     * <p>This method provides column-aware validation for all rows. It returns {@code true}
     * only if every row satisfies the filter condition, with access to column labels
     * for dynamic validation.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Validate all employee records have required fields
     * boolean allValid = JdbcUtil.prepareQuery(conn, "SELECT * FROM employees WHERE dept_id = ?")
     *     .setInt(1, deptId)
     *     .allMatch((rs, labels) -> {
     *         // Required fields
     *         if (rs.getString("email") == null) return false;
     *         if (rs.getDouble("salary") <= 0) return false;
     *
     *         // Optional validation if column exists
     *         if (labels.contains("hire_date") && rs.getDate("hire_date") == null) {
     *             return false;
     *         }
     *
     *         return true;
     *     });
     * }</pre>
     *
     * @param rowFilter the filter to test each row with column labels. Must not be {@code null}.
     * @return {@code true} if all rows match the filter or result set is empty, {@code false} otherwise
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the result set fails, or the row filter throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @see #allMatch(RowFilter)
     */
    public boolean allMatch(final Jdbc.BiRowFilter rowFilter) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);

        return readResultSet(rs -> {
            List<String> columnLabels = null;

            while (rs.next()) {
                if (columnLabels == null) {
                    columnLabels = JdbcUtil.getColumnLabels(rs);
                }

                if (!rowFilter.test(rs, columnLabels)) {
                    return false;
                }
            }

            return true;
        });
    }

    /**
     * Checks if no rows in the result set match the given RowFilter.
     *
     * <p>This is a convenience method that returns the opposite of {@link #anyMatch(RowFilter)}.
     * It returns {@code true} only if no row satisfies the filter condition.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Ensure no orders exceed credit limit
     * boolean withinCreditLimit = JdbcUtil.prepareQuery(conn,
     *         "SELECT * FROM orders WHERE customer_id = ? AND status = 'PENDING'")
     *     .setLong(1, customerId)
     *     .noneMatch(rs -> rs.getDouble("total_amount") > creditLimit);
     *
     * if (withinCreditLimit) {
     *     approveAllPendingOrders(customerId);
     * }
     * }</pre>
     *
     * @param rowFilter the filter to test each row. Must not be {@code null}.
     * @return {@code true} if no rows match the filter or result set is empty, {@code false} if any row matches
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the result set fails, or the row filter throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @see #anyMatch(RowFilter)
     * @see #allMatch(RowFilter)
     */
    public boolean noneMatch(final Jdbc.RowFilter rowFilter) throws IllegalStateException, IllegalArgumentException, SQLException {
        return !anyMatch(rowFilter);
    }

    /**
     * Checks if no rows in the result set match the given BiRowFilter.
     *
     * <p>This is a convenience method that returns the opposite of {@link #anyMatch(BiRowFilter)}.
     * It provides column-aware filtering and returns {@code true} only if no row satisfies
     * the filter condition.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Ensure no products have conflicting data
     * boolean noConflicts = JdbcUtil.prepareQuery(conn, "SELECT * FROM products WHERE category_id = ?")
     *     .setInt(1, categoryId)
     *     .noneMatch((rs, labels) -> {
     *         // Check for conflicts based on available columns
     *         if (labels.contains("special_price") && labels.contains("discount_percent")) {
     *             return rs.getDouble("special_price") > 0 && rs.getDouble("discount_percent") > 0;
     *         }
     *         return false;
     *     });
     * }</pre>
     *
     * @param rowFilter the filter to test each row with column labels. Must not be {@code null}.
     * @return {@code true} if no rows match the filter or result set is empty, {@code false} if any row matches
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the result set fails, or the row filter throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @see #anyMatch(BiRowFilter)
     */
    public boolean noneMatch(final Jdbc.BiRowFilter rowFilter) throws IllegalStateException, IllegalArgumentException, SQLException {
        return !anyMatch(rowFilter);
    }

    /**
     * Iterates over each row in the result set and applies the given RowConsumer.
     *
     * <p>This method processes all rows in the result set sequentially, applying the
     * provided consumer to each row. Unlike stream operations, this executes immediately
     * and processes all rows before returning.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process all active users
     * JdbcUtil.prepareQuery(conn, "SELECT * FROM users WHERE active = true")
     *     .forEach(rs -> {
     *         String email = rs.getString("email");
     *         String name = rs.getString("name");
     *         sendNewsletter(email, name);
     *     });
     *
     * // Export data to file
     * try (PrintWriter writer = new PrintWriter("users.csv")) {
     *     preparedQuery.forEach(rs -> {
     *         writer.println(String.format("%d,%s,%s",
     *             rs.getLong("id"),
     *             rs.getString("name"),
     *             rs.getString("email")
     *         ));
     *     });
     * }
     * }</pre>
     *
     * @param rowConsumer the consumer to apply to each row. Must not be {@code null}.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowConsumer} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the result set fails, or the row consumer throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @see #forEach(RowFilter, RowConsumer)
     * @see #forEach(BiRowConsumer)
     */
    public void forEach(final Jdbc.RowConsumer rowConsumer) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowConsumer, cs.rowConsumer);

        readResultSet(rs -> {
            while (rs.next()) {
                rowConsumer.accept(rs);
            }
            return null;
        });
    }

    /**
     * Iterates over each row that matches the filter and applies the given RowConsumer.
     *
     * <p>This method combines filtering and processing, only applying the consumer to
     * rows that satisfy the filter condition. Filtering runs in Java after each row is fetched;
     * it does not reduce the number of rows retrieved from the database.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process only premium users with high balance
     * JdbcUtil.prepareQuery(conn, "SELECT * FROM users")
     *     .forEach(
     *         rs -> rs.getBoolean("is_premium") && rs.getDouble("balance") > 1000,
     *         rs -> {
     *             String email = rs.getString("email");
     *             sendSpecialOffer(email);
     *             logPremiumUser(rs.getLong("id"));
     *         }
     *     );
     * }</pre>
     *
     * @param rowFilter the filter to apply to each row. Only matching rows are processed. Must not be {@code null}.
     * @param rowConsumer the consumer to apply to each filtered row. Must not be {@code null}.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowConsumer} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the result set fails, or the row filter or consumer throws {@code SQLException};
     *         also if closing a consumed result set fails
     * @see #forEach(RowConsumer)
     */
    public void forEach(final Jdbc.RowFilter rowFilter, final Jdbc.RowConsumer rowConsumer)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);
        checkArgNotNull(rowConsumer, cs.rowConsumer);

        readResultSet(rs -> {
            while (rs.next()) {
                if (rowFilter.test(rs)) {
                    rowConsumer.accept(rs);
                }
            }
            return null;
        });
    }

    /**
     * Iterates over each row in the result set and applies the given BiRowConsumer.
     *
     * <p>This method provides column-aware processing, passing both the ResultSet and
     * column labels to the consumer. This enables dynamic processing based on the
     * actual columns present in the result set.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process rows with dynamic column handling
     * JdbcUtil.prepareQuery(conn, "SELECT * FROM products")
     *     .forEach((rs, labels) -> {
     *         Product product = new Product();
     *         product.setId(rs.getLong("id"));
     *         product.setName(rs.getString("name"));
     *
     *         // Handle optional columns
     *         if (labels.contains("description")) {
     *             product.setDescription(rs.getString("description"));
     *         }
     *         if (labels.contains("category_name")) {
     *             product.setCategoryName(rs.getString("category_name"));
     *         }
     *
     *         processProduct(product);
     *     });
     * }</pre>
     *
     * @param rowConsumer the consumer to apply to each row with column labels. Must not be {@code null}.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowConsumer} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the result set fails, or the row consumer throws {@code SQLException}; also if
     *         closing a consumed result set fails
     * @see #forEach(BiRowFilter, BiRowConsumer)
     */
    public void forEach(final Jdbc.BiRowConsumer rowConsumer) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowConsumer, cs.rowConsumer);

        readResultSet(rs -> {
            List<String> columnLabels = null;

            while (rs.next()) {
                if (columnLabels == null) {
                    columnLabels = JdbcUtil.getColumnLabels(rs);
                }

                rowConsumer.accept(rs, columnLabels);
            }
            return null;
        });
    }

    /**
     * Iterates over each row that matches the filter and applies the given BiRowConsumer.
     *
     * <p>This method combines column-aware filtering and processing. Both the filter
     * and consumer receive the ResultSet and column labels, enabling sophisticated
     * conditional processing based on available columns.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process valid products with dynamic field handling
     * JdbcUtil.prepareQuery(conn, "SELECT p.*, c.name as category_name FROM products p " +
     *                             "LEFT JOIN categories c ON p.category_id = c.id")
     *     .forEach(
     *         (rs, labels) -> {
     *             // Filter: only active products with category
     *             return rs.getBoolean("active") &&
     *                    labels.contains("category_name") &&
     *                    rs.getString("category_name") != null;
     *         },
     *         (rs, labels) -> {
     *             // Process filtered rows
     *             ProductReport report = new ProductReport();
     *             report.setProductId(rs.getLong("id"));
     *             report.setProductName(rs.getString("name"));
     *             report.setCategoryName(rs.getString("category_name"));
     *
     *             // Add optional data if available
     *             if (labels.contains("last_updated")) {
     *                 report.setLastUpdated(rs.getTimestamp("last_updated"));
     *             }
     *
     *             generateReport(report);
     *         }
     *     );
     * }</pre>
     *
     * @param rowFilter the filter to apply to each row with column labels. Must not be {@code null}.
     * @param rowConsumer the consumer to apply to each filtered row with column labels. Must not be {@code null}.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowConsumer} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the result set fails, or the row filter or consumer throws {@code SQLException};
     *         also if closing a consumed result set fails
     * @see #forEach(BiRowConsumer)
     */
    public void forEach(final Jdbc.BiRowFilter rowFilter, final Jdbc.BiRowConsumer rowConsumer)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);
        checkArgNotNull(rowConsumer, cs.rowConsumer);

        readResultSet(rs -> {
            List<String> columnLabels = null;

            while (rs.next()) {
                if (columnLabels == null) {
                    columnLabels = JdbcUtil.getColumnLabels(rs);
                }

                if (rowFilter.test(rs, columnLabels)) {
                    rowConsumer.accept(rs, columnLabels);
                }
            }
            return null;
        });
    }

    /**
     * Executes the underlying prepared statement as a query and returns the resulting
     * {@code ResultSet}.
     *
     * <p>This protected helper is used internally by read methods that consume a single {@code ResultSet} (e.g. {@code list},
     * {@code stream}, {@code findFirst}, {@code queryForXxx}). Unless {@link #setFetchDirection(FetchDirection)}
     * or automatic query configuration has already supplied a direction, this helper requests
     * {@link ResultSet#FETCH_FORWARD} before execution. The hint can override a direction set directly
     * on the statement. Drivers that do not implement this optional hint can still execute the query.</p>
     *
     * <p>The returned {@code ResultSet} is owned by the caller and must be closed (typically
     * via try-with-resources) along with the surrounding cleanup performed by
     * {@link #closeAfterExecutionIfAllowed()}.</p>
     *
     * @return the {@code ResultSet} from the executed query
     * @throws SQLException if executing the query fails or the fetch direction fails for a reason
     *         other than an unsupported feature, including failures of the underlying connection
     */
    protected ResultSet executeQuery() throws SQLException {
        setForwardFetchDirectionIfUnset();
        return JdbcUtil.executeQuery(stmt);
    }

    /** A borrowed or reusable statement can outlive an execution failure. Release any results it never delivered. */
    final boolean executeStatement() throws SQLException {
        return JdbcUtil.execute(stmt, !isCloseAfterExecution || !ownsStatement);
    }

    /** Executes a multi-result read. Materialized and lazy reads share the same driver-specific traversal rules. */
    ObjIteratorEx<ResultSet> executeForResultSets() throws SQLException {
        setForwardFetchDirectionIfUnset();
        return JdbcUtil.iterateAllResultSets(stmt, executeStatement());
    }

    /** Applies the implicit fetch direction to single-result and multi-result reads. */
    final void setForwardFetchDirectionIfUnset() throws SQLException {
        if (isFetchDirectionSet) {
            return;
        }

        try {
            final int originalFetchDirection = stmt.getFetchDirection();

            // A statement already fetching forward needs neither the setter call nor a restore on close.
            if (originalFetchDirection != ResultSet.FETCH_FORWARD) {
                stmt.setFetchDirection(ResultSet.FETCH_FORWARD);
                defaultFetchDirection = originalFetchDirection;
            }
        } catch (final SQLException | UnsupportedOperationException | AbstractMethodError e) {
            // An older driver may lack either accessor. Only this implicit hint is optional.
            if (!JdbcFailures.isFeatureNotSupported(e)) {
                throw e;
            }
        }

        // Also set for an unsupported hint, so that a reusable query does not probe it on every execution.
        isFetchDirectionSet = true;
    }

    /**
     * Iterates over each row and applies the given Consumer to a DisposableObjArray.
     *
     * <p>This method provides a lightweight way to process rows using disposable arrays
     * that are automatically recycled. The DisposableObjArray contains all column values
     * for the current row, each read with {@link JdbcUtil#getColumnValue(ResultSet, int)}
     * (index {@code 0} holds column {@code 1}).</p>
     *
     * <p><b>Note on naming:</b> Unlike {@link #forEach(RowConsumer)}, whose {@code RowConsumer}
     * operates directly on a {@code ResultSet}, this method accepts a
     * {@code Consumer<DisposableObjArray>} for a simpler, array-based interface — hence the
     * distinct {@code foreach} name.</p>
     *
     * <p><b>Note:</b> The DisposableObjArray is only valid within the consumer execution: its values are
     * cleared after each callback. Do not store a reference to it; copy any values you need to retain.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process rows with disposable arrays: SELECT id, name, salary FROM employees
     * preparedQuery.foreach(row -> {
     *     String name = (String) row.get(1);
     *     Number salary = (Number) row.get(2);   // the driver's class for the column, e.g. BigDecimal
     *
     *     if (salary != null && salary.doubleValue() > 50000) {
     *         System.out.println("High earner: " + name);
     *     }
     * });
     * }</pre>
     *
     * @param rowConsumer the consumer to apply to each row's DisposableObjArray. Must not be {@code null}.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code rowConsumer} is {@code null}; this query is then closed
     * @throws SQLException if executing the query or reading the result set fails; also if closing a consumed result set fails
     * @see RowConsumer#forDisposableObjArray(Consumer)
     * @see #foreach(Class, Consumer)
     */
    @Beta
    public void foreach(final Consumer<DisposableObjArray> rowConsumer) throws IllegalStateException, IllegalArgumentException, SQLException { //NOSONAR
        assertNotClosed();

        checkArgNotNull(rowConsumer, cs.rowConsumer);

        forEach(Jdbc.RowConsumer.forDisposableObjArray(rowConsumer));
    }

    /**
     * Iterates over each row and applies the given Consumer to a DisposableObjArray,
     * using the specified entity class to guide column retrieval.
     *
     * <p>The query validates the entity class and its property metadata before executing the statement,
     * even if the result will be empty. Matching properties determine the JDBC readers. Unmatched
     * columns use {@link JdbcUtil#getColumnValue(ResultSet, int)}. The row array is cleared after
     * each callback, so copy any values you need to retain.</p>
     *
     * <p><b>Note on naming:</b> Unlike {@link #forEach(RowConsumer)}, whose {@code RowConsumer}
     * operates directly on a {@code ResultSet}, this method accepts a
     * {@code Consumer<DisposableObjArray>} for a simpler, array-based interface — hence the
     * distinct {@code foreach} name.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * public record User(long id, String name, LocalDate birthDate, Boolean active) {
     * }
     *
     * static void printActiveBirthdays(DataSource dataSource) throws SQLException {
     *     String sql = "SELECT id, name, birth_date AS birthDate, active FROM users";
     *     try (PreparedQuery query = JdbcUtil.prepareQuery(dataSource, sql)) {
     *         query.foreach(User.class, row -> {
     *             if (Boolean.TRUE.equals(row.get(3))) {
     *                 LocalDate birthday = (LocalDate) row.get(2);
     *                 System.out.println(row.get(1) + " was born on " + birthday);
     *             }
     *         });
     *     }
     * }
     * }</pre>
     *
     * @param entityClass the class used to determine proper types for column value retrieval. Must not be {@code null}.
     * @param rowConsumer the consumer to apply to each row's DisposableObjArray. Must not be {@code null}.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code entityClass} or {@code rowConsumer} is {@code null}, or the class is
     *         not a bean class or has invalid property metadata. The query is closed in these cases.
     * @throws SQLException if executing the query or reading the result set fails; also if closing a consumed result set fails
     * @see RowConsumer#forDisposableObjArray(Class, Consumer)
     * @see #foreach(Consumer)
     */
    @Beta
    public void foreach(final Class<?> entityClass, final Consumer<DisposableObjArray> rowConsumer) //NOSONAR
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(entityClass, cs.entityClass);
        checkArgNotNull(rowConsumer, cs.rowConsumer);
        try {
            // The standalone row consumer resolves metadata lazily. Validate here (after all null checks)
            // to prevent executing a procedure with an invalid mapping, even when it produces no rows.
            Jdbc.requireEntityInfo(entityClass);
        } catch (final Throwable primaryFailure) { // NOSONAR - as in datasetExtractorOrClose
            closeSuppressingFailure(primaryFailure);
            throw primaryFailure;
        }

        forEach(Jdbc.RowConsumer.forDisposableObjArray(entityClass, rowConsumer));
    }

    /**
     * Executes an INSERT statement and retrieves the auto-generated key.
     *
     * <p>This method executes the insert and attempts to retrieve the generated key
     * (typically an auto-increment ID). If no key is generated or the key is a
     * default value (null, 0, etc.), an empty Optional is returned. For single and batch inserts,
     * built-in key readers release undelivered JDBC handles on failure. Handles echoed from
     * parameters bound through the query remain with the caller.</p>
     *
     * <p>The statement must have been prepared to return generated keys (for example with
     * {@code JdbcUtil.prepareQuery(conn, sql, true)}); otherwise, depending on the driver, no key is
     * returned or a {@code SQLException} is thrown.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Insert new user and get generated ID
     * Optional<Long> userId = JdbcUtil.prepareQuery(conn,
     *         "INSERT INTO users (name, email) VALUES (?, ?)", true)   // true: return generated keys
     *     .setString(1, "John Doe")
     *     .setString(2, "john@example.com")
     *     .insert();
     *
     * userId.ifPresent(id -> {
     *     System.out.println("Created user with ID: " + id);
     * });
     * }</pre>
     *
     * @param <ID> a type compatible with the first key value returned by {@link JdbcUtil#getColumnValue(ResultSet, int)}.
     *             Use {@link #insert(RowMapper)} for a specific conversion.
     * @return An Optional containing the generated key if available, otherwise empty
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the insert or reading the generated keys fails; also if closing a consumed result set fails
     * @see #insert(RowMapper)
     * @see #batchInsert()
     */
    public <ID> Optional<ID> insert() throws IllegalStateException, SQLException {
        return insert(defaultKeyExtractor());
    }

    // JDBC determines the class of the first generated column. Both default insert overloads
    // rely on the caller's ID type matching that class because they receive no conversion type.
    @SuppressWarnings("unchecked")
    private static <ID> Jdbc.RowMapper<ID> defaultKeyExtractor() {
        return (Jdbc.RowMapper<ID>) Jdbc.Columns.ColumnOne.GET_OBJECT;
    }

    private <ID> Optional<ID> insertAndReadKey(final Jdbc.BiRowMapper<? extends ID> mapper, final boolean withLabels, final Predicate<Object> isDefaultIdTester,
            final IntConsumer afterExecution) throws SQLException {
        final ResultShape shape = ResultShape.forMapper(mapper);
        final Jdbc.MixedRead mixed = mapper instanceof Jdbc.MixedColumns ? new Jdbc.MixedRead() : null;
        final JdbcUtil.ResultCapture bean = mapper instanceof Jdbc.BeanMapper ? JdbcUtil.ResultCapture.eager() : null;
        ResultSet keys = null;
        ID id = null;
        Throwable failure = null;
        final var protection = protectInputs();
        try {
            // Record a successful insert before parameter cleanup or logging can fail.
            JdbcUtil.executeUpdateWithCount(stmt, afterExecution);
            final ResultSet cursor = stmt.getGeneratedKeys();
            keys = cursor;
            if (keys == null || !keys.next()) {
                return Optional.empty();
            }
            final List<String> labels = withLabels ? JdbcUtil.getGeneratedKeyColumnLabels(keys) : List.of();
            id = bean != null ? bean.readBean(keys, () -> mapper.apply(cursor, labels))
                    : mixed == null ? mapper.apply(keys, labels) : mixed.read(keys, labels, mapper);
            return id == null || isDefaultIdTester.test(id) ? Optional.empty() : Optional.of(id);
        } catch (final Throwable e) { // NOSONAR - a driver or key predicate can throw undeclared checked exceptions
            failure = e;
            throw e;
        } finally {
            try (protection) {
                closeAfterSingleRead(keys, failure, shape == ResultShape.OTHER ? null : id, shape == ResultShape.COLUMN, mixed, bean);
            }
        }
    }

    private <C, T, R> R executeForKeys(final Throwables.Callable<C, SQLException> update, final ResultExtractor<List<T>> extractor,
            final BiFunction<C, List<T>, R> finish) throws SQLException {
        List<T> keys = null;
        final JdbcUtil.ResultCapture beans = JdbcUtil.ResultCapture.forBeans(extractor);
        Throwable failure = null;
        final var protection = protectInputs();
        try {
            final C count = update.call();
            final ResultSet rs = stmt.getGeneratedKeys();
            // The collector owns partial rows. Only after cursor close succeeds does the query
            // take responsibility for the completed keys through validation and query close.
            keys = rs == null ? new ArrayList<>() : JdbcUtil.readAndCloseFirstResult(rs, extractor, beans);
            return finish.apply(count, keys);
        } catch (final Throwable e) { // NOSONAR - preserve any primary failure through cleanup
            failure = e;
            throw e;
        } finally {
            try (protection) {
                closeAfterExtraction(null, null, failure, keys, ResultShape.forExtractor(extractor, false), beans);
            }
        }
    }

    /**
     * Executes an INSERT statement and retrieves the auto-generated key using a custom extractor.
     *
     * <p>This method allows custom extraction of generated keys, useful when dealing with
     * composite keys or non-standard key generation. The method executes the INSERT statement
     * and then applies the provided extractor to the generated keys ResultSet.</p>
     *
     * <p>As with {@link #insert()}, the statement must have been prepared to return generated keys (for example with
     * {@code JdbcUtil.prepareQuery(conn, sql, true)}); otherwise, depending on the driver, no key is returned or a
     * {@code SQLException} is thrown. Which columns the generated-key row contains, and their labels, depend on the
     * driver; to read a column by name, name it when preparing the statement
     * ({@link JdbcUtil#prepareQuery(java.sql.Connection, String, String[])}).</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Insert with custom key extraction: ask the driver for the column read by name
     * Optional<String> generatedCode = JdbcUtil.prepareQuery(conn,
     *         "INSERT INTO products (name, price) VALUES (?, ?)", new String[] { "product_code" })
     *     .setString(1, "Widget")
     *     .setDouble(2, 19.99)
     *     .insert(rs -> rs.getString("product_code"));
     *
     * // Insert with composite key (statement prepared with new String[] { "id", "code" })
     * Optional<CompositeKey> key = preparedQuery.insert(rs ->
     *     new CompositeKey(rs.getLong("id"), rs.getString("code"))
     * );
     * }</pre>
     *
     * @param <ID> the type of the auto-generated key (typically Long or Integer)
     * @param autoGeneratedKeyExtractor the function to extract the key from the generated keys ResultSet.
     *                                  The function receives the ResultSet positioned at the generated key row.
     *                                  Must not be {@code null}.
     * @return An Optional containing the generated key if available, otherwise empty.
     *         Empty is returned if no key was generated, or if the extractor returns {@code null} or a default id value (e.g. {@code 0},
     *         or a bean/record whose ID properties are all default; a bean/record that declares no ID property is returned as is).
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code autoGeneratedKeyExtractor} is {@code null}; this query is then closed
     * @throws SQLException if executing the insert or reading the generated keys fails, or the generated-key extractor throws {@code
     *         SQLException}; also if closing a consumed result set fails
     * @see #insert(BiRowMapper)
     * @see #insert()
     */
    public <ID> Optional<ID> insert(final Jdbc.RowMapper<? extends ID> autoGeneratedKeyExtractor)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        return insert(autoGeneratedKeyExtractor, JdbcUtil.defaultIdTester);
    }

    /**
     * Executes an INSERT statement and retrieves the auto-generated key using a bi-row mapper.
     *
     * <p>The mapper receives the generated-key row and its column labels. If the driver omits a label,
     * the corresponding entry contains the column name or an empty string if the name is also unavailable.
     * If the driver omits the column count, the list is empty. Keys can still be read by index.
     * Unsupported metadata is treated as absent, including SQLState class {@code 0A}, {@code HYC00}
     * and {@code S1C00}. Other metadata failures propagate.</p>
     *
     * <p>As with {@link #insert()}, the statement must have been prepared to return generated keys (for example with
     * {@code JdbcUtil.prepareQuery(conn, sql, true)}); otherwise, depending on the driver, no key is returned or a
     * {@code SQLException} is thrown.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<Map<String, Object>> keyMap = preparedQuery.insert((rs, columnLabels) -> {
     *     Map<String, Object> map = new HashMap<>();
     *     if (columnLabels.isEmpty()) {
     *         map.put("id", rs.getObject(1));
     *     }
     *     for (int i = 0; i < columnLabels.size(); i++) {
     *         String label = columnLabels.get(i);
     *         map.put(label.isEmpty() ? "key" + (i + 1) : label, rs.getObject(i + 1));
     *     }
     *     return map;
     * });
     * }</pre>
     *
     * @param <ID> the type of the auto-generated key (typically Long or Integer)
     * @param autoGeneratedKeyExtractor the extractor that receives both ResultSet and column labels.
     *                                  Must not be {@code null}.
     * @return An Optional containing the generated key if it exists, otherwise an empty Optional.
     *         Empty is also returned if the extractor returns {@code null} or a default id value (e.g. {@code 0},
     *         or a bean/record whose ID properties are all default; a bean/record that declares no ID property is returned as is).
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code autoGeneratedKeyExtractor} is {@code null}; this query is then closed
     * @throws SQLException if executing the insert or reading the generated keys fails, or the generated-key extractor throws {@code
     *         SQLException}; also if closing a consumed result set fails
     * @see #insert(RowMapper)
     * @see #insert()
     */
    public <ID> Optional<ID> insert(final Jdbc.BiRowMapper<? extends ID> autoGeneratedKeyExtractor)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        return insert(autoGeneratedKeyExtractor, JdbcUtil.defaultIdTester);
    }

    /**
     * Executes an INSERT statement and retrieves the auto-generated key with custom validation.
     *
     * <p>This internal method provides the core implementation for insert operations with
     * generated key retrieval. It allows specification of a custom predicate to determine
     * whether a generated key is valid (non-default).</p>
     *
     * @param <ID> the type of the auto-generated key (typically Long or Integer)
     * @param autoGeneratedKeyExtractor the extractor to retrieve the auto-generated key
     * @param isDefaultIdTester the predicate to test if the generated key is a default/invalid value
     * @return An Optional containing the generated key if it exists and is valid, otherwise an empty Optional
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code autoGeneratedKeyExtractor} or {@code isDefaultIdTester} is {@code null}
     * @throws SQLException if executing the insert or reading the generated keys fails, or the generated-key extractor throws {@code
     *         SQLException}; also if closing a consumed result set fails
     */
    <ID> Optional<ID> insert(final Jdbc.RowMapper<? extends ID> autoGeneratedKeyExtractor, final Predicate<Object> isDefaultIdTester)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();
        checkArgNotNull(autoGeneratedKeyExtractor, cs.autoGeneratedKeyExtractor);
        checkArgNotNull(isDefaultIdTester, cs.isDefaultIdTester);

        return insertAndReadKey(Jdbc.asBiRowMapper(autoGeneratedKeyExtractor), false, isDefaultIdTester, null);
    }

    /**
     * Executes an INSERT statement and retrieves the auto-generated key with custom validation using a bi-row mapper.
     *
     * <p>This internal method provides the core implementation for insert operations with
     * generated key retrieval using a bi-row mapper that has access to column labels.</p>
     *
     * @param <ID> the type of the auto-generated key (typically Long or Integer)
     * @param autoGeneratedKeyExtractor the extractor that receives both ResultSet and column labels
     * @param isDefaultIdTester the predicate to test if the generated key is a default/invalid value
     * @return An Optional containing the generated key if it exists and is valid, otherwise an empty Optional
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code autoGeneratedKeyExtractor} or {@code isDefaultIdTester} is {@code null}
     * @throws SQLException if executing the insert or reading the generated keys fails, or the generated-key extractor throws {@code
     *         SQLException}; also if closing a consumed result set fails
     */
    <ID> Optional<ID> insert(final Jdbc.BiRowMapper<? extends ID> autoGeneratedKeyExtractor, final Predicate<Object> isDefaultIdTester)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        return insert(autoGeneratedKeyExtractor, isDefaultIdTester, null);
    }

    /**
     * Executes an INSERT statement and retrieves the auto-generated key, as {@link #insert(Jdbc.BiRowMapper, Predicate)} does,
     * running {@code afterExecution} as soon as the statement has executed, before its parameters are cleared, the SQL log
     * handler runs and the generated keys are read: a failure reported after it ran came after the row was inserted. The hook
     * receives the statement's update count, so a caller can tell an INSERT that affected no row from one whose driver
     * returned no key.
     *
     * @param <ID> the type of the auto-generated key (typically Long or Integer)
     * @param autoGeneratedKeyExtractor the extractor that receives both ResultSet and column labels
     * @param isDefaultIdTester the predicate to test if the generated key is a default/invalid value
     * @param afterExecution run with the update count once the statement has executed; {@code null} for none
     * @return An Optional containing the generated key if it exists and is valid, otherwise an empty Optional
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code autoGeneratedKeyExtractor} or {@code isDefaultIdTester} is {@code null}
     * @throws SQLException if executing the insert or reading the generated keys fails, or the generated-key extractor throws {@code
     *         SQLException}; also if closing a consumed result set fails
     */
    <ID> Optional<ID> insert(final Jdbc.BiRowMapper<? extends ID> autoGeneratedKeyExtractor, final Predicate<Object> isDefaultIdTester,
            final IntConsumer afterExecution) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();
        checkArgNotNull(autoGeneratedKeyExtractor, cs.autoGeneratedKeyExtractor);
        checkArgNotNull(isDefaultIdTester, cs.isDefaultIdTester);

        return insertAndReadKey(autoGeneratedKeyExtractor, true, isDefaultIdTester, afterExecution);
    }

    /**
     * Executes a batch INSERT statement and retrieves all generated keys.
     *
     * <p>This method uses the default single-column generated key extractor, which reads the
     * first generated-key column using {@link JdbcUtil#getColumnValue(ResultSet, int)}.</p>
     *
     * <p>The statement must have been prepared to return generated keys (for example with
     * {@code JdbcUtil.prepareQuery(conn, sql, true)}); otherwise, depending on the driver, no key is
     * returned or a {@code SQLException} is thrown. The statement's batch is cleared after execution,
     * even if execution fails.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Long> generatedIds = JdbcUtil.prepareQuery(conn,
     *         "INSERT INTO users (name, email) VALUES (?, ?)", true)   // true: return generated keys
     *     .setString(1, "John").setString(2, "john@example.com").addBatch()
     *     .setString(1, "Jane").setString(2, "jane@example.com").addBatch()
     *     .setString(1, "Bob").setString(2, "bob@example.com").addBatch()
     *     .batchInsert();
     * }</pre>
     *
     * @param <ID> a type compatible with the first key column returned by {@link JdbcUtil#getColumnValue(ResultSet, int)}.
     *             Use {@link #batchInsert(RowMapper)} for a specific conversion.
     * @return the keys extracted from the generated-key rows returned by the JDBC driver, in driver order. The
     *         number of keys is driver-dependent and need not equal the number of inserted rows. Returns an empty
     *         list if the driver returns no key rows, or if every extracted key is a default/invalid value.
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the batch or reading the generated keys fails; also if closing a consumed result set fails
     * @see #batchInsert(RowMapper)
     */
    public <ID> List<ID> batchInsert() throws IllegalStateException, SQLException {
        return batchInsert(defaultKeyExtractor());
    }

    /**
     * Executes a batch INSERT statement and retrieves all generated keys using a custom extractor.
     *
     * <p>This method allows custom extraction of generated keys from batch insert operations,
     * useful when dealing with non-numeric keys or composite keys.</p>
     *
     * <p>As with {@link #insert()}, the statement must have been prepared to return generated keys (for example with
     * {@code JdbcUtil.prepareQuery(conn, sql, true)}); otherwise, depending on the driver, no key is returned or a
     * {@code SQLException} is thrown. The statement's batch is cleared after execution, even if execution fails.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<UUID> generatedUUIDs = preparedQuery.batchInsert(rs ->
     *     UUID.fromString(rs.getString("id"))
     * );
     * }</pre>
     *
     * @param <ID> the type of the auto-generated keys
     * @param autoGeneratedKeyExtractor the extractor to retrieve the auto-generated keys from each row.
     *                                  Must not be {@code null}.
     * @return the keys extracted from the generated-key rows returned by the JDBC driver, in driver order. The
     *         number of keys is driver-dependent and need not equal the number of inserted rows. Returns an empty
     *         list if the driver returns no key rows, or if every extracted key is a default value as
     *         described for {@link #insert(RowMapper)}.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code autoGeneratedKeyExtractor} is {@code null}; this query is then closed
     * @throws SQLException if executing the batch or reading the generated keys fails, or the generated-key extractor throws {@code
     *         SQLException}; also if closing a consumed result set fails
     * @see #batchInsert()
     * @see #batchInsert(BiRowMapper)
     */
    public <ID> List<ID> batchInsert(final Jdbc.RowMapper<? extends ID> autoGeneratedKeyExtractor)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        return batchInsert(autoGeneratedKeyExtractor, JdbcUtil.defaultIdTester);
    }

    /**
     * Executes a batch INSERT statement and retrieves all generated keys using a bi-row mapper.
     *
     * <p>The mapper receives the generated-key row and its column labels. If the driver omits a label,
     * the corresponding entry contains the column name or an empty string if the name is also unavailable.
     * If the driver omits the column count, the list is empty. Keys can still be read by index.
     * Unsupported metadata is treated as absent, including SQLState class {@code 0A}, {@code HYC00}
     * and {@code S1C00}. Other metadata failures propagate.</p>
     *
     * <p>As with {@link #insert()}, the statement must have been prepared to return generated keys (for example with
     * {@code JdbcUtil.prepareQuery(conn, sql, true)}); otherwise, depending on the driver, no key is returned or a
     * {@code SQLException} is thrown. The statement's batch is cleared after execution, even if execution fails.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Map<String, Object>> keyMaps = preparedQuery.batchInsert((rs, labels) -> {
     *     Map<String, Object> keyMap = new HashMap<>();
     *     if (labels.isEmpty()) {
     *         keyMap.put("id", rs.getObject(1));
     *     }
     *     for (int i = 0; i < labels.size(); i++) {
     *         String label = labels.get(i);
     *         keyMap.put(label.isEmpty() ? "key" + (i + 1) : label, rs.getObject(i + 1));
     *     }
     *     return keyMap;
     * });
     * }</pre>
     *
     * @param <ID> the type of the auto-generated keys
     * @param autoGeneratedKeyExtractor the extractor that receives both ResultSet and column labels.
     *                                  Must not be {@code null}.
     * @return the keys extracted from the generated-key rows returned by the JDBC driver, in driver order. The
     *         number of keys is driver-dependent and need not equal the number of inserted rows. Returns an empty
     *         list if the driver returns no key rows, or if every extracted key is a default value as
     *         described for {@link #insert(RowMapper)}.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code autoGeneratedKeyExtractor} is {@code null}; this query is then closed
     * @throws SQLException if executing the batch or reading the generated keys fails, or the generated-key extractor throws {@code
     *         SQLException}; also if closing a consumed result set fails
     * @see #batchInsert(RowMapper)
     * @see #batchInsert()
     */
    public <ID> List<ID> batchInsert(final Jdbc.BiRowMapper<? extends ID> autoGeneratedKeyExtractor)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        return batchInsert(autoGeneratedKeyExtractor, JdbcUtil.defaultIdTester);
    }

    /**
     * Executes a batch INSERT statement and retrieves generated keys with custom validation.
     *
     * <p>This internal method provides the core implementation for batch insert operations
     * with generated key retrieval and validation.</p>
     *
     * @param <ID> the type of the auto-generated keys
     * @param autoGeneratedKeyExtractor the extractor to retrieve the auto-generated keys
     * @param isDefaultIdTester the predicate to test if the generated key is a default/invalid value
     * @return the keys extracted from the generated-key rows returned by the JDBC driver, in driver order; or an
     *         empty list if the driver returns no key rows or every extracted key is a default/invalid value
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code autoGeneratedKeyExtractor} or {@code isDefaultIdTester} is {@code null}
     * @throws SQLException if executing the batch or reading the generated keys fails, or the generated-key extractor throws {@code
     *         SQLException}; also if closing a consumed result set fails
     */
    <ID> List<ID> batchInsert(final Jdbc.RowMapper<? extends ID> autoGeneratedKeyExtractor, final Predicate<Object> isDefaultIdTester)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();
        checkArgNotNull(autoGeneratedKeyExtractor, cs.autoGeneratedKeyExtractor);
        checkArgNotNull(isDefaultIdTester, cs.isDefaultIdTester);

        return executeForKeys(() -> JdbcUtil.executeBatch(stmt), ResultExtractor.<ID> toList(autoGeneratedKeyExtractor),
                (counts, keys) -> emptyIfAllDefault(keys, isDefaultIdTester));
    }

    private static <ID> List<ID> emptyIfAllDefault(final List<ID> ids, final Predicate<Object> isDefaultIdTester) {
        // A new list, not ids.clear(), whose backing array, grown for the whole batch, would stay reachable from the result.
        return JdbcUtil.isAllNullIds(ids, isDefaultIdTester) ? new ArrayList<>() : ids;
    }

    /**
     * Executes a batch INSERT statement and retrieves generated keys with custom validation using a bi-row mapper.
     *
     * <p>This internal method provides the core implementation for batch insert operations
     * with generated key retrieval using a bi-row mapper that has access to column labels.</p>
     *
     * @param <ID> the type of the auto-generated keys
     * @param autoGeneratedKeyExtractor the extractor that receives both ResultSet and column labels
     * @param isDefaultIdTester the predicate to test if the generated key is a default/invalid value
     * @return the keys extracted from the generated-key rows returned by the JDBC driver, in driver order; or an
     *         empty list if the driver returns no key rows or every extracted key is a default/invalid value
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code autoGeneratedKeyExtractor} or {@code isDefaultIdTester} is {@code null}
     * @throws SQLException if executing the batch or reading the generated keys fails, or the generated-key extractor throws {@code
     *         SQLException}; also if closing a consumed result set fails
     */
    <ID> List<ID> batchInsert(final Jdbc.BiRowMapper<? extends ID> autoGeneratedKeyExtractor, final Predicate<Object> isDefaultIdTester)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        return batchInsert(autoGeneratedKeyExtractor, isDefaultIdTester, null);
    }

    /**
     * Executes a batch INSERT statement and retrieves the generated keys, as {@link #batchInsert(Jdbc.BiRowMapper, Predicate)}
     * does, running {@code afterExecution} as soon as the batch has executed, before the batch is cleared, the SQL log handler
     * runs and the generated keys are read: a failure reported after it ran came after the rows were inserted.
     *
     * @param <ID> the type of the auto-generated keys
     * @param autoGeneratedKeyExtractor the extractor that receives both ResultSet and column labels
     * @param isDefaultIdTester the predicate to test if the generated key is a default/invalid value
     * @param afterExecution run once the batch has executed; {@code null} for none
     * @return the keys extracted from the generated-key rows returned by the JDBC driver, in driver order; or an
     *         empty list if the driver returns no key rows or every extracted key is a default/invalid value
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code autoGeneratedKeyExtractor} or {@code isDefaultIdTester} is {@code null}
     * @throws SQLException if executing the batch or reading the generated keys fails, or the generated-key extractor throws {@code
     *         SQLException}; also if closing a consumed result set fails
     */
    <ID> List<ID> batchInsert(final Jdbc.BiRowMapper<? extends ID> autoGeneratedKeyExtractor, final Predicate<Object> isDefaultIdTester,
            final Runnable afterExecution) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();
        checkArgNotNull(autoGeneratedKeyExtractor, cs.autoGeneratedKeyExtractor);
        checkArgNotNull(isDefaultIdTester, cs.isDefaultIdTester);

        // Record successful execution before batch cleanup or logging can fail.
        return executeForKeys(() -> JdbcUtil.executeBatch(stmt, afterExecution), Jdbc.<ID> generatedKeyCollector(autoGeneratedKeyExtractor),
                (counts, keys) -> emptyIfAllDefault(keys, isDefaultIdTester));
    }

    /**
     * Executes an UPDATE, INSERT, or DELETE statement and returns the number of affected rows.
     *
     * <p>This method executes the prepared statement and returns the update count,
     * which represents the number of rows affected by the SQL statement.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * int rowsUpdated = JdbcUtil.prepareQuery(conn,
     *         "UPDATE users SET status = 'ACTIVE' WHERE last_login > ?")
     *     .setDate(1, lastWeek)
     *     .update();
     *
     * int rowsDeleted = JdbcUtil.prepareQuery(conn,
     *         "DELETE FROM logs WHERE created_date < ?")
     *     .setDate(1, oneMonthAgo)
     *     .update();
     * }</pre>
     *
     * @return The number of rows affected by the update. Returns 0 if no rows were affected.
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the statement fails, or the statement produces a {@code ResultSet}
     * @see #largeUpdate()
     * @see #batchUpdate()
     */
    public int update() throws IllegalStateException, SQLException {
        assertNotClosed();

        return executeAndClose(() -> JdbcUtil.executeUpdate(stmt));
    }

    /**
     * Executes an UPDATE/INSERT/DELETE statement and returns both the affected row count and generated keys.
     *
     * <p>This method is useful when you need to perform an update operation that generates keys
     * (e.g., an INSERT with auto-generated columns or an UPDATE that triggers key generation).</p>
     *
     * <p>As with {@link #insert()}, the statement must have been prepared to return generated keys (for example with
     * {@code JdbcUtil.prepareQuery(conn, sql, true)}); otherwise, depending on the driver, no key is returned or a
     * {@code SQLException} is thrown.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Tuple2<Integer, List<Long>> result = JdbcUtil.prepareQuery(conn,
     *         "INSERT INTO audit_log (action, user_id) VALUES (?, ?)", true)   // true: return generated keys
     *     .setString(1, "LOGIN")
     *     .setLong(2, userId)
     *     .updateAndReturnGeneratedKeys(rs -> rs.getLong(1));
     *
     * int rowsInserted = result._1;
     * List<Long> auditIds = result._2;
     * }</pre>
     *
     * @param <T> the type of the auto-generated keys
     * @param autoGeneratedKeyExtractor the extractor to retrieve the auto-generated keys.
     *                                  Must not be {@code null}.
     * @return A tuple containing the number of rows affected and a list of generated keys.
     *         The list may be empty if no keys were generated. Unlike {@link #insert()}, extracted keys are
     *         returned as-is: {@code null} or default (e.g. {@code 0}) keys are not filtered out.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code autoGeneratedKeyExtractor} is {@code null}; this query is then closed
     * @throws SQLException if executing the statement or reading the generated keys fails, or the generated-key extractor throws {@code
     *         SQLException}; also if closing a consumed result set fails
     * @see #updateAndReturnGeneratedKeys(BiRowMapper)
     * @see #update()
     */
    public <T> Tuple2<Integer, List<T>> updateAndReturnGeneratedKeys(final Jdbc.RowMapper<? extends T> autoGeneratedKeyExtractor)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(autoGeneratedKeyExtractor, cs.autoGeneratedKeyExtractor);

        return executeForKeys(() -> JdbcUtil.executeUpdate(stmt), ResultExtractor.<T> toList(autoGeneratedKeyExtractor), Tuple::of);
    }

    /**
     * Executes an UPDATE/INSERT/DELETE statement and returns both the affected row count and generated keys
     * using a bi-row mapper.
     *
     * <p>The mapper receives the generated-key row and its column labels. If the driver omits a label,
     * the corresponding entry contains the column name or an empty string if the name is also unavailable.
     * If the driver omits the column count, the list is empty. Keys can still be read by index.
     * Unsupported metadata is treated as absent, including SQLState class {@code 0A}, {@code HYC00}
     * and {@code S1C00}. Other metadata failures propagate.</p>
     *
     * <p>As with {@link #insert()}, the statement must have been prepared to return generated keys (for example with
     * {@code JdbcUtil.prepareQuery(conn, sql, true)}); otherwise, depending on the driver, no key is returned or a
     * {@code SQLException} is thrown.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Tuple2<Integer, List<Map<String, Object>>> result =
     *     preparedQuery.updateAndReturnGeneratedKeys((rs, labels) -> {
     *         Map<String, Object> keyMap = new HashMap<>();
     *         if (labels.isEmpty()) {
     *             keyMap.put("id", rs.getObject(1));
     *         }
     *         for (int i = 0; i < labels.size(); i++) {
     *             String label = labels.get(i);
     *             keyMap.put(label.isEmpty() ? "key" + (i + 1) : label, rs.getObject(i + 1));
     *         }
     *         return keyMap;
     *     });
     * }</pre>
     *
     * @param <T> the type of the auto-generated keys
     * @param autoGeneratedKeyExtractor the extractor that receives both ResultSet and column labels.
     *                                  Must not be {@code null}.
     * @return A tuple containing the number of rows affected and a list of generated keys; extracted keys are
     *         returned as-is ({@code null} or default keys are not filtered out)
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code autoGeneratedKeyExtractor} is {@code null}; this query is then closed
     * @throws SQLException if executing the statement or reading the generated keys fails, or the generated-key extractor throws {@code
     *         SQLException}; also if closing a consumed result set fails
     * @see #updateAndReturnGeneratedKeys(RowMapper)
     */
    public <T> Tuple2<Integer, List<T>> updateAndReturnGeneratedKeys(final Jdbc.BiRowMapper<? extends T> autoGeneratedKeyExtractor)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(autoGeneratedKeyExtractor, cs.autoGeneratedKeyExtractor);

        return executeForKeys(() -> JdbcUtil.executeUpdate(stmt), Jdbc.<T> generatedKeyCollector(autoGeneratedKeyExtractor), Tuple::of);
    }

    /**
     * Executes a batch of UPDATE/INSERT/DELETE statements and returns an array of update counts.
     *
     * <p>This method executes all commands in the current batch and returns an array
     * containing one element for each command: its affected-row count, or
     * {@link java.sql.Statement#SUCCESS_NO_INFO} when it succeeded without a known count.</p>
     *
     * <p>The statement's batch is cleared after execution, even if execution fails, so a query kept open
     * with {@code closeAfterExecution(false)} can start a new batch.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * int[] results = JdbcUtil.prepareQuery(conn,
     *         "UPDATE users SET last_login = ? WHERE id = ?")
     *     .setTimestamp(1, timestamp1).setLong(2, userId1).addBatch()
     *     .setTimestamp(1, timestamp2).setLong(2, userId2).addBatch()
     *     .setTimestamp(1, timestamp3).setLong(2, userId3).addBatch()
     *     .batchUpdate();
     *
     * for (int i = 0; i < results.length; i++) {
     *     System.out.println("Update " + i + ": " + (results[i] == Statement.SUCCESS_NO_INFO
     *             ? "succeeded; row count unavailable" : results[i] + " rows affected"));
     * }
     * }</pre>
     *
     * @return An array of update counts containing one element for each command in the batch.
     *         The elements are ordered according to the order in which commands were added to the batch.
     *         An element can be {@link java.sql.Statement#SUCCESS_NO_INFO} when the driver cannot report its count.
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the batch fails, including when any command in the batch fails
     * @see #largeBatchUpdate()
     * @see #batchUpdateAndReturnGeneratedKeys(RowMapper)
     */
    public int[] batchUpdate() throws IllegalStateException, SQLException {
        assertNotClosed();

        return executeAndClose(() -> JdbcUtil.executeBatch(stmt));
    }

    /**
     * Executes a batch update operation and returns both the update counts and generated keys.
     *
     * <p>This method is useful for batch INSERT operations where you need to track both
     * the success of each insert and retrieve the generated keys.</p>
     *
     * <p>As with {@link #insert()}, the statement must have been prepared to return generated keys (for example with
     * {@code JdbcUtil.prepareQuery(conn, sql, true)}); otherwise, depending on the driver, no key is returned or a
     * {@code SQLException} is thrown. The statement's batch is cleared after execution, even if execution fails.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Tuple2<int[], List<Long>> result = JdbcUtil.prepareQuery(conn,
     *         "INSERT INTO orders (customer_id, total) VALUES (?, ?)", true)   // true: return generated keys
     *     .setLong(1, customerId1).setBigDecimal(2, total1).addBatch()
     *     .setLong(1, customerId2).setBigDecimal(2, total2).addBatch()
     *     .batchUpdateAndReturnGeneratedKeys(rs -> rs.getLong(1));
     *
     * int[] insertCounts = result._1;
     * List<Long> orderIds = result._2;
     * }</pre>
     *
     * @param <T> the type of the auto-generated keys
     * @param autoGeneratedKeyExtractor the extractor to retrieve the auto-generated keys.
     *                                  Must not be {@code null}.
     * @return A tuple containing an array of update counts and a list of generated keys; extracted keys are
     *         returned as-is, even when every key is {@code null} or a default value
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code autoGeneratedKeyExtractor} is {@code null}; this query is then closed
     * @throws SQLException if executing the batch or reading the generated keys fails, or the generated-key extractor throws {@code
     *         SQLException}; also if closing a consumed result set fails
     * @see #batchUpdate()
     * @see #batchUpdateAndReturnGeneratedKeys(BiRowMapper)
     */
    public <T> Tuple2<int[], List<T>> batchUpdateAndReturnGeneratedKeys(final Jdbc.RowMapper<? extends T> autoGeneratedKeyExtractor)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(autoGeneratedKeyExtractor, cs.autoGeneratedKeyExtractor);

        return executeForKeys(() -> JdbcUtil.executeBatch(stmt), ResultExtractor.<T> toList(autoGeneratedKeyExtractor), Tuple::of);
    }

    /**
     * Executes a batch update operation and returns both the update counts and generated keys
     * using a bi-row mapper.
     *
     * <p>The mapper receives the generated-key row and its column labels. If the driver omits a label,
     * the corresponding entry contains the column name or an empty string if the name is also unavailable.
     * If the driver omits the column count, the list is empty. Keys can still be read by index.
     * Unsupported metadata is treated as absent, including SQLState class {@code 0A}, {@code HYC00}
     * and {@code S1C00}. Other metadata failures propagate.</p>
     *
     * <p>As with {@link #insert()}, the statement must have been prepared to return generated keys (for example with
     * {@code JdbcUtil.prepareQuery(conn, sql, true)}); otherwise, depending on the driver, no key is returned or a
     * {@code SQLException} is thrown. The statement's batch is cleared after execution, even if execution fails.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // preparedQuery was prepared with new String[] { "id", "code" }, so both columns can be read by name
     * Tuple2<int[], List<CompositeKey>> result =
     *     preparedQuery.batchUpdateAndReturnGeneratedKeys((rs, labels) ->
     *         new CompositeKey(rs.getLong("id"), rs.getString("code"))
     *     );
     * }</pre>
     *
     * @param <T> the type of the auto-generated keys
     * @param autoGeneratedKeyExtractor the extractor that receives both ResultSet and column labels.
     *                                  Must not be {@code null}.
     * @return A tuple containing an array of update counts and a list of generated keys; extracted keys are
     *         returned as-is ({@code null} or default keys are not filtered out)
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code autoGeneratedKeyExtractor} is {@code null}; this query is then closed
     * @throws SQLException if executing the batch or reading the generated keys fails, or the generated-key extractor throws {@code
     *         SQLException}; also if closing a consumed result set fails
     * @see #batchUpdateAndReturnGeneratedKeys(RowMapper)
     */
    public <T> Tuple2<int[], List<T>> batchUpdateAndReturnGeneratedKeys(final Jdbc.BiRowMapper<? extends T> autoGeneratedKeyExtractor)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(autoGeneratedKeyExtractor, cs.autoGeneratedKeyExtractor);

        return executeForKeys(() -> JdbcUtil.executeBatch(stmt), Jdbc.<T> generatedKeyCollector(autoGeneratedKeyExtractor), Tuple::of);
    }

    /**
     * Executes a large update operation that may affect more rows than can be represented by an int.
     *
     * <p>This method is similar to {@link #update()} but returns a long value to accommodate
     * update counts that exceed {@link Integer#MAX_VALUE}. Use this method when working with
     * very large tables or bulk operations.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * long rowsArchived = JdbcUtil.prepareQuery(conn,
     *         "INSERT INTO archive_table SELECT * FROM active_table WHERE created < ?")
     *     .setDate(1, oneYearAgo)
     *     .largeUpdate();
     *
     * System.out.println("Archived " + rowsArchived + " rows");
     * }</pre>
     *
     * @return The number of rows affected by the update as a long value
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the statement fails, or the statement produces a {@code ResultSet}
     * @throws UnsupportedOperationException if the JDBC driver does not implement
     *         {@link java.sql.PreparedStatement#executeLargeUpdate()} (the JDBC 4.2 default implementation
     *         throws it); use {@link #update()} with such a driver. The statement is not executed in that case, but as
     *         after any execution attempt, the parameters of a non-callable statement are cleared, so bind them again
     *         before calling {@code update()} on a query kept open with {@code closeAfterExecution(false)}
     * @see #update()
     * @see #largeBatchUpdate()
     */
    public long largeUpdate() throws IllegalStateException, SQLException, UnsupportedOperationException {
        assertNotClosed();

        return executeAndClose(() -> JdbcUtil.executeLargeUpdate(stmt));
    }

    /**
     * Executes a large batch update operation that may affect more rows than can be represented by int values.
     *
     * <p>This method is similar to {@link #batchUpdate()} but returns an array of long values
     * to accommodate update counts that exceed {@link Integer#MAX_VALUE}. As with {@code batchUpdate()},
     * the statement's batch is cleared after execution, even if execution fails.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * long[] results = JdbcUtil.prepareQuery(conn,
     *         "UPDATE large_table SET processed = true WHERE batch_id = ?")
     *     .setLong(1, batchId1).addBatch()
     *     .setLong(1, batchId2).addBatch()
     *     .setLong(1, batchId3).addBatch()
     *     .largeBatchUpdate();
     *
     * for (int i = 0; i < results.length; i++) {
     *     System.out.println("Batch " + i + ": " + (results[i] == Statement.SUCCESS_NO_INFO
     *             ? "succeeded; row count unavailable" : results[i] + " rows affected"));
     * }
     * }</pre>
     *
     * @return An array containing each command's affected-row count as a long value, or
     *         {@link java.sql.Statement#SUCCESS_NO_INFO} when the driver cannot report its count, in batch order
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the batch fails, including when any command in the batch fails
     * @throws UnsupportedOperationException if the JDBC driver does not implement
     *         {@link java.sql.Statement#executeLargeBatch()} (the JDBC 4.2 default implementation throws it);
     *         use {@link #batchUpdate()} with such a driver. The batch is not executed in that case, but its entries
     *         are still cleared, so add them again before calling {@code batchUpdate()} on a query kept open with
     *         {@code closeAfterExecution(false)}: on the same query it would otherwise run an empty batch
     * @see #batchUpdate()
     * @see #largeUpdate()
     */
    public long[] largeBatchUpdate() throws IllegalStateException, SQLException, UnsupportedOperationException {
        assertNotClosed();

        return executeAndClose(() -> JdbcUtil.executeLargeBatch(stmt));
    }

    /**
     * Executes the SQL statement which may return multiple results.
     *
     * <p>This method executes the prepared statement and returns a boolean indicating
     * the type of the first result. Use this method when the SQL statement may return
     * multiple result sets, update counts, or a combination of both.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * boolean hasResultSet = JdbcUtil.prepareQuery(conn, "CALL complex_procedure(?)")
     *     .setInt(1, parameter)
     *     .execute();
     *
     * if (hasResultSet) {
     *     // First result is a ResultSet
     * } else {
     *     // First result is an update count (or there are no results)
     * }
     *
     * // Note: the statement is closed when execute() returns (by default), so the
     * // results themselves are no longer retrievable here. To consume the results,
     * // use executeThenApply(...) or executeThenAccept(...) instead.
     * }</pre>
     *
     * <p>Automatic close also reads any outstanding MySQL Connector/J streaming results to their end
     * before releasing the statement. Errors encountered while reading those results propagate to the caller.
     * With {@link #closeAfterExecution(boolean) closeAfterExecution(false)}, the caller retains the statement's
     * current position and must consume or release its results before reusing the connection.</p>
     *
     * @return {@code true} if the first result is a ResultSet object;
     *         {@code false} if it is an update count or there are no results
     * @throws IllegalStateException if this query is closed
     * @throws SQLException if executing the statement or reading its remaining streaming results fails
     * @see #executeThenApply(Throwables.Function)
     * @see #executeThenApply(Throwables.BiFunction)
     * @see #executeThenAccept(Throwables.Consumer)
     * @see #executeThenAccept(Throwables.BiConsumer)
     */
    public boolean execute() throws IllegalStateException, SQLException {
        assertNotClosed();

        return executeAndClose(() -> isCloseAfterExecution && ownsStatement ? JdbcUtil.executeAndDiscard(stmt) : executeStatement());
    }

    /**
     * Executes the SQL statement and applies the provided function to extract a result.
     *
     * <p>This method executes the statement and then applies the provided function to the
     * PreparedStatement, allowing custom result extraction. This is useful when you need
     * to access statement metadata or handle complex result processing.</p>
     *
     * <p><b>Important:</b> Do not return the {@code PreparedStatement}, a {@code ResultSet},
     * or any other unfinished JDBC resource from {@code func} unless
     * {@code closeAfterExecution(false)} has been set — the statement (and any associated
     * {@code ResultSet}) is closed in this method's {@code finally} block once {@code func}
     * returns. Finish all consumption inside the function.</p>
     *
     * <p>Unlike {@link #execute()}, automatic closing does not first read the results that {@code func} left unread.
     * With MySQL Connector/J streaming results, read each result to its end and advance with
     * {@code getMoreResults()} until no results remain before {@code func} returns: closing the statement does not
     * read later results, and every later statement on the connection then fails.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Drain the first result set fully inside the func
     * List<String> rows = preparedQuery.executeThenApply(stmt -> {
     *     final List<String> out = new ArrayList<>();
     *     try (ResultSet rs = stmt.getResultSet()) {
     *         while (rs.next()) out.add(rs.getString(1));
     *     }
     *     return out;
     * });
     *
     * // Get update count and check warnings from a separately prepared update query
     * Integer count = updateQuery.executeThenApply(stmt -> {
     *     int updateCount = stmt.getUpdateCount();
     *     SQLWarning warning = stmt.getWarnings();
     *     if (warning != null) {
     *         logger.warn("SQL warning: {}", warning.getMessage());
     *     }
     *     return updateCount;
     * });
     * }</pre>
     *
     * @param <R> the type of result returned from the operation
     * @param func the function to apply to the PreparedStatement after execution.
     *               Must not be {@code null}.
     * @return the result of applying {@code func} to the executed PreparedStatement
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code func} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the statement fails, or {@code func} throws {@code SQLException}
     * @see #execute()
     * @see #executeThenApply(Throwables.BiFunction)
     */
    public <R> R executeThenApply(final Throwables.Function<? super Stmt, ? extends R, SQLException> func)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(func, cs.func);

        return executeAndClose(() -> {
            executeStatement();

            return func.apply(stmt);
        });
    }

    /**
     * Executes the SQL statement and applies the provided bi-function to extract a result.
     *
     * <p>This method executes the statement and then applies the provided function to both
     * the PreparedStatement and a boolean indicating whether the first result is a ResultSet.
     * The statement and its results must be consumed inside {@code func}, as described for
     * {@link #executeThenApply(Throwables.Function)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process result based on type
     * Object result = preparedQuery.executeThenApply((stmt, isResultSet) -> {
     *     if (isResultSet) {
     *         return processResultSet(stmt.getResultSet());
     *     } else {
     *         return stmt.getUpdateCount();
     *     }
     * });
     * }</pre>
     *
     * @param <R> the type of result returned from the operation
     * @param func the function to apply to the PreparedStatement. The first parameter is the executed PreparedStatement,
     *               the second parameter indicates if the first result is a ResultSet object.
     *               Must not be {@code null}.
     * @return The result of applying the function to the PreparedStatement
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code func} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the statement fails, or {@code func} throws {@code SQLException}
     * @see #executeThenApply(Throwables.Function)
     * @see #execute()
     */
    public <R> R executeThenApply(final Throwables.BiFunction<? super Stmt, Boolean, ? extends R, SQLException> func)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(func, cs.func);

        return executeAndClose(() -> {
            final boolean isFirstResultSet = executeStatement();

            return func.apply(stmt, isFirstResultSet);
        });
    }

    /**
     * Executes the SQL statement and applies the provided consumer to process the statement.
     *
     * <p>This method executes the statement and then passes the PreparedStatement to the
     * provided consumer for processing. This is useful for side effects or when you don't
     * need to return a value. The statement and its results must be consumed inside {@code consumer},
     * as described for {@link #executeThenApply(Throwables.Function)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process warnings after execution
     * preparedQuery.executeThenAccept(stmt -> {
     *     SQLWarning warning = stmt.getWarnings();
     *     while (warning != null) {
     *         logger.warn("SQL warning: {}", warning.getMessage());
     *         warning = warning.getNextWarning();
     *     }
     * });
     *
     * // Log the affected row count from a separately prepared update query
     * updateQuery.executeThenAccept(stmt -> {
     *     System.out.println("Rows affected: " + stmt.getUpdateCount());
     * });
     * }</pre>
     *
     * @param consumer the consumer to apply to the PreparedStatement after execution.
     *                 Must not be {@code null}.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code consumer} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the statement fails, or the {@code consumer} throws {@code SQLException}
     * @see #execute()
     * @see #executeThenAccept(Throwables.BiConsumer)
     */
    public void executeThenAccept(final Throwables.Consumer<? super Stmt, SQLException> consumer)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(consumer, cs.consumer);

        executeAndClose(() -> {
            executeStatement();

            consumer.accept(stmt);
        });
    }

    /**
     * Executes the SQL statement and applies the provided bi-consumer to process the statement.
     *
     * <p>This method executes the statement and then passes both the PreparedStatement and
     * a boolean indicating whether the first result is a ResultSet to the provided consumer.
     * The statement and its results must be consumed inside {@code consumer}, as described for
     * {@link #executeThenApply(Throwables.Function)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * preparedQuery.executeThenAccept((stmt, isResultSet) -> {
     *     if (isResultSet) {
     *         try (ResultSet rs = stmt.getResultSet()) {
     *             while (rs.next()) {
     *                 System.out.println("Result: " + rs.getString(1));
     *             }
     *         }
     *     } else {
     *         System.out.println("Rows affected: " + stmt.getUpdateCount());
     *     }
     * });
     * }</pre>
     *
     * @param consumer the consumer to apply to the PreparedStatement. The first parameter is the executed PreparedStatement,
     *                 the second parameter indicates if the first result is a ResultSet object.
     *                 Must not be {@code null}.
     * @throws IllegalStateException if this query is closed
     * @throws IllegalArgumentException if {@code consumer} is {@code null}; this query is closed before the exception is thrown (also when {@code closeAfterExecution(false)} is set)
     * @throws SQLException if executing the statement fails, or {@code consumer} throws {@code SQLException}
     * @see #executeThenAccept(Throwables.Consumer)
     * @see #execute()
     */
    public void executeThenAccept(final Throwables.BiConsumer<? super Stmt, Boolean, SQLException> consumer)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(consumer, cs.consumer);

        executeAndClose(() -> {
            final boolean isFirstResultSet = executeStatement();

            consumer.accept(stmt, isFirstResultSet);
        });
    }

    /**
     * Asynchronously executes the provided SQL action using this query instance.
     *
     * <p>The default executor runs the action. A materializing method such as {@code list} still
     * closes the query as soon as that method finishes. For multiple executions in one action,
     * configure {@code closeAfterExecution(false)} and close the query explicitly after use.</p>
     *
     * <p><b>Note:</b> Keep the connection open until {@code sqlAction} completes. The query is
     * automatically closed when the action completes unless {@code closeAfterExecution(false)}
     * is configured. With automatic closing enabled, return a materialized value rather than
     * a JDBC-backed lazy {@link Stream}, which would depend on the closed query. If the task cannot
     * be submitted, the query is likewise closed (unless {@code closeAfterExecution(false)} is configured) before the submission failure is rethrown.</p>
     *
     * <p>A query prepared from a data source while a {@code JdbcUtil} transaction is active for it (it runs on the
     * transaction's connection) is rejected before anything is submitted, and closed unless {@code closeAfterExecution(false)}
     * is set: the connection is used on the transaction's thread only, and the transaction may complete before the task runs.
     * This holds whatever the executor, also one that runs the task on the calling thread, which can't be told before the task
     * is handed over. Called on a thread other than the transaction's, it throws {@code IllegalStateException} without closing
     * the query, as an execution there does. Run such a query directly on the transaction's thread, or prepare it in work run
     * outside the transaction
     * ({@link JdbcUtil#callOutsideTransaction(javax.sql.DataSource, Throwables.Callable)}), on a connection of its own.</p>
     *
     * <p>Scope-free Spring queries are not checked for transaction ownership. Submission does not propagate the Spring
     * transaction or guarantee connection lifetime or exclusive use. For transactional asynchronous work, start the
     * transaction and create the query inside the worker task, using a connection owned by that task.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ContinuableFuture<List<User>> future = preparedQuery
     *     .setInt(1, departmentId)
     *     .callAsync(query -> query.list(User.class));
     *
     * // Do other work while query executes
     *
     * List<User> users = future.get();   // Wait for result
     * }</pre>
     *
     * @param <R> the type of result produced by the SQL operation
     * @param sqlAction the SQL action to be executed asynchronously. Must not be {@code null}.
     * @return A ContinuableFuture representing the result of the asynchronous execution.
     *         A failure raised by {@code sqlAction} itself (including {@code SQLException}) is never thrown by
     *         this method; it is held by the returned future and surfaces from it (as an
     *         {@code ExecutionException} from {@code get()}).
     * @throws IllegalStateException if this query is closed, or the default async executor has already been shut down, or it
     *         is associated with a {@code JdbcUtil} transaction (including a scope participating in Spring)
     * @throws IllegalArgumentException if {@code sqlAction} is {@code null}; this query is closed before the exception is thrown
     * @throws RejectedExecutionException if the executor refuses the task; no future is returned
     * @see #callAsync(Throwables.Function, Executor)
     * @see #runAsync(Throwables.Consumer)
     */
    @Beta
    public <R> ContinuableFuture<R> callAsync(final Throwables.Function<? super This, ? extends R, SQLException> sqlAction)
            throws IllegalStateException, IllegalArgumentException, RejectedExecutionException {
        assertNotClosed();
        // Before the arguments are validated, as for a closed query: ISE before IAE.
        assertNotPreparedInTransaction();

        checkArgNotNull(sqlAction, cs.sqlAction);

        final This q = self();

        return submitAsyncTask(() -> sqlAction.apply(q), defaultAsyncExecutorOrClose(), true);
    }

    /**
     * Asynchronously executes the provided SQL action using this query instance with a custom executor.
     *
     * <p>This method allows asynchronous execution of database operations using a specified
     * executor. This is useful when you want to control the thread pool used for database operations.</p>
     *
     * <p><b>Note:</b> Keep the connection open until {@code sqlAction} completes. The supplied
     * executor determines where the action runs and may execute it on the calling thread.
     * A materializing execution in the action can close the query earlier. The task closes a still-open query unless
     * {@code closeAfterExecution(false)} is configured. With automatic closing enabled, return
     * a materialized value rather than a JDBC-backed lazy {@link Stream}. If the task cannot be
     * submitted, the query is likewise closed (unless {@code closeAfterExecution(false)} is configured) before the submission failure is rethrown.</p>
     *
     * <p>A query prepared from a data source while a {@code JdbcUtil} transaction is active for it (it runs on the
     * transaction's connection) is rejected before anything is submitted, and closed unless {@code closeAfterExecution(false)}
     * is set: the connection is used on the transaction's thread only, and the transaction may complete before the task runs.
     * This holds whatever the executor, also one that runs the task on the calling thread, which can't be told before the task
     * is handed over. Called on a thread other than the transaction's, it throws {@code IllegalStateException} without closing
     * the query, as an execution there does. Run such a query directly on the transaction's thread, or prepare it in work run
     * outside the transaction
     * ({@link JdbcUtil#callOutsideTransaction(javax.sql.DataSource, Throwables.Callable)}), on a connection of its own.</p>
     *
     * <p>Scope-free Spring queries are not checked for transaction ownership. Submission does not propagate the Spring
     * transaction or guarantee connection lifetime or exclusive use. For transactional asynchronous work, start the
     * transaction and create the query inside the worker task, using a connection owned by that task.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ExecutorService customExecutor = Executors.newFixedThreadPool(10);
     * try {
     *     ContinuableFuture<Integer> future = preparedQuery
     *         .setString(1, "INACTIVE")
     *         .setDate(2, sixMonthsAgo)
     *         .callAsync(query -> query.update(), customExecutor);
     *
     *     int count = future.get();
     *     System.out.println("Updated " + count + " inactive users");
     * } finally {
     *     customExecutor.shutdown();
     * }
     * }</pre>
     *
     * @param <R> the type of result produced by the SQL operation
     * @param sqlAction the SQL action to be executed asynchronously. Must not be {@code null}.
     * @param executor the executor to use for asynchronous execution. Must not be {@code null}.
     * @return A ContinuableFuture representing the result of the asynchronous execution.
     *         A failure raised by {@code sqlAction} itself (including {@code SQLException}) is never thrown by
     *         this method; it is held by the returned future and surfaces from it (as an
     *         {@code ExecutionException} from {@code get()}).
     * @throws IllegalStateException if this query is closed or associated with a {@code JdbcUtil} transaction
     *         (including a scope participating in Spring)
     * @throws IllegalArgumentException if {@code sqlAction} or {@code executor} is {@code null}; this query is closed before the exception is thrown
     * @throws RejectedExecutionException if the {@code executor} refuses the task; no future is returned
     * @see #callAsync(Throwables.Function)
     * @see #runAsync(Throwables.Consumer)
     */
    @Beta
    public <R> ContinuableFuture<R> callAsync(final Throwables.Function<? super This, ? extends R, SQLException> sqlAction, final Executor executor)
            throws IllegalStateException, IllegalArgumentException, RejectedExecutionException {
        assertNotClosed();
        // Before the arguments are validated, as for a closed query: ISE before IAE.
        assertNotPreparedInTransaction();

        checkArgNotNull(sqlAction, cs.sqlAction);
        checkArgNotNull(executor, cs.executor);

        final This q = self();

        return submitAsyncTask(() -> sqlAction.apply(q), executor, false);
    }

    /**
     * Asynchronously executes the provided SQL action without returning a result.
     *
     * <p>This method is similar to {@link #callAsync(Throwables.Function)} but for operations that
     * don't return a value (void operations). Useful for INSERT, UPDATE, DELETE operations
     * where you only care about completion, not the result.</p>
     *
     * <p><b>Note:</b> Keep the connection open until {@code sqlAction} completes. By default the first
     * materializing execution closes the query. Task completion closes a still-open query unless
     * {@code closeAfterExecution(false)} is configured. If the task cannot be submitted, the query is closed before the submission
     * failure is rethrown unless {@code closeAfterExecution(false)} is configured.</p>
     *
     * <p>A query prepared from a data source while a {@code JdbcUtil} transaction is active for it (it runs on the
     * transaction's connection) is rejected before anything is submitted, and closed unless {@code closeAfterExecution(false)}
     * is set: the connection is used on the transaction's thread only, and the transaction may complete before the task runs.
     * This holds whatever the executor, also one that runs the task on the calling thread, which can't be told before the task
     * is handed over. Called on a thread other than the transaction's, it throws {@code IllegalStateException} without closing
     * the query, as an execution there does. Run such a query directly on the transaction's thread, or prepare it in work run
     * outside the transaction
     * ({@link JdbcUtil#callOutsideTransaction(javax.sql.DataSource, Throwables.Callable)}), on a connection of its own.</p>
     *
     * <p>Scope-free Spring queries are not checked for transaction ownership. Submission does not propagate the Spring
     * transaction or guarantee connection lifetime or exclusive use. For transactional asynchronous work, start the
     * transaction and create the query inside the worker task, using a connection owned by that task.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ContinuableFuture<Void> future = preparedQuery
     *     .setString(1, "Processing")
     *     .setLong(2, batchId)
     *     .runAsync(query -> {
     *         int updated = query.update();
     *         logger.info("Updated {} records for batch {}", updated, batchId);
     *     });
     *
     * // Continue with other work while update runs
     * future.thenRunAsync(() -> System.out.println("Batch update completed")).get();
     * }</pre>
     *
     * @param sqlAction the SQL action to be executed asynchronously. Must not be {@code null}.
     * @return A ContinuableFuture representing the completion of the asynchronous execution.
     *         A failure raised by {@code sqlAction} itself (including {@code SQLException}) is never thrown by
     *         this method; it is held by the returned future and surfaces from it (as an
     *         {@code ExecutionException} from {@code get()}).
     * @throws IllegalStateException if this query is closed, or the default async executor has already been shut down, or it
     *         is associated with a {@code JdbcUtil} transaction (including a scope participating in Spring)
     * @throws IllegalArgumentException if {@code sqlAction} is {@code null}; this query is closed before the exception is thrown
     * @throws RejectedExecutionException if the executor refuses the task; no future is returned
     * @see #runAsync(Throwables.Consumer, Executor)
     * @see #callAsync(Throwables.Function)
     */
    @Beta
    public ContinuableFuture<Void> runAsync(final Throwables.Consumer<? super This, SQLException> sqlAction)
            throws IllegalStateException, IllegalArgumentException, RejectedExecutionException {
        assertNotClosed();
        // Before the arguments are validated, as for a closed query: ISE before IAE.
        assertNotPreparedInTransaction();

        checkArgNotNull(sqlAction, cs.sqlAction);

        final This q = self();

        return submitAsyncTask(() -> {
            sqlAction.accept(q);
            return null;
        }, defaultAsyncExecutorOrClose(), true);
    }

    /**
     * Asynchronously executes the provided SQL action without returning a result using a custom executor.
     *
     * <p>This method is similar to {@link #runAsync(Throwables.Consumer)} but allows specification of
     * a custom executor for the asynchronous operation.</p>
     *
     * <p><b>Note:</b> Keep the connection open until {@code sqlAction} completes. The supplied
     * executor determines where the action runs and may execute it on the calling thread.
     * A materializing execution in the action can close the query earlier. The task closes a still-open query unless
     * {@code closeAfterExecution(false)} is configured. If the task cannot be submitted, the query
     * is closed before the submission failure is rethrown unless {@code closeAfterExecution(false)} is configured.</p>
     *
     * <p>A query prepared from a data source while a {@code JdbcUtil} transaction is active for it (it runs on the
     * transaction's connection) is rejected before anything is submitted, and closed unless {@code closeAfterExecution(false)}
     * is set: the connection is used on the transaction's thread only, and the transaction may complete before the task runs.
     * This holds whatever the executor, also one that runs the task on the calling thread, which can't be told before the task
     * is handed over. Called on a thread other than the transaction's, it throws {@code IllegalStateException} without closing
     * the query, as an execution there does. Run such a query directly on the transaction's thread, or prepare it in work run
     * outside the transaction
     * ({@link JdbcUtil#callOutsideTransaction(javax.sql.DataSource, Throwables.Callable)}), on a connection of its own.</p>
     *
     * <p>Scope-free Spring queries are not checked for transaction ownership. Submission does not propagate the Spring
     * transaction or guarantee connection lifetime or exclusive use. For transactional asynchronous work, start the
     * transaction and create the query inside the worker task, using a connection owned by that task.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(5);
     * try {
     *     ContinuableFuture<Void> future = preparedQuery
     *         .setTimestamp(1, new Timestamp(System.currentTimeMillis()))
     *         .addBatch()
     *         .runAsync(query -> {
     *             query.batchUpdate();
     *             // Send notification after batch completes
     *             notificationService.sendBatchComplete();
     *         }, scheduler);
     *     future.get();
     * } finally {
     *     scheduler.shutdown();
     * }
     * }</pre>
     *
     * @param sqlAction the SQL action to be executed asynchronously. Must not be {@code null}.
     * @param executor the executor to use for asynchronous execution. Must not be {@code null}.
     * @return A ContinuableFuture representing the completion of the asynchronous execution.
     *         A failure raised by {@code sqlAction} itself (including {@code SQLException}) is never thrown by
     *         this method; it is held by the returned future and surfaces from it (as an
     *         {@code ExecutionException} from {@code get()}).
     * @throws IllegalStateException if this query is closed or associated with a {@code JdbcUtil} transaction
     *         (including a scope participating in Spring)
     * @throws IllegalArgumentException if {@code sqlAction} or {@code executor} is {@code null}; this query is closed before the exception is thrown
     * @throws RejectedExecutionException if the {@code executor} refuses the task; no future is returned
     * @see #runAsync(Throwables.Consumer)
     * @see #callAsync(Throwables.Function)
     */
    @Beta
    public ContinuableFuture<Void> runAsync(final Throwables.Consumer<? super This, SQLException> sqlAction, final Executor executor)
            throws IllegalStateException, IllegalArgumentException, RejectedExecutionException {
        assertNotClosed();
        // Before the arguments are validated, as for a closed query: ISE before IAE.
        assertNotPreparedInTransaction();

        checkArgNotNull(sqlAction, cs.sqlAction);
        checkArgNotNull(executor, cs.executor);

        final This q = self();

        return submitAsyncTask(() -> {
            sqlAction.accept(q);
            return null;
        }, executor, false);
    }

    private Executor defaultAsyncExecutorOrClose() {
        try {
            return JdbcUtil.asyncExecutor.getExecutor();
        } catch (final Throwable e) { // NOSONAR - also an undeclared checked exception
            closeAfterFailedAsyncSubmission(e);
            throw e;
        }
    }

    private static volatile FutureTaskAsyncExecutor defaultFutureTaskAsyncExecutor;

    /**
     * Returns the {@code FutureTaskAsyncExecutor} submitting to {@code executor}: a cached one for JdbcUtil's default executor,
     * a new one for any other.
     *
     * <p>The caller already knows whether this is the default executor. Comparing against
     * {@code JdbcUtil.asyncExecutor.getExecutor()} here would make submissions to a custom executor
     * acquire the default executor's monitor and fail when it has shut down.</p>
     *
     * <p>Caching avoids allocating a {@code FutureTaskAsyncExecutor} wrapper and repeating {@code ThreadPoolExecutor}
     * property lookups in {@link AsyncExecutor#AsyncExecutor(Executor)} on every default-executor submission.</p>
     *
     * @param executor the executor to submit to
     * @param isDefaultExecutor whether {@code executor} is JdbcUtil's default executor
     * @return the wrapper submitting to {@code executor}
     */
    static FutureTaskAsyncExecutor futureTaskExecutorFor(final Executor executor, final boolean isDefaultExecutor) { // package-private for tests
        if (isDefaultExecutor) {
            FutureTaskAsyncExecutor cached = defaultFutureTaskAsyncExecutor;

            if (cached == null || cached.getExecutor() != executor) {
                synchronized (AbstractQuery.class) {
                    cached = defaultFutureTaskAsyncExecutor;
                    if (cached == null || cached.getExecutor() != executor) {
                        cached = new FutureTaskAsyncExecutor(executor);
                        defaultFutureTaskAsyncExecutor = cached;
                    }
                }
            }

            return cached;
        }

        return new FutureTaskAsyncExecutor(executor);
    }

    /**
     * Submits {@code action} for asynchronous execution on {@code executor}. The task closes this query
     * after the action completes or fails, and also when the returned future is cancelled before the
     * action has started (in both cases only if automatic closing is enabled).
     *
     * @param <R> the result type of the action
     * @param action the task to execute
     * @param executor the executor to run it on; must not be {@code null}
     * @param isDefaultExecutor whether {@code executor} is JdbcUtil's default executor (see {@link #futureTaskExecutorFor})
     * @return a {@link ContinuableFuture} representing the asynchronous execution
     * @throws RejectedExecutionException if the {@code executor} refuses the task
     */
    private <R> ContinuableFuture<R> submitAsyncTask(final Callable<? extends R> action, final Executor executor, final boolean isDefaultExecutor)
            throws RejectedExecutionException {
        final AsyncQueryAction<R> taskAction = new AsyncQueryAction<>(this, action);
        final FutureTask<R> futureTask = new AsyncQueryFutureTask<>(taskAction);

        try {
            return futureTaskExecutorFor(executor, isDefaultExecutor).executeTask(futureTask);
        } catch (final Throwable e) { // NOSONAR
            // WHY: Only close the query here if this thread still owns it (detach() returns non-null). A custom executor
            // can dispatch the task to a worker thread and then throw on the submitting thread after the worker has
            // already claimed ownership in AsyncQueryAction.call(); closing here would concurrently close an active query.
            // Detaching unstarted ownership also ensures a rejecting executor retaining the Runnable cannot run the query later.
            // Throwable: an executor can throw a checked exception undeclared (Kotlin, a sneaky throw), as a close handler can.
            if (taskAction.detach() != null) {
                closeAfterFailedAsyncSubmission(e);
            }
            throw e;
        }
    }

    /**
     * Owns the query only until execution or cancellation claims it. Once execution starts, the
     * running stack owns cleanup, so cancellation cannot close a statement still in use. Clearing
     * both fields also lets a retained completed future release the query and the caller's action.
     */
    private static final class AsyncQueryAction<R> implements Callable<R> {
        private AbstractQuery<?, ?> query;
        private Callable<? extends R> action;

        AsyncQueryAction(final AbstractQuery<?, ?> query, final Callable<? extends R> action) {
            this.query = query;
            this.action = action;
        }

        @Override
        public R call() throws Exception {
            final AbstractQuery<?, ?> activeQuery;
            final Callable<? extends R> activeAction;

            synchronized (this) {
                activeQuery = query;

                if (activeQuery == null) {
                    // Cancellation can win after FutureTask selects its Callable but before this body starts.
                    return null;
                }

                activeAction = action;
                query = null;
                action = null;
            }

            Throwable primaryFailure = null;
            try {
                return activeAction.call();
            } catch (final Throwable failure) { // NOSONAR - preserve execution failure over automatic-close cleanup
                primaryFailure = failure;
                throw failure;
            } finally {
                activeQuery.closeAfterExecutionIfAllowed(primaryFailure);
            }
        }

        synchronized AbstractQuery<?, ?> detach() {
            final AbstractQuery<?, ?> detached = query;
            query = null;
            action = null;
            return detached;
        }
    }

    /** A static task avoids retaining the enclosing query after FutureTask clears its Callable. */
    private static final class AsyncQueryFutureTask<R> extends FutureTask<R> {
        private final AsyncQueryAction<R> action;

        AsyncQueryFutureTask(final AsyncQueryAction<R> action) {
            super(action);
            this.action = action;
        }

        @Override
        protected void done() {
            // A cancelled, unstarted FutureTask never invokes its Callable's finally block.
            final AbstractQuery<?, ?> query = action.detach();

            if (query != null) {
                try {
                    query.closeAfterExecutionIfAllowed();
                } catch (final VirtualMachineError e) {
                    // WHY: Never swallow fatal JVM errors such as OutOfMemoryError or StackOverflowError.
                    throw e;
                } catch (final Throwable e) { // NOSONAR
                    // cancel() has no failure channel for cleanup. Preserve its normal return contract. Throwable: close()
                    // rethrows a checked exception that a close handler threw undeclared (see CloseHandlers.run), which
                    // escaped cancel() too.
                    JdbcFailures.restoreInterruptIfInterrupted(e);
                    // A failing appender must respect the same cancellation contract as a failing close handler.
                    final Throwable diagnostic = JdbcUtil.logCleanupFailure(e,
                            () -> logger.error(e, "Failed to close Query after asynchronous task cancellation"));
                    if (diagnostic instanceof final VirtualMachineError vmError) {
                        throw vmError;
                    }
                }
            }
        }
    }

    /**
     * Adapter that exposes {@code AsyncExecutor}'s {@code FutureTask}-accepting {@code execute} method, so
     * the query's asynchronous tasks can be submitted as {@link FutureTask} instances whose {@code done()}
     * hook observes cancellation-before-start for cleanup.
     */
    private static final class FutureTaskAsyncExecutor extends AsyncExecutor {
        /**
         * Creates an adapter for the supplied executor.
         *
         * @param executor the executor that accepts query tasks
         * @throws IllegalArgumentException if {@code executor} is {@code null}
         */
        FutureTaskAsyncExecutor(final Executor executor) throws IllegalArgumentException {
            super(executor);
        }

        /**
         * Submits the already-created future task without hiding its cancellation hook.
         *
         * @param <R> the result type
         * @param task the future task to submit
         * @return a future representing the submitted task
         * @throws RejectedExecutionException if the underlying executor refuses the task
         */
        <R> ContinuableFuture<R> executeTask(final FutureTask<? extends R> task) throws RejectedExecutionException {
            return super.execute(task);
        }
    }

    /**
     * Closes this query after a failed asynchronous submission, using the same failure precedence as
     * {@link #closeSuppressingFailure(Throwable)}. Does nothing if automatic closing is disabled.
     *
     * @param submissionFailure the failure raised while submitting the task
     */
    private void closeAfterFailedAsyncSubmission(final Throwable submissionFailure) {
        if (isCloseAfterExecution) {
            closeSuppressingFailure(submissionFailure);
        }
    }

    /**
     * Closes this query after an operation has failed. Failures of cleanup and its diagnostic
     * are suppressed on the original failure, except that the first {@link VirtualMachineError}
     * takes precedence. Suppressing an {@link InterruptedException} restores the interrupt flag.
     * Rethrowing the same failure instance neither suppresses it nor sets the flag.
     *
     * @param primaryFailure the failure already propagating
     */
    final void closeSuppressingFailure(final Throwable primaryFailure) {
        try {
            close();
        } catch (final Throwable closeFailure) { // NOSONAR
            // Resolve the close failure first. A second VM error from the logger must not displace the first.
            final Throwable failure = JdbcFailures.mergePreservingVmError(primaryFailure, closeFailure);
            JdbcFailures.logBeforeThrowing(() -> logger.error(closeFailure, "Failed to close Query"), failure);
            if (failure != primaryFailure) {
                throw JdbcFailures.rethrow(failure);
            }
        }
    }

    /**
     * Closes this query after a parameter-binding call has failed, unless {@link #assertNotClosed()} rejected that call and
     * left the query open: its owner thread may be using it.
     *
     * <p>Only for the public binding methods, which can be called on any thread. Whoever owns the query (an execution method,
     * a DAO method, a page read) must close it whatever the failure: {@link #closeSuppressingFailure(Throwable)}.</p>
     *
     * @param failure the failure already propagating
     */
    final void closeAfterFailedBinding(final Throwable failure) {
        Throwable primary = failure;
        try {
            if (isRejectionOfCurrentCall(failure)) {
                return;
            }
        } catch (final Throwable causeFailure) { // NOSONAR
            // An application exception can override getCause() with one that fails, also with an Error. Unless it is a
            // VirtualMachineError, it must not replace the failure, and it must never leave the query open.
            primary = JdbcFailures.mergePreservingVmError(failure, causeFailure);
        }

        closeSuppressingFailure(primary);
        if (primary != failure) {
            throw JdbcFailures.rethrow(primary);
        }
    }

    // A user's setter may have wrapped the rejection, any number of times.
    private boolean isRejectionOfCurrentCall(final Throwable failure) {
        // Brent's cycle detection needs only one traversal. Calling an application wrapper's getCause() a second
        // time can itself throw and incorrectly close the query before the rejection is recognized.
        Throwable checkpoint = failure;
        long interval = 1;
        long distance = 0;
        for (Throwable current = failure; current != null;) {
            if (current instanceof final RejectedCallException rejection && rejection.isCurrentCallOn(this)) {
                return true;
            }

            current = current.getCause();

            if (current == checkpoint) {
                return false;
            }
            if (++distance == interval) {
                checkpoint = current;
                interval *= 2;
                distance = 0;
            }
        }

        return false;
    }

    /**
     * Thrown by {@link #assertNotClosed()}, {@link #checkOwnerThread()} and {@link #onClose(Runnable)} when they reject a call but leave the
     * query open, so that a binding method the exception passes through does not close the query either (see
     * {@link #closeAfterFailedBinding(Throwable)}).
     */
    private static final class RejectedCallException extends IllegalStateException {
        private static final long serialVersionUID = 7304216985512047361L;

        // Weak: an exception that is kept must not retain the query with its statement and connection.
        private final transient WeakReference<AbstractQuery<?, ?>> query;
        private final long threadId = Thread.currentThread().threadId();

        RejectedCallException(final AbstractQuery<?, ?> query, final String message) {
            super(message);
            this.query = new WeakReference<>(query);
        }

        // The query must be closed for a rejection of another query, or of a call another thread made: a setter on the owner
        // thread that rethrows its worker's rejection has failed itself.
        boolean isCurrentCallOn(final AbstractQuery<?, ?> candidate) {
            return query != null && query.get() == candidate && threadId == Thread.currentThread().threadId();
        }
    }

    /**
     * Closes this query instance and releases any resources associated with it.
     *
     * <p>This method closes the underlying statement if the query owns it and performs any additional
     * cleanup specified by the close handler. A parameter setter in {@link DataTransferUtil} receives
     * a query that borrows its statement. If the instance is already closed, this method does nothing.</p>
     *
     * <p>The method will, in order:</p>
     * <ul>
     *   <li>Mark this instance as closed</li>
     *   <li>Restore any statement properties this query modified to their original values</li>
     *   <li>Close the underlying statement if owned by the query</li>
     *   <li>Execute any registered close handler</li>
     * </ul>
     *
     * <p><b>Note:</b> After calling close(), execution methods, statement-configuration setters
     * such as {@code setFetchSize}, and {@code addBatch} throw {@link IllegalStateException};
     * plain parameter setters such as {@code setInt} leave the closed-statement check to the JDBC
     * driver, which typically throws {@code SQLException}. Calling {@code close()} again is a no-op.
     * A closed query no longer references the {@code JdbcUtil} transaction it was prepared in, so keeping it does not keep
     * that transaction (and its connection) reachable.</p>
     *
     * <p>Exceptions raised by the driver while restoring properties or closing the statement, including
     * checked exceptions it throws without declaring them, are logged rather than thrown. The close handler
     * runs even if statement cleanup fails with an {@link Error}. The first failure propagates with later
     * failures suppressed, except that the first {@link VirtualMachineError} takes precedence.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * AbstractQuery<?, ?> query = null;
     * try {
     *     query = JdbcUtil.prepareQuery(conn, sql);
     *     // Use query...
     * } finally {
     *     if (query != null) {
     *         query.close();
     *     }
     * }
     *
     * // Or use try-with-resources:
     * try (AbstractQuery<?, ?> autoClosingQuery = JdbcUtil.prepareQuery(conn, sql)) {
     *     // Use autoClosingQuery...
     * } // Automatically closed
     * }</pre>
     *
     * @see AutoCloseable#close()
     */
    @Override
    public void close() {
        // Fast path: avoid monitor acquisition on repeated close() calls (e.g., try-with-resources after auto-close).
        if (isClosed) {
            return;
        }

        final Runnable localCloseHandler;

        synchronized (this) {
            if (isClosed) {
                return;
            }

            isClosed = true;
            boundHandles = null;
            localCloseHandler = closeHandler;
            closeHandler = null;
            // WHY: a closed query that the caller (or a returned stream/result) keeps must not keep the transaction it was
            // prepared in, with its connection, data source and owner thread, reachable after that transaction completes.
            // Every later use fails on isClosed, so the transaction checks no longer need it. Cleared after isClosed is set:
            // those checks read this field first and isClosed second, so one that reads the cleared field also sees the
            // query closed instead of taking it for a query prepared outside a transaction.
            transaction = null;
        }

        if (localCloseHandler == null) {
            closeStatement();
        } else {
            try {
                closeStatement();
            } catch (final Throwable primaryFailure) { // NOSONAR
                // Throwable: an overriding closeStatement() can throw an undeclared checked exception (Kotlin, sneaky throw),
                // which skipped the close handler that releases a data-source query's connection.
                try {
                    localCloseHandler.run();
                } catch (final Throwable handlerFailure) { // NOSONAR
                    JdbcFailures.propagateCleanupFailure(primaryFailure, handlerFailure);
                }

                throw primaryFailure;
            }

            localCloseHandler.run();
        }
    }

    /**
     * Resets any properties this query temporarily modified and closes the underlying
     * {@code PreparedStatement} if the query owns it.
     *
     * <p>This method is called internally by {@link #close()} to perform the actual statement
     * cleanup. Before closing the statement, it restores the original values (captured the
     * first time each property was changed through this query: by a fluent setter, by a
     * library-selected fetch size such as that of {@link #configureForLargeResult()}, or, for the fetch
     * direction, when a read or the query's preparation applied the implicit {@code FETCH_FORWARD} default) of:</p>
     * <ul>
     *   <li>fetch direction</li>
     *   <li>fetch size</li>
     *   <li>max field size</li>
     *   <li>query timeout</li>
     *   <li>the row limit shared by {@code setMaxRows} and {@code setLargeMaxRows}</li>
     * </ul>
     *
     * <p>The {@link #addBatchAction} is also reset to the default to avoid retaining a
     * reference (helpful when the underlying statement is pooled). Any exception raised while
     * resetting a property ({@link SQLException}, {@link RuntimeException}, or a checked exception the
     * driver throws without declaring it) is logged and swallowed, so the remaining properties are still
     * reset and an owned statement is still closed. An {@link Error} skips the remaining resets
     * and propagates after cleanup. The actual close is performed via
     * {@link JdbcUtil#closeQuietly(java.sql.Statement)}, which logs any exception from closing; an
     * {@link Error} still propagates. If both a property reset and {@code JdbcUtil.closeQuietly(stmt)}
     * throw an {@link Error}, the earlier {@link Error} remains primary with the close {@link Error}
     * suppressed, unless closing throws a {@link VirtualMachineError} while the earlier {@link Error}
     * is not a {@link VirtualMachineError} (in which case the {@link VirtualMachineError} becomes
     * primary with the earlier {@link Error} suppressed).</p>
     *
     * @see #close()
     */
    protected void closeStatement() {
        Throwable primaryError = null;
        try {
            // Reset batch action to default to prevent memory leaks
            addBatchAction = defaultAddBatchAction;

            // Each reset is best-effort: any exception from a broken driver, also an undeclared checked one, is logged, so it
            // neither escapes close() (e.g., out of a try-with-resources block) nor skips the remaining resets.
            if (defaultFetchDirection >= 0) {
                try {
                    stmt.setFetchDirection(defaultFetchDirection);
                } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                    logResetFailure(e, "Failed to reset fetch direction");
                }
            }

            // Drivers such as H2 reject a fetch size above the current nonzero row limit. Relax a
            // temporary cap before raising the fetch size, and lower the size before tightening a cap.
            // A cap the statement arrived with is lifted only if the driver rejects the reset (see the retry below).
            final boolean restoreLimitFirst = rowLimitReduced && isFetchSizeCaptured;
            if (restoreLimitFirst) {
                restoreRowLimit();
            }

            if (isFetchSizeCaptured) {
                try {
                    stmt.setFetchSize(defaultFetchSize);
                } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                    // Only an SQLException can be the driver's rejection of the value.
                    if (!(e instanceof final SQLException rejection) || !resetFetchSizeAboveRowLimit(rejection)) {
                        logResetFailure(e, "Failed to reset fetch size");
                    }
                }
            }

            if (defaultMaxFieldSize >= 0) {
                try {
                    stmt.setMaxFieldSize(defaultMaxFieldSize);
                } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                    logResetFailure(e, "Failed to reset max field size");
                }
            }

            if (defaultQueryTimeout >= 0) {
                try {
                    stmt.setQueryTimeout(defaultQueryTimeout);
                } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
                    logResetFailure(e, "Failed to reset query timeout");
                }
            }

            if (!restoreLimitFirst) {
                restoreRowLimit();
            }
        } catch (final Throwable e) { // NOSONAR - a reset or appender Error, or an appender's raw Throwable (logSafely catches only Exception and LinkageError)
            primaryError = e;
            throw e;
        } finally {
            if (ownsStatement) {
                try {
                    JdbcUtil.closeQuietly(stmt);
                } catch (final Throwable closeError) { // NOSONAR - preserve a reset failure over a failed close diagnostic
                    JdbcFailures.propagateCleanupFailure(primaryError, closeError);
                }
            }
        }
    }

    /**
     * Retries a rejected fetch-size reset with the statement's row limit lifted, then puts that limit back.
     *
     * <p>The statement can arrive with a row limit of its own below its fetch size (a limit supplied by a pool or by
     * {@code configureStatement}, under H2's default fetch size of 100). The driver accepts that state, since only its
     * {@code setFetchSize} compares the two, but then rejects the original fetch size on close. Without the retry a
     * borrowed or cached statement keeps the fetch size of this query, and every such query logs a failed reset. Not
     * attempted when the limit does not explain the rejection.</p>
     *
     * @param resetFailure the driver's rejection of the direct reset; a failure of the retry is suppressed on it
     * @return {@code true} if the original fetch size is restored
     */
    private boolean resetFetchSizeAboveRowLimit(final SQLException resetFailure) {
        try {
            final int limit = stmt.getMaxRows();

            if (limit <= 0 || defaultFetchSize <= limit) {
                return false;
            }

            stmt.setMaxRows(0);

            Throwable failure = null;
            try {
                stmt.setFetchSize(defaultFetchSize);
            } catch (final Throwable e) { // NOSONAR - the limit must be put back first
                failure = e;
            }
            try {
                stmt.setMaxRows(limit);
            } catch (final Throwable e) { // NOSONAR
                // Whichever call it came from, an Error must reach the caller rather than be hidden by the other's SQLException.
                failure = e instanceof Error && !(failure instanceof Error) ? JdbcFailures.mergePreservingVmError(e, failure)
                        : JdbcFailures.mergePreservingVmError(failure, e);
            }
            if (failure != null) {
                throw JdbcFailures.rethrow(failure);
            }

            return true;
        } catch (final Exception retryFailure) { //NOSONAR - also an undeclared checked exception; an Error skips the remaining resets
            JdbcFailures.addSuppressed(resetFailure, retryFailure);
            return false;
        }
    }

    private void restoreRowLimit() {
        try {
            if (defaultMaxRows >= 0) {
                stmt.setMaxRows(defaultMaxRows);
            } else if (defaultLargeMaxRows >= 0) {
                stmt.setLargeMaxRows(defaultLargeMaxRows);
            }
        } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw)
            logResetFailure(e, defaultMaxRows >= 0 ? "Failed to reset max rows" : "Failed to reset large max rows");
        }
    }

    /**
     * Logs a failure of the statement cleanup in {@link #closeStatement()} so the cleanup can go on. An {@link Error} is
     * rethrown instead; an {@link InterruptedException} is logged with the thread's interrupt status restored.
     *
     * @param failure the exception thrown while resetting a statement property or clearing its parameters
     * @param message the warning to log
     */
    static void logResetFailure(final Throwable failure, final String message) {
        if (failure instanceof final Error error) {
            throw error;
        }

        JdbcFailures.restoreInterruptIfInterrupted(failure);
        final Throwable diagnostic = JdbcUtil.logCleanupFailure(failure, () -> logger.warn(failure, message));
        if (diagnostic != null) {
            throw JdbcFailures.rethrow(diagnostic);
        }
    }

    /**
     * Closes this query after execution if automatic closing is enabled.
     *
     * <p>This method is called internally after each execution method to implement
     * the automatic resource management behavior. If closeAfterExecution is true
     * (the default), the query will be closed automatically.</p>
     */
    void closeAfterExecutionIfAllowed() {
        if (isCloseAfterExecution) {
            close();
        }
    }

    /**
     * Closes this query if automatic closing is enabled. After a failed execution,
     * {@link #closeSuppressingFailure(Throwable)} preserves the failure unless a VM failure takes precedence.
     *
     * @param primaryFailure the failure already propagating, or {@code null} to close normally
     */
    final void closeAfterExecutionIfAllowed(final Throwable primaryFailure) {
        if (isCloseAfterExecution) {
            if (primaryFailure == null) {
                close();
            } else {
                closeSuppressingFailure(primaryFailure);
            }
        }
    }

    /**
     * Verifies that this query instance is not closed, and, for a query prepared in a transaction (see {@link #transaction}),
     * that it runs on the transaction's thread while the transaction is open.
     *
     * <p>Execution methods and other operations that require an open query call this check internally.</p>
     *
     * @throws IllegalStateException if this instance has been closed, or it was prepared in a transaction and is used on
     *         another thread (it is not closed then: the owner thread may be using it), or after the transaction has completed
     *         (for one participating in a Spring-managed transaction: after that Spring transaction has begun to complete), in which
     *         case this query is closed first, unless {@code closeAfterExecution(false)} is set
     */
    void assertNotClosed() throws IllegalStateException {
        // Read before isClosed: close() sets isClosed and then clears this field. Read after the isClosed test, a null left by
        // a close() running in between passed for "not prepared in a transaction", which let a thread other than the
        // transaction's skip the owner-thread check below. A null read here because of close() is always followed by
        // isClosed == true.
        final TransactionContext tran = transaction;

        if (isClosed) {
            throw alreadyClosed();
        }

        if (tran != null) {
            // A query prepared in a transaction ran on another thread (with that thread's work and the transaction's own on one
            // connection), or after the transaction had released its connection, to a pool that may have handed it to another
            // thread (with closeAfterExecution(false)). Not closed on another thread, where the owner thread may be using it.
            checkOwnerThread(tran);

            try {
                tran.assertDeferredQueryCanRun();
            } catch (final IllegalStateException e) {
                if (Thread.holdsLock(this) && deferTransactionClose) {
                    // WHY: onClose(Runnable) invokes assertNotClosed() inside synchronized (this) so registration
                    // cannot race past close(); defer closing until the monitor is released so close handlers
                    // cannot deadlock on this monitor.
                    deferredTransactionFailure = e;
                    throw e;
                }

                if (!isCloseAfterExecution) {
                    throw new RejectedCallException(this, e.getMessage());
                }

                // Closed as after a failed execution: it was left open, with its statement and close handlers.
                closeSuppressingFailure(e);
                throw e;
            }
        }
    }

    /**
     * Rejects a call on another thread than that of the transaction this query was prepared in, and leaves the query open.
     *
     * <p>For the methods that bind several values, before they bind the first one. Without this check, such a call was rejected
     * only when it reached a repeated stream: the owner thread then executed its query with the values bound until there.
     * Whether this query is closed is not checked; the statement reports that.</p>
     *
     * @throws IllegalStateException if this query was prepared in a transaction of another thread
     */
    final void checkOwnerThread() throws IllegalStateException {
        final TransactionContext tran = transaction;

        if (tran != null) {
            checkOwnerThread(tran);
        }
    }

    private void checkOwnerThread(final TransactionContext tran) throws IllegalStateException {
        try {
            tran.assertOwnerThread();
        } catch (final IllegalStateException e) {
            throw new RejectedCallException(this, e.getMessage());
        }
    }

    private IllegalStateException alreadyClosed() {
        return new IllegalStateException("This " + ClassUtil.getSimpleClassName(getClass()) + " has already been closed");
    }

    /**
     * As {@link #assertNotClosed()}, for the deferred execution of a lazy result (a {@code Stream}) that an execution method
     * returned after checking this query on the calling thread: a query prepared in a transaction is only checked to run
     * before the transaction completes. A parallel stream starts the execution on one of its worker threads while the
     * thread that consumes the stream waits for it; the stream reads the rows one thread at a time.
     *
     * @throws IllegalStateException if this instance has been closed, or it was prepared in a transaction that has completed
     */
    private void assertNotClosedForDeferredExecution() throws IllegalStateException {
        // Read before isClosed, as in assertNotClosed(): a null left by a concurrent close() must not skip the check below.
        final TransactionContext tran = transaction;

        if (isClosed) {
            throw alreadyClosed();
        }

        if (tran != null) {
            // Refusing the worker thread failed every parallel stream of a query prepared in a transaction.
            tran.assertDeferredQueryCanRun();
        }
    }

    /**
     * Rejects asynchronous handoff of a query associated with a {@code JdbcUtil} transaction, including a scope participating
     * in Spring. Its connection belongs to the transaction's thread. Uses the same cleanup policy as a failed submission.
     *
     * @throws IllegalStateException if this query is associated with a {@code JdbcUtil} transaction, or has been closed since
     *         the caller's {@link #assertNotClosed()}
     */
    private void assertNotPreparedInTransaction() throws IllegalStateException {
        // Read before isClosed, as in assertNotClosed(): a query closed (by another thread) since the caller's
        // assertNotClosed() has this field cleared, and was handed over as if it had been prepared outside a transaction.
        final TransactionContext tran = transaction;

        if (isClosed) {
            throw alreadyClosed();
        }

        if (tran != null) {
            final IllegalStateException failure = new IllegalStateException("This " + ClassUtil.getSimpleClassName(getClass()) + " was prepared in "
                    + "transaction(id=" + tran.id() + ")" + " on its connection, which is used only on the transaction's thread: it can't run asynchronously");
            closeAfterFailedAsyncSubmission(failure);
            throw failure;
        }
    }

    /**
     * Validates that the provided argument is not {@code null}.
     *
     * <p>If the argument is {@code null}, this method closes the query, even with {@code closeAfterExecution(false)},
     * before throwing an IllegalArgumentException; a close failure is suppressed on it, except that a
     * {@link VirtualMachineError} takes precedence (see {@link #closeSuppressingFailure(Throwable)}).</p>
     *
     * @param arg the argument to check
     * @param argName the name of the argument for error messaging
     * @throws IllegalArgumentException if {@code arg} is null
     */
    protected void checkArgNotNull(final Object arg, final String argName) throws IllegalArgumentException {
        if (arg == null) {
            final IllegalArgumentException iae = new IllegalArgumentException("'" + argName + "' can't be null");

            closeSuppressingFailure(iae);

            throw iae;
        }
    }

    /**
     * Validates that the provided argument is positive (greater than zero).
     *
     * <p>If the argument is not positive, this method closes the query as {@link #checkArgNotNull(Object, String)} does
     * before throwing an IllegalArgumentException.</p>
     *
     * @param arg the argument to check
     * @param argName the name of the argument for error messaging
     * @throws IllegalArgumentException if {@code arg} is not positive (i.e. less than or equal to zero)
     */
    protected void checkArgPositive(final int arg, final String argName) throws IllegalArgumentException {
        if (arg <= 0) {
            final IllegalArgumentException iae = new IllegalArgumentException("'" + argName + "' can't be negative or zero: " + arg);

            closeSuppressingFailure(iae);

            throw iae;
        }
    }

    /**
     * Validates a boolean condition.
     *
     * <p>If the condition is {@code false}, this method closes the query as {@link #checkArgNotNull(Object, String)} does
     * before throwing an IllegalArgumentException with the provided error message.</p>
     *
     * @param b the condition to check
     * @param errorMsg the error message to use if the condition is false
     * @throws IllegalArgumentException if {@code b} is false
     */
    protected void checkArgument(final boolean b, final String errorMsg) throws IllegalArgumentException {
        if (!b) {
            final IllegalArgumentException iae = new IllegalArgumentException(errorMsg);

            closeSuppressingFailure(iae);

            throw iae;
        }
    }

    /**
     * Validates that the given {@code sqlType} is one of the standard {@code java.sql.Types} /
     * {@link java.sql.JDBCType} constants. Vendor-specific type codes outside that standard set are
     * rejected. Used by the {@code setObject(int, Object, int, ...)} setters to reject a bad SQL type up
     * front rather than letting it propagate to the driver as an opaque failure.
     *
     * <p>Consistent with {@link #checkArgument(boolean, String)} and {@link #checkArgNotNull(Object, String)},
     * this method closes the query before throwing the {@link IllegalArgumentException}, so a bad
     * {@code sqlType} invalidates the statement.</p>
     *
     * @param sqlType the SQL type code to validate
     * @throws IllegalArgumentException if {@code sqlType} is not a standard {@code java.sql.Types} constant
     */
    protected void checkSqlType(final int sqlType) throws IllegalArgumentException {
        if (!VALID_SQL_TYPES.contains(sqlType)) {
            final IllegalArgumentException iae = new IllegalArgumentException(
                    "Invalid SQL type " + sqlType + "; must be one of the standard java.sql.Types constants");

            closeSuppressingFailure(iae);

            throw iae;
        }
    }
}
