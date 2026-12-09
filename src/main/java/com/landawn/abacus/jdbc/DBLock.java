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

import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.logging.Logger;
import com.landawn.abacus.logging.LoggerFactory;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.util.Dates;
import com.landawn.abacus.util.IOUtil;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Strings;

/**
 * Provides a robust distributed locking mechanism leveraging a dedicated database table.
 * This class facilitates coordination among multiple application instances or processes
 * to ensure exclusive access to shared resources, thereby preventing race conditions
 * and data corruption in distributed environments.
 *
 * <p>The locking mechanism relies on a database table with the following essential columns:</p>
 * <ul>
 *   <li>{@code host_name}: Identifies the host that currently holds the lock.</li>
 *   <li>{@code target}: The unique identifier of the resource being locked (enforced by a unique constraint).</li>
 *   <li>{@code code}: A unique, randomly generated code for the specific lock acquisition instance.</li>
 *   <li>{@code status}: The state of the lock; always {@link #LOCKED} for an existing row, because a lock
 *       is released by deleting its row.</li>
 *   <li>{@code expiry_time}: The timestamp when the lock is scheduled to automatically expire.</li>
 *   <li>{@code update_time}: The last time the lock was refreshed or updated.</li>
 *   <li>{@code create_time}: The timestamp when the lock was initially acquired.</li>
 * </ul>
 *
 * <p>Key features and benefits:</p>
 * <ul>
 *   <li><b>Deadlock Prevention:</b> Locks automatically expire after a configurable {@code liveTime},
 *       mitigating permanent deadlocks if an application instance crashes.</li>
 *   <li><b>Liveness Assurance:</b> Active locks are periodically refreshed by a background scheduler
 *       to extend their {@code expiry_time} for long-running critical sections.</li>
 *   <li><b>Automatic Cleanup:</b> An expired or stale row (e.g., left by a crashed host) is deleted when a
 *       caller next tries to lock the same target, and rows left on this host by an earlier process and not
 *       refreshed within the last minute are deleted when a {@code DBLock} is created.</li>
 *   <li><b>Configurable Behavior:</b> Offers flexible control over lock {@code liveTime}, acquisition
 *       {@code timeout}, and {@code retryInterval} for diverse use cases.</li>
 *   <li><b>Optimistic Locking:</b> Utilizes optimistic locking principles to handle concurrent lock
 *       acquisition attempts efficiently.</li>
 * </ul>
 *
 * <p><b>Thread Safety:</b> Instances are thread-safe. Multiple threads may concurrently invoke
 * {@link #tryLock(String, long, long, long)} and {@link #unlock(String, String)} on the same
 * {@code DBLock} instance. Each acquisition is keyed by its {@code target} and protected by a
 * unique per-acquisition {@code code}, so only the holder that supplies the matching {@code code}
 * can release a given lock.</p>
 *
 * <p>Lock-table operations use their own auto-commit connections so acquisition, renewal, and
 * release are visible independently of the caller's transaction. Supply a data source that
 * returns independent connections, rather than a proxy that always returns the caller's
 * transaction-bound connection.</p>
 *
 * <p>Instances are normally obtained through {@link JdbcUtil#createDBLock(DataSource, String)} rather
 * than constructed directly. The {@link #close()} method should be called when the lock is no
 * longer needed to stop the background refresh task and release any locks still held.</p>
 *
 * <p><b>&#9888; Warning:</b> Lease timestamps are computed from each participating JVM's wall clock
 * and bound as {@link Timestamp}s, which the driver converts in the JVM's default time zone, while the
 * lock table's {@code TIMESTAMP} columns hold no time zone on most databases. Hosts using the same lock
 * table must keep their clocks synchronized and use the same default time zone; significant skew, or a
 * different zone, can make one host consider another host's actively refreshed lease expired.</p>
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
     * Shared scheduled executor that runs the periodic lock-refresh task of every
     * {@code DBLock} instance; initialized once in the static initializer.
     */
    static final ScheduledExecutorService scheduledExecutor;
    static {
        // The pool creates its threads lazily, on whichever thread schedules a refresh task while it has fewer than eight,
        // and the shutdown hook thread is created on the thread initializing this class. Neither may inherit that caller's
        // context class loader, inheritable thread-locals or (before JDK 24) access control context: kept by this JVM-wide
        // pool, and by the hook until JVM exit, they would pin an application's class loader when several applications
        // share this library.
        final ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(8,
                isolatedThreadFactory(Thread.ofPlatform().name("DBLock-refresh-", 1).daemon(true)));
        executor.setKeepAliveTime(180, TimeUnit.SECONDS);
        executor.allowCoreThreadTimeOut(true);
        executor.setRemoveOnCancelPolicy(true);
        scheduledExecutor = Executors.unconfigurableScheduledExecutorService(executor);

        // Same as MoreExecutors.getExitingScheduledExecutorService(executor), whose hook thread would inherit both.
        Runtime.getRuntime().addShutdownHook(isolatedThreadFactory(Thread.ofPlatform().name("DBLock-shutdown-hook")).newThread(() -> {
            executor.shutdown();

            try {
                executor.awaitTermination(120, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
    }

    /**
     * Returns a factory of normal-priority threads configured by {@code builder} that inherit neither the creating thread's
     * inheritable thread-locals, nor its context class loader (their context class loader is this class's loader), nor,
     * before JDK 24, the access control context of its stack (they inherit only this class's protection domain).
     *
     * @param builder the thread builder, with the name and daemon status set
     * @return the thread factory
     */
    @SuppressWarnings("removal")
    private static ThreadFactory isolatedThreadFactory(final Thread.Builder.OfPlatform builder) {
        final ThreadFactory factory = builder.priority(Thread.NORM_PRIORITY).inheritInheritableThreadLocals(false).factory();
        final ClassLoader classLoader = DBLock.class.getClassLoader();

        return runnable -> {
            // WHY privileged: before JDK 24 a new thread keeps AccessController.getContext() of its creator, which holds the
            // protection domain, and so the class loader, of every class on the creating stack (an application's request
            // handler, say). Created in a privileged block it keeps only the frames up to this one. From JDK 24 on no
            // context is kept and doPrivileged just runs the action.
            final Thread thread = java.security.AccessController.doPrivileged((java.security.PrivilegedAction<Thread>) () -> factory.newThread(runnable));
            thread.setContextClassLoader(classLoader);
            return thread;
        };
    }

    /**
     * The data source used to obtain connections for all lock-table operations.
     */
    private final DataSource ds;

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
     *       the {@code update_time} and {@code expiry_time} of all currently held locks. This prevents
     *       long-running operations from losing their locks prematurely.</li>
     * </ol>
     *
     * <p>The lock table schema is designed to support optimistic locking and automatic expiration.
     * It includes a unique constraint on the {@code target} column to ensure only one active lock
     * per resource at any given time.</p>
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
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        JdbcUtil.splitQualifiedSqlIdentifier(tableName, cs.tableName);

        this.ds = ds;
        try (Connection conn = openLockConnection()) {
            final String sqlTableName = JdbcUtil.toQualifiedSqlIdentifier(conn, tableName, cs.tableName);

            removeExpiredLockSQL = "DELETE FROM " + sqlTableName + " WHERE target = ? AND (expiry_time < ? OR update_time < ?)"; //NOSONAR
            lockSQL = "INSERT INTO " + sqlTableName + " (host_name, target, code, status, expiry_time, update_time, create_time) VALUES (?, ?, ?, ?, ?, ?, ?)";
            unlockSQL = "DELETE FROM " + sqlTableName + " WHERE target = ? AND code = ?"; //NOSONAR
            refreshSQL = "UPDATE " + sqlTableName + " SET update_time = ?, expiry_time = ? WHERE target = ? AND code = ?";

            final String schema = "CREATE TABLE " + sqlTableName
                    + "(host_name VARCHAR(64), target VARCHAR(255) NOT NULL, code VARCHAR(64), status VARCHAR(16) NOT NULL, "
                    + "expiry_time TIMESTAMP NOT NULL, update_time TIMESTAMP NOT NULL, create_time TIMESTAMP NOT NULL, UNIQUE (target))";

            JdbcUtil.createTableIfNotExists(conn, tableName, schema);

            if (!JdbcUtil.tableExists(conn, tableName)) {
                throw new IllegalStateException("Lock table does not exist after creation attempt: " + tableName);
            }

            // Only reap rows that are BOTH older than this JVM's start AND no longer refreshed (stale
            // update_time): another JVM on the same host may be actively holding locks under the same
            // host_name, and its live (refreshed) rows must not be deleted.
            final String removeDeadLockSQL = "DELETE FROM " + sqlTableName + " WHERE host_name = ? AND create_time < ? AND update_time < ?";

            final int removedDeadLocks = JdbcUtil.executeUpdate(conn, removeDeadLockSQL, IOUtil.getHostName(),
                    Dates.createTimestamp(ManagementFactory.getRuntimeMXBean().getStartTime()),
                    Dates.createTimestamp(System.currentTimeMillis() - MAX_IDLE_TIME));

            logger.info("Initialized DBLock(tableName={}, removedDeadLocks={})", tableName, removedDeadLocks);
        } catch (final SQLException e) {
            logger.warn(e, "Failed to initialize DBLock(tableName={})", tableName);
            throw new UncheckedSQLException(e);
        }

        scheduledFuture = scheduledExecutor.scheduleWithFixedDelay(this::refreshLocks, 1000L, 1000L, TimeUnit.MILLISECONDS);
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

        try (LockStatement refreshStatement = new LockStatement(refreshSQL)) {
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
                    final Timestamp now = Dates.currentTimestamp();
                    final Timestamp expiry = expiryTimestamp(now, info.liveTime());

                    final int updated = refreshStatement.execute(now, expiry, entry.getKey(), info.code());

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

                            if (logger.isWarnEnabled()) {
                                logger.warn("Removed stale lock from pool(target={})", entry.getKey());
                            }
                        }
                    } else {
                        refreshed++;
                    }
                } catch (final Throwable e) { // NOSONAR
                    failed++;

                    // WHY: close() cancels this task with interruption and releases every lock itself, so a refresh failing
                    // meanwhile (e.g. a pool that fails a connection request of an interrupted thread) is no lock left
                    // unrefreshed: a WARN would be a false alarm, and refreshing the rest of the closed instance's locks is moot.
                    if (isClosed && e instanceof Exception) {
                        logger.debug(e, "Stopped refreshing DB locks: DBLock closed during refresh(target={})", entry.getKey());
                        break;
                    }

                    if (!(e instanceof Exception)) {
                        logger.error(e, "Failed to refresh DB lock(target={})", entry.getKey());
                    } else if (logger.isWarnEnabled()) {
                        logger.warn(e, "Failed to refresh DB lock(target={})", entry.getKey());
                    }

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
            try {
                if (!(e instanceof Exception)) {
                    logger.error(e, "Error occurred in DB lock refresh task(active={})", targetCodePool.size());
                } else if (logger.isWarnEnabled()) {
                    logger.warn(e, "Error occurred in DB lock refresh task(active={})", targetCodePool.size());
                }
            } catch (final Throwable logFailure) { // NOSONAR
                // Even logging failed (e.g. out of memory); keeping the refresh schedule alive matters more.
            }
        }
    }

    /**
     * Attempts to acquire a distributed lock on the specified target resource using default settings.
     * This method uses {@link #DEFAULT_LOCK_LIVE_TIME} (3 minutes) for the lock's validity duration
     * and {@link #DEFAULT_TIMEOUT} (3 seconds) as the maximum time to wait for the lock.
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
     *         could not be acquired within the default timeout, or if the calling thread was interrupted
     *         while waiting (in which case the thread's interrupt status is preserved).
     * @throws IllegalStateException if this {@code DBLock} instance has already been closed, or is closed
     *         concurrently with a successful acquisition: deletion of the inserted row is attempted and no lock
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
     * <p>The method will try to acquire the lock for up to {@code timeout} milliseconds.
     * If successful, a unique lock code is returned; otherwise, {@code null} is returned.</p>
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
     * @param timeout the maximum time in milliseconds to wait for the lock. Must be non-negative.
     * @return a unique {@code String} code representing the acquired lock, or {@code null} if the lock
     *         could not be acquired within the specified timeout, or if the calling thread was interrupted
     *         while waiting (in which case the thread's interrupt status is preserved).
     * @throws IllegalStateException if this {@code DBLock} instance has already been closed, or is closed
     *         concurrently with a successful acquisition: deletion of the inserted row is attempted and no lock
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
     * refreshed. A background task attempts to refresh active locks with a one-second delay between cycles. Choose a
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
     *        this window while the lock remains held. Must be positive.
     * @param timeout the maximum time in milliseconds to wait for the lock. Must be non-negative.
     * @return a unique {@code String} code representing the acquired lock, or {@code null} if the lock
     *         could not be acquired within the specified timeout, or if the calling thread was interrupted
     *         while waiting (in which case the thread's interrupt status is preserved).
     * @throws IllegalStateException if this {@code DBLock} instance has already been closed, or is closed
     *         concurrently with a successful acquisition: deletion of the inserted row is attempted and no lock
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
     * <p>This is the most flexible {@code tryLock} method. It tries to acquire the lock by inserting
     * a new record into the lock table. If the initial attempt fails (meaning another process
     * holds the lock), it will repeatedly retry after {@code retryInterval} milliseconds until
     * the total {@code timeout} is reached. Before each acquisition attempt, it removes any expired
     * locks for the target to reduce stale lock contention.</p>
     *
     * <p>A transient failure of an individual acquisition attempt (for example, a unique-constraint
     * violation surfaced as a {@link SQLException} because another holder currently owns the lock)
     * is caught and recorded but does not abort the loop; the method simply waits and retries. If
     * the calling thread is interrupted while sleeping between attempts, the loop stops immediately,
     * the thread's interrupt status is restored, and {@code null} is returned. When the timeout
     * elapses without success, {@code null} is returned and the last failure (if any) is logged.</p>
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
     *        this window while the lock remains held. Must be positive.
     * @param timeout the maximum time in milliseconds to wait for the lock. Must be non-negative.
     * @param retryInterval the time in milliseconds to wait between retry attempts. A value of 0 means
     *        an internal minimum (1 ms) delay is used to avoid a tight spin loop. Must be non-negative.
     * @return a unique {@code String} code representing the acquired lock, or {@code null} if the lock
     *         could not be acquired before {@code timeout} elapsed or before the internal attempt-count
     *         safeguard (derived from {@code timeout / retryInterval}) was exhausted, or if the calling
     *         thread was interrupted while waiting (in which case the thread's interrupt status is
     *         preserved). An exception from an individual acquisition attempt is logged, not thrown; an {@link Error}
     *         (for example a driver {@link LinkageError}) propagates.
     * @throws IllegalStateException if this {@code DBLock} instance has already been closed, or is closed
     *         concurrently with a successful acquisition: deletion of the inserted row is attempted and no lock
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

        final String code = Strings.uuid();

        final long startNanos = System.nanoTime();
        final long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeout);
        int attempts = 0;
        final long maxAttemptsLong = timeout / Math.max(retryInterval, 1);
        final long maxAttemptsWithBuffer = maxAttemptsLong >= (Integer.MAX_VALUE - 1000L) ? Integer.MAX_VALUE : maxAttemptsLong + 1000L; // Safeguard against infinite loop
        final int maxAttempts = (int) maxAttemptsWithBuffer;
        Exception lastException = null;

        // Host name is process-constant; resolve it once instead of on every retry attempt
        // (IOUtil.getHostName() can perform an InetAddress/DNS lookup).
        final String hostName = IOUtil.getHostName();

        if (logger.isDebugEnabled()) {
            logger.debug("Trying to acquire DB lock(target={}, liveTime={}, timeout={}, retryInterval={})", target, liveTime, timeout, retryInterval);
        }

        do {
            boolean acquired = false;

            try {
                acquired = tryAcquireLock(target, hostName, code, liveTime);
            } catch (final Exception e) {
                if (logger.isDebugEnabled()) {
                    logger.debug(e, "Failed to acquire DB lock(target={}, attempt={})", target, attempts + 1);
                }
                lastException = e;
            }

            if (acquired) {
                // Keep our closed-instance exception outside the retry catch: an IllegalStateException
                // from a driver or connection pool is an acquisition failure and must still be retried.
                // Synchronizing with close() keeps registration in targetCodePool atomic with isClosed,
                // while keeping JDBC cleanup and logging outside the monitor.
                boolean closedConcurrently = false;

                synchronized (this) {
                    if (isClosed) {
                        closedConcurrently = true;
                    } else {
                        targetCodePool.put(target, new LockInfo(code, liveTime));
                    }
                }

                if (closedConcurrently) {
                    try {
                        executeLockUpdate(unlockSQL, target, code);
                    } catch (final Exception cleanupFailure) {
                        logger.warn(cleanupFailure, "Failed to remove DB lock acquired concurrently with close(target={})", target);
                    }

                    throw new IllegalStateException("This DBLock has been closed");
                }

                logger.info("Acquired DB lock(target={}, liveTime={}, attempts={})", target, liveTime, attempts + 1);

                return code;
            }

            boolean interruptedDuringSleep = false;

            final long remainingNanos = timeoutNanos - Math.max(0L, System.nanoTime() - startNanos);

            if (remainingNanos <= 0) {
                attempts++;
                break;
            }

            final long remainingTime = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));

            try {
                // Minimum 1ms delay to prevent a tight spin loop when retryInterval is 0.
                N.sleep(Math.min(retryInterval > 0 ? retryInterval : 1, remainingTime));
            } catch (final UncheckedInterruptedException e) {
                // N.sleep restores the interrupt flag and rethrows on interruption; route it through the
                // same clean-cancellation path below instead of letting it escape lock() as a RuntimeException.
                interruptedDuringSleep = true;
            }

            if (interruptedDuringSleep || Thread.interrupted()) {
                // Preserve the interrupt flag so callers up the stack can detect the cancellation.
                Thread.currentThread().interrupt();
                logger.warn("Interrupted while acquiring DB lock(target={}, attempts={})", target, attempts + 1);
                return null;
            }

            attempts++;
        } while (Math.max(0L, System.nanoTime() - startNanos) < timeoutNanos && attempts < maxAttempts);

        if (lastException == null) {
            if (logger.isDebugEnabled()) {
                logger.debug("DB lock was not acquired(target={}) within timeout={} after attempts={}", target, timeout, attempts);
            }
        } else if (logger.isWarnEnabled()) {
            logger.warn(lastException, "Failed to acquire DB lock(target={}) within timeout={} after attempts={}", target, timeout, attempts);
        }

        return null;
    }

    /**
     * Computes the expiry timestamp of a lock acquired or refreshed at {@code now} with the
     * given live time. The result saturates at {@link Long#MAX_VALUE} milliseconds to avoid
     * overflow when {@code now + liveTime} would exceed it.
     *
     * @param now the current timestamp.
     * @param liveTime the lock live time in milliseconds.
     * @return the timestamp at which the lock expires.
     */
    private static Timestamp expiryTimestamp(final Timestamp now, final long liveTime) {
        final long nowTime = now.getTime();

        return Dates.createTimestamp(liveTime > Long.MAX_VALUE - nowTime ? Long.MAX_VALUE : nowTime + liveTime);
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
     * @return whether the new lock row was inserted
     * @throws SQLException if obtaining the insertion connection or inserting the lock fails
     */
    @SuppressWarnings("deprecation")
    private boolean tryAcquireLock(final String target, final String hostName, final String code, final long liveTime) throws SQLException {
        Connection conn = removeExpiredLock(target);

        try {
            if (conn == null) {
                conn = openLockConnection();
            }

            // The lease starts once the connection is in hand: taken before a slow acquisition (a pool wait after a failed
            // cleanup), the row was written with a lease shortened by the wait, already expired or stale if it was long.
            final Timestamp now = Dates.currentTimestamp();

            return JdbcUtil.executeUpdate(conn, lockSQL, hostName, target, code, LOCKED, expiryTimestamp(now, liveTime), now, now) > 0;
        } finally {
            // The INSERT is committed independently of the caller's transaction. A normal close
            // failure must not turn a successful insertion into a retry of an unregistered lock.
            JdbcUtil.closeQuietly(conn);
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
    @SuppressWarnings("deprecation")
    private Connection removeExpiredLock(final String target) {
        Connection conn = null;
        boolean reusable = false;

        try {
            conn = openLockConnection();
            // WHY after openLockConnection(): a slow pool wait must not make "now" stale, which would treat a row that
            // expired during the wait as still live (and use an outdated idle cutoff).
            final Timestamp now = Dates.currentTimestamp();

            if ((JdbcUtil.executeUpdate(conn, removeExpiredLockSQL, target, now, Dates.createTimestamp(now.getTime() - MAX_IDLE_TIME)) > 0)
                    && logger.isInfoEnabled()) {
                logger.info("Removed expired DB lock(target={})", target);
            }

            reusable = true;
            return conn;
        } catch (final Exception e) {
            if (logger.isWarnEnabled()) {
                logger.warn(e, "Failed to remove expired DB lock(target={})", target);
            }

            return null;
        } finally {
            if (!reusable) {
                // A failed statement may have left its connection unusable. Do not pass it to
                // the INSERT, which must remain possible even when expired-row cleanup fails.
                JdbcUtil.closeQuietly(conn);
            }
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

        if (lockInfo != null && Strings.equals(code, lockInfo.code())) {
            // Remove local ownership before executing DELETE so a concurrent refreshLocks() cycle does not contend on
            // or extend the releasing row, nor log a false stale-lock warning right after DELETE completes. Stopping
            // refresh upfront is also desired if DELETE fails, so any leftover row expires naturally instead of staying pinned.
            targetCodePool.remove(target, lockInfo);
        }

        final boolean unlocked;

        try {
            unlocked = executeLockUpdate(unlockSQL, target, code) > 0;
        } catch (final SQLException e) {
            logger.warn(e, "Failed to release DB lock(target={})", target);
            throw new UncheckedSQLException(e);
        }

        if (unlocked) {
            logger.info("Released DB lock(target={})", target);
        } else {
            logger.warn("DB lock was not released(target={}); it may have expired or been released by another owner", target);
        }

        return unlocked;
    }

    /**
     * Closes this {@code DBLock} instance, releasing all associated resources.
     * This includes stopping the background scheduled task that refreshes locks
     * and marking this instance as unusable for further lock operations.
     *
     * <p>As part of closing, this method attempts to release every lock currently held by this
     * instance by deleting the corresponding rows from the lock table. Any database error
     * encountered while releasing an individual lock is logged and suppressed, so {@code close()}
     * never propagates such failures to the caller. If no connection can be obtained, the remaining
     * locks are not attempted, so an unavailable data source delays {@code close()} by at most one
     * connection acquisition; locks that are not released stay held until their leases expire.</p>
     *
     * <p>Once closed, any subsequent attempts to call {@code tryLock()} or {@code unlock()}
     * methods on this instance will result in an {@link IllegalStateException}.</p>
     *
     * <p>This method is idempotent: calling it multiple times on an already closed
     * instance has no additional effect. It is declared {@code synchronized} so concurrent
     * close attempts are serialized.</p>
     *
     * <p>Exceptions raised while stopping the refresh task or deleting a lock row are logged and
     * swallowed; errors are not caught. Calling this method on an already closed instance does not raise
     * {@link IllegalStateException}. Cancelling the refresh task does not wait for a refresh run that is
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
        if (isClosed) {
            logger.debug("DBLock is already closed");
            return;
        }

        isClosed = true;

        logger.info("Closing DBLock(activeLocks={})", targetCodePool.size());

        // Cancel the scheduled refresh task first to prevent interference during lock release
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
                logger.debug(e, "Interrupted while awaiting DB lock refresh task termination during close");
            } catch (final Exception e) {
                logger.debug(e, "DB lock refresh task stopped during close");
            }
        }

        // Release all held locks from the database
        try (LockStatement unlockStatement = new LockStatement(unlockSQL)) {
            final int heldLocks = targetCodePool.size();
            int attempted = 0;

            for (final Map.Entry<String, LockInfo> entry : targetCodePool.entrySet()) {
                attempted++;

                try {
                    unlockStatement.execute(entry.getKey(), entry.getValue().code());
                    logger.debug("Released DB lock(target={}) during close", entry.getKey());
                } catch (final Exception e) {
                    if (logger.isWarnEnabled()) {
                        logger.warn(e, "Failed to release DB lock(target={}) during close", entry.getKey());
                    }

                    // As in refreshLocks(): an unavailable pool must cost at most one acquisition timeout, rather than
                    // one per held lock while this synchronized method blocks.
                    if (unlockStatement.connectionAcquisitionFailed) {
                        if (attempted < heldLocks && logger.isWarnEnabled()) {
                            logger.warn(
                                    "Stopped releasing DB locks during close: no connection could be obtained(skipped={}); they stay held until their leases expire",
                                    heldLocks - attempted);
                        }

                        break;
                    }
                }
            }
        }

        targetCodePool.clear();

        logger.info("Closed DBLock");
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
        } catch (final SQLException | RuntimeException | Error e) {
            try {
                conn.close();
            } catch (final SQLException | RuntimeException | Error closeFailure) {
                if (closeFailure != e) {
                    e.addSuppressed(closeFailure);
                }
            }

            throw e;
        }
    }

    /**
     * Executes a lock-table change without enlisting in an ambient transaction.
     *
     * @param sql the lock-table statement
     * @param parameters the positional parameter values
     * @return the affected row count
     * @throws SQLException if opening the connection or executing the statement fails
     */
    @SuppressWarnings("deprecation")
    private int executeLockUpdate(final String sql, final Object... parameters) throws SQLException {
        final Connection conn = openLockConnection();

        try {
            return JdbcUtil.executeUpdate(conn, sql, parameters);
        } finally {
            // The update is already committed. A close failure must not turn successful
            // acquisition into a retry and leave a lock that was never registered locally.
            JdbcUtil.closeQuietly(conn);
        }
    }

    /** Reuses an owned auto-commit connection and statement within one maintenance cycle. */
    private final class LockStatement implements AutoCloseable {
        private final ParsedSql parsedSql;
        private Connection connection;
        private PreparedStatement statement;
        private boolean connectionAcquisitionFailed;

        private LockStatement(final String sql) {
            parsedSql = ParsedSql.parse(sql);
        }

        /**
         * Executes the statement with {@code parameters}, opening the connection and preparing the statement on
         * first use. On any failure both are closed, so the next call starts with fresh resources; whether the
         * failure was the connection acquisition itself is recorded in {@code connectionAcquisitionFailed}.
         *
         * @param parameters the positional parameter values
         * @return the affected row count
         * @throws SQLException if obtaining the connection, or preparing, binding or executing the statement, fails
         */
        private int execute(final Object... parameters) throws SQLException {
            connectionAcquisitionFailed = false;

            try {
                if (statement == null) {
                    try {
                        connection = openLockConnection();
                    } catch (final SQLException | RuntimeException | Error e) {
                        // An Error from the DataSource (e.g. a missing driver class) is as unlikely to
                        // clear up for the next lock of the same cycle as an unavailable pool.
                        connectionAcquisitionFailed = true;
                        throw e;
                    }
                    statement = JdbcUtil.prepareStatement(connection, parsedSql);
                }

                JdbcUtil.setParameters(parsedSql, statement, parameters);
                return JdbcUtil.executeUpdate(statement);
            } catch (final SQLException | RuntimeException | Error e) {
                // A failed driver statement/connection may be unusable. A later lock can make
                // an independent attempt with fresh resources.
                try {
                    close();
                } catch (final Error closeFailure) {
                    if (closeFailure != e) {
                        e.addSuppressed(closeFailure);
                    }
                }
                throw e;
            }
        }

        /**
         * Closes the statement and connection opened by {@link #execute(Object...)}, if any. Close failures other than
         * an {@link Error} are ignored, because every executed update has already been committed. Idempotent.
         */
        @SuppressWarnings("deprecation")
        @Override
        public void close() {
            final PreparedStatement statementToClose = statement;
            final Connection connectionToClose = connection;
            statement = null;
            connection = null;
            Error failure = null;

            try {
                JdbcUtil.closeQuietly(statementToClose);
            } catch (final Error e) {
                failure = e;
            }

            try {
                JdbcUtil.closeQuietly(connectionToClose);
            } catch (final Error e) {
                if (failure == null) {
                    failure = e;
                } else if (failure != e) {
                    failure.addSuppressed(e);
                }
            }

            if (failure != null) {
                throw failure;
            }
        }
    }

    /**
     * Holds the state of a lock acquired by this instance: the unique {@code code} identifying
     * the lock and its {@code liveTime} (lease-expiry window in milliseconds) used by the
     * background refresh task.
     */
    private record LockInfo(String code, long liveTime) {

    }
}
