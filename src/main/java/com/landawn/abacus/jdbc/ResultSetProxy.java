/*
 * Copyright (c) 2025, Haiyang Li.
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
import java.math.BigDecimal;
import java.net.URL;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Date;
import java.sql.NClob;
import java.sql.Ref;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.RowId;
import java.sql.SQLException;
import java.sql.SQLType;
import java.sql.SQLWarning;
import java.sql.SQLXML;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.Calendar;
import java.util.HashMap;
import java.util.Map;

import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.jdbc.Jdbc.ColumnGetter;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Throwables;

/**
 * A proxy wrapper for {@link ResultSet} that provides optimized column value retrieval
 * with intelligent type handling and caching.
 *
 * <p>This class wraps a {@link ResultSet} and enhances performance by caching column getter
 * strategies based on the actual data types encountered. It provides special handling for
 * Oracle-specific data types (oracle.sql.TIMESTAMP, oracle.sql.DATE, etc.) and automatically
 * converts them to standard Java SQL types.</p>
 *
 * <p>The proxy uses two caching mechanisms:</p>
 * <ul>
 *   <li>Index-based caching of getter strategies for column index access</li>
 *   <li>Label-based caching of getter strategies for column label access</li>
 * </ul>
 *
 * <p>Key features:</p>
 * <ul>
 *   <li>Automatic detection and conversion of Oracle SQL types (including {@code TIMESTAMPTZ}/{@code TIMESTAMPLTZ}) to standard Java types</li>
 *   <li>Inline materialization of {@link Blob} values to {@code byte[]} and {@link Clob} values to {@code String}</li>
 *   <li>Performance optimization through getter strategy caching</li>
 *   <li>Transparent delegation of all {@link ResultSet} operations</li>
 *   <li>Special handling for DATE/TIMESTAMP type disambiguation</li>
 * </ul>
 *
 * <p><b>Method Delegation:</b></p>
 * <p>With default wrapping, all standard {@link ResultSet} methods are transparently delegated to the underlying
 * ResultSet instance without modification. Only the {@link #getObject(int)} and
 * {@link #getObject(String)} methods provide enhanced functionality with Oracle-specific
 * type conversion and performance optimization through caching. The {@code java.sql.Wrapper}
 * methods ({@link #unwrap(Class)} and {@link #isWrapperFor(Class)}) are the only other
 * exception: they first consider the proxy itself before consulting the delegate.</p>
 * <p>Multiple-result traversal of MySQL Connector/J streaming results instead makes {@link #close()} read the
 * unread rows and leave releasing the result to its statement, while {@link #isClosed()} reflects the wrapper's
 * closed state (see {@link #wrap(ResultSet, boolean)}). A wrapper with a close handler (see
 * {@link #wrap(ResultSet, boolean, Throwables.Runnable)}) makes {@link #close()} run that handler once instead of closing
 * the delegate, and {@link #isClosed()} likewise reports {@code true} after that first call even if the handler leaves the
 * delegate open.</p>
 *
 * <p>This class is marked as {@link Internal} and is intended for framework use only;
 * it is package-private and not part of the public API. Application code should not
 * reference this class directly. Like the wrapped {@code ResultSet}, an instance is
 * intended for single-threaded cursor access.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * try (ResultSet proxy = ResultSetProxy.wrap(
 *         stmt.executeQuery("SELECT id, created_ts, photo FROM account"))) {
 *     while (proxy.next()) {
 *         long id = proxy.getLong("id");
 *         // getObject(...) applies Oracle type normalization and LOB materialization
 *         Object ts = proxy.getObject("created_ts"); // java.sql.Timestamp
 *         Object photo = proxy.getObject("photo");   // byte[] (Blob materialized)
 *     }
 * }
 * }</pre>
 *
 * @see ResultSet
 * @see ColumnGetter
 */
@Internal
final class ResultSetProxy implements ResultSet {

    /**
     * Lazily-initialized cache of the {@link ColumnGetter} strategy selected for each column index,
     * used by {@link #getObject(int)}. Sized to the column count plus one so it can be indexed
     * directly by the 1-based JDBC column index; an entry stays {@code null} until the first
     * non-null value is read for that column.
     */
    private ColumnGetter<?>[] columnGetters;

    /**
     * Lazily-initialized cache of resolved indexes and getter strategies for column labels.
     * Indexes are cached even when a column contains only nulls; getter selection still waits
     * for the first non-null value.
     */
    private Map<String, LabelGetter> columnGettersByLabel;

    /**
     * Lazily cached {@link ResultSetMetaData} reused across index and label {@code getObject} lookups
     * so multiple columns do not re-fetch metadata from the driver. Cleared on {@link #close()}.
     */
    private ResultSetMetaData metaData;

    /**
     * The resolved column index of one label and, once a non-null value has been read, its getter strategy.
     */
    private static final class LabelGetter {
        final int columnIndex;
        ColumnGetter<?> getter;

        LabelGetter(final int columnIndex) {
            this.columnIndex = columnIndex;
        }
    }

    /**
     * The non-null wrapped {@link ResultSet} to which every operation is delegated.
     */
    private final ResultSet delegate;

    // Sentinels for generic/polymorphic columns whose metadata has already been inspected so subsequent
    // java.sql.Date or oracle.sql.DATE rows skip repeated ResultSetMetaData.getColumnClassName() calls.
    private static final ColumnGetter<Object> GENERIC_NON_TIMESTAMP = (rs, columnIndex) -> rs.getObject(columnIndex);
    private static final ColumnGetter<Object> GENERIC_TIMESTAMP = (rs, columnIndex) -> rs.getObject(columnIndex);

    /**
     * Whether {@link #close()} reads the remaining rows and leaves the delegate open; see {@link #wrap(ResultSet, boolean)}.
     */
    private final boolean readToEndOnClose;

    // Only tracked for forward-only streaming results. JDBC allows next() to fail after the first false.
    private boolean reachedEnd;

    /**
     * Optional custom close action invoked at most once by {@link #close()} when statement-level draining is required.
     */
    private Throwables.Runnable<SQLException> closeHandler;

    // Keep the wrapper identifiable after close without retaining the query captured by its handler.
    private static final Throwables.Runnable<SQLException> COMPLETED_HANDLER = () -> {
    };

    /**
     * Whether {@link #close()} has been called on a wrapper that leaves its delegate open or runs {@link #closeHandler}.
     */
    private boolean closed;

    /**
     * Whether {@link #close()} has been invoked on this proxy (kept separate from {@link #closed} so plain proxies
     * still delegate {@link #isClosed()} to {@code delegate.isClosed()}). Prevents rebuilding lookup caches after close.
     */
    private boolean closeCalled;

    /**
     * Constructs a new ResultSetProxy wrapping the specified ResultSet.
     * The proxy will enhance the performance of {@code getObject()} calls through caching
     * while transparently delegating all other operations to the underlying ResultSet.
     *
     * <p>Use {@link #wrap(ResultSet)} when a {@code null} input should produce a {@code null} wrapper.</p>
     *
     * @param delegate the ResultSet to be wrapped, must not be {@code null}
     * @throws IllegalArgumentException if {@code delegate} is {@code null}
     */
    ResultSetProxy(ResultSet delegate) throws IllegalArgumentException {
        this(delegate, false, null);
    }

    private ResultSetProxy(final ResultSet delegate, final boolean readToEndOnClose, final Throwables.Runnable<SQLException> closeHandler)
            throws IllegalArgumentException {
        this.delegate = N.checkArgNotNull(delegate, cs.delegate);
        this.readToEndOnClose = readToEndOnClose;
        this.closeHandler = closeHandler;
    }

    /**
     * Creates a ResultSetProxy wrapper for the specified ResultSet.
     * Returns {@code null} if the input ResultSet is {@code null}.
     *
     * <p>This factory method is the recommended way to create ResultSetProxy instances.
     * It provides null-safety by returning {@code null} when given a {@code null} ResultSet.</p>
     *
     * @param rs the ResultSet to wrap, may be {@code null}
     * @return {@code rs} itself if it already is a plain ResultSetProxy (neither reading to the end on close nor running a
     *         close handler), otherwise a new ResultSetProxy wrapping it; {@code null} if rs is {@code null}
     */
    static ResultSetProxy wrap(ResultSet rs) {
        return wrap(rs, false);
    }

    /**
     * Creates a ResultSetProxy for one result of a multiple-result iteration. The opt-in is used for the results of a
     * MySQL Connector/J statement that streams them ({@code fetchSize = Integer.MIN_VALUE}): Connector/J cannot close
     * one streamed result while its statement streams the next (the close fails and discards that result's rows), and
     * it rejects every later statement on the connection until all streamed results are read.
     *
     * <p>When enabled, the first {@link #close()} call marks this wrapper closed and, if the delegate is still open,
     * advances it to the end without reading column values. The iterator releases the delegate by
     * advancing the statement. Once no results remain, it closes the final driver cursor.
     * A failure while reading is propagated, and later {@code close()} calls do nothing.
     * {@link #isClosed()} reports {@code true} after the first call; other methods keep delegating.</p>
     *
     * @param rs the ResultSet to wrap, may be {@code null}
     * @param readToEndOnClose whether closing reads the unread rows and leaves the delegate open;
     *        {@code false} preserves the behavior of {@link #wrap(ResultSet)}
     * @return {@code rs} itself if it already is a ResultSetProxy with the same {@code readToEndOnClose} setting and no close
     *         handler, otherwise a new ResultSetProxy wrapping it; {@code null} if rs is {@code null}
     */
    static ResultSetProxy wrap(final ResultSet rs, final boolean readToEndOnClose) {
        if (rs == null) {
            return null;
        }
        if (rs instanceof ResultSetProxy existing && existing.readToEndOnClose == readToEndOnClose && existing.closeHandler == null) {
            return existing;
        }
        return new ResultSetProxy(rs, readToEndOnClose, null);
    }

    /**
     * Wraps {@code rs} so that {@link #close()} runs {@code closeHandler} once, in place of closing or reading the delegate.
     * The wrapper is marked closed before the handler runs, so a failing handler is not retried; the delegate is left to the
     * handler or to its statement. {@link #reportsStatementErrorOnClose()} returns {@code true} for such a wrapper, and the
     * other {@code wrap} overloads never reuse it.
     *
     * <p>With a (non-{@code null}) close handler, {@code readToEndOnClose} has no effect on {@link #close()}: the handler
     * decides what it does, in place of reading the delegate to its end, and the other {@code wrap} overloads refuse any
     * wrapper with a handler, whatever the flag. Reading the unread rows, if needed, is up to the handler; with the flag set,
     * {@link #next()} records reaching the end, so {@link #drainStreamingRows()} does not advance a finished cursor again.</p>
     *
     * @param rs the ResultSet to wrap, may be {@code null}
     * @param readToEndOnClose ignored by {@link #close()} when {@code closeHandler} is not {@code null} (it then only enables
     *        the end tracking described above); otherwise as for {@link #wrap(ResultSet, boolean)}
     * @param closeHandler run by the first {@link #close()} call; if {@code null}, delegates to
     *        {@link #wrap(ResultSet, boolean)} with the same {@code readToEndOnClose}
     * @return a ResultSetProxy (reusing {@code rs} when {@code closeHandler} is {@code null} and
     *         {@link #wrap(ResultSet, boolean)} does), or {@code null} if {@code rs} is {@code null}
     */
    static ResultSetProxy wrap(final ResultSet rs, final boolean readToEndOnClose, final Throwables.Runnable<SQLException> closeHandler) {
        if (rs == null) {
            return null;
        }
        if (closeHandler == null) {
            return wrap(rs, readToEndOnClose);
        }
        return new ResultSetProxy(rs, readToEndOnClose, closeHandler);
    }

