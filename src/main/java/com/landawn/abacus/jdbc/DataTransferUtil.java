/*
 * Copyright (c) 2020, Haiyang Li.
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

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.annotation.SequentialOnly;
import com.landawn.abacus.annotation.Stateful;
import com.landawn.abacus.exception.ParsingException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc.ColumnGetter;
import com.landawn.abacus.logging.Logger;
import com.landawn.abacus.logging.LoggerFactory;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.SqlDialect.ProductInfo;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.BufferedCsvWriter;
import com.landawn.abacus.util.CsvUtil;
import com.landawn.abacus.util.CsvUtil.CsvRecordReader;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.IOUtil;
import com.landawn.abacus.util.LineIterator;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Objectory;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Strings;
import com.landawn.abacus.util.Throwables;

/**
 * Utility class for database import/export operations, CSV processing, and data copying between databases.
 *
 * <p>This class provides static methods for moving data between different sources and targets,
 * including Dataset objects, CSV files, Readers/Writers, Iterators, and database tables.
 * Many import and copy methods offer configurable batch sizes and batch intervals; any positive
 * inter-batch pause is uninterruptible (an interruption during the pause does not abort the transfer,
 * and the thread's interrupt status is restored once the pause completes).</p>
 *
 * <p>Exports and copies that open their own source statement request forward fetching. Automatic fetch sizes
 * respect a positive statement row limit and retain larger sizes. Drivers can decline these optional hints,
 * including by reporting SQLState class {@code 0A}, {@code HYC00} or {@code S1C00}.
 * An explicit copy fetch size, including zero, is passed unchanged and the driver's errors propagate.
 * MySQL/MariaDB streaming takes precedence on exports and on copies with separate connections (see below).</p>
 *
 * <p>Drivers can still buffer the entire result set. PostgreSQL cursor fetching also
 * requires a source connection with auto-commit disabled and a non-holdable, forward-only result set. Configure
 * the source transaction for the driver before a large export or copy; these methods do not change transaction
 * ownership or commit caller work. A DataSource's default connection settings also apply to connections obtained here.</p>
 *
 * <p><b>Generated SQL:</b> Table-copy operations generate unquoted table and column names under a fixed build policy.
 * Identifier quoting is disabled: explicit delimiters, non-simple names, common SQL reserved names and bare expressions
 * such as {@code ROWNUM} and {@code CURRENT_PATH} are rejected to avoid copying expression results instead of stored values.
 * A simple name starts with an ASCII letter or underscore and contains only ASCII letters, digits or underscores.
 * Exact metadata column labels must also retain their spelling under the database's unquoted-identifier case folding.
 * Database-specific naming restrictions still apply. Caller-supplied SQL and CSV field quoting are unaffected.</p>
 *
 * <p><b>Supported Operations:</b></p>
 * <table border="1" style="border-collapse: collapse;">
 *   <caption><b>Data Operation Types and Methods</b></caption>
 *   <tr style="background-color: #f2f2f2;">
 *     <th>Operation Type</th>
 *     <th>Primary Methods</th>
 *     <th>Data Sources/Targets</th>
 *   </tr>
 *   <tr>
 *     <td>Data Import</td>
 *     <td>{@code importData()}</td>
 *     <td>Dataset or Iterator to database via DataSource, Connection, or PreparedStatement</td>
 *   </tr>
 *   <tr>
 *     <td>CSV Import</td>
 *     <td>{@code importCsv()}</td>
 *     <td>CSV File or Reader to database via DataSource, Connection, or PreparedStatement
 *         (the positional Connection overload reads a File only; use {@code importCsvFrom(reader).to(conn, insertSql)} for a Reader)</td>
 *   </tr>
 *   <tr>
 *     <td>CSV Export</td>
 *     <td>{@code exportCsv()}</td>
 *     <td>Database query results (via DataSource, Connection, PreparedStatement, or ResultSet) to File or Writer
 *         (positional PreparedStatement overloads export to File only; use {@code exportCsvFrom(stmt).to(writer)} for a Writer)</td>
 *   </tr>
 *   <tr>
 *     <td>Data Copying</td>
 *     <td>{@code copy()}</td>
 *     <td>Between DataSources, Connections, or PreparedStatements (same or different databases)</td>
 *   </tr>
 *   <tr>
 *     <td>Utility</td>
 *     <td>{@link #newResultSetParameterSetter(Jdbc.ColumnGetter)}</td>
 *     <td>Factory method to create a parameter setter from a {@link Jdbc.ColumnGetter}</td>
 *   </tr>
 *   <tr>
 *     <td>Fluent Builders</td>
 *     <td>{@code importFrom()}, {@code importCsvFrom()}, {@code exportCsvFrom()}, {@code copyFrom()}, {@code copyTable()}</td>
 *     <td>Chainable, named-option alternatives to the positional {@code importData}/{@code importCsv}/{@code exportCsv}/{@code copy} overloads</td>
 *   </tr>
 * </table>
 *
 * <p><b>Fluent Builders:</b> In addition to the positional static overloads, this class exposes
 * builder entry points that read more clearly when several options are configured. Each entry point
 * returns a builder whose chained methods set optional parameters and whose terminal method actually
 * runs the operation:</p>
 * <ul>
 *   <li>{@link #importFrom(Dataset)} &rarr; {@link DatasetImportBuilder} (terminal: {@code to(...)} returns {@code int})</li>
 *   <li>{@link #importFrom(Iterator)} &rarr; {@link RowImportBuilder} (terminal: {@code to(...)} returns {@code long})</li>
 *   <li>{@link #importCsvFrom(File)} / {@link #importCsvFrom(Reader)} &rarr; {@link RowImportBuilder}
 *       (terminal: {@code to(...)} returns {@code long})</li>
 *   <li>{@link #exportCsvFrom(javax.sql.DataSource, String)} / {@link #exportCsvFrom(Connection, String)} /
 *       {@link #exportCsvFrom(PreparedStatement)} / {@link #exportCsvFrom(ResultSet)} &rarr; {@link CsvExportBuilder}
 *       (terminal: {@code to(File)} / {@code to(Writer)} returns {@code long})</li>
 *   <li>{@link #copyFrom(javax.sql.DataSource, String)} / {@link #copyFrom(Connection, String)} /
 *       {@link #copyFrom(PreparedStatement)} &rarr; {@code CopyFrom*} builders (terminal: {@code to(...)} returns {@code long})</li>
 *   <li>{@link #copyTable(javax.sql.DataSource, String)} / {@link #copyTable(Connection, String)}
 *       &rarr; {@code CopyTable*} builders (terminal: {@code to(...)} returns {@code long})</li>
 * </ul>
 *
 * <p><b>Canonical API:</b> Prefer the fluent builders for every operation that needs optional configuration.
 * They give each option a stable name, avoid overload-specific parameter ordering, and are the API surface that
 * will receive new transfer options. The positional methods are retained for source compatibility and remain
 * convenient for short operations that use defaults; option-heavy positional overloads are deprecated and no
 * additional long positional overloads will be added.</p>
 * <table border="1" style="border-collapse: collapse;">
 *   <caption><b>Preferred entry points</b></caption>
 *   <tr><th>Operation</th><th>Canonical form</th></tr>
 *   <tr><td>Dataset import</td><td>{@code importFrom(dataset).filter(...).batchSize(...).to(...)}</td></tr>
 *   <tr><td>Iterator/CSV import</td><td>{@code importFrom(iterator).parameterSetter(...).to(...)} / {@code importCsvFrom(...).parameterSetter(...).to(...)}</td></tr>
 *   <tr><td>CSV export</td><td>{@code exportCsvFrom(...).columns(...).to(...)}</td></tr>
 *   <tr><td>Query copy</td><td>{@code copyFrom(...).parameterSetter(...).to(...)}</td></tr>
 *   <tr><td>Table copy</td><td>{@code copyTable(...).columns(...).to(...)}</td></tr>
 * </table>
 *
 * <p><b>Resource ownership:</b> Methods that accept a {@link Connection}, {@link PreparedStatement},
 * {@link ResultSet}, {@link Reader} or {@link Writer} never close the caller-supplied resource; they only close
 * resources they create internally. A caller-supplied {@code Writer} is flushed before a successful export returns.
 * Methods that accept a {@link javax.sql.DataSource} obtain a connection and release it
 * back to the data source before returning. A statement or result set opened internally is closed as by
 * try-with-resources: if closing it fails, that failure is thrown when the operation otherwise succeeded, and is
 * attached as a suppressed exception to the operation's own failure otherwise. If the driver reports the
 * same failure again on close, the original exception propagates unchanged. An interruption suppressed
 * during cleanup restores the current thread's interrupt flag.</p>
 *
 * <p>Import and copy operations reuse a single {@link PreparedQuery} for parameter binding. Use it only
 * inside the setter callback. The transfer closes this wrapper on success or failure, restoring temporary
 * statement settings and running any registered close handlers. The wrapper borrows the target statement,
 * so even a binding failure that closes the wrapper leaves a caller-supplied statement open.</p>
 *
 * <p>Data-source connections are acquired through {@link JdbcUtil#getConnection(javax.sql.DataSource)}, which does not
 * look up this library's current {@link SqlTransaction}. Pass {@link SqlTransaction#connection()} explicitly to enlist a
 * transfer in that transaction. Spring's connection acquisition rules still apply to data-source overloads.</p>
 *
 * <p><b>Same source and target connection:</b> On MySQL/MariaDB, copies normally stream the source rows
 * ({@code setFetchSize(Integer.MIN_VALUE)}), and those drivers cannot run the target batch inserts on a connection
 * whose streaming result set is still open. The source and target count as the same connection when they are the
 * same {@link Connection} instance or, with Spring JDBC on the class path, when they are Spring
 * {@code ConnectionProxy} wrappers (such as the connections a {@code TransactionAwareDataSourceProxy} returns)
 * whose target connections, unwrapped repeatedly, are the same instance. That is the case for one connection passed
 * as both arguments, and for one {@link javax.sql.DataSource} used for both sides inside a Spring-managed
 * transaction, where both acquisitions yield the transaction's connection, directly or through distinct proxies.
 * Streaming is then not enabled and the fetch-size hint is applied instead; the driver may buffer the whole source
 * result in memory, so use distinct connections for large copies. Any other wrapper of a connection is compared by
 * identity only.</p>
 *
 * <p><b>Failed imports and copies:</b> If a failure leaves rows queued by the transfer, the target batch is
 * cleared on a best-effort basis without closing the target statement. Cleanup failures are suppressed on
 * the original failure. Batch execution and cleanup affect the entire statement batch, including rows
 * previously queued by its caller; a failure before the transfer attempts to add any row leaves an existing
 * batch untouched. Clearing a pending batch does not roll back rows that have already executed.</p>
 *
 * <p><b>&#9888; Warning:</b> Import and copy return values count source rows submitted for execution,
 * not the sum of JDBC update counts reported by the target database. A successful return therefore
 * does not prove that every submitted row changed one target row.</p>
 *
 * <p><b>&#9888; Warning:</b> These operations do not create an all-or-nothing transaction. If a later
 * batch fails, earlier batches may already be committed. Supply a connection with an appropriate
 * active transaction when atomicity is required.</p>
 *
 * <p><b>&#9888; Warning:</b> Builders backed by a caller-supplied {@link Reader} or {@link Iterator}
 * are one-shot because their source is consumed by the terminal operation. Row arrays passed to
 * callbacks may be reused; copy a row before retaining it beyond the callback.</p>
 *
 * <p><b>CSV row width:</b> The header determines the reusable row-array length. Shorter data rows
 * are padded with {@code null}; a data row with more fields than the header is rejected with an
 * {@link IllegalArgumentException} instead of being silently truncated. That check relies on the line parser
 * failing with an {@link IndexOutOfBoundsException} when the row does not fit, as the default
 * {@link CsvUtil#CSV_LINE_PARSER} does; {@link CsvUtil#CSV_LINE_PARSER_BY_SPLITTER}, for example, silently drops
 * the extra fields instead.</p>
 *
 * <p><b>CSV records:</b> With the default {@link CsvUtil} parsers, CSV import reads logical records: a line
 * break inside a quoted field (as {@code exportCsv} writes a value containing CR or LF) is kept as part of
 * that field, so exported CSV can be imported again. SQL {@code NULL} is written as the unquoted text
 * {@code null}, which the default parser reads back as the string {@code "null"}. A custom parser installed through {@link CsvUtil}
 * receives one physical line at a time. A byte-order mark ({@code U+FEFF}) at the start of the header is ignored.
 * Import consumes the reader through end of input. The {@link CsvRecordReader} reads ahead in blocks, so after
 * a failure the reader may be positioned beyond the record that failed.</p>
 *
 * <p><b>CSV files:</b> A {@link File} source is read, and a {@code File} target written, as UTF-8; use a
 * {@link Reader} or {@link Writer} for another charset. A {@code File} target is written in place: it is opened (and
 * an existing file truncated) only after the result-set columns have been resolved, so a failure while rows are being
 * written leaves it partially written.</p>
 *
 * <p><b>Caller-supplied callbacks:</b> An unchecked exception thrown by a caller-supplied row
 * {@link Predicate} filter or {@code parameterSetter} propagates out of the enclosing
 * {@code importData}, {@code importCsv} or {@code copy} call unchanged &mdash; it is neither wrapped
 * nor translated, and the method's row count is lost. Batches already executed before the failure
 * stay executed (see the transaction warning above). If the transfer may have queued rows since
 * the last successful batch execution, clearing the pending batch on the caller's
 * {@link PreparedStatement} is attempted without closing it. The original failure remains primary;
 * distinct cleanup failures are attached as suppressed exceptions. Clearing is best-effort: if it
 * fails, rows may remain queued for a later {@code executeBatch}.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Import data from a Dataset to database table
 * Dataset dataset = Dataset.rows(List.of("name", "age", "email"),
 *     new Object[][] {{"John Doe", 30, "john@example.com"}, {"Jane Smith", 25, "jane@example.com"}});
 * int importedRows = DataTransferUtil.importData(dataset, dataSource,
 *     "INSERT INTO users (name, age, email) VALUES (?, ?, ?)");
 *
 * // Export query results to CSV file
 * long exportedRows = DataTransferUtil.exportCsv(dataSource,
 *     "SELECT * FROM users ORDER BY id",
 *     new File("export.csv"));
 *
 * // Configure nontrivial operations with the canonical fluent API
 * long copiedRows = DataTransferUtil.copyFrom(sourceDataSource,
 *         "SELECT id, name, age FROM source_users WHERE active = true")
 *     .fetchSize(50000)
 *     .batchSize(10000)
 *     .to(targetDataSource,
 *         "INSERT INTO target_users (user_id, full_name, user_age) VALUES (?, ?, ?)");
 * }</pre>
 *
 * @see Dataset
 * @see CsvUtil
 * @see JdbcUtil
 * @see Connection
 * @see PreparedStatement
 * @see ResultSet
 */
public final class DataTransferUtil {

    /**
     * Logs the row counts of import, export and copy operations.
     */
    private static final Logger logger = LoggerFactory.getLogger(DataTransferUtil.class);

    /**
     * The characters of {@link Strings#NULL} written to CSV output in place of a {@code null} value.
     */
    static final char[] NULL_CHAR_ARRAY = Strings.NULL.toCharArray();

    // A library-owned marker lets column-only imports omit unselected values without changing
    // the full-row contract of any user-supplied filter, including an always-true filter.
    private static final Predicate<Object[]> ACCEPT_ALL_DATASET_ROWS = row -> true;

    private static final Predicate<String[]> ACCEPT_ALL_CSV_ROWS = row -> true;

    /**
     * Whether Spring JDBC ({@code org.springframework.jdbc}) is present on the classpath, so that a connection may be a Spring
     * {@code ConnectionProxy}: decided once, during class initialization, by loading that interface through this class's class
     * loader (which resolves this class's references to it), and never changed afterwards. Kept separate from
     * {@code JdbcUtil}'s flag so that this class stays loadable without Spring on its own.
     */
    private static final boolean isInSpring;

    static {
        boolean springJdbcLoadable;

        try {
            Class.forName("org.springframework.jdbc.datasource.ConnectionProxy", true, DataTransferUtil.class.getClassLoader());
            springJdbcLoadable = true;
        } catch (final Exception | LinkageError e) {
            springJdbcLoadable = false;
        }

        isInSpring = springJdbcLoadable;
    }

    /**
     * Prevents instantiation; this is a utility class with only static members.
     */
    private DataTransferUtil() {
        // Utility class - prevent instantiation.
    }

    /**
     * Returns whether {@code sourceConn} and {@code targetConn} are the same connection for the purpose of MySQL/MariaDB
     * source streaming: the same instance or, with Spring JDBC on the class path, Spring {@code ConnectionProxy} wrappers
     * (such as the connections a {@code TransactionAwareDataSourceProxy} returns) whose target connections, unwrapped
     * repeatedly, are the same instance. Any other wrapper is compared by identity only.
     *
     * @param sourceConn the connection the source statement is prepared on
     * @param targetConn the connection the target statement is prepared on
     * @return {@code true} if both statements run on one underlying connection
     * @throws LinkageError if a Spring proxy fails with one to obtain its target connection (from its data source's driver)
     * @throws IllegalStateException if nested Spring proxies form a cycle
     */
    static boolean isSameConnection(final Connection sourceConn, final Connection targetConn) {
        if (sourceConn == targetConn) {
            return true;
        }

        if (!isInSpring) { //NOSONAR
            return false;
        }

        // A LinkageError propagates: ConnectionProxy has been loaded (isInSpring), so it comes from a proxy obtaining its target
        // connection through its data source's driver. Caught, it turned the unwrapping off for the rest of the JVM's life and
        // answered "different connections", which could let MySQL/MariaDB stream the source rows on the connection the inserts
        // then use.
        return unwrapSpringConnectionProxy(sourceConn) == unwrapSpringConnectionProxy(targetConn);
    }

    /**
     * Unwraps Spring {@code ConnectionProxy} layers: a {@code TransactionAwareDataSourceProxy} returns a new proxy around the
     * transaction's connection on every acquisition, so only the target connections tell whether two of them are one.
     *
     * @param conn the connection; must only be called when Spring JDBC is on the class path
     * @return the innermost target connection: {@code conn} itself if it is not such a proxy, otherwise the last connection
     *         reached, which is a proxy if its own target cannot be obtained
     */
    private static Connection unwrapSpringConnectionProxy(final Connection conn) {
        Connection result = conn;
        IdentityHashMap<Connection, Boolean> visited = null;

        // Binding the Spring interface here and calling it is verifier-safe: assignability to the same named type loads nothing,
        // so this class links without Spring. Only a member signature (field, parameter, return or throws type) may not name a
        // Spring type - the constraint SpringAbsentRuntimeCompatibilityTest checks. The caller guards this with isInSpring, set
        // only once ConnectionProxy has been loaded.
        while (result instanceof final org.springframework.jdbc.datasource.ConnectionProxy proxy) {
            final Connection target;

            try {
                target = proxy.getTargetConnection();
            } catch (final Exception e) {
                // WHY Exception (not only RuntimeException): a bytecode proxy or Kotlin/sneaky-throwing wrapper
                // can throw an undeclared checked exception (e.g. SQLException or InterruptedException); fall back to the
                // proxy handle (the statement prepared on it reports the failure) and preserve interrupt status, while
                // still letting Error (such as LinkageError) propagate.
                JdbcFailures.restoreInterruptIfInterrupted(e);
                JdbcUtil.logSafely(() -> logger.debug("Cannot unwrap a Spring connection proxy: {}", e.toString()));
                break;
            }

            if (target == null || target == result) {
                break;
            }

            // A malformed chain can loop through several proxies. Keep the usual single-layer path allocation-free.
            if (target instanceof org.springframework.jdbc.datasource.ConnectionProxy) {
                if (visited == null) {
                    visited = new IdentityHashMap<>(4);
                    visited.put(conn, Boolean.TRUE);
                }
                if (visited.put(target, Boolean.TRUE) != null) {
                    throw new IllegalStateException("Cycle in Spring connection proxies");
                }
            }

            result = target;
        }

        return result;
    }

    /**
     * Imports data from a Dataset to a database table using the provided DataSource and insert SQL statement.
     * The column order in the SQL statement must be consistent with the column order in the Dataset.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "age"), new Object[][] {{"John", 25}, {"Jane", 30}});
     * String insertSql = "INSERT INTO users (name, age) VALUES (?, ?)";
     * int rowsImported = DataTransferUtil.importData(dataset, dataSource, insertSql);
     * }</pre>
     *
     * <p>The insert SQL can be generated using:</p>
     * <pre>{@code
     * List<String> columnNameList = new ArrayList<>(dataset.columnNames());
     * String sql = PSC.insert(columnNameList).into(tableName).build().query();
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param targetDataSource the DataSource to obtain database connections from
     * @param insertSql the SQL insert statement with placeholders; column order must match the Dataset
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if {@code dataset} is {@code null}, or {@code targetDataSource} is {@code null},
     *         or {@code insertSql} is {@code null} or blank
     * @throws UncheckedSQLException if connection acquisition fails; connection acquisition follows
     *         {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
     * @throws SQLException if preparing the insert, binding a row, adding or executing a batch, or closing the prepared statement fails
     */
    public static int importData(final Dataset dataset, final javax.sql.DataSource targetDataSource, final String insertSql)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotNull(dataset, cs.dataset);
        N.checkArgNotNull(targetDataSource, cs.targetDataSource);
        N.checkArgNotBlank(insertSql, cs.insertSql);

        final Connection conn = JdbcUtil.getConnection(targetDataSource);
        Throwable primaryFailure = null;

