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
package com.landawn.abacus.jdbc.dao;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.AbstractQuery;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Fn;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Strings;
import com.landawn.abacus.util.u.Nullable;
import com.landawn.abacus.util.u.Optional;
import com.landawn.abacus.util.u.OptionalBoolean;
import com.landawn.abacus.util.u.OptionalByte;
import com.landawn.abacus.util.u.OptionalChar;
import com.landawn.abacus.util.u.OptionalDouble;
import com.landawn.abacus.util.u.OptionalFloat;
import com.landawn.abacus.util.u.OptionalInt;
import com.landawn.abacus.util.u.OptionalLong;
import com.landawn.abacus.util.u.OptionalShort;

/**
 * Read capability of {@link CrudDao}: id-based reads ({@code get}/{@code getOrNull}/{@code batchGet}),
 * {@code exists}/{@code count} by id, {@code queryForXxx(propName, id)}, and {@code refresh}.
 * Extends {@link ReadOps}.
 *
 * <p>For non-unique single-property queries ({@code queryForBoolean} through {@code queryForSingleNonNull}), if more than
 * one record matches {@code id} (for example, on a table or view without a unique key), only the first record is read;
 * use {@link #queryForUniqueValue} or {@link #queryForUniqueNonNull} when uniqueness must be enforced.</p>
 *
 * @param <T> entity type
 * @param <ID> id type
 * @param <TD> self DAO type
 * @see CrudDao
 */
@SuppressWarnings({ "RedundantThrows", "resource" })
sealed interface CrudReadOps<T, ID, TD extends DaoBase<T, TD>> extends ReadOps<T, TD> permits CrudDao, NonUpdateCrudDao, ReadOnlyCrudDao, UncheckedCrudReadOps {

