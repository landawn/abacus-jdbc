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

import java.sql.Connection;

/**
 * JDBC transaction isolation levels and the library's {@link #DEFAULT} setting.
 * The database determines which levels it supports and may provide stronger guarantees than requested.
 * Set isolation on the outermost {@link SqlTransaction}. Changing it inside a nested scope can fail
 * or implicitly commit work on some databases.
 *
 * <p>Use {@code DEFAULT} to preserve the current connection setting. To select a level explicitly,
 * pass it when beginning a transaction.</p>
 * <pre>{@code
 * try (SqlTransaction transaction = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED)) {
 *     dao.update(order);
 *     transaction.commit();
 * }
 * }</pre>
 *
 * @see Connection#setTransactionIsolation(int)
 * @see Connection#getTransactionIsolation()
 * @see <a href="https://docs.oracle.com/javase/tutorial/jdbc/basics/transactions.html">JDBC Transactions Tutorial</a>
 * @see java.sql.DatabaseMetaData#supportsTransactionIsolationLevel(int)
 */
public enum IsolationLevel {
    /**
     * Preserves the isolation level currently configured on the connection.
     * When this level is specified, no {@code Connection.setTransactionIsolation(...)} call is made
     * to apply a level when the transaction begins (completion still restores the connection's original
     * level). For a nested transaction scope, this inherits the enclosing scope's effective
     * isolation level rather than resetting it to the database default.
     *
     * <p>This is often the most practical choice when the application relies on the
     * database administrator to configure the appropriate default isolation for the system,
     * or when a specific isolation level is not strictly required.</p>
     */
    DEFAULT(-1),

    /**
     * Indicates that transactions are not supported by the underlying database or driver.
     * Corresponds to {@link Connection#TRANSACTION_NONE}.
     *
     * <p>This is a descriptive value returned by JDBC for a connection that does not support
     * transactions. It is not a usable isolation level for beginning a transaction: passing it to
     * {@code JdbcUtil.beginTransaction(...)} throws {@link IllegalArgumentException}. When a connection reports it as its
     * original level, completing a transaction (or a nested scope) sets the connection back to it only if the connection
     * no longer reports it, as JDBC does not accept it as an argument of {@code setTransactionIsolation}.</p>
     *
     * @deprecated This isolation level is rarely encountered in modern relational databases and
     *             cannot be used to begin a transaction.
     */
    @Deprecated
    NONE(Connection.TRANSACTION_NONE),

    /**
     * Permits dirty reads of another transaction's uncommitted changes. Non-repeatable
     * reads and phantom rows are also possible.
     *
     * <p>Corresponds to {@link Connection#TRANSACTION_READ_UNCOMMITTED}.</p>
     */
    READ_UNCOMMITTED(Connection.TRANSACTION_READ_UNCOMMITTED),

    /**
     * Prevents dirty reads. Other transactions' committed changes can affect subsequent reads
     * of a row (a non-repeatable read) or the set of rows matching a predicate (a phantom read).
     * The transaction still sees its own changes.
     *
     * <p>Corresponds to {@link Connection#TRANSACTION_READ_COMMITTED}.</p>
     */
    READ_COMMITTED(Connection.TRANSACTION_READ_COMMITTED),

    /**
     * Prevents dirty and non-repeatable reads. A database may use locks or multiple versions
     * of a row to achieve this. The JDBC level still permits phantom rows, such as a new row
     * matching a predicate that the transaction previously queried.
     *
     * <p>Corresponds to {@link Connection#TRANSACTION_REPEATABLE_READ}.</p>
     */
    REPEATABLE_READ(Connection.TRANSACTION_REPEATABLE_READ),

    /**
     * The strongest JDBC isolation level. It prevents dirty reads, non-repeatable reads and
     * phantom reads. Conflicting transactions may block or fail with a serialization error.
     *
     * <p>Corresponds to {@link Connection#TRANSACTION_SERIALIZABLE}.</p>
     */
    SERIALIZABLE(Connection.TRANSACTION_SERIALIZABLE);

