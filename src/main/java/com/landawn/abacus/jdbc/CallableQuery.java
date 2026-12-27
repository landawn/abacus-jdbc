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

import java.io.InputStream;
import java.io.Reader;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URL;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLType;
import java.sql.Statement;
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
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc.BiResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.BiRowFilter;
import com.landawn.abacus.jdbc.Jdbc.BiRowMapper;
import com.landawn.abacus.jdbc.Jdbc.ResultExtractor;
import com.landawn.abacus.jdbc.Jdbc.ResultShape;
import com.landawn.abacus.jdbc.Jdbc.RowFilter;
import com.landawn.abacus.jdbc.Jdbc.RowMapper;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Strings;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.Tuple.Tuple4;
import com.landawn.abacus.util.stream.ObjIteratorEx;

/**
 * A wrapper class for {@link CallableStatement} that provides a fluent API for executing stored procedures
 * and handling OUT parameters. This class extends {@link AbstractQuery} and provides comprehensive support
 * for calling database stored procedures with both IN and OUT parameters.
 *
 * <p>The backing {@code CallableStatement} is closed by default
 * after materializing execution methods (such as {@code query}, {@code queryForInt}, {@code queryForLong},
 * {@code findFirst}, {@code findOnlyOne}, {@code list}, {@code execute}, and similar),
 * unless the {@code closeAfterExecution} flag is set to {@code false} by calling {@link #closeAfterExecution(boolean)}.
 * Lazy streams retain the statement until the stream is closed. Executions within an asynchronous
 * action follow the same automatic closing rules. When automatic closing is enabled, the task
 * also closes a still-open query when it finishes.</p>
 *
 * <p>In general, do not cache or reuse the instance of this class,
 * unless the {@code closeAfterExecution} flag is set to {@code false} by calling {@link #closeAfterExecution(boolean)}.
 *
 * <p>Result sets consumed by materializing query methods are always closed after extraction, even if
 * the {@code closeAfterExecution} flag is set to {@code false}. All descriptions of suppressed cleanup
 * failures follow the rule in {@link AbstractQuery}. The first {@link VirtualMachineError} takes
 * precedence, with any earlier read or cleanup failure suppressed on it.</p>
 *
 * <p>Methods returning OUT parameters hand over the JDBC handles in their results: free them, and close any returned
 * {@link ResultSet}, after use. If reading or closing fails before delivery, the query releases these handles instead, each
 * once even if a result row and an OUT value share it. This applies to:</p>
 * <ul>
 *   <li>{@link java.sql.Array} and {@link java.sql.SQLXML} handles in OUT values (including cursor outputs), in datasets read
 *       by default or class-based extractors, and in scalar, array, list and map rows read by class-based list extractors or by
 *       the built-in {@code BiRowMapper}s ({@code TO_ARRAY}, {@code TO_LIST}, {@code TO_MAP}, {@code TO_LINKED_HASH_MAP},
 *       {@code to(Class)} and its overloads, also through a builder with default getters, and {@code toMap(Function)});</li>
 *   <li>the values, including {@code Blob} and {@code Clob} handles, read by the {@code RowMapper}s
 *       {@link Jdbc.Columns.ColumnOne#GET_OBJECT}, {@link Jdbc.Columns.ColumnOne#GET_BLOB} and
 *       {@link Jdbc.Columns.ColumnOne#GET_CLOB}, and by class-based {@link Jdbc.Columns.ColumnOne#get(Class)} readers.</li>
 * </ul>
 * <p>Explicit {@link Jdbc.Columns.ColumnOne#get(Type)} handlers, custom extractors and user-written or
 * composed mappers manage their own resources. The query cannot identify handles retained inside
 * arbitrary custom results. In particular, if a driver returns the same array or SQLXML handle for a
 * custom result and a SQL {@code NULL} output, output cleanup can free it. Materialize the value
 * inside the custom reader if it must survive that cleanup. Getter-based array, collection and map readers and
 * {@code BiRowMapper.toMap(Function, IntFunction)} release undelivered handles during extraction of
 * their own result set. Pre-populated containers remain the supplier's responsibility.</p>
 *
 * <p>The single-result methods inherited from {@link AbstractQuery} ({@code list}, {@code query}, {@code queryForXxx},
 * {@code findFirst}, {@code exists}, {@code forEach}, {@code count}, {@code stream}, ...) read the first result set of the
 * call. For a reusable query ({@code closeAfterExecution(false)}), closing that result set (when the method returns, or its
 * stream is closed) also reads and discards the remaining results of the call, so that the statement can be executed again,
 * and throws a failure met while reading them, such as an error the procedure raises after its first result (SQL Server's
 * {@code RAISERROR}). With MySQL Connector/J streaming, the unread rows and the remaining results are read to their end when
 * the first result set closes, whether or not the query is reusable (the driver accepts no other statement on the connection
 * before that), and an error met while reading them is thrown the same way.</p>
 *
 * <p>H2 serves a registered OUT parameter from the first row of the result set of the call (the function value for
 * {@code {? = call ABS(?)}}) instead of from a parameter of its own. Read such a value with
 * {@link #executeAndGetOutParameters()}; the methods that return both a result set and the OUT parameters cannot serve it.</p>
 *
 * <p>Single-result and multi-result reads request forward fetching unless a direction was set on this query.
 * When the driver reports a result set but returns {@code null} from {@code getResultSet()}, these queries
 * advance to the next result so that subsequent rows remain available.</p>
 *
 * <p>Remember: when using positional methods inherited from {@link AbstractQuery}, parameter/column
 * indexes in {@link CallableStatement}/{@link ResultSet} start from 1, not 0.
 *
 * <p><b>Note on named parameters:</b> unlike {@link NamedQuery} (which resolves parameter names against the
 * SQL it parses and reports an unknown name with an {@link IllegalArgumentException}), the name-based
 * {@code setXxx(String parameterName, ...)} and {@code registerOutParameter(String parameterName, ...)}
 * methods of this class rely on the JDBC driver to recognize a name. OUT-parameter registration and
 * {@link #setParameters(Map)} reject a {@code null} or blank name with {@link IllegalArgumentException}.
 * Individual named value setters (such as {@link #setString(String, String)}) pass every name to the
 * driver as supplied, including a {@code null} or empty one.</p>
 *
 * <p>OUT registration with a {@link SQLType} resolves its vendor number before calling the driver.
 * If this lookup throws or returns {@code null}, the query closes before the failure is reported.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Example retrieving only OUT parameters
 * try (CallableQuery query = JdbcUtil.prepareCallableQuery(connection, "{call get_employee_info(?, ?, ?)}")) {
 *     query.setInt(1, 1001)                         // IN parameter: employee ID
 *          .registerOutParameter(2, Types.VARCHAR)  // OUT parameter: employee name
 *          .registerOutParameter(3, Types.DECIMAL); // OUT parameter: salary
 *
 *     Jdbc.OutParamResult outParams = query.executeAndGetOutParameters();
 *     String name = outParams.getOutParamValue(2);
 *     BigDecimal salary = outParams.getOutParamValue(3);
 * }
 *
 * // Example with result set and OUT parameters
 * try (CallableQuery query = JdbcUtil.prepareCallableQuery(connection, "{call get_department_stats(?, ?, ?)}")) {
 *     query.setString("departmentName", "Sales")
 *          .registerOutParameter("totalEmployees", Types.INTEGER)
 *          .registerOutParameter("avgSalary", Types.DECIMAL);
 *
 *     Tuple2<List<Employee>, Jdbc.OutParamResult> result =
 *         query.listAndGetOutParameters(Employee.class);
 *
 *     List<Employee> employees = result._1;
 *     int totalEmployees = result._2.getOutParamValue("totalEmployees");
 *     BigDecimal avgSalary = result._2.getOutParamValue("avgSalary");
 * }
 * }</pre>
 *
 * @see CallableStatement
 * @see AbstractQuery
 * @see PreparedStatement
 * @see ResultSet
 * @see Jdbc.OutParam
 * @see Jdbc.OutParamResult
 * @see JdbcUtil#prepareCallableQuery(java.sql.Connection, String)
 * @see com.landawn.abacus.annotation.Column
 * @see <a href="https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/Connection.html">Connection</a>
 * @see <a href="https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/Statement.html">Statement</a>
 * @see <a href="https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/PreparedStatement.html">PreparedStatement</a>
 * @see <a href="https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/ResultSet.html">ResultSet</a>
 */
@SuppressWarnings({ "java:S1192", "resource" })
public final class CallableQuery extends AbstractQuery<CallableStatement, CallableQuery> {

    /**
     * The OUT parameters registered through the {@code registerOutParameter} methods, in registration order.
     * Lazily created; remains {@code null} until the first OUT parameter is registered.
     */
    List<Jdbc.OutParam> outParams;

    /**
     * Whether the driver serves OUT parameters from the current result set of the call (H2), see
     * {@link #readsOutParametersFromCurrentResult()}. {@code null} until {@link #executeAndGetOutParameters()} first needs it.
     */
    private Boolean outParamsServedFromResult;

    /**
     * Creates a callable query that owns the supplied statement.
     *
     * @param stmt the callable statement to wrap; must not be {@code null}
     * @throws IllegalArgumentException if {@code stmt} is {@code null}
     */
    CallableQuery(final CallableStatement stmt) throws IllegalArgumentException {
        super(stmt);
    }

    /**
     * Sets the specified named parameter to SQL {@code NULL}.
     *
     * <p><b>Note:</b> You must specify the SQL type of the parameter being set to {@code null}.
     * This method is used for stored procedures that accept named parameters.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Set a VARCHAR named parameter to NULL
     * query.setNull("employeeName", java.sql.Types.VARCHAR);
     *
     * // Set an INTEGER named parameter to NULL
     * query.setNull("managerId", java.sql.Types.INTEGER);
     * }</pre>
     *
     * @param parameterName the name of the parameter to set to {@code NULL}
     * @param sqlType the SQL type code defined in {@link java.sql.Types}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure)
     *         or {@code sqlType}, the statement is closed, or the driver fails to bind the value
     * @see java.sql.Types
     */
    public CallableQuery setNull(final String parameterName, final int sqlType) throws SQLException {
        stmt.setNull(parameterName, sqlType);

        return this;
    }

    /**
     * Sets the specified named parameter to SQL {@code NULL}. This version is used for user-defined types (UDTs)
     * or {@code REF} types, where the type name is required by the database.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Setting a user-defined STRUCT type to NULL by name
     * query.setNull("addressParam", java.sql.Types.STRUCT, "MY_ADDRESS_TYPE");
     *
     * // Setting a REF type to NULL by name
     * query.setNull("refParam", java.sql.Types.REF, "MY_REF_TYPE");
     * }</pre>
     *
     * @param parameterName the name of the parameter to set to {@code NULL}
     * @param sqlType the SQL type code from {@link java.sql.Types} (e.g., {@code STRUCT}, {@code REF})
     * @param typeName the fully-qualified name of the SQL user-defined type; the driver ignores it if the parameter is not a
     *        user-defined or {@code REF} type
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure)
     *         or {@code sqlType}, the statement is closed, or the driver fails to bind the value
     * @see java.sql.Types
     */
    public CallableQuery setNull(final String parameterName, final int sqlType, final String typeName) throws SQLException {
        stmt.setNull(parameterName, sqlType, typeName);

        return this;
    }

    /**
     * Sets the specified named parameter to a boolean value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setBoolean("isActive", true);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the boolean value to set
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setBoolean(final String parameterName, final boolean value) throws SQLException {
        stmt.setBoolean(parameterName, value);

        return this;
    }

    /**
     * Sets the specified named parameter to a Boolean value.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Boolean isManager = getManagerStatus();   // might return null
     * query.setBoolean("isManager", isManager);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the Boolean value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setBoolean(final String parameterName, final Boolean value) throws SQLException {
        if (value == null) {
            stmt.setNull(parameterName, java.sql.Types.BOOLEAN);
        } else {
            stmt.setBoolean(parameterName, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a byte value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setByte("statusCode", (byte) 1);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the byte value to set
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setByte(final String parameterName, final byte value) throws SQLException {
        stmt.setByte(parameterName, value);

        return this;
    }

    /**
     * Sets the specified named parameter to a Byte value.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Byte level = getUserLevel();   // might return null
     * query.setByte("userLevel", level);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the Byte value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setByte(final String parameterName, final Byte value) throws SQLException {
        if (value == null) {
            stmt.setNull(parameterName, java.sql.Types.TINYINT);
        } else {
            stmt.setByte(parameterName, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a short value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setShort("departmentId", (short) 100);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the short value to set
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setShort(final String parameterName, final short value) throws SQLException {
        stmt.setShort(parameterName, value);

        return this;
    }

    /**
     * Sets the specified named parameter to a Short value.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Short quantity = getOrderQuantity();   // might return null
     * query.setShort("quantity", quantity);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the Short value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setShort(final String parameterName, final Short value) throws SQLException {
        if (value == null) {
            stmt.setNull(parameterName, java.sql.Types.SMALLINT);
        } else {
            stmt.setShort(parameterName, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to an int value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setInt("employeeId", 1001);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the int value to set
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setInt(final String parameterName, final int value) throws SQLException {
        stmt.setInt(parameterName, value);

        return this;
    }

    /**
     * Sets the specified named parameter to an Integer value.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Integer managerId = getManagerId();   // might return null for CEO
     * query.setInt("managerId", managerId);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the Integer value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setInt(final String parameterName, final Integer value) throws SQLException {
        if (value == null) {
            stmt.setNull(parameterName, java.sql.Types.INTEGER);
        } else {
            stmt.setInt(parameterName, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a long value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setLong("accountNumber", 1234567890L);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the long value to set
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setLong(final String parameterName, final long value) throws SQLException {
        stmt.setLong(parameterName, value);

        return this;
    }

    /**
     * Sets the specified named parameter to a Long value.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Long transactionId = getTransactionId();   // might return null
     * query.setLong("transactionId", transactionId);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the Long value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setLong(final String parameterName, final Long value) throws SQLException {
        if (value == null) {
            stmt.setNull(parameterName, java.sql.Types.BIGINT);
        } else {
            stmt.setLong(parameterName, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a long value derived from a {@link BigInteger}.
     * The {@code BigInteger} is converted to a {@code long} via {@link BigInteger#longValueExact()},
     * which throws {@link ArithmeticException} if the value does not fit in a {@code long}.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL} (BIGINT).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * BigInteger bigId = new BigInteger("9876543210");
     * query.setLong("bigId", bigId);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the BigInteger value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws ArithmeticException if {@code value} is outside the range of a {@code long}; this query is closed before the
     *         exception is rethrown
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setLong(final String parameterName, final BigInteger value) throws ArithmeticException, SQLException {
        if (value == null) {
            stmt.setNull(parameterName, Types.BIGINT);
        } else {
            stmt.setLong(parameterName, checkedLong(value));
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a float value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setFloat("discountRate", 0.15f);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the float value to set
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setFloat(final String parameterName, final float value) throws SQLException {
        stmt.setFloat(parameterName, value);

        return this;
    }

    /**
     * Sets the specified named parameter to a Float value.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Float temperature = getTemperature();   // might return null
     * query.setFloat("temperature", temperature);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the Float value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setFloat(final String parameterName, final Float value) throws SQLException {
        if (value == null) {
            // Java float maps to SQL REAL; Types.FLOAT and Types.DOUBLE are distinct JDBC type codes.
            // Match the typed-null mapping used by AbstractQuery.setFloat(int, Float).
            stmt.setNull(parameterName, java.sql.Types.REAL);
        } else {
            stmt.setFloat(parameterName, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a double value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setDouble("salary", 75000.50);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the double value to set
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setDouble(final String parameterName, final double value) throws SQLException {
        stmt.setDouble(parameterName, value);

        return this;
    }

    /**
     * Sets the specified named parameter to a Double value.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Double price = getProductPrice();   // might return null
     * query.setDouble("price", price);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the Double value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setDouble(final String parameterName, final Double value) throws SQLException {
        if (value == null) {
            stmt.setNull(parameterName, java.sql.Types.DOUBLE);
        } else {
            stmt.setDouble(parameterName, value);
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a BigDecimal value.
     * This method is typically used for precise decimal values like currency amounts.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * BigDecimal amount = new BigDecimal("123.45");
     * query.setBigDecimal("totalAmount", amount);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the BigDecimal value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setBigDecimal(final String parameterName, final BigDecimal value) throws SQLException {
        stmt.setBigDecimal(parameterName, value);

        return this;
    }

    /**
     * Sets a BigInteger value as a BigDecimal for the specified parameter.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * BigInteger bigValue = new BigInteger("12345678901234567890");
     * query.setBigDecimal("bigValue", bigValue);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the BigInteger value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setBigDecimal(final String parameterName, final BigInteger value) throws SQLException {
        if (value == null) {
            stmt.setNull(parameterName, Types.DECIMAL);
        } else {
            stmt.setBigDecimal(parameterName, new BigDecimal(value));
        }

        return this;
    }

    /**
     * Convenience alias that sets the {@code BigInteger} as its decimal string representation by
     * delegating to {@link #setString(String, java.math.BigInteger)}.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * BigInteger bigNumber = new BigInteger("99999999999999999999");
     * query.setBigIntegerAsString("bigNumberStr", bigNumber);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the BigInteger value to set as string, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     * @see #setString(String, BigInteger)
     * @see #setBigDecimal(String, BigInteger)
     * @see #setLong(String, BigInteger)
     */
    @Beta
    public CallableQuery setBigIntegerAsString(final String parameterName, final BigInteger value) throws SQLException {
        return setString(parameterName, value);
    }

