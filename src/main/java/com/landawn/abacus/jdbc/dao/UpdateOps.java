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
import java.util.Map;

import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.N;

/**
 * Update capability of {@link Dao}: condition-based {@code update} operations. Extends {@link DaoBase}.
 *
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-referencing DAO type
 * @see Dao
 */
@SuppressWarnings({ "RedundantThrows", "resource" })
sealed interface UpdateOps<T, TD extends DaoBase<T, TD>> extends DaoBase<T, TD> permits Dao, CrudUpdateOps, UncheckedUpdateOps {
    /**
     * Updates a single property for all records matching the condition.
     * Convenience method for updating one field.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * int updated = dao.update("status", "INACTIVE", Filters.lt("lastLogin", thirtyDaysAgo));
     * System.out.println("Deactivated " + updated + " users");
     * }</pre>
     *
     * @param propName the property name to update
     * @param propValue the new value for the property
     * @param cond the condition to match records
     * @return the number of records updated
     * @throws IllegalArgumentException if {@code propName} is {@code null} or blank, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an UPDATE statement fails
     */
    default int update(final String propName, final Object propValue, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotBlank(propName, cs.propName);
        N.checkArgNotNull(cond, cs.cond);

        // Must stay mutable: a Jdbc.Handler (beforeInvoke) or an override of update(Map, ...) may add a column to the map (e.g. an
        // audit timestamp), which an immutable map (such as Map.of) would reject with UnsupportedOperationException.
        final Map<String, Object> updateProps = N.newHashMap(1);
        updateProps.put(propName, propValue);

        return update(updateProps, cond);
    }

    /**
     * Updates multiple properties for all records matching the condition.
     * The map keys are property names and values are the new values.
     * A value whose key names an entity property and which is {@code null} or an instance of that property's type is bound
     * with the property's declared type (e.g. a custom {@code @Type} such as an enum stored as its ordinal), as an entity
     * update binds it; other values are left to the query builder (bound by their runtime class, or rendered inline for a
     * {@code Condition} such as an expression value).
     * An {@code InputStream} or {@code Reader} given for a property without a type handler of its own (declared
     * {@code Object}, {@code Closeable}, {@code AutoCloseable}, {@code Readable}, or a type variable bounded by one) is the
     * exception: it is bound as a stream ({@code setBinaryStream}/{@code setCharacterStream}), as an entity update binds it; a
     * custom {@code @Type} keeps its conversion.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, Object> updates = new HashMap<>();
     * updates.put("lastModified", new java.util.Date());
     * updates.put("modifiedBy", currentUser);
     * int count = dao.update(updates, Filters.eq("status", "PENDING"));
     * }</pre>
     *
     * @param updateProps map of property names to new values
     * @param cond the condition to match records
     * @return the number of records updated
     * @throws IllegalArgumentException if {@code updateProps} is {@code null} or empty or contains a {@code null} or blank key,
     *                                  or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an UPDATE statement fails
     */
    int update(final Map<String, Object> updateProps, final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException;

    /**
     * Updates records matching the condition using all updatable properties from the entity.
     * This updates every property of the entity that is considered updatable
     * (i.e., excluding {@code @ReadOnly}/{@code @ReadOnlyId}, {@code @NonUpdatable},
     * {@link JoinedBy @JoinedBy}, etc.),
     * regardless of whether the value is {@code null}.
     *
     * <p><b>Note:</b> a plain (writable) {@code @Id} property is <i>not</i> excluded: its current value in
     * {@code entity} is written to every matched row, so an unset ID can overwrite the key with {@code null}
     * or a default value. Use {@link #update(Object, Collection, Condition)} to restrict the updated properties.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = dao.findOnlyOne(Filters.eq("email", email)).orElseThrow();
     * user.setStatus("ACTIVE");
     * user.setLastLogin(new java.util.Date());
     * int count = dao.update(user, Filters.eq("email", email));
     * }</pre>
     *
     * @param entity the entity containing update values
     * @param cond the condition to match records
     * @return the number of records updated
     * @throws IllegalArgumentException if {@code entity} or {@code cond} is {@code null}, or if the entity class has no updatable property
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an UPDATE statement fails
     */
    default int update(final T entity, final Condition cond) throws IllegalArgumentException, UncheckedSQLException, SQLException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotNull(cond, cs.cond);

        @SuppressWarnings("deprecation")
        final Collection<String> propNamesToUpdate = JdbcUtil.getUpdatePropNames(targetEntityClass());

        return update(entity, propNamesToUpdate, cond);
    }

    /**
     * Updates records with only the specified properties from the entity.
     * This allows precise control over which fields are updated.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = new User();
     * user.setEmail("new@example.com");
     * user.setPhone("555-1234");
     * int count = dao.update(
     *     user,
     *     Arrays.asList("email", "phone"),
     *     Filters.eq("id", userId)
     * );
     * }</pre>
     *
     * @param entity the entity containing update values
     * @param propNamesToUpdate the property names to update; an element that is a raw SET expression, such as
     *                          {@code "score = score + 5"}, is used as the assignment itself, without a generated placeholder
     *                          (property names in it are mapped to column names).
     *                          Each property name is resolved to a property of the DAO's entity class as leniently as a column
     *                          label (ignoring case and underscores, or by the property's column name), and the statement is built
     *                          and bound with that property: {@code "FIRST_NAME"} and {@code "firstname"} both name the property
     *                          {@code firstName} and write its column.
     * @param cond the condition to match records
     * @return the number of records updated
     * @throws IllegalArgumentException if {@code entity} is {@code null}, if {@code propNamesToUpdate} is {@code null} or empty,
     *                                  if an element of {@code propNamesToUpdate} is {@code null} or blank, or, other than a raw
     *                                  {@code col = expr} SET expression, names no property of the entity, or if {@code cond} is {@code null}
     * @throws UncheckedSQLException if direct (non-Spring) acquisition of a required database connection fails.
     *         Spring acquisition failures instead propagate as {@code CannotGetJdbcConnectionException}.
     * @throws SQLException if preparing, binding, or executing an UPDATE statement fails
     */
    int update(final T entity, final Collection<String> propNamesToUpdate, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException, SQLException;

}
