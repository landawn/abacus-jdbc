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
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import com.landawn.abacus.annotation.JoinedBy;

/**
 * Merges multiple result rows into single entities based on ID fields.
 * This annotation is particularly useful for handling one-to-many relationships
 * where a SQL join produces multiple rows for each parent entity.
 *
 * <p>When a query with joins returns multiple rows for the same entity (due to
 * one-to-many relationships), this annotation automatically merges those rows
 * into a single entity with nested collections.</p>
 *
 * <p>The merging is performed based on the entity's ID field(s). Rows with the
 * same ID are combined into one entity, with collection properties populated from the multiple rows.</p>
 *
 * <p>Per its {@code @Target}, this annotation applies only to abstract query {@link Query @Query}
 * methods; declaring it on an {@code INSERT}/{@code UPDATE}/{@code DELETE} statement, a {@code default}
 * method, or a built-in DAO method re-declaration is rejected at DAO initialization with
 * {@code IllegalArgumentException}. The method must return the entity type
 * produced by a one-to-many join (or a supertype, declared as a concrete type argument rather than a
 * wildcard) wrapped in a {@code List} or other {@code Collection},
 * with {@code QueryOperation} {@code DEFAULT} or {@code list}, or in a
 * {@link com.landawn.abacus.util.u.Optional} ({@code java.util.Optional} is rejected on DAO methods
 * with {@code UnsupportedOperationException}), with {@code DEFAULT}, {@code findFirst} or
 * {@code findOnlyOne} &mdash; a bare entity return type is rejected; any other return type or
 * {@code QueryOperation} that reaches {@code @MergedById} validation fails DAO initialization with
 * {@code IllegalArgumentException}. Contrast with
 * {@link MappedByKey}, which returns the merged entities keyed in a {@code Map}; when the two are
 * combined on the same method, the method returns that {@code Map} and {@code @MappedByKey}'s
 * return-type and {@code QueryOperation} rules apply instead of the ones above.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Entity classes
 * public class User {
 *     private Long id;
 *     private String firstName;
 *     private String lastName;
 *     private List<Device> devices;  // One-to-many relationship
 *     // getters and setters
 * }
 *
 * public class Device {
 *     private Long id;
 *     private String model;
 *     // getters and setters
 * }
 *
 * // DAO interface
 * public interface UserDao extends CrudDao<User, Long, UserDao> {
 *     // Query returns multiple rows per user (one per device)
 *     @Query("SELECT u.id, u.first_name as firstName, u.last_name as lastName, " +
 *             "d.id as \"devices.id\", d.model as \"devices.model\" " +
 *             "FROM users u LEFT JOIN devices d ON u.id = d.user_id " +
 *             "WHERE u.id IN ({ids})")
 *     @MergedById
 *     List<User> findUsersWithDevices(@BindList("ids") List<Long> ids) throws SQLException;
 *
 *     // Result: Each User object will have its devices list populated
 * }
 *
 * // Usage
 * List<User> users = userDao.findUsersWithDevices(Arrays.asList(1L, 2L, 3L));
 * // Each user will have all their devices in the devices list
 * }</pre>
 *
 * <p>Column naming conventions for nested properties:</p>
 * <ul>
 *   <li>Use dot notation in a quoted identifier: {@code "devices.id"}, {@code "devices.model"}</li>
 *   <li>Or use nested aliases in query results</li>
 * </ul>
 *
 * <p>The annotation supports:</p>
 * <ul>
 *   <li>Single ID field (most common case)</li>
 *   <li>Composite IDs &mdash; auto-detected from the entity's {@code @Id}-annotated fields (or
 *       standard id naming conventions); the optional {@link #value()} element is only needed to
 *       merge by non-id properties</li>
 *   <li>Multiple levels of nesting</li>
 *   <li>Both LEFT and INNER joins</li>
 * </ul>
 *
 * <p>Important notes:</p>
 * <ul>
 *   <li>The query must include the ID field(s) in the SELECT clause</li>
 *   <li>Rows whose merge-key value(s) are all {@code null} are skipped and do not appear in the result</li>
 *   <li>Input row order determines the encounter order of the merged entities and their nested values</li>
 *   <li>Collection properties need not be initialized: a {@code null} collection property is created
 *       during the merge, while an already-initialized one is appended to and must therefore be mutable</li>
 * </ul>
 *
 * @see MappedByKey
 * @see JoinedBy
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface MergedById {

    /**
     * Specifies the property name(s) whose values identify rows to merge.
     * For a composite key, provide a comma-separated list of property names.
     *
     * <p>This is optional when merging by the entity's declared id: left empty, the framework falls
     * back to {@link MappedByKey}'s key when the two are combined, and otherwise to the target entity's id
     * property names (those annotated with {@code @Id}, or, when none is, a conventional property named
     * {@code id}). Specify it explicitly to merge by
     * properties that are not the entity's id — e.g. {@code @MergedById("ID, firstName")}. On a DAO whose
     * entity class has no id property there is nothing to fall back to, so an empty {@code value} fails
     * DAO initialization with {@code IllegalArgumentException}; so does any resolved name that is not a
     * readable property of the target entity class.</p>
     *
     * <p>When {@code @MergedById} and {@link MappedByKey} are combined, an explicit {@code @MergedById}
     * value must name exactly the single property that {@code @MappedByKey} resolves to (its explicit
     * value, or the entity's first id property when that value is empty); otherwise DAO initialization
     * fails with {@code IllegalArgumentException}.</p>
     *
     * <p>Examples:</p>
     * <pre>{@code
     * // Merge by the entity's @Id property(ies) - no value needed
     * @Query("SELECT * FROM order_items WHERE order_date = :date")
     * @MergedById
     * List<OrderItem> findByDate(@Bind("date") Date date) throws SQLException;
     *
     * // Merge by an explicit composite key
     * @Query("SELECT * FROM order_items WHERE order_date = :date")
     * @MergedById("orderId, productId")
     * List<OrderItem> findByDateByKey(@Bind("date") Date date) throws SQLException;
     * }</pre>
     *
     * @return comma-separated list of property names to merge by, or empty string to use the
     *         entity's id property(ies)
     */
    String value() default "";
}
