/*
 * Copyright (C) 2015 HaiYang Li
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */

package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.JdbcFailures.logCapturingError;
import static com.landawn.abacus.jdbc.JdbcFailures.mergePreservingVmError;
import static com.landawn.abacus.jdbc.JdbcUtil.logCleanupFailure;

import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.zone.ZoneOffsetTransition;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;

import javax.sql.DataSource;

import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.logging.Logger;
import com.landawn.abacus.logging.LoggerFactory;
import com.landawn.abacus.util.Dates;
import com.landawn.abacus.util.IOUtil;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Strings;

/**
 * Coordinates callers through renewable leases in a shared database table. A unique constraint
 * on the target allows one row per resource. Acquisition inserts a row and returns its random
 * ownership code. Renewal and release match both target and code, so a previous holder cannot
 * update or delete a replacement lease.
 *
 * <p>The locking mechanism relies on a database table with the following essential columns:</p>
 * <ul>
 *   <li>{@code host_name}: Identifies the host that currently holds the lock.</li>
 *   <li>{@code target}: The unique identifier of the resource being locked (enforced by a unique constraint).</li>
 *   <li>{@code code}: A unique, randomly generated code for the specific lock acquisition instance.</li>
 *   <li>{@code status}: The state of the lock; always {@link #LOCKED} for an existing row, because a lock
 *       is released by deleting its row.</li>
 *   <li>{@code expiry_time}: After this time another caller can reclaim the row.</li>
 *   <li>{@code update_time}: The last time the lock was refreshed or updated.</li>
 *   <li>{@code create_time}: The timestamp when the lock was initially acquired.</li>
 * </ul>
 *
 * <p>Instances are thread-safe. Calls to {@link #tryLock(String, long, long, long)} and
 * {@link #unlock(String, String)} may run concurrently. Locks are not reentrant. A caller
 * competing for a target it already holds is subject to the same rules as any other caller.</p>
 *
 * <p>Each acquisition tries to remove expired or stale rows for its target before inserting.
 * Initialization also removes stale rows for this host created before this JVM started.
 * Expiration alone does not delete rows. The refresh task waits one second between cycles.
 * Choose a lease long enough for the refresh interval, database calls and scheduling delays.</p>
 *
 * <p>Lock-table operations use their own auto-commit connections so acquisition, renewal, and
 * release are visible independently of the caller's transaction. Supply a data source that
 * returns independent connections, rather than a proxy that always returns the caller's
 * transaction-bound connection.</p>
 *
 * <p>Create an instance with {@link JdbcUtil#createDBLock(DataSource, String)}. Keep a strong
 * reference to it while relying on renewals and call {@link #close()} to stop the task and release
 * outstanding locks. The scheduler holds only a weak reference. If the instance is abandoned and
 * garbage collected, renewals stop and outstanding rows can expire.</p>
 *
 * <p><b>&#9888; Warning:</b> Lease timestamps are computed from each participating JVM's wall clock
 * and bound as {@link Timestamp}s, which the driver converts in the JVM's default time zone, while the
 * lock table's date/time columns ({@code TIMESTAMP}, {@code DATETIME2}, {@code DATETIME(3)}, or {@code DATETIME},
 * selected by database dialect) hold no time zone on most databases. Hosts using the same lock
 * table must keep their clocks synchronized and use the same default time zone; significant skew, or a
 * different zone, can make one host consider another host's actively refreshed lease expired. When that zone's
 * clock is set back (the end of daylight saving time), leases being refreshed stay valid, but an abandoned
 * lease can take longer to become reclaimable, by up to the length of the repeated period.</p>
 *
 * <p>A failed refresh, whether it throws an exception or an {@link Error}, is logged (an {@code Error}
 * at ERROR level) and retried on the next cycle; the background task keeps running.
 * A row can also be reclaimed after one minute without a successful refresh, even when
 * {@code liveTime} is longer. A stalled holder receives no notification when its lease is lost;
 * after expiry or stale-row cleanup, another caller can acquire the target while the original
 * caller is still running. Critical operations that must reject a former holder need an
 * application-level ownership check or fencing mechanism.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Initialize DBLock with a DataSource and a table name
 * try (DBLock dbLock = JdbcUtil.createDBLock(dataSource, "app_distributed_locks")) {
 *
 *     String resourceId = "inventory_item_123";
 *     long lockLiveTimeMillis = 60 * 1000;       // Lock for 1 minute
 *     long acquisitionTimeoutMillis = 5 * 1000;  // Try to acquire for up to 5 seconds
 *
 *     String lockCode = dbLock.tryLock(resourceId, lockLiveTimeMillis, acquisitionTimeoutMillis);
 *
 *     if (lockCode != null) {
 *         try {
 *             // Successfully acquired the lock. Perform the critical section operations.
 *             System.out.println("Lock acquired for resource: " + resourceId + " with code: " + lockCode);
 *             // simulate work
 *             Thread.sleep(20000);
 *         } catch (InterruptedException e) {
 *             Thread.currentThread().interrupt();
 *             System.err.println("Operation interrupted: " + e.getMessage());
 *         } finally {
 *             // Always release the lock in a finally block
 *             boolean released = dbLock.unlock(resourceId, lockCode);
 *             System.out.println("Lock released: " + released);
 *         }
 *     } else {
 *         System.out.println("Failed to acquire lock for resource: " + resourceId + " within the timeout.");
 *     }
 * }
 * }</pre>
 *
 * @see DataSource
 * @see JdbcUtil
 * @see ScheduledExecutorService
 * @see AutoCloseable
 */
public final class DBLock implements AutoCloseable {

    /**
     * Logger for this class.
     */
    private static final Logger logger = LoggerFactory.getLogger(DBLock.class);

    /**
     * Value written to the {@code status} column of the lock table to indicate that a target is currently locked.
     */
    public static final String LOCKED = "locked";

    /**
     * Value representing an unlocked target in the {@code status} column of the lock table.
     * This is a reserved/legacy constant that is not currently written by the implementation:
     * a lock is released by deleting its row, so no row ever carries this value.
     */
    public static final String UNLOCKED = "unlocked";

    /**
     * Default lock live time in milliseconds (3 minutes).
     */
    public static final int DEFAULT_LOCK_LIVE_TIME = 3 * 60 * 1000;

    /**
     * Default timeout for lock acquisition in milliseconds (3 seconds).
     */
    public static final int DEFAULT_TIMEOUT = 3 * 1000;

    /**
     * Maximum idle time in milliseconds (1 minute). A lock row whose {@code update_time}
     * is older than this is considered stale and may be removed.
     */
    private static final int MAX_IDLE_TIME = 60 * 1000;

    /**
     * Latest expiry time written to the lock table: 9999-12-31T00:00:00Z, which date/time columns limited to year 9999
     * can store in any JVM default time zone.
     */
    static final long MAX_EXPIRY_TIME_MILLIS = 253_402_214_400_000L;

    // WHY 64 chars even though newly created lock tables use VARCHAR(255): deployments upgrading from earlier
    // releases already have pre-existing lock tables created with host_name VARCHAR(64). Bounding host_name to
    // 64 chars with a deterministic prefix + SHA-256 suffix prevents truncation/SQL errors on pre-existing schemas
    // while keeping long container/FQDN hostnames distinct across restarts.
    private static final int MAX_HOST_NAME_LENGTH = 64;

    /** The scheduler registers a shutdown hook while refresh workers are running. */
    static final ScheduledExecutorService scheduledExecutor = JdbcWorkerFactory.newLockScheduler();

    /**
     * The data source used to obtain connections for all lock-table operations.
     */
    private final DataSource ds;

    // SQL timestamps and the handoff check need the same wall clock. Retry budgets use nanoTime.
    private final LongSupplier leaseTimeMillis;

    /**
     * Handle of the periodic lock-refresh task scheduled by the constructor;
     * cancelled (interrupting an in-flight run) in {@link #close()}.
     */
    private final ScheduledFuture<?> scheduledFuture;

    /**
     * Registry of the locks currently held by this instance, mapping each lock target
     * to its {@link LockInfo}; maintained by {@code tryLock}/{@code unlock} and the refresh task.
     */
    private final Map<String, LockInfo> targetCodePool = new ConcurrentHashMap<>();

    // Serialize only the database attempts for the same target. A caller that finds one in progress
    // uses its ordinary retry budget. Neither unrelated keys nor close() wait on an acquisition.
    private final Set<String> acquiringTargets = ConcurrentHashMap.newKeySet();

    // An INSERT can commit long before returning the connection to a pool completes. Remember the
    // latest successful INSERT until publication, independently of the locks already being refreshed.
    private final Map<String, String> pendingCodes = new ConcurrentHashMap<>();

    // Wake all retrying callers on close, even those waiting out a very long retry interval.
    private final CountDownLatch closed = new CountDownLatch(1);