    /**
     * Sets the specified named parameter to a String value.
     *
     * <p><b>Null Handling:</b> If the {@code value} parameter is {@code null},
     * the database parameter will be set to SQL {@code NULL}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Setting a non-null string value
     * query.setString("firstName", "John");
     *
     * // Setting NULL when value is absent
     * String middleName = getMiddleName();   // might return null
     * query.setString("middleName", middleName);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the String value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setString(final String parameterName, final String value) throws SQLException {
        stmt.setString(parameterName, value);

        return this;
    }

    /**
     * Sets a CharSequence value as a String for the specified parameter.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * StringBuilder sb = new StringBuilder("Hello World");
     * query.setString("message", sb);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the CharSequence value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setString(final String parameterName, final CharSequence value) throws SQLException {
        return setString(parameterName, value == null ? null : value.toString());
    }

    /**
     * Sets a char value as a String for the specified parameter.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setString("grade", 'A');
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the char value to set
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setString(final String parameterName, final char value) throws SQLException {
        // N.stringOf serves the cached string of the char, as setString(int, char) does, instead of a new String per call.
        return setString(parameterName, N.stringOf(value));
    }

    /**
     * Sets a Character value as a String for the specified parameter.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Character initial = getMiddleInitial();   // might return null
     * query.setString("middleInitial", initial);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the Character value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setString(final String parameterName, final Character value) throws SQLException {
        return setString(parameterName, value == null ? null : N.stringOf(value.charValue()));
    }

    /**
     * Sets a BigInteger value as a String for the specified parameter.
     * The BigInteger is converted to its decimal string representation.
     * If the value is {@code null}, the parameter will be set to SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * BigInteger serialNumber = new BigInteger("123456789012345");
     * query.setString("serialNumber", serialNumber);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the BigInteger value to set as string, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setString(final String parameterName, final BigInteger value) throws SQLException {
        if (value == null) {
            stmt.setNull(parameterName, Types.VARCHAR);
        } else {
            stmt.setString(parameterName, value.toString(10));
        }

        return this;
    }

    /**
     * Sets the specified named parameter to a national character string value.
     * This method is used for NCHAR, NVARCHAR, and LONGNVARCHAR parameters.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setNString("unicodeName", "名前");
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the String value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setNString(final String parameterName, final String value) throws SQLException {
        stmt.setNString(parameterName, value);

        return this;
    }

    /**
     * Sets the specified named parameter to a national character string value from a {@link CharSequence}.
     * The CharSequence is converted to a String (or SQL {@code NULL} when {@code null}). Mirrors
     * {@link NamedQuery#setNString(String, CharSequence)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * StringBuilder unicodeText = new StringBuilder("Unicode text: 世界");
     * query.setNString("unicodeField", unicodeText);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the CharSequence value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setNString(final String parameterName, final CharSequence value) throws SQLException {
        return setNString(parameterName, value == null ? null : value.toString());
    }

    /**
     * Sets the specified named parameter to a java.sql.Date value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.sql.Date birthDate = java.sql.Date.valueOf("1990-01-15");
     * query.setDate("birthDate", birthDate);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the java.sql.Date value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setDate(final String parameterName, final java.sql.Date value) throws SQLException {
        stmt.setDate(parameterName, value);

        return this;
    }

    /**
     * Sets the specified named parameter to a {@link java.sql.Date} value using the given {@link Calendar}
     * for timezone conversion.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
     * query.setDate("birthDate", java.sql.Date.valueOf("1990-01-15"), utc);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code java.sql.Date} value to set, or {@code null} to set SQL {@code NULL}
     * @param cal the {@code Calendar} object to use for timezone conversion
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setDate(final String parameterName, final java.sql.Date value, final Calendar cal) throws SQLException {
        stmt.setDate(parameterName, value, cal);

        return this;
    }

    /**
     * Sets a {@code java.util.Date} value as a {@code java.sql.Date} for the specified parameter.
     * If {@code value} is already a {@code java.sql.Date}, it is passed to the driver as-is; otherwise
     * a new {@code java.sql.Date} is constructed from {@code value.getTime()}. Whether the time portion
     * is preserved depends on the JDBC driver and target column type.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.util.Date utilDate = new java.util.Date();
     * query.setDate("createdDate", utilDate);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the java.util.Date value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setDate(final String parameterName, final java.util.Date value) throws SQLException {
        stmt.setDate(parameterName, value == null ? null : (value instanceof final java.sql.Date d ? d : new java.sql.Date(value.getTime())));

        return this;
    }

    /**
     * Sets the specified named parameter to a LocalDate value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LocalDate today = LocalDate.now();
     * query.setDate("reportDate", today);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the LocalDate value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if {@code value} is outside the range of {@link java.sql.Date}; this query is closed before the exception is thrown
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setDate(final String parameterName, final LocalDate value) throws IllegalArgumentException, SQLException {
        setDate(parameterName, value == null ? null : checkedDate(value));

        return this;
    }

    /**
     * Sets the specified named parameter to a java.sql.Time value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.sql.Time startTime = java.sql.Time.valueOf("09:00:00");
     * query.setTime("startTime", startTime);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the java.sql.Time value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setTime(final String parameterName, final java.sql.Time value) throws SQLException {
        stmt.setTime(parameterName, value);

        return this;
    }

    /**
     * Sets the specified named parameter to a {@link java.sql.Time} value using the given {@link Calendar}
     * for timezone conversion.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
     * query.setTime("startTime", java.sql.Time.valueOf("09:00:00"), utc);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code java.sql.Time} value to set, or {@code null} to set SQL {@code NULL}
     * @param cal the {@code Calendar} object to use for timezone conversion
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setTime(final String parameterName, final java.sql.Time value, final Calendar cal) throws SQLException {
        stmt.setTime(parameterName, value, cal);

        return this;
    }

    /**
     * Sets a {@code java.util.Date} value as a {@code java.sql.Time} for the specified parameter.
     * If {@code value} is already a {@code java.sql.Time}, it is passed to the driver as-is; otherwise
     * a new {@code java.sql.Time} is constructed from {@code value.getTime()}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.util.Date utilTime = new java.util.Date();
     * query.setTime("checkInTime", utilTime);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the java.util.Date value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setTime(final String parameterName, final java.util.Date value) throws SQLException {
        stmt.setTime(parameterName, value == null ? null : (value instanceof final java.sql.Time t ? t : new java.sql.Time(value.getTime())));

        return this;
    }

    /**
     * Sets the specified named parameter to a LocalTime value.
     * Fractional seconds are discarded when converting to {@link java.sql.Time}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LocalTime meetingTime = LocalTime.of(14, 30);
     * query.setTime("meetingTime", meetingTime);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the LocalTime value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setTime(final String parameterName, final LocalTime value) throws SQLException {
        setTime(parameterName, value == null ? null : java.sql.Time.valueOf(value));

        return this;
    }

    /**
     * Sets the specified named parameter to a java.sql.Timestamp value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.sql.Timestamp timestamp = new java.sql.Timestamp(System.currentTimeMillis());
     * query.setTimestamp("lastModified", timestamp);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the java.sql.Timestamp value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setTimestamp(final String parameterName, final java.sql.Timestamp value) throws SQLException {
        stmt.setTimestamp(parameterName, value);

        return this;
    }

    /**
     * Sets the specified named parameter to a {@link java.sql.Timestamp} value using the given {@link Calendar}
     * for timezone conversion.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
     * query.setTimestamp("lastModified", new Timestamp(System.currentTimeMillis()), utc);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code java.sql.Timestamp} value to set, or {@code null} to set SQL {@code NULL}
     * @param cal the {@code Calendar} object to use for timezone conversion
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setTimestamp(final String parameterName, final java.sql.Timestamp value, final Calendar cal) throws SQLException {
        stmt.setTimestamp(parameterName, value, cal);

        return this;
    }

    /**
     * Sets a java.util.Date value as a java.sql.Timestamp for the specified parameter.
     * If {@code value} is already a {@code java.sql.Timestamp}, it is passed to the driver as-is (keeping its
     * nanoseconds); otherwise a new {@code java.sql.Timestamp} is constructed from {@code value.getTime()}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * java.util.Date now = new java.util.Date();
     * query.setTimestamp("createdAt", now);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the java.util.Date value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if the value is outside the range of {@link Timestamp}.
     *         This closes the query
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setTimestamp(final String parameterName, final java.util.Date value) throws IllegalArgumentException, SQLException {
        stmt.setTimestamp(parameterName, checkedTimestamp(value));

        return this;
    }

    /**
     * Sets the specified named parameter to a LocalDateTime value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LocalDateTime eventTime = LocalDateTime.now();
     * query.setTimestamp("eventTime", eventTime);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the LocalDateTime value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if the value is outside the range of {@link Timestamp}.
     *         This closes the query
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setTimestamp(final String parameterName, final LocalDateTime value) throws IllegalArgumentException, SQLException {
        setTimestamp(parameterName, value == null ? null : checkedTimestamp(value));

        return this;
    }

    /**
     * Sets the specified named parameter to a ZonedDateTime value.
     * The ZonedDateTime is converted to an Instant and then to a Timestamp.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ZonedDateTime zonedTime = ZonedDateTime.now();
     * query.setTimestamp("scheduledTime", zonedTime);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the ZonedDateTime value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if the instant is outside the range of {@link Timestamp}. This closes the query
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setTimestamp(final String parameterName, final ZonedDateTime value) throws IllegalArgumentException, SQLException {
        setTimestamp(parameterName, value == null ? null : checkedTimestamp(value.toInstant()));

        return this;
    }

    /**
     * Sets the specified named parameter to an OffsetDateTime value.
     * The OffsetDateTime is converted to an Instant and then to a Timestamp.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OffsetDateTime offsetTime = OffsetDateTime.now();
     * query.setTimestamp("recordedTime", offsetTime);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the OffsetDateTime value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if the instant is outside the range of {@link Timestamp}. This closes the query
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setTimestamp(final String parameterName, final OffsetDateTime value) throws IllegalArgumentException, SQLException {
        setTimestamp(parameterName, value == null ? null : checkedTimestamp(value.toInstant()));

        return this;
    }

    /**
     * Sets the specified named parameter to an Instant value.
     * The Instant is converted to a Timestamp.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Instant instant = Instant.now();
     * query.setTimestamp("processedAt", instant);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the Instant value to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if the instant is outside the range of {@link Timestamp}. This closes the query
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setTimestamp(final String parameterName, final Instant value) throws IllegalArgumentException, SQLException {
        setTimestamp(parameterName, value == null ? null : checkedTimestamp(value));

        return this;
    }

    /**
     * Sets a byte array for the specified parameter.
     * This method is typically used for BINARY, VARBINARY, or LONGVARBINARY data.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * byte[] imageData = loadImageData();
     * query.setBytes("profileImage", imageData);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the byte array to set, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setBytes(final String parameterName, final byte[] value) throws SQLException {
        stmt.setBytes(parameterName, value);

        return this;
    }

    /**
     * Sets an ASCII stream for the specified parameter.
     * The JDBC driver will read the data from the stream as needed until end-of-file is reached.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (InputStream asciiStream = new FileInputStream("data.txt")) {
     *     query.setAsciiStream("textData", asciiStream).execute();
     * }
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code InputStream} object containing the ASCII parameter value
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setAsciiStream(final String parameterName, final InputStream value) throws SQLException {
        stmt.setAsciiStream(parameterName, value);

        return this;
    }

    /**
     * Sets an ASCII stream for the specified parameter with a specified length.
     *
     * <p>Uses the JDBC 3.0 {@code int}-length {@link CallableStatement#setAsciiStream(String, InputStream, int)} overload.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * byte[] data = "sample".getBytes(StandardCharsets.US_ASCII);
     * query.setAsciiStream("textData", new ByteArrayInputStream(data), data.length).execute();
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code InputStream} object containing the ASCII parameter value
     * @param length the number of bytes in the stream
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setAsciiStream(final String parameterName, final InputStream value, final int length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setAsciiStream(parameterName, value, length);

        return this;
    }

    /**
     * Sets an ASCII stream for the specified parameter with a specified length.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * File file = new File("data.txt");
     * try (InputStream asciiStream = new FileInputStream(file)) {
     *     query.setAsciiStream("textData", asciiStream, file.length()).execute();
     * }
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code InputStream} object containing the ASCII parameter value
     * @param length the number of bytes in the stream
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setAsciiStream(final String parameterName, final InputStream value, final long length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setAsciiStream(parameterName, value, length);

        return this;
    }

    /**
     * Sets a binary stream for the specified parameter.
     * The JDBC driver will read the data from the stream as needed until end-of-file is reached.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (InputStream binaryStream = new FileInputStream("image.jpg")) {
     *     query.setBinaryStream("imageData", binaryStream).execute();
     * }
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code InputStream} object containing the binary parameter value
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setBinaryStream(final String parameterName, final InputStream value) throws SQLException {
        stmt.setBinaryStream(parameterName, value);

        return this;
    }

    /**
     * Sets a binary stream for the specified parameter with a specified length.
     *
     * <p>Uses the JDBC 3.0 {@code int}-length {@link CallableStatement#setBinaryStream(String, InputStream, int)} overload.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * byte[] data = new byte[] { 1, 2, 3 };
     * query.setBinaryStream("documentData", new ByteArrayInputStream(data), data.length).execute();
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code InputStream} object containing the binary parameter value
     * @param length the number of bytes in the stream
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setBinaryStream(final String parameterName, final InputStream value, final int length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setBinaryStream(parameterName, value, length);

        return this;
    }

    /**
     * Sets a binary stream for the specified parameter with a specified length.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * File file = new File("document.pdf");
     * try (InputStream binaryStream = new FileInputStream(file)) {
     *     query.setBinaryStream("documentData", binaryStream, file.length()).execute();
     * }
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code InputStream} object containing the binary parameter value
     * @param length the number of bytes in the stream
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setBinaryStream(final String parameterName, final InputStream value, final long length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setBinaryStream(parameterName, value, length);

        return this;
    }

    /**
     * Sets a character stream for the specified parameter.
     * The JDBC driver will read the data from the stream as needed until end-of-file is reached.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Reader value = new FileReader("article.txt", StandardCharsets.UTF_8)) {
     *     query.setCharacterStream("articleContent", value).execute();
     * }
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code Reader} object containing the Unicode data
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setCharacterStream(final String parameterName, final Reader value) throws SQLException {
        stmt.setCharacterStream(parameterName, value);

        return this;
    }

    /**
     * Sets a character stream for the specified parameter with a specified length.
     *
     * <p>Uses the JDBC 3.0 {@code int}-length {@link CallableStatement#setCharacterStream(String, Reader, int)} overload.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String content = "Large text content...";
     * Reader value = new StringReader(content);
     * query.setCharacterStream("description", value, content.length()).execute();
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code Reader} object containing the Unicode data
     * @param length the number of characters in the stream
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setCharacterStream(final String parameterName, final Reader value, final int length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setCharacterStream(parameterName, value, length);

        return this;
    }

    /**
     * Sets a character stream for the specified parameter with a specified length.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String content = "Large text content...";
     * Reader value = new StringReader(content);
     * query.setCharacterStream("description", value, (long) content.length()).execute();   // the cast selects this overload
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code Reader} object containing the Unicode data
     * @param length the number of characters in the stream
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setCharacterStream(final String parameterName, final Reader value, final long length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setCharacterStream(parameterName, value, length);

        return this;
    }

    /**
     * Sets a national character stream for the specified parameter.
     * This method is used for NCHAR, NVARCHAR, and LONGNVARCHAR columns.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Reader value = new StringReader("Unicode text content");
     * query.setNCharacterStream("unicodeContent", value).execute();
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code Reader} object containing the Unicode data
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setNCharacterStream(final String parameterName, final Reader value) throws SQLException {
        stmt.setNCharacterStream(parameterName, value);

        return this;
    }

    /**
     * Sets a national character stream for the specified parameter with a specified length.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String content = "Unicode text with special characters";
     * Reader value = new StringReader(content);
     * query.setNCharacterStream("unicodeText", value, content.length()).execute();
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code Reader} object containing the Unicode data
     * @param length the number of characters in the stream
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setNCharacterStream(final String parameterName, final Reader value, final long length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setNCharacterStream(parameterName, value, length);

        return this;
    }

    /**
     * Sets a Blob object for the specified parameter.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Blob blob = connection.createBlob();
     * try {
     *     blob.setBytes(1, imageBytes);
     *     query.setBlob("photo", blob).execute();
     * } finally {
     *     blob.free();
     * }
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value a Blob object that maps to a SQL BLOB value
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setBlob(final String parameterName, final java.sql.Blob value) throws SQLException {
        observeBinding(value);
        stmt.setBlob(parameterName, value);

        return this;
    }

    /**
     * Sets a Blob value using an InputStream for the specified parameter.
     * The data will be read from the stream as needed until end-of-file is reached.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (InputStream imageStream = new FileInputStream("photo.jpg")) {
     *     query.setBlob("photo", imageStream).execute();
     * }
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code InputStream} object containing the data to set
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setBlob(final String parameterName, final InputStream value) throws SQLException {
        stmt.setBlob(parameterName, value);

        return this;
    }

    /**
     * Sets a Blob value using an InputStream with a specified length for the specified parameter.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * File file = new File("document.pdf");
     * try (InputStream stream = new FileInputStream(file)) {
     *     query.setBlob("document", stream, file.length()).execute();
     * }
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code InputStream} object containing the data to set
     * @param length the number of bytes in the parameter data
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setBlob(final String parameterName, final InputStream value, final long length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setBlob(parameterName, value, length);

        return this;
    }

    /**
     * Sets a Clob object for the specified parameter.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Clob clob = connection.createClob();
     * try {
     *     clob.setString(1, "Large text content...");
     *     query.setClob("content", clob).execute();
     * } finally {
     *     clob.free();
     * }
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value a Clob object that maps to a SQL CLOB value
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setClob(final String parameterName, final java.sql.Clob value) throws SQLException {
        observeBinding(value);
        stmt.setClob(parameterName, value);

        return this;
    }

    /**
     * Sets a Clob value using a Reader for the specified parameter.
     * The data will be read from the Reader as needed until end-of-file is reached.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Reader value = new FileReader("article.txt", StandardCharsets.UTF_8)) {
     *     query.setClob("articleText", value).execute();
     * }
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code Reader} object containing the data to set
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setClob(final String parameterName, final Reader value) throws SQLException {
        stmt.setClob(parameterName, value);

        return this;
    }

    /**
     * Sets a Clob value using a Reader with a specified length for the specified parameter.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String content = "Long article content...";
     * Reader value = new StringReader(content);
     * query.setClob("article", value, content.length()).execute();
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code Reader} object containing the data to set
     * @param length the number of characters in the parameter data
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setClob(final String parameterName, final Reader value, final long length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setClob(parameterName, value, length);

        return this;
    }

    /**
     * Sets an NClob object for the specified parameter.
     * NClob is used for storing national character large objects.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NClob nclob = connection.createNClob();
     * try {
     *     nclob.setString(1, "Unicode large text");
     *     query.setNClob("unicodeContent", nclob).execute();
     * } finally {
     *     nclob.free();
     * }
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value an NClob object that maps to a SQL NCLOB value
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setNClob(final String parameterName, final java.sql.NClob value) throws SQLException {
        observeBinding(value);
        stmt.setNClob(parameterName, value);

        return this;
    }

    /**
     * Sets an NClob value using a Reader for the specified parameter.
     * The data will be read from the Reader as needed until end-of-file is reached.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Reader value = new StringReader("Unicode text content");
     * query.setNClob("unicodeText", value).execute();
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code Reader} object containing the Unicode data to set
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setNClob(final String parameterName, final Reader value) throws SQLException {
        stmt.setNClob(parameterName, value);

        return this;
    }

    /**
     * Sets an NClob value using a Reader with a specified length for the specified parameter.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String unicodeContent = "Unicode content with special characters";
     * Reader value = new StringReader(unicodeContent);
     * query.setNClob("content", value, unicodeContent.length()).execute();
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the {@code Reader} object containing the Unicode data to set
     * @param length the number of characters in the parameter data
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if {@code length} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setNClob(final String parameterName, final Reader value, final long length) throws IllegalArgumentException, SQLException {
        checkStreamLength(length, "length");
        stmt.setNClob(parameterName, value, length);

        return this;
    }

    /**
     * Sets the specified named parameter to a URL value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * URL website = URI.create("https://www.example.com").toURL();
     * query.setURL("websiteUrl", website);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the java.net.URL object to be set
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setURL(final String parameterName, final URL value) throws SQLException {
        stmt.setURL(parameterName, value);

        return this;
    }

    /**
     * Sets an SQLXML object for the specified parameter.
     * SQLXML is used for storing XML data in the database.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SQLXML xmlData = connection.createSQLXML();
     * try {
     *     try (Writer writer = xmlData.setCharacterStream()) {
     *         writer.write("<root><data>value</data></root>");
     *     }
     *     query.setSQLXML("xmlContent", xmlData).execute();
     * } finally {
     *     xmlData.free();
     * }
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value an SQLXML object that maps to a SQL XML value
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setSQLXML(final String parameterName, final java.sql.SQLXML value) throws SQLException {
        observeBinding(value);
        stmt.setSQLXML(parameterName, value);

        return this;
    }

    /**
     * Sets a RowId object for the specified parameter.
     * RowId represents the address of a row in a database table.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * RowId rowId = resultSet.getRowId("ROWID");
     * query.setRowId("targetRowId", rowId).execute();
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the RowId object to be set
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setRowId(final String parameterName, final java.sql.RowId value) throws SQLException {
        stmt.setRowId(parameterName, value);

        return this;
    }

    /**
     * Sets the specified named parameter to an object value.
     * The appropriate SQL type is automatically inferred from the runtime class of {@code value}
     * via the abacus type system. If {@code value} is {@code null}, it is passed to
     * {@link CallableStatement#setObject(String, Object)} without a SQL type. Not all drivers accept an untyped
     * {@code NULL}; for portability use {@link #setNull(String, int)} or {@link #setObject(String, Object, int)} instead.
     * Note that a bean/entity value is not mapped to a structured SQL type: it is bound as its JSON string
     * via {@code setString}, as with {@link AbstractQuery#setObject(int, Object)}.
     * Input streams and readers use the built-in stream handlers unless the runtime class has a registered conversion.
     * A {@code java.util.Optional}, {@link com.landawn.abacus.util.u.Optional}, {@link com.landawn.abacus.util.u.Nullable}
     * or {@link com.landawn.abacus.util.Holder} value is unwrapped and its content bound; an empty one binds SQL {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setObject("value", 123);           // Integer
     * query.setObject("name", "John");         // String
     * query.setObject("data", userBean);       // bean: bound as its JSON string
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the object containing the input parameter value, or {@code null} to set SQL {@code NULL}
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if a built-in conversion to {@link Timestamp} would overflow (this query is not closed)
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure), the statement is
     *         closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setObject(final String parameterName, final Object value) throws SQLException {
        if (value == null) {
            stmt.setObject(parameterName, value);
        } else {
            bindTypedParameter(parameterName, JdbcUtil.runtimeParameterType(value), value);
        }

        return this;
    }

    /**
     * Sets an object value for the specified parameter with a specified SQL type.
     * The given {@code sqlType} (a constant from {@link java.sql.Types}) is the target SQL type
     * passed to the driver for the conversion; the value may be {@code null} to set SQL {@code NULL}.
     *
     * <p><b>Note:</b> unlike {@link AbstractQuery#setObject(int, Object, int)}, this name-based form does not
     * check {@code sqlType} against the standard {@link java.sql.Types} constants, so vendor-specific type codes
     * are forwarded to the driver (which reports unsupported codes as {@link SQLException}). As in
     * {@link AbstractQuery#setObject(int, Object, int)}, a {@code null} value is routed through
     * {@link CallableStatement#setNull(String, int)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setObject("amount", 123.45, Types.DECIMAL);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the object containing the input parameter value, or {@code null} to set a typed SQL {@code NULL}
     * @param sqlType the SQL type code defined in {@link java.sql.Types}
     * @return this CallableQuery instance for method chaining
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure) or {@code sqlType},
     *         the statement is closed, or the driver fails to bind the {@code value}
     * @see java.sql.Types
     */
    public CallableQuery setObject(final String parameterName, final Object value, final int sqlType) throws SQLException {
        if (value == null) {
            // WHY: Route null through stmt.setNull to match AbstractQuery.setObject(int, Object, int),
            // since some JDBC drivers handle setObject(..., null, sqlType) inconsistently.
            stmt.setNull(parameterName, sqlType);
        } else {
            observeBinding(value);
            stmt.setObject(parameterName, value, sqlType);
        }

        return this;
    }

    /**
     * Sets an object value for the specified parameter with a specified SQL type and scale or length.
     *
     * <p><b>Note:</b> unlike {@link AbstractQuery#setObject(int, Object, int, int)}, this name-based form does
     * not check {@code sqlType} against the standard {@link java.sql.Types} constants, so vendor-specific type
     * codes are forwarded to the driver (which reports unsupported codes as {@link SQLException}). As in
     * {@link AbstractQuery#setObject(int, Object, int, int)}, a {@code null} value is routed through
     * {@link CallableStatement#setNull(String, int)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setObject("price", 123.456789, Types.DECIMAL, 2);   // Scale to 2 decimal places
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the object containing the input parameter value, or {@code null} to set a typed SQL {@code NULL}
     * @param sqlType the SQL type code defined in {@link java.sql.Types}
     * @param scaleOrLength for DECIMAL/NUMERIC types, the scale (number of digits after the decimal point);
     *                      for {@link InputStream} or {@link Reader} values, the length of the data;
     *                      for all other types this value is ignored
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if {@code value} is a stream or reader and {@code scaleOrLength} is negative.
     *         The query is closed before this exception is thrown.
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure) or {@code sqlType},
     *         the statement is closed, or the driver fails to bind the {@code value}
     * @see java.sql.Types
     */
    public CallableQuery setObject(final String parameterName, final Object value, final int sqlType, final int scaleOrLength)
            throws IllegalArgumentException, SQLException {
        if (value == null) {
            // WHY: scaleOrLength is irrelevant for SQL NULL, so route through stmt.setNull to match
            // AbstractQuery.setObject(int, Object, int, int) and avoid driver inconsistencies.
            stmt.setNull(parameterName, sqlType);
        } else {
            checkScaleOrLength(value, scaleOrLength);
            observeBinding(value);
            stmt.setObject(parameterName, value, sqlType, scaleOrLength);
        }

        return this;
    }

    /**
     * Sets an object value for the specified named parameter using a JDBC 4.2 {@link SQLType}.
     * The value may be {@code null} to set SQL {@code NULL}. The driver receives the supplied {@link SQLType} directly;
     * {@link CallableStatement} has no {@code setNull(String, SQLType)}, so a {@code null} value is passed through as well.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setObject("amount", 123.45, JDBCType.DECIMAL);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the object containing the input parameter value, or {@code null} to set SQL {@code NULL}
     * @param sqlType the {@link SQLType} to be used
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if {@code sqlType} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure) or {@code sqlType},
     *         the driver does not implement this JDBC 4.2 method (the {@code CallableStatement} default throws
     *         {@code SQLFeatureNotSupportedException}), the statement is closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setObject(final String parameterName, final Object value, final SQLType sqlType) throws IllegalArgumentException, SQLException {
        checkArgNotNull(sqlType, cs.sqlType);

        observeBinding(value);
        stmt.setObject(parameterName, value, sqlType);

        return this;
    }

    /**
     * Sets an object value for the specified named parameter using a JDBC 4.2 {@link SQLType} and a scale/length.
     * Negative stream lengths are rejected before binding. Numeric scales are forwarded unchanged.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setObject("price", new BigDecimal("99.999"), JDBCType.DECIMAL, 2);
     * }</pre>
     *
     * @param parameterName the name of the parameter
     * @param value the object containing the input parameter value, or {@code null} to set SQL {@code NULL}
     * @param sqlType the {@link SQLType} to be used
     * @param scaleOrLength for DECIMAL/NUMERIC types, the scale (number of digits after the decimal point);
     *                      for {@link InputStream} or {@link Reader} values, the length of the data;
     *                      for all other types this value is ignored
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if {@code sqlType} is {@code null}, or if {@code value} is a stream or reader and
     *         {@code scaleOrLength} is negative. The query is closed before this exception is thrown.
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure) or {@code sqlType},
     *         the driver does not implement this JDBC 4.2 method (the {@code CallableStatement} default throws
     *         {@code SQLFeatureNotSupportedException}), the statement is closed, or the driver fails to bind the {@code value}
     */
    public CallableQuery setObject(final String parameterName, final Object value, final SQLType sqlType, final int scaleOrLength)
            throws IllegalArgumentException, SQLException {
        checkArgNotNull(sqlType, cs.sqlType);
        checkScaleOrLength(value, scaleOrLength);

        observeBinding(value);
        stmt.setObject(parameterName, value, sqlType, scaleOrLength);

        return this;
    }

