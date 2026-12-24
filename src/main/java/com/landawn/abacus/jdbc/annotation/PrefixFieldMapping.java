/*
 * Copyright (c) 2022, Haiyang Li.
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

/**
 * Maps prefixed column aliases to nested target paths during row-to-bean mapping. This is the
 * companion to {@link MergedById} for queries that join multiple tables and want to populate
 * nested entity properties from columns whose aliases use a short prefix.
 *
 * <p>For each column whose alias starts with {@code prefix.}, the DAO proxy replaces the prefix with the mapped
 * property name and assigns the value to that nested property of the target object. {@link #value()} describes the
 * mapping syntax.</p>
 *
 * <p>This annotation applies only to abstract query {@link Query @Query} methods. Declaring it on an
 * {@code INSERT}/{@code UPDATE}/{@code DELETE} statement, a {@code default} method, or a built-in DAO method
 * re-declaration fails DAO initialization with {@code IllegalArgumentException}. So does violating one of these
 * rules, unless {@link #value()} is empty and therefore maps nothing:</p>
 * <ul>
 *   <li>The {@code QueryOperation} is {@code DEFAULT}, {@code findFirst}, {@code findOnlyOne}, {@code list},
 *       {@code query} or {@code stream}.</li>
 *   <li>The return type is one of those listed below.</li>
 *   <li>Every field name names a property of the class the rows are mapped into (see {@link #value()}).</li>
 * </ul>
 *
 * <p>Supported return types:</p>
 * <ul>
 *   <li>With {@link MappedByKey @MappedByKey} or {@link MergedById @MergedById}: the return types which that
 *       annotation accepts. The rows are merged into the DAO's entity class, so the declared element type may also be a
 *       non-bean, abstract or interface supertype.</li>
 *   <li>{@code Dataset}, provided that columns are fetched by entity class (see {@link FetchColumnByEntityClass} and
 *       {@link DaoConfig#fetchColumnByEntityClassForDatasetQuery()}); otherwise the mapping would be ignored.</li>
 *   <li>A concrete bean class that is the entity type, a subtype or a supertype of it. Each row is mapped into the
 *       <i>declared</i> class, with that class's own properties only, so {@code Object}, an abstract class or an
 *       interface is rejected.</li>
 *   <li>{@link com.landawn.abacus.util.u.Optional} of such a bean class, with {@code findFirst} or
 *       {@code findOnlyOne}, or with {@code DEFAULT} when the method name starts with neither {@code queryForSingle}
 *       nor {@code queryForUnique}.</li>
 *   <li>{@code List}, {@code Collection} (including {@code ImmutableCollection}), {@code Iterable} or Abacus
 *       {@code Stream} of such a bean class, not declared as a wildcard.</li>
 * </ul>
 *
 * <p>Not supported are therefore methods dispatched as single-column scalar queries (such as {@code DEFAULT} methods
 * named {@code queryForSingle...} or {@code queryForUnique...}), {@code Collection}-returning methods dispatched as
 * single-row queries (with {@code findFirst}/{@code findOnlyOne}, or {@code DEFAULT} methods with a single-query name
 * prefix like {@code getItems()}), and methods returning {@code u.Nullable} or a {@code Map} without
 * {@code @MappedByKey}. As on any {@code @Query} method, {@code java.util.Optional}, and {@code u.Optional} with
 * {@code list}, {@code query} or {@code stream}, are rejected with {@code UnsupportedOperationException}, and so is an
 * operation that is not allowed for the statement, such as a procedure-only one.</p>
 *
 * <p><b>Usage Examples:</b></p>
 *
 * <p><b>Single-table prefix, simple one-to-one nesting:</b></p>
 * <pre>{@code
 * public class User {
 *     public long id;
 *     public String name;
 *     public Address address;     // nested target
 * }
 *
 * public interface UserDao extends Dao<User, UserDao> {
 *
 *     @PrefixFieldMapping("addr=address")
 *     @Query("SELECT u.id, u.name, " +
 *            "       a.street AS \"addr.street\", a.city AS \"addr.city\" " +
 *            "FROM users u JOIN addresses a ON a.user_id = u.id WHERE u.id = :id")
 *     User getWithAddress(@Bind("id") long id) throws SQLException;
 * }
 * // addr.street -> address.street, addr.city -> address.city
 * }</pre>
 *
 * <p><b>Single prefix with a one-to-many merge:</b></p>
 * <pre>{@code
 * @PrefixFieldMapping("d=devices")
 * @MergedById
 * @Query("SELECT u.id, u.name, " +
 *        "       d.id AS \"d.id\", d.model AS \"d.model\" " +
 *        "FROM users u LEFT JOIN devices d ON d.user_id = u.id " +
 *        "WHERE u.id IN ({ids})")
 * List<User> usersWithDevices(@BindList("ids") List<Long> ids) throws SQLException;
 * }</pre>
 *
 * @see Query
 * @see MergedById
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface PrefixFieldMapping {

    /**
     * Associates each column prefix with a property name, for example
     * {@code "bill=billing, ship=shipping"}. A missing {@code =} separator, a non-empty blank or comma-only
     * value (producing no entries), an empty or dotted prefix (containing {@code .}), or a duplicate prefix
     * causes DAO initialization to fail with {@code IllegalArgumentException}. Only the empty string ({@code ""})
     * represents no mapping.
     *
     * <p>The annotation and the SQL alias specify different parts of a property path.</p>
     * <ul>
     *   <li><b>Mapping syntax (this element's value):</b> a comma-separated list of {@code prefix=fieldName}
     *       pairs, where {@code prefix} is the alias prefix and {@code fieldName} is a single property name (see the
     *       field-name check below), not a nested path such as {@code "bill=billing.address"}. Deeper
     *       nesting is expressed in the SQL column alias after the prefix (e.g., {@code "bill.address.street"}).</li>
     *   <li><b>Column-alias syntax (in the SQL query):</b> each matching column alias must be of the form
     *       {@code prefix.columnName}, i.e. the prefix is joined to the remaining property path by a dot
     *       (e.g., {@code addr.street} or {@code bill.address.street});
     *       an underscore separator such as {@code addr_street} is not recognized.</li>
     * </ul>
     *
     * <p>Resolution rules:</p>
     * <ul>
     *   <li>Each {@code prefix} must match the leading segment (before the first dot) of the column aliases used in the query
     *       (e.g., the prefix {@code addr} matches the alias {@code addr.street})</li>
     *   <li>The {@code prefix.} portion is replaced with {@code fieldName.}, and the resulting property path is mapped onto the
     *       target entity. When the prefix itself resolves to a property of the target entity (looked up as leniently as a
     *       column label, ignoring case and underscores, e.g. the prefix {@code addr} resolves to a property {@code addr} or
     *       {@code ADDR}), the outcome depends on the method: a method mapping each row to an entity (an entity,
     *       {@code u.Optional}, {@code List}/{@code Collection}/{@code Stream} or {@code Dataset} return) maps the alias onto
     *       that property as it is and ignores the entry, while a {@link MergedById @MergedById} or
     *       {@link MappedByKey @MappedByKey} method, which merges the rows into entities, applies the entry: the alias is
     *       mapped onto {@code fieldName}. Avoid a prefix that names a property of the entity.</li>
     *   <li>Columns whose aliases have no matching prefix are mapped normally</li>
     * </ul>
     *
     * <p>Field-name check: at DAO initialization, the {@code fieldName} of every entry must resolve to a property of the
     * class the rows are mapped into, or initialization fails with {@code IllegalArgumentException}. The name is looked
     * up as leniently as a column label, ignoring case and underscores. That class is:</p>
     * <ul>
     *   <li>the declared return or element type, for a method mapping each row to an object (an entity,
     *       {@code u.Optional}, {@code List}/{@code Collection} or {@code Stream} return);</li>
     *   <li>the DAO's entity class, for a {@code Dataset}-returning method;</li>
     *   <li>the DAO's entity class or a bean nested in it (through bean-typed properties and collections of beans), for a
     *       {@link MergedById @MergedById} or {@link MappedByKey @MappedByKey} method. Such a method applies the entries
     *       at every nesting level: with the entry {@code c=city}, the alias {@code address.c.name} is merged into
     *       {@code address.city.name}. The other methods apply them to the leading segment of an alias only.</li>
     * </ul>
     *
     * <p>Example mappings:</p>
     * <pre>{@code
     * // Simple prefix mapping
     * @PrefixFieldMapping("addr=address")
     * // addr.street -> address.street
     * // addr.city -> address.city
     *
     * // Multiple prefix mappings
     * @PrefixFieldMapping("u=user, o=order, p=payment")
     * // u.name -> user.name
     * // o.id -> order.id
     * // p.amount -> payment.amount
     *
     * // Deeper nested properties (nested segments appear in the SQL column alias after the prefix)
     * @PrefixFieldMapping("bill=billing, ship=shipping")
     * // bill.address.street -> billing.address.street
     * // ship.address.street -> shipping.address.street
     * }</pre>
     *
     * @return the comma-separated {@code prefix=fieldName} mapping string; empty (default) means no prefix mapping is applied
     */
    String value() default "";
}
