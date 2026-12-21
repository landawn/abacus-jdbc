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
 * <p>The DAO proxy ({@code DaoImpl}) reads this annotation when building the row mapper for an
 * abstract query {@link Query @Query} method. This annotation applies only to abstract query
 * {@code @Query} methods; declaring it on an {@code INSERT}/{@code UPDATE}/{@code DELETE} statement,
 * a {@code default} method, or a built-in DAO method re-declaration is rejected at DAO initialization
 * with {@code IllegalArgumentException}. For each column whose alias starts
 * with {@code prefix.}, the proxy strips the {@code prefix.} and then assigns the value to the
 * corresponding nested property on the target object.</p>
 *
 * <p>The method's {@code QueryOperation} must be one of {@code QueryOperation.DEFAULT}, {@code QueryOperation.findFirst},
 * {@code QueryOperation.findOnlyOne}, {@code QueryOperation.list}, {@code QueryOperation.query}, or {@code QueryOperation.stream}.
 * The supported return types are {@link com.landawn.abacus.util.u.Optional} (see below; {@code java.util.Optional} is
 * rejected on DAO methods with {@code UnsupportedOperationException}), list-dispatched
 * {@code List}/{@code Collection}/{@code Iterable} (including {@code ImmutableCollection}), or Abacus {@code Stream}
 * whose (concrete, non-wildcard) element type is a concrete bean class that is the entity type, an entity subtype
 * (for example {@code List<UserSub>} or {@code Optional<UserSub>}), or a concrete bean supertype; {@code Dataset};
 * a concrete bean return type directly (the entity type, an entity subtype, or a concrete bean supertype); and the
 * return shapes of a method that also carries {@link MappedByKey @MappedByKey} or {@link MergedById @MergedById}.</p>
 *
 * <p>Each row of a non-{@code @MappedByKey}/non-{@code @MergedById} bean, {@code Optional},
 * {@code List}/{@code Collection}, or {@code Stream} method is mapped into the <i>declared</i> target or element type,
 * which must therefore be a concrete bean class. A concrete bean supertype of the entity is accepted and instantiated
 * as that supertype (with its own properties only), whereas a non-bean, abstract, or interface supertype (such as
 * {@code Object} or an abstract base class) is rejected eagerly at DAO initialization with
 * {@code IllegalArgumentException}. Only a {@code @MappedByKey}/{@code @MergedById} method, which merges the rows into
 * the DAO's entity class, may declare a non-bean, abstract, or interface supertype.</p>
 *
 * <p>A {@code u.Optional} return is supported only with {@code QueryOperation.findFirst} or
 * {@code QueryOperation.findOnlyOne}, or with {@code QueryOperation.DEFAULT} when the method name starts with
 * neither {@code queryForSingle} nor {@code queryForUnique}. Methods that dispatch as single-column scalar
 * queries (such as {@code QueryOperation.DEFAULT} methods named {@code queryForSingle...} or
 * {@code queryForUnique...}), {@code Collection}-returning methods dispatched as single-row queries (such as
 * {@code QueryOperation.DEFAULT} methods with a single-query name prefix like {@code getItems()} or with
 * {@code QueryOperation.findFirst}/{@code findOnlyOne}), methods returning {@code u.Nullable}, and methods returning
 * {@code Map} without {@link MappedByKey @MappedByKey} are not supported and fail fast at DAO initialization with
 * {@code IllegalArgumentException}. With {@code QueryOperation.list}, {@code QueryOperation.query}, or
 * {@code QueryOperation.stream}, a {@code u.Optional} return type is rejected at DAO initialization with
 * {@code UnsupportedOperationException}, as on any {@link Query @Query} method.</p>
 *
 * <p>DAO initialization fails with {@code IllegalArgumentException} if the {@code QueryOperation} is another one,
 * if the method dispatches as a {@code queryForSingle*}/{@code queryForUnique*} scalar query or single-row
 * {@code Collection} query, or if the return type is none of: a {@code Dataset}, a concrete bean class that is the
 * entity type, an entity subtype, or a concrete bean supertype, the return type of a
 * {@code @MappedByKey}/{@code @MergedById} method, or a supported container ({@code u.Optional}, list-dispatched
 * {@code List}/{@code Collection}/{@code Iterable}, or Abacus {@code Stream}) whose element type is a concrete
 * (non-wildcard) bean class that is the entity type, an entity subtype, or a concrete bean supertype. A
 * {@code Dataset}-returning method additionally requires
 * {@code fetchColumnByEntityClass = true} (via {@link FetchColumnByEntityClass} or {@code DaoConfig}) — without it
 * the mapping would be silently ignored, so DAO initialization fails as well. It also fails with
 * {@code IllegalArgumentException} if the field name of an entry names no property of the class the rows are mapped
 * into (see {@link #value()}). On an abstract query method, an empty {@link #value()} maps nothing and skips the
 * operation, return-type, and field-name checks.</p>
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
     *       pairs. The left side ({@code prefix}) is the alias prefix; the right side ({@code fieldName}) must name a
     *       direct property on the target entity (e.g., {@code "addr=address"} or {@code "bill=billing"}), or, for a
     *       {@link MergedById @MergedById}/{@link MappedByKey @MappedByKey} method, of a bean nested in it. Deeper
     *       nesting is expressed in the SQL column alias after the prefix (e.g., {@code "bill.address.street"}).
     *       The {@code =} separates the two. A {@code fieldName} that names no such property &mdash; a misspelled name,
     *       or a nested path such as {@code "bill=billing.address"} &mdash; fails DAO initialization with
     *       {@code IllegalArgumentException} (see the field-name check below).</li>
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
     * class the rows are mapped into (the name is looked up as leniently as a column label, ignoring case and
     * underscores). For a method mapping each row to an object (an entity, {@code u.Optional},
     * {@code List}/{@code Collection} or {@code Stream} return), that class is the declared return or element type, and
     * the entries apply to its own properties only. A {@code Dataset}-returning method reads the columns through the DAO's
     * entity class and applies the entries to the entity class's own properties only (to the leading segment of an
     * alias), so there the {@code fieldName} must name a property of the entity class. A {@link MergedById @MergedById}
     * or {@link MappedByKey @MappedByKey} method merges the rows into the DAO's entity class and applies the entries at
     * every nesting level (with the entry {@code c=city}, the alias {@code address.c.name} is merged into
     * {@code address.city.name}), so there the {@code fieldName} may name a property of the entity class or of a bean
     * nested in it (through bean-typed properties and collections of beans).</p>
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