    /**
     * Lets the statement drain the current streaming cursor before advancing to later results. Like
     * {@link #wrap(ResultSet, boolean, Throwables.Runnable)} with {@code readToEndOnClose = true}, except that the handler
     * receives the new wrapper (typically to pass it to {@link #drainStreamingRows()}); a new wrapper is always created,
     * even if {@code rs} already is a {@code ResultSetProxy}.
     *
     * @param rs the current driver cursor; must not be {@code null}
     * @param closeHandler the statement's cleanup operation, called once with the wrapper even if cleanup fails; must not be {@code null}
     * @return a wrapper that delegates closing to the handler
     * @throws IllegalArgumentException if {@code rs} or {@code closeHandler} is {@code null}
     */
    static ResultSetProxy wrapStreaming(final ResultSet rs, final Throwables.Consumer<ResultSetProxy, SQLException> closeHandler)
            throws IllegalArgumentException {
        // Check rs here: the constructor would name it "delegate" in the exception message.
        N.checkArgNotNull(rs, cs.rs);
        N.checkArgNotNull(closeHandler, cs.closeHandler);
        final ResultSetProxy result = new ResultSetProxy(rs, true, null);
        result.closeHandler = () -> closeHandler.accept(result);
        return result;
    }

    /**
     * Unwraps this proxy to return an object that implements the given interface.
     * Interfaces implemented by this proxy are satisfied by the proxy itself; other
     * interfaces are delegated to the wrapped {@code ResultSet}.
     *
     * @param <T> the type of the object to be returned
     * @param iface a Class defining an interface that the result must implement
     * @return an object that implements the interface, may be a proxy
     * @throws SQLException if no object implementing the interface is found
     */
    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface != null && iface.isInstance(this)) {
            return iface.cast(this);
        }

        return delegate.unwrap(iface);
    }

    /**
     * Returns {@code true} if this proxy or its delegate implements the given interface.
     *
     * @param iface a Class defining an interface
     * @return {@code true} if this implements the interface or directly or indirectly wraps an object that does
     * @throws SQLException if the wrapped result set fails to determine whether it wraps the requested interface
     */
    @Override
    public boolean isWrapperFor(Class<?> iface) throws SQLException {
        return iface != null && (iface.isInstance(this) || delegate.isWrapperFor(iface));
    }

    /**
     * Moves the cursor forward one row from its current position.
     * Delegates to the underlying ResultSet.
     *
     * @return {@code true} if the new current row is valid; {@code false} if there are no more rows
     * @throws SQLException if the driver fails while executing {@code next} on the wrapped result set or this method is called on a closed
     *         result set
     */
    @Override
    public boolean next() throws SQLException {
        final boolean hasRow = delegate.next();
        if (!hasRow && readToEndOnClose) {
            reachedEnd = true;
        }
        return hasRow;
    }

    /**
     * Releases cached metadata, column indexes and getter strategies. If the underlying result set
     * remains readable, subsequent {@code getObject} calls perform conversions without caching them.
     *
     * <p>Closing delegates to the underlying result set except for a MySQL streaming multiple-result wrapper
     * (see {@link #wrap(ResultSet, boolean)}), which reads the unread rows and leaves releasing the delegate to its statement,
     * and a wrapper with a close handler (see {@link #wrap(ResultSet, boolean, Throwables.Runnable)}), whose first call runs
     * the handler. Both special wrappers ignore subsequent close calls even if the first call failed.</p>
     *
     * @throws SQLException if reading unread streaming rows, running the close handler or closing the wrapped result set fails
     */
    @Override
    public void close() throws SQLException {
        closeCalled = true;
        columnGetters = null;
        columnGettersByLabel = null;
        metaData = null;

        if (closeHandler != null) {
            if (!closed) {
                closed = true;
                final Throwables.Runnable<SQLException> handler = closeHandler;
                closeHandler = COMPLETED_HANDLER;
                handler.run();
            }
        } else if (!readToEndOnClose) {
            delegate.close();
        } else if (!closed) {
            closed = true;

            // Closing the delegate would fail and discard the rows of the next streamed result. Once this one is read to
            // its end, the statement can advance past it and release it.
            drainStreamingRows();
        }
    }

    /**
     * Reads, without materializing column values, the rows that neither the caller nor a previous drain has consumed; does
     * nothing if the delegate reports that it is closed. The end reached by the caller is only known for a wrapper created
     * with {@code readToEndOnClose = true} (JDBC lets {@code next()} fail once it has returned {@code false}).
     *
     * @throws SQLException if checking whether the delegate is closed or advancing it fails
     */
    void drainStreamingRows() throws SQLException {
        // Older drivers can stream results without implementing isClosed(). They still need to be drained.
        if (!reachedEnd && !JdbcUtil.isResultSetClosed(delegate)) {
            if (delegate instanceof final ResultSetProxy inner) {
                // Respect and propagate reachedEnd across nested proxies so an exhausted driver cursor is never advanced twice.
                inner.drainStreamingRows();
            } else {
                while (delegate.next()) {
                    // Discard unread rows without materializing their column values.
                }
            }
            reachedEnd = true;
        }
    }

    /**
     * Returns whether {@link #close()} can report an error of the statement: a MySQL streaming wrapper reads its unread rows
     * (see {@link #wrap(ResultSet, boolean)}), and a wrapper with a close handler (see {@link #wrap(ResultSet, boolean, Throwables.Runnable)})
     * reads the statement's remaining results. WHY: closed quietly when only the MySQL streaming flag was tested, the
     * error a stored procedure raised after its first result (a SQL Server {@code RAISERROR} met while draining a reusable
     * {@code CallableQuery}) failed {@code list(...)} but was only logged by {@code stream(...)}. A plain wrapper (see
     * {@link #wrap(ResultSet)}) of such a wrapper reports it as well, since its {@code close()} closes that wrapper.
     *
     * @return {@code true} if closing this wrapper may throw an error raised by its statement
     */
    boolean reportsStatementErrorOnClose() {
        // WHY the delegate: wrap(rs) and wrap(rs, false) never reuse a reading or close-handler wrapper but wrap it in a plain
        // one, whose close() runs the inner wrapper's read or handler; reporting false would make it be closed quietly.
        return readToEndOnClose || closeHandler != null || (delegate instanceof final ResultSetProxy inner && inner.reportsStatementErrorOnClose());
    }

    /**
     * Returns the result set this proxy wraps: the driver result set, or another {@code ResultSetProxy} when a proxy was
     * wrapped again (for example {@code wrap(plainProxy, true)}, or any proxy wrapped with a close handler). Unwrap it
     * repeatedly to reach the driver result set.
     *
     * @return the delegate, never {@code null}
     */
    ResultSet delegate() {
        return delegate;
    }

    /**
     * Reports whether the last column read had a value of SQL NULL.
     *
     * <p>Note that you must first call one of the getter methods on a column to try to read its value
     * and then call this method to see if the value read was SQL NULL. Delegates to the underlying
     * {@link ResultSet}.</p>
     *
     * @return {@code true} if the last column value read was SQL NULL and {@code false} otherwise
     * @throws SQLException if the driver fails while executing {@code wasNull} on the wrapped result set or this method is called on a closed
     *         result set
     */
    @Override
    public boolean wasNull() throws SQLException {
        return delegate.wasNull();
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code String}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getString} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public String getString(int columnIndex) throws SQLException {
        return delegate.getString(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code boolean}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return the column value; if the value is SQL NULL, the value returned is {@code false}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getBoolean} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public boolean getBoolean(int columnIndex) throws SQLException {
        return delegate.getBoolean(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code byte}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return the column value; if the value is SQL NULL, the value returned is {@code 0}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getByte} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public byte getByte(int columnIndex) throws SQLException {
        return delegate.getByte(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code short}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return the column value; if the value is SQL NULL, the value returned is {@code 0}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getShort} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public short getShort(int columnIndex) throws SQLException {
        return delegate.getShort(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as an {@code int}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return the column value; if the value is SQL NULL, the value returned is {@code 0}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getInt} on the wrapped result set
     *         or this method is called on a closed result set
     */
    @Override
    public int getInt(int columnIndex) throws SQLException {
        return delegate.getInt(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code long}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return the column value; if the value is SQL NULL, the value returned is {@code 0}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getLong} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public long getLong(int columnIndex) throws SQLException {
        return delegate.getLong(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code float}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return the column value; if the value is SQL NULL, the value returned is {@code 0}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getFloat} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public float getFloat(int columnIndex) throws SQLException {
        return delegate.getFloat(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code double}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return the column value; if the value is SQL NULL, the value returned is {@code 0}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getDouble} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public double getDouble(int columnIndex) throws SQLException {
        return delegate.getDouble(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link BigDecimal}
     * with the given scale (number of digits to the right of the decimal point).
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param scale the number of digits to the right of the decimal point
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getBigDecimal} on the wrapped
     *         result set or this method is called on a closed result set
     * @deprecated Deprecated in the JDBC API since JDK 1.2; use {@link #getBigDecimal(int)} instead.
     */
    @Deprecated(since = "1.2")
    @Override
    public BigDecimal getBigDecimal(int columnIndex, int scale) throws SQLException {
        return delegate.getBigDecimal(columnIndex, scale);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code byte} array.
     * The bytes represent the raw values returned by the driver. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getBytes} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public byte[] getBytes(int columnIndex) throws SQLException {
        return delegate.getBytes(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Date}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getDate} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public Date getDate(int columnIndex) throws SQLException {
        return delegate.getDate(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Time}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getTime} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public Time getTime(int columnIndex) throws SQLException {
        return delegate.getTime(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Timestamp}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getTimestamp} on the wrapped
     *         result set or this method is called on a closed result set
     */
    @Override
    public Timestamp getTimestamp(int columnIndex) throws SQLException {
        return delegate.getTimestamp(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a stream of ASCII characters.
     * The value can then be read in chunks from the stream. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return a Java input stream that delivers the column value as a stream of one-byte ASCII characters; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getAsciiStream} on the wrapped
     *         result set or this method is called on a closed result set
     */
    @Override
    public InputStream getAsciiStream(int columnIndex) throws SQLException {
        return delegate.getAsciiStream(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a stream of two-byte Unicode characters.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return a Java input stream that delivers the column value as a stream of two-byte Unicode characters; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getUnicodeStream} on the wrapped
     *         result set or this method is called on a closed result set
     * @deprecated Deprecated in the JDBC API since JDK 1.2; use {@link #getCharacterStream(int)} instead.
     */
    @Deprecated(since = "1.2")
    @Override
    public InputStream getUnicodeStream(int columnIndex) throws SQLException {
        return delegate.getUnicodeStream(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a binary stream of uninterpreted bytes.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return a Java input stream that delivers the column value as a stream of uninterpreted bytes; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getBinaryStream} on the wrapped
     *         result set or this method is called on a closed result set
     */
    @Override
    public InputStream getBinaryStream(int columnIndex) throws SQLException {
        return delegate.getBinaryStream(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code String}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getString} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public String getString(String columnLabel) throws SQLException {
        return delegate.getString(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code boolean}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column value; if the value is SQL NULL, the value returned is {@code false}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getBoolean} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public boolean getBoolean(String columnLabel) throws SQLException {
        return delegate.getBoolean(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code byte}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column value; if the value is SQL NULL, the value returned is {@code 0}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getByte} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public byte getByte(String columnLabel) throws SQLException {
        return delegate.getByte(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code short}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column value; if the value is SQL NULL, the value returned is {@code 0}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getShort} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public short getShort(String columnLabel) throws SQLException {
        return delegate.getShort(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as an {@code int}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column value; if the value is SQL NULL, the value returned is {@code 0}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getInt} on the wrapped result set
     *         or this method is called on a closed result set
     */
    @Override
    public int getInt(String columnLabel) throws SQLException {
        return delegate.getInt(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code long}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column value; if the value is SQL NULL, the value returned is {@code 0}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getLong} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public long getLong(String columnLabel) throws SQLException {
        return delegate.getLong(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code float}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column value; if the value is SQL NULL, the value returned is {@code 0}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getFloat} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public float getFloat(String columnLabel) throws SQLException {
        return delegate.getFloat(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code double}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column value; if the value is SQL NULL, the value returned is {@code 0}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getDouble} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public double getDouble(String columnLabel) throws SQLException {
        return delegate.getDouble(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link BigDecimal}
     * with the given scale (number of digits to the right of the decimal point).
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param scale the number of digits to the right of the decimal point
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getBigDecimal} on the wrapped
     *         result set or this method is called on a closed result set
     * @deprecated Deprecated in the JDBC API since JDK 1.2; use {@link #getBigDecimal(String)} instead.
     */
    @Deprecated(since = "1.2")
    @Override
    public BigDecimal getBigDecimal(String columnLabel, int scale) throws SQLException {
        return delegate.getBigDecimal(columnLabel, scale);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code byte} array.
     * The bytes represent the raw values returned by the driver. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getBytes} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public byte[] getBytes(String columnLabel) throws SQLException {
        return delegate.getBytes(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Date}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getDate} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public Date getDate(String columnLabel) throws SQLException {
        return delegate.getDate(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Time}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getTime} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public Time getTime(String columnLabel) throws SQLException {
        return delegate.getTime(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Timestamp}.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getTimestamp} on the wrapped
     *         result set or this method is called on a closed result set
     */
    @Override
    public Timestamp getTimestamp(String columnLabel) throws SQLException {
        return delegate.getTimestamp(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a stream of ASCII characters.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return a Java input stream that delivers the column value as a stream of one-byte ASCII characters; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getAsciiStream} on the wrapped
     *         result set or this method is called on a closed result set
     */
    @Override
    public InputStream getAsciiStream(String columnLabel) throws SQLException {
        return delegate.getAsciiStream(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a stream of two-byte Unicode characters.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return a Java input stream that delivers the column value as a stream of two-byte Unicode characters; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getUnicodeStream} on the wrapped
     *         result set or this method is called on a closed result set
     * @deprecated Deprecated in the JDBC API since JDK 1.2; use {@link #getCharacterStream(String)} instead.
     */
    @Deprecated(since = "1.2")
    @Override
    public InputStream getUnicodeStream(String columnLabel) throws SQLException {
        return delegate.getUnicodeStream(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a binary stream of uninterpreted bytes.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return a Java input stream that delivers the column value as a stream of uninterpreted bytes; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getBinaryStream} on the wrapped
     *         result set or this method is called on a closed result set
     */
    @Override
    public InputStream getBinaryStream(String columnLabel) throws SQLException {
        return delegate.getBinaryStream(columnLabel);
    }

    /**
     * Retrieves the first warning reported by calls on this ResultSet object.
     * Subsequent warnings on this ResultSet object will be chained to the {@link SQLWarning} object
     * that this method returns. Delegates to the underlying {@link ResultSet}.
     *
     * @return the first {@link SQLWarning} object reported or {@code null} if there are none
     * @throws SQLException if the driver fails while executing {@code getWarnings} on the wrapped result set or this method is called on a
     *         closed result set
     */
    @Override
    public SQLWarning getWarnings() throws SQLException {
        return delegate.getWarnings();
    }

    /**
     * Clears all warnings reported on this ResultSet object. After this method is called, the method
     * {@link #getWarnings} returns {@code null} until a new warning is reported for this ResultSet object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @throws SQLException if the driver fails while executing {@code clearWarnings} on the wrapped result set or this method is called on a
     *         closed result set
     */
    @Override
    public void clearWarnings() throws SQLException {
        delegate.clearWarnings();
    }

    /**
     * Retrieves the name of the SQL cursor used by this ResultSet object. Delegates to the underlying {@link ResultSet}.
     *
     * @return the SQL name for this ResultSet object's cursor
     * @throws SQLException if the driver fails while executing {@code getCursorName} on the wrapped result set or this method is called on a
     *         closed result set
     */
    @Override
    public String getCursorName() throws SQLException {
        return delegate.getCursorName();
    }

    /**
     * Retrieves the number, types and properties of this ResultSet object's columns.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @return the description of this ResultSet object's columns
     * @throws SQLException if the driver fails while executing {@code getMetaData} on the wrapped result set or this method is called on a
     *         closed result set
     */
    @Override
    public ResultSetMetaData getMetaData() throws SQLException {
        // WHY: Always delegate to delegate.getMetaData() to preserve driver side effects, closed-state errors, and
        // per-call semantics, while opportunistically priming metaData so later getObject(...) calls skip a redundant
        // metadata round-trip. Guard with !closeCalled (which covers plain, readToEndOnClose, and closeHandler
        // wrappers alike) so post-close calls never re-cache a closed ResultSetMetaData.
        final ResultSetMetaData result = delegate.getMetaData();
        if (result != null && metaData == null && !closeCalled) {
            metaData = result;
        }
        return result;
    }

    private ResultSetMetaData cachedMetaData() throws SQLException {
        return metaData == null ? getMetaData() : metaData;
    }

    /**
     * Retrieves the value of the designated column in the current row as an Object.
     *
     * <p>This method provides optimized retrieval with intelligent type handling:</p>
     * <ul>
     *   <li>Caches the appropriate getter strategy for each column on the first access that returns a non-null value</li>
     *   <li>Automatically converts Oracle-specific types ({@code oracle.sql.TIMESTAMP}, {@code oracle.sql.DATE}) to standard Java SQL types</li>
     *   <li>Handles Oracle {@code TIMESTAMPTZ}/{@code TIMESTAMPLTZ} columns via the driver's timezone-aware conversion</li>
     *   <li>Disambiguates between {@code DATE} and {@code TIMESTAMP} types using metadata when necessary</li>
     *   <li>Materializes {@link Blob} values to {@code byte[]} and {@link Clob} values to {@code String}</li>
     * </ul>
     *
     * <p>If the column index is non-positive or beyond the column count, the call is delegated to
     * the underlying {@link ResultSet}; if the value read is SQL NULL, the already-read {@code null}
     * is returned. In both cases no getter strategy is cached. If the driver returns {@code null} metadata, every call
     * is delegated to the underlying {@link ResultSet} as well and no getter strategy is cached: a {@link Blob} or
     * {@link Clob} is still materialized (and freed), and an Oracle {@code TIMESTAMP}, {@code TIMESTAMPTZ},
     * {@code TIMESTAMPLTZ} or {@code DATE} value is still converted to a {@link Timestamp} (an Oracle {@code DATE} carries a
     * time of day); any other value is returned as the driver returns it. A missing or generic column class such as {@code java.util.Date}
     * allows different types on later rows, so the proxy continues to read each value with {@code getObject}
     * and uses the same metadata snapshot to distinguish dates from timestamps.</p>
     *
     * <p>The getter strategy cached for a column is shared with {@link #getObject(String)}: a label of that column adopts
     * it, and once this method has read the column count (on its first call), a label read that caches a strategy for a
     * column this method has not cached one for fills it in here as well, so this method then reuses it.</p>
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if reading this result set's metadata fails; if converting an Oracle
     *         date/timestamp value or materializing a returned {@link Blob} or {@link Clob} fails, including when the LOB is longer than {@link
     *         Integer#MAX_VALUE}; if the driver fails while executing {@code getObject} on the wrapped result set or this method is called on a
     *         closed result set
     */
    @Override
    public Object getObject(int columnIndex) throws SQLException {
        if (columnGetters == null) {
            final ResultSetMetaData metadata = cachedMetaData();

            if (metadata == null) {
                // WHY: a driver returning null metadata (a JDBC violation the label form and the type checks below already
                // tolerate) failed every read here with a NullPointerException. Without a column count no getter strategy
                // can be cached, so every read goes to the driver. A Blob/Clob is still materialized (and freed), as the
                // label form and the cached strategy do: the same column must not be a byte[] by label and an unfreed
                // driver LOB by index. Oracle date/timestamp values are converted without caching a getter.
                return readWithoutMetadata(columnIndex);
            }

            final int columnCount = metadata.getColumnCount();
            if (columnCount < 0 || columnCount == Integer.MAX_VALUE) {
                // Defective or legacy drivers may report negative or overflow column counts; skip index-array caching
                // so neither new ColumnGetter<?>[columnCount + 1] nor N.newHashMap(columnGetters.length - 1) fails.
                return columnIndex <= 0 ? delegate.getObject(columnIndex) : readValue(columnIndex, null, metadata, null);
            }
            if (closeCalled) {
                // A close handler can leave the cursor usable. Preserve the driver's read and conversion
                // behavior without rebuilding caches that may never get another close() to clear them.
                return columnIndex <= 0 || columnIndex > columnCount ? delegate.getObject(columnIndex) : readValue(columnIndex, null, metadata, null);
            }
            columnGetters = new ColumnGetter<?>[columnCount + 1];
        }

        if (columnIndex <= 0 || columnIndex >= columnGetters.length) {
            return delegate.getObject(columnIndex);
        }

        return readValue(columnIndex, null, metaData, columnGetters[columnIndex]);
    }

    /**
     * Retrieves the value of the designated column in the current row as an Object.
     *
     * <p>This method provides optimized retrieval with intelligent type handling:</p>
     * <ul>
     *   <li>Caches the appropriate getter strategy for each column label on the first access that returns a non-null value</li>
     *   <li>Automatically converts Oracle-specific types ({@code oracle.sql.TIMESTAMP}, {@code oracle.sql.DATE}) to standard Java SQL types</li>
     *   <li>Handles Oracle {@code TIMESTAMPTZ}/{@code TIMESTAMPLTZ} columns via the driver's timezone-aware conversion</li>
     *   <li>Disambiguates between {@code DATE} and {@code TIMESTAMP} types using metadata when necessary</li>
     *   <li>Materializes {@link Blob} values to {@code byte[]} and {@link Clob} values to {@code String}</li>
     * </ul>
     *
     * <p>The first access of a label resolves it to a column index via the underlying
     * {@link ResultSet#findColumn(String)} and caches that index, even when the value read is SQL NULL;
     * a failed resolution is not cached, so the next call resolves the label again. The cache is keyed
     * by the exact label string, so labels that differ only in case are resolved and cached separately.
     * The getter strategy is shared with {@link #getObject(int)}: a label adopts the strategy that method already cached
     * for its column; otherwise, as in the index form, it is cached on the first non-null read for that label, and then
     * also for the column's index, provided {@link #getObject(int)} has already read the column count (on its first call,
     * when the driver returned metadata) and has not cached one for that column yet. If the driver returns null metadata
     * for a date or timestamp, the value is returned
     * without caching a getter, just as for an index read: an Oracle date or timestamp is converted to a {@link Timestamp},
     * any other value is returned as read. Missing or generic column class
     * names also leave the proxy free to handle different types on later rows.</p>
     *
     * <p>A {@code null} {@code columnLabel} is not rejected here: the label cache tolerates a
     * {@code null} key and the label is handed to {@link ResultSet#findColumn(String)}, so the
     * resulting failure is whatever the driver reports for a {@code null} label &mdash; normally a
     * {@link SQLException}, but a {@link NullPointerException} from a driver that dereferences the
     * label is also possible.</p>
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if reading this result set's metadata fails; if
     *         converting an Oracle date/timestamp value or materializing a returned {@link Blob} or {@link Clob} fails, including when the LOB
     *         is longer than {@link Integer#MAX_VALUE}; if the driver fails while executing {@code getObject} on the wrapped result set or this
     *         method is called on a closed result set
     */
    @Override
    public Object getObject(String columnLabel) throws SQLException {
        LabelGetter label = columnGettersByLabel == null ? null : columnGettersByLabel.get(columnLabel);

        if (label == null) {
            final int index = delegate.findColumn(columnLabel);
            // A driver callback can close the wrapper while resolving the label.
            if (closeCalled) {
                return readValue(index, null, null, null);
            }
            if (columnGettersByLabel == null) {
                columnGettersByLabel = columnGetters != null && columnGetters.length > 1 ? N.newHashMap(columnGetters.length - 1) : new HashMap<>();
            }
            label = new LabelGetter(index);
            columnGettersByLabel.put(columnLabel, label);
        }

        final int columnIndex = label.columnIndex;

        if (label.getter == null && columnGetters != null && columnIndex > 0 && columnIndex < columnGetters.length) {
            label.getter = columnGetters[columnIndex];
        }

        return readValue(columnIndex, label, metaData, label.getter);
    }

    private Object readValue(final int columnIndex, final LabelGetter label, final ResultSetMetaData knownMetadata, final ColumnGetter<?> cachedGetter)
            throws SQLException {
        // GET_OBJECT and GENERIC_* mean the column can change type. Calling getObject directly on the delegate
        // preserves our metadata cache and Oracle/LOB handling across subsequent rows.
        if (cachedGetter != null && cachedGetter != ColumnGetter.GET_OBJECT && cachedGetter != GENERIC_NON_TIMESTAMP && cachedGetter != GENERIC_TIMESTAMP) {
            return cachedGetter.get(delegate, columnIndex);
        }

        // Read directly from delegate so simple types are checked once and materialized LOBs skip Oracle/Date checks.
        Object value = delegate.getObject(columnIndex);

        if (value == null) {
            return null; // Wait for a non-null value before selecting a getter.
        }

        ColumnGetter<?> getter = ColumnGetter.GET_OBJECT;
        boolean updateCache = cachedGetter == null;

        if (!(value instanceof String || value instanceof Number || value instanceof Timestamp || value instanceof Boolean)) {
            // Materialize and release a LOB before any further metadata access. A failed metadata lookup
            // after getObject() used to leave the driver handle unfreed, even though LOBs need no metadata.
            if (value instanceof final Blob blob) {
                value = JdbcUtil.materializeBlob(blob);
            } else if (value instanceof final Clob clob) {
                value = JdbcUtil.materializeClob(clob);
            } else {
                final String className = value.getClass().getName();
                final boolean oracleTimestamp = "oracle.sql.TIMESTAMP".equals(className);
                final boolean zonedTimestamp = "oracle.sql.TIMESTAMPTZ".equals(className) || "oracle.sql.TIMESTAMPLTZ".equals(className);
                final boolean oracleDate = className.startsWith("oracle.sql.DATE");

                if (oracleTimestamp || zonedTimestamp || oracleDate || value instanceof Date) {
                    if (cachedGetter != null && (oracleTimestamp || zonedTimestamp)) {
                        // A generic column needs no further getter selection to convert an Oracle timestamp.
                        return oracleTimestampValue(value, columnIndex);
                    }
                    if (cachedGetter == GENERIC_NON_TIMESTAMP) {
                        return oracleDate ? delegate.getDate(columnIndex) : value;
                    }
                    if (cachedGetter == GENERIC_TIMESTAMP) {
                        return delegate.getTimestamp(columnIndex);
                    }

                    // The index lookup may already have metadata that a closed wrapper cannot retain.
                    final ResultSetMetaData metadata = knownMetadata != null ? knownMetadata : cachedMetaData();

                    if (metadata == null) {
                        // Match the index fallback. A date in one row cannot establish the type of all later rows.
                        return (oracleTimestamp || zonedTimestamp) ? oracleTimestampValue(value, columnIndex)
                                : (oracleDate ? delegate.getTimestamp(columnIndex) : value);
                    }

                    final String declaredType = JdbcUtil.declaredColumnClassName(metadata, columnIndex);
                    // Only specialize a known temporal column. Both java.sql.Date and Timestamp are java.util.Date,
                    // so caching getDate() for that superclass can discard the time and nanos of a later Timestamp.
                    final boolean timestampColumn = JdbcUtil.isTimestampColumnClassName(declaredType);

                    if (oracleTimestamp || zonedTimestamp) {
                        value = oracleTimestampValue(value, columnIndex);
                        getter = timestampColumn ? ColumnGetter.GET_TIMESTAMP : GENERIC_NON_TIMESTAMP;
                    } else if (timestampColumn) {
                        value = delegate.getTimestamp(columnIndex);
                        if (cachedGetter == null) {
                            getter = ColumnGetter.GET_TIMESTAMP;
                        } else {
                            // Keep earlier non-date rows working by recording a generic timestamp sentinel.
                            getter = GENERIC_TIMESTAMP;
                            updateCache = true;
                        }
                    } else {
                        if (oracleDate) {
                            value = delegate.getDate(columnIndex);
                        }

                        if (cachedGetter == null) {
                            getter = ("java.sql.Date".equals(declaredType) || "oracle.sql.DATE".equals(declaredType)) ? ColumnGetter.GET_DATE
                                    : GENERIC_NON_TIMESTAMP;
                        } else {
                            getter = GENERIC_NON_TIMESTAMP;
                            updateCache = true;
                        }
                    }
                }
            }
        }

        if (updateCache) {
            if (label != null) {
                label.getter = getter;
            }

            if (columnGetters != null && columnIndex > 0 && columnIndex < columnGetters.length) {
                columnGetters[columnIndex] = getter;
            }
        }

        return value;
    }

    // WHY: without metadata the raw oracle.sql.TIMESTAMP/TIMESTAMPTZ/TIMESTAMPLTZ was returned, while 4.10.0 converted
    // it to a Timestamp by label. Those conversions need no metadata, so they still apply; only the getter is not cached.
    // An Oracle DATE carries a time of day (Oracle reports such a column as java.sql.Timestamp), so it is read as one.
    private Object readWithoutMetadata(final int columnIndex) throws SQLException {
        final Object value = delegate.getObject(columnIndex);

        if (value == null || value instanceof String || value instanceof Number || value instanceof Timestamp || value instanceof Boolean) {
            return value;
        }
        if (value instanceof final Blob blob) {
            return JdbcUtil.materializeBlob(blob);
        }
        if (value instanceof final Clob clob) {
            return JdbcUtil.materializeClob(clob);
        }

        final String className = value.getClass().getName();

        if ("oracle.sql.TIMESTAMP".equals(className) || "oracle.sql.TIMESTAMPTZ".equals(className) || "oracle.sql.TIMESTAMPLTZ".equals(className)) {
            return oracleTimestampValue(value, columnIndex);
        } else if (className.startsWith("oracle.sql.DATE")) {
            return delegate.getTimestamp(columnIndex);
        }

        return value;
    }

    // WHY the shared JdbcUtil converter instead of casting to oracle.sql.Datum here: an oracle.sql.TIMESTAMP of another copy
    // of the Oracle driver (a web application's own ojdbc beside one visible to this library, or none visible here) cannot
    // be cast to this library's Datum; the converter reads such a value, and TIMESTAMPTZ/TIMESTAMPLTZ (which need the
    // connection's session time zone), through the driver's getTimestamp. It keeps both read paths converting alike.
    private Object oracleTimestampValue(final Object value, final int columnIndex) throws SQLException {
        return JdbcUtil.columnConvertersOf(value.getClass())._1.apply(delegate, columnIndex, value);
    }

    /**
     * Retrieves the value of the designated column in the current row and converts it to the requested
     * Java data type, if conversion is supported by the driver. Delegates to the underlying {@link ResultSet}.
     *
     * @param <T> the requested Java type
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param type the {@link Class} representing the Java data type to convert the designated column to
     * @return an instance of {@code type} holding the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if {@code type} is {@code null} or the driver cannot convert the column value to {@code type}; if the {@code
     *         columnIndex} is not valid; if the driver fails while executing {@code getObject} on the wrapped result set or this method is
     *         called on a closed result set
     */
    @Override
    public <T> T getObject(int columnIndex, Class<T> type) throws SQLException {
        return delegate.getObject(columnIndex, type);
    }

    /**
     * Retrieves the value of the designated column in the current row and converts it to the requested
     * Java data type, if conversion is supported by the driver. Delegates to the underlying {@link ResultSet}.
     *
     * @param <T> the requested Java type
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param type the {@link Class} representing the Java data type to convert the designated column to
     * @return an instance of {@code type} holding the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if {@code type} is {@code null} or the driver cannot convert the column value to {@code type}; if the {@code
     *         columnLabel} is not valid; if the driver fails while executing {@code getObject} on the wrapped result set or this method is
     *         called on a closed result set
     */
    @Override
    public <T> T getObject(String columnLabel, Class<T> type) throws SQLException {
        return delegate.getObject(columnLabel, type);
    }

    /**
     * Maps the given column label to its column index. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column index of the given column label
     * @throws SQLException if the ResultSet object does not contain a column labeled {@code columnLabel}, the driver fails while executing
     *         {@code findColumn} on the wrapped result set or this method is called on a closed result set
     */
    @Override
    public int findColumn(String columnLabel) throws SQLException {
        return delegate.findColumn(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Reader} of characters.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return a {@link Reader} that delivers the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getCharacterStream} on the
     *         wrapped result set or this method is called on a closed result set
     */
    @Override
    public Reader getCharacterStream(int columnIndex) throws SQLException {
        return delegate.getCharacterStream(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Reader} of characters.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return a {@link Reader} that delivers the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getCharacterStream} on the
     *         wrapped result set or this method is called on a closed result set
     */
    @Override
    public Reader getCharacterStream(String columnLabel) throws SQLException {
        return delegate.getCharacterStream(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link BigDecimal}
     * with full precision. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return the column value (full precision); if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getBigDecimal} on the wrapped
     *         result set or this method is called on a closed result set
     */
    @Override
    public BigDecimal getBigDecimal(int columnIndex) throws SQLException {
        return delegate.getBigDecimal(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link BigDecimal}
     * with full precision. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column value (full precision); if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getBigDecimal} on the wrapped
     *         result set or this method is called on a closed result set
     */
    @Override
    public BigDecimal getBigDecimal(String columnLabel) throws SQLException {
        return delegate.getBigDecimal(columnLabel);
    }

    /**
     * Retrieves whether the cursor is before the first row in this ResultSet object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @return {@code true} if the cursor is before the first row; {@code false} if the cursor is at any other position or the result set contains no rows
     * @throws SQLException if the driver fails while executing {@code isBeforeFirst} on the wrapped result set or this method is called on a
     *         closed result set
     */
    @Override
    public boolean isBeforeFirst() throws SQLException {
        return delegate.isBeforeFirst();
    }

    /**
     * Retrieves whether the cursor is after the last row in this ResultSet object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @return {@code true} if the cursor is after the last row; {@code false} if the cursor is at any other position or the result set contains no rows
     * @throws SQLException if the driver fails while executing {@code isAfterLast} on the wrapped result set or this method is called on a
     *         closed result set
     */
    @Override
    public boolean isAfterLast() throws SQLException {
        return delegate.isAfterLast();
    }

    /**
     * Retrieves whether the cursor is on the first row of this ResultSet object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @return {@code true} if the cursor is on the first row; {@code false} otherwise
     * @throws SQLException if the driver fails while executing {@code isFirst} on the wrapped result set or this method is called on a closed
     *         result set
     */
    @Override
    public boolean isFirst() throws SQLException {
        return delegate.isFirst();
    }

    /**
     * Retrieves whether the cursor is on the last row of this ResultSet object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @return {@code true} if the cursor is on the last row; {@code false} otherwise
     * @throws SQLException if the driver fails while executing {@code isLast} on the wrapped result set or this method is called on a closed
     *         result set
     */
    @Override
    public boolean isLast() throws SQLException {
        return delegate.isLast();
    }

    /**
     * Moves the cursor to the front of this ResultSet object, just before the first row.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @throws SQLException if the driver fails while executing {@code beforeFirst} on the wrapped result set; this method is called on a closed
     *         result set or the result set type is {@code TYPE_FORWARD_ONLY}
     */
    @Override
    public void beforeFirst() throws SQLException {
        delegate.beforeFirst();
    }

    /**
     * Moves the cursor to the end of this ResultSet object, just after the last row.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @throws SQLException if the driver fails while executing {@code afterLast} on the wrapped result set; this method is called on a closed
     *         result set or the result set type is {@code TYPE_FORWARD_ONLY}
     */
    @Override
    public void afterLast() throws SQLException {
        delegate.afterLast();
    }

    /**
     * Moves the cursor to the first row in this ResultSet object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @return {@code true} if the cursor is on a valid row; {@code false} if there are no rows in the result set
     * @throws SQLException if the driver fails while executing {@code first} on the wrapped result set; this method is called on a closed result
     *         set or the result set type is {@code TYPE_FORWARD_ONLY}
     */
    @Override
    public boolean first() throws SQLException {
        return delegate.first();
    }

    /**
     * Moves the cursor to the last row in this ResultSet object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @return {@code true} if the cursor is on a valid row; {@code false} if there are no rows in the result set
     * @throws SQLException if the driver fails while executing {@code last} on the wrapped result set; this method is called on a closed result
     *         set or the result set type is {@code TYPE_FORWARD_ONLY}
     */
    @Override
    public boolean last() throws SQLException {
        return delegate.last();
    }

    /**
     * Retrieves the current row number. The first row is number 1, the second number 2, and so on.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @return the current row number; {@code 0} if there is no current row
     * @throws SQLException if the driver fails while executing {@code getRow} on the wrapped result set or this method is called on a closed
     *         result set
     */
    @Override
    public int getRow() throws SQLException {
        return delegate.getRow();
    }

    /**
     * Moves the cursor to the given row number in this ResultSet object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param row the number of the row to which the cursor should move. A positive number indicates the row number counting from the beginning of the result set; a negative number indicates the row number counting from the end of the result set; zero indicates a position before the first row
     * @return {@code true} if the cursor is moved to a position in this ResultSet object; {@code false} if the cursor is before the first row or after the last row
     * @throws SQLException if the driver fails while executing {@code absolute} on the wrapped result set; this method is called on a closed
     *         result set or the result set type is {@code TYPE_FORWARD_ONLY}
     */
    @Override
    public boolean absolute(int row) throws SQLException {
        return delegate.absolute(row);
    }

    /**
     * Moves the cursor a relative number of rows, either positive or negative, from the current row.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param rows an {@code int} specifying the number of rows to move from the current row; a positive number moves the cursor forward; a negative number moves the cursor backward
     * @return {@code true} if the cursor is on a row; {@code false} otherwise
     * @throws SQLException if the driver fails while executing {@code relative} on the wrapped result set; this method is called on a closed
     *         result set; there is no current row or the result set type is {@code TYPE_FORWARD_ONLY}
     */
    @Override
    public boolean relative(int rows) throws SQLException {
        return delegate.relative(rows);
    }

    /**
     * Moves the cursor to the previous row in this ResultSet object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @return {@code true} if the cursor is now positioned on a valid row; {@code false} if the cursor is positioned before the first row
     * @throws SQLException if the driver fails while executing {@code previous} on the wrapped result set; this method is called on a closed
     *         result set or the result set type is {@code TYPE_FORWARD_ONLY}
     */
    @Override
    public boolean previous() throws SQLException {
        return delegate.previous();
    }

    /**
     * Gives a hint as to the direction in which the rows in this ResultSet object will be processed.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param direction an {@code int} specifying the suggested fetch direction; one of {@code ResultSet.FETCH_FORWARD}, {@code ResultSet.FETCH_REVERSE}, or {@code ResultSet.FETCH_UNKNOWN}
     * @throws SQLException if the driver fails while executing {@code setFetchDirection} on the wrapped result set; this method is called on a
     *         closed result set or the result set type is {@code TYPE_FORWARD_ONLY} and the fetch {@code direction} is not {@code FETCH_FORWARD}
     */
    @Override
    public void setFetchDirection(int direction) throws SQLException {
        delegate.setFetchDirection(direction);
    }

    /**
     * Retrieves the fetch direction for this ResultSet object. Delegates to the underlying {@link ResultSet}.
     *
     * @return the current fetch direction for this ResultSet object
     * @throws SQLException if the driver fails while executing {@code getFetchDirection} on the wrapped result set or this method is called on a
     *         closed result set
     */
    @Override
    public int getFetchDirection() throws SQLException {
        return delegate.getFetchDirection();
    }

    /**
     * Gives the JDBC driver a hint as to the number of rows that should be fetched from the database
     * when more rows are needed for this ResultSet object. Delegates to the underlying {@link ResultSet}.
     *
     * @param rows the number of rows to fetch
     * @throws SQLException if the driver fails while executing {@code setFetchSize} on the wrapped result set; this method is called on a closed
     *         result set or the condition {@code rows >= 0} is not satisfied
     */
    @Override
    public void setFetchSize(int rows) throws SQLException {
        delegate.setFetchSize(rows);
    }

    /**
     * Retrieves the fetch size for this ResultSet object. Delegates to the underlying {@link ResultSet}.
     *
     * @return the current fetch size for this ResultSet object
     * @throws SQLException if the driver fails while executing {@code getFetchSize} on the wrapped result set or this method is called on a
     *         closed result set
     */
    @Override
    public int getFetchSize() throws SQLException {
        return delegate.getFetchSize();
    }

    /**
     * Retrieves the type of this ResultSet object. Delegates to the underlying {@link ResultSet}.
     *
     * @return {@code ResultSet.TYPE_FORWARD_ONLY}, {@code ResultSet.TYPE_SCROLL_INSENSITIVE}, or {@code ResultSet.TYPE_SCROLL_SENSITIVE}
     * @throws SQLException if the driver fails while executing {@code getType} on the wrapped result set or this method is called on a closed
     *         result set
     */
    @Override
    public int getType() throws SQLException {
        return delegate.getType();
    }

    /**
     * Retrieves the concurrency mode of this ResultSet object. Delegates to the underlying {@link ResultSet}.
     *
     * @return the concurrency type, either {@code ResultSet.CONCUR_READ_ONLY} or {@code ResultSet.CONCUR_UPDATABLE}
     * @throws SQLException if the driver fails while executing {@code getConcurrency} on the wrapped result set or this method is called on a
     *         closed result set
     */
    @Override
    public int getConcurrency() throws SQLException {
        return delegate.getConcurrency();
    }

    /**
     * Retrieves whether the current row has been updated. Delegates to the underlying {@link ResultSet}.
     *
     * @return {@code true} if the current row is detected to have been visibly updated by the owner or another transaction
     * @throws SQLException if the driver fails while executing {@code rowUpdated} on the wrapped result set or this method is called on a closed
     *         result set
     */
    @Override
    public boolean rowUpdated() throws SQLException {
        return delegate.rowUpdated();
    }

    /**
     * Retrieves whether the current row has had an insertion. Delegates to the underlying {@link ResultSet}.
     *
     * @return {@code true} if the current row is detected to have been inserted
     * @throws SQLException if the driver fails while executing {@code rowInserted} on the wrapped result set or this method is called on a
     *         closed result set
     */
    @Override
    public boolean rowInserted() throws SQLException {
        return delegate.rowInserted();
    }

    /**
     * Retrieves whether a row has been deleted. Delegates to the underlying {@link ResultSet}.
     *
     * @return {@code true} if the current row is detected to have been deleted by the owner or another transaction
     * @throws SQLException if the driver fails while executing {@code rowDeleted} on the wrapped result set or this method is called on a closed
     *         result set
     */
    @Override
    public boolean rowDeleted() throws SQLException {
        return delegate.rowDeleted();
    }

    /**
     * Updates the designated column with a {@code null} value. The updater methods modify the current
     * row or the insert row only; the database is not changed until {@link #updateRow} or {@link #insertRow}
     * is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateNull} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateNull(int columnIndex) throws SQLException {
        delegate.updateNull(columnIndex);
    }

    /**
     * Updates the designated column with a {@code boolean} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateBoolean} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBoolean(int columnIndex, boolean x) throws SQLException {
        delegate.updateBoolean(columnIndex, x);
    }

    /**
     * Updates the designated column with a {@code byte} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateByte} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateByte(int columnIndex, byte x) throws SQLException {
        delegate.updateByte(columnIndex, x);
    }

    /**
     * Updates the designated column with a {@code short} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateShort} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateShort(int columnIndex, short x) throws SQLException {
        delegate.updateShort(columnIndex, x);
    }

    /**
     * Updates the designated column with an {@code int} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateInt} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateInt(int columnIndex, int x) throws SQLException {
        delegate.updateInt(columnIndex, x);
    }

    /**
     * Updates the designated column with a {@code long} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateLong} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateLong(int columnIndex, long x) throws SQLException {
        delegate.updateLong(columnIndex, x);
    }

    /**
     * Updates the designated column with a {@code float} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateFloat} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateFloat(int columnIndex, float x) throws SQLException {
        delegate.updateFloat(columnIndex, x);
    }

    /**
     * Updates the designated column with a {@code double} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateDouble} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateDouble(int columnIndex, double x) throws SQLException {
        delegate.updateDouble(columnIndex, x);
    }

    /**
     * Updates the designated column with a {@link BigDecimal} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateBigDecimal} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBigDecimal(int columnIndex, BigDecimal x) throws SQLException {
        delegate.updateBigDecimal(columnIndex, x);
    }

    /**
     * Updates the designated column with a {@code String} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateString} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateString(int columnIndex, String x) throws SQLException {
        delegate.updateString(columnIndex, x);
    }

    /**
     * Updates the designated column with a {@code byte} array value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateBytes} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBytes(int columnIndex, byte[] x) throws SQLException {
        delegate.updateBytes(columnIndex, x);
    }

    /**
     * Updates the designated column with a {@link Date} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateDate} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateDate(int columnIndex, Date x) throws SQLException {
        delegate.updateDate(columnIndex, x);
    }

    /**
     * Updates the designated column with a {@link Time} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateTime} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateTime(int columnIndex, Time x) throws SQLException {
        delegate.updateTime(columnIndex, x);
    }

    /**
     * Updates the designated column with a {@link Timestamp} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateTimestamp} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateTimestamp(int columnIndex, Timestamp x) throws SQLException {
        delegate.updateTimestamp(columnIndex, x);
    }

    /**
     * Updates the designated column with an ASCII stream value, which will have the specified number of bytes.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @param length the length of the stream
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateAsciiStream} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateAsciiStream(int columnIndex, InputStream x, int length) throws SQLException {
        delegate.updateAsciiStream(columnIndex, x, length);
    }

    /**
     * Updates the designated column with a binary stream value, which will have the specified number of bytes.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @param length the length of the stream
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateBinaryStream} on the
     *         wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBinaryStream(int columnIndex, InputStream x, int length) throws SQLException {
        delegate.updateBinaryStream(columnIndex, x, length);
    }

    /**
     * Updates the designated column with a character stream value, which will have the specified number of characters.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @param length the length of the stream
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateCharacterStream} on the
     *         wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateCharacterStream(int columnIndex, Reader x, int length) throws SQLException {
        delegate.updateCharacterStream(columnIndex, x, length);
    }

    /**
     * Updates the designated column with an {@code Object} value, optionally specifying a scale or length.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @param scaleOrLength for an object of {@code java.math.BigDecimal}, this is the number of digits after the decimal point; for Java Object types {@code InputStream} and {@code Reader}, this is the length of the data in the stream or reader; for all other types, this value will be ignored
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateObject} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateObject(int columnIndex, Object x, int scaleOrLength) throws SQLException {
        delegate.updateObject(columnIndex, x, scaleOrLength);
    }

    /**
     * Updates the designated column with an {@code Object} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateObject} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateObject(int columnIndex, Object x) throws SQLException {
        delegate.updateObject(columnIndex, x);
    }

    /**
     * Updates the designated column with an {@code Object} value using the given target SQL type.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @param targetSqlType the SQL type to be sent to the database
     * @param scaleOrLength for an object of {@code java.math.BigDecimal}, this is the number of digits after the decimal point; for Java Object types {@code InputStream} and {@code Reader}, this is the length of the data in the stream or reader; for all other types, this value will be ignored
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateObject} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateObject(int columnIndex, Object x, SQLType targetSqlType, int scaleOrLength) throws SQLException {
        delegate.updateObject(columnIndex, x, targetSqlType, scaleOrLength);
    }

    /**
     * Updates the designated column with an {@code Object} value using the given target SQL type.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @param targetSqlType the SQL type to be sent to the database
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateObject} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateObject(int columnIndex, Object x, SQLType targetSqlType) throws SQLException {
        delegate.updateObject(columnIndex, x, targetSqlType);
    }

    /**
     * Updates the designated column with a {@code null} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateNull} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateNull(String columnLabel) throws SQLException {
        delegate.updateNull(columnLabel);
    }

    /**
     * Updates the designated column with a {@code boolean} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateBoolean} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBoolean(String columnLabel, boolean x) throws SQLException {
        delegate.updateBoolean(columnLabel, x);
    }

    /**
     * Updates the designated column with a {@code byte} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateByte} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateByte(String columnLabel, byte x) throws SQLException {
        delegate.updateByte(columnLabel, x);
    }

    /**
     * Updates the designated column with a {@code short} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateShort} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateShort(String columnLabel, short x) throws SQLException {
        delegate.updateShort(columnLabel, x);
    }

    /**
     * Updates the designated column with an {@code int} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateInt} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateInt(String columnLabel, int x) throws SQLException {
        delegate.updateInt(columnLabel, x);
    }

    /**
     * Updates the designated column with a {@code long} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateLong} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateLong(String columnLabel, long x) throws SQLException {
        delegate.updateLong(columnLabel, x);
    }

    /**
     * Updates the designated column with a {@code float} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateFloat} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateFloat(String columnLabel, float x) throws SQLException {
        delegate.updateFloat(columnLabel, x);
    }

    /**
     * Updates the designated column with a {@code double} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateDouble} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateDouble(String columnLabel, double x) throws SQLException {
        delegate.updateDouble(columnLabel, x);
    }

    /**
     * Updates the designated column with a {@link BigDecimal} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateBigDecimal} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBigDecimal(String columnLabel, BigDecimal x) throws SQLException {
        delegate.updateBigDecimal(columnLabel, x);
    }

    /**
     * Updates the designated column with a {@code String} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateString} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateString(String columnLabel, String x) throws SQLException {
        delegate.updateString(columnLabel, x);
    }

    /**
     * Updates the designated column with a {@code byte} array value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateBytes} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBytes(String columnLabel, byte[] x) throws SQLException {
        delegate.updateBytes(columnLabel, x);
    }

    /**
     * Updates the designated column with a {@link Date} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateDate} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateDate(String columnLabel, Date x) throws SQLException {
        delegate.updateDate(columnLabel, x);
    }

    /**
     * Updates the designated column with a {@link Time} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateTime} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateTime(String columnLabel, Time x) throws SQLException {
        delegate.updateTime(columnLabel, x);
    }

    /**
     * Updates the designated column with a {@link Timestamp} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateTimestamp} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateTimestamp(String columnLabel, Timestamp x) throws SQLException {
        delegate.updateTimestamp(columnLabel, x);
    }

    /**
     * Updates the designated column with an ASCII stream value, which will have the specified number of bytes.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @param length the length of the stream
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateAsciiStream} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateAsciiStream(String columnLabel, InputStream x, int length) throws SQLException {
        delegate.updateAsciiStream(columnLabel, x, length);
    }

    /**
     * Updates the designated column with a binary stream value, which will have the specified number of bytes.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @param length the length of the stream
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateBinaryStream} on the
     *         wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBinaryStream(String columnLabel, InputStream x, int length) throws SQLException {
        delegate.updateBinaryStream(columnLabel, x, length);
    }

    /**
     * Updates the designated column with a character stream value, which will have the specified number of characters.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param reader the {@link Reader} object containing the new column value
     * @param length the length of the stream
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateCharacterStream} on the
     *         wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateCharacterStream(String columnLabel, Reader reader, int length) throws SQLException {
        delegate.updateCharacterStream(columnLabel, reader, length);
    }

    /**
     * Updates the designated column with an {@code Object} value, optionally specifying a scale or length.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @param scaleOrLength for an object of {@code java.math.BigDecimal}, this is the number of digits after the decimal point; for Java Object types {@code InputStream} and {@code Reader}, this is the length of the data in the stream or reader; for all other types, this value will be ignored
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateObject} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateObject(String columnLabel, Object x, int scaleOrLength) throws SQLException {
        delegate.updateObject(columnLabel, x, scaleOrLength);
    }

    /**
     * Updates the designated column with an {@code Object} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateObject} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateObject(String columnLabel, Object x) throws SQLException {
        delegate.updateObject(columnLabel, x);
    }

    /**
     * Updates the designated column with an {@code Object} value using the given target SQL type.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @param targetSqlType the SQL type to be sent to the database
     * @param scaleOrLength for an object of {@code java.math.BigDecimal}, this is the number of digits after the decimal point; for Java Object types {@code InputStream} and {@code Reader}, this is the length of the data in the stream or reader; for all other types, this value will be ignored
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateObject} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateObject(String columnLabel, Object x, SQLType targetSqlType, int scaleOrLength) throws SQLException {
        delegate.updateObject(columnLabel, x, targetSqlType, scaleOrLength);
    }

    /**
     * Updates the designated column with an {@code Object} value using the given target SQL type.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @param targetSqlType the SQL type to be sent to the database
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateObject} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateObject(String columnLabel, Object x, SQLType targetSqlType) throws SQLException {
        delegate.updateObject(columnLabel, x, targetSqlType);
    }

    /**
     * Inserts the contents of the insert row into this ResultSet object and into the database.
     * The cursor must be on the insert row when this method is called. Delegates to the underlying {@link ResultSet}.
     *
     * @throws SQLException if the driver fails while executing {@code insertRow} on the wrapped result set; this method is called when the
     *         cursor is not on the insert row; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed
     *         result set
     */
    @Override
    public void insertRow() throws SQLException {
        delegate.insertRow();
    }

    /**
     * Updates the underlying database with the new contents of the current row of this ResultSet object.
     * This method cannot be called when the cursor is on the insert row. Delegates to the underlying {@link ResultSet}.
     *
     * @throws SQLException if the driver fails while executing {@code updateRow} on the wrapped result set; the result set concurrency is {@code
     *         CONCUR_READ_ONLY}; this method is called when the cursor is on the insert row or this method is called on a closed result set
     */
    @Override
    public void updateRow() throws SQLException {
        delegate.updateRow();
    }

    /**
     * Deletes the current row from this ResultSet object and from the underlying database.
     * This method cannot be called when the cursor is on the insert row. Delegates to the underlying {@link ResultSet}.
     *
     * @throws SQLException if the driver fails while executing {@code deleteRow} on the wrapped result set; the result set concurrency is {@code
     *         CONCUR_READ_ONLY}; this method is called when the cursor is on the insert row or this method is called on a closed result set
     */
    @Override
    public void deleteRow() throws SQLException {
        delegate.deleteRow();
    }

    /**
     * Refreshes the current row with its most recent value in the database. This method cannot be called
     * when the cursor is on the insert row. Delegates to the underlying {@link ResultSet}.
     *
     * @throws SQLException if the driver fails while executing {@code refreshRow} on the wrapped result set; this method is called on a closed
     *         result set; the result set type is {@code TYPE_FORWARD_ONLY} or this method is called when the cursor is on the insert row
     */
    @Override
    public void refreshRow() throws SQLException {
        delegate.refreshRow();
    }

    /**
     * Cancels the updates made to the current row in this ResultSet object. This method may be called
     * after calling an updater method but before calling {@link #updateRow}. Delegates to the underlying {@link ResultSet}.
     *
     * @throws SQLException if the driver fails while executing {@code cancelRowUpdates} on the wrapped result set; this method is called on a
     *         closed result set; the result set concurrency is {@code CONCUR_READ_ONLY} or if this method is called when the cursor is on the
     *         insert row
     */
    @Override
    public void cancelRowUpdates() throws SQLException {
        delegate.cancelRowUpdates();
    }

    /**
     * Moves the cursor to the insert row. The current cursor position is remembered while the cursor is
     * positioned on the insert row. Delegates to the underlying {@link ResultSet}.
     *
     * @throws SQLException if the driver fails while executing {@code moveToInsertRow} on the wrapped result set; this method is called on a
     *         closed result set or the result set concurrency is {@code CONCUR_READ_ONLY}
     */
    @Override
    public void moveToInsertRow() throws SQLException {
        delegate.moveToInsertRow();
    }

    /**
     * Moves the cursor to the remembered cursor position, usually the current row. This method has no
     * effect if the cursor is not on the insert row. Delegates to the underlying {@link ResultSet}.
     *
     * @throws SQLException if the driver fails while executing {@code moveToCurrentRow} on the wrapped result set; this method is called on a
     *         closed result set or the result set concurrency is {@code CONCUR_READ_ONLY}
     */
    @Override
    public void moveToCurrentRow() throws SQLException {
        delegate.moveToCurrentRow();
    }

    /**
     * Retrieves the {@link Statement} object that produced this ResultSet object. Delegates to the underlying {@link ResultSet}.
     *
     * @return the {@code Statement} object that produced this ResultSet object or {@code null} if the result set was produced some other way
     * @throws SQLException if the driver fails while executing {@code getStatement} on the wrapped result set or this method is called on a
     *         closed result set
     */
    @Override
    public Statement getStatement() throws SQLException {
        return delegate.getStatement();
    }

    /**
     * Retrieves the value of the designated column in the current row as an {@code Object}, using the given
     * type map for custom mapping of the SQL structured or distinct type. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param map a {@code java.util.Map} object that contains the mapping from SQL type names to classes in the Java programming language
     * @return an {@code Object} in the Java programming language representing the SQL value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getObject} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public Object getObject(int columnIndex, Map<String, Class<?>> map) throws SQLException {
        return delegate.getObject(columnIndex, map);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Ref} object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return a {@link Ref} object representing an SQL REF value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getRef} on the wrapped result set
     *         or this method is called on a closed result set
     */
    @Override
    public Ref getRef(int columnIndex) throws SQLException {
        return delegate.getRef(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Blob} object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return a {@link Blob} object representing the SQL BLOB value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getBlob} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public Blob getBlob(int columnIndex) throws SQLException {
        return delegate.getBlob(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Clob} object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return a {@link Clob} object representing the SQL CLOB value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getClob} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public Clob getClob(int columnIndex) throws SQLException {
        return delegate.getClob(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as an {@link Array} object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return an {@link Array} object representing the SQL ARRAY value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getArray} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public Array getArray(int columnIndex) throws SQLException {
        return delegate.getArray(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as an {@code Object}, using the given
     * type map for custom mapping of the SQL structured or distinct type. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param map a {@code java.util.Map} object that contains the mapping from SQL type names to classes in the Java programming language
     * @return an {@code Object} in the Java programming language representing the SQL value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getObject} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public Object getObject(String columnLabel, Map<String, Class<?>> map) throws SQLException {
        return delegate.getObject(columnLabel, map);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Ref} object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return a {@link Ref} object representing an SQL REF value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getRef} on the wrapped result set
     *         or this method is called on a closed result set
     */
    @Override
    public Ref getRef(String columnLabel) throws SQLException {
        return delegate.getRef(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Blob} object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return a {@link Blob} object representing the SQL BLOB value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getBlob} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public Blob getBlob(String columnLabel) throws SQLException {
        return delegate.getBlob(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Clob} object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return a {@link Clob} object representing the SQL CLOB value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getClob} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public Clob getClob(String columnLabel) throws SQLException {
        return delegate.getClob(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as an {@link Array} object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return an {@link Array} object representing the SQL ARRAY value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getArray} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public Array getArray(String columnLabel) throws SQLException {
        return delegate.getArray(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Date} object, using the
     * given {@link Calendar} object to construct an appropriate millisecond value for the date.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param cal the {@code java.util.Calendar} object to use in constructing the date
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getDate} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public Date getDate(int columnIndex, Calendar cal) throws SQLException {
        return delegate.getDate(columnIndex, cal);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Date} object, using the
     * given {@link Calendar} object to construct an appropriate millisecond value for the date.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param cal the {@code java.util.Calendar} object to use in constructing the date
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getDate} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public Date getDate(String columnLabel, Calendar cal) throws SQLException {
        return delegate.getDate(columnLabel, cal);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Time} object, using the
     * given {@link Calendar} object to construct an appropriate millisecond value for the time.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param cal the {@code java.util.Calendar} object to use in constructing the time
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getTime} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public Time getTime(int columnIndex, Calendar cal) throws SQLException {
        return delegate.getTime(columnIndex, cal);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Time} object, using the
     * given {@link Calendar} object to construct an appropriate millisecond value for the time.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param cal the {@code java.util.Calendar} object to use in constructing the time
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getTime} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public Time getTime(String columnLabel, Calendar cal) throws SQLException {
        return delegate.getTime(columnLabel, cal);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Timestamp} object, using the
     * given {@link Calendar} object to construct an appropriate millisecond value for the timestamp.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param cal the {@code java.util.Calendar} object to use in constructing the timestamp
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getTimestamp} on the wrapped
     *         result set or this method is called on a closed result set
     */
    @Override
    public Timestamp getTimestamp(int columnIndex, Calendar cal) throws SQLException {
        return delegate.getTimestamp(columnIndex, cal);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Timestamp} object, using the
     * given {@link Calendar} object to construct an appropriate millisecond value for the timestamp.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param cal the {@code java.util.Calendar} object to use in constructing the timestamp
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getTimestamp} on the wrapped
     *         result set or this method is called on a closed result set
     */
    @Override
    public Timestamp getTimestamp(String columnLabel, Calendar cal) throws SQLException {
        return delegate.getTimestamp(columnLabel, cal);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link URL} object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return the column value as a {@link URL} object; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getURL} on the wrapped result
     *         set; this method is called on a closed result set or if a URL is malformed
     */
    @Override
    public URL getURL(int columnIndex) throws SQLException {
        return delegate.getURL(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link URL} object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column value as a {@link URL} object; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getURL} on the wrapped result
     *         set; this method is called on a closed result set or if a URL is malformed
     */
    @Override
    public URL getURL(String columnLabel) throws SQLException {
        return delegate.getURL(columnLabel);
    }

    /**
     * Updates the designated column with a {@link Ref} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateRef} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateRef(int columnIndex, Ref x) throws SQLException {
        delegate.updateRef(columnIndex, x);
    }

    /**
     * Updates the designated column with a {@link Ref} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateRef} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateRef(String columnLabel, Ref x) throws SQLException {
        delegate.updateRef(columnLabel, x);
    }

    /**
     * Updates the designated column with a {@link Blob} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateBlob} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBlob(int columnIndex, Blob x) throws SQLException {
        delegate.updateBlob(columnIndex, x);
    }

    /**
     * Updates the designated column with a {@link Blob} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateBlob} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBlob(String columnLabel, Blob x) throws SQLException {
        delegate.updateBlob(columnLabel, x);
    }

    /**
     * Updates the designated column with a {@link Clob} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateClob} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateClob(int columnIndex, Clob x) throws SQLException {
        delegate.updateClob(columnIndex, x);
    }

    /**
     * Updates the designated column with a {@link Clob} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateClob} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateClob(String columnLabel, Clob x) throws SQLException {
        delegate.updateClob(columnLabel, x);
    }

    /**
     * Updates the designated column with an {@link Array} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateArray} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateArray(int columnIndex, Array x) throws SQLException {
        delegate.updateArray(columnIndex, x);
    }

    /**
     * Updates the designated column with an {@link Array} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateArray} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateArray(String columnLabel, Array x) throws SQLException {
        delegate.updateArray(columnLabel, x);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link RowId} object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return the column value as a {@link RowId} object; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getRowId} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public RowId getRowId(int columnIndex) throws SQLException {
        return delegate.getRowId(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link RowId} object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column value as a {@link RowId} object; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getRowId} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public RowId getRowId(String columnLabel) throws SQLException {
        return delegate.getRowId(columnLabel);
    }

    /**
     * Updates the designated column with a {@link RowId} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateRowId} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateRowId(int columnIndex, RowId x) throws SQLException {
        delegate.updateRowId(columnIndex, x);
    }

    /**
     * Updates the designated column with a {@link RowId} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateRowId} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateRowId(String columnLabel, RowId x) throws SQLException {
        delegate.updateRowId(columnLabel, x);
    }

    /**
     * Retrieves the holdability of this ResultSet object. Delegates to the underlying {@link ResultSet}.
     *
     * @return either {@code ResultSet.HOLD_CURSORS_OVER_COMMIT} or {@code ResultSet.CLOSE_CURSORS_AT_COMMIT}
     * @throws SQLException if the driver fails while executing {@code getHoldability} on the wrapped result set or this method is called on a
     *         closed result set
     */
    @Override
    public int getHoldability() throws SQLException {
        return delegate.getHoldability();
    }

    /**
     * Retrieves whether this ResultSet object has been closed. Delegates to the underlying {@link ResultSet}, except
     * that a MySQL streaming multiple-result wrapper (see {@link #wrap(ResultSet, boolean)}) is closed once its
     * {@link #close()} has been called, although its statement releases the delegate later, and so is a wrapper with a
     * close handler (see {@link #wrap(ResultSet, boolean, Throwables.Runnable)}), even if the handler leaves the delegate open.
     *
     * @return {@code true} if this ResultSet object is closed; {@code false} if it is still open
     * @throws SQLException if the driver fails while executing {@code isClosed} on the wrapped result set
     */
    @Override
    public boolean isClosed() throws SQLException {
        return closed || delegate.isClosed();
    }

    /**
     * Updates the designated column with a {@code String} value, intended for an NCHAR, NVARCHAR or LONGNVARCHAR
     * column. The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param nString the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver does not support national character sets; if the driver fails
     *         while executing {@code updateNString} on the wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this
     *         method is called on a closed result set
     */
    @Override
    public void updateNString(int columnIndex, String nString) throws SQLException {
        delegate.updateNString(columnIndex, nString);
    }

    /**
     * Updates the designated column with a {@code String} value, intended for an NCHAR, NVARCHAR or LONGNVARCHAR
     * column. The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param nString the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver does not support national character sets; if the driver fails
     *         while executing {@code updateNString} on the wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this
     *         method is called on a closed result set
     */
    @Override
    public void updateNString(String columnLabel, String nString) throws SQLException {
        delegate.updateNString(columnLabel, nString);
    }

    /**
     * Updates the designated column with an {@link NClob} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param nClob the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver does not support national character sets; if the driver fails
     *         while executing {@code updateNClob} on the wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this
     *         method is called on a closed result set
     */
    @Override
    public void updateNClob(int columnIndex, NClob nClob) throws SQLException {
        delegate.updateNClob(columnIndex, nClob);
    }

    /**
     * Updates the designated column with an {@link NClob} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param nClob the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver does not support national character sets; if the driver fails
     *         while executing {@code updateNClob} on the wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this
     *         method is called on a closed result set
     */
    @Override
    public void updateNClob(String columnLabel, NClob nClob) throws SQLException {
        delegate.updateNClob(columnLabel, nClob);
    }

    /**
     * Retrieves the value of the designated column in the current row as an {@link NClob} object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return an {@link NClob} object representing the SQL NCLOB value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver does not support national character sets; if the driver fails
     *         while executing {@code getNClob} on the wrapped result set or this method is called on a closed result set
     */
    @Override
    public NClob getNClob(int columnIndex) throws SQLException {
        return delegate.getNClob(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as an {@link NClob} object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return an {@link NClob} object representing the SQL NCLOB value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver does not support national character sets; if the driver fails
     *         while executing {@code getNClob} on the wrapped result set or this method is called on a closed result set
     */
    @Override
    public NClob getNClob(String columnLabel) throws SQLException {
        return delegate.getNClob(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link SQLXML} object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return a {@link SQLXML} object that maps an SQL XML value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getSQLXML} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public SQLXML getSQLXML(int columnIndex) throws SQLException {
        return delegate.getSQLXML(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link SQLXML} object.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return a {@link SQLXML} object that maps an SQL XML value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getSQLXML} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public SQLXML getSQLXML(String columnLabel) throws SQLException {
        return delegate.getSQLXML(columnLabel);
    }

    /**
     * Updates the designated column with a {@link SQLXML} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param xmlObject the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateSQLXML} on the wrapped
     *         result set; this method is called on a closed result set; a writer or output stream obtained from the {@link SQLXML} object has
     *         not been closed; an error occurs processing the XML value; or the result set concurrency is {@code CONCUR_READ_ONLY}
     */
    @Override
    public void updateSQLXML(int columnIndex, SQLXML xmlObject) throws SQLException {
        delegate.updateSQLXML(columnIndex, xmlObject);
    }

    /**
     * Updates the designated column with a {@link SQLXML} value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param xmlObject the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateSQLXML} on the wrapped
     *         result set; this method is called on a closed result set; a writer or output stream obtained from the {@link SQLXML} object has
     *         not been closed; an error occurs processing the XML value; or the result set concurrency is {@code CONCUR_READ_ONLY}
     */
    @Override
    public void updateSQLXML(String columnLabel, SQLXML xmlObject) throws SQLException {
        delegate.updateSQLXML(columnLabel, xmlObject);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code String}, intended for
     * NCHAR, NVARCHAR and LONGNVARCHAR columns. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getNString} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public String getNString(int columnIndex) throws SQLException {
        return delegate.getNString(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@code String}, intended for
     * NCHAR, NVARCHAR and LONGNVARCHAR columns. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return the column value; if the value is SQL NULL, the value returned is {@code null}
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getNString} on the wrapped result
     *         set or this method is called on a closed result set
     */
    @Override
    public String getNString(String columnLabel) throws SQLException {
        return delegate.getNString(columnLabel);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Reader} of characters,
     * intended for NCHAR, NVARCHAR and LONGNVARCHAR columns. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @return a {@link Reader} that delivers the column value; if the value is SQL NULL, the value returned is {@code null} in the Java programming language
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code getNCharacterStream} on the
     *         wrapped result set or this method is called on a closed result set
     */
    @Override
    public Reader getNCharacterStream(int columnIndex) throws SQLException {
        return delegate.getNCharacterStream(columnIndex);
    }

    /**
     * Retrieves the value of the designated column in the current row as a {@link Reader} of characters,
     * intended for NCHAR, NVARCHAR and LONGNVARCHAR columns. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @return a {@link Reader} that delivers the column value; if the value is SQL NULL, the value returned is {@code null} in the Java programming language
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code getNCharacterStream} on the
     *         wrapped result set or this method is called on a closed result set
     */
    @Override
    public Reader getNCharacterStream(String columnLabel) throws SQLException {
        return delegate.getNCharacterStream(columnLabel);
    }

    /**
     * Updates the designated column with a character stream value, which will have the specified number of
     * characters, intended for an NCHAR, NVARCHAR or LONGNVARCHAR column. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @param length the length of the stream
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver does not support national character sets; if the driver fails
     *         while executing {@code updateNCharacterStream} on the wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY}
     *         or this method is called on a closed result set
     */
    @Override
    public void updateNCharacterStream(int columnIndex, Reader x, long length) throws SQLException {
        delegate.updateNCharacterStream(columnIndex, x, length);
    }

    /**
     * Updates the designated column with a character stream value, which will have the specified number of
     * characters, intended for an NCHAR, NVARCHAR or LONGNVARCHAR column. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param reader the {@link Reader} object containing the new column value
     * @param length the length of the stream
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver does not support national character sets; if the driver fails
     *         while executing {@code updateNCharacterStream} on the wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY}
     *         or this method is called on a closed result set
     */
    @Override
    public void updateNCharacterStream(String columnLabel, Reader reader, long length) throws SQLException {
        delegate.updateNCharacterStream(columnLabel, reader, length);
    }

    /**
     * Updates the designated column with an ASCII stream value, which will have the specified number of bytes.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @param length the length of the stream
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateAsciiStream} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateAsciiStream(int columnIndex, InputStream x, long length) throws SQLException {
        delegate.updateAsciiStream(columnIndex, x, length);
    }

    /**
     * Updates the designated column with a binary stream value, which will have the specified number of bytes.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @param length the length of the stream
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateBinaryStream} on the
     *         wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBinaryStream(int columnIndex, InputStream x, long length) throws SQLException {
        delegate.updateBinaryStream(columnIndex, x, length);
    }

    /**
     * Updates the designated column with a character stream value, which will have the specified number of characters.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @param length the length of the stream
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateCharacterStream} on the
     *         wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateCharacterStream(int columnIndex, Reader x, long length) throws SQLException {
        delegate.updateCharacterStream(columnIndex, x, length);
    }

    /**
     * Updates the designated column with an ASCII stream value, which will have the specified number of bytes.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @param length the length of the stream
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateAsciiStream} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateAsciiStream(String columnLabel, InputStream x, long length) throws SQLException {
        delegate.updateAsciiStream(columnLabel, x, length);
    }

    /**
     * Updates the designated column with a binary stream value, which will have the specified number of bytes.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @param length the length of the stream
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateBinaryStream} on the
     *         wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBinaryStream(String columnLabel, InputStream x, long length) throws SQLException {
        delegate.updateBinaryStream(columnLabel, x, length);
    }

    /**
     * Updates the designated column with a character stream value, which will have the specified number of characters.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param reader the {@link Reader} object containing the new column value
     * @param length the length of the stream
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateCharacterStream} on the
     *         wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateCharacterStream(String columnLabel, Reader reader, long length) throws SQLException {
        delegate.updateCharacterStream(columnLabel, reader, length);
    }

    /**
     * Updates the designated column using the given input stream, which will have the specified number of bytes.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param inputStream an object that contains the data to set the column value to
     * @param length the number of bytes in the column data
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateBlob} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBlob(int columnIndex, InputStream inputStream, long length) throws SQLException {
        delegate.updateBlob(columnIndex, inputStream, length);
    }

    /**
     * Updates the designated column using the given input stream, which will have the specified number of bytes.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param inputStream an object that contains the data to set the column value to
     * @param length the number of bytes in the column data
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateBlob} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBlob(String columnLabel, InputStream inputStream, long length) throws SQLException {
        delegate.updateBlob(columnLabel, inputStream, length);
    }

    /**
     * Updates the designated column using the given {@link Reader} object, which is the given number of characters long.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param reader an object that contains the data to set the column value to
     * @param length the number of characters in the column data
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateClob} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateClob(int columnIndex, Reader reader, long length) throws SQLException {
        delegate.updateClob(columnIndex, reader, length);
    }

    /**
     * Updates the designated column using the given {@link Reader} object, which is the given number of characters long.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param reader an object that contains the data to set the column value to
     * @param length the number of characters in the column data
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateClob} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateClob(String columnLabel, Reader reader, long length) throws SQLException {
        delegate.updateClob(columnLabel, reader, length);
    }

    /**
     * Updates the designated column using the given {@link Reader} object, which is the given number of characters long.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param reader an object that contains the data to set the column value to
     * @param length the number of characters in the column data
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver does not support national character sets; if the driver fails
     *         while executing {@code updateNClob} on the wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this
     *         method is called on a closed result set
     */
    @Override
    public void updateNClob(int columnIndex, Reader reader, long length) throws SQLException {
        delegate.updateNClob(columnIndex, reader, length);
    }

    /**
     * Updates the designated column using the given {@link Reader} object, which is the given number of characters long.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param reader an object that contains the data to set the column value to
     * @param length the number of characters in the column data
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver does not support national character sets; if the driver fails
     *         while executing {@code updateNClob} on the wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this
     *         method is called on a closed result set
     */
    @Override
    public void updateNClob(String columnLabel, Reader reader, long length) throws SQLException {
        delegate.updateNClob(columnLabel, reader, length);
    }

    /**
     * Updates the designated column with a character stream value, intended for an NCHAR, NVARCHAR or LONGNVARCHAR
     * column. The driver does the necessary conversion from Java character format to the national character set in
     * the database. The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver does not support national character sets; if the driver fails
     *         while executing {@code updateNCharacterStream} on the wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY}
     *         or this method is called on a closed result set
     */
    @Override
    public void updateNCharacterStream(int columnIndex, Reader x) throws SQLException {
        delegate.updateNCharacterStream(columnIndex, x);
    }

    /**
     * Updates the designated column with a character stream value, intended for an NCHAR, NVARCHAR or LONGNVARCHAR
     * column. The driver does the necessary conversion from Java character format to the national character set in
     * the database. The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param reader the {@link Reader} object containing the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver does not support national character sets; if the driver fails
     *         while executing {@code updateNCharacterStream} on the wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY}
     *         or this method is called on a closed result set
     */
    @Override
    public void updateNCharacterStream(String columnLabel, Reader reader) throws SQLException {
        delegate.updateNCharacterStream(columnLabel, reader);
    }

    /**
     * Updates the designated column with an ASCII stream value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateAsciiStream} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateAsciiStream(int columnIndex, InputStream x) throws SQLException {
        delegate.updateAsciiStream(columnIndex, x);
    }

    /**
     * Updates the designated column with a binary stream value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateBinaryStream} on the
     *         wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBinaryStream(int columnIndex, InputStream x) throws SQLException {
        delegate.updateBinaryStream(columnIndex, x);
    }

    /**
     * Updates the designated column with a character stream value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param x the new column value
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateCharacterStream} on the
     *         wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateCharacterStream(int columnIndex, Reader x) throws SQLException {
        delegate.updateCharacterStream(columnIndex, x);
    }

    /**
     * Updates the designated column with an ASCII stream value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateAsciiStream} on the wrapped
     *         result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateAsciiStream(String columnLabel, InputStream x) throws SQLException {
        delegate.updateAsciiStream(columnLabel, x);
    }

    /**
     * Updates the designated column with a binary stream value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param x the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateBinaryStream} on the
     *         wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBinaryStream(String columnLabel, InputStream x) throws SQLException {
        delegate.updateBinaryStream(columnLabel, x);
    }

    /**
     * Updates the designated column with a character stream value. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param reader the {@link Reader} object containing the new column value
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateCharacterStream} on the
     *         wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateCharacterStream(String columnLabel, Reader reader) throws SQLException {
        delegate.updateCharacterStream(columnLabel, reader);
    }

    /**
     * Updates the designated column using the given input stream. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param inputStream an object that contains the data to set the column value to
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateBlob} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBlob(int columnIndex, InputStream inputStream) throws SQLException {
        delegate.updateBlob(columnIndex, inputStream);
    }

    /**
     * Updates the designated column using the given input stream. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param inputStream an object that contains the data to set the column value to
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateBlob} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateBlob(String columnLabel, InputStream inputStream) throws SQLException {
        delegate.updateBlob(columnLabel, inputStream);
    }

    /**
     * Updates the designated column using the given {@link Reader} object. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param reader an object that contains the data to set the column value to
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver fails while executing {@code updateClob} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateClob(int columnIndex, Reader reader) throws SQLException {
        delegate.updateClob(columnIndex, reader);
    }

    /**
     * Updates the designated column using the given {@link Reader} object. The database is not changed until
     * {@link #updateRow} or {@link #insertRow} is called. Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param reader an object that contains the data to set the column value to
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver fails while executing {@code updateClob} on the wrapped result
     *         set; the result set concurrency is {@code CONCUR_READ_ONLY} or this method is called on a closed result set
     */
    @Override
    public void updateClob(String columnLabel, Reader reader) throws SQLException {
        delegate.updateClob(columnLabel, reader);
    }

    /**
     * Updates the designated column with an NCLOB value read from the given {@link Reader}.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnIndex the first column is 1, the second is 2, ...
     * @param reader an object that contains the data to set the column value to
     * @throws SQLException if the {@code columnIndex} is not valid; if the driver does not support national character sets; if the driver fails
     *         while executing {@code updateNClob} on the wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this
     *         method is called on a closed result set
     */
    @Override
    public void updateNClob(int columnIndex, Reader reader) throws SQLException {
        delegate.updateNClob(columnIndex, reader);
    }

    /**
     * Updates the designated column with an NCLOB value read from the given {@link Reader}.
     * The database is not changed until {@link #updateRow} or {@link #insertRow} is called.
     * Delegates to the underlying {@link ResultSet}.
     *
     * @param columnLabel the label for the column specified with the SQL AS clause. If the SQL AS clause was not specified, then the label is the name of the column
     * @param reader an object that contains the data to set the column value to
     * @throws SQLException if the {@code columnLabel} is not valid; if the driver does not support national character sets; if the driver fails
     *         while executing {@code updateNClob} on the wrapped result set; the result set concurrency is {@code CONCUR_READ_ONLY} or this
     *         method is called on a closed result set
     */
    @Override
    public void updateNClob(String columnLabel, Reader reader) throws SQLException {
        delegate.updateNClob(columnLabel, reader);
    }

}