    /**
     * Queries for a boolean value from a single property of the entity with the specified ID.
     * Returns an empty {@code OptionalBoolean} only when no record matches the given id. If a matching record's value is SQL {@code null},
     * the returned optional is <i>present</i> and holds the primitive default ({@code false}); use
     * {@link #queryForSingleValue(String, Object, Class)} to distinguish SQL {@code null} from a real {@code false}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalBoolean isActive = userDao.queryForBoolean("isActive", userId);
     * if (isActive.isPresent() && isActive.getAsBoolean()) {
     *     System.out.println("User is active");
     * }
     * }</pre>
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return an {@code OptionalBoolean} holding the selected value when a record matches the id (present, holding the primitive default {@code false} when the value is SQL {@code null}), or an empty {@code OptionalBoolean} when no record matches the id
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForBoolean()
     */
    OptionalBoolean queryForBoolean(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries for a char value from a single property of the entity with the specified ID.
     * Returns an empty {@code OptionalChar} only when no record matches the given id. If a matching record's value is SQL {@code null}
     * or an empty string, the returned optional is <i>present</i> and holds the primitive default ({@code (char) 0}); use
     * {@link #queryForSingleValue(String, Object, Class)} with {@code Character.class} to distinguish SQL {@code null} or an empty
     * string from a real {@code (char) 0}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalChar grade = studentDao.queryForChar("grade", studentId);
     * grade.ifPresent(g -> System.out.println("Student grade: " + g));
     * }</pre>
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return an {@code OptionalChar} holding the selected value when a record matches the id (present, holding the primitive default {@code (char) 0} when the value is SQL {@code null} or an empty string), or an empty {@code OptionalChar} when no record matches the id
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForChar()
     */
    OptionalChar queryForChar(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries for a byte value from a single property of the entity with the specified ID.
     * Returns an empty {@code OptionalByte} only when no record matches the given id. If a matching record's value is SQL {@code null},
     * the returned optional is <i>present</i> and holds the primitive default ({@code 0}); use
     * {@link #queryForSingleValue(String, Object, Class)} to distinguish SQL {@code null} from a real {@code 0}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalByte flags = entityDao.queryForByte("flags", entityId);
     * byte flagValue = flags.orElse((byte) 0);
     * }</pre>
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return an {@code OptionalByte} holding the selected value when a record matches the id (present, holding the primitive default {@code 0} when the value is SQL {@code null}), or an empty {@code OptionalByte} when no record matches the id
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForByte()
     */
    OptionalByte queryForByte(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries for a short value from a single property of the entity with the specified ID.
     * Returns an empty {@code OptionalShort} only when no record matches the given id. If a matching record's value is SQL {@code null},
     * the returned optional is <i>present</i> and holds the primitive default ({@code 0}); use
     * {@link #queryForSingleValue(String, Object, Class)} to distinguish SQL {@code null} from a real {@code 0}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalShort port = serverDao.queryForShort("port", serverId);
     * short portNumber = port.orElse((short) 8080);
     * }</pre>
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return an {@code OptionalShort} holding the selected value when a record matches the id (present, holding the primitive default {@code 0} when the value is SQL {@code null}), or an empty {@code OptionalShort} when no record matches the id
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForShort()
     */
    OptionalShort queryForShort(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries for an integer value from a single property of the entity with the specified ID.
     * Returns an empty {@code OptionalInt} only when no record matches the given id. If a matching record's value is SQL {@code null},
     * the returned optional is <i>present</i> and holds the primitive default ({@code 0}); use
     * {@link #queryForSingleValue(String, Object, Class)} to distinguish SQL {@code null} from a real {@code 0}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalInt age = userDao.queryForInt("age", userId);
     * int userAge = age.orElse(0);
     * }</pre>
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return an {@code OptionalInt} holding the selected value when a record matches the id (present, holding the primitive default {@code 0} when the value is SQL {@code null}), or an empty {@code OptionalInt} when no record matches the id
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForInt()
     */
    OptionalInt queryForInt(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries for a long value from a single property of the entity with the specified ID.
     * Returns an empty {@code OptionalLong} only when no record matches the given id. If a matching record's value is SQL {@code null},
     * the returned optional is <i>present</i> and holds the primitive default ({@code 0L}); use
     * {@link #queryForSingleValue(String, Object, Class)} to distinguish SQL {@code null} from a real {@code 0L}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalLong lastLoginTime = userDao.queryForLong("lastLoginTimestamp", userId);
     * lastLoginTime.ifPresent(time -> System.out.println("Last login: " + new java.util.Date(time)));
     * }</pre>
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return an {@code OptionalLong} holding the selected value when a record matches the id (present, holding the primitive default {@code 0L} when the value is SQL {@code null}), or an empty {@code OptionalLong} when no record matches the id
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForLong()
     */
    OptionalLong queryForLong(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries for a float value from a single property of the entity with the specified ID.
     * Returns an empty {@code OptionalFloat} only when no record matches the given id. If a matching record's value is SQL {@code null},
     * the returned optional is <i>present</i> and holds the primitive default ({@code 0f}); use
     * {@link #queryForSingleValue(String, Object, Class)} to distinguish SQL {@code null} from a real {@code 0f}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalFloat rating = productDao.queryForFloat("rating", productId);
     * float productRating = rating.orElse(0.0f);
     * }</pre>
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return an {@code OptionalFloat} holding the selected value when a record matches the id (present, holding the primitive default {@code 0f} when the value is SQL {@code null}), or an empty {@code OptionalFloat} when no record matches the id
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForFloat()
     */
    OptionalFloat queryForFloat(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries for a double value from a single property of the entity with the specified ID.
     * Returns an empty {@code OptionalDouble} only when no record matches the given id. If a matching record's value is SQL {@code null},
     * the returned optional is <i>present</i> and holds the primitive default ({@code 0d}); use
     * {@link #queryForSingleValue(String, Object, Class)} to distinguish SQL {@code null} from a real {@code 0d}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OptionalDouble balance = accountDao.queryForDouble("balance", accountId);
     * double amount = balance.orElse(0.0);
     * }</pre>
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return an {@code OptionalDouble} holding the selected value when a record matches the id (present, holding the primitive default {@code 0d} when the value is SQL {@code null}), or an empty {@code OptionalDouble} when no record matches the id
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForDouble()
     */
    OptionalDouble queryForDouble(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries for a String value from a single property of the entity with the specified ID.
     * Returns a {@code Nullable} containing the value, which can be {@code null} if the database value is {@code null}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<String> email = userDao.queryForString("email", userId);
     * String userEmail = email.orElseIfNull("no-email@example.com");
     * }</pre>
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return a present {@code Nullable} holding the {@code String} value (possibly {@code null} for a SQL {@code NULL}) when a record matches {@code id}, or {@code Nullable.empty()} if no record matches
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForString()
     */
    Nullable<String> queryForString(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries for a Date value from a single property of the entity with the specified ID.
     * Returns a {@code Nullable} containing the value, which can be {@code null} if the database value is {@code null}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<java.sql.Date> birthDate = userDao.queryForDate("birthDate", userId);
     * birthDate.ifNotNull(date -> System.out.println("Birth date: " + date));
     * }</pre>
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return a present {@code Nullable} holding the {@code Date} value (possibly {@code null} for a SQL {@code NULL}) when a record matches {@code id}, or {@code Nullable.empty()} if no record matches
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForDate()
     */
    Nullable<java.sql.Date> queryForDate(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries for a Time value from a single property of the entity with the specified ID.
     * Returns a {@code Nullable} containing the value, which can be {@code null} if the database value is {@code null}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<java.sql.Time> startTime = scheduleDao.queryForTime("startTime", scheduleId);
     * startTime.ifNotNull(time -> System.out.println("Start time: " + time));
     * }</pre>
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return a present {@code Nullable} holding the {@code Time} value (possibly {@code null} for a SQL {@code NULL}) when a record matches {@code id}, or {@code Nullable.empty()} if no record matches
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForTime()
     */
    Nullable<java.sql.Time> queryForTime(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries for a Timestamp value from a single property of the entity with the specified ID.
     * Returns a {@code Nullable} containing the value, which can be {@code null} if the database value is {@code null}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<java.sql.Timestamp> lastModified = userDao.queryForTimestamp("lastModified", userId);
     * lastModified.ifNotNull(ts -> System.out.println("Last modified: " + ts));
     * }</pre>
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return a present {@code Nullable} holding the {@code Timestamp} value (possibly {@code null} for a SQL {@code NULL}) when a record matches {@code id}, or {@code Nullable.empty()} if no record matches
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForTimestamp()
     */
    Nullable<java.sql.Timestamp> queryForTimestamp(final String singleSelectPropName, final ID id)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries for a byte array value from a single property of the entity with the specified ID.
     * Returns a {@code Nullable} containing the value, which can be {@code null} if the database value is {@code null}.
     * This is typically used for BLOB data.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<byte[]> avatar = userDao.queryForBytes("avatarImage", userId);
     * avatar.ifNotNull(bytes -> saveImageToFile(bytes));
     * }</pre>
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return a present {@code Nullable} holding the byte array value (possibly {@code null} for a SQL {@code NULL}) when a record matches {@code id}, or {@code Nullable.empty()} if no record matches
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForBytes()
     */
    Nullable<byte[]> queryForBytes(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries for a single value of the specified type from a property of the entity with the specified ID.
     * The column value is read with the {@code Type} handler for {@code targetValueType}. For a non-primitive
     * target type the returned {@code Nullable} holds {@code null} when the value is SQL {@code null}; a
     * primitive type such as {@code int.class} maps SQL {@code null} to its primitive default.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<BigDecimal> salary = userDao.queryForSingleValue("salary", userId, BigDecimal.class);
     * Nullable<UserStatus> status = userDao.queryForSingleValue("status", userId, UserStatus.class);
     * }</pre>
     *
     * @param <V> the specific property value type to be retrieved and converted
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @param targetValueType the class of the value type to convert to
     * @return a {@code Nullable} holding the value (possibly {@code null} for a SQL {@code NULL}) when a record
     *         matches, or an empty {@code Nullable} if no record exists
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} or {@code targetValueType} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#queryForSingleValue(Class)
     */
    <V> Nullable<V> queryForSingleValue(final String singleSelectPropName, final ID id, final Class<? extends V> targetValueType)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Queries for a single non-null value of the specified type from a property of the entity.
     * An empty {@code Optional} means no record matches the {@code id}. A matched value that converts to
     * {@code null} (including SQL {@code null} for a type that preserves null) throws {@link NullPointerException}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<String> username = userDao.queryForSingleNonNull("username", userId, String.class);
     * username.ifPresent(name -> System.out.println("Username: " + name));
     * }</pre>
     *
     * @param <V> the specific property value type to be retrieved and converted
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @param targetValueType the class of the value type to convert to
     * @return an {@code Optional} containing the converted non-null value when a record matches the {@code id}, or an
     *         empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} or {@code targetValueType} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws NullPointerException if a record is found but the value converted to {@code targetValueType}
     *                              is {@code null}
     * @see AbstractQuery#queryForSingleNonNull(Class)
     */
    <V> Optional<V> queryForSingleNonNull(final String singleSelectPropName, final ID id, final Class<? extends V> targetValueType)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, NullPointerException;

    /**
     * Queries for a single non-null value using a custom row mapper.
     * This allows for complex transformations of the result.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<String> upperFirstName = userDao.queryForSingleNonNull("firstName", userId,
     *     rs -> rs.getString(1).toUpperCase());
     * }</pre>
     *
     * @param <V> the value type produced by the row mapper
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @param rowMapper the custom mapper that transforms a single-column {@link java.sql.ResultSet} row
     * @return an {@link Optional} containing the mapped value if a record matches the {@code id}, otherwise empty
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the matched record
     *                              (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     * @see #queryForSingleNonNull(String, Object, Class)
     */
    @Beta
    <V> Optional<V> queryForSingleNonNull(final String singleSelectPropName, final ID id, final Jdbc.RowMapper<? extends V> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, NullPointerException;

    /**
     * Queries for a unique single result of the specified type.
     * Throws {@link DuplicateResultException} if more than one record matches the given {@code id}.
     * For a non-primitive target type the returned {@code Nullable} holds {@code null} when the value is SQL
     * {@code null}; a primitive type such as {@code int.class} maps SQL {@code null} to its primitive default.
     *
     * <p>This method ensures that at most one record matches the query.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Nullable<String> email = userDao.queryForUniqueValue("email", userId, String.class);
     * // Throws DuplicateResultException if multiple records found
     * }</pre>
     *
     * @param <V> the specific property value type to be retrieved and converted
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @param targetValueType the class of the value type to convert to
     * @return a {@code Nullable} holding the unique value (possibly {@code null} for a SQL {@code NULL}) when a
     *         record matches, or an empty {@code Nullable} if no record exists
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} or {@code targetValueType} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @see AbstractQuery#queryForUniqueValue(Class)
     */
    <V> Nullable<V> queryForUniqueValue(final String singleSelectPropName, final ID id, final Class<? extends V> targetValueType)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException;

    /**
     * Queries for a unique non-null result of the specified type.
     * Throws {@link DuplicateResultException} if more than one record matches the given {@code id}.
     * An empty {@code Optional} means no record matches the {@code id}. A matched value that converts to
     * {@code null} (including SQL {@code null} for a type that preserves null) throws {@link NullPointerException}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<String> email = userDao.queryForUniqueNonNull("email", userId, String.class);
     * email.ifPresent(e -> sendEmail(e));
     * // Throws DuplicateResultException if multiple records found
     * }</pre>
     *
     * @param <V> the specific property value type to be retrieved and converted
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @param targetValueType the class of the value type to convert to
     * @return an {@code Optional} containing the converted non-null value when exactly one record matches the {@code id},
     *         or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} or {@code targetValueType} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws NullPointerException if a record is found but the value converted to {@code targetValueType}
     *                              is {@code null}
     * @see AbstractQuery#queryForUniqueNonNull(Class)
     */
    <V> Optional<V> queryForUniqueNonNull(final String singleSelectPropName, final ID id, final Class<? extends V> targetValueType)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, NullPointerException;

    /**
     * Queries for a unique non-null result using a custom row mapper.
     * Throws {@link DuplicateResultException} if more than one record matches the given {@code id}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<String> upperName = userDao.queryForUniqueNonNull("name", userId,
     *     rs -> rs.getString(1).toUpperCase());
     * upperName.ifPresent(name -> System.out.println("Name: " + name));
     * }</pre>
     *
     * @param <V> the value type produced by the row mapper
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @param rowMapper the custom mapper that transforms a single-column {@link java.sql.ResultSet} row
     * @return an {@link Optional} containing the mapped unique value if a record matches the {@code id}, otherwise empty
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails, or a supplied JDBC
     *         callback throws {@link SQLException}
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the matched record
     *                              (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     * @see #queryForUniqueNonNull(String, Object, Class)
     */
    @Beta
    <V> Optional<V> queryForUniqueNonNull(final String singleSelectPropName, final ID id, final Jdbc.RowMapper<? extends V> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, NullPointerException;

    /**
     * Retrieves an entity by its ID.
     * This is a convenience default method that wraps the result of {@link #getOrNull(Object)} in an {@link Optional}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Optional<User> user = userDao.get(userId);
     * user.ifPresent(u -> System.out.println("Found user: " + u.getName()));
     * }</pre>
     *
     * @param id the ID of the entity to retrieve
     * @return an {@link Optional} containing the entity if found, otherwise empty
     * @throws IllegalArgumentException if {@code id} is {@code null},
     *                                  or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     */
    default Optional<T> get(final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException {
        return Optional.ofNullable(getOrNull(id));
    }

    /**
     * Retrieves an entity by its ID with only the selected properties populated.
     * Properties not in the select list will have their default (un-set) values.
     * This is a convenience default method that wraps the result of {@link #getOrNull(Object, Collection)}
     * in an {@link Optional}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Only load id, name, and email fields
     * Optional<User> user = userDao.get(userId, Arrays.asList("id", "name", "email"));
     * }</pre>
     *
     * @param id the ID of the entity to retrieve
     * @param selectPropNames the properties to select, excluding properties of joining entities.
     *                        All non-join properties will be selected if {@code null} or empty
     * @return an {@link Optional} containing the entity if found, otherwise empty
     * @throws IllegalArgumentException if {@code id} is {@code null},
     *                                  if {@code selectPropNames} contains a {@code null}, empty, or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     */
    default Optional<T> get(final ID id, final Collection<String> selectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException {
        return Optional.ofNullable(getOrNull(id, selectPropNames));
    }

    /**
     * Retrieves an entity by its ID, returning {@code null} if not found.
     * Unlike {@link #get(Object)}, the entity is returned directly rather than wrapped in an {@link Optional}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = userDao.getOrNull(userId);
     * if (user != null) {
     *     System.out.println("Found user: " + user.getName());
     * }
     * }</pre>
     *
     * @param id the ID of the entity to retrieve
     * @return the entity if found, otherwise {@code null}
     * @throws IllegalArgumentException if {@code id} is {@code null},
     *                                  or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     */
    T getOrNull(final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException;

    /**
     * Retrieves an entity by its ID with only the selected properties populated, returning {@code null} if not found.
     * This is useful for performance optimization when you only need specific fields.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Only load id, name, and email fields
     * User user = userDao.getOrNull(userId, Arrays.asList("id", "name", "email"));
     * if (user != null) {
     *     System.out.println("User name: " + user.getName());
     * }
     * }</pre>
     *
     * @param id the ID of the entity to retrieve
     * @param selectPropNames the properties to select, excluding properties of joining entities.
     *                        All non-join properties will be selected if {@code null} or empty
     * @return the entity if found, otherwise {@code null}
     * @throws IllegalArgumentException if {@code id} is {@code null},
     *                                  if {@code selectPropNames} contains a {@code null}, empty, or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     */
    T getOrNull(final ID id, final Collection<String> selectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException;

    /**
     * Retrieves multiple entities by their IDs using the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}). All properties are loaded for the matching entities.
     * The returned list may be smaller than the input ID collection if some entities are not found.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Long> userIds = Arrays.asList(1L, 2L, 3L);
     * List<User> users = userDao.batchGet(userIds);
     * }</pre>
     *
     * @param ids the collection of IDs to retrieve
     * @return a list of found entities (order is not guaranteed to match the input IDs; duplicate ids,
     *         and ids the database matches to one row, such as {@code "abc"} and {@code "ABC"} under a case-insensitive collation,
     *         are treated as one)
     * @throws IllegalArgumentException if, for a single-id entity, any non-null element of {@code ids} is an {@code EntityId}, a {@code Map} or a bean
     *                                  (records included, except a record registered with {@code Beans.registerNonBeanClass}, which is bound as a scalar id),
     *                                  or, for a composite-id entity, if an {@code EntityId} element is {@code null} or has no keys,
     *                                  if a non-null element is not an {@code EntityId}, a {@code Map}, a bean or a record,
     *                                  if {@code EntityId}, {@code Map} and entity elements are mixed, if an id bean/record does not expose a declared id property,
     *                                  or, for a composite-id entity only, if every element of {@code ids} is {@code null}
     *                                  (for a single-id entity, {@code null} elements are matched with {@code IS NULL} and never throw),
     *                                  or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     */
    default List<T> batchGet(final Collection<? extends ID> ids)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException {
        return batchGet(ids, null);
    }

    /**
     * Retrieves multiple entities by their IDs with a specified batch size.
     * All properties are loaded for the matching entities.
     * Large ID collections will be processed in batches to avoid database query size limits.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Long> largeIdList = getIdsFromReport();   // 50000 IDs
     * // Process in batches of 1000 to avoid SQL query size limits
     * List<User> users = userDao.batchGet(largeIdList, 1000);
     * }</pre>
     *
     * @param ids the collection of IDs to retrieve
     * @param batchSize the number of IDs to query for in each batch. The operation will split
     *                  large collections into chunks of this size.
     * @return a list of found entities (order is not guaranteed to match the input IDs; duplicate ids,
     *         and ids the database matches to one row, such as {@code "abc"} and {@code "ABC"} under a case-insensitive collation,
     *         are treated as one)
     * @throws IllegalArgumentException if {@code batchSize} is not positive, or if, for a single-id entity, any non-null element of {@code ids} is an {@code EntityId}, a {@code Map} or a bean
     *                                  (records included, except a record registered with {@code Beans.registerNonBeanClass}, which is bound as a scalar id),
     *                                  or, for a composite-id entity, if an {@code EntityId} element is {@code null} or has no keys,
     *                                  if a non-null element is not an {@code EntityId}, a {@code Map}, a bean or a record,
     *                                  if {@code EntityId}, {@code Map} and entity elements are mixed, if an id bean/record does not expose a declared id property,
     *                                  or, for a composite-id entity only, if every element of {@code ids} is {@code null}
     *                                  (for a single-id entity, {@code null} elements are matched with {@code IS NULL} and never throw),
     *                                  or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     */
    default List<T> batchGet(final Collection<? extends ID> ids, final int batchSize)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException {
        return batchGet(ids, null, batchSize);
    }

    /**
     * Retrieves multiple entities by their IDs with only selected properties populated.
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Long> userIds = Arrays.asList(1L, 2L, 3L);
     * List<User> users = userDao.batchGet(userIds, Arrays.asList("id", "name", "email"));
     * }</pre>
     *
     * @param ids the collection of IDs to retrieve
     * @param selectPropNames the properties to select, excluding properties of joining entities.
     *                        All non-join properties will be selected if {@code null} or empty
     * @return a list of found entities (order is not guaranteed to match the input IDs; duplicate ids are treated as one;
     *         ids the database matches to one row, such as {@code "abc"} and {@code "ABC"} under a case-insensitive collation, are too
     *         if the id properties are selected; otherwise that row is returned once per query batch matching it)
     * @throws IllegalArgumentException if, for a single-id entity, any non-null element of {@code ids} is an {@code EntityId}, a {@code Map} or a bean
     *                                  (records included, except a record registered with {@code Beans.registerNonBeanClass}, which is bound as a scalar id),
     *                                  or, for a composite-id entity, if an {@code EntityId} element is {@code null} or has no keys,
     *                                  if a non-null element is not an {@code EntityId}, a {@code Map}, a bean or a record,
     *                                  if {@code EntityId}, {@code Map} and entity elements are mixed, if an id bean/record does not expose a declared id property,
     *                                  or, for a composite-id entity only, if every element of {@code ids} is {@code null}
     *                                  (for a single-id entity, {@code null} elements are matched with {@code IS NULL} and never throw),
     *                                  if {@code selectPropNames} contains a {@code null}, empty, or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     */
    default List<T> batchGet(final Collection<? extends ID> ids, final Collection<String> selectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException {
        return batchGet(ids, selectPropNames, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Retrieves multiple entities by their IDs with only selected properties populated and custom batch size.
     * This provides the most control over batch retrieval operations.
     *
     * <p>A composite id given as an {@code EntityId}, a {@code Map} keyed by id property name, or an id bean/record is
     * matched on every declared id property of the entity, as {@link #getOrNull(Object)} matches it: an id that lacks
     * one of them (an {@code EntityId} or {@code Map} without that key), or holds {@code null} for one, matches no row
     * (not {@code IS NULL}), and keys or properties it carries beyond the id properties are ignored.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Long> largeIdList = getAllUserIds();   // 30000 IDs
     * // Only fetch id, name, email in batches of 2000
     * List<User> users = userDao.batchGet(largeIdList,
     *                                     Arrays.asList("id", "name", "email"),
     *                                     2000);
     * }</pre>
     *
     * @param ids the collection of IDs to retrieve
     * @param selectPropNames the properties to select, excluding properties of joining entities.
     *                        All non-join properties will be selected if {@code null} or empty
     * @param batchSize the number of IDs to query for in each batch. The operation will split
     *                  large collections into chunks of this size.
     * @return a list of found entities (order is not guaranteed to match the input IDs; duplicate ids are treated as one;
     *         ids the database matches to one row, such as {@code "abc"} and {@code "ABC"} under a case-insensitive collation, are too
     *         if the id properties are selected; otherwise that row is returned once per query batch matching it)
     * @throws IllegalArgumentException if {@code batchSize} is not positive, or if, for a single-id entity, any non-null element of {@code ids} is an {@code EntityId}, a {@code Map} or a bean
     *                                  (records included, except a record registered with {@code Beans.registerNonBeanClass}, which is bound as a scalar id),
     *                                  or, for a composite-id entity, if an {@code EntityId} element is {@code null} or has no keys,
     *                                  if a non-null element is not an {@code EntityId}, a {@code Map}, a bean or a record,
     *                                  if {@code EntityId}, {@code Map} and entity elements are mixed, if an id bean/record does not expose a declared id property,
     *                                  or, for a composite-id entity only, if every element of {@code ids} is {@code null}
     *                                  (for a single-id entity, {@code null} elements are matched with {@code IS NULL} and never throw),
     *                                  if {@code selectPropNames} contains a {@code null}, empty, or blank property name,
     *                                  or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     */
    @SuppressWarnings("deprecation")
    default List<T> batchGet(final Collection<? extends ID> ids, final Collection<String> selectPropNames, final int batchSize)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException {
        N.checkArgPositive(batchSize, cs.batchSize);

        // Before the early returns below: whether a bad name was reported depended on the contents of ids.
        DaoUtil.checkSelectPropNames(selectPropNames, cs.selectPropNames);

        if (N.isEmpty(ids)) {
            return new ArrayList<>();
        }

        final Class<T> entityClass = targetEntityClass();
        final List<String> idPropNameList = entityClass == null ? N.emptyList() : QueryUtil.idPropNames(entityClass);
        final Object firstId = firstNonNull(ids);
        final boolean isEntityId = firstId instanceof EntityId;
        final boolean isMap = firstId instanceof Map;

        if (idPropNameList.size() > 1) {
            // Validated before the de-duplication below: an invalid id sharing its key with a valid one was dropped silently.
            DaoUtil.checkCompositeIds(ids, idPropNameList, isEntityId, isMap);
        } else {
            checkSingleIds(ids);
        }

        // De-duplicated (like count(Collection)) so the result doesn't depend on how duplicate ids
        // happen to fall across chunk boundaries: duplicates inside one chunk collapse via the IN
        // list, but duplicates straddling chunks would return the same entity twice.
        // Shared by the de-duplication and the matchable-id filter: the id property metadata of the last id bean/record class.
        final Object[] idPropInfoCache = new Object[2];
        final List<ID> idList = distinctIds(ids, idPropNameList, idPropInfoCache);

        if (idPropNameList.size() > 1) {
            // Drop null and incomplete composite ids (missing or holding null for a declared id property) before slicing into
            // batches so batch.size() reflects only matchable ids for DuplicateResultException detection and chunks stay full.
            idList.removeIf(id -> !isMatchableCompositeId(id, idPropNameList, isEntityId, isMap, idPropInfoCache));
        }

        final List<T> resultList = new ArrayList<>(idList.size());
        // The id values are bound with the id property types (an enum id stored as its ordinal, for example).
        final BeanInfo entityInfo = entityClass == null ? null : ParserUtil.getBeanInfo(entityClass);

        // WHY: two ids the database matches to one row (a case-insensitive collation matches "abc" and "ABC" to the row "abc")
        // that fall into different chunks made each chunk's query return that row, so it was returned twice; inside one chunk
        // the IN list returns it once. With more than one chunk, a row whose id an earlier chunk returned is skipped, as
        // batchRefresh merges such a row once. It can be told only by the id it was read with, so only when the id properties
        // are selected.
        final com.landawn.abacus.util.function.Function<T, ID> rowIdExtractor = idList.size() > batchSize
                && selectsIdProps(selectPropNames, idPropNameList, entityInfo) ? DaoUtil.createIdExtractor(idPropNameList, entityInfo) : null;
        final Set<Object> earlierChunkRowIds = rowIdExtractor == null ? null : N.newHashSet(idList.size());

        for (int i = 0, size = idList.size(); i < size; i += batchSize) {
            final List<ID> batch = idList.subList(i, Math.min(i + batchSize, size));
            final Condition idsCond = DaoUtil.idsToCondition(batch, idPropNameList, isEntityId, isMap, entityInfo);

            // Defensive: idsToCondition returns null only for a chunk of composite ids none of which can match a row, and the
            // matchable-id filter above has already dropped those.
            if (idsCond == null) {
                continue;
            }

            final List<T> entities = list(selectPropNames, idsCond);

            if (entities.size() > batch.size()) {
                throw new DuplicateResultException("The size of result: " + entities.size() + " is bigger than the size of the current id batch: "
                        + batch.size() + " (batchSize=" + batchSize + ", total distinct ids=" + idList.size() + ")");
            }

            if (earlierChunkRowIds == null) {
                resultList.addAll(entities);
            } else {
                final List<Object> chunkRowIds = new ArrayList<>(entities.size());

                for (final T entity : entities) {
                    // DaoUtil.valueKey: an array-typed id (a byte[] binary UUID) is compared by content.
                    final Object rowId = DaoUtil.valueKey(rowIdExtractor.apply(entity));

                    if (!earlierChunkRowIds.contains(rowId)) {
                        resultList.add(entity);
                    }

                    chunkRowIds.add(rowId);
                }

                // Added after the chunk: rows of one chunk sharing an id are distinct rows, returned as before.
                earlierChunkRowIds.addAll(chunkRowIds);
            }
        }

        return resultList;
    }

    // Whether a batchGet selection reads every id property, so that the id of a loaded row is known: the default selection
    // (null or empty) does; an explicit one must name each id property, in any spelling the entity's bean info resolves to it.
    private static boolean selectsIdProps(final Collection<String> selectPropNames, final List<String> idPropNameList, final BeanInfo entityInfo) {
        if (entityInfo == null || idPropNameList.isEmpty()) {
            return false;
        }

        if (N.isEmpty(selectPropNames)) {
            return true;
        }

        final Set<String> selected = N.newHashSet(selectPropNames.size());

        for (final String propName : selectPropNames) {
            final PropInfo propInfo = entityInfo.getPropInfo(propName);
            selected.add(propInfo == null ? propName : propInfo.name);
        }

        return selected.containsAll(idPropNameList);
    }

    /**
     * Checks if an entity with the specified ID exists in the database.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * if (userDao.exists(userId)) {
     *     System.out.println("User exists");
     * } else {
     *     System.out.println("User not found");
     * }
     * }</pre>
     *
     * @param id the entity ID to check for existence
     * @return {@code true} if an entity with the given ID exists, {@code false} otherwise
     * @throws IllegalArgumentException if {@code id} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#exists()
     */
    boolean exists(final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Checks if an entity with the specified ID does not exist in the database.
     * This is a convenience default method that negates the result of {@link #exists(Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * if (userDao.notExists(userId)) {
     *     // Create new user
     * }
     * }</pre>
     *
     * @param id the entity ID to check for non-existence
     * @return {@code true} if no entity with the given ID exists, {@code false} otherwise
     * @throws IllegalArgumentException if {@code id} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @see AbstractQuery#notExists()
     */
    @Beta
    default boolean notExists(final ID id) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        return !exists(id);
    }

    /**
     * Counts how many of the specified IDs exist in the database.
     * This is useful for validating bulk operations.
     *
     * <p>A composite id given as an {@code EntityId}, a {@code Map} keyed by id property name, or an id bean/record is
     * matched on every declared id property of the entity, as {@link #exists(Object)} matches it: an id that lacks
     * one of them (an {@code EntityId} or {@code Map} without that key), or holds {@code null} for one, matches no row
     * (not {@code IS NULL}), and keys or properties it carries beyond the id properties are ignored.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Long> userIds = Arrays.asList(1L, 2L, 3L, 4L, 5L);
     * int existingCount = userDao.count(userIds);
     * System.out.println(existingCount + " users exist out of " + userIds.size());
     * }</pre>
     *
     * @param ids the collection of IDs to count
     * @return the number of records in the database whose IDs are contained in {@code ids}
     *         (duplicate ids are counted once; a row that several ids match in the database, such as {@code "abc"} and
     *         {@code "ABC"} under a case-insensitive collation, is counted once per query batch of
     *         {@link JdbcUtil#DEFAULT_BATCH_SIZE} ids matching it)
     * @throws IllegalArgumentException if, for a single-id entity, any non-null element of {@code ids} is an {@code EntityId}, a {@code Map} or a bean
     *                                  (records included, except a record registered with {@code Beans.registerNonBeanClass}, which is bound as a scalar id),
     *                                  or, for a composite-id entity, if an {@code EntityId} element is {@code null} or has no keys,
     *                                  if a non-null element is not an {@code EntityId}, a {@code Map}, a bean or a record,
     *                                  if {@code EntityId}, {@code Map} and entity elements are mixed, if an id bean/record does not expose a declared id property,
     *                                  or, for a composite-id entity only, if every element of {@code ids} is {@code null}
     *                                  (for a single-id entity, {@code null} elements are matched with {@code IS NULL} and never throw)
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws ArithmeticException if the total count across all ID batches exceeds the range of an {@code int}
     */
    @SuppressWarnings("deprecation")
    @Beta
    default int count(final Collection<? extends ID> ids) throws IllegalArgumentException, UncheckedSQLException, SQLException, ArithmeticException {
        if (N.isEmpty(ids)) {
            return 0;
        }

        final Class<T> entityClass = targetEntityClass();
        final List<String> idPropNameList = entityClass == null ? N.emptyList() : QueryUtil.idPropNames(entityClass);
        final Object firstId = firstNonNull(ids);
        final boolean isEntityId = firstId instanceof EntityId;
        final boolean isMap = firstId instanceof Map;

        if (idPropNameList.size() > 1) {
            // Validated before the de-duplication below: an invalid id sharing its key with a valid one was dropped silently.
            DaoUtil.checkCompositeIds(ids, idPropNameList, isEntityId, isMap);
        } else {
            checkSingleIds(ids);
        }

        final Object[] idPropInfoCache = new Object[2]; // as in batchGet
        final List<ID> idList = distinctIds(ids, idPropNameList, idPropInfoCache);

        if (idPropNameList.size() > 1) {
            // Same as batchGet: drop null and incomplete composite ids before chunking so batches contain only matchable ids.
            idList.removeIf(id -> !isMatchableCompositeId(id, idPropNameList, isEntityId, isMap, idPropInfoCache));
        }

        final int batchSize = JdbcUtil.DEFAULT_BATCH_SIZE;
        final BeanInfo entityInfo = entityClass == null ? null : ParserUtil.getBeanInfo(entityClass); // binds ids with their property types
        long result = 0;

        for (int i = 0, size = idList.size(); i < size; i += batchSize) {
            final List<ID> batch = idList.subList(i, Math.min(i + batchSize, size));
            final Condition idsCond = DaoUtil.idsToCondition(batch, idPropNameList, isEntityId, isMap, entityInfo);

            // Defensive, as in batchGet: the matchable-id filter above leaves no chunk without a condition.
            if (idsCond != null) {
                result += count(idsCond);
            }
        }

        return Math.toIntExact(result);
    }

    private static Object firstNonNull(final Collection<?> values) {
        for (final Object value : values) {
            if (value != null) {
                return value;
            }
        }

        return null;
    }

    // WHY every element (per distinct class): only the first non-null id used to be tested, so an EntityId, Map or bean after a
    // scalar id ([1L, Map.of("id", 1L)]) slipped through to the SQL binding instead of being rejected here.
    private static void checkSingleIds(final Collection<?> ids) {
        Class<?> checkedScalarClass = null;

        for (final Object id : ids) {
            if (id == null) {
                continue;
            }

            final Class<?> cls = id.getClass();

            if (cls == checkedScalarClass) {
                continue;
            }

            // No Beans.isRecordClass term: isBeanClass already covers records, and a record registered with
            // Beans.registerNonBeanClass (bound by a custom Type) is a scalar id here, as for get/exists/deleteById.
            if (id instanceof EntityId || id instanceof Map || Beans.isBeanClass(cls)) {
                throw new IllegalArgumentException("Input 'ids' can not be EntityIds/Maps or entities for single id");
            }

            checkedScalarClass = cls;
        }
    }

    private static boolean isMatchableCompositeId(final Object id, final List<String> idPropNameList, final boolean isEntityId, final boolean isMap,
            final Object[] idPropInfoCache) {
        if (id == null) {
            return false;
        }

        if (isEntityId) {
            return isMatchableExtractedCompositeId((EntityId) id, idPropNameList);
        } else if (isMap) {
            final Map<?, ?> map = (Map<?, ?>) id;

            for (final String idPropName : idPropNameList) {
                if (map.get(idPropName) == null) {
                    return false;
                }
            }

            return true;
        } else {
            // WHY: cached per class (shared with distinctIds) instead of resolving the bean info and id properties again per id.
            for (final PropInfo idPropInfo : idPropInfos(id.getClass(), idPropNameList, idPropInfoCache)) {
                // Never null: DaoUtil.checkCompositeIds rejected an id class lacking a declared id property.
                if (idPropInfo.getPropValue(id) == null) {
                    return false;
                }
            }

            return true;
        }
    }

    private static boolean isMatchableExtractedCompositeId(final EntityId entityId, final List<String> idPropNameList) {
        for (final String idPropName : idPropNameList) {
            if (entityId.get(idPropName) == null) {
                return false;
            }
        }

        return true;
    }

    // De-duplicates the ids for batchGet/count(Collection), so the result doesn't depend on how duplicate ids fall across
    // chunk boundaries: duplicates inside one chunk collapse in the condition, but duplicates straddling chunks returned/counted
    // the same row twice. Composite ids are compared by their declared id property values, as DaoUtil.idsToCondition matches
    // them: ids given as beans/entities usually don't override equals() (or compare non-id properties too), and an EntityId key,
    // a Map entry or a bean property beyond the id properties is ignored by the condition, so two ids agreeing on the id
    // properties but differing there select the same row and used to be kept both (by content). Values are compared by content,
    // so a byte[] component still matches. Elements that are null or not composite ids are passed through unchanged: an invalid
    // one (a null EntityId, a value that is no composite id) was already rejected by DaoUtil.checkCompositeIds, which the callers run
    // BEFORE this de-duplication (rejecting it afterwards depended on the order of the ids), and a null Map/bean id is skipped.
    private static <ID> List<ID> distinctIds(final Collection<? extends ID> ids, final List<String> idPropNameList, final Object[] idPropInfoCache) {
        if (idPropNameList.size() <= 1) {
            // Separate arrays can represent the same database ID, even in a Set. Compare their contents before splitting into batches.
            return N.distinctBy(ids, DaoUtil::valueKey);
        }

        return N.distinctBy(ids, id -> declaredIdValuesKey(id, idPropNameList, idPropInfoCache));
    }

    /**
     * Builds a de-duplication key from only the declared ID properties of an {@link EntityId}, map, bean, or record.
     * The values follow {@code idPropNameList} order and are compared by content, including array-valued components,
     * consistently with the properties matched by {@link DaoUtil#idsToCondition}. Missing properties contribute
     * {@code null}; callers validate composite IDs before de-duplicating them.
     *
     * @param id the composite identifier; may be {@code null}
     * @param idPropNameList the declared ID property names, in comparison order; must not be {@code null}
     * @return the content-comparison key, or {@code id} itself when it is {@code null} or is not an entity ID, map, bean, or record
     */
    static Object declaredIdValuesKey(final Object id, final List<String> idPropNameList) {
        // WHY: the key batchGet/count(Collection) de-duplicate by (one implementation; distinctIds passes its class cache).
        return declaredIdValuesKey(id, idPropNameList, new Object[2]);
    }

    // The key batchGet/count(Collection) de-duplicate composite ids by (see distinctIds); idPropInfoCache holds the id property
    // metadata of the last id bean/record class (see idPropInfos), so a batch of ids of one class resolves it once.
    private static Object declaredIdValuesKey(final Object id, final List<String> idPropNameList, final Object[] idPropInfoCache) {
        if (id == null) {
            return null;
        }

        final int propCount = idPropNameList.size();
        final Object[] idPropValues = new Object[propCount];

        if (id instanceof final EntityId entityId) {
            for (int i = 0; i < propCount; i++) {
                idPropValues[i] = entityId.get(idPropNameList.get(i));
            }
        } else if (id instanceof final Map<?, ?> map) {
            for (int i = 0; i < propCount; i++) {
                idPropValues[i] = map.get(idPropNameList.get(i));
            }
        } else {
            final Class<?> cls = id.getClass();

            if (cls != idPropInfoCache[0] && !Beans.isBeanClass(cls) && !Beans.isRecordClass(cls)) {
                return id;
            }

            final PropInfo[] propInfos = idPropInfos(cls, idPropNameList, idPropInfoCache);

            for (int i = 0; i < propCount; i++) {
                final PropInfo idPropInfo = propInfos[i];
                // A bean lacking a declared id property is rejected by DaoUtil.checkCompositeIds before the de-duplication, so this
                // is reached only by a direct caller; keyed by what it has here.
                idPropValues[i] = idPropInfo == null ? null : idPropInfo.getPropValue(id);
            }
        }

        return new DaoUtil.IdValuesKey(idPropValues);
    }

    // Returns the PropInfos (null for a missing one) of the declared id properties of id bean/record class 'cls', in
    // idPropNameList order. idPropInfoCache ({class, PropInfo[]}) keeps them for the last class seen.
    private static PropInfo[] idPropInfos(final Class<?> cls, final List<String> idPropNameList, final Object[] idPropInfoCache) {
        if (cls != idPropInfoCache[0]) {
            final BeanInfo idInfo = ParserUtil.getBeanInfo(cls);
            final PropInfo[] propInfos = new PropInfo[idPropNameList.size()];

            for (int i = 0; i < propInfos.length; i++) {
                propInfos[i] = idInfo.getPropInfo(idPropNameList.get(i));
            }

            idPropInfoCache[0] = cls;
            idPropInfoCache[1] = propInfos;
        }

        return (PropInfo[]) idPropInfoCache[1];
    }

    // The class whose properties name the columns to refresh: the DAO's entity class, not entity.getClass() (a property only
    // a subclass declares is not a column of the DAO's table); the class of fallbackEntity only for a DAO that reports none
    // (a DAO double).
    @SuppressWarnings("deprecation")
    private Class<?> resolveEntityClass(final Object fallbackEntity) {
        final Class<T> targetClass = targetEntityClass();
        return targetClass != null ? targetClass : fallbackEntity.getClass();
    }

    // Returns the canonical property names of propNamesToRefresh (the names that are selected and then merged into the
    // entities, whatever spelling the caller used); a null, empty, blank or unknown name is rejected.
    private static List<String> normalizeRefreshPropNames(final Collection<String> propNamesToRefresh, final BeanInfo entityInfo) {
        final List<String> result = new ArrayList<>(propNamesToRefresh.size());

        for (final String propName : propNamesToRefresh) {
            checkRefreshPropName(propName, propNamesToRefresh);

            final PropInfo propInfo = entityInfo.getPropInfo(propName);

            if (propInfo == null) {
                throw new IllegalArgumentException(
                        "Property '" + propName + "' is not a valid property of " + ClassUtil.getCanonicalClassName(entityInfo.clazz));
            }

            result.add(propInfo.name);
        }

        return result;
    }

    // WHY not N.checkArgNotBlank(propName, "propName in propNamesToRefresh"): a label longer than 9 characters that contains a
    // space is taken as the whole message, so the exception said only "propName in propNamesToRefresh".
    private static void checkRefreshPropName(final String propName, final Collection<String> propNamesToRefresh) {
        if (Strings.isBlank(propName)) {
            throw new IllegalArgumentException("'propNamesToRefresh' cannot contain a null, empty or blank property name: " + propNamesToRefresh);
        }
    }

    /**
     * Refreshes the given entity by reloading the (non-join) properties of the DAO's entity class from the database
     * and copying them into the entity in place. The ID property of {@code entity} is used to
     * locate the database record.
     * This is useful when you want to ensure an entity has the latest values from the database.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getCachedUser();
     * if (userDao.refresh(user)) {
     *     System.out.println("User refreshed with latest data");
     * } else {
     *     System.out.println("User no longer exists in database");
     * }
     * }</pre>
     *
     * @param entity the entity to refresh (must not be {@code null} and must have its ID populated)
     * @return {@code true} if the matching database row was found and {@code entity} was updated;
     *         {@code false} if no matching row exists
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *                                  or the entity's single ID value is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if selecting the current database values or reading the result fails
     * @throws DuplicateResultException if more than one record matches the entity's id
     * @throws UnsupportedOperationException if a matching database row is found but the entity cannot be written to in
     *                                       place because its class is treated as an immutable bean (a record, a builder-based
     *                                       class, one with no writable property, or one with no accessible no-arg constructor)
     */
    @Beta
    default boolean refresh(final T entity)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        N.checkArgNotNull(entity, cs.entity);

        final Class<?> cls = resolveEntityClass(entity);
        final Collection<String> propNamesToRefresh = JdbcUtil.getSelectPropNames(cls);

        return refresh(entity, propNamesToRefresh);
    }

    /**
     * Refreshes specific properties of the given entity from the database.
     * Only the specified properties will be reloaded and copied into {@code entity} in place;
     * other properties are left untouched. The ID properties of {@code entity} locate the database
     * record, including when the DAO declares a separate bean or record type for a composite ID. Every declared id
     * property is matched, as {@link #getOrNull(Object)} matches an id: an entity whose composite id holds {@code null}
     * for one of them matches no row (and is not refreshed).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = getUser();
     * // Only refresh balance and status fields
     * userDao.refresh(user, Arrays.asList("balance", "status"));
     * }</pre>
     *
     * @param entity the entity to refresh (must not be {@code null} and must have its ID populated)
     * @param propNamesToRefresh the properties to refresh from the database (must not be {@code null} or empty)
     * @return {@code true} if the matching database row was found and {@code entity} was updated;
     *         {@code false} if no matching row exists
     * @throws IllegalArgumentException if {@code entity} is {@code null}, {@code propNamesToRefresh} is {@code null} or empty,
     *                                  {@code propNamesToRefresh} contains a {@code null}, empty or blank property name, or one unknown to the DAO's entity class,
     *                                  or the entity's single ID value is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if selecting the current database values or reading the result fails
     * @throws DuplicateResultException if more than one record matches the entity's id
     * @throws UnsupportedOperationException if a matching database row is found but the entity cannot be written to in
     *                                       place because its class is treated as an immutable bean (a record, a builder-based
     *                                       class, one with no writable property, or one with no accessible no-arg constructor)
     */
    @Beta
    default boolean refresh(final T entity, final Collection<String> propNamesToRefresh)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotEmpty(propNamesToRefresh, cs.propNamesToRefresh);

        final Class<?> cls = resolveEntityClass(entity);
        final List<String> idPropNameList = QueryUtil.idPropNames(cls); // guaranteed non-empty for a CRUD entity class.
        final BeanInfo entityInfo = ParserUtil.getBeanInfo(cls);
        final List<String> canonicalPropNames = normalizeRefreshPropNames(propNamesToRefresh, entityInfo);

        final ID id = DaoUtil.extractId(entity, idPropNameList, entityInfo);
        final Collection<String> selectPropNames = DaoUtil.getRefreshSelectPropNames(canonicalPropNames, idPropNameList);

        final T dbEntity;

        if (idPropNameList.size() == 1) {
            dbEntity = getOrNull(id, selectPropNames);
        } else {
            // Composite IDs extracted here are Seid values, while the DAO may declare a bean or record
            // ID type. Query the ID properties directly instead of passing a Seid to that type's getters.
            // WHY: Filters.idToCond matched the id on the keys it contains, rendering a null component as IS NULL, which
            // matched every row holding NULL in a nullable key column (several of them: DuplicateResultException) while
            // getOrNull binds NULL and matches none. Matched on every declared id property now: a null component matches
            // no row, so nothing is queried.
            final Condition idCond = DaoUtil.entityIdToCondition((EntityId) id, idPropNameList, entityInfo);

            dbEntity = idCond == null ? null : findOnlyOne(selectPropNames, idCond).orElseNull();
        }

        if (dbEntity == null) {
            return false;
        } else {
            // selectFirst: copy the database value even when it is null (the default merge keeps the stale target value).
            Beans.mergeInto(dbEntity, entity, canonicalPropNames, Fn.selectFirst());

            return true;
        }
    }

    /**
     * Refreshes multiple entities from the database using the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}). The (non-join) properties of the DAO's entity class are reloaded.
     * Returns the count of entities that were successfully refreshed.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getCachedUsers();
     * int refreshedCount = userDao.batchRefresh(users);
     * System.out.println(refreshedCount + " users refreshed");
     * }</pre>
     *
     * @param entities the collection of entities to refresh
     * @return the number of entities (input elements) that were updated from a matching database row.
     *         Note: if multiple input entities share the same ID, all of them are refreshed and counted.
     * @throws IllegalArgumentException if {@code entities} contains a {@code null} element
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if selecting the current database values or reading the result fails
     * @throws DuplicateResultException if more than one record matches an entity's id, or if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a matching database row is found but the entity cannot be written to in
     *                                       place because its class is treated as an immutable bean (a record, a builder-based
     *                                       class, one with no writable property, or one with no accessible no-arg constructor)
     */
    @Beta
    default int batchRefresh(final Collection<? extends T> entities)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        return batchRefresh(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Refreshes multiple entities from the database with a specified batch size.
     * The (non-join) properties of the DAO's entity class are reloaded.
     * Large collections will be processed in batches of the specified size.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> cachedUsers = getCachedUsers();   // 10000 cached entities
     * int refreshedCount = userDao.batchRefresh(cachedUsers, 1000);
     * System.out.println(refreshedCount + " users refreshed from database");
     * }</pre>
     *
     * @param entities the collection of entities to refresh
     * @param batchSize the number of entities to process in each batch. The operation will split
     *                     large collections into chunks of this size for optimal performance.
     * @return the number of entities (input elements) that were updated from a matching database row.
     *         Note: if multiple input entities share the same ID, all of them are refreshed and counted.
     * @throws IllegalArgumentException if {@code entities} contains a {@code null} element, or {@code batchSize} is not positive
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if selecting the current database values or reading the result fails
     * @throws DuplicateResultException if more than one record matches an entity's id, or if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a matching database row is found but the entity cannot be written to in
     *                                       place because its class is treated as an immutable bean (a record, a builder-based
     *                                       class, one with no writable property, or one with no accessible no-arg constructor)
     */
    @Beta
    default int batchRefresh(final Collection<? extends T> entities, final int batchSize)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        if (N.isEmpty(entities)) {
            N.checkArgPositive(batchSize, cs.batchSize);
            return 0;
        }

        final T first = DaoUtil.checkEntitiesNotNullAndGetFirst(entities);
        N.checkArgPositive(batchSize, cs.batchSize);

        final Class<?> cls = resolveEntityClass(first);
        final Collection<String> propNamesToRefresh = JdbcUtil.getSelectPropNames(cls);

        return batchRefresh(entities, propNamesToRefresh, batchSize);
    }

    /**
     * Refreshes specific properties of multiple entities using the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     * Only the specified properties will be reloaded and copied into the input entities in place.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getCachedUsers();
     * // Only refresh balance and lastModified for all users
     * int count = userDao.batchRefresh(users, Arrays.asList("balance", "lastModified"));
     * }</pre>
     *
     * @param entities the collection of entities to refresh
     * @param propNamesToRefresh the properties to refresh from the database (must not be {@code null} or empty)
     * @return the number of entities (input elements) that were updated from a matching database row.
     *         Note: if multiple input entities share the same ID, all of them are refreshed and counted.
     * @throws IllegalArgumentException if {@code entities} contains a {@code null} element,
     *                                  {@code propNamesToRefresh} is {@code null} or empty,
     *                                  or {@code propNamesToRefresh} contains a {@code null}, empty or blank property name, or one unknown to the DAO's entity class
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if selecting the current database values or reading the result fails
     * @throws DuplicateResultException if more than one record matches an entity's id, or if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a matching database row is found but the entity cannot be written to in
     *                                       place because its class is treated as an immutable bean (a record, a builder-based
     *                                       class, one with no writable property, or one with no accessible no-arg constructor)
     */
    @Beta
    default int batchRefresh(final Collection<? extends T> entities, final Collection<String> propNamesToRefresh)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        return batchRefresh(entities, propNamesToRefresh, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Refreshes specific properties of multiple entities with a custom batch size.
     * This provides the most control over batch refresh operations.
     *
     * <p>Loaded rows are matched to the entities by ID; array-typed ID values (e.g. a {@code byte[]} binary
     * UUID) are matched by content. An entity whose single ID is {@code null}, or whose composite ID holds
     * {@code null} for a declared id property, is not queried: it is left unrefreshed and not counted.
     * Duplicate rows are detected per query batch: a row that the queries of two batches both return (a case-insensitive
     * collation matches the IDs {@code "abc"} and {@code "ABC"} to the same row) is not a duplicate; it refreshes the
     * entities whose ID equals the row's ID, once.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> cachedUsers = getCachedUsers();   // 8000 cached entities
     * // Refresh only balance and status fields in batches of 800
     * int count = userDao.batchRefresh(cachedUsers,
     *                                  Arrays.asList("balance", "status"),
     *                                  800);
     * }</pre>
     *
     * @param entities the collection of entities to refresh
     * @param propNamesToRefresh the properties to refresh from the database (must not be {@code null} or empty)
     * @param batchSize the number of entities to process in each batch. The operation will split
     *                     large collections into chunks of this size for optimal performance.
     * @return the number of entities (input elements) that were updated from a matching database row.
     *         Note: if multiple input entities share the same ID, all of them are refreshed and counted.
     * @throws IllegalArgumentException if {@code entities} contains a {@code null} element,
     *                                  {@code propNamesToRefresh} is {@code null} or empty,
     *                                  {@code propNamesToRefresh} contains a {@code null}, empty or blank property name, or one unknown to the DAO's entity class,
     *                                  or {@code batchSize} is not positive (the property names are validated against the DAO's
     *                                  entity class also when {@code entities} is empty)
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if selecting the current database values or reading the result fails
     * @throws DuplicateResultException if a query batch returns more than one row for an entity's id, or more rows than its
     *         number of distinct IDs; it is thrown before any entity is refreshed
     * @throws UnsupportedOperationException if a matching database row is found but the entity cannot be written to in
     *                                       place because its class is treated as an immutable bean (a record, a builder-based
     *                                       class, one with no writable property, or one with no accessible no-arg constructor)
     */
    @SuppressWarnings("deprecation")
    @Beta
    default int batchRefresh(final Collection<? extends T> entities, final Collection<String> propNamesToRefresh, final int batchSize)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException, UnsupportedOperationException {
        if (N.isEmpty(entities)) {
            N.checkArgNotEmpty(propNamesToRefresh, cs.propNamesToRefresh);
            N.checkArgPositive(batchSize, cs.batchSize);

            // Validated as for non-empty entities: a null, blank or unknown name used to pass unnoticed when entities was empty.
            final Class<T> targetClass = targetEntityClass();

            if (targetClass != null) {
                normalizeRefreshPropNames(propNamesToRefresh, ParserUtil.getBeanInfo(targetClass));
            } else {
                for (final String propName : propNamesToRefresh) {
                    checkRefreshPropName(propName, propNamesToRefresh);
                }
            }

            return 0;
        }

        final T first = DaoUtil.checkEntitiesNotNullAndGetFirst(entities);
        N.checkArgNotEmpty(propNamesToRefresh, cs.propNamesToRefresh);
        N.checkArgPositive(batchSize, cs.batchSize);

        final Class<?> cls = resolveEntityClass(first);
        final List<String> idPropNameList = QueryUtil.idPropNames(cls); // guaranteed non-empty for a CRUD entity class.
        final BeanInfo entityInfo = ParserUtil.getBeanInfo(cls);
        final List<String> canonicalPropNames = normalizeRefreshPropNames(propNamesToRefresh, entityInfo);
        final boolean isCompositeId = idPropNameList.size() > 1;

        final com.landawn.abacus.util.function.Function<T, ID> idExtractorFunc = DaoUtil.createIdExtractor(idPropNameList, entityInfo);
        // An entity whose single id is null (or whose composite id holds null for a declared id property) matches no row,
        // so it is left unrefreshed; grouping a null key used to fail the whole batch with a NullPointerException.
        // Entities are grouped by DaoUtil.valueKey(id): a single array-typed id (e.g. a byte[] binary UUID) has identity
        // equals/hashCode, so the loaded rows, which carry their own array instances, never matched and nothing was refreshed.
        final Map<Object, List<T>> idEntityMap = N.newHashMap(entities.size());
        final List<ID> idsToLoad = new ArrayList<>(entities.size());

        for (final T entity : entities) {
            final ID id = idExtractorFunc.apply(entity);

            if (id != null && (!isCompositeId || isMatchableExtractedCompositeId((EntityId) id, idPropNameList))) {
                idEntityMap.computeIfAbsent(DaoUtil.valueKey(id), k -> {
                    idsToLoad.add(id);
                    return new ArrayList<>(1);
                }).add(entity);
            }
        }

        if (idsToLoad.isEmpty()) {
            return 0;
        }

        final Collection<String> selectPropNames = DaoUtil.getRefreshSelectPropNames(canonicalPropNames, idPropNameList);

        // Guard against duplicate database rows for the same ID: when some IDs in a batch have no row while another ID
        // has duplicate rows, rows.size() <= batch.size() does not fire in batchGet, so check uniqueness per ID key here.
        // WHY two passes: the duplicate was detected in the middle of the merge loop, after the entities of earlier rows had
        // already been refreshed, so the caller got the exception with its input partly modified.
        // WHY per query batch (one batchGet call per chunk of idsToLoad): two rows for one id always come back from the
        // query of that id's batch, but one row can come back from the queries of two batches, when a case-insensitive
        // collation (MySQL) matches it by the ids "abc" and "ABC" queried in different batches. Checked across all batches,
        // that row was reported as a duplicate although the table holds it once; it is now merged once.
        final List<T> dbEntities = new ArrayList<>(idsToLoad.size());
        final List<Object> dbKeys = new ArrayList<>(idsToLoad.size());
        final Set<Object> seenDbKeys = N.newHashSet(idsToLoad.size());

        for (int i = 0, size = idsToLoad.size(); i < size; i += batchSize) {
            final List<T> batchRows = batchGet(idsToLoad.subList(i, Math.min(i + batchSize, size)), selectPropNames, batchSize);

            if (N.isEmpty(batchRows)) {
                continue;
            }

            final Set<Object> batchKeys = N.newHashSet(batchRows.size());

            for (final T dbEntity : batchRows) {
                final ID id = idExtractorFunc.apply(dbEntity);
                final Object key = DaoUtil.valueKey(id);

                if (!batchKeys.add(key)) {
                    throw new DuplicateResultException("More than one record found for id: " + id);
                }

                if (seenDbKeys.add(key)) {
                    dbEntities.add(dbEntity);
                    dbKeys.add(key);
                }
            }
        }

        int refreshedCount = 0;
        int idx = 0;

        for (final T dbEntity : dbEntities) {
            final List<T> matchingEntities = idEntityMap.get(dbKeys.get(idx++));

            if (N.notEmpty(matchingEntities)) {
                for (final T entity : matchingEntities) {
                    Beans.mergeInto(dbEntity, entity, canonicalPropNames, Fn.selectFirst());
                }

                refreshedCount += matchingEntities.size();
            }
        }

        return refreshedCount;
    }

}
