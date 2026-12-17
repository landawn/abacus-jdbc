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

import java.util.Collection;
import java.util.Map;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.N;

/**
 * Unchecked-exception update capability: the {@link UpdateOps} operations re-declared to throw
 * {@link UncheckedSQLException}.
 *
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-referencing DAO type
 * @see UpdateOps
 * @see UncheckedDao
 */
@SuppressWarnings("RedundantThrows")
@Beta
sealed interface UncheckedUpdateOps<T, TD extends UncheckedDaoBase<T, TD>> extends UpdateOps<T, TD>, UncheckedDaoBase<T, TD>
        permits UncheckedDao, UncheckedCrudUpdateOps {
    /**
     * Updates a single property for all records matching the condition.
     *
     * @param propName the property or column to update. Recognized property aliases use the mapped column.
     * @param propValue the new value for the property or a {@code Condition} supplying a SQL expression
     * @param cond the condition to match records
     * @return the number of records updated
     * @throws IllegalArgumentException if {@code propName} is null, blank, contains a SQL comment or names a property that is not a
     *         mapped column ({@code @Transient}, {@code @JoinedBy}), if {@code cond} is null,
     *         or if the DAO cannot resolve a literal or comment boundary in {@code cond} or in a value expression. Examples
     *         are an unfinished block comment, an executable {@code /*!} or {@code /*M!} comment on MySQL or MariaDB, and
     *         another comment opener inside a {@code /*+} optimizer hint on Oracle, MySQL or MariaDB
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, preparing, binding, or executing the statement
     * @see #update(Map, Condition)
     * @see <a href="Dao.html#update(java.lang.String,java.lang.Object,com.landawn.abacus.query.condition.Condition)">Example for Dao.update</a>
     */
    @Override
    default int update(final String propName, final Object propValue, final Condition cond) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotBlank(propName, cs.propName);
        N.checkArgNotNull(cond, cs.cond);

        return update(DaoUtil.singleUpdate(propName, propValue), cond);
    }

    /**
     * Updates multiple properties for all records matching the condition.
     * Keys that resolve to an entity property, including spelling variants such as {@code FIRST_NAME} for
     * {@code firstName}, write the property's mapped column; a key naming a property that is not a mapped column is rejected.
     * Other keys are passed to the SQL builder as column names.
     * Use a {@code Condition} value such as {@code Filters.expr("score + 1")} for a SQL expression.
     * Column names cannot contain SQL comments. The DAO reads comments in a value expression and in the
     * condition with the database's syntax, and rejects those it cannot pass safely to the SQL builder,
     * as listed for {@code IllegalArgumentException} below. A null or type-compatible value uses the property's JDBC conversion, including custom
     * {@code @Type} mappings. Other values bind by runtime type. An {@code InputStream} or {@code Reader}
     * for a property using the default object handler binds as a binary or character stream.
     *
     * @param updateProps property or column names and the values to assign
     * @param cond the condition to match records
     * @return the number of records updated
     * @throws IllegalArgumentException if {@code cond} is null, if {@code updateProps} is null or empty, contains a
     *         null or blank key, assigns the same property twice or names a property that is not a mapped column
     *         ({@code @Transient}, {@code @JoinedBy}), if a key contains a SQL comment, or if the DAO cannot
     *         resolve a literal or comment boundary in {@code cond} or in a value expression. Examples are an unfinished
     *         block comment, an executable {@code /*!} or {@code /*M!} comment on MySQL or MariaDB, and another comment
     *         opener inside a {@code /*+} optimizer hint on Oracle, MySQL or MariaDB
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, preparing, binding, or executing the statement
     * @see <a href="Dao.html#update(java.util.Map,com.landawn.abacus.query.condition.Condition)">Example for Dao.update</a>
     */
    @Override
    int update(final Map<String, Object> updateProps, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * Updates records matching the condition using all updatable properties from the entity.
     * This updates every property of the entity that is considered updatable
     * (i.e., excluding {@code @ReadOnly}/{@code @ReadOnlyId}, {@code @NonUpdatable},
     * {@link com.landawn.abacus.annotation.JoinedBy @JoinedBy}, etc.),
     * regardless of whether the value is {@code null}.
     *
     * <p><b>Note:</b> a plain (writable) {@code @Id} property is <i>not</i> excluded: its current value in
     * {@code entity} is written to every matched row, so an unset ID can overwrite the key with {@code null}
     * or a default value. Use {@link #update(Object, Collection, Condition)} to restrict the updated properties.</p>
     *
     * @param entity the entity containing update values
     * @param cond the condition to match records
     * @return the number of records updated
     * @throws IllegalArgumentException if {@code entity} or {@code cond} is {@code null}, the DAO cannot resolve a
     *         literal or comment boundary, or the entity class has no updatable property
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, preparing, binding, or executing the statement
     * @see <a href="Dao.html#update(java.lang.Object,com.landawn.abacus.query.condition.Condition)">Example for Dao.update</a>
     */
    @Override
    default int update(final T entity, final Condition cond) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgNotNull(cond, cs.cond);

        // WHY: fall back to entity.getClass() when targetEntityClass() is null (e.g., hand-implemented/mock DAOs).
        final Collection<String> propNamesToUpdate = DaoUtil.updatePropNames(this, entity);

        return update(entity, propNamesToUpdate, cond);
    }

    /**
     * Updates records with only the specified properties from the entity.
     *
     * @param entity the entity containing update values
     * @param propNamesToUpdate the distinct property names to update; an element that is a raw SET expression, such as
     *         {@code "score = score + 5"}, is used as the assignment itself, without a generated placeholder
     *         (property names in it are mapped to column names).
     *         Use one spelling of each mapped property or column. For example, {@code FIRST_NAME} and
     *         {@code firstname} both refer to {@code firstName}. A raw assignment to a simple column
     *         also counts as a write to that column. Omit SQL comments from raw assignments.
     * @param cond the condition to match records
     * @return the number of records updated
     * @throws IllegalArgumentException if {@code entity} is {@code null}, if {@code propNamesToUpdate} is {@code null} or empty,
     *         if a target is repeated, null, blank, a property that is not a mapped column ({@code @Transient},
     *         {@code @JoinedBy}) or neither an entity property nor a raw SET expression,
     *         if a raw SET expression contains a SQL comment, or if {@code cond} is {@code null} or contains
     *         an ambiguous literal or comment boundary
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, preparing, binding, or executing the statement
     * @see <a href="Dao.html#update(java.lang.Object,java.util.Collection,com.landawn.abacus.query.condition.Condition)">Example for Dao.update</a>
     */
    @Override
    int update(final T entity, final Collection<String> propNamesToUpdate, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

}