    // Dedicated monitor for the fast in-memory handoff between isClosed and targetCodePool so tryLock()
    // never stalls behind close()'s blocking scheduler cancellation or JDBC DELETE I/O.
    private final Object registrationLock = new Object();

    /**
     * SQL statement that deletes the expired or stale lock row of a target (a row whose
     * {@code expiry_time} has passed or that has not been refreshed within {@link #MAX_IDLE_TIME}).
     */
    private final String removeExpiredLockSQL;

    /**
     * SQL statement that acquires a lock by inserting a new row for the target;
     * the insert fails while another holder's row for the same target exists.
     */
    private final String lockSQL;

    /**
     * SQL statement that releases a lock by deleting its row, matching both target and lock code.
     */
    private final String unlockSQL;

    /**
     * SQL statement that refreshes a held lock's {@code update_time} and {@code expiry_time},
     * keeping it alive beyond its original lease.
     */
    private final String refreshSQL;

    /**
     * Flag set once {@link #close()} has been invoked; lock/unlock operations called afterwards
     * throw {@link IllegalStateException}. Marked {@code volatile} for cross-thread visibility.
     */
    private volatile boolean isClosed = false;

    /**
     * Constructs a new {@code DBLock} instance, initializing the distributed lock mechanism.
     * This involves setting up the necessary database table and starting a background task
     * for maintaining lock liveness and cleaning up stale locks.
     *
     * <p>During initialization, the constructor performs the following key steps:</p>
     * <ol>
     *   <li><b>Table Creation:</b> Ensures the lock table exists in the database. If not, it attempts
     *       to create it with a predefined schema including columns for host name, target resource,
     *       lock code, status, expiry time, update time, and creation time.</li>
     *   <li><b>Dead Lock Cleanup:</b> Removes locks that were held by previous instances of the
     *       application running on the same host and that were not properly released (e.g., due to crashes):
     *       rows of this host created before the current JVM started and not refreshed within the last minute.
     *       Rows still being refreshed (e.g., by another JVM on the same host) are kept.</li>
     *   <li><b>Background Refresh Task:</b> Initiates a scheduled task that periodically refreshes
     *       the {@code update_time} and {@code expiry_time} of all currently held locks.</li>
     * </ol>
     *
     * <p>The created table has a unique constraint on the {@code target} column, so at most one row
     * (one lease) exists per resource at any given time. An existing table is used as it is.</p>
     *
     * <p>This constructor is package-private; instances are normally obtained via
     * {@code JdbcUtil.createDBLock(DataSource, String)}.</p>
     *
     * @param ds the {@link DataSource} to use for database connections. Must not be {@code null}.
     * @param tableName the name of the database table to use for storing lock information.
     *        This table will be created if it does not exist. Must not be {@code null} or empty.
     *        Generated identifier quoting is disabled; use simple undelimited table-name parts.
     * @throws IllegalArgumentException if {@code ds} is {@code null}, or if {@code tableName} is
     *         {@code null}, empty, blank, not a valid qualified identifier, or requires quoting.
     * @throws UncheckedSQLException if opening or configuring the connection, reading metadata, creating or querying the lock table,
     *         deleting stale locks, or closing the initialization connection fails.
     * @throws IllegalStateException if the lock table cannot be verified after the creation attempt.
     * @throws RejectedExecutionException if the lock refresh task cannot be scheduled.
     */
    DBLock(final DataSource ds, final String tableName)
            throws IllegalArgumentException, UncheckedSQLException, IllegalStateException, RejectedExecutionException {
        this(ds, tableName, System::currentTimeMillis);
    }

    /** The clock supplies epoch milliseconds for lease writes, reclamation and delivery. */
    DBLock(final DataSource ds, final String tableName, final LongSupplier leaseTimeMillis) {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        N.checkArgNotNull(leaseTimeMillis, cs.leaseTimeMillis);
        // Validate quoting policy before borrowing a connection so quote-requiring or explicitly
        // delimited table names fail fast with IllegalArgumentException even when the DataSource is unavailable.
        JdbcUtil.validateUnquotedPolicy(SqlIdentifierUtil.parseQualifiedName(tableName, cs.tableName));

        this.ds = ds;
        this.leaseTimeMillis = leaseTimeMillis;
        final String sqlTableName;
        try {
            // A failed connection can rethrow the identifier lookup failure when returned to its pool.
            sqlTableName = JdbcFailures.useAndClose(openLockConnection(), conn -> initializeTable(conn, tableName));
        } catch (final SQLException e) {
            JdbcFailures.logBeforeThrowing(() -> logger.warn(e, "Failed to initialize DBLock(tableName={})", tableName), e);
            throw new UncheckedSQLException(e);
        }

        removeExpiredLockSQL = "DELETE FROM " + sqlTableName + " WHERE target = ? AND (expiry_time < ? OR update_time < ?)"; //NOSONAR
        lockSQL = "INSERT INTO " + sqlTableName + " (host_name, target, code, status, expiry_time, update_time, create_time) VALUES (?, ?, ?, ?, ?, ?, ?)";
        unlockSQL = "DELETE FROM " + sqlTableName + " WHERE target = ? AND code = ?"; //NOSONAR
        refreshSQL = "UPDATE " + sqlTableName + " SET update_time = ?, expiry_time = ? WHERE target = ? AND code = ?";
        scheduledFuture = new RefreshTask(this).schedule();
    }

    private String initializeTable(final Connection conn, final String tableName) throws SQLException {
        final String sqlTableName = JdbcUtil.toQualifiedSqlIdentifier(conn, tableName, cs.tableName);
        final String datetimeType = datetimeColumnType(conn);
        final String schema = "CREATE TABLE " + sqlTableName
                + "(host_name VARCHAR(255), target VARCHAR(255) NOT NULL, code VARCHAR(64), status VARCHAR(16) NOT NULL, " + "expiry_time " + datetimeType
                + " NOT NULL, update_time " + datetimeType + " NOT NULL, create_time " + datetimeType + " NOT NULL, UNIQUE (target))";

        JdbcUtil.createTableIfNotExists(conn, tableName, schema);

        if (!JdbcUtil.tableExists(conn, tableName)) {
            throw new IllegalStateException("Lock table does not exist after creation attempt: " + tableName);
        }

        // Only reap rows that are BOTH older than this JVM's start AND no longer refreshed (stale
        // update_time): another JVM on the same host may be actively holding locks under the same
        // host_name, and its live (refreshed) rows must not be deleted.
        final String removeDeadLockSQL = "DELETE FROM " + sqlTableName + " WHERE host_name = ? AND create_time < ? AND update_time < ?";

        final int removedDeadLocks = JdbcUtil.executeUpdate(conn, removeDeadLockSQL, boundHostName(IOUtil.getHostName()),
                Dates.createTimestamp(ManagementFactory.getRuntimeMXBean().getStartTime()), staleBefore(leaseTimeMillis.getAsLong()));

        JdbcUtil.logSafely(() -> logger.info("Initialized DBLock(tableName={}, removedDeadLocks={})", tableName, removedDeadLocks));
        return sqlTableName;
    }

    static String datetimeColumnType(final Connection conn) {
        try {
            final DatabaseMetaData metaData = conn.getMetaData();
            return datetimeColumnType(metaData == null ? null : metaData.getDatabaseProductName());
        } catch (final SQLException | UnsupportedOperationException | AbstractMethodError e) {
            return "TIMESTAMP";
        }
    }

    static String datetimeColumnType(final String productName) {
        if (Strings.isEmpty(productName)) {
            return "TIMESTAMP";
        }
        // WHY: On SQL Server, TIMESTAMP is an alias for ROWVERSION (a binary counter, not a date/time), so
        // creating three TIMESTAMP columns fails outright; DATETIME2 is the standard date/time column type.
        if (Strings.containsIgnoreCase(productName, "SQL Server")) {
            return "DATETIME2";
        }
        // WHY: On SAP ASE, TIMESTAMP is a binary rowversion (not a date/time) and SAP ASE rejects precision
        // specifiers such as DATETIME(3), so use plain DATETIME.
        if (Strings.containsAnyIgnoreCase(productName, "Adaptive Server Enterprise", "SAP ASE") || "ASE".equalsIgnoreCase(productName)) {
            return "DATETIME";
        }
        // WHY: On MySQL/MariaDB, TIMESTAMP has the Y2038 limit and second-only default precision;
        // DATETIME(3) provides millisecond precision matching java.sql.Timestamp without the 2038 cutoff.
        if (Strings.containsAnyIgnoreCase(productName, "MySQL", "MariaDB")) {
            return "DATETIME(3)";
        }
        return "TIMESTAMP";
    }

