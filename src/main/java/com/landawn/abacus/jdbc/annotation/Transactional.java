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

import com.landawn.abacus.jdbc.IsolationLevel;
import com.landawn.abacus.jdbc.Propagation;

/**
 * Declares transaction settings for a DAO method managed by the Abacus JDBC proxy.
 *
 * <p>The annotation selects a {@link Propagation propagation policy} and an
 * {@link IsolationLevel isolation level} for the method invocation. It is intended for DAO
 * methods; for service-layer transaction orchestration, prefer the transaction mechanism of
 * the surrounding framework (e.g., Spring's {@code @Transactional}).</p>
 *
 * <p>The DAO proxy ({@code DaoImpl}) inspects {@code @Transactional} when building the method
 * invocation chain. At invocation time the proxy:</p>
 * <ol>
 *   <li>Selects, joins, starts, suspends, or rejects a transaction context on the DAO's
 *       {@code DataSource}, as required by {@link #propagation()} and {@link #isolationLevel()}.</li>
 *   <li>Runs the method body.</li>
 *   <li>Commits a transaction it started on normal return, or attempts rollback if the method
 *       throws an exception or error. With {@code REQUIRED} or {@code MANDATORY}, a failure that
 *       escapes a joined scope marks the enclosing transaction rollback-only. An outermost
 *       {@code JdbcUtil} commit then rolls back and throws
 *       {@link com.landawn.abacus.jdbc.RollbackOnlyException}. Spring decides the outcome of a
 *       Spring-managed transaction and can report {@code UnexpectedRollbackException} on commit.</li>
 * </ol>
 * <p>{@code SUPPORTS} uses any current transaction without opening a scope. A failure escaping
 * that method does not by itself mark the transaction rollback-only. A nested operation can still
 * mark it, and the caller decides how to handle a failure.</p>
 * <p>An existing transaction is one started through {@code JdbcUtil} (for example
 * {@code JdbcUtil.beginTransaction}) on the current thread for the DAO's {@code DataSource} or,
 * when there is none and Spring transaction participation is enabled (Spring on the classpath and
 * not disabled on the thread, e.g. by {@code JdbcUtil.runIgnoringSpringTransaction}), an active Spring-managed
 * transaction on that {@code DataSource}. A {@code REQUIRED}/{@code MANDATORY} method that joins
 * a Spring-managed transaction runs in a transaction scope that participates in it (see
 * {@code JdbcUtil.beginTransaction}): Spring commits or rolls it back, a failure marks it
 * rollback-only, and {@link #isolationLevel()} is not applied. It joins only a
 * transaction that owns the {@code DataSource}'s connection: one begun by
 * {@code DataSourceTransactionManager} or {@code JdbcTransactionManager} for that {@code DataSource},
 * or by a JPA or Hibernate transaction manager that exposes its JDBC connection. A connection Spring
 * has bound only for synchronization (in a non-transactional scope such as {@code SUPPORTS}, or while
 * a transaction runs on another {@code DataSource}) does not establish ownership. In this case
 * {@code REQUIRED} opens its own transaction, {@code MANDATORY} rejects the call, and {@code NEVER}
 * accepts it. JTA transactions are not detected, so they are neither joined nor reported as existing
 * transactions.</p>
 * <p>Transaction handling surrounds method execution inside the cache interceptor. A result served
 * from a DAO or thread-local cache bypasses execution and therefore does not start, suspend, or
 * validate a transaction context (the caches are not read inside a transaction on the DAO's data source, so this
 * concerns calls outside one). In particular, on calls outside a transaction, cache hits bypass
 * {@code MANDATORY}'s active-transaction check (and the non-null {@code dataSource()} check for propagations
 * other than {@code SUPPORTS}); avoid result caching when those checks must apply to every call. By contrast,
 * {@code NEVER} still rejects calls inside an active transaction on the DAO's data source because caches are
 * bypassed inside transactions.</p>
 *
 * <p>This annotation may only be placed on methods (not on the DAO type). To make every method
 * transactional, mix in a base interface or apply {@code @Transactional} to each method
 * explicitly. A method without the annotation (a {@code default} method, or an abstract re-declaration) that overrides an
 * annotated method of a super-interface (also a generic one, such as {@code save(T)} of {@code Base<T>}) inherits the
 * annotation of the nearest overridden method that declares one, as in Spring: an override in between that declares none
 * does not stop the search. Declare {@code @Transactional(propagation = Propagation.SUPPORTS)}
 * on an override to avoid starting a transaction while still participating in a caller's transaction.
 * A {@link NonDBOperation} method ignores inherited transaction annotations. Declaring both annotations
 * on the same method fails DAO creation.</p>
 *
 * <p>{@link Propagation#REQUIRED},
 * {@link Propagation#REQUIRES_NEW}, {@link Propagation#NOT_SUPPORTED}, and
 * {@link Propagation#NEVER} cannot be used on a method returning an
 * Abacus {@link com.landawn.abacus.util.stream.BaseStream} (including
 * {@link com.landawn.abacus.util.stream.Stream}), a {@link java.util.stream.BaseStream}, a
 * {@link com.landawn.abacus.util.Seq}, an {@link java.util.Iterator} or an
 * {@link com.landawn.abacus.jdbc.AbstractQuery}. Such a live result
 * performs work after the method returns, when an invocation-owned transaction may already have
 * completed, while a temporarily suspended or prohibited transaction context may have changed.
 * The DAO rejects those combinations at initialization with {@code UnsupportedOperationException}.
 * If a broad declaration such as {@code Object} or an {@code Optional} or {@code Nullable} wrapper
 * hides a live result, the proxy rejects it with the same exception after the method body returns,
 * before committing an invocation-owned transaction.
 * It closes the undelivered result under the same rules as {@link Handler#impl()}.
 * Consume the result inside a transactional {@code default} method. {@link Propagation#SUPPORTS} and
 * {@link Propagation#MANDATORY} remain valid because the proxy neither owns nor suspends their
 * context. The caller must consume the result and close any resources before changing or completing that context.
 * {@code MANDATORY} still requires a caller-owned active transaction.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * public interface OrderDao extends CrudDao<Order, Long, OrderDao> {
 *
 *     @Query(value = "INSERT INTO order_item (order_id, product_id, quantity) " +
 *                    "VALUES (:orderId, :productId, :quantity)", batch = true)
 *     void insertItems(List<OrderItem> items) throws SQLException;
 *
 *     // Default: REQUIRED + database-default isolation.
 *     @Transactional
 *     default void placeOrder(Order order, List<OrderItem> items) throws SQLException {
 *         insert(order);
 *         insertItems(items);                    // joins the same transaction
 *     }
 *
 *     // Independent audit record — survives even if the outer transaction rolls back.
 *     @Transactional(propagation = Propagation.REQUIRES_NEW)
 *     @Query("INSERT INTO audit_log (event, ts) VALUES (:event, :ts)")
 *     void logAudit(@Bind("event") String event, @Bind("ts") Instant ts) throws SQLException;
 * }
 *
 * public interface AccountDao extends CrudDao<Account, Long, AccountDao> {
 *     @Query("UPDATE account SET balance = balance - :amount WHERE id = :id")
 *     int debit(@Bind("id") long id, @Bind("amount") BigDecimal amount) throws SQLException;
 *
 *     @Query("UPDATE account SET balance = balance + :amount WHERE id = :id")
 *     int credit(@Bind("id") long id, @Bind("amount") BigDecimal amount) throws SQLException;
 *
 *     // Require both updates to succeed in the same transaction.
 *     @Transactional(propagation = Propagation.REQUIRED,
 *                    isolationLevel = IsolationLevel.SERIALIZABLE)
 *     default void transfer(long from, long to, BigDecimal amount) throws SQLException {
 *         if (debit(from, amount) != 1 || credit(to, amount) != 1) {
 *             throw new SQLException("Expected to update one account on each side");
 *         }
 *     }
 * }
 * }</pre>
 *
 * @see Propagation
 * @see IsolationLevel
 * @see com.landawn.abacus.jdbc.SqlTransaction
 * @see org.springframework.transaction.annotation.Transactional
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Transactional {

    /**
     * Specifies the transaction propagation behavior.
     * This determines how the method participates in existing transactions.
     *
     * <p>Common propagation behaviors:</p>
     * <ul>
     *   <li>{@link Propagation#REQUIRED} (default) - Join existing transaction or create new one</li>
     *   <li>{@link Propagation#REQUIRES_NEW} - Always create a new transaction</li>
     *   <li>{@link Propagation#SUPPORTS} - Use transaction if exists, otherwise non-transactional</li>
     *   <li>{@link Propagation#MANDATORY} - Must execute within existing transaction</li>
     *   <li>{@link Propagation#NOT_SUPPORTED} - Execute non-transactionally, suspend existing</li>
     *   <li>{@link Propagation#NEVER} - Execute non-transactionally, fail if transaction exists</li>
     * </ul>
     *
     * <p>The two context-demanding policies are enforced before an uncached method execution, before the method
     * body runs, and both report an {@link IllegalStateException}: {@link Propagation#MANDATORY} when the
     * calling thread has no active transaction on the DAO's {@code DataSource}, and
     * {@link Propagation#NEVER} when it does. A method declared to return a query, stream, {@code Seq} or {@code Iterator} combined
     * with a propagation other than {@link Propagation#SUPPORTS}/{@link Propagation#MANDATORY} is instead rejected at DAO
     * initialization with {@code UnsupportedOperationException} (see the type-level documentation).</p>
     *
     * <p>Every propagation other than {@link Propagation#SUPPORTS} opens, joins, checks or suspends a transaction of the
     * DAO's {@code DataSource}: if the DAO's {@code dataSource()} returns {@code null}, such a method throws
     * {@link IllegalStateException} before the method body runs.</p>
     *
     * <p>Example scenarios:</p>
     * <pre>{@code
     * // Main business operation - needs transaction
     * @Transactional(propagation = Propagation.REQUIRED)
     * @Query("UPDATE orders SET status = :status WHERE id = :id")
     * int processOrder(@Bind("id") long id, @Bind("status") String status) throws SQLException;
     *
     * // Audit logging - independent transaction
     * @Transactional(propagation = Propagation.REQUIRES_NEW)
     * @Query("INSERT INTO activity_log (activity) VALUES (:activity)")
     * void logActivity(@Bind("activity") String activity) throws SQLException;
     *
     * // Read operation - works with or without transaction
     * @Transactional(propagation = Propagation.SUPPORTS)
     * @Query("SELECT * FROM users WHERE id = :id")
     * User getUser(@Bind("id") long id) throws SQLException;
     * }</pre>
     *
     * @return the configured propagation behavior; defaults to {@link Propagation#REQUIRED}
     * @see Propagation
     */
    Propagation propagation() default Propagation.REQUIRED;

    /**
     * Specifies the transaction isolation level.
     * This controls how the transaction interacts with other concurrent transactions.
     *
     * <p>Isolation levels (from least to most restrictive). The deprecated {@link IsolationLevel#NONE} is not a usable
     * transaction isolation level: combining {@link IsolationLevel#NONE} with a propagation that opens or joins a
     * transaction scope ({@link Propagation#REQUIRED}, {@link Propagation#MANDATORY} or {@link Propagation#REQUIRES_NEW})
     * fails fast at DAO creation with {@link IllegalArgumentException}, while {@link Propagation#SUPPORTS},
     * {@link Propagation#NOT_SUPPORTED} and {@link Propagation#NEVER} ignore the isolation level.</p>
     * <ul>
     *   <li>{@link IsolationLevel#DEFAULT} - Leave the connection at its configured/default isolation</li>
     *   <li>{@link IsolationLevel#READ_UNCOMMITTED} - Allows dirty, non-repeatable, and phantom reads</li>
     *   <li>{@link IsolationLevel#READ_COMMITTED} - Prevents dirty reads</li>
     *   <li>{@link IsolationLevel#REPEATABLE_READ} - Prevents dirty and non-repeatable reads</li>
     *   <li>{@link IsolationLevel#SERIALIZABLE} - Prevents the standard dirty-read,
     *       non-repeatable-read, and phantom-read phenomena</li>
     * </ul>
     *
     * <p>Choose isolation level based on your consistency requirements:</p>
     * <pre>{@code
     * // Financial transactions need high isolation
     * @Transactional(isolationLevel = IsolationLevel.SERIALIZABLE)
     * @Query("UPDATE account SET balance = balance + :amount WHERE id = :id")
     * int adjustBalance(@Bind("id") long id, @Bind("amount") BigDecimal amount) throws SQLException;
     *
     * // Reporting can tolerate some inconsistency
     * @Transactional(isolationLevel = IsolationLevel.READ_UNCOMMITTED)
     * @Query("SELECT * FROM report_data")
     * List<Report> generateReports() throws SQLException;
     *
     * // Most business operations use default
     * @Transactional(isolationLevel = IsolationLevel.DEFAULT)
     * @Query("UPDATE users SET display_name = :displayName WHERE id = :id")
     * int updateUserProfile(User user) throws SQLException;
     * }</pre>
     *
     * <p><strong>Note:</strong> Higher isolation levels may impact performance due to
     * increased locking. Choose the lowest level that meets your consistency requirements.</p>
     *
     * <p>The level is applied only when the invocation opens a {@code JdbcUtil} transaction scope
     * ({@link Propagation#REQUIRED}, {@link Propagation#REQUIRES_NEW} or {@link Propagation#MANDATORY}).
     * It is ignored with {@link Propagation#SUPPORTS}, {@link Propagation#NOT_SUPPORTED} and
     * {@link Propagation#NEVER}, and when the method joins a Spring-managed transaction. A
     * {@code REQUIRED}/{@code MANDATORY} invocation that joins an existing {@code JdbcUtil} transaction
     * applies a non-{@code DEFAULT} level to the shared connection for its duration and restores the
     * previous level afterwards; some databases reject changing the isolation level after the
     * transaction has started work.</p>
     *
     * @return the configured isolation level; defaults to {@link IsolationLevel#DEFAULT}
     * @see IsolationLevel
     */
    IsolationLevel isolationLevel() default IsolationLevel.DEFAULT;
}
