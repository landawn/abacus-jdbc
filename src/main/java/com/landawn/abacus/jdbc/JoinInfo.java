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
import java.util.ArrayDeque;
import java.util.ArrayList;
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
import java.util.concurrent.ConcurrentHashMap;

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
 * <p>DAO batch reads can check ambiguous keys with an additional query per distinct key.
 * They also check unmatched text and temporal keys in groups, splitting a group only when a row matches.
 * Use consistent spellings for non-unique text keys. If a collation equates two spellings that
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
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Entity with one-to-many join annotation
 * @Table("employees")
 * class Employee {
 *     @Id
 *     private Long employeeId;
 *
 *     @JoinedBy("employeeId")
 *     private List<Project> projects;
 * }
 *
 * // Entity with many-to-many join annotation
 * @Table("employees")
 * class EmployeeWithProjectLinks {
 *     @Id
 *     private Long employeeId;
 *
 *     @JoinedBy("employeeId = EmployeeProject.employeeId, EmployeeProject.projectId = projectId")
 *     private List<Project> projects;
 * }
 *
 * // Get join info and load related entities (one-to-many).
 * // Direct joins accept a collection of related entities. For many-to-many joins, pass a map
 * // grouped by owner key from the junction table or use the DAO to load the relationship.
 * JoinInfo joinInfo = JoinInfo.getPropJoinInfo(EmployeeDao.class, Employee.class,
 *                                               "employees", "projects");
 * List<Employee> employees = employeeDao.list(Filters.in("employeeId", employeeIds));
 * List<Project> projects = projectDao.list(Filters.in("employeeId", employeeIds));
 * joinInfo.setJoinPropEntities(employees, projects);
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
     * The database table name of the source entity.
     */
    final String tableName;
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
    /**
     * Whether a key needs a different equality policy for grouping than its default Java equality.
     */
    private final boolean normalizeJoinKeys;
    /** SQL can compare different keys as equal, for example when binding timestamps in different time zones. */
    private final boolean verifyKeyAliases;

    /** Collation or reduced time precision can also make keys with different local comparison hints match. */
    private final boolean checkUnmatchedKeys;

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
     *   <li>Validates nonempty join column pairs, rejects missing sides or repeated {@code =} separators, and checks type compatibility</li>
     *   <li>For many-to-many joins, verifies the intermediate entity class exists and is properly configured; it is
     *       resolved in the entity's package through the entity class's own class loader</li>
     * </ul>
     *
     * <p>This constructor is package-private and intended for internal use. Application code should
     * obtain {@code JoinInfo} instances through {@link #getEntityJoinInfo(Class, Class, String)} or
     * {@link #getPropJoinInfo(Class, Class, String, String)}.</p>
     *
     * @param entityClass the entity class containing the join property, must not be {@code null}.
     * @param tableName the database table name for the entity, must not be {@code null}.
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
        this.tableName = tableName;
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

        referencedEntityType = joinPropInfo.type.isMap() ? joinPropInfo.type.parameterTypes().get(1)
                : (joinPropInfo.type.isCollection() ? joinPropInfo.type.elementType() : joinPropInfo.type);

        if (!referencedEntityType.isBean()) {
            throw new IllegalArgumentException(
                    "Property '" + joinPropInfo.name + "' in class: " + ClassUtil.getCanonicalClassName(entityClass) + " is not an entity type");
        }

        referencedEntityClass = referencedEntityType.javaType();
        referencedBeanInfo = ParserUtil.getBeanInfo(referencedEntityClass);

        final JoinedBy joinedByAnno = joinPropInfo.getAnnotation(JoinedBy.class);
        final String joinByVal = Strings.join(joinedByAnno.value(), ", ");

        if (Strings.isBlank(joinByVal)) {
            throw new IllegalArgumentException("Invalid value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name + "' in class: "
                    + ClassUtil.getCanonicalClassName(entityClass));
        }

        final String[] joinColumnPairs = Strings.splitPreserveAllTokens(joinByVal, ',', true);

        // Preserve empty tokens for validation: omitting them would silently reinterpret "id="
        // as the shorthand "id", or accept "id==userId" as a valid equality.
        for (final String joinColumnPair : joinColumnPairs) {
            final String[] columns = Strings.splitPreserveAllTokens(joinColumnPair, '=', true);

            if (columns.length == 0 || columns.length > 2 || N.anyMatch(columns, it -> Strings.isBlank(it) || it.startsWith(".") || it.endsWith("."))) {
                throw new IllegalArgumentException("Invalid value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                        + "' in class: " + ClassUtil.getCanonicalClassName(entityClass)
                        + ". Each join must be a property name or two nonempty property names separated by one '='");
            }
        }

        isManyToManyJoin = Stream.of(joinColumnPairs)
                .flatMapArray(it -> Strings.split(it, '=', true))
                .filter(it -> it.indexOf('.') > 0) //NOSONAR
                .map(it -> it.substring(0, it.indexOf('.')).trim())
                .anyMatch(it -> !(it.equalsIgnoreCase(entityInfo.simpleClassName) || it.equalsIgnoreCase(referencedBeanInfo.simpleClassName)));

        // Many to many joined by third table
        if (isManyToManyJoin) {
            if (joinColumnPairs.length != 2) {
                throw new IllegalArgumentException("Invalid value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                        + "' in class: " + ClassUtil.getCanonicalClassName(entityClass)
                        + ". The format for many-many join should be: employeeId = EmployeeProject.employeeId, EmployeeProject.projectId=projectId");
            }

            srcPropInfos = new PropInfo[1];
            referencedPropInfos = new PropInfo[1];

            final String[] left = Strings.split(joinColumnPairs[0], '=', true);
            final String[] right = Strings.split(joinColumnPairs[1], '=', true);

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

            final int dotIndexInLeft1 = left[1].indexOf('.');

            if (dotIndexInLeft1 < 0) {
                throw new IllegalArgumentException("Invalid value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                        + "' in class: " + ClassUtil.getCanonicalClassName(entityClass) + ". Expected dot notation format in: '" + left[1] + "'");
            }

            final String middleEntity = left[1].substring(0, dotIndexInLeft1).trim();
            final String leftMiddlePropName = left[1].substring(dotIndexInLeft1 + 1).trim();
            final int dotIndexInRight0 = right[0].indexOf('.');
            final String rightMiddlePropName = dotIndexInRight0 < 0 ? "" : right[0].substring(dotIndexInRight0 + 1).trim();

            if (Strings.isEmpty(middleEntity) || Strings.isEmpty(leftMiddlePropName) || Strings.isEmpty(rightMiddlePropName)
                    || left[1].indexOf('.', dotIndexInLeft1 + 1) >= 0 || right[0].indexOf('.', dotIndexInRight0 + 1) >= 0
                    || !middleEntity.equals(right[0].substring(0, dotIndexInRight0).trim())) {
                throw new IllegalArgumentException("Invalid value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                        + "' in class: " + ClassUtil.getCanonicalClassName(entityClass)
                        + ". The format for many-many join should be: employeeId = EmployeeProject.employeeId, EmployeeProject.projectId=projectId");
            }

            final String entityPackageName = ClassUtil.getPackageName(entityClass);
            final String middleEntityClassName = Strings.isEmpty(entityPackageName) ? middleEntity : entityPackageName + "." + middleEntity;
            final Class<?> middleEntityClass;

            // The intermediate class lives in the entity's package, so it is resolved through the entity's class loader.
            // ClassUtil.forName used abacus-common's loader, which cannot see application classes when the library is
            // deployed in a parent class loader (e.g. a server's shared library), and caches the class by name in a
            // static pool. Loading does not initialize it, but parsing its bean metadata below instantiates it, which runs
            // its initializers. Only a missing class is reported as not found; any other loading failure (e.g. a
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

            final Jdbc.BiParametersSetter<PreparedStatement, Object> paramSetter = (stmt, entity) -> Jdbc.setTypedParameter(stmt, 1, srcPropInfos[0].dbType,
                    getJoinPropValue(srcPropInfos[0], entity));

            final Jdbc.BiParametersSetter<PreparedStatement, Collection<?>> batchParaSetter = (stmt, entities) -> {
                N.checkArgNotNull(entities, cs.entities);

                int index = 1;

                for (final Object entity : entities) {
                    Jdbc.setTypedParameter(stmt, index++, srcPropInfos[0].dbType, getJoinPropValue(srcPropInfos[0], entity));
                }
            };

            planBuilder = dsl -> {
                final String middleSelectSql = dsl.select(middleSelectPropNames).from(middleEntityClass).where(middleEntityCond).build().query();
                final String leftSelectSql = dsl.selectFrom(referencedEntityClass).where(cond).build().query();

                final int whereIndex = leftSelectSql.lastIndexOf(" WHERE ");
                N.checkState(whereIndex >= 0, "SQL query does not contain ' WHERE ' clause: %s", leftSelectSql);
                final String middleSelectSqlWhereIn = leftSelectSql.substring(whereIndex).replace(inCondToReplace, middleSelectSql);
                final String selectSql = leftSelectSql.substring(0, whereIndex) + middleSelectSqlWhereIn;

                final Function<Collection<String>, String> sqlBuilder = selectPropNames -> {
                    if (N.isEmpty(selectPropNames)) {
                        return selectSql;
                    }

                    return partialSelect(dsl, selectPropNames, null, sb -> sb.append(middleSelectSqlWhereIn).build());
                };

                final List<String> middleSelectWords = SqlParser.tokenize(middleSelectSql);
                // Anchor token extraction on SELECT/FROM/WHERE keywords rather than fixed offsets.
                // The pre-fix code used .get(2)/.get(10)/.get(14), which assumed every column slot
                // emits ` AS "alias"`. SqlBuilder omits AS when the column name already equals the
                // property name — true for PLC (LOWER_CAMEL_CASE) and for PSC props that are single
                // lowercase words like "id" or "code". When AS was omitted, the magic indices read
                // the wrong tokens; e.g., middleTableName resolved to "employeeId" instead of
                // "employeeProject", producing batch SQL that the driver rejected at runtime. Keep
                // dotted references and the exact FROM text as well: @Table aliases render columns as
                // alias.column and must remain attached to the physical table in the synthesized JOIN.
                final String middleSelectPropNameRaw = nextNonBlankToken(middleSelectWords, indexOfKeyword(middleSelectWords, "SELECT"));
                final String middleCondPropNameRaw = nextNonBlankToken(middleSelectWords, indexOfKeyword(middleSelectWords, "WHERE"));
                final int middleFromIndex = middleSelectSql.lastIndexOf(" FROM ");
                final int middleWhereIndex = middleSelectSql.lastIndexOf(" WHERE ");
                N.checkState(middleSelectPropNameRaw != null && middleCondPropNameRaw != null && middleFromIndex >= 0 && middleWhereIndex > middleFromIndex,
                        "Cannot locate SELECT/FROM/WHERE in middle SELECT SQL: %s", middleSelectSql);
                final String middleTableReference = middleSelectSql.substring(middleFromIndex + 6, middleWhereIndex).trim();
                final String middleTableQualifier = N.defaultIfNull(qualifierOf(middleCondPropNameRaw), lastIdentifier(middleTableReference));
                final String middleSelectPropName = qualify(middleTableQualifier, middleSelectPropNameRaw);
                final String middleCondPropName = qualify(middleTableQualifier, middleCondPropNameRaw);

                final int fromIndex = leftSelectSql.lastIndexOf(" FROM ");
                N.checkState(fromIndex >= 0, "Cannot locate FROM in left SELECT SQL: %s", leftSelectSql);
                final List<String> leftSelectLastWords = SqlParser.tokenize(leftSelectSql.substring(fromIndex + 6));
                // Keyword-anchored like the middle-SELECT extraction above (fixed offsets break when AS aliases shift token positions).
                final String leftCondPropNameRaw = nextNonBlankToken(leftSelectLastWords, indexOfKeyword(leftSelectLastWords, "WHERE"));
                final int leftWhereIndex = leftSelectSql.lastIndexOf(" WHERE ");
                N.checkState(leftCondPropNameRaw != null && leftWhereIndex > fromIndex, "Cannot locate WHERE in left SELECT SQL: %s", leftSelectSql);
                final String leftTableReference = leftSelectSql.substring(fromIndex + 6, leftWhereIndex).trim();
                final String leftTableQualifier = N.defaultIfNull(qualifierOf(leftCondPropNameRaw), lastIdentifier(leftTableReference));
                final String leftCondPropName = qualify(leftTableQualifier, leftCondPropNameRaw);

                // A single-owner IN subquery ignores repeated junction links. Never apply DISTINCT to
                // the outer projection, as different items can have the same selected values.
                final String links = leftTableQualifier.toLowerCase(Locale.ROOT).contains("join_links") ? "join_pairs" : "join_links";
                final String pairColumns = middleCondPropName.equals(middleSelectPropName) ? middleCondPropName
                        : middleCondPropName + ", " + middleSelectPropName;
                final String filteredPairs = pairColumns + " FROM " + middleTableReference + " WHERE " + middleCondPropName + " IN (";
                final String ownerColumn = middleCondPropName.substring(middleTableQualifier.length());
                final String linkOwner = links + ownerColumn;
                final String linkTarget = links + middleSelectPropName.substring(middleTableQualifier.length());
                final String joinPairs = " FROM " + leftTableReference + " INNER JOIN (SELECT DISTINCT ";
                final String pairCondition = ")) " + links + " ON " + leftCondPropName + " = " + linkTarget;
                final String batchJoin;
                final String batchJoinOn;
                final Class<?> targetType = ClassUtil.wrap(referencedPropInfos[0].clazz);

                if (CharSequence.class.isAssignableFrom(targetType) || targetType == Character.class) {
                    // Different junction values can select the same text key, e.g. VARCHAR links 'abc'
                    // and 'ABC' to a case-insensitive column. Deduplicate (owner, stored target key)
                    // after comparing the columns. The innermost SELECT keeps table aliases independent.
                    final String matches = links + "_keys";
                    final String targetAlias = ownerColumn.toLowerCase(Locale.ROOT).contains("target_key") ? "item_key" : "target_key";
                    batchJoin = ", " + matches + ownerColumn + joinPairs + linkOwner + ", " + leftCondPropName + " AS " + targetAlias + " FROM "
                            + leftTableReference + " INNER JOIN (SELECT " + filteredPairs;
                    batchJoinOn = pairCondition + ") " + matches + " ON " + leftCondPropName + " = " + matches + "." + targetAlias;
                } else {
                    // With a numeric target the junction pairs suffice and the target table is read only once.
                    batchJoin = ", " + linkOwner + joinPairs + filteredPairs;
                    batchJoinOn = pairCondition;
                }

                final Collection<String> defaultSelectPropNames = JdbcUtil.getSelectPropNames(referencedEntityClass);

                // Always qualify the referenced entity's columns in case their names overlap the junction keys.
                final String leftSelectSqlForBatch = dsl.select(defaultSelectPropNames).from(referencedEntityClass, leftTableQualifier).build().query();

                final int fromIndexInBatch = leftSelectSqlForBatch.lastIndexOf(" FROM ");
                N.checkState(fromIndexInBatch >= 0, "SQL query does not contain ' FROM ' clause: %s", leftSelectSqlForBatch);
                final int fromLength = leftSelectSqlForBatch.length() - fromIndexInBatch;

                final String batchSelectAllLeftSql = leftSelectSqlForBatch.substring(0, fromIndexInBatch) + batchJoin;

                final BiFunction<Collection<String>, Integer, String> batchSqlBuilder = (selectPropNames, batchSize) -> {
                    N.checkArgNotNull(batchSize, cs.batchSize);
                    N.checkArgPositive(batchSize, cs.batchSize);

                    final String prefix;
                    if (N.isEmpty(selectPropNames)) {
                        prefix = batchSelectAllLeftSql;
                    } else {
                        final String query = partialSelect(dsl, selectPropNames, leftTableQualifier, SqlBuilder::build);
                        prefix = query.substring(0, query.length() - fromLength) + batchJoin;
                    }

                    return Strings.repeat("?", batchSize, ", ", prefix, batchJoinOn);
                };

                // middleSelectSqlWhereIn inherits the SELECT's table alias (e.g. "ar.role_id") when the referenced
                // entity declares @Table(alias = ...); that alias is unbound in a DELETE statement, so the delete
                // uses an unqualified WHERE fragment built from DELETE ... WHERE.
                final String deleteSql = dsl.deleteFrom(referencedEntityClass).where(cond).build().query().replace(inCondToReplace, middleSelectSql);
                final String batchDeleteSqlHeader = deleteSql.replace(" = ?)", " IN (");

                final IntFunction<String> batchDeleteSqlBuilder = batchSize -> {
                    N.checkArgPositive(batchSize, cs.batchSize);

                    if (batchSize == 1) {
                        return deleteSql;
                    } else {
                        return Strings.repeat("?", batchSize, ", ", batchDeleteSqlHeader, "))");
                    }
                };

                // Junction-table cleanup belongs to the database (ON DELETE CASCADE). Keep the second tuple slot for API compatibility.
                return new SqlPlans(Tuple.of(sqlBuilder, paramSetter), Tuple.of(batchSqlBuilder, batchParaSetter), Tuple.of(deleteSql, null, paramSetter),
                        Tuple.of(batchDeleteSqlBuilder, null, batchParaSetter));
            };

            srcEntityKeyExtractor = entity -> getJoinPropValue(srcPropInfos[0], entity);
            referencedEntityKeyExtractor = referencedPropInfos[0]::getPropValue;
        } else {
            srcPropInfos = new PropInfo[joinColumnPairs.length];
            referencedPropInfos = new PropInfo[joinColumnPairs.length];

            final List<Condition> conds = new ArrayList<>(joinColumnPairs.length);

            for (int i = 0, len = joinColumnPairs.length; i < len; i++) {
                final String[] columnPair = Strings.split(joinColumnPairs[i], '=', true);

                if (columnPair.length > 2) {
                    throw new IllegalArgumentException("Invalid value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                            + "' in class: " + ClassUtil.getCanonicalClassName(entityClass));
                }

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

                if (!ClassUtil.wrap(srcPropInfos[i].clazz).equals(ClassUtil.wrap(referencedPropInfos[i].clazz))) {
                    throw new IllegalArgumentException("Invalid JoinedBy value: " + joinByVal + " for annotation @JoinedBy on property '" + joinPropInfo.name
                            + "' in the class: " + ClassUtil.getCanonicalClassName(entityClass) + ". The types of source property and referenced do not match: "
                            + Stream.of(srcPropInfos[i].clazz, referencedPropInfos[i].clazz).map(ClassUtil::getSimpleClassName).toList());
                }

                conds.add(Filters.eq(referencedPropInfos[i].name));
            }

            final Condition cond = joinColumnPairs.length == 1 ? conds.get(0) : Filters.and(conds);

            final Jdbc.BiParametersSetter<PreparedStatement, Object> paramSetter = srcPropInfos.length == 1
                    ? (stmt, entity) -> Jdbc.setTypedParameter(stmt, 1, srcPropInfos[0].dbType, getJoinPropValue(srcPropInfos[0], entity))
                    : (srcPropInfos.length == 2 ? (stmt, entity) -> {
                        Jdbc.setTypedParameter(stmt, 1, srcPropInfos[0].dbType, getJoinPropValue(srcPropInfos[0], entity));
                        Jdbc.setTypedParameter(stmt, 2, srcPropInfos[1].dbType, getJoinPropValue(srcPropInfos[1], entity));
                    } : (stmt, entity) -> {
                        for (int i = 0, len = srcPropInfos.length; i < len; i++) {
                            Jdbc.setTypedParameter(stmt, i + 1, srcPropInfos[i].dbType, getJoinPropValue(srcPropInfos[i], entity));
                        }
                    });

            final Jdbc.BiParametersSetter<PreparedStatement, Collection<?>> batchParaSetter = srcPropInfos.length == 1 ? (stmt, entities) -> {
                N.checkArgNotNull(entities, cs.entities);

                int index = 1;

                for (final Object entity : entities) {
                    Jdbc.setTypedParameter(stmt, index++, srcPropInfos[0].dbType, getJoinPropValue(srcPropInfos[0], entity));
                }
            } : (srcPropInfos.length == 2 ? (stmt, entities) -> {
                N.checkArgNotNull(entities, cs.entities);

                int index = 1;

                for (final Object entity : entities) {
                    Jdbc.setTypedParameter(stmt, index++, srcPropInfos[0].dbType, getJoinPropValue(srcPropInfos[0], entity));
                    Jdbc.setTypedParameter(stmt, index++, srcPropInfos[1].dbType, getJoinPropValue(srcPropInfos[1], entity));
                }
            } : (stmt, entities) -> {
                N.checkArgNotNull(entities, cs.entities);

                int index = 1;

                for (final Object entity : entities) {
                    for (final PropInfo element : srcPropInfos) {
                        Jdbc.setTypedParameter(stmt, index++, element.dbType, getJoinPropValue(element, entity));
                    }
                }
            });

            planBuilder = dsl -> {
                final String selectSql = dsl.selectFrom(referencedEntityClass).where(cond).build().query();
                final String deleteSql = dsl.deleteFrom(referencedEntityClass).where(cond).build().query();

                final Function<Collection<String>, String> sqlBuilder = selectPropNames -> {
                    if (N.isEmpty(selectPropNames)) {
                        return selectSql;
                    } else {
                        // WHY the missing join keys are added here too, as in the batch plan and the many-to-many plans: a
                        // partial selection left the referenced join key (order.userId) null on the join entities loaded for
                        // ONE source entity, while the same selection loaded for several source entities filled it, so the
                        // shape of the loaded entities depended on how many sources (still) needed loading.
                        return partialSelect(dsl, selectPropNames, null, sb -> sb.where(cond).build());
                    }
                };

                final int selectWhereIdx = selectSql.lastIndexOf(" WHERE ");
                final int deleteWhereIdx = deleteSql.lastIndexOf(" WHERE ");
                N.checkState(selectWhereIdx >= 0 && deleteWhereIdx >= 0, "SQL query does not contain ' WHERE ' clause: %s / %s", selectSql, deleteSql);
                final String selectSingleCond = "(" + selectSql.substring(selectWhereIdx + 7) + ")";
                final String deleteSingleCond = "(" + deleteSql.substring(deleteWhereIdx + 7) + ")";

                final String selectBaseSql = selectSql.substring(0, selectWhereIdx);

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
                        return Strings.repeat(selectSingleCond, batchSize, " OR ", prefix + " WHERE (", ")");
                    }

                    final Function<SqlBuilder, SP> whereIn = sb -> sb.append(Filters.expr(referencedPropInfos[0].name))
                            .append(Strings.repeat("?", batchSize, ", ", " IN (", ")"))
                            .build();
                    return N.isEmpty(selectPropNames) ? whereIn.apply(dsl.selectFrom(referencedEntityClass)).query()
                            : partialSelect(dsl, selectPropNames, null, whereIn);
                };

                final String deleteBaseSql = deleteSql.substring(0, deleteWhereIdx);
                final IntFunction<String> batchDeleteSqlBuilder = batchSize -> {
                    N.checkArgPositive(batchSize, cs.batchSize);

                    if (batchSize == 1) {
                        return deleteSql;
                    } else if (referencedPropInfos.length == 1) {
                        return dsl.deleteFrom(referencedEntityClass)
                                .append(Filters.expr(referencedPropInfos[0].name))
                                .append(Strings.repeat("?", batchSize, ", ", " IN (", ")"))
                                .build()
                                .query();
                    } else {
                        return Strings.repeat(deleteSingleCond, batchSize, " OR ", deleteBaseSql + " WHERE (", ")");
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

        sourcePropNames = Collections.unmodifiableList(Stream.of(srcPropInfos).map(propInfo -> propInfo.name).toList());
        normalizeJoinKeys = Stream.of(srcPropInfos)
                .anyMatch(propInfo -> propInfo.clazz.isArray() || BigDecimal.class.isAssignableFrom(propInfo.clazz)
                        || DaoUtil.hasIdentityKeyType(propInfo.clazz));
        // Decimal scales are already handled by comparisonKey without an additional SQL lookup.
        verifyKeyAliases = Stream.of(srcPropInfos).anyMatch(p -> !BigDecimal.class.equals(p.clazz) && DaoUtil.mayHaveKeyAliases(p.clazz));
        checkUnmatchedKeys = Stream.of(srcPropInfos).anyMatch(p -> DaoUtil.mayMatchOutsideHint(p.clazz));
    }

    /**
     * Assigns one owner's association. A missing row yields an empty collection or map, or {@code null} for a scalar property.
     *
     * @param entity the owner whose join property receives the result
     * @param query the prepared query bound to this owner's key
     * @throws SQLException if reading the association fails
     * @throws IllegalArgumentException if a map entry would have more than one value for the same owner key
     */
    void loadSingle(final Object entity, final PreparedQuery query) throws SQLException {
        if (joinPropInfo.type.isCollection()) {
            final List<?> rows = query.list(referencedEntityClass);
            final Class<?> type = joinPropInfo.clazz;

            // These rows are private to this owner. Immutable list views can safely share them.
            joinPropInfo.setPropValue(entity,
                    type.isInstance(rows) || type == ImmutableList.class || type == ImmutableCollection.class ? Jdbc.finishCollectionRow(type, rows)
                            : copyJoinCollection(rows));
        } else if (joinPropInfo.type.isMap()) {
            final List<?> rows = query.list(referencedEntityClass);
            setJoinMap(entity, rows.size() == 1 ? srcEntityKeyExtractor.apply(entity) : null, rows);
        } else {
            joinPropInfo.setPropValue(entity, query.findFirst(referencedEntityClass).orElseNull());
        }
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

        final Map<Object, Object> map = N.newMap(joinPropInfo.clazz.asSubclass(Map.class), 1);
        if (!rows.isEmpty()) {
            map.put(joinKey, rows.getFirst());
        }
        // A generic target such as EnumMap needs the property's key type for conversion, even when empty.
        joinPropInfo.setPropValue(entity, Jdbc.finishMapRow(joinPropInfo.clazz, map));
    }

    /**
     * Groups rows as they are read and assigns the associations after the query completes.
     * Many-to-many queries must append the junction table's owner key after the entity columns.
     *
     * @param entities the owners whose join properties receive the grouped rows
     * @param query the prepared query bound to the batch of owner keys
     * @param queryForOwners prepares a query with the same projection for a subset of owners, using the single-owner plan for one owner
     * @throws SQLException if reading the associations fails
     */
    void loadBatch(final List<?> entities, final PreparedQuery query, final Throwables.Function<List<?>, PreparedQuery, SQLException> queryForOwners)
            throws SQLException {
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
        assignJoinPropEntities(entities, groups, ownerKeys);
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

        if (!verifyAll && ambiguous.isEmpty() && (!checkUnmatchedKeys || groups.size() == ownerKeys.length)) {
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
            if (joinPropInfo.type.isCollection() || joinPropInfo.type.isMap()) {
                groups.put(key, single.list(referencedEntityClass));
            } else {
                final Object first = single.findFirst(referencedEntityClass).orElseNull();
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
            groups.computeIfAbsent(comparisonKey(key), k -> new ArrayList<>(1)).add(row);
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
     *     plan = joinInfo.selectSqlPlan(PSC);
     *
     * // Build SQL with specific columns
     * String sql = plan._1.apply(Arrays.asList("id", "name", "description"));
     * }</pre>
     *
     * @param dsl the SQL builder DSL to use; must render parameterized SQL ({@link SqlPolicy#PARAMETERIZED_SQL}), such as
     *            {@link Dsl#PSC}, {@link Dsl#PAC}, or {@link Dsl#PLC}. Plans for any other such DSL (for example that of a
     *            DAO created with a custom {@link SqlDialect}) are built on first use. Each join caches up to
     *            {@value #MAX_CACHED_DIALECTS} dialects and evicts the oldest when full.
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
     * distinct owner and target key pairs. For text targets, the query compares the junction and
     * target columns before removing repeated links. Separate rows with equal projections are preserved.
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
     *     batchPlan = joinInfo.batchSelectSqlPlan(PSC);
     *
     * // Build SQL for batch of entities
     * List<Employee> employees = getEmployees();
     * String sql = batchPlan._1.apply(Arrays.asList("id", "name"), employees.size());
     * }</pre>
     *
     * @param dsl the SQL builder DSL to use; must render parameterized SQL ({@link SqlPolicy#PARAMETERIZED_SQL}), such as
     *            {@link Dsl#PSC}, {@link Dsl#PAC}, or {@link Dsl#PLC}. Plans for any other such DSL (for example that of a
     *            DAO created with a custom {@link SqlDialect}) are built on first use. Each join caches up to
     *            {@value #MAX_CACHED_DIALECTS} dialects and evicts the oldest when full.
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
     *     deletePlan = joinInfo.deleteSqlPlan(PSC);
     *
     * String deleteSql = deletePlan._1;             // Main delete SQL
     * String middleTableDeleteSql = deletePlan._2;  // Always null in current implementation
     * Jdbc.BiParametersSetter<PreparedStatement, Object> paramSetter = deletePlan._3;
     * }</pre>
     *
     * @param dsl the SQL builder DSL to use; must render parameterized SQL ({@link SqlPolicy#PARAMETERIZED_SQL}), such as
     *            {@link Dsl#PSC}, {@link Dsl#PAC}, or {@link Dsl#PLC}. Plans for any other such DSL (for example that of a
     *            DAO created with a custom {@link SqlDialect}) are built on first use. Each join caches up to
     *            {@value #MAX_CACHED_DIALECTS} dialects and evicts the oldest when full.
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
     *     batchDeletePlan = joinInfo.batchDeleteSqlPlan(PSC);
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
     *            {@value #MAX_CACHED_DIALECTS} dialects and evicts the oldest when full.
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
     * corresponding source entities. If the grouped value is assignable to the declared collection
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
     * List<Employee> employees = Arrays.asList(new Employee(1L), new Employee(2L));
     * List<Project> projects = Arrays.asList(new Project(1L), new Project(2L));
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

        // One entry per distinct join key, not per joined row: the keys that matter are bounded by the source entities,
        // so a one-to-many load of many rows for few sources does not allocate a table sized for every row.
        final Map<Object, List<Object>> groupedPropEntities = N.newHashMap(joinPropEntities == null ? 0 : Math.min(joinPropEntities.size(), entities.size()));

        if (joinPropEntities != null) {
            for (final Object propEntity : joinPropEntities) {
                N.checkArgNotNull(propEntity, "An element of 'joinPropEntities' cannot be null");
                addToGroup(groupedPropEntities, referencedEntityKeyExtractor.apply(propEntity), propEntity);
            }
        }

        assignJoinPropEntities(entities, groupedPropEntities, null);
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
     * matching groups are combined into fresh lists in the iteration order of {@code groupedPropEntities}.
     * A map-valued association retains the original source key.</p>
     *
     * <p>A source entity whose extracted join key is {@code null}, contains a {@code null} component in a
     * multi-column join, or has no corresponding entry in {@code groupedPropEntities} receives an empty collection or map,
     * or {@code null} for a single-entity property. Thus each invocation replaces stale association
     * values. The {@code entities} collection is iterated in its natural order and is not modified.
     * A grouped list assignable to a collection-typed join property is assigned as it is to the first source entity
     * matching its key; any further source entity with an equal key receives its own copy.</p>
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
     * List<Employee> employees = Arrays.asList(new Employee(1L), new Employee(2L));
     * Map<Object, List<Object>> projectsByEmployeeId = new HashMap<>();
     * projectsByEmployeeId.put(1L, Arrays.asList(new Project(1L)));
     * projectsByEmployeeId.put(2L, Arrays.asList(new Project(2L)));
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
        if (!entities.isEmpty()) {
            N.checkArgNotNull(groupedPropEntities, cs.groupedPropEntities);
        }

        assignJoinPropEntities(entities, normalizeJoinKeys && !entities.isEmpty() ? groupByContentKey(groupedPropEntities) : groupedPropEntities, null);
    }

    private boolean hasCompleteJoinKey(final Object joinKey) {
        // SQL '=' never matches NULL. A single property may itself hold a Tuple or List, so inspect only composite keys.
        return joinKey != null
                && (srcPropInfos.length == 1 || (joinKey instanceof final Tuple<?> tuple ? !tuple.anyNull() : !((List<?>) joinKey).contains(null)));
    }

    /**
     * Assigns the matched join entities to each source entity; see {@link #setJoinPropEntities(Collection, Map)}.
     *
     * @param entities the source entities to populate
     * @param propEntitiesByKey the join entities grouped by {@link #comparisonKey(Object)}. May be {@code null} only when {@code entities} is empty
     * @param ownerKeys the owner keys captured during SQL verification, or {@code null} to read them here
     */
    private void assignJoinPropEntities(final Collection<?> entities, final Map<Object, List<Object>> propEntitiesByKey, final Object[] ownerKeys)
            throws IllegalArgumentException, UnsupportedOperationException {
        if (entities.isEmpty()) {
            return;
        }

        final boolean isCollectionProp = joinPropInfo.type.isCollection();
        final boolean isMapProp = joinPropInfo.type.isMap();
        // Source entities with equal join keys (the same entity listed twice, or a join on a non-unique column) match one
        // group: only the first one is given the group's list itself, so that mutating one's collection leaves the others'.
        final Set<List<Object>> assignedGroups = isCollectionProp && entities.size() > 1 && !propEntitiesByKey.isEmpty()
                ? Collections.newSetFromMap(new IdentityHashMap<>(Math.min(entities.size(), propEntitiesByKey.size())))
                : null;

        int index = 0;
        for (final Object entity : entities) {
            final Object joinKey = ownerKeys == null ? srcEntityKeyExtractor.apply(entity) : ownerKeys[index++];
            // Immutable maps such as Map.of() also reject a null lookup key outright.
            final List<Object> matchedPropEntities = allowNullOrDefaultJoinKeys && !hasCompleteJoinKey(joinKey) ? null
                    : propEntitiesByKey.get(comparisonKey(joinKey));
            final List<Object> propEntities = matchedPropEntities == null ? N.emptyList() : matchedPropEntities;

            if (isCollectionProp) {
                // A no-match entity must not receive the shared immutable N.emptyList(): callers may mutate
                // the assigned join collection, so build a fresh mutable collection just like the matched path.
                if (matchedPropEntities != null && joinPropInfo.clazz.isAssignableFrom(propEntities.getClass())
                        && (assignedGroups == null || assignedGroups.add(matchedPropEntities))) {
                    joinPropInfo.setPropValue(entity, propEntities);
                } else {
                    joinPropInfo.setPropValue(entity, copyJoinCollection(propEntities));
                }
            } else if (isMapProp) {
                setJoinMap(entity, joinKey, propEntities);
            } else {
                joinPropInfo.setPropValue(entity, propEntities.isEmpty() ? null : propEntities.get(0));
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
            if (entry.getValue() != null) {
                result.computeIfAbsent(comparisonKey(entry.getKey()), k -> new ArrayList<>()).addAll(entry.getValue());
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
     * associations partially populated. A join delete of several properties or entities runs in a transaction scope of its own, and the key was
     * rejected only while the first DELETE was bound, inside that scope, whose failure then marked the caller's transaction
     * rollback-only. The scope-opening methods call this before the scope begins, as they check the names and
     * {@code null} elements.</p>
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

    // DAO proxies held by the DAO pool keep the join map captured at creation, so that metadata is retained anyway.
    // Registering it here lets the per-call lookups of those DAOs reuse it instead of rebuilding duplicates (and their
    // SQL plans) after the bounded cache below has evicted it. It is released when the last such proxy leaves the pool.
    private static final Map<Tuple3<Class<?>, Class<?>, String>, JoinMetadata> daoJoinMetadataPool = new ConcurrentHashMap<>();

    // Other lookups (e.g. through this public API with rotating tenant or partition table names) share a bounded
    // cache. Hits are lock-free and mark the entry as recently used; a full cache gives each recently used entry
    // one second chance before evicting in insertion order. Both public lookup views are owned by the same
    // entry, so an independently retained type index cannot defeat eviction.
    private static final int JOIN_METADATA_CACHE_CAPACITY = 1024;
    private static final Map<Tuple3<Class<?>, Class<?>, String>, JoinMetadata> joinMetadataPool = new ConcurrentHashMap<>();
    // Insertion order of joinMetadataPool's keys. Its monitor guards this queue and every change to joinMetadataPool,
    // so both always hold the same keys; reading joinMetadataPool needs no lock.
    private static final ArrayDeque<Tuple3<Class<?>, Class<?>, String>> joinMetadataKeys = new ArrayDeque<>();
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
     * The join metadata of one DAO class, entity class and table name: the {@code JoinInfo} of every join property
     * and, derived from it, the join property names grouped by referenced entity class. Both views are immutable, so
     * callers that keep them stay valid after the entry is evicted.
     */
    private static final class JoinMetadata {
        final Map<String, JoinInfo> byProperty;
        final Map<Class<?>, List<String>> propertiesByType;
        // Set by cache hits and cleared by eviction scans; a lost update only changes which entry is evicted.
        volatile boolean recentlyUsed;
        // Number of pooled DAO proxies retaining this entry in daoJoinMetadataPool; only changed inside that map's
        // compute functions for its key, which serialize the updates.
        int daoReferences;

        JoinMetadata(final Map<String, JoinInfo> byProperty, final Map<Class<?>, List<String>> propertiesByType) {
            this.byProperty = byProperty;
            this.propertiesByType = propertiesByType;
        }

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
     * Returns the join metadata for the given key: the metadata retained for a registered DAO if there is one,
     * otherwise the entry of the bounded cache, building and caching it on a miss. An entity class without join
     * properties always yields shared empty metadata and adds no cache entry.
     *
     * @param daoClass the DAO class, whose {@code @DaoConfig} decides whether null/default join keys are allowed
     * @param entityClass the source entity class
     * @param tableName the table name of the source entity
     * @return the join metadata, never {@code null}
     */
    private static JoinMetadata joinMetadata(final Class<?> daoClass, final Class<?> entityClass, final String tableName) {
        final List<String> propNames = joinPropertyNames.get(entityClass);

        if (propNames.isEmpty()) {
            return EMPTY_JOIN_METADATA;
        }

        final Tuple3<Class<?>, Class<?>, String> key = Tuple.of(daoClass, entityClass, tableName);
        final JoinMetadata daoMetadata = daoJoinMetadataPool.get(key);

        if (daoMetadata != null) {
            return daoMetadata;
        }

        final JoinMetadata cached = joinMetadataPool.get(key);

        if (cached != null) {
            markRecentlyUsed(cached);
            return cached;
        }

        // Built without holding a lock or a map bin. Parsing the bean metadata of a referenced or link entity
        // instantiates it, which runs its initializers, and those may look up join metadata themselves (e.g. an entity
        // that creates its own DAO in a static field). Concurrent misses of one key may each build it; the first one
        // published is shared and the others are discarded.
        final boolean allowNullOrDefaultJoinKeys = allowDefaultJoinKeys.get(daoClass);
        final Map<String, JoinInfo> byProperty = new LinkedHashMap<>();

        for (final String propName : propNames) {
            byProperty.put(propName, new JoinInfo(entityClass, tableName, propName, allowNullOrDefaultJoinKeys));
        }

        final JoinMetadata built = JoinMetadata.of(Collections.unmodifiableMap(byProperty));

        synchronized (joinMetadataKeys) {
            // retainDaoJoinInfo removes a key from the bounded cache under this monitor after registering it, so
            // checking again here keeps a lookup that missed before the registration from caching the key again.
            final JoinMetadata registered = daoJoinMetadataPool.get(key);

            if (registered != null) {
                return registered;
            }

            final JoinMetadata existing = joinMetadataPool.putIfAbsent(key, built);

            if (existing != null) {
                markRecentlyUsed(existing);
                return existing;
            }

            // Evict before queueing the new key so the entry this caller is about to use is not the one evicted.
            evictJoinMetadataOverCapacity();
            joinMetadataKeys.addLast(key);
        }

        return built;
    }

    /**
     * Marks a bounded-cache entry as used since the previous eviction scan, giving it a second chance.
     *
     * @param metadata the entry that was just looked up
     */
    private static void markRecentlyUsed(final JoinMetadata metadata) {
        // Read first so a hot entry's cache line is not rewritten by every hit.
        if (!metadata.recentlyUsed) {
            metadata.recentlyUsed = true;
        }
    }

    /**
     * Evicts queued entries until the bounded cache is within capacity. Must be called while holding the
     * {@code joinMetadataKeys} monitor. A recently used entry is requeued once instead of evicted; the number of
     * second chances is limited to one pass over the queue so that concurrent hits cannot prolong the scan.
     */
    private static void evictJoinMetadataOverCapacity() {
        int secondChances = joinMetadataKeys.size();

        while (joinMetadataPool.size() > JOIN_METADATA_CACHE_CAPACITY && !joinMetadataKeys.isEmpty()) {
            final Tuple3<Class<?>, Class<?>, String> eldest = joinMetadataKeys.removeFirst();
            final JoinMetadata metadata = joinMetadataPool.get(eldest);

            if (metadata == null) {
                continue;
            }

            if (metadata.recentlyUsed && secondChances-- > 0) {
                metadata.recentlyUsed = false;
                joinMetadataKeys.addLast(eldest);
            } else {
                joinMetadataPool.remove(eldest, metadata);
            }
        }
    }

    /**
     * Retains the join map captured by a DAO proxy that is being registered in the DAO pool, so later lookups for the
     * same DAO class, entity class and table name return it regardless of the bounded cache, until every proxy that
     * retained it has released it with {@link #releaseDaoJoinInfo(Class, Class, String, Map)}. The bounded-cache entry of
     * that combination and its queued key are removed, since those lookups no longer reach them.
     *
     * @param daoClass the DAO interface of the registered proxy
     * @param entityClass the target entity class of the proxy
     * @param tableName the target table name of the proxy
     * @param entityJoinInfo the unmodifiable map the proxy obtained from {@link #getEntityJoinInfo(Class, Class, String)}
     */
    static void retainDaoJoinInfo(final Class<?> daoClass, final Class<?> entityClass, final String tableName, final Map<String, JoinInfo> entityJoinInfo) {
        if (entityJoinInfo.isEmpty()) {
            return;
        }

        final Tuple3<Class<?>, Class<?>, String> key = Tuple.of(daoClass, entityClass, tableName);

        // Proxies of one DAO class, entity class and table (e.g. for different data sources) share the entry: the first
        // map registered is kept, and each proxy counts as one reference.
        daoJoinMetadataPool.compute(key, (k, registered) -> {
            JoinMetadata metadata = registered;

            if (metadata == null) {
                final JoinMetadata cached = joinMetadataPool.get(k);
                metadata = cached != null && cached.byProperty == entityJoinInfo ? cached : JoinMetadata.of(entityJoinInfo);
            }

            metadata.daoReferences++;

            return metadata;
        });

        // Lookups of this key no longer reach the bounded cache, so an entry there would only take a slot from other keys.
        // Removing it under the monitor that guards publishing keeps the queue in step, and a lookup that missed before the
        // registration finds the registered metadata when it publishes, instead of caching the key again.
        synchronized (joinMetadataKeys) {
            if (joinMetadataPool.remove(key) != null) {
                joinMetadataKeys.remove(key);
            }
        }
    }

    /**
     * Releases the join metadata retained by {@link #retainDaoJoinInfo(Class, Class, String, Map)} for a DAO proxy
     * that is no longer pooled (evicted from the DAO pool, or discarded after losing a concurrent registration). When
     * no pooled proxy of the same DAO class, entity class and table name retains it any more, later lookups use the
     * bounded cache again. The released proxy keeps its own map, which stays valid.
     *
     * @param daoClass the DAO interface of the proxy
     * @param entityClass the target entity class of the proxy
     * @param tableName the target table name of the proxy
     * @param entityJoinInfo the map passed to {@link #retainDaoJoinInfo(Class, Class, String, Map)} for the proxy
     */
    static void releaseDaoJoinInfo(final Class<?> daoClass, final Class<?> entityClass, final String tableName, final Map<String, JoinInfo> entityJoinInfo) {
        if (entityJoinInfo.isEmpty()) {
            return;
        }

        daoJoinMetadataPool.computeIfPresent(Tuple.of(daoClass, entityClass, tableName), (k, metadata) -> --metadata.daoReferences > 0 ? metadata : null);
    }

    /**
     * Retrieves all join information for the specified entity class.
     * This method returns a map of property names to their corresponding JoinInfo objects
     * for all properties annotated with {@code @JoinedBy} in the entity class.
     *
     * <p>The map of a combination served by a registered DAO proxy is retained with that proxy and reused by
     * every call with the same parameters. Other combinations share a cache of at most 1,024 entries: when it
     * fills, entries are evicted in insertion order, except that an entry used since the previous scan is kept
     * once more. Entities without joins share an empty result without retaining table names. Eviction does not affect
     * previously returned maps.</p>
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
     * @param tableName the database table name for the entity, must not be {@code null}.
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

        return joinMetadata(daoClass, entityClass, tableName).byProperty;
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
     * Employee employee = employeeDao.getOrNull(123L);
     * Tuple2<Function<Collection<String>, String>, Jdbc.BiParametersSetter<PreparedStatement, Object>>
     *     builder = joinInfo.selectSqlPlan(PSC);
     * String sql = builder._1.apply(null);   // Use default columns
     * List<Project> projects = JdbcUtil.prepareQuery(dataSource, sql)
     *                                   .setParameters(employee, builder._2)
     *                                   .list(Project.class);
     *
     * // Or assign the projects of several employees fetched in one query
     * List<Employee> employees = employeeDao.list(Filters.in("employeeId", employeeIds));
     * List<Project> projects = projectDao.list(Filters.in("employeeId", employeeIds));
     * joinInfo.setJoinPropEntities(employees, projects);
     * }</pre>
     *
     * @param daoClass the DAO class associated with the entity, must not be {@code null}.
     * @param entityClass the entity class containing the join property, must not be {@code null}.
     * @param tableName the database table name for the entity, must not be {@code null}.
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
     * <p>The result shares the metadata retention described by {@link #getEntityJoinInfo(Class, Class, String)}.
     * Both views are retained or evicted together, and previously returned lists remain valid.</p>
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
     * @param tableName the database table name for the entity, must not be {@code null}.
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

        return joinMetadata(daoClass, entityClass, tableName).propertiesByType.getOrDefault(joinPropEntityClass, N.emptyList());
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

            if (index >= tokens.size() || !".".equals(tokens.get(index))) {
                break;
            }

            result.append('.');
            index++;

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
        final int dotIndex = reference.lastIndexOf('.');

        return dotIndex < 0 ? null : reference.substring(0, dotIndex);
    }

    /**
     * Returns the table alias when one is present, otherwise the last identifier in a qualified table name.
     *
     * @param tableReference the generated {@code FROM} table reference
     * @return the last identifier or alias usable as a column qualifier
     */
    private static String lastIdentifier(final String tableReference) {
        final List<String> tokens = SqlParser.tokenize(tableReference);

        for (int i = tokens.size() - 1; i >= 0; i--) {
            final String token = tokens.get(i);

            if (!Strings.isBlank(token) && !".".equals(token)) {
                return token;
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
        return qualifierOf(reference) == null ? qualifier + "." + reference : reference;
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
        Collection<String> result = null;

        for (final PropInfo targetProp : targetProps) {
            // WHY: add only the keys no selected name covers. Adding every canonical key name whenever one was missing
            // selected a key the caller had named under its column spelling ("a_id" for aId) a second time, under
            // another alias, because the set de-duplicates spellings, not columns.
            if (!containsProp(beanInfo, selectPropNames, targetProp)) {
                if (result == null) {
                    result = N.newLinkedHashSet(targetProps.length + selectPropNames.size());
                }

                result.add(targetProp.name);
            }
        }

        if (result == null) {
            return selectPropNames;
        }

        result.addAll(selectPropNames);

        return result;
    }
}
