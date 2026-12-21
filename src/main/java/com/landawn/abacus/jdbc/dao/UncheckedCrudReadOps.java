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
import java.util.Collection;
import java.util.List;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.AbstractQuery;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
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
 * Unchecked-exception read capability of the unchecked CRUD DAOs ({@link UncheckedCrudDao}, {@link UncheckedNonUpdateCrudDao},
 * {@link UncheckedReadOnlyCrudDao}): the methods of {@link CrudReadOps}, throwing {@link UncheckedSQLException} instead of
 * {@link SQLException}.
 *
 * <p>For non-unique single-property queries ({@code queryForBoolean} through {@code queryForSingleNonNull}), if more than
 * one record matches {@code id} (for example, on a table or view without a unique key), only the first record is read;
 * use {@link #queryForUniqueValue} or {@link #queryForUniqueNonNull} when uniqueness must be enforced.</p>
 *
 * @param <T> entity type
 * @param <ID> id type
 * @param <TD> self DAO type
 * @see CrudReadOps
 * @see UncheckedCrudDao
 */
@SuppressWarnings({ "RedundantThrows", "resource" })
@Beta
sealed interface UncheckedCrudReadOps<T, ID, TD extends UncheckedDaoBase<T, TD>> extends CrudReadOps<T, ID, TD>, UncheckedReadOps<T, TD>
        permits UncheckedCrudDao, UncheckedNonUpdateCrudDao, UncheckedReadOnlyCrudDao {
    /**
     * Queries for a boolean value from a single property of the entity with the specified ID.
     * Returns an empty {@code OptionalBoolean} only when no record matches the given id. If a matching record's value is SQL {@code null},
     * the returned optional is <i>present</i> and holds the primitive default ({@code false}); use
     * {@link #queryForSingleValue(String, Object, Class)} to distinguish SQL {@code null} from a real {@code false}.
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return an {@code OptionalBoolean} holding the selected value when a record matches the id (present, holding the primitive default {@code false} when the value is SQL {@code null}), or an empty {@code OptionalBoolean} when no record matches the id
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForBoolean()
     * @see <a href="CrudDao.html#queryForBoolean(java.lang.String,java.lang.Object)">Example for CrudDao.queryForBoolean</a>
     */
    @Override
    OptionalBoolean queryForBoolean(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries for a char value from a single property of the entity with the specified ID.
     * Returns an empty {@code OptionalChar} only when no record matches the given id. If a matching record's value is SQL {@code null}
     * or an empty string, the returned optional is <i>present</i> and holds the primitive default ({@code (char) 0}); use
     * {@link #queryForSingleValue(String, Object, Class)} with {@code Character.class} to distinguish SQL {@code null} or an empty
     * string from a real {@code (char) 0}.
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return an {@code OptionalChar} holding the selected value when a record matches the id (present, holding the primitive default {@code (char) 0} when the value is SQL {@code null} or an empty string), or an empty {@code OptionalChar} when no record matches the id
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForChar()
     * @see <a href="CrudDao.html#queryForChar(java.lang.String,java.lang.Object)">Example for CrudDao.queryForChar</a>
     */
    @Override
    OptionalChar queryForChar(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries for a byte value from a single property of the entity with the specified ID.
     * Returns an empty {@code OptionalByte} only when no record matches the given id. If a matching record's value is SQL {@code null},
     * the returned optional is <i>present</i> and holds the primitive default ({@code 0}); use
     * {@link #queryForSingleValue(String, Object, Class)} to distinguish SQL {@code null} from a real {@code 0}.
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return an {@code OptionalByte} holding the selected value when a record matches the id (present, holding the primitive default {@code 0} when the value is SQL {@code null}), or an empty {@code OptionalByte} when no record matches the id
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForByte()
     * @see <a href="CrudDao.html#queryForByte(java.lang.String,java.lang.Object)">Example for CrudDao.queryForByte</a>
     */
    @Override
    OptionalByte queryForByte(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries for a short value from a single property of the entity with the specified ID.
     * Returns an empty {@code OptionalShort} only when no record matches the given id. If a matching record's value is SQL {@code null},
     * the returned optional is <i>present</i> and holds the primitive default ({@code 0}); use
     * {@link #queryForSingleValue(String, Object, Class)} to distinguish SQL {@code null} from a real {@code 0}.
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return an {@code OptionalShort} holding the selected value when a record matches the id (present, holding the primitive default {@code 0} when the value is SQL {@code null}), or an empty {@code OptionalShort} when no record matches the id
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForShort()
     * @see <a href="CrudDao.html#queryForShort(java.lang.String,java.lang.Object)">Example for CrudDao.queryForShort</a>
     */
    @Override
    OptionalShort queryForShort(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries for an integer value from a single property of the entity with the specified ID.
     * Returns an empty {@code OptionalInt} only when no record matches the given id. If a matching record's value is SQL {@code null},
     * the returned optional is <i>present</i> and holds the primitive default ({@code 0}); use
     * {@link #queryForSingleValue(String, Object, Class)} to distinguish SQL {@code null} from a real {@code 0}.
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return an {@code OptionalInt} holding the selected value when a record matches the id (present, holding the primitive default {@code 0} when the value is SQL {@code null}), or an empty {@code OptionalInt} when no record matches the id
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForInt()
     * @see <a href="CrudDao.html#queryForInt(java.lang.String,java.lang.Object)">Example for CrudDao.queryForInt</a>
     */
    @Override
    OptionalInt queryForInt(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries for a long value from a single property of the entity with the specified ID.
     * Returns an empty {@code OptionalLong} only when no record matches the given id. If a matching record's value is SQL {@code null},
     * the returned optional is <i>present</i> and holds the primitive default ({@code 0L}); use
     * {@link #queryForSingleValue(String, Object, Class)} to distinguish SQL {@code null} from a real {@code 0L}.
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return an {@code OptionalLong} holding the selected value when a record matches the id (present, holding the primitive default {@code 0L} when the value is SQL {@code null}), or an empty {@code OptionalLong} when no record matches the id
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForLong()
     * @see <a href="CrudDao.html#queryForLong(java.lang.String,java.lang.Object)">Example for CrudDao.queryForLong</a>
     */
    @Override
    OptionalLong queryForLong(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries for a float value from a single property of the entity with the specified ID.
     * Returns an empty {@code OptionalFloat} only when no record matches the given id. If a matching record's value is SQL {@code null},
     * the returned optional is <i>present</i> and holds the primitive default ({@code 0f}); use
     * {@link #queryForSingleValue(String, Object, Class)} to distinguish SQL {@code null} from a real {@code 0f}.
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return an {@code OptionalFloat} holding the selected value when a record matches the id (present, holding the primitive default {@code 0f} when the value is SQL {@code null}), or an empty {@code OptionalFloat} when no record matches the id
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForFloat()
     * @see <a href="CrudDao.html#queryForFloat(java.lang.String,java.lang.Object)">Example for CrudDao.queryForFloat</a>
     */
    @Override
    OptionalFloat queryForFloat(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries for a double value from a single property of the entity with the specified ID.
     * Returns an empty {@code OptionalDouble} only when no record matches the given id. If a matching record's value is SQL {@code null},
     * the returned optional is <i>present</i> and holds the primitive default ({@code 0d}); use
     * {@link #queryForSingleValue(String, Object, Class)} to distinguish SQL {@code null} from a real {@code 0d}.
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return an {@code OptionalDouble} holding the selected value when a record matches the id (present, holding the primitive default {@code 0d} when the value is SQL {@code null}), or an empty {@code OptionalDouble} when no record matches the id
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForDouble()
     * @see <a href="CrudDao.html#queryForDouble(java.lang.String,java.lang.Object)">Example for CrudDao.queryForDouble</a>
     */
    @Override
    OptionalDouble queryForDouble(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries for a String value from a single property of the entity with the specified ID.
     * Returns a {@code Nullable} containing the value, which can be {@code null} if the database value is {@code null}.
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return a present {@code Nullable} holding the {@code String} value (possibly {@code null} for a SQL {@code NULL}) when a record matches {@code id}, or {@code Nullable.empty()} if no record matches
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForString()
     * @see <a href="CrudDao.html#queryForString(java.lang.String,java.lang.Object)">Example for CrudDao.queryForString</a>
     */
    @Override
    Nullable<String> queryForString(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries for a Date value from a single property of the entity with the specified ID.
     * Returns a {@code Nullable} containing the value, which can be {@code null} if the database value is {@code null}.
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return a present {@code Nullable} holding the {@code Date} value (possibly {@code null} for a SQL {@code NULL}) when a record matches {@code id}, or {@code Nullable.empty()} if no record matches
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForDate()
     * @see <a href="CrudDao.html#queryForDate(java.lang.String,java.lang.Object)">Example for CrudDao.queryForDate</a>
     */
    @Override
    Nullable<java.sql.Date> queryForDate(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries for a Time value from a single property of the entity with the specified ID.
     * Returns a {@code Nullable} containing the value, which can be {@code null} if the database value is {@code null}.
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return a present {@code Nullable} holding the {@code Time} value (possibly {@code null} for a SQL {@code NULL}) when a record matches {@code id}, or {@code Nullable.empty()} if no record matches
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForTime()
     * @see <a href="CrudDao.html#queryForTime(java.lang.String,java.lang.Object)">Example for CrudDao.queryForTime</a>
     */
    @Override
    Nullable<java.sql.Time> queryForTime(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries for a Timestamp value from a single property of the entity with the specified ID.
     * Returns a {@code Nullable} containing the value, which can be {@code null} if the database value is {@code null}.
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return a present {@code Nullable} holding the {@code Timestamp} value (possibly {@code null} for a SQL {@code NULL}) when a record matches {@code id}, or {@code Nullable.empty()} if no record matches
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForTimestamp()
     * @see <a href="CrudDao.html#queryForTimestamp(java.lang.String,java.lang.Object)">Example for CrudDao.queryForTimestamp</a>
     */
    @Override
    Nullable<java.sql.Timestamp> queryForTimestamp(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries for a byte array value from a single property of the entity with the specified ID.
     * Returns a {@code Nullable} containing the value, which can be {@code null} if the database value is {@code null}.
     * This is typically used for BLOB data.
     *
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @return a present {@code Nullable} holding the byte array value (possibly {@code null} for a SQL {@code NULL}) when a record matches {@code id}, or {@code Nullable.empty()} if no record matches
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForBytes()
     * @see <a href="CrudDao.html#queryForBytes(java.lang.String,java.lang.Object)">Example for CrudDao.queryForBytes</a>
     */
    @Override
    Nullable<byte[]> queryForBytes(final String singleSelectPropName, final ID id) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries for a single value of the specified type from a property of the entity with the specified ID.
     * The type handler for {@code targetValueType} determines how SQL {@code NULL} is represented.
     * For example, {@code Integer.class} preserves it as a present {@code null} value, while {@code int.class}
     * yields zero and {@code OptionalInt.class} yields an empty {@code OptionalInt}.
     * An empty {@code Nullable} always means that no row matched.
     *
     * @param <V> the specific property value type to be retrieved and converted
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @param targetValueType the class of the value type to convert to
     * @return a {@code Nullable} holding the value (possibly {@code null} for a SQL {@code NULL}) when a record
     *         matches, or an empty {@code Nullable} if no record exists
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} or {@code targetValueType} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#queryForSingleValue(Class)
     * @see <a href="CrudDao.html#queryForSingleValue(java.lang.String,java.lang.Object,java.lang.Class)">Example for CrudDao.queryForSingleValue</a>
     */
    @Override
    <V> Nullable<V> queryForSingleValue(final String singleSelectPropName, final ID id, final Class<? extends V> targetValueType)
            throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Queries for a single non-null value of the specified type from a property of the entity.
     * An empty {@code Optional} means no record matches the {@code id}. A matched value that converts to
     * {@code null} (including SQL {@code null} for a type that preserves null) throws {@link NullPointerException}.
     *
     * @param <V> the specific property value type to be retrieved and converted
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @param targetValueType the class of the value type to convert to
     * @return an {@code Optional} containing the converted non-null value when a record matches the {@code id}, or an
     *         empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} or {@code targetValueType} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws NullPointerException if a record is found but the value converted to {@code targetValueType}
     *         is {@code null}
     * @see AbstractQuery#queryForSingleNonNull(Class)
     * @see <a href="CrudDao.html#queryForSingleNonNull(java.lang.String,java.lang.Object,java.lang.Class)">Example for CrudDao.queryForSingleNonNull</a>
     */
    @Override
    <V> Optional<V> queryForSingleNonNull(final String singleSelectPropName, final ID id, final Class<? extends V> targetValueType)
            throws IllegalArgumentException, UncheckedSQLException, NullPointerException;

    /**
     * Queries for a single non-null value using a custom row mapper.
     * This allows for complex transformations of the result.
     *
     * @param <V> the value type produced by the row mapper
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @param rowMapper the custom mapper that transforms a single-column {@link java.sql.ResultSet} row
     * @return an {@link Optional} containing the mapped value if a record matches the {@code id}, otherwise empty
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the matched record
     *         (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     * @see #queryForSingleNonNull(String, Object, Class)
     * @see <a href="CrudDao.html#queryForSingleNonNull(java.lang.String,java.lang.Object,com.landawn.abacus.jdbc.Jdbc.RowMapper)">Example for CrudDao.queryForSingleNonNull</a>
     */
    @Beta
    @Override
    <V> Optional<V> queryForSingleNonNull(final String singleSelectPropName, final ID id, final Jdbc.RowMapper<? extends V> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, NullPointerException;

    /**
     * Queries for a unique single result of the specified type.
     * Throws {@link DuplicateResultException} if more than one record matches the given {@code id}.
     * The type handler for {@code targetValueType} determines how SQL {@code NULL} is represented.
     * For example, {@code Integer.class} preserves it as a present {@code null} value, while {@code int.class}
     * yields zero and {@code OptionalInt.class} yields an empty {@code OptionalInt}.
     * An empty {@code Nullable} always means that no row matched.
     *
     * @param <V> the specific property value type to be retrieved and converted
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @param targetValueType the class of the value type to convert to
     * @return a {@code Nullable} holding the unique value (possibly {@code null} for a SQL {@code NULL}) when a
     *         record matches, or an empty {@code Nullable} if no record exists
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} or {@code targetValueType} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @see AbstractQuery#queryForUniqueValue(Class)
     * @see <a href="CrudDao.html#queryForUniqueValue(java.lang.String,java.lang.Object,java.lang.Class)">Example for CrudDao.queryForUniqueValue</a>
     */
    @Override
    <V> Nullable<V> queryForUniqueValue(final String singleSelectPropName, final ID id, final Class<? extends V> targetValueType)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException;

    /**
     * Queries for a unique non-null result of the specified type.
     * Throws {@link DuplicateResultException} if more than one record matches the given {@code id}.
     * An empty {@code Optional} means no record matches the {@code id}. A matched value that converts to
     * {@code null} (including SQL {@code null} for a type that preserves null) throws {@link NullPointerException}.
     *
     * @param <V> the specific property value type to be retrieved and converted
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @param targetValueType the class of the value type to convert to
     * @return an {@code Optional} containing the converted non-null value when exactly one record matches the {@code id},
     *         or an empty {@code Optional} if no record matches
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} or {@code targetValueType} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws NullPointerException if a record is found but the value converted to {@code targetValueType}
     *         is {@code null}
     * @see AbstractQuery#queryForUniqueNonNull(Class)
     * @see <a href="CrudDao.html#queryForUniqueNonNull(java.lang.String,java.lang.Object,java.lang.Class)">Example for CrudDao.queryForUniqueNonNull</a>
     */
    @Override
    <V> Optional<V> queryForUniqueNonNull(final String singleSelectPropName, final ID id, final Class<? extends V> targetValueType)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, NullPointerException;

    /**
     * Queries for a unique non-null result using a custom row mapper.
     * Throws {@link DuplicateResultException} if more than one record matches the given {@code id}.
     *
     * @param <V> the value type produced by the row mapper
     * @param singleSelectPropName the property name to select
     * @param id the entity ID
     * @param rowMapper the custom mapper that transforms a single-column {@link java.sql.ResultSet} row
     * @return an {@link Optional} containing the mapped unique value if a record matches the {@code id}, otherwise empty
     * @throws IllegalArgumentException if {@code singleSelectPropName} is {@code null}, empty, or blank, or if {@code id} or {@code rowMapper} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         reading the result or invoking the JDBC callback
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @throws NullPointerException if {@code rowMapper} returns {@code null} for the matched record
     *         (a {@code null} mapping result is not collapsed to an empty {@code Optional})
     * @see #queryForUniqueNonNull(String, Object, Class)
     * @see <a href="CrudDao.html#queryForUniqueNonNull(java.lang.String,java.lang.Object,com.landawn.abacus.jdbc.Jdbc.RowMapper)">Example for CrudDao.queryForUniqueNonNull</a>
     */
    @Beta
    @Override
    <V> Optional<V> queryForUniqueNonNull(final String singleSelectPropName, final ID id, final Jdbc.RowMapper<? extends V> rowMapper)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, NullPointerException;

    /**
     * Retrieves an entity by its ID.
     * This is a convenience default method that wraps the result of {@link #getOrNull(Object)} in an {@link Optional}.
     *
     * @param id the ID of the entity to retrieve
     * @return an {@link Optional} containing the entity if found, otherwise empty
     * @throws IllegalArgumentException if {@code id} is {@code null},
     *         or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @see <a href="CrudDao.html#get(java.lang.Object)">Example for CrudDao.get</a>
     */
    @Override
    default Optional<T> get(final ID id) throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException {
        return Optional.ofNullable(getOrNull(id));
    }

    /**
     * Retrieves an entity by its ID with only the selected properties populated.
     * Properties not in the select list will have their default (un-set) values.
     * This is a convenience default method that wraps the result of {@link #getOrNull(Object, Collection)}
     * in an {@link Optional}.
     *
     * @param id the ID of the entity to retrieve
     * @param selectPropNames the properties to select, excluding properties of joining entities.
     *         All non-join properties will be selected if {@code null} or empty
     * @return an {@link Optional} containing the entity if found, otherwise empty
     * @throws IllegalArgumentException if {@code id} is {@code null},
     *         if {@code selectPropNames} contains a {@code null}, empty, or blank property name,
     *         or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @see <a href="CrudDao.html#get(java.lang.Object,java.util.Collection)">Example for CrudDao.get</a>
     */
    @Override
    default Optional<T> get(final ID id, final Collection<String> selectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException {
        return Optional.ofNullable(getOrNull(id, selectPropNames));
    }

    /**
     * Retrieves an entity by its ID, returning {@code null} if not found.
     * Unlike {@link #get(Object)}, the entity is returned directly rather than wrapped in an {@link Optional}.
     *
     * @param id the ID of the entity to retrieve
     * @return the entity if found, otherwise {@code null}
     * @throws IllegalArgumentException if {@code id} is {@code null},
     *         or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @see <a href="CrudDao.html#getOrNull(java.lang.Object)">Example for CrudDao.getOrNull</a>
     */
    @Override
    T getOrNull(final ID id) throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException;

    /**
     * Retrieves an entity by its ID with only the selected properties populated, returning {@code null} if not found.
     * This is useful for performance optimization when you only need specific fields.
     *
     * @param id the ID of the entity to retrieve
     * @param selectPropNames the properties to select, excluding properties of joining entities.
     *         All non-join properties will be selected if {@code null} or empty
     * @return the entity if found, otherwise {@code null}
     * @throws IllegalArgumentException if {@code id} is {@code null},
     *         if {@code selectPropNames} contains a {@code null}, empty, or blank property name,
     *         or selected result columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if more than one record matches the given {@code id}
     * @see <a href="CrudDao.html#getOrNull(java.lang.Object,java.util.Collection)">Example for CrudDao.getOrNull</a>
     */
    @Override
    T getOrNull(final ID id, final Collection<String> selectPropNames) throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException;

    /**
     * Retrieves multiple entities by their IDs using the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}). Loads all mapped non-join properties.
     * See {@link #batchGet(Collection, Collection, int)} for ID matching rules.
     *
     * @param ids IDs to retrieve, or {@code null} for an empty result
     * @return matching entities in database result order within each batch. Duplicate input IDs are treated
     *         as one. A row matched by different IDs is returned once across batches when its ID can be verified.
     * @throws IllegalArgumentException for invalid IDs as described in {@link #batchGet(Collection, Collection, int)},
     *         or if selected columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @see <a href="CrudDao.html#batchGet(java.util.Collection)">Example for CrudDao.batchGet</a>
     */
    @Override
    default List<T> batchGet(final Collection<? extends ID> ids) throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException {
        return batchGet(ids, null);
    }

    /**
     * Retrieves multiple entities by their IDs with a specified batch size.
     * Loads all mapped non-join properties. See {@link #batchGet(Collection, Collection, int)} for ID matching rules.
     *
     * @param ids IDs to retrieve, or {@code null} for an empty result
     * @param batchSize maximum number of distinct, matchable IDs per query
     * @return matching entities in database result order within each batch. Duplicate input IDs are treated
     *         as one. A row matched by different IDs is returned once across batches when its ID can be verified.
     * @throws IllegalArgumentException if {@code batchSize} is not positive, IDs violate the rules in
     *         {@link #batchGet(Collection, Collection, int)} or selected columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @see <a href="CrudDao.html#batchGet(java.util.Collection,int)">Example for CrudDao.batchGet</a>
     */
    @Override
    default List<T> batchGet(final Collection<? extends ID> ids, final int batchSize)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException {
        return batchGet(ids, null, batchSize);
    }

    /**
     * Retrieves multiple entities by their IDs with only selected properties populated.
     * Uses the default batch size ({@link JdbcUtil#DEFAULT_BATCH_SIZE}) and the ID matching rules of
     * {@link #batchGet(Collection, Collection, int)}.
     *
     * @param ids IDs to retrieve, or {@code null} for an empty result
     * @param selectPropNames properties to load, or {@code null} or empty for all mapped non-join properties
     * @return matching entities, with duplicate input IDs treated as one. A row matched by different IDs can
     *         appear in multiple batches if any ID property is omitted or its mapping cannot be verified.
     * @throws IllegalArgumentException for invalid IDs as described in {@link #batchGet(Collection, Collection, int)},
     *         null or blank property names, or selected columns that cannot be mapped to the entity type
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @see <a href="CrudDao.html#batchGet(java.util.Collection,java.util.Collection)">Example for CrudDao.batchGet</a>
     */
    @Override
    default List<T> batchGet(final Collection<? extends ID> ids, final Collection<String> selectPropNames)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException {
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
     * {@link com.landawn.abacus.util.EntityId} instances, maps keyed by property name, or beans and records exposing every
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
     * @param ids IDs to retrieve, or {@code null} for an empty result
     * @param selectPropNames properties to load, or {@code null} or empty for all mapped non-join properties. The collection
     *         is copied once, before the DAO's entity class is resolved, and every batch uses that copy.
     * @param batchSize maximum number of distinct, matchable IDs per query
     * @return matching entities, with duplicate input IDs treated as one and verified IDs matched across batches
     * @throws IllegalArgumentException if {@code batchSize} is not positive, the ID representations are invalid
     *         or mixed, a nonempty composite ID collection contains only nulls, a property name is null or blank,
     *         or selected columns cannot be mapped to the entity type
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if a query batch returns more rows than its number of distinct IDs
     * @see <a href="CrudDao.html#batchGet(java.util.Collection,java.util.Collection,int)">Example for CrudDao.batchGet</a>
     */
    @Override
    default List<T> batchGet(final Collection<? extends ID> ids, final Collection<String> selectPropNames, final int batchSize)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException {
        try {
            return CrudReadOps.super.batchGet(ids, selectPropNames, batchSize);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Checks if an entity with the specified ID exists in the database.
     *
     * @param id the entity ID to check for existence
     * @return {@code true} if an entity with the given ID exists, {@code false} otherwise
     * @throws IllegalArgumentException if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#exists()
     * @see <a href="CrudDao.html#exists(java.lang.Object)">Example for CrudDao.exists</a>
     */
    @Override
    boolean exists(final ID id) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Checks if an entity with the specified ID does not exist in the database.
     * This is a convenience default method that negates the result of {@link #exists(Object)}.
     *
     * @param id the entity ID to check for non-existence
     * @return {@code true} if no entity with the given ID exists, {@code false} otherwise
     * @throws IllegalArgumentException if {@code id} is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @see AbstractQuery#notExists()
     * @see <a href="CrudDao.html#notExists(java.lang.Object)">Example for CrudDao.notExists</a>
     */
    @Beta
    @Override
    default boolean notExists(final ID id) throws IllegalArgumentException, UncheckedSQLException {
        return !exists(id);
    }

    /**
     * Counts matching rows in batches of distinct IDs.
     * Uses the ID matching rules of {@link #batchGet(Collection, Collection, int)}.
     * Queries use batches of up to {@link JdbcUtil#DEFAULT_BATCH_SIZE} distinct, matchable IDs.
     * A row matched by different IDs in separate batches, for example under a case-insensitive collation,
     * contributes once per matching batch.
     *
     * @param ids IDs to count, or {@code null} to return zero
     * @return the sum of the matching row counts across all batches
     * @throws IllegalArgumentException for invalid IDs as described in {@link #batchGet(Collection, Collection, int)}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws ArithmeticException if the total count across all ID batches exceeds the range of an {@code int}
     * @see <a href="CrudDao.html#count(java.util.Collection)">Example for CrudDao.count</a>
     */
    @Beta
    @Override
    default int count(final Collection<? extends ID> ids) throws IllegalArgumentException, UncheckedSQLException, ArithmeticException {
        return count(ids, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Counts matching rows in batches of distinct IDs with a specified batch size.
     * Uses the ID matching rules of {@link #batchGet(Collection, Collection, int)}.
     * A row matched by different IDs in separate batches, for example under a case-insensitive collation,
     * contributes once per matching batch.
     *
     * @param ids IDs to count, or {@code null} to return zero
     * @param batchSize maximum number of distinct, matchable IDs per query; must be positive
     * @return the sum of the matching row counts across all batches
     * @throws IllegalArgumentException if {@code batchSize} is not positive, or for invalid IDs as described in {@link #batchGet(Collection, Collection, int)}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws ArithmeticException if the total count across all ID batches exceeds the range of an {@code int}
     * @see <a href="CrudDao.html#count(java.util.Collection,int)">Example for CrudDao.count</a>
     */
    @Beta
    @Override
    default int count(final Collection<? extends ID> ids, final int batchSize) throws IllegalArgumentException, UncheckedSQLException, ArithmeticException {
        try {
            return CrudReadOps.super.count(ids, batchSize);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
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
     * @param entity the entity to refresh (must not be {@code null} and must have its ID populated)
     * @return {@code true} if the matching database row was found and {@code entity} was updated;
     *         {@code false} if no matching row exists
     * @throws IllegalArgumentException if {@code entity} is {@code null},
     *         or the entity's single ID value is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if more than one record matches the entity's id
     * @throws UnsupportedOperationException if a matching database row is found but the entity cannot be written to in
     *         place because its class is treated as an immutable bean (a record, a builder-based
     *         class, one with no writable property, or one with no accessible no-arg constructor)
     * @see <a href="CrudDao.html#refresh(java.lang.Object)">Example for CrudDao.refresh</a>
     */
    @Beta
    @Override
    default boolean refresh(final T entity) throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return CrudReadOps.super.refresh(entity);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Refreshes specific properties of the given entity from the database.
     * Only the specified properties will be reloaded and copied into {@code entity} in place;
     * other properties are left untouched. The ID properties of {@code entity} locate the database
     * record, including when the DAO declares a separate bean or record type for a composite ID. Every declared id
     * property is matched, as {@link #getOrNull(Object)} matches an id: an entity whose composite id holds {@code null}
     * for one of them matches no row (and is not refreshed).
     *
     * @param entity the entity to refresh (must not be {@code null} and must have its ID populated)
     * @param propNamesToRefresh mapped property or column names to reload, excluding joins. Equivalent spellings
     *         are merged once in encounter order. Must be nonempty. The collection is copied once,
     *         before the DAO's entity class is resolved.
     * @return {@code true} if the matching database row was found and {@code entity} was updated;
     *         {@code false} if no matching row exists
     * @throws IllegalArgumentException if {@code entity} is {@code null}, {@code propNamesToRefresh} is {@code null} or empty,
     *         {@code propNamesToRefresh} contains a null, blank, unknown or unmapped property name,
     *         or the entity's single ID value is {@code null}
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if more than one record matches the entity's id
     * @throws UnsupportedOperationException if a matching database row is found but the entity cannot be written to in
     *         place because its class is treated as an immutable bean (a record, a builder-based
     *         class, one with no writable property, or one with no accessible no-arg constructor)
     * @see <a href="CrudDao.html#refresh(java.lang.Object,java.util.Collection)">Example for CrudDao.refresh</a>
     */
    @Beta
    @Override
    default boolean refresh(final T entity, final Collection<String> propNamesToRefresh)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return CrudReadOps.super.refresh(entity, propNamesToRefresh);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Refreshes multiple entities from the database using the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}). The (non-join) properties of the DAO's entity class are reloaded.
     * Returns the count of entities that were successfully refreshed. An entity whose ID (or a component of its composite ID)
     * is {@code null} is skipped and not counted; see {@link #batchRefresh(Collection, Collection, int)} for how rows are matched.
     *
     * @param entities the collection of entities to refresh, or {@code null}/empty to return {@code 0}. The collection is
     *        copied once, before the DAO's entity class is resolved.
     * @return the number of entities (input elements) that were updated from a matching database row, or {@code 0} if {@code entities} is {@code null} or empty.
     *         Note: if multiple input entities share the same ID, all of them are refreshed and counted.
     * @throws IllegalArgumentException if {@code entities} contains a {@code null} element
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if more than one record matches an entity's id, or if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a matching database row is found but the entity cannot be written to in
     *         place because its class is treated as an immutable bean (a record, a builder-based
     *         class, one with no writable property, or one with no accessible no-arg constructor)
     * @see <a href="CrudDao.html#batchRefresh(java.util.Collection)">Example for CrudDao.batchRefresh</a>
     */
    @Beta
    @Override
    default int batchRefresh(final Collection<? extends T> entities)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        return batchRefresh(entities, JdbcUtil.DEFAULT_BATCH_SIZE);
    }

    /**
     * Refreshes multiple entities from the database with a specified batch size.
     * The (non-join) properties of the DAO's entity class are reloaded.
     * Large collections will be processed in batches of the specified size. An entity whose ID (or a component of its
     * composite ID) is {@code null} is skipped and not counted; see {@link #batchRefresh(Collection, Collection, int)} for how
     * rows are matched.
     *
     * @param entities the collection of entities to refresh, or {@code null}/empty to return {@code 0}. The collection is
     *        copied once, before the DAO's entity class is resolved.
     * @param batchSize maximum number of distinct, matchable IDs per query, including follow-up queries
     * @return the number of entities (input elements) that were updated from a matching database row, or {@code 0} if {@code entities} is {@code null} or empty.
     *         Note: if multiple input entities share the same ID, all of them are refreshed and counted.
     * @throws IllegalArgumentException if {@code entities} contains a {@code null} element, or {@code batchSize} is not positive
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if more than one record matches an entity's id, or if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a matching database row is found but the entity cannot be written to in
     *         place because its class is treated as an immutable bean (a record, a builder-based
     *         class, one with no writable property, or one with no accessible no-arg constructor)
     * @see <a href="CrudDao.html#batchRefresh(java.util.Collection,int)">Example for CrudDao.batchRefresh</a>
     */
    @Beta
    @Override
    default int batchRefresh(final Collection<? extends T> entities, final int batchSize)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return CrudReadOps.super.batchRefresh(entities, batchSize);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Refreshes specific properties of multiple entities using the default batch size
     * ({@link JdbcUtil#DEFAULT_BATCH_SIZE}).
     * Only the specified properties will be reloaded and copied into the input entities in place. An entity whose ID (or a
     * component of its composite ID) is {@code null} is skipped and not counted; see
     * {@link #batchRefresh(Collection, Collection, int)} for how rows are matched.
     *
     * @param entities the collection of entities to refresh, or {@code null}/empty to return {@code 0}. The collection is
     *        copied once, before the DAO's entity class is resolved.
     * @param propNamesToRefresh mapped property or column names to reload, excluding joins. Equivalent spellings
     *         are merged once in encounter order. Must be nonempty. The collection is copied once,
     *         before the DAO's entity class is resolved.
     * @return the number of entities (input elements) that were updated from a matching database row, or {@code 0} if {@code entities} is {@code null} or empty.
     *         Note: if multiple input entities share the same ID, all of them are refreshed and counted.
     * @throws IllegalArgumentException if {@code entities} contains a {@code null} element,
     *         {@code propNamesToRefresh} is {@code null} or empty,
     *         or {@code propNamesToRefresh} contains a null, blank, unknown or unmapped property name
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if more than one record matches an entity's id, or if a query batch returns more rows than its number of distinct IDs
     * @throws UnsupportedOperationException if a matching database row is found but the entity cannot be written to in
     *         place because its class is treated as an immutable bean (a record, a builder-based
     *         class, one with no writable property, or one with no accessible no-arg constructor)
     * @see <a href="CrudDao.html#batchRefresh(java.util.Collection,java.util.Collection)">Example for CrudDao.batchRefresh</a>
     */
    @Beta
    @Override
    default int batchRefresh(final Collection<? extends T> entities, final Collection<String> propNamesToRefresh)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        return batchRefresh(entities, propNamesToRefresh, JdbcUtil.DEFAULT_BATCH_SIZE);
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
     * @param entities the collection of entities to refresh, or {@code null}/empty to return {@code 0}. The collection is
     *        copied once, before the DAO's entity class is resolved.
     * @param propNamesToRefresh mapped property or column names to reload, excluding joins. Equivalent spellings
     *         are merged once in encounter order. Must be nonempty. The collection is copied once,
     *         before the DAO's entity class is resolved.
     * @param batchSize maximum number of distinct, matchable IDs per query, including follow-up queries
     * @return the number of entities (input elements) that were updated from a matching database row, or {@code 0} if {@code entities} is {@code null} or empty.
     *         Note: if multiple input entities share the same ID, all of them are refreshed and counted.
     * @throws IllegalArgumentException if {@code entities} contains a {@code null} element,
     *         {@code propNamesToRefresh} is {@code null} or empty,
     *         {@code propNamesToRefresh} contains a null, blank, unknown or unmapped property name,
     *         or {@code batchSize} is not positive (the property names are validated against the DAO's
     *         entity class also when {@code entities} is empty)
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, executing the query,
     *         or reading the result
     * @throws DuplicateResultException if a query batch returns more than one row for an entity's id, or more rows than its
     *         number of distinct IDs; it is thrown before any entity is refreshed
     * @throws UnsupportedOperationException if a matching database row is found but the entity cannot be written to in
     *         place because its class is treated as an immutable bean (a record, a builder-based
     *         class, one with no writable property, or one with no accessible no-arg constructor)
     * @see <a href="CrudDao.html#batchRefresh(java.util.Collection,java.util.Collection,int)">Example for CrudDao.batchRefresh</a>
     */
    @Beta
    @Override
    default int batchRefresh(final Collection<? extends T> entities, final Collection<String> propNamesToRefresh, final int batchSize)
            throws IllegalArgumentException, UncheckedSQLException, DuplicateResultException, UnsupportedOperationException {
        try {
            return CrudReadOps.super.batchRefresh(entities, propNamesToRefresh, batchSize);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

}