    static String boundHostName(final String hostName) {
        if (hostName == null || hostName.length() <= MAX_HOST_NAME_LENGTH) {
            return hostName;
        }

        final String suffix = hostNameHashSuffix(hostName);
        int prefixLength = MAX_HOST_NAME_LENGTH - 1 - suffix.length();
        if (prefixLength > 0 && Character.isHighSurrogate(hostName.charAt(prefixLength - 1))) {
            prefixLength--;
        }

        return hostName.substring(0, prefixLength) + '-' + suffix;
    }

    private static String hostNameHashSuffix(final String hostName) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(hostName.getBytes(StandardCharsets.UTF_8)), 0, 8);
        } catch (final NoSuchAlgorithmException e) {
            // SHA-256 is required by the Java specification; fallback only for defense-in-depth.
            return String.format(Locale.ROOT, "%08x", hostName.hashCode());
        }
    }

    // A method reference to this::refreshLocks would keep an abandoned instance, its data source and
    // every held row alive indefinitely. This static task holds the owner only for the current cycle.
    static final class RefreshTask extends WeakReference<DBLock> implements Runnable {
        private volatile ScheduledFuture<?> future;

        RefreshTask(final DBLock owner) {
            super(owner);
        }

        ScheduledFuture<?> schedule() {
            future = scheduledExecutor.scheduleWithFixedDelay(this, 1, 1, TimeUnit.SECONDS);
            return future;
        }

        @Override
        public void run() {
            final DBLock owner = get();
            if (owner != null && !owner.isClosed) {
                owner.refreshLocks();
            } else if (future != null) {
                // Also handles close() being unable to interrupt a running task.
                future.cancel(false);
            }
        }
    }

    /**
     * Refreshes every lock currently held by this instance. Kept package-private so the refresh
     * cycle can be exercised deterministically without waiting for the shared scheduler.
     *
     * <p>This method never throws: a failure, including an {@link Error}, is logged and the next
     * scheduled cycle retries every lock that is still held.</p>
     */
    void refreshLocks() {
        if (isClosed || targetCodePool.isEmpty()) {
            return;
        }

        try (LockStatement refreshStatement = new LockStatement(LockOperation.REFRESH)) {
            int refreshed = 0;
            int staleRemoved = 0;
            int failed = 0;

            // Iterate the ConcurrentHashMap directly: its iteration is weakly consistent and the
            // stale-entry removal below is the atomic remove(key, value), so no point-in-time
            // snapshot is needed.
            for (final Map.Entry<String, LockInfo> entry : targetCodePool.entrySet()) {
                // WHY: close() may run while a cycle is in progress (one refresh per held lock, each possibly waiting for a
                // connection); once closed, the locks are no longer this instance's to keep alive, so stop at the next entry
                // instead of refreshing the rest.
                if (isClosed) {
                    break;
                }

                final LockInfo info = entry.getValue();

                // WHY: the weakly consistent iterator may hand out an entry that was unlocked after the cycle began, or
                // replaced by a re-lock of the same target with a new code. Refreshing that stale value would run an UPDATE
                // with the old code that matches no row: a wasted statement (and connection acquisition) per such entry. Only
                // the current mapping is refreshed.
                if (targetCodePool.get(entry.getKey()) != info) {
                    continue;
                }

                // Guard each entry individually: a JDBC driver or DataSource may report a transient
                // failure as SQLException, RuntimeException or even an Error (e.g. a LinkageError or
                // AssertionError from the driver). None may abort the batch and leave all later locks
                // un-refreshed.
                try {
                    final int updated = refreshStatement.execute(entry.getKey(), info.code, info);

                    if (updated == 0) {
                        // WHY: close() may have deleted this lock's row after the checks above (it clears the pool only after
                        // releasing every row): the UPDATE then matches nothing although the lock was not stale. Removing it
                        // and warning "Removed stale lock" would be a false alarm; close() clears the pool itself.
                        if (isClosed) {
                            break;
                        }

                        // Remove from pool only if the cached lock instance is still present
                        if (targetCodePool.remove(entry.getKey(), info)) {
                            staleRemoved++;

                            logRefresh(() -> logger.warn("Removed stale lock from pool(target={})", entry.getKey()));
                        }
                    } else {
                        refreshed++;
                    }
                } catch (final Throwable e) { // NOSONAR
                    failed++;
                    JdbcFailures.restoreInterruptIfInterrupted(e);

                    // WHY: close() cancels this task with interruption and releases every lock itself, so a refresh failing
                    // meanwhile (e.g. a pool that fails a connection request of an interrupted thread) is no lock left
                    // unrefreshed: a WARN would be a false alarm, and refreshing the rest of the closed instance's locks is moot.
                    if (isClosed && e instanceof Exception) {
                        logRefresh(() -> logger.debug(e, "Stopped refreshing DB locks: DBLock closed during refresh(target={})", entry.getKey()));
                        break;
                    }

                    logRefresh(() -> {
                        if (e instanceof Exception) {
                            logger.warn(e, "Failed to refresh DB lock(target={})", entry.getKey());
                        } else {
                            logger.error(e, "Failed to refresh DB lock(target={})", entry.getKey());
                        }
                    });

                    // An unavailable pool must cost at most one acquisition timeout per cycle,
                    // rather than repeating the timeout for every held lock.
                    if (refreshStatement.connectionAcquisitionFailed) {
                        break;
                    }
                }
            }

            if (logger.isDebugEnabled() && (refreshed > 0 || staleRemoved > 0 || failed > 0)) {
                logger.debug("Refreshed DB locks(refreshed={}, staleRemoved={}, failed={}, active={})", refreshed, staleRemoved, failed, targetCodePool.size());
            }
        } catch (final Throwable e) { // NOSONAR
            // Nothing may escape this scheduleWithFixedDelay task: a thrown exception or error cancels every later run,
            // after which all locks of this instance silently expire after their liveTime while their holders still
            // believe they own them. The next cycle retries every held lock.
            JdbcFailures.restoreInterruptIfInterrupted(e);
            logRefresh(() -> {
                if (!(e instanceof Exception)) {
                    logger.error(e, "Error occurred in DB lock refresh task(active={})", targetCodePool.size());
                } else if (logger.isWarnEnabled()) {
                    logger.warn(e, "Error occurred in DB lock refresh task(active={})", targetCodePool.size());
                }
            });
        }
    }

    private static void logRefresh(final Runnable diagnostic) {
        try {
            JdbcUtil.logSafely(diagnostic);
        } catch (final Throwable logFailure) { // NOSONAR - a background warning must not skip the next lease or cancel future refreshes
            JdbcFailures.restoreInterruptIfInterrupted(logFailure);
        }
    }

    /**
     * Attempts to acquire a distributed lock on the specified target resource using default settings.
     * This method uses {@link #DEFAULT_LOCK_LIVE_TIME} (3 minutes) for the lock's validity duration
     * and {@link #DEFAULT_TIMEOUT} (3 seconds) for retries. A database call may take longer.
     *
     * <p>If the lock is successfully acquired, a unique lock code is returned, which must be used
     * to release the lock later. If the lock cannot be acquired within the timeout, {@code null} is returned.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (DBLock dbLock = JdbcUtil.createDBLock(dataSource, "my_locks_table")) {
     *     String resourceIdentifier = "report_generation_task";
     *
     *     String lockCode = dbLock.tryLock(resourceIdentifier);
     *
     *     if (lockCode != null) {
     *         try {
     *             System.out.println("Lock acquired for: " + resourceIdentifier);
     *             // Perform the critical operation that requires exclusive access
     *             // ...
     *         } finally {
     *             // Ensure the lock is released, even if an error occurs
     *             dbLock.unlock(resourceIdentifier, lockCode);
     *             System.out.println("Lock released for: " + resourceIdentifier);
     *         }
     *     } else {
     *         System.out.println("Failed to acquire lock for: " + resourceIdentifier + " within default timeout.");
     *     }
     * }
     * }</pre>
     *
     * @param target the unique identifier of the resource to lock. Must not be {@code null} or empty.
     * @return a unique {@code String} code representing the acquired lock, or {@code null} if the lock
     *         could not be acquired within the default timeout, or if the calling thread is or was interrupted
     *         before the acquisition (in which case the thread's interrupt status is preserved).
     * @throws IllegalStateException if the lock is closed before a retry or acquisition. If a concurrent
     *         acquisition inserted a row, deletion of that row is attempted and no lock
     *         code is returned. If deletion fails, the row remains until it expires or is reclaimed as stale.
     * @throws IllegalArgumentException if {@code target} is {@code null} or empty.
     * @see #tryLock(String, long, long)
     * @see #DEFAULT_LOCK_LIVE_TIME
     * @see #DEFAULT_TIMEOUT
     */
    public String tryLock(final String target) throws IllegalStateException, IllegalArgumentException {
        return tryLock(target, DEFAULT_LOCK_LIVE_TIME, DEFAULT_TIMEOUT);
    }

    /**
     * Attempts to acquire a distributed lock on the specified target resource with a custom timeout.
     * This method uses {@link #DEFAULT_LOCK_LIVE_TIME} (3 minutes) for the lock's validity duration.
     *
     * <p>A zero timeout permits one attempt. The timeout limits retries and does not cancel a JDBC
     * operation already in progress. A successful call returns the ownership code.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (DBLock dbLock = JdbcUtil.createDBLock(dataSource, "my_locks_table")) {
     *     String resourceIdentifier = "data_export_job";
     *     long customTimeout = 15 * 1000;  // Wait up to 15 seconds
     *
     *     String lockCode = dbLock.tryLock(resourceIdentifier, customTimeout);
     *
     *     if (lockCode != null) {
     *         try {
     *             System.out.println("Lock acquired for: " + resourceIdentifier);
     *             // Execute the data export logic
     *             // ...
     *         } finally {
     *             dbLock.unlock(resourceIdentifier, lockCode);
     *             System.out.println("Lock released for: " + resourceIdentifier);
     *         }
     *     } else {
     *         System.out.println("Failed to acquire lock for: " + resourceIdentifier + " within " + customTimeout + "ms.");
     *     }
     * }
     * }</pre>
     *
     * @param target the unique identifier of the resource to lock. Must not be {@code null} or empty.
     * @param timeout the retry budget in milliseconds. Zero permits one attempt. Must be non-negative.
     * @return a unique {@code String} code representing the acquired lock, or {@code null} if the lock
     *         could not be acquired within the specified timeout, or if the calling thread is or was interrupted
     *         before the acquisition (in which case the thread's interrupt status is preserved). A final wait is followed
     *         by one last attempt even when it used up the timeout.
     * @throws IllegalStateException if the lock is closed before a retry or acquisition. If a concurrent
     *         acquisition inserted a row, deletion of that row is attempted and no lock
     *         code is returned. If deletion fails, the row remains until it expires or is reclaimed as stale.
     * @throws IllegalArgumentException if {@code target} is {@code null} or empty, or {@code timeout} is negative.
     * @see #tryLock(String, long, long)
     * @see #DEFAULT_LOCK_LIVE_TIME
     */
    public String tryLock(final String target, final long timeout) throws IllegalStateException, IllegalArgumentException {
        return tryLock(target, DEFAULT_LOCK_LIVE_TIME, timeout);
    }

    /**
     * Attempts to acquire a distributed lock on the specified target resource with custom
     * lock duration (live time) and acquisition timeout.
     *
     * <p>The acquired lock will automatically expire after {@code liveTime} milliseconds if not
     * refreshed; a row that has not been refreshed for one minute can be reclaimed even when
     * {@code liveTime} is longer. A background task attempts to refresh active locks with a one-second delay between cycles. Choose a
     * {@code liveTime} that allows for this interval, database latency, and scheduling delays;
     * renewal is not guaranteed before expiry. The {@code timeout} controls acquisition retries
     * and does not impose a timeout on individual database calls.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (DBLock dbLock = JdbcUtil.createDBLock(dataSource, "my_locks_table")) {
     *     String resourceIdentifier = "batch_processing_queue";
     *     long lockDuration = 10 * 60 * 1000;  // Lock for 10 minutes
     *     long waitTimeout = 30 * 1000;        // Wait up to 30 seconds to acquire
     *
     *     String lockCode = dbLock.tryLock(resourceIdentifier, lockDuration, waitTimeout);
     *
     *     if (lockCode != null) {
     *         try {
     *             System.out.println("Lock acquired for: " + resourceIdentifier);
     *             // Execute the batch processing logic
     *             // ...
     *         } finally {
     *             dbLock.unlock(resourceIdentifier, lockCode);
     *             System.out.println("Lock released for: " + resourceIdentifier);
     *         }
     *     } else {
     *         System.out.println("Failed to acquire lock for: " + resourceIdentifier + " within " + waitTimeout + "ms.");
     *     }
     * }
     * }</pre>
     *
     * @param target the unique identifier of the resource to lock. Must not be {@code null} or empty.
     * @param liveTime the lease-expiry window in milliseconds; the background refresh task extends
     *        this window while the lock remains held. The stored expiry time is capped at
     *        9999-12-31T00:00:00Z. Must be positive.
     * @param timeout the retry budget in milliseconds. Zero permits one attempt. Must be non-negative.
     * @return a unique {@code String} code representing the acquired lock, or {@code null} if the lock
     *         could not be acquired within the specified timeout, or if the calling thread is or was interrupted
     *         before the acquisition (in which case the thread's interrupt status is preserved). A final wait is followed
     *         by one last attempt even when it used up the timeout.
     * @throws IllegalStateException if the lock is closed before a retry or acquisition. If a concurrent
     *         acquisition inserted a row, deletion of that row is attempted and no lock
     *         code is returned. If deletion fails, the row remains until it expires or is reclaimed as stale.
     * @throws IllegalArgumentException if {@code target} is {@code null} or empty,
     *         {@code liveTime} is not positive, or {@code timeout} is negative.
     * @see #tryLock(String, long, long, long)
     */
    public String tryLock(final String target, final long liveTime, final long timeout) throws IllegalStateException, IllegalArgumentException {
        return tryLock(target, liveTime, timeout, 0);
    }

    /**
     * Attempts to acquire a distributed lock on the specified target resource with full control
     * over lock duration, acquisition timeout, and retry behavior.
     *
     * <p>Before each insert, the caller tries to remove an expired or stale row for the target.
     * If an attempt fails or another caller on this instance is already attempting the same target,
     * the caller waits up to {@code retryInterval} milliseconds, but no longer than the rest of the
     * timeout, before trying again. The attempt after a wait is made even if the timeout ran out
     * during that wait; no further wait follows it. A lease that
     * expires or is superseded on this instance before delivery also counts as a failed attempt.
     * The elapsed time includes the database calls, but the timeout does not cancel a call already in progress.</p>
     *
     * <p>If the thread is interrupted while waiting or a driver throws an {@link InterruptedException}
     * before acquisition, retries stop and the interrupt status is preserved. The caller checks for
     * closure and interruption after obtaining a connection and again after binding each statement.
     * Neither cancellation nor the retry timeout can stop an update already executing.
     * Once a valid lease is acquired, the method returns the ownership code even if an interrupt arrives
     * during connection cleanup. After logging the acquisition, the caller rechecks local ownership
     * and the time since insertion or the latest successful renewal. A renewal counts as soon as
     * JDBC confirms that the UPDATE changed the row. A count of zero invalidates the lease
     * even if SQL logging or parameter cleanup is still in progress.
     * If an error prevents delivery of the code after the INSERT succeeds,
     * this instance stops renewing the lease and attempts to release that row.
     * A release exception is suppressed on the original failure. A release {@link Error} is also
     * suppressed on an original {@code Error}, but it is thrown in place of an original exception,
     * which is then suppressed on it, and no further attempt is made. A {@link VirtualMachineError}
     * during cleanup takes precedence over an earlier non-VM failure.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (DBLock dbLock = JdbcUtil.createDBLock(dataSource, "my_locks_table")) {
     *     String resourceIdentifier = "inventory_update_process";
     *     long lockDuration = 5 * 60 * 1000;    // Lock for 5 minutes
     *     long acquisitionTimeout = 10 * 1000;  // Wait up to 10 seconds
     *     long retryInterval = 500;             // Retry every 500 milliseconds
     *
     *     String lockCode = dbLock.tryLock(resourceIdentifier, lockDuration, acquisitionTimeout, retryInterval);
     *
     *     if (lockCode != null) {
     *         try {
     *             System.out.println("Lock acquired for: " + resourceIdentifier);
     *             // Perform the inventory update
     *             // ...
     *         } finally {
     *             dbLock.unlock(resourceIdentifier, lockCode);
     *             System.out.println("Lock released for: " + resourceIdentifier);
     *         }
     *     } else {
     *         System.out.println("Failed to acquire lock for: " + resourceIdentifier + " after " + acquisitionTimeout + "ms.");
     *     }
     * }
     * }</pre>
     *
     * @param target the unique identifier of the resource to lock. Must not be {@code null} or empty.
     * @param liveTime the lease-expiry window in milliseconds; the background refresh task extends
     *        this window while the lock remains held. The stored expiry time is capped at
     *        9999-12-31T00:00:00Z. Must be positive.
     * @param timeout the retry budget in milliseconds. Zero permits one attempt. Must be non-negative.
     * @param retryInterval the time in milliseconds to wait between retry attempts. A value of 0 means
     *        an internal minimum (1 ms) delay is used to avoid a tight spin loop. Must be non-negative.
     * @return a unique {@code String} code representing the acquired lock, or {@code null} if the lock
     *         could not be acquired within the retry budget, or if the thread is or was interrupted before the acquisition.
     *         An exception from an individual acquisition attempt is logged, and the last attempt's exception is logged
     *         as a warning when the budget runs out. The insert being rejected by the unique constraint, as told by the
     *         SQLState or vendor code of common databases, means that the target is held and is logged at debug level only.
     *         An {@link Error} (for example a driver {@link LinkageError}) propagates.
     * @throws IllegalStateException if the lock is closed before a retry or acquisition. If a concurrent
     *         acquisition inserted a row, deletion of that row is attempted and no lock
     *         code is returned. If deletion fails, the row remains until it expires or is reclaimed as stale.
     * @throws IllegalArgumentException if {@code target} is {@code null} or empty,
     *         {@code liveTime} is not positive, or {@code timeout} or {@code retryInterval} is negative.
     */
    public String tryLock(final String target, final long liveTime, final long timeout, final long retryInterval)
            throws IllegalStateException, IllegalArgumentException {
        assertNotClosed();
        N.checkArgNotEmpty(target, cs.target);
        N.checkArgPositive(liveTime, cs.liveTime);
        N.checkArgNotNegative(timeout, cs.timeout);
        N.checkArgNotNegative(retryInterval, cs.retryInterval);

        String code = Strings.uuid();
        final InsertExecution execution = new InsertExecution();

        final long startNanos = System.nanoTime();
        final long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeout);
        final long delayNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1L, retryInterval));
        long attempts = 0;
        Exception lastException = null;

        // IOUtil caches successful lookups, but may recover from a temporary failure between acquisitions.
        final String hostName = boundHostName(IOUtil.getHostName());

        JdbcUtil.logSafely(() -> logger.debug("Trying to acquire DB lock(target={}, liveTime={}, timeout={}, retryInterval={})", target, liveTime, timeout,
                retryInterval));

        do {
            assertNotClosed();
            if (Thread.currentThread().isInterrupted()) {
                return null;
            }

            final long attempt = ++attempts;
            Timestamp insertedAt = null;
            if (execution.executed) {
                // An undelivered lease may still have a renewal in flight. Its code must never match a later INSERT.
                code = Strings.uuid();
                execution.executed = false;
            }

            try {
                insertedAt = tryAcquireLock(target, hostName, code, liveTime, execution);
            } catch (final Throwable failure) { // NOSONAR - an Error during parameter or resource cleanup can follow a committed INSERT
                if (execution.executed) {
                    // The acquisition connection has been returned. A concurrent replacement has a different code.
                    pendingCodes.remove(target, code);
                    releaseUndeliveredLock(target, code, failure);
                }
                if (!(failure instanceof final Exception e)) {
                    throw JdbcFailures.rethrow(failure);
                }
                JdbcFailures.restoreInterruptIfInterrupted(e);

                if (isTargetHeld(e)) {
                    // WHY not a failure: the unique constraint rejecting the INSERT is how a held target is detected, so this
                    // is the ordinary outcome of contention. Reported like a failure, every caller that merely lost the race
                    // logged a warning with the driver's duplicate-key stack trace. This attempt reached the database, so an
                    // earlier attempt's failure is no longer the reason for the outcome either.
                    logFailure(e, () -> logger.debug("DB lock is held by another owner(target={}, attempt={}): {}", target, attempt, e.getMessage()));
                    lastException = null;
                } else {
                    logFailure(e, () -> logger.debug(e, "Failed to acquire DB lock(target={}, attempt={})", target, attempt));
                    lastException = e;
                }
            }

            if (insertedAt != null) {
                // Keep our closed-instance exception outside the retry catch: an IllegalStateException
                // from a driver or connection pool is an acquisition failure and must still be retried.
                // Synchronizing with close() on registrationLock keeps registration in targetCodePool atomic
                // with isClosed without waiting for close()'s JDBC DELETE I/O, while keeping cleanup/logging outside.
                final boolean superseded;
                boolean registered = false;
                final LockInfo registration = new LockInfo(code, liveTime, insertedAt.getTime());

                try {
                    synchronized (registrationLock) {
                        // A newer owner may already have unlocked by now. Its absence from targetCodePool
                        // does not make the older code valid again. Only the latest pending code can win.
                        superseded = !pendingCodes.remove(target, code);
                        if (!isClosed && !superseded && registration.isCurrent(leaseTimeMillis.getAsLong())) {
                            targetCodePool.put(target, registration);
                            registered = true;
                        }
                    }

                    if (registered) {
                        JdbcUtil.logSafely(() -> logger.info("Acquired DB lock(target={}, liveTime={}, attempts={})", target, liveTime, attempt));
                        // A blocking appender can outlast a lease. Another instance can reclaim the row
                        // without changing our local pool, but a successful renewal extends the handoff window.
                        if (!isClosed && targetCodePool.get(target) == registration && registration.isCurrent(leaseTimeMillis.getAsLong())) {
                            return code;
                        }
                    }
                } catch (final Throwable e) { // NOSONAR - the caller cannot release a code it never received
                    // The INSERT already committed before the first lease check. Until registration succeeds
                    // close() cannot see that row. Afterwards remove only our own registration before deleting.
                    if (!registered || targetCodePool.remove(target, registration)) {
                        releaseUndeliveredLock(target, code, e);
                    }
                    throw e;
                }

                // Close owns registered leases once it starts. A concurrent replacement owns its own row.
                if (!superseded && (!registered || (!isClosed && targetCodePool.remove(target, registration)))) {
                    try {
                        releaseLock(target, code);
                    } catch (final Exception cleanupFailure) {
                        JdbcFailures.restoreInterruptIfInterrupted(cleanupFailure);
                        logFailure(cleanupFailure, () -> logger.warn(cleanupFailure, "Failed to remove unregistered DB lock(target={})", target));
                    }
                }
            }

            // Close may have stopped an in-flight attempt before its INSERT. Report it even for a zero retry budget.
            assertNotClosed();
            final long remainingNanos = timeoutNanos - Math.max(0L, System.nanoTime() - startNanos);

            if (remainingNanos <= 0) {
                break;
            }

            try {
                if (closed.await(Math.min(delayNanos, remainingNanos), TimeUnit.NANOSECONDS)) {
                    throw new IllegalStateException("This DBLock has been closed");
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }

            if (Thread.currentThread().isInterrupted()) {
                JdbcUtil.logSafely(() -> logger.warn("Interrupted while acquiring DB lock(target={}, attempts={})", target, attempt));
                return null;
            }
            // WHY no deadline check here: a wait that used up the rest of the budget must be followed by one more
            // attempt. Otherwise a retryInterval >= timeout made the caller sleep out the whole timeout for nothing,
            // returning null even if the holder had released the target long before. The check above ends the loop.
        } while (true);

        final long attemptCount = attempts;
        final Exception failure = lastException;
        if (failure == null) {
            JdbcUtil.logSafely(() -> logger.debug("DB lock was not acquired(target={}) within timeout={} after attempts={}", target, timeout, attemptCount));
        } else {
            logFailure(failure,
                    () -> logger.warn(failure, "Failed to acquire DB lock(target={}) within timeout={} after attempts={}", target, timeout, attemptCount));
        }

        return null;
    }

    /**
     * Computes the expiry timestamp of a lock acquired or refreshed at {@code now} with the
     * given live time. The result is capped at {@link #MAX_EXPIRY_TIME_MILLIS}, which also avoids
     * overflow when {@code now + liveTime} would exceed {@link Long#MAX_VALUE}.
     *
     * @param now the current timestamp.
     * @param liveTime the lock live time in milliseconds.
     * @return the timestamp at which the lock expires.
     */
    private static Timestamp expiryTimestamp(final Timestamp now, final long liveTime) {
        final long nowTime = now.getTime();

        // WHY: saturating at Long.MAX_VALUE (year 292278994) made every INSERT and renewal fail on databases whose
        // date/time columns stop at year 9999 (MySQL, SQL Server, Oracle, PostgreSQL, HSQLDB, ...), so a "practically
        // unlimited" liveTime never acquired the lock. The cap changes nothing else: a row that is no longer refreshed is
        // still reclaimed after MAX_IDLE_TIME.
        return Dates.createTimestamp(liveTime >= MAX_EXPIRY_TIME_MILLIS - nowTime ? Math.max(nowTime, MAX_EXPIRY_TIME_MILLIS) : nowTime + liveTime);
    }

    /** Returns the bound below which an {@code update_time} is stale. A live row was written within {@link #MAX_IDLE_TIME} before {@code now}. */
    private static Timestamp staleBefore(final long now) {
        // WHY beyond now: a live row can be refreshed between reading the clock and the DELETE, or by a host whose clock is
        // slightly ahead. If daylight saving time ends in between, that row already holds a lower wall-clock time.
        return reclaimBefore(now - MAX_IDLE_TIME, now + MAX_IDLE_TIME);
    }

    /**
     * Returns the bound for reclaiming the rows whose time is before {@code threshold}, where a live row holds a time from
     * {@code threshold} to {@code latest}.
     *
     * <p>WHY not simply {@code threshold}: the columns hold the wall clock of the JVM's time zone, which is set back when
     * daylight saving time ends. A live row's time after that change is then a lower column value than an earlier
     * {@code threshold}, so another caller could take over a lease that is being renewed. The returned time is the first pass
     * of the wall-clock time the clock is set back to. No such column value is below it, and as an instant it is not after
     * {@code threshold}, so it is also safe for a column or driver that stores instants. The price is that some abandoned
     * rows are reclaimed later.</p>
     */
    private static Timestamp reclaimBefore(final long threshold, final long latest) {
        ZoneOffsetTransition next = null;

        try {
            next = TimeZone.getDefault().toZoneId().getRules().nextTransition(Instant.ofEpochMilli(threshold));
        } catch (final DateTimeException e) {
            // The application installed a TimeZone of its own, whose ID java.time does not know. Locks must still work.
        }

        if (next == null || !next.isOverlap() || next.getInstant().toEpochMilli() > latest) {
            return Dates.createTimestamp(threshold);
        }

        // The duration of an overlap is negative.
        return Dates.createTimestamp(Math.min(threshold, next.getInstant().plus(next.getDuration()).toEpochMilli()));
    }

    private boolean acquisitionCancelled() {
        return isClosed || Thread.currentThread().isInterrupted();
    }

    /**
     * Recognizes the INSERT being rejected by a unique constraint of the lock table, which for a table created by this class
     * is the one on {@code target}: a row for the target exists.
     *
     * <p>WHY only what is known to be a duplicate key: a violation of another kind of constraint is a real failure. A lock
     * table that was not created by this class can have, for example, a further {@code NOT NULL} column, and would reject
     * every acquisition. MySQL, MariaDB, SQL Server and Oracle report all of them with the same SQLState 23000 and exception
     * type, so only the vendor code tells them apart. A duplicate key that is not recognized here is still handled correctly,
     * but logged as a failure.</p>
     *
     * @param failure the failure of an acquisition attempt
     * @return {@code true} if the attempt found the target held
     */
    private static boolean isTargetHeld(final Exception failure) {
        if (!(failure instanceof final SQLException sqlFailure)) {
            return false;
        }

        final String sqlState = sqlFailure.getSQLState();

        if ("23505".equals(sqlState)) { // PostgreSQL, H2, HSQLDB, Derby, Db2
            return true;
        }

        return "23000".equals(sqlState) && switch (sqlFailure.getErrorCode()) {
            case 1062, 1586, 1022, // MySQL, MariaDB (1586: with the name of the key; 1022: reported by the storage engine)
                    2601, 2627, // SQL Server: unique index, unique constraint
                    2615, 2626, // Sybase, also 2601
                    335544665, 335544349, // Firebird: unique constraint, unique index
                    1, // Oracle
                    301, // SAP HANA
                    -239, -268 -> true; // Informix: unique index, unique constraint
            default -> false;
        };
    }

    // One mark per retry loop. JDBC reports successful execution before SQL logging and clearParameters,
    // either of which can throw before the caller receives the update count.
    private static final class InsertExecution implements IntConsumer {
        private boolean executed;

        @Override
        public void accept(final int updatedRows) {
            executed = updatedRows > 0;
        }
    }

    /**
     * Deletes an expired or stale row and attempts to insert the new lock using the same owned
     * auto-commit connection. If cleanup fails, the insertion still gets an independent attempt
     * with a fresh connection. Every connection is released before returning to the retry loop.
     *
     * @param target the lock target
     * @param hostName the current host name
     * @param code the new ownership code
     * @param liveTime the lock lease duration
     * @param execution records a successful INSERT before statement and connection cleanup
     * @return the inserted lease's start time, or {@code null} if no row was inserted
     * @throws SQLException if obtaining the insertion connection or inserting the lock fails
     */
    private Timestamp tryAcquireLock(final String target, final String hostName, final String code, final long liveTime, final InsertExecution execution)
            throws SQLException {
        if (!acquiringTargets.add(target)) {
            return null;
        }

        Connection conn = null;
        PreparedStatement insert = null;
        Throwable failure = null;

        try {
            conn = removeExpiredLock(target);

            // A pool or wrapper can report cancellation from the cleanup attempt as an undeclared
            // InterruptedException. Do not turn it into a second connection request and a successful INSERT.
            if (acquisitionCancelled()) {
                return null;
            }

            if (conn == null) {
                conn = openLockConnection();
                if (acquisitionCancelled()) {
                    return null;
                }
            }

            // Preparation can also block. Start the lease after the driver has prepared the INSERT
            // and bind the fixed parameter types directly, avoiding a SQL parse and varargs per retry.
            insert = JdbcUtil.prepareStatement(conn, lockSQL);
            insert.setString(1, hostName);
            insert.setString(2, target);
            insert.setString(3, code);
            insert.setString(4, LOCKED);
            final Timestamp now = Dates.createTimestamp(leaseTimeMillis.getAsLong());
            insert.setTimestamp(5, expiryTimestamp(now, liveTime));
            insert.setTimestamp(6, now);
            insert.setTimestamp(7, now);

            if (acquisitionCancelled() || JdbcUtil.executeUpdateWithCount(insert, execution) <= 0) {
                return null;
            }

            // Publish the order of successful INSERTs before another local attempt can reclaim the row.
            // An unsuccessful contender must leave the pending owner's code untouched.
            pendingCodes.put(target, code);
            return now;
        } catch (final Throwable e) { // NOSONAR - preserve undeclared driver failures
            failure = e;
            throw e;
        } finally {
            acquiringTargets.remove(target);

            // The INSERT is committed independently of the caller's transaction. A normal close
            // failure must not turn a successful insertion into a retry of an unregistered lock.
            closeLockResources(insert, conn, failure);
        }
    }

    private void releaseUndeliveredLock(final String target, final String code, final Throwable failure) {
        try {
            releaseLock(target, code);
        } catch (final Throwable cleanupFailure) { // NOSONAR - a failed release leaves the lease to expire
            handleCleanupFailure(failure, cleanupFailure);
        }
    }

    /**
     * Deletes the expired or stale lock row for the given target, if one exists, so that the
     * target can be locked again. On success, transfers the owned auto-commit connection to the
     * insertion attempt. On an exception, the connection is closed and the failure logged and suppressed;
     * an {@link Error} (for example a driver {@link LinkageError}) propagates.
     *
     * @param target the lock target whose expired lock should be removed.
     * @return the connection to reuse and close, or {@code null} if cleanup failed
     */
    private Connection removeExpiredLock(final String target) {
        Connection conn = null;

        try {
            conn = openLockConnection();
            // A pool wait can outlast close(). Hand the connection back to the attempt for normal cleanup
            // without modifying any rows or borrowing another connection.
            if (acquisitionCancelled()) {
                return conn;
            }

            deleteExpiredRow(conn, target);
            return conn;
        } catch (final Exception e) {
            // A failed statement may have left the connection unusable. Discard it before
            // trying the INSERT on a fresh connection.
            closeLockResources(null, conn, e);
            JdbcFailures.restoreInterruptIfInterrupted(e);
            logFailure(e, () -> logger.warn(e, "Failed to remove expired DB lock(target={})", target));
            return null;
        } catch (final Throwable e) { // NOSONAR
            closeLockResources(null, conn, e);
            throw e;
        }
    }

    private void deleteExpiredRow(final Connection conn, final String target) throws SQLException {
        final PreparedStatement delete = JdbcUtil.prepareStatement(conn, removeExpiredLockSQL);
        Throwable failure = null;
        try {
            delete.setString(1, target);
            // Include rows that expired while borrowing the connection or preparing the DELETE.
            final long now = leaseTimeMillis.getAsLong();
            delete.setTimestamp(2, reclaimBefore(now, Long.MAX_VALUE));
            delete.setTimestamp(3, staleBefore(now));
            if (!acquisitionCancelled() && JdbcUtil.executeUpdateWithCount(delete, count -> {
                if (count > 0) {
                    // Invalidate both stages atomically with registration. Otherwise the old owner
                    // could move its code between these maps while its deleted row is being invalidated.
                    synchronized (registrationLock) {
                        pendingCodes.remove(target);
                        targetCodePool.remove(target);
                    }
                }
            }) > 0) {
                JdbcUtil.logSafely(() -> logger.info("Removed expired DB lock(target={})", target));
            }
        } catch (final Throwable e) { // NOSONAR - preserve undeclared driver failures
            failure = e;
            throw e;
        } finally {
            closeLockResources(delete, null, failure);
        }
    }

    /**
     * Releases the distributed lock on the specified target resource.
     * The lock is released only if the provided {@code code} matches the unique code
     * associated with the currently held lock for that target. This mechanism ensures
     * that only the legitimate lock holder can release the lock.
     *
     * <p>If the lock is successfully released, the corresponding entry is removed from
     * the database table. If the lock does not exist, or if the provided code does not
     * match the stored code, the operation returns {@code false}. When {@code code} matches
     * a lock acquired by this instance, its local refresh entry is removed even if the row
     * is already absent, because this instance no longer owns a database lock to refresh, and
     * also if the deletion fails: this instance stops refreshing the released lock, so a row
     * left behind expires after its live time, or is reclaimed once it has not been refreshed
     * for a minute, unless a retried {@code unlock} deletes it first.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (DBLock dbLock = JdbcUtil.createDBLock(dataSource, "my_locks_table")) {
     *     String resourceIdentifier = "configuration_update";
     *     String lockCode = dbLock.tryLock(resourceIdentifier, 30000, 5000);   // Acquire lock for 30s, wait 5s
     *
     *     if (lockCode != null) {
     *         try {
     *             System.out.println("Lock acquired for: " + resourceIdentifier);
     *             // Perform configuration update
     *             // ...
     *         } finally {
     *             boolean released = dbLock.unlock(resourceIdentifier, lockCode);
     *             if (released) {
     *                 System.out.println("Lock successfully released for: " + resourceIdentifier);
     *             } else {
     *                 System.err.println("Failed to release lock for: " + resourceIdentifier + ". It might have expired or been released by another process.");
     *             }
     *         }
     *     } else {
     *         System.out.println("Failed to acquire lock for: " + resourceIdentifier);
     *     }
     * }
     * }</pre>
     *
     * @param target the unique identifier of the resource whose lock is to be released. Must not be {@code null} or empty.
     * @param code the unique code obtained during lock acquisition. Must not be {@code null} or empty.
     * @return {@code true} if the lock was successfully released; {@code false} otherwise (e.g., lock not found, code mismatch).
     * @throws IllegalStateException if this {@code DBLock} instance had already been closed when the call
     *         started; a concurrent {@link #close()} does not abort a release that is already in flight.
     * @throws IllegalArgumentException if {@code target} or {@code code} is {@code null} or empty.
     * @throws UncheckedSQLException if opening or configuring the connection, binding the target and lock code, or executing the lock deletion fails.
     */
    public boolean unlock(final String target, final String code) throws IllegalStateException, IllegalArgumentException, UncheckedSQLException {
        assertNotClosed();
        N.checkArgNotEmpty(target, cs.target);
        N.checkArgNotEmpty(code, cs.code);

        final LockInfo lockInfo = targetCodePool.get(target);

        if (lockInfo != null && Strings.equals(code, lockInfo.code)) {
            // Remove local ownership before executing DELETE so a concurrent refreshLocks() cycle does not contend on
            // or extend the releasing row, nor log a false stale-lock warning right after DELETE completes. Stopping
            // refresh upfront is also desired if DELETE fails, so any leftover row expires naturally instead of staying pinned.
            targetCodePool.remove(target, lockInfo);
        }

        final boolean unlocked;

        try {
            unlocked = releaseLock(target, code) > 0;
        } catch (final SQLException e) {
            JdbcFailures.logBeforeThrowing(() -> logger.warn(e, "Failed to release DB lock(target={})", target), e);
            throw new UncheckedSQLException(e);
        }

        if (unlocked) {
            JdbcUtil.logSafely(() -> logger.info("Released DB lock(target={})", target));
        } else {
            JdbcUtil.logSafely(() -> logger.warn("DB lock was not released(target={}); it may have expired or been released by another owner", target));
        }

        return unlocked;
    }

    /**
     * Closes this {@code DBLock} instance, releasing all associated resources.
     * This includes stopping the background scheduled task that refreshes locks
     * and marking this instance as unusable for further lock operations.
     *
     * <p>As part of closing, this method attempts to release every lock currently held by this
     * instance by deleting the corresponding rows from the lock table. Database exceptions
     * encountered while releasing individual locks are logged and suppressed. If no connection can be obtained, the remaining
     * locks are not attempted, so an unavailable data source delays {@code close()} by at most one
     * connection acquisition; locks that are not released stay held until their leases expire.</p>
     *
     * <p>This method does not wait for an acquisition in progress. If the acquisition has inserted
     * a row but has not registered it yet, that caller attempts to remove its own row before failing
     * with {@link IllegalStateException}.</p>
     *
     * <p>Once closed, any subsequent attempts to call {@code tryLock()} or {@code unlock()}
     * methods on this instance will result in an {@link IllegalStateException}.</p>
     *
     * <p>This method is idempotent: calling it multiple times on an already closed
     * instance has no additional effect. It is declared {@code synchronized} so concurrent
     * close attempts are serialized.</p>
     *
     * <p>An {@link Error} while stopping the refresh task propagates after the release attempt.
     * An error during release stops the loop and propagates, suppressed on the cancellation error
     * if both steps failed. Logging errors are deferred until cleanup finishes and are suppressed
     * on a cancellation or release error. A {@link VirtualMachineError} takes precedence over
     * earlier non-VM failures. Calling this method on an already closed instance does not
     * raise {@link IllegalStateException}. Cancelling the refresh task does not wait for a refresh run that is
     * already in flight; interruption is requested and the run may overlap the lock release that follows, which is harmless
     * because a refresh only updates rows that still exist. A refresh failing with an exception once this method has begun
     * (for example because of the interruption) is logged at debug level only and ends that run.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (DBLock dbLock = JdbcUtil.createDBLock(dataSource, "my_locks_table")) {
     *     // Perform operations using the DBLock instance
     *     String lockCode = dbLock.tryLock("some_resource");
     *     if (lockCode != null) {
     *         try {
     *             // ... critical section ...
     *         } finally {
     *             dbLock.unlock("some_resource", lockCode);
     *         }
     *     }
     * }
     * }</pre>
     *
     */
    @Override
    public synchronized void close() {
        final boolean alreadyClosed;
        synchronized (registrationLock) {
            alreadyClosed = isClosed;
            isClosed = true;
        }
        if (alreadyClosed) {
            JdbcUtil.logSafely(() -> logger.debug("DBLock is already closed"));
            return;
        }

        closed.countDown();

        // Once the closed flag is visible a second close cannot retry cleanup. Defer diagnostic
        // errors so they cannot strand rows or mask an error stopping the task or releasing a lock.
        // Only a VirtualMachineError among them takes precedence over those errors.
        Throwable logFailure = logCapturingError(() -> logger.info("Closing DBLock(activeLocks={})", targetCodePool.size()));

        // Cancel the scheduled refresh task first to prevent interference during lock release
        Throwable failure = null;
        if (scheduledFuture != null) {
            try {
                // Cancellation can fail too; still release the held rows below because close()
                // has already marked this instance closed and cannot retry cleanup on a later call.
                scheduledFuture.cancel(true);
                if (!scheduledFuture.isCancelled()) {
                    scheduledFuture.get();
                }
            } catch (final InterruptedException e) {
                // Preserve interrupt flag so callers up the stack can detect cancellation.
                Thread.currentThread().interrupt();
                logFailure = mergePreservingVmError(logFailure,
                        logCleanupFailure(e, () -> logger.debug(e, "Interrupted while awaiting DB lock refresh task termination during close")));
            } catch (final Exception e) {
                // A scheduler can wrap interruption of this wait. A worker's ExecutionException is independent.
                JdbcFailures.restoreInterruptIfInterrupted(e);
                logFailure = mergePreservingVmError(logFailure, logCleanupFailure(e, () -> logger.debug(e, "DB lock refresh task stopped during close")));
            } catch (final Throwable e) { // NOSONAR - release the rows even if the scheduler throws an undeclared failure
                failure = e;
            }
        }

        // Release all held locks from the database
        try (LockStatement unlockStatement = new LockStatement(LockOperation.RELEASE)) {
            final int heldLocks = targetCodePool.size();
            int attempted = 0;

            for (final Map.Entry<String, LockInfo> entry : targetCodePool.entrySet()) {
                attempted++;

                try {
                    unlockStatement.execute(entry.getKey(), entry.getValue().code, null);
                    logFailure = logCapturingError(() -> logger.debug("Released DB lock(target={}) during close", entry.getKey()), logFailure);
                } catch (final Exception e) {
                    JdbcFailures.restoreInterruptIfInterrupted(e);
                    logFailure = mergePreservingVmError(logFailure,
                            logCleanupFailure(e, () -> logger.warn(e, "Failed to release DB lock(target={}) during close", entry.getKey())));

                    // As in refreshLocks(): an unavailable pool must cost at most one acquisition timeout, rather than
                    // one per held lock while this synchronized method blocks.
                    if (unlockStatement.connectionAcquisitionFailed) {
                        final int skipped = heldLocks - attempted;
                        if (skipped > 0) {
                            logFailure = logCapturingError(() -> logger.warn(
                                    "Stopped releasing DB locks during close: no connection could be obtained(skipped={}). Remaining rows can expire.",
                                    skipped), logFailure);
                        }

                        break;
                    }
                }
            }
        } catch (final Throwable releaseFailure) { // NOSONAR
            failure = mergePreservingVmError(failure, releaseFailure);
        } finally {
            // A driver Error still escapes, but this closed instance cannot release or refresh any entry again.
            targetCodePool.clear();
        }

        if (failure != null || logFailure != null) {
            throw JdbcFailures.rethrow(mergePreservingVmError(failure, logFailure));
        }

        JdbcUtil.logSafely(() -> logger.info("Closed DBLock"));
    }

    /**
     * Verifies that this {@code DBLock} instance has not been closed.
     *
     * @throws IllegalStateException if {@link #close()} has already been called.
     */
    private void assertNotClosed() throws IllegalStateException {
        if (isClosed) {
            throw new IllegalStateException("This DBLock has been closed");
        }
    }

    /**
     * Opens an independently owned connection for immediately visible lock-table changes: from the target data source of a
     * Spring {@code TransactionAwareDataSourceProxy}, whose own connections are those of the current Spring transaction
     * (switching one to auto-commit would commit that transaction's work).
     *
     * @return an auto-commit connection that the caller must close
     * @throws SQLException if obtaining or configuring the connection fails
     */
    private Connection openLockConnection() throws SQLException {
        final Connection conn = JdbcUtil.dataSourceOutsideSpringTransaction(ds).getConnection();

        try {
            if (!conn.getAutoCommit()) {
                conn.setAutoCommit(true);
            }

            return conn;
        } catch (final Throwable e) { // NOSONAR - wrappers can throw undeclared checked exceptions after obtaining a connection
            try {
                conn.close();
            } catch (final Throwable closeFailure) { // NOSONAR
                handleCleanupFailure(e, closeFailure);
            }

            throw e;
        }
    }

    /** Deletes one lease with the same fixed bindings and cleanup policy used during close. */
    private int releaseLock(final String target, final String code) throws SQLException {
        try (LockStatement release = new LockStatement(LockOperation.RELEASE)) {
            return release.execute(target, code, null);
        }
    }

    // Ensures an escaping non-LinkageError appender Error retains the unlogged SQL/cleanup failure as suppressed.
    private static void logFailure(final Throwable failure, final Runnable diagnostic) {
        final Throwable logError = logCleanupFailure(failure, diagnostic);
        if (logError != null) {
            throw JdbcFailures.rethrow(logError);
        }
    }

    private static void closeLockResources(final PreparedStatement stmt, final Connection conn, final Throwable failure) {
        try {
            JdbcUtil.closeQuietly(stmt, conn);
        } catch (final Throwable closing) { // NOSONAR - a warning appender can throw an undeclared failure
            handleCleanupFailure(failure, closing);
        }
    }

    // Never retry an ordinary exception if cleanup also failed with an Error. Among errors, keep
    // the first one unless a later VM failure would otherwise be hidden by a recoverable driver error.
    private static void handleCleanupFailure(final Throwable failure, final Throwable cleanup) {
        if (cleanup instanceof final Error error && !(failure instanceof Error)) {
            if (failure != null) {
                JdbcFailures.addSuppressed(error, failure);
            }
            throw error;
        }

        JdbcFailures.propagateCleanupFailure(failure, cleanup);
    }

    private enum LockOperation {
        REFRESH, RELEASE
    }

    /** Reuses an owned auto-commit connection and statement within one maintenance cycle. */
    private final class LockStatement implements AutoCloseable, IntConsumer {
        private final LockOperation operation;
        private Connection connection;
        private PreparedStatement statement;
        private boolean connectionAcquisitionFailed;
        private LockInfo refreshing;
        private long renewalTime;

        private LockStatement(final LockOperation operation) {
            this.operation = operation;
        }

        /**
         * Executes the operation for the given lock, opening the connection and preparing the statement on
         * first use. On any failure both are closed, so the next call starts with fresh resources; whether the
         * failure was the connection acquisition itself is recorded in {@code connectionAcquisitionFailed}.
         *
         * @param target the locked resource
         * @param code the acquisition code
         * @param info the current lease to refresh, or {@code null} for a release
         * @return the affected row count
         * @throws SQLException if obtaining the connection, or preparing, binding or executing the statement, fails
         */
        private int execute(final String target, final String code, final LockInfo info) throws SQLException {
            connectionAcquisitionFailed = false;

            try {
                if (statement == null) {
                    try {
                        connection = openLockConnection();
                    } catch (final Throwable e) { // NOSONAR
                        // An Error from the DataSource (e.g. a missing driver class) is as unlikely to
                        // clear up for the next lock of the same cycle as an unavailable pool.
                        connectionAcquisitionFailed = true;
                        throw e;
                    }
                    statement = JdbcUtil.prepareStatement(connection, operation == LockOperation.REFRESH ? refreshSQL : unlockSQL);
                }

                if (operation == LockOperation.REFRESH) {
                    // A pool wait can exceed the lease. Sample the clock only after the statement is ready,
                    // otherwise even a successful refresh can write an expiry time that is already in the past.
                    final Timestamp now = Dates.createTimestamp(leaseTimeMillis.getAsLong());
                    // The SQL and parameter types are fixed. Bind directly to avoid parsing the same statement
                    // on every cycle and allocating a parameter array for each held lock.
                    statement.setTimestamp(1, now);
                    statement.setTimestamp(2, expiryTimestamp(now, info.liveTime));
                    statement.setString(3, target);
                    statement.setString(4, code);

                    // An unlock or close can complete while waiting for the pool or binding a reused statement.
                    // If its DELETE failed, refreshing the abandoned row would delay recovery by another lease.
                    if (isClosed || targetCodePool.get(target) != info) {
                        return 0;
                    }

                    // Reuse the callback for the whole cycle. Publish the bound time before SQL logging
                    // or clearParameters can block or fail while tryLock is handing out this lease.
                    refreshing = info;
                    renewalTime = now.getTime();
                    try {
                        return JdbcUtil.executeUpdateWithCount(statement, this);
                    } finally {
                        refreshing = null;
                    }
                }

                statement.setString(1, target);
                statement.setString(2, code);
                return JdbcUtil.executeUpdate(statement);
            } catch (final Throwable e) { // NOSONAR - discard failed resources even for an undeclared checked exception
                // A failed driver statement/connection may be unusable. A later lock can make
                // an independent attempt with fresh resources.
                try {
                    close();
                } catch (final Throwable closeFailure) { // NOSONAR - preserve the execution failure even if logging fails
                    handleCleanupFailure(e, closeFailure);
                }
                throw e;
            }
        }

        @Override
        public void accept(final int updatedRows) {
            if (updatedRows >= 0) {
                // On zero rows, invalidate the handoff before a failed cleanup can prevent
                // refreshLocks from removing the entry from the pool.
                refreshing.updatedAt = updatedRows == 0 ? LockInfo.MISSING : renewalTime;
            }
        }

        /**
         * Closes the statement and connection opened by {@link #execute(String, String, LockInfo)}, if any.
         * Ordinary driver exceptions are logged as for {@link JdbcUtil#closeQuietly(java.sql.Statement, Connection)}.
         * Driver errors and failures that escape the warning logger propagate. Idempotent.
         */
        @Override
        public void close() {
            final PreparedStatement statementToClose = statement;
            final Connection connectionToClose = connection;
            statement = null;
            connection = null;
            JdbcUtil.closeQuietly(statementToClose, connectionToClose);
        }
    }

    /**
     * Holds the state of a lock acquired by this instance: the unique {@code code} identifying
     * the lock and its {@code liveTime} (lease-expiry window in milliseconds) used by the
     * background refresh task.
     */
    private static final class LockInfo {
        private static final long MISSING = Long.MIN_VALUE;
        private final String code;
        private final long liveTime;
        private volatile long updatedAt;

        LockInfo(final String code, final long liveTime, final long insertedAt) {
            this.code = code;
            this.liveTime = liveTime;
            updatedAt = insertedAt;
        }

        boolean isCurrent(final long now) {
            // The cleanup DELETE uses a strict inequality for both expiration and stale-row reclamation.
            final long lastWrite = updatedAt;
            return lastWrite != MISSING && now - lastWrite <= Math.min(liveTime, MAX_IDLE_TIME);
        }
    }
}
