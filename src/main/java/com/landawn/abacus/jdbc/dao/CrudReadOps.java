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
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.AbstractQuery;
import com.landawn.abacus.jdbc.BatchProjection;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.jdbc.dao.DaoUtil.RefreshGroup;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Fn;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Strings;
import com.landawn.abacus.util.function.Function;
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
 * Read capability of the CRUD DAOs ({@link CrudDao}, {@link NonUpdateCrudDao}, {@link ReadOnlyCrudDao}): id-based reads
 * ({@code get}/{@code getOrNull}/{@code batchGet}), {@code exists}/{@code count} by id, {@code queryForXxx(propName, id)},
 * and {@code refresh}/{@code batchRefresh}. Extends {@link ReadOps}.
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
     * The type handler for {@code targetValueType} determines how SQL {@code NULL} is represented.
     * For example, {@code Integer.class} preserves it as a present {@code null} value, while {@code int.class}
     * yields zero and {@code OptionalInt.class} yields an empty {@code OptionalInt}.
     * An empty {@code Nullable} always means that no row matched.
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
     * The type handler for {@code targetValueType} determines how SQL {@code NULL} is represented.
     * For example, {@code Integer.class} preserves it as a present {@code null} value, while {@code int.class}
     * yields zero and {@code OptionalInt.class} yields an empty {@code OptionalInt}.
     * An empty {@code Nullable} always means that no row matched.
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
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}). Loads all mapped non-join properties.
     * See {@link #batchGet(Collection, Collection, int)} for ID matching rules.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Long> userIds = Arrays.asList(1L, 2L, 3L);
     * List<User> users = userDao.batchGet(userIds);
     * }</pre>
     *
     * @param ids IDs to retrieve, or {@code null} for an empty result
     * @return matching entities in database result order within each batch. Duplicate input IDs are treated
     *         as one. A row matched by different IDs is returned once across batches when its ID can be verified.
     * @throws IllegalArgumentException for invalid IDs as described in {@link #batchGet(Collection, Collection, int)},
     *         or if selected columns cannot be mapped to the entity type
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
     * Loads all mapped non-join properties. See {@link #batchGet(Collection, Collection, int)} for ID matching rules.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Long> largeIdList = getIdsFromReport();   // 50000 IDs
     * // Process in batches of 1000 to avoid SQL query size limits
     * List<User> users = userDao.batchGet(largeIdList, 1000);
     * }</pre>
     *
     * @param ids IDs to retrieve, or {@code null} for an empty result
     * @param batchSize maximum number of distinct, matchable IDs per query
     * @return matching entities in database result order within each batch. Duplicate input IDs are treated
     *         as one. A row matched by different IDs is returned once across batches when its ID can be verified.
     * @throws IllegalArgumentException if {@code batchSize} is not positive, IDs violate the rules in
     *         {@link #batchGet(Collection, Collection, int)} or selected columns cannot be mapped to the entity type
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
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}) and the ID matching rules of
     * {@link #batchGet(Collection, Collection, int)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Long> userIds = Arrays.asList(1L, 2L, 3L);
     * List<User> users = userDao.batchGet(userIds, Arrays.asList("id", "name", "email"));
     * }</pre>
     *
     * @param ids IDs to retrieve, or {@code null} for an empty result
     * @param selectPropNames properties to load, or {@code null} or empty for all mapped non-join properties
     * @return matching entities, with duplicate input IDs treated as one. A row matched by different IDs can
     *         appear in multiple batches if any ID property is omitted or its mapping cannot be verified.
     * @throws IllegalArgumentException for invalid IDs as described in {@link #batchGet(Collection, Collection, int)},
     *         null or blank property names, or selected columns that cannot be mapped to the entity type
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
     * Retrieves selected properties for a collection of IDs. The result order may differ from the input order.
     *
     * <p>IDs are checked and de-duplicated by value and JDBC conversion before the first query. For a single-column key,
     * supply scalar values, including records registered with {@code Beans.registerNonBeanClass}.
     * A {@link java.util.Calendar} ID binds as a scalar timestamp. Arrays, {@link StringBuilder},
     * {@link StringBuffer}, {@link java.util.concurrent.atomic.AtomicInteger}, {@link java.util.concurrent.atomic.AtomicLong}
     * and {@link java.util.concurrent.atomic.AtomicBoolean} compare by content, including as components of a composite ID.
     * A null scalar selects rows where the column is SQL {@code NULL}.</p>
     *
     * <p>For composite keys, use one representation throughout the collection. Supply nonempty
     * {@link EntityId} instances, maps keyed by property name, or beans and records exposing every
     * declared ID property. A null element is skipped for maps and beans, and rejected for entity IDs.
     * Each component is read once per input element. An absent or null component cannot match a row.
     * Extra properties are ignored. Beans and records use their own JDBC type mappings, while maps and
     * entity IDs use the entity's mappings. Equal components with different conversions, such as an enum
     * bound by name in one ID and by ordinal in another, remain distinct.</p>
     *
     * <p>Different IDs can select the same row, for example {@code "abc"} and {@code "ABC"} under a
     * case-insensitive collation. A matching row is returned once across batches when the selection includes
     * every ID property and the returned ID can be verified. A handler can change an individual batch's
     * selection. A row with an incomplete selection can appear once per matching batch.</p>
     *
     * <p>When a default method or {@code @Query} overrides {@code list}, an {@code afterInvoke} handler can
     * edit the results, or the effective selection can return JDBC handles, matching uses IDs captured by the JDBC
     * bean mapper on the calling thread. Each ID is converted once, including when a column getter supplies
     * a stream or reader. Arrays, collections and maps are copied for comparison before application edits.
     * Copying the list preserves this information. Rows with omitted ID columns, cyclic ID containers
     * or replacement objects without a captured ID are kept in every matching batch.</p>
     *
     * <p>During capture, reads on this DAO and delegated reads targeting or returning the same entity
     * class bypass both result caches. This includes rows declared through supertypes, optionals and
     * nested result containers. A built-in list that omits handle columns needs no capture solely for
     * handle cleanup. The completed {@code batchGet} result remains eligible for caching. The mapper
     * releases owned handles on discarded duplicates after checking the returned entities for shared
     * handles. This includes locators wrapped by the mapper in optional values, single-element
     * collections or arrays and those moved to other direct properties by a handler.
     * Close any LOB streams opened by the mapper and delivered in the returned entities. The caller
     * remains responsible for delivered handles. Custom getters retain ownership of their locators
     * unless explicitly marked with {@code Jdbc.ColumnGetter.owned}.</p>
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
     * @param ids IDs to retrieve, or {@code null} for an empty result
     * @param selectPropNames properties to load, or {@code null} or empty for all mapped non-join properties. The collection
     *        is copied once, before the DAO's entity class is resolved, and every batch uses that copy.
     * @param batchSize maximum number of distinct, matchable IDs per query
     * @return matching entities, with duplicate input IDs treated as one and verified IDs matched across batches
     * @throws IllegalArgumentException if {@code batchSize} is not positive, the ID representations are invalid
     *         or mixed, a nonempty composite ID collection contains only nulls, a property name is null or blank,
     *         or selected columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     */
    @SuppressWarnings("deprecation")
    default List<T> batchGet(final Collection<? extends ID> ids, final Collection<String> selectPropNames, final int batchSize)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, DuplicateResultException {
        N.checkArgPositive(batchSize, cs.batchSize);

        // WHY a snapshot: targetEntityClass() and the dataSource() that pins a multi-batch read are overridable and run after
        // the check below but before any batch reads the names. A callback that changed the caller's collection made the
        // batches select other columns than the ones the de-duplication below was decided on: with an ID-less projection
        // every row read as the same null ID, and only the rows of the first batch were returned.
        final List<String> selection = DaoUtil.snapshotArguments(selectPropNames);

        // Before the early returns below: whether a bad name was reported depended on the contents of ids.
        DaoUtil.checkSelectPropNames(selection, cs.selectPropNames);

        final List<? extends ID> idSnapshot = DaoUtil.snapshotArguments(ids);
        if (N.isEmpty(idSnapshot)) {
            return new ArrayList<>();
        }

        final Class<T> entityClass = targetEntityClass();
        final List<String> idPropNameList = entityClass == null ? N.emptyList() : QueryUtil.idPropNames(entityClass);
        final BeanInfo entityInfo = entityClass == null ? null : ParserUtil.getBeanInfo(entityClass);
        final DaoUtil.LookupIds idList = DaoUtil.distinctIds(idSnapshot, idPropNameList, entityInfo);
        final List<T> resultList = new ArrayList<>(idList.size());

        // A case-insensitive database can return one row for "abc" in one query and for "ABC" in another.
        // Observe every multi-batch read with entity IDs (even when the initial selection omits an ID, since
        // a beforeInvoke handler or list override may still supply it), and also observe handle-bearing
        // single-batch reads so DuplicateResultException frees owned handles before propagating.
        final boolean multiBatch = idList.size() > batchSize;
        final PropInfo[] idProperties = multiBatch && entityInfo != null && !idPropNameList.isEmpty() ? DaoUtil.idProperties(idPropNameList, entityInfo) : null;
        final boolean mayHaveHandles = entityInfo != null && BatchProjection.mayReadHandles(entityInfo);
        final boolean needsBatchRead = idProperties != null || mayHaveHandles;
        final boolean listOverride = needsBatchRead && DaoUtil.hasApplicationListOverride(this);
        final PropInfo[] projectionIds = idProperties != null ? idProperties : new PropInfo[0];
        final boolean eagerProjection = listOverride || (entityInfo != null && BatchProjection.mayReadHandles(entityInfo, selection));

        // Even a built-in list must reach the mapper when a discarded duplicate or failed batch could own
        // a JDBC handle. A cached locator may still belong to the cache or another caller.
        final class BatchRead implements AutoCloseable {
            private final BatchProjection.Handles handles;
            private final Object observation;
            private Boolean includesIds;
            private BatchProjection projection;

            BatchRead(final BatchProjection.Handles handles) {
                this.handles = handles;
                if (listOverride) {
                    observation = null;
                    includesIds = idProperties != null; // verified per entity below
                    projection = new BatchProjection(CrudReadOps.this, entityInfo, projectionIds, handles);
                } else {
                    observation = DaoUtil.observeForwardedArgument(CrudReadOps.this, this::observe);
                    if (eagerProjection) {
                        projection = new BatchProjection(CrudReadOps.this, entityInfo, projectionIds, handles);
                    }
                }
            }

            @SuppressWarnings("unchecked")
            private void observe(final Object argument, final boolean afterInvoke) {
                // Observe the snapshot actually used by the query, even if a handler restores the original
                // selection later. Leave invalid replacements to the invoked method's argument validation.
                final Collection<String> effectiveSelection = argument instanceof final Collection<?> names && allStringsOrNull(names)
                        ? (Collection<String>) names
                        : null;
                final boolean validSelection = argument == null || effectiveSelection != null;
                includesIds = idProperties != null && validSelection && (argument == null || selectsIdProps(effectiveSelection, idPropNameList, entityInfo));
                // Capture whenever handles may be read (including ID-less selections for failure cleanup),
                // or when an afterInvoke handler may mutate returned rows on a comparable multi-batch read.
                final boolean needHandles = validSelection && BatchProjection.mayReadHandles(entityInfo, effectiveSelection);
                final boolean capture = needHandles || (includesIds && afterInvoke);
                if (capture && projection == null) {
                    projection = new BatchProjection(CrudReadOps.this, entityInfo, projectionIds, handles);
                } else if (!capture && projection != null) {
                    projection.close();
                    projection = null;
                }
            }

            boolean canCompare(final List<String> selection) {
                if (idProperties == null) {
                    return false;
                }
                return includesIds != null ? includesIds : selectsIdProps(selection, idPropNameList, entityInfo);
            }

            @Override
            public void close() {
                if (observation != null) {
                    DaoUtil.stopObservingForwardedArgument(observation);
                }
                if (projection != null) {
                    projection.close();
                }
            }
        }

        @SuppressWarnings("unchecked")
        final Map<Object, Object>[] firstBatchRef = new Map[1];
        try (var handles = new BatchProjection.Handles()) {
            DaoUtil.readBatches(this, multiBatch, () -> {
                for (int i = 0, end, size = idList.size(); i < size; i = end) {
                    end = i + Math.min(batchSize, size - i);
                    // A fresh mutable copy per batch: an override of list(...) may edit the selection it is given (as it may
                    // outside a batch), but such an edit must not change the columns the next batch selects.
                    final List<String> batchSelection = selection == null ? null : new ArrayList<>(selection);
                    final Condition condition = idList.condition(i, end);
                    final List<T> entities;
                    final BatchRead read = !needsBatchRead ? null : new BatchRead(handles);
                    try (read) {
                        entities = list(batchSelection, condition);
                    } catch (final Throwable failure) { // NOSONAR - an override may map rows directly before throwing
                        if (read != null && read.projection != null) {
                            read.projection.captureFailure();
                        }
                        throw failure;
                    }

                    handles.capture(read == null ? null : read.projection, entities);
                    if (entities.size() > end - i) {
                        throw new DuplicateResultException("The size of result: " + entities.size() + " is bigger than the size of the current id batch: "
                                + (end - i) + " (batchSize=" + batchSize + ", total distinct ids=" + idList.size() + ")");
                    }

                    if (read == null || !read.canCompare(batchSelection)) {
                        resultList.addAll(entities);
                    } else if (!entities.isEmpty()) {
                        Map<Object, Object> seen = firstBatchRef[0];
                        if (seen == null) {
                            seen = N.newHashMap(idList.size());
                            firstBatchRef[0] = seen;
                        }
                        // Keep different rows with the same ID within a batch. A token identifies the batch without
                        // retaining its rows or collecting a temporary list of keys for a second pass.
                        final Object batch = new Object();

                        for (final T entity : entities) {
                            final Object rowId;
                            if (read.projection == null) {
                                rowId = DaoUtil.rowIdKey(entity, idProperties);
                            } else {
                                final Object[] mapped = read.projection.idOf(entity);
                                if (mapped == null) {
                                    resultList.add(entity);
                                    continue;
                                }
                                rowId = DaoUtil.mappedIdKey(mapped);
                            }
                            final Object firstBatch = seen.putIfAbsent(rowId, batch);

                            if (firstBatch == null || firstBatch == batch) {
                                resultList.add(entity);
                            }
                        }
                    }
                }

                return resultList;
            });
            handles.deliver(resultList);
            return resultList;
        }
    }

    // Whether a batchGet selection reads every id property, so that the id of a loaded row is known: the default selection
    // (null or empty) does. As for join keys, a mapped column spelling may be recognized only by the column map.
    private static boolean selectsIdProps(final Collection<String> selectPropNames, final List<String> idPropNameList, final BeanInfo entityInfo) {
        if (entityInfo == null || idPropNameList.isEmpty()) {
            return false;
        }

        if (N.isEmpty(selectPropNames)) {
            return true;
        }

        for (final String idPropName : idPropNameList) {
            if (!DaoUtil.containsSourceProp(entityInfo, selectPropNames, idPropName)) {
                return false;
            }
        }

        return true;
    }

    private static boolean allStringsOrNull(final Collection<?> values) {
        for (final Object value : values) {
            if (value != null && !(value instanceof String)) {
                return false;
            }
        }

        return true;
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
     * Counts matching rows in batches of distinct IDs.
     * Uses the ID matching rules of {@link #batchGet(Collection, Collection, int)}.
     * Queries use batches of up to {@link JdbcUtil#DEFAULT_BATCH_SIZE} distinct, matchable IDs.
     * A row matched by different IDs in separate batches, for example under a case-insensitive collation,
     * contributes once per matching batch.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Long> userIds = Arrays.asList(1L, 2L, 3L, 4L, 5L);
     * int existingCount = userDao.count(userIds);
     * System.out.println(existingCount + " users exist out of " + userIds.size());
     * }</pre>
     *
     * @param ids IDs to count, or {@code null} to return zero
     * @return the sum of the matching row counts across all batches
     * @throws IllegalArgumentException for invalid IDs as described in {@link #batchGet(Collection, Collection, int)}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws ArithmeticException if the total count across all ID batches exceeds the range of an {@code int}
     */
    @Beta
    default int count(final Collection<? extends ID> ids) throws IllegalArgumentException, UncheckedSQLException, SQLException, ArithmeticException {
        return count(ids, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Counts matching rows in batches of distinct IDs with a specified batch size.
     * Uses the ID matching rules of {@link #batchGet(Collection, Collection, int)}.
     * A row matched by different IDs in separate batches, for example under a case-insensitive collation,
     * contributes once per matching batch.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Long> userIds = Arrays.asList(1L, 2L, 3L, 4L, 5L);
     * int existingCount = userDao.count(userIds, 100);
     * System.out.println(existingCount + " users exist out of " + userIds.size());
     * }</pre>
     *
     * @param ids IDs to count, or {@code null} to return zero
     * @param batchSize maximum number of distinct, matchable IDs per query; must be positive
     * @return the sum of the matching row counts across all batches
     * @throws IllegalArgumentException if {@code batchSize} is not positive, or for invalid IDs as described in {@link #batchGet(Collection, Collection, int)}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing or executing the SELECT statement, binding its parameters, or reading its result fails
     * @throws ArithmeticException if the total count across all ID batches exceeds the range of an {@code int}
     */
    @SuppressWarnings("deprecation")
    @Beta
    default int count(final Collection<? extends ID> ids, final int batchSize)
            throws IllegalArgumentException, UncheckedSQLException, SQLException, ArithmeticException {
        N.checkArgPositive(batchSize, cs.batchSize);

        final List<? extends ID> idSnapshot = DaoUtil.snapshotArguments(ids);
        if (N.isEmpty(idSnapshot)) {
            return 0;
        }

        final Class<T> entityClass = targetEntityClass();
        final List<String> idPropNameList = entityClass == null ? N.emptyList() : QueryUtil.idPropNames(entityClass);
        final BeanInfo entityInfo = entityClass == null ? null : ParserUtil.getBeanInfo(entityClass);
        final DaoUtil.LookupIds idList = DaoUtil.distinctIds(idSnapshot, idPropNameList, entityInfo);

        return DaoUtil.readBatches(this, idList.size() > batchSize, () -> {
            long result = 0;

            for (int i = 0, end, size = idList.size(); i < size; i = end) {
                end = i + Math.min(batchSize, size - i);
                result += count(idList.condition(i, end));
            }

            return Math.toIntExact(result);
        });
    }

    private static boolean isMatchableExtractedCompositeId(final EntityId entityId, final List<String> idPropNameList) {
        for (final String idPropName : idPropNameList) {
            if (entityId.get(idPropName) == null) {
                return false;
            }
        }

        return true;
    }

    // The class whose properties name the columns to refresh: the DAO's entity class, not entity.getClass() (a property only
    // a subclass declares is not a column of the DAO's table); the class of fallbackEntity only for a DAO that reports none
    // (a DAO double).
    @SuppressWarnings("deprecation")
    private Class<?> resolveEntityClass(final Object fallbackEntity) {
        final Class<T> targetClass = targetEntityClass();
        return targetClass != null ? targetClass : fallbackEntity.getClass();
    }

    // Select and merge a column only once even when the request includes several spellings of its name.
    private static Set<String> normalizeRefreshPropNames(final Collection<String> propNamesToRefresh, final BeanInfo entityInfo) {
        final Set<String> result = LinkedHashSet.newLinkedHashSet(propNamesToRefresh.size());

        for (final String propName : propNamesToRefresh) {
            checkRefreshPropName(propName, propNamesToRefresh);

            final PropInfo propInfo = DaoUtil.mappedProperty(entityInfo, propName);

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
     * and copying them into the entity in place. The ID properties of {@code entity} locate the
     * database record, including when the DAO declares a separate bean or record type for a composite ID;
     * an entity whose composite ID holds {@code null} for any declared ID property matches no row (see
     * {@link #refresh(Object, Collection)}).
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
     * @param propNamesToRefresh mapped property or column names to reload, excluding joins. Equivalent spellings
     *        are merged once in encounter order. Must be nonempty. The collection is copied once,
     *        before the DAO's entity class is resolved.
     * @return {@code true} if the matching database row was found and {@code entity} was updated;
     *         {@code false} if no matching row exists
     * @throws IllegalArgumentException if {@code entity} is {@code null}, {@code propNamesToRefresh} is {@code null} or empty,
     *                                  {@code propNamesToRefresh} contains a null, blank, unknown or unmapped property name,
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
        // WHY a snapshot: targetEntityClass() is overridable and runs before the names are read. A callback that cleared or
        // trimmed the caller's list after the empty check made this select nothing (or less) and still return true.
        final List<String> propNames = DaoUtil.snapshotArguments(propNamesToRefresh);
        N.checkArgNotEmpty(propNames, cs.propNamesToRefresh);

        final Class<?> cls = resolveEntityClass(entity);
        final List<String> idPropNameList = QueryUtil.idPropNames(cls); // guaranteed non-empty for a CRUD entity class.
        final BeanInfo entityInfo = ParserUtil.getBeanInfo(cls);
        final Set<String> canonicalPropNames = normalizeRefreshPropNames(propNames, entityInfo);

        final ID id = DaoUtil.extractId(entity, idPropNameList, entityInfo);

        // Track handles whenever the entity class has any handle-bearing property: a DAO override or handler
        // may expand the effective projection beyond canonicalPropNames and fetch unmerged handles.
        final boolean trackHandles = BatchProjection.mayReadHandles(entityInfo);
        try (var handles = new BatchProjection.Handles()) {
            final T dbEntity;
            final BatchProjection projection = trackHandles ? new BatchProjection(this, entityInfo, new PropInfo[0], handles) : null;

            try (projection) {
                if (idPropNameList.size() == 1) {
                    // WHY: single-entity refresh already holds the target entity, so selecting only
                    // canonicalPropNames avoids fetching unrequested ID columns.
                    // Pass a defensive copy so an override or handler cannot mutate canonicalPropNames.
                    dbEntity = getOrNull(id, new LinkedHashSet<>(canonicalPropNames));
                } else {
                    // Composite IDs extracted here are Seid values, while the DAO may declare a bean or record
                    // ID type. Query the ID properties directly instead of passing a Seid to that type's getters.
                    // WHY: Filters.idToCond matched the id on the keys it contains, rendering a null component as IS NULL, which
                    // matched every row holding NULL in a nullable key column (several of them: DuplicateResultException) while
                    // getOrNull binds NULL and matches none. Matched on every declared id property now: a null component matches
                    // no row, so nothing is queried.
                    final Condition idCond = DaoUtil.entityIdToCondition((EntityId) id, idPropNameList, entityInfo);

                    dbEntity = idCond == null ? null : findOnlyOne(new LinkedHashSet<>(canonicalPropNames), idCond).orElseNull();
                }
            } catch (final Throwable failure) { // NOSONAR - include direct mapper calls in the failed refresh
                if (projection != null) {
                    projection.captureFailure();
                }
                throw failure;
            }

            if (dbEntity == null) {
                return false;
            } else {
                handles.capture(projection, List.of(dbEntity));
                // selectFirst: copy the database value even when it is null (the default merge keeps the stale target value).
                Beans.mergeInto(dbEntity, entity, canonicalPropNames, Fn.selectFirst());
                // Always verify retained handles against the merged target: an override or handler may have populated
                // an unrequested handle-bearing property that mergeInto excluded.
                handles.deliver(List.of(entity), true);

                return true;
            }
        }
    }

    /**
     * Refreshes multiple entities from the database using the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}). The (non-join) properties of the DAO's entity class are reloaded.
     * Returns the count of entities that were successfully refreshed. An entity whose ID (or a component of its composite ID)
     * is {@code null} is skipped and not counted; see {@link #batchRefresh(Collection, Collection, int)} for how rows are matched.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getCachedUsers();
     * int refreshedCount = userDao.batchRefresh(users);
     * System.out.println(refreshedCount + " users refreshed");
     * }</pre>
     *
     * @param entities the collection of entities to refresh, or {@code null}/empty to return {@code 0}. The collection is
     *        copied once, before the DAO's entity class is resolved.
     * @return the number of entities (input elements) that were updated from a matching database row, or {@code 0} if {@code entities} is {@code null} or empty.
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
     * Large collections will be processed in batches of the specified size. An entity whose ID (or a component of its
     * composite ID) is {@code null} is skipped and not counted; see {@link #batchRefresh(Collection, Collection, int)} for how
     * rows are matched.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> cachedUsers = getCachedUsers();   // 10000 cached entities
     * int refreshedCount = userDao.batchRefresh(cachedUsers, 1000);
     * System.out.println(refreshedCount + " users refreshed from database");
     * }</pre>
     *
     * @param entities the collection of entities to refresh, or {@code null}/empty to return {@code 0}. The collection is
     *        copied once, before the DAO's entity class is resolved.
     * @param batchSize maximum number of distinct, matchable IDs per query, including follow-up queries
     * @return the number of entities (input elements) that were updated from a matching database row, or {@code 0} if {@code entities} is {@code null} or empty.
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
        N.checkArgPositive(batchSize, cs.batchSize);

        final List<? extends T> entityList = DaoUtil.snapshotArguments(entities);
        if (N.isEmpty(entityList)) {
            return 0;
        }

        final T first = entityList.getFirst();
        N.checkArgNotNull(first, "The first element in the specified collection 'entities' cannot be null");

        final Class<?> cls = resolveEntityClass(first);
        final Collection<String> propNamesToRefresh = JdbcUtil.getSelectPropNames(cls);

        return batchRefresh(entityList, propNamesToRefresh, batchSize);
    }

    /**
     * Refreshes specific properties of multiple entities using the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     * Only the specified properties will be reloaded and copied into the input entities in place. An entity whose ID (or a
     * component of its composite ID) is {@code null} is skipped and not counted; see
     * {@link #batchRefresh(Collection, Collection, int)} for how rows are matched.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = getCachedUsers();
     * // Only refresh balance and lastModified for all users
     * int count = userDao.batchRefresh(users, Arrays.asList("balance", "lastModified"));
     * }</pre>
     *
     * @param entities the collection of entities to refresh, or {@code null}/empty to return {@code 0}. The collection is
     *        copied once, before the DAO's entity class is resolved.
     * @param propNamesToRefresh mapped property or column names to reload, excluding joins. Equivalent spellings
     *        are merged once in encounter order. Must be nonempty. The collection is copied once,
     *        before the DAO's entity class is resolved.
     * @return the number of entities (input elements) that were updated from a matching database row, or {@code 0} if {@code entities} is {@code null} or empty.
     *         Note: if multiple input entities share the same ID, all of them are refreshed and counted.
     * @throws IllegalArgumentException if {@code entities} contains a {@code null} element,
     *                                  {@code propNamesToRefresh} is {@code null} or empty,
     *                                  or {@code propNamesToRefresh} contains a null, blank, unknown or unmapped property name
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

    // WHY: query refresh batches directly via list(selectPropNames, condition) instead of casting
    // extracted composite Seid values to ID and calling batchGet, which causes heap pollution /
    // ClassCastException when a composite-ID DAO overrides batchGet expecting a bean or record ID type.
    private List<T> queryRefreshBatch(final List<RefreshGroup<T>> batch, final Collection<String> selectPropNames, final List<String> idPropNameList,
            final BeanInfo entityInfo, final BatchProjection.Handles handles, final boolean trackHandles) throws SQLException {
        final Condition cond = refreshBatchCondition(batch, idPropNameList, entityInfo);
        // Pass a fresh copy per query so a list override or handler cannot mutate selectPropNames or canonicalPropNames.
        final List<String> querySelection = new ArrayList<>(selectPropNames);
        final BatchProjection projection = trackHandles ? new BatchProjection(this, entityInfo, new PropInfo[0], handles) : null;
        final List<T> rows;
        try (projection) {
            rows = list(querySelection, cond);
        } catch (final Throwable failure) { // NOSONAR - include direct mapper calls in the failed batch
            if (projection != null) {
                projection.captureFailure();
            }
            throw failure;
        }

        handles.capture(projection, rows);

        if (N.size(rows) > batch.size()) {
            throw new DuplicateResultException("More records returned (" + rows.size() + ") than distinct IDs (" + batch.size() + ")");
        }

        return rows;
    }

    private static <T> Condition refreshBatchCondition(final List<RefreshGroup<T>> batch, final List<String> idPropNameList, final BeanInfo entityInfo) {
        if (idPropNameList.size() == 1) {
            final List<Object> values = new ArrayList<>(batch.size());
            for (final RefreshGroup<T> entry : batch) {
                values.add(entry.id);
            }
            return DaoUtil.singlePropValuesToCondition(idPropNameList.getFirst(), values, entityInfo);
        }

        if (batch.size() == 1) {
            return DaoUtil.entityIdToCondition((EntityId) batch.getFirst().id, idPropNameList, entityInfo);
        }

        final Condition[] alternatives = new Condition[batch.size()];
        for (int i = 0; i < batch.size(); i++) {
            alternatives[i] = DaoUtil.entityIdToCondition((EntityId) batch.get(i).id, idPropNameList, entityInfo);
        }
        return Filters.or(alternatives);
    }

    /**
     * SQL may match values that differ in collation, numeric scale, time zone or timestamp precision.
     * For a multi-ID query, ask the database about ambiguous spellings before assigning a row.
     * Comparing case-insensitively here would update unrelated entities on a case-sensitive column.
     */
    private void matchRefreshIds(final List<RefreshGroup<T>> ids, final Collection<String> selectPropNames, final List<String> idNames,
            final BeanInfo entityInfo, final List<RefreshGroup<T>> pending, final Map<Object, T> rows, final BatchProjection.Handles handles,
            final boolean trackHandles, final boolean trackProbeHandles) throws SQLException {
        final Map<Object, Integer> counts = N.newHashMap(ids.size());
        final Function<Object, Object> componentHint = pending == null ? DaoUtil::normalizedMatchCandidate
                : DaoUtil.matchHintForBatch(rows.keySet(), idNames.size() > 1);
        final Object[] hints = new Object[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            hints[i] = DaoUtil.normalizedMatchKey(ids.get(i).key, idNames, componentHint);
            counts.put(hints[i], 0);
        }

        boolean verifyAll = false;
        for (final Object key : rows.keySet()) {
            if (counts.computeIfPresent(DaoUtil.normalizedMatchKey(key, idNames, componentHint), (hint, count) -> count + 1) == null) {
                // The database matched a spelling outside our hints (for example, it ignored
                // punctuation). Any ID could have selected this row, even one with an exact hit.
                verifyAll = true;
                break;
            }
        }

        // A row with an exact ID can also match a spelling or a rounded time outside the hints. Pool those
        // possible aliases across batches. If a returned row has no hint at all, keep this
        // batch separate so the original result can establish a hit for the whole group.
        final List<RefreshGroup<T>> unresolved = verifyAll && pending != null ? new ArrayList<>() : pending;
        for (int i = 0; i < ids.size(); i++) {
            final RefreshGroup<T> entry = ids.get(i);
            final int matches = counts.get(hints[i]);
            final T exact = rows.get(entry.key);
            if (unresolved != null && exact == null && (verifyAll || matches == 0)) {
                unresolved.add(entry);
            } else if (verifyAll || matches > 1 || (matches == 1 && exact == null)) {
                entry.source = loadRefreshId(entry, selectPropNames, idNames, entityInfo, handles, trackHandles);
            } else {
                entry.source = exact;
            }
        }

        if (verifyAll && N.notEmpty(unresolved)) {
            // If every ID is unresolved, the first query already established that the full group has a hit.
            // Probe queries only need ID columns to test existence without transferring large payloads/LOBs.
            DaoUtil.verifyMissingKeys(unresolved,
                    group -> group.size() == ids.size() || N.notEmpty(queryRefreshBatch(group, idNames, idNames, entityInfo, handles, trackProbeHandles)),
                    entry -> entry.source = loadRefreshId(entry, selectPropNames, idNames, entityInfo, handles, trackHandles));
        }
    }

    private T loadRefreshId(final RefreshGroup<T> entry, final Collection<String> selectPropNames, final List<String> idPropNameList, final BeanInfo entityInfo,
            final BatchProjection.Handles handles, final boolean trackHandles) throws SQLException {
        final List<T> verified = queryRefreshBatch(List.of(entry), selectPropNames, idPropNameList, entityInfo, handles, trackHandles);
        return N.isEmpty(verified) ? null : verified.getFirst();
    }

    /**
     * Reloads the selected properties of each matching entity in batches of distinct IDs.
     *
     * <p>Rows are matched by ID. Arrays, text builders and atomic scalar values compare by content. An entity with a
     * null ID or a null component of a composite ID is skipped and excluded from the count.
     * The same stored row can refresh multiple inputs, including IDs that the database considers equal
     * despite differences in case, accents, spaces, dashes, decimal scale, signed zero or time zone.
     * For time and timestamp IDs the driver can also round or truncate fractional seconds.
     * The DAO can combine unresolved text and temporal IDs from several batches and recheck them in groups.
     * It can also query individual IDs to confirm matches under the database collation, for example
     * {@code Y} and {@code Ü} under Swedish primary collation or {@code aa} and {@code å} under
     * Danish primary collation. This also applies to enum IDs stored by name. Use IDs that are
     * unique under the column's comparison rules.
     * All lookups finish before any entity is changed. Each matching input counts once,
     * including repeated IDs across batches. Only requested properties are changed, so
     * selecting just non-ID properties preserves the original spelling of each ID.</p>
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
     * @param entities the collection of entities to refresh, or {@code null}/empty to return {@code 0}. The collection is
     *        copied once, before the DAO's entity class is resolved.
     * @param propNamesToRefresh mapped property or column names to reload, excluding joins. Equivalent spellings
     *        are merged once in encounter order. Must be nonempty. The collection is copied once,
     *        before the DAO's entity class is resolved.
     * @param batchSize maximum number of distinct, matchable IDs per query, including follow-up queries
     * @return the number of entities (input elements) that were updated from a matching database row, or {@code 0} if {@code entities} is {@code null} or empty.
     *         Note: if multiple input entities share the same ID, all of them are refreshed and counted.
     * @throws IllegalArgumentException if {@code entities} contains a {@code null} element,
     *                                  {@code propNamesToRefresh} is {@code null} or empty,
     *                                  {@code propNamesToRefresh} contains a null, blank, unknown or unmapped property name,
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
        // WHY a snapshot: targetEntityClass() is overridable and runs before the names are read. A callback that cleared or
        // trimmed the caller's list after the empty check made every matched entity count as refreshed although no requested
        // property was copied (or, with no entities, left the names unchecked).
        final List<String> propNames = DaoUtil.snapshotArguments(propNamesToRefresh);
        N.checkArgNotEmpty(propNames, cs.propNamesToRefresh);
        N.checkArgPositive(batchSize, cs.batchSize);
        // WHY a snapshot: the entities were read after targetEntityClass() below, so a callback that cleared or changed the
        // caller's collection changed which entities were refreshed and counted. Null elements are kept for the checks below.
        final List<? extends T> entityList = DaoUtil.snapshotArguments(entities);

        if (N.isEmpty(entityList)) {
            // Validated as for non-empty entities: a null, blank or unknown name used to pass unnoticed when entities was empty.
            final Class<T> targetClass = targetEntityClass();

            if (targetClass != null) {
                normalizeRefreshPropNames(propNames, ParserUtil.getBeanInfo(targetClass));
            } else {
                for (final String propName : propNames) {
                    checkRefreshPropName(propName, propNames);
                }
            }

            return 0;
        }

        final Iterator<? extends T> it = entityList.iterator();
        final T first = it.next();
        N.checkArgNotNull(first, "The first element in the specified collection 'entities' cannot be null");

        final Class<?> cls = resolveEntityClass(first);
        final List<String> idPropNameList = QueryUtil.idPropNames(cls); // guaranteed non-empty for a CRUD entity class.
        final BeanInfo entityInfo = ParserUtil.getBeanInfo(cls);
        final Set<String> canonicalPropNames = normalizeRefreshPropNames(propNames, entityInfo);
        final boolean isCompositeId = idPropNameList.size() > 1;
        final Function<T, Object> idExtractorFunc = DaoUtil.createIdExtractor(idPropNameList, entityInfo);

        // The ordered list holds the groups themselves. Only grouping needs the hash table,
        // so neither the queries nor the merge need another ID lookup or an ordered map.
        final Map<Object, RefreshGroup<T>> targets = N.newHashMap(entityList.size());
        final List<RefreshGroup<T>> idsToLoad = new ArrayList<>(entityList.size());

        // WHY: validate non-null elements and group targets by precomputed valueKey in one pass
        // (avoiding redundant iterations over entities and repeated DaoUtil.valueKey() allocations).
        T current = first;
        while (true) {
            final Object id = idExtractorFunc.apply(current);

            // A null ID component cannot match a row. Array components compare by content.
            if (id != null && (!isCompositeId || isMatchableExtractedCompositeId((EntityId) id, idPropNameList))) {
                final Object key = DaoUtil.valueKey(id);
                final RefreshGroup<T> group = targets.get(key);

                if (group == null) {
                    final RefreshGroup<T> created = new RefreshGroup<>(id, key, current);
                    idsToLoad.add(created);
                    targets.put(key, created);
                } else {
                    group.add(current);
                }
            }

            if (!it.hasNext()) {
                break;
            }

            current = it.next();
            if (current == null) {
                throw new IllegalArgumentException("An element of 'entities' cannot be null");
            }
        }

        if (idsToLoad.isEmpty()) {
            return 0;
        }

        final Collection<String> selectPropNames = DaoUtil.getRefreshSelectPropNames(canonicalPropNames, idPropNameList);

        // Check the whole input for ambiguous rows before mutating any target. Index each
        // query separately so the same stored row can satisfy different IDs in two batches.
        final boolean checkAliases = DaoUtil.mayHaveKeyAliases(entityInfo, idPropNameList);
        final boolean checkMisses = checkAliases && N.anyMatch(idPropNameList, name -> DaoUtil.mayMatchOutsideHintFor(entityInfo.getPropInfo(name)));
        final List<RefreshGroup<T>> pending = checkMisses ? new ArrayList<>() : null;

        // Track handles whenever the entity class has any handle-bearing property: a DAO list override or handler
        // may expand the effective projection beyond selectPropNames or idPropNameList and fetch unmerged handles.
        final boolean trackHandles = BatchProjection.mayReadHandles(entityInfo);
        final boolean trackProbeHandles = trackHandles;
        final boolean multipleQueries = idsToLoad.size() > batchSize || (checkAliases && idsToLoad.size() > 1);
        try (var handles = new BatchProjection.Handles()) {
            DaoUtil.readBatches(this, multipleQueries, () -> {
                for (int i = 0, end, size = idsToLoad.size(); i < size; i = end) {
                    end = i + Math.min(batchSize, size - i);
                    final List<RefreshGroup<T>> batch = idsToLoad.subList(i, end);
                    final List<T> batchRows = queryRefreshBatch(batch, selectPropNames, idPropNameList, entityInfo, handles, trackHandles);

                    if (batch.size() == 1) {
                        // queryRefreshBatch already ruled out a second row. A single predicate identifies
                        // the target under database collation. For exact types, still check a custom list's result.
                        if (N.notEmpty(batchRows)) {
                            final RefreshGroup<T> group = batch.getFirst();
                            final T row = batchRows.getFirst();
                            if (checkAliases || group.key.equals(DaoUtil.valueKey(idExtractorFunc.apply(row)))) {
                                group.source = row;
                            }
                        }
                    } else if (N.notEmpty(batchRows)) {
                        final Map<Object, T> rows = N.newHashMap(batchRows.size());
                        for (final T row : batchRows) {
                            final Object id = idExtractorFunc.apply(row);
                            if (rows.putIfAbsent(DaoUtil.valueKey(id), row) != null) {
                                throw new DuplicateResultException("More than one record found for id: " + id);
                            }
                        }

                        if (checkAliases) {
                            matchRefreshIds(batch, selectPropNames, idPropNameList, entityInfo, pending, rows, handles, trackHandles, trackProbeHandles);
                        } else {
                            for (final RefreshGroup<T> entry : batch) {
                                entry.source = rows.get(entry.key);
                            }
                        }
                    }

                    // Combine misses from different batches, draining a full group as soon as possible.
                    // The last batch can be empty, so flush the tail even when it returns no rows.
                    if (pending != null) {
                        while (pending.size() >= batchSize || (end == size && !pending.isEmpty())) {
                            final List<RefreshGroup<T>> group = pending.subList(0, Math.min(pending.size(), batchSize));
                            // Probe queries only need ID columns to test existence without transferring large payloads/LOBs.
                            DaoUtil.verifyMissingKeys(group,
                                    part -> N.notEmpty(queryRefreshBatch(part, idPropNameList, idPropNameList, entityInfo, handles, trackProbeHandles)),
                                    entry -> entry.source = loadRefreshId(entry, selectPropNames, idPropNameList, entityInfo, handles, trackHandles));
                            group.clear();
                        }
                    }
                }
                return null;
            });

            int refreshedCount = 0;
            final List<T> refreshedTargets = trackHandles || trackProbeHandles ? new ArrayList<>(idsToLoad.size()) : null;
            for (final RefreshGroup<T> group : idsToLoad) {
                if (group.source == null) {
                    continue;
                }

                Beans.mergeInto(group.source, group.firstTarget, canonicalPropNames, Fn.selectFirst());
                refreshedCount++;
                if (refreshedTargets != null) {
                    refreshedTargets.add(group.firstTarget);
                }
                if (group.additionalTargets != null) {
                    for (final T target : group.additionalTargets) {
                        Beans.mergeInto(group.source, target, canonicalPropNames, Fn.selectFirst());
                        if (refreshedTargets != null) {
                            refreshedTargets.add(target);
                        }
                    }
                    refreshedCount += group.additionalTargets.size();
                }
            }

            if (refreshedTargets != null) {
                // Always verify retained handles because additionalTargets can make refreshedTargets.size()
                // match the captured row count even when verification/probe queries discarded rows.
                handles.deliver(refreshedTargets, true);
            }

            return refreshedCount;
        }
    }

}
