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
 * Toggles whether SQL statements are logged for a DAO method (or all matching methods on a DAO
 * type). When enabled, SQL text is logged at DEBUG level for statements prepared via {@link JdbcUtil}
 * (including through the DAO proxy, direct {@link JdbcUtil} calls in {@code default} methods, and nested
 * DAO calls without their own {@code @SqlLogEnabled}) on the current thread during the invocation,
 * truncated to {@link #maxSqlLogLength()} characters, provided the global SQL-logging switch
 * (on unless {@link JdbcUtil#disableSqlLogGlobally()} was called) and the logger's DEBUG level are enabled.
 * Statements executed on other threads (for example, via an {@link java.util.concurrent.Executor}) do not
 * inherit the thread-local setting.
 *
 * <p>The DAO proxy reads this annotation at proxy-build time ({@code DaoImpl}). A method-level
 * {@code @SqlLogEnabled} wins over any type-level one entirely: elements it omits take their defaults,
 * not the type-level values, so a method-level {@code @SqlLogEnabled(maxSqlLogLength = 500)} also
 * enables logging under a type-level {@code @SqlLogEnabled(false)}. When no method-level annotation is
 * present, type-level {@code @SqlLogEnabled} annotations are searched starting at the DAO interface
 * itself and continuing through its super-interfaces; the first annotation whose {@link #filter()}
 * matches the method name wins (annotations on multiple interfaces are not merged). When none matches,
 * logging follows the current thread's setting configured on {@link JdbcUtil}. The proxy restores that
 * setting on exit. An exception while logging the temporary setting change does not interrupt
 * the DAO operation or affect the outcome of a completed transaction.</p>
 *
 * <p>This annotation controls statement-preparation logging only. SQL performance logs and a
 * custom {@link JdbcUtil#setSqlLogHandler SQL log handler} are configured separately, so
 * {@code @SqlLogEnabled(false)} alone does not suppress those outputs.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Disable standard SQL logging for the lookup only.
 * public interface PaymentDao extends CrudDao<Payment, Long, PaymentDao> {
 *     @SqlLogEnabled(false)
 *     @Query("SELECT * FROM payment_card WHERE id = :id")
 *     Payment findById(@Bind("id") Long id) throws SQLException;
 *
 *     @Query("UPDATE payment_card SET status = :status WHERE id = :id")
 *     int updateStatus(@Bind("id") Long id, @Bind("status") String status) throws SQLException;
 * }
 *
 * // Enable logging for names matching the filter and cap statement text at 2,048 characters.
 * @SqlLogEnabled(value = true, maxSqlLogLength = 2048,
 *                filter = { "insert", "update", "delete", "save", "remove" })
 * public interface UserDao extends CrudDao<User, Long, UserDao> {
 * }
 * }</pre>
 *
 * @see PerfLog
 * @see JdbcUtil
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ ElementType.METHOD, ElementType.TYPE })
public @interface SqlLogEnabled {

    /**
     * Specifies whether SQL logging is enabled or disabled.
     *
     * <p>This element defaults to {@code true}, so a bare {@code @SqlLogEnabled} turns logging on for the scope it is
     * placed on. It does <em>not</em> mean SQL statements are logged by default: without the annotation, a thread's
     * SQL logging is off until enabled with {@link JdbcUtil#enableSqlLog()}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @Query("SELECT * FROM users")
     * @SqlLogEnabled(true)  // Explicitly enable logging
     * List<User> findAll() throws SQLException;
     *
     * @Query("SELECT * FROM payment_info WHERE account_id = :accountId")
     * @SqlLogEnabled(false) // Disable logging for sensitive data
     * List<PaymentInfo> findPaymentDetails(@Bind("accountId") long accountId) throws SQLException;
     * }</pre>
     *
     * @return {@code true} to enable SQL logging, {@code false} to disable it
     */
    boolean value() default true;

    /**
     * Specifies the maximum length of SQL statements in logs.
     * SQL statements longer than this limit will be truncated to prevent excessive log sizes.
     * This setting only has an effect when SQL logging is enabled via {@link #value()}.
     * A non-positive value falls back to {@link JdbcUtil#DEFAULT_MAX_SQL_LOG_LENGTH}; values of 1-3
     * are raised to 4, the smallest length the truncation marker supports.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @Query(value = "INSERT INTO data_table (payload) VALUES (:payload)", batch = true)
     * @SqlLogEnabled(maxSqlLogLength = 500)
     * void insertBatchData(List<Data> largeDataset) throws SQLException;
     *
     * @Query("SELECT department, COUNT(*) AS total FROM reports GROUP BY department")
     * @SqlLogEnabled(maxSqlLogLength = 2048) // Allow longer logs for complex queries
     * List<ReportSummary> generateComplexReport() throws SQLException;
     * }</pre>
     *
     * @return the maximum number of characters to include from SQL statements in logs; defaults to
     *         {@link JdbcUtil#DEFAULT_MAX_SQL_LOG_LENGTH} (1024)
     */
    int maxSqlLogLength() default JdbcUtil.DEFAULT_MAX_SQL_LOG_LENGTH; // 1024

    /**
     * Specifies the type-level method-name filter.
     *
     * <p>Each entry matches when the method name starts with it (ignoring case), or when
     * it matches the full method name as a (case-sensitive) regular expression. For example, {@code "update"} also
     * matches a read named {@code updateCount}. This filter is ignored for method-level usage. Entry order, empty
     * entries and entries that are not valid regular expressions are handled as described by
     * {@link Handler#filter()}.</p>
     *
     * @return array of filter patterns (default matches all methods)
     */
    String[] filter() default { ".*" };
}