    /**
     * Sets an object value for the specified named parameter using a custom abacus {@link Type} handler,
     * giving full control over how the Java value is converted to its SQL representation. This mirrors
     * {@link NamedQuery#setObject(String, Object, Type)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Type<UserPreferences> jsonType = Type.of(UserPreferences.class);
     * query.setObject("preferences", userPrefs, jsonType);
     * }</pre>
     *
     * @param <T> parameter value type
     * @param parameterName the name of the parameter
     * @param value the object passed to the type handler; the handler determines how {@code null} is bound
     * @param type the {@link Type} handler to use for setting the parameter. Must not be {@code null}.
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if {@code type} is {@code null} (closing the query) or a built-in
     *         conversion to {@link Timestamp} would overflow (leaving the query open)
     * @throws SQLException if {@code type} throws {@code SQLException} while binding the {@code value}, for example because the driver rejects
     *         {@code parameterName} (it is not a parameter of the procedure) or the statement is closed
     */
    public <T> CallableQuery setObject(final String parameterName, final T value, final Type<T> type) throws IllegalArgumentException, SQLException {
        checkArgNotNull(type, cs.type);

        bindTypedParameter(parameterName, type, value);

        return this;
    }

    /**
     * Sets multiple parameters from a Map where keys are parameter names and values are parameter values.
     * A built-in holder handler reads its value before the iterator advances to the next entry.
     * If multiple names in this call share one {@link InputStream} or {@link Reader} handled by a built-in stream type,
     * its contents are buffered once in memory after all entries are read. Each name receives an independent copy.
     * A single use passes the original input directly to the driver. The caller owns the original input.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, Object> params = new HashMap<>();
     * params.put("employeeId", 1001);
     * params.put("department", "Sales");
     * params.put("startDate", LocalDate.now());
     * query.setParameters(params);
     * }</pre>
     *
     * <p><b>Note:</b> every entry of the map is forwarded to the driver. Unlike
     * {@link NamedQuery#setParameters(Map)} (which silently ignores keys that are not declared in the SQL),
     * a key here that is not a parameter of the stored procedure results in a driver {@link SQLException}.
     * If any binding fails, this query is closed because its parameters may have been only partially set.</p>
     *
     * @param parameters parameter values keyed by nonblank procedure parameter names
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if the map is null, a key is not a nonblank string, or a built-in conversion of a value to
     *         {@link Timestamp} would overflow. The query is closed on failure.
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if the query is closed, or its transaction has completed, and a shared input needs buffering
     * @throws SQLException if buffering or binding a value fails, for example because the driver rejects a key of {@code parameters}
     *         that is not a parameter of the stored procedure or the statement is closed; this query is closed before the exception is rethrown
     */
    public CallableQuery setParameters(final Map<String, ?> parameters) throws IllegalArgumentException, SQLException {
        return setMapParameters(parameters);
    }

    // DAO invocation arguments and the Object overload carry no runtime guarantee about the key type.
    CallableQuery setMapParameters(final Map<?, ?> parameters) throws SQLException {
        checkOwnerThread();
        checkArgNotNull(parameters, cs.parameters);

        PendingBindings<String> pending = null;
        try {
            final Iterator<? extends Map.Entry<?, ?>> iter = parameters.entrySet().iterator();
            boolean hasMore = iter.hasNext();
            while (hasMore) {
                final Map.Entry<?, ?> entry = iter.next();
                if (!(entry.getKey() instanceof final String name) || Strings.isBlank(name)) {
                    throw new IllegalArgumentException("A stored procedure parameter name must be a nonblank string");
                }
                Object value = entry.getValue();
                Type<Object> type = JdbcUtil.runtimeParameterType(value);
                // A lazy iterator can refill a shared holder in hasNext(). Resolve this entry
                // before looking ahead, while retaining the direct binding of a final stream.
                if (Jdbc.needsHolderUnwrap(value, type)) {
                    final Jdbc.UnwrappedParameter unwrapped = Jdbc.unwrapBuiltInHolder(value, type);
                    value = unwrapped.value();
                    type = unwrapped.type();
                }
                hasMore = iter.hasNext();
                pending = setUnwrappedParameter(name, value, type, hasMore, pending);
            }
            if (pending != null) {
                pending.bind();
            }
        } catch (final Throwable e) { // NOSONAR - also close on an undeclared checked exception (Kotlin, sneaky throw)
            closeAfterFailedBinding(e);
            throw e;
        }

        return this;
    }

    // Bind all procedure inputs together so a driver reading one @Bind argument cannot exhaust
    // another argument's input. Keep the driver's named setters and the declared argument order.
    void bindArguments(final Object[] args, final int[] indexes, final String[] names) throws SQLException {
        PendingBindings<String> pending = null;
        for (int i = 0; i < names.length; i++) {
            final Object value = args[indexes[i]];
            pending = setParameter(names[i], value, JdbcUtil.runtimeParameterType(value), i + 1 < names.length, pending);
        }
        if (pending != null) {
            pending.bind();
        }
    }

    private PendingBindings<String> setParameter(final String name, final Object value, final Type<Object> type, final boolean mayAliasLater,
            final PendingBindings<String> pending) throws SQLException {
        if (Jdbc.needsHolderUnwrap(value, type)) {
            // WHY: Unwrap built-in holders (Optional, u.Optional, Nullable, Holder) before stream detection so
            // holder-wrapped InputStream/Reader values are buffered and aliased identically to unwrapped streams.
            final Jdbc.UnwrappedParameter unwrapped = Jdbc.unwrapBuiltInHolder(value, type);
            return setUnwrappedParameter(name, unwrapped.value(), unwrapped.type(), mayAliasLater, pending);
        }

        return setUnwrappedParameter(name, value, type, mayAliasLater, pending);
    }

    private PendingBindings<String> setUnwrappedParameter(final String name, final Object value, final Type<Object> type, final boolean mayAliasLater,
            PendingBindings<String> pending) throws SQLException {
        final boolean stream = JdbcUtil.usesBuiltInStreamBinding(value, type);
        if (pending != null || (stream && mayAliasLater)) {
            if (pending == null) {
                pending = new PendingBindings<>(this::bindParameter, this::bufferInput);
            }
            pending.add(name, value, type, stream);
        } else {
            bindParameter(name, value, type);
        }

        return pending;
    }

    private void bindTypedParameter(final String name, final Type<?> type, final Object value) throws SQLException {
        if (Jdbc.needsHolderUnwrap(value, type)) {
            final Jdbc.UnwrappedParameter resolved = Jdbc.unwrapBuiltInHolder(value, type);
            bindParameter(name, resolved.value(), resolved.type());
        } else {
            bindParameter(name, value, type);
        }
    }

    private void bindParameter(final String name, final Object value, final Type<?> type) throws SQLException {
        observeBinding(value);
        Jdbc.setUnwrappedTypedParameter(stmt, name, type, value);
    }

    /**
     * Sets multiple parameters for this CallableQuery by extracting values from an entity object.
     * This method uses reflection to retrieve property values from the entity based on the specified
     * parameter names, making it convenient for mapping entity properties to stored procedure parameters.
     *
     * <p>The method uses the bean information of the entity class to extract property values.
     * Each listed name must resolve to a property of the entity, by exact property name, {@code @Column} name,
     * or the usual case/underscore-insensitive matching (so {@code "user_name"} resolves to a {@code userName}
     * property). The listed name itself, not the resolved property name, is passed to the driver as the
     * procedure parameter name.
     * The appropriate database type is automatically determined based on the property type, with one exception: an
     * {@link InputStream} or {@link Reader} held by a property without a type handler of its own (one declared as
     * {@code Object}, as another supertype of the stream such as {@code Closeable}, or as a type variable) is bound as a
     * stream ({@code setBinaryStream} or {@code setCharacterStream}) instead of with {@code setObject}; a property with a
     * custom {@code @Type} keeps its handler. If any
     * binding fails, this query is closed because its parameters may have been only partially set.</p>
     *
     * <p>A name listed more than once whose property value uses a built-in stream or reader type is read and
     * bound only for its first occurrence in each call, so already-consumed input is not rebound. Duplicates are
     * detected by the listed name, so two different spellings that resolve to the same property (for example
     * {@code "userName"} and {@code "user_name"}) are distinct procedure parameters and are each bound.
     * If distinct names share a built-in stream or reader, it is buffered once as in {@link #setParameters(Map)}.
     * The caller retains ownership of the stream or reader. Scalar values and properties using a custom
     * {@code Type} are still read and bound for each occurrence.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Employee employee = new Employee();
     * employee.setId(1001);
     * employee.setName("John Doe");
     * employee.setDepartment("Sales");
     *
     * List<String> paramNames = Arrays.asList("id", "name", "department");
     * query.setParameters(employee, paramNames)
     *      .execute();
     * }</pre>
     *
     * @param entity the entity object containing the parameter values. Must not be {@code null}.
     * @param parameterNamesToSet the names of the procedure parameters to bind; each name must resolve to a property of the
     *                       {@code entity} class
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if {@code entity} is {@code null}, is not a bean class (it has no property getter/setter method and no
     *         public field) or its class has invalid property metadata (for example a blank-padded {@code @Column} name), or if
     *         {@code parameterNamesToSet} is {@code null}, contains a {@code null} element, or contains a name that does
     *         not correspond to a property of the {@code entity} class (all listed names are checked before any property value is read or bound),
     *         or if a built-in conversion of a property value to {@link Timestamp} would overflow; this query is closed before the exception
     *         is thrown
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if the query is closed, or its transaction has completed, and a shared input needs buffering
     * @throws SQLException if buffering or binding a value fails, for example because the driver rejects a name in {@code parameterNamesToSet}
     *         that is not a parameter of the stored procedure or the statement is closed; this query is closed before the exception is rethrown
     * @see Beans#getPropNameList(Class)
     * @see #setParameters(Object)
     */
    public CallableQuery setParameters(final Object entity, final Collection<String> parameterNamesToSet) throws IllegalArgumentException, SQLException {
        checkOwnerThread();
        checkArgNotNull(entity, cs.entity);
        final Class<?> cls = entity.getClass();
        PendingBindings<String> pending = null;

        try {
            // Bean discovery can itself fail while inspecting application classes.
            if (!Beans.isBeanClass(cls)) {
                throw new IllegalArgumentException(
                        "Unsupported parameter type: " + ClassUtil.getCanonicalClassName(cls) + ". Only Entity/Record types are supported here");
            }
            if (parameterNamesToSet == null) {
                throw new IllegalArgumentException("'parameterNamesToSet' can't be null");
            }

            // Inside the try: copying a custom Collection runs its code (toArray), which may fail, and must close the query too.
            final List<String> names = new ArrayList<>(parameterNamesToSet);
            final PropInfo[] propInfos = new PropInfo[names.size()];

            // Inside the try: invalid bean metadata (e.g. a blank-padded @Column name) fails here and must close the query too.
            final BeanInfo entityInfo = ParserUtil.getBeanInfo(cls);

            for (int i = 0; i < names.size(); i++) {
                final String parameterName = names.get(i);
                if (parameterName == null) {
                    throw new IllegalArgumentException("'parameterNamesToSet' cannot contain null elements");
                }

                propInfos[i] = entityInfo.getPropInfo(parameterName);

                if (propInfos[i] == null) {
                    throw new IllegalArgumentException("No property found with name: " + parameterName + " in class: " + ClassUtil.getCanonicalClassName(cls));
                }
            }

            Set<String> boundStreamNames = null;

            for (int i = 0, size = names.size(); i < size; i++) {
                final String parameterName = names.get(i);
                if (boundStreamNames != null && boundStreamNames.contains(parameterName)) {
                    // A duplicate name has one destination. Calling the getter again may open another resource.
                    continue;
                }

                final PropInfo propInfo = propInfos[i];
                final Object propValue = propInfo.getPropValue(entity);
                // As NamedQuery's bean binding: a stream held by a property with the built-in ObjectType (Object, Closeable, ...) binds as a stream.
                final Type<Object> rawDbType = NamedQuery.resolveBeanPropDbType(propInfo, propValue);
                final Object effectiveValue;
                final Type<Object> effectiveType;

                if (Jdbc.needsHolderUnwrap(propValue, rawDbType)) {
                    // WHY: Unwrap built-in holders before stream detection so holder-wrapped InputStream/Reader
                    // values are deduplicated in boundStreamNames and buffered when aliased across parameters.
                    final Jdbc.UnwrappedParameter unwrapped = Jdbc.unwrapBuiltInHolder(propValue, rawDbType);
                    effectiveValue = unwrapped.value();
                    effectiveType = unwrapped.type();
                } else {
                    effectiveValue = propValue;
                    effectiveType = rawDbType;
                }

                if (i + 1 < size && JdbcUtil.usesBuiltInStreamBinding(effectiveValue, effectiveType)) {
                    if (boundStreamNames == null) {
                        boundStreamNames = N.newHashSet();
                    }
                    boundStreamNames.add(parameterName);
                }

                pending = setUnwrappedParameter(parameterName, effectiveValue, effectiveType, i + 1 < size, pending);
            }
            if (pending != null) {
                pending.bind();
            }
        } catch (final Throwable e) { // NOSONAR - also close on an undeclared checked exception (Kotlin, sneaky throw)
            closeAfterFailedBinding(e);
            throw e;
        }

        return this;
    }

    /**
     * Sets the parameters of this stored-procedure call from a single object, binding by name. This is the
     * single-arg, by-name counterpart of {@link #setParameters(Object, Collection)} and the mirror of
     * {@link NamedQuery#setParameters(Object)}.
     *
     * <ul>
     *   <li><b>Bean/Entity</b>: every property listed by {@link Beans#getPropNameList(Class)} is bound to the procedure
     *       parameter of the same (property) name, equivalent to
     *       {@code setParameters(parameters, Beans.getPropNameList(parameters.getClass()))} (including its binding of an
     *       {@link InputStream} or {@link Reader} held by a property without a type handler of its own, such as an
     *       {@code Object}-typed one, as a stream). On an ordinary mutable
     *       class a getter without a matching setter (for example, a computed getter) is not a property and is not bound.</li>
     *   <li><b>Map</b>: delegates to {@link #setParameters(Map)} even for maps with bean properties.</li>
     * </ul>
     * If distinct names share a built-in stream or reader, it is buffered once as in {@link #setParameters(Map)}.
     *
     * <p><b>Note:</b> as with {@link #setParameters(Map)}, names are forwarded directly to the driver, so a bean
     * property (or map key) that is not a parameter of the stored procedure results in a driver
     * {@link SQLException}. For positional binding use the inherited {@code setXxx(int, ...)} methods.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Employee employee = new Employee();
     * employee.setId(1001);
     * employee.setName("John Doe");
     * query.setParameters(employee).execute();   // binds the procedure params named "id", "name", ... by property name
     * }</pre>
     *
     * @param parameters a bean/entity whose properties supply the values, or a {@link Map} of name-&gt;value
     * @return this CallableQuery instance for method chaining
     * @throws IllegalArgumentException if the input is null, is neither a bean nor a map, contains a key other than a nonblank string,
     *         or has invalid bean property metadata, or if a built-in conversion of a value to {@link Timestamp} would overflow.
     *         The query is closed on failure.
     * @throws IllegalStateException if this query was prepared in a transaction of another thread (it is left open, and no parameter is changed),
     *         or if the query is closed, or its transaction has completed, and a shared input needs buffering
     * @throws SQLException if buffering or binding a value fails, for example because the driver rejects a bean property name or map key
     *         that is not a parameter of the stored procedure or the statement is closed; this query is closed before the exception is rethrown
     * @see #setParameters(Object, Collection)
     * @see #setParameters(Map)
     * @see NamedQuery#setParameters(Object)
     */
    public CallableQuery setParameters(final Object parameters) throws IllegalArgumentException, SQLException {
        checkOwnerThread();
        checkArgNotNull(parameters, cs.parameters);

        // A Map annotated as an entity can also look like a bean. Its entries supply the procedure parameters.
        if (parameters instanceof final Map<?, ?> map) {
            return setMapParameters(map);
        }

        final Class<?> cls = parameters.getClass();
        PendingBindings<String> pending = null;

        try {
            if (!Beans.isBeanClass(cls)) {
                throw new IllegalArgumentException("Unsupported parameter type for name-based binding: " + cls
                        + ". Pass a bean or a Map (or use the positional setXxx(int, ...) methods).");
            }

            final List<PropInfo> propInfoList = ParserUtil.getBeanInfo(cls).propInfoList;

            for (int i = 0, size = propInfoList.size(); i < size; i++) {
                final PropInfo propInfo = propInfoList.get(i);
                final Object propValue = propInfo.getPropValue(parameters);
                // A property with the built-in ObjectType (Object, Closeable, ...) can still hold a stream.
                pending = setParameter(propInfo.name, propValue, NamedQuery.resolveBeanPropDbType(propInfo, propValue), i + 1 < size, pending);
            }
            if (pending != null) {
                pending.bind();
            }

            return this;
        } catch (final Throwable e) { // NOSONAR - also close on an undeclared checked exception (Kotlin, sneaky throw)
            closeAfterFailedBinding(e);
            throw e;
        }
    }

    /**
     * Registers a parameter as an OUT parameter with the specified SQL type.
     * This method is used to indicate that a parameter in the stored procedure is an OUTPUT
     * parameter that will return a value after execution.
     *
     * <p>OUT parameters must be registered before the statement is executed. The SQL type
     * specified should match the type of data the stored procedure will return for this parameter.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setInt(1, 100)                          // IN parameter
     *      .registerOutParameter(2, Types.VARCHAR)  // OUT parameter
     *      .registerOutParameter(3, Types.INTEGER); // OUT parameter
     *
     * Jdbc.OutParamResult outParams = query.executeAndGetOutParameters();
     * String result = outParams.getOutParamValue(2);
     * int count = outParams.getOutParamValue(3);
     * }</pre>
     *
     * @param parameterIndex the index of the parameter (starts from 1, not 0)
     * @param sqlType the SQL type code as defined in {@link java.sql.Types}
     * @return this CallableQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code parameterIndex} is not greater than 0 (1-based); this query is closed before the exception is thrown
     * @throws SQLException if the driver rejects {@code parameterIndex} (for example, it does not correspond to a parameter marker in the call)
     *         or {@code sqlType}, the statement is closed, or the driver fails to register the OUT parameter
     * @see java.sql.CallableStatement#registerOutParameter(int, int)
     * @see java.sql.Types
     */
    public CallableQuery registerOutParameter(final int parameterIndex, final int sqlType)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgPositive(parameterIndex, cs.parameterIndex);

        stmt.registerOutParameter(parameterIndex, sqlType);

        addOrReplaceOutParam(new Jdbc.OutParam(parameterIndex, null, sqlType, null, -1));

