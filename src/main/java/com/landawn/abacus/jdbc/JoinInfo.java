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
package com.landawn.abacus.jdbc;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Consumer;

import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.AbstractQueryBuilder.SP;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.SqlBuilder;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.query.SqlDialect.SqlPolicy;
import com.landawn.abacus.query.SqlParser;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.ImmutableCollection;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Strings;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.Wrapper;
import com.landawn.abacus.util.function.BiFunction;
import com.landawn.abacus.util.function.Function;
import com.landawn.abacus.util.function.IntFunction;
import com.landawn.abacus.util.stream.Stream;

/**
 * Manages join relationships between entities in JDBC operations.
 * This class handles both one-to-many and many-to-many join configurations,
 * generating appropriate SQL statements and managing parameter bindings for join operations.
 *
 * <p>The class supports joining entities through {@code @JoinedBy} annotations and provides
 * methods to build SQL for loading and deleting joined entities, and to populate join properties
 * on source entities from already-fetched collections. It automatically generates
 * optimized SQL for both single and batch join operations. All four join plans use positional
 * parameters, so two dialects differing only in a named-parameter handler share the same plans.</p>
 *
 * <p>Join plans preserve quoted identifiers containing SQL keywords, dots, question marks or
 * backslashes. Only a dot outside the delimiters separates a qualifier from its column.
 * A backslash immediately before the closing delimiter belongs to the name.</p>
 *
 * <p>DAO batch reads can check ambiguous keys with an additional query per distinct key.
 * They also check unmatched text, temporal, binary, and custom scalar keys in groups, splitting a group only when a row matches.
 * These checks cover enum names and common collation differences such as {@code aa} and {@code å}
 * in Danish, {@code v} and {@code w} in Finnish, and {@code i} and {@code y} in Lithuanian.
 * Use consistent spellings for other non-unique text keys. If a collation equates two spellings that
 * both match returned groups exactly, each owner can receive only its exact group.
 * Assignments from caller-supplied collections or maps have no database to consult and require
 * text and timestamp keys to match exactly by value. Text builders and atomic booleans and numbers
 * compare by their contents. An association declared as an Abacus immutable collection
 * or map receives an immutable container, including when there are no matches.</p>
 *
 * <p><b>Supported Join Types:</b></p>
 * <ul>
 *   <li><b>One-to-One:</b> Direct foreign key relationship to a single entity (a non-collection, non-map join property)</li>
 *   <li><b>One-to-Many:</b> Direct foreign key relationship between entities</li>
 *   <li><b>Many-to-Many:</b> Relationship through an intermediate join table</li>
 * </ul>
 *
 * <p>A {@code Map}-valued join property holds at most one joined entity, keyed by the owner's join key; a second match
 * is rejected with {@link IllegalArgumentException}.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * @Table(name = "employees")
 * public static class Employee {
 *     @Id public Long employeeId;
 *     @JoinedBy("employeeId") public List<Project> projects;
 * }
 *
 * @Table(name = "projects")
 * public static class Project {
 *     @Id public Long projectId;
 *     public Long employeeId;
 * }
 *
 * public interface EmployeeDao extends CrudDao<Employee, Long, EmployeeDao> {
 * }
 *
 * static void matchProjects(List<Employee> employees, List<Project> projects) {
 *     // A direct join matches each project to its employee by employeeId.
 *     JoinInfo join = JoinInfo.getPropJoinInfo(EmployeeDao.class, Employee.class, "employees", "projects");
 *     join.setJoinPropEntities(employees, projects);
 * }
 *
 * // For a link table, define EmployeeProject as a top-level entity in the same package.
 * @Table(name = "employees")
 * public static class TeamMember {
 *     @Id public Long employeeId;
 *
 *     @JoinedBy("employeeId = EmployeeProject.employeeId, EmployeeProject.projectId = projectId")
 *     public List<Project> projects;
 * }
 * }</pre>
 *
 * <p><b>Note:</b> this class is annotated {@code @Internal} and is intended for use by the framework rather
 * than directly by application code. The constructor is package-private; instances are obtained and cached
 * through the static factory methods {@link #getEntityJoinInfo(Class, Class, String)} and
 * {@link #getPropJoinInfo(Class, Class, String, String)}.</p>
 *
 * @see JoinedBy
 * @see com.landawn.abacus.jdbc.annotation.DaoConfig
 */
@Internal
@SuppressWarnings({ "java:S1192", "resource" })
public final class JoinInfo {

    /**
     * The source entity class that declares the {@code @JoinedBy} join property.
     */
    final Class<?> entityClass;
    /**
     * Parsed bean metadata of {@link #entityClass}.
     */
    final BeanInfo entityInfo;
    /**
     * Metadata of the {@code @JoinedBy}-annotated property on the source entity that holds the joined entities.
     */
    final PropInfo joinPropInfo;
    /**
     * The source-entity join-key properties whose values are bound as parameters when loading or
     * deleting joined entities; never empty, aligned by index with {@link #referencedPropInfos}.
     */
    final PropInfo[] srcPropInfos;
    /**
     * Unmodifiable list of the names of {@link #srcPropInfos}, exposed by {@link #sourcePropNames()}.
     */
    private final List<String> sourcePropNames;
    /**
     * The referenced-entity join-key properties matched against {@link #srcPropInfos}; never empty.
     */
    final PropInfo[] referencedPropInfos;
    /**
     * The type of the joined (referenced) entity, resolved from the element type of a collection
     * join property or the value type of a map join property.
     */
    final Type<?> referencedEntityType;
    /**
     * The class of the joined (referenced) entity.
     */
    final Class<?> referencedEntityClass;
    /**
     * Parsed bean metadata of {@link #referencedEntityClass}.
     */
    final BeanInfo referencedBeanInfo;
    /**
     * Extracts the join key from a source entity: a single property value for a single-column join,
     * otherwise a {@code Tuple} or {@code List} of values. Applies the null/default join-value check.
     */
    final Function<Object, Object> srcEntityKeyExtractor;
    /**
     * Extracts the join key from a referenced (joined) entity, mirroring {@link #srcEntityKeyExtractor};
     * used to group fetched join entities by key.
     */
    final Function<Object, Object> referencedEntityKeyExtractor;
    /**
     * Whether this join goes through an intermediate (middle) join table; {@code false} for a direct join.
     */
    final boolean isManyToManyJoin;
    /** The junction table can lose rows through ON DELETE CASCADE even though the generated DELETE targets the referenced entity. */
    final Class<?> middleEntityClass;
    /**
     * Whether a key needs a different equality policy for grouping than its default Java equality.
     */
    private final boolean normalizeJoinKeys;
    /** SQL can compare different keys as equal, for example when binding timestamps in different time zones. */
    private final boolean verifyKeyAliases;

    /** Collation or reduced time precision can also make keys with different local comparison hints match. */
    private final boolean checkUnmatchedKeys;

    // A scalar needs the first match. A map needs one more row to detect a duplicate, but
    // only after the database has resolved ambiguous keys and an owner actually matches it.
    private final int maxRowsPerGroup;

    /**
     * Whether join operations are permitted when a source join-key value is {@code null} or its type
     * default; derived from {@code @DaoConfig(allowNullOrDefaultJoinKeys = ...)} on the DAO class.
     */
    final boolean allowNullOrDefaultJoinKeys;

    /** Publish the four plans as one value, so no partial plan survives a failed build. */
    private record SqlPlans(Tuple2<Function<Collection<String>, String>, Jdbc.BiParametersSetter<PreparedStatement, Object>> select,
            Tuple2<BiFunction<Collection<String>, Integer, String>, Jdbc.BiParametersSetter<PreparedStatement, Collection<?>>> batchSelect,
            Tuple3<String, String, Jdbc.BiParametersSetter<PreparedStatement, Object>> delete,
            Tuple3<IntFunction<String>, IntFunction<String>, Jdbc.BiParametersSetter<PreparedStatement, Collection<?>>> batchDelete) {
    }

    // A DAO normally uses a single dialect for a join. Replacing a small immutable map on a miss keeps reads lock-free
    // without allocating five concurrent maps per property. The cap also covers custom product and tokenizer settings.
    private static final int MAX_CACHED_DIALECTS = 64;
    private final Object planLock = new Object();
    private volatile Map<SqlDialect, SqlPlans> plansByDialect = Map.of();
    private final Function<Dsl, SqlPlans> planBuilder;

