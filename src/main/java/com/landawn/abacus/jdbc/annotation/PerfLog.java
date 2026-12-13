/*
 * Copyright (c) 2021, Haiyang Li.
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
package com.landawn.abacus.jdbc.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import com.landawn.abacus.jdbc.JdbcUtil;

/**
 * Enables SQL and DAO-method performance logging for the annotated method (or for the DAO type,
 * with optional {@link #filter()} matching).
 *
 * <p>The DAO proxy reads this annotation at build time ({@code DaoImpl}). For each invocation,
 * elapsed time is measured with the monotonic {@code System.nanoTime()} clock and reported in
 * milliseconds. A log entry is emitted only when:</p>
 * <ul>
 *   <li>The SQL portion of the call met or exceeded {@link #sqlPerfLogThresholdMillis()} milliseconds — the
 *       statement text (capped at {@link #maxSqlLogLength()} characters) is logged at INFO level
 *       (as a {@code [SQL-PERF]} entry on the SQL logger).</li>
 *   <li>The whole DAO-method invocation met or exceeded {@link #daoMethodPerfLogThresholdMillis()} ms —
 *       the method name and total elapsed time are logged.</li>
 * </ul>
 * <p>The corresponding global performance-logging switch on {@link JdbcUtil} and the logger's
 * INFO level must also be enabled. A stream-returning method is timed only until it returns the
 * stream. Later traversal by its caller is outside that interval.</p>
 * <p>The proxy restores the caller's settings when the invocation ends. An exception from the
 * performance logger cannot turn a completed write into a failed call. If the invocation fails,
 * a failure while logging its duration is attached to the original exception as suppressed.</p>
 * <p>A result-cache hit bypasses the method execution and its performance-logging scope; no
 * whole-method timing is added for that cached return.</p>
 *
 * <p><b>Lookup precedence:</b> a method-level {@code @PerfLog} overrides any type-level one entirely:
 * elements it omits take their defaults, not the type-level values. When no method-level annotation is
 * present, type-level {@code @PerfLog} annotations are searched starting at the DAO interface itself and
 * continuing through its super-interfaces; the first annotation whose {@link #filter()} matches the
 * method name wins (annotations on multiple interfaces are not merged). When none matches, SQL
 * execution follows the current global/thread-local performance-logging settings on {@link JdbcUtil};
 * the DAO proxy does not add whole-method timing for that invocation.</p>
 *
 * <p><b>Filter semantics (type-level only):</b> each entry matches when the method name starts with
 * it (case-insensitive) or matches the full method name as a regular expression. The
 * filter is ignored entirely when the annotation is placed on a single method.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Type-level: every method in the DAO is monitored, with a relaxed 5-second budget.
 * @PerfLog(sqlPerfLogThresholdMillis = 1000,
 *          daoMethodPerfLogThresholdMillis = 5000)
 * public interface UserDao extends CrudDao<User, Long, UserDao> {
 *
 *     // Method-level override: this hot path uses a tighter threshold and shorter logs
 *     // (daoMethodPerfLogThresholdMillis reverts to its default, 3000, not the type's 5000).
 *     @PerfLog(sqlPerfLogThresholdMillis = 100,
 *              maxSqlLogLength = 200)
 *     @Query("SELECT * FROM users WHERE id = :id")
 *     User findById(@Bind("id") Long id) throws SQLException;
 *
 *     // Type-level @PerfLog also applies here, with the defaults from the type.
 *     @Query("SELECT COUNT(*) FROM users")
 *     long countAll() throws SQLException;
 * }
 *
 * // Filter only the read paths at the type level.
 * @PerfLog(filter = { "find", "get", "query", "list", "count" })
 * public interface ReportDao extends Dao<Report, ReportDao> { ... }
 * }</pre>
 *
 * @see SqlLogEnabled
 * @see JdbcUtil
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ ElementType.METHOD, ElementType.TYPE })
public @interface PerfLog {

    /**
     * Specifies the maximum length of SQL statements in performance logs.
     * SQL statements longer than this limit will be truncated to prevent excessive log sizes.
     * A non-positive value falls back to {@link JdbcUtil#DEFAULT_MAX_SQL_LOG_LENGTH}; values of 1-3
     * are raised to 4, the smallest length the truncation marker supports.
     *
     * <p>This is useful for maintaining readable logs when dealing with complex queries
     * or queries with large parameter lists.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @PerfLog(maxSqlLogLength = 500) // Truncate SQL to 500 characters
     * @Query("SELECT * FROM audit_event ORDER BY created_at")
     * List<AuditEvent> executeLargeQuery() throws SQLException;
     * }</pre>
     *
     * @return the maximum number of characters to include from SQL statements in logs; defaults to
     *         {@link JdbcUtil#DEFAULT_MAX_SQL_LOG_LENGTH} (1024 characters)
     */
    int maxSqlLogLength() default JdbcUtil.DEFAULT_MAX_SQL_LOG_LENGTH; // 1024

    /**
     * Specifies the minimum execution time threshold (in milliseconds) for logging SQL performance.
     * SQL statements that execute faster than this threshold will not be logged.
     *
     * <p>This helps filter out fast queries and focus on potentially problematic slow queries.
     * Set a lower value to capture more queries or a higher value to only log the slowest ones.
     * A negative value disables SQL performance logging for the annotated scope.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @PerfLog(sqlPerfLogThresholdMillis = 200) // Log SQLs taking 200ms or more
     * @Query("SELECT * FROM users WHERE active = TRUE")
     * List<User> findActiveUsers() throws SQLException;
     * }</pre>
     *
     * @return the minimum execution time in milliseconds for SQL logging; defaults to
     *         {@link JdbcUtil#DEFAULT_SQL_PERF_LOG_THRESHOLD_MILLIS} (1000 ms)
     */
    long sqlPerfLogThresholdMillis() default JdbcUtil.DEFAULT_SQL_PERF_LOG_THRESHOLD_MILLIS; // 1000

    /**
     * Specifies the minimum execution time threshold (in milliseconds) for logging DAO method performance.
     * DAO operations that complete faster than this threshold will not be logged.
     *
     * <p>This threshold is typically set higher than {@link #sqlPerfLogThresholdMillis()} since DAO operations
     * may include multiple SQL executions, result processing, and business logic. A negative value
     * disables DAO-method performance logging for the annotated scope.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @PerfLog(daoMethodPerfLogThresholdMillis = 5000) // Log operations taking 5 seconds or more
     * @Query(value = "UPDATE orders SET status = :status WHERE id = :id", batch = true)
     * int processLargeBatchUpdate(List<Order> orders) throws SQLException;
     * }</pre>
     *
     * @return the minimum execution time in milliseconds for DAO operation logging; defaults to
     *         {@link JdbcUtil#DEFAULT_DAO_METHOD_PERF_LOG_THRESHOLD_MILLIS} (3000 ms)
     */
    long daoMethodPerfLogThresholdMillis() default JdbcUtil.DEFAULT_DAO_METHOD_PERF_LOG_THRESHOLD_MILLIS; // 3000

    /**
     * Specifies the type-level method-name filter.
     *
     * <p>Each entry matches when the method name starts with it (ignoring case), or when
     * it matches the full method name as a regular expression. This filter is ignored for
     * method-level usage.</p>
     *
     * @return array of filter patterns (default matches all methods)
     */
    String[] filter() default { ".*" };
}