        return this;
    }

    /**
     * Registers a parameter as an OUT parameter with the specified SQL type and scale.
     * This method is typically used for numeric types (like DECIMAL or NUMERIC) where you need
     * to specify the number of digits after the decimal point.
     *
     * <p>The scale parameter is particularly important for fixed-point numeric types to ensure
     * proper precision when retrieving the OUT parameter value.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setInt(1, 1001)
     *      .registerOutParameter(2, Types.DECIMAL, 2);  // For monetary values
     *
     * Jdbc.OutParamResult outParams = query.executeAndGetOutParameters();
     * BigDecimal price = outParams.getOutParamValue(2);   // e.g., 123.45
     * }</pre>
     *
     * @param parameterIndex the index of the parameter (starts from 1, not 0)
     * @param sqlType the SQL type code as defined in {@link java.sql.Types}
     * @param scale the number of digits to the right of the decimal point.
     *              Used for DECIMAL and NUMERIC types.
     * @return this CallableQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code parameterIndex} is not greater than 0 (1-based); this query is closed before the exception is thrown
     * @throws SQLException if the driver rejects {@code parameterIndex} (for example, it does not correspond to a parameter marker in the call)
     *         or {@code sqlType}, the statement is closed, or the driver fails to register the OUT parameter
     * @see java.sql.CallableStatement#registerOutParameter(int, int, int)
     * @see java.sql.Types#DECIMAL
     * @see java.sql.Types#NUMERIC
     */
    public CallableQuery registerOutParameter(final int parameterIndex, final int sqlType, final int scale)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgPositive(parameterIndex, cs.parameterIndex);

        stmt.registerOutParameter(parameterIndex, sqlType, scale);

        addOrReplaceOutParam(new Jdbc.OutParam(parameterIndex, null, sqlType, null, scale));

        return this;
    }

    /**
     * Registers a parameter as an OUT parameter with a user-defined SQL type name.
     * This method is used for database-specific types, user-defined types (UDTs), or
     * when you need to specify the exact SQL type name for proper type mapping.
     *
     * <p>The typeName parameter should be the fully-qualified SQL type name, which may
     * include the schema name if required by the database.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // For a user-defined type
     * query.registerOutParameter(1, Types.STRUCT, "SCHEMA.ADDRESS_TYPE");
     *
     * // For database-specific types
     * query.registerOutParameter(2, Types.OTHER, "XMLTYPE");
     * }</pre>
     *
     * @param parameterIndex the index of the parameter (starts from 1, not 0)
     * @param sqlType the SQL type code as defined in {@link java.sql.Types}
     * @param typeName the fully-qualified SQL type name. For user-defined types,
     *                 this should include the schema name if required.
     * @return this CallableQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code parameterIndex} is not greater than 0 (1-based); this query is closed before the exception is thrown
     * @throws SQLException if the driver rejects {@code parameterIndex} (for example, it does not correspond to a parameter marker in the call)
     *         or {@code sqlType}, the statement is closed, or the driver fails to register the OUT parameter
     * @see java.sql.CallableStatement#registerOutParameter(int, int, String)
     * @see java.sql.Types#STRUCT
     */
    public CallableQuery registerOutParameter(final int parameterIndex, final int sqlType, final String typeName)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgPositive(parameterIndex, cs.parameterIndex);

        stmt.registerOutParameter(parameterIndex, sqlType, typeName);

        addOrReplaceOutParam(new Jdbc.OutParam(parameterIndex, null, sqlType, typeName, -1));

        return this;
    }

    /**
     * Registers a named parameter as an OUT parameter with the specified SQL type.
     * This method is used with stored procedures that have named parameters, providing
     * better code readability compared to index-based parameter registration.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setString("employeeName", "John Doe")
     *      .registerOutParameter("employeeId", Types.INTEGER)
     *      .registerOutParameter("salary", Types.DECIMAL);
     *
     * Jdbc.OutParamResult outParams = query.executeAndGetOutParameters();
     * int id = outParams.getOutParamValue("employeeId");
     * BigDecimal salary = outParams.getOutParamValue("salary");
     * }</pre>
     *
     * @param parameterName the name of the parameter as defined in the stored procedure
     * @param sqlType the SQL type code as defined in {@link java.sql.Types}
     * @return this CallableQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code parameterName} is {@code null} or blank; this query is closed before the exception is thrown
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure)
     *         or {@code sqlType}, the statement is closed, or the driver fails to register the OUT parameter
     * @see java.sql.CallableStatement#registerOutParameter(String, int)
     * @see java.sql.Types
     */
    public CallableQuery registerOutParameter(final String parameterName, final int sqlType)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgument(Strings.isNotBlank(parameterName), "'parameterName' can't be null or blank");

        stmt.registerOutParameter(parameterName, sqlType);

        addOrReplaceOutParam(new Jdbc.OutParam(-1, parameterName, sqlType, null, -1));

        return this;
    }

    /**
     * Registers a named parameter as an OUT parameter with the specified SQL type and scale.
     * This method combines the benefits of named parameters with scale specification for
     * numeric types that require precision control.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setInt("productId", 100)
     *      .registerOutParameter("price", Types.DECIMAL, 2)
     *      .registerOutParameter("taxAmount", Types.DECIMAL, 4);
     *
     * Jdbc.OutParamResult outParams = query.executeAndGetOutParameters();
     * BigDecimal price = outParams.getOutParamValue("price");
     * BigDecimal tax = outParams.getOutParamValue("taxAmount");
     * }</pre>
     *
     * @param parameterName the name of the parameter as defined in the stored procedure
     * @param sqlType the SQL type code as defined in {@link java.sql.Types}
     * @param scale the number of digits to the right of the decimal point
     * @return this CallableQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code parameterName} is {@code null} or blank; this query is closed before the exception is thrown
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure)
     *         or {@code sqlType}, the statement is closed, or the driver fails to register the OUT parameter
     * @see java.sql.CallableStatement#registerOutParameter(String, int, int)
     * @see java.sql.Types#DECIMAL
     * @see java.sql.Types#NUMERIC
     */
    public CallableQuery registerOutParameter(final String parameterName, final int sqlType, final int scale)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgument(Strings.isNotBlank(parameterName), "'parameterName' can't be null or blank");

        stmt.registerOutParameter(parameterName, sqlType, scale);

        addOrReplaceOutParam(new Jdbc.OutParam(-1, parameterName, sqlType, null, scale));

        return this;
    }

    /**
     * Registers a named parameter as an OUT parameter with a user-defined SQL type name.
     * This method is ideal for working with complex database types using named parameters
     * for better code maintainability.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // For Oracle object types
     * query.registerOutParameter("address", Types.STRUCT, "HR.ADDRESS_TYPE");
     *
     * // For SQL Server XML type
     * query.registerOutParameter("xmlData", Types.SQLXML, "XML");
     * }</pre>
     *
     * @param parameterName the name of the parameter as defined in the stored procedure
     * @param sqlType the SQL type code as defined in {@link java.sql.Types}
     * @param typeName the fully-qualified SQL type name
     * @return this CallableQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code parameterName} is {@code null} or blank; this query is closed before the exception is thrown
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure)
     *         or {@code sqlType}, the statement is closed, or the driver fails to register the OUT parameter
     * @see java.sql.CallableStatement#registerOutParameter(String, int, String)
     * @see java.sql.Types#STRUCT
     */
    public CallableQuery registerOutParameter(final String parameterName, final int sqlType, final String typeName)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgument(Strings.isNotBlank(parameterName), "'parameterName' can't be null or blank");

        stmt.registerOutParameter(parameterName, sqlType, typeName);

        addOrReplaceOutParam(new Jdbc.OutParam(-1, parameterName, sqlType, typeName, -1));

        return this;
    }

    /**
     * Registers a parameter as an OUT parameter using the JDBC 4.2 {@link SQLType} interface.
     * This method provides type-safe parameter registration using the standard SQL type enumeration.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Jdbc.OutParamResult result = query.setString(1, "input_value")
     *      .registerOutParameter(2, JDBCType.VARCHAR)
     *      .registerOutParameter(3, JDBCType.TIMESTAMP)
     *      .executeAndGetOutParameters();
     * String out2 = result.getOutParamValue(2);
     * java.sql.Timestamp out3 = result.getOutParamValue(3);
     * }</pre>
     *
     * @param parameterIndex the index of the parameter (starts from 1, not 0)
     * @param sqlType the SQL type from {@link java.sql.JDBCType} or vendor-specific implementation. Must not be {@code null}
     *        and must return a non-null vendor type number.
     * @return this CallableQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code parameterIndex} is not greater than 0 (1-based), {@code sqlType} is {@code null},
     *         or {@code sqlType.getVendorTypeNumber()} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if the driver rejects {@code parameterIndex} (for example, it does not correspond to a parameter marker in the call)
     *         or {@code sqlType}, the statement is closed, or the driver fails to register the OUT parameter
     * @see java.sql.CallableStatement#registerOutParameter(int, java.sql.SQLType)
     * @see java.sql.JDBCType
     */
    public CallableQuery registerOutParameter(final int parameterIndex, final SQLType sqlType)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgPositive(parameterIndex, cs.parameterIndex);
        final int vendorTypeNumber = getVendorTypeNumber(sqlType);

        stmt.registerOutParameter(parameterIndex, sqlType);

        addOrReplaceOutParam(new Jdbc.OutParam(parameterIndex, null, vendorTypeNumber, null, -1));

        return this;
    }

    /**
     * Registers a parameter as an OUT parameter using {@link SQLType} with scale specification.
     * This method combines the type safety of SQLType with scale control for numeric types.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Jdbc.OutParamResult outParams = query.registerOutParameter(1, JDBCType.DECIMAL, 2)  // For money
     *      .registerOutParameter(2, JDBCType.NUMERIC, 4)  // For precise calculations
     *      .executeAndGetOutParameters();
     * BigDecimal amount = outParams.getOutParamValue(1);
     * }</pre>
     *
     * @param parameterIndex the index of the parameter (starts from 1, not 0)
     * @param sqlType the SQL type from {@link java.sql.JDBCType} or vendor-specific implementation. Must not be {@code null}
     *        and must return a non-null vendor type number.
     * @param scale the number of digits to the right of the decimal point
     * @return this CallableQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code parameterIndex} is not greater than 0 (1-based), {@code sqlType} is {@code null},
     *         or {@code sqlType.getVendorTypeNumber()} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if the driver rejects {@code parameterIndex} (for example, it does not correspond to a parameter marker in the call)
     *         or {@code sqlType}, the statement is closed, or the driver fails to register the OUT parameter
     * @see java.sql.CallableStatement#registerOutParameter(int, java.sql.SQLType, int)
     * @see java.sql.JDBCType#DECIMAL
     * @see java.sql.JDBCType#NUMERIC
     */
    public CallableQuery registerOutParameter(final int parameterIndex, final SQLType sqlType, final int scale)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgPositive(parameterIndex, cs.parameterIndex);
        final int vendorTypeNumber = getVendorTypeNumber(sqlType);

        stmt.registerOutParameter(parameterIndex, sqlType, scale);

        addOrReplaceOutParam(new Jdbc.OutParam(parameterIndex, null, vendorTypeNumber, null, scale));

        return this;
    }

    /**
     * Registers a parameter as an OUT parameter using {@link SQLType} with a user-defined type name.
     * This method provides type-safe registration for complex or vendor-specific SQL types.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Jdbc.OutParamResult outParams = query.registerOutParameter(1, JDBCType.STRUCT, "SCHEMA.CUSTOM_TYPE")
     *      .registerOutParameter(2, JDBCType.ARRAY, "VARCHAR_ARRAY")
     *      .executeAndGetOutParameters();
     * Object customStruct = outParams.getOutParamValue(1);
     * }</pre>
     *
     * @param parameterIndex the index of the parameter (starts from 1, not 0)
     * @param sqlType the SQL type from {@link java.sql.JDBCType} or vendor-specific implementation. Must not be {@code null}
     *        and must return a non-null vendor type number.
     * @param typeName the fully-qualified SQL type name
     * @return this CallableQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code parameterIndex} is not greater than 0 (1-based), {@code sqlType} is {@code null},
     *         or {@code sqlType.getVendorTypeNumber()} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if the driver rejects {@code parameterIndex} (for example, it does not correspond to a parameter marker in the call)
     *         or {@code sqlType}, the statement is closed, or the driver fails to register the OUT parameter
     * @see java.sql.CallableStatement#registerOutParameter(int, java.sql.SQLType, String)
     * @see java.sql.JDBCType#STRUCT
     * @see java.sql.JDBCType#ARRAY
     */
    public CallableQuery registerOutParameter(final int parameterIndex, final SQLType sqlType, final String typeName)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgPositive(parameterIndex, cs.parameterIndex);
        final int vendorTypeNumber = getVendorTypeNumber(sqlType);

        stmt.registerOutParameter(parameterIndex, sqlType, typeName);

        addOrReplaceOutParam(new Jdbc.OutParam(parameterIndex, null, vendorTypeNumber, typeName, -1));

        return this;
    }

    /**
     * Registers a named parameter as an OUT parameter using the JDBC 4.2 {@link SQLType} interface.
     * This method combines the readability of named parameters with type-safe SQL type specification.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Jdbc.OutParamResult outParams = query.setString("inputParam", "value")
     *      .registerOutParameter("resultCode", JDBCType.INTEGER)
     *      .registerOutParameter("message", JDBCType.VARCHAR)
     *      .executeAndGetOutParameters();
     * Integer resultCode = outParams.getOutParamValue("resultCode");
     * }</pre>
     *
     * @param parameterName the name of the parameter as defined in the stored procedure
     * @param sqlType the SQL type from {@link java.sql.JDBCType} or vendor-specific implementation. Must not be {@code null}
     *        and must return a non-null vendor type number.
     * @return this CallableQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code parameterName} is {@code null} or blank, {@code sqlType} is {@code null},
     *         or {@code sqlType.getVendorTypeNumber()} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure)
     *         or {@code sqlType}, the statement is closed, or the driver fails to register the OUT parameter
     * @see java.sql.CallableStatement#registerOutParameter(String, java.sql.SQLType)
     * @see java.sql.JDBCType
     */
    public CallableQuery registerOutParameter(final String parameterName, final SQLType sqlType)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgument(Strings.isNotBlank(parameterName), "'parameterName' can't be null or blank");

        final int vendorTypeNumber = getVendorTypeNumber(sqlType);

        stmt.registerOutParameter(parameterName, sqlType);

        addOrReplaceOutParam(new Jdbc.OutParam(-1, parameterName, vendorTypeNumber, null, -1));

        return this;
    }

    /**
     * Registers a named parameter as an OUT parameter using {@link SQLType} with scale specification.
     * This method is ideal for numeric types that require both name-based access and precision control.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Jdbc.OutParamResult outParams = query.setInt("orderId", 12345)
     *      .registerOutParameter("totalAmount", JDBCType.DECIMAL, 2)
     *      .registerOutParameter("taxRate", JDBCType.NUMERIC, 4)
     *      .executeAndGetOutParameters();
     * BigDecimal totalAmount = outParams.getOutParamValue("totalAmount");
     * }</pre>
     *
     * @param parameterName the name of the parameter as defined in the stored procedure
     * @param sqlType the SQL type from {@link java.sql.JDBCType} or vendor-specific implementation. Must not be {@code null}
     *        and must return a non-null vendor type number.
     * @param scale the number of digits to the right of the decimal point
     * @return this CallableQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code parameterName} is {@code null} or blank, {@code sqlType} is {@code null},
     *         or {@code sqlType.getVendorTypeNumber()} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure)
     *         or {@code sqlType}, the statement is closed, or the driver fails to register the OUT parameter
     * @see java.sql.CallableStatement#registerOutParameter(String, java.sql.SQLType, int)
     * @see java.sql.JDBCType#DECIMAL
     */
    public CallableQuery registerOutParameter(final String parameterName, final SQLType sqlType, final int scale)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgument(Strings.isNotBlank(parameterName), "'parameterName' can't be null or blank");

        final int vendorTypeNumber = getVendorTypeNumber(sqlType);

        stmt.registerOutParameter(parameterName, sqlType, scale);

        addOrReplaceOutParam(new Jdbc.OutParam(-1, parameterName, vendorTypeNumber, null, scale));

        return this;
    }

    /**
     * Registers a named parameter as an OUT parameter using {@link SQLType} with a user-defined type name.
     * This method provides the most flexible parameter registration, combining named parameters,
     * type-safe SQL types, and custom type names.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Jdbc.OutParamResult outParams = query.setInt("customerId", 100)
     *      .registerOutParameter("customerData", JDBCType.STRUCT, "CUSTOMER_TYPE")
     *      .registerOutParameter("orderHistory", JDBCType.ARRAY, "ORDER_ARRAY")
     *      .executeAndGetOutParameters();
     * Object customerData = outParams.getOutParamValue("customerData");
     * }</pre>
     *
     * @param parameterName the name of the parameter as defined in the stored procedure
     * @param sqlType the SQL type from {@link java.sql.JDBCType} or vendor-specific implementation. Must not be {@code null}
     *        and must return a non-null vendor type number.
     * @param typeName the fully-qualified SQL type name
     * @return this CallableQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code parameterName} is {@code null} or blank, {@code sqlType} is {@code null},
     *         or {@code sqlType.getVendorTypeNumber()} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if the driver rejects {@code parameterName} (for example, it is not a parameter of the procedure)
     *         or {@code sqlType}, the statement is closed, or the driver fails to register the OUT parameter
     * @see java.sql.CallableStatement#registerOutParameter(String, java.sql.SQLType, String)
     * @see java.sql.JDBCType#STRUCT
     */
    public CallableQuery registerOutParameter(final String parameterName, final SQLType sqlType, final String typeName)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgument(Strings.isNotBlank(parameterName), "'parameterName' can't be null or blank");

        final int vendorTypeNumber = getVendorTypeNumber(sqlType);

        stmt.registerOutParameter(parameterName, sqlType, typeName);

        addOrReplaceOutParam(new Jdbc.OutParam(-1, parameterName, vendorTypeNumber, typeName, -1));

        return this;
    }

    /**
     * Registers multiple OUT parameters using a functional interface approach.
     * This method allows for more complex registration logic and is useful when you need
     * to register multiple parameters based on dynamic conditions.
     *
     * <p>The provided {@link Jdbc.ParametersSetter} receives this CallableQuery instance,
     * allowing it to call multiple {@code registerOutParameter} methods. If an exception
     * occurs during registration, the statement is automatically closed.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Jdbc.OutParamResult outParams = query.registerOutParameters(q -> {
     *     q.registerOutParameter(1, Types.INTEGER);
     *     q.registerOutParameter(2, Types.VARCHAR);
     *     if (includeDetails) {
     *         q.registerOutParameter(3, Types.CLOB);
     *     }
     * }).executeAndGetOutParameters();
     * }</pre>
     *
     * @param registrar the {@link Jdbc.ParametersSetter} that will register the OUT parameters.
     *                 Must not be {@code null}.
     * @return this CallableQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code registrar} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if {@code registrar} throws {@code SQLException}, for example because the driver fails to register an
     *         OUT parameter; this query is closed before the exception is rethrown
     */
    public CallableQuery registerOutParameters(final Jdbc.ParametersSetter<? super CallableQuery> registrar)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(registrar, cs.registrar);

        try {
            registrar.accept(this);
        } catch (final Throwable e) { // NOSONAR - also close on an undeclared checked exception (Kotlin, sneaky throw)
            closeSuppressingFailure(e);
            throw e;
        }

        return this;
    }

    /**
     * Registers multiple OUT parameters using a bi-functional interface and an additional context object.
     * This method provides flexibility for dynamic registration of OUT parameters where the
     * registration logic depends on external data or configuration provided by the {@code parameter} object.
     *
     * <p>The {@link Jdbc.BiParametersSetter} receives both this {@code CallableQuery} instance
     * (allowing it to call methods like {@code registerOutParameter()}) and the supplied {@code parameter}
     * (providing context for dynamic logic).
     * If an exception occurs during registration, the statement is automatically closed.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * record ReportConfig(boolean includeTotal, boolean includeAvg) {
     * }
     *
     * ReportConfig config = new ReportConfig(true, false);
     *
     * Jdbc.OutParamResult outParams = query.registerOutParameters(config, (q, cfg) -> {
     *     int paramIndex = 1;
     *     q.registerOutParameter(paramIndex++, Types.VARCHAR);   // always return a status message
     *
     *     if (cfg.includeTotal()) {
     *         q.registerOutParameter(paramIndex++, Types.DECIMAL);
     *     }
     *     if (cfg.includeAvg()) {
     *         q.registerOutParameter(paramIndex++, Types.DECIMAL, 2);
     *     }
     * }).executeAndGetOutParameters();
     * }</pre>
     *
     * @param <T> the type of the additional parameter object.
     * @param parameter the context object to be passed to the {@code BiParametersSetter}.
     * @param registrar the {@link Jdbc.BiParametersSetter} that defines the registration logic. Must not be {@code null}.
     * @return this CallableQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code registrar} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if {@code registrar} throws {@code SQLException}, for example because the driver fails to register an OUT
     *         parameter; this query is closed before the exception is rethrown
     */
    public <T> CallableQuery registerOutParameters(final T parameter, final Jdbc.BiParametersSetter<? super CallableQuery, ? super T> registrar)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(registrar, cs.registrar);

        try {
            registrar.accept(this, parameter);
        } catch (final Throwable e) { // NOSONAR - also close on an undeclared checked exception (Kotlin, sneaky throw)
            closeSuppressingFailure(e);
            throw e;
        }

        return this;
    }

    /**
     * Adds (or replaces) an OUT parameter in the internal tracking list. If an entry
     * already exists with the same parameter index (when {@code outParameter} is
     * index-based) or parameter name (when name-based), it is replaced; otherwise
     * the new entry is appended. This is an internal helper used by all of the
     * public {@code registerOutParameter} methods.
     *
     * @param outParameter the OUT parameter metadata to track
     */
    private void addOrReplaceOutParam(final Jdbc.OutParam outParameter) {
        if (outParams == null) {
            outParams = new ArrayList<>();
        }

        final boolean byIndex = outParameter.parameterIndex() > 0;

        for (int i = 0, size = outParams.size(); i < size; i++) {
            final Jdbc.OutParam existingOutParam = outParams.get(i);

            if (byIndex ? existingOutParam.parameterIndex() == outParameter.parameterIndex()
                    : N.equals(existingOutParam.parameterName(), outParameter.parameterName())) {
                outParams.set(i, outParameter);
                return;
            }
        }

        outParams.add(outParameter);
    }

    /**
     * Clears the current parameter values of the underlying {@link CallableStatement} immediately
     * and removes any OUT parameters registered on this query.
     *
     * <p>Because JDBC {@link CallableStatement#clearParameters()} clears or invalidates OUT-parameter
     * registrations on many drivers, this method also clears this query's tracked OUT parameters upon
     * success so stale registrations are not read on subsequent executions. Re-register any required
     * OUT parameters before executing the stored procedure again.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.setInt(1, 100)
     *      .registerOutParameter(2, Types.VARCHAR);
     * // Discard current bindings and OUT-parameter registrations before rebinding
     * query.clearParameters()
     *      .setInt(1, 200)
     *      .registerOutParameter(2, Types.INTEGER);
     * }</pre>
     *
     * @return this CallableQuery instance for method chaining
     * @throws IllegalStateException if this query has already been closed
     * @throws SQLException if the driver fails to clear the statement's parameters; this query is closed before
     *         the exception is rethrown
     * @see CallableStatement#clearParameters()
     */
    @Beta
    @Override
    public CallableQuery clearParameters() throws IllegalStateException, SQLException {
        super.clearParameters();

        // WHY: JDBC CallableStatement.clearParameters() clears or invalidates registered OUT parameters on
        // many drivers, so outParams must not retain stale registrations after clearing parameters.
        if (outParams != null) {
            outParams.clear();
        }

        return this;
    }

    /**
     * Executes the underlying stored procedure and returns the first {@link ResultSet} it produces, skipping
     * any update counts that come before it.
     *
     * <p>Stored procedures may return any mix of result sets and update counts; this method walks the
     * results in order (via {@link CallableStatement#getMoreResults()} and {@link CallableStatement#getUpdateCount()})
     * and returns the first {@code ResultSet} encountered. It returns an empty, read-only {@code ResultSet} if no result set
     * is ever produced. That fallback reports zero columns and no rows; as with a driver result set whose cursor is not on
     * a row, column getters and row-update operations throw {@link SQLException}.
     *
     * <p>If {@link #setFetchDirection(FetchDirection)} was not previously called on this query, execution requests
     * {@link ResultSet#FETCH_FORWARD}. A driver that does not support this optional hint can still execute the procedure.</p>
     *
     * <p>Closing the returned driver result set can do more than close it. For a reusable query
     * ({@code closeAfterExecution(false)}), its {@code close()} then reads and discards the statement's remaining results and
     * throws what it meets (for example an error the procedure raised after its first result). With MySQL Connector/J
     * streaming, its {@code close()} reads the unread rows and the remaining results to their end instead of closing the
     * streamed result directly. If looking up the first result set fails, the remaining results of a reusable statement or
     * a Connector/J stream are still discarded, with a cleanup failure suppressed on the lookup failure.</p>
     *
     * @return the first {@link ResultSet} produced by the procedure, or an empty {@code ResultSet} if the procedure
     *         did not return one
     * @throws SQLException if a supported fetch direction operation fails, or if executing the stored procedure
     *         or advancing through its results fails
     */
    @Override
    protected ResultSet executeQuery() throws SQLException {
        final ResultSet rs = executeQueryOrNull();

        return rs == null ? emptyResultSet(stmt) : rs;
    }

    @Override
    ObjIteratorEx<ResultSet> executeForResultSets() throws SQLException {
        setForwardFetchDirectionIfUnset();
        // As in executeQueryOrNull, a driver may report a result set but return null from getResultSet().
        // Even with an update count of -1, later results and OUT parameters can still follow that claim.
        return JdbcUtil.iterateAllResultSets(stmt, executeStatement(), true);
    }

    /**
     * Executes the stored procedure and returns the first {@link ResultSet} it produces, skipping any
     * preceding update counts, or {@code null} if no result set is ever produced. Unlike
     * {@link #executeQuery()}, no empty fallback is created. If no fetch direction was set on this
     * query, execution requests {@link ResultSet#FETCH_FORWARD} when the driver supports it.
     *
     * @return the first {@code ResultSet} produced by the procedure, or {@code null} if none
     * @throws SQLException if a supported fetch direction operation fails, or if executing the stored procedure
     *         or advancing through its results fails
     * @see #executeQuery()
     */
    private ResultSet executeQueryOrNull() throws SQLException {
        setForwardFetchDirectionIfUnset();

        boolean ret = executeStatement();

        while (true) {
            if (ret) {
                final ResultSet currentRs = JdbcUtil.claimCurrentResult(stmt, !isCloseAfterExecution, false);

                if (currentRs != null) {
                    try {
                        return wrapFirstResultSet(currentRs);
                    } catch (final Throwable failure) { // NOSONAR - the streaming probe or its diagnostic can fail before ownership transfers
                        closeFirstResultSet(currentRs, failure);
                        throw failure;
                    }
                }
                // Some drivers have been observed to claim a ResultSet while returning null from
                // getResultSet(). Treat the claim as stale and keep advancing rather than losing a
                // valid later ResultSet.
            } else if (!JdbcUtil.hasUpdateCount(stmt, !isCloseAfterExecution, false)) {
                return null;
            }

            ret = JdbcUtil.advanceToNextResult(stmt, !isCloseAfterExecution);
        }
    }

    /**
     * Wraps the first non-null {@link ResultSet} returned by {@link #executeQueryOrNull()} so its close
     * handles MySQL Connector/J streaming multi-result calls (draining unread rows and remaining streamed
     * results before closing the final streamed result) and drains trailing buffered results when this
     * query is retained for reuse ({@code closeAfterExecution == false}).
     */
    private ResultSet wrapFirstResultSet(final ResultSet currentRs) {
        if (JdbcUtil.usesMySqlStreamingResults(stmt, logger)) {
            return ResultSetProxy.wrapStreaming(currentRs, current -> {
                // WHY isStatementKnownClosed(): a driver or pool proxy whose isClosed() throws must not make closing the
                // result set fail; the remaining results are then read as for an open statement. WHY !isClosed first: a query
                // closed before its result set (closing its statement) has nothing left to read, whatever isClosed() reports.
                if (!isClosed && !isStatementKnownClosed()) {
                    JdbcUtil.discardRemainingResults(stmt, true, current);
                }
            });
        }

        if (!isCloseAfterExecution) {
            return ResultSetProxy.wrap(currentRs, false, () -> closeFirstResultSet(currentRs, null));
        }

        return ResultSetProxy.wrap(currentRs);
    }

    /** Releases a buffered result or a cursor that could not be wrapped for delivery. */
    private void closeFirstResultSet(final ResultSet current, final Throwable primary) throws SQLException {
        Throwable failure = primary;
        try {
            current.close();
        } catch (final Throwable closeFailure) { // NOSONAR - drain a reusable statement even after a failed close
            failure = JdbcFailures.mergePreservingVmError(failure, closeFailure);
        } finally {
            discardRemainingResultsIfStatementWillBeReused(failure);
        }

        if (failure != primary) {
            throw JdbcFailures.rethrow(failure);
        }
    }

    /**
     * Creates an empty, read-only {@link ResultSet} placeholder for procedures that return no result set.
     * The returned instance reports zero columns and no rows, behaves as {@code TYPE_FORWARD_ONLY} /
     * {@code CONCUR_READ_ONLY}, and throws {@link SQLException} from column getters and row-update
     * operations.
     *
     * @param producingStatement the statement reported by {@link ResultSet#getStatement()}
     * @return an empty, read-only {@code ResultSet}; never {@code null}
     */
    private static ResultSet emptyResultSet(final CallableStatement producingStatement) {
        return (ResultSet) Proxy.newProxyInstance(CallableQuery.class.getClassLoader(), new Class<?>[] { ResultSet.class },
                new EmptyResultSetHandler(producingStatement));
    }

    private static final class EmptyResultSetHandler implements InvocationHandler {
        // Held here, not in CallableQuery, so that the proxy is created only once a procedure needs an empty cursor.
        private static final ResultSetMetaData EMPTY_RESULT_SET_METADATA = (ResultSetMetaData) Proxy.newProxyInstance(CallableQuery.class.getClassLoader(),
                new Class<?>[] { ResultSetMetaData.class }, (proxy, method, args) -> method.getName().equals("getColumnCount") ? 0
                        : invokeCommonMethod(proxy, method.getName(), args, "Empty ResultSet metadata has no columns"));

        // null once this result set is closed, so that a retained one does not keep the statement reachable.
        // Volatile: another thread may close the result set.
        private volatile CallableStatement producingStatement;

        EmptyResultSetHandler(final CallableStatement producingStatement) {
            this.producingStatement = producingStatement;
        }

        @Override
        public Object invoke(final Object proxy, final Method method, final Object[] args) throws Throwable {
            final String methodName = method.getName();
            // Read once: after a separate closed check, getStatement() could return the null left by a concurrent close().
            final CallableStatement statement = producingStatement;

            switch (methodName) {
                case "close":
                    producingStatement = null;
                    return null;
                case "isClosed":
                    return statement == null;
                case "unwrap", "isWrapperFor", "toString", "hashCode", "equals":
                    return invokeCommonMethod(proxy, methodName, args, "The stored procedure did not return a ResultSet");
                default:
                    break;
            }

            if (statement == null) {
                throw new SQLException("ResultSet is closed");
            }

            return switch (methodName) {
                case "getStatement" -> statement;
                case "next", "isBeforeFirst", "isAfterLast", "isFirst", "isLast", "rowUpdated", "rowInserted", "rowDeleted" -> false;
                case "getMetaData" -> EMPTY_RESULT_SET_METADATA;
                case "getWarnings", "clearWarnings" -> null;
                case "getType" -> ResultSet.TYPE_FORWARD_ONLY;
                case "getConcurrency" -> ResultSet.CONCUR_READ_ONLY;
                case "getHoldability" -> ResultSet.CLOSE_CURSORS_AT_COMMIT;
                case "getFetchDirection" -> ResultSet.FETCH_FORWARD;
                case "getFetchSize", "getRow" -> 0;
                default -> throw new SQLException("The stored procedure did not return a ResultSet");
            };
        }

        /**
         * Answers the {@link java.sql.Wrapper} and {@code Object} methods for the empty result set and its metadata, and
         * rejects every other method.
         *
         * @param proxy the proxy instance the method was invoked on
         * @param methodName the name of the invoked method
         * @param args the invocation arguments, or {@code null} if the method takes none
         * @param message the result of {@code toString}, and the detail message of the exception for a rejected method
         * @return the result of the method
         * @throws SQLException if the method is not supported, or {@code unwrap} is asked for a type that the proxy does not implement
         */
        private static Object invokeCommonMethod(final Object proxy, final String methodName, final Object[] args, final String message) throws SQLException {
            switch (methodName) {
                case "toString":
                    return message;
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                case "isWrapperFor":
                    return args[0] instanceof final Class<?> cls && cls.isInstance(proxy);
                case "unwrap":
                    if (args[0] instanceof final Class<?> cls && cls.isInstance(proxy)) {
                        return proxy;
                    }

                    throw new SQLException("Not a wrapper for " + args[0]);
                default:
                    throw new SQLException(message);
            }
        }
    }

    /**
     * Returns the vendor type number of the given {@link SQLType}.
     *
     * @param sqlType the SQL type; must not be {@code null} and must return a non-null vendor type number
     * @return the vendor type number of {@code sqlType}
     * @throws IllegalArgumentException if {@code sqlType} is {@code null} or its vendor type number is {@code null}
     */
    private int getVendorTypeNumber(final SQLType sqlType) throws IllegalArgumentException {
        checkArgNotNull(sqlType, cs.sqlType);

        final Integer vendorTypeNumber;
        try {
            // A vendor implementation can fail during validation. Release the statement just as for a
            // missing type number, preserving the lookup failure if a close handler also fails.
            vendorTypeNumber = sqlType.getVendorTypeNumber();
        } catch (final Throwable failure) { // NOSONAR - vendor code can throw undeclared checked exceptions
            closeSuppressingFailure(failure);
            throw failure;
        }

        checkArgument(vendorTypeNumber != null, "The vendor type number of sqlType must not be null");

        return vendorTypeNumber;
    }

    /**
     * Executes the stored procedure and applies the provided function to the executed CallableStatement.
     * This method provides direct access to the CallableStatement after execution, allowing for
     * custom result processing logic.
     *
     * <p>The statement will be closed after the function is applied unless
     * {@link #closeAfterExecution(boolean)} has been called with {@code false}.</p>
     *
     * <p>Unlike {@link #execute()} and {@link #executeAndGetOutParameters()}, automatic closing does not first read the
     * results that {@code func} left unread. With MySQL Connector/J streaming results, read each result to its end
     * and let {@code getMoreResults()} close it as it advances. Do not close intermediate result sets yourself.
     * Consume all results and update counts before returning so the connection can execute another statement.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String result = query.registerOutParameter(1, Types.VARCHAR).executeThenApply(stmt -> {
     *     // Consume all results and update counts before reading OUT parameters.
     *     // Call getResultSet() and getUpdateCount() at most once per result.
     *     ResultSet rs = stmt.getResultSet();
     *     while (rs != null || stmt.getUpdateCount() != -1) {
     *         if (rs != null) {
     *             while (rs.next()) {
     *                 // Discard this row.
     *             }
     *         }
     *         rs = stmt.getMoreResults() ? stmt.getResultSet() : null; // also closes the current result
     *     }
     *     return stmt.getString(1);
     * });
     * }</pre>
     *
     * @param <R> the type of the result returned by the function
     * @param func the function to apply to the executed CallableStatement. Must not be {@code null}.
     * @return the result of applying the function
     * @throws IllegalStateException if this CallableQuery is closed
     * @throws IllegalArgumentException if {@code func} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure fails, or {@code func} throws {@code SQLException}
     * @see JdbcUtil#getOutParameters(CallableStatement, List)
     * @see JdbcUtil#streamAllResultSets(Statement, Jdbc.ResultExtractor)
     * @see JdbcUtil#streamAllResultSets(Statement, Jdbc.BiResultExtractor)
     */
    @Override
    public <R> R executeThenApply(final Throwables.Function<? super CallableStatement, ? extends R, SQLException> func) //NOSONAR
            throws IllegalStateException, IllegalArgumentException, SQLException {
        return super.executeThenApply(func);
    }

    /**
     * Executes the stored procedure and applies the provided bi-function to the executed CallableStatement
     * and a boolean indicating whether the first result is a ResultSet.
     *
     * <p>This method provides more detailed control over result processing by indicating the type
     * of the first result returned by the stored procedure. The statement and its results must be consumed inside
     * {@code func}, as described for {@link #executeThenApply(Throwables.Function)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Returns the rows of the first result set, or the first update count, and discards the other results.
     * Object result = query.executeThenApply((stmt, isResultSet) -> {
     *     Object first = null;
     *     boolean hasRows = isResultSet;
     *     int updateCount = hasRows ? -1 : stmt.getUpdateCount();
     *     while (hasRows || updateCount != -1) {
     *         if (hasRows) {
     *             ResultSet rs = stmt.getResultSet();
     *             List<Object> rows = new ArrayList<>();
     *             while (rs.next()) {   // read to the end; getMoreResults() closes it
     *                 rows.add(rs.getObject(1));
     *             }
     *             if (first == null) {
     *                 first = rows;
     *             }
     *         } else if (first == null) {
     *             first = updateCount;
     *         }
     *         hasRows = stmt.getMoreResults();
     *         updateCount = hasRows ? -1 : stmt.getUpdateCount();
     *     }
     *     return first;
     * });
     * }</pre>
     *
     * @param <R> the type of the result returned by the function
     * @param func the bi-function to apply. The first parameter is the executed CallableStatement,
     *               the second parameter is {@code true} if the first result is a ResultSet, {@code false} otherwise.
     *               Must not be {@code null}.
     * @return the result of applying the bi-function
     * @throws IllegalStateException if this CallableQuery is closed
     * @throws IllegalArgumentException if {@code func} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure fails, or {@code func} throws {@code SQLException}
     * @see JdbcUtil#getOutParameters(CallableStatement, List)
     * @see JdbcUtil#streamAllResultSets(Statement, Jdbc.ResultExtractor)
     */
    @Override
    public <R> R executeThenApply(final Throwables.BiFunction<? super CallableStatement, Boolean, ? extends R, SQLException> func) //NOSONAR
            throws IllegalStateException, IllegalArgumentException, SQLException {
        return super.executeThenApply(func);
    }

    /**
     * Executes the stored procedure and applies the provided tri-function to process the results
     * with full access to the CallableStatement, OUT parameters, and result type information.
     *
     * <p>This method provides the most comprehensive access to stored procedure results, including
     * the executed statement, registered OUT parameters, and information about the first result type. The statement and
     * its results must be consumed inside {@code func}, as described for {@link #executeThenApply(Throwables.Function)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, Object> results = query.executeThenApply(
     *     (stmt, outParams, isResultSet) -> {
     *         Map<String, Object> map = new HashMap<>();
     *
     *         // Consume result sets first: some drivers finalize OUT parameter
     *         // values only after all results have been processed.
     *         List<List<Object>> resultSets = new ArrayList<>();
     *         boolean hasResultSet = isResultSet;
     *         while (true) {
     *             if (hasResultSet) {
     *                 List<Object> rows = new ArrayList<>();
     *                 ResultSet rs = stmt.getResultSet();
     *                 while (rs.next()) {   // read to the end; getMoreResults() closes it
     *                     rows.add(rs.getObject(1));
     *                 }
     *                 resultSets.add(rows);
     *             } else if (stmt.getUpdateCount() == -1) {
     *                 break;
     *             }
     *             hasResultSet = stmt.getMoreResults(java.sql.Statement.CLOSE_CURRENT_RESULT);
     *         }
     *         map.put("resultSets", resultSets);
     *
     *         // Then read OUT parameters
     *         for (Jdbc.OutParam param : outParams) {
     *             if (param.parameterName() != null) {
     *                 map.put(param.parameterName(),
     *                         stmt.getObject(param.parameterName()));
     *             }
     *         }
     *
     *         return map;
     *     }
     * );
     * }</pre>
     *
     * @param <R> the type of the result returned by the function
     * @param func the tri-function to apply. Parameters are:
     *               1. The executed CallableStatement
     *               2. List of registered OUT parameters (never {@code null}; empty if none were registered)
     *               3. Boolean indicating if the first result is a ResultSet.
     *               Must not be {@code null}.
     * @return the result of applying the tri-function
     * @throws IllegalStateException if this CallableQuery is closed
     * @throws IllegalArgumentException if {@code func} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure fails, or {@code func} throws {@code SQLException}
     * @see Jdbc.OutParam
     * @see JdbcUtil#getOutParameters(CallableStatement, List)
     */
    public <R> R executeThenApply(final Throwables.TriFunction<? super CallableStatement, List<Jdbc.OutParam>, Boolean, ? extends R, SQLException> func)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(func, cs.func);

        return executeAndClose(() -> {
            final boolean isFirstResultSet = executeStatement();
            final List<Jdbc.OutParam> outParamsToUse = copyOutParams();

            return func.apply(stmt, outParamsToUse, isFirstResultSet);
        });
    }

    /**
     * Executes the stored procedure and applies the provided consumer to the executed CallableStatement.
     * This method is useful when you need to perform side effects with the statement but don't need
     * to return a value. The statement and its results must be consumed inside {@code consumer}, as described for
     * {@link #executeThenApply(Throwables.Function)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.executeThenAccept(stmt -> {
     *     // Log execution details
     *     logger.info("Warnings: " + stmt.getWarnings());
     *
     *     // Process multiple result sets. Note: getMoreResults() returning false only means the next
     *     // result is not a ResultSet — keep going until getUpdateCount() is also -1, so ResultSets
     *     // interleaved with update counts are not skipped. Call getResultSet() at most once per result.
     *     ResultSet rs = stmt.getResultSet();
     *
     *     while (rs != null || stmt.getUpdateCount() != -1) {
     *         if (rs != null) {
     *             while (rs.next()) {   // read to the end; getMoreResults() closes it
     *                 System.out.println(rs.getObject(1));
     *             }
     *         }
     *         rs = stmt.getMoreResults(java.sql.Statement.CLOSE_CURRENT_RESULT)
     *                 ? stmt.getResultSet()
     *                 : null;
     *     }
     * });
     * }</pre>
     *
     * @param consumer the consumer to apply to the executed CallableStatement. Must not be {@code null}.
     * @throws IllegalStateException if this CallableQuery is closed
     * @throws IllegalArgumentException if {@code consumer} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure fails, or {@code consumer} throws {@code SQLException}
     * @see JdbcUtil#getOutParameters(CallableStatement, List)
     * @see JdbcUtil#streamAllResultSets(Statement, Jdbc.ResultExtractor)
     */
    @Override
    public void executeThenAccept(final Throwables.Consumer<? super CallableStatement, SQLException> consumer) //NOSONAR
            throws IllegalStateException, IllegalArgumentException, SQLException {
        super.executeThenAccept(consumer);
    }

    /**
     * Executes the stored procedure and applies the provided bi-consumer to the executed CallableStatement
     * and a boolean indicating the result type.
     *
     * <p>This method is similar to {@link #executeThenApply(Throwables.BiFunction)} but is used
     * for side effects rather than returning a value. The statement and its results must be consumed inside
     * {@code consumer}, as described for {@link #executeThenApply(Throwables.Function)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.executeThenAccept((stmt, isResultSet) -> {
     *     boolean hasRows = isResultSet;
     *     int updateCount = hasRows ? -1 : stmt.getUpdateCount();   // at most once per result
     *     while (hasRows || updateCount != -1) {
     *         if (hasRows) {
     *             ResultSet rs = stmt.getResultSet();
     *             while (rs.next()) {
     *                 System.out.println(rs.getString(1));
     *             }
     *         } else {
     *             System.out.println("Updated rows: " + updateCount);
     *         }
     *         hasRows = stmt.getMoreResults();
     *         updateCount = hasRows ? -1 : stmt.getUpdateCount();
     *     }
     * });
     * }</pre>
     *
     * @param consumer the bi-consumer to apply. The first parameter is the executed CallableStatement,
     *                 the second parameter is {@code true} if the first result is a ResultSet.
     *                 Must not be {@code null}.
     * @throws IllegalStateException if this CallableQuery is closed
     * @throws IllegalArgumentException if {@code consumer} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure fails, or {@code consumer} throws {@code SQLException}
     * @see JdbcUtil#getOutParameters(CallableStatement, List)
     */
    @Override
    public void executeThenAccept(final Throwables.BiConsumer<? super CallableStatement, Boolean, SQLException> consumer) //NOSONAR
            throws IllegalStateException, IllegalArgumentException, SQLException {
        super.executeThenAccept(consumer);
    }

    /**
     * Executes the stored procedure and applies the provided tri-consumer for processing with
     * full access to all execution results.
     *
     * <p>This method provides comprehensive access to the execution results for side-effect
     * operations without returning a value. The statement and its results must be consumed inside
     * {@code consumer}, as described for {@link #executeThenApply(Throwables.Function)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * query.executeThenAccept((stmt, outParams, isResultSet) -> {
     *     // Consume result sets first: some drivers finalize OUT parameter
     *     // values only after all results have been processed.
     *     boolean hasResultSet = isResultSet;
     *     while (true) {
     *         if (hasResultSet) {
     *             ResultSet rs = stmt.getResultSet();
     *             while (rs.next()) {   // read to the end; getMoreResults() closes it
     *                 System.out.println(rs.getObject(1));
     *             }
     *         } else if (stmt.getUpdateCount() == -1) {
     *             break;
     *         }
     *         hasResultSet = stmt.getMoreResults(java.sql.Statement.CLOSE_CURRENT_RESULT);
     *     }
     *
     *     // Then log OUT parameters
     *     for (Jdbc.OutParam param : outParams) {
     *         if (param.parameterName() != null) {
     *             logger.info(param.parameterName() + ": " +
     *                        stmt.getObject(param.parameterName()));
     *         }
     *     }
     * });
     * }</pre>
     *
     * @param consumer the tri-consumer to apply. Parameters are:
     *                 1. The executed CallableStatement
     *                 2. List of registered OUT parameters (never {@code null}; empty if none were registered)
     *                 3. Boolean indicating if the first result is a ResultSet.
     *                 Must not be {@code null}.
     * @throws IllegalStateException if this CallableQuery is closed
     * @throws IllegalArgumentException if {@code consumer} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure fails, or {@code consumer} throws {@code SQLException}
     * @see Jdbc.OutParam
     */
    public void executeThenAccept(final Throwables.TriConsumer<? super CallableStatement, List<Jdbc.OutParam>, Boolean, SQLException> consumer)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(consumer, cs.consumer);

        executeAndClose(() -> {
            final boolean isFirstResultSet = executeStatement();
            final List<Jdbc.OutParam> outParamsToUse = copyOutParams();

            consumer.accept(stmt, outParamsToUse, isFirstResultSet);
        });
    }

    /**
     * Returns a defensive copy of the registered OUT parameters for handover to a callback, so later
     * registration calls on this query cannot mutate the list the callback sees.
     *
     * @return a list snapshot containing the immutable registered {@link Jdbc.OutParam}s (never {@code null};
     *         empty if none were registered)
     */
    private List<Jdbc.OutParam> copyOutParams() {
        if (N.isEmpty(outParams)) {
            return N.emptyList();
        }

        // OutParam records contain only immutable values; isolate the callback's list without
        // reallocating every descriptor on each execution of a reusable procedure query.
        return new ArrayList<>(outParams);
    }

    /**
     * Executes the stored procedure and retrieves all OUT parameter values.
     * This method is used when you only need the OUT parameters and don't need to process
     * any result sets returned by the procedure.
     *
     * <p>The returned {@link Jdbc.OutParamResult} provides convenient methods to retrieve
     * OUT parameter values by index or name using their registered JDBC types. A value that the
     * procedure returns as SQL {@code NULL} is reported as {@code null}. If no OUT parameters were
     * registered, the returned result is empty.</p>
     *
     * <p>Before reading the OUT parameters, any remaining result sets and update counts produced by
     * the procedure are drained, because some drivers (notably SQL Server and Oracle) only finalize
     * OUT parameter values once all results have been consumed. If looking up a result set or an update count fails
     * on the way, a query that stays open for reuse or streams from MySQL Connector/J still attempts to discard the
     * outstanding results; a failed advance to the next result ends the drain. The first
     * failure is thrown, with later ones suppressed on it, unless a {@link VirtualMachineError} takes precedence.</p>
     *
     * <p>H2 is the exception to that order. It has no OUT parameters of its own: a registered parameter is served from
     * the first row of the result set of the call (the function value for {@code {? = call ABS(?)}}), and is lost once
     * the statement advances past that result. On H2 the OUT parameters are therefore read first and the results are
     * discarded afterwards. For the same reason, the methods that return both a result set and the OUT parameters
     * ({@code queryAndGetOutParameters}, {@code listAndGetOutParameters}, ...) cannot serve an OUT parameter on H2.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * CallableQuery query = JdbcUtil.prepareCallableQuery(connection, "{call calculate_totals(?, ?, ?)}");
     * query.setInt(1, 2023)
     *      .registerOutParameter(2, Types.DECIMAL)
     *      .registerOutParameter(3, Types.INTEGER);
     *
     * Jdbc.OutParamResult outParams = query.executeAndGetOutParameters();
     *
     * BigDecimal totalAmount = outParams.getOutParamValue(2);
     * int recordCount = outParams.getOutParamValue(3);
     * }</pre>
     *
     * @return a {@link Jdbc.OutParamResult} containing all OUT parameter values; empty if no OUT
     *         parameters were registered
     * @throws IllegalStateException if this CallableQuery is closed
     * @throws SQLException if executing the stored procedure, draining its remaining results, or reading an
     *         OUT parameter fails
     * @see Jdbc.OutParamResult
     */
    public Jdbc.OutParamResult executeAndGetOutParameters() throws IllegalStateException, SQLException {
        assertNotClosed();

        Map<Object, Object> outputs = null;
        Throwable primaryFailure = null;
        final var protection = protectInputs();
        try {
            final boolean isResultSet = executeStatement();
            Jdbc.OutParamResult outParamResult = null;

            // H2 has no OUT parameters of its own: its getters read the first row of the call's open result set, and
            // fail with "No data is available" once the statement has advanced past that result. Read them first there.
            if (isResultSet && N.notEmpty(outParams)) {
                try {
                    if (readsOutParametersFromCurrentResult()) {
                        outputs = JdbcUtil.newOutParameterMap(outParams);
                        outParamResult = JdbcUtil.readOutParameters(stmt, outParams, outputs);
                    }
                } catch (final Throwable failure) { // NOSONAR - also a VirtualMachineError of the product lookup
                    // No iterator owns these results, and the drain below is skipped: release those of a reusable statement here.
                    discardRemainingResultsIfStatementWillBeReused(failure);
                    throw failure;
                }
            }

            // OUT parameters are final only after every result has been consumed. A false execute()
            // with update count -1 already marks the end, which some drivers reject advancing past.
            if (isResultSet || JdbcUtil.hasUpdateCount(stmt, !isCloseAfterExecution, false)) {
                final boolean streaming;
                try {
                    streaming = JdbcUtil.usesMySqlStreamingResults(stmt, logger);
                } catch (final Throwable failure) { // NOSONAR - even the diagnostic can fail after successful execution
                    // No iterator owns these results. Advancing the statement releases its current
                    // result without retrying the failed detection or reading unfinished OUT values.
                    discardRemainingResultsIfStatementWillBeReused(failure);
                    throw failure;
                }
                final ResultSetProxy current = streaming && isResultSet
                        ? ResultSetProxy.wrap(JdbcUtil.claimCurrentResult(stmt, !isCloseAfterExecution, true), true)
                        : null;
                JdbcUtil.discardRemainingResults(stmt, streaming, current);
            }

            if (outParamResult == null) {
                outputs = JdbcUtil.newOutParameterMap(outParams);
                outParamResult = JdbcUtil.readOutParameters(stmt, outParams, outputs);
            }

            return outParamResult;
        } catch (final Throwable failure) { // NOSONAR - keep undeclared driver failures through cleanup
            primaryFailure = failure;
            throw failure;
        } finally {
            try (protection) {
                closeAfterExtraction(null, outputs, primaryFailure, null, ResultShape.OTHER);
            }
        }
    }

    /**
     * Tests whether the driver serves OUT parameters from the current result set of the call instead of from parameters of
     * its own. Only H2 does: the getters of its {@code CallableStatement} read the first row of the open result set (the
     * value of {@code ABS(?)} for {@code {? = call ABS(?)}}), so they must be called before the statement advances past
     * that result.
     *
     * <p>The lookup is an optional probe of a statement that has already executed. Its failure counts as "no", so that the
     * results are discarded first as for every other driver; a {@link VirtualMachineError} still propagates.</p>
     *
     * @return {@code true} if the database is H2
     */
    private boolean readsOutParametersFromCurrentResult() {
        if (outParamsServedFromResult != null) {
            return outParamsServedFromResult;
        }

        try {
            final Connection conn = stmt.getConnection();
            final DatabaseMetaData metadata = conn == null ? null : conn.getMetaData();

            final boolean isH2 = metadata != null && "H2".equalsIgnoreCase(metadata.getDatabaseProductName());
            // The statement's database never changes, so a reusable query asks once. A failed lookup is not remembered.
            outParamsServedFromResult = isH2;

            return isH2;
        } catch (final VirtualMachineError e) {
            throw e;
        } catch (final Throwable e) { // NOSONAR - pool proxies can throw undeclared checked exceptions
            JdbcFailures.restoreInterruptIfInterrupted(e);
            JdbcUtil.logSafely(() -> logger.debug(e, "Failed to identify the database product, discarding the results before reading the OUT parameters"));
            return false;
        }
    }

    /**
     * Executes the stored procedure and returns both the first result set (as a Dataset) and OUT parameters.
     * This is a convenience method that uses the default Dataset result extractor.
     *
     * <p>The result set is fully loaded into memory as a {@link Dataset}, which provides
     * a convenient API for working with tabular data.</p>
     *
     * <p>Update counts that precede the first result set are skipped, and any result sets and update counts
     * that follow it are discarded before the OUT parameters are read, because some drivers (notably SQL Server
     * and Oracle) only finalize OUT parameter values once all results have been consumed.</p>
     *
     * <p>MySQL Connector/J streaming results are read to their end before advancing. Remaining results are also
     * discarded if extraction fails; any discard failure is suppressed on the extraction failure. Connector/J rejects
     * streaming when OUT parameters are registered, but this method also supports calls with no registered OUT parameters.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Tuple2<Dataset, Jdbc.OutParamResult> result = query.queryAndGetOutParameters();
     *
     * Dataset dataset = result._1;   // null if the procedure returned no result set
     * Jdbc.OutParamResult outParams = result._2;
     *
     * // Process the data set
     * if (dataset != null) {
     *     dataset.forEach(row -> {
     *         System.out.println(row.get(0) + ": " + row.get(1));
     *     });
     * }
     *
     * // Get OUT parameters
     * int totalCount = outParams.getOutParamValue("totalCount");
     * }</pre>
     *
     * @return a {@link Tuple2} containing the Dataset (first element) and OUT parameters (second element).
     *         The first element may be {@code null} if the procedure does not return a result set.
     * @throws IllegalStateException if this CallableQuery is closed
     * @throws SQLException if executing the stored procedure, extracting its first result set, draining the
     *         remaining results, or reading an OUT parameter fails; also if closing the consumed result set fails
     * @see #queryAndGetOutParameters(Jdbc.ResultExtractor)
     * @see Dataset
     */
    public Tuple2<Dataset, Jdbc.OutParamResult> queryAndGetOutParameters() throws IllegalStateException, SQLException {
        return queryAndGetOutParameters(Jdbc.ResultExtractor.TO_DATASET);
    }

    /**
     * Executes the stored procedure and returns both the first result set and OUT parameters,
     * using a custom ResultExtractor to process the result set.
     *
     * <p>This method provides flexibility in how the result set is processed and converted
     * to the desired type. The ResultExtractor has full access to the ResultSet for custom processing.</p>
     *
     * <p>Update counts that precede the first result set are skipped, and any result sets and update counts
     * that follow it are discarded before the OUT parameters are read, because some drivers (notably SQL Server
     * and Oracle) only finalize OUT parameter values once all results have been consumed.</p>
     *
     * <p>With MySQL Connector/J streaming, returning early from the extractor still reads the unread rows and remaining
     * results. Errors encountered while reading them propagate. Remaining results are also discarded if extraction fails;
     * any discard failure is suppressed on the extraction failure. Connector/J rejects streaming when OUT parameters are
     * registered, but this method also supports calls with no registered OUT parameters.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Extract to a custom summary object
     * Tuple2<Summary, Jdbc.OutParamResult> result = query.queryAndGetOutParameters(
     *     rs -> {
     *         Summary summary = new Summary();
     *         while (rs.next()) {
     *             summary.addItem(rs.getString("name"), rs.getDouble("value"));
     *         }
     *         return summary;
     *     }
     * );
     *
     * Summary summary = result._1;
     * Jdbc.OutParamResult outParams = result._2;
     * }</pre>
     *
     * @param <R> the type of object the result set will be converted to
     * @param resultExtractor the {@link Jdbc.ResultExtractor} to process the result set
     * @return a {@link Tuple2} containing the extracted result (first element) and OUT parameters (second element).
     *         The first element may be {@code null} if no result set is returned.
     * @throws IllegalStateException if this CallableQuery is closed
     * @throws IllegalArgumentException if {@code resultExtractor} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure, draining its remaining results, or reading an
     *         OUT parameter fails, or the result extractor throws {@code SQLException}; also if closing the consumed
     *         result set fails
     * @throws UnsupportedOperationException if an invoked result extractor returns a {@link ResultSet}
     * @see Jdbc.ResultExtractor
     */
    public <R> Tuple2<R, Jdbc.OutParamResult> queryAndGetOutParameters(final Jdbc.ResultExtractor<? extends R> resultExtractor)
            throws IllegalStateException, IllegalArgumentException, SQLException, UnsupportedOperationException {
        assertNotClosed();

        checkArgNotNull(resultExtractor, cs.resultExtractor);

        return queryFirstResultSetAndGetOutParameters(resultExtractor);
    }

    /**
     * Executes the stored procedure and returns both the first result set and OUT parameters,
     * using a BiResultExtractor that has access to both the ResultSet and column labels.
     *
     * <p>The BiResultExtractor receives the column labels as a second parameter, which can be
     * useful for dynamic result processing or validation.</p>
     *
     * <p>Update counts that precede the first result set are skipped, and any result sets and update counts
     * that follow it are discarded before the OUT parameters are read, because some drivers (notably SQL Server
     * and Oracle) only finalize OUT parameter values once all results have been consumed.</p>
     *
     * <p>With MySQL Connector/J streaming, returning early from the extractor still reads the unread rows and remaining
     * results. Errors encountered while reading them propagate. Remaining results are also discarded if extraction fails;
     * any discard failure is suppressed on the extraction failure. Connector/J rejects streaming when OUT parameters are
     * registered, but this method also supports calls with no registered OUT parameters.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Tuple2<Map<String, List<Object>>, Jdbc.OutParamResult> result =
     *     query.queryAndGetOutParameters((rs, columnLabels) -> {
     *         Map<String, List<Object>> columnData = new HashMap<>();
     *         for (String label : columnLabels) {
     *             columnData.put(label, new ArrayList<>());
     *         }
     *
     *         while (rs.next()) {
     *             for (String label : columnLabels) {
     *                 columnData.get(label).add(rs.getObject(label));
     *             }
     *         }
     *         return columnData;
     *     });
     * }</pre>
     *
     * @param <R> the type of object the result set will be converted to
     * @param resultExtractor the {@link Jdbc.BiResultExtractor} to process the result set
     * @return a {@link Tuple2} containing the extracted result (first element) and OUT parameters (second element).
     *         The first element may be {@code null} if no result set is returned.
     * @throws IllegalStateException if this CallableQuery is closed
     * @throws IllegalArgumentException if {@code resultExtractor} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure, draining its remaining results, or reading an
     *         OUT parameter fails, or the result extractor throws {@code SQLException}; also if closing the consumed
     *         result set fails
     * @throws UnsupportedOperationException if an invoked result extractor returns a {@link ResultSet}
     * @see Jdbc.BiResultExtractor
     */
    public <R> Tuple2<R, Jdbc.OutParamResult> queryAndGetOutParameters(final Jdbc.BiResultExtractor<? extends R> resultExtractor)
            throws IllegalStateException, IllegalArgumentException, SQLException, UnsupportedOperationException {
        assertNotClosed();

        checkArgNotNull(resultExtractor, cs.resultExtractor);

        return queryFirstResultSetAndGetOutParameters(asResultExtractor(resultExtractor));
    }

    private <R> Tuple2<R, Jdbc.OutParamResult> queryFirstResultSetAndGetOutParameters(final ResultExtractor<? extends R> extractor) throws SQLException {
        ObjIteratorEx<ResultSet> iter = null;
        Map<Object, Object> outputs = null;
        R result = null;
        final JdbcUtil.ResultCapture beans = JdbcUtil.ResultCapture.forBeans(extractor);
        Throwable primaryFailure = null;

        final var protection = protectInputs();
        try {
            iter = executeForResultSets();

            if (JdbcUtil.hasNextResultSet(iter)) {
                // The iterator owns streaming cleanup even when extraction fails. An ordinary wrapper would close
                // Connector/J's result before discovering its successor, losing later results or procedure errors.
                // As in listAndGetOutParameters and query(ResultExtractor), a single-result read reports a failed close
                // of its buffered cursor instead of logging it and returning the extracted value.
                result = JdbcUtil.readAndCloseFirstResult(JdbcUtil.nextResultSet(iter), extractor, beans);
                // WHY clear iter before draining: hand off ownership so a drain failure does not cause finally's
                // closeAllResultsAndQueryIfAllowed() to drain the same statement a second time on reusable queries.
                final ObjIteratorEx<ResultSet> toDrain = iter;
                iter = null;
                drainRemainingResultsForOutParams(toDrain);
            }

            outputs = JdbcUtil.newOutParameterMap(outParams);
            return Tuple.of(result, JdbcUtil.readOutParameters(stmt, outParams, outputs, result, ResultShape.forExtractor(extractor, false), beans));
        } catch (final Throwable e) { // NOSONAR - keep any failure primary over cleanup, also an undeclared checked one (Kotlin, sneaky throw)
            primaryFailure = e;
            throw e;
        } finally {
            try (protection) {
                closeAfterExtraction(iter, outputs, primaryFailure, result, ResultShape.forExtractor(extractor, false), beans);
            }
        }
    }

    /**
     * Executes the stored procedure and returns all result sets as Datasets along with OUT parameters.
     * This method is useful for procedures that return multiple result sets.
     *
     * <p>Each result set is converted to a {@link Dataset} and collected in a list. The method
     * processes all available result sets, not just the first one.</p>
     *
     * <p>With MySQL Connector/J streaming, unread rows and remaining results are read and released even when
     * extraction fails; any cleanup failure is suppressed on the extraction failure.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Tuple2<List<Dataset>, Jdbc.OutParamResult> results =
     *     query.queryAllResultSetsAndGetOutParameters();
     *
     * List<Dataset> datasets = results._1;
     * Jdbc.OutParamResult outParams = results._2;
     *
     * // Process each result set
     * for (int i = 0; i < datasets.size(); i++) {
     *     System.out.println("Result set " + (i + 1) + ":");
     *     datasets.get(i).println();
     * }
     *
     * // Get OUT parameters
     * String status = outParams.getOutParamValue("status");
     * }</pre>
     *
     * @return a {@link Tuple2} containing a list of Datasets (one per result set) and OUT parameters
     * @throws IllegalStateException if this CallableQuery is closed
     * @throws SQLException if executing the stored procedure, advancing to the next result set, extracting a
     *         result set, or reading an OUT parameter fails
     * @see #queryAllResultSetsAndGetOutParameters(Jdbc.ResultExtractor)
     */
    public Tuple2<List<Dataset>, Jdbc.OutParamResult> queryAllResultSetsAndGetOutParameters() throws IllegalStateException, SQLException {
        return queryAllResultSetsAndGetOutParameters(ResultExtractor.TO_DATASET);
    }

    /**
     * Executes the stored procedure and returns all result sets along with OUT parameters,
     * using a custom ResultExtractor to process each result set.
     *
     * <p>This method processes all result sets returned by the stored procedure, applying
     * the same ResultExtractor to each one. The extractor should not save or return the
     * ResultSet itself as it will be closed after processing.</p>
     *
     * <p>With MySQL Connector/J streaming, returning early from the extractor or throwing still reads unread rows
     * and remaining results; any cleanup failure is suppressed on an extraction failure.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Extract row counts from multiple result sets
     * Tuple2<List<Integer>, Jdbc.OutParamResult> results =
     *     query.queryAllResultSetsAndGetOutParameters(rs -> {
     *         int count = 0;
     *         while (rs.next()) {
     *             count++;
     *         }
     *         return count;
     *     });
     *
     * List<Integer> rowCounts = results._1;
     * System.out.println("Result sets returned: " + rowCounts.size());
     * for (int i = 0; i < rowCounts.size(); i++) {
     *     System.out.println("Result set " + (i + 1) + " rows: " + rowCounts.get(i));
     * }
     * }</pre>
     *
     * @param <R> the type each result set will be converted to
     * @param resultExtractor the {@link Jdbc.ResultExtractor} to process each result set.
     *                        Must not save or return the ResultSet itself.
     * @return a {@link Tuple2} containing a list of extracted results and OUT parameters
     * @throws IllegalStateException if this CallableQuery is closed
     * @throws IllegalArgumentException if {@code resultExtractor} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure, advancing to the next result set, or reading an
     *         OUT parameter fails, or the result extractor throws {@code SQLException}
     * @throws UnsupportedOperationException if an invoked result extractor returns a {@link ResultSet}
     * @see Jdbc.ResultExtractor
     */
    public <R> Tuple2<List<R>, Jdbc.OutParamResult> queryAllResultSetsAndGetOutParameters(final Jdbc.ResultExtractor<? extends R> resultExtractor)
            throws IllegalStateException, IllegalArgumentException, SQLException, UnsupportedOperationException {
        assertNotClosed();

        checkArgNotNull(resultExtractor, cs.resultExtractor);

        return extractAllResultSetsAndGetOutParameters(resultExtractor);
    }

    /**
     * Executes the stored procedure and returns all result sets along with any OUT parameters.
     * This method is designed for stored procedures that return multiple result sets, allowing
     * you to process each result set with a custom extractor while also retrieving OUT parameters.
     *
     * <p>Each result set is processed sequentially using the provided {@code BiResultExtractor},
     * which has access to both the {@code ResultSet} and column labels. The result sets are
     * automatically closed after extraction.</p>
     *
     * <p>With MySQL Connector/J streaming, returning early from the extractor or throwing still reads unread rows
     * and remaining results; any cleanup failure is suppressed on an extraction failure.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Stored procedure that returns customer orders and order items as separate result sets
     * try (CallableQuery query = JdbcUtil.prepareCallableQuery(connection, "{call get_customer_order_details(?, ?)}")) {
     *     query.setInt(1, customerId)
     *          .registerOutParameter(2, Types.DECIMAL);   // total amount
     *
     *     Tuple2<List<Dataset>, Jdbc.OutParamResult> result =
     *         query.queryAllResultSetsAndGetOutParameters(
     *             (rs, columnLabels) -> JdbcUtil.extractData(rs)
     *         );
     *
     *     Dataset orders = result._1.get(0);       // First result set
     *     Dataset orderItems = result._1.get(1);   // Second result set
     *     BigDecimal totalAmount = result._2.getOutParamValue(2);
     * }
     * }</pre>
     *
     * @param <R> the type of object that each result set will be converted to
     * @param resultExtractor the {@code BiResultExtractor} used to convert each result set to type R.
     *                        Must not be {@code null}. The extractor receives the ResultSet and column labels.
     *                        Warning: Do not save or return the ResultSet reference as it will be closed.
     * @return a {@code Tuple2} containing:
     *         <ul>
     *           <li>First element: List of extracted results (one per result set)</li>
     *           <li>Second element: {@code Jdbc.OutParamResult} containing all OUT parameters</li>
     *         </ul>
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code resultExtractor} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure, advancing to the next result set, or reading an
     *         OUT parameter fails, or the result extractor throws {@code SQLException}
     * @throws UnsupportedOperationException if an invoked result extractor returns a {@link ResultSet}
     * @see #query2ResultSetsAndGetOutParameters(BiResultExtractor, BiResultExtractor)
     * @see #listAllResultSetsAndGetOutParameters(Class)
     */
    public <R> Tuple2<List<R>, Jdbc.OutParamResult> queryAllResultSetsAndGetOutParameters(final Jdbc.BiResultExtractor<? extends R> resultExtractor)
            throws IllegalStateException, IllegalArgumentException, SQLException, UnsupportedOperationException {
        assertNotClosed();

        checkArgNotNull(resultExtractor, cs.resultExtractor);

        return extractAllResultSetsAndGetOutParameters(asResultExtractor(resultExtractor));
    }

    private <R> Tuple2<List<R>, Jdbc.OutParamResult> extractAllResultSetsAndGetOutParameters(final ResultExtractor<? extends R> extractor) throws SQLException {
        ObjIteratorEx<ResultSet> iter = null;
        Map<Object, Object> outputs = null;
        List<R> resultList = null;
        final JdbcUtil.ResultCapture beans = JdbcUtil.ResultCapture.forBeans(extractor);
        Throwable primaryFailure = null;

        final var protection = protectInputs();
        try {
            iter = executeForResultSets();
            resultList = new ArrayList<>();

            while (JdbcUtil.hasNextResultSet(iter)) {
                resultList.add(JdbcUtil.extractAndCloseResultSet(JdbcUtil.nextResultSet(iter), extractor, beans));
            }

            outputs = JdbcUtil.newOutParameterMap(outParams);
            return Tuple.of(resultList, JdbcUtil.readOutParameters(stmt, outParams, outputs, resultList, ResultShape.forExtractor(extractor, true), beans));
        } catch (final Throwable e) { // NOSONAR - keep any failure primary over cleanup, also an undeclared checked one (Kotlin, sneaky throw)
            primaryFailure = e;
            throw e;
        } finally {
            try (protection) {
                closeAfterExtraction(iter, outputs, primaryFailure, resultList, ResultShape.forExtractor(extractor, true), beans);
            }
        }
    }

    /**
     * Executes the stored procedure and returns the first two result sets along with OUT parameters.
     * This method is optimized for stored procedures that return exactly two result sets,
     * allowing different extractors for each result set for type-safe processing.
     *
     * <p>If the stored procedure returns fewer than two result sets, the corresponding
     * result values will be {@code null}. If more than two result sets are returned,
     * only the first two are processed; any remaining result sets and update counts are discarded
     * before the OUT parameters are read, because some drivers (notably SQL Server and Oracle) only
     * finalize OUT parameter values once all results have been consumed.</p>
     *
     * <p>With MySQL Connector/J streaming, unread rows and remaining results are read to their end before
     * returning (or when extraction fails, with any cleanup failure suppressed on the extraction failure).</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Procedure returns summary and detail records as separate result sets
     * try (CallableQuery query = JdbcUtil.prepareCallableQuery(connection, "{call get_sales_report(?, ?, ?)}")) {
     *     query.setDate(1, startDate)
     *          .setDate(2, endDate)
     *          .registerOutParameter(3, Types.DECIMAL);   // grand total
     *
     *     Tuple3<SalesSummary, List<SalesDetail>, Jdbc.OutParamResult> result =
     *         query.query2ResultSetsAndGetOutParameters(
     *             (rs, labels) -> extractSalesSummary(rs),     // First result set
     *             (rs, labels) -> extractSalesDetailList(rs)   // Second result set
     *         );
     *
     *     SalesSummary summary = result._1;
     *     List<SalesDetail> details = result._2;
     *     BigDecimal grandTotal = result._3.getOutParamValue(3);
     * }
     * }</pre>
     *
     * @param <R1> the type for the first result set
     * @param <R2> the type for the second result set
     * @param resultExtractor1 the extractor for the first result set. Must not be {@code null}.
     * @param resultExtractor2 the extractor for the second result set. Must not be {@code null}.
     * @return a {@code Tuple3} containing:
     *         <ul>
     *           <li>First element: Extracted result from the first result set (or null)</li>
     *           <li>Second element: Extracted result from the second result set (or null)</li>
     *           <li>Third element: {@code Jdbc.OutParamResult} containing all OUT parameters</li>
     *         </ul>
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if either {@code resultExtractor1} or {@code resultExtractor2} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure, advancing to the next result set, draining the
     *         remaining results, or reading an OUT parameter fails, or a result extractor throws
     *         {@code SQLException}
     * @throws UnsupportedOperationException if an invoked result extractor returns a {@link ResultSet}
     * @see #query3ResultSetsAndGetOutParameters(BiResultExtractor, BiResultExtractor, BiResultExtractor)
     * @see #queryAllResultSetsAndGetOutParameters(BiResultExtractor)
     */
    @Beta
    public <R1, R2> Tuple3<R1, R2, Jdbc.OutParamResult> query2ResultSetsAndGetOutParameters(final Jdbc.BiResultExtractor<? extends R1> resultExtractor1,
            final Jdbc.BiResultExtractor<? extends R2> resultExtractor2)
            throws IllegalStateException, IllegalArgumentException, SQLException, UnsupportedOperationException {
        assertNotClosed();

        checkArgNotNull(resultExtractor1, cs.resultExtractor1);
        checkArgNotNull(resultExtractor2, cs.resultExtractor2);

        ObjIteratorEx<ResultSet> iter = null;
        Map<Object, Object> outputs = null;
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
                    // WHY clear iter before draining: hand off ownership so a drain failure does not cause finally to drain a second time.
                    final ObjIteratorEx<ResultSet> toDrain = iter;
                    iter = null;
                    drainRemainingResultsForOutParams(toDrain);
                }
            }

            outputs = JdbcUtil.newOutParameterMap(outParams);
            return Tuple.of(result1, result2, JdbcUtil.readOutParameters(stmt, outParams, outputs, owned, ResultShape.RESULT_SETS, beans));
        } catch (final Throwable e) { // NOSONAR - keep any failure primary over cleanup, also an undeclared checked one (Kotlin, sneaky throw)
            primaryFailure = e;
            throw e;
        } finally {
            try (protection) {
                closeAfterExtraction(iter, outputs, primaryFailure, owned, ResultShape.RESULT_SETS, beans);
            }
        }
    }

    /**
     * Executes the stored procedure and returns the first three result sets along with OUT parameters.
     * This method is optimized for stored procedures that return exactly three result sets,
     * with type-safe extraction for each result set using different extractors.
     *
     * <p>If the stored procedure returns fewer than three result sets, the corresponding
     * result values will be {@code null}. If more than three result sets are returned,
     * only the first three are processed; any remaining result sets and update counts are discarded
     * before the OUT parameters are read, because some drivers (notably SQL Server and Oracle) only
     * finalize OUT parameter values once all results have been consumed.</p>
     *
     * <p>With MySQL Connector/J streaming, unread rows and remaining results are read to their end before
     * returning (or when extraction fails, with any cleanup failure suppressed on the extraction failure).</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Complex report procedure with multiple result sets
     * try (CallableQuery query = JdbcUtil.prepareCallableQuery(connection, "{call generate_quarterly_report(?, ?)}")) {
     *     query.setInt(1, year)
     *          .setInt(2, quarter);
     *
     *     Tuple4<Summary, List<Revenue>, List<Expense>, Jdbc.OutParamResult> result =
     *         query.query3ResultSetsAndGetOutParameters(
     *             (rs, labels) -> extractSummary(rs),        // Summary data
     *             (rs, labels) -> extractRevenueList(rs),    // Revenue details
     *             (rs, labels) -> extractExpenseList(rs)     // Expense details
     *         );
     *
     *     Summary summary = result._1;
     *     List<Revenue> revenues = result._2;
     *     List<Expense> expenses = result._3;
     *     // Process the report data...
     * }
     * }</pre>
     *
     * @param <R1> the type for the first result set
     * @param <R2> the type for the second result set
     * @param <R3> the type for the third result set
     * @param resultExtractor1 the extractor for the first result set. Must not be {@code null}.
     * @param resultExtractor2 the extractor for the second result set. Must not be {@code null}.
     * @param resultExtractor3 the extractor for the third result set. Must not be {@code null}.
     * @return a {@code Tuple4} containing:
     *         <ul>
     *           <li>First element: Extracted result from the first result set (or null)</li>
     *           <li>Second element: Extracted result from the second result set (or null)</li>
     *           <li>Third element: Extracted result from the third result set (or null)</li>
     *           <li>Fourth element: {@code Jdbc.OutParamResult} containing all OUT parameters</li>
     *         </ul>
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code resultExtractor1}, {@code resultExtractor2}, or {@code resultExtractor3} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure, advancing to the next result set, draining the
     *         remaining results, or reading an OUT parameter fails, or a result extractor throws
     *         {@code SQLException}
     * @throws UnsupportedOperationException if an invoked result extractor returns a {@link ResultSet}
     * @see #query2ResultSetsAndGetOutParameters(BiResultExtractor, BiResultExtractor)
     * @see #queryAllResultSetsAndGetOutParameters(BiResultExtractor)
     */
    @Beta
    public <R1, R2, R3> Tuple4<R1, R2, R3, Jdbc.OutParamResult> query3ResultSetsAndGetOutParameters(final Jdbc.BiResultExtractor<? extends R1> resultExtractor1,
            final Jdbc.BiResultExtractor<? extends R2> resultExtractor2, final Jdbc.BiResultExtractor<? extends R3> resultExtractor3)
            throws IllegalStateException, IllegalArgumentException, SQLException, UnsupportedOperationException {
        assertNotClosed();

        checkArgNotNull(resultExtractor1, cs.resultExtractor1);
        checkArgNotNull(resultExtractor2, cs.resultExtractor2);
        checkArgNotNull(resultExtractor3, cs.resultExtractor3);

        ObjIteratorEx<ResultSet> iter = null;
        Map<Object, Object> outputs = null;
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
                        // WHY clear iter before draining: hand off ownership so a drain failure does not cause finally to drain a second time.
                        final ObjIteratorEx<ResultSet> toDrain = iter;
                        iter = null;
                        drainRemainingResultsForOutParams(toDrain);
                    }
                }
            }

            outputs = JdbcUtil.newOutParameterMap(outParams);
            return Tuple.of(result1, result2, result3, JdbcUtil.readOutParameters(stmt, outParams, outputs, owned, ResultShape.RESULT_SETS, beans));
        } catch (final Throwable e) { // NOSONAR - keep any failure primary over cleanup, also an undeclared checked one (Kotlin, sneaky throw)
            primaryFailure = e;
            throw e;
        } finally {
            try (protection) {
                closeAfterExtraction(iter, outputs, primaryFailure, owned, ResultShape.RESULT_SETS, beans);
            }
        }
    }

    /**
     * Executes the stored procedure and returns the first result set as a list of objects
     * along with any OUT parameters. This is a convenience method that automatically maps
     * each row to the specified target type using reflection.
     *
     * <p>For a bean target, the mapping uses the following rules:</p>
     * <ul>
     *   <li>Column names are matched to property names case- and underscore-insensitively (e.g., {@code ID} maps to {@code id}
     *       and {@code first_name} maps to {@code firstName})</li>
     *   <li>Automatic type conversion is performed where possible</li>
     *   <li>{@code @Transient} does not exclude a property from row mapping: a result column that matches it is still set</li>
     *   <li>Column name mapping can be customized using {@code @Column} annotation</li>
     * </ul>
     *
     * <p>Free any {@link java.sql.Array} or {@link java.sql.SQLXML} handles returned as scalar rows or
     * as cells in array, list or map rows. If reading or cleanup prevents delivery, the query frees these
     * handles. Custom row mappers manage their own resources.</p>
     *
     * <p>Update counts that precede the first result set are skipped, and any result sets and update counts
     * that follow it are discarded before the OUT parameters are read, because some drivers (notably SQL Server
     * and Oracle) only finalize OUT parameter values once all results have been consumed.</p>
     *
     * <p>With MySQL Connector/J streaming, the remaining results are read and released also when mapping fails; any failure
     * while releasing them is suppressed on the mapping failure. Errors encountered while reading them otherwise propagate.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Simple stored procedure returning employees
     * try (CallableQuery query = JdbcUtil.prepareCallableQuery(connection, "{call find_employees_by_dept(?, ?)}")) {
     *     query.setString(1, "Engineering")
     *          .registerOutParameter(2, Types.INTEGER);   // employee count
     *
     *     Tuple2<List<Employee>, Jdbc.OutParamResult> result =
     *         query.listAndGetOutParameters(Employee.class);
     *
     *     List<Employee> employees = result._1;
     *     int count = result._2.getOutParamValue(2);
     *
     *     employees.forEach(emp -> System.out.println(emp.getName()));
     *     System.out.println("Total employees: " + count);
     * }
     * }</pre>
     *
     * @param <T> the target type for row mapping
     * @param targetType the class to map each row to; supports bean, reference-array, {@code Map},
     *                   {@code List}, and single-column scalar targets as described by
     *                   {@link Jdbc.BiRowMapper#to(Class)}. Must not be {@code null}.
     * @return a {@code Tuple2} containing:
     *         <ul>
     *           <li>First element: List of mapped objects from the result set (an empty list, never {@code null}, if the procedure produces no result set)</li>
     *           <li>Second element: {@code Jdbc.OutParamResult} containing all OUT parameters</li>
     *         </ul>
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code targetType} is {@code null} or a bean class with invalid property metadata (this query is then
     *         closed); also if a returned row has an unmapped bean column or a scalar target has other than one column
     * @throws SQLException if executing the stored procedure, draining its remaining results, or reading an OUT parameter fails, or the mapping
     *         throws {@code SQLException}; also if closing a consumed result set fails
     * @see #listAndGetOutParameters(RowMapper)
     * @see #listAndGetOutParameters(BiRowMapper)
     */
    public <T> Tuple2<List<T>, Jdbc.OutParamResult> listAndGetOutParameters(final Class<? extends T> targetType)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();
        checkArgNotNull(targetType, cs.targetType);

        return listFirstResultSetAndGetOutParameters(Jdbc.rowCollector(Jdbc.BiRowFilter.ALWAYS_TRUE, rowMapperOrClose(targetType), Integer.MAX_VALUE));
    }

    /**
     * Executes the stored procedure and returns the first result set as a list of objects
     * along with any OUT parameters. Each row is mapped using the provided {@code RowMapper},
     * giving you full control over the mapping process.
     *
     * <p>The {@code RowMapper} receives the {@code ResultSet} positioned at each row and
     * should extract the data to create an instance of type T. This method is useful when
     * you need custom mapping logic that cannot be achieved with automatic mapping.</p>
     *
     * <p>Handle ownership follows {@link Jdbc.ResultExtractor#toList(Jdbc.RowMapper)} for each result set.
     * A failure before delivery, including an OUT read failure, releases handles read by {@link Jdbc.Columns.ColumnOne#GET_BLOB},
     * {@link Jdbc.Columns.ColumnOne#GET_CLOB}, {@link Jdbc.Columns.ColumnOne#GET_OBJECT} and {@link Jdbc.Columns.ColumnOne#get(Class)}.
     * Free returned arrays, LOBs and SQLXML after use and close returned result sets.</p>
     *
     * <p>Update counts that precede the first result set are skipped, and any result sets and update counts
     * that follow it are discarded before the OUT parameters are read, because some drivers (notably SQL Server
     * and Oracle) only finalize OUT parameter values once all results have been consumed.</p>
     *
     * <p>With MySQL Connector/J streaming, the remaining results are read and released also when mapping fails; any failure
     * while releasing them is suppressed on the mapping failure. Errors encountered while reading them otherwise propagate.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Custom mapping for complex types
     * try (CallableQuery query = JdbcUtil.prepareCallableQuery(connection, "{call get_product_inventory(?, ?)}")) {
     *     query.setString(1, warehouseCode)
     *          .registerOutParameter(2, Types.DECIMAL);   // total value
     *
     *     Tuple2<List<ProductInfo>, Jdbc.OutParamResult> result =
     *         query.listAndGetOutParameters(rs -> {
     *             ProductInfo info = new ProductInfo();
     *             info.setId(rs.getLong("product_id"));
     *             info.setName(rs.getString("product_name"));
     *             info.setQuantity(rs.getInt("quantity"));
     *             info.setLastUpdated(rs.getTimestamp("last_updated").toInstant());
     *             return info;
     *         });
     *
     *     List<ProductInfo> products = result._1;
     *     BigDecimal totalValue = result._2.getOutParamValue(2);
     * }
     * }</pre>
     *
     * @param <T> the target type for row mapping
     * @param rowMapper the {@code RowMapper} to convert each row to type T. Must not be {@code null}.
     *                  The mapper is called once per row with the ResultSet positioned at that row.
     * @return a {@code Tuple2} containing:
     *         <ul>
     *           <li>First element: List of mapped objects from the result set (an empty list, never {@code null}, if the procedure produces no result set)</li>
     *           <li>Second element: {@code Jdbc.OutParamResult} containing all OUT parameters</li>
     *         </ul>
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure, draining its remaining results, or reading an OUT parameter fails, or the row
     *         mapper throws {@code SQLException}; also if closing a consumed result set fails
     * @see #listAndGetOutParameters(Class)
     * @see #listAndGetOutParameters(RowFilter, RowMapper)
     */
    public <T> Tuple2<List<T>, Jdbc.OutParamResult> listAndGetOutParameters(final Jdbc.RowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowMapper, cs.rowMapper);

        return listFirstResultSetAndGetOutParameters(Jdbc.ResultExtractor.toList(rowMapper));
    }

    /**
     * Executes the stored procedure and returns a filtered result set as a list along with OUT parameters.
     * This method allows you to filter rows before mapping, which can improve performance
     * when you only need a subset of the returned data.
     *
     * <p>The {@code RowFilter} is applied before the {@code RowMapper}, so rows that don't
     * match the filter criteria are not mapped, avoiding unnecessary object creation. Filtering runs in Java
     * after the row is fetched; it does not reduce the rows returned by the stored procedure. Handle ownership follows
     * {@link #listAndGetOutParameters(RowMapper)}.</p>
     *
     * <p>Update counts that precede the first result set are skipped, and any result sets and update counts
     * that follow it are discarded before the OUT parameters are read, because some drivers (notably SQL Server
     * and Oracle) only finalize OUT parameter values once all results have been consumed.</p>
     *
     * <p>With MySQL Connector/J streaming, the remaining results are read and released also when mapping fails; any failure
     * while releasing them is suppressed on the mapping failure. Errors encountered while reading them otherwise propagate.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Filter and map only active accounts with balance > 1000
     * try (CallableQuery query = JdbcUtil.prepareCallableQuery(connection, "{call get_all_accounts(?)}")) {
     *     query.registerOutParameter(1, Types.INTEGER);   // total count
     *
     *     Tuple2<List<Account>, Jdbc.OutParamResult> result =
     *         query.listAndGetOutParameters(
     *             rs -> rs.getBoolean("is_active") && rs.getBigDecimal("balance").compareTo(new BigDecimal("1000")) > 0,
     *             rs -> new Account(rs.getLong("id"), rs.getString("name"), rs.getBigDecimal("balance"))
     *         );
     *
     *     List<Account> premiumAccounts = result._1;
     *     int totalAccounts = result._2.getOutParamValue(1);
     *
     *     System.out.println("Premium accounts: " + premiumAccounts.size() + " of " + totalAccounts);
     * }
     * }</pre>
     *
     * @param <T> the target type for row mapping
     * @param rowFilter the {@code RowFilter} to test each row. Must not be {@code null}.
     *                  Only rows where the filter returns {@code true} are mapped.
     * @param rowMapper the {@code RowMapper} to convert filtered rows to type T. Must not be {@code null}.
     * @return a {@code Tuple2} containing:
     *         <ul>
     *           <li>First element: List of mapped objects from filtered rows (an empty list, never {@code null}, if the procedure produces no result set)</li>
     *           <li>Second element: {@code Jdbc.OutParamResult} containing all OUT parameters</li>
     *         </ul>
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure, draining its remaining results, or reading an OUT parameter fails, or the row
     *         filter or mapper throws {@code SQLException}; also if closing a consumed result set fails
     * @see #listAndGetOutParameters(BiRowFilter, BiRowMapper)
     */
    public <T> Tuple2<List<T>, Jdbc.OutParamResult> listAndGetOutParameters(final Jdbc.RowFilter rowFilter, final Jdbc.RowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);
        checkArgNotNull(rowMapper, cs.rowMapper);

        return listFirstResultSetAndGetOutParameters(Jdbc.ResultExtractor.toList(rowFilter, rowMapper));
    }

    /**
     * Executes the stored procedure and returns the first result set as a list along with OUT parameters.
     * Uses a {@code BiRowMapper} that receives both the {@code ResultSet} and column labels,
     * providing more context for complex mapping scenarios.
     *
     * <p>The column labels list is retrieved once, when the first row is read, and reused for all rows, making this method
     * efficient when you need column metadata for mapping decisions. A result set without rows is not asked for its metadata.</p>
     *
     * <p>Update counts that precede the first result set are skipped, and any result sets and update counts
     * that follow it are discarded before the OUT parameters are read, because some drivers (notably SQL Server
     * and Oracle) only finalize OUT parameter values once all results have been consumed.</p>
     *
     * <p>With MySQL Connector/J streaming, the remaining results are read and released also when mapping fails; any failure
     * while releasing them is suppressed on the mapping failure. Errors encountered while reading them otherwise propagate.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Dynamic mapping based on column presence
     * try (CallableQuery query = JdbcUtil.prepareCallableQuery(connection, "{call get_customer_data(?, ?)}")) {
     *     query.setInt(1, customerId)
     *          .registerOutParameter(2, Types.VARCHAR);   // status
     *
     *     Tuple2<List<Map<String, Object>>, Jdbc.OutParamResult> result =
     *         query.listAndGetOutParameters((rs, columnLabels) -> {
     *             Map<String, Object> row = new HashMap<>();
     *             for (String label : columnLabels) {
     *                 row.put(label, rs.getObject(label));
     *             }
     *             return row;
     *         });
     *
     *     List<Map<String, Object>> data = result._1;
     *     String status = result._2.getOutParamValue(2);
     * }
     * }</pre>
     *
     * @param <T> the target type for row mapping
     * @param rowMapper the {@code BiRowMapper} that receives ResultSet and column labels. Must not be {@code null}.
     * @return a {@code Tuple2} containing:
     *         <ul>
     *           <li>First element: List of mapped objects from the result set (an empty list, never {@code null}, if the procedure produces no result set)</li>
     *           <li>Second element: {@code Jdbc.OutParamResult} containing all OUT parameters</li>
     *         </ul>
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure, draining its remaining results, or reading an OUT parameter fails, or the row
     *         mapper throws {@code SQLException}; also if closing a consumed result set fails
     * @see #listAndGetOutParameters(RowMapper)
     * @see #listAndGetOutParameters(BiRowFilter, BiRowMapper)
     */
    public <T> Tuple2<List<T>, Jdbc.OutParamResult> listAndGetOutParameters(final Jdbc.BiRowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowMapper, cs.rowMapper);

        return listFirstResultSetAndGetOutParameters(Jdbc.rowCollector(Jdbc.BiRowFilter.ALWAYS_TRUE, rowMapper, Integer.MAX_VALUE));
    }

    /**
     * Executes the stored procedure and returns a filtered result set as a list along with OUT parameters.
     * Uses both a {@code BiRowFilter} and {@code BiRowMapper} that receive the {@code ResultSet}
     * and column labels, allowing for sophisticated filtering and mapping logic.
     *
     * <p>This method is ideal for complex scenarios where both filtering and mapping decisions
     * depend on column metadata or when you need to handle dynamic result set structures.</p>
     *
     * <p>Update counts that precede the first result set are skipped, and any result sets and update counts
     * that follow it are discarded before the OUT parameters are read, because some drivers (notably SQL Server
     * and Oracle) only finalize OUT parameter values once all results have been consumed.</p>
     *
     * <p>With MySQL Connector/J streaming, the remaining results are read and released also when mapping fails; any failure
     * while releasing them is suppressed on the mapping failure. Errors encountered while reading them otherwise propagate.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Filter based on dynamic columns and map accordingly
     * try (CallableQuery query = JdbcUtil.prepareCallableQuery(connection, "{call search_products(?, ?, ?)}")) {
     *     query.setString(1, searchTerm)
     *          .setInt(2, maxResults)
     *          .registerOutParameter(3, Types.INTEGER);   // total matches
     *
     *     Tuple2<List<Product>, Jdbc.OutParamResult> result =
     *         query.listAndGetOutParameters(
     *             (rs, labels) -> {
     *                 // Only include products with a discount if the column exists
     *                 if (labels.contains("discount_percent")) {
     *                     return rs.getDouble("discount_percent") > 0;
     *                 }
     *                 return true;
     *             },
     *             (rs, labels) -> {
     *                 Product p = new Product();
     *                 p.setId(rs.getLong("id"));
     *                 p.setName(rs.getString("name"));
     *                 if (labels.contains("discount_percent")) {
     *                     p.setDiscountPercent(rs.getDouble("discount_percent"));
     *                 }
     *                 return p;
     *             }
     *         );
     *
     *     List<Product> discountedProducts = result._1;
     *     int totalMatches = result._2.getOutParamValue(3);
     * }
     * }</pre>
     *
     * @param <T> the target type for row mapping
     * @param rowFilter the {@code BiRowFilter} that receives ResultSet and column labels. Must not be {@code null}.
     * @param rowMapper the {@code BiRowMapper} that receives ResultSet and column labels. Must not be {@code null}.
     * @return a {@code Tuple2} containing:
     *         <ul>
     *           <li>First element: List of mapped objects from filtered rows (an empty list, never {@code null}, if the procedure produces no result set)</li>
     *           <li>Second element: {@code Jdbc.OutParamResult} containing all OUT parameters</li>
     *         </ul>
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure, draining its remaining results, or reading an OUT parameter fails, or the row
     *         filter or mapper throws {@code SQLException}; also if closing a consumed result set fails
     * @see #listAndGetOutParameters(RowFilter, RowMapper)
     */
    public <T> Tuple2<List<T>, Jdbc.OutParamResult> listAndGetOutParameters(final Jdbc.BiRowFilter rowFilter, final Jdbc.BiRowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);
        checkArgNotNull(rowMapper, cs.rowMapper);

        return listFirstResultSetAndGetOutParameters(Jdbc.rowCollector(rowFilter, rowMapper, Integer.MAX_VALUE));
    }

    /**
     * Executes the stored procedure, collects the rows of its first result set (skipping preceding update counts),
     * discards the remaining results, and then reads the OUT parameters. If the procedure returns no result set, the
     * returned list is empty.
     *
     * @param <T> the element type of the returned list
     * @param rowCollector collects the rows of the first result set
     * @return the collected rows and the OUT parameters
     * @throws SQLException if executing the stored procedure, reading, closing or draining its results, or reading an OUT
     *         parameter fails, or {@code rowCollector} throws {@code SQLException}
     */
    private <T> Tuple2<List<T>, Jdbc.OutParamResult> listFirstResultSetAndGetOutParameters(final Jdbc.ResultExtractor<List<T>> rowCollector)
            throws SQLException {
        ObjIteratorEx<ResultSet> iter = null;
        Map<Object, Object> outputs = null;
        List<T> result = null;
        final JdbcUtil.ResultCapture beans = JdbcUtil.ResultCapture.forBeans(rowCollector);
        Throwable primaryFailure = null;

        final var protection = protectInputs();
        try {
            iter = executeForResultSets();

            if (JdbcUtil.hasNextResultSet(iter)) {
                // As in queryAndGetOutParameters, the iterator owns the result: for a MySQL Connector/J streamed result,
                // closing its wrapper only reads the unread rows, and the iterator discards the remaining results even
                // after a mapping failure. Closing the driver result here would fail while a later result streams.
                result = JdbcUtil.readAndCloseFirstResult(JdbcUtil.nextResultSet(iter), rowCollector, beans);

                // WHY clear iter before draining: hand off ownership so a drain failure does not cause finally to drain a second time.
                final ObjIteratorEx<ResultSet> toDrain = iter;
                iter = null;
                drainRemainingResultsForOutParams(toDrain);
            } else {
                result = new ArrayList<>();
            }

            outputs = JdbcUtil.newOutParameterMap(outParams);
            return Tuple.of(result, JdbcUtil.readOutParameters(stmt, outParams, outputs, result, ResultShape.forExtractor(rowCollector, false), beans));
        } catch (final Throwable e) { // NOSONAR - keep any failure primary over cleanup, also an undeclared checked one (Kotlin, sneaky throw)
            primaryFailure = e;
            throw e;
        } finally {
            try (protection) {
                closeAfterExtraction(iter, outputs, primaryFailure, result, ResultShape.forExtractor(rowCollector, false), beans);
            }
        }
    }

    /**
     * Executes the stored procedure and returns all result sets as lists along with OUT parameters.
     * Each result set is automatically mapped to the specified target type using reflection.
     * This is the simplest way to handle stored procedures that return multiple result sets
     * of the same type.
     *
     * <p>Each result set is processed independently and added to the returned list in the order
     * they are returned by the stored procedure. Empty result sets contribute empty lists without
     * requiring column metadata.</p>
     *
     * <p>Free any {@link java.sql.Array} or {@link java.sql.SQLXML} handles returned as scalar rows or
     * as cells in array, list or map rows. If reading or cleanup prevents delivery, the query frees these
     * handles. Custom row mappers manage their own resources.</p>
     *
     * <p>With MySQL Connector/J streaming, unread rows and remaining results are read and released even when
     * mapping fails; any cleanup failure is suppressed on the mapping failure.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Stored procedure that returns multiple employee groups
     * try (CallableQuery query = JdbcUtil.prepareCallableQuery(connection, "{call get_employees_by_categories(?)}")) {
     *     query.registerOutParameter(1, Types.INTEGER);   // total count
     *
     *     Tuple2<List<List<Employee>>, Jdbc.OutParamResult> result =
     *         query.listAllResultSetsAndGetOutParameters(Employee.class);
     *
     *     List<Employee> managers = result._1.get(0);     // First result set
     *     List<Employee> developers = result._1.get(1);   // Second result set
     *     List<Employee> interns = result._1.get(2);      // Third result set
     *
     *     int totalCount = result._2.getOutParamValue(1);
     *     System.out.println("Total employees: " + totalCount);
     * }
     * }</pre>
     *
     * @param <T> the target type for row mapping across all result sets
     * @param targetType the class to map each row to. Must not be {@code null}.
     *                   Applied to all result sets.
     * @return a {@code Tuple2} containing:
     *         <ul>
     *           <li>First element: List of lists, one per result set</li>
     *           <li>Second element: {@code Jdbc.OutParamResult} containing all OUT parameters</li>
     *         </ul>
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code targetType} is {@code null} or a bean class with invalid property metadata (this query is then
     *         closed); also if a returned row has an unmapped bean column or a scalar target has other than one column
     * @throws SQLException if executing the stored procedure, advancing to the next result set, mapping a row,
     *         or reading an OUT parameter fails
     * @see #listAllResultSetsAndGetOutParameters(RowMapper)
     * @see #queryAllResultSetsAndGetOutParameters(BiResultExtractor)
     */
    public <T> Tuple2<List<List<T>>, Jdbc.OutParamResult> listAllResultSetsAndGetOutParameters(final Class<? extends T> targetType)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();
        checkArgNotNull(targetType, cs.targetType);
        // WHY: Validate bean metadata eagerly before the stored procedure runs (matching listAndGetOutParameters(Class)),
        // and reuse the resulting BiRowMapper across every ResultSet (BiRowMapper.to(Class) refreshes layouts per ResultSet).
        return extractAllResultSetsAndGetOutParameters(Jdbc.rowCollector(Jdbc.BiRowFilter.ALWAYS_TRUE, rowMapperOrClose(targetType), Integer.MAX_VALUE));
    }

    /**
     * Executes the stored procedure and returns all result sets as lists along with OUT parameters.
     * Each result set is mapped using the provided {@code RowMapper}, giving you full control
     * over how each row in each result set is converted to objects.
     *
     * <p>The same {@code RowMapper} is applied to all result sets, so this method is best used
     * when all result sets have the same structure or when the mapper can handle variations.</p>
     *
     * <p>Handle ownership follows {@link Jdbc.ResultExtractor#toList(Jdbc.RowMapper)} for each result set.
     * A failure before delivery, including an OUT read failure, releases handles read by {@link Jdbc.Columns.ColumnOne#GET_BLOB},
     * {@link Jdbc.Columns.ColumnOne#GET_CLOB}, {@link Jdbc.Columns.ColumnOne#GET_OBJECT} and {@link Jdbc.Columns.ColumnOne#get(Class)}.
     * Free returned arrays, LOBs and SQLXML after use and close returned result sets.</p>
     *
     * <p>With MySQL Connector/J streaming, unread rows and remaining results are read and released even when
     * mapping fails; any cleanup failure is suppressed on the mapping failure.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Process multiple result sets with custom mapping
     * try (CallableQuery query = JdbcUtil.prepareCallableQuery(connection, "{call generate_reports(?, ?)}")) {
     *     query.setDate(1, reportDate)
     *          .registerOutParameter(2, Types.VARCHAR);   // report status
     *
     *     Tuple2<List<List<ReportRow>>, Jdbc.OutParamResult> result =
     *         query.listAllResultSetsAndGetOutParameters(rs -> {
     *             ReportRow row = new ReportRow();
     *             row.setCategory(rs.getString("category"));
     *             row.setValue(rs.getBigDecimal("value"));
     *             row.setPercentage(rs.getDouble("percentage"));
     *             return row;
     *         });
     *
     *     List<ReportRow> salesReport = result._1.get(0);
     *     List<ReportRow> inventoryReport = result._1.get(1);
     *     List<ReportRow> expenseReport = result._1.get(2);
     *
     *     String status = result._2.getOutParamValue(2);
     * }
     * }</pre>
     *
     * @param <T> the target type for row mapping across all result sets
     * @param rowMapper the {@code RowMapper} to apply to each row in all result sets. Must not be {@code null}.
     * @return a {@code Tuple2} containing:
     *         <ul>
     *           <li>First element: List of lists, one per result set</li>
     *           <li>Second element: {@code Jdbc.OutParamResult} containing all OUT parameters</li>
     *         </ul>
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure, advancing to the next result set, or reading an
     *         OUT parameter fails, or the row mapper throws {@code SQLException}
     * @see #listAllResultSetsAndGetOutParameters(Class)
     * @see #listAllResultSetsAndGetOutParameters(RowFilter, RowMapper)
     */
    public <T> Tuple2<List<List<T>>, Jdbc.OutParamResult> listAllResultSetsAndGetOutParameters(final Jdbc.RowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowMapper, cs.rowMapper);

        final Jdbc.ResultExtractor<List<T>> extractor = Jdbc.ResultExtractor.toList(rowMapper);
        return extractAllResultSetsAndGetOutParameters(extractor);
    }

    /**
     * Executes the stored procedure and returns all filtered result sets as lists along with OUT parameters.
     * Each result set is filtered using the provided {@code RowFilter} before mapping with the {@code RowMapper}.
     * This allows you to selectively process rows across multiple result sets.
     *
     * <p>The same filter and mapper are applied to all result sets. Rows that don't pass the filter
     * are not mapped, reducing object creation. Every source row is still fetched and tested in Java; use
     * filtering inside the stored procedure when the database should return fewer rows. Handle ownership follows
     * {@link #listAllResultSetsAndGetOutParameters(RowMapper)}.</p>
     *
     * <p>With MySQL Connector/J streaming, unread rows and remaining results are read and released even when
     * filtering or mapping fails; any cleanup failure is suppressed on the primary failure.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Filter and process only significant transactions across multiple accounts
     * try (CallableQuery query = JdbcUtil.prepareCallableQuery(connection, "{call get_all_transactions(?, ?)}")) {
     *     query.setDate(1, startDate)
     *          .registerOutParameter(2, Types.INTEGER);   // total transactions
     *
     *     Tuple2<List<List<PaymentTransaction>>, Jdbc.OutParamResult> result =
     *         query.listAllResultSetsAndGetOutParameters(
     *             rs -> rs.getBigDecimal("amount").compareTo(new BigDecimal("1000")) >= 0,
     *             rs -> new PaymentTransaction(
     *                 rs.getLong("id"),
     *                 rs.getBigDecimal("amount"),
     *                 rs.getTimestamp("transaction_date")
     *             )
     *         );
     *
     *     // Each list contains only transactions >= $1000
     *     List<PaymentTransaction> checkingTransactions = result._1.get(0);
     *     List<PaymentTransaction> savingsTransactions = result._1.get(1);
     *     List<PaymentTransaction> creditTransactions = result._1.get(2);
     *
     *     int totalTransactions = result._2.getOutParamValue(2);
     * }
     * }</pre>
     *
     * @param <T> the target type for row mapping across all result sets
     * @param rowFilter the {@code RowFilter} to apply to each row in all result sets. Must not be {@code null}.
     * @param rowMapper the {@code RowMapper} to apply to filtered rows. Must not be {@code null}.
     * @return a {@code Tuple2} containing:
     *         <ul>
     *           <li>First element: List of lists of filtered and mapped objects</li>
     *           <li>Second element: {@code Jdbc.OutParamResult} containing all OUT parameters</li>
     *         </ul>
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure, advancing to the next result set, or reading an
     *         OUT parameter fails, or the row filter or mapper throws {@code SQLException}
     * @see #listAllResultSetsAndGetOutParameters(BiRowFilter, BiRowMapper)
     */
    public <T> Tuple2<List<List<T>>, Jdbc.OutParamResult> listAllResultSetsAndGetOutParameters(final Jdbc.RowFilter rowFilter,
            final Jdbc.RowMapper<? extends T> rowMapper) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);
        checkArgNotNull(rowMapper, cs.rowMapper);

        final Jdbc.ResultExtractor<List<T>> extractor = Jdbc.ResultExtractor.toList(rowFilter, rowMapper);
        return extractAllResultSetsAndGetOutParameters(extractor);
    }

    /**
     * Executes the stored procedure and returns all result sets as lists along with OUT parameters.
     * Uses a {@code BiRowMapper} that receives both the {@code ResultSet} and column labels for
     * each result set, enabling dynamic mapping based on result set structure.
     *
     * <p>This method is particularly useful when different result sets have different structures
     * but can be mapped to the same target type, or when mapping logic depends on column metadata.</p>
     *
     * <p>With MySQL Connector/J streaming, unread rows and remaining results are read and released even when
     * mapping fails; any cleanup failure is suppressed on the mapping failure.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Handle result sets with varying columns
     * try (CallableQuery query = JdbcUtil.prepareCallableQuery(connection, "{call get_hierarchical_data(?)}")) {
     *     query.setString(1, rootId);
     *
     *     Tuple2<List<List<Node>>, Jdbc.OutParamResult> result =
     *         query.listAllResultSetsAndGetOutParameters((rs, labels) -> {
     *             Node node = new Node();
     *             node.setId(rs.getString("id"));
     *             node.setName(rs.getString("name"));
     *
     *             // Different result sets may have different attributes
     *             if (labels.contains("parent_id")) {
     *                 node.setParentId(rs.getString("parent_id"));
     *             }
     *             if (labels.contains("level")) {
     *                 node.setLevel(rs.getInt("level"));
     *             }
     *             if (labels.contains("children_count")) {
     *                 node.setChildrenCount(rs.getInt("children_count"));
     *             }
     *
     *             return node;
     *         });
     *
     *     List<Node> rootNodes = result._1.get(0);
     *     List<Node> childNodes = result._1.get(1);
     *     List<Node> leafNodes = result._1.get(2);
     * }
     * }</pre>
     *
     * @param <T> the target type for row mapping across all result sets
     * @param rowMapper the {@code BiRowMapper} that receives ResultSet and column labels. Must not be {@code null}.
     * @return a {@code Tuple2} containing:
     *         <ul>
     *           <li>First element: List of lists, one per result set</li>
     *           <li>Second element: {@code Jdbc.OutParamResult} containing all OUT parameters</li>
     *         </ul>
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code rowMapper} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure, advancing to the next result set, or reading an
     *         OUT parameter fails, or the row mapper throws {@code SQLException}
     * @see #listAllResultSetsAndGetOutParameters(RowMapper)
     */
    public <T> Tuple2<List<List<T>>, Jdbc.OutParamResult> listAllResultSetsAndGetOutParameters(final Jdbc.BiRowMapper<? extends T> rowMapper)
            throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowMapper, cs.rowMapper);

        return extractAllResultSetsAndGetOutParameters(Jdbc.rowCollector(Jdbc.BiRowFilter.ALWAYS_TRUE, rowMapper, Integer.MAX_VALUE));
    }

    /**
     * Executes the stored procedure and returns all filtered result sets as lists along with OUT parameters.
     * Uses both a {@code BiRowFilter} and {@code BiRowMapper} that receive the {@code ResultSet} and
     * column labels, providing maximum flexibility for filtering and mapping across multiple result sets
     * with potentially different structures.
     *
     * <p>This is the most powerful list method, allowing you to handle complex scenarios where
     * each result set may have different columns and require different filtering/mapping logic
     * based on those columns.</p>
     *
     * <p>With MySQL Connector/J streaming, unread rows and remaining results are read and released even when
     * filtering or mapping fails; any cleanup failure is suppressed on the primary failure.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Complex filtering and mapping across heterogeneous result sets
     * try (CallableQuery query = JdbcUtil.prepareCallableQuery(connection, "{call analyze_customer_360(?)}")) {
     *     query.setLong(1, customerId);
     *
     *     Tuple2<List<List<CustomerData>>, Jdbc.OutParamResult> result =
     *         query.listAllResultSetsAndGetOutParameters(
     *             (rs, labels) -> {
     *                 // Filter based on available columns
     *                 if (labels.contains("is_active")) {
     *                     return rs.getBoolean("is_active");
     *                 } else if (labels.contains("status")) {
     *                     return "ACTIVE".equals(rs.getString("status"));
     *                 }
     *                 return true;  // Include all rows if no status column
     *             },
     *             (rs, labels) -> {
     *                 CustomerData data = new CustomerData();
     *                 data.setType(determineTypeFromColumns(labels));
     *
     *                 // Map common fields
     *                 if (labels.contains("id")) data.setId(rs.getLong("id"));
     *                 if (labels.contains("value")) data.setValue(rs.getBigDecimal("value"));
     *
     *                 // Map type-specific fields
     *                 if (labels.contains("order_date")) {
     *                     data.setDate(rs.getTimestamp("order_date"));
     *                     data.setDescription(rs.getString("product_name"));
     *                 } else if (labels.contains("interaction_date")) {
     *                     data.setDate(rs.getTimestamp("interaction_date"));
     *                     data.setDescription(rs.getString("interaction_type"));
     *                 }
     *
     *                 return data;
     *             }
     *         );
     *
     *     List<CustomerData> orders = result._1.get(0);
     *     List<CustomerData> interactions = result._1.get(1);
     *     List<CustomerData> preferences = result._1.get(2);
     * }
     * }</pre>
     *
     * @param <T> the target type for row mapping across all result sets
     * @param rowFilter the {@code BiRowFilter} that receives ResultSet and column labels. Must not be {@code null}.
     * @param rowMapper the {@code BiRowMapper} that receives ResultSet and column labels. Must not be {@code null}.
     * @return a {@code Tuple2} containing:
     *         <ul>
     *           <li>First element: List of lists of filtered and mapped objects</li>
     *           <li>Second element: {@code Jdbc.OutParamResult} containing all OUT parameters</li>
     *         </ul>
     * @throws IllegalStateException if this query has already been closed
     * @throws IllegalArgumentException if {@code rowFilter} or {@code rowMapper} is {@code null}; this query is closed before the exception is thrown
     * @throws SQLException if executing the stored procedure, advancing to the next result set, or reading an
     *         OUT parameter fails, or the row filter or mapper throws {@code SQLException}
     * @see #listAllResultSetsAndGetOutParameters(RowFilter, RowMapper)
     */
    public <T> Tuple2<List<List<T>>, Jdbc.OutParamResult> listAllResultSetsAndGetOutParameters(final Jdbc.BiRowFilter rowFilter,
            final Jdbc.BiRowMapper<? extends T> rowMapper) throws IllegalStateException, IllegalArgumentException, SQLException {
        assertNotClosed();

        checkArgNotNull(rowFilter, cs.rowFilter);
        checkArgNotNull(rowMapper, cs.rowMapper);

        return extractAllResultSetsAndGetOutParameters(Jdbc.rowCollector(rowFilter, rowMapper, Integer.MAX_VALUE));
    }

    /**
     * Closes the underlying {@code CallableStatement} after clearing its parameters.
     * This method is called automatically after query execution unless
     * {@code closeAfterExecution(false)} has been set.
     *
     * <p>The method performs the following cleanup operations:</p>
     * <ol>
     *   <li>Calls {@code clearParameters()} on the {@code CallableStatement}; a warning is
     *       logged if it throws {@link SQLException}, a {@link RuntimeException} or a checked exception it does not
     *       declare, and that exception is not propagated (an {@link Error} is, once the statement is closed)</li>
     *   <li>Delegates to {@code super.closeStatement()}, which restores the statement properties this query
     *       changed (such as the fetch direction) and then closes the statement</li>
     * </ol>
     *
     * <p>If both steps throw an {@link Error}, the first one is thrown with the second suppressed on it, unless only the
     * second is a {@link VirtualMachineError}, which then takes precedence.</p>
     *
     * <p>{@link #close()} ensures this cleanup is invoked at most once for this query.</p>
     *
     * @see #closeAfterExecution(boolean)
     */
    @Override
    protected void closeStatement() {
        Throwable primaryError = null;
        try {
            clearParametersOnClose();
        } catch (final Throwable e) { // NOSONAR - preserve a failure of either the driver or the warning logger
            primaryError = e;
            throw e;
        } finally {
            try {
                super.closeStatement();
            } catch (final Throwable closeError) { // NOSONAR - best-effort cleanup can also fail while logging
                JdbcFailures.propagateCleanupFailure(primaryError, closeError);
            }
        }
    }

    private void clearParametersOnClose() {
        try {
            stmt.clearParameters();
        } catch (final Throwable e) { // NOSONAR - handle undeclared checked exceptions like other driver exceptions
            logResetFailure(e, "Failed to clear parameters");
        }
    }

    /**
     * Drains any remaining result sets and update counts from this CallableStatement so OUT
     * parameter values become reliably available. Per JDBC spec, OUT params produced by a
     * stored procedure are only guaranteed to be final once all results have been processed —
     * SQL Server and Oracle in particular will report null/stale OUT values if extra result sets
     * or update counts remain in the call's buffer.
     *
     * <p>Closing the iterator drains MySQL Connector/J streaming results. Other drivers need an explicit drain.
     * The caller transfers ownership by clearing its iterator reference before calling this method so that
     * cleanup of a reusable query never drains the statement a second time after either success or failure.</p>
     *
     * @param iter the result-set iterator created for the current call
     * @throws SQLException if reading, advancing through or closing the remaining results fails
     */
    private void drainRemainingResultsForOutParams(final ObjIteratorEx<ResultSet> iter) throws SQLException {
        // Unwrapped for both modes (like JdbcUtil.hasNextResultSet), so a failing closeResource() keeps this method's
        // SQLException contract whichever branch drains the rest.
        try {
            iter.closeResource();
        } catch (final UncheckedSQLException e) {
            throw JdbcFailures.sqlCause(e);
        }

        // WHY: a streamed statement was read to its end by closeResource(); advancing it again is not part of the
        // Connector/J streaming protocol (4.10.0 discarded the remaining results from the statement first, and the
        // iterator's close then asked the already exhausted streamed statement for more results on every such read).
        // The iterator's own cached decision is used rather than a second detection, which could disagree with it (a
        // transient getConnection()/getMetaData() failure reads as "not streaming") and so either advance a streamed
        // statement again or leave the remaining results of a not streamed one unread.
        if (!JdbcUtil.streamsMySqlResults(iter)) {
            JdbcUtil.discardRemainingResults(stmt, false, null);
        }
    }
}
