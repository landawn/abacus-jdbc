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
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.sql.CallableStatement;
import java.sql.Types;

/**
 * Declares an {@code OUT} or {@code INOUT} parameter for a stored-procedure DAO method.
 *
 * <p>Each annotation instance identifies the parameter by name or position and supplies the
 * JDBC {@link Types SQL type} used when registering it on the underlying
 * {@link CallableStatement}. The integer is forwarded to the driver without framework validation;
 * it is normally a {@link Types} constant, although a driver may also accept its own vendor-specific
 * type code.</p>
 *
 * <p>The annotation is placed on a stored-procedure DAO method (per its
 * {@link ElementType#METHOD METHOD} target) and is {@link Repeatable repeatable}: declaring several
 * {@code @OutParameter}s on the same method collects them into an {@link OutParameters}. Exactly one
 * of {@link #name()} or {@link #position()} must be supplied on each instance ({@link #position()} must
 * be {@code >= 1} when specified and cannot be set alongside {@link #name()}), while {@link #sqlType()}
 * is always mandatory. Optionally, {@link #scale()} (for {@code DECIMAL}/{@code NUMERIC} types) or
 * {@link #typeName()} (for user-defined types such as {@code STRUCT}/{@code ARRAY}/{@code REF}) may be
 * provided, but not both on the same annotation. The accompanying {@link Query @Query} should declare
 * {@code procedure = true} and a {@code QueryOperation} that retrieves the OUT values (for example
 * {@code QueryOperation.executeAndGetOutParameters}).</p>
 *
 * <p>OUT-parameter names and positive positions must be unique within a method, and all
 * {@code @OutParameter} annotations on a method must use the same style (either all named or all
 * positional). Declaring an {@code @OutParameter} on a non-procedure query, repeating a name or
 * position, mixing named ({@link #name()}) and positional ({@link #position()}) declarations on the
 * same method, specifying an invalid name/position combination, setting {@link #scale()} to a value
 * less than {@code -1}, supplying a blank (whitespace-only) {@link #typeName()}, or setting both
 * {@link #scale()} and {@link #typeName()} simultaneously fails DAO initialization with
 * {@code UnsupportedOperationException}.</p>
 *
 * <p><b>Usage Example:</b></p>
 * <pre>{@code
 * @Query(value = "{call calculate_discount(?, ?, ?, ?)}",
 *        procedure = true, op = QueryOperation.executeAndGetOutParameters)
 * @OutParameter(name = "discount",   sqlType = Types.DECIMAL, scale = 2)
 * @OutParameter(name = "finalPrice", sqlType = Types.DECIMAL, scale = 2)
 * Jdbc.OutParamResult calculateDiscount(
 *         @Bind("price")      BigDecimal price,
 *         @Bind("customerId") long       customerId) throws SQLException;
 * }</pre>
 *
 * @see Query
 * @see OutParameters
 * @see CallableStatement#registerOutParameter(String, int)
 * @see CallableStatement#registerOutParameter(String, int, int)
 * @see CallableStatement#registerOutParameter(String, int, String)
 * @see CallableStatement#registerOutParameter(int, int)
 * @see CallableStatement#registerOutParameter(int, int, int)
 * @see CallableStatement#registerOutParameter(int, int, String)
 * @see Types
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
@Repeatable(OutParameters.class)
public @interface OutParameter {

    /**
     * Specifies the name of the output parameter.
     * Use this for named parameters in the stored procedure call.
     *
     * <p>Exactly one of {@code name} or {@code position} must be specified for a given
     * {@code @OutParameter}; supplying both (for example setting {@code position} alongside {@code name}),
     * or neither, fails with {@code UnsupportedOperationException} at DAO initialization time. Mixing
     * named ({@code name}) and positional ({@code position}) {@code @OutParameter} annotations on the
     * same method is likewise rejected at DAO creation with {@code UnsupportedOperationException}. Named
     * parameters are generally preferred for readability and maintainability when the JDBC driver and
     * procedure support them.</p>
     *
     * <p>A supplied name must be nonblank. The proxy passes it directly to the matching
     * {@link CallableStatement#registerOutParameter(String, int)} overload (including the
     * {@link #scale()} or {@link #typeName()} overloads when specified), so it must match the
     * procedure's parameter name.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @Query(value = "{call calculate_discount(?, ?, ?, ?)}",
     *        procedure = true, op = QueryOperation.executeAndGetOutParameters)
     * @OutParameter(name = "discount", sqlType = Types.DECIMAL)
     * @OutParameter(name = "finalPrice", sqlType = Types.DECIMAL)
     * Jdbc.OutParamResult calculateDiscount(
     *     @Bind("price") BigDecimal price,
     *     @Bind("customerId") long customerId
     * ) throws SQLException;
     * }</pre>
     *
     * @return the parameter name; empty string when {@link #position()} is used instead
     * @see CallableStatement#registerOutParameter(String, int)
     */
    String name() default "";

    /**
     * Specifies the position of the output parameter.
     * Use this for positional parameters in the stored procedure call.
     *
     * <p>Positions start from {@code 1}, following JDBC convention: {@code position} must be
     * {@code >= 1} when specified (a value of {@code 0} or any negative value when {@link #name()} is
     * empty is rejected). Exactly one of {@code name} or {@code position} must be specified for a given
     * {@code @OutParameter} — {@code position} cannot be set alongside {@code name}, and supplying both
     * or neither fails with {@code UnsupportedOperationException} at DAO initialization time. Mixing
     * positional ({@code position}) and named ({@code name}) {@code @OutParameter} annotations on the
     * same method is likewise rejected at DAO creation with {@code UnsupportedOperationException}.</p>
     *
     * <p>Position-based parameters are useful when:</p>
     * <ul>
     *   <li>The stored procedure doesn't support named parameters</li>
     *   <li>You're working with legacy procedures</li>
     *   <li>The database doesn't support named parameters</li>
     * </ul>
     *
     * <p>Declared positions only register OUT parameters; they do not move the IN arguments. In positional
     * procedure SQL the method's arguments (no {@code @Bind}, no {@code Map}) are bound to positions {@code 1..n} in
     * method-parameter order, so every OUT-only position must come after all IN positions (an INOUT
     * parameter takes its input from the argument bound at its position). Otherwise bind the IN arguments
     * by name with {@code @Bind} and declare the OUT parameters by {@link #name()}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @Query(value = "{call sp_analyze_customer(?, ?, ?, ?)}",
     *        procedure = true, op = QueryOperation.executeAndGetOutParameters)
     * @OutParameter(position = 2, sqlType = Types.VARCHAR)  // status
     * @OutParameter(position = 3, sqlType = Types.DECIMAL)  // credit_score
     * @OutParameter(position = 4, sqlType = Types.DATE)     // last_purchase
     * Jdbc.OutParamResult analyzeCustomer(long customerId) throws SQLException;
     * }</pre>
     *
     * @return the parameter position (1-based); {@code -1} (default) when {@link #name()} is used instead
     * @see CallableStatement#registerOutParameter(int, int)
     */
    int position() default -1;

    /**
     * Specifies the SQL type of the output parameter. Normally this is one of the constants defined
     * in {@link java.sql.Types}. The framework forwards the value unchanged, so a vendor-specific
     * integer type code may also be used when the JDBC driver supports it.
     *
     * <p>Common SQL types include:</p>
     * <ul>
     *   <li>{@link Types#VARCHAR} - String values</li>
     *   <li>{@link Types#INTEGER} - Integer values</li>
     *   <li>{@link Types#DECIMAL} or {@link Types#NUMERIC} - Decimal numbers</li>
     *   <li>{@link Types#DATE}, {@link Types#TIME}, {@link Types#TIMESTAMP} - Date/time values</li>
     *   <li>{@link Types#BOOLEAN} - Boolean values</li>
     *   <li>{@link Types#CLOB} - Character large objects</li>
     *   <li>{@link Types#BLOB} - Binary large objects</li>
     * </ul>
     *
     * <p>The SQL type must match the actual type of the output parameter in the stored procedure.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @OutParameter(name = "message", sqlType = Types.VARCHAR)
     * @OutParameter(name = "count", sqlType = Types.INTEGER)
     * @OutParameter(name = "amount", sqlType = Types.DECIMAL)
     * @OutParameter(name = "processDate", sqlType = Types.TIMESTAMP)
     * @OutParameter(name = "isActive", sqlType = Types.BOOLEAN)
     * }</pre>
     *
     * <p>This element has no default value and must be specified for every {@code @OutParameter}.</p>
     *
     * @return the SQL type code, normally a constant from {@link java.sql.Types}
     * @see Types
     */
    int sqlType();

    /**
     * Specifies the desired number of digits to the right of the decimal point for numeric output
     * parameters ({@link Types#DECIMAL} or {@link Types#NUMERIC}).
     *
     * <p>When {@code scale >= 0}, the proxy registers the parameter via
     * {@link CallableStatement#registerOutParameter(String, int, int)} (for named parameters) or
     * {@link CallableStatement#registerOutParameter(int, int, int)} (for positional parameters). When
     * left at the default {@code -1}, no scale is passed to the JDBC driver. Supplying a value less
     * than {@code -1} fails DAO initialization with {@code UnsupportedOperationException}.</p>
     *
     * <p>Setting both {@code scale >= 0} and a non-empty {@link #typeName()} on the same
     * {@code @OutParameter} is rejected at DAO creation with {@code UnsupportedOperationException}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @OutParameter(name = "discount", sqlType = Types.DECIMAL, scale = 2)
     * @OutParameter(name = "rate", sqlType = Types.NUMERIC, scale = 4)
     * }</pre>
     *
     * @return the non-negative decimal scale ({@code >= 0}) for {@code DECIMAL}/{@code NUMERIC}
     *         parameters, or {@code -1} (default) when no scale is specified
     * @see CallableStatement#registerOutParameter(String, int, int)
     * @see CallableStatement#registerOutParameter(int, int, int)
     * @see #typeName()
     */
    int scale() default -1;

    /**
     * Specifies the fully-qualified SQL name of a user-defined output parameter type (UDT), such as
     * a {@link Types#STRUCT}, {@link Types#ARRAY}, or {@link Types#REF} type.
     *
     * <p>When non-empty, the proxy registers the parameter via
     * {@link CallableStatement#registerOutParameter(String, int, String)} (for named parameters) or
     * {@link CallableStatement#registerOutParameter(int, int, String)} (for positional parameters).
     * When left at the default empty string ({@code ""}), no SQL type name is passed to the JDBC
     * driver. A non-empty blank (whitespace-only) {@code typeName} fails DAO initialization with
     * {@code UnsupportedOperationException}.</p>
     *
     * <p>Setting both a non-empty {@code typeName} and {@link #scale()} ({@code >= 0}) on the same
     * {@code @OutParameter} is rejected at DAO creation with {@code UnsupportedOperationException}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * @OutParameter(name = "address", sqlType = Types.STRUCT, typeName = "SCHEMA.ADDRESS_TYPE")
     * @OutParameter(name = "customerIds", sqlType = Types.ARRAY, typeName = "SCHEMA.ID_ARRAY")
     * }</pre>
     *
     * @return the SQL type name for user-defined types ({@code STRUCT}/{@code ARRAY}/{@code REF}),
     *         or {@code ""} (default) when no type name is specified
     * @see CallableStatement#registerOutParameter(String, int, String)
     * @see CallableStatement#registerOutParameter(int, int, String)
     * @see #scale()
     */
    String typeName() default "";
}