    /**
     * Constructs a new JoinInfo instance for managing join relationships between entities.
     * This constructor performs comprehensive validation and initialization of join metadata,
     * including parsing the {@code @JoinedBy} annotation, determining join type (one-to-one, one-to-many, or many-to-many),
     * and building optimized SQL statements for join operations.
     *
     * <p>The constructor validates the join configuration. SQL builders and parameter setters for each
     * parameterized-SQL dialect, including PSC, PAC and PLC, are prepared on first use; DAO creation
     * prepares the dialect of the DAO, so a join whose SQL cannot be planned fails when the DAO is created.
     * It supports two main join patterns:</p>
     * <ul>
     *   <li><b>One-to-One / One-to-Many Join:</b> Direct foreign key relationship (e.g., "employeeId" or "employeeId = id")</li>
     *   <li><b>Many-to-Many Join:</b> Relationship through intermediate table (e.g., "employeeId = EmployeeProject.employeeId, EmployeeProject.projectId = projectId")</li>
     * </ul>
     *
     * <p><b>Validation Performed:</b></p>
     * <ul>
     *   <li>Verifies the join property exists in the entity class</li>
     *   <li>Ensures the property is annotated with {@code @JoinedBy}</li>
     *   <li>Validates that the property is not annotated with {@code @Column} (join properties should not be persisted directly)</li>
     *   <li>Checks that the referenced type is a valid entity class</li>
     *   <li>Validates nonempty join column pairs, rejects missing sides or repeated {@code =} separators, verifies referenced and junction join keys are mapped columns, and checks type compatibility</li>
     *   <li>For many-to-many joins, verifies the intermediate entity class exists and is properly configured; it is
     *       resolved in the entity's package through the entity class's own class loader, so a nested class is named by
     *       its binary name without the package (e.g. {@code Outer$EmployeeProject.employeeId}). The optional qualifier of
     *       a source or referenced property is the simple class name of its entity (e.g. {@code Employee.employeeId})</li>
     * </ul>
     *
     * <p>This constructor is package-private and intended for internal use. Application code should
     * obtain {@code JoinInfo} instances through {@link #getEntityJoinInfo(Class, Class, String)} or
     * {@link #getPropJoinInfo(Class, Class, String, String)}.</p>
     *
     * @param entityClass the entity class containing the join property, must not be {@code null}.
     * @param tableName the database table name for the entity, must not be {@code null}; it is only validated, as the join SQL
     *                  names only the referenced and junction tables.
     * @param joinEntityPropName the name of the property annotated with {@code @JoinedBy}, must not be {@code null}.
     * @param allowNullOrDefaultJoinKeys if {@code true}, allows join operations when join property values are {@code null} or default;
     *                                         if {@code false}, an {@code IllegalArgumentException} is thrown later from the generated
     *                                         parameter setters and source-key extractors when a {@code null} or default join value is encountered.
     *                                         This flag is typically controlled by the {@code @DaoConfig} annotation on the DAO class.
     * @throws IllegalArgumentException if {@code entityClass}, {@code tableName}, or {@code joinEntityPropName} is {@code null};
     *                                   if the join property is not found, not properly annotated, or the join configuration is invalid;
     *                                   if the referenced entity type is not a valid bean/entity class;
     *                                   if join column types are incompatible between source and referenced entities;
     *                                   or if the many-to-many intermediate entity class is not found or improperly configured.
     *
     * @see JoinedBy
     * @see com.landawn.abacus.jdbc.annotation.DaoConfig
     * @see #isManyToManyJoin()
     */
    JoinInfo(final Class<?> entityClass, final String tableName, final String joinEntityPropName, final boolean allowNullOrDefaultJoinKeys)
            throws IllegalArgumentException {
        N.checkArgNotNull(entityClass, cs.entityClass);
        N.checkArgNotNull(tableName, cs.tableName);
        N.checkArgNotNull(joinEntityPropName, cs.joinEntityPropName);

        this.allowNullOrDefaultJoinKeys = allowNullOrDefaultJoinKeys;
        this.entityClass = entityClass;
        entityInfo = ParserUtil.getBeanInfo(entityClass);
        joinPropInfo = entityInfo.getPropInfo(joinEntityPropName);

        if (joinPropInfo == null) {
            throw new IllegalArgumentException(
                    "No property found by name: '" + joinEntityPropName + "' in class: " + ClassUtil.getCanonicalClassName(entityClass));
        } else if (!joinPropInfo.isAnnotationPresent(JoinedBy.class)) {
            throw new IllegalArgumentException(
                    "Property '" + joinPropInfo.name + "' in class: " + ClassUtil.getCanonicalClassName(entityClass) + " is not annotated with @JoinedBy");
        } else if (joinPropInfo.columnName.isPresent()) {
            throw new IllegalArgumentException(
                    "Property '" + joinPropInfo.name + "' in class: " + ClassUtil.getCanonicalClassName(entityClass) + " cannot be annotated with @Column");
        }

        // WHY: a raw Map (unparameterized) has null or fewer than 2 type parameters, and a raw Collection has a null
        // elementType; guarding here prevents IndexOutOfBoundsException/NPE and reports a clear non-entity error below.
        if (joinPropInfo.type.isMap()) {
            final var paramTypes = joinPropInfo.type.parameterTypes();
            referencedEntityType = paramTypes != null && paramTypes.size() >= 2 ? paramTypes.get(1) : null;
        } else if (joinPropInfo.type.isCollection()) {
            referencedEntityType = joinPropInfo.type.elementType();
        } else {
            referencedEntityType = joinPropInfo.type;
        }

        if (referencedEntityType == null || !referencedEntityType.isBean()) {
            throw new IllegalArgumentException(
                    "Property '" + joinPropInfo.name + "' in class: " + ClassUtil.getCanonicalClassName(entityClass) + " is not an entity type");
        }

        referencedEntityClass = referencedEntityType.javaType();
        referencedBeanInfo = ParserUtil.getBeanInfo(referencedEntityClass);
        maxRowsPerGroup = joinPropInfo.type.isCollection() ? Integer.MAX_VALUE : joinPropInfo.type.isMap() ? 2 : 1;

        final JoinedBy joinedByAnno = joinPropInfo.getAnnotation(JoinedBy.class);
        final String joinByVal = Strings.join(joinedByAnno.value(), ", ");

        if (Strings.isBlank(joinByVal)) {
            throw new IllegalArgumentException("Invalid value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name + "' in class: "
                    + ClassUtil.getCanonicalClassName(entityClass));
        }

        final String[] joinColumnPairs = Strings.splitPreserveAllTokens(joinByVal, ',', true);
        final String[][] splitJoinPairs = new String[joinColumnPairs.length][];

        // Preserve empty tokens for validation: omitting them would silently reinterpret "id="
        // as the shorthand "id", or accept "id==userId" as a valid equality.
        for (int i = 0; i < joinColumnPairs.length; i++) {
            final String[] columns = Strings.splitPreserveAllTokens(joinColumnPairs[i], '=', true);

            if (columns.length == 0 || columns.length > 2 || N.anyMatch(columns, it -> Strings.isBlank(it) || it.startsWith(".") || it.endsWith("."))) {
                throw new IllegalArgumentException("Invalid value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                        + "' in class: " + ClassUtil.getCanonicalClassName(entityClass)
                        + ". Each join must be a property name or two nonempty property names separated by one '='");
            }

            // WHY: normalize optional whitespace around a single '.' uniformly so both direct
            // joins (e.g. "User . id = Order . userId") and many-to-many joins behave consistently,
            // while leaving multi-dot tokens (e.g. "Link..id") uncollapsed so validation rejects them.
            for (int j = 0; j < columns.length; j++) {
                final String token = columns[j];
                final int dotIdx = token.indexOf('.');

                if (dotIdx > 0 && token.indexOf('.', dotIdx + 1) < 0) {
                    final String prefix = token.substring(0, dotIdx).trim();
                    final String suffix = token.substring(dotIdx + 1).trim();

                    if (!prefix.isEmpty() && !suffix.isEmpty()) {
                        columns[j] = prefix + "." + suffix;
                    }
                }
            }

            splitJoinPairs[i] = columns;
        }

        isManyToManyJoin = Stream.of(splitJoinPairs)
                .flatMapArray(it -> it)
                .filter(it -> it.indexOf('.') > 0) //NOSONAR
                .map(it -> it.substring(0, it.indexOf('.')).trim())
                .anyMatch(it -> !(it.equalsIgnoreCase(entityInfo.simpleClassName) || it.equalsIgnoreCase(referencedBeanInfo.simpleClassName)));

        final Jdbc.BiParametersSetter<PreparedStatement, Object> paramSetter = (stmt, entity) -> bindJoinKeys(stmt, 1, entity);
        final Jdbc.BiParametersSetter<PreparedStatement, Collection<?>> batchParaSetter = this::bindAllJoinKeys;

        // Many to many joined by third table
        if (isManyToManyJoin) {
            if (splitJoinPairs.length != 2) {
                throw new IllegalArgumentException("Invalid value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                        + "' in class: " + ClassUtil.getCanonicalClassName(entityClass)
                        + ". The format for many-many join should be: employeeId = EmployeeProject.employeeId, EmployeeProject.projectId=projectId");
            }

            srcPropInfos = new PropInfo[1];
            referencedPropInfos = new PropInfo[1];

            final String[] left = splitJoinPairs[0];
            final String[] right = splitJoinPairs[1];

            if (left.length != 2 || right.length != 2) {
                throw new IllegalArgumentException("Invalid value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                        + "' in class: " + ClassUtil.getCanonicalClassName(entityClass)
                        + ". Each pair must contain exactly one '=' separator, e.g.: 'employeeId = EmployeeProject.employeeId, EmployeeProject.projectId = projectId'");
            }

            if ((srcPropInfos[0] = entityInfo.getPropInfo(left[0])) == null) {
                throw new IllegalArgumentException("Invalid value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                        + "' in class: " + ClassUtil.getCanonicalClassName(entityClass) + ". No property found with name: '" + left[0] + "' in class: "
                        + ClassUtil.getCanonicalClassName(entityClass));
            }

            if ((referencedPropInfos[0] = referencedBeanInfo.getPropInfo(right[1])) == null) {
                throw new IllegalArgumentException("Invalid value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                        + "' in class: " + ClassUtil.getCanonicalClassName(entityClass) + ". No referenced property found with name: '" + right[1]
                        + "' in referenced class: " + ClassUtil.getCanonicalClassName(referencedEntityClass));
            }
            validateMappedJoinColumn(referencedEntityClass, referencedPropInfos[0], "Referenced property", joinByVal);

            final int dotIndexInLeft1 = left[1].indexOf('.');

            if (dotIndexInLeft1 < 0) {
                throw new IllegalArgumentException("Invalid value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                        + "' in class: " + ClassUtil.getCanonicalClassName(entityClass) + ". Expected dot notation format in: '" + left[1] + "'");
            }

            final String middleEntity = left[1].substring(0, dotIndexInLeft1);
            final String leftMiddlePropName = left[1].substring(dotIndexInLeft1 + 1);
            final int dotIndexInRight0 = right[0].indexOf('.');

            if (dotIndexInRight0 < 0 || left[1].indexOf('.', dotIndexInLeft1 + 1) >= 0 || right[0].indexOf('.', dotIndexInRight0 + 1) >= 0
                    || !middleEntity.equals(right[0].substring(0, dotIndexInRight0))) {
                throw new IllegalArgumentException("Invalid value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                        + "' in class: " + ClassUtil.getCanonicalClassName(entityClass)
                        + ". The format for many-many join should be: employeeId = EmployeeProject.employeeId, EmployeeProject.projectId=projectId");
            }

            final String rightMiddlePropName = right[0].substring(dotIndexInRight0 + 1);

            final String entityPackageName = ClassUtil.getPackageName(entityClass);
            final String middleEntityClassName = Strings.isEmpty(entityPackageName) ? middleEntity : entityPackageName + "." + middleEntity;

            // The intermediate class lives in the entity's package, so it is resolved through the entity's class loader.
            // ClassUtil.forName would use abacus-common's loader, which cannot see application classes when the library is
            // deployed in a parent class loader (e.g. a server's shared library), and would cache the class by name in a
            // static pool. Only a missing class is reported as not found; any other loading failure (e.g. a
            // LinkageError) propagates as itself.
            try {
                middleEntityClass = Class.forName(middleEntityClassName, false, entityClass.getClassLoader());
            } catch (final ClassNotFoundException e) {
                throw new IllegalArgumentException("For many-to-many join, the intermediate entity class is required but not found: " + middleEntityClassName,
                        e);
            }
            final ParserUtil.BeanInfo middleEntityInfo = ParserUtil.getBeanInfo(middleEntityClass);

            final PropInfo leftMiddlePropInfo = middleEntityInfo.getPropInfo(leftMiddlePropName);
            final PropInfo rightMiddlePropInfo = middleEntityInfo.getPropInfo(rightMiddlePropName);

            if (leftMiddlePropInfo == null) {
                throw new IllegalArgumentException("Invalid JoinedBy value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                        + "' in class: " + ClassUtil.getCanonicalClassName(entityClass) + ". No property found with name: '" + left[1]
                        + "' in middle entity class: " + ClassUtil.getCanonicalClassName(middleEntityClass));
            }

            if (rightMiddlePropInfo == null) {
                throw new IllegalArgumentException("Invalid JoinedBy value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                        + "' in class: " + ClassUtil.getCanonicalClassName(entityClass) + ". No property found with name: '" + right[0]
                        + "' in middle entity class: " + ClassUtil.getCanonicalClassName(middleEntityClass));
            }
            validateMappedJoinColumn(middleEntityClass, leftMiddlePropInfo, "Middle entity property", joinByVal);
            validateMappedJoinColumn(middleEntityClass, rightMiddlePropInfo, "Middle entity property", joinByVal);

            if (!ClassUtil.wrap(srcPropInfos[0].clazz).equals(ClassUtil.wrap(leftMiddlePropInfo.clazz))
                    || !ClassUtil.wrap(referencedPropInfos[0].clazz).equals(ClassUtil.wrap(rightMiddlePropInfo.clazz))) {
                throw new IllegalArgumentException("Invalid JoinedBy value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                        + "' in the class: " + ClassUtil.getCanonicalClassName(entityClass) + ". The types of source property and referenced do not match: "
                        + Stream.of(srcPropInfos[0].clazz, leftMiddlePropInfo.clazz, referencedPropInfos[0].clazz, rightMiddlePropInfo.clazz)
                                .map(ClassUtil::getSimpleClassName)
                                .toList());
            }

            // Render the canonical property names, as the direct join does: the lookups above also accept other spellings
            // (e.g. "ROLEID" for roleId), which the SQL builders would turn into a column that does not exist ("roleid").
            final List<Integer> placeholderList = N.asList(1, 2, 3);
            final Condition cond = Filters.in(referencedPropInfos[0].name, placeholderList);
            final String inCondToReplace = Strings.repeat("?", placeholderList.size(), ", ");

            final List<String> middleSelectPropNames = N.asList(rightMiddlePropInfo.name);
            final Condition middleEntityCond = Filters.eq(leftMiddlePropInfo.name);

            planBuilder = dsl -> {
                final String middleSelectSql = dsl.select(middleSelectPropNames).from(middleEntityClass).where(middleEntityCond).build().query();
                final String leftSelectSql = selectReferenced(dsl).where(cond).build().query();

                final int whereIndex = clauseOffset(leftSelectSql, "WHERE");
                N.checkState(whereIndex >= 0, "SQL query does not contain ' WHERE ' clause: %s", leftSelectSql);
                final String wherePart = leftSelectSql.substring(whereIndex);
                final String middleSelectSqlWhereIn = withJunctionQuery(wherePart, inCondToReplace, middleSelectSql);
                final String selectSql = leftSelectSql.substring(0, whereIndex) + middleSelectSqlWhereIn;

                final Function<Collection<String>, String> sqlBuilder = selectPropNames -> {
                    if (N.isEmpty(selectPropNames)) {
                        return selectSql;
                    }

                    return partialSelect(dsl, selectPropNames, null, sb -> sb.append(middleSelectSqlWhereIn).build());
                };

                final List<String> middleSelectWords = templateTokens(middleSelectSql);
                // Anchor token extraction on the SELECT/FROM/WHERE keywords rather than fixed offsets: SqlBuilder omits
                // ` AS "alias"` when the column name equals the property name (always for PLC, and for single
                // lowercase words like "id" elsewhere), which shifts the later tokens. Keep dotted references and the
                // exact FROM text as well: @Table aliases render columns as alias.column and must remain attached
                // to the physical table in the synthesized JOIN.
                final String middleSelectPropNameRaw = nextNonBlankToken(middleSelectWords, indexOfKeyword(middleSelectWords, "SELECT"));
                final String middleCondPropNameRaw = nextNonBlankToken(middleSelectWords, indexOfKeyword(middleSelectWords, "WHERE"));
                final int middleFromIndex = clauseOffset(middleSelectSql, "FROM");
                final int middleWhereIndex = clauseOffset(middleSelectSql, "WHERE");
                N.checkState(
                        middleSelectPropNameRaw != null && middleCondPropNameRaw != null && middleFromIndex >= 0 && middleWhereIndex >= middleFromIndex + 6,
                        "Cannot locate SELECT/FROM/WHERE in middle SELECT SQL: %s", middleSelectSql);
                final String middleTableReference = middleSelectSql.substring(middleFromIndex + 6, middleWhereIndex).trim();
                N.checkState(!middleTableReference.isEmpty(), "Cannot locate FROM table in middle SELECT SQL: %s", middleSelectSql);
                final String middleTableQualifier = N.defaultIfNull(qualifierOf(middleCondPropNameRaw), lastIdentifier(middleTableReference));
                final String middleSelectPropName = qualify(middleTableQualifier, middleSelectPropNameRaw);
                final String middleCondPropName = qualify(middleTableQualifier, middleCondPropNameRaw);

                final int fromIndex = clauseOffset(leftSelectSql, "FROM");
                N.checkState(fromIndex >= 0 && whereIndex >= fromIndex + 6, "Cannot locate FROM in left SELECT SQL: %s", leftSelectSql);
                final List<String> leftSelectLastWords = templateTokens(wherePart);
                // Keyword-anchored like the middle-SELECT extraction above (fixed offsets break when AS aliases shift token positions).
                final String leftCondPropNameRaw = nextNonBlankToken(leftSelectLastWords, indexOfKeyword(leftSelectLastWords, "WHERE"));
                N.checkState(leftCondPropNameRaw != null, "Cannot locate WHERE in left SELECT SQL: %s", leftSelectSql);
                final String leftTableReference = leftSelectSql.substring(fromIndex + 6, whereIndex).trim();
                N.checkState(!leftTableReference.isEmpty(), "Cannot locate FROM table in left SELECT SQL: %s", leftSelectSql);
                final String leftQualifierFromCond = qualifierOf(leftCondPropNameRaw);
                final String leftTableQualifier = N.defaultIfNull(leftQualifierFromCond, lastIdentifier(leftTableReference));

                // A single-owner IN subquery ignores repeated junction links. Never apply DISTINCT to
                // the outer projection, as different items can have the same selected values.
                final String links = leftTableQualifier.toLowerCase(Locale.ROOT).contains("join_links") ? "join_pairs" : "join_links";
                final Collection<String> defaultSelectPropNames = JdbcUtil.getSelectPropNames(referencedEntityClass);
                String batchLeftAlias = leftTableQualifier;
                String leftSelectSqlForBatch;
                try {
                    // Always qualify the referenced entity's columns in case their names overlap the junction keys.
                    leftSelectSqlForBatch = dsl.select(defaultSelectPropNames).from(referencedEntityClass, batchLeftAlias).build().query();
                } catch (final IllegalArgumentException e) {
                    // Unaliased entities whose table name is a reserved SQL word (e.g. user, order, group) or starts
                    // with a digit cannot be passed back as an explicit alias to from(Class, String). Fall back to a
                    // non-colliding synthetic alias for batch SELECT/JOIN rendering only.
                    if (leftQualifierFromCond != null || e.getMessage() == null || !e.getMessage().startsWith("Table alias for '")) {
                        throw e;
                    }
                    batchLeftAlias = syntheticTargetAlias(middleTableQualifier, leftTableQualifier, links);
                    leftSelectSqlForBatch = dsl.select(defaultSelectPropNames).from(referencedEntityClass, batchLeftAlias).build().query();
                }
                final boolean usedSyntheticAlias = !batchLeftAlias.equals(leftTableQualifier);
                final String batchFromReference = usedSyntheticAlias ? leftTableReference + " " + batchLeftAlias : leftTableReference;
                final String leftCondPropName = qualify(usedSyntheticAlias ? batchLeftAlias : leftTableQualifier, leftCondPropNameRaw);
                final String pairColumns = middleCondPropName.equals(middleSelectPropName) ? middleCondPropName
                        : middleCondPropName + ", " + middleSelectPropName;
                final String filteredPairs = pairColumns + " FROM " + middleTableReference + " WHERE " + middleCondPropName + " IN (";
                final String ownerColumn = middleCondPropName.substring(middleTableQualifier.length());
                final String linkOwner = links + ownerColumn;
                final String linkTarget = links + middleSelectPropName.substring(middleTableQualifier.length());
                final String joinPairs = " FROM " + batchFromReference + " INNER JOIN (SELECT DISTINCT ";
                final String pairCondition = ")) " + links + " ON " + leftCondPropName + " = " + linkTarget;
                final String batchJoin;
                final String batchJoinOn;

                // Even a concrete enum can implement CharSequence and use a case-insensitive text column.
                // An enum key bound as distinct integers (ordinal/code) cannot alias, so it keeps the lighter shape.
                if (DaoUtil.mayHaveKeyAliasesFor(referencedPropInfos[0])) {
                    // WHY: any target key type where distinct junction values can compare equal in SQL
                    // (e.g. case-insensitive text, BigDecimal scales, temporal offsets/precision, byte[]
                    // padding, or custom scalars) must deduplicate (owner, stored target key) after
                    // comparing the columns rather than relying on DISTINCT over raw junction values.
                    // The innermost SELECT keeps table aliases independent.
                    final String matches = links + "_keys";
                    final String targetAlias = ownerColumn.toLowerCase(Locale.ROOT).contains("target_key") ? "item_key" : "target_key";
                    batchJoin = ", " + matches + ownerColumn + joinPairs + linkOwner + ", " + leftCondPropName + " AS " + targetAlias + " FROM "
                            + batchFromReference + " INNER JOIN (SELECT " + filteredPairs;
                    batchJoinOn = pairCondition + ") " + matches + " ON " + leftCondPropName + " = " + matches + "." + targetAlias;
                } else {
                    // With an exact non-aliasable target key (e.g. integer, UUID, LocalDate),
                    // distinct junction pairs suffice and the target table is read only once.
                    batchJoin = ", " + linkOwner + joinPairs + filteredPairs;
                    batchJoinOn = pairCondition;
                }

                final int fromIndexInBatch = clauseOffset(leftSelectSqlForBatch, "FROM");
                N.checkState(fromIndexInBatch >= 0, "SQL query does not contain ' FROM ' clause: %s", leftSelectSqlForBatch);
                final int fromLength = leftSelectSqlForBatch.length() - fromIndexInBatch;

                final String batchSelectAllLeftSql = leftSelectSqlForBatch.substring(0, fromIndexInBatch) + batchJoin;
                final String selectedLeftAlias = batchLeftAlias;

                final BiFunction<Collection<String>, Integer, String> batchSqlBuilder = (selectPropNames, batchSize) -> {
                    N.checkArgNotNull(batchSize, cs.batchSize);
                    N.checkArgPositive(batchSize, cs.batchSize);

                    final String prefix;
                    if (N.isEmpty(selectPropNames)) {
                        prefix = batchSelectAllLeftSql;
                    } else {
                        final String query = partialSelect(dsl, selectPropNames, selectedLeftAlias, SqlBuilder::build);
                        prefix = query.substring(0, query.length() - fromLength) + batchJoin;
                    }

                    return Strings.repeat("?", batchSize, ", ", prefix, batchJoinOn);
                };

                // middleSelectSqlWhereIn inherits the SELECT's table alias (e.g. "ar.role_id") when the referenced
                // entity declares @Table(alias = ...); that alias is unbound in a DELETE statement, so the delete
                // uses an unqualified WHERE fragment built from DELETE ... WHERE.
                final String rawDeleteSql = dsl.deleteFrom(referencedEntityClass).where(cond).build().query();
                final String deleteSql = withJunctionQuery(rawDeleteSql, inCondToReplace, middleSelectSql);
                // Preserve a dialect-specific suffix such as RETURNING, including any quoted ' = ?)' text.
                final int eqIdx = templateTokenIndex(deleteSql, "?") - 3;
                N.checkState(deleteSql.startsWith(" = ?)", eqIdx), "SQL DELETE statement does not contain expected ' = ?)' predicate: %s", deleteSql);
                final String batchDeleteSqlHeader = deleteSql.substring(0, eqIdx) + " IN (";
                final String batchDeleteSqlFooter = "))" + deleteSql.substring(eqIdx + 5);

                final IntFunction<String> batchDeleteSqlBuilder = batchSize -> {
                    N.checkArgPositive(batchSize, cs.batchSize);

                    if (batchSize == 1) {
                        return deleteSql;
                    } else {
                        return Strings.repeat("?", batchSize, ", ", batchDeleteSqlHeader, batchDeleteSqlFooter);
                    }
                };

                // Junction-table cleanup belongs to the database (ON DELETE CASCADE). Keep the second tuple slot for API compatibility.
                return new SqlPlans(Tuple.of(sqlBuilder, paramSetter), Tuple.of(batchSqlBuilder, batchParaSetter), Tuple.of(deleteSql, null, paramSetter),
                        Tuple.of(batchDeleteSqlBuilder, null, batchParaSetter));
            };

            srcEntityKeyExtractor = entity -> getJoinPropValue(srcPropInfos[0], entity);
            referencedEntityKeyExtractor = referencedPropInfos[0]::getPropValue;
        } else {
            middleEntityClass = null;
            srcPropInfos = new PropInfo[splitJoinPairs.length];
            referencedPropInfos = new PropInfo[splitJoinPairs.length];

            final List<Condition> conds = new ArrayList<>(splitJoinPairs.length);

            for (int i = 0, len = splitJoinPairs.length; i < len; i++) {
                final String[] columnPair = splitJoinPairs[i];

                if ((srcPropInfos[i] = entityInfo.getPropInfo(columnPair[0])) == null) {
                    throw new IllegalArgumentException("Invalid JoinedBy value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                            + "' in class: " + ClassUtil.getCanonicalClassName(entityClass) + ". No property found with name: '" + columnPair[0]
                            + "' in class: " + ClassUtil.getCanonicalClassName(entityClass));
                }

                if ((referencedPropInfos[i] = referencedBeanInfo.getPropInfo(columnPair.length == 1 ? columnPair[0] : columnPair[1])) == null) {
                    throw new IllegalArgumentException("Invalid JoinedBy value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                            + "' in class: " + ClassUtil.getCanonicalClassName(entityClass) + ". No referenced property found with name: '"
                            + (columnPair.length == 1 ? columnPair[0] : columnPair[1]) + "' in referenced class: "
                            + ClassUtil.getCanonicalClassName(referencedEntityClass));
                }
                validateMappedJoinColumn(referencedEntityClass, referencedPropInfos[i], "Referenced property", joinByVal);

                if (!ClassUtil.wrap(srcPropInfos[i].clazz).equals(ClassUtil.wrap(referencedPropInfos[i].clazz))) {
                    throw new IllegalArgumentException("Invalid JoinedBy value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                            + "' in the class: " + ClassUtil.getCanonicalClassName(entityClass) + ". The types of source property and referenced do not match: "
                            + Stream.of(srcPropInfos[i].clazz, referencedPropInfos[i].clazz).map(ClassUtil::getSimpleClassName).toList());
                }

                conds.add(Filters.eq(referencedPropInfos[i].name));
            }

            final Condition cond = splitJoinPairs.length == 1 ? conds.get(0) : Filters.and(conds);

            planBuilder = dsl -> {
                final String selectSql = selectReferenced(dsl).where(cond).build().query();
                final String deleteSql = dsl.deleteFrom(referencedEntityClass).where(cond).build().query();

                final Function<Collection<String>, String> sqlBuilder = selectPropNames -> {
                    if (N.isEmpty(selectPropNames)) {
                        return selectSql;
                    } else {
                        // Loading one owner needs no referenced join key, but partialSelect adds a missing one here too, so
                        // the loaded entities look the same however many owners a load covers.
                        return partialSelect(dsl, selectPropNames, null, sb -> sb.where(cond).build());
                    }
                };

                final String[] selectInTemplate;
                final String[] deleteInTemplate;
                final String selectSingleCond;
                final String selectSuffix;
                final String deleteSingleCond;
                final String deleteSuffix;
                final String selectBaseSql;
                final String deleteBaseSql;

                if (referencedPropInfos.length == 1) {
                    // A single-key IN list differs between chunks only in its placeholder count. Render the default
                    // SELECT and the DELETE once here and repeat the placeholder, rather than rebuilding them per chunk.
                    selectInTemplate = aroundPlaceholder(keyIn(selectReferenced(dsl), 1).query());
                    deleteInTemplate = aroundPlaceholder(keyIn(dsl.deleteFrom(referencedEntityClass), 1).query());
                    selectSingleCond = null;
                    selectSuffix = null;
                    deleteSingleCond = null;
                    deleteSuffix = null;
                    selectBaseSql = null;
                    deleteBaseSql = null;
                } else {
                    final int selectWhereIdx = clauseOffset(selectSql, "WHERE");
                    final int deleteWhereIdx = clauseOffset(deleteSql, "WHERE");
                    N.checkState(
                            selectWhereIdx >= 0 && selectWhereIdx + 7 <= selectSql.length() && deleteWhereIdx >= 0 && deleteWhereIdx + 7 <= deleteSql.length(),
                            "SQL query does not contain ' WHERE ' clause: %s / %s", selectSql, deleteSql);
                    final String[] selectParts = splitPredicateAndSuffix(selectSql, selectWhereIdx + 7, srcPropInfos.length);
                    final String[] deleteParts = splitPredicateAndSuffix(deleteSql, deleteWhereIdx + 7, srcPropInfos.length);
                    selectSingleCond = selectParts[0];
                    selectSuffix = selectParts[1];
                    deleteSingleCond = deleteParts[0];
                    deleteSuffix = deleteParts[1];
                    selectBaseSql = selectSql.substring(0, selectWhereIdx);
                    deleteBaseSql = deleteSql.substring(0, deleteWhereIdx);
                    selectInTemplate = null;
                    deleteInTemplate = null;
                }

                final BiFunction<Collection<String>, Integer, String> batchSelectSqlBuilder = (selectPropNames, batchSize) -> {
                    N.checkArgNotNull(batchSize, cs.batchSize);
                    N.checkArgPositive(batchSize, cs.batchSize);

                    if (batchSize == 1) {
                        // The batch consumer matches fetched rows back to their source entities by the
                        // referenced join-key props, so they must be selected even for a 1-element chunk:
                        // sqlBuilder adds the missing ones (same augmentation as the batchSize > 1 path below).
                        return sqlBuilder.apply(selectPropNames);
                    } else if (referencedPropInfos.length > 1) {
                        final String prefix = N.isEmpty(selectPropNames) ? selectBaseSql : partialSelect(dsl, selectPropNames, null, SqlBuilder::build);
                        return Strings.repeat(selectSingleCond, batchSize, " OR ", prefix + " WHERE (", ")" + selectSuffix);
                    }

                    return N.isEmpty(selectPropNames) ? Strings.repeat("?", batchSize, ", ", selectInTemplate[0], selectInTemplate[1])
                            : partialSelect(dsl, selectPropNames, null, sb -> keyIn(sb, batchSize));
                };

                final IntFunction<String> batchDeleteSqlBuilder = batchSize -> {
                    N.checkArgPositive(batchSize, cs.batchSize);

                    if (batchSize == 1) {
                        return deleteSql;
                    } else if (referencedPropInfos.length == 1) {
                        return Strings.repeat("?", batchSize, ", ", deleteInTemplate[0], deleteInTemplate[1]);
                    } else {
                        return Strings.repeat(deleteSingleCond, batchSize, " OR ", deleteBaseSql + " WHERE (", ")" + deleteSuffix);
                    }
                };

                return new SqlPlans(Tuple.of(sqlBuilder, paramSetter), Tuple.of(batchSelectSqlBuilder, batchParaSetter), Tuple.of(deleteSql, null, paramSetter),
                        Tuple.of(batchDeleteSqlBuilder, null, batchParaSetter));
            };

            Function<Object, Object> srcEntityKeyExtractorTmp = null;
            Function<Object, Object> referencedEntityKeyExtractorTmp = null;

            if (srcPropInfos.length == 1) {
                final PropInfo srcPropInfo = srcPropInfos[0];
                final PropInfo referencedPropInfo = referencedPropInfos[0];

                srcEntityKeyExtractorTmp = entity -> getJoinPropValue(srcPropInfo, entity);
                referencedEntityKeyExtractorTmp = referencedPropInfo::getPropValue;
            } else if (srcPropInfos.length == 2) {
                final PropInfo srcPropInfo1 = srcPropInfos[0];
                final PropInfo srcPropInfo2 = srcPropInfos[1];
                final PropInfo referencedPropInfo1 = referencedPropInfos[0];
                final PropInfo referencedPropInfo2 = referencedPropInfos[1];

                srcEntityKeyExtractorTmp = entity -> Tuple.of(getJoinPropValue(srcPropInfo1, entity), getJoinPropValue(srcPropInfo2, entity));
                referencedEntityKeyExtractorTmp = entity -> Tuple.of(referencedPropInfo1.getPropValue(entity), referencedPropInfo2.getPropValue(entity));
            } else if (srcPropInfos.length == 3) {
                final PropInfo srcPropInfo1 = srcPropInfos[0];
                final PropInfo srcPropInfo2 = srcPropInfos[1];
                final PropInfo srcPropInfo3 = srcPropInfos[2];
                final PropInfo referencedPropInfo1 = referencedPropInfos[0];
                final PropInfo referencedPropInfo2 = referencedPropInfos[1];
                final PropInfo referencedPropInfo3 = referencedPropInfos[2];

                srcEntityKeyExtractorTmp = entity -> Tuple.of(getJoinPropValue(srcPropInfo1, entity), getJoinPropValue(srcPropInfo2, entity),
                        getJoinPropValue(srcPropInfo3, entity));

                referencedEntityKeyExtractorTmp = entity -> Tuple.of(referencedPropInfo1.getPropValue(entity), referencedPropInfo2.getPropValue(entity),
                        referencedPropInfo3.getPropValue(entity));
            } else {
                srcEntityKeyExtractorTmp = entity -> {
                    final List<Object> keys = new ArrayList<>(srcPropInfos.length);

                    for (final PropInfo srcPropInfo : srcPropInfos) {
                        keys.add(getJoinPropValue(srcPropInfo, entity));
                    }

                    return keys;
                };

                referencedEntityKeyExtractorTmp = entity -> {
                    final List<Object> keys = new ArrayList<>(referencedPropInfos.length);

                    for (final PropInfo referencedPropInfo : referencedPropInfos) {
                        keys.add(referencedPropInfo.getPropValue(entity));
                    }

                    return keys;
                };
            }

            srcEntityKeyExtractor = srcEntityKeyExtractorTmp;
            referencedEntityKeyExtractor = referencedEntityKeyExtractorTmp;
        }

        final List<String> names = new ArrayList<>(srcPropInfos.length);
        boolean normalize = false;
        boolean verifyAliases = false;
        boolean checkUnmatched = false;
        for (final PropInfo prop : srcPropInfos) {
            names.add(prop.name);
            normalize = normalize || prop.clazz.isArray() || BigDecimal.class.isAssignableFrom(prop.clazz) || DaoUtil.hasIdentityKeyType(prop.clazz);
            final boolean outsideHint = DaoUtil.mayMatchOutsideHintFor(prop);
            // Decimal scales are already handled by comparisonKey without an additional SQL lookup. A decimal with
            // a custom @Type is not exempt: its binding can round, so different values can match the same row.
            verifyAliases = verifyAliases || outsideHint || (!BigDecimal.class.equals(prop.clazz) && DaoUtil.mayHaveKeyAliasesFor(prop));
            checkUnmatched = checkUnmatched || outsideHint;
        }
        sourcePropNames = Collections.unmodifiableList(names);
        normalizeJoinKeys = normalize;
        verifyKeyAliases = verifyAliases;
        checkUnmatchedKeys = checkUnmatched;
    }

    /**
     * Binds the join keys of one owner, in {@code @JoinedBy} order.
     *
     * @return the parameter index after the last key
     */
    private int bindJoinKeys(final PreparedStatement stmt, final int startIndex, final Object entity) throws SQLException {
        int index = startIndex;

        for (final PropInfo srcPropInfo : srcPropInfos) {
            Jdbc.setTypedParameter(stmt, index++, srcPropInfo.dbType, getJoinPropValue(srcPropInfo, entity));
        }

        return index;
    }

    private void bindAllJoinKeys(final PreparedStatement stmt, final Collection<?> entities) throws SQLException {
        N.checkArgNotNull(entities, cs.entities);

        int index = 1;

        for (final Object entity : entities) {
            index = bindJoinKeys(stmt, index, entity);
        }
    }

    /**
     * Assigns one owner's association. A missing row yields an empty collection or map, or {@code null} for a scalar property.
     *
     * @param owner the owner whose join property receives the result: an entity, or one captured by {@link #captureOwner(Object)}
     * @param query the prepared query bound to this owner's key
     * @throws SQLException if reading the association fails
     * @throws IllegalArgumentException if a map entry would have more than one value for the same owner key
     */
    void loadSingle(final Object owner, final PreparedQuery query) throws SQLException {
        final Object entity = ownerEntity(owner);
        JoinDelivery.loadChildren(this, List.of(owner), children -> loadSingle(owner, entity, query, children));
    }

    private void loadSingle(final Object owner, final Object entity, final PreparedQuery query, final BatchProjection children) throws SQLException {
        if (joinPropInfo.type.isCollection()) {
            final List<?> rows = query.list(referencedEntityClass);
            final Class<?> type = joinPropInfo.clazz;

            // These rows are private to this owner. Immutable list views can safely share them.
            final Object assigned = type.isInstance(rows) || type == ImmutableList.class || type == ImmutableCollection.class
                    ? Jdbc.finishCollectionRow(type, rows)
                    : copyJoinCollection(rows);
            joinPropInfo.setPropValue(entity, assigned);
            attachChildren(children, entity, (Collection<?>) assigned);
        } else if (joinPropInfo.type.isMap()) {
            final List<?> rows = loadAtMostTwoRows(query);
            setJoinMap(entity, rows.size() == 1 ? srcEntityKeyExtractor.apply(owner) : null, rows);
            attachChildren(children, entity, rows);
        } else {
            final Object child = query.setFetchSizeHint(1).findFirstOrNull(referencedEntityClass);
            joinPropInfo.setPropValue(entity, child);
            JoinDelivery.attached(children, entity, child);
        }
    }

    private static void attachChildren(final BatchProjection children, final Object entity, final Collection<?> rows) {
        if (children != null) {
            // A set conversion can collapse rows. Associate only values in the collection that actually reached the parent.
            for (final Object row : rows) {
                JoinDelivery.attached(children, entity, row);
            }
        }
    }

    // WHY: a map-valued join allows at most one referenced entity per owner key, so capping the
    // read at two rows detects duplicates without materializing an arbitrarily large result set;
    // row 2 only needs a null sentinel because setJoinMap rejects rows.size() > 1 without reading it.
    private List<Object> loadAtMostTwoRows(final PreparedQuery query) throws SQLException {
        query.setFetchSizeHint(2);

        return query.query((rs, labels) -> {
            final List<Object> rows = new ArrayList<>(2);

            if (rs.next()) {
                final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.to(referencedEntityClass);
                rows.add(mapper.apply(rs, labels));

                if (rs.next()) {
                    rows.add(null);
                }
            }

            return rows;
        });
    }

    private Object copyJoinCollection(final List<?> rows) {
        final Class<?> type = joinPropInfo.clazz;
        if (type == ImmutableCollection.class || type == ImmutableList.class) {
            // A caller can supply a mutable group. Keep it separate from the wrapper's backing list.
            return Jdbc.finishCollectionRow(type, new ArrayList<>(rows));
        }

        // A size can be a maximum capacity (e.g. LinkedBlockingQueue), and passing one
        // also bypasses registered zero-argument collection suppliers.
        final Collection<Object> copy = N.newCollection(type.asSubclass(Collection.class));
        copy.addAll(rows);
        return Jdbc.finishCollectionRow(type, copy);
    }

    private void setJoinMap(final Object entity, final Object joinKey, final List<?> rows) {
        if (rows.size() > 1) {
            throw new IllegalArgumentException("Multiple join entities found for map property: " + joinPropInfo.name);
        }

        final Map<Object, Object> map = N.newMap(joinPropInfo.clazz.asSubclass(Map.class));
        if (!rows.isEmpty()) {
            map.put(joinKey, rows.getFirst());
        }
        // A generic target such as EnumMap needs the property's key type for conversion, even when empty.
        joinPropInfo.setPropValue(entity, Jdbc.finishMapRow(joinPropInfo.clazz, map));
    }

    /**
     * Groups rows as they are read and assigns the associations after the query completes.
     * A scalar association retains only the first row per key. A map retains at most two
     * rows per key so duplicate matches can be rejected after key verification.
     * Many-to-many queries must append the junction table's owner key after the entity columns.
     *
     * @param entities the owners whose join properties receive the grouped rows: entities, or owners captured by
     *        {@link #captureOwners(Collection)}
     * @param query the prepared query bound to the batch of owner keys
     * @param queryForOwners prepares a query with the same projection for a subset of owners, using the single-owner plan for one owner
     * @throws SQLException if reading the associations fails
     */
    void loadBatch(final List<?> entities, final PreparedQuery query, final Throwables.Function<List<?>, PreparedQuery, SQLException> queryForOwners)
            throws SQLException {
        JoinDelivery.loadChildren(this, entities, children -> loadBatch(entities, query, queryForOwners, children));
    }

    void loadBatch(final List<?> entities, final PreparedQuery query, final Throwables.Function<List<?>, PreparedQuery, SQLException> queryForOwners,
            final BatchProjection children) throws SQLException {
        final Map<Object, List<Object>> groups = query.query((rs, labels) -> {
            final Map<Object, List<Object>> byKey = N.newHashMap(entities.size());
            final int keyColumn = labels.size();
            final List<String> entityLabels = isManyToManyJoin ? labels.subList(0, keyColumn - 1) : labels;
            final Jdbc.BiRowMapper<?> mapper = Jdbc.BiRowMapper.to(referencedEntityClass);

            while (rs.next()) {
                // Only many-to-many plans append a junction column. Read it last for forward-only drivers.
                final Object row = mapper.apply(rs, entityLabels);
                final Object key = isManyToManyJoin ? srcPropInfos[0].dbType.get(rs, keyColumn) : referencedEntityKeyExtractor.apply(row);
                addToGroup(byKey, key, row);
            }

            return byKey;
        });

        // Only publish associations once every query and its cleanup have succeeded.
        final Object[] ownerKeys = verifyKeyAliases && !groups.isEmpty() ? verifyOwnerKeys(entities, groups, queryForOwners) : null;
        assignJoinPropEntities(entities, groups, ownerKeys, children);
    }

    private static final Object MULTIPLE_OWNERS = new Object();

    // A case-insensitive join can return "abc" for owner "ABC". Assigning by Java equality would lose
    // the row, and assigning by folded keys could send it to the wrong owner on a case-sensitive database.
    // The same ambiguity arises when the database stores only the instant of an offset timestamp.
    // Use candidates only to decide which owners need their original SQL predicate checked.
    private Object[] verifyOwnerKeys(final List<?> entities, final Map<Object, List<Object>> groups,
            final Throwables.Function<List<?>, PreparedQuery, SQLException> queryForOwners) throws SQLException {
        final Object[] ownerKeys = new Object[entities.size()];
        final Function<Object, Object> hint = checkUnmatchedKeys ? DaoUtil.matchHintForBatch(groups.keySet(), srcPropInfos.length > 1)
                : DaoUtil::normalizedMatchCandidate;
        final Map<Object, Object> owners = N.newHashMap(entities.size());
        int index = 0;
        for (final Object entity : entities) {
            final Object raw = srcEntityKeyExtractor.apply(entity);
            ownerKeys[index++] = raw;
            if (hasCompleteJoinKey(raw)) {
                final Object key = comparisonKey(raw);
                final Object candidate = matchCandidate(key, hint);
                final Object previous = owners.putIfAbsent(candidate, key);
                if (previous != null && !previous.equals(key)) {
                    owners.put(candidate, MULTIPLE_OWNERS);
                }
            }
        }

        final Set<Object> ambiguous = new HashSet<>();
        boolean verifyAll = false;
        for (final var it = groups.keySet().iterator(); it.hasNext();) {
            final Object key = it.next();
            final Object candidate = matchCandidate(key, hint);
            final Object owner = owners.get(candidate);
            if (owner == null) {
                // We cannot tell which predicate selected this group. Even an exact match
                // might have a second spelling in the database.
                verifyAll = true;
                it.remove();
            } else if (!key.equals(owner)) {
                ambiguous.add(candidate);
                // Every owner of this spelling will be checked below. Release the batch rows
                // before fetching them again, especially for large padded CHAR associations.
                it.remove();
            }
        }

        // WHY: when !verifyAll and ambiguous.isEmpty(), every surviving group matched a single
        // owner key (never MULTIPLE_OWNERS) and maps injectively into owners, so groups.size() == owners.size()
        // holds iff every distinct complete owner key is already matched (even with duplicate or null keys).
        if (!verifyAll && ambiguous.isEmpty() && (!checkUnmatchedKeys || groups.size() == owners.size())) {
            return ownerKeys;
        }

        final Set<Object> checked = new HashSet<>();
        final List<Integer> missing = new ArrayList<>();
        for (int i = 0; i < ownerKeys.length; i++) {
            if (!hasCompleteJoinKey(ownerKeys[i])) {
                continue;
            }

            final Object key = comparisonKey(ownerKeys[i]);
            final boolean ambiguousOwner = !ambiguous.isEmpty() && ambiguous.contains(matchCandidate(key, hint));
            final boolean probe = checkUnmatchedKeys && !ambiguousOwner && !groups.containsKey(key);
            if ((!verifyAll && !ambiguousOwner && !probe) || !checked.add(key)) {
                continue;
            }

            if (probe) {
                missing.add(i);
            } else {
                verifyOwner(entities.get(i), key, groups, queryForOwners);
            }
        }

        // A collation or loss of fractional seconds can match owners even when their hints differ.
        // One empty probe rules out every remaining owner, including after an unpaired row.
        if (!missing.isEmpty()) {
            DaoUtil.verifyMissingKeys(missing, indexes -> {
                if (indexes.size() == entities.size()) {
                    // The original query already found a row for this entire set of owners.
                    return true;
                }
                // An overridden query factory can return reusable queries that repeat a failure on close.
                return JdbcFailures.useAndClose(queryForOwners.apply(indexes.stream().map(entities::get).toList()), PreparedQuery::exists);
            }, i -> verifyOwner(entities.get(i), comparisonKey(ownerKeys[i]), groups, queryForOwners));
        }

        return ownerKeys;
    }

    private void verifyOwner(final Object owner, final Object key, final Map<Object, List<Object>> groups,
            final Throwables.Function<List<?>, PreparedQuery, SQLException> queryForOwners) throws SQLException {
        groups.remove(key);
        JdbcFailures.useAndClose(queryForOwners.apply(List.of(owner)), single -> {
            if (joinPropInfo.type.isCollection()) {
                groups.put(key, single.list(referencedEntityClass));
            } else if (joinPropInfo.type.isMap()) {
                groups.put(key, loadAtMostTwoRows(single));
            } else {
                final Object first = single.setFetchSizeHint(1).findFirstOrNull(referencedEntityClass);
                if (first != null) {
                    groups.put(key, List.of(first));
                }
            }
            return null;
        });
    }

    private Object matchCandidate(final Object key, final Function<Object, Object> hint) {
        if (srcPropInfos.length == 1) {
            return hint.apply(key);
        }

        // comparisonKey has already normalized decimals and wrapped composite keys with array components.
        final Object[] parts = key instanceof final Wrapper<?> wrapper ? ((Object[]) wrapper.value()).clone()
                : key instanceof final Tuple<?> tuple ? tuple.toArray() : ((List<?>) key).toArray();
        for (int i = 0; i < parts.length; i++) {
            parts[i] = hint.apply(parts[i]);
        }
        return Wrapper.of(parts);
    }

    private void addToGroup(final Map<Object, List<Object>> groups, final Object key, final Object row) {
        if (hasCompleteJoinKey(key)) {
            final List<Object> group = groups.computeIfAbsent(comparisonKey(key), k -> new ArrayList<>(1));
            if (group.size() < maxRowsPerGroup) {
                group.add(row);
            }
        }
    }

    /**
     * Returns the source-entity properties whose values are required to load this join.
     *
     * @return an unmodifiable, non-empty list of source join-key property names
     */
    public List<String> sourcePropNames() {
        return sourcePropNames;
    }

    /**
     * Retrieves the SQL plan for single-entity select operations.
     * This method returns SQL builders and parameter setters for loading one joined entity graph.
     * Recognized property and column spellings select the mapped column and retain the requested spelling as the result label.
     * Invoking the returned parameter setter can throw {@link SQLException} if binding a join key fails,
     * or {@link IllegalArgumentException} if a source entity is {@code null} or has a disallowed null/default join key.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * JoinInfo joinInfo = JoinInfo.getPropJoinInfo(EmployeeDao.class, Employee.class,
     *                                               "employees", "projects");
     * Tuple2<Function<Collection<String>, String>, Jdbc.BiParametersSetter<PreparedStatement, Object>>
     *     plan = joinInfo.selectSqlPlan(Dsl.PSC);
     *
     * // Build SQL with specific columns
     * String sql = plan._1.apply(Arrays.asList("id", "name", "description"));
     * }</pre>
     *
     * @param dsl the SQL builder DSL to use; must render parameterized SQL ({@link SqlPolicy#PARAMETERIZED_SQL}), such as
     *            {@link Dsl#PSC}, {@link Dsl#PAC}, or {@link Dsl#PLC}. Plans for any other such DSL (for example that of a
     *            DAO created with a custom {@link SqlDialect}) are built on first use. Each join caches up to
     *            64 dialects and evicts the oldest when full.
     * @return a non-{@code null} tuple whose {@code _1} is a function that builds the SELECT SQL from a collection
     *         of selected property names (a {@code null} or empty collection yields the default all-columns SELECT;
     *         otherwise only the referenced join-key properties that no selected name covers, under any spelling such as
     *         its column name, are prepended, under their property names, as by {@link #batchSelectSqlPlan(Dsl)}),
     *         and whose {@code _2} is a parameter setter that binds the join key(s) of a single source entity onto a
     *         {@link PreparedStatement}.
     * @throws IllegalArgumentException if {@code dsl} is {@code null} or does not render parameterized SQL.
     * @throws IllegalStateException if the plans for {@code dsl}'s dialect are first built by this call and the generated
     *                               join SQL lacks a clause required to build them.
     *
     * @see Dsl#PSC
     * @see Dsl#PAC
     * @see Dsl#PLC
     */
    public Tuple2<Function<Collection<String>, String>, Jdbc.BiParametersSetter<PreparedStatement, Object>> selectSqlPlan(final Dsl dsl)
            throws IllegalArgumentException, IllegalStateException {
        return plans(dsl).select();
    }

    /**
     * Builds SQL and binds join keys for a batch of source entities. Many-to-many joins select
     * distinct owner and target key pairs. For aliasable target key types (such as text, decimal, temporal,
     * binary, or custom scalar keys), the query compares the junction and target columns before removing
     * repeated links. Separate rows with equal projections are preserved.
     * Recognized property and column spellings retain their result labels, even when the junction table uses the same column name.
     *
     * <p>The parameter setter does nothing for an empty collection. It throws {@link IllegalArgumentException}
     * for a null collection, a null entity or a disallowed null or default key. A binding failure can
     * throw {@link SQLException}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * JoinInfo joinInfo = JoinInfo.getPropJoinInfo(EmployeeDao.class, Employee.class,
     *                                               "employees", "projects");
     * Tuple2<BiFunction<Collection<String>, Integer, String>, Jdbc.BiParametersSetter<PreparedStatement, Collection<?>>>
     *     batchPlan = joinInfo.batchSelectSqlPlan(Dsl.PSC);
     *
     * // Build SQL for batch of entities
     * List<Employee> employees = getEmployees();
     * String sql = batchPlan._1.apply(Arrays.asList("id", "name"), employees.size());
     * }</pre>
     *
     * @param dsl the SQL builder DSL to use; must render parameterized SQL ({@link SqlPolicy#PARAMETERIZED_SQL}), such as
     *            {@link Dsl#PSC}, {@link Dsl#PAC}, or {@link Dsl#PLC}. Plans for any other such DSL (for example that of a
     *            DAO created with a custom {@link SqlDialect}) are built on first use. Each join caches up to
     *            64 dialects and evicts the oldest when full.
     * @return a tuple containing the SQL builder ({@code _1}) and the {@link PreparedStatement} parameter setter
     *         ({@code _2}). The builder accepts the selected property names and a positive batch size. Null or empty
     *         selections load all default properties. The builder prepends missing join keys while retaining the
     *         positions of keys selected by property or column name. A many-to-many join also returns the
     *         junction table's source key as the last column. A null, zero or negative batch size causes
     *         {@link IllegalArgumentException}.
     * @throws IllegalArgumentException if {@code dsl} is {@code null} or does not render parameterized SQL.
     * @throws IllegalStateException if the plans for {@code dsl}'s dialect are first built by this call and the generated
     *                               join SQL lacks a clause required to build them.
     *
     * @see Dsl#PSC
     * @see Dsl#PAC
     * @see Dsl#PLC
     */
    public Tuple2<BiFunction<Collection<String>, Integer, String>, Jdbc.BiParametersSetter<PreparedStatement, Collection<?>>> batchSelectSqlPlan( //NOSONAR
            final Dsl dsl) throws IllegalArgumentException, IllegalStateException {
        return plans(dsl).batchSelect();
    }

    /**
     * Retrieves the SQL plan for delete operations.
     * This method returns SQL statements for deleting joined entities.
     * Invoking the returned parameter setter can throw {@link SQLException} if binding a join key fails,
     * or {@link IllegalArgumentException} if a source entity is {@code null} or has a disallowed null/default join key.
     *
     * <p>For a many-to-many join, the delete SQL removes the referenced-entity rows themselves, selected through
     * the junction table ({@code ... WHERE referencedKey IN (SELECT ... FROM junction WHERE sourceKey = ?)}).
     * A referenced row is deleted even when other source entities are still linked to it, and no junction-table
     * row is deleted: that cleanup is assumed to be done by the database (for example by an
     * {@code ON DELETE CASCADE} foreign key). Without such a constraint the junction rows are left pointing at
     * deleted rows, or a restricting foreign key makes the delete fail.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * JoinInfo joinInfo = JoinInfo.getPropJoinInfo(EmployeeDao.class, Employee.class,
     *                                               "employees", "projects");
     * Tuple3<String, String, Jdbc.BiParametersSetter<PreparedStatement, Object>>
     *     deletePlan = joinInfo.deleteSqlPlan(Dsl.PSC);
     *
     * String deleteSql = deletePlan._1;             // Main delete SQL
     * String middleTableDeleteSql = deletePlan._2;  // Always null in current implementation
     * Jdbc.BiParametersSetter<PreparedStatement, Object> paramSetter = deletePlan._3;
     * }</pre>
     *
     * @param dsl the SQL builder DSL to use; must render parameterized SQL ({@link SqlPolicy#PARAMETERIZED_SQL}), such as
     *            {@link Dsl#PSC}, {@link Dsl#PAC}, or {@link Dsl#PLC}. Plans for any other such DSL (for example that of a
     *            DAO created with a custom {@link SqlDialect}) are built on first use. Each join caches up to
     *            64 dialects and evicts the oldest when full.
     * @return a non-{@code null} tuple containing the delete SQL ({@code _1}), the middle (join) table delete SQL
     *         ({@code _2}, always {@code null} in the current implementation — reserved for future
     *         use when per-entity cascade-delete control is supported), and the parameter setter ({@code _3}) that
     *         binds the join key(s) of a single source entity onto a {@link PreparedStatement}.
     * @throws IllegalArgumentException if {@code dsl} is {@code null} or does not render parameterized SQL.
     * @throws IllegalStateException if the plans for {@code dsl}'s dialect are first built by this call and the generated
     *                               join SQL lacks a clause required to build them.
     *
     * @see Dsl#PSC
     * @see Dsl#PAC
     * @see Dsl#PLC
     */
    public Tuple3<String, String, Jdbc.BiParametersSetter<PreparedStatement, Object>> deleteSqlPlan(final Dsl dsl)
            throws IllegalArgumentException, IllegalStateException {
        return plans(dsl).delete();
    }

    /**
     * Retrieves the SQL plan for batch delete operations.
     * This method is used for building SQL DELETE statements for multiple joined entities.
     * The returned parameter setter rejects a {@code null} source collection with {@link IllegalArgumentException}; an empty collection is a no-op.
     * Invoking the returned parameter setter can throw {@link SQLException} if binding a join key fails,
     * or {@link IllegalArgumentException} if a source entity is {@code null} or has a disallowed null/default join key.
     *
     * <p>For a many-to-many join, the delete SQL removes the referenced-entity rows linked to any source entity of
     * the batch, including rows other source entities are still linked to, and deletes no junction-table row; see
     * {@link #deleteSqlPlan(Dsl)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * JoinInfo joinInfo = JoinInfo.getPropJoinInfo(EmployeeDao.class, Employee.class,
     *                                               "employees", "projects");
     * Tuple3<IntFunction<String>, IntFunction<String>, Jdbc.BiParametersSetter<PreparedStatement, Collection<?>>>
     *     batchDeletePlan = joinInfo.batchDeleteSqlPlan(Dsl.PSC);
     *
     * List<Employee> employees = getEmployeesToDelete();
     * String deleteSql = batchDeletePlan._1.apply(employees.size());   // Main delete SQL
     * // batchDeletePlan._2 is always null in the current implementation
     * Jdbc.BiParametersSetter<PreparedStatement, Collection<?>> paramSetter = batchDeletePlan._3;
     * }</pre>
     *
     * @param dsl the SQL builder DSL to use; must render parameterized SQL ({@link SqlPolicy#PARAMETERIZED_SQL}), such as
     *            {@link Dsl#PSC}, {@link Dsl#PAC}, or {@link Dsl#PLC}. Plans for any other such DSL (for example that of a
     *            DAO created with a custom {@link SqlDialect}) are built on first use. Each join caches up to
     *            64 dialects and evicts the oldest when full.
     * @return a non-{@code null} tuple of (main delete SQL builder ({@code _1}), middle/join table delete SQL builder
     *         ({@code _2}, always {@code null} in the current implementation — reserved for future use when per-entity
     *         cascade-delete control is supported), and parameter setter ({@code _3}) that binds the join key(s) of every
     *         entity in the batch onto a {@link PreparedStatement}). Each SQL-builder function requires a positive batch
     *         size and throws {@link IllegalArgumentException} for zero or a negative value.
     * @throws IllegalArgumentException if {@code dsl} is {@code null} or does not render parameterized SQL.
     * @throws IllegalStateException if the plans for {@code dsl}'s dialect are first built by this call and the generated
     *                               join SQL lacks a clause required to build them.
     *
     * @see Dsl#PSC
     * @see Dsl#PAC
     * @see Dsl#PLC
     */
    public Tuple3<IntFunction<String>, IntFunction<String>, Jdbc.BiParametersSetter<PreparedStatement, Collection<?>>> batchDeleteSqlPlan( //NOSONAR
            final Dsl dsl) throws IllegalArgumentException, IllegalStateException {
        return plans(dsl).batchDelete();
    }

    /**
     * Returns all four plans for the requested dialect. Distinct DSL instances may represent the same dialect.
     * A named-parameter handler has no effect on these positional SQL plans and is omitted from the cached dialect.
     * Only complete plans are published. Eviction drops the cache reference and leaves any plan held by a caller valid.
     *
     * @param dsl the SQL builder DSL requested by the caller
     * @return the plans for the requested dialect
     * @throws IllegalArgumentException if {@code dsl} is {@code null} or does not render parameterized SQL
     * @throws IllegalStateException if the generated join SQL lacks a required clause
     */
    private SqlPlans plans(final Dsl dsl) {
        N.checkArgNotNull(dsl, cs.dsl);
        final SqlDialect supplied = dsl.sqlDialect();
        final SqlDialect dialect = supplied.namedParameterHandler() == null ? supplied : supplied.toBuilder().namedParameterHandler(null).build();
        final SqlPlans cached = plansByDialect.get(dialect);

        if (cached != null) {
            return cached;
        }

        // Plans bind positional placeholders, including the IN list in a many-to-many subquery.
        if (dialect.sqlPolicy() != SqlPolicy.PARAMETERIZED_SQL) {
            throw new IllegalArgumentException(
                    "Not supported SQL builder DSL with SQL policy: " + dialect.sqlPolicy() + ". Only parameterized-SQL DSLs are supported");
        }

        synchronized (planLock) {
            final SqlPlans existing = plansByDialect.get(dialect);
            if (existing != null) {
                return existing;
            }

            // The builders for partial selects and batched deletes capture their DSL. Strip the unused callback
            // there as well as in the key, so a join cannot retain an evicted DAO's application handler.
            final SqlPlans built = planBuilder.apply(dialect == supplied ? dsl : Dsl.forDialect(dialect));

            if (plansByDialect.isEmpty()) {
                plansByDialect = Map.of(dialect, built);
            } else {
                final LinkedHashMap<SqlDialect, SqlPlans> updated = new LinkedHashMap<>(plansByDialect);
                if (updated.size() >= MAX_CACHED_DIALECTS) {
                    updated.pollFirstEntry();
                }
                updated.put(dialect, built);
                plansByDialect = Collections.unmodifiableMap(updated);
            }

            return built;
        }
    }

    /**
     * Sets join property entities for a collection of source entities.
     * This method populates the join properties of the source entities with the provided joined entities
     * based on the join key relationships.
     *
     * <p>The joined entities are grouped by their referenced join key and then assigned to the
     * corresponding source entities. When there are no source entities, the joined entities are checked
     * for nulls without reading their keys. If the grouped value is assignable to the declared collection
     * type, it is assigned directly (to the first source entity with that key; every other source entity with an equal
     * key receives its own collection); otherwise a new collection of the declared type is created and
     * populated. For a single-entity (non-collection,
     * non-map) join property, only the first matching entity is used; for a map-valued join property,
     * exactly one matching entity per key is expected and more than one match throws
     * {@link IllegalArgumentException}. A source entity with no matching joined entity receives an
     * empty collection/map or {@code null} for a single-valued property, replacing any stale value.
     * A joined entity whose join key or any component of a composite join key is {@code null} (for
     * example an unassigned row of a nullable foreign key) matches no source entity and is ignored,
     * as in the generated SQL.
     * Join keys are matched with {@code equals}, except that arrays, text builders and atomic scalars are matched by content and
     * {@link BigDecimal} values by numeric value regardless of scale. This also applies to composite keys.
     * The source entities are mutated in place as the iteration proceeds and the operation is not
     * atomic; see {@link #setJoinPropEntities(Collection, Map)} for the partial-update behavior on
     * failure.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * JoinInfo joinInfo = JoinInfo.getPropJoinInfo(EmployeeDao.class, Employee.class,
     *                                               "employees", "projects");
     * List<Employee> employees = employeeDao.list(Filters.in("employeeId", List.of(1L, 2L)));
     * List<Project> projects = projectDao.list(Filters.in("employeeId", List.of(1L, 2L)));
     * // Each employee receives the projects whose employeeId equals its own (an empty list if none).
     * joinInfo.setJoinPropEntities(employees, projects);
     * }</pre>
     *
     * @param entities the source entities to populate with joined entities.
     * @param joinPropEntities the joined entities to be grouped by their referenced key and set on the source entities;
     *                         {@code null} is treated as empty.
     * @throws UnsupportedOperationException if this is a many-to-many join &mdash; use {@link #setJoinPropEntities(Collection, Map)}
     *                                  with keys derived from the junction table instead &mdash; or if the {@code @JoinedBy} join
     *                                  property is read-only, so the matched join entities cannot be stored back onto the source entity.
     * @throws IllegalArgumentException if {@code entities} is {@code null}, if a {@code null} source or joined entity is encountered,
     *                                  if the join property is a map type and more than one joined entity matches a single source key,
     *                                  if a source entity has a {@code null}/default join key value while the owning DAO does not set
     *                                  {@code @DaoConfig(allowNullOrDefaultJoinKeys = true)}, or if the declared collection or map type
     *                                  of the join property has no supported construction path.
     *
     * @see #setJoinPropEntities(Collection, Map)
     */
    public void setJoinPropEntities(final Collection<?> entities, final Collection<?> joinPropEntities)
            throws UnsupportedOperationException, IllegalArgumentException {
        N.checkArgNotNull(entities, cs.entities);

        if (isManyToManyJoin) {
            // The referenced row alone cannot tell us which owners it belongs to.
            // For many-to-many loads, loadBatch reads the owner key from the junction table.
            throw new UnsupportedOperationException("setJoinPropEntities(Collection, Collection) does not support many-to-many joins. "
                    + "Use setJoinPropEntities(Collection, Map) with keys derived from the junction table, "
                    + "or have the framework load join entities via DaoImpl.");
        }

        if (entities.isEmpty()) {
            N.checkElementNotNull(joinPropEntities, cs.joinPropEntities);
            return;
        }

        // One entry per distinct join key, not per joined row: the keys that matter are bounded by the source entities,
        // so a one-to-many load of many rows for few sources does not allocate a table sized for every row.
        final Map<Object, List<Object>> groupedPropEntities = N.newHashMap(joinPropEntities == null ? 0 : Math.min(joinPropEntities.size(), entities.size()));

        if (joinPropEntities != null) {
            for (final Object propEntity : joinPropEntities) {
                N.checkArgNotNull(propEntity, "An element of 'joinPropEntities' cannot be null");
                addToGroup(groupedPropEntities, referencedEntityKeyExtractor.apply(propEntity), propEntity);
            }
        }

        assignJoinPropEntities(entities, groupedPropEntities, null, null);
    }

    /**
     * Sets join property entities for a collection of source entities using pre-grouped entities.
     * This method populates the join properties of the source entities with the provided grouped entities.
     *
     * <p>The method handles collection properties (List, Set, etc.), map properties, and single entity
     * properties, automatically adapting the assignment based on the declared property type. For map
     * properties, only one joined entity is allowed per source key; multiple matches will result in an
     * {@link IllegalArgumentException}.</p>
     *
     * <p>Join keys are matched with {@code equals}, except that arrays, text builders and atomic scalars are matched by content and
     * {@link BigDecimal} values by numeric value regardless of scale. For such keys, including composite keys,
     * matching groups are combined in the iteration order of {@code groupedPropEntities}.
     * For composite keys that require content or numeric comparison, a list or reference array of
     * components in join order is also accepted. The supplied components are left unchanged.
     * Scalar associations take the first match, and map associations reject a second match.
     * A map-valued association retains the original source key.</p>
     *
     * <p>When no group matches, the source entity receives an empty collection or map, or {@code null} for
     * a single-entity property. A null key or a null component of a multi-column key counts as unmatched
     * only with {@code @DaoConfig(allowNullOrDefaultJoinKeys = true)}. Otherwise it is rejected.
     * The method visits {@code entities} in iteration order without modifying the collection.
     * A list assignable to the join property is reused directly at most once per list identity, even
     * if several keys refer to it. Further matches receive copies. For keys compared by content,
     * the reusable list is the combined list created during regrouping.</p>
     *
     * <p>The source entities themselves are mutated in place as the iteration proceeds, and the operation
     * is not atomic. If it fails part way through &mdash; on a disallowed {@code null}/default join key, or
     * on a map-valued join property with more than one match for a key &mdash; the entities already visited
     * keep their newly assigned join values while the remaining ones keep their previous values. Nothing
     * is rolled back.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * JoinInfo joinInfo = JoinInfo.getPropJoinInfo(EmployeeDao.class, Employee.class,
     *                                               "employees", "projects");
     * List<Employee> employees = employeeDao.list(Filters.in("employeeId", List.of(1L, 2L)));
     * Map<Object, List<Object>> projectsByEmployeeId = new HashMap<>();
     * Project project1 = new Project(1L), project2 = new Project(2L), project3 = new Project(3L);
     * projectsByEmployeeId.put(1L, List.of(project1, project2));
     * projectsByEmployeeId.put(2L, List.of(project3));
     * joinInfo.setJoinPropEntities(employees, projectsByEmployeeId);
     * }</pre>
     *
     * @param entities the source entities to populate with joined entities.
     * @param groupedPropEntities a map of grouped joined entities keyed by the join key used to match source entities
     *                            (the source key for one-to-many; the junction-table-derived key for many-to-many):
     *                            the single key value, or for a multi-column join a {@code Tuple} of the key values
     *                            (two or three columns) or a {@code List} of them (more columns), in {@code @JoinedBy} order;
     *                            may be {@code null} when {@code entities} is empty.
     * @throws IllegalArgumentException if {@code entities} is {@code null}, if it is nonempty and {@code groupedPropEntities} is {@code null},
     *                                  if a {@code null} source entity is encountered,
     *                                  if the join property is a map type and more than one joined entity matches a single source key,
     *                                  if a source entity has a {@code null}/default join key value while the owning DAO does not set
     *                                  {@code @DaoConfig(allowNullOrDefaultJoinKeys = true)}, or if the declared collection or map type
     *                                  of the join property has no supported construction path.
     * @throws UnsupportedOperationException if the {@code @JoinedBy} join property is read-only, so the matched join
     *                                  entities cannot be stored back onto the source entity.
     */
    public void setJoinPropEntities(final Collection<?> entities, final Map<Object, List<Object>> groupedPropEntities)
            throws IllegalArgumentException, UnsupportedOperationException {
        N.checkArgNotNull(entities, cs.entities);
        if (entities.isEmpty()) {
            return;
        }

        N.checkArgNotNull(groupedPropEntities, cs.groupedPropEntities);
        assignJoinPropEntities(entities, normalizeJoinKeys ? groupByContentKey(groupedPropEntities) : groupedPropEntities, null, null);
    }

    private boolean hasCompleteJoinKey(final Object joinKey) {
        // SQL '=' never matches NULL. A single property may itself hold a Tuple or List, so inspect only composite keys.
        return joinKey != null
                && (srcPropInfos.length == 1 || (joinKey instanceof final Tuple<?> tuple ? !tuple.anyNull() : !((List<?>) joinKey).contains(null)));
    }

    /**
     * Assigns the matched join entities to each source entity; see {@link #setJoinPropEntities(Collection, Map)}.
     *
     * @param entities the source entities to populate, or their owners captured by {@link #captureOwners(Collection)}
     * @param propEntitiesByKey the join entities grouped by {@link #comparisonKey(Object)}. May be {@code null} only when {@code entities} is empty
     * @param ownerKeys the owner keys captured during SQL verification, or {@code null} to read them here
     * @param children the mapper's ownership records for this load, or {@code null} for an independent assignment
     */
    private void assignJoinPropEntities(final Collection<?> entities, final Map<Object, List<Object>> propEntitiesByKey, final Object[] ownerKeys,
            final BatchProjection children) throws IllegalArgumentException, UnsupportedOperationException {
        if (entities.isEmpty()) {
            return;
        }

        final boolean isCollectionProp = joinPropInfo.type.isCollection();
        final boolean isMapProp = joinPropInfo.type.isMap();
        final int ownerCount = isCollectionProp ? entities.size() : 0;
        Set<List<Object>> assignedGroups = null;

        int index = 0;
        for (final Object owner : entities) {
            final Object joinKey = ownerKeys == null ? srcEntityKeyExtractor.apply(owner) : ownerKeys[index++];
            final Object entity = ownerEntity(owner);
            // Immutable maps such as Map.of() also reject a null lookup key outright.
            final List<Object> matchedPropEntities = allowNullOrDefaultJoinKeys && !hasCompleteJoinKey(joinKey) ? null
                    : propEntitiesByKey.get(comparisonKey(joinKey));
            final List<Object> propEntities = matchedPropEntities == null ? N.emptyList() : matchedPropEntities;

            if (isCollectionProp) {
                // Only the first owner may reuse a list. Avoid allocating the identity table when
                // every owner needs a fresh collection (e.g. a Set property or no matching rows).
                boolean reuse = joinPropInfo.clazz.isInstance(matchedPropEntities);
                if (reuse && ownerCount > 1) {
                    if (assignedGroups == null) {
                        assignedGroups = Collections.newSetFromMap(new IdentityHashMap<>(Math.min(ownerCount, propEntitiesByKey.size())));
                    }
                    reuse = assignedGroups.add(matchedPropEntities);
                }
                final Object assigned = reuse ? propEntities : copyJoinCollection(propEntities);
                joinPropInfo.setPropValue(entity, assigned);
                attachChildren(children, entity, (Collection<?>) assigned);
            } else if (isMapProp) {
                setJoinMap(entity, joinKey, propEntities);
                attachChildren(children, entity, propEntities);
            } else {
                final Object child = propEntities.isEmpty() ? null : propEntities.get(0);
                joinPropInfo.setPropValue(entity, child);
                JoinDelivery.attached(children, entity, child);
            }
        }
    }

    /**
     * Regroups join entities by {@link #comparisonKey(Object)}, merging the groups of keys with equal content in the
     * iteration order of {@code groupedPropEntities}. A {@code null} group is skipped, as
     * {@link #setJoinPropEntities(Collection, Map)} treats it like a missing key.
     *
     * @param groupedPropEntities the join entities grouped by their raw join keys
     * @return a new map from content keys to new lists of the join entities
     */
    private Map<Object, List<Object>> groupByContentKey(final Map<Object, List<Object>> groupedPropEntities) {
        final Map<Object, List<Object>> result = N.newHashMap(groupedPropEntities.size());

        for (final Map.Entry<Object, List<Object>> entry : groupedPropEntities.entrySet()) {
            final List<Object> rows = entry.getValue();
            if (rows != null) {
                final List<Object> group = result.computeIfAbsent(comparisonKey(entry.getKey()), k -> new ArrayList<>(Math.min(rows.size(), maxRowsPerGroup)));
                if (maxRowsPerGroup == Integer.MAX_VALUE) {
                    group.addAll(rows);
                } else {
                    // Different raw keys can merge into one group. Read only the still-needed prefix,
                    // even when a caller supplied an unusually large or lazy list.
                    for (int i = 0, count = Math.min(rows.size(), maxRowsPerGroup - group.size()); i < count; i++) {
                        group.add(rows.get(i));
                    }
                }
            }
        }

        return result;
    }

    /**
     * Computes a lookup key without changing the values read from the source or the joined entity.
     * SQL compares decimals numerically but {@link BigDecimal#equals(Object)} also compares their scale.
     * JDBC can return different scales for the same key from the two tables. Mutable text and
     * atomic scalar wrappers need value comparison because a reader constructs a fresh object.
     *
     * @param joinKey a key produced by {@link #srcEntityKeyExtractor} or {@link #referencedEntityKeyExtractor}; may be {@code null}
     * @return a key with content-based {@code equals}/{@code hashCode}
     */
    private Object comparisonKey(final Object joinKey) {
        if (!normalizeJoinKeys || joinKey == null) {
            return joinKey;
        }

        if (joinKey instanceof final BigDecimal decimal) {
            return decimal.stripTrailingZeros();
        }

        // The row mapper creates fresh text builders and atomic wrappers. Keep the owner's
        // original key for binding and map entries, but group on its stored value.
        if (srcPropInfos.length == 1) {
            return joinKey.getClass().isArray() ? Wrapper.of(joinKey) : DaoUtil.keyComponent(joinKey);
        }

        final Object[] components;
        if (joinKey instanceof final Tuple<?> tuple) {
            components = tuple.toArray();
        } else if (joinKey instanceof final List<?> keys) {
            components = keys.toArray();
        } else if (joinKey instanceof final Object[] keys) {
            // A clone retains the runtime component type. A StringBuilder[] cannot hold its normalized String keys.
            components = Arrays.copyOf(keys, keys.length, Object[].class);
        } else {
            return Wrapper.of(joinKey);
        }

        for (int i = 0; i < components.length; i++) {
            if (components[i] instanceof final BigDecimal decimal) {
                components[i] = decimal.stripTrailingZeros();
            } else {
                components[i] = DaoUtil.keyComponent(components[i]);
            }
        }

        return Wrapper.of(components);
    }

    /**
     * Checks if this join relationship is a many-to-many join.
     * A many-to-many join involves an intermediate join table connecting two entities.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * JoinInfo joinInfo = JoinInfo.getPropJoinInfo(EmployeeDao.class, Employee.class,
     *                                               "employees", "projects");
     *
     * if (joinInfo.isManyToManyJoin()) {
     *     // Handle many-to-many relationship with join table
     *     System.out.println("This is a many-to-many relationship");
     * } else {
     *     // Handle one-to-many or one-to-one relationship
     *     System.out.println("This is a direct relationship");
     * }
     * }</pre>
     *
     * @return {@code true} if this is a many-to-many join, {@code false} otherwise.
     */
    public boolean isManyToManyJoin() {
        return isManyToManyJoin;
    }

    /**
     * Returns the value of the given source join-key property on the given entity.
     *
     * @param propInfo one of {@link #srcPropInfos}.
     * @param entity the source entity to read the join-key value from.
     * @return the property value, possibly {@code null} or a type default when such values are allowed.
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if the value is {@code null} or its type default and
     *                                  {@link #allowNullOrDefaultJoinKeys} is {@code false}.
     */
    private Object getJoinPropValue(final PropInfo propInfo, final Object entity) throws IllegalArgumentException {
        N.checkArgNotNull(entity, cs.entity);

        if (entity instanceof final JoinOwner owner) {
            return owner.keyOf(propInfo, srcPropInfos);
        }

        final Object value = propInfo.getPropValue(entity);

        if (!allowNullOrDefaultJoinKeys && JdbcUtil.isNullOrDefault(value)) {
            throw new IllegalArgumentException("The join property value can't be null or default for property: " + propInfo.name
                    + ". Annotate the Dao class for " + ClassUtil.getCanonicalClassName(entityClass)
                    + " with @DaoConfig(allowNullOrDefaultJoinKeys = true) to allow null/default join values");
        }

        return value;
    }

    /**
     * Checks that every source join-key property of this join holds an allowed value on {@code entity}: the check the
     * parameter setters of the select and delete plans apply to each key while they bind it.
     *
     * <p>Loads validate all requested keys first so a bad key in a later property or batch cannot leave earlier
     * associations partially populated. A join delete of several properties or entities runs in a transaction scope of
     * its own; it calls this, together with its name and {@code null}-element checks, before that scope begins, so a
     * rejected key throws before any statement runs and does not mark an enclosing transaction rollback-only.</p>
     *
     * @param entity the source entity
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or if a source join-key value is {@code null} or
     *                                  its type default and the owning DAO does not set
     *                                  {@code @DaoConfig(allowNullOrDefaultJoinKeys = true)}
     */
    public void checkJoinKeys(final Object entity) throws IllegalArgumentException {
        if (allowNullOrDefaultJoinKeys) {
            // Every value is allowed: only the entity itself is checked, without reading its keys (getJoinPropValue would
            // read each one only to accept it).
            N.checkArgNotNull(entity, cs.entity);
            return;
        }

        for (final PropInfo srcPropInfo : srcPropInfos) {
            getJoinPropValue(srcPropInfo, entity);
        }
    }

    /**
     * Reads and checks the source join keys of {@code entity} once, for a load or delete that binds and matches them later.
     *
     * <p>WHY: the keys must be checked before the data source is chosen and the statement prepared. A property whose field has
     * another name is read through its getter, which can return another value the next time, and an overriding
     * {@code dataSource()} is application code that can change the entity. The statement, for example a DELETE, would then use
     * a key that was never checked, and a load could not match its rows to their owner.</p>
     *
     * @param entity the source entity
     * @return the owner to pass instead of {@code entity} to the parameter setters of this join's plans,
     *         {@link #loadSingle(Object, PreparedQuery)} and {@link #loadBatch(List, PreparedQuery, Throwables.Function)}
     * @throws IllegalArgumentException as thrown by {@link #checkJoinKeys(Object)}
     */
    Object captureOwner(final Object entity) throws IllegalArgumentException {
        if (srcPropInfos.length == 1) {
            return new JoinOwner(entity, getJoinPropValue(srcPropInfos[0], entity));
        }

        final Object[] keys = new Object[srcPropInfos.length];

        for (int i = 0; i < keys.length; i++) {
            keys[i] = getJoinPropValue(srcPropInfos[i], entity);
        }

        return new JoinOwner(entity, keys);
    }

    /**
     * Applies {@link #captureOwner(Object)} to every element of {@code entities}. An entity listed more than once is captured once.
     *
     * @param entities the source entities
     * @return the owners in the order of {@code entities}
     * @throws IllegalArgumentException as thrown by {@link #checkAllJoinKeys(Collection)}
     */
    List<Object> captureOwners(final Collection<?> entities) throws IllegalArgumentException {
        final List<Object> owners = new ArrayList<>(entities.size());
        // WHY: a key computed by a getter could differ the second time, and one DELETE then removed the rows of two owners.
        final Map<Object, Object> captured = entities.size() > 1 ? new IdentityHashMap<>(entities.size()) : null;

        for (final Object entity : entities) {
            Object owner = captured == null ? null : captured.get(entity);

            if (owner == null) {
                owner = captureOwner(entity);

                if (captured != null) {
                    captured.put(entity, owner);
                }
            }

            owners.add(owner);
        }

        return owners;
    }

    // Only aliases of mapped child handles are of interest. Use the keys captured for SQL
    // binding so even a stateful join-key accessor is still read just once.
    void visitOwnerHandles(final List<?> owners, final Consumer<Object> visitor) {
        for (final PropInfo prop : entityInfo.propInfoList) {
            if (!BatchProjection.Handles.canRetainHandle(prop) || prop.isAnnotationPresent(JoinedBy.class)) {
                continue;
            }
            final boolean key = sourcePropNames.contains(prop.name);
            for (final Object owner : owners) {
                final Object value = key && owner instanceof final JoinOwner captured ? captured.keyOf(prop, srcPropInfos)
                        : prop.getPropValue(ownerEntity(owner));
                BatchProjection.Handles.visitHandles(value, visitor);
            }
        }
    }

    static Object ownerEntity(final Object owner) {
        return owner instanceof final JoinOwner captured ? captured.entity : owner;
    }

    // A class, not a record: neither the identity nor the text of an owner may call methods of the entity.
    private static final class JoinOwner {
        private final Object entity;
        private final Object key; // Single value or components in srcPropInfos order.

        JoinOwner(final Object entity, final Object key) {
            this.entity = entity;
            this.key = key;
        }

        Object keyOf(final PropInfo propInfo, final PropInfo[] srcPropInfos) {
            // A single column can itself hold an array.
            if (srcPropInfos.length == 1) {
                return key;
            }

            int index = 0;
            while (srcPropInfos[index] != propInfo) {
                index++;
            }
            return ((Object[]) key)[index];
        }
    }

    /**
     * Checks the source join keys of every element of {@code entities}, as {@link #checkJoinKeys(Object)} does for one.
     *
     * @param entities the source entities; must not be {@code null}
     * @throws IllegalArgumentException if {@code entities} is {@code null}, an element is {@code null}, or a source join-key
     *                                  value of an element is {@code null} or its type default and the owning DAO does not
     *                                  set {@code @DaoConfig(allowNullOrDefaultJoinKeys = true)}
     */
    public void checkAllJoinKeys(final Collection<?> entities) throws IllegalArgumentException {
        N.checkArgNotNull(entities, cs.entities);

        for (final Object entity : entities) {
            checkJoinKeys(entity);
        }
    }

    // Stores only column property names so entity classes and their loaders remain collectible.
    private static final ClassValue<Set<String>> mappedColumnNames = new ClassValue<>() {
        @Override
        protected Set<String> computeValue(final Class<?> type) {
            return Set.copyOf(JdbcUtil.getSelectPropNames(type));
        }
    };

    private void validateMappedJoinColumn(final Class<?> targetClass, final PropInfo propInfo, final String role, final String joinByVal) {
        if (propInfo.isTransient || propInfo.isAnnotationPresent(JoinedBy.class) || !mappedColumnNames.get(targetClass).contains(propInfo.name)) {
            throw new IllegalArgumentException("Invalid JoinedBy value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                    + "' in class: " + ClassUtil.getCanonicalClassName(entityClass) + ". " + role + " '" + propInfo.name + "' in class: "
                    + ClassUtil.getCanonicalClassName(targetClass) + " is not a mapped column");
        }
    }

    // WHY: ClassValue attaches cached join metadata directly to entityClass so application classes
    // and their ClassLoaders can be garbage-collected on redeploy instead of being pinned by strong
    // static map keys. Slot 0 holds strict metadata (allowNullOrDefaultJoinKeys = false) and slot 1
    // holds lenient metadata (allowNullOrDefaultJoinKeys = true).
    private static final ClassValue<AtomicReferenceArray<JoinMetadata>> joinMetadataByEntity = new ClassValue<>() {
        @Override
        protected AtomicReferenceArray<JoinMetadata> computeValue(final Class<?> entityClass) {
            return new AtomicReferenceArray<>(2);
        }
    };
    private static final JoinMetadata EMPTY_JOIN_METADATA = new JoinMetadata(Collections.emptyMap(), Collections.emptyMap());

    // Values contain only names/booleans, not other classes or their loaders.
    private static final ClassValue<List<String>> joinPropertyNames = new ClassValue<>() {
        @Override
        protected List<String> computeValue(final Class<?> entityClass) {
            final List<String> names = new ArrayList<>();

            for (final PropInfo propInfo : ParserUtil.getBeanInfo(entityClass).propInfoList) {
                if (propInfo.isAnnotationPresent(JoinedBy.class)) {
                    names.add(propInfo.name);
                }
            }

            return Collections.unmodifiableList(names);
        }
    };

    private static final ClassValue<Boolean> allowDefaultJoinKeys = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> daoClass) {
            final DaoConfig anno = Stream.of(ClassUtil.getAllInterfaces(daoClass))
                    .prepend(daoClass)
                    .map(it -> it.getAnnotation(DaoConfig.class))
                    .filter(Objects::nonNull)
                    .first()
                    .orElseNull();
            return anno != null && anno.allowNullOrDefaultJoinKeys();
        }
    };

    /**
     * The join metadata of one entity class and {@code allowNullOrDefaultJoinKeys} setting: the {@code JoinInfo}
     * of every join property and, derived from it, the join property names grouped by referenced entity class.
     */
    private record JoinMetadata(Map<String, JoinInfo> byProperty, Map<Class<?>, List<String>> propertiesByType) {

        /**
         * Creates the metadata of {@code byProperty}, indexing its property names by referenced entity class.
         *
         * @param byProperty the unmodifiable join information keyed by join property name, in bean property order
         * @return the metadata owning {@code byProperty} and its type index
         */
        static JoinMetadata of(final Map<String, JoinInfo> byProperty) {
            final Map<Class<?>, List<String>> propertiesByType = new HashMap<>();

            for (final Map.Entry<String, JoinInfo> entry : byProperty.entrySet()) {
                propertiesByType.computeIfAbsent(entry.getValue().referencedEntityClass, k -> new ArrayList<>(1)).add(entry.getKey());
            }

            propertiesByType.replaceAll((k, v) -> Collections.unmodifiableList(v));

            return new JoinMetadata(byProperty, Collections.unmodifiableMap(propertiesByType));
        }
    }

    /**
     * Returns the join metadata for the given entity class and {@code @DaoConfig(allowNullOrDefaultJoinKeys = ...)}
     * setting, building and caching it on a miss via {@link ClassValue}. An entity class without join properties
     * always yields shared empty metadata without populating a cache slot.
     *
     * @param daoClass the DAO class, whose {@code @DaoConfig} decides whether null/default join keys are allowed
     * @param entityClass the source entity class
     * @param tableName the table name of the source entity (validated non-null by callers)
     * @return the join metadata, never {@code null}
     */
    private static JoinMetadata joinMetadata(final Class<?> daoClass, final Class<?> entityClass, final String tableName) {
        final List<String> propNames = joinPropertyNames.get(entityClass);

        if (propNames.isEmpty()) {
            return EMPTY_JOIN_METADATA;
        }

        final boolean allowNullOrDefaultJoinKeys = allowDefaultJoinKeys.get(daoClass);
        final int slot = allowNullOrDefaultJoinKeys ? 1 : 0;
        final AtomicReferenceArray<JoinMetadata> slots = joinMetadataByEntity.get(entityClass);
        final JoinMetadata cached = slots.get(slot);

        if (cached != null) {
            return cached;
        }

        // WHY: build outside ClassValue.computeValue and without holding any lock. Parsing the bean metadata
        // of a referenced or link entity may run its static initializer, which can re-entrantly look up join
        // metadata for the same entity (e.g. an entity creating its own DAO in a static field). Concurrent or
        // re-entrant misses each build locally; the first CAS wins and is shared by all callers.
        final Map<String, JoinInfo> byProperty = N.newLinkedHashMap(propNames.size());

        for (final String propName : propNames) {
            byProperty.put(propName, new JoinInfo(entityClass, tableName, propName, allowNullOrDefaultJoinKeys));
        }

        final JoinMetadata built = JoinMetadata.of(Collections.unmodifiableMap(byProperty));

        return slots.compareAndSet(slot, null, built) ? built : slots.get(slot);
    }

    /**
     * Retrieves all join information for the specified entity class.
     * This method returns a map of property names to their corresponding JoinInfo objects
     * for all properties annotated with {@code @JoinedBy} in the entity class.
     *
     * <p>The resulting map is cached per {@code entityClass} and effective
     * {@code @DaoConfig(allowNullOrDefaultJoinKeys = ...)} flag using {@link ClassValue}, so it is reused
     * across DAOs and rotating table names without pinning application classes or their class loaders.
     * Entities without joins share an empty result.</p>
     *
     * <p>Building the map validates the {@code @JoinedBy} configuration, but not the SQL generated for it: the SQL plans
     * of each dialect are built on first use, so an error in generating them is raised by {@link #selectSqlPlan(Dsl)} and
     * the other plan methods, not by this method. Creating a DAO builds the plans of its own dialect.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get all join info for Employee entity
     * Map<String, JoinInfo> joinInfoMap = JoinInfo.getEntityJoinInfo(
     *     EmployeeDao.class,
     *     Employee.class,
     *     "employees"
     * );
     *
     * // Iterate through all join properties
     * for (Map.Entry<String, JoinInfo> entry : joinInfoMap.entrySet()) {
     *     String propName = entry.getKey();
     *     JoinInfo joinInfo = entry.getValue();
     *     System.out.println("Join property: " + propName);
     *
     *     if (joinInfo.isManyToManyJoin()) {
     *         System.out.println("  - Many-to-many relationship");
     *     } else {
     *         System.out.println("  - One-to-one or one-to-many relationship");
     *     }
     * }
     * }</pre>
     *
     * <p>Whether join operations are permitted when a join key value is {@code null} or its type default is
     * derived from the {@code @DaoConfig(allowNullOrDefaultJoinKeys = ...)} setting on {@code daoClass},
     * or the first annotated parent interface when the DAO itself has no configuration. A directly declared
     * configuration takes precedence, matching DAO proxy configuration resolution. The setting defaults
     * to {@code false} when no applicable annotation is present.</p>
     *
     * @param daoClass the DAO class associated with the entity, must not be {@code null}.
     * @param entityClass the entity class to inspect for join properties, must not be {@code null}.
     * @param tableName the database table name for the entity, must not be {@code null}; it does not affect the result, as the join SQL
     *                  names only the referenced and junction tables.
     * @return an unmodifiable map of property names to JoinInfo objects, never {@code null}, empty if no join properties exist.
     * @throws IllegalArgumentException if any argument is {@code null}, or a {@code @JoinedBy}-annotated property on {@code entityClass} is misconfigured
     *                                  (raised whenever the map is built; a failed build is not cached).
     *
     * @see JoinedBy
     * @see DaoConfig
     */
    public static Map<String, JoinInfo> getEntityJoinInfo(final Class<?> daoClass, final Class<?> entityClass, final String tableName)
            throws IllegalArgumentException {
        N.checkArgNotNull(daoClass, cs.daoClass);
        N.checkArgNotNull(entityClass, cs.entityClass);
        N.checkArgNotNull(tableName, cs.tableName);

        return joinMetadata(daoClass, entityClass, tableName).byProperty();
    }

    /**
     * Retrieves join information for a specific property in an entity.
     * This method returns the JoinInfo for a single property annotated with {@code @JoinedBy}.
     *
     * <p>This is a convenience method that calls {@link #getEntityJoinInfo(Class, Class, String)}
     * and retrieves the specific property from the result.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get join info for the 'projects' property
     * JoinInfo joinInfo = JoinInfo.getPropJoinInfo(
     *     EmployeeDao.class,
     *     Employee.class,
     *     "employees",
     *     "projects"
     * );
     *
     * // Use the join info to load related entities for a single employee
     * Employee employee = employeeDao.get(123L).orElseThrow();
     * var plan = joinInfo.selectSqlPlan(Dsl.PSC);
     * String sql = plan._1.apply(null);   // Use default columns
     * try (var query = JdbcUtil.prepareQuery(dataSource, sql)) {
     *     List<Project> projects = query.setParameters(employee, plan._2).list(Project.class);
     *     joinInfo.setJoinPropEntities(List.of(employee), projects);
     * }
     *
     * // For a direct one-to-many join, assign a batch of projects by employee ID
     * List<Employee> employees = employeeDao.list(Filters.in("employeeId", employeeIds));
     * List<Project> batchProjects = projectDao.list(Filters.in("employeeId", employeeIds));
     * joinInfo.setJoinPropEntities(employees, batchProjects);
     * }</pre>
     *
     * @param daoClass the DAO class associated with the entity, must not be {@code null}.
     * @param entityClass the entity class containing the join property, must not be {@code null}.
     * @param tableName the database table name for the entity, must not be {@code null}; it does not affect the result, as the join SQL
     *                  names only the referenced and junction tables.
     * @param joinEntityPropName the name of the property with the {@code @JoinedBy} annotation, must not be {@code null}.
     * @return the JoinInfo for the specified property, never {@code null}.
     * @throws IllegalArgumentException if any argument is {@code null}, no {@code @JoinedBy} join property is found with the given name on the entity,
     *                                  or if a {@code @JoinedBy}-annotated property on {@code entityClass} is misconfigured
     *                                  (surfaced while building the underlying join-info map).
     *
     * @see JoinedBy
     * @see #getEntityJoinInfo(Class, Class, String)
     */
    public static JoinInfo getPropJoinInfo(final Class<?> daoClass, final Class<?> entityClass, final String tableName, final String joinEntityPropName)
            throws IllegalArgumentException {
        N.checkArgNotNull(daoClass, cs.daoClass);
        N.checkArgNotNull(entityClass, cs.entityClass);
        N.checkArgNotNull(tableName, cs.tableName);
        N.checkArgNotNull(joinEntityPropName, cs.joinEntityPropName);

        final JoinInfo joinInfo = getEntityJoinInfo(daoClass, entityClass, tableName).get(joinEntityPropName);

        if (joinInfo == null) {
            throw new IllegalArgumentException(
                    "No join entity property found by name: \"" + joinEntityPropName + "\" in class: " + ClassUtil.getCanonicalClassName(entityClass));
        }

        return joinInfo;
    }

    /**
     * Retrieves all property names in an entity that join to a specific entity type.
     * This method finds all properties annotated with {@code @JoinedBy} that reference
     * the specified entity class.
     *
     * <p>This is useful when you need to discover all relationships between two entity types,
     * especially when there might be multiple join properties pointing to the same entity class.</p>
     *
     * <p>The result shares the {@link ClassValue}-backed metadata cache described by
     * {@link #getEntityJoinInfo(Class, Class, String)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Find all properties in Employee that join to Project
     * List<String> projectJoinProps = JoinInfo.getJoinEntityPropNamesByType(
     *     EmployeeDao.class,
     *     Employee.class,
     *     "employees",
     *     Project.class
     * );
     *
     * // Result might be: ["projects", "archivedProjects"]
     * for (String propName : projectJoinProps) {
     *     System.out.println("Found join property: " + propName);
     *
     *     // Load each join property separately
     *     JoinInfo joinInfo = JoinInfo.getPropJoinInfo(
     *         EmployeeDao.class, Employee.class, "employees", propName);
     *     // ... use joinInfo
     * }
     *
     * // Check if entity has any joins to a specific type
     * if (!projectJoinProps.isEmpty()) {
     *     System.out.println("Employee has " + projectJoinProps.size() +
     *                        " relationship(s) with Project");
     * }
     * }</pre>
     *
     * @param daoClass the DAO class associated with the entity, must not be {@code null}.
     * @param entityClass the entity class to search for join properties, must not be {@code null}.
     * @param tableName the database table name for the entity, must not be {@code null}; it does not affect the result, as the join SQL
     *                  names only the referenced and junction tables.
     * @param joinPropEntityClass the class of the joined entity to search for, must not be {@code null}.
     * @return an unmodifiable list of property names that join to the specified entity class, never {@code null}, empty if none found.
     * @throws IllegalArgumentException if any argument is {@code null}, or a {@code @JoinedBy}-annotated property on {@code entityClass} is misconfigured
     *                                  (surfaced while building the underlying join-info map).
     *
     * @see JoinedBy
     * @see #getEntityJoinInfo(Class, Class, String)
     */
    public static List<String> getJoinEntityPropNamesByType(final Class<?> daoClass, final Class<?> entityClass, final String tableName,
            final Class<?> joinPropEntityClass) throws IllegalArgumentException {
        N.checkArgNotNull(daoClass, cs.daoClass);
        N.checkArgNotNull(entityClass, cs.entityClass);
        N.checkArgNotNull(tableName, cs.tableName);
        N.checkArgNotNull(joinPropEntityClass, cs.joinPropEntityClass);

        return joinMetadata(daoClass, entityClass, tableName).propertiesByType().getOrDefault(joinPropEntityClass, N.emptyList());
    }

    // Generated templates use doubled delimiters in quoted names. The general SQL tokenizer also
    // accepts backslash escapes, so a name ending in a backslash could hide the following WHERE.
    // Mask only for scanning and keep every offset into the original statement.
    private static int templateTokenIndex(final String sql, final String token) {
        return SqlParser.indexOfToken(sql.replace('\\', '_'), token);
    }

    private static List<String> templateTokens(final String sql) {
        final SqlParser.TokenCursor cursor = SqlParser.cursor(sql.replace('\\', '_'));
        final List<String> tokens = new ArrayList<>();
        while (cursor.next()) {
            tokens.add(sql.substring(cursor.startIndex(), cursor.endIndex()));
        }
        return tokens;
    }

    // Generated join templates have one outer SELECT or DELETE and no subqueries at this point.
    // Locate the space before the keyword without treating a quoted identifier as a clause.
    private static int clauseOffset(final String sql, final String keyword) {
        final int index = templateTokenIndex(sql, keyword);
        return index > 0 ? index - 1 : -1;
    }

    /**
     * Starts the default SELECT of the referenced entity, with its {@code @Table} alias if it declares one.
     *
     * <p>The query builder leaves out sub-entity properties, but a {@code Map}-valued {@code @JoinedBy} property of the
     * referenced entity looks like a persistable column to it. {@code selectFrom(Class)} would then select a column
     * that does not exist, so such an entity is selected by its mapped column properties, as its own DAO selects it.</p>
     */
    private SqlBuilder selectReferenced(final Dsl dsl) {
        final Collection<String> mapped = JdbcUtil.getSelectPropNames(referencedEntityClass);

        // The mapped columns are the builder's own default selection without the @JoinedBy properties left in it.
        return mapped.size() == QueryUtil.selectPropNames(referencedEntityClass, false, null).size() ? dsl.selectFrom(referencedEntityClass)
                : dsl.select(mapped).from(referencedEntityClass);
    }

    /** Appends the single referenced key's {@code IN} list with {@code batchSize} placeholders and builds the statement. */
    private SP keyIn(final SqlBuilder sb, final int batchSize) {
        // Use structured Filters.in rather than Filters.expr so property names matching SQL keywords (e.g. offset, limit, on)
        // or containing non-ASCII/'$' characters resolve directly to their mapped column name.
        final SP single = sb.where(Filters.in(referencedPropInfos[0].name, List.of(1))).build();
        if (batchSize == 1) {
            return single;
        }
        final String[] parts = aroundPlaceholder(single.query());
        return new SP(Strings.repeat("?", batchSize, ", ", parts[0], parts[1]), single.parameters());
    }

    // Splits a composite direct WHERE clause after the placeholderCount-th '?' token and its closing ')' group
    // delimiters so trailing dialect clauses (such as RETURNING ...) are appended once rather than per OR branch.
    private static String[] splitPredicateAndSuffix(final String sql, final int predicateStart, final int placeholderCount) {
        final SqlParser.TokenCursor cursor = SqlParser.cursor(sql.replace('\\', '_'));
        int remaining = placeholderCount;
        int depth = 0;
        int end = -1;
        while (cursor.next()) {
            final int start = cursor.startIndex();
            if (start < predicateStart) {
                continue;
            }
            final int tokenEnd = cursor.endIndex();
            final char first = sql.charAt(start);
            final boolean singleChar = tokenEnd - start == 1;
            if (singleChar && first == '(') {
                depth++;
            } else if (singleChar && first == ')') {
                if (depth > 0) {
                    depth--;
                }
                if (remaining == 0) {
                    end = tokenEnd;
                    if (depth == 0) {
                        return new String[] { "(" + sql.substring(predicateStart, end) + ")", sql.substring(end) };
                    }
                }
            } else if (remaining > 0) {
                if (singleChar && first == '?' && --remaining == 0) {
                    end = tokenEnd;
                    if (depth == 0) {
                        return new String[] { "(" + sql.substring(predicateStart, end) + ")", sql.substring(end) };
                    }
                }
            } else if (!Strings.isBlank(sql.substring(start, tokenEnd))) {
                break;
            }
        }
        final int split = end >= 0 ? end : sql.length();
        return new String[] { "(" + sql.substring(predicateStart, split) + ")", sql.substring(split) };
    }

    private static String syntheticTargetAlias(final String middleTableQualifier, final String leftTableQualifier, final String links) {
        final String matches = links + "_keys";
        for (int suffix = 0;; suffix++) {
            final String candidate = suffix == 0 ? "join_target" : "join_target_" + suffix;
            if (!containsIgnoreCase(middleTableQualifier, candidate) && !containsIgnoreCase(leftTableQualifier, candidate)
                    && !containsIgnoreCase(links, candidate) && !containsIgnoreCase(matches, candidate)) {
                return candidate;
            }
        }
    }

    private static boolean containsIgnoreCase(final String text, final String token) {
        return text.toLowerCase(Locale.ROOT).contains(token);
    }

    // Splits a template rendered with a one-element IN list around its placeholder. The first placeholder
    // token is the generated one: a quoted identifier containing '?' is a single token of its own.
    private static String[] aroundPlaceholder(final String sql) {
        final int index = templateTokenIndex(sql, "?");
        N.checkState(index >= 0, "SQL does not contain the expected IN placeholder: %s", sql);
        return new String[] { sql.substring(0, index), sql.substring(index + 1) };
    }

    private static String withJunctionQuery(final String sql, final String placeholders, final String subquery) {
        // Replace only the generated IN parameters. A quoted table or column can itself contain "?, ?, ?".
        final int index = templateTokenIndex(sql, "?");
        N.checkState(sql.startsWith(placeholders, index), "SQL WHERE clause does not contain expected IN placeholders '%s': %s", placeholders, sql);
        return sql.substring(0, index) + subquery + sql.substring(index + placeholders.length());
    }

    /**
     * Returns the index of the first token in {@code tokens} that case-insensitively equals
     * {@code keyword}. Used to anchor token extraction on SQL keywords rather than fixed positions,
     * so that conditionally-emitted clauses (e.g. {@code AS "alias"}) don't shift other tokens out
     * from under hard-coded indices.
     */
    private static int indexOfKeyword(final List<String> tokens, final String keyword) {
        for (int i = 0, n = tokens.size(); i < n; i++) {
            if (keyword.equalsIgnoreCase(tokens.get(i))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Returns the first non-blank SQL reference in {@code tokens} after position {@code afterIndex}.
     * Consecutive dot-separated tokens are joined so a generated reference such as
     * {@code ur.role_id} is not truncated to {@code ur}. Returns {@code null} if
     * {@code afterIndex < 0} or no reference follows it.
     */
    private static String nextNonBlankToken(final List<String> tokens, final int afterIndex) {
        if (afterIndex < 0) {
            return null;
        }

        int index = afterIndex + 1;

        while (index < tokens.size() && Strings.isBlank(tokens.get(index))) {
            index++;
        }

        if (index >= tokens.size()) {
            return null;
        }

        final StringBuilder result = new StringBuilder(tokens.get(index++));

        while (index < tokens.size()) {
            while (index < tokens.size() && Strings.isBlank(tokens.get(index))) {
                index++;
            }

            if (index >= tokens.size() || !tokens.get(index).startsWith(".")) {
                break;
            }

            // After a quoted alias the cursor can return ".column" as one token.
            final String suffix = tokens.get(index++);
            result.append(suffix);
            if (suffix.length() > 1) {
                continue;
            }

            while (index < tokens.size() && Strings.isBlank(tokens.get(index))) {
                index++;
            }

            if (index >= tokens.size()) {
                break;
            }

            result.append(tokens.get(index++));
        }

        return result.toString();
    }

    /**
     * Returns the qualifier of a dot-qualified SQL reference.
     *
     * @param reference the SQL reference
     * @return the text before the last dot, or {@code null} for an unqualified reference
     */
    private static String qualifierOf(final String reference) {
        final int dotIndex = lastQualifierSeparator(reference);

        return dotIndex < 0 ? null : reference.substring(0, dotIndex);
    }

    // Preserve the original delimiters for the generated ON clause. Decoding first would make
    // an embedded dot in j."owner.id" indistinguishable from the separator after the alias.
    private static int lastQualifierSeparator(final String reference) {
        if (reference.indexOf('.') < 0) {
            return -1;
        }
        int last = -1;
        for (int i = 0, len = reference.length(); i < len; i++) {
            final char ch = reference.charAt(i);
            if (ch == '.') {
                last = i;
            } else if (ch == '"' || ch == '`' || ch == '[') {
                i = JdbcCodeGenerationUtil.findSqlQuoteEnd(reference, i, JdbcCodeGenerationUtil.StringEscapes.STANDARD);
                N.checkState(i >= 0, "Unclosed delimiter in generated SQL reference: %s", reference);
            }
        }
        return last;
    }

    /**
     * Returns the table alias when one is present, otherwise the last identifier in a qualified table name.
     *
     * @param tableReference the generated {@code FROM} table reference
     * @return the last identifier or alias usable as a column qualifier
     */
    private static String lastIdentifier(final String tableReference) {
        final List<String> tokens = templateTokens(tableReference);

        for (int i = tokens.size() - 1; i >= 0; i--) {
            final String token = tokens.get(i);

            if (!Strings.isBlank(token) && !".".equals(token)) {
                return token.substring(lastQualifierSeparator(token) + 1);
            }
        }

        return tableReference;
    }

    /**
     * Qualifies an SQL reference unless it is already qualified.
     *
     * @param qualifier the table name or alias
     * @param reference the column reference
     * @return the qualified reference
     */
    private static String qualify(final String qualifier, final String reference) {
        return lastQualifierSeparator(reference) < 0 ? qualifier + "." + reference : reference;
    }

    /** Resolves join columns exactly as for a partial selection on the source DAO. */
    private String partialSelect(final Dsl dsl, final Collection<String> names, final String tableAlias, final Function<SqlBuilder, SP> finish) {
        final Collection<String> selected = withMissingProps(referencedBeanInfo, names, referencedPropInfos);
        return MappedSelect
                .build(dsl, referencedBeanInfo, selected,
                        sb -> tableAlias == null ? sb.from(referencedEntityClass) : sb.from(referencedEntityClass, tableAlias), finish)
                .query();
    }

    private static boolean containsProp(final BeanInfo beanInfo, final Collection<String> selectPropNames, final PropInfo targetProp) {
        return selectPropNames.contains(targetProp.name) || N.anyMatch(selectPropNames, name -> DaoUtil.selectedProperty(beanInfo, name) == targetProp);
    }

    /**
     * Returns {@code selectPropNames} itself when it already selects every one of {@code targetProps} (under any spelling
     * {@link #containsProp(ParserUtil.BeanInfo, Collection, PropInfo)} accepts); otherwise a new collection with the canonical
     * names of only the missing {@code targetProps}, followed by {@code selectPropNames}.
     */
    private static Collection<String> withMissingProps(final ParserUtil.BeanInfo beanInfo, final Collection<String> selectPropNames,
            final PropInfo[] targetProps) {
        List<String> result = null;

        for (final PropInfo targetProp : targetProps) {
            // WHY: add only the keys no selected name covers. Adding every canonical key name whenever one was missing
            // selected a key the caller had named under its column spelling ("a_id" for aId) a second time, under
            // another alias, because the set de-duplicates spellings, not columns.
            if (!containsProp(beanInfo, selectPropNames, targetProp)) {
                if (result == null) {
                    result = new ArrayList<>(targetProps.length + selectPropNames.size());
                }

                // Use a List rather than a Set so caller-supplied duplicates in selectPropNames are preserved verbatim.
                if (!result.contains(targetProp.name)) {
                    result.add(targetProp.name);
                }
            }
        }

        if (result == null) {
            return selectPropNames;
        }

        result.addAll(selectPropNames);

        return result;
    }
}