        try {
            return importData(dataset, conn, insertSql);
        } catch (final Throwable e) {
            primaryFailure = e;
            throw e;
        } finally {
            JdbcUtil.releaseConnectionAfter(conn, targetDataSource, primaryFailure);
        }
    }

    /**
     * Imports data from a Dataset to a database table using the provided Connection and insert SQL statement.
     * The column order in the SQL statement must be consistent with the column order in the Dataset.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "age"), new Object[][] {{"John", 25}, {"Jane", 30}});
     * String insertSql = "INSERT INTO users (name, age) VALUES (?, ?)";
     * int rowsImported = DataTransferUtil.importData(dataset, connection, insertSql);
     * }</pre>
     *
     * <p>The insert SQL can be generated using:</p>
     * <pre>{@code
     * List<String> columnNameList = new ArrayList<>(dataset.columnNames());
     * String sql = PSC.insert(columnNameList).into(tableName).build().query();
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param conn the Connection to the database
     * @param insertSql the SQL insert statement with placeholders; column order must match the Dataset
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if {@code dataset} or {@code conn} is {@code null}, or {@code insertSql} is {@code null} or blank
     * @throws SQLException if preparing the insert, binding a row, adding or executing a batch, or closing the prepared statement fails
     * @see #importData(Dataset, Collection, Connection, String)
     */
    public static int importData(final Dataset dataset, final Connection conn, final String insertSql) throws IllegalArgumentException, SQLException {
        return importData(dataset, N.emptyList(), conn, insertSql);
    }

    /**
     * Imports selected columns from a Dataset to a database table using the provided Connection and insert SQL statement.
     * Only the specified columns will be imported, and their order in the SQL must match {@code columnNames}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("id", "name", "age", "email"), new Object[][] {{1, "John", 25, "john@email.com"}});
     * List<String> columnNames = Arrays.asList("name", "age");
     * String insertSql = "INSERT INTO users (name, age) VALUES (?, ?)";
     * int rowsImported = DataTransferUtil.importData(dataset, columnNames, connection, insertSql);
     * }</pre>
     *
     * <p>The insert SQL can be generated using:</p>
     * <pre>{@code
     * List<String> columnNameList = new ArrayList<>(columnNames);
     * String sql = PSC.insert(columnNameList).into(tableName).build().query();
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param columnNames the collection of column names to be selected for import; an empty collection imports all dataset columns in dataset
     *        order, as {@code importFrom(dataset).columns(emptyList)} does
     * @param conn the Connection to the database
     * @param insertSql the SQL insert statement with placeholders; placeholder order must match {@code columnNames}
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if {@code dataset} or {@code columnNames} is {@code null}, or a selected name is not a dataset column, or
     *         {@code conn} is {@code null}, or {@code insertSql} is {@code null} or blank
     * @throws SQLException if preparing the insert, binding a row, adding or executing a batch, or closing the prepared statement fails
     */
    public static int importData(final Dataset dataset, final Collection<String> columnNames, final Connection conn, final String insertSql)
            throws IllegalArgumentException, SQLException {
        return importData(dataset, columnNames, conn, insertSql, JdbcUtil.DEFAULT_BATCH_SIZE, 0);
    }

    /**
     * Imports selected columns from a Dataset to a database table with configurable batch processing.
     * This method allows fine control over the import process with batch size and interval settings.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "age"), new Object[][] {{"John", 25}, {"Jane", 30}});
     * List<String> columns = Arrays.asList("name", "age");
     * String insertSql = "INSERT INTO users (name, age) VALUES (?, ?)";
     * int rowsImported = DataTransferUtil.importData(dataset, columns, connection, insertSql, 1000, 100);
     * }</pre>
     *
     * <p>The insert SQL can be generated using:</p>
     * <pre>{@code
     * List<String> columnNameList = new ArrayList<>(columnNames);
     * String sql = PSC.insert(columnNameList).into(tableName).build().query();
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param columnNames the collection of column names to be selected for import; an empty collection imports all dataset columns in dataset
     *        order, as {@code importFrom(dataset).columns(emptyList)} does
     * @param conn the Connection to the database
     * @param insertSql the SQL insert statement with placeholders; placeholder order must match {@code columnNames}
     * @param batchSize the number of rows to be inserted in each batch (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible interval in milliseconds between each batch execution (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if {@code dataset} or {@code columnNames} is {@code null}, or {@code batchSize <= 0} or
     *         {@code batchIntervalInMillis < 0}, or a selected name is not a dataset column, or {@code conn} is {@code null},
     *         or {@code insertSql} is {@code null} or blank
     * @throws SQLException if preparing the insert, binding a row, adding or executing a batch, or closing the prepared statement fails
     * @deprecated use {@link #importFrom(Dataset)} instead: {@code importFrom(dataset).columns(columnNames).batchSize(batchSize).batchInterval(...).to(conn, insertSql)}.
     */
    @Deprecated
    public static int importData(final Dataset dataset, final Collection<String> columnNames, final Connection conn, final String insertSql,
            final int batchSize, final long batchIntervalInMillis) throws IllegalArgumentException, SQLException {
        return importData(dataset, columnNames, ACCEPT_ALL_DATASET_ROWS, conn, insertSql, batchSize, batchIntervalInMillis);
    }

    /**
     * Imports filtered data from a Dataset to a database table with configurable batch processing.
     * Only rows that pass the filter predicate will be imported.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "age"), new Object[][] {{"John", 25}, {"Jane", 30}, {"Bob", 15}});
     * List<String> columns = Arrays.asList("name", "age");
     * // Only import adults (age >= 18)
     * Predicate<Object[]> filter = row -> ((Integer) row[1]) >= 18;
     * String insertSql = "INSERT INTO adult_users (name, age) VALUES (?, ?)";
     * int rowsImported = DataTransferUtil.importData(dataset, columns, filter, conn, insertSql, 1000, 0);
     * }</pre>
     *
     * <p>The insert SQL can be generated using:</p>
     * <pre>{@code
     * List<String> columnNameList = new ArrayList<>(columnNames);
     * String sql = PSC.insert(columnNameList).into(tableName).build().query();
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param columnNames the collection of column names to be selected for import; an empty collection imports all dataset columns in dataset
     *        order, as {@code importFrom(dataset).columns(emptyList)} does
     * @param filter a predicate to filter the rows; only rows returning {@code true} will be imported; must not be {@code null}. It
     *        receives every column of the row in dataset column order, not only the selected {@code columnNames}
     * @param conn the Connection to the database
     * @param insertSql the SQL insert statement with placeholders; placeholder order must match {@code columnNames}
     * @param batchSize the number of rows to be inserted in each batch (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible interval in milliseconds between each batch execution (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @return the number of source rows submitted after filtering; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code dataset}, {@code columnNames}, or {@code filter} is {@code null}, or {@code batchSize <= 0}
     *         or {@code batchIntervalInMillis < 0}, or a selected name is not a dataset column, or {@code conn} is {@code null},
     *         or {@code insertSql} is {@code null} or blank
     * @throws SQLException if preparing the insert, binding a row, adding or executing a batch, or closing the prepared statement fails
     * @deprecated use {@link #importFrom(Dataset)} instead: {@code importFrom(dataset).columns(columnNames).filter(filter).batchSize(batchSize).batchInterval(...).to(conn, insertSql)}.
     */
    @Deprecated
    public static int importData(final Dataset dataset, final Collection<String> columnNames, final Predicate<? super Object[]> filter, final Connection conn,
            final String insertSql, final int batchSize, final long batchIntervalInMillis) throws IllegalArgumentException, SQLException {
        N.checkArgNotNull(dataset, cs.dataset);
        N.checkArgNotNull(columnNames, cs.columnNames);
        // WHY defer empty columnNames: an empty selection cannot name an unknown column, so deferring avoids touching
        // dataset.columnNames() before validating filter/conn/insertSql/batchSize (including calls from importData(dataset, conn, sql)).
        final int[] selectedColumnIndices = columnNames.isEmpty() ? null : resolveImportColumnIndices(dataset, columnNames);
        N.checkArgNotNull(filter, cs.filter);
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(insertSql, cs.insertSql);
        N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0, "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative",
                batchSize, batchIntervalInMillis);

        final int[] resolvedColumnIndices = selectedColumnIndices != null ? selectedColumnIndices : resolveImportColumnIndices(dataset, columnNames);

        return JdbcFailures.useAndClose(JdbcUtil.prepareStatement(conn, insertSql),
                stmt -> importSelectedColumns(dataset, resolvedColumnIndices, filter, stmt, batchSize, batchIntervalInMillis));
    }

    /**
     * Imports data from a Dataset to a database table with custom column type mapping.
     * This method allows specifying a JDBC type handler for each column; values are passed to the handler without conversion.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "birthdate"), new Object[][] {{"John", java.sql.Date.valueOf("1990-01-15")}});
     * Map<String, Type> columnTypes = new HashMap<>();
     * columnTypes.put("name", Type.of(String.class));
     * columnTypes.put("birthdate", Type.of(java.sql.Date.class));
     * String insertSql = "INSERT INTO users (name, birthdate) VALUES (?, ?)";
     * int rowsImported = DataTransferUtil.importData(dataset, connection, insertSql, columnTypes);
     * }</pre>
     *
     * <p>The insert SQL can be generated using:</p>
     * <pre>{@code
     * List<String> columnNameList = new ArrayList<>(dataset.columnNames());
     * String sql = PSC.insert(columnNameList).into(tableName).build().query();
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param conn the Connection to the database
     * @param insertSql the SQL insert statement with placeholders; column order must match the Dataset
     * @param columnTypeMap a map of column names to JDBC type handlers; values must already be compatible with their handlers. A column
     *        that is not in the map (or every column, if the map is {@code null} or empty) is bound by its value's runtime type
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if {@code dataset} is {@code null}, or a type-map key is not a dataset column or its mapped type is
     *         {@code null}, or {@code conn} is {@code null}, or {@code insertSql} is {@code null} or blank
     * @throws SQLException if preparing the insert, binding a row, adding or executing a batch, or closing the prepared statement fails
     */
    @SuppressWarnings("rawtypes")
    public static int importData(final Dataset dataset, final Connection conn, final String insertSql, final Map<String, ? extends Type> columnTypeMap)
            throws IllegalArgumentException, SQLException {
        return importData(dataset, conn, insertSql, JdbcUtil.DEFAULT_BATCH_SIZE, 0, columnTypeMap);
    }

    /**
     * Imports data from a Dataset to a database table with custom column type mapping and batch processing.
     * This method combines type mapping with configurable batch processing for optimal performance.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "birthdate", "score"),
     *     new Object[][] {{"John", java.sql.Date.valueOf("1990-01-15"), 95.5}, {"Jane", java.sql.Date.valueOf("1992-03-20"), 87.3}});
     * Map<String, Type> columnTypes = new HashMap<>();
     * columnTypes.put("name", Type.of(String.class));
     * columnTypes.put("birthdate", Type.of(java.sql.Date.class));
     * columnTypes.put("score", Type.of(Double.class));
     * String insertSql = "INSERT INTO students (name, birthdate, score) VALUES (?, ?, ?)";
     * int rowsImported = DataTransferUtil.importData(dataset, conn, insertSql, 1000, 0, columnTypes);
     * }</pre>
     *
     * <p>The insert SQL can be generated using:</p>
     * <pre>{@code
     * List<String> columnNameList = new ArrayList<>(dataset.columnNames());
     * String sql = PSC.insert(columnNameList).into(tableName).build().query();
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param conn the Connection to the database
     * @param insertSql the SQL insert statement with placeholders; column order must match the Dataset
     * @param batchSize the number of rows to be inserted in each batch (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible interval in milliseconds between each batch execution (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param columnTypeMap a map of column names to JDBC type handlers; values must already be compatible with their handlers. A column
     *        that is not in the map (or every column, if the map is {@code null} or empty) is bound by its value's runtime type
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if {@code dataset} is {@code null}, or {@code batchSize <= 0} or {@code batchIntervalInMillis < 0}, or a
     *         type-map key is not a dataset column or its mapped type is {@code null}, or {@code conn} is {@code null},
     *         or {@code insertSql} is {@code null} or blank
     * @throws SQLException if preparing the insert, binding a row, adding or executing a batch, or closing the prepared statement fails
     * @deprecated use {@link #importFrom(Dataset)} instead: {@code importFrom(dataset).columnTypes(columnTypeMap).batchSize(batchSize).batchInterval(...).to(conn, insertSql)}.
     */
    @SuppressWarnings("rawtypes")
    @Deprecated
    public static int importData(final Dataset dataset, final Connection conn, final String insertSql, final int batchSize, final long batchIntervalInMillis,
            final Map<String, ? extends Type> columnTypeMap) throws IllegalArgumentException, SQLException {
        return importData(dataset, ACCEPT_ALL_DATASET_ROWS, conn, insertSql, batchSize, batchIntervalInMillis, columnTypeMap);
    }

    /**
     * Imports filtered data from a Dataset to a database table with custom column type mapping and batch processing.
     * This method provides maximum control over the import process with filtering, type mapping, and batch configuration.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "age", "status"),
     *     new Object[][] {{"John", 25, "active"}, {"Jane", 30, "inactive"}});
     * Map<String, Type> columnTypes = new HashMap<>();
     * columnTypes.put("name", Type.of(String.class));
     * columnTypes.put("age", Type.of(Integer.class));
     * columnTypes.put("status", Type.of(String.class));
     * // Only import active users
     * Predicate<Object[]> filter = row -> "active".equals(row[2]);
     * String insertSql = "INSERT INTO active_users (name, age, status) VALUES (?, ?, ?)";
     * int rowsImported = DataTransferUtil.importData(dataset, filter, conn, insertSql, 500, 50, columnTypes);
     * }</pre>
     *
     * <p>The insert SQL can be generated using:</p>
     * <pre>{@code
     * List<String> columnNameList = new ArrayList<>(dataset.columnNames());
     * String sql = PSC.insert(columnNameList).into(tableName).build().query();
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param filter a predicate to filter the rows; only rows returning {@code true} will be imported; must not be {@code null}
     * @param conn the Connection to the database
     * @param insertSql the SQL insert statement with placeholders; column order must match the Dataset
     * @param batchSize the number of rows to be inserted in each batch (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible interval in milliseconds between each batch execution (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param columnTypeMap a map of column names to JDBC type handlers; values must already be compatible with their handlers. A column
     *        that is not in the map (or every column, if the map is {@code null} or empty) is bound by its value's runtime type
     * @return the number of source rows submitted after filtering; not the sum of JDBC update counts
     * @throws IllegalArgumentException if {@code dataset} or {@code filter} is {@code null}, or {@code batchSize <= 0} or
     *         {@code batchIntervalInMillis < 0}, or a type-map key is not a dataset column or its mapped type is {@code null}, or {@code conn} is
     *         {@code null}, or {@code insertSql} is {@code null} or blank
     * @throws SQLException if preparing the insert, binding a row, adding or executing a batch, or closing the prepared statement fails
     * @deprecated use {@link #importFrom(Dataset)} instead: {@code importFrom(dataset).columnTypes(columnTypeMap).filter(filter).batchSize(batchSize).batchInterval(...).to(conn, insertSql)}.
     */
    @SuppressWarnings("rawtypes")
    @Deprecated
    public static int importData(final Dataset dataset, final Predicate<? super Object[]> filter, final Connection conn, final String insertSql,
            final int batchSize, final long batchIntervalInMillis, final Map<String, ? extends Type> columnTypeMap)
            throws IllegalArgumentException, SQLException {
        N.checkArgNotNull(dataset, cs.dataset);
        N.checkArgNotNull(filter, cs.filter);
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(insertSql, cs.insertSql);
        N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0, "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative",
                batchSize, batchIntervalInMillis);

        checkImportColumnTypes(dataset, columnTypeMap);

        return JdbcFailures.useAndClose(JdbcUtil.prepareStatement(conn, insertSql),
                stmt -> importDataWithValidatedColumnTypes(dataset, filter, stmt, batchSize, batchIntervalInMillis, columnTypeMap));
    }

    /**
     * Imports data from a Dataset to a database table with a custom statement setter.
     * This method provides complete control over how values are set on the PreparedStatement.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "age"), new Object[][] {{"John", 25}, {"Jane", 30}});
     * String insertSql = "INSERT INTO users (name, age, created_date) VALUES (?, ?, ?)";
     * Throwables.BiConsumer<PreparedQuery, Object[], SQLException> setter = (query, row) -> {
     *     query.setString(1, (String) row[0]);
     *     query.setInt(2, (Integer) row[1]);
     *     query.setTimestamp(3, new Timestamp(System.currentTimeMillis()));
     * };
     * int rowsImported = DataTransferUtil.importData(dataset, connection, insertSql, setter);
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param conn the Connection to the database
     * @param insertSql the SQL insert statement with placeholders
     * @param parameterSetter a BiConsumer to set the parameters of the {@link PreparedQuery} for each row; must not be {@code null}
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if {@code dataset} or {@code parameterSetter} is {@code null}, or {@code conn} is {@code null},
     *         or {@code insertSql} is {@code null} or blank
     * @throws SQLException if preparing the insert, binding a row, invoking {@code parameterSetter}, adding or executing a batch, or closing the
     *         prepared statement fails
     */
    public static int importData(final Dataset dataset, final Connection conn, final String insertSql,
            final Throwables.BiConsumer<? super PreparedQuery, ? super Object[], SQLException> parameterSetter) throws IllegalArgumentException, SQLException {
        return importData(dataset, conn, insertSql, JdbcUtil.DEFAULT_BATCH_SIZE, 0, parameterSetter);
    }

    /**
     * Imports data from a Dataset to a database table with a custom statement setter and batch processing.
     * This method combines custom parameter setting with configurable batch processing.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "age"), new Object[][] {{"John", 25}, {"Jane", 30}});
     * String insertSql = "INSERT INTO users (name, age, created_date) VALUES (?, ?, ?)";
     * Throwables.BiConsumer<? super PreparedQuery, ? super Object[], SQLException> setter = (stmt, row) -> {
     *     stmt.setString(1, (String) row[0]);
     *     stmt.setInt(2, (Integer) row[1]);
     *     stmt.setTimestamp(3, new Timestamp(System.currentTimeMillis()));
     * };
     * int rowsImported = DataTransferUtil.importData(dataset, conn, insertSql, 1000, 100, setter);
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param conn the Connection to the database
     * @param insertSql the SQL insert statement with placeholders
     * @param batchSize the number of rows to be inserted in each batch (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible interval in milliseconds between each batch execution (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param parameterSetter a BiConsumer to set the parameters of the {@link PreparedQuery} for each row; must not be {@code null}
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if {@code dataset} or {@code parameterSetter} is {@code null}, or {@code batchSize <= 0} or
     *         {@code batchIntervalInMillis < 0}, or {@code conn} is {@code null}, or {@code insertSql} is {@code null} or blank
     * @throws SQLException if preparing the insert, binding a row, invoking {@code parameterSetter}, adding or executing a batch, or closing the
     *         prepared statement fails
     * @deprecated use {@link #importFrom(Dataset)} instead: {@code importFrom(dataset).parameterSetter(parameterSetter).batchSize(batchSize).batchInterval(...).to(conn, insertSql)}.
     */
    @Deprecated
    public static int importData(final Dataset dataset, final Connection conn, final String insertSql, final int batchSize, final long batchIntervalInMillis,
            final Throwables.BiConsumer<? super PreparedQuery, ? super Object[], SQLException> parameterSetter) throws IllegalArgumentException, SQLException {
        return importData(dataset, ACCEPT_ALL_DATASET_ROWS, conn, insertSql, batchSize, batchIntervalInMillis, parameterSetter);
    }

    /**
     * Imports filtered data from a Dataset to a database table with a custom statement setter and batch processing.
     * This method provides maximum flexibility with filtering, custom parameter setting, and batch configuration.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "age", "status"),
     *     new Object[][] {{"John", 25, "active"}, {"Jane", 30, "inactive"}});
     * // Only import active users
     * Predicate<Object[]> filter = row -> "active".equals(row[2]);
     * String insertSql = "INSERT INTO active_users (name, age, last_login) VALUES (?, ?, ?)";
     * Throwables.BiConsumer<? super PreparedQuery, ? super Object[], SQLException> setter = (stmt, row) -> {
     *     stmt.setString(1, (String) row[0]);
     *     stmt.setInt(2, (Integer) row[1]);
     *     stmt.setTimestamp(3, new Timestamp(System.currentTimeMillis()));
     * };
     * int rowsImported = DataTransferUtil.importData(dataset, filter, conn, insertSql, 500, 0, setter);
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param filter a predicate to filter the rows; only rows returning {@code true} will be imported; must not be {@code null}
     * @param conn the Connection to the database
     * @param insertSql the SQL insert statement with placeholders
     * @param batchSize the number of rows to be inserted in each batch (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible interval in milliseconds between each batch execution (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param parameterSetter a BiConsumer to set the parameters of the {@link PreparedQuery} for each row; must not be {@code null}
     * @return the number of source rows submitted after filtering; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code dataset}, {@code filter}, or {@code parameterSetter} is {@code null}, or
     *         {@code batchSize <= 0} or {@code batchIntervalInMillis < 0}, or {@code conn} is {@code null}, or {@code insertSql} is {@code null} or blank
     * @throws SQLException if preparing the insert, binding a row, invoking {@code parameterSetter}, adding or executing a batch, or closing the
     *         prepared statement fails
     * @deprecated use {@link #importFrom(Dataset)} instead: {@code importFrom(dataset).parameterSetter(parameterSetter).filter(filter).batchSize(batchSize).batchInterval(...).to(conn, insertSql)}.
     */
    @Deprecated
    public static int importData(final Dataset dataset, final Predicate<? super Object[]> filter, final Connection conn, final String insertSql,
            final int batchSize, final long batchIntervalInMillis,
            final Throwables.BiConsumer<? super PreparedQuery, ? super Object[], SQLException> parameterSetter) throws IllegalArgumentException, SQLException {
        N.checkArgNotNull(dataset, cs.dataset);
        N.checkArgNotNull(filter, cs.filter);
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(insertSql, cs.insertSql);
        N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0, "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative",
                batchSize, batchIntervalInMillis);
        N.checkArgNotNull(parameterSetter, cs.parameterSetter);

        return JdbcFailures.useAndClose(JdbcUtil.prepareStatement(conn, insertSql),
                stmt -> importData(dataset, filter, stmt, batchSize, batchIntervalInMillis, parameterSetter));
    }

    /**
     * Imports data from a Dataset to a database table using the provided PreparedStatement.
     * All columns from the Dataset will be imported in their original order.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "age"), new Object[][] {{"John", 25}, {"Jane", 30}});
     * try (PreparedStatement stmt = connection.prepareStatement("INSERT INTO users (name, age) VALUES (?, ?)")) {
     *     int rowsImported = DataTransferUtil.importData(dataset, stmt);
     * }
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param stmt the PreparedStatement to be used for the import (will not be closed by this method)
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if {@code dataset} is {@code null}, or {@code stmt} is {@code null}
     * @throws SQLException if binding a row or adding or executing a batch fails
     */
    public static int importData(final Dataset dataset, final PreparedStatement stmt) throws IllegalArgumentException, SQLException {
        return importData(dataset, N.emptyList(), stmt);
    }

    /**
     * Imports selected columns from a Dataset to a database table using the provided PreparedStatement.
     * Only the specified columns will be imported, and their order must match the PreparedStatement parameters.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("id", "name", "age", "email"), new Object[][] {{1, "John", 25, "john@email.com"}});
     * List<String> columnNames = Arrays.asList("name", "age");
     * try (PreparedStatement stmt = connection.prepareStatement("INSERT INTO users (name, age) VALUES (?, ?)")) {
     *     int rowsImported = DataTransferUtil.importData(dataset, columnNames, stmt);
     * }
     * }</pre>
     *
     * <p>The insert SQL can be generated using:</p>
     * <pre>{@code
     * List<String> columnNameList = new ArrayList<>(columnNames);
     * String sql = PSC.insert(columnNameList).into(tableName).build().query();
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param columnNames the collection of column names to be selected for import; an empty collection imports all dataset columns in dataset
     *        order, as {@code importFrom(dataset).columns(emptyList)} does
     * @param stmt the PreparedStatement to be used for the import (will not be closed by this method)
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code dataset}, {@code columnNames}, or {@code stmt} is {@code null}, or a selected name is not a
     *         dataset column
     * @throws SQLException if binding a row or adding or executing a batch fails
     */
    public static int importData(final Dataset dataset, final Collection<String> columnNames, final PreparedStatement stmt)
            throws IllegalArgumentException, SQLException {
        return importData(dataset, columnNames, stmt, JdbcUtil.DEFAULT_BATCH_SIZE, 0);
    }

    /**
     * Imports selected columns from a Dataset to a database table using the provided PreparedStatement with batch processing.
     * This method allows control over the batch size and interval for optimal performance.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "age"), new Object[][] {{"John", 25}, {"Jane", 30}});
     * List<String> columns = Arrays.asList("name", "age");
     * try (PreparedStatement stmt = connection.prepareStatement("INSERT INTO users (name, age) VALUES (?, ?)")) {
     *     int rowsImported = DataTransferUtil.importData(dataset, columns, stmt, 1000, 100);
     * }
     * }</pre>
     *
     * <p>The insert SQL can be generated using:</p>
     * <pre>{@code
     * List<String> columnNameList = new ArrayList<>(columns);
     * String sql = PSC.insert(columnNameList).into(tableName).build().query();
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param columnNames the collection of column names to be selected for import; an empty collection imports all dataset columns in dataset
     *        order, as {@code importFrom(dataset).columns(emptyList)} does
     * @param stmt the PreparedStatement to be used for the import (will not be closed by this method)
     * @param batchSize the number of rows to be inserted in each batch (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible interval in milliseconds between each batch execution (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code dataset}, {@code columnNames}, or {@code stmt} is {@code null}, or {@code batchSize <= 0} or
     *         {@code batchIntervalInMillis < 0}, or a selected name is not a dataset column
     * @throws SQLException if binding a row or adding or executing a batch fails
     * @deprecated use {@link #importFrom(Dataset)} instead: {@code importFrom(dataset).columns(columnNames).batchSize(batchSize).batchInterval(...).to(stmt)}.
     */
    @Deprecated
    public static int importData(final Dataset dataset, final Collection<String> columnNames, final PreparedStatement stmt, final int batchSize,
            final long batchIntervalInMillis) throws IllegalArgumentException, SQLException {
        return importData(dataset, columnNames, ACCEPT_ALL_DATASET_ROWS, stmt, batchSize, batchIntervalInMillis);
    }

    /**
     * Imports filtered data from selected columns of a Dataset to a database table using the provided PreparedStatement.
     * This method provides filtering capability with batch processing for selective data import.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "age", "status"),
     *     new Object[][] {{"John", 25, "active"}, {"Jane", 30, "inactive"}});
     * List<String> columns = Arrays.asList("name", "age");
     * // Only import active users
     * Predicate<Object[]> filter = row -> "active".equals(row[2]);
     * try (PreparedStatement stmt = connection.prepareStatement("INSERT INTO active_users (name, age) VALUES (?, ?)")) {
     *     int rowsImported = DataTransferUtil.importData(dataset, columns, filter, stmt, 500, 0);
     * }
     * }</pre>
     *
     * <p>The insert SQL can be generated using:</p>
     * <pre>{@code
     * List<String> columnNameList = new ArrayList<>(columns);
     * String sql = PSC.insert(columnNameList).into(tableName).build().query();
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param columnNames the collection of column names to be selected for import; an empty collection imports all dataset columns in dataset
     *        order, as {@code importFrom(dataset).columns(emptyList)} does
     * @param filter a predicate to filter the rows; only rows returning {@code true} will be imported; must not be {@code null}. It
     *        receives every column of the row in dataset column order, not only the selected {@code columnNames}
     * @param stmt the PreparedStatement to be used for the import (will not be closed by this method)
     * @param batchSize the number of rows to be inserted in each batch (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible interval in milliseconds between each batch execution (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @return the number of source rows submitted after filtering; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code dataset}, {@code columnNames}, {@code filter}, or {@code stmt} is {@code null}, or
     *         {@code batchSize <= 0} or {@code batchIntervalInMillis < 0}, or a selected name is not a dataset column
     * @throws SQLException if binding a row or adding or executing a batch fails
     * @deprecated use {@link #importFrom(Dataset)} instead: {@code importFrom(dataset).columns(columnNames).filter(filter).batchSize(batchSize).batchInterval(...).to(stmt)}.
     */
    @Deprecated
    public static int importData(final Dataset dataset, final Collection<String> columnNames, final Predicate<? super Object[]> filter,
            final PreparedStatement stmt, final int batchSize, final long batchIntervalInMillis) throws IllegalArgumentException, SQLException {
        N.checkArgNotNull(dataset, cs.dataset);
        N.checkArgNotNull(columnNames, cs.columnNames);
        // WHY defer empty columnNames: an empty selection cannot name an unknown column, so deferring avoids touching
        // dataset.columnNames() before validating filter/stmt/batchSize (including calls from importData(dataset, stmt)).
        final int[] selectedColumnIndices = columnNames.isEmpty() ? null : resolveImportColumnIndices(dataset, columnNames);
        N.checkArgNotNull(filter, cs.filter);
        N.checkArgNotNull(stmt, cs.stmt);
        N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0, "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative",
                batchSize, batchIntervalInMillis);

        final int[] resolvedColumnIndices = selectedColumnIndices != null ? selectedColumnIndices : resolveImportColumnIndices(dataset, columnNames);

        return importSelectedColumns(dataset, resolvedColumnIndices, filter, stmt, batchSize, batchIntervalInMillis);
    }

    /**
     * Imports the selected columns of every accepted row, binding the k-th selected column to the k-th parameter.
     * Arguments have already been validated by the caller.
     *
     * <p>Only the library's own accept-all filter, recognized by identity, lets the import read just the selected
     * columns. A caller-supplied filter is documented to receive every column of the row, so it keeps the full-width
     * row and the selected values are bound from it.</p>
     *
     * @param dataset the source dataset
     * @param selectedColumnIndices the dataset column indices to bind, in parameter order; duplicates allowed
     * @param filter the row filter; {@link #ACCEPT_ALL_DATASET_ROWS} when the caller configured none
     * @param stmt the insert statement (not closed by this method)
     * @param batchSize the number of rows per batch, greater than 0
     * @param batchIntervalInMillis the pause between batches in milliseconds, {@code >= 0}
     * @return the number of source rows submitted after filtering
     * @throws SQLException if binding a row or adding or executing a batch fails
     */
    private static int importSelectedColumns(final Dataset dataset, final int[] selectedColumnIndices, final Predicate<? super Object[]> filter,
            final PreparedStatement stmt, final int batchSize, final long batchIntervalInMillis) throws SQLException {
        final boolean projectRow = filter == ACCEPT_ALL_DATASET_ROWS;
        final Throwables.BiConsumer<PreparedQuery, Object[], SQLException> parameterSetter = (t, row) -> {
            for (int i = 0; i < selectedColumnIndices.length; i++) {
                t.setObject(i + 1, row[projectRow ? i : selectedColumnIndices[i]]);
            }
        };

        return importDatasetRows(dataset, filter, stmt, batchSize, batchIntervalInMillis, parameterSetter, projectRow ? selectedColumnIndices : null);
    }

    /**
     * Validates optional column type overrides before preparing an insert statement.
     * The source dataset has already been checked for {@code null} by the caller.
     *
     * @param dataset the source dataset
     * @param columnTypeMap optional type overrides; {@code null} or empty uses the default types
     * @throws IllegalArgumentException if a key is not a dataset column or its mapped type is null
     */
    @SuppressWarnings("rawtypes")
    private static void checkImportColumnTypes(final Dataset dataset, final Map<String, ? extends Type> columnTypeMap) throws IllegalArgumentException {
        if (N.notEmpty(columnTypeMap)) {
            final List<String> columnNameList = dataset.columnNames();

            if (columnTypeMap.size() == 1) {
                final Map.Entry<String, ? extends Type> entry = columnTypeMap.entrySet().iterator().next();
                final String key = entry.getKey();

                // WHY: Guard null before contains() because Dataset.columnNames() may be a null-hostile list (e.g. List.of).
                if (key == null || !columnNameList.contains(key)) {
                    throw new IllegalArgumentException("[" + key + "] are not columns of the dataset: " + N.toString(columnNameList));
                }

                if (entry.getValue() == null) {
                    throw new IllegalArgumentException("No Type is specified for dataset column '" + key + "'");
                }

                return;
            }

            // Avoid a full scan of a wide dataset for each mapped column.
            final Collection<String> knownColumns = N.newHashSet(columnNameList);

            if (!knownColumns.containsAll(columnTypeMap.keySet())) {
                final List<String> keys = new ArrayList<>(columnTypeMap.keySet());
                keys.removeAll(knownColumns);
                throw new IllegalArgumentException(keys + " are not columns of the dataset: " + N.toString(columnNameList));
            }

            for (final Map.Entry<String, ? extends Type> entry : columnTypeMap.entrySet()) {
                if (entry.getValue() == null) {
                    throw new IllegalArgumentException("No Type is specified for dataset column '" + entry.getKey() + "'");
                }
            }
        }
    }

    /**
     * Resolves the requested columns before opening resources or importing any rows.
     * The dataset and column collection have already been checked for {@code null} by the caller.
     *
     * @param dataset the source dataset
     * @param columnNames the columns to import, in binding order; empty selects every dataset column in dataset order
     * @return the dataset index for each requested column
     * @throws IllegalArgumentException if a requested name is not a dataset column
     */
    private static int[] resolveImportColumnIndices(final Dataset dataset, final Collection<String> columnNames) throws IllegalArgumentException {
        final List<String> allColumnNames = dataset.columnNames();

        if (columnNames.isEmpty()) {
            // Same as importFrom(dataset).columns(emptyList): an empty selection imports all columns, rather than binding none.
            final int[] allColumnIndices = new int[allColumnNames.size()];

            for (int i = 0; i < allColumnIndices.length; i++) {
                allColumnIndices[i] = i;
            }

            return allColumnIndices;
        }

        final int[] selectedColumnIndices = new int[columnNames.size()];

        if (selectedColumnIndices.length == 1) {
            final String columnName = columnNames.iterator().next();
            // WHY: Guard null before indexOf() because Dataset.columnNames() may be a null-hostile list (e.g. List.of).
            final int columnIndex = columnName == null ? -1 : allColumnNames.indexOf(columnName);
            if (columnIndex < 0) {
                throw new IllegalArgumentException("Column '" + columnName + "' is not found in dataset columns: " + allColumnNames);
            }
            selectedColumnIndices[0] = columnIndex;
            return selectedColumnIndices;
        }

        final Map<String, Integer> columnIndices = N.newHashMap(allColumnNames.size());
        for (int i = 0; i < allColumnNames.size(); i++) {
            columnIndices.putIfAbsent(allColumnNames.get(i), i);
        }

        int i = 0;
        for (final String colName : columnNames) {
            final Integer columnIndex = columnIndices.get(colName);

            if (columnIndex == null) {
                throw new IllegalArgumentException("Column '" + colName + "' is not found in dataset columns: " + allColumnNames);
            }

            selectedColumnIndices[i++] = columnIndex;
        }

        return selectedColumnIndices;
    }

    /**
     * Imports data from a Dataset to a database table using the provided PreparedStatement with custom column type mapping.
     * This method allows specifying a JDBC type handler for each column; values are passed to the handler without conversion.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "birthdate"), new Object[][] {{"John", java.sql.Date.valueOf("1990-01-15")}});
     * Map<String, Type> columnTypes = new HashMap<>();
     * columnTypes.put("name", Type.of(String.class));
     * columnTypes.put("birthdate", Type.of(java.sql.Date.class));
     * try (PreparedStatement stmt = connection.prepareStatement("INSERT INTO users (name, birthdate) VALUES (?, ?)")) {
     *     int rowsImported = DataTransferUtil.importData(dataset, stmt, columnTypes);
     * }
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param stmt the PreparedStatement to be used for the import (will not be closed by this method)
     * @param columnTypeMap a map of column names to JDBC type handlers; values must already be compatible with their handlers. A column
     *        that is not in the map (or every column, if the map is {@code null} or empty) is bound by its value's runtime type
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if {@code dataset} or {@code stmt} is {@code null}, or a type-map key is not a dataset column or its mapped
     *         type is {@code null}
     * @throws SQLException if binding a row or adding or executing a batch fails
     */
    @SuppressWarnings("rawtypes")
    public static int importData(final Dataset dataset, final PreparedStatement stmt, final Map<String, ? extends Type> columnTypeMap)
            throws IllegalArgumentException, SQLException {
        return importData(dataset, stmt, JdbcUtil.DEFAULT_BATCH_SIZE, 0, columnTypeMap);
    }

    /**
     * Imports data from a Dataset to a database table using the provided PreparedStatement with custom column type mapping and batch processing.
     * This method combines type mapping with configurable batch processing for optimal performance.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "birthdate", "score"),
     *     new Object[][] {{"John", java.sql.Date.valueOf("1990-01-15"), 95.5}, {"Jane", java.sql.Date.valueOf("1992-03-20"), 87.3}});
     * Map<String, Type> columnTypes = new HashMap<>();
     * columnTypes.put("name", Type.of(String.class));
     * columnTypes.put("birthdate", Type.of(java.sql.Date.class));
     * columnTypes.put("score", Type.of(Double.class));
     * try (PreparedStatement stmt = connection.prepareStatement("INSERT INTO students (name, birthdate, score) VALUES (?, ?, ?)")) {
     *     int rowsImported = DataTransferUtil.importData(dataset, stmt, 1000, 0, columnTypes);
     * }
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param stmt the PreparedStatement to be used for the import (will not be closed by this method)
     * @param batchSize the number of rows to be inserted in each batch (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible interval in milliseconds between each batch execution (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param columnTypeMap a map of column names to JDBC type handlers; values must already be compatible with their handlers. A column
     *        that is not in the map (or every column, if the map is {@code null} or empty) is bound by its value's runtime type
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if {@code dataset} or {@code stmt} is {@code null}, or {@code batchSize <= 0} or
     *         {@code batchIntervalInMillis < 0}, or a type-map key is not a dataset column or its mapped type is {@code null}
     * @throws SQLException if binding a row or adding or executing a batch fails
     * @deprecated use {@link #importFrom(Dataset)} instead: {@code importFrom(dataset).columnTypes(columnTypeMap).batchSize(batchSize).batchInterval(...).to(stmt)}.
     */
    @SuppressWarnings("rawtypes")
    @Deprecated
    public static int importData(final Dataset dataset, final PreparedStatement stmt, final int batchSize, final long batchIntervalInMillis,
            final Map<String, ? extends Type> columnTypeMap) throws IllegalArgumentException, SQLException {
        return importData(dataset, ACCEPT_ALL_DATASET_ROWS, stmt, batchSize, batchIntervalInMillis, columnTypeMap);
    }

    /**
     * Imports filtered data from a Dataset to a database table using the provided PreparedStatement with custom column type mapping and batch processing.
     * This method provides maximum control over the import process with filtering, type mapping, and batch configuration.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "age", "status"),
     *     new Object[][] {{"John", 25, "active"}, {"Jane", 30, "inactive"}});
     * Map<String, Type> columnTypes = new HashMap<>();
     * columnTypes.put("name", Type.of(String.class));
     * columnTypes.put("age", Type.of(Integer.class));
     * columnTypes.put("status", Type.of(String.class));
     * // Only import active users
     * Predicate<Object[]> filter = row -> "active".equals(row[2]);
     * try (PreparedStatement stmt = connection.prepareStatement("INSERT INTO active_users (name, age, status) VALUES (?, ?, ?)")) {
     *     int rowsImported = DataTransferUtil.importData(dataset, filter, stmt, 500, 50, columnTypes);
     * }
     * }</pre>
     *
     * <p>The insert SQL can be generated using:</p>
     * <pre>{@code
     * List<String> columnNameList = new ArrayList<>(dataset.columnNames());
     * String sql = PSC.insert(columnNameList).into(tableName).build().query();
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param filter a predicate to filter the rows; only rows returning {@code true} will be imported; must not be {@code null}
     * @param stmt the PreparedStatement to be used for the import (will not be closed by this method)
     * @param batchSize the number of rows to be inserted in each batch (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible interval in milliseconds between each batch execution (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param columnTypeMap a map of column names to JDBC type handlers; values must already be compatible with their handlers. A column
     *        that is not in the map (or every column, if the map is {@code null} or empty) is bound by its value's runtime type
     * @return the number of source rows submitted after filtering; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code dataset}, {@code filter}, or {@code stmt} is {@code null}, or {@code batchSize <= 0} or
     *         {@code batchIntervalInMillis < 0}, or a type-map key is not a dataset column or its mapped type is {@code null}
     * @throws SQLException if binding a row or adding or executing a batch fails
     * @deprecated use {@link #importFrom(Dataset)} instead: {@code importFrom(dataset).columnTypes(columnTypeMap).filter(filter).batchSize(batchSize).batchInterval(...).to(stmt)}.
     */
    @SuppressWarnings({ "rawtypes", "null" })
    @Deprecated
    public static int importData(final Dataset dataset, final Predicate<? super Object[]> filter, final PreparedStatement stmt, final int batchSize,
            final long batchIntervalInMillis, final Map<String, ? extends Type> columnTypeMap) throws IllegalArgumentException, SQLException {
        N.checkArgNotNull(dataset, cs.dataset);
        N.checkArgNotNull(filter, cs.filter);
        N.checkArgNotNull(stmt, cs.stmt);
        N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0, "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative",
                //NOSONAR
                batchSize, batchIntervalInMillis);

        checkImportColumnTypes(dataset, columnTypeMap);

        return importDataWithValidatedColumnTypes(dataset, filter, stmt, batchSize, batchIntervalInMillis, columnTypeMap);
    }

    @SuppressWarnings("rawtypes")
    private static int importDataWithValidatedColumnTypes(final Dataset dataset, final Predicate<? super Object[]> filter, final PreparedStatement stmt,
            final int batchSize, final long batchIntervalInMillis, final Map<String, ? extends Type> columnTypeMap) throws SQLException {
        final Throwables.BiConsumer<PreparedQuery, Object[], SQLException> parameterSetter;

        if (N.isEmpty(columnTypeMap)) {
            parameterSetter = (t, u) -> {
                for (int i = 0; i < u.length; i++) {
                    // Bind through the passed query (not the captured outer stmt) so the setter stays
                    // correct if it is ever reused against a different statement.
                    t.setObject(i + 1, u[i]);
                }
            };
        } else {
            final List<String> columnNameList = dataset.columnNames();
            final int columnCount = columnNameList.size();
            final Type<?>[] columnTypes = new Type<?>[columnCount];

            for (int i = 0; i < columnCount; i++) {
                // checkImportColumnTypes already rejected null mapped values, so a null result here simply means unmapped.
                columnTypes[i] = columnTypeMap.get(columnNameList.get(i));
            }

            parameterSetter = (t, u) -> {
                for (int i = 0; i < columnCount; i++) {
                    // Bind through the passed query (not the captured outer stmt) so the setter stays
                    // correct if it is ever reused against a different statement.
                    if (columnTypes[i] == null) {
                        // An unmapped column is bound by its value's runtime type, exactly as the map-less overloads
                        // bind it. The Object type would hand the raw value to PreparedStatement.setObject, which a
                        // driver may reject or store differently (e.g. an enum serialized as a Java object).
                        t.setObject(i + 1, u[i]);
                    } else {
                        // The caller supplies a handler compatible with this column's values. The
                        // dataset exposes a heterogeneous row as Object[], erasing that pairing.
                        @SuppressWarnings("unchecked")
                        final Type<Object> type = (Type<Object>) columnTypes[i];
                        t.setObject(i + 1, u[i], type);
                    }
                }
            };
        }

        // WHY importDatasetRows directly: callers already validated dataset, filter, stmt, batchSize, and batchIntervalInMillis.
        return importDatasetRows(dataset, filter, stmt, batchSize, batchIntervalInMillis, parameterSetter, null);
    }

    /**
     * Imports data from a Dataset to a database table using the provided PreparedStatement with a custom statement setter.
     * This method provides complete control over how values are set on the PreparedStatement.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "age"), new Object[][] {{"John", 25}, {"Jane", 30}});
     * Throwables.BiConsumer<? super PreparedQuery, ? super Object[], SQLException> setter = (query, row) -> {
     *     query.setString(1, (String) row[0]);
     *     query.setInt(2, (Integer) row[1]);
     *     query.setTimestamp(3, new Timestamp(System.currentTimeMillis()));
     * };
     * try (PreparedStatement stmt = connection.prepareStatement("INSERT INTO users (name, age, created_date) VALUES (?, ?, ?)")) {
     *     int rowsImported = DataTransferUtil.importData(dataset, stmt, setter);
     * }
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param stmt the PreparedStatement to be used for the import (will not be closed by this method)
     * @param parameterSetter a BiConsumer to set the parameters of the {@link PreparedQuery} for each row; must not be {@code null}
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code dataset}, {@code stmt}, or {@code parameterSetter} is {@code null}
     * @throws SQLException if binding a row, invoking {@code parameterSetter}, or adding or executing a batch fails
     */
    public static int importData(final Dataset dataset, final PreparedStatement stmt,
            final Throwables.BiConsumer<? super PreparedQuery, ? super Object[], SQLException> parameterSetter) throws IllegalArgumentException, SQLException {
        return importData(dataset, stmt, JdbcUtil.DEFAULT_BATCH_SIZE, 0, parameterSetter);
    }

    /**
     * Imports data from a Dataset to a database table using the provided PreparedStatement with a custom statement setter and batch processing.
     * This method combines custom parameter setting with configurable batch processing for optimal performance.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "age"), new Object[][] {{"John", 25}, {"Jane", 30}});
     * Throwables.BiConsumer<? super PreparedQuery, ? super Object[], SQLException> setter = (query, row) -> {
     *     query.setString(1, (String) row[0]);
     *     query.setInt(2, (Integer) row[1]);
     *     query.setTimestamp(3, new Timestamp(System.currentTimeMillis()));
     * };
     * try (PreparedStatement stmt = connection.prepareStatement("INSERT INTO users (name, age, created_date) VALUES (?, ?, ?)")) {
     *     int rowsImported = DataTransferUtil.importData(dataset, stmt, 1000, 100, setter);
     * }
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param stmt the PreparedStatement to be used for the import (will not be closed by this method)
     * @param batchSize the number of rows to be inserted in each batch (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible interval in milliseconds between each batch execution (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param parameterSetter a BiConsumer to set the parameters of the {@link PreparedQuery} for each row; must not be {@code null}
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code dataset}, {@code stmt}, or {@code parameterSetter} is {@code null}, or {@code batchSize <= 0}
     *         or {@code batchIntervalInMillis < 0}
     * @throws SQLException if binding a row, invoking {@code parameterSetter}, or adding or executing a batch fails
     * @deprecated use {@link #importFrom(Dataset)} instead: {@code importFrom(dataset).parameterSetter(parameterSetter).batchSize(batchSize).batchInterval(...).to(stmt)}.
     */
    @Deprecated
    public static int importData(final Dataset dataset, final PreparedStatement stmt, final int batchSize, final long batchIntervalInMillis,
            final Throwables.BiConsumer<? super PreparedQuery, ? super Object[], SQLException> parameterSetter) throws IllegalArgumentException, SQLException {
        return importData(dataset, ACCEPT_ALL_DATASET_ROWS, stmt, batchSize, batchIntervalInMillis, parameterSetter);
    }

    /**
     * Imports filtered data from a Dataset to a database table using the provided PreparedStatement with a custom statement setter and batch processing.
     * This method provides maximum flexibility with filtering, custom parameter setting, and batch configuration.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "age", "status"),
     *     new Object[][] {{"John", 25, "active"}, {"Jane", 30, "inactive"}});
     * // Only import active users
     * Predicate<Object[]> filter = row -> "active".equals(row[2]);
     * Throwables.BiConsumer<? super PreparedQuery, ? super Object[], SQLException> setter = (query, row) -> {
     *     query.setString(1, (String) row[0]);
     *     query.setInt(2, (Integer) row[1]);
     *     query.setTimestamp(3, new Timestamp(System.currentTimeMillis()));
     * };
     * try (PreparedStatement stmt = connection.prepareStatement("INSERT INTO active_users (name, age, last_login) VALUES (?, ?, ?)")) {
     *     int rowsImported = DataTransferUtil.importData(dataset, filter, stmt, 500, 0, setter);
     * }
     * }</pre>
     *
     * @param dataset the Dataset containing the data to be imported
     * @param filter a predicate to filter the rows; only rows returning {@code true} will be imported; must not be {@code null}
     * @param stmt the PreparedStatement to be used for the import (will not be closed by this method)
     * @param batchSize the number of rows to be inserted in each batch (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible interval in milliseconds between each batch execution (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param parameterSetter a BiConsumer to set the parameters of the {@link PreparedQuery} for each row; must not be {@code null}
     * @return the number of source rows submitted after filtering; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code dataset}, {@code filter}, {@code stmt}, or {@code parameterSetter} is {@code null}, or
     *         {@code batchSize <= 0} or {@code batchIntervalInMillis < 0}
     * @throws SQLException if binding a row, invoking {@code parameterSetter}, or adding or executing a batch fails
     * @deprecated use {@link #importFrom(Dataset)} instead: {@code importFrom(dataset).parameterSetter(parameterSetter).filter(filter).batchSize(batchSize).batchInterval(...).to(stmt)}.
     */
    @Deprecated
    public static int importData(final Dataset dataset, final Predicate<? super Object[]> filter, final PreparedStatement stmt, final int batchSize,
            final long batchIntervalInMillis, final Throwables.BiConsumer<? super PreparedQuery, ? super Object[], SQLException> parameterSetter)
            throws IllegalArgumentException, SQLException {
        N.checkArgNotNull(dataset, cs.dataset);
        N.checkArgNotNull(filter, cs.filter);
        N.checkArgNotNull(stmt, cs.stmt);
        N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0, "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative",
                batchSize, batchIntervalInMillis);
        N.checkArgNotNull(parameterSetter, cs.parameterSetter);

        return importDatasetRows(dataset, filter, stmt, batchSize, batchIntervalInMillis, parameterSetter, null);
    }

    /**
     * Reads each dataset row into one reusable array, passes it to {@code filter} and then to {@code parameterSetter},
     * and adds every accepted row to the statement's batch. Arguments have already been validated by the caller.
     *
     * @param dataset the source dataset
     * @param filter the non-null row filter, or {@link #ACCEPT_ALL_DATASET_ROWS} to accept every row
     * @param stmt the insert statement (not closed by this method)
     * @param batchSize the number of rows per batch, greater than 0
     * @param batchIntervalInMillis the pause between batches in milliseconds, {@code >= 0}
     * @param parameterSetter binds one row onto the statement
     * @param selectedColumnIndices {@code null} to read every column in dataset order; otherwise the only columns read,
     *        so {@code filter} and {@code parameterSetter} receive a row holding just those values in this order. Pass a
     *        projection only when neither callback is documented to receive the full row.
     * @return the number of source rows submitted after filtering
     * @throws SQLException if binding a row or adding or executing a batch fails; a pending batch is then cleared
     *         best-effort
     */
    private static int importDatasetRows(final Dataset dataset, final Predicate<? super Object[]> filter, final PreparedStatement stmt, final int batchSize,
            final long batchIntervalInMillis, final Throwables.BiConsumer<? super PreparedQuery, ? super Object[], SQLException> parameterSetter,
            final int[] selectedColumnIndices) throws SQLException {
        final int columnCount = selectedColumnIndices == null ? dataset.columnNames().size() : selectedColumnIndices.length;
        final int rowCount = dataset.size();
        final Object[] row = new Object[columnCount];
        final TransferBatch batch = new TransferBatch(stmt, batchSize, batchIntervalInMillis);

        JdbcUtil.logSafely(() -> logger.debug("Importing Dataset(rows={}, columns={}, batchSize={}, batchIntervalInMillis={})", rowCount, columnCount,
                batchSize, batchIntervalInMillis));

        try {
            for (int i = 0; i < rowCount; i++) {
                // Read by (row, column) instead of moveToRow + get(column): moving the cursor would change the caller's
                // Dataset state and let concurrent imports of one shared (e.g. frozen) Dataset read each other's rows.
                for (int j = 0; j < columnCount; j++) {
                    row[j] = dataset.get(i, selectedColumnIndices == null ? j : selectedColumnIndices[j]);
                }

                if (filter != ACCEPT_ALL_DATASET_ROWS && !filter.test(row)) {
                    continue;
                }

                parameterSetter.accept(batch.query, row);
                batch.add();
            }

            batch.finish();
        } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw) of a caller's callback
            batch.closeAfterFailure(e);
            throw e;
        }

        JdbcUtil.logSafely(() -> logger.info("Imported Dataset rows(imported={}, sourceRows={}, columns={})", batch.count, rowCount, columnCount));

        return (int) batch.count; // Bounded by Dataset.size().
    }

    /**
     * Imports data from an Iterator to the database using the specified DataSource and SQL insert statement.
     * This method uses default batch processing settings for optimal performance.
     *
     * <p>This method is ideal for importing data from collections, streams, or any other iterable source.
     * The statement setter is responsible for mapping each element from the iterator to the PreparedStatement parameters.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Import user data from a list
     * List<User> users = loadUsersFromFile();
     * DataSource dataSource = getDataSource();
     * String insertSql = "INSERT INTO users (id, name, email) VALUES (?, ?, ?)";
     *
     * long rowsImported = DataTransferUtil.importData(users.iterator(), dataSource, insertSql,
     *     (stmt, user) -> {
     *         stmt.setLong(1, user.getId());
     *         stmt.setString(2, user.getName());
     *         stmt.setString(3, user.getEmail());
     *     });
     *
     * System.out.println("Imported " + rowsImported + " users");
     * }</pre>
     *
     * @param <T> the iterator element type
     * @param iter the Iterator containing the data to be imported
     * @param targetDataSource the DataSource to obtain database connections from
     * @param insertSql the SQL insert statement with parameter placeholders ({@code ?})
     * @param parameterSetter a BiConsumer to map iterator elements to {@link PreparedQuery} parameters; must not be {@code null}
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code iter}, {@code targetDataSource}, or {@code parameterSetter} is {@code null},
     *         or {@code insertSql} is {@code null} or blank
     * @throws UncheckedSQLException if connection acquisition fails; connection acquisition follows
     *         {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
     * @throws SQLException if preparing the insert, binding a row, invoking {@code parameterSetter}, adding or executing a batch, or closing the
     *         prepared statement fails
     * @see LineIterator#of(File)
     * @see LineIterator#of(Reader)
     */
    public static <T> long importData(final Iterator<? extends T> iter, final javax.sql.DataSource targetDataSource, final String insertSql,
            final Throwables.BiConsumer<? super PreparedQuery, ? super T, SQLException> parameterSetter)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotNull(iter, cs.iter);
        N.checkArgNotNull(targetDataSource, cs.targetDataSource);
        N.checkArgNotBlank(insertSql, cs.insertSql);
        N.checkArgNotNull(parameterSetter, cs.parameterSetter);

        final Connection conn = JdbcUtil.getConnection(targetDataSource);
        Throwable primaryFailure = null;

        try {
            return JdbcFailures.useAndClose(JdbcUtil.prepareStatement(conn, insertSql),
                    stmt -> importData(iter, stmt, JdbcUtil.DEFAULT_BATCH_SIZE, 0, parameterSetter));
        } catch (final Throwable e) {
            primaryFailure = e;
            throw e;
        } finally {
            JdbcUtil.releaseConnectionAfter(conn, targetDataSource, primaryFailure);
        }
    }

    /**
     * Imports data from an Iterator to the database using the provided Connection with configurable batch processing.
     * This method provides more control over the import process compared to the DataSource variant.
     *
     * <p>This method allows fine-tuning of batch processing parameters for optimal performance based on
     * the specific use case and data volume.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Import large dataset with custom batch settings
     * Iterator<Product> products = loadProductsIterator();
     * Connection conn = dataSource.getConnection();
     * String insertSql = "INSERT INTO products (sku, name, price, stock) VALUES (?, ?, ?, ?)";
     *
     * try {
     *     long rowsImported = DataTransferUtil.importData(products, conn, insertSql,
     *         5000,  // larger batch size for better performance
     *         100,   // 100ms pause between batches to avoid overwhelming the DB
     *         (stmt, product) -> {
     *             stmt.setString(1, product.getSku());
     *             stmt.setString(2, product.getName());
     *             stmt.setBigDecimal(3, product.getPrice());
     *             stmt.setInt(4, product.getStock());
     *         });
     *
     *     System.out.println("Successfully imported " + rowsImported + " products");
     * } finally {
     *     conn.close();
     * }
     * }</pre>
     *
     * @param <T> the iterator element type
     * @param iter the Iterator containing the data to be imported
     * @param conn the Connection to the database (will not be closed by this method)
     * @param insertSql the SQL insert statement with parameter placeholders ({@code ?})
     * @param batchSize the number of rows to accumulate before executing a batch insert (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible pause duration in milliseconds between batch executions (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param parameterSetter a BiConsumer to map iterator elements to {@link PreparedQuery} parameters; must not be {@code null}
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if {@code iter} or {@code parameterSetter} is {@code null}, or {@code batchSize <= 0} or
     *         {@code batchIntervalInMillis < 0}, or {@code conn} is {@code null}, or {@code insertSql} is {@code null} or blank
     * @throws SQLException if preparing the insert, binding a row, invoking {@code parameterSetter}, adding or executing a batch, or closing the
     *         prepared statement fails
     * @see LineIterator#of(File)
     * @see LineIterator#of(Reader)
     * @deprecated use {@link #importFrom(Iterator)} instead: {@code importFrom(iter).parameterSetter(parameterSetter).batchSize(batchSize).batchInterval(...).to(conn, insertSql)}.
     */
    @Deprecated
    public static <T> long importData(final Iterator<? extends T> iter, final Connection conn, final String insertSql, final int batchSize,
            final long batchIntervalInMillis, final Throwables.BiConsumer<? super PreparedQuery, ? super T, SQLException> parameterSetter)
            throws IllegalArgumentException, SQLException {
        N.checkArgNotNull(iter, cs.iter);
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(insertSql, cs.insertSql);
        N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0, "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative",
                batchSize, batchIntervalInMillis);
        N.checkArgNotNull(parameterSetter, cs.parameterSetter);

        return JdbcFailures.useAndClose(JdbcUtil.prepareStatement(conn, insertSql),
                stmt -> importData(iter, stmt, batchSize, batchIntervalInMillis, parameterSetter));
    }

    /**
     * Imports data from an Iterator to the database using the provided PreparedStatement with configurable batch processing.
     * This is the lowest-level import method providing maximum control over the import process.
     *
     * <p>This method is useful when you need to reuse a PreparedStatement or have specific statement configuration requirements.
     * The PreparedStatement will not be closed by this method, allowing for reuse in subsequent operations.</p>
     *
     * <p>Performance tips:</p>
     * <ul>
     *   <li>Larger batch sizes generally improve performance but consume more memory</li>
     *   <li>Batch intervals can help prevent database overload during massive imports</li>
     *   <li>Consider the database's maximum packet size when setting batch size</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Import with transaction control and prepared statement reuse
     * Connection conn = dataSource.getConnection();
     * conn.setAutoCommit(false);
     *
     * PreparedStatement stmt = conn.prepareStatement(
     *     "INSERT INTO orders (order_id, customer_id, total, status) VALUES (?, ?, ?, ?)");
     *
     * try {
     *     // Import pending orders
     *     Iterator<Order> pendingOrders = getPendingOrders();
     *     long pending = DataTransferUtil.importData(pendingOrders, stmt, 1000, 0,
     *         (query, order) -> {
     *             query.setLong(1, order.getId());
     *             query.setLong(2, order.getCustomerId());
     *             query.setBigDecimal(3, order.getTotal());
     *             query.setString(4, "PENDING");
     *         });
     *
     *     // Reuse statement for completed orders
     *     Iterator<Order> completedOrders = getCompletedOrders();
     *     long completed = DataTransferUtil.importData(completedOrders, stmt, 1000, 0,
     *         (query, order) -> {
     *             query.setLong(1, order.getId());
     *             query.setLong(2, order.getCustomerId());
     *             query.setBigDecimal(3, order.getTotal());
     *             query.setString(4, "COMPLETED");
     *         });
     *
     *     conn.commit();
     *     System.out.println("Imported " + pending + " pending and " + completed + " completed orders");
     * } catch (Exception e) {
     *     conn.rollback();
     *     throw e;
     * } finally {
     *     stmt.close();
     *     conn.close();
     * }
     * }</pre>
     *
     * @param <T> the iterator element type
     * @param iter the Iterator containing the data to be imported
     * @param stmt the PreparedStatement to be used for the import (will not be closed)
     * @param batchSize the number of rows to accumulate before executing a batch insert (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible pause duration in milliseconds between batch executions (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param parameterSetter a BiConsumer to map iterator elements to {@link PreparedQuery} parameters; must not be {@code null}
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code iter}, {@code stmt}, or {@code parameterSetter} is {@code null}, or {@code batchSize <= 0} or
     *         {@code batchIntervalInMillis < 0}
     * @throws SQLException if binding a row, invoking {@code parameterSetter}, or adding or executing a batch fails
     * @see LineIterator#of(File)
     * @see LineIterator#of(Reader)
     * @deprecated use {@link #importFrom(Iterator)} instead: {@code importFrom(iter).parameterSetter(parameterSetter).batchSize(batchSize).batchInterval(...).to(stmt)}.
     */
    @Deprecated
    public static <T> long importData(final Iterator<? extends T> iter, final PreparedStatement stmt, final int batchSize, final long batchIntervalInMillis,
            final Throwables.BiConsumer<? super PreparedQuery, ? super T, SQLException> parameterSetter) throws IllegalArgumentException, SQLException {
        return importData(iter, null, stmt, batchSize, batchIntervalInMillis, parameterSetter);
    }

    /**
     * Internal core shared by the public {@code importData(Iterator, ...)} overloads and {@link RowImportBuilder}:
     * iterates {@code iter}, applies the optional {@code filter}, binds each surviving element via {@code parameterSetter}
     * and batches the inserts.
     *
     * @param <T> the iterator element type
     * @param iter the elements to import
     * @param filter an optional per-element filter; {@code null} imports every element
     * @param stmt the PreparedStatement (not closed here)
     * @param batchSize the batch size (must be {@code > 0})
     * @param batchIntervalInMillis the inter-batch pause (must be {@code >= 0})
     * @param parameterSetter binds each surviving element to the statement parameters
     * @return the number of rows imported
     * @throws IllegalArgumentException if any of {@code iter}, {@code stmt}, or {@code parameterSetter} is {@code null}, or {@code batchSize <= 0} or
     *         {@code batchIntervalInMillis < 0}
     * @throws SQLException if binding a row, invoking {@code parameterSetter}, or adding or executing a batch fails
     */
    private static <T> long importData(final Iterator<? extends T> iter, final Predicate<? super T> filter, final PreparedStatement stmt, final int batchSize,
            final long batchIntervalInMillis, final Throwables.BiConsumer<? super PreparedQuery, ? super T, SQLException> parameterSetter)
            throws IllegalArgumentException, SQLException {
        N.checkArgNotNull(iter, cs.iter);
        N.checkArgNotNull(stmt, cs.stmt);
        N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0, "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative",
                batchSize, batchIntervalInMillis);
        N.checkArgNotNull(parameterSetter, cs.parameterSetter);

        final TransferBatch batch = new TransferBatch(stmt, batchSize, batchIntervalInMillis);

        JdbcUtil.logSafely(() -> logger.debug("Importing iterator data(batchSize={}, batchIntervalInMillis={})", batchSize, batchIntervalInMillis));

        try {
            while (iter.hasNext()) {
                final T next = iter.next();

                if (filter != null && !filter.test(next)) {
                    continue;
                }

                parameterSetter.accept(batch.query, next);
                batch.add();
            }

            batch.finish();
        } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw) of a caller's callback
            batch.closeAfterFailure(e);
            throw e;
        }

        JdbcUtil.logSafely(() -> logger.info("Imported iterator data rows(imported={})", batch.count));

        return batch.count;
    }

    /**
     * Imports data from a CSV file to the database using the specified DataSource.
     * This method uses default batch processing settings.
     *
     * <p>The first record of the CSV file is treated as a header row and will be skipped during import.
     * The provided statement setter is responsible for parsing each CSV row value and binding it to
     * the appropriate {@link PreparedQuery} parameter.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Import customer data from CSV
     * File csvFile = new File("customers.csv");
     * DataSource dataSource = getDataSource();
     * String insertSql = "INSERT INTO customers (name, email, phone) VALUES (?, ?, ?)";
     *
     * long rowsImported = DataTransferUtil.importCsv(csvFile, dataSource, insertSql,
     *     (stmt, row) -> {
     *         stmt.setString(1, row[0]);   // name
     *         stmt.setString(2, row[1]);   // email
     *         stmt.setString(3, row[2]);   // phone
     *     });
     *
     * System.out.println("Imported " + rowsImported + " customers from CSV");
     * }</pre>
     *
     * @param file the CSV file containing the data to be imported
     * @param targetDataSource the DataSource to obtain database connections from
     * @param insertSql the SQL insert statement with parameter placeholders ({@code ?})
     * @param parameterSetter a BiConsumer to set {@link PreparedQuery} parameters from each CSV row's values; must not be {@code null}
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code file}, {@code targetDataSource}, or {@code parameterSetter} is {@code null}, or {@code file}
     *         is a directory, or a CSV row contains more fields than the header, or {@code insertSql} is {@code null} or blank
     * @throws UncheckedSQLException if connection acquisition fails; connection acquisition follows
     *         {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
     * @throws SQLException if preparing the insert, binding a row, invoking {@code parameterSetter}, adding or executing a batch, or closing the
     *         prepared statement fails
     * @throws UncheckedIOException if {@code file} cannot be opened for reading (for example it does not exist) or reading or closing its file reader
     *         fails
     * @throws ParsingException if the current {@link CsvUtil} parser cannot parse the header or a data row, for example because it contains an
     *         unterminated quoted field
     */
    public static long importCsv(final File file, final javax.sql.DataSource targetDataSource, final String insertSql,
            final Throwables.BiConsumer<? super PreparedQuery, ? super String[], SQLException> parameterSetter)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UncheckedIOException, ParsingException {
        N.checkArgNotNull(file, cs.file);
        N.checkArgument(!file.isDirectory(), "'file' must not be a directory: %s", file);
        N.checkArgNotNull(targetDataSource, cs.targetDataSource);
        N.checkArgNotBlank(insertSql, cs.insertSql);
        N.checkArgNotNull(parameterSetter, cs.parameterSetter);

        return importCsvFile(file, reader -> importCsv(reader, targetDataSource, insertSql, parameterSetter));
    }

    /**
     * Imports data from a CSV file to the database using the provided Connection with configurable batch processing.
     * This method provides control over batch size and processing intervals for optimal performance.
     *
     * <p>The first record of the CSV file is treated as a header row and will be skipped during import.</p>
     *
     * <p>This method is useful for importing large CSV files where you need to control memory usage
     * and database load through batch processing parameters.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Import large product catalog with optimized batch settings
     * File csvFile = new File("product_catalog.csv");
     * Connection conn = dataSource.getConnection();
     * String insertSql = "INSERT INTO products (sku, name, category, price) VALUES (?, ?, ?, ?)";
     *
     * try {
     *     long rowsImported = DataTransferUtil.importCsv(csvFile, conn, insertSql,
     *         2000,  // batch size
     *         50,    // 50ms pause between batches
     *         (stmt, row) -> {
     *             stmt.setString(1, row[0]);
     *             stmt.setString(2, row[1]);
     *             stmt.setString(3, row[2]);
     *             stmt.setBigDecimal(4, new BigDecimal(row[3]));
     *         });
     *
     *     System.out.println("Successfully imported " + rowsImported + " products");
     * } finally {
     *     conn.close();
     * }
     * }</pre>
     *
     * @param file the CSV file containing the data to be imported
     * @param conn the Connection to the database (will not be closed by this method)
     * @param insertSql the SQL insert statement with parameter placeholders ({@code ?})
     * @param batchSize the number of rows to accumulate before executing a batch insert (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible pause duration in milliseconds between batch executions (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param parameterSetter a BiConsumer to set {@link PreparedQuery} parameters from each CSV row's values; must not be {@code null}
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if {@code file} or {@code parameterSetter} is {@code null}, or {@code batchSize <= 0} or
     *         {@code batchIntervalInMillis < 0}, or {@code file} is a directory, or a CSV row contains more fields than the header, or {@code conn}
     *         is {@code null}, or {@code insertSql} is {@code null} or blank
     * @throws SQLException if preparing the insert, binding a row, invoking {@code parameterSetter}, adding or executing a batch, or closing the
     *         prepared statement fails
     * @throws UncheckedIOException if {@code file} cannot be opened for reading (for example it does not exist) or reading or closing its file reader
     *         fails
     * @throws ParsingException if the current {@link CsvUtil} parser cannot parse the header or a data row, for example because it contains an
     *         unterminated quoted field
     * @deprecated use {@link #importCsvFrom(File)} instead: {@code importCsvFrom(file).parameterSetter(parameterSetter).batchSize(batchSize).batchInterval(...).to(conn, insertSql)}.
     */
    @Deprecated
    public static long importCsv(final File file, final Connection conn, final String insertSql, final int batchSize, final long batchIntervalInMillis,
            final Throwables.BiConsumer<? super PreparedQuery, ? super String[], SQLException> parameterSetter)
            throws IllegalArgumentException, SQLException, UncheckedIOException, ParsingException {
        N.checkArgNotNull(file, cs.file);
        N.checkArgument(!file.isDirectory(), "'file' must not be a directory: %s", file);
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(insertSql, cs.insertSql);
        N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0, "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative",
                batchSize, batchIntervalInMillis);
        N.checkArgNotNull(parameterSetter, cs.parameterSetter);

        return importCsvFile(file, reader -> JdbcFailures.useAndClose(JdbcUtil.prepareStatement(conn, insertSql),
                stmt -> importCsv(reader, stmt, batchSize, batchIntervalInMillis, parameterSetter)));
    }

    /**
     * Imports data from a CSV file to the database using the provided PreparedStatement with default batch settings.
     * This method provides direct control over the PreparedStatement used for import.
     *
     * <p>The PreparedStatement will not be closed by this method, allowing for reuse in subsequent operations.
     * The first record of the CSV file is treated as headers and will be skipped.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Import with custom prepared statement configuration
     * File csvFile = new File("transactions.csv");
     * try (PreparedStatement stmt = conn.prepareStatement(
     *         "INSERT INTO transactions (account_id, amount, type, date) VALUES (?, ?, ?, ?)",
     *         Statement.RETURN_GENERATED_KEYS)) {
     *     long rowsImported = DataTransferUtil.importCsv(csvFile, stmt,
     *         (query, row) -> {
     *             query.setLong(1, Long.parseLong(row[0]));
     *             query.setBigDecimal(2, new BigDecimal(row[1]));
     *             query.setString(3, row[2]);
     *             query.setDate(4, Date.valueOf(row[3]));
     *         });
     *
     *     // Driver-dependent: these keys may describe only the final executed batch.
     *     try (ResultSet generatedKeys = stmt.getGeneratedKeys()) {
     *         while (generatedKeys.next()) {
     *             processGeneratedKey(generatedKeys.getObject(1));
     *         }
     *     }
     * }
     * }</pre>
     *
     * @param file the CSV file containing the data to be imported
     * @param stmt the PreparedStatement to be used for the import (will not be closed)
     * @param parameterSetter a BiConsumer to set {@link PreparedQuery} parameters from CSV row values; must not be {@code null}
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code file}, {@code stmt}, or {@code parameterSetter} is {@code null}, or {@code file} is a
     *         directory, or a CSV row contains more fields than the header
     * @throws UncheckedIOException if {@code file} cannot be opened for reading (for example it does not exist) or reading or closing its file reader
     *         fails
     * @throws ParsingException if the current {@link CsvUtil} parser cannot parse the header or a data row, for example because it contains an
     *         unterminated quoted field
     * @throws SQLException if binding a row, invoking {@code parameterSetter}, or adding or executing a batch fails
     */
    public static long importCsv(final File file, final PreparedStatement stmt,
            final Throwables.BiConsumer<? super PreparedQuery, ? super String[], SQLException> parameterSetter)
            throws IllegalArgumentException, UncheckedIOException, ParsingException, SQLException {
        return importCsv(file, stmt, JdbcUtil.DEFAULT_BATCH_SIZE, 0, parameterSetter);
    }

    /**
     * Imports data from a CSV file to the database using the provided PreparedStatement with configurable batch processing.
     * This method provides full control over the import process including batch size and processing intervals.
     *
     * <p>The first record of the CSV file is treated as a header row and will be skipped during import.</p>
     *
     * <p>This is useful for importing large CSV files where you need fine-grained control over
     * memory usage and database load through batch processing parameters.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Import large dataset with progress tracking
     * File csvFile = new File("large_dataset.csv");
     * AtomicLong processedRows = new AtomicLong(0);
     * try (PreparedStatement stmt = conn.prepareStatement(
     *         "INSERT INTO records (id, data, timestamp) VALUES (?, ?, ?)")) {
     *     long totalRows = DataTransferUtil.importCsv(csvFile, stmt, 5000, 100,
     *         (query, row) -> {
     *             query.setLong(1, Long.parseLong(row[0]));
     *             query.setString(2, row[1]);
     *             query.setTimestamp(3, Timestamp.valueOf(row[2]));
     *
     *             long processed = processedRows.incrementAndGet();
     *             if (processed % 10000 == 0) {
     *                 System.out.println("Processed " + processed + " rows...");
     *             }
     *         });
     *     System.out.println("Import completed. Total rows: " + totalRows);
     * }
     * }</pre>
     *
     * @param file the CSV file containing the data to be imported
     * @param stmt the PreparedStatement to be used for the import (will not be closed)
     * @param batchSize the number of rows to accumulate before executing a batch insert (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible pause duration in milliseconds between batch executions (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param parameterSetter a BiConsumer to set {@link PreparedQuery} parameters from CSV row values; must not be {@code null}
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code file}, {@code stmt}, or {@code parameterSetter} is {@code null}, or {@code batchSize <= 0} or
     *         {@code batchIntervalInMillis < 0}, or {@code file} is a directory, or a CSV row contains more fields than the header
     * @throws UncheckedIOException if {@code file} cannot be opened for reading (for example it does not exist) or reading or closing its file reader
     *         fails
     * @throws ParsingException if the current {@link CsvUtil} parser cannot parse the header or a data row, for example because it contains an
     *         unterminated quoted field
     * @throws SQLException if binding a row, invoking {@code parameterSetter}, or adding or executing a batch fails
     * @deprecated use {@link #importCsvFrom(File)} instead: {@code importCsvFrom(file).parameterSetter(parameterSetter).batchSize(batchSize).batchInterval(...).to(stmt)}.
     */
    @Deprecated
    public static long importCsv(final File file, final PreparedStatement stmt, final int batchSize, final long batchIntervalInMillis,
            final Throwables.BiConsumer<? super PreparedQuery, ? super String[], SQLException> parameterSetter)
            throws IllegalArgumentException, UncheckedIOException, ParsingException, SQLException {
        return importCsv(file, ACCEPT_ALL_CSV_ROWS, stmt, batchSize, batchIntervalInMillis, parameterSetter);
    }

    /**
     * Imports data from a CSV file to the database with row filtering capability.
     * This method allows selective import of CSV rows based on a filter predicate.
     *
     * <p>The first record of the CSV file is treated as a header row and will be skipped during import.
     * The filter predicate is applied to each subsequent CSV row (as a String array).
     * Only rows for which the filter returns {@code true} will be imported to the database.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Import only active users from CSV
     * File csvFile = new File("all_users.csv");
     * // Filter to import only users with "ACTIVE" status in the fourth column (array index 3)
     * Predicate<String[]> activeUsersFilter = row -> "ACTIVE".equals(row[3]);
     * try (PreparedStatement stmt = conn.prepareStatement(
     *         "INSERT INTO active_users (id, name, email, status) VALUES (?, ?, ?, ?)")) {
     *     long rowsImported = DataTransferUtil.importCsv(csvFile, activeUsersFilter, stmt, 1000, 0,
     *         (query, row) -> {
     *             query.setLong(1, Long.parseLong(row[0]));
     *             query.setString(2, row[1]);
     *             query.setString(3, row[2]);
     *             query.setString(4, row[3]);
     *         });
     *     System.out.println("Imported " + rowsImported + " active users");
     * }
     * }</pre>
     *
     * @param file the CSV file containing the data to be imported
     * @param filter a predicate to filter rows; only rows returning {@code true} will be imported; must not be {@code null}
     * @param stmt the PreparedStatement to be used for the import (will not be closed)
     * @param batchSize the number of rows to accumulate before executing a batch insert (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible pause duration in milliseconds between batch executions (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param parameterSetter a BiConsumer to set {@link PreparedQuery} parameters from CSV row values; must not be {@code null}
     * @return the number of source rows submitted after filtering; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code file}, {@code filter}, {@code stmt}, or {@code parameterSetter} is {@code null}, or
     *         {@code batchSize <= 0} or {@code batchIntervalInMillis < 0}, or {@code file} is a directory, or a CSV row contains more fields than the
     *         header
     * @throws UncheckedIOException if {@code file} cannot be opened for reading (for example it does not exist) or reading or closing its file reader
     *         fails
     * @throws ParsingException if the current {@link CsvUtil} parser cannot parse the header or a data row, for example because it contains an
     *         unterminated quoted field
     * @throws SQLException if binding a row, invoking {@code parameterSetter}, or adding or executing a batch fails
     * @deprecated use {@link #importCsvFrom(File)} instead: {@code importCsvFrom(file).filter(filter).parameterSetter(parameterSetter).batchSize(batchSize).batchInterval(...).to(stmt)}.
     */
    @Deprecated
    public static long importCsv(final File file, final Predicate<? super String[]> filter, final PreparedStatement stmt, final int batchSize,
            final long batchIntervalInMillis, final Throwables.BiConsumer<? super PreparedQuery, ? super String[], SQLException> parameterSetter)
            throws IllegalArgumentException, UncheckedIOException, ParsingException, SQLException {
        N.checkArgNotNull(file, cs.file);
        N.checkArgument(!file.isDirectory(), "'file' must not be a directory: %s", file);
        N.checkArgNotNull(filter, cs.filter);
        N.checkArgNotNull(stmt, cs.stmt);
        N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0, "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative",
                batchSize, batchIntervalInMillis);
        N.checkArgNotNull(parameterSetter, cs.parameterSetter);

        return importCsvFile(file, reader -> importCsv(reader, filter, stmt, batchSize, batchIntervalInMillis, parameterSetter));
    }

    /**
     * Imports data from a CSV Reader to the database using the specified DataSource.
     * This method is useful when the CSV data comes from a source other than a file.
     *
     * <p>The Reader can be from any source such as a network stream, string, or in-memory data.
     * The first record is treated as headers and will be skipped during import.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Import CSV data from a string
     * String csvData = "name,age,city\nJohn,25,NYC\nJane,30,LA\nBob,35,Chicago";
     * Reader reader = new StringReader(csvData);
     * DataSource dataSource = getDataSource();
     * String insertSql = "INSERT INTO people (name, age, city) VALUES (?, ?, ?)";
     *
     * long rowsImported = DataTransferUtil.importCsv(reader, dataSource, insertSql,
     *     (stmt, row) -> {
     *         stmt.setString(1, row[0]);
     *         stmt.setInt(2, Integer.parseInt(row[1]));
     *         stmt.setString(3, row[2]);
     *     });
     *
     * System.out.println("Imported " + rowsImported + " rows from CSV data");
     * }</pre>
     *
     * @param reader the Reader to read the CSV data from
     * @param targetDataSource the DataSource to obtain database connections from
     * @param insertSql the SQL insert statement with parameter placeholders ({@code ?})
     * @param parameterSetter a BiConsumer to set {@link PreparedQuery} parameters from each CSV row's values; must not be {@code null}
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code reader}, {@code targetDataSource}, or {@code parameterSetter} is {@code null}, or a CSV row
     *         contains more fields than the header, or {@code insertSql} is {@code null} or blank
     * @throws UncheckedSQLException if connection acquisition fails; connection acquisition follows
     *         {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
     * @throws SQLException if preparing the insert, binding a row, invoking {@code parameterSetter}, adding or executing a batch, or closing the
     *         prepared statement fails
     * @throws UncheckedIOException if reading CSV data from {@code reader} fails
     * @throws ParsingException if the current {@link CsvUtil} parser cannot parse the header or a data row, for example because it contains an
     *         unterminated quoted field
     */
    public static long importCsv(final Reader reader, final javax.sql.DataSource targetDataSource, final String insertSql,
            final Throwables.BiConsumer<? super PreparedQuery, ? super String[], SQLException> parameterSetter)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UncheckedIOException, ParsingException {
        N.checkArgNotNull(reader, cs.reader);
        N.checkArgNotNull(targetDataSource, cs.targetDataSource);
        N.checkArgNotBlank(insertSql, cs.insertSql);
        N.checkArgNotNull(parameterSetter, cs.parameterSetter);

        final Connection conn = JdbcUtil.getConnection(targetDataSource);
        Throwable primaryFailure = null;

        try {
            return JdbcFailures.useAndClose(JdbcUtil.prepareStatement(conn, insertSql), stmt -> importCsv(reader, stmt, parameterSetter));
        } catch (final Throwable e) {
            primaryFailure = e;
            throw e;
        } finally {
            JdbcUtil.releaseConnectionAfter(conn, targetDataSource, primaryFailure);
        }
    }

    /**
     * Imports data from a CSV Reader to the database using the provided PreparedStatement with default batch settings.
     * This method provides direct control over the PreparedStatement used for import.
     *
     * <p>The first record read from the Reader is treated as a header row and will be skipped during import.
     * The PreparedStatement will not be closed by this method, allowing for reuse.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Import CSV data from an HTTP response
     * URL url = new URL("https://example.com/data.csv");
     * try (Reader reader = new InputStreamReader(url.openStream());
     *      PreparedStatement stmt = conn.prepareStatement(
     *          "INSERT INTO data (col1, col2, col3) VALUES (?, ?, ?)")) {
     *     long rowsImported = DataTransferUtil.importCsv(reader, stmt,
     *         (query, row) -> {
     *             query.setString(1, row[0]);
     *             query.setString(2, row[1]);
     *             query.setString(3, row[2]);
     *         });
     *     System.out.println("Imported " + rowsImported + " rows from remote CSV");
     * }
     * }</pre>
     *
     * @param reader the Reader to read the CSV data from
     * @param stmt the PreparedStatement to be used for the import (will not be closed)
     * @param parameterSetter a BiConsumer to set {@link PreparedQuery} parameters from CSV row values; must not be {@code null}
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code reader}, {@code stmt}, or {@code parameterSetter} is {@code null}, or a CSV row contains more
     *         fields than the header
     * @throws UncheckedIOException if reading CSV data from {@code reader} fails
     * @throws ParsingException if the current {@link CsvUtil} parser cannot parse the header or a data row, for example because it contains an
     *         unterminated quoted field
     * @throws SQLException if binding a row, invoking {@code parameterSetter}, or adding or executing a batch fails
     */
    public static long importCsv(final Reader reader, final PreparedStatement stmt,
            final Throwables.BiConsumer<? super PreparedQuery, ? super String[], SQLException> parameterSetter)
            throws IllegalArgumentException, UncheckedIOException, ParsingException, SQLException {
        return importCsv(reader, stmt, JdbcUtil.DEFAULT_BATCH_SIZE, 0, parameterSetter);
    }

    /**
     * Imports data from a CSV Reader to the database using the provided PreparedStatement with configurable batch processing.
     * This method provides control over batch size and processing intervals.
     *
     * <p>The first record read from the Reader is treated as a header row and will be skipped during import.</p>
     *
     * <p>This method is useful for importing CSV data from various sources with optimized batch processing
     * for better performance and resource management.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Import large CSV data with batch optimization
     * long startTime = System.nanoTime();
     * try (Reader reader = new InputStreamReader(largeInputStream);
     *      PreparedStatement stmt = conn.prepareStatement(
     *          "INSERT INTO large_table (id, data, timestamp) VALUES (?, ?, ?)")) {
     *     long rowsImported = DataTransferUtil.importCsv(reader, stmt, 10000, 200,
     *         (query, row) -> {
     *             query.setLong(1, Long.parseLong(row[0]));
     *             query.setString(2, row[1]);
     *             query.setTimestamp(3, Timestamp.valueOf(row[2]));
     *         });
     *     long durationMillis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startTime);
     *     System.out.println("Imported " + rowsImported + " rows in " + durationMillis + "ms");
     * }
     * }</pre>
     *
     * @param reader the Reader to read the CSV data from
     * @param stmt the PreparedStatement to be used for the import (will not be closed)
     * @param batchSize the number of rows to accumulate before executing a batch insert (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible pause duration in milliseconds between batch executions (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param parameterSetter a BiConsumer to set {@link PreparedQuery} parameters from CSV row values; must not be {@code null}
     * @return the number of source rows submitted; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code reader}, {@code stmt}, or {@code parameterSetter} is {@code null}, or {@code batchSize <= 0}
     *         or {@code batchIntervalInMillis < 0}, or a CSV row contains more fields than the header
     * @throws UncheckedIOException if reading CSV data from {@code reader} fails
     * @throws ParsingException if the current {@link CsvUtil} parser cannot parse the header or a data row, for example because it contains an
     *         unterminated quoted field
     * @throws SQLException if binding a row, invoking {@code parameterSetter}, or adding or executing a batch fails
     * @deprecated use {@link #importCsvFrom(Reader)} instead: {@code importCsvFrom(reader).parameterSetter(parameterSetter).batchSize(batchSize).batchInterval(...).to(stmt)}.
     */
    @Deprecated
    public static long importCsv(final Reader reader, final PreparedStatement stmt, final int batchSize, final long batchIntervalInMillis,
            final Throwables.BiConsumer<? super PreparedQuery, ? super String[], SQLException> parameterSetter)
            throws IllegalArgumentException, UncheckedIOException, ParsingException, SQLException {
        return importCsv(reader, ACCEPT_ALL_CSV_ROWS, stmt, batchSize, batchIntervalInMillis, parameterSetter);
    }

    /**
     * Imports data from a CSV Reader to the database with row filtering capability and configurable batch processing.
     * This is the most comprehensive CSV import method providing full control over the import process.
     *
     * <p>The first record read from the Reader is treated as a header row and will be skipped during import.</p>
     *
     * <p>This method combines all import features:</p>
     * <ul>
     *   <li>Custom data source (Reader)</li>
     *   <li>Row filtering before import</li>
     *   <li>Configurable batch processing</li>
     *   <li>Custom value mapping</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Import CSV data with complex filtering and validation
     * // Complex filter: valid email, age >= 18, allowed countries
     * Set<String> allowedCountries = Set.of("US", "CA", "UK", "AU");
     * Predicate<String[]> complexFilter = row -> {
     *     // Validate email format (simple check)
     *     if (!row[1].contains("@")) return false;
     *
     *     // Check age >= 18
     *     try {
     *         if (Integer.parseInt(row[2]) < 18) return false;
     *     } catch (NumberFormatException e) {
     *         return false;
     *     }
     *
     *     // Check allowed countries
     *     return allowedCountries.contains(row[3]);
     * };
     *
     * try (Reader reader = new FileReader("user_data.csv");
     *      PreparedStatement stmt = conn.prepareStatement(
     *          "INSERT INTO users (id, email, age, country) VALUES (?, ?, ?, ?)")) {
     *     long rowsImported = DataTransferUtil.importCsv(reader, complexFilter, stmt, 2000, 0,
     *         (query, row) -> {
     *             query.setLong(1, Long.parseLong(row[0]));
     *             query.setString(2, row[1].toLowerCase());   // normalize email
     *             query.setInt(3, Integer.parseInt(row[2]));
     *             query.setString(4, row[3]);
     *         });
     *     System.out.println("Imported " + rowsImported + " valid users");
     * }
     * }</pre>
     *
     * @param reader the Reader to read the CSV data from
     * @param filter a predicate to filter rows; only rows returning {@code true} will be imported; must not be {@code null}
     * @param stmt the PreparedStatement to be used for the import (will not be closed)
     * @param batchSize the number of rows to accumulate before executing a batch insert (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible pause duration in milliseconds between batch executions (must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param parameterSetter a BiConsumer to set {@link PreparedQuery} parameters from CSV row values; must not be {@code null}
     * @return the number of source rows submitted after filtering; not the sum of JDBC update counts
     * @throws IllegalArgumentException if any of {@code reader}, {@code filter}, {@code stmt}, or {@code parameterSetter} is {@code null}, or
     *         {@code batchSize <= 0} or {@code batchIntervalInMillis < 0}, or a CSV row contains more fields than the header
     * @throws UncheckedIOException if reading CSV data from {@code reader} fails
     * @throws ParsingException if the current {@link CsvUtil} parser cannot parse the header or a data row, for example because it contains an
     *         unterminated quoted field
     * @throws SQLException if binding a row, invoking {@code parameterSetter}, or adding or executing a batch fails
     * @deprecated use {@link #importCsvFrom(Reader)} instead: {@code importCsvFrom(reader).filter(filter).parameterSetter(parameterSetter).batchSize(batchSize).batchInterval(...).to(stmt)}.
     */
    @Deprecated
    public static long importCsv(final Reader reader, final Predicate<? super String[]> filter, final PreparedStatement stmt, final int batchSize,
            final long batchIntervalInMillis, final Throwables.BiConsumer<? super PreparedQuery, ? super String[], SQLException> parameterSetter)
            throws IllegalArgumentException, UncheckedIOException, ParsingException, SQLException {
        N.checkArgNotNull(reader, cs.reader);
        N.checkArgNotNull(filter, cs.filter);
        N.checkArgNotNull(stmt, cs.stmt);
        N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0, "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative",
                batchSize, batchIntervalInMillis);
        N.checkArgNotNull(parameterSetter, cs.parameterSetter);

        final Function<String, String[]> headerParser = CsvUtil.getCurrentHeaderParser();
        final BiConsumer<String, String[]> lineParser = CsvUtil.getCurrentLineParser();
        final CsvRecordReader records = new CsvRecordReader(reader);
        final TransferBatch batch = new TransferBatch(stmt, batchSize, batchIntervalInMillis);

        JdbcUtil.logSafely(() -> logger.debug("Importing CSV data(batchSize={}, batchIntervalInMillis={})", batchSize, batchIntervalInMillis));

        try {
            final String[] titles = readCsvHeader(records, headerParser);

            if (titles == null) {
                batch.finish();
                JdbcUtil.logSafely(() -> logger.info("Imported CSV data rows(imported=0, columns=0)"));
                return 0;
            }

            final int columnCount = titles.length;
            final String[] output = new String[columnCount];
            String line;

            while ((line = nextCsvRecord(records, lineParser)) != null) {
                parseCsvRow(lineParser, line, output);

                if (filter == ACCEPT_ALL_CSV_ROWS || filter.test(output)) {
                    parameterSetter.accept(batch.query, output);
                    batch.add();
                }

                N.fill(output, null);
            }

            batch.finish();
            JdbcUtil.logSafely(() -> logger.info("Imported CSV data rows(imported={}, columns={})", batch.count, columnCount));
        } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception (Kotlin, sneaky throw) of a caller's callback
            // Only read failures are wrapped. A callback's undeclared IOException stays as is.
            batch.closeAfterFailure(e);
            throw e;
        }

        return batch.count;
    }

    /**
     * Opens a CSV file for import, reporting an open failure with the {@link UncheckedIOException} type declared by the
     * {@code importCsv} methods. It does not validate {@code file}: the callers reject a {@code null} file and a directory
     * with {@link IllegalArgumentException} before calling it.
     *
     * @param file the CSV file to open, not {@code null}
     * @return a reader over the file, to be closed by the caller
     * @throws UncheckedIOException if {@code file} cannot be opened for reading, for example because it does not exist
     */
    private static Reader newCsvFileReader(final File file) throws UncheckedIOException {
        try {
            return IOUtil.newFileReader(file);
        } catch (final com.landawn.abacus.exception.UncheckedIOException e) {
            // IOUtil throws abacus-common's UncheckedIOException, which does not extend java.io.UncheckedIOException,
            // so translate it to the type documented (and used for read failures) by the importCsv methods.
            throw toJavaIoUncheckedIOException(e);
        }
    }

    /**
     * Opens {@code file}, imports it with {@code importer} and closes it. Only opening or closing the file reports an
     * {@link IOException} as {@link UncheckedIOException} (reading it already does, in {@code importCsv}); an
     * {@code IOException} thrown without being declared by {@code importer} (a Kotlin or sneaky-throwing parameter setter, or
     * a JDBC call) propagates as itself, as it does for the {@code Reader} overloads. A close failure after a failed import
     * is suppressed on that failure.
     *
     * @param file the CSV file to import, not {@code null} and not a directory
     * @param importer imports the CSV data read from the opened file; it must not close the reader
     * @return the result of {@code importer}
     * @throws SQLException if {@code importer} fails with it
     * @throws UncheckedIOException if {@code file} cannot be opened or closed, or {@code importer} fails reading it
     */
    private static long importCsvFile(final File file, final Throwables.ToLongFunction<? super Reader, SQLException> importer)
            throws SQLException, UncheckedIOException {
        final Reader reader = newCsvFileReader(file);
        Throwable primaryFailure = null;

        try {
            return importer.applyAsLong(reader);
        } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception of a caller's callback, kept as is
            primaryFailure = e;
            throw e;
        } finally {
            closeCsvFileReader(reader, primaryFailure);
        }
    }

    /**
     * Closes the reader of a CSV file opened by {@link #importCsvFile(File, Throwables.ToLongFunction)}, as a
     * try-with-resources statement would: a close failure (of any kind, also an undeclared checked exception) is suppressed on
     * {@code primaryFailure} if there is one, unless it is {@code primaryFailure} itself; a suppressed {@link InterruptedException}
     * re-sets the thread's interrupt flag. Without a {@code primaryFailure}, an {@code IOException} is wrapped and any other
     * close failure propagates as itself.
     *
     * @param reader the reader to close
     * @param primaryFailure the failure of the import, or {@code null} if it completed normally
     * @throws UncheckedIOException if closing fails with an {@code IOException} and there is no {@code primaryFailure}
     */
    private static void closeCsvFileReader(final Reader reader, final Throwable primaryFailure) throws UncheckedIOException {
        try {
            reader.close();
        } catch (final Throwable e) { //NOSONAR - also an undeclared checked exception, which must not replace primaryFailure
            if (primaryFailure == null) {
                if (e instanceof final IOException ioe) {
                    throw new UncheckedIOException(ioe);
                }

                throw JdbcFailures.rethrow(e);
            } else {
                // WHY Throwable: catching only IOException, RuntimeException and Error let an undeclared checked exception of
                // close() replace the import's failure, which the try-with-resources statement this replaces did not; adding
                // primaryFailure to itself (a reader rethrowing the failure it reported) threw IllegalArgumentException instead.
                JdbcFailures.addSuppressed(primaryFailure, e);
            }
        }
    }

    /**
     * Translates abacus-common's {@code UncheckedIOException}, which does not extend {@link UncheckedIOException}, to the type
     * declared by the CSV methods, keeping its cause and the failures suppressed on it.
     *
     * @param e the exception to translate
     * @return a {@code java.io.UncheckedIOException} with the same {@code IOException} cause
     */
    private static UncheckedIOException toJavaIoUncheckedIOException(final com.landawn.abacus.exception.UncheckedIOException e) {
        final IOException cause = e.getCause();

        if (cause == null) {
            // e stays in the cause chain, together with what is suppressed on it.
            return new UncheckedIOException(new IOException(e));
        }

        final UncheckedIOException result = new UncheckedIOException(cause);

        // WHY: e is dropped from the chain, and the failures suppressed on it were lost with it: abacus-common attaches cleanup
        // failures (for example of releasing the buffer a collection value was written to) to its exception before throwing it.
        // Those it copied from the cause when it was created are still found on the cause and are not repeated.
        final Throwable[] suppressedOnCause = cause.getSuppressed();

        for (final Throwable suppressed : e.getSuppressed()) {
            boolean keptByCause = suppressed == cause;

            for (int i = 0; !keptByCause && i < suppressedOnCause.length; i++) {
                keptByCause = suppressedOnCause[i] == suppressed;
            }

            if (!keptByCause) {
                result.addSuppressed(suppressed);
            }
        }

        return result;
    }

    /**
     * Parses one CSV data record into {@code output}, converting a field-count overflow into an
     * {@link IllegalArgumentException}.
     *
     * @param lineParser the CSV line parser that tokenizes {@code line} into {@code output}
     * @param line the raw CSV record to parse; it may contain line breaks inside quoted fields
     * @param output the array receiving the parsed column values; sized to the header's column count
     * @throws IllegalArgumentException if the line contains more fields than the header has columns
     * @throws ParsingException if {@code lineParser} cannot parse {@code line}, for example because it contains an unterminated quoted field
     */
    private static void parseCsvRow(final BiConsumer<String, String[]> lineParser, final String line, final String[] output)
            throws IllegalArgumentException, ParsingException {
        try {
            lineParser.accept(line, output);
        } catch (final IndexOutOfBoundsException e) {
            throw new IllegalArgumentException("CSV data row has more fields than the header's " + output.length + " column(s): " + csvRecordPreview(line), e);
        }
    }

    // Keep malformed input from being duplicated in full in exception messages and logs.
    private static String csvRecordPreview(final CharSequence record) {
        final int limit = 256;
        return record.length() > limit ? record.subSequence(0, limit) + "..." : record.toString();
    }

    private static String[] readCsvHeader(final CsvRecordReader records, final Function<String, String[]> headerParser) throws UncheckedIOException {
        final String[] rawHeader;

        try {
            if (headerParser == CsvUtil.CSV_HEADER_PARSER) {
                // The shared reader recognizes the default parser by identity and preserves quoted line breaks.
                return records.readHeader(headerParser);
            }

            // A custom parser receives one physical line without the BOM. Invoke it outside the I/O catch so
            // its failures propagate unchanged and a null result can be distinguished from an empty source.
            rawHeader = records.readHeader(line -> new String[] { line });
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }

        if (rawHeader == null) {
            return null;
        }

        final String[] titles = headerParser.apply(rawHeader[0]);

        if (titles == null) {
            throw new ParsingException("CSV header parser returned null for header: " + csvRecordPreview(rawHeader[0]));
        }

        return titles;
    }

    private static String nextCsvRecord(final CsvRecordReader records, final BiConsumer<String, String[]> lineParser) throws UncheckedIOException {
        try {
            // Keep parsing separate. parseRecordInto reports extra columns as ParsingException and embeds
            // the entire record, whereas importCsv reports IllegalArgumentException with a bounded preview.
            return records.nextRecordText(lineParser);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Exports data from the database to a CSV file using the specified DataSource and SQL query.
     * This method executes the query and writes all results to the specified file.
     *
     * <p>The output CSV file will include a header row with column names from the query result.
     * Each value in the CSV will be properly quoted and escaped according to CSV standards.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Export all active users to CSV
     * DataSource dataSource = getDataSource();
     * String query = "SELECT id, name, email, registration_date FROM users WHERE active = true";
     * File outputFile = new File("active_users.csv");
     *
     * long rowsExported = DataTransferUtil.exportCsv(dataSource, query, outputFile);
     * System.out.println("Exported " + rowsExported + " active users to " + outputFile);
     * }</pre>
     *
     * @param sourceDataSource the DataSource to obtain database connections from
     * @param selectSql the SQL query to execute for retrieving data; it must not contain bind parameters (named or positional), because no parameters are bound.
     *        Bind parameters are found as abacus-query's {@code ParsedSql} lexes the SQL, which ends an Oracle q-quoted literal at its first apostrophe:
     *        a {@code ?} or {@code :name} after an apostrophe inside one (as in {@code q'[it's ?]'}) is taken for a bind parameter, so use a regular
     *        literal ({@code 'it''s ?'}) or a bind-free expression there
     * @param output the File to write the CSV data to (created if it doesn't exist; an existing file is truncated; its parent directory must already exist)
     * @return the total number of rows exported to the CSV file
     * @throws IllegalArgumentException if {@code sourceDataSource} is {@code null}, or if {@code selectSql} is {@code null} or blank,
     *         contains bind parameters, or cannot be parsed (for example it mixes parameter styles), or if {@code output} is {@code null} or a
     *         directory, or if database metadata reports a null or blank product name
     * @throws UncheckedSQLException if connection acquisition fails, or if reading database metadata fails; connection acquisition follows
     *         {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
     * @throws SQLException if preparing or executing the SELECT, reading result-set metadata or rows, configuring fetch settings, or closing owned
     *         JDBC resources fails
     * @throws UncheckedIOException if {@code output} cannot be created or opened for writing, or writing, flushing, or closing its file writer fails;
     *         also if reading or formatting a column value fails with abacus-common's {@link com.landawn.abacus.exception.UncheckedIOException}
     *         (for example in a custom {@code Type} or row source), rethrown as this exception
     */
    public static long exportCsv(final javax.sql.DataSource sourceDataSource, final String selectSql, final File output)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UncheckedIOException {
        N.checkArgNotNull(sourceDataSource, cs.sourceDataSource);
        N.checkArgNotBlank(selectSql, cs.selectSql);
        N.checkArgNotNull(output, cs.output);
        N.checkArgument(!output.isDirectory(), "'output' must not be a directory: %s", output);
        // Reject parameterized or unparsable SQL before acquiring a connection; the delegate reuses the cached parse.
        final ParsedSql sql = ParsedSql.parse(selectSql);
        N.checkArgument(sql.parameterCount() == 0, "'selectSql' must not contain parameter placeholders: %s", selectSql);

        final Connection conn = JdbcUtil.getConnection(sourceDataSource);
        Throwable primaryFailure = null;

        try {
            return exportCsv(conn, selectSql, output);
        } catch (final Throwable e) {
            primaryFailure = e;
            throw e;
        } finally {
            JdbcUtil.releaseConnectionAfter(conn, sourceDataSource, primaryFailure);
        }
    }

    /**
     * Exports data from the database to a CSV file using the provided Connection and SQL query.
     * This method provides direct control over the database connection used for export.
     *
     * <p>The query is executed with optimal settings for large result sets, including
     * forward-only, read-only cursor and appropriate fetch size for better performance.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Export data with transaction isolation
     * Connection conn = dataSource.getConnection();
     * conn.setTransactionIsolation(Connection.TRANSACTION_READ_UNCOMMITTED);
     *
     * try {
     *     String query = "SELECT * FROM large_table WHERE created_date >= '2023-01-01'";
     *     File outputFile = new File("export_2023.csv");
     *
     *     long rowsExported = DataTransferUtil.exportCsv(conn, query, outputFile);
     *     System.out.println("Successfully exported " + rowsExported + " rows");
     * } finally {
     *     conn.close();
     * }
     * }</pre>
     *
     * @param conn the Connection to the database (will not be closed by this method)
     * @param selectSql the SQL query to execute for retrieving data; it must not contain bind parameters (named or positional), because no parameters are bound.
     *        Bind parameters are found as abacus-query's {@code ParsedSql} lexes the SQL, which ends an Oracle q-quoted literal at its first apostrophe:
     *        a {@code ?} or {@code :name} after an apostrophe inside one (as in {@code q'[it's ?]'}) is taken for a bind parameter, so use a regular
     *        literal ({@code 'it''s ?'}) or a bind-free expression there
     * @param output the File to write the CSV data to (created if it doesn't exist; an existing file is truncated; its parent directory must already exist)
     * @return the total number of rows exported to the CSV file
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or {@code selectSql} is {@code null} or blank, contains bind
     *         parameters, or cannot be parsed (for example it mixes parameter styles), or if {@code output} is {@code null} or a directory, or if
     *         database metadata reports a {@code null} or blank product name
     * @throws SQLException if preparing or executing the SELECT, reading result-set metadata or rows, configuring fetch settings, or closing owned
     *         JDBC resources fails
     * @throws UncheckedSQLException if the database product metadata lookup fails.
     * @throws UncheckedIOException if {@code output} cannot be created or opened for writing, or writing, flushing, or closing its file writer fails;
     *         also if reading or formatting a column value fails with abacus-common's {@link com.landawn.abacus.exception.UncheckedIOException}
     *         (for example in a custom {@code Type} or row source), rethrown as this exception
     */
    public static long exportCsv(final Connection conn, final String selectSql, final File output)
            throws IllegalArgumentException, SQLException, UncheckedSQLException, UncheckedIOException {
        return exportCsv(conn, selectSql, null, output);
    }

    /**
     * Exports selected columns from the database to a CSV file using the provided Connection and SQL query.
     * This method allows you to specify which columns from the query result should be included in the CSV.
     *
     * <p>Only the specified columns will be written to the CSV file, in the order they appear in the result set.
     * This is useful when you want to exclude sensitive or unnecessary columns from the export.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Export only specific columns from a query result
     * Connection conn = dataSource.getConnection();
     * String query = "SELECT id, name, email, ssn, salary, department FROM employees";
     * File outputFile = new File("employee_list.csv");
     *
     * // Only export non-sensitive columns
     * Set<String> columnsToExport = Set.of("id", "name", "department");
     *
     * try {
     *     long rowsExported = DataTransferUtil.exportCsv(conn, query, columnsToExport, outputFile);
     *     System.out.println("Exported " + rowsExported + " employees (filtered columns)");
     * } finally {
     *     conn.close();
     * }
     * }</pre>
     *
     * @param conn the Connection to the database (will not be closed by this method)
     * @param selectSql the SQL query to execute for retrieving data; it must not contain bind parameters (named or positional), because no parameters are bound.
     *        Bind parameters are found as abacus-query's {@code ParsedSql} lexes the SQL, which ends an Oracle q-quoted literal at its first apostrophe:
     *        a {@code ?} or {@code :name} after an apostrophe inside one (as in {@code q'[it's ?]'}) is taken for a bind parameter, so use a regular
     *        literal ({@code 'it''s ?'}) or a bind-free expression there
     * @param columnNames case-sensitive labels to export in result order, selecting the first occurrence of each requested label.
     *        A {@code null} or empty selection exports all columns, including duplicate labels
     * @param output the File to write the CSV data to (created if it doesn't exist; an existing file is truncated; its parent directory must already exist)
     * @return the total number of rows exported to the CSV file
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or {@code selectSql} is {@code null} or blank, contains bind
     *         parameters, or cannot be parsed (for example it mixes parameter styles), or if {@code output} is {@code null} or a directory, or if
     *         any specified column name is {@code null} or not found in the query result, or if database metadata reports a {@code null} or blank
     *         product name
     * @throws SQLException if preparing or executing the SELECT, reading result-set metadata or rows, configuring fetch settings, or closing owned
     *         JDBC resources fails
     * @throws UncheckedSQLException if the database product metadata lookup fails.
     * @throws UncheckedIOException if {@code output} cannot be created or opened for writing, or writing, flushing, or closing its file writer fails;
     *         also if reading or formatting a column value fails with abacus-common's {@link com.landawn.abacus.exception.UncheckedIOException}
     *         (for example in a custom {@code Type} or row source), rethrown as this exception
     * @deprecated use {@link #exportCsvFrom(Connection, String)} instead: {@code exportCsvFrom(conn, selectSql).columns(columnNames).to(output)}.
     */
    @Deprecated
    public static long exportCsv(final Connection conn, final String selectSql, final Collection<String> columnNames, final File output)
            throws IllegalArgumentException, SQLException, UncheckedSQLException, UncheckedIOException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(selectSql, cs.selectSql);
        N.checkArgNotNull(output, cs.output);
        N.checkArgument(!output.isDirectory(), "'output' must not be a directory: %s", output);

        final ParsedSql sql = ParsedSql.parse(selectSql);
        N.checkArgument(sql.parameterCount() == 0, "'selectSql' must not contain parameter placeholders: %s", selectSql);
        // Reject a null label before preparing or executing the SELECT.
        checkNoNullColumnNames(columnNames);

        return exportFromConnection(conn, sql, rs -> exportCsv(rs, columnNames, output));
    }

    /**
     * Exports data from the database to a CSV file using the provided PreparedStatement.
     * This method executes the statement and writes all results to the specified file.
     *
     * <p>This method is useful when you need to set parameters on the statement before execution
     * or when you want to reuse a prepared statement for multiple exports. Parameter clearing is attempted after
     * execution, except for {@link java.sql.CallableStatement}; bind parameters again before reusing the statement.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Export data with parameterized query
     * try (PreparedStatement stmt = conn.prepareStatement(
     *         "SELECT * FROM orders WHERE order_date BETWEEN ? AND ? AND status = ?")) {
     *     stmt.setDate(1, Date.valueOf("2023-01-01"));
     *     stmt.setDate(2, Date.valueOf("2023-12-31"));
     *     stmt.setString(3, "COMPLETED");
     *
     *     File outputFile = new File("completed_orders_2023.csv");
     *     long rowsExported = DataTransferUtil.exportCsv(stmt, outputFile);
     *     System.out.println("Exported " + rowsExported + " completed orders for 2023");
     * }
     * }</pre>
     *
     * @param stmt the PreparedStatement to execute (will not be closed by this method)
     * @param output the File to write the CSV data to (created if it doesn't exist; an existing file is truncated; its parent directory must already exist)
     * @return the total number of rows exported to the CSV file
     * @throws IllegalArgumentException if {@code stmt} is {@code null}, or {@code output} is {@code null} or a directory
     * @throws SQLException if executing the supplied statement, reading result-set metadata, advancing the cursor, extracting a column value, or
     *         closing the result set it opens fails
     * @throws UncheckedIOException if {@code output} cannot be created or opened for writing, or writing, flushing, or closing its file writer fails;
     *         also if reading or formatting a column value fails with abacus-common's {@link com.landawn.abacus.exception.UncheckedIOException}
     *         (for example in a custom {@code Type} or row source), rethrown as this exception
     */
    public static long exportCsv(final PreparedStatement stmt, final File output) throws IllegalArgumentException, SQLException, UncheckedIOException {
        return exportCsv(stmt, null, output);
    }

    /**
     * Exports selected columns from the database to a CSV file using the provided PreparedStatement.
     * This method executes the statement and writes only the specified columns to the file.
     *
     * <p>This method combines the flexibility of prepared statements with column filtering,
     * allowing precise control over what data is exported. Parameter clearing is attempted after execution, except for
     * {@link java.sql.CallableStatement}; bind parameters again before reusing the statement.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Export filtered data with specific columns
     * try (PreparedStatement stmt = conn.prepareStatement(
     *         "SELECT u.id, u.name, u.email, u.country, p.avatar_url " +
     *         "FROM users u JOIN profiles p ON u.id = p.user_id WHERE u.country = ?")) {
     *     stmt.setString(1, "US");
     *
     *     // Only export user information, not profile data
     *     Set<String> userColumns = Set.of("id", "name", "email", "country");
     *     File outputFile = new File("us_users.csv");
     *
     *     long rowsExported = DataTransferUtil.exportCsv(stmt, userColumns, outputFile);
     *     System.out.println("Exported " + rowsExported + " US users");
     * }
     * }</pre>
     *
     * @param stmt the PreparedStatement to execute (will not be closed by this method)
     * @param columnNames case-sensitive labels to export in result order, selecting the first occurrence of each requested label.
     *        A {@code null} or empty selection exports all columns, including duplicate labels
     * @param output the File to write the CSV data to (created if it doesn't exist; an existing file is truncated; its parent directory must already exist)
     * @return the total number of rows exported to the CSV file
     * @throws IllegalArgumentException if {@code stmt} is {@code null}, or {@code output} is {@code null} or a directory, or if any specified
     *         column name is {@code null} (checked before the statement is executed) or not found in the query result
     * @throws SQLException if executing the supplied statement, reading result-set metadata, advancing the cursor, extracting a column value, or
     *         closing the result set it opens fails
     * @throws UncheckedIOException if {@code output} cannot be created or opened for writing, or writing, flushing, or closing its file writer fails;
     *         also if reading or formatting a column value fails with abacus-common's {@link com.landawn.abacus.exception.UncheckedIOException}
     *         (for example in a custom {@code Type} or row source), rethrown as this exception
     * @deprecated use {@link #exportCsvFrom(PreparedStatement)} instead: {@code exportCsvFrom(stmt).columns(columnNames).to(output)}.
     */
    @Deprecated
    public static long exportCsv(final PreparedStatement stmt, final Collection<String> columnNames, final File output)
            throws IllegalArgumentException, SQLException, UncheckedIOException {
        N.checkArgNotNull(stmt, cs.stmt);
        N.checkArgNotNull(output, cs.output);
        N.checkArgument(!output.isDirectory(), "'output' must not be a directory: %s", output);
        // WHY: reject a null column name before executing the caller's statement, not after.
        checkNoNullColumnNames(columnNames);

        return JdbcFailures.useAndClose(JdbcUtil.executeQuery(stmt), rs -> exportCsv(rs, columnNames, output));
    }

    /**
     * Exports data from a ResultSet to a CSV file.
     * This method writes all columns from each row following the ResultSet's current cursor position to the file.
     *
     * <p>This overload accepts a ResultSet directly, useful when you already have a ResultSet
     * from a complex operation or need fine-grained control over the export process.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Export from a scrollable ResultSet with preprocessing
     * try (Statement stmt = conn.createStatement(
     *         ResultSet.TYPE_SCROLL_INSENSITIVE,
     *         ResultSet.CONCUR_READ_ONLY);
     *      ResultSet rs = stmt.executeQuery("SELECT * FROM products")) {
     *     rs.absolute(100); // position on row 100; export begins with row 101
     *
     *     File outputFile = new File("products_from_101.csv");
     *     long rowsExported = DataTransferUtil.exportCsv(rs, outputFile);
     *
     *     System.out.println("Exported " + rowsExported + " products (skipped first 100)");
     * }
     * }</pre>
     *
     * @param rs the ResultSet containing the data to export (will not be closed by this method)
     * @param output the File to write the CSV data to (created if it doesn't exist; an existing file is truncated; its parent directory must already exist)
     * @return the total number of rows exported to the CSV file
     * @throws IllegalArgumentException if {@code rs} is {@code null}, or {@code output} is {@code null} or a directory
     * @throws SQLException if reading result-set metadata, advancing the cursor, or extracting a column value fails
     * @throws UncheckedIOException if {@code output} cannot be created or opened for writing, or writing, flushing, or closing its file writer fails;
     *         also if reading or formatting a column value fails with abacus-common's {@link com.landawn.abacus.exception.UncheckedIOException}
     *         (for example in a custom {@code Type} or row source), rethrown as this exception
     */
    public static long exportCsv(final ResultSet rs, final File output) throws IllegalArgumentException, SQLException, UncheckedIOException {
        return exportCsv(rs, null, output);
    }

    /**
     * Exports selected columns from a ResultSet to a CSV file.
     * This method writes only the specified columns from the ResultSet to the file.
     *
     * <p>Column names are case-sensitive and must match exactly with the column labels in the ResultSet.
     * If a specified column is not found in the ResultSet, an IllegalArgumentException will be thrown.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Export specific columns from a complex join result
     * try (Statement stmt = conn.createStatement();
     *      ResultSet rs = stmt.executeQuery(
     *          "SELECT o.id AS order_id, o.order_date, c.name AS customer_name, " +
     *          "o.total, p.name AS product_name FROM orders o " +
     *          "JOIN customers c ON o.customer_id = c.id " +
     *          "JOIN products p ON o.product_id = p.id")) {
     *     // Only export order and customer data, not product details
     *     Set<String> exportColumns = Set.of("order_id", "order_date", "customer_name", "total");
     *     File outputFile = new File("order_summary.csv");
     *
     *     long rowsExported = DataTransferUtil.exportCsv(rs, exportColumns, outputFile);
     *     System.out.println("Exported " + rowsExported + " order summaries");
     * }
     * }</pre>
     *
     * @param rs the ResultSet containing the data to export (will not be closed by this method)
     * @param columnNames case-sensitive labels to export in result order, selecting the first occurrence of each requested label.
     *        A {@code null} or empty selection exports all columns, including duplicate labels
     * @param output the File to write the CSV data to (created if it doesn't exist; an existing file is truncated; its parent directory must already exist)
     * @return the total number of rows exported to the CSV file
     * @throws IllegalArgumentException if {@code rs} is {@code null}, or {@code output} is {@code null} or a directory, or if any specified
     *         column name is {@code null} or not found in the ResultSet
     * @throws SQLException if reading result-set metadata, advancing the cursor, or extracting a column value fails
     * @throws UncheckedIOException if {@code output} cannot be created or opened for writing, or writing, flushing, or closing its file writer fails;
     *         also if reading or formatting a column value fails with abacus-common's {@link com.landawn.abacus.exception.UncheckedIOException}
     *         (for example in a custom {@code Type} or row source), rethrown as this exception
     * @deprecated use {@link #exportCsvFrom(ResultSet)} instead: {@code exportCsvFrom(rs).columns(columnNames).to(output)}.
     */
    @Deprecated
    public static long exportCsv(final ResultSet rs, final Collection<String> columnNames, final File output)
            throws IllegalArgumentException, SQLException, UncheckedIOException {
        // Check the cheap arguments before any database work, then validate the selected columns
        // before opening the writer, which truncates an existing file.
        N.checkArgNotNull(rs, cs.rs);
        N.checkArgNotNull(output, cs.output);
        N.checkArgument(!output.isDirectory(), "'output' must not be a directory: %s", output);
        final ExportColumns columns = resolveExportColumns(rs, columnNames);

        // Opening the writer creates a missing file atomically. A separate exists/createNewFile
        // check introduces a TOCTOU race: another process can create the file between those calls,
        // causing createNewFile() to return false even though the output is perfectly writable.
        try (Writer writer = new FileWriter(output, StandardCharsets.UTF_8)) {
            return exportCsvResolved(rs, columns, writer);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Exports data from the database to a CSV Writer using the specified DataSource and SQL query.
     * This method is useful when you need to write CSV data to a custom destination.
     *
     * <p>The Writer can be any implementation such as StringWriter for in-memory CSV generation,
     * OutputStreamWriter for network transmission, or any custom Writer implementation.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Export to HTTP response
     * DataSource dataSource = getDataSource();
     * HttpServletResponse response = getResponse();
     * response.setContentType("text/csv");
     * response.setHeader("Content-Disposition", "attachment; filename=\"report.csv\"");
     *
     * Writer writer = new OutputStreamWriter(response.getOutputStream());
     * String query = "SELECT * FROM monthly_report WHERE month = CURRENT_MONTH()";
     *
     * long rowsExported = DataTransferUtil.exportCsv(dataSource, query, writer);
     *
     * logger.info("Streamed " + rowsExported + " rows to client");
     * }</pre>
     *
     * @param sourceDataSource the DataSource to obtain database connections from
     * @param selectSql the SQL query to execute for retrieving data; it must not contain bind parameters (named or positional), because no parameters are bound.
     *        Bind parameters are found as abacus-query's {@code ParsedSql} lexes the SQL, which ends an Oracle q-quoted literal at its first apostrophe:
     *        a {@code ?} or {@code :name} after an apostrophe inside one (as in {@code q'[it's ?]'}) is taken for a bind parameter, so use a regular
     *        literal ({@code 'it''s ?'}) or a bind-free expression there
     * @param output the Writer to write the CSV data to (will be flushed but not closed by this method)
     * @return the total number of rows exported
     * @throws IllegalArgumentException if {@code sourceDataSource} is {@code null}, or if {@code selectSql} is {@code null} or blank,
     *         contains bind parameters, or cannot be parsed (for example it mixes parameter styles), or if {@code output} is {@code null}, or if
     *         database metadata reports a null or blank product name
     * @throws UncheckedSQLException if connection acquisition fails, or if reading database metadata fails; connection acquisition follows
     *         {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
     * @throws SQLException if preparing or executing the SELECT, reading result-set metadata or rows, configuring fetch settings, or closing owned
     *         JDBC resources fails
     * @throws UncheckedIOException if writing or flushing CSV data to {@code output} fails;
     *         also if reading or formatting a column value fails with abacus-common's {@link com.landawn.abacus.exception.UncheckedIOException}
     *         (for example in a custom {@code Type} or row source), rethrown as this exception
     */
    public static long exportCsv(final javax.sql.DataSource sourceDataSource, final String selectSql, final Writer output)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, UncheckedIOException {
        N.checkArgNotNull(sourceDataSource, cs.sourceDataSource);
        N.checkArgNotBlank(selectSql, cs.selectSql);
        N.checkArgNotNull(output, cs.output);
        // Reject parameterized or unparsable SQL before acquiring a connection; the delegate reuses the cached parse.
        final ParsedSql sql = ParsedSql.parse(selectSql);
        N.checkArgument(sql.parameterCount() == 0, "'selectSql' must not contain parameter placeholders: %s", selectSql);

        final Connection conn = JdbcUtil.getConnection(sourceDataSource);
        Throwable primaryFailure = null;

        try {
            return exportCsv(conn, selectSql, output);
        } catch (final Throwable e) {
            primaryFailure = e;
            throw e;
        } finally {
            JdbcUtil.releaseConnectionAfter(conn, sourceDataSource, primaryFailure);
        }
    }

    /**
     * Exports data from the database to a CSV Writer using the provided Connection and SQL query.
     * This method executes the query and streams results directly to the Writer.
     *
     * <p>This method is optimized for large result sets with appropriate cursor and fetch size settings.
     * The Writer is flushed (but not closed) by this method before it returns.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Export to string for further processing
     * Connection conn = dataSource.getConnection();
     * StringWriter stringWriter = new StringWriter();
     * String query = "SELECT id, name, value FROM metrics WHERE date = CURRENT_DATE";
     *
     * try {
     *     long rowsExported = DataTransferUtil.exportCsv(conn, query, stringWriter);
     *     String csvData = stringWriter.toString();
     *
     *     // Process CSV data (e.g., send via email, store in cache, etc.)
     *     emailService.sendCsvReport(csvData);
     *
     * } finally {
     *     conn.close();
     * }
     * }</pre>
     *
     * @param conn the Connection to the database (will not be closed by this method)
     * @param selectSql the SQL query to execute for retrieving data; it must not contain bind parameters (named or positional), because no parameters are bound.
     *        Bind parameters are found as abacus-query's {@code ParsedSql} lexes the SQL, which ends an Oracle q-quoted literal at its first apostrophe:
     *        a {@code ?} or {@code :name} after an apostrophe inside one (as in {@code q'[it's ?]'}) is taken for a bind parameter, so use a regular
     *        literal ({@code 'it''s ?'}) or a bind-free expression there
     * @param output the Writer to write the CSV data to (will be flushed but not closed by this method)
     * @return the total number of rows exported
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or {@code selectSql} is {@code null} or blank, contains bind
     *         parameters, or cannot be parsed (for example it mixes parameter styles), or if {@code output} is {@code null}, or if database metadata
     *         reports a {@code null} or blank product name
     * @throws SQLException if preparing or executing the SELECT, reading result-set metadata or rows, configuring fetch settings, or closing owned
     *         JDBC resources fails
     * @throws UncheckedSQLException if the database product metadata lookup fails.
     * @throws UncheckedIOException if writing or flushing CSV data to {@code output} fails;
     *         also if reading or formatting a column value fails with abacus-common's {@link com.landawn.abacus.exception.UncheckedIOException}
     *         (for example in a custom {@code Type} or row source), rethrown as this exception
     */
    public static long exportCsv(final Connection conn, final String selectSql, final Writer output)
            throws IllegalArgumentException, SQLException, UncheckedSQLException, UncheckedIOException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(selectSql, cs.selectSql);
        N.checkArgNotNull(output, cs.output);

        final ParsedSql sql = ParsedSql.parse(selectSql);
        N.checkArgument(sql.parameterCount() == 0, "'selectSql' must not contain parameter placeholders: %s", selectSql);

        return exportFromConnection(conn, sql, rs -> exportCsv(rs, output));
    }

    /** Executes a validated export and closes only the statement and cursor opened here. */
    private static long exportFromConnection(final Connection conn, final ParsedSql sql, final Jdbc.ResultExtractor<Long> exporter) throws SQLException {
        final PreparedStatement source = JdbcUtil.prepareStatement(conn, sql.parameterizedSql(), ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        return JdbcFailures.useAndClose(source, stmt -> {
            setFetchForLargeResult(conn, stmt);
            return JdbcFailures.useAndClose(JdbcUtil.executeQuery(stmt), exporter);
        });
    }

    /**
     * Exports data from a ResultSet to a CSV Writer.
     * This method writes all columns from each row following the ResultSet's current cursor position to the Writer.
     *
     * <p>This is useful for streaming CSV data or writing to custom destinations.
     * The Writer will be flushed but not closed by this method.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Stream large result set to compressed file
     * try (ResultSet rs = stmt.executeQuery("SELECT * FROM large_table");
     *      FileOutputStream fos = new FileOutputStream("data.csv.gz");
     *      GZIPOutputStream gzos = new GZIPOutputStream(fos);
     *      Writer writer = new OutputStreamWriter(gzos, StandardCharsets.UTF_8)) {
     *
     *     long rowsExported = DataTransferUtil.exportCsv(rs, writer);
     *     System.out.println("Exported " + rowsExported + " rows to compressed CSV");
     * }
     * }</pre>
     *
     * @param rs the ResultSet containing the data to be exported (will not be closed by this method)
     * @param output the Writer to write the CSV data to (will be flushed but not closed by this method)
     * @return the number of rows exported
     * @throws IllegalArgumentException if {@code rs} or {@code output} is {@code null}
     * @throws SQLException if reading result-set metadata, advancing the cursor, or extracting a column value fails
     * @throws UncheckedIOException if writing or flushing CSV data to {@code output} fails;
     *         also if reading or formatting a column value fails with abacus-common's {@link com.landawn.abacus.exception.UncheckedIOException}
     *         (for example in a custom {@code Type} or row source), rethrown as this exception
     */
    public static long exportCsv(final ResultSet rs, final Writer output) throws IllegalArgumentException, SQLException, UncheckedIOException {
        return exportCsv(rs, null, output);
    }

    /**
     * Exports data from a ResultSet to a Writer in CSV format with column selection.
     * This method writes the specified columns from the ResultSet to the Writer in CSV format.
     * The first CSV record contains column headers, and each subsequent record represents a row of data.
     *
     * <p>The method handles proper CSV formatting including:</p>
     * <ul>
     *   <li>Column headers in the first record</li>
     *   <li>Proper escaping of special characters</li>
     *   <li>Null value handling: a SQL {@code NULL} is written as the unquoted text {@code null}, which CSV import reads back as the string {@code "null"}</li>
     *   <li>Type-aware conversion based on each value's runtime type (including heterogeneous result columns)</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Export only specific columns to CSV
     * Set<String> columns = Set.of("name", "email", "created_date");
     *
     * try (ResultSet rs = stmt.executeQuery("SELECT * FROM users");
     *      Writer writer = new FileWriter("users_export.csv")) {
     *     long exported = DataTransferUtil.exportCsv(rs, columns, writer);
     *     System.out.println("Exported " + exported + " rows");
     * }
     * }</pre>
     *
     * @param rs the ResultSet containing the data to be exported (will not be closed by this method)
     * @param columnNames case-sensitive labels to export in result order, selecting the first occurrence of each requested label.
     *        A {@code null} or empty selection exports all columns, including duplicate labels
     * @param output the Writer to write the CSV data to (will be flushed but not closed by this method)
     * @return the number of rows exported
     * @throws IllegalArgumentException if {@code rs} or {@code output} is {@code null}, or if any specified column name is {@code null} or not found
     *         in the ResultSet
     * @throws SQLException if reading result-set metadata, advancing the cursor, or extracting a column value fails
     * @throws UncheckedIOException if writing or flushing CSV data to {@code output} fails;
     *         also if reading or formatting a column value fails with abacus-common's {@link com.landawn.abacus.exception.UncheckedIOException}
     *         (for example in a custom {@code Type} or row source), rethrown as this exception
     * @deprecated use {@link #exportCsvFrom(ResultSet)} instead: {@code exportCsvFrom(rs).columns(columnNames).to(output)}.
     */
    @Deprecated
    public static long exportCsv(final ResultSet rs, final Collection<String> columnNames, final Writer output)
            throws IllegalArgumentException, SQLException, UncheckedIOException {
        N.checkArgNotNull(rs, cs.rs);
        N.checkArgNotNull(output, cs.output);
        return exportCsvResolved(rs, resolveExportColumns(rs, columnNames), output);
    }

    private static long exportCsvResolved(final ResultSet rs, final ExportColumns columns, final Writer output) throws SQLException, UncheckedIOException {
        final int columnCount = columns.labels().length;
        final Type<String> strType = Type.of(String.class);
        final boolean isBufferedWriter = output instanceof BufferedCsvWriter;
        final BufferedCsvWriter bw = isBufferedWriter ? (BufferedCsvWriter) output : Objectory.createBufferedCsvWriter(output);
        long result = 0;
        Throwable primaryFailure = null;

        JdbcUtil.logSafely(() -> logger.debug("Exporting ResultSet to CSV(columns={})", columnCount));

        try {
            // A ResultSetProxy already normalizes date/time types itself, so getColumnValue ignores checkDateType for proxies.
            final boolean checkDateType = !(rs instanceof ResultSetProxy) && JdbcUtil.checkDateType(rs);

            final char separator = SK._COMMA;

            for (int i = 0; i < columnCount; i++) {
                if (i > 0) {
                    bw.write(separator);
                }

                CsvUtil.writeField(bw, strType, columns.labels()[i]);
            }

            bw.write(IOUtil.LINE_SEPARATOR_UNIX);

            final Class<?>[] lastValueClasses = new Class<?>[columnCount];
            final Type<?>[] lastValueTypes = new Type<?>[columnCount];

            while (rs.next()) {
                if (result++ > 0) {
                    bw.write(IOUtil.LINE_SEPARATOR_UNIX);
                }

                for (int i = 0; i < columnCount; i++) {
                    if (i > 0) {
                        bw.write(separator);
                    }

                    // Extract via getColumnValue on every row so heterogeneous runtime types in dynamic/union
                    // expressions are never coerced through a prior row's typed ResultSet getter; only cache the
                    // formatter Type keyed by the extracted value's exact runtime Class.
                    final Object value = JdbcUtil.getColumnValue(rs, columns.jdbcIndex(i), checkDateType);

                    if (value == null) {
                        bw.write(NULL_CHAR_ARRAY);
                    } else {
                        final Class<?> valueClass = value.getClass();
                        Type<?> valueType = lastValueClasses[i] == valueClass ? lastValueTypes[i] : null;

                        if (valueType == null) {
                            valueType = Type.of(valueClass);
                            lastValueClasses[i] = valueClass;
                            lastValueTypes[i] = valueType;
                        }

                        CsvUtil.writeField(bw, valueType, value);
                    }
                }
            }

            bw.flush();

            final long exported = result;
            JdbcUtil.logSafely(() -> logger.info("Exported CSV rows(exported={}, columns={})", exported, columnCount));
        } catch (final IOException e) {
            primaryFailure = new UncheckedIOException(e);
            throw (UncheckedIOException) primaryFailure;
        } catch (final com.landawn.abacus.exception.UncheckedIOException e) {
            // CsvUtil.writeField wraps an underlying Writer's IOException in abacus-common's UncheckedIOException,
            // which does not extend java.io.UncheckedIOException declared by exportCsv.
            primaryFailure = toJavaIoUncheckedIOException(e);
            throw (UncheckedIOException) primaryFailure;
        } catch (final Throwable e) { //NOSONAR - also undeclared checked exceptions from custom Writer/ResultSet implementations
            primaryFailure = e;
            throw e;
        } finally {
            if (!isBufferedWriter) {
                try {
                    Objectory.recycle(bw);
                } catch (final Throwable recycleFailure) { //NOSONAR
                    // Recycling flushes any output still buffered. Normalize both abacus-common's UncheckedIOException
                    // and raw IOException to java.io.UncheckedIOException so flush failures match the declared type
                    // consistently, and never let a recycle failure mask primaryFailure.
                    final Throwable normalized = recycleFailure instanceof final com.landawn.abacus.exception.UncheckedIOException uioe
                            ? toJavaIoUncheckedIOException(uioe)
                            : recycleFailure instanceof final IOException ioe ? new UncheckedIOException(ioe) : recycleFailure;

                    if (primaryFailure == null) {
                        // Any non-IO failure propagates as itself, as in the connection-release helpers: also an undeclared
                        // checked exception (e.g. from a custom Writer), which is not wrapped.
                        throw JdbcFailures.rethrow(normalized);
                    }

                    // WHY: Flushing during recycle against an already-failed Writer often rethrows the exact same
                    // IOException wrapped in a fresh UncheckedIOException (or raw IOException); skip attaching a redundant
                    // duplicate wrapper or self-cause when it carries no additional suppressed exceptions of its own.
                    final boolean duplicatePrimaryIOFailure = primaryFailure instanceof final UncheckedIOException primaryUioe
                            && normalized instanceof final UncheckedIOException recycleUioe && primaryUioe.getCause() != null
                            && primaryUioe.getCause() == recycleUioe.getCause() && recycleUioe.getSuppressed().length == 0;

                    // Attached as suppressed: an undeclared InterruptedException must not take the interrupt request with it.
                    if (!duplicatePrimaryIOFailure && normalized != primaryFailure && recycleFailure != primaryFailure) {
                        JdbcFailures.restoreInterruptIfInterrupted(recycleFailure);
                        primaryFailure.addSuppressed(normalized);
                    }
                }
            }
        }

        return result;
    }

    /**
     * Rejects a {@code null} element of the requested export columns.
     *
     * @param columnNames optional column names; {@code null} or empty selects all columns
     * @throws IllegalArgumentException if {@code columnNames} contains {@code null}
     */
    private static void checkNoNullColumnNames(final Collection<String> columnNames) throws IllegalArgumentException {
        if (N.notEmpty(columnNames)) {
            // WHY a loop: contains(null) of an immutable collection such as List.of/Set.of throws NullPointerException.
            for (final String columnName : columnNames) {
                N.checkArgument(columnName != null, "'columnNames' must not contain null elements");
            }
        }
    }

    /** Compact projection in result-set order. All-column exports use the identity mapping without a separate index array. */
    private record ExportColumns(String[] labels, int[] indices) {
        int jdbcIndex(final int index) {
            return indices == null ? index + 1 : indices[index];
        }
    }

    /**
     * Resolves requested export columns before opening or writing the CSV destination.
     *
     * @param rs the source result set, already checked for null
     * @param columnNames optional column names; {@code null} or empty selects all columns
     * @return the exported labels and their one-based result-set indexes
     * @throws SQLException if reading column metadata fails
     * @throws IllegalArgumentException if {@code columnNames} contains {@code null} or a requested column is absent from the result set
     */
    private static ExportColumns resolveExportColumns(final ResultSet rs, final Collection<String> columnNames) throws SQLException, IllegalArgumentException {
        // Kept for the PreparedStatement/ResultSet overloads; the SQL-running overloads and the builder check it before any database work.
        checkNoNullColumnNames(columnNames);

        final ResultSetMetaData rsmd = rs.getMetaData();
        final int columnCount = rsmd.getColumnCount();
        if (N.isEmpty(columnNames)) {
            final String[] labels = new String[columnCount];

            for (int i = 0; i < columnCount; i++) {
                labels[i] = Strings.nullToEmpty(JdbcUtil.getColumnLabel(rsmd, i + 1));
            }

            return new ExportColumns(labels, null);
        }

        // Resolve once so wide result sets only cost work and formatter cache space for the selected columns on each row.
        final Set<String> remaining = N.newHashSet(columnNames);
        final String[] labels = new String[Math.min(columnCount, remaining.size())];
        final int[] indices = new int[labels.length];
        int selected = 0;

        for (int i = 1; i <= columnCount && !remaining.isEmpty(); i++) {
            final String label = Strings.nullToEmpty(JdbcUtil.getColumnLabel(rsmd, i));

            if (remaining.remove(label)) {
                labels[selected] = label;
                indices[selected++] = i;
            }
        }

        if (!remaining.isEmpty()) {
            throw new IllegalArgumentException(remaining + " are not included in the query result");
        }

        return new ExportColumns(labels, indices);
    }

    /**
     * Supplies the default parameter setter used by the {@code copy(...)} methods when none is configured: binds
     * every column of the current {@link ResultSet} row to the {@link PreparedQuery} by index. Each supplied
     * setter caches the column count on first use, so it is not thread-safe and must only be reused for result
     * sets with the same number of columns.
     *
     * <p>The setter needs no database-specific date/time handling of its own: every copy reads its rows from the result set
     * of {@code JdbcUtil.executeQuery(PreparedStatement)}, which normalizes date/time values itself on every database (a
     * {@code java.sql.Date} of a column whose metadata class is {@code java.sql.Timestamp} is read, and bound, as a
     * {@code Timestamp}).</p>
     */
    private static final Supplier<Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException>> supplierOfStmtSetterByRS = () -> new Throwables.BiConsumer<>() {
        private int columnCount = -1;

        @Override
        public void accept(final PreparedQuery stmt, final ResultSet rs) throws SQLException {
            if (columnCount < 0) {
                columnCount = rs.getMetaData().getColumnCount();
            }

            for (int columnIndex = 1; columnIndex <= columnCount; columnIndex++) {
                stmt.setObject(columnIndex, JdbcUtil.getColumnValue(rs, columnIndex));
            }
        }
    };

    /**
     * Copies all data from a table in the source data source to a table with the same name in the target data source.
     * This method uses default batch processing settings for optimal performance.
     *
     * <p>The method automatically generates appropriate SELECT and INSERT statements based on the table schema.
     * All columns from the source table are copied to the target table.</p>
     *
     * <p>If both data sources yield the same connection, directly or through Spring {@code ConnectionProxy} wrappers (for
     * example one DataSource inside a Spring-managed transaction), MySQL/MariaDB streaming of the source is not enabled;
     * see the class documentation.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Copy entire table between databases
     * long rowsCopied = DataTransferUtil.copy(sourceDataSource, targetDataSource, "customers");
     * System.out.println("Copied " + rowsCopied + " rows");
     * }</pre>
     *
     * @param sourceDataSource the data source from which to copy data
     * @param targetDataSource the data source to which to copy data
     * @param tableName the name of the table to copy
     * @return the number of rows copied
     * @throws IllegalArgumentException if {@code sourceDataSource} or {@code targetDataSource} is {@code null}, or a table name is {@code null},
     *         blank, or malformed, or if database metadata reports a {@code null} or blank product name, or if the source table has no columns.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if connection acquisition fails, or if reading database metadata or the source table's columns fails (for example
     *         because the table does not exist in the source database); connection acquisition follows
     *         {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails (for
     *         example because the table does not exist in the target database)
     */
    public static long copy(final javax.sql.DataSource sourceDataSource, final javax.sql.DataSource targetDataSource, final String tableName)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotNull(sourceDataSource, cs.sourceDataSource);
        N.checkArgNotNull(targetDataSource, cs.targetDataSource);
        checkCopyTableName(tableName, cs.tableName);

        return copy(sourceDataSource, targetDataSource, tableName, tableName);
    }

    /**
     * Copies all data from a table in the source data source to a table in the target data source.
     * The source and target tables can have different names.
     *
     * <p>This method is useful for copying data between tables with different names or
     * for creating backup tables with a different naming convention.</p>
     *
     * <p>If both data sources yield the same connection, directly or through Spring {@code ConnectionProxy} wrappers (for
     * example one DataSource inside a Spring-managed transaction), MySQL/MariaDB streaming of the source is not enabled;
     * see the class documentation.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Copy table to a backup table with different name
     * long rowsCopied = DataTransferUtil.copy(sourceDS, targetDS, "customers", "customers_backup");
     * System.out.println("Backed up " + rowsCopied + " customer records");
     * }</pre>
     *
     * @param sourceDataSource the data source from which to copy data
     * @param targetDataSource the data source to which to copy data
     * @param sourceTableName the name of the table in the source data source
     * @param targetTableName the name of the table in the target data source
     * @return the number of rows copied
     * @throws IllegalArgumentException if {@code sourceDataSource} or {@code targetDataSource} is {@code null}, or a table name is {@code null},
     *         blank, or malformed, or if database metadata reports a {@code null} or blank product name, or if the source table has no columns.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if connection acquisition fails, or if reading database metadata or the source table's columns fails (for example
     *         because {@code sourceTableName} does not exist); connection acquisition follows {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails (for
     *         example because {@code targetTableName} does not exist)
     */
    public static long copy(final javax.sql.DataSource sourceDataSource, final javax.sql.DataSource targetDataSource, final String sourceTableName,
            final String targetTableName) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return copy(sourceDataSource, targetDataSource, sourceTableName, targetTableName, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Copies all data from a table in the source data source to a table in the target data source
     * with a specified batch size for performance tuning.
     *
     * <p>The batch size controls how many rows are accumulated before executing a batch insert.
     * Larger batch sizes can improve performance for large data transfers but require more memory.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Copy large table with custom batch size
     * long rowsCopied = DataTransferUtil.copy(sourceDS, targetDS, "large_table", "large_table", 5000);
     * System.out.println("Copied " + rowsCopied + " rows in batches of 5000");
     * }</pre>
     *
     * @param sourceDataSource the data source from which to copy data
     * @param targetDataSource the data source to which to copy data
     * @param sourceTableName the name of the table in the source data source
     * @param targetTableName the name of the table in the target data source
     * @param batchSize the number of rows to copy in each batch (must be greater than 0)
     * @return the number of rows copied
     * @throws IllegalArgumentException if {@code sourceDataSource} or {@code targetDataSource} is {@code null}, or {@code batchSize <= 0}, or a table
     *         name is {@code null}, blank, or malformed, or if database metadata reports a {@code null} or blank product name,
     *         or if the source table has no columns.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if connection acquisition fails, or if reading database metadata or the source table's columns fails (for example
     *         because {@code sourceTableName} does not exist); connection acquisition follows {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails (for
     *         example because {@code targetTableName} does not exist)
     * @deprecated use {@link #copyTable(javax.sql.DataSource, String)} instead: {@code copyTable(sourceDataSource, sourceTableName).batchSize(batchSize).to(targetDataSource, targetTableName)}.
     */
    @Deprecated
    public static long copy(final javax.sql.DataSource sourceDataSource, final javax.sql.DataSource targetDataSource, final String sourceTableName,
            final String targetTableName, final int batchSize) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return copyTable(sourceDataSource, targetDataSource, sourceTableName, targetTableName, null, false, null, batchSize, 0);
    }

    /**
     * Copies specified columns from a table in the source data source to a table in the target data source.
     * Only the columns specified in the collection will be copied.
     *
     * <p>This method is useful when you need to copy only a subset of columns or when the
     * target table has a different structure than the source table.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Copy only specific columns
     * Set<String> columns = Set.of("id", "name", "email", "status");
     * long rowsCopied = DataTransferUtil.copy(sourceDS, targetDS, "users", "active_users", columns);
     * System.out.println("Copied " + rowsCopied + " users with selected columns");
     * }</pre>
     *
     * @param sourceDataSource the data source from which to copy data
     * @param targetDataSource the data source to which to copy data
     * @param sourceTableName the name of the table in the source data source
     * @param targetTableName the name of the table in the target data source
     * @param columnNames the collection of column names to copy; {@code null} or empty copies all columns
     * @return the number of rows copied
     * @throws IllegalArgumentException if {@code sourceDataSource} or {@code targetDataSource} is {@code null}, or a table name is {@code null},
     *         blank, or malformed, or a selected column name is {@code null}, blank, or malformed, or if database metadata reports a {@code null} or blank
     *         product name, or, when {@code columnNames} is {@code null} or empty, if the source table has no columns.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if connection acquisition fails, or if reading database metadata fails, or, when {@code columnNames} is
     *         {@code null} or empty, if reading the source table's columns fails (for example because {@code sourceTableName} does not exist);
     *         connection acquisition follows {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails or any
     *         specified column doesn't exist
     * @deprecated use {@link #copyTable(javax.sql.DataSource, String)} instead: {@code copyTable(sourceDataSource, sourceTableName).columns(columnNames).to(targetDataSource, targetTableName)}.
     */
    @Deprecated
    public static long copy(final javax.sql.DataSource sourceDataSource, final javax.sql.DataSource targetDataSource, final String sourceTableName,
            final String targetTableName, final Collection<String> columnNames) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return copy(sourceDataSource, targetDataSource, sourceTableName, targetTableName, columnNames, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Copies specified columns from a table in the source data source to a table in the target data source
     * with a custom batch size for performance tuning.
     *
     * <p>This method combines column selection with batch size control for optimized copying
     * of partial table data.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Copy specific columns with large batch size for performance
     * List<String> columns = Arrays.asList("customer_id", "order_date", "total_amount");
     * long rowsCopied = DataTransferUtil.copy(sourceDS, targetDS, "orders", "order_summary",
     *                                   columns, 10000);
     * System.out.println("Copied " + rowsCopied + " order summaries");
     * }</pre>
     *
     * @param sourceDataSource the data source from which to copy data
     * @param targetDataSource the data source to which to copy data
     * @param sourceTableName the name of the table in the source data source
     * @param targetTableName the name of the table in the target data source
     * @param columnNames the collection of column names to copy; {@code null} or empty copies all columns
     * @param batchSize the number of rows to copy in each batch (must be greater than 0)
     * @return the number of rows copied
     * @throws IllegalArgumentException if {@code sourceDataSource} or {@code targetDataSource} is {@code null}, or {@code batchSize <= 0}, or a table
     *         name is {@code null}, blank, or malformed, or a selected column name is {@code null}, blank, or malformed, or if database metadata
     *         reports a {@code null} or blank product name, or, when {@code columnNames} is {@code null} or empty, if the source table has no
     *         columns.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if connection acquisition fails, or if reading database metadata fails, or, when {@code columnNames} is
     *         {@code null} or empty, if reading the source table's columns fails (for example because {@code sourceTableName} does not exist);
     *         connection acquisition follows {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails
     * @deprecated use {@link #copyTable(javax.sql.DataSource, String)} instead: {@code copyTable(sourceDataSource, sourceTableName).columns(columnNames).batchSize(batchSize).to(targetDataSource, targetTableName)}.
     */
    @Deprecated
    public static long copy(final javax.sql.DataSource sourceDataSource, final javax.sql.DataSource targetDataSource, final String sourceTableName,
            final String targetTableName, final Collection<String> columnNames, final int batchSize)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return copyTable(sourceDataSource, targetDataSource, sourceTableName, targetTableName, columnNames, true, null, batchSize, 0);
    }

    private static long copyTable(final javax.sql.DataSource sourceDataSource, final javax.sql.DataSource targetDataSource, final String sourceTableName,
            final String targetTableName, final Collection<String> columnNames, final boolean copyColumnNames, final SourceFetch fetchSize, final int batchSize,
            final long batchIntervalInMillis) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotNull(sourceDataSource, cs.sourceDataSource);
        N.checkArgNotNull(targetDataSource, cs.targetDataSource);
        checkCopyTableName(sourceTableName, cs.sourceTableName);
        checkCopyTableName(targetTableName, cs.targetTableName);
        // Snapshot once so SELECT and INSERT use exactly the same validated column order; builders already own a snapshot.
        final List<String> copiedColumnNames = N.isEmpty(columnNames) ? null : copyColumnNames ? new ArrayList<>(columnNames) : (List<String>) columnNames;

        if (copiedColumnNames != null) {
            checkCopyColumnNames(copiedColumnNames);
        }

        if (fetchSize != null) {
            N.checkArgNotNegative(fetchSize.size(), cs.fetchSize);
        }

        N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0, "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative",
                batchSize, batchIntervalInMillis);

        Connection sourceConn = null;
        Connection targetConn = null;
        Throwable primaryFailure = null;

        try {
            sourceConn = JdbcUtil.getConnection(sourceDataSource);
            targetConn = JdbcUtil.getConnection(targetDataSource);

            return copyTableOnConnections(sourceConn, targetConn, sourceTableName, targetTableName, copiedColumnNames, fetchSize, batchSize,
                    batchIntervalInMillis);
        } catch (final Throwable e) {
            primaryFailure = e;
            throw e;
        } finally {
            releaseConnectionsAfter(sourceConn, sourceDataSource, targetConn, targetDataSource, primaryFailure);
        }
    }

    /**
     * Copies data from a source data source to a target data source using custom SQL queries.
     * This method provides full control over the SELECT and INSERT statements used for copying.
     *
     * <p>The method uses default fetch and batch sizes for optimal performance with large result sets.</p>
     *
     * <p>If both data sources yield the same connection, directly or through Spring {@code ConnectionProxy} wrappers (for
     * example one DataSource inside a Spring-managed transaction), MySQL/MariaDB streaming of the source is not enabled;
     * see the class documentation.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Copy with custom WHERE clause
     * String selectSql = "SELECT id, name, status FROM users WHERE status = 'ACTIVE'";
     * String insertSql = "INSERT INTO active_users (id, name, status) VALUES (?, ?, ?)";
     *
     * long rowsCopied = DataTransferUtil.copy(sourceDS, selectSql, targetDS, insertSql);
     * System.out.println("Copied " + rowsCopied + " active users");
     * }</pre>
     *
     * @param sourceDataSource the data source from which to copy data
     * @param selectSql the SQL query to select data from the source data source; it must not contain bind parameters (named or positional), because no
     *        parameters are bound. Bind parameters are found as abacus-query's {@code ParsedSql} lexes the SQL, which ends an Oracle q-quoted literal
     *        at its first apostrophe: a {@code ?} or {@code :name} after an apostrophe inside one (as in {@code q'[it's ?]'}) is taken for a bind
     *        parameter, so use a regular literal ({@code 'it''s ?'}) or a bind-free expression there
     * @param targetDataSource the data source to which to copy data
     * @param insertSql the SQL query to insert data into the target data source (must have matching parameter placeholders)
     * @return the number of rows copied
     * @throws IllegalArgumentException if {@code selectSql} is {@code null} or blank, contains bind parameters, or cannot be parsed (for example it
     *         mixes parameter styles), or {@code insertSql} is {@code null} or blank, or {@code sourceDataSource} or {@code targetDataSource} is
     *         {@code null}, or if database metadata reports a {@code null} or blank product name
     * @throws UncheckedSQLException if connection acquisition fails, or if reading database metadata fails; connection acquisition follows
     *         {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails, or SQL
     *         statements are invalid
     */
    public static long copy(final javax.sql.DataSource sourceDataSource, final String selectSql, final javax.sql.DataSource targetDataSource,
            final String insertSql) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return copy(sourceDataSource, selectSql, targetDataSource, insertSql, supplierOfStmtSetterByRS.get());
    }

    /**
     * Copies data from a source data source to a target data source using custom SQL queries
     * with specified fetch and batch sizes for performance optimization.
     *
     * <p>The fetch size hints how many rows the driver should retrieve from the source at once.
     * The batch size independently controls how many rows are submitted for insertion at once.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Copy large dataset with optimized settings
     * String selectSql = "SELECT * FROM transactions WHERE year = 2023";
     * String insertSql = "INSERT INTO transactions_archive VALUES (?, ?, ?, ?, ?)";
     *
     * long rowsCopied = DataTransferUtil.copy(sourceDS, selectSql, 50000, targetDS, insertSql, 5000);
     * System.out.println("Archived " + rowsCopied + " transactions");
     * }</pre>
     *
     * @param sourceDataSource the data source from which to copy data
     * @param selectSql the SQL query to select data from the source data source; it must not contain bind parameters (named or positional), because no
     *        parameters are bound. Bind parameters are found as abacus-query's {@code ParsedSql} lexes the SQL, which ends an Oracle q-quoted literal
     *        at its first apostrophe: a {@code ?} or {@code :name} after an apostrophe inside one (as in {@code q'[it's ?]'}) is taken for a bind
     *        parameter, so use a regular literal ({@code 'it''s ?'}) or a bind-free expression there
     * @param fetchSize the nonnegative JDBC fetch-size hint, passed unchanged even for zero. When MySQL or MariaDB
     *        uses separate connections, the source uses {@link Integer#MIN_VALUE} for streaming instead
     * @param targetDataSource the data source to which to copy data
     * @param insertSql the SQL query to insert data into the target data source
     * @param batchSize the number of rows to copy in each batch (must be greater than 0)
     * @return the number of rows copied
     * @throws IllegalArgumentException if {@code selectSql} is {@code null} or blank, contains bind parameters, or cannot be parsed (for example it
     *         mixes parameter styles), or {@code insertSql} is {@code null} or blank, or {@code sourceDataSource} or {@code targetDataSource} is
     *         {@code null}, or {@code batchSize <= 0}, or {@code fetchSize < 0}, or if database metadata reports a {@code null} or blank product name
     * @throws UncheckedSQLException if connection acquisition fails, or if reading database metadata fails; connection acquisition follows
     *         {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails
     * @deprecated use {@link #copyFrom(javax.sql.DataSource, String)} instead: {@code copyFrom(sourceDataSource, selectSql).fetchSize(fetchSize).batchSize(batchSize).to(targetDataSource, insertSql)}.
     */
    @Deprecated
    public static long copy(final javax.sql.DataSource sourceDataSource, final String selectSql, final int fetchSize,
            final javax.sql.DataSource targetDataSource, final String insertSql, final int batchSize)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return copy(sourceDataSource, selectSql, fetchSize, targetDataSource, insertSql, batchSize, 0, supplierOfStmtSetterByRS.get());
    }

    /**
     * Copies data from a source data source to a target data source using custom SQL queries
     * and a custom statement setter for parameter mapping.
     *
     * <p>This method provides maximum flexibility by allowing custom parameter setting logic
     * through the statement setter BiConsumer.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Copy with data transformation
     * Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> setter = (pq, rs) -> {
     *     pq.setLong(1, rs.getLong("id"));
     *     pq.setString(2, rs.getString("name").toUpperCase());
     *     pq.setTimestamp(3, new Timestamp(System.currentTimeMillis()));
     * };
     *
     * long rowsCopied = DataTransferUtil.copy(sourceDS, selectSql, targetDS, insertSql, setter);
     * }</pre>
     *
     * @param sourceDataSource the data source from which to copy data
     * @param selectSql the SQL query to select data from the source data source; it must not contain bind parameters (named or positional), because no
     *        parameters are bound. Bind parameters are found as abacus-query's {@code ParsedSql} lexes the SQL, which ends an Oracle q-quoted literal
     *        at its first apostrophe: a {@code ?} or {@code :name} after an apostrophe inside one (as in {@code q'[it's ?]'}) is taken for a bind
     *        parameter, so use a regular literal ({@code 'it''s ?'}) or a bind-free expression there
     * @param targetDataSource the data source to which to copy data
     * @param insertSql the SQL query to insert data into the target data source
     * @param parameterSetter a bi-consumer to set parameters on the prepared statement from the result set; must not be {@code null}
     * @return the number of rows copied
     * @throws IllegalArgumentException if {@code selectSql} is {@code null} or blank, contains bind parameters, or cannot be parsed (for example it
     *         mixes parameter styles), or {@code insertSql} is {@code null} or blank, or any of {@code sourceDataSource}, {@code targetDataSource},
     *         or {@code parameterSetter} is {@code null}, or if database metadata reports a {@code null} or blank product name
     * @throws UncheckedSQLException if connection acquisition fails, or if reading database metadata fails; connection acquisition follows
     *         {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails
     * @deprecated use {@link #copyFrom(javax.sql.DataSource, String)} instead: {@code copyFrom(sourceDataSource, selectSql).parameterSetter(parameterSetter).to(targetDataSource, insertSql)}.
     */
    @Deprecated
    public static long copy(final javax.sql.DataSource sourceDataSource, final String selectSql, final javax.sql.DataSource targetDataSource,
            final String insertSql, final Throwables.BiConsumer<? super PreparedQuery, ? super ResultSet, SQLException> parameterSetter)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return copy(sourceDataSource, selectSql, SourceFetch.DEFAULT, targetDataSource, insertSql, JdbcUtil.DEFAULT_BATCH_SIZE, 0, parameterSetter);
    }

    /**
     * Copies data from a source data source to a target data source with full control over all aspects
     * of the copy operation including SQL queries, performance settings, and parameter mapping.
     *
     * <p>This is the most comprehensive copy method, offering:</p>
     * <ul>
     *   <li>Custom SELECT and INSERT SQL statements</li>
     *   <li>Configurable fetch size for reading source data</li>
     *   <li>Configurable batch size for inserting target data</li>
     *   <li>Batch interval for throttling inserts</li>
     *   <li>Custom parameter setter for data transformation</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Complex copy with throttling and transformation
     * Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> setter = (pq, rs) -> {
     *     // Custom transformation logic
     *     pq.setLong(1, rs.getLong("id"));
     *     pq.setString(2, processName(rs.getString("name")));
     *     pq.setDate(3, rs.getDate("created"));
     * };
     *
     * long rowsCopied = DataTransferUtil.copy(
     *     sourceDS, "SELECT * FROM large_table", 100000,
     *     targetDS, "INSERT INTO processed_table VALUES (?, ?, ?)",
     *     5000, 1000, setter
     * );
     * }</pre>
     *
     * @param sourceDataSource the data source from which to copy data
     * @param selectSql the SQL query to select data from the source data source; it must not contain bind parameters (named or positional), because no
     *        parameters are bound. Bind parameters are found as abacus-query's {@code ParsedSql} lexes the SQL, which ends an Oracle q-quoted literal
     *        at its first apostrophe: a {@code ?} or {@code :name} after an apostrophe inside one (as in {@code q'[it's ?]'}) is taken for a bind
     *        parameter, so use a regular literal ({@code 'it''s ?'}) or a bind-free expression there
     * @param fetchSize the nonnegative JDBC fetch-size hint, passed unchanged even for zero. When MySQL or MariaDB
     *        uses separate connections, the source uses {@link Integer#MIN_VALUE} for streaming instead
     * @param targetDataSource the data source to which to copy data
     * @param insertSql the SQL query to insert data into the target data source
     * @param batchSize the number of rows to copy in each batch (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible interval in milliseconds between each batch (0 for no delay; must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param parameterSetter a bi-consumer to set parameters on the prepared statement; must not be {@code null}
     * @return the number of rows copied
     * @throws IllegalArgumentException if {@code selectSql} is {@code null} or blank, contains bind parameters, or cannot be parsed (for example it
     *         mixes parameter styles), or {@code insertSql} is {@code null} or blank, or any of {@code sourceDataSource}, {@code targetDataSource},
     *         or {@code parameterSetter} is {@code null}, or {@code batchSize <= 0}, or {@code batchIntervalInMillis < 0}, or {@code fetchSize < 0},
     *         or if database metadata reports a {@code null} or blank product name
     * @throws UncheckedSQLException if connection acquisition fails, or if reading database metadata fails; connection acquisition follows
     *         {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails
     * @deprecated use {@link #copyFrom(javax.sql.DataSource, String)} instead: {@code copyFrom(sourceDataSource, selectSql).fetchSize(fetchSize).batchSize(batchSize).batchInterval(...).parameterSetter(parameterSetter).to(targetDataSource, insertSql)}.
     */
    @Deprecated
    public static long copy(final javax.sql.DataSource sourceDataSource, final String selectSql, final int fetchSize,
            final javax.sql.DataSource targetDataSource, final String insertSql, final int batchSize, final long batchIntervalInMillis,
            final Throwables.BiConsumer<? super PreparedQuery, ? super ResultSet, SQLException> parameterSetter)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return copy(sourceDataSource, selectSql, new SourceFetch(fetchSize, true), targetDataSource, insertSql, batchSize, batchIntervalInMillis,
                parameterSetter);
    }

    private static long copy(final javax.sql.DataSource sourceDataSource, final String selectSql, final SourceFetch fetchSize,
            final javax.sql.DataSource targetDataSource, final String insertSql, final int batchSize, final long batchIntervalInMillis,
            final Throwables.BiConsumer<? super PreparedQuery, ? super ResultSet, SQLException> parameterSetter) throws SQLException {
        // Validate all arguments and reject parameterized or unparsable SQL before acquiring either connection.
        N.checkArgNotNull(sourceDataSource, cs.sourceDataSource);
        N.checkArgNotBlank(selectSql, cs.selectSql);
        N.checkArgNotNegative(fetchSize.size(), cs.fetchSize);
        N.checkArgNotNull(targetDataSource, cs.targetDataSource);
        N.checkArgNotBlank(insertSql, cs.insertSql);
        N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0, "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative",
                batchSize, batchIntervalInMillis);
        N.checkArgNotNull(parameterSetter, cs.parameterSetter);
        final ParsedSql parsedSelectSql = ParsedSql.parse(selectSql);
        N.checkArgument(parsedSelectSql.parameterCount() == 0, "'selectSql' must not contain parameter placeholders: %s", selectSql);

        Connection sourceConn = null;
        Connection targetConn = null;
        Throwable primaryFailure = null;

        try {
            sourceConn = JdbcUtil.getConnection(sourceDataSource);
            targetConn = JdbcUtil.getConnection(targetDataSource);

            return copy(sourceConn, selectSql, fetchSize, targetConn, insertSql, batchSize, batchIntervalInMillis, parameterSetter);
        } catch (final Throwable e) {
            primaryFailure = e;
            throw e;
        } finally {
            releaseConnectionsAfter(sourceConn, sourceDataSource, targetConn, targetDataSource, primaryFailure);
        }
    }

    /**
     * Copies all data from a table with the same name between two database connections.
     * This is a convenience method for copying entire tables within the same database
     * or between different databases using existing connections.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection sourceConn = sourceDS.getConnection();
     *      Connection targetConn = targetDS.getConnection()) {
     *
     *     long rowsCopied = DataTransferUtil.copy(sourceConn, targetConn, "products");
     *     System.out.println("Copied " + rowsCopied + " products");
     * }
     * }</pre>
     *
     * <p><b>&#9888; Warning:</b> Use distinct connections for large copies. When {@code sourceConn} and {@code targetConn}
     * are the same connection (the same instance, or Spring {@code ConnectionProxy} wrappers of one connection; see the class
     * documentation), MySQL/MariaDB row-by-row streaming of the source is not enabled, because the driver cannot run the batch
     * inserts while a streaming result set is open on that connection; the driver may then buffer the entire source result in
     * memory.</p>
     *
     * @param sourceConn the connection to the source database
     * @param targetConn the connection to the target database
     * @param tableName the name of the table to copy data from and to
     * @return the number of rows copied
     * @throws IllegalArgumentException if a table name is {@code null}, blank, or malformed, or a connection is {@code null}, or if database metadata
     *         reports a {@code null} or blank product name, or if the source table has no columns.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if reading database metadata or the source table's columns fails while the SELECT and INSERT SQL
     *         are generated (for example because the source table does not exist), or if the database product metadata lookup fails
     *         when the copy runs
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails
     */
    public static long copy(final Connection sourceConn, final Connection targetConn, final String tableName)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotNull(sourceConn, cs.sourceConn);
        N.checkArgNotNull(targetConn, cs.targetConn);
        checkCopyTableName(tableName, cs.tableName);

        return copy(sourceConn, targetConn, tableName, tableName);
    }

    /**
     * Copies all data from a source table to a target table using the specified connections.
     * The source and target tables can have different names.
     *
     * <p>This method automatically generates the appropriate SELECT and INSERT statements
     * based on the source table's schema.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection sourceConn = sourceDS.getConnection();
     *      Connection targetConn = targetDS.getConnection()) {
     *
     *     long rowsCopied = DataTransferUtil.copy(sourceConn, targetConn, "orders", "orders_archive");
     *     System.out.println("Archived " + rowsCopied + " orders");
     * }
     * }</pre>
     *
     * @param sourceConn the connection to the source database
     * @param targetConn the connection to the target database
     * @param sourceTableName the name of the source table to copy data from
     * @param targetTableName the name of the target table to copy data to
     * @return the number of rows copied
     * @throws IllegalArgumentException if a table name is {@code null}, blank, or malformed, or a connection is {@code null}, or if database metadata
     *         reports a {@code null} or blank product name, or if the source table has no columns.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if reading database metadata or the source table's columns fails while the SELECT and INSERT SQL
     *         are generated (for example because the source table does not exist), or if the database product metadata lookup fails
     *         when the copy runs
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails
     */
    public static long copy(final Connection sourceConn, final Connection targetConn, final String sourceTableName, final String targetTableName)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return copy(sourceConn, targetConn, sourceTableName, targetTableName, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Copies all data from a source table to a target table using the specified connections
     * with a custom batch size for performance tuning.
     *
     * <p>The batch size determines how many rows are accumulated before executing a batch insert.
     * Larger batch sizes can improve performance but require more memory.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection sourceConn = sourceDS.getConnection();
     *      Connection targetConn = targetDS.getConnection()) {
     *
     *     // Use larger batch size for better performance with large tables
     *     long rowsCopied = DataTransferUtil.copy(sourceConn, targetConn,
     *                                       "large_table", "large_table_copy", 10000);
     *     System.out.println("Copied " + rowsCopied + " rows");
     * }
     * }</pre>
     *
     * @param sourceConn the connection to the source database
     * @param targetConn the connection to the target database
     * @param sourceTableName the name of the source table to copy data from
     * @param targetTableName the name of the target table to copy data to
     * @param batchSize the number of rows to copy in each batch (must be greater than 0)
     * @return the number of rows copied
     * @throws IllegalArgumentException if {@code batchSize <= 0}, or a table name is {@code null}, blank, or malformed, or a connection is
     *         {@code null}, or if database metadata reports a {@code null} or blank product name, or if the source table has no columns.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if reading database metadata or the source table's columns fails while the SELECT and INSERT SQL
     *         are generated (for example because the source table does not exist), or if the database product metadata lookup fails
     *         when the copy runs
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails
     * @deprecated use {@link #copyTable(Connection, String)} instead: {@code copyTable(sourceConn, sourceTableName).batchSize(batchSize).to(targetConn, targetTableName)}.
     */
    @Deprecated
    public static long copy(final Connection sourceConn, final Connection targetConn, final String sourceTableName, final String targetTableName,
            final int batchSize) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return copyTable(sourceConn, targetConn, sourceTableName, targetTableName, null, false, null, batchSize, 0);
    }

    /**
     * Probes {@code sourceTableName} on {@code sourceConn} once ({@code WHERE 1 > 2}) and derives both the
     * {@code SELECT} and {@code INSERT} SQL from that single metadata snapshot so positional binding stays aligned
     * even when source and target schemas declare columns in different orders.
     */
    private static String[] generateTableCopySql(final Connection sourceConn, final String sourceTableName, final Connection targetConn,
            final String targetTableName) throws IllegalArgumentException, UncheckedSQLException {
        final boolean identifierQuotingEnabled = SqlIdentifierUtil.isIdentifierQuotingEnabled();
        final String sourceQuote = identifierQuotingEnabled ? SqlIdentifierUtil.quoteString(sourceConn, JdbcUtil.getDBProductInfo(sourceConn)) : null;
        final String renderedSourceTable = SqlIdentifierUtil.renderTableNameWithQuote(sourceTableName, sourceQuote);
        final String probeSql = "SELECT * FROM " + renderedSourceTable + " WHERE 1 > 2";

        try {
            // WHY savepoint: on PostgreSQL-compatible databases inside an open transaction, a failed probe
            // (e.g. missing source table) would otherwise abort the caller's enclosing transaction.
            final List<String> columnLabels = JdbcUtil.runWithTableProbeSavepoint(sourceConn,
                    () -> JdbcFailures.useAndClose(JdbcUtil.prepareStatement(sourceConn, probeSql),
                            stmt -> JdbcFailures.useAndClose(stmt.executeQuery(), JdbcUtil::getColumnLabels)));

            if (columnLabels.isEmpty()) {
                throw new IllegalArgumentException("No column found in table: " + sourceTableName);
            }

            final int sourceIdentifierCase = JdbcCodeGenerationUtil.getUnquotedIdentifierCase(sourceConn);
            final int targetIdentifierCase = JdbcCodeGenerationUtil.getUnquotedIdentifierCase(targetConn);
            final String targetQuote = identifierQuotingEnabled ? SqlIdentifierUtil.quoteString(targetConn, JdbcUtil.getDBProductInfo(targetConn)) : null;
            final String renderedTargetTable = SqlIdentifierUtil.renderTableNameWithQuote(targetTableName, targetQuote);
            final List<String> selectColumns = new ArrayList<>(columnLabels.size());
            final List<String> insertColumns = new ArrayList<>(columnLabels.size());

            for (final String columnLabel : columnLabels) {
                selectColumns.add(SqlIdentifierUtil.renderStoredIdentifier(columnLabel, sourceQuote, identifierQuotingEnabled ? 0 : sourceIdentifierCase));

                // Fold ordinary names to the target spelling before rendering. Quoting the source spelling directly
                // would break upper-case-to-lower-case copies; quote-dependent names are rejected when quoting is disabled.
                // WHY renderColumnLabel only with quoting enabled: its result is read only there; with quoting disabled it
                // re-validates exactly what renderStoredIdentifier above already checked (blank, case-folded, non-simple).
                final String targetColumn = identifierQuotingEnabled
                        && SqlIdentifierUtil.isDelimitedIdentifier(JdbcCodeGenerationUtil.renderColumnLabel(columnLabel, null, sourceIdentifierCase))
                                ? columnLabel
                                : targetIdentifierCase > 0 ? columnLabel.toUpperCase(Locale.ROOT)
                                        : targetIdentifierCase < 0 ? columnLabel.toLowerCase(Locale.ROOT) : columnLabel;
                // Render each target column once with the target delimiter/case policy and build the INSERT directly.
                insertColumns.add(SqlIdentifierUtil.renderStoredIdentifier(targetColumn, targetQuote, targetIdentifierCase));
            }

            final String selectSql = Strings.join(selectColumns, ", ", "SELECT ", " FROM " + renderedSourceTable);
            final String insertSql = buildInsertSql(renderedTargetTable, insertColumns);

            return new String[] { selectSql, insertSql };
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Copies specified columns from a source table to a target table using the provided connections.
     * Only the columns specified in the collection will be copied.
     *
     * <p>This method is useful when copying a subset of columns or when the target table
     * has a different structure than the source table.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection sourceConn = sourceDS.getConnection();
     *      Connection targetConn = targetDS.getConnection()) {
     *
     *     Set<String> columns = Set.of("id", "name", "price", "category");
     *     long rowsCopied = DataTransferUtil.copy(sourceConn, targetConn,
     *                                       "products", "product_catalog", columns);
     *     System.out.println("Copied " + rowsCopied + " products to catalog");
     * }
     * }</pre>
     *
     * @param sourceConn the connection to the source database
     * @param targetConn the connection to the target database
     * @param sourceTableName the name of the source table to copy data from
     * @param targetTableName the name of the target table to copy data to
     * @param columnNames the collection of column names to be copied; {@code null} or empty copies all columns
     * @return the number of rows copied
     * @throws IllegalArgumentException if a table name is {@code null}, blank, or malformed, or a selected column name is {@code null}, blank, or
     *         malformed, or a connection is {@code null}, or if database metadata reports a {@code null} or blank product name, or, when
     *         {@code columnNames} is {@code null} or empty, if the source table has no columns.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if reading database metadata fails while the SELECT and INSERT SQL are generated, or, when
     *         {@code columnNames} is {@code null} or empty, if reading the source table's columns fails (for example because
     *         {@code sourceTableName} does not exist), or if the database product metadata lookup fails when the copy runs
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails or any
     *         specified column doesn't exist
     * @deprecated use {@link #copyTable(Connection, String)} instead: {@code copyTable(sourceConn, sourceTableName).columns(columnNames).to(targetConn, targetTableName)}.
     */
    @Deprecated
    public static long copy(final Connection sourceConn, final Connection targetConn, final String sourceTableName, final String targetTableName,
            final Collection<String> columnNames) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return copy(sourceConn, targetConn, sourceTableName, targetTableName, columnNames, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Copies specified columns from a source table to a target table using the provided connections
     * with a custom batch size for performance optimization.
     *
     * <p>This method combines selective column copying with batch processing control,
     * allowing fine-tuned performance for partial table copies.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection sourceConn = sourceDS.getConnection();
     *      Connection targetConn = targetDS.getConnection()) {
     *
     *     List<String> essentialColumns = Arrays.asList("customer_id", "name", "email");
     *     long rowsCopied = DataTransferUtil.copy(sourceConn, targetConn,
     *                                       "customers", "customer_summary",
     *                                       essentialColumns, 5000);
     *     System.out.println("Created summary with " + rowsCopied + " customers");
     * }
     * }</pre>
     *
     * @param sourceConn the connection to the source database
     * @param targetConn the connection to the target database
     * @param sourceTableName the name of the source table to copy data from
     * @param targetTableName the name of the target table to copy data to
     * @param columnNames the collection of column names to be copied; {@code null} or empty copies all columns
     * @param batchSize the number of rows to be copied in each batch (must be greater than 0)
     * @return the number of rows copied
     * @throws IllegalArgumentException if {@code batchSize <= 0}, or a table name is {@code null}, blank, or malformed, or a selected column name is
     *         {@code null}, blank, or malformed, or a connection is {@code null}, or if database metadata reports a {@code null} or blank product name,
     *         or, when {@code columnNames} is {@code null} or empty, if the source table has no columns.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if reading database metadata fails while the SELECT and INSERT SQL are generated, or, when
     *         {@code columnNames} is {@code null} or empty, if reading the source table's columns fails (for example because
     *         {@code sourceTableName} does not exist), or if the database product metadata lookup fails when the copy runs
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails
     * @deprecated use {@link #copyTable(Connection, String)} instead: {@code copyTable(sourceConn, sourceTableName).columns(columnNames).batchSize(batchSize).to(targetConn, targetTableName)}.
     */
    @Deprecated
    public static long copy(final Connection sourceConn, final Connection targetConn, final String sourceTableName, final String targetTableName,
            final Collection<String> columnNames, final int batchSize) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return copyTable(sourceConn, targetConn, sourceTableName, targetTableName, columnNames, true, null, batchSize, 0);
    }

    private static long copyTable(final Connection sourceConn, final Connection targetConn, final String sourceTableName, final String targetTableName,
            final Collection<String> columnNames, final boolean copyColumnNames, final SourceFetch fetchSize, final int batchSize,
            final long batchIntervalInMillis) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotNull(sourceConn, cs.sourceConn);
        N.checkArgNotNull(targetConn, cs.targetConn);
        checkCopyTableName(sourceTableName, cs.sourceTableName);
        checkCopyTableName(targetTableName, cs.targetTableName);
        // Snapshot once so SELECT and INSERT use exactly the same validated column order; builders already own a snapshot.
        final List<String> copiedColumnNames = N.isEmpty(columnNames) ? null : copyColumnNames ? new ArrayList<>(columnNames) : (List<String>) columnNames;

        if (copiedColumnNames != null) {
            checkCopyColumnNames(copiedColumnNames);
        }

        if (fetchSize != null) {
            N.checkArgNotNegative(fetchSize.size(), cs.fetchSize);
        }

        N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0, "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative",
                batchSize, batchIntervalInMillis);

        return copyTableOnConnections(sourceConn, targetConn, sourceTableName, targetTableName, copiedColumnNames, fetchSize, batchSize, batchIntervalInMillis);
    }

    private static long copyTableOnConnections(final Connection sourceConn, final Connection targetConn, final String sourceTableName,
            final String targetTableName, final List<String> copiedColumnNames, final SourceFetch fetchSize, final int batchSize,
            final long batchIntervalInMillis) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        final String selectSql;
        final String insertSql;

        if (N.isEmpty(copiedColumnNames)) {
            final String[] copySql = generateTableCopySql(sourceConn, sourceTableName, targetConn, targetTableName);
            selectSql = copySql[0];
            insertSql = copySql[1];
        } else {
            selectSql = generateSelectSql(sourceConn, sourceTableName, copiedColumnNames);
            insertSql = generateInsertSql(targetConn, targetTableName, copiedColumnNames);
        }

        return copyTableRows(sourceConn, selectSql, targetConn, insertSql, fetchSize, batchSize, batchIntervalInMillis);
    }

    private static long copyTableRows(final Connection sourceConn, final String selectSql, final Connection targetConn, final String insertSql,
            final SourceFetch fetchSize, final int batchSize, final long batchIntervalInMillis) throws SQLException {
        final SourceFetch fetch = fetchSize != null ? fetchSize : new SourceFetch(Math.max(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET, batchSize), false);
        return copy(sourceConn, selectSql, fetch, targetConn, insertSql, batchSize, batchIntervalInMillis, supplierOfStmtSetterByRS.get());
    }

    /**
     * Validates a table-copy name before any connection is acquired or metadata is read: its qualified syntax,
     * reporting malformed names under the caller's parameter name, and, while identifier quoting is disabled, the
     * same unquoted-rendering rules the SQL generation applies later.
     *
     * @param tableName the table name to validate
     * @param argName the name of the public parameter that supplied {@code tableName}
     * @throws IllegalArgumentException if {@code tableName} is {@code null}, blank, or malformed, or a part is explicitly delimited,
     *         non-simple, or a common reserved name while identifier quoting is disabled
     */
    private static void checkCopyTableName(final String tableName, final String argName) throws IllegalArgumentException {
        JdbcUtil.splitQualifiedSqlIdentifier(tableName, argName);

        if (!SqlIdentifierUtil.isIdentifierQuotingEnabled()) {
            // These rules need no connection metadata. Without this check, a delimited name such as "Users" or a reserved
            // name such as order was rejected only after both connections were acquired and the source table was probed.
            SqlIdentifierUtil.renderTableNameWithQuote(tableName, null);
        }
    }

    /**
     * Validates the selected column names of a table copy before any connection is acquired or any metadata is
     * read, applying the same rules the SQL generation applies later when it renders each name.
     *
     * @param columnNames the selected column names; each must be a single, non-blank identifier
     * @throws IllegalArgumentException if a column name is {@code null}, blank, malformed, explicitly delimited, non-simple,
     *         or a common reserved name while identifier quoting is disabled
     */
    private static void checkCopyColumnNames(final Collection<String> columnNames) throws IllegalArgumentException {
        for (final String columnName : columnNames) {
            SqlIdentifierUtil.renderColumnName(columnName, null);
        }
    }

    /**
     * Builds the {@code SELECT} statement reading {@code columnNames} from {@code tableName}.
     * Identifier quoting is disabled, so only validated undelimited names are emitted.
     *
     * @param conn the connection used to read quote metadata only when quoting is enabled
     * @param tableName the source table name
     * @param columnNames the non-empty columns to select
     * @return the SELECT SQL statement
     * @throws IllegalArgumentException if a table/column name is {@code null}, blank, malformed,
     *         or cannot be rendered under the disabled identifier-quoting policy, or {@code columnNames} is {@code null} or empty.
     * @throws UncheckedSQLException if database product metadata lookup fails.
     */
    private static String generateSelectSql(final Connection conn, final String tableName, final Collection<String> columnNames)
            throws IllegalArgumentException, UncheckedSQLException {
        final String identifierQuote = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? SqlIdentifierUtil.quoteString(conn, JdbcUtil.getDBProductInfo(conn))
                : null;
        // Rendered first: it validates tableName (IllegalArgumentException for null) before its length sizes the buffer.
        final String renderedTableName = SqlIdentifierUtil.renderTableNameWithQuote(tableName, identifierQuote);
        N.checkArgNotEmpty(columnNames, cs.columnNames);
        final StringBuilder sb = new StringBuilder(16 + renderedTableName.length() + columnNames.size() * 16);

        sb.append(SK.SELECT).append(SK._SPACE);

        int i = 0;

        for (final String columnName : columnNames) {
            if (i++ > 0) {
                sb.append(SK.COMMA_SPACE);
            }

            sb.append(SqlIdentifierUtil.renderColumnNameWithQuote(columnName, identifierQuote));
        }

        sb.append(SK._SPACE).append(SK.FROM).append(SK._SPACE).append(renderedTableName);

        return sb.toString();
    }

    /**
     * Builds the {@code INSERT} statement writing {@code columnNames} into {@code tableName},
     * emitting one {@code ?} placeholder per column. Identifier quoting is disabled,
     * so only validated undelimited names are emitted.
     *
     * @param conn the connection used to read quote metadata only when quoting is enabled
     * @param tableName the target table name
     * @param columnNames the non-empty columns to insert
     * @return the INSERT SQL statement
     * @throws IllegalArgumentException if a table/column name is {@code null}, blank, malformed,
     *         or cannot be rendered under the disabled identifier-quoting policy, or {@code columnNames} is {@code null} or empty.
     * @throws UncheckedSQLException if database product metadata lookup fails.
     */
    private static String generateInsertSql(final Connection conn, final String tableName, final Collection<String> columnNames)
            throws IllegalArgumentException, UncheckedSQLException {
        final String identifierQuote = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? SqlIdentifierUtil.quoteString(conn, JdbcUtil.getDBProductInfo(conn))
                : null;
        // Rendered first: it validates tableName (IllegalArgumentException for null) before its length sizes the buffer.
        final String renderedTableName = SqlIdentifierUtil.renderTableNameWithQuote(tableName, identifierQuote);
        N.checkArgNotEmpty(columnNames, cs.columnNames);
        final int columnCount = columnNames.size();
        final StringBuilder sb = new StringBuilder(24 + renderedTableName.length() + columnCount * 19);

        sb.append(SK.INSERT).append(SK._SPACE).append(SK.INTO).append(SK._SPACE).append(renderedTableName).append(SK._PARENTHESIS_L);

        int i = 0;

        for (final String columnName : columnNames) {
            if (i++ > 0) {
                sb.append(SK.COMMA_SPACE);
            }

            sb.append(SqlIdentifierUtil.renderColumnNameWithQuote(columnName, identifierQuote));
        }

        sb.append(SK._PARENTHESIS_R).append(SK._SPACE).append(SK.VALUES).append(SK._SPACE).append(SK._PARENTHESIS_L);

        for (int j = 0; j < columnCount; j++) {
            if (j > 0) {
                sb.append(SK.COMMA_SPACE);
            }

            sb.append(SK._QUESTION_MARK);
        }

        sb.append(SK._PARENTHESIS_R);

        return sb.toString();
    }

    /** Assembles an {@code INSERT INTO <table>(<cols>) VALUES (?, ...)} statement from already-rendered identifiers. */
    private static String buildInsertSql(final String renderedTableName, final List<String> renderedColumns) {
        final int columnCount = renderedColumns.size();
        final StringBuilder sb = new StringBuilder(24 + renderedTableName.length() + columnCount * 19);

        sb.append(SK.INSERT).append(SK._SPACE).append(SK.INTO).append(SK._SPACE).append(renderedTableName).append(SK._PARENTHESIS_L);

        for (int i = 0; i < columnCount; i++) {
            if (i > 0) {
                sb.append(SK.COMMA_SPACE);
            }

            sb.append(renderedColumns.get(i));
        }

        sb.append(SK._PARENTHESIS_R).append(SK._SPACE).append(SK.VALUES).append(SK._SPACE).append(SK._PARENTHESIS_L);

        for (int i = 0; i < columnCount; i++) {
            if (i > 0) {
                sb.append(SK.COMMA_SPACE);
            }

            sb.append(SK._QUESTION_MARK);
        }

        sb.append(SK._PARENTHESIS_R);

        return sb.toString();
    }

    /**
     * Copies data between databases using custom SQL queries and existing connections.
     * This method provides direct control over the SELECT and INSERT statements.
     *
     * <p>Uses default fetch and batch sizes optimized for large result sets.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection sourceConn = sourceDS.getConnection();
     *      Connection targetConn = targetDS.getConnection()) {
     *
     *     String selectSql = "SELECT * FROM orders WHERE status = 'COMPLETED'";
     *     String insertSql = "INSERT INTO completed_orders VALUES (?, ?, ?, ?)";
     *
     *     long rowsCopied = DataTransferUtil.copy(sourceConn, selectSql, targetConn, insertSql);
     *     System.out.println("Archived " + rowsCopied + " completed orders");
     * }
     * }</pre>
     *
     * <p><b>&#9888; Warning:</b> Use distinct connections for large copies. When {@code sourceConn} and {@code targetConn}
     * are the same connection (the same instance, or Spring {@code ConnectionProxy} wrappers of one connection; see the class
     * documentation), MySQL/MariaDB row-by-row streaming of the source is not enabled, because the driver cannot run the batch
     * inserts while a streaming result set is open on that connection; the driver may then buffer the entire source result in
     * memory.</p>
     *
     * @param sourceConn the connection to the source database
     * @param selectSql the SQL query to select data from the source database; it must not contain bind parameters (named or positional), because no
     *        parameters are bound. Bind parameters are found as abacus-query's {@code ParsedSql} lexes the SQL, which ends an Oracle q-quoted literal
     *        at its first apostrophe: a {@code ?} or {@code :name} after an apostrophe inside one (as in {@code q'[it's ?]'}) is taken for a bind
     *        parameter, so use a regular literal ({@code 'it''s ?'}) or a bind-free expression there
     * @param targetConn the connection to the target database
     * @param insertSql the SQL query to insert data into the target database
     * @return the number of rows copied
     * @throws IllegalArgumentException if {@code selectSql} is {@code null} or blank, contains bind parameters, or cannot be parsed (for example it
     *         mixes parameter styles), or {@code insertSql} is {@code null} or blank, or {@code sourceConn} or {@code targetConn} is {@code null},
     *         or database metadata reports a {@code null} or blank product name
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails
     * @throws UncheckedSQLException if the database product metadata lookup fails.
     */
    public static long copy(final Connection sourceConn, final String selectSql, final Connection targetConn, final String insertSql)
            throws IllegalArgumentException, SQLException, UncheckedSQLException {
        return copy(sourceConn, selectSql, targetConn, insertSql, supplierOfStmtSetterByRS.get());
    }

    /**
     * Copies data between databases using custom SQL queries with specified fetch and batch sizes.
     * This method provides control over memory usage and performance characteristics.
     *
     * <p>The fetch size hints how many rows the driver should retrieve from the source at once.
     * The batch size independently controls how many rows are submitted for insertion at once.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection sourceConn = sourceDS.getConnection();
     *      Connection targetConn = targetDS.getConnection()) {
     *
     *     String selectSql = "SELECT * FROM huge_table";
     *     String insertSql = "INSERT INTO huge_table_copy VALUES (?, ?, ?, ?, ?)";
     *
     *     // Large fetch size for reading, moderate batch size for writing
     *     long rowsCopied = DataTransferUtil.copy(sourceConn, selectSql, 100000,
     *                                       targetConn, insertSql, 5000);
     *     System.out.println("Copied " + rowsCopied + " rows efficiently");
     * }
     * }</pre>
     *
     * @param sourceConn the connection to the source database
     * @param selectSql the SQL query to select data from the source database; it must not contain bind parameters (named or positional), because no
     *        parameters are bound. Bind parameters are found as abacus-query's {@code ParsedSql} lexes the SQL, which ends an Oracle q-quoted literal
     *        at its first apostrophe: a {@code ?} or {@code :name} after an apostrophe inside one (as in {@code q'[it's ?]'}) is taken for a bind
     *        parameter, so use a regular literal ({@code 'it''s ?'}) or a bind-free expression there
     * @param fetchSize the nonnegative JDBC fetch-size hint, passed unchanged even for zero. When MySQL or MariaDB
     *        uses separate connections, the source uses {@link Integer#MIN_VALUE} for streaming instead
     * @param targetConn the connection to the target database
     * @param insertSql the SQL query to insert data into the target database
     * @param batchSize the number of rows to be copied in each batch (must be greater than 0)
     * @return the number of rows copied
     * @throws IllegalArgumentException if {@code selectSql} is {@code null} or blank, contains bind parameters, or cannot be parsed (for example it
     *         mixes parameter styles), or {@code insertSql} is {@code null} or blank, or {@code sourceConn} or {@code targetConn} is {@code null},
     *         or {@code batchSize <= 0}, or {@code fetchSize < 0}, or if database metadata reports a {@code null} or blank product name
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails
     * @throws UncheckedSQLException if the database product metadata lookup fails.
     * @deprecated use {@link #copyFrom(Connection, String)} instead: {@code copyFrom(sourceConn, selectSql).fetchSize(fetchSize).batchSize(batchSize).to(targetConn, insertSql)}.
     */
    @Deprecated
    public static long copy(final Connection sourceConn, final String selectSql, final int fetchSize, final Connection targetConn, final String insertSql,
            final int batchSize) throws IllegalArgumentException, SQLException, UncheckedSQLException {
        return copy(sourceConn, selectSql, fetchSize, targetConn, insertSql, batchSize, 0, supplierOfStmtSetterByRS.get());
    }

    /**
     * Copies data between databases using custom SQL queries and a custom statement setter.
     * This method allows for data transformation during the copy process.
     *
     * <p>The statement setter provides complete control over how data is mapped from
     * the source ResultSet to the target PreparedStatement parameters.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Copy with data transformation and type conversion
     * Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> setter = (pq, rs) -> {
     *     pq.setLong(1, rs.getLong("id"));
     *     pq.setString(2, rs.getString("first_name") + " " + rs.getString("last_name"));
     *     pq.setDate(3, new java.sql.Date(rs.getTimestamp("created_at").getTime()));
     *     pq.setBoolean(4, "ACTIVE".equals(rs.getString("status")));
     * };
     *
     * long rowsCopied = DataTransferUtil.copy(sourceConn, selectSql, targetConn, insertSql, setter);
     * }</pre>
     *
     * @param sourceConn the connection to the source database
     * @param selectSql the SQL query to select data from the source database; it must not contain bind parameters (named or positional), because no
     *        parameters are bound. Bind parameters are found as abacus-query's {@code ParsedSql} lexes the SQL, which ends an Oracle q-quoted literal
     *        at its first apostrophe: a {@code ?} or {@code :name} after an apostrophe inside one (as in {@code q'[it's ?]'}) is taken for a bind
     *        parameter, so use a regular literal ({@code 'it''s ?'}) or a bind-free expression there
     * @param targetConn the connection to the target database
     * @param insertSql the SQL query to insert data into the target database
     * @param parameterSetter the custom statement setter to set the parameters of the prepared statement; must not be {@code null}
     * @return the number of rows copied
     * @throws IllegalArgumentException if {@code selectSql} is {@code null} or blank, contains bind parameters, or cannot be parsed (for example it
     *         mixes parameter styles), or {@code insertSql} is {@code null} or blank, or {@code sourceConn} or {@code targetConn} is {@code null},
     *         or {@code parameterSetter} is {@code null}, or if database metadata reports a {@code null} or blank product name
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails
     * @throws UncheckedSQLException if the database product metadata lookup fails.
     * @deprecated use {@link #copyFrom(Connection, String)} instead: {@code copyFrom(sourceConn, selectSql).parameterSetter(parameterSetter).to(targetConn, insertSql)}.
     */
    @Deprecated
    public static long copy(final Connection sourceConn, final String selectSql, final Connection targetConn, final String insertSql,
            final Throwables.BiConsumer<? super PreparedQuery, ? super ResultSet, SQLException> parameterSetter)
            throws IllegalArgumentException, SQLException, UncheckedSQLException {
        return copy(sourceConn, selectSql, SourceFetch.DEFAULT, targetConn, insertSql, JdbcUtil.DEFAULT_BATCH_SIZE, 0, parameterSetter);
    }

    /**
     * Copies data between databases with full control over all aspects of the operation.
     * This is the most comprehensive copy method for connection-based operations.
     *
     * <p>Features include:</p>
     * <ul>
     *   <li>Custom SQL queries for maximum flexibility</li>
     *   <li>Configurable fetch size for memory management</li>
     *   <li>Configurable batch size for insert performance</li>
     *   <li>Batch interval for rate limiting</li>
     *   <li>Custom statement setter for data transformation</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Complex copy with rate limiting and transformation
     * Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> setter = (pq, rs) -> {
     *     pq.setLong(1, rs.getLong("id"));
     *     pq.setString(2, sanitize(rs.getString("data")));
     *     pq.setTimestamp(3, new Timestamp(System.currentTimeMillis()));
     * };
     *
     * long rowsCopied = DataTransferUtil.copy(
     *     sourceConn,
     *     "SELECT id, data FROM sensitive_table",
     *     50000,  // Large fetch size
     *     targetConn,
     *     "INSERT INTO sanitized_table VALUES (?, ?, ?)",
     *     1000,   // Smaller batch size
     *     100,    // 100ms delay between batches
     *     setter
     * );
     * }</pre>
     *
     * @param sourceConn the connection to the source database
     * @param selectSql the SQL query to select data from the source database; it must not contain bind parameters (named or positional), because no
     *        parameters are bound. Bind parameters are found as abacus-query's {@code ParsedSql} lexes the SQL, which ends an Oracle q-quoted literal
     *        at its first apostrophe: a {@code ?} or {@code :name} after an apostrophe inside one (as in {@code q'[it's ?]'}) is taken for a bind
     *        parameter, so use a regular literal ({@code 'it''s ?'}) or a bind-free expression there
     * @param fetchSize the nonnegative JDBC fetch-size hint, passed unchanged even for zero. When MySQL or MariaDB
     *        uses separate connections, the source uses {@link Integer#MIN_VALUE} for streaming instead
     * @param targetConn the connection to the target database
     * @param insertSql the SQL query to insert data into the target database
     * @param batchSize the number of rows to be copied in each batch (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible interval in milliseconds between each batch (0 for no delay; must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param parameterSetter the custom statement setter to set the parameters of the prepared statement; must not be {@code null}
     * @return the number of rows copied
     * @throws IllegalArgumentException if {@code selectSql} is {@code null} or blank, contains bind parameters, or cannot be parsed (for example it
     *         mixes parameter styles), or {@code insertSql} is {@code null} or blank, or {@code sourceConn} or {@code targetConn} is {@code null},
     *         or {@code parameterSetter} is {@code null}, or {@code batchSize <= 0}, or {@code batchIntervalInMillis < 0}, or {@code fetchSize < 0},
     *         or if database metadata reports a {@code null} or blank product name
     * @throws SQLException if preparing or executing the SELECT or INSERT, reading or binding a row, or closing owned JDBC resources fails
     * @throws UncheckedSQLException if the database product metadata lookup fails.
     * @deprecated use {@link #copyFrom(Connection, String)} instead: {@code copyFrom(sourceConn, selectSql).fetchSize(fetchSize).batchSize(batchSize).batchInterval(...).parameterSetter(parameterSetter).to(targetConn, insertSql)}.
     */
    @Deprecated
    public static long copy(final Connection sourceConn, final String selectSql, final int fetchSize, final Connection targetConn, final String insertSql,
            final int batchSize, final long batchIntervalInMillis,
            final Throwables.BiConsumer<? super PreparedQuery, ? super ResultSet, SQLException> parameterSetter)
            throws IllegalArgumentException, SQLException, UncheckedSQLException {
        return copy(sourceConn, selectSql, new SourceFetch(fetchSize, true), targetConn, insertSql, batchSize, batchIntervalInMillis, parameterSetter);
    }

    private static long copy(final Connection sourceConn, final String selectSql, final SourceFetch fetchSize, final Connection targetConn,
            final String insertSql, final int batchSize, final long batchIntervalInMillis,
            final Throwables.BiConsumer<? super PreparedQuery, ? super ResultSet, SQLException> parameterSetter) throws SQLException {
        N.checkArgNotNull(sourceConn, cs.sourceConn);
        N.checkArgNotBlank(selectSql, cs.selectSql);
        N.checkArgNotNegative(fetchSize.size(), cs.fetchSize);
        N.checkArgNotNull(targetConn, cs.targetConn);
        N.checkArgNotBlank(insertSql, cs.insertSql);
        N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0, "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative",
                batchSize, batchIntervalInMillis);
        N.checkArgNotNull(parameterSetter, cs.parameterSetter);
        final ParsedSql parsedSelectSql = ParsedSql.parse(selectSql);
        N.checkArgument(parsedSelectSql.parameterCount() == 0, "'selectSql' must not contain parameter placeholders: %s", selectSql);

        final PreparedStatement source = JdbcUtil.prepareStatement(sourceConn, selectSql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        return JdbcFailures.useAndClose(source, selectStmt -> {
            // MySQL/MariaDB cannot run the batch inserts on a connection that still holds an open streaming result set
            // ("Streaming result set ... is still active"). One connection arrives twice when a caller passes it as both
            // arguments or uses one DataSource for both sides inside a Spring transaction, where a
            // TransactionAwareDataSourceProxy hands out a distinct proxy around the transaction's connection on every
            // acquisition, so the comparison unwraps Spring's proxies instead of relying on identity alone.
            setFetchForLargeResult(sourceConn, selectStmt, fetchSize, !isSameConnection(sourceConn, targetConn));

            return JdbcFailures.useAndClose(JdbcUtil.prepareStatement(targetConn, insertSql),
                    insertStmt -> copy(selectStmt, insertStmt, batchSize, batchIntervalInMillis, parameterSetter));
        });
    }

    /**
     * Copies data from a source PreparedStatement to a target PreparedStatement with full control
     * over batch processing and parameter mapping.
     *
     * <p>This low-level method provides direct control over prepared statements and is useful
     * when you need to reuse statements or have complex statement preparation requirements.</p>
     *
     * <p>The method executes the select statement, iterates through the results, and uses the
     * statement setter to map data to the insert statement parameters. Data is inserted in
     * batches with optional delays between batches. Neither statement is closed. Parameter clearing is attempted
     * on the select statement after execution, except for {@link java.sql.CallableStatement}; bind parameters
     * again before reusing it.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> setter = (pq, rs) -> {
     *     pq.setLong(1, rs.getLong(1));
     *     pq.setString(2, rs.getString(2));
     *     pq.setTimestamp(3, rs.getTimestamp(3));
     * };
     *
     * try (PreparedStatement selectStmt = sourceConn.prepareStatement(
     *         "SELECT id, name, created FROM source_table WHERE created > ?");
     *      PreparedStatement insertStmt = targetConn.prepareStatement(
     *          "INSERT INTO target_table (id, name, created) VALUES (?, ?, ?)")) {
     *     selectStmt.setDate(1, cutoffDate);
     *     long rowsCopied = DataTransferUtil.copy(selectStmt, insertStmt, 1000, 0, setter);
     *     System.out.println("Copied " + rowsCopied + " recent records");
     * }
     * }</pre>
     *
     * @param selectStmt the PreparedStatement used to select data from the source
     * @param insertStmt the PreparedStatement used to insert data into the target
     * @param batchSize the number of rows to process in each batch (must be greater than 0)
     * @param batchIntervalInMillis the uninterruptible interval in milliseconds between each batch (0 for no delay; must be {@code >= 0}; if interrupted, the delay completes and interrupt status is restored)
     * @param parameterSetter a BiConsumer that sets the parameters for the {@link PreparedQuery} from the ResultSet; must not be {@code null}
     * @return the number of rows copied
     * @throws IllegalArgumentException if either statement or the setter is {@code null}, the same statement is supplied twice,
     *         {@code batchSize <= 0}, or {@code batchIntervalInMillis < 0}
     * @throws SQLException if executing {@code selectStmt}, advancing its result set, invoking {@code parameterSetter}, adding or executing an
     *         insert batch, or closing the result set it opens fails
     * @deprecated use {@link #copyFrom(PreparedStatement)} instead: {@code copyFrom(selectStmt).batchSize(batchSize).batchInterval(...).parameterSetter(parameterSetter).to(insertStmt)}.
     */
    @Deprecated
    public static long copy(final PreparedStatement selectStmt, final PreparedStatement insertStmt, final int batchSize, final long batchIntervalInMillis,
            final Throwables.BiConsumer<? super PreparedQuery, ? super ResultSet, SQLException> parameterSetter) throws IllegalArgumentException, SQLException {
        N.checkArgNotNull(selectStmt, cs.selectStmt);
        N.checkArgNotNull(insertStmt, cs.insertStmt);
        N.checkArgument(selectStmt != insertStmt, "'selectStmt' and 'insertStmt' must be different statements");
        N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0, "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative",
                batchSize, batchIntervalInMillis);
        N.checkArgNotNull(parameterSetter, cs.parameterSetter);

        final TransferBatch batch = new TransferBatch(insertStmt, batchSize, batchIntervalInMillis);

        JdbcUtil.logSafely(() -> logger.debug("Copying data(batchSize={}, batchIntervalInMillis={})", batchSize, batchIntervalInMillis));

        try {
            return JdbcFailures.useAndClose(JdbcUtil.executeQuery(selectStmt), rs -> {
                while (rs.next()) {
                    parameterSetter.accept(batch.query, rs);
                    batch.add();
                }

                batch.finish();
                JdbcUtil.logSafely(() -> logger.info("Copied rows(copied={})", batch.count));

                return batch.count;
            });
        } catch (final Throwable e) {
            // Throwable: a Kotlin or sneaky-throwing parameter setter can throw a checked exception it does not declare.
            batch.closeAfterFailure(e);
            throw e;
        }
    }

    /** Shared by all transfer sources. The caller retains ownership of the statement. */
    private static final class TransferBatch {
        private final PreparedQuery query;
        private final int batchSize;
        private final long intervalMillis;
        private int pending;
        private long count;

        TransferBatch(final PreparedStatement stmt, final int batchSize, final long intervalMillis) {
            query = PreparedQuery.borrow(stmt);
            this.batchSize = batchSize;
            this.intervalMillis = intervalMillis;
        }

        void add() throws SQLException {
            // Some drivers enqueue before throwing. Mark the row pending before calling the driver.
            pending++;
            query.stmt.addBatch();
            count++;
            if (pending == batchSize) {
                flush();
            }
        }

        private void flush() throws SQLException {
            if (pending == 0) {
                return;
            }

            if (intervalMillis > 0 && count > pending) {
                N.sleepUninterruptibly(intervalMillis);
            }

            JdbcUtil.executeBatch(query.stmt);
            pending = 0;
        }

        void finish() throws SQLException {
            flush();
            query.close();
        }

        void closeAfterFailure(final Throwable failure) {
            // Retry even after executeBatch fails since its own cleanup may also have failed.
            if (pending > 0) {
                try {
                    query.stmt.clearBatch();
                } catch (final Throwable cleanupFailure) {
                    JdbcFailures.addSuppressed(failure, cleanupFailure);
                }
            }

            query.closeSuppressingFailure(failure);
        }
    }

    /**
     * Releases the source connection, then the target connection, of a two-{@code DataSource} transfer; the target is released
     * also when releasing the source fails. As in {@link JdbcUtil#releaseConnectionAfter(Connection, javax.sql.DataSource, Throwable)},
     * a release failure is attached to {@code primaryFailure} as suppressed; without a primary failure, the first release failure
     * propagates as itself (an undeclared checked exception is not wrapped), with a later one attached to it.
     * An {@link InterruptedException} that is attached as suppressed re-sets the thread's interrupt flag.
     */
    private static void releaseConnectionsAfter(final Connection sourceConn, final javax.sql.DataSource sourceDs, final Connection targetConn,
            final javax.sql.DataSource targetDs, final Throwable primaryFailure) {
        Throwable failure = primaryFailure;
        try {
            JdbcUtil.releaseConnectionAfter(sourceConn, sourceDs, primaryFailure);
        } catch (final Throwable sourceFailure) {
            failure = sourceFailure;
            throw sourceFailure;
        } finally {
            JdbcUtil.releaseConnectionAfter(targetConn, targetDs, failure);
        }
    }

    /**
     * Converts a batch delay to milliseconds.
     *
     * @param delay the delay between batch executions; must not be {@code null} or negative
     * @return the delay in milliseconds
     * @throws IllegalArgumentException if {@code delay} is {@code null}, negative, or too large to represent in milliseconds
     */
    private static long toBatchIntervalMillis(final Duration delay) throws IllegalArgumentException {
        N.checkArgNotNull(delay, cs.delay);
        N.checkArgument(!delay.isNegative(), "delay must not be negative: %s", delay);

        try {
            return delay.toMillis();
        } catch (final ArithmeticException e) {
            throw new IllegalArgumentException("delay is too large to represent in milliseconds: " + delay, e);
        }
    }

    // An explicit request can equal the numeric default. Only an automatic size may be capped or skipped.
    private record SourceFetch(int size, boolean explicit) {
        private static final SourceFetch DEFAULT = new SourceFetch(JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET, false);
    }

    /**
     * Configures {@code stmt} for reading a large result set using the default fetch size
     * ({@link JdbcUtil#DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET}).
     *
     * @param conn the connection used to determine the database product
     * @param stmt the statement to configure
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or the database reports a blank product name.
     * @throws SQLException if the JDBC driver rejects the requested statement operation
     * @throws UncheckedSQLException if the database product metadata lookup fails.
     */
    private static void setFetchForLargeResult(final Connection conn, final PreparedStatement stmt)
            throws IllegalArgumentException, SQLException, UncheckedSQLException {
        setFetchForLargeResult(conn, stmt, SourceFetch.DEFAULT, true);
    }

    /**
     * Requests forward fetching and applies the source size, or enables streaming on MySQL/MariaDB when allowed.
     * A shared connection must be able to execute inserts while the source cursor is open.
     *
     * @param conn the connection used to determine the database product
     * @param stmt the statement to configure
     * @param fetchSize the fetch size hint; must not be negative
     * @param allowStreaming whether MySQL/MariaDB row-by-row streaming may be enabled; {@code false} when the
     *        connection must run other statements while the result set is open
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or the database reports a blank product name, or {@code fetchSize} is
     *         negative.
     * @throws SQLException if the JDBC driver rejects the requested statement operation
     * @throws UncheckedSQLException if the database product metadata lookup fails.
     */
    private static void setFetchForLargeResult(final Connection conn, final PreparedStatement stmt, final SourceFetch fetchSize, final boolean allowStreaming)
            throws IllegalArgumentException, SQLException, UncheckedSQLException {
        N.checkArgNotNegative(fetchSize.size(), cs.fetchSize);
        try {
            stmt.setFetchDirection(ResultSet.FETCH_FORWARD);
        } catch (final SQLException | UnsupportedOperationException | AbstractMethodError e) {
            // Direction and size are independent hints. The JDBC default direction is already forward.
            if (!JdbcFailures.isFeatureNotSupported(e)) {
                throw e;
            }
        }

        if (allowStreaming) {
            // MySQL and MariaDB share a protocol-level requirement for Integer.MIN_VALUE to enable
            // row-by-row streaming; without it the driver buffers the entire result set in client
            // memory. MariaDB drivers may report the product name as either "MariaDB" or "MySQL" (with
            // "MariaDB" only in the version string), so match both name and version.
            final ProductInfo productInfo = JdbcUtil.getDBProductInfo(conn);

            if (Strings.containsAnyIgnoreCase(productInfo.name(), "MySQL", "MariaDB") || Strings.containsIgnoreCase(productInfo.version(), "MariaDB")) {
                stmt.setFetchSize(Integer.MIN_VALUE);
                return;
            }
        }

        if (fetchSize.explicit()) {
            stmt.setFetchSize(fetchSize.size());
        } else {
            AbstractQuery.applyAutomaticFetchSize(stmt, fetchSize.size(), true, allowStreaming);
        }
    }

    /**
     * Creates a parameter setter for a {@link PreparedQuery} using the provided {@link ColumnGetter}.
     *
     * <p>The returned {@link Throwables.BiConsumer} calls {@link JdbcUtil#getColumnCount(ResultSet)}
     * when the result set changes and caches that count for subsequent rows of the same result set.
     * For each column index {@code 1..columnCount}, it calls
     * {@link PreparedQuery#setObject(int, Object)} with the value from
     * {@code columnGetter.get(resultSet, index)}.</p>
     *
     * <p>The setter may be reused sequentially with result sets of different widths. It is stateful
     * and should not be shared across threads.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ColumnGetter<Object> getter = (rs, columnIndex) -> rs.getObject(columnIndex);
     * Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> setter =
     *     DataTransferUtil.newResultSetParameterSetter(getter);
     *
     * // Use in copy operation
     * long copied = DataTransferUtil.copyFrom(sourceConn, selectSql).parameterSetter(setter).to(targetConn, insertSql);
     * }</pre>
     *
     * <p>The returned setter propagates {@link SQLException} from result-set metadata, the column getter,
     * or parameter binding when it is invoked. It rejects a {@code null} statement or result set with
     * {@link IllegalArgumentException} before reading metadata or binding parameters. Binding through a query
     * whose underlying statement has been closed is not detected by the setter itself; the driver reports it as
     * a {@link SQLException} when the first column is bound.</p>
     *
     * @param columnGetter the ColumnGetter to apply to each column index in every row
     * @return a stateful BiConsumer that maps ResultSet columns to PreparedQuery parameter positions
     * @throws IllegalArgumentException if {@code columnGetter} is {@code null}
     * @see #copyFrom(Connection, String)
     */
    @Beta
    @SequentialOnly
    @Stateful
    public static Throwables.BiConsumer<PreparedQuery, ResultSet, SQLException> newResultSetParameterSetter(final ColumnGetter<?> columnGetter)
            throws IllegalArgumentException {
        N.checkArgNotNull(columnGetter, cs.columnGetter);

        return new Throwables.BiConsumer<>() {
            // A retained setter must not keep the last result set, its statement or its connection alive.
            private WeakReference<ResultSet> lastResultSet;
            private int columnCount;

            /**
             * Binds the current result-set row to the supplied query.
             *
             * @param stmt the query whose parameters receive the column values
             * @param rs the result set positioned on the row to bind
             * @throws IllegalArgumentException if {@code stmt} or {@code rs} is {@code null}
             * @throws SQLException if reading metadata or column values, or binding parameters (including through a closed statement), fails
             */
            @Override
            public void accept(final PreparedQuery stmt, final ResultSet rs) throws IllegalArgumentException, SQLException {
                N.checkArgNotNull(stmt, cs.stmt);
                N.checkArgNotNull(rs, cs.rs);

                if (lastResultSet == null || !lastResultSet.refersTo(rs)) {
                    columnCount = JdbcUtil.getColumnCount(rs);
                    lastResultSet = new WeakReference<>(rs);
                }

                for (int i = 1, count = columnCount; i <= count; i++) {
                    stmt.setObject(i, columnGetter.get(rs, i));
                }
            }
        };
    }

    /**
     * Creates a fluent builder for importing the data of a {@link Dataset} into a database table.
     *
     * <p>The returned {@link DatasetImportBuilder} lets you configure the optional aspects of the import
     * (selected columns, row filter, batch size/interval, column-type mapping or a custom statement setter)
     * through chained calls, and then run the import with one of the terminal {@code to(...)} methods.
     * It is an ergonomic alternative to the many positional {@code importData(Dataset, ...)} overloads.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Dataset dataset = Dataset.rows(List.of("name", "age"), new Object[][] {{"John", 25}, {"Jane", 30}});
     * List<String> cols = Arrays.asList("name", "age");
     *
     * // Equivalent to importData(dataset, cols, filter, conn, insertSql, 1000, 0) run on a connection from dataSource
     * int rowsImported = DataTransferUtil.importFrom(dataset)
     *         .columns(cols)
     *         .filter(row -> ((Integer) row[1]) >= 18)
     *         .batchSize(1000)
     *         .to(dataSource, "INSERT INTO users (name, age) VALUES (?, ?)");
     * }</pre>
     *
     * @param dataset the Dataset whose data will be imported (must not be {@code null})
     * @return a {@link DatasetImportBuilder} for configuring and running the import
     * @throws IllegalArgumentException if {@code dataset} is {@code null}
     * @see DatasetImportBuilder
     * @see #importData(Dataset, javax.sql.DataSource, String)
     */
    @Beta
    public static DatasetImportBuilder importFrom(final Dataset dataset) throws IllegalArgumentException {
        N.checkArgNotNull(dataset, cs.dataset);

        return new DatasetImportBuilder(dataset);
    }

    /**
     * A fluent builder that configures and runs the import of a {@link Dataset} into a database table.
     *
     * <p>Obtain an instance via {@link DataTransferUtil#importFrom(Dataset)}, chain any of the optional configuration
     * methods, then call one of the terminal {@code to(...)} methods to run the import. Each configuration
     * method returns {@code this}, so calls can be chained.</p>
     *
     * <p>The three value-mapping strategies &mdash; {@link #columns(Collection)},
     * {@link #columnTypes(Map)} and {@link #parameterSetter(Throwables.BiConsumer)} &mdash; are mutually
     * exclusive; configuring more than one causes the terminal {@code to(...)} call to throw
     * {@link IllegalArgumentException}. Passing {@code null} or an empty collection/map to
     * {@link #columns(Collection)} or {@link #columnTypes(Map)} clears that strategy, whereas
     * {@link #parameterSetter(Throwables.BiConsumer)} rejects {@code null} and cannot be cleared once set.
     * When none of them is configured, all columns of the dataset are imported in order. The
     * {@link #filter(Predicate)} is independent and may be combined with any of them.</p>
     *
     * @see DataTransferUtil#importFrom(Dataset)
     */
    public static final class DatasetImportBuilder {
        /**
         * The Dataset whose rows will be imported; never {@code null}.
         */
        private final Dataset dataset;
        /**
         * The columns to import, or {@code null} to import all dataset columns in order.
         */
        private Collection<String> columnNames;
        /**
         * The row filter applied before binding; accepts every row by default.
         */
        private Predicate<? super Object[]> filter = ACCEPT_ALL_DATASET_ROWS;
        /**
         * The number of rows inserted per batch; must be greater than 0 when the import runs.
         */
        private int batchSize = JdbcUtil.DEFAULT_BATCH_SIZE;
        /**
         * The pause in milliseconds between consecutive batch executions; 0 means no pause.
         */
        private long batchIntervalInMillis = 0;
        /**
         * The per-column {@link Type} map used to bind values; mutually exclusive with
         * {@link #columnNames} and {@link #parameterSetter}.
         */
        @SuppressWarnings("rawtypes")
        private Map<String, ? extends Type> columnTypeMap;
        /**
         * The custom setter binding each row to the statement parameters; mutually exclusive with
         * {@link #columnNames} and {@link #columnTypeMap}.
         */
        private Throwables.BiConsumer<? super PreparedQuery, ? super Object[], SQLException> parameterSetter;

        /**
         * Creates a builder for importing the given Dataset.
         *
         * @param dataset the Dataset whose data will be imported
         */
        DatasetImportBuilder(final Dataset dataset) {
            this.dataset = dataset;
        }

        /**
         * Restricts the import to the specified columns, in the given order. The order must match the
         * parameter placeholders of the insert SQL. Mutually exclusive with {@link #columnTypes(Map)}
         * and {@link #parameterSetter(Throwables.BiConsumer)}.
         *
         * @param columns the column names to import; {@code null} or empty imports all columns. The supplied collection is copied.
         * @return this builder
         */
        public DatasetImportBuilder columns(final Collection<String> columns) {
            columnNames = N.isEmpty(columns) ? null : new ArrayList<>(columns);

            return this;
        }

        /**
         * Imports only the rows for which the given predicate returns {@code true}. The predicate receives
         * the row as an {@code Object[]} of all dataset column values, in dataset column order.
         *
         * @param filter the row filter; must not be {@code null}
         * @return this builder
         * @throws IllegalArgumentException if {@code filter} is {@code null}
         */
        public DatasetImportBuilder filter(final Predicate<? super Object[]> filter) throws IllegalArgumentException {
            N.checkArgNotNull(filter, cs.filter);

            this.filter = filter;

            return this;
        }

        /**
         * Sets the number of rows inserted per batch.
         *
         * @param batchSize the batch size (must be greater than 0 when {@code to(...)} is called)
         * @return this builder
         */
        public DatasetImportBuilder batchSize(final int batchSize) {
            this.batchSize = batchSize;

            return this;
        }

        /**
         * Sets the pause between consecutive batch executions. The pause is uninterruptible: if the current thread is
         * interrupted while waiting, the delay still completes and the thread's interrupt status is restored.
         *
         * @param delay the delay between completed batches; must not be {@code null}, negative, or too large to represent in milliseconds
         * @return this builder
         * @throws IllegalArgumentException if {@code delay} is {@code null}, negative, or too large to represent in milliseconds
         */
        public DatasetImportBuilder batchInterval(final Duration delay) throws IllegalArgumentException {
            batchIntervalInMillis = toBatchIntervalMillis(delay);

            return this;
        }

        /**
         * Supplies a per-column {@link Type} map used to bind statement parameters. Every dataset column is still
         * bound, in dataset column order; a column without an entry is bound by its value's runtime type. Values must already be
         * compatible with their handlers; no conversion is performed before binding.
         * Mutually exclusive with {@link #columns(Collection)} and {@link #parameterSetter(Throwables.BiConsumer)}.
         *
         * @param columnTypes a map of column name to {@link Type}; keys must be columns of the dataset. {@code null} or empty clears any previously
         *        configured type map and binds every column by its value's runtime type. The supplied map is copied.
         * @return this builder
         */
        @SuppressWarnings("rawtypes")
        public DatasetImportBuilder columnTypes(final Map<String, ? extends Type> columnTypes) {
            columnTypeMap = N.isEmpty(columnTypes) ? null : new LinkedHashMap<>(columnTypes);

            return this;
        }

        /**
         * Supplies a custom setter that maps each row to the statement parameters, giving full control over
         * how values are bound. Mutually exclusive with {@link #columns(Collection)} and
         * {@link #columnTypes(Map)}.
         *
         * @param parameterSetter a BiConsumer that sets the parameters of the {@link PreparedQuery} for each row; must not be {@code null}
         * @return this builder
         * @throws IllegalArgumentException if {@code parameterSetter} is {@code null}
         */
        public DatasetImportBuilder parameterSetter(final Throwables.BiConsumer<? super PreparedQuery, ? super Object[], SQLException> parameterSetter)
                throws IllegalArgumentException {
            N.checkArgNotNull(parameterSetter, cs.parameterSetter);

            this.parameterSetter = parameterSetter;

            return this;
        }

        /**
         * Runs the import against a connection obtained from the given DataSource. The connection is released
         * back to the DataSource when the import completes.
         *
         * @param targetDataSource the DataSource to obtain a database connection from
         * @param insertSql the SQL insert statement with placeholders
         * @return the number of source rows submitted; not the sum of JDBC update counts
         * @throws IllegalArgumentException if more than one value-mapping strategy is configured, {@code batchSize <= 0}, a configured column or
         *         column-type key is not a column of the dataset, or a mapped type is {@code null}, or if {@code targetDataSource} is {@code null},
         *         or {@code insertSql} is {@code null} or blank
         * @throws UncheckedSQLException if connection acquisition fails; connection acquisition follows
         *         {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
         * @throws SQLException if executing the configured transfer, reading or binding rows, or closing owned JDBC resources fails
         */
        public int to(final javax.sql.DataSource targetDataSource, final String insertSql)
                throws IllegalArgumentException, UncheckedSQLException, SQLException {
            final int[] selectedColumnIndices = validateConfiguration();

            N.checkArgNotNull(targetDataSource, cs.targetDataSource);
            N.checkArgNotBlank(insertSql, cs.insertSql);

            final Connection conn = JdbcUtil.getConnection(targetDataSource);
            Throwable primaryFailure = null;

            try {
                return importToConnection(conn, insertSql, selectedColumnIndices);
            } catch (final Throwable e) {
                primaryFailure = e;
                throw e;
            } finally {
                JdbcUtil.releaseConnectionAfter(conn, targetDataSource, primaryFailure);
            }
        }

        /**
         * Runs the import against the given Connection.
         *
         * @param conn the Connection to the database
         * @param insertSql the SQL insert statement with placeholders
         * @return the number of source rows submitted; not the sum of JDBC update counts
         * @throws IllegalArgumentException if more than one value-mapping strategy is configured, {@code batchSize <= 0}, a configured column or
         *         column-type key is not a column of the dataset, or a mapped type is {@code null}, or {@code conn} is {@code null},
         *         or {@code insertSql} is {@code null} or blank
         * @throws SQLException if executing the configured transfer, reading or binding rows, or closing owned JDBC resources fails
         */
        public int to(final Connection conn, final String insertSql) throws IllegalArgumentException, SQLException {
            final int[] selectedColumnIndices = validateConfiguration();
            N.checkArgNotNull(conn, cs.conn);
            N.checkArgNotBlank(insertSql, cs.insertSql);

            return importToConnection(conn, insertSql, selectedColumnIndices);
        }

        /**
         * Prepares {@code insertSql} on {@code conn}, runs the import with it and closes the statement.
         *
         * @param conn the connection to the database (not closed by this method)
         * @param insertSql the SQL insert statement with placeholders
         * @param selectedColumnIndices the column indices returned by {@link #validateConfiguration()}
         * @return the number of source rows submitted
         * @throws SQLException if preparing or closing the statement, or the import itself, fails
         */
        private int importToConnection(final Connection conn, final String insertSql, final int[] selectedColumnIndices) throws SQLException {
            return JdbcFailures.useAndClose(JdbcUtil.prepareStatement(conn, insertSql), stmt -> importToStatement(stmt, selectedColumnIndices));
        }

        /**
         * Runs the import against the given PreparedStatement. The statement is not closed by this method.
         *
         * <p>On failure, the pending batch is cleared best-effort if this transfer attempted to queue rows.
         * Cleanup failures are suppressed on the original failure; already executed batches are not rolled back.</p>
         *
         * @param stmt the PreparedStatement to be used for the import (will not be closed by this method)
         * @return the number of source rows submitted; not the sum of JDBC update counts
         * @throws IllegalArgumentException if more than one value-mapping strategy is configured, {@code batchSize <= 0}, a configured column or
         *         column-type key is not a column of the dataset, or a mapped type is {@code null}, or if {@code stmt} is {@code null}
         * @throws SQLException if executing the configured transfer, or reading or binding rows fails
         */
        public int to(final PreparedStatement stmt) throws IllegalArgumentException, SQLException {
            final int[] selectedColumnIndices = validateConfiguration();
            N.checkArgNotNull(stmt, cs.stmt);

            return importToStatement(stmt, selectedColumnIndices);
        }

        /**
         * Runs the import with the configured value-mapping strategy: the parameter setter, the column-type map, or
         * the selected (default: all) columns.
         *
         * @param stmt the insert statement (not closed by this method)
         * @param selectedColumnIndices the column indices returned by {@link #validateConfiguration()}; used only by
         *        the column strategy
         * @return the number of source rows submitted
         * @throws SQLException if reading or binding rows, or adding or executing a batch, fails
         */
        private int importToStatement(final PreparedStatement stmt, final int[] selectedColumnIndices) throws SQLException {
            if (parameterSetter != null) {
                return importData(dataset, filter, stmt, batchSize, batchIntervalInMillis, parameterSetter);
            } else if (N.notEmpty(columnTypeMap)) {
                return importDataWithValidatedColumnTypes(dataset, filter, stmt, batchSize, batchIntervalInMillis, columnTypeMap);
            } else {
                return importSelectedColumns(dataset, selectedColumnIndices, filter, stmt, batchSize, batchIntervalInMillis);
            }
        }

        /**
         * Validates the builder configuration before a terminal {@code to(...)} runs, and resolves the columns to
         * import once for that run.
         *
         * @return the dataset indices of the configured columns (all columns when none are configured), in
         *         parameter order; {@code null} when a {@code columnTypes} or {@code parameterSetter} strategy is
         *         configured instead
         * @throws IllegalArgumentException if more than one value-mapping strategy ({@code columns}, {@code columnTypes}, {@code parameterSetter})
         *         is configured, {@code batchSize <= 0}, {@code batchIntervalInMillis < 0}, a selected column or type-map key is absent from the
         *         dataset, or a mapped type is {@code null}
         */
        private int[] validateConfiguration() throws IllegalArgumentException {
            int configuredStrategies = 0;

            if (N.notEmpty(columnNames)) {
                configuredStrategies++;
            }

            if (N.notEmpty(columnTypeMap)) {
                configuredStrategies++;
            }

            if (parameterSetter != null) {
                configuredStrategies++;
            }

            if (configuredStrategies > 1) {
                throw new IllegalArgumentException("Only one of 'columns', 'columnTypes' or 'parameterSetter' can be configured for a single import");
            }

            N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0,
                    "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative", batchSize, batchIntervalInMillis);

            checkImportColumnTypes(dataset, columnTypeMap);

            return parameterSetter == null && N.isEmpty(columnTypeMap)
                    ? resolveImportColumnIndices(dataset, N.isEmpty(columnNames) ? N.emptyList() : columnNames)
                    : null;
        }
    }

    /**
     * Creates a fluent builder for importing the elements of an {@link Iterator} into a database table, one row per element.
     *
     * <p>Configure how an element becomes a database row with {@link RowImportBuilder#parameterSetter(Throwables.BiConsumer)},
     * optionally skipping elements with {@link RowImportBuilder#filter(Predicate)}. The iterator is not closed by this
     * builder.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * long n = DataTransferUtil.importFrom(users.iterator())
     *         .parameterSetter((q, u) -> { q.setLong(1, u.getId()); q.setString(2, u.getName()); })
     *         .to(dataSource, "INSERT INTO users (id, name) VALUES (?, ?)");
     * }</pre>
     *
     * @param <T> the iterator element type
     * @param iter the iterator whose elements will be imported (must not be {@code null})
     * @return a {@link RowImportBuilder} over the iterator's elements
     * @throws IllegalArgumentException if {@code iter} is {@code null}
     * @see #importData(Iterator, PreparedStatement, int, long, Throwables.BiConsumer)
     */
    @Beta
    public static <T> RowImportBuilder<T> importFrom(final Iterator<? extends T> iter) throws IllegalArgumentException {
        N.checkArgNotNull(iter, cs.iter);

        return new RowImportBuilder<>(iter, null, null);
    }

    /**
     * Creates a fluent builder for importing the rows of a CSV {@link File} into a database table.
     *
     * <p>The first record is treated as a header and skipped; every subsequent record is tokenized (using the current
     * {@link CsvUtil} parser) and exposed to the builder as a {@code String[]} of column values. Bind each row with
     * {@link RowImportBuilder#parameterSetter(Throwables.BiConsumer)}, optionally skipping rows with
     * {@link RowImportBuilder#filter(Predicate)}. The file is opened when a terminal
     * {@code to(...)} runs and closed before it returns.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * long n = DataTransferUtil.importCsvFrom(new File("users.csv"))
     *         .filter(row -> Integer.parseInt(row[1]) >= 18)
     *         .parameterSetter((q, row) -> { q.setString(1, row[0]); q.setInt(2, Integer.parseInt(row[1])); })
     *         .to(connection, "INSERT INTO users (name, age) VALUES (?, ?)");
     * }</pre>
     *
     * @param file the CSV file to import (must not be {@code null})
     * @return a {@link RowImportBuilder} over the CSV rows ({@code String[]} per row)
     * @throws IllegalArgumentException if {@code file} is {@code null}
     * @see #importCsvFrom(Reader)
     */
    @Beta
    public static RowImportBuilder<String[]> importCsvFrom(final File file) throws IllegalArgumentException {
        N.checkArgNotNull(file, cs.file);

        return new RowImportBuilder<>(null, null, file);
    }

    /**
     * Creates a fluent builder for importing the rows of CSV data read from a {@link Reader} into a database table.
     *
     * <p>The first record is treated as a header and skipped; each subsequent record is tokenized into a {@code String[]}.
     * See {@link #importCsvFrom(File)} for configuration. The caller-supplied {@code Reader} is NOT closed by this builder.</p>
     *
     * @param reader the reader supplying CSV data (must not be {@code null}); not closed by this builder
     * @return a {@link RowImportBuilder} over the CSV rows ({@code String[]} per row)
     * @throws IllegalArgumentException if {@code reader} is {@code null}
     * @see #importCsvFrom(File)
     */
    @Beta
    public static RowImportBuilder<String[]> importCsvFrom(final Reader reader) throws IllegalArgumentException {
        N.checkArgNotNull(reader, cs.reader);

        return new RowImportBuilder<>(null, reader, null);
    }

    /**
     * A fluent builder that imports rows from an {@link Iterator} or a CSV {@link File}/{@link Reader} into a database table.
     *
     * <p>Obtain an instance via {@link DataTransferUtil#importFrom(Iterator)} (one row per element) or
     * {@link DataTransferUtil#importCsvFrom(File)} / {@link DataTransferUtil#importCsvFrom(Reader)}
     * (CSV; the header record is skipped; element type {@code String[]}). Chain the optional configuration methods, then
     * call a terminal {@code to(...)} method to run the import.</p>
     *
     * <p>A value-binding strategy must be configured via {@link #parameterSetter(Throwables.BiConsumer)} (binds each element
     * directly); the terminal {@code to(...)} throws {@link IllegalArgumentException} if it is not set.
     * {@link #filter(Predicate)} is independent and optional.</p>
     *
     * @param <T> the per-row element type ({@code String[]} for CSV import, or the iterator element type)
     * @see DataTransferUtil#importFrom(Iterator)
     * @see DataTransferUtil#importCsvFrom(File)
     */
    public static final class RowImportBuilder<T> {
        /**
         * The iterator whose elements are imported, or {@code null} when a CSV source is used; exactly one of
         * {@link #iter}, {@link #reader} and {@link #file} is set.
         */
        private final Iterator<? extends T> iter;
        /**
         * The reader supplying CSV data, or {@code null}; not closed by this builder.
         */
        private final Reader reader;
        /**
         * The CSV file to import, or {@code null}.
         */
        private final File file;
        /**
         * The filter applied to each element before binding, or {@code null} to accept every element.
         */
        private Predicate<? super T> filter;
        /**
         * The number of rows inserted per batch; must be greater than 0 when the import runs.
         */
        private int batchSize = JdbcUtil.DEFAULT_BATCH_SIZE;
        /**
         * The pause in milliseconds between consecutive batch executions; 0 means no pause.
         */
        private long batchIntervalInMillis = 0;
        /**
         * The custom setter binding each element to the statement parameters; must be configured before a
         * terminal {@code to(...)} call.
         */
        private Throwables.BiConsumer<? super PreparedQuery, ? super T, SQLException> parameterSetter;

        /**
         * Creates a builder over exactly one row source: an iterator, a CSV reader, or a CSV file.
         *
         * @param iter the iterator whose elements will be imported, or {@code null}
         * @param reader the reader supplying CSV data, or {@code null}
         * @param file the CSV file to import, or {@code null}
         */
        RowImportBuilder(final Iterator<? extends T> iter, final Reader reader, final File file) {
            this.iter = iter;
            this.reader = reader;
            this.file = file;
        }

        /**
         * Imports only the elements/rows for which the given predicate returns {@code true}.
         *
         * @param filter the row filter; must not be {@code null}
         * @return this builder
         * @throws IllegalArgumentException if {@code filter} is {@code null}
         */
        public RowImportBuilder<T> filter(final Predicate<? super T> filter) throws IllegalArgumentException {
            N.checkArgNotNull(filter, cs.filter);

            this.filter = filter;

            return this;
        }

        /**
         * Sets the number of rows inserted per batch.
         *
         * @param batchSize the batch size (must be greater than 0 when {@code to(...)} is called)
         * @return this builder
         */
        public RowImportBuilder<T> batchSize(final int batchSize) {
            this.batchSize = batchSize;

            return this;
        }

        /**
         * Sets the pause between consecutive batch executions. The pause is uninterruptible: if the current thread is
         * interrupted while waiting, the delay still completes and the thread's interrupt status is restored.
         *
         * @param delay the delay between completed batches; must not be {@code null}, negative, or too large to represent in milliseconds
         * @return this builder
         * @throws IllegalArgumentException if {@code delay} is {@code null}, negative, or too large to represent in milliseconds
         */
        public RowImportBuilder<T> batchInterval(final Duration delay) throws IllegalArgumentException {
            batchIntervalInMillis = toBatchIntervalMillis(delay);

            return this;
        }

        /**
         * Supplies a custom setter that binds each element to the insert statement parameters.
         *
         * @param parameterSetter binds the parameters of the {@link PreparedQuery} for each element; must not be {@code null}
         * @return this builder
         * @throws IllegalArgumentException if {@code parameterSetter} is {@code null}
         */
        public RowImportBuilder<T> parameterSetter(final Throwables.BiConsumer<? super PreparedQuery, ? super T, SQLException> parameterSetter)
                throws IllegalArgumentException {
            N.checkArgNotNull(parameterSetter, cs.parameterSetter);

            this.parameterSetter = parameterSetter;

            return this;
        }

        /**
         * Runs the import against a connection obtained from the given DataSource; the connection is released back to
         * the DataSource when the import completes.
         *
         * @param targetDataSource the DataSource to obtain a database connection from
         * @param insertSql the SQL insert statement with placeholders
         * @return the number of source rows submitted; not the sum of JDBC update counts
         * @throws IllegalStateException if the builder does not have exactly one source (an iterator, reader or file) configured; normally guaranteed
         *         by the factory methods
         * @throws IllegalArgumentException if {@code parameterSetter} is not configured or {@code batchSize <= 0}, or if {@code targetDataSource} is
         *         {@code null}, or the CSV file source is a directory, or a CSV row contains more fields than the header,
         *         or {@code insertSql} is {@code null} or blank
         * @throws UncheckedSQLException if connection acquisition fails; connection acquisition follows
         *         {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
         * @throws SQLException if executing the configured transfer, reading or binding rows, or closing owned JDBC resources fails
         * @throws UncheckedIOException if the CSV file source cannot be opened for reading, or reading the file/reader or closing the opened file
         *         reader fails
         * @throws ParsingException if, for a CSV source, the current {@link CsvUtil} parser cannot parse the header or a data row, for example
         *         because it contains an unterminated quoted field
         */
        public long to(final javax.sql.DataSource targetDataSource, final String insertSql)
                throws IllegalStateException, IllegalArgumentException, UncheckedSQLException, SQLException, UncheckedIOException, ParsingException {
            final Throwables.BiConsumer<? super PreparedQuery, ? super T, SQLException> setter = validateConfiguration();

            N.checkArgNotNull(targetDataSource, cs.targetDataSource);
            N.checkArgNotBlank(insertSql, cs.insertSql);

            if (file != null) {
                // WHY open the file before acquiring a connection: a missing/unreadable file fails fast without borrowing a connection.
                return importCsvFile(file, r -> importWithDataSource(targetDataSource, insertSql, stmt -> importFromCsv(r, stmt, setter)));
            }

            return importWithDataSource(targetDataSource, insertSql, stmt -> importToStatement(stmt, setter));
        }

        /**
         * Runs the import against the given Connection.
         *
         * @param conn the Connection to the database
         * @param insertSql the SQL insert statement with placeholders
         * @return the number of source rows submitted; not the sum of JDBC update counts
         * @throws IllegalStateException if the builder does not have exactly one source (an iterator, reader or file) configured; normally guaranteed
         *         by the factory methods
         * @throws IllegalArgumentException if {@code parameterSetter} is not configured or {@code batchSize <= 0}, or the CSV file source is a
         *         directory, or a CSV row contains more fields than the header, or {@code conn} is {@code null},
         *         or {@code insertSql} is {@code null} or blank
         * @throws SQLException if executing the configured transfer, reading or binding rows, or closing owned JDBC resources fails
         * @throws UncheckedIOException if the CSV file source cannot be opened for reading, or reading the file/reader or closing the opened file
         *         reader fails
         * @throws ParsingException if, for a CSV source, the current {@link CsvUtil} parser cannot parse the header or a data row, for example
         *         because it contains an unterminated quoted field
         */
        public long to(final Connection conn, final String insertSql)
                throws IllegalStateException, IllegalArgumentException, SQLException, UncheckedIOException, ParsingException {
            final Throwables.BiConsumer<? super PreparedQuery, ? super T, SQLException> setter = validateConfiguration();
            N.checkArgNotNull(conn, cs.conn);
            N.checkArgNotBlank(insertSql, cs.insertSql);

            return importToConnection(conn, insertSql, setter);
        }

        /**
         * Runs the import against the given PreparedStatement. A caller-supplied {@code Reader}/{@code Iterator} is
         * not closed; a {@code File} source is opened and closed by this method.
         *
         * <p>On failure, the pending batch is cleared best-effort if this transfer attempted to queue rows.
         * Cleanup failures are suppressed on the original failure; already executed batches are not rolled back.</p>
         *
         * @param stmt the PreparedStatement to be used for the import (will not be closed by this method)
         * @return the number of source rows submitted; not the sum of JDBC update counts
         * @throws IllegalStateException if the builder does not have exactly one source (an iterator, reader or file) configured; normally guaranteed
         *         by the factory methods
         * @throws IllegalArgumentException if {@code parameterSetter} is not configured or {@code batchSize <= 0}, or if {@code stmt} is
         *         {@code null}, or the CSV file source is a directory, or a CSV row contains more fields than the header
         * @throws SQLException if executing the configured transfer, or reading or binding rows fails
         * @throws UncheckedIOException if the CSV file source cannot be opened for reading, or reading the file/reader or closing the opened file
         *         reader fails
         * @throws ParsingException if, for a CSV source, the current {@link CsvUtil} parser cannot parse the header or a data row, for example
         *         because it contains an unterminated quoted field
         */
        public long to(final PreparedStatement stmt)
                throws IllegalStateException, IllegalArgumentException, SQLException, UncheckedIOException, ParsingException {
            final Throwables.BiConsumer<? super PreparedQuery, ? super T, SQLException> setter = validateConfiguration();
            N.checkArgNotNull(stmt, cs.stmt);

            return importToStatement(stmt, setter);
        }

        private long importWithDataSource(final javax.sql.DataSource targetDataSource, final String insertSql,
                final Throwables.Function<? super PreparedStatement, Long, SQLException> importer) throws SQLException {
            final Connection conn = JdbcUtil.getConnection(targetDataSource);
            Throwable primaryFailure = null;

            try {
                return JdbcFailures.useAndClose(JdbcUtil.prepareStatement(conn, insertSql), importer);
            } catch (final Throwable e) {
                primaryFailure = e;
                throw e;
            } finally {
                JdbcUtil.releaseConnectionAfter(conn, targetDataSource, primaryFailure);
            }
        }

        private long importToConnection(final Connection conn, final String insertSql,
                final Throwables.BiConsumer<? super PreparedQuery, ? super T, SQLException> setter)
                throws SQLException, UncheckedIOException, ParsingException {
            if (file != null) {
                // WHY open the file before preparing the statement: a missing/unreadable file fails fast without touching the database.
                return importCsvFile(file, r -> JdbcFailures.useAndClose(JdbcUtil.prepareStatement(conn, insertSql), stmt -> importFromCsv(r, stmt, setter)));
            }

            return JdbcFailures.useAndClose(JdbcUtil.prepareStatement(conn, insertSql), stmt -> importToStatement(stmt, setter));
        }

        private long importToStatement(final PreparedStatement stmt, final Throwables.BiConsumer<? super PreparedQuery, ? super T, SQLException> setter)
                throws SQLException, UncheckedIOException, ParsingException {
            if (iter != null) {
                return importData(iter, filter, stmt, batchSize, batchIntervalInMillis, setter);
            } else if (file != null) {
                return importCsvFile(file, r -> importFromCsv(r, stmt, setter));
            } else {
                return importFromCsv(reader, stmt, setter);
            }
        }

        /**
         * Validates the builder configuration once before a terminal {@code to(...)} runs.
         *
         * @return the configured parameter setter
         * @throws IllegalStateException if not exactly one row source ({@code iter}, {@code reader} or {@code file}) is set
         * @throws IllegalArgumentException if {@code parameterSetter} is not configured, {@code batchSize <= 0}, {@code batchIntervalInMillis} is
         *         negative, or the CSV file source is a directory
         */
        private Throwables.BiConsumer<? super PreparedQuery, ? super T, SQLException> validateConfiguration()
                throws IllegalStateException, IllegalArgumentException {
            int configuredSources = 0;

            if (iter != null) {
                configuredSources++;
            }

            if (reader != null) {
                configuredSources++;
            }

            if (file != null) {
                configuredSources++;
            }

            if (configuredSources != 1) {
                throw new IllegalStateException("Exactly one of 'iter', 'reader' or 'file' must be configured for a single import");
            }

            final Throwables.BiConsumer<? super PreparedQuery, ? super T, SQLException> setter = resolveSetter();
            N.checkArgument(batchSize > 0 && batchIntervalInMillis >= 0,
                    "'batchSize'=%s must be greater than 0 and 'batchIntervalInMillis'=%s can't be negative", batchSize, batchIntervalInMillis);
            N.checkArgument(file == null || !file.isDirectory(), "'file' must not be a directory: %s", file);

            return setter;
        }

        /**
         * Imports the CSV rows read from {@code r} into {@code stmt}. The first record is treated as a header and
         * skipped; the reader is not closed by this method.
         *
         * @param r the reader supplying CSV data; not closed by this method
         * @param stmt the insert statement; not closed by this method
         * @param setter the setter binding each parsed {@code String[]} row to the statement parameters
         * @return the number of rows imported
         * @throws IllegalArgumentException if the parameter setter is missing, or a CSV row contains more fields than the header
         * @throws SQLException if binding a CSV row, invoking {@code setter}, or adding or executing a batch fails
         * @throws UncheckedIOException if an I/O error occurs while reading
         * @throws ParsingException if the current {@link CsvUtil} parser cannot parse the header or a data row
         */
        @SuppressWarnings({ "unchecked", "rawtypes" })
        private long importFromCsv(final Reader r, final PreparedStatement stmt,
                final Throwables.BiConsumer<? super PreparedQuery, ? super T, SQLException> setter)
                throws IllegalArgumentException, SQLException, UncheckedIOException, ParsingException {
            // A Reader/File source is always CSV; T is String[] for the importCsvFrom(...) entry points.
            return importCsv(r, filter != null ? (Predicate) filter : ACCEPT_ALL_CSV_ROWS, stmt, batchSize, batchIntervalInMillis,
                    (Throwables.BiConsumer) setter);
        }

        /**
         * Returns the configured parameter setter.
         *
         * @return the configured parameter setter
         * @throws IllegalArgumentException if no {@code parameterSetter} has been configured
         */
        private Throwables.BiConsumer<? super PreparedQuery, ? super T, SQLException> resolveSetter() throws IllegalArgumentException {
            if (parameterSetter == null) {
                throw new IllegalArgumentException("'parameterSetter' must be configured before calling to(...)");
            }

            return parameterSetter;
        }
    }

    /**
     * Creates a fluent builder for exporting the rows of a SELECT query (run against the given
     * {@link javax.sql.DataSource}) to CSV. A connection is obtained when a terminal {@code to(...)} runs and released
     * before it returns.
     *
     * <p>It is an ergonomic alternative to the positional {@code exportCsv(DataSource, String, ...)} overloads and, via
     * {@link CsvExportBuilder#columns(Collection)}, supports column selection for BOTH
     * {@link CsvExportBuilder#to(File) File} and {@link CsvExportBuilder#to(Writer) Writer} targets.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * long n = DataTransferUtil.exportCsvFrom(dataSource, "SELECT id, name, email FROM users")
     *         .columns(List.of("id", "name"))
     *         .to(new File("users.csv"));
     * }</pre>
     *
     * @param sourceDataSource the DataSource to obtain a connection from (must not be {@code null})
     * @param selectSql the SQL query to execute (must not be {@code null} or blank); it must not contain bind parameters (named or positional), because no
     *        parameters are bound. Bind parameters are found as abacus-query's {@code ParsedSql} lexes the SQL, which ends an Oracle q-quoted
     *        literal at its first apostrophe: a {@code ?} or {@code :name} after an apostrophe inside one (as in {@code q'[it's ?]'}) is taken for
     *        a bind parameter, so use a regular literal ({@code 'it''s ?'}) or a bind-free expression there
     * @return a {@link CsvExportBuilder}
     * @throws IllegalArgumentException if {@code sourceDataSource} is {@code null}, or {@code selectSql} is {@code null} or blank
     * @see #exportCsvFrom(Connection, String)
     */
    @Beta
    public static CsvExportBuilder exportCsvFrom(final javax.sql.DataSource sourceDataSource, final String selectSql) throws IllegalArgumentException {
        N.checkArgNotNull(sourceDataSource, cs.sourceDataSource);
        N.checkArgNotBlank(selectSql, cs.selectSql);

        return new CsvExportBuilder(sourceDataSource, null, null, null, selectSql);
    }

    /**
     * Creates a fluent builder for exporting the rows of a SELECT query (run against the given {@link Connection}) to
     * CSV. The connection is NOT closed by the builder.
     *
     * @param conn the Connection to run the query against (must not be {@code null}; not closed by the builder)
     * @param selectSql the SQL query to execute (must not be {@code null} or blank); it must not contain bind parameters (named or positional), because no
     *        parameters are bound. Bind parameters are found as abacus-query's {@code ParsedSql} lexes the SQL, which ends an Oracle q-quoted
     *        literal at its first apostrophe: a {@code ?} or {@code :name} after an apostrophe inside one (as in {@code q'[it's ?]'}) is taken for
     *        a bind parameter, so use a regular literal ({@code 'it''s ?'}) or a bind-free expression there
     * @return a {@link CsvExportBuilder}
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or {@code selectSql} is {@code null} or blank
     * @see #exportCsvFrom(javax.sql.DataSource, String)
     */
    @Beta
    public static CsvExportBuilder exportCsvFrom(final Connection conn, final String selectSql) throws IllegalArgumentException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(selectSql, cs.selectSql);

        return new CsvExportBuilder(null, conn, null, null, selectSql);
    }

    /**
     * Creates a fluent builder for exporting the result of executing the given {@link PreparedStatement} to CSV. The
     * statement is executed when a terminal {@code to(...)} runs; the statement is NOT closed by the builder (the
     * {@code ResultSet} it produces is). Parameter clearing is attempted after execution, except for
     * {@link java.sql.CallableStatement}; bind parameters again before reusing the statement.
     *
     * @param stmt the PreparedStatement to execute (must not be {@code null}; not closed by the builder)
     * @return a {@link CsvExportBuilder}
     * @throws IllegalArgumentException if {@code stmt} is {@code null}
     */
    @Beta
    public static CsvExportBuilder exportCsvFrom(final PreparedStatement stmt) throws IllegalArgumentException {
        N.checkArgNotNull(stmt, cs.stmt);

        return new CsvExportBuilder(null, null, stmt, null, null);
    }

    /**
     * Creates a fluent builder for exporting the rows of the given {@link ResultSet} to CSV. Export starts with the
     * next row after its current cursor position. The {@code ResultSet} is NOT closed by the builder.
     *
     * @param rs the ResultSet to export (must not be {@code null}; not closed by the builder)
     * @return a {@link CsvExportBuilder}
     * @throws IllegalArgumentException if {@code rs} is {@code null}
     */
    @Beta
    public static CsvExportBuilder exportCsvFrom(final ResultSet rs) throws IllegalArgumentException {
        N.checkArgNotNull(rs, cs.rs);

        return new CsvExportBuilder(null, null, null, rs, null);
    }

    /**
     * A fluent builder that exports the rows of a query/result to CSV. Obtain an instance via one of the
     * {@code exportCsvFrom(...)} factory methods ({@link DataTransferUtil#exportCsvFrom(javax.sql.DataSource, String)},
     * {@link DataTransferUtil#exportCsvFrom(Connection, String)}, {@link DataTransferUtil#exportCsvFrom(PreparedStatement)} or
     * {@link DataTransferUtil#exportCsvFrom(ResultSet)}), optionally restrict the columns with
     * {@link #columns(Collection)}, then write to a {@link File} or a {@link Writer} with a terminal
     * {@code to(...)} call.
     *
     * <p>The exported CSV always starts with a header row of column labels. A caller-supplied
     * {@code Connection}/{@code PreparedStatement}/{@code ResultSet} is never closed; a {@code DataSource} connection is
     * obtained and released by the terminal. A {@code File} target is created if it does not exist; a {@code Writer}
     * target is flushed but not closed.</p>
     *
     * @see DataTransferUtil#exportCsvFrom(javax.sql.DataSource, String)
     */
    public static final class CsvExportBuilder {
        /**
         * The DataSource to obtain a connection from, or {@code null}; exactly one of {@link #dataSource},
         * {@link #conn}, {@link #stmt} and {@link #rs} is set.
         */
        private final javax.sql.DataSource dataSource;
        /**
         * The Connection to run the query against, or {@code null}; not closed by this builder.
         */
        private final Connection conn;
        /**
         * The PreparedStatement to execute, or {@code null}; not closed by this builder.
         */
        private final PreparedStatement stmt;
        /**
         * The ResultSet to export, or {@code null}; not closed by this builder.
         */
        private final ResultSet rs;
        /**
         * The SELECT query to run when the source is a DataSource or Connection; {@code null} when a statement
         * or result set is supplied.
         */
        private final String selectSql;
        /**
         * The columns to export, or {@code null} to export all result columns.
         */
        private Collection<String> columnNames;

        /**
         * Creates a builder over exactly one query source: a DataSource, a Connection, a PreparedStatement,
         * or a ResultSet.
         *
         * @param dataSource the DataSource to obtain a connection from, or {@code null}
         * @param conn the Connection to run the query against, or {@code null}
         * @param stmt the PreparedStatement to execute, or {@code null}
         * @param rs the ResultSet to export, or {@code null}
         * @param selectSql the SQL query to execute, or {@code null} when a statement/result set is supplied
         */
        CsvExportBuilder(final javax.sql.DataSource dataSource, final Connection conn, final PreparedStatement stmt, final ResultSet rs,
                final String selectSql) {
            this.dataSource = dataSource;
            this.conn = conn;
            this.stmt = stmt;
            this.rs = rs;
            this.selectSql = selectSql;
        }

        /**
         * Restricts the export to the named columns (matched against the query's result-set column labels), in the
         * order they appear in the result. Matching is case-sensitive. Each requested label selects its first
         * occurrence once, even when requested repeatedly. {@code null} or empty exports all columns, including duplicates.
         *
         * @param columns the column names to export; {@code null} for all columns. The supplied collection is copied.
         * @return this builder
         * @throws IllegalArgumentException if {@code columns} contains a {@code null} element
         */
        public CsvExportBuilder columns(final Collection<String> columns) throws IllegalArgumentException {
            // WHY: checked here, before the terminal obtains a connection and runs the SELECT (only then did it fail).
            checkNoNullColumnNames(columns);

            columnNames = N.isEmpty(columns) ? null : new ArrayList<>(columns);

            return this;
        }

        /**
         * Runs the export and writes the CSV to the given {@link File} (created if it does not exist; an existing file is truncated).
         *
         * @param output the file to write to; created if it doesn't exist, truncated if it does, and its parent directory must already exist
         * @return the number of rows exported
         * @throws IllegalStateException if the builder does not have exactly one query source (a DataSource, Connection, PreparedStatement or
         *         ResultSet) configured; normally guaranteed by the factory methods
         * @throws IllegalArgumentException if {@code output} is {@code null} or a directory, the configured SQL is blank, contains parameter
         *         placeholders, or cannot be parsed (for example it mixes parameter styles), or a configured column name is not present in the query
         *         result, or if database metadata reports a {@code null} or blank product name
         * @throws UncheckedSQLException if acquiring the source connection or reading database metadata fails when using a DataSource or Connection;
         *         connection acquisition follows {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
         * @throws SQLException if preparing or executing the SELECT, reading result-set metadata or rows, configuring fetch settings, or closing owned
         *         JDBC resources fails
         * @throws UncheckedIOException if {@code output} cannot be created or opened for writing, or writing, flushing, or closing its file writer
         *         fails;
         *         also if reading or formatting a column value fails with abacus-common's {@link com.landawn.abacus.exception.UncheckedIOException}
         *         (for example in a custom {@code Type} or row source), rethrown as this exception
         */
        public long to(final File output) throws IllegalStateException, IllegalArgumentException, UncheckedSQLException, SQLException, UncheckedIOException {
            N.checkArgNotNull(output, cs.output);
            N.checkArgument(!output.isDirectory(), "'output' must not be a directory: %s", output);

            return export(r -> exportCsv(r, columnNames, output));
        }

        /**
         * Runs the export and writes the CSV to the given {@link Writer} (flushed, but not closed).
         *
         * @param output the writer to write to
         * @return the number of rows exported
         * @throws IllegalStateException if the builder does not have exactly one query source (a DataSource, Connection, PreparedStatement or
         *         ResultSet) configured; normally guaranteed by the factory methods
         * @throws IllegalArgumentException if {@code output} is {@code null}, the configured SQL is blank, contains parameter placeholders,
         *         or cannot be parsed (for example it mixes parameter styles), or a configured column name is not present in the query
         *         result, or if database metadata reports a {@code null} or blank product name
         * @throws UncheckedSQLException if acquiring the source connection or reading database metadata fails when using a DataSource or Connection;
         *         connection acquisition follows {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
         * @throws SQLException if preparing or executing the SELECT, reading result-set metadata or rows, configuring fetch settings, or closing owned
         *         JDBC resources fails
         * @throws UncheckedIOException if writing or flushing CSV data to {@code output} fails;
         *         also if reading or formatting a column value fails with abacus-common's {@link com.landawn.abacus.exception.UncheckedIOException}
         *         (for example in a custom {@code Type} or row source), rethrown as this exception
         */
        public long to(final Writer output) throws IllegalStateException, IllegalArgumentException, UncheckedSQLException, SQLException, UncheckedIOException {
            N.checkArgNotNull(output, cs.output);

            return export(r -> exportCsv(r, columnNames, output));
        }

        /**
         * Runs the export against the single configured query source, obtaining and releasing the connection,
         * statement and result set as appropriate for the source kind.
         *
         * @param exporter writes the result set rows to the CSV target
         * @return the number of rows exported
         * @throws IllegalStateException if not exactly one query source ({@code dataSource}, {@code conn}, {@code stmt} or {@code rs}) is configured
         * @throws IllegalArgumentException if the configured SQL is blank, contains parameter placeholders, or cannot be parsed, or the exporter
         *         requests a {@code null} or missing column, or if database metadata reports a {@code null} or blank product name
         * @throws UncheckedSQLException if acquiring the source connection or reading database metadata fails when using a DataSource or Connection;
         *         connection acquisition follows {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
         * @throws SQLException if preparing or executing the SELECT, reading result-set metadata or rows, configuring fetch settings, or closing owned
         *         JDBC resources fails
         * @throws UncheckedIOException if the exporter cannot write the CSV output.
         */
        private long export(final Jdbc.ResultExtractor<Long> exporter)
                throws IllegalStateException, IllegalArgumentException, UncheckedSQLException, SQLException, UncheckedIOException {
            assertSingleSource();

            ParsedSql sql = null;

            if (dataSource != null || conn != null) {
                N.checkArgNotBlank(selectSql, cs.selectSql);
                // Reject unparsable or parameterized SQL before a connection is acquired.
                sql = ParsedSql.parse(selectSql);
                N.checkArgument(sql.parameterCount() == 0, "'selectSql' must not contain parameter placeholders: %s", selectSql);
            }

            if (rs != null) {
                return exporter.apply(rs);
            } else if (stmt != null) {
                return JdbcFailures.useAndClose(JdbcUtil.executeQuery(stmt), exporter);
            } else if (conn != null) {
                return exportFromConnection(conn, sql, exporter);
            } else {
                final Connection c = JdbcUtil.getConnection(dataSource);
                Throwable primaryFailure = null;

                try {
                    return exportFromConnection(c, sql, exporter);
                } catch (final Throwable e) {
                    primaryFailure = e;
                    throw e;
                } finally {
                    JdbcUtil.releaseConnectionAfter(c, dataSource, primaryFailure);
                }
            }
        }

        /**
         * Checks that the builder has exactly one query source before running the export.
         *
         * @throws IllegalStateException if no source or more than one source is configured
         */
        private void assertSingleSource() throws IllegalStateException {
            int configuredSources = 0;

            if (dataSource != null) {
                configuredSources++;
            }

            if (conn != null) {
                configuredSources++;
            }

            if (stmt != null) {
                configuredSources++;
            }

            if (rs != null) {
                configuredSources++;
            }

            if (configuredSources != 1) {
                throw new IllegalStateException("Exactly one of 'dataSource', 'conn', 'stmt' or 'rs' must be configured for a single export");
            }
        }

    }

    /**
     * Creates a fluent builder for copying the rows of a SELECT query from a source {@link javax.sql.DataSource}
     * into a target table, using explicit SELECT and INSERT SQL.
     *
     * <p>The returned {@link CopyFromDataSource} lets you configure {@code fetchSize}, {@code batchSize},
     * {@code batchInterval} and a custom {@code parameterSetter} through chained calls, then run the copy
     * with {@link CopyFromDataSource#to(javax.sql.DataSource, String)}. It is an ergonomic alternative to the
     * positional {@code copy(DataSource, String, ..., DataSource, String, ...)} overloads.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * long copied = DataTransferUtil.copyFrom(sourceDataSource, "SELECT id, name FROM users WHERE active = true")
     *         .fetchSize(50000)
     *         .batchSize(5000)
     *         .to(targetDataSource, "INSERT INTO active_users (id, name) VALUES (?, ?)");
     * }</pre>
     *
     * @param sourceDataSource the data source to read from (must not be {@code null})
     * @param selectSql the SQL query selecting the rows to copy (must not be {@code null} or blank); it must not contain bind parameters (named or
     *        positional), because no parameters are bound. Bind parameters are found as abacus-query's {@code ParsedSql} lexes the SQL, which ends
     *        an Oracle q-quoted literal at its first apostrophe: a {@code ?} or {@code :name} after an apostrophe inside one (as in
     *        {@code q'[it's ?]'}) is taken for a bind parameter, so use a regular literal ({@code 'it''s ?'}) or a bind-free expression there
     * @return a {@link CopyFromDataSource} for configuring and running the copy
     * @throws IllegalArgumentException if {@code sourceDataSource} is {@code null}, or {@code selectSql} is {@code null} or blank
     * @see CopyFromDataSource
     * @see #copy(javax.sql.DataSource, String, javax.sql.DataSource, String)
     */
    @Beta
    public static CopyFromDataSource copyFrom(final javax.sql.DataSource sourceDataSource, final String selectSql) throws IllegalArgumentException {
        N.checkArgNotNull(sourceDataSource, cs.sourceDataSource);
        N.checkArgNotBlank(selectSql, cs.selectSql);

        return new CopyFromDataSource(sourceDataSource, selectSql);
    }

    /**
     * Creates a fluent builder for copying the rows of a SELECT query from a source {@link Connection} into a
     * target table on another {@link Connection}, using explicit SELECT and INSERT SQL.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * long copied = DataTransferUtil.copyFrom(sourceConn, "SELECT * FROM orders")
     *         .batchSize(1000)
     *         .batchInterval(Duration.ofMillis(100))
     *         .to(targetConn, "INSERT INTO orders_archive VALUES (?, ?, ?, ?)");
     * }</pre>
     *
     * @param sourceConn the connection to read from (must not be {@code null})
     * @param selectSql the SQL query selecting the rows to copy (must not be {@code null} or blank); it must not contain bind parameters (named or
     *        positional), because no parameters are bound. Bind parameters are found as abacus-query's {@code ParsedSql} lexes the SQL, which ends
     *        an Oracle q-quoted literal at its first apostrophe: a {@code ?} or {@code :name} after an apostrophe inside one (as in
     *        {@code q'[it's ?]'}) is taken for a bind parameter, so use a regular literal ({@code 'it''s ?'}) or a bind-free expression there
     * @return a {@link CopyFromConnection} for configuring and running the copy
     * @throws IllegalArgumentException if {@code sourceConn} is {@code null}, or {@code selectSql} is {@code null} or blank
     * @see CopyFromConnection
     * @see #copy(Connection, String, Connection, String)
     */
    @Beta
    public static CopyFromConnection copyFrom(final Connection sourceConn, final String selectSql) throws IllegalArgumentException {
        N.checkArgNotNull(sourceConn, cs.sourceConn);
        N.checkArgNotBlank(selectSql, cs.selectSql);

        return new CopyFromConnection(sourceConn, selectSql);
    }

    /**
     * Creates a fluent builder for copying the rows produced by a source {@link PreparedStatement} into a
     * target {@link PreparedStatement}.
     *
     * <p>Because the select statement is supplied directly, the fetch size is whatever the caller configured on
     * it; the builder does not expose {@code fetchSize}. Parameter clearing is attempted after execution, except
     * for {@link java.sql.CallableStatement}; bind parameters again before reusing the select statement.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * long copied = DataTransferUtil.copyFrom(selectStmt)
     *         .batchSize(1000)
     *         .parameterSetter((pq, rs) -> { pq.setLong(1, rs.getLong(1)); pq.setString(2, rs.getString(2)); })
     *         .to(insertStmt);
     * }</pre>
     *
     * @param selectStmt the statement that produces the rows to copy (must not be {@code null}; not closed by the copy)
     * @return a {@link CopyFromStatement} for configuring and running the copy
     * @throws IllegalArgumentException if {@code selectStmt} is {@code null}
     * @see CopyFromStatement
     * @see #copy(PreparedStatement, PreparedStatement, int, long, Throwables.BiConsumer)
     */
    @Beta
    public static CopyFromStatement copyFrom(final PreparedStatement selectStmt) throws IllegalArgumentException {
        N.checkArgNotNull(selectStmt, cs.selectStmt);

        return new CopyFromStatement(selectStmt);
    }

    /**
     * Creates a fluent builder for copying a whole table (or selected columns) from a source
     * {@link javax.sql.DataSource} to a target table, generating the SELECT and INSERT SQL from the table schema.
     *
     * <p>The returned {@link CopyTableFromDataSource} lets you configure {@link CopyTableFromDataSource#columns(Collection)},
     * {@link CopyTableFromDataSource#fetchSize(int)}, {@link CopyTableFromDataSource#batchSize(int)}, and
     * {@link CopyTableFromDataSource#batchInterval(Duration)}, then run the copy with
     * {@link CopyTableFromDataSource#to(javax.sql.DataSource, String)}.</p>
     *
     * <p>When copying all columns, their source order is preserved in the target INSERT. Identifier quoting is
     * disabled; the terminal {@code to(...)} call rejects explicit delimiters, non-simple/common reserved names,
     * and metadata labels whose spelling would change under unquoted-identifier case folding.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Copy the whole table to a backup table
     * long copied = DataTransferUtil.copyTable(sourceDataSource, "users").to(targetDataSource, "users_backup");
     *
     * // Copy selected columns with a custom batch size
     * long partial = DataTransferUtil.copyTable(sourceDataSource, "users")
     *         .columns(List.of("id", "name", "email"))
     *         .batchSize(10000)
     *         .to(targetDataSource, "users_lite");
     * }</pre>
     *
     * @param sourceDataSource the data source to read from (must not be {@code null})
     * @param sourceTableName the name of the source table (must not be blank)
     * @return a {@link CopyTableFromDataSource} for configuring and running the copy
     * @throws IllegalArgumentException if {@code sourceDataSource} is {@code null}, or {@code sourceTableName} is {@code null} or blank
     * @see CopyTableFromDataSource
     * @see #copy(javax.sql.DataSource, javax.sql.DataSource, String, String)
     */
    @Beta
    public static CopyTableFromDataSource copyTable(final javax.sql.DataSource sourceDataSource, final String sourceTableName) throws IllegalArgumentException {
        N.checkArgNotNull(sourceDataSource, cs.sourceDataSource);
        N.checkArgNotBlank(sourceTableName, cs.sourceTableName);

        return new CopyTableFromDataSource(sourceDataSource, sourceTableName);
    }

    /**
     * Creates a fluent builder for copying a whole table (or selected columns) from a source {@link Connection}
     * to a target table on another {@link Connection}, generating the SELECT and INSERT SQL from the table schema.
     *
     * <p>The returned {@link CopyTableFromConnection} lets you configure {@link CopyTableFromConnection#columns(Collection)},
     * {@link CopyTableFromConnection#fetchSize(int)}, {@link CopyTableFromConnection#batchSize(int)}, and
     * {@link CopyTableFromConnection#batchInterval(Duration)}, then run the copy with
     * {@link CopyTableFromConnection#to(Connection, String)}.</p>
     *
     * <p>When copying all columns, their source order is preserved in the target INSERT. Identifier quoting is
     * disabled; the terminal {@code to(...)} call rejects explicit delimiters, non-simple/common reserved names,
     * and metadata labels whose spelling would change under unquoted-identifier case folding.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * long copied = DataTransferUtil.copyTable(sourceConn, "users")
     *         .columns(List.of("id", "name"))
     *         .to(targetConn, "users_backup");
     * }</pre>
     *
     * @param sourceConn the connection to read from (must not be {@code null})
     * @param sourceTableName the name of the source table (must not be blank)
     * @return a {@link CopyTableFromConnection} for configuring and running the copy
     * @throws IllegalArgumentException if {@code sourceConn} is {@code null}, or {@code sourceTableName} is {@code null} or blank
     * @see CopyTableFromConnection
     * @see #copy(Connection, Connection, String, String)
     */
    @Beta
    public static CopyTableFromConnection copyTable(final Connection sourceConn, final String sourceTableName) throws IllegalArgumentException {
        N.checkArgNotNull(sourceConn, cs.sourceConn);
        N.checkArgNotBlank(sourceTableName, cs.sourceTableName);

        return new CopyTableFromConnection(sourceConn, sourceTableName);
    }

    /**
     * A fluent builder that copies the rows of a SELECT query from a source {@link javax.sql.DataSource} into a
     * target table. Obtain an instance via {@link DataTransferUtil#copyFrom(javax.sql.DataSource, String)}, chain
     * any of the optional configuration methods ({@link #fetchSize(int)}, {@link #batchSize(int)},
     * {@link #batchInterval(Duration)}, {@link #parameterSetter(Throwables.BiConsumer)}), then call the terminal
     * {@link #to(javax.sql.DataSource, String)} to run the copy. Each configuration method returns {@code this}.
     *
     * <p>Connections are obtained from the source and target data sources and released back to them when the
     * copy completes. If both data sources yield the same connection, directly or through Spring {@code ConnectionProxy}
     * wrappers (for example one DataSource inside a Spring-managed transaction), MySQL/MariaDB streaming of the source is
     * not enabled; see the {@link DataTransferUtil} class documentation.</p>
     *
     * @see DataTransferUtil#copyFrom(javax.sql.DataSource, String)
     */
    public static final class CopyFromDataSource {
        /**
         * The data source to read from; never {@code null}.
         */
        private final javax.sql.DataSource sourceDataSource;
        /**
         * The SELECT query producing the rows to copy; never {@code null}.
         */
        private final String selectSql;
        /**
         * The JDBC fetch-size hint for reading the source; must be {@code >= 0} when the copy runs.
         */
        private SourceFetch fetchSize = SourceFetch.DEFAULT;
        /**
         * The number of rows inserted into the target per batch; must be greater than 0 when the copy runs.
         */
        private int batchSize = JdbcUtil.DEFAULT_BATCH_SIZE;
        /**
         * The pause in milliseconds between consecutive batch executions; 0 means no pause.
         */
        private long batchIntervalInMillis = 0;
        /**
         * The custom setter mapping each source row to the insert parameters, or {@code null} to copy all
         * columns by index.
         */
        private Throwables.BiConsumer<? super PreparedQuery, ? super ResultSet, SQLException> parameterSetter;

        /**
         * Creates a builder for copying the rows of the given SELECT query from the given DataSource.
         *
         * @param sourceDataSource the data source to read from
         * @param selectSql the SQL query selecting the rows to copy
         */
        CopyFromDataSource(final javax.sql.DataSource sourceDataSource, final String selectSql) {
            this.sourceDataSource = sourceDataSource;
            this.selectSql = selectSql;
        }

        /**
         * Sets the JDBC fetch-size hint for the source query. The driver may ignore this hint or reject it.
         * An explicit size, including zero, bypasses automatic adjustment for a row limit. On MySQL or MariaDB,
         * separate connections use {@link Integer#MIN_VALUE} for streaming instead.
         *
         * @param fetchSize the JDBC fetch-size hint; must be {@code >= 0} when {@code to(...)} is called
         * @return this builder
         */
        public CopyFromDataSource fetchSize(final int fetchSize) {
            this.fetchSize = new SourceFetch(fetchSize, true);

            return this;
        }

        /**
         * Sets the number of rows inserted into the target per batch.
         *
         * @param batchSize the batch size (must be greater than 0 when {@code to(...)} is called)
         * @return this builder
         */
        public CopyFromDataSource batchSize(final int batchSize) {
            this.batchSize = batchSize;

            return this;
        }

        /**
         * Sets the pause between consecutive batch executions. The pause is uninterruptible: if the current thread is
         * interrupted while waiting, the delay still completes and the thread's interrupt status is restored.
         *
         * @param delay the delay between completed batches; must not be {@code null}, negative, or too large to represent in milliseconds
         * @return this builder
         * @throws IllegalArgumentException if {@code delay} is {@code null}, negative, or too large to represent in milliseconds
         */
        public CopyFromDataSource batchInterval(final Duration delay) throws IllegalArgumentException {
            batchIntervalInMillis = toBatchIntervalMillis(delay);

            return this;
        }

        /**
         * Sets a custom setter mapping each source {@link ResultSet} row to the target insert parameters. When not configured,
         * all columns are copied by index.
         *
         * @param parameterSetter the parameter setter; must not be {@code null}
         * @return this builder
         * @throws IllegalArgumentException if {@code parameterSetter} is {@code null}
         */
        public CopyFromDataSource parameterSetter(final Throwables.BiConsumer<? super PreparedQuery, ? super ResultSet, SQLException> parameterSetter)
                throws IllegalArgumentException {
            N.checkArgNotNull(parameterSetter, cs.parameterSetter);

            this.parameterSetter = parameterSetter;

            return this;
        }

        /**
         * Runs the copy into the given target DataSource and insert SQL.
         *
         * @param targetDataSource the data source to write to
         * @param insertSql the SQL insert statement with placeholders matching the selected columns
         * @return the number of rows copied
         * @throws IllegalArgumentException if {@code targetDataSource} is {@code null}, {@code insertSql} is {@code null} or blank, the configured
         *         {@code selectSql} contains bind parameters or cannot be parsed (for example it mixes parameter styles), {@code fetchSize < 0},
         *         or {@code batchSize <= 0}, or if database metadata reports a {@code null} or blank product name
         * @throws UncheckedSQLException if connection acquisition fails, or if reading database metadata fails; connection acquisition follows
         *         {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
         * @throws SQLException if executing the configured transfer, reading or binding rows, or closing owned JDBC resources fails
         */
        public long to(final javax.sql.DataSource targetDataSource, final String insertSql)
                throws IllegalArgumentException, UncheckedSQLException, SQLException {
            return copy(sourceDataSource, selectSql, fetchSize, targetDataSource, insertSql, batchSize, batchIntervalInMillis,
                    parameterSetter != null ? parameterSetter : supplierOfStmtSetterByRS.get());
        }
    }

    /**
     * A fluent builder that copies the rows of a SELECT query between two {@link Connection}s. Obtain an instance
     * via {@link DataTransferUtil#copyFrom(Connection, String)}, chain any of the optional configuration methods
     * ({@link #fetchSize(int)}, {@link #batchSize(int)}, {@link #batchInterval(Duration)},
     * {@link #parameterSetter(Throwables.BiConsumer)}), then call the terminal {@link #to(Connection, String)} to run
     * the copy. Each configuration method returns {@code this}.
     *
     * <p>Neither the source nor the target connection is closed by the copy; the caller retains ownership.</p>
     *
     * @see DataTransferUtil#copyFrom(Connection, String)
     */
    public static final class CopyFromConnection {
        /**
         * The connection to read from; never {@code null}.
         */
        private final Connection sourceConn;
        /**
         * The SELECT query producing the rows to copy; never {@code null}.
         */
        private final String selectSql;
        /**
         * The JDBC fetch-size hint for reading the source; must be {@code >= 0} when the copy runs.
         */
        private SourceFetch fetchSize = SourceFetch.DEFAULT;
        /**
         * The number of rows inserted into the target per batch; must be greater than 0 when the copy runs.
         */
        private int batchSize = JdbcUtil.DEFAULT_BATCH_SIZE;
        /**
         * The pause in milliseconds between consecutive batch executions; 0 means no pause.
         */
        private long batchIntervalInMillis = 0;
        /**
         * The custom setter mapping each source row to the insert parameters, or {@code null} to copy all
         * columns by index.
         */
        private Throwables.BiConsumer<? super PreparedQuery, ? super ResultSet, SQLException> parameterSetter;

        /**
         * Creates a builder for copying the rows of the given SELECT query from the given Connection.
         *
         * @param sourceConn the connection to read from
         * @param selectSql the SQL query selecting the rows to copy
         */
        CopyFromConnection(final Connection sourceConn, final String selectSql) {
            this.sourceConn = sourceConn;
            this.selectSql = selectSql;
        }

        /**
         * Sets the JDBC fetch-size hint for the source query. The driver may ignore this hint or reject it.
         * An explicit size, including zero, bypasses automatic adjustment for a row limit. On MySQL or MariaDB,
         * separate connections use {@link Integer#MIN_VALUE} for streaming instead.
         *
         * @param fetchSize the JDBC fetch-size hint; must be {@code >= 0} when {@code to(...)} is called
         * @return this builder
         */
        public CopyFromConnection fetchSize(final int fetchSize) {
            this.fetchSize = new SourceFetch(fetchSize, true);

            return this;
        }

        /**
         * Sets the number of rows inserted into the target per batch.
         *
         * @param batchSize the batch size (must be greater than 0 when {@code to(...)} is called)
         * @return this builder
         */
        public CopyFromConnection batchSize(final int batchSize) {
            this.batchSize = batchSize;

            return this;
        }

        /**
         * Sets the pause between consecutive batch executions. The pause is uninterruptible: if the current thread is
         * interrupted while waiting, the delay still completes and the thread's interrupt status is restored.
         *
         * @param delay the delay between completed batches; must not be {@code null}, negative, or too large to represent in milliseconds
         * @return this builder
         * @throws IllegalArgumentException if {@code delay} is {@code null}, negative, or too large to represent in milliseconds
         */
        public CopyFromConnection batchInterval(final Duration delay) throws IllegalArgumentException {
            batchIntervalInMillis = toBatchIntervalMillis(delay);

            return this;
        }

        /**
         * Sets a custom setter mapping each source {@link ResultSet} row to the target insert parameters. When not configured,
         * all columns are copied by index.
         *
         * @param parameterSetter the parameter setter; must not be {@code null}
         * @return this builder
         * @throws IllegalArgumentException if {@code parameterSetter} is {@code null}
         */
        public CopyFromConnection parameterSetter(final Throwables.BiConsumer<? super PreparedQuery, ? super ResultSet, SQLException> parameterSetter)
                throws IllegalArgumentException {
            N.checkArgNotNull(parameterSetter, cs.parameterSetter);

            this.parameterSetter = parameterSetter;

            return this;
        }

        /**
         * Runs the copy into the given target Connection and insert SQL.
         *
         * @param targetConn the connection to write to
         * @param insertSql the SQL insert statement with placeholders matching the selected columns
         * @return the number of rows copied
         * @throws IllegalArgumentException if {@code fetchSize < 0} or {@code batchSize <= 0}, or the configured {@code selectSql} contains bind
         *         parameters or cannot be parsed (for example it mixes parameter styles), or if database metadata reports a {@code null} or blank
         *         product name, or {@code targetConn} is {@code null}, or {@code insertSql} is {@code null} or blank
         * @throws SQLException if executing the configured transfer, reading or binding rows, or closing owned JDBC resources fails
         * @throws UncheckedSQLException if the database product metadata lookup fails.
         */
        public long to(final Connection targetConn, final String insertSql) throws IllegalArgumentException, SQLException, UncheckedSQLException {
            return copy(sourceConn, selectSql, fetchSize, targetConn, insertSql, batchSize, batchIntervalInMillis,
                    parameterSetter != null ? parameterSetter : supplierOfStmtSetterByRS.get());
        }
    }

    /**
     * A fluent builder that copies the rows produced by a source {@link PreparedStatement} into a target
     * {@link PreparedStatement}. Obtain an instance via {@link DataTransferUtil#copyFrom(PreparedStatement)}, chain
     * any of the optional configuration methods ({@link #batchSize(int)}, {@link #batchInterval(Duration)},
     * {@link #parameterSetter(Throwables.BiConsumer)}), then call the terminal {@link #to(PreparedStatement)} to run the
     * copy. Each configuration method returns {@code this}.
     *
     * <p>The fetch size is whatever the caller already configured on the source statement, so this builder does
     * not expose a {@code fetchSize} option. Neither the source nor the target statement is closed by the copy.
     * Parameter clearing is attempted on the source statement after execution, except for
     * {@link java.sql.CallableStatement}; bind parameters again before reusing it.</p>
     *
     * @see DataTransferUtil#copyFrom(PreparedStatement)
     */
    public static final class CopyFromStatement {
        /**
         * The statement producing the rows to copy; not closed by the copy.
         */
        private final PreparedStatement selectStmt;
        /**
         * The number of rows inserted into the target per batch; must be greater than 0 when the copy runs.
         */
        private int batchSize = JdbcUtil.DEFAULT_BATCH_SIZE;
        /**
         * The pause in milliseconds between consecutive batch executions; 0 means no pause.
         */
        private long batchIntervalInMillis = 0;
        /**
         * The custom setter mapping each source row to the insert parameters, or {@code null} to copy all
         * columns by index.
         */
        private Throwables.BiConsumer<? super PreparedQuery, ? super ResultSet, SQLException> parameterSetter;

        /**
         * Creates a builder for copying the rows produced by the given source PreparedStatement.
         *
         * @param selectStmt the statement that produces the rows to copy
         */
        CopyFromStatement(final PreparedStatement selectStmt) {
            this.selectStmt = selectStmt;
        }

        /**
         * Sets the number of rows inserted into the target per batch.
         *
         * @param batchSize the batch size (must be greater than 0 when {@code to(...)} is called)
         * @return this builder
         */
        public CopyFromStatement batchSize(final int batchSize) {
            this.batchSize = batchSize;

            return this;
        }

        /**
         * Sets the pause between consecutive batch executions. The pause is uninterruptible: if the current thread is
         * interrupted while waiting, the delay still completes and the thread's interrupt status is restored.
         *
         * @param delay the delay between completed batches; must not be {@code null}, negative, or too large to represent in milliseconds
         * @return this builder
         * @throws IllegalArgumentException if {@code delay} is {@code null}, negative, or too large to represent in milliseconds
         */
        public CopyFromStatement batchInterval(final Duration delay) throws IllegalArgumentException {
            batchIntervalInMillis = toBatchIntervalMillis(delay);

            return this;
        }

        /**
         * Sets a custom setter mapping each source {@link ResultSet} row to the target insert parameters. When not configured,
         * all columns are copied by index.
         *
         * @param parameterSetter the parameter setter; must not be {@code null}
         * @return this builder
         * @throws IllegalArgumentException if {@code parameterSetter} is {@code null}
         */
        public CopyFromStatement parameterSetter(final Throwables.BiConsumer<? super PreparedQuery, ? super ResultSet, SQLException> parameterSetter)
                throws IllegalArgumentException {
            N.checkArgNotNull(parameterSetter, cs.parameterSetter);

            this.parameterSetter = parameterSetter;

            return this;
        }

        /**
         * Runs the copy into the given target statement.
         *
         * <p>On failure, the pending target batch is cleared best-effort if this transfer attempted to queue rows.
         * Cleanup failures are suppressed on the original failure; already executed batches are not rolled back.
         * Both caller-supplied statements remain open.</p>
         *
         * @param insertStmt the statement to insert into (not closed by this method)
         * @return the number of rows copied
         * @throws IllegalArgumentException if {@code insertStmt} is {@code null}, is also the source statement,
         *         or {@code batchSize <= 0}
         * @throws SQLException if executing the configured transfer, reading or binding rows, or closing owned JDBC resources fails
         */
        public long to(final PreparedStatement insertStmt) throws IllegalArgumentException, SQLException {
            return copy(selectStmt, insertStmt, batchSize, batchIntervalInMillis, parameterSetter != null ? parameterSetter : supplierOfStmtSetterByRS.get());
        }
    }

    /**
     * A fluent builder that copies a table (or selected columns) between two {@link javax.sql.DataSource}s,
     * generating the SELECT and INSERT SQL from the table schema. Obtain an instance via
     * {@link DataTransferUtil#copyTable(javax.sql.DataSource, String)}, optionally chain {@link #columns(Collection)},
     * {@link #fetchSize(int)}, {@link #batchSize(int)}, and {@link #batchInterval(Duration)}, then call the terminal
     * {@link #to(javax.sql.DataSource, String)} to run the copy. Each configuration method returns {@code this}.
     *
     * <p>Connections are obtained from the source and target data sources and released back to them when the
     * copy completes. If both data sources yield the same connection, directly or through Spring {@code ConnectionProxy}
     * wrappers (for example one DataSource inside a Spring-managed transaction), MySQL/MariaDB streaming of the source is
     * not enabled; see the {@link DataTransferUtil} class documentation.</p>
     *
     * @see DataTransferUtil#copyTable(javax.sql.DataSource, String)
     */
    public static final class CopyTableFromDataSource {
        /**
         * The data source to read from; never {@code null}.
         */
        private final javax.sql.DataSource sourceDataSource;
        /**
         * The name of the source table; never blank.
         */
        private final String sourceTableName;
        /**
         * The snapshot of columns to copy, or {@code null} to copy all columns of the source table.
         */
        private List<String> columnNames;
        /**
         * The explicit JDBC fetch-size hint for reading the source, or {@code null} to use the automatic table-copy fetch size.
         */
        private SourceFetch fetchSize;
        /**
         * The number of rows copied per batch; must be greater than 0 when the copy runs.
         */
        private int batchSize = JdbcUtil.DEFAULT_BATCH_SIZE;
        /**
         * The pause in milliseconds between consecutive batch executions; 0 means no pause.
         */
        private long batchIntervalInMillis = 0;

        /**
         * Creates a builder for copying the given source table from the given DataSource.
         *
         * @param sourceDataSource the data source to read from
         * @param sourceTableName the name of the source table
         */
        CopyTableFromDataSource(final javax.sql.DataSource sourceDataSource, final String sourceTableName) {
            this.sourceDataSource = sourceDataSource;
            this.sourceTableName = sourceTableName;
        }

        /**
         * Restricts the copy to the specified columns. When {@code null} or empty (the default), all columns are copied.
         *
         * @param columns the undelimited column names to copy; validated under the disabled quoting policy when
         *        {@code to(...)} runs. The supplied collection is copied.
         * @return this builder
         */
        public CopyTableFromDataSource columns(final Collection<String> columns) {
            columnNames = N.isEmpty(columns) ? null : new ArrayList<>(columns);

            return this;
        }

        /**
         * Sets the JDBC fetch-size hint for the source query. The driver may ignore this hint or reject it.
         * An explicit size, including zero, bypasses automatic adjustment for a row limit. On MySQL or MariaDB,
         * separate connections use {@link Integer#MIN_VALUE} for streaming instead.
         *
         * @param fetchSize the JDBC fetch-size hint; must be {@code >= 0} when {@code to(...)} is called
         * @return this builder
         */
        public CopyTableFromDataSource fetchSize(final int fetchSize) {
            this.fetchSize = new SourceFetch(fetchSize, true);

            return this;
        }

        /**
         * Sets the number of rows copied per batch.
         *
         * @param batchSize the batch size (must be greater than 0 when {@code to(...)} is called)
         * @return this builder
         */
        public CopyTableFromDataSource batchSize(final int batchSize) {
            this.batchSize = batchSize;

            return this;
        }

        /**
         * Sets the pause between consecutive batch executions. The pause is uninterruptible: if the current thread is
         * interrupted while waiting, the delay still completes and the thread's interrupt status is restored.
         *
         * @param delay the delay between completed batches; must not be {@code null}, negative, or too large to represent in milliseconds
         * @return this builder
         * @throws IllegalArgumentException if {@code delay} is {@code null}, negative, or too large to represent in milliseconds
         */
        public CopyTableFromDataSource batchInterval(final Duration delay) throws IllegalArgumentException {
            batchIntervalInMillis = toBatchIntervalMillis(delay);

            return this;
        }

        /**
         * Runs the copy into the given target DataSource and table.
         *
         * @param targetDataSource the data source to write to
         * @param targetTableName the name of the target table
         * @return the number of rows copied
         * @throws IllegalArgumentException if {@code targetDataSource} is {@code null}, {@code fetchSize < 0}, {@code batchSize <= 0}, or a
         *         table/selected column name is {@code null}, blank, or malformed, or if database metadata reports a {@code null} or blank product
         *         name, or, when no columns are configured, if the source table has no columns.
         *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
         *         metadata labels whose exact case would be folded are rejected.
         * @throws UncheckedSQLException if connection acquisition fails, or if reading database metadata fails, or, when no columns are configured,
         *         if reading the source table's columns fails (for example because the source table does not exist); connection acquisition follows
         *         {@link JdbcUtil#getConnection(javax.sql.DataSource)}.
         * @throws SQLException if executing the configured transfer, reading or binding rows, or closing owned JDBC resources fails
         */
        public long to(final javax.sql.DataSource targetDataSource, final String targetTableName)
                throws IllegalArgumentException, UncheckedSQLException, SQLException {
            return copyTable(sourceDataSource, targetDataSource, sourceTableName, targetTableName, columnNames, false, fetchSize, batchSize,
                    batchIntervalInMillis);
        }
    }

    /**
     * A fluent builder that copies a table (or selected columns) between two {@link Connection}s, generating the
     * SELECT and INSERT SQL from the table schema. Obtain an instance via
     * {@link DataTransferUtil#copyTable(Connection, String)}, optionally chain {@link #columns(Collection)},
     * {@link #fetchSize(int)}, {@link #batchSize(int)}, and {@link #batchInterval(Duration)}, then call the terminal
     * {@link #to(Connection, String)} to run the copy. Each configuration method returns {@code this}.
     *
     * <p>Neither the source nor the target connection is closed by the copy; the caller retains ownership.</p>
     *
     * @see DataTransferUtil#copyTable(Connection, String)
     */
    public static final class CopyTableFromConnection {
        /**
         * The connection to read from; never {@code null}.
         */
        private final Connection sourceConn;
        /**
         * The name of the source table; never blank.
         */
        private final String sourceTableName;
        /**
         * The snapshot of columns to copy, or {@code null} to copy all columns of the source table.
         */
        private List<String> columnNames;
        /**
         * The explicit JDBC fetch-size hint for reading the source, or {@code null} to use the automatic table-copy fetch size.
         */
        private SourceFetch fetchSize;
        /**
         * The number of rows copied per batch; must be greater than 0 when the copy runs.
         */
        private int batchSize = JdbcUtil.DEFAULT_BATCH_SIZE;
        /**
         * The pause in milliseconds between consecutive batch executions; 0 means no pause.
         */
        private long batchIntervalInMillis = 0;

        /**
         * Creates a builder for copying the given source table from the given Connection.
         *
         * @param sourceConn the connection to read from
         * @param sourceTableName the name of the source table
         */
        CopyTableFromConnection(final Connection sourceConn, final String sourceTableName) {
            this.sourceConn = sourceConn;
            this.sourceTableName = sourceTableName;
        }

        /**
         * Restricts the copy to the specified columns. When {@code null} or empty (the default), all columns are copied.
         *
         * @param columns the undelimited column names to copy; validated under the disabled quoting policy when
         *        {@code to(...)} runs. The supplied collection is copied.
         * @return this builder
         */
        public CopyTableFromConnection columns(final Collection<String> columns) {
            columnNames = N.isEmpty(columns) ? null : new ArrayList<>(columns);

            return this;
        }

        /**
         * Sets the JDBC fetch-size hint for the source query. The driver may ignore this hint or reject it.
         * An explicit size, including zero, bypasses automatic adjustment for a row limit. On MySQL or MariaDB,
         * separate connections use {@link Integer#MIN_VALUE} for streaming instead.
         *
         * @param fetchSize the JDBC fetch-size hint; must be {@code >= 0} when {@code to(...)} is called
         * @return this builder
         */
        public CopyTableFromConnection fetchSize(final int fetchSize) {
            this.fetchSize = new SourceFetch(fetchSize, true);

            return this;
        }

        /**
         * Sets the number of rows copied per batch.
         *
         * @param batchSize the batch size (must be greater than 0 when {@code to(...)} is called)
         * @return this builder
         */
        public CopyTableFromConnection batchSize(final int batchSize) {
            this.batchSize = batchSize;

            return this;
        }

        /**
         * Sets the pause between consecutive batch executions. The pause is uninterruptible: if the current thread is
         * interrupted while waiting, the delay still completes and the thread's interrupt status is restored.
         *
         * @param delay the delay between completed batches; must not be {@code null}, negative, or too large to represent in milliseconds
         * @return this builder
         * @throws IllegalArgumentException if {@code delay} is {@code null}, negative, or too large to represent in milliseconds
         */
        public CopyTableFromConnection batchInterval(final Duration delay) throws IllegalArgumentException {
            batchIntervalInMillis = toBatchIntervalMillis(delay);

            return this;
        }

        /**
         * Runs the copy into the given target Connection and table.
         *
         * @param targetConn the connection to write to
         * @param targetTableName the name of the target table
         * @return the number of rows copied
         * @throws IllegalArgumentException if {@code targetConn} is {@code null}, {@code fetchSize < 0}, {@code batchSize <= 0}, or a
         *         table/selected column name is {@code null}, blank, or malformed, or if database metadata reports a {@code null} or blank product
         *         name, or, when no columns are configured, if the source table has no columns.
         *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
         *         metadata labels whose exact case would be folded are rejected.
         * @throws UncheckedSQLException if reading database metadata fails, or, when no columns are configured, if reading the source table's
         *         columns fails (for example because the source table does not exist)
         * @throws SQLException if executing the configured transfer, reading or binding rows, or closing owned JDBC resources fails
         */
        public long to(final Connection targetConn, final String targetTableName) throws IllegalArgumentException, UncheckedSQLException, SQLException {
            return copyTable(sourceConn, targetConn, sourceTableName, targetTableName, columnNames, false, fetchSize, batchSize, batchIntervalInMillis);
        }
    }
}