    /**
     * The integer value representing this isolation level. For all levels except {@link #DEFAULT},
     * this is the corresponding {@link Connection} {@code TRANSACTION_*} constant; for {@link #DEFAULT}
     * it is {@code -1}. {@link #NONE} is descriptive rather than a usable isolation setting.
     */
    private final int intValue;

    /**
     * Constructs an {@code IsolationLevel} with the specified integer value.
     *
     * @param intValue the JDBC {@code TRANSACTION_*} constant value for this isolation level,
     *        or {@code -1} for {@link #DEFAULT}
     */
    IsolationLevel(final int intValue) {
        this.intValue = intValue;
    }

    /**
     * Returns the raw JDBC integer constant value associated with this {@code IsolationLevel}.
     * For the four transactional levels, this value can be directly used with
     * {@link Connection#setTransactionIsolation(int)}. {@code DEFAULT} returns {@code -1}
     * and is a framework sentinel meaning "leave the connection's current/default isolation unchanged";
     * {@link #NONE} describes a connection that does not support transactions and must not be passed
     * to that setter.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection conn = dataSource.getConnection()) {
     *     // Set the transaction isolation level to READ_COMMITTED
     *     conn.setTransactionIsolation(IsolationLevel.READ_COMMITTED.intValue());
     *     // ... perform database operations ...
     * } catch (SQLException e) {
     *     System.err.println("Database error: " + e.getMessage());
     * }
     * }</pre>
     *
     * @return the JDBC integer constant value, or {@code -1} for {@link #DEFAULT}.
     */
    public int intValue() {
        return intValue;
    }

    /**
     * Returns the {@code IsolationLevel} enum constant that corresponds to the given
     * JDBC integer constant value.
     *
     * <p>This static factory method provides a convenient way to convert a raw JDBC
     * transaction isolation level integer (obtained, for example, from {@link Connection#getTransactionIsolation()})
     * into its type-safe {@code IsolationLevel} enum representation.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection conn = dataSource.getConnection()) {
     *     int jdbcIsolationLevel = conn.getTransactionIsolation();
     *     IsolationLevel enumIsolationLevel = IsolationLevel.valueOf(jdbcIsolationLevel);
     *     System.out.println("Detected isolation level: " + enumIsolationLevel);
     * } catch (SQLException e) {
     *     System.err.println("Database error: " + e.getMessage());
     * }
     * }</pre>
     *
     * @param intValue the JDBC integer constant representing a transaction isolation level
     *        (e.g., {@link Connection#TRANSACTION_READ_COMMITTED}), or {@code -1} for {@link #DEFAULT}.
     * @return the corresponding {@code IsolationLevel} enum constant.
     * @throws IllegalArgumentException if {@code intValue} is not {@code -1} and does not match
     *         any of the standard JDBC isolation level constants
     *         ({@link Connection#TRANSACTION_NONE}, {@link Connection#TRANSACTION_READ_UNCOMMITTED},
     *         {@link Connection#TRANSACTION_READ_COMMITTED}, {@link Connection#TRANSACTION_REPEATABLE_READ},
     *         {@link Connection#TRANSACTION_SERIALIZABLE}).
     */
    public static IsolationLevel valueOf(final int intValue) throws IllegalArgumentException {
        return switch (intValue) {
            case -1 -> DEFAULT;
            case Connection.TRANSACTION_NONE -> NONE;
            case Connection.TRANSACTION_READ_UNCOMMITTED -> READ_UNCOMMITTED;
            case Connection.TRANSACTION_READ_COMMITTED -> READ_COMMITTED;
            case Connection.TRANSACTION_REPEATABLE_READ -> REPEATABLE_READ;
            case Connection.TRANSACTION_SERIALIZABLE -> SERIALIZABLE;
            default -> throw new IllegalArgumentException("Invalid isolation level value: " + intValue);
        };
    }
}
