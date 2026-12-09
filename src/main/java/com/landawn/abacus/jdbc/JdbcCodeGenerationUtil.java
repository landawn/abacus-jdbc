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

import java.io.File;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.annotation.AnnotationFormatError;
import java.lang.annotation.ElementType;
import java.lang.annotation.Target;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.JDBCType;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedIOException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.logging.Logger;
import com.landawn.abacus.logging.LoggerFactory;
import com.landawn.abacus.query.SqlDialect.ProductInfo;
import com.landawn.abacus.util.BiMap;
import com.landawn.abacus.util.Charsets;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.CodeGenerationUtil;
import com.landawn.abacus.util.EnumType;
import com.landawn.abacus.util.EscapeUtil;
import com.landawn.abacus.util.Fn;
import com.landawn.abacus.util.IOUtil;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.Objectory;
import com.landawn.abacus.util.Splitter;
import com.landawn.abacus.util.Strings;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.function.QuadFunction;
import com.landawn.abacus.util.function.TriFunction;
import com.landawn.abacus.util.stream.Stream;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.experimental.Accessors;

/**
 * Utility class for generating JDBC-related code including entity classes and SQL statements.
 * This class provides methods to automatically generate entity classes from database tables,
 * as well as generate common SQL statements (SELECT, INSERT, UPDATE) for database operations.
 *
 * <p>Identifier quoting in generated SQL is disabled by a fixed build policy. Table-name parts and column names must
 * be undelimited simple identifiers: an ASCII letter or underscore followed by ASCII letters, digits or underscores.
 * Explicit delimiters, non-simple names, common SQL reserved names and bare expressions such as {@code ROWNUM} and
 * {@code CURRENT_PATH} are rejected, including when used as update keys. Metadata column labels are also
 * rejected if their exact spelling would change under the database's unquoted-identifier case folding. Database-specific
 * identifier restrictions still apply. This policy does not rewrite raw queries passed to entity generation,
 * WHERE clauses or value expressions.</p>
 *
 * <p>The SQL generators skip database product and identifier-quote lookups while quoting is disabled. They still
 * read column and identifier-case metadata to validate names. INSERT-to-UPDATE conversion reads the database
 * product because parsing caller-provided SQL requires its dialect independently of the quoting policy.</p>
 *
 * <p>SQL-generation examples assume PostgreSQL with lower-case column names unless another database is specified.</p>
 *
 * <p>The generated entity classes can be customized using {@link EntityCodeConfig} to control
 * various aspects such as field naming conventions, type mappings, annotations, and more.</p>
 *
 * <p><b>Exceptions thrown by the {@code generate*Sql(...)} family:</b> in addition to the
 * {@link UncheckedSQLException} these methods may throw on a database-access error, every {@code generateSelectSql} /
 * {@code generateInsertSql} / {@code generateNamedInsertSql} / {@code generateUpdateSql} /
 * {@code generateNamedUpdateSql} overload throws {@link IllegalArgumentException} when the supplied
 * {@code ds}/{@code conn} is {@code null}, or when a supplied
 * {@code tableName} (or {@code keyColumnName}) is {@code null}/blank; every overload additionally
 * throws {@link IllegalArgumentException} when no columns remain to build the statement, whether
 * because the table itself reports none or because all of them were excluded, or when an identifier cannot be rendered
 * under the disabled-quoting policy described above.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Generate entity class from a table
 * DataSource ds = getDataSource();
 * String entityCode = JdbcCodeGenerationUtil.generateEntityClass(ds, "user_table");
 *
 * // Generate SQL statements
 * String selectSql = JdbcCodeGenerationUtil.generateSelectSql(ds, "user_table");
 * String insertSql = JdbcCodeGenerationUtil.generateInsertSql(ds, "user_table");
 * }</pre>
 *
 * @see CodeGenerationUtil
 * @see EntityCodeConfig
 */
@SuppressWarnings("resource")
public final class JdbcCodeGenerationUtil {

    /**
     * Logger for this class.
     */
    private static final Logger logger = LoggerFactory.getLogger(JdbcCodeGenerationUtil.class);

    /**
     * Reserved/default inner-type name {@code "s"}. This constant is currently NOT consumed by this generator;
     * it is retained as a default name for potential future use. Only {@link #X} is actually emitted.
     */
    public static final String S = "s";

    /**
     * Reserved/default inner-type name {@code "sf"}. This constant is currently NOT consumed by this generator;
     * it is retained as a default name for potential future use. Only {@link #X} is actually emitted.
     */
    public static final String SF = "sf";

    /**
     * Default name of the inner interface that holds field(property) name constants inside a generated entity class.
     * This is the only one of {@link #S}/{@link #SF}/{@code X} actually emitted by the generator: it produces a
     * {@code public interface x} that declares a {@code String} constant for each field, providing compile-time-safe
     * field-name references. It is generated only when {@link EntityCodeConfig#generatePropNameTable} is enabled.
     */
    public static final String X = "x";

    /**
     * Pre-defined function for generating a MIN SQL aggregate expression.
     * The function takes (entityClass, propClass, propName) and returns {@code "min(propName)"}
     * when {@code propClass} is non-null, {@code propName} is non-blank, and {@code propClass} (after primitive boxing)
     * implements {@link Comparable}; otherwise it returns {@code null}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String minExpr = MIN_FUNC.apply(User.class, Integer.class, "age");
     * // Returns: "min(age)"
     * }</pre>
     *
     */
    public static final TriFunction<Class<?>, Class<?>, String, String> MIN_FUNC = (entityClass, propClass, propName) -> {
        if (propClass != null && Strings.isNotBlank(propName) && Comparable.class.isAssignableFrom(ClassUtil.wrap(propClass))) {
            return "min(" + propName + ")";
        }

        return null;
    };

    /**
     * Pre-defined function for generating a MAX SQL aggregate expression.
     * The function takes (entityClass, propClass, propName) and returns {@code "max(propName)"}
     * when {@code propClass} is non-null, {@code propName} is non-blank, and {@code propClass} (after primitive boxing)
     * implements {@link Comparable}; otherwise it returns {@code null}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String maxExpr = MAX_FUNC.apply(User.class, BigDecimal.class, "salary");
     * // Returns: "max(salary)"
     * }</pre>
     *
     */
    public static final TriFunction<Class<?>, Class<?>, String, String> MAX_FUNC = (entityClass, propClass, propName) -> {
        if (propClass != null && Strings.isNotBlank(propName) && Comparable.class.isAssignableFrom(ClassUtil.wrap(propClass))) {
            return "max(" + propName + ")";
        }

        return null;
    };

    /**
     * Line separator used in the generated source code; always the Unix {@code '\n'} regardless of the host platform.
     */
    private static final String LINE_SEPARATOR = IOUtil.LINE_SEPARATOR_UNIX;

    private static final Pattern LINE_SPLITTER = Pattern.compile("\\r\\n|\\r|\\n");

    private static final Pattern DOT_SPLITTER = Pattern.compile("\\.");

    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s+");

    /** The modifiers a field declaration may have. */
    private static final Set<String> JAVA_FIELD_MODIFIERS = Set.of("public", "protected", "private", "static", "final", "transient", "volatile");

    /**
     * The simple and partially qualified names of the Lombok field annotations that may change the accessor or builder
     * method names Lombok generates for a field (see {@link #isLombokAccessorAnnotation(String)}).
     */
    private static final Set<String> LOMBOK_ACCESSOR_ANNOTATION_NAMES = Set.of("Getter", "Setter", "Accessors", "Singular", "Builder.Default", "Default",
            "Builder.ObtainVia", "ObtainVia", "With", "Wither", "WithBy", "Delegate", "NonFinal", "PackagePrivate", "FieldNameConstants.Include",
            "FieldNameConstants.Exclude", "Tolerate");

    /** The Lombok field annotations, relative to the package {@code lombok}, that change no accessor or builder method name. */
    private static final Set<String> LOMBOK_ACCESSOR_NEUTRAL_ANNOTATION_NAMES = Set.of("NonNull", "EqualsAndHashCode.Exclude", "EqualsAndHashCode.Include",
            "ToString.Exclude", "ToString.Include");

    /** Finds the names of the type declarations (class, interface, enum, record, annotation interface) in a member head. */
    private static final Pattern JAVA_TYPE_DECLARATION_PATTERN = Pattern
            .compile("(?<!\\p{javaJavaIdentifierPart})(?:class|interface|enum|record)\\s+(\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*)");

    /** The modifiers a nested class declaration may have. */
    private static final Set<String> JAVA_CLASS_MODIFIERS = Set.of("public", "protected", "private", "static", "final", "abstract", "strictfp");

    private static final String LOMBOK_TOLERATE_CLASS_NAME = "lombok.experimental.Tolerate";

    // The keyword "this" as a token of a parameter list: a receiver parameter.
    private static final Pattern JAVA_RECEIVER_PARAMETER_PATTERN = Pattern.compile("(?<!\\p{javaJavaIdentifierPart})this(?!\\p{javaJavaIdentifierPart})");

    private static final Splitter COMMA_TRIM_OMIT_SPLITTER = Splitter.with(",").trimResults().omitEmptyStrings();

    /**
     * Import statements emitted at the top of every generated entity class: the Jakarta Persistence
     * annotations and the Abacus annotations that generated classes may reference.
     */
    private static final String eccImports = """
            import jakarta.persistence.Column;
            import jakarta.persistence.Id;
            import jakarta.persistence.Table;

            import com.landawn.abacus.annotation.Column;
            import com.landawn.abacus.annotation.Id;
            import com.landawn.abacus.annotation.JoinedBy;
            import com.landawn.abacus.annotation.JsonXmlConfig;
            import com.landawn.abacus.annotation.NonUpdatable;
            import com.landawn.abacus.annotation.ReadOnly;
            import com.landawn.abacus.annotation.Table;
            import com.landawn.abacus.annotation.Type;
            import com.landawn.abacus.util.EnumType;
            import com.landawn.abacus.util.NamingPolicy;
            """;

    // Built-in types the generator itself emits by simple name (unless that simple name means another type where it is
    // emitted, see simpleNameUnlessTaken); their imports in eccImports are pruned when unused.
    private static final String READ_ONLY_CLASS_NAME = "com.landawn.abacus.annotation.ReadOnly";
    private static final String NON_UPDATABLE_CLASS_NAME = "com.landawn.abacus.annotation.NonUpdatable";
    private static final String TYPE_CLASS_NAME = "com.landawn.abacus.annotation.Type";
    private static final String JSON_XML_CONFIG_CLASS_NAME = "com.landawn.abacus.annotation.JsonXmlConfig";
    private static final String NAMING_POLICY_CLASS_NAME = "com.landawn.abacus.util.NamingPolicy";
    private static final String ENUM_TYPE_CLASS_NAME = "com.landawn.abacus.util.EnumType";

    // The packages of the built-in Table/Column/Id annotation families.
    private static final List<String> BUILT_IN_ANNOTATION_PACKAGES = List.of("com.landawn.abacus.annotation", "jakarta.persistence", "javax.persistence");

    /**
     * Fully qualified names of the Lombok annotations emitted into generated entity classes, in import order.
     */
    private static final List<String> LOMBOK_ANNOTATION_CLASS_NAMES = List.of("lombok.AllArgsConstructor", "lombok.Builder", "lombok.Data",
            "lombok.NoArgsConstructor", "lombok.experimental.Accessors");

    /**
     * Import statements for the Lombok annotations emitted into generated entity classes, one line per
     * {@link #LOMBOK_ANNOTATION_CLASS_NAMES} entry, each ending with a line separator.
     */
    private static final String lombokImports = "import " + String.join(";" + LINE_SEPARATOR + "import ", LOMBOK_ANNOTATION_CLASS_NAMES) + ";" + LINE_SEPARATOR;

    /**
     * Template for the Lombok class-level annotations used by generated entity classes. {@code @Data},
     * and {@code @NoArgsConstructor} are always retained. {@code @AllArgsConstructor} is omitted when
     * no database fields are generated and the additional body is empty or can be recognized entirely
     * as fields excluded from that constructor; arbitrary additional Java source retains it.
     * {@code @Builder} and {@code @Accessors(chain = true)}
     * are removed unless their corresponding configuration flags are enabled.
     */
    private static final String eccClassAnnos = """
            @Builder
            @Data
            @NoArgsConstructor
            @AllArgsConstructor
            @Accessors(chain = true)
            """;

    /**
     * Configuration applied when the caller supplies no {@link EntityCodeConfig}; its only customization is
     * converting column names to camelCase field names.
     */
    private static final EntityCodeConfig defaultEntityCodeConfig = EntityCodeConfig.builder()
            .fieldNameConverter((tableName, columnName) -> Strings.toCamelCase(columnName))
            .build();

    /**
     * Bidirectional mapping between wrapper class names and their primitive type names, used to map JDBC
     * column class names to primitive (or, when configured, boxed) field types.
     */
    private static final BiMap<String, String> eccClassNameMap = BiMap.copyOf(N.asMap("Boolean", "boolean", "Character", "char", "Byte", "byte", "Short",
            "short", "Integer", "int", "Long", "long", "Float", "float", "Double", "double"));

    /**
     * Private constructor to prevent instantiation of this utility class.
     */
    private JdbcCodeGenerationUtil() {
        // utility class - prevent instantiation.
    }

    /**
     * Generates an entity class for the specified table using default configuration.
     * The generated class includes Lombok annotations, field mappings, and JPA/Abacus annotations.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * DataSource ds = getDataSource();
     * String entityCode = JdbcCodeGenerationUtil.generateEntityClass(ds, "user_table");
     * System.out.println(entityCode);
     * }</pre>
     *
     * @param ds the data source to connect to the database
     * @param tableName the name of the table for which to generate the entity class
     * @return the generated entity class as a string containing the complete Java source code
     * @throws IllegalArgumentException if {@code ds} is {@code null}, {@code tableName} is {@code null}, blank, or malformed, or the derived class or
     *         field names are invalid or collide.
     *         Identifier quoting is disabled: explicitly delimited, non-simple or common reserved table-name parts are rejected.
     *         Also thrown when the column metadata can't produce valid source: a column's label (or, when the label
     *         is {@code null} or empty, its name) is {@code null} or blank, or a
     *         column name has leading or trailing whitespace (rejected by the emitted {@code @Column} annotation).
     * @throws UncheckedSQLException if opening the connection, reading database, column or primary-key metadata, querying the table, or closing
     *         JDBC resources fails
     */
    public static String generateEntityClass(final DataSource ds, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        return generateEntityClass(ds, tableName, (EntityCodeConfig) null);
    }

    /**
     * Generates an entity class for the specified table with custom configuration.
     * The configuration allows customization of field naming, type conversion, annotations, and more.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * EntityCodeConfig config = EntityCodeConfig.builder()
     *     .className("User")
     *     .packageName("com.example.entity")
     *     .useBoxedTypes(true)
     *     .build();
     * String entityCode = JdbcCodeGenerationUtil.generateEntityClass(ds, "user_table", config);
     * }</pre>
     *
     * @param ds the data source to connect to the database
     * @param tableName the name of the table for which to generate the entity class
     * @param config the configuration for customizing the generated entity class. If {@code null}, default configuration is used
     * @return the generated entity class as a string containing the complete Java source code
     * @throws IllegalArgumentException if {@code ds} is {@code null}, or if {@code tableName} is {@code null}, blank, or malformed, or the
     *         configuration cannot produce valid Java source (for example, names collide, an annotation is unusable, or a field is both read-only and
     *         non-updatable), {@code config.customFieldMappings} contains a {@code null} element, {@code config.fieldTypeAnnotationArguments}
     *         contains a {@code null} element, a {@code null} or blank target name or a {@code null} annotation argument, or {@code config.srcDir}
     *         is non-empty but blank.
     *         Identifier quoting is disabled: explicitly delimited, non-simple or common reserved table-name parts are rejected.
     *         Also thrown when the column metadata can't produce valid source: a column's label (or, when the label
     *         is {@code null} or empty, its name) is {@code null} or blank; a
     *         column name has leading or trailing whitespace while the abacus or JPA ({@code javax}/{@code jakarta.persistence})
     *         {@code @Column} annotation is emitted; the type of a {@code config.customFieldMappings} entry applied to a generated
     *         column is not accessible from {@code config.packageName} (also when it is in the unnamed package and
     *         {@code config.packageName} is set); or {@code config.className} obscures the package of a
     *         qualified type or annotation name the generator emits or finds in a field of {@code config.additionalClassBodySource}
     *         (for example class {@code com} with a field of type {@code com.acme.Money}, or with a built-in annotation emitted qualified,
     *         such as {@code @com.landawn.abacus.annotation.ReadOnly}; the additional class body is checked as a best effort, see
     *         {@code EntityCodeConfig.className}).
     * @throws UncheckedSQLException if opening the connection, reading database, column or primary-key metadata, querying the table, or closing
     *         JDBC resources fails
     * @throws UncheckedIOException if {@code config.srcDir} is set and writing the generated source file fails
     */
    public static String generateEntityClass(final DataSource ds, final String tableName, final EntityCodeConfig config)
            throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);
        checkEntityCodeConfig(tableName, config);

        try (Connection conn = ds.getConnection()) {
            return generateEntityClassByQuery(conn, tableName, createQueryByTableName(conn, tableName), config, true);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates an entity class for the specified table using an existing database connection.
     * This method is useful when you already have an open connection and want to avoid creating a new one.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection conn = ds.getConnection()) {
     *     String entityCode = JdbcCodeGenerationUtil.generateEntityClass(conn, "product_table");
     *     System.out.println(entityCode);
     * }
     * }</pre>
     *
     * @param conn the database connection to use
     * @param tableName the name of the table for which to generate the entity class
     * @return the generated entity class as a string containing the complete Java source code
     * @throws IllegalArgumentException if {@code conn} is {@code null}, {@code tableName} is {@code null}, blank, or malformed, or the derived class
     *         or field names are invalid or collide.
     *         Identifier quoting is disabled: explicitly delimited, non-simple or common reserved table-name parts are rejected.
     *         Also thrown when the column metadata can't produce valid source: a column's label (or, when the label
     *         is {@code null} or empty, its name) is {@code null} or blank, or a
     *         column name has leading or trailing whitespace (rejected by the emitted {@code @Column} annotation).
     * @throws UncheckedSQLException if reading database, column or primary-key metadata, querying the table, or closing the query's JDBC resources
     *         fails
     */
    public static String generateEntityClass(final Connection conn, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        return generateEntityClass(conn, tableName, (EntityCodeConfig) null);
    }

    /**
     * Generates an entity class for the specified table using an existing connection and custom configuration.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * EntityCodeConfig config = EntityCodeConfig.builder()
     *     .generateBuilder(true)
     *     .generateCopyMethod(true)
     *     .build();
     * String entityCode = JdbcCodeGenerationUtil.generateEntityClass(conn, "order_table", config);
     * }</pre>
     *
     * @param conn the database connection to use
     * @param tableName the name of the table for which to generate the entity class
     * @param config the configuration for customizing the generated entity class. If {@code null}, default configuration is used
     * @return the generated entity class as a string containing the complete Java source code
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or if {@code tableName} is {@code null}, blank, or malformed, or the
     *         configuration cannot produce valid Java source (for example, names collide, an annotation is unusable, or a field is both read-only and
     *         non-updatable), {@code config.customFieldMappings} contains a {@code null} element, {@code config.fieldTypeAnnotationArguments}
     *         contains a {@code null} element, a {@code null} or blank target name or a {@code null} annotation argument, or {@code config.srcDir}
     *         is non-empty but blank.
     *         Identifier quoting is disabled: explicitly delimited, non-simple or common reserved table-name parts are rejected.
     *         Also thrown when the column metadata can't produce valid source: a column's label (or, when the label
     *         is {@code null} or empty, its name) is {@code null} or blank; a
     *         column name has leading or trailing whitespace while the abacus or JPA ({@code javax}/{@code jakarta.persistence})
     *         {@code @Column} annotation is emitted; the type of a {@code config.customFieldMappings} entry applied to a generated
     *         column is not accessible from {@code config.packageName} (also when it is in the unnamed package and
     *         {@code config.packageName} is set); or {@code config.className} obscures the package of a
     *         qualified type or annotation name the generator emits or finds in a field of {@code config.additionalClassBodySource}
     *         (for example class {@code com} with a field of type {@code com.acme.Money}, or with a built-in annotation emitted qualified,
     *         such as {@code @com.landawn.abacus.annotation.ReadOnly}; the additional class body is checked as a best effort, see
     *         {@code EntityCodeConfig.className}).
     * @throws UncheckedSQLException if reading database, column or primary-key metadata, querying the table, or closing the query's JDBC resources
     *         fails
     * @throws UncheckedIOException if {@code config.srcDir} is set and writing the generated source file fails
     */
    public static String generateEntityClass(final Connection conn, final String tableName, final EntityCodeConfig config)
            throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);
        checkEntityCodeConfig(tableName, config);

        return generateEntityClassByQuery(conn, tableName, createQueryByTableName(conn, tableName), config, true);
    }

    /**
     * Generates an entity class using a custom SQL query to determine the entity structure.
     * This method allows using complex queries (e.g., joins, views) to define the entity.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String query = "SELECT u.id, u.name, p.profile_data FROM users u JOIN profiles p ON u.id = p.user_id";
     * String entityCode = JdbcCodeGenerationUtil.generateEntityClassByQuery(ds, "UserProfile", query);
     * }</pre>
     *
     * @param ds the data source to connect to the database
     * @param entityName the entity name, normally the table name: the class name is derived from it (its last qualified part in capitalized
     *        camel case, for example {@code user_profile} becomes {@code UserProfile}), it is emitted without surrounding whitespace or control
     *        characters as the {@code @Table} name, and primary keys are looked up under it, following the database's case folding for unquoted
     *        names, if it names an existing table
     * @param query the SQL query describing the generated columns. Prepared-statement metadata is used without executing the query when the
     *         driver reports the type of every column before execution; otherwise the query is executed to obtain metadata, requesting at most
     *         one row when the driver supports {@code setMaxRows}. A predicate such as {@code WHERE 1 = 0} avoids fetching rows on that fallback path
     * @return the generated entity class as a string containing the complete Java source code
     * @throws IllegalArgumentException if {@code ds} is {@code null}, {@code entityName} is {@code null}, blank or only whitespace and control characters, {@code query} is {@code null} or
     *         empty, or if a generated class or field name is not a valid Java identifier or collides with another generated or imported name.
     *         Also thrown when the column metadata can't produce valid source: a column's label (or, when the label
     *         is {@code null} or empty, its name) is {@code null} or blank, or a
     *         column name has leading or trailing whitespace (rejected by the emitted {@code @Column} annotation).
     * @throws UncheckedSQLException if opening the connection, querying rows or metadata, or closing JDBC resources fails
     */
    public static String generateEntityClassByQuery(final DataSource ds, final String entityName, final String query)
            throws IllegalArgumentException, UncheckedSQLException {
        return generateEntityClassByQuery(ds, entityName, query, null);
    }

    /**
     * Generates an entity class using a custom SQL query and configuration.
     * This method provides maximum flexibility by allowing both custom queries and configuration.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String query = "SELECT * FROM user_view WHERE 1=0";
     * EntityCodeConfig config = EntityCodeConfig.builder()
     *     .idFields(Arrays.asList("userId"))
     *     .readOnlyFields(Arrays.asList("createdDate"))
     *     .build();
     * String entityCode = JdbcCodeGenerationUtil.generateEntityClassByQuery(ds, "UserView", query, config);
     * }</pre>
     *
     * @param ds the data source to connect to the database
     * @param entityName the entity name, normally the table name: with surrounding whitespace and control characters removed, it is emitted as the
     *        {@code @Table} name and passed to the field name/type converters; the class name is derived from it unless {@code config.className} is
     *        set (its last qualified part in capitalized camel case, for example {@code user_profile} becomes {@code UserProfile}); primary keys are
     *        looked up under it, following the database's case folding for unquoted names, when no configured id field matches a generated field and
     *        it names an existing table
     * @param query the SQL query describing the generated columns. Prepared-statement metadata is used without executing the query when the
     *         driver reports the type of every column before execution; otherwise the query is executed to obtain metadata, requesting at most
     *         one row when the driver supports {@code setMaxRows}. A predicate such as {@code WHERE 1 = 0} avoids fetching rows on that fallback path
     * @param config the configuration for customizing the generated entity class. If {@code null}, default configuration is used
     * @return the generated entity class as a string containing the complete Java source code
     * @throws IllegalArgumentException if {@code ds} is {@code null}, {@code entityName} is {@code null}, blank or only whitespace and control characters, {@code query} is {@code null} or
     *         empty, or if the configuration cannot produce valid Java source (for example, generated names are invalid or collide, an annotation is
     *         unusable, or a field is both read-only and non-updatable), {@code config.customFieldMappings} contains a {@code null} element,
     *         {@code config.fieldTypeAnnotationArguments} contains a {@code null} element, a {@code null} or blank target name or a {@code null}
     *         annotation argument, or {@code config.srcDir} is non-empty but blank.
     *         Also thrown when the column metadata can't produce valid source: a column's label (or, when the label
     *         is {@code null} or empty, its name) is {@code null} or blank; a
     *         column name has leading or trailing whitespace while the abacus or JPA ({@code javax}/{@code jakarta.persistence})
     *         {@code @Column} annotation is emitted; the type of a {@code config.customFieldMappings} entry applied to a generated
     *         column is not accessible from {@code config.packageName} (also when it is in the unnamed package and
     *         {@code config.packageName} is set); or {@code config.className} obscures the package of a
     *         qualified type or annotation name the generator emits or finds in a field of {@code config.additionalClassBodySource}
     *         (for example class {@code com} with a field of type {@code com.acme.Money}, or with a built-in annotation emitted qualified,
     *         such as {@code @com.landawn.abacus.annotation.ReadOnly}; the additional class body is checked as a best effort, see
     *         {@code EntityCodeConfig.className}).
     * @throws UncheckedSQLException if opening the connection, querying rows or metadata, or closing JDBC resources fails
     * @throws UncheckedIOException if {@code config.srcDir} is set and writing the generated source file fails
     */
    public static String generateEntityClassByQuery(final DataSource ds, final String entityName, final String query, final EntityCodeConfig config)
            throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        N.checkArgNotNull(ds, cs.ds);
        checkEntityNameNotBlank(entityName, cs.entityName);
        N.checkArgNotEmpty(query, cs.query);
        checkEntityCodeConfig(entityName, config);

        try (Connection conn = ds.getConnection()) {
            return generateEntityClassByQuery(conn, entityName, query, config, true);

        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates an entity class using an existing connection and a custom SQL query.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String query = "SELECT id, name, email FROM users WHERE 1=0";
     * String entityCode = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "SimpleUser", query);
     * }</pre>
     *
     * @param conn the database connection to use
     * @param entityName the entity name, normally the table name: the class name is derived from it (its last qualified part in capitalized
     *        camel case, for example {@code user_profile} becomes {@code UserProfile}), it is emitted without surrounding whitespace or control
     *        characters as the {@code @Table} name, and primary keys are looked up under it, following the database's case folding for unquoted
     *        names, if it names an existing table
     * @param query the SQL query describing the generated columns. Prepared-statement metadata is used without executing the query when the
     *         driver reports the type of every column before execution; otherwise the query is executed to obtain metadata, requesting at most
     *         one row when the driver supports {@code setMaxRows}. A predicate such as {@code WHERE 1 = 0} avoids fetching rows on that fallback path
     * @return the generated entity class as a string containing the complete Java source code
     * @throws IllegalArgumentException if {@code conn} is {@code null}, {@code entityName} is {@code null}, blank or only whitespace and control characters, {@code query} is {@code null} or
     *         empty, or if a generated class or field name is not a valid Java identifier or collides with another generated or imported name.
     *         Also thrown when the column metadata can't produce valid source: a column's label (or, when the label
     *         is {@code null} or empty, its name) is {@code null} or blank, or a
     *         column name has leading or trailing whitespace (rejected by the emitted {@code @Column} annotation).
     * @throws UncheckedSQLException if querying rows or metadata, or closing the query's JDBC resources fails
     */
    public static String generateEntityClassByQuery(final Connection conn, final String entityName, final String query)
            throws IllegalArgumentException, UncheckedSQLException {
        return generateEntityClassByQuery(conn, entityName, query, null);
    }

    /**
     * Generates an entity class using an existing connection, custom SQL query, and configuration.
     * This is the most flexible method, allowing full control over all aspects of entity generation.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String query = "SELECT * FROM complex_view WHERE 1=0";
     * EntityCodeConfig config = EntityCodeConfig.builder()
     *     .srcDir("./src/main/java")
     *     .packageName("com.example.entity")
     *     .fieldNameConverter((table, column) -> Strings.toCamelCase(column.toLowerCase(Locale.ROOT)))
     *     .build();
     * String entityCode = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "ComplexEntity", query, config);
     * }</pre>
     *
     * @param conn the database connection to use
     * @param entityName the entity name, normally the table name: with surrounding whitespace and control characters removed, it is emitted as the
     *        {@code @Table} name and passed to the field name/type converters; the class name is derived from it unless {@code config.className} is
     *        set (its last qualified part in capitalized camel case, for example {@code user_profile} becomes {@code UserProfile}); primary keys are
     *        looked up under it, following the database's case folding for unquoted names, when no configured id field matches a generated field and
     *        it names an existing table
     * @param query the SQL query describing the generated columns. Prepared-statement metadata is used without executing the query when the
     *         driver reports the type of every column before execution; otherwise the query is executed to obtain metadata, requesting at most
     *         one row when the driver supports {@code setMaxRows}. A predicate such as {@code WHERE 1 = 0} avoids fetching rows on that fallback path
     * @param config the configuration for customizing the generated entity class. If {@code null}, default configuration is used
     * @return the generated entity class as a string containing the complete Java source code
     * @throws IllegalArgumentException if {@code conn} is {@code null}, {@code entityName} is {@code null}, blank or only whitespace and control characters, {@code query} is {@code null} or
     *         empty, or if the configuration cannot produce valid Java source (for example, generated names are invalid or collide, an annotation is
     *         unusable, or a field is both read-only and non-updatable), {@code config.customFieldMappings} contains a {@code null} element,
     *         {@code config.fieldTypeAnnotationArguments} contains a {@code null} element, a {@code null} or blank target name or a {@code null}
     *         annotation argument, or {@code config.srcDir} is non-empty but blank.
     *         Also thrown when the column metadata can't produce valid source: a column's label (or, when the label
     *         is {@code null} or empty, its name) is {@code null} or blank; a
     *         column name has leading or trailing whitespace while the abacus or JPA ({@code javax}/{@code jakarta.persistence})
     *         {@code @Column} annotation is emitted; the type of a {@code config.customFieldMappings} entry applied to a generated
     *         column is not accessible from {@code config.packageName} (also when it is in the unnamed package and
     *         {@code config.packageName} is set); or {@code config.className} obscures the package of a
     *         qualified type or annotation name the generator emits or finds in a field of {@code config.additionalClassBodySource}
     *         (for example class {@code com} with a field of type {@code com.acme.Money}, or with a built-in annotation emitted qualified,
     *         such as {@code @com.landawn.abacus.annotation.ReadOnly}; the additional class body is checked as a best effort, see
     *         {@code EntityCodeConfig.className}).
     * @throws UncheckedSQLException if querying rows or metadata, or closing the query's JDBC resources fails
     * @throws UncheckedIOException if {@code config.srcDir} is set and writing the generated source file fails
     */
    public static String generateEntityClassByQuery(final Connection conn, final String entityName, final String query, final EntityCodeConfig config)
            throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        return generateEntityClassByQuery(conn, entityName, query, config, false);
    }

    private static String generateEntityClassByQuery(final Connection conn, final String entityName, final String query, final EntityCodeConfig config,
            final boolean configChecked) throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        N.checkArgNotNull(conn, cs.conn);
        checkEntityNameNotBlank(entityName, cs.entityName);
        N.checkArgNotEmpty(query, cs.query);

        if (!configChecked) {
            checkEntityCodeConfig(entityName, config);
        }

        try (PreparedStatement stmt = JdbcUtil.prepareStatement(conn, query)) {
            ResultSetMetaData metadata = null;
            Throwable describeFailure = null;

            try {
                metadata = stmt.getMetaData();

                if (metadata != null && !isUsableDescription(metadata)) {
                    metadata = null;
                }
            } catch (final SQLException | UnsupportedOperationException | AbstractMethodError e) {
                // Drivers may be unable to describe a query before executing it, reporting a feature exception, an
                // unimplemented method or an ordinary SQLException (e.g. SQL Server for a query using a temp table).
                // Executing the query still provides its result metadata.
                metadata = null;
                describeFailure = e;
            }

            if (metadata != null) {
                return generateEntityClass(entityName, null, metadata, conn, config, true);
            }

            try {
                try {
                    // A first row may be needed for dynamic column types, but no subsequent rows are used.
                    stmt.setMaxRows(1);
                } catch (final SQLException e) {
                    final String sqlState = e.getSQLState();
                    if (!(e instanceof SQLFeatureNotSupportedException) && (sqlState == null || !sqlState.startsWith("0A"))) {
                        throw e;
                    }
                    // SQLState class 0A also explicitly identifies an unsupported feature in legacy drivers.
                } catch (final UnsupportedOperationException | AbstractMethodError e) {
                    // Keep the execution fallback for drivers without row-limit support. Other failures must propagate.
                }

                try (ResultSet rs = stmt.executeQuery()) {
                    return generateEntityClass(entityName, rs, null, null, config, true);
                }
            } catch (final SQLException | UncheckedSQLException e) {
                // The failure of the executed path stays primary, also when the query ran and a later step (column or
                // primary-key metadata, closing the result set) failed: a describe failure is often only a driver
                // limitation (as in the SQL Server temp-table case above), so it is attached for diagnosis only.
                if (describeFailure != null && describeFailure != e) {
                    e.addSuppressed(describeFailure);
                }

                throw e;
            }
        } catch (final SQLException e) {
            logger.warn(e, "Failed to generate entity class(entityName={}, queryLength={})", entityName, query == null ? 0 : query.length());
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Returns whether the column metadata of a prepared statement that has not been executed can stand in for the
     * metadata of its executed result. A query yields at least one column, so an empty description means the driver
     * needs to execute the query first. Some drivers (e.g. SQLite) report a column's class from the value in the
     * current row, which a statement that has not been executed does not have: they describe every column as
     * {@code java.lang.Object}, while the executed result reports the types of its first row.
     *
     * @param rsmd the column metadata of a described prepared statement
     * @return {@code true} if there is at least one column and every column reports a class other than {@code Object}
     * @throws SQLException if the metadata cannot be read
     */
    private static boolean isUsableDescription(final ResultSetMetaData rsmd) throws SQLException {
        final int columnCount = rsmd.getColumnCount();

        if (columnCount == 0) {
            return false;
        }

        for (int i = 1; i <= columnCount; i++) {
            final String columnClassName = rsmd.getColumnClassName(i);

            if (Strings.isEmpty(columnClassName) || Object.class.getName().equals(columnClassName)) {
                return false;
            }
        }

        return true;
    }

    /**
     * Returns whether the primary-key lookup target names an existing table (or view or other table-like object), as
     * reported by {@link DatabaseMetaData#getTables(String, String, String, String[])}. The names are passed as search
     * patterns unescaped, so a {@code _} or {@code %} in them can only widen the search; the returned table names are
     * then compared ignoring case, the driver having already applied its own case rules.
     *
     * @param metadata the database metadata
     * @param catalog the catalog of the lookup, or {@code null}
     * @param schema the schema of the lookup, or {@code null}
     * @param table the stored table name
     * @return {@code false} only if the driver reports no such table; {@code true} if it exists or that can't be determined
     */
    private static boolean namesExistingTable(final DatabaseMetaData metadata, final String catalog, final String schema, final String table) {
        try {
            final String searchStringEscape = metadata.getSearchStringEscape();

            // An escape character in a name would make the pattern match a different name.
            if (Strings.isNotEmpty(searchStringEscape) && (table.contains(searchStringEscape) || (schema != null && schema.contains(searchStringEscape)))) {
                return true;
            }

            try (ResultSet tables = metadata.getTables(catalog, schema, table, null)) {
                if (tables == null) {
                    return true;
                }

                while (tables.next()) {
                    if (table.equalsIgnoreCase(tables.getString("TABLE_NAME"))) {
                        return true;
                    }
                }

                return false;
            }
        } catch (final SQLException | UnsupportedOperationException | AbstractMethodError e) {
            // The existence check only spares drivers that fail the lookup for an unknown name; without it, look up as before.
            logger.debug(e, "Failed to check whether table {} exists; looking up its primary keys anyway", table);
            return true;
        }
    }

    /**
     * Validates the parts of entity generation that don't depend on column metadata, so that the public entry points
     * reject an unusable configuration before opening a connection or preparing/executing the query: {@code null}
     * entries in the field-mapping and annotation-argument lists, the annotation classes, the class and package names,
     * fields that are both read-only and non-updatable, and malformed field declarations in the additional class body,
     * fields in it for which Lombok would generate a method colliding with a {@code java.lang.Object} method, or a member
     * type named {@code java} declared in it.
     *
     * @param entityName the entity or table name the default class name is derived from
     * @param config the generation configuration; {@code null} uses the default configuration
     * @throws IllegalArgumentException if any of the checks above fails
     */
    private static void checkEntityCodeConfig(final String entityName, final EntityCodeConfig config) throws IllegalArgumentException {
        final EntityCodeConfig configToUse = N.defaultIfNull(config, defaultEntityCodeConfig);

        // Whether a mapped type is accessible from the generated entity is checked only for the mappings applied to a
        // generated field (see generateEntityClass): one configuration may be shared by many tables, and a mapping that selects
        // no column of this one (or an excluded column) puts its type into no source.
        for (final EntityCodeConfig.FieldMapping mapping : N.nullToEmpty(configToUse.getCustomFieldMappings())) {
            N.checkArgNotNull(mapping, "config.customFieldMappings must not contain null elements");
        }

        for (final Tuple2<String, String> argument : N.nullToEmpty(configToUse.getFieldTypeAnnotationArguments())) {
            N.checkArgNotNull(argument, "config.fieldTypeAnnotationArguments must not contain null elements");
            N.checkArgNotBlank(argument._1, "config.fieldTypeAnnotationArguments target field/column name must not be null or blank");
            N.checkArgNotNull(argument._2, "config.fieldTypeAnnotationArguments annotation value must not be null");
        }

        final String srcDir = configToUse.getSrcDir();

        if (srcDir != null && !srcDir.isEmpty() && Strings.isBlank(srcDir)) {
            throw new IllegalArgumentException("config.srcDir must not be blank");
        }

        checkGeneratedAnnotationClass(configToUse.getTableAnnotationClass() == null ? Table.class : configToUse.getTableAnnotationClass(), "name",
                ElementType.TYPE, "tableAnnotationClass");
        checkGeneratedAnnotationClass(configToUse.getColumnAnnotationClass() == null ? Column.class : configToUse.getColumnAnnotationClass(), "name",
                ElementType.FIELD, "columnAnnotationClass");
        checkGeneratedAnnotationClass(configToUse.getIdAnnotationClass() == null ? Id.class : configToUse.getIdAnnotationClass(), null, ElementType.FIELD,
                "idAnnotationClass");

        final String className = configToUse.getClassName();
        // WHY toJavacName: javac ignores the identifier-ignorable characters of a name (JLS 3.8), so a class name
        // "ja<U+200B>va" or "Da<U+200B>ta" is the class java or Data. Checked as spelled, such a name passed the checks
        // below and the collision checks of generateEntityClass, which emits (and names the file after) the name javac reads.
        final String finalClassName = toJavacName(Strings.isEmpty(className) ? deriveClassName(entityName) : className);

        // A type name must be a TypeIdentifier: the restricted identifiers var/yield/record/sealed/permits are
        // legal variable names but can't name a class ("public class record {" does not compile on JDK 17+).
        if (!Strings.isValidJavaTypeIdentifier(finalClassName)) {
            throw new IllegalArgumentException(
                    "Generated class name '" + finalClassName + "' is not a valid Java type name. Configure EntityCodeConfig.className with a valid name");
        }

        // JLS 6.4.2: a class named "java" or "lombok" obscures the top-level package of the same name inside its body,
        // breaking Lombok's generated code and any qualified java.* references emitted into the class body.
        if ("java".equals(finalClassName) || "lombok".equals(finalClassName)) {
            throw new IllegalArgumentException("Generated class name '" + finalClassName + "' obscures top-level package '" + finalClassName
                    + "'. Configure EntityCodeConfig.className with a different name");
        }

        final String packageName = configToUse.getPackageName();

        if (Strings.isNotEmpty(packageName)) {
            for (final String packagePart : DOT_SPLITTER.split(packageName, -1)) {
                if (!Strings.isValidJavaIdentifier(packagePart)) {
                    throw new IllegalArgumentException("Package name '" + packageName + "' is not a valid Java package name");
                }
            }
        }

        final Set<String> readOnlyFields = configToUse.getReadOnlyFields() == null ? Collections.emptySet() : new HashSet<>(configToUse.getReadOnlyFields());
        final Set<String> nonUpdatableFields = configToUse.getNonUpdatableFields() == null ? Collections.emptySet()
                : new HashSet<>(configToUse.getNonUpdatableFields());

        if (!Collections.disjoint(readOnlyFields, nonUpdatableFields)) {
            throw new IllegalArgumentException("Fields: " + N.commonSet(readOnlyFields, nonUpdatableFields)
                    + " can't be read-only and non-updatable at the same time in entity class: " + finalClassName);
        }

        final String additionalClassBodySource = configToUse.getAdditionalClassBodySource();

        if (Strings.isNotEmpty(additionalClassBodySource)) {
            // Parsed only to reject a malformed field declaration up front; the generator parses the body again. Unicode escapes
            // are translated first, as javac does (and as the generator parses it): a string literal delimited by the escape
            // backslash-u0022 is a literal, so a ',' in it splits off no malformed declarator.
            parseAdditionalFields(Stream.of(getSourceCodeLines(translateJavaUnicodeEscapes(additionalClassBodySource), false)));

            // WHY: Lombok's @Data/@Builder on the generated class also generate accessors for the top-level fields of the
            // additional body, so "private long wait;" (with generateBuilder) or "private Object Class;" made uncompilable
            // source, while the same field from a column was rejected. The fields are scanned separately from
            // parseAdditionalFields (whose skipInCopy flag lumps static and final together and which sees no annotation on a
            // preceding line), member by member over the whole body: annotations may span lines or precede a later
            // declaration on a line, and array dimensions after the name belong to the type ("long wait[]" is a long[]).
            // WHY only plain fields and only the certain collisions (best effort): rounds of review kept finding Lombok
            // features that change the accessors (@Accessors fluent/prefix, @Getter access levels, @Singular,
            // @Builder.Default, methods the class already declares, nested types shadowing Object), and predicting them
            // rejected valid input. A miss only leaves the source uncompilable, as before 4.10.1; a false rejection blocks
            // valid input. So a field carrying a Lombok annotation is not checked, nor is a collision whose outcome the
            // body (or an import) can change.
            checkAdditionalFieldLombokCollisions(additionalClassBodySource, configToUse.isGenerateBuilder(), finalClassName,
                    configToUse.getClassNamesToImport());
        }
    }

    /**
     * Rejects, as a best effort, the top-level fields of the additional class body for which Lombok's {@code @Data} or
     * {@code @Builder} on the generated class certainly generates a method colliding with a {@code java.lang.Object}
     * method. The body is split into its top-level members (see {@link #splitAdditionalClassBodyMembers(String)}:
     * Unicode escapes are translated first, as javac does, and text blocks count as empty string literals); a member whose head, after its annotations and modifiers, declares no
     * parameter list is a field declaration (with or without an access modifier, on one line or several), and the
     * annotations written before or among its modifiers are its annotations, wherever the lines break. Array dimensions
     * after a variable name belong to its type ({@code long wait[]} declares a {@code long[]} field).
     *
     * <p>Only plain fields are checked: a {@code static} field (no Lombok accessor) and a field carrying a Lombok annotation
     * (see {@link #isLombokAccessorAnnotation(String)}), which may change its accessor or builder method names, are not.
     * For a plain field, only these collisions are checked:</p>
     * <ul>
     * <li>The getter {@code getClass()} of a field named {@code Class} whose type is not exactly {@code boolean}
     * ({@code boolean[]} counts as non-{@code boolean}), also a {@code final} or initialized one, unless the body declares
     * a method named {@code getClass} ignoring case that can be called without arguments (no parameter, or a single
     * varargs parameter, a receiver parameter {@code this} not counting; see
     * {@link #mayBeCallableWithoutArguments(String, int)}) and that doesn't certainly carry Lombok's {@code @Tolerate} (see
     * {@link #carriesLombokTolerate(String, boolean)}): Lombok then generates no getter.</li>
     * <li>With {@code generateBuilder}, the builder methods {@code Builder.wait(long)} of a field named {@code wait} of the
     * type {@code long}, and {@code Builder.equals(Object)} of a field named {@code equals} of the type {@code Object} or
     * {@code java.lang.Object}, except for an initialized {@code final} field, which Lombok leaves out of the builder. The
     * methods the body declares don't matter (the builder methods are generated into the builder class), but a field is
     * not checked when the body declares a nested class named like the builder class ({@code <className>Builder}, which
     * Lombok completes instead of generating) that declares a method of the field's name, for which Lombok generates no
     * builder method, or a field of the field's name and another type than {@code long} or {@code Object}, whose type
     * Lombok gives the builder method's parameter; and neither field is checked when that class can't be interpreted
     * with confidence (see {@link #getBuilderExemptNames(JavaMembers, String, boolean, boolean)}; a builder class declaring
     * neither, such as an empty one, is completed with the colliding method),
     * and {@code equals} of the simple type name {@code Object} is not checked when the
     * generated class or a type the body declares is named {@code Object}, or {@code classNamesToImport} imports one other
     * than {@code java.lang.Object}: the builder method then overloads {@code equals(java.lang.Object)} instead of colliding
     * with it (a field of the type {@code java.lang.Object} is still checked).</li>
     * </ul>
     *
     * <p>Conservative fallback, so that source the check can't interpret causes no false rejection: a member with a
     * malformed annotation, or that can't be parsed as a field declaration, is not checked; neither are the members after a
     * parenthesis, brace or comment left open until the end of the body (such source does not compile anyway). Lombok
     * configuration files ({@code lombok.config}) are not taken into account.</p>
     *
     * <p>A type named {@code java} that the body declares at its top level is rejected first: like a class named
     * {@code java}, it obscures the top-level package {@code java} in the class body (JLS 6.4.2), where Lombok annotates
     * the methods it generates with {@code @java.lang.SuppressWarnings}.</p>
     *
     * @param additionalClassBodySource the additional class body source
     * @param generateBuilder whether {@code @Builder} is emitted
     * @param className the generated class name, for the message and the builder class name
     * @param classNamesToImport the requested imports, or {@code null}
     * @throws IllegalArgumentException if a field causes such a collision, or the body declares a member type named {@code java}
     */
    private static void checkAdditionalFieldLombokCollisions(final String additionalClassBodySource, final boolean generateBuilder, final String className,
            final Collection<String> classNamesToImport) throws IllegalArgumentException {
        final JavaMembers body = splitAdditionalClassBodyMembers(additionalClassBodySource);
        final Set<String> declaredTypeNames = getDeclaredJavaTypeNames(body.bodyHeads());

        // WHY: a member type named java obscures the top-level package java throughout the class body (JLS 6.4.2), as a
        // class named java does (rejected by checkEntityCodeConfig), and Lombok annotates every method it generates with
        // @java.lang.SuppressWarnings, which then names a member of that type ("cannot find symbol"). Such a body was
        // accepted, and the generated class did not compile.
        if (declaredTypeNames.contains("java")) {
            throw new IllegalArgumentException("Additional member type 'java' in entity class '" + className
                    + "' obscures top-level package 'java' in the class body (such as in the @java.lang.SuppressWarnings Lombok adds to the methods it "
                    + "generates). Rename the type in EntityCodeConfig.additionalClassBodySource");
        }

        final boolean tolerateImported = isLombokTolerateImported(className, declaredTypeNames, classNamesToImport);
        final Set<String> lowerCaseDeclaredMethodNames = getLowerCaseNoArgCallableJavaMethodNames(body.bodyHeads(), body.members(), tolerateImported);

        final boolean objectShadowed = isSimpleNameObjectShadowed(className, declaredTypeNames, classNamesToImport);
        // WHY the methods of a declared builder class: Lombok skips a builder method only when the builder class declares
        // a method of its name. An empty "<className>Builder { }", or one declaring only "int other;", declares none, so
        // Lombok still adds wait(long)/equals(Object) to it and the source does not compile; skipping the check for any
        // declared builder class accepted that input.
        final Set<String> builderExemptNames = generateBuilder ? getBuilderExemptNames(body, className + "Builder", tolerateImported, objectShadowed) : null;

        for (final String member : body.members()) {
            checkAdditionalMemberLombokCollisions(member, builderExemptNames, objectShadowed, lowerCaseDeclaredMethodNames, className);
        }
    }

    /**
     * Splits the additional class body into its top-level members for the Lombok collision checks, as
     * {@link #splitTopLevelJavaMembers(String)} does, after translating its Unicode escapes (see
     * {@link #translateJavaUnicodeEscapes(String)}), collapsing its text blocks (see {@link #collapseTextBlocks(String)})
     * and removing the identifier-ignorable characters of its identifiers and keywords (see
     * {@link #removeJavaIdentifierIgnorableChars(String)}), so that the names of the members are the ones javac reads.
     *
     * @param additionalClassBodySource the additional class body source
     * @return the top-level members of the translated source
     */
    private static JavaMembers splitAdditionalClassBodyMembers(final String additionalClassBodySource) {
        // WHY: javac translates Unicode escapes before lexing, so the escape backslash-u0022 delimits a string literal like
        // '"' does, and a field declaration between two of them is part of the literal; scanning the raw source split such
        // a literal into members and rejected a compilable body. Only the scan sees the translated source; the emitted
        // source keeps the escapes.
        return splitTopLevelJavaMembers(removeJavaIdentifierIgnorableChars(collapseTextBlocks(translateJavaUnicodeEscapes(additionalClassBodySource))));
    }

    /**
     * Removes the identifier-ignorable characters ({@link Character#isIdentifierIgnorable(char)}: the zero-width space
     * U+200B, the soft hyphen, most control characters, ...) of a class body source outside its comments and its string
     * and character literals, written as they are or (already translated) as Unicode escapes.
     *
     * <p>WHY: javac ignores such a character inside an identifier or keyword (JLS 3.8; two identifiers that differ only
     * in them are the same), and so does Lombok: a builder method {@code wa<U+200B>it(Long)} is the method {@code wait}
     * that keeps Lombok from generating {@code wait(long)}, a method {@code getcl<U+200B>ass()} keeps it from generating
     * {@code getClass()}, and a field {@code wa<U+200B>it} is the field {@code wait}. Comparing the spellings rejected
     * the first two bodies, which compile. Outside an identifier javac rejects such a character, so removing it there
     * changes no source that compiles; comments and literals keep theirs, as their delimiters must stay what javac reads
     * (a block comment doesn't end at a {@code *} and {@code /} separated by one).</p>
     *
     * @param source the class body source, without text blocks
     * @return the source without those characters, or {@code source} itself if it has none
     */
    private static String removeJavaIdentifierIgnorableChars(final String source) {
        final int len = source.length();
        int first = 0;

        while (first < len && !Character.isIdentifierIgnorable(source.charAt(first))) {
            first++;
        }

        if (first == len) {
            return source;
        }

        final StringBuilder sb = new StringBuilder(len);

        for (int i = 0; i < len;) {
            final char ch = source.charAt(i);
            int end = i + 1;

            if (ch == '"' || ch == '\'') {
                // A string or character literal ends on its line, as for splitTopLevelJavaMembers.
                while (end < len && source.charAt(end) != ch && source.charAt(end) != '\n' && source.charAt(end) != '\r') {
                    end += source.charAt(end) == '\\' ? 2 : 1;
                }

                end = Math.min(end + 1, len);
            } else if (isJavaCommentStart(source, i)) {
                end = Math.max(skipJavaWhitespaceAndComments(source, i), end);
            } else if (Character.isIdentifierIgnorable(ch)) {
                i = end;
                continue;
            }

            sb.append(source, i, end);
            i = end;
        }

        return sb.toString();
    }

    /**
     * Returns the given (possibly qualified) name as javac reads it: without its identifier-ignorable characters
     * ({@link Character#isIdentifierIgnorable(char)}, JLS 3.8), see {@link #removeJavaIdentifierIgnorableChars(String)}.
     * Unlike that method, every such character is removed: {@code name} is a name, not a source with comments and
     * literals.
     *
     * <p>WHY: a name that does not come from the additional class body (a generated field name, a name in a
     * {@code fieldTypeConverter} result, the generated class name, a requested import) is emitted as it is supplied, so
     * {@code wa<U+200B>it} is the name {@code wait} in the generated source, and has to be compared as that.</p>
     *
     * @param name the name, or {@code null}
     * @return the name without those characters, or {@code name} itself if it has none
     */
    private static String toJavacName(final String name) {
        final int len = name == null ? 0 : name.length();
        int first = 0;

        while (first < len && !Character.isIdentifierIgnorable(name.charAt(first))) {
            first++;
        }

        if (first == len) {
            return name;
        }

        final StringBuilder sb = new StringBuilder(len - 1).append(name, 0, first);

        for (int i = first + 1; i < len; i++) {
            if (!Character.isIdentifierIgnorable(name.charAt(i))) {
                sb.append(name.charAt(i));
            }
        }

        return sb.toString();
    }

    /**
     * Returns the names of the types declared by the given member heads, as returned by
     * {@link #splitAdditionalClassBodyMembers(String)}; their string and character literals are ignored.
     *
     * @param bodyHeads the heads of the members with a body
     * @return the declared type names
     */
    private static Set<String> getDeclaredJavaTypeNames(final List<String> bodyHeads) {
        final Set<String> declaredTypeNames = new HashSet<>();

        for (final String head : bodyHeads) {
            // WHY: string and character literals are blanked first: "@Ann("class Object") void m() {}" declares no type
            // named Object, and counting one skipped the equals(Object) check of a later field.
            final Matcher matcher = JAVA_TYPE_DECLARATION_PATTERN.matcher(blankJavaStringLiterals(head));

            while (matcher.find()) {
                declaredTypeNames.add(matcher.group(1));
            }
        }

        return declaredTypeNames;
    }

    /**
     * Returns the lower-cased names of the methods and constructors declared by the given members and member heads (as
     * returned by {@link #splitAdditionalClassBodyMembers(String)}) that can, or may, be called without
     * arguments (see {@link #mayBeCallableWithoutArguments(String, int)}) and don't certainly carry Lombok's
     * {@code @Tolerate} (see {@link #carriesLombokTolerate(String, boolean)}); their string and character literals are
     * ignored. These are the methods for which Lombok generates no getter of the same name, ignoring case. The head of a
     * nested type declaration is not a method, also when it has a parameter list (a record's components).
     *
     * @param bodyHeads the heads of the members with a body
     * @param members the members ending with {@code ;}
     * @param tolerateImported whether the simple name {@code Tolerate} certainly denotes Lombok's annotation
     * @return the lower-cased names of the declared methods callable without arguments
     */
    private static Set<String> getLowerCaseNoArgCallableJavaMethodNames(final List<String> bodyHeads, final List<String> members,
            final boolean tolerateImported) {
        final Set<String> lowerCaseMethodNames = new HashSet<>();

        for (final List<String> sources : List.of(bodyHeads, members)) {
            final boolean heads = sources == bodyHeads;

            for (final String source : sources) {
                // WHY: a parenthesis in a string literal ("@Ann(\"getclass(\") void m()") declares no method.
                final String blanked = blankJavaStringLiterals(source);

                // WHY: the head of a nested record has a parameter list too ("public record GetClass() { }"), but declares
                // a type, not a method: Lombok still generates getClass() for a field named Class next to it, which javac
                // rejects. Taken for a method named getClass, it exempted that field.
                if (heads && JAVA_TYPE_DECLARATION_PATTERN.matcher(blanked).find()) {
                    continue;
                }

                final String decl = stripLeadingAndInlineAnnotations(blanked);
                final String methodName = getJavaMethodDeclarationName(decl);

                // WHY only methods callable without arguments: Lombok skips its getter only for such a method, so
                // "GETCLASS(int a)" or "<T> T getClass(T t)" next to a field named Class still gets a generated getClass(),
                // which javac rejects (it overrides the final Object.getClass()); counting every method of the name accepted
                // that uncompilable input. Likewise Lombok ignores a method annotated @lombok.experimental.Tolerate.
                if (methodName != null && mayBeCallableWithoutArguments(decl, decl.indexOf('(')) && !carriesLombokTolerate(blanked, tolerateImported)) {
                    lowerCaseMethodNames.add(methodName.toLowerCase(Locale.ROOT));
                }
            }
        }

        return lowerCaseMethodNames;
    }

    /**
     * Whether the method whose parameter list begins at the given parenthesis can be called without arguments, as Lombok
     * decides before generating a getter: it has no parameter, or a single varargs parameter. A leading receiver parameter
     * ({@code Type this}, or {@code Type Outer.this}) is no formal parameter and is left out first. A parameter list this
     * scan can't interpret with confidence (not closed, containing anything but plain parameter tokens, or a {@code this}
     * that is not the name of the first parameter) counts as callable, so that no getter collision is reported for it.
     *
     * @param decl the method declaration (or its head), without comments, annotations or literal content
     * @param parenthesis the index of the {@code (} of its parameter list
     * @return {@code false} if the method certainly requires an argument
     */
    private static boolean mayBeCallableWithoutArguments(final String decl, final int parenthesis) {
        return mayBeCallableWithArguments(decl, parenthesis, 0);
    }

    /**
     * Whether the method whose parameter list begins at the given parenthesis can be called with the given number of
     * arguments, as Lombok decides before generating a method of the same name: its formal parameters, a trailing
     * varargs parameter taking any number of arguments (including none). A leading receiver parameter is no formal
     * parameter. A parameter list this scan can't interpret with confidence counts as callable, as for
     * {@link #mayBeCallableWithoutArguments(String, int)}.
     *
     * @param decl the method declaration (or its head), without comments, annotations or literal content
     * @param parenthesis the index of the {@code (} of its parameter list
     * @param argumentCount the number of arguments, {@code 0} or more
     * @return {@code false} if the method certainly can't be called with that number of arguments
     */
    private static boolean mayBeCallableWithArguments(final String decl, final int parenthesis, final int argumentCount) {
        int end = -1;
        int angleDepth = 0;
        int firstComma = -1; // the first comma separating two parameters
        int commas = 0;

        for (int i = parenthesis + 1, len = decl.length(); i < len; i++) {
            final char ch = decl.charAt(i);

            if (ch == ')') {
                end = i;
                break;
            } else if (ch == '<') {
                angleDepth++;
            } else if (ch == '>') {
                angleDepth--;
            } else if (ch == ',') {
                if (angleDepth == 0 && commas++ == 0) {
                    firstComma = i;
                }
            } else if (!(Character.isJavaIdentifierPart(ch) || Character.isWhitespace(ch) || ch == '.' || ch == '[' || ch == ']' || ch == '?' || ch == '&')) {
                return true; // not a plain parameter list (a malformed annotation, a nested parenthesis, ...)
            }
        }

        if (end < 0 || angleDepth != 0) {
            return true;
        }

        String parameters = decl.substring(parenthesis + 1, end).trim();

        if (parameters.isEmpty()) {
            return argumentCount == 0;
        }

        final Matcher receiver = JAVA_RECEIVER_PARAMETER_PATTERN.matcher(parameters);

        if (receiver.find()) {
            // WHY the receiver is left out instead of counting as doubt: "getclass(Entity this, int a)" requires an
            // argument, so Lombok still generates getClass() next to it; exempting every method with a receiver
            // parameter accepted that uncompilable input.
            final String first = (firstComma < 0 ? parameters : decl.substring(parenthesis + 1, firstComma)).trim();

            if (receiver.end() != first.length() || Strings.isBlank(first.substring(0, receiver.start())) || receiver.find()) {
                return true; // "this" is not the name of the first parameter, which has a type: not interpreted
            } else if (firstComma < 0) {
                return argumentCount == 0; // only the receiver
            }

            parameters = decl.substring(firstComma + 1, end).trim();
            commas--;

            if (parameters.isEmpty()) {
                return true; // not interpreted
            }
        }

        // A parameter before a varargs one is required ("GETCLASS(int a, int... b)"), as are several plain ones.
        final int parameterCount = commas + 1;

        return parameters.contains("...") ? argumentCount >= parameterCount - 1 : argumentCount == parameterCount;
    }

    /**
     * Whether the simple name {@code Tolerate} certainly denotes {@code lombok.experimental.Tolerate} in the generated
     * class: {@code classNamesToImport} imports exactly that class, and neither the generated class, a type the additional
     * body declares at its top level, nor another requested import is named {@code Tolerate}. An on-demand import
     * ({@code lombok.experimental.*}) doesn't count: a type of the generated class's package may take precedence.
     *
     * @param className the generated class name
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param classNamesToImport the requested imports, or {@code null}
     * @return {@code true} if {@code @Tolerate} is certainly Lombok's annotation
     */
    private static boolean isLombokTolerateImported(final String className, final Set<String> declaredTypeNames, final Collection<String> classNamesToImport) {
        return isSimpleNameCertainlyImported("Tolerate", LOMBOK_TOLERATE_CLASS_NAME, className, declaredTypeNames, classNamesToImport);
    }

    /**
     * Whether the given simple name certainly denotes the class of the given qualified name in the generated class:
     * {@code classNamesToImport} imports exactly that class, and neither the generated class, a type the additional body
     * declares at its top level, nor another requested import has that simple name. An on-demand import doesn't count: a
     * type of the generated class's package may take precedence. The requested imports are compared as javac reads them
     * (see {@link #toJavacName(String)}).
     *
     * @param simpleName the simple name
     * @param qualifiedName the qualified name of the class
     * @param className the generated class name
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param classNamesToImport the requested imports, or {@code null}
     * @return {@code true} if the simple name certainly denotes that class
     */
    private static boolean isSimpleNameCertainlyImported(final String simpleName, final String qualifiedName, final String className,
            final Set<String> declaredTypeNames, final Collection<String> classNamesToImport) {
        if (simpleName.equals(className) || declaredTypeNames.contains(simpleName)) {
            return false;
        }

        boolean imported = false;

        for (final String classNameToImport : N.nullToEmpty(classNamesToImport)) {
            if (Strings.isEmpty(classNameToImport)) {
                continue;
            }

            // WHY toJavacName: a requested import is emitted as supplied, and javac ignores the identifier-ignorable
            // characters of its names (JLS 3.8): "com.acme.Tole<U+200B>rate" imports a type named Tolerate.
            final String name = toJavacName(classNameToImport.trim());

            if (qualifiedName.equals(name)) {
                imported = true;
            } else if (simpleName.equals(name.substring(name.lastIndexOf('.') + 1).trim())) {
                return false;
            }
        }

        return imported;
    }

    /**
     * Whether a method declaration certainly carries Lombok's {@code @Tolerate}, which makes Lombok ignore the method
     * when it decides whether to generate a getter or a builder method of that name: an annotation written
     * {@code @lombok.experimental.Tolerate}, or {@code @Tolerate} when that simple name certainly denotes Lombok's
     * annotation (see {@link #isLombokTolerateImported(String, Set, Collection)}). A {@code @Tolerate} that can't be
     * attributed to Lombok doesn't count.
     *
     * @param decl the method declaration (or its head), without comments or literal content
     * @param tolerateImported whether the simple name {@code Tolerate} certainly denotes Lombok's annotation
     * @return {@code true} if Lombok certainly ignores the method
     */
    private static boolean carriesLombokTolerate(final String decl, final boolean tolerateImported) {
        for (int i = decl.indexOf('@'); i >= 0; i = decl.indexOf('@', i)) {
            final int afterAnnotation = skipLeadingJavaAnnotation(decl, i);

            if (afterAnnotation <= i) {
                i++; // a malformed annotation
                continue;
            }

            final String annotationName = getJavaAnnotationName(decl.substring(i, afterAnnotation));

            if (LOMBOK_TOLERATE_CLASS_NAME.equals(annotationName) || (tolerateImported && "Tolerate".equals(annotationName))) {
                return true;
            }

            i = afterAnnotation;
        }

        return false;
    }

    /**
     * Returns the names of the fields for which Lombok's {@code @Builder} generates no builder method colliding with
     * {@code Object.wait(long)} or {@code Object.equals(Object)}, because of the builder class
     * ({@code <className>Builder}) that the additional class body declares at its top level. Lombok completes that class:
     * <ul>
     * <li>it generates no builder method for a field when the class declares a method of exactly the field's name
     * (case-sensitive, whatever its parameters and modifiers) that doesn't carry Lombok's {@code @Tolerate}; the names of
     * all these methods are returned;</li>
     * <li>it generates no builder field for a field when the class declares a field of exactly that name, and gives the
     * builder method the type of that declared field as its parameter type. So {@code wait} is returned when the class
     * declares a field {@code wait} of another type than {@code long} (the builder method {@code wait(Long)} or
     * {@code wait(int)} only overloads {@code Object.wait(long)}), and {@code equals} when it declares a field
     * {@code equals} of another type than {@code java.lang.Object} (or {@code Object}, unless that simple name may denote
     * another type). A declared field of the colliding type changes nothing: the colliding method is still
     * generated.</li>
     * </ul>
     * A field of another name, a nested type or a method of another name doesn't stop Lombok.
     *
     * <p>The result is empty when the body declares no such class, or one whose body is empty (whitespace and comments
     * only), whatever the form of its head. It is {@code null}, for which the builder methods are not checked at all,
     * whenever the builder class can't be interpreted with confidence: it is declared more than once; it is not empty and
     * its head is anything but modifiers including {@code static} followed by {@code class <className>Builder}
     * (annotations, type parameters, a superclass or interfaces, another kind of type); its body is left open, can't be
     * split to its end, declares a nested type (which may shadow a type name the generated builder method uses), or
     * contains a member with a parameter list whose name can't be determined or a field declaration that can't be
     * parsed.</p>
     *
     * @param body the top-level members of the additional class body
     * @param declaredBuilderClassName the builder class name
     * @param tolerateImported whether the simple name {@code Tolerate} certainly denotes Lombok's annotation
     * @param objectShadowed whether the simple name {@code Object} may denote another type than {@code java.lang.Object}
     * @return the names of the fields whose builder method is not checked (possibly empty), or {@code null} on doubt
     */
    private static Set<String> getBuilderExemptNames(final JavaMembers body, final String declaredBuilderClassName, final boolean tolerateImported,
            final boolean objectShadowed) {
        // The scanned body has no identifier-ignorable characters (see removeJavaIdentifierIgnorableChars), so the name
        // is compared as javac reads it as well.
        final String builderClassName = removeJavaIdentifierIgnorableChars(declaredBuilderClassName);
        final List<String> bodyHeads = body.bodyHeads();
        int builderIndex = -1;

        for (int i = 0, size = bodyHeads.size(); i < size; i++) {
            final Matcher matcher = JAVA_TYPE_DECLARATION_PATTERN.matcher(blankJavaStringLiterals(bodyHeads.get(i)));

            while (matcher.find()) {
                if (builderClassName.equals(matcher.group(1))) {
                    if (builderIndex >= 0) {
                        return null; // declared more than once
                    }

                    builderIndex = i;
                }
            }
        }

        if (builderIndex < 0 || body.isEmptyBody(builderIndex)) {
            // An empty "<className>Builder { }" declares no method, so Lombok adds wait(long)/equals(Object) to it.
            return Collections.emptySet();
        }

        final int[] range = body.bodies().get(builderIndex);
        final String[] headTokens = WHITESPACE_PATTERN.split(bodyHeads.get(builderIndex).trim());
        final int tokenCount = headTokens.length;
        boolean isStatic = false;

        if (range[1] < 0 || tokenCount < 2 || !"class".equals(headTokens[tokenCount - 2]) || !builderClassName.equals(headTokens[tokenCount - 1])) {
            return null;
        }

        for (int i = 0; i < tokenCount - 2; i++) {
            if (!JAVA_CLASS_MODIFIERS.contains(headTokens[i])) {
                return null;
            }

            isStatic |= "static".equals(headTokens[i]);
        }

        if (!isStatic) {
            return null; // Lombok reports an inner builder class itself
        }

        // Only this one body is copied.
        final JavaMembers builderMembers = splitTopLevelJavaMembers(body.source().substring(range[0], range[1]));

        if (!builderMembers.complete()) {
            return null;
        }

        final Set<String> exemptNames = new HashSet<>();

        for (final List<String> sources : List.of(builderMembers.bodyHeads(), builderMembers.members())) {
            final boolean heads = sources == builderMembers.bodyHeads();

            for (final String source : sources) {
                final String blanked = blankJavaStringLiterals(source);

                if (heads && JAVA_TYPE_DECLARATION_PATTERN.matcher(blanked).find()) {
                    return null; // a nested type
                }

                final String decl = stripLeadingAndInlineAnnotations(blanked);
                final int parenthesis = decl.indexOf('(');

                if (parenthesis < 0 || decl.lastIndexOf('=', parenthesis) >= 0) {
                    // A field, an initializer block or an empty declaration.
                    if (!heads && !addBuilderFieldsOfNonCollidingType(decl, objectShadowed, exemptNames)) {
                        return null; // not a field declaration this check can interpret
                    }

                    continue;
                }

                final String methodName = getJavaMethodDeclarationName(decl);

                if (methodName == null || decl.indexOf('@') >= 0) {
                    return null; // not a method declaration this check can interpret
                }

                if (!carriesLombokTolerate(blanked, tolerateImported)) {
                    exemptNames.add(methodName);
                }
            }
        }

        return exemptNames;
    }

    /**
     * Adds {@code wait} or {@code equals} to {@code exemptNames} when the given field declaration of the builder class
     * declares a field of that name whose type is not the parameter type of the colliding {@code Object} method
     * ({@code long} for {@code wait}; {@code java.lang.Object}, or {@code Object} unless that simple name is shadowed,
     * for {@code equals}), see {@link #getBuilderExemptNames(JavaMembers, String, boolean, boolean)}. Array dimensions after
     * the name belong to the type.
     *
     * <p>WHY: Lombok adds no builder field when the builder class declares one of the name, and derives the parameter
     * type of the builder method from that declared field. Next to "Long wait;" (or "int wait;", "String equals;") in
     * the builder class it generates wait(Long), which overloads Object.wait(long) and compiles; such a body was
     * rejected for a wait(long) Lombok does not generate. Only a declared field of the colliding type still fails.</p>
     *
     * @param fieldMember a member of the builder class without parameter list: a field declaration (without annotations,
     *        comments or literal content) or an empty declaration
     * @param objectShadowed whether the simple name {@code Object} may denote another type than {@code java.lang.Object}
     * @param exemptNames the set the names are added to
     * @return {@code false} if the member can't be parsed as a field declaration
     */
    private static boolean addBuilderFieldsOfNonCollidingType(final String fieldMember, final boolean objectShadowed, final Set<String> exemptNames) {
        String decl = fieldMember.trim();

        while (!decl.isEmpty()) {
            int tokenEnd = 0;

            while (tokenEnd < decl.length() && Character.isJavaIdentifierPart(decl.charAt(tokenEnd))) {
                tokenEnd++;
            }

            if (!JAVA_FIELD_MODIFIERS.contains(decl.substring(0, tokenEnd))) {
                break;
            }

            decl = decl.substring(tokenEnd).trim();
        }

        if (decl.isEmpty()) {
            return true; // an empty declaration (";")
        }

        final List<Tuple3<String, String, Boolean>> fields;

        try {
            fields = parseAdditionalFieldDeclaration(decl, false);
        } catch (final IllegalArgumentException e) {
            return false;
        }

        final List<String> declarators = splitJavaDeclarators(decl);

        for (int i = 0; i < fields.size(); i++) {
            final String name = fields.get(i)._2;

            if (!"wait".equals(name) && !"equals".equals(name)) {
                continue;
            }

            final String uninitialized = stripJavaInitializer(declarators.get(i));
            final String nameDimensions = uninitialized.substring(stripTrailingArrayBrackets(uninitialized).length());
            final String type = normalizeJavaType(fields.get(i)._1) + "[]".repeat((int) nameDimensions.chars().filter(ch -> ch == '[').count());

            if ("wait".equals(name) ? !"long".equals(type) : !("java.lang.Object".equals(type) || ("Object".equals(type) && !objectShadowed))) {
                exemptNames.add(name);
            }
        }

        return true;
    }

    /**
     * Returns the given source, without comments or text blocks, with the content of its string and character literals
     * removed (each literal becomes {@code ""} or {@code ''}). A literal ends at its closing quote or at the end of its
     * line.
     *
     * @param source the source, without comments or text blocks
     * @return the source with empty literals, or {@code source} itself if it has none
     */
    private static String blankJavaStringLiterals(final String source) {
        if (source.indexOf('"') < 0 && source.indexOf('\'') < 0) {
            return source;
        }

        final StringBuilder sb = new StringBuilder(source.length());

        for (int i = 0, len = source.length(); i < len; i++) {
            final char ch = source.charAt(i);
            sb.append(ch);

            if (ch == '"' || ch == '\'') {
                int end = i + 1;

                while (end < len && source.charAt(end) != ch && source.charAt(end) != '\n' && source.charAt(end) != '\r') {
                    end += source.charAt(end) == '\\' ? 2 : 1;
                }

                if (end < len && source.charAt(end) == ch) {
                    sb.append(ch);
                    i = end;
                } else {
                    i = Math.min(end, len) - 1; // an unterminated literal ends on its line
                }
            }
        }

        return sb.toString();
    }

    /**
     * Translates the Unicode escapes of a Java source (<code>&#92;u0022</code>, also with several {@code u}s, such as
     * <code>&#92;uuuu0022</code>) into the characters they denote, as javac does before lexing (JLS 3.3): a backslash
     * begins one only when preceded by an even number of contiguous backslashes (<code>&#92;&#92;u0022</code> is an
     * escaped backslash followed by {@code u0022}), and the character an escape produces begins no other escape. A
     * malformed escape is left as it is.
     *
     * @param source the source
     * @return the translated source, or {@code source} itself if it has no Unicode escape
     */
    private static String translateJavaUnicodeEscapes(final String source) {
        if (source.indexOf("\\u") < 0) {
            return source;
        }

        final StringBuilder sb = new StringBuilder(source.length());
        int precedingBackslashes = 0;

        for (int i = 0, len = source.length(); i < len; i++) {
            final char ch = source.charAt(i);

            if (ch == '\\' && precedingBackslashes % 2 == 0 && i + 1 < len && source.charAt(i + 1) == 'u') {
                int digitsStart = i + 1;

                while (digitsStart < len && source.charAt(digitsStart) == 'u') {
                    digitsStart++;
                }

                if (digitsStart + 4 <= len && isHexDigits(source, digitsStart, digitsStart + 4)) {
                    sb.append((char) Integer.parseInt(source, digitsStart, digitsStart + 4, 16));
                    i = digitsStart + 3;
                    precedingBackslashes = 0; // the backslash an escape produces is not a raw one
                    continue;
                }
            }

            precedingBackslashes = ch == '\\' ? precedingBackslashes + 1 : 0;
            sb.append(ch);
        }

        return sb.toString();
    }

    private static boolean isHexDigits(final String source, final int fromIndex, final int toIndex) {
        for (int i = fromIndex; i < toIndex; i++) {
            final char ch = source.charAt(i);

            if ((ch < '0' || ch > '9') && (ch < 'a' || ch > 'f') && (ch < 'A' || ch > 'F')) {
                return false;
            }
        }

        return true;
    }

    /**
     * Whether the simple name {@code Object} may denote another type than {@code java.lang.Object} inside the generated
     * class: the class itself is named {@code Object}, the additional body declares a member type of that name, or
     * {@code classNamesToImport} imports another type of that simple name (as javac reads it, see
     * {@link #toJavacName(String)}). A builder method {@code equals(Object)} of an
     * additional field written with the simple type name {@code Object} then overloads {@code equals(java.lang.Object)}
     * instead of colliding with it.
     *
     * @param className the generated class name
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param classNamesToImport the requested imports, or {@code null}
     * @return {@code true} if {@code Object} may denote another type
     */
    private static boolean isSimpleNameObjectShadowed(final String className, final Set<String> declaredTypeNames,
            final Collection<String> classNamesToImport) {
        // WHY the class name: the body is written inside the generated class, so in a class named Object the simple name
        // Object means the class itself (JLS 6.4.1), and Builder.equals(Object) then only overloads equals(java.lang.Object).
        if ("Object".equals(className) || declaredTypeNames.contains("Object")) {
            return true;
        }

        for (final String classNameToImport : N.nullToEmpty(classNamesToImport)) {
            if (Strings.isEmpty(classNameToImport)) {
                continue;
            }

            // WHY toJavacName: javac reads "com.acme.Obj<U+200B>ect" as an import of a type named Object (JLS 3.8);
            // compared as spelled, Object counted as java.lang.Object and "private Object equals;" was rejected for a
            // Builder.equals(Object) that only overloads equals(java.lang.Object).
            final String name = toJavacName(classNameToImport.trim());

            if (!"java.lang.Object".equals(name) && "Object".equals(name.substring(name.lastIndexOf('.') + 1).trim())) {
                return true;
            }
        }

        return false;
    }

    /**
     * Returns the simple names of the public {@code java.lang} types that are shadowed inside the generated class (JLS 6.4.1)
     * by a type the additional body declares at its top level, or by a type of that simple name that
     * {@code classNamesToImport} imports (other than the {@code java.lang} type itself; the imports are compared as javac
     * reads them, see {@link #toJavacName(String)}). The generated class name is not
     * counted: a generated field referring to a {@code java.lang} type it shadows is rejected (see
     * {@link #checkGeneratedClassNameShadowsOrObscuresTypes}).
     *
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param classNamesToImport the requested imports, or {@code null}
     * @return the shadowed {@code java.lang} type names, possibly empty
     */
    private static Set<String> getShadowedJavaLangTypeNames(final Set<String> declaredTypeNames, final Collection<String> classNamesToImport) {
        Set<String> result = null;

        for (final String declaredTypeName : declaredTypeNames) {
            if (isPublicJavaLangType(declaredTypeName)) {
                result = result == null ? new HashSet<>() : result;
                result.add(declaredTypeName);
            }
        }

        for (final String classNameToImport : N.nullToEmpty(classNamesToImport)) {
            if (Strings.isEmpty(classNameToImport)) {
                continue;
            }

            // WHY toJavacName: javac reads "com.acme.Str<U+200B>ing" as an import of a type named String (JLS 3.8);
            // compared as spelled, the String of a VARCHAR field was emitted unqualified and silently meant that type.
            final String name = toJavacName(classNameToImport.trim());
            final String simpleName = name.substring(name.lastIndexOf('.') + 1).trim();

            if (Strings.isValidJavaIdentifier(simpleName) && !("java.lang." + simpleName).equals(name) && isPublicJavaLangType(simpleName)) {
                result = result == null ? new HashSet<>() : result;
                result.add(simpleName);
            }
        }

        return result == null ? Collections.emptySet() : result;
    }

    /**
     * Qualifies, with {@code java.lang.}, every simple name of a shadowed {@code java.lang} type that a generated field
     * type uses as a type name: the leading name ({@code String}, {@code Object[]}, {@code Character.UnicodeScript}), a
     * type argument or bound ({@code List<String>}, {@code java.util.Map<String, ? extends Object>}) and a name after a
     * type annotation ({@code @NonNull String}). A name after a {@code '.'} ({@code x.String}, {@code java.util.Map}) is
     * already qualified and kept, as are annotations with their names and arguments.
     *
     * <p>WHY the qualifier goes before the annotations of a type argument ({@code List<@A String>} becomes
     * {@code List<java.lang.@A String>}): they can only be type annotations, which must directly precede the simple name
     * (JLS 9.7.4). Before the field type itself ({@code @A String}) an annotation may be a declaration annotation, which
     * can't follow the qualifier, or a type annotation, which can't precede it; no single form compiles for both. So each
     * annotation there is placed by its {@code @Target}: one that
     * {@link #isTypeUseOnlyAnnotation(String, String, Set, Collection, Set) resolves} to an annotation applicable to
     * {@code TYPE_USE} but not to {@code FIELD} (a loadable class, or an annotation interface the additional body
     * declares with such a {@code @Target}) goes after the qualifier ({@code java.lang.@A String}), with its
     * arguments as written; every other one (applicable to fields, without {@code @Target}, or not resolvable) stays in
     * front ({@code @A java.lang.String}), the order within each group being kept. Nothing is moved when the name is
     * itself a qualifier ({@code @A Character.UnicodeScript}, where a type annotation is misplaced already).</p>
     *
     * <p>WHY every name, not only the leading one: a {@code fieldTypeConverter} result such as {@code List<String>} was
     * emitted unchanged, so its {@code String} silently meant the shadowing type. A type the scan does not understand (a
     * literal outside an annotation, a malformed annotation) is returned unchanged.</p>
     *
     * @param type the generated field type
     * @param shadowedJavaLangTypeNames the shadowed {@code java.lang} type names, see
     *        {@link #getShadowedJavaLangTypeNames(Set, Collection)}
     * @param className the generated class name
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param classNamesToImport the requested imports, or {@code null}
     * @param typeUseOnlyBodyAnnotationNames the names of the annotations the additional body declares for type uses only,
     *        see {@link #getTypeUseOnlyBodyAnnotationNames(List, String, Set, Collection)}
     * @return the type, with the simple names of shadowed {@code java.lang} types qualified
     */
    private static String qualifyShadowedJavaLangType(final String type, final Set<String> shadowedJavaLangTypeNames, final String className,
            final Set<String> declaredTypeNames, final Collection<String> classNamesToImport, final Set<String> typeUseOnlyBodyAnnotationNames) {
        if (shadowedJavaLangTypeNames.isEmpty() || Strings.isEmpty(type)) {
            return type;
        }

        StringBuilder sb = null;
        int copiedTo = 0;
        boolean afterDot = false; // whether the last token (outside whitespace, comments and annotations) is a '.'
        int angleDepth = 0; // > 0 inside type arguments
        int annotationsStart = -1; // the start of the annotations directly before the current token, or -1

        for (int i = 0, len = type.length(); i < len;) {
            final char ch = type.charAt(i);

            if (Character.isWhitespace(ch) || isJavaCommentStart(type, i)) {
                i = skipJavaWhitespaceAndComments(type, i);
                continue;
            }

            if (ch == '@') {
                // The annotation is kept as it is: its name is not a java.lang type the column maps to, and its arguments
                // are expressions. It also keeps afterDot: in "x.@A String" the name String is still qualified by x.
                final int afterAnnotation = skipLeadingJavaAnnotation(type, i);

                if (afterAnnotation <= i) {
                    return type;
                }

                annotationsStart = annotationsStart < 0 ? i : annotationsStart;
                i = afterAnnotation;
                continue;
            }

            if (ch == '"' || ch == '\'') {
                return type;
            } else if (Character.isJavaIdentifierStart(ch)) {
                final int start = i;

                while (i < len && Character.isJavaIdentifierPart(type.charAt(i))) {
                    i++;
                }

                // WHY toJavacName: "Str<U+200B>ing" is the name String to javac, so it means the shadowing type as well
                // (it was emitted unqualified); the qualified name keeps its spelling.
                if (!afterDot && shadowedJavaLangTypeNames.contains(toJavacName(type.substring(start, i)))) {
                    final int insertAt = angleDepth > 0 && annotationsStart >= 0 ? annotationsStart : start;
                    final String[] placedAnnotations = angleDepth == 0 && annotationsStart >= 0
                            ? placeFieldLevelAnnotations(type, annotationsStart, start, i, className, declaredTypeNames, classNamesToImport,
                                    typeUseOnlyBodyAnnotationNames)
                            : null;
                    sb = sb == null ? new StringBuilder(len + 16) : sb;

                    if (placedAnnotations == null) {
                        sb.append(type, copiedTo, insertAt).append("java.lang.");
                        copiedTo = insertAt;
                    } else {
                        sb.append(type, copiedTo, annotationsStart).append(placedAnnotations[0]).append("java.lang.").append(placedAnnotations[1]);
                        copiedTo = start;
                    }
                }

                afterDot = false;
            } else {
                afterDot = ch == '.';
                angleDepth += ch == '<' ? 1 : (ch == '>' ? -1 : 0);
                i++;
            }

            annotationsStart = -1;
        }

        return sb == null ? type : sb.append(type, copiedTo, type.length()).toString();
    }

    /**
     * Splits the annotations directly before the field-level simple name of a shadowed {@code java.lang} type into those
     * that stay before the {@code java.lang.} qualifier and those that go after it, see
     * {@link #qualifyShadowedJavaLangType(String, Set, String, Set, Collection, Set)}. Each annotation is returned with the
     * whitespace and comments following it.
     *
     * @param type the generated field type
     * @param annotationsStart the start of the annotations
     * @param nameStart the start of the simple name
     * @param nameEnd the end of the simple name
     * @param className the generated class name
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param classNamesToImport the requested imports, or {@code null}
     * @param typeUseOnlyBodyAnnotationNames the names of the annotations the additional body declares for type uses only
     * @return the annotations staying in front and the annotations going after the qualifier, or {@code null} if none goes
     *         after it
     */
    private static String[] placeFieldLevelAnnotations(final String type, final int annotationsStart, final int nameStart, final int nameEnd,
            final String className, final Set<String> declaredTypeNames, final Collection<String> classNamesToImport,
            final Set<String> typeUseOnlyBodyAnnotationNames) {
        final int afterName = skipJavaWhitespaceAndComments(type, nameEnd);

        if (afterName < type.length() && type.charAt(afterName) == '.') {
            return null; // "@A Character.UnicodeScript": a type annotation belongs before UnicodeScript, not before Character
        }

        StringBuilder declarationAnnotations = null;
        StringBuilder typeAnnotations = null;

        for (int i = annotationsStart; i < nameStart;) {
            final int afterAnnotation = type.charAt(i) == '@' ? skipLeadingJavaAnnotation(type, i) : -1;

            if (afterAnnotation <= i || afterAnnotation > nameStart) {
                return null; // not understood
            }

            final int segmentEnd = Math.min(Math.max(skipJavaWhitespaceAndComments(type, afterAnnotation), afterAnnotation), nameStart);
            final boolean typeUseOnly = isTypeUseOnlyAnnotation(getJavaAnnotationName(type.substring(i, afterAnnotation)), className, declaredTypeNames,
                    classNamesToImport, typeUseOnlyBodyAnnotationNames);

            if (typeUseOnly && typeAnnotations == null) {
                typeAnnotations = new StringBuilder();
                declarationAnnotations = new StringBuilder().append(type, annotationsStart, i);
            }

            if (typeAnnotations != null) {
                (typeUseOnly ? typeAnnotations : declarationAnnotations).append(type, i, segmentEnd);
            }

            i = segmentEnd;
        }

        if (typeAnnotations == null) {
            return null;
        }

        // "@A@B String": the name of the last annotation of a group must not run into what follows it now.
        for (final StringBuilder annotations : new StringBuilder[] { declarationAnnotations, typeAnnotations }) {
            if (annotations.length() > 0 && Character.isJavaIdentifierPart(annotations.charAt(annotations.length() - 1))) {
                annotations.append(' ');
            }
        }

        return new String[] { declarationAnnotations.toString(), typeAnnotations.toString() };
    }

    /**
     * Whether the annotation of the given name, as written before a generated field type, is an annotation that is
     * applicable to type uses ({@code TYPE_USE}) but not to field declarations ({@code FIELD}), so that it has to follow
     * the qualifier of a qualified type ({@code java.lang.@A String}, JLS 9.7.4).
     *
     * <p>The name is resolved the way the generated source resolves it (read as javac reads it, without
     * identifier-ignorable characters, like the generated class name and the imports), and only where that is certain: a simple name (or
     * the first segment of a qualified one) through the single-type import of that simple name in
     * {@code classNamesToImport}; any other qualified name as written, a nested annotation by its canonical name. A simple
     * name that is not imported there (a type of the generated class's package, of an on-demand import or of
     * {@code java.lang}, whose annotations are all applicable to declarations) and a class neither the thread context
     * class loader nor this class's loader can load are not resolved, giving {@code false}. An annotation interface the
     * additional body declares at its top level, written by its simple name ({@code @A}) or qualified by the generated
     * class ({@code @<className>.A}), can't be loaded; its {@code @Target} is read from the body source instead (see
     * {@link #getTypeUseOnlyBodyAnnotationNames(List, String, Set, Collection)}). Any other name beginning with the
     * generated class or a type the body declares gives {@code false}. Resolving never fails the generation: a class
     * whose {@code @Target} can't be read (a broken class, or malformed annotations) gives {@code false} as well.</p>
     *
     * @param writtenAnnotationName the annotation name as written, without whitespace
     * @param className the generated class name
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param classNamesToImport the requested imports, or {@code null}
     * @param typeUseOnlyBodyAnnotationNames the names of the annotations the additional body declares for type uses only
     * @return {@code true} if the annotation is resolved and applicable to {@code TYPE_USE} but not to {@code FIELD}
     */
    private static boolean isTypeUseOnlyAnnotation(final String writtenAnnotationName, final String className, final Set<String> declaredTypeNames,
            final Collection<String> classNamesToImport, final Set<String> typeUseOnlyBodyAnnotationNames) {
        // WHY toJavacName: the names the body declares are held as javac reads them, and a class is loaded by that name;
        // the name written "@My<U+200B>Anno" was looked up as spelled, so a TYPE_USE-only annotation of the body (or
        // a loadable one) was not found and stayed before the qualifier, which javac rejects.
        final String annotationName = toJavacName(writtenAnnotationName);
        final int firstDot = annotationName.indexOf('.');
        final String firstSegment = firstDot < 0 ? annotationName : annotationName.substring(0, firstDot);

        // The generated class and its member types shadow imports and obscure packages, and can't be loaded yet.
        // WHY the body source is consulted: such an annotation always stayed before the qualifier, which javac rejects
        // for one declared with @Target(TYPE_USE) ("private @A java.lang.String status;").
        if (firstSegment.equals(toJavacName(className))) {
            return firstDot >= 0 && typeUseOnlyBodyAnnotationNames.contains(annotationName.substring(firstDot + 1));
        } else if (declaredTypeNames.contains(firstSegment)) {
            return firstDot < 0 && typeUseOnlyBodyAnnotationNames.contains(annotationName);
        }

        String importedName = null;

        for (final String classNameToImport : N.nullToEmpty(classNamesToImport)) {
            final String imported = classNameToImport == null ? "" : toJavacName(classNameToImport.trim());

            if (imported.endsWith("." + firstSegment) && imported.indexOf(' ') < 0) {
                if (importedName != null && !importedName.equals(imported)) {
                    return false; // ambiguous
                }

                importedName = imported;
            }
        }

        if (importedName == null && firstDot < 0) {
            return false; // not guessed
        }

        final Class<?> cls = loadClassByCanonicalNameQuietly(
                importedName == null ? annotationName : importedName + annotationName.substring(firstSegment.length()));

        try {
            final Target target = cls == null || !cls.isAnnotation() ? null : cls.getAnnotation(Target.class);

            if (target == null) {
                return false; // without @Target an annotation is not applicable to type uses
            }

            boolean typeUse = false;

            for (final ElementType elementType : target.value()) {
                if (elementType == ElementType.FIELD) {
                    return false;
                }

                typeUse |= elementType == ElementType.TYPE_USE;
            }

            return typeUse;
        } catch (RuntimeException | LinkageError | AnnotationFormatError e) {
            // WHY AnnotationFormatError: getAnnotation throws it (an Error, but no LinkageError) for a malformed annotation
            // class, such as one with two @Target annotations; it failed the generation, although an annotation whose
            // targets can't be read only stays before the qualifier.
            return false; // a broken annotation class
        }
    }

    /**
     * Returns the names of the annotation interfaces that the additional class body declares at its top level and that
     * are certainly applicable to type uses but not to field declarations: their {@code @Target} lists
     * {@code TYPE_USE} and not {@code FIELD}. An annotation interface without {@code @Target} is applicable to
     * declarations only, so it is not returned.
     *
     * <p>The declaration is read narrowly, and an annotation interface is left out on any doubt (it then stays before the
     * {@code java.lang.} qualifier, as an annotation that can't be resolved does): its head must consist of annotations
     * and modifiers followed by {@code @interface <name>}, the name being declared once in the body; its single
     * {@code @Target} must be written {@code @java.lang.annotation.Target}, or {@code @Target} when
     * {@code classNamesToImport} certainly imports that class (see
     * {@link #isSimpleNameCertainlyImported(String, String, String, Set, Collection)}), with one constant or a braced list
     * of constants, optionally after {@code value =}; and each constant must be written
     * {@code java.lang.annotation.ElementType.X}, {@code ElementType.X} when that class is certainly imported, or
     * {@code X} when {@code classNamesToImport} lists {@code static java.lang.annotation.ElementType.X} (or
     * {@code .*}) and no other import of a member named {@code X}. Nothing is returned when the body declares a type
     * named {@code java} (such a body is rejected before generation anyway, see
     * {@link #checkAdditionalFieldLombokCollisions(String, boolean, String, Collection)}).</p>
     *
     * @param bodyHeads the heads of the members with a body, see {@link #splitAdditionalClassBodyMembers(String)}
     * @param className the generated class name
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param classNamesToImport the requested imports, or {@code null}
     * @return the names of the body's annotation interfaces for type uses only, possibly empty
     */
    private static Set<String> getTypeUseOnlyBodyAnnotationNames(final List<String> bodyHeads, final String className, final Set<String> declaredTypeNames,
            final Collection<String> classNamesToImport) {
        if (declaredTypeNames.contains("java")) {
            return Collections.emptySet(); // "java.lang.annotation.Target" may mean a member of that type
        }

        Set<String> result = null;
        Boolean targetImported = null; // resolved on first use

        for (final String head : bodyHeads) {
            if (head.indexOf('@') < 0) {
                continue;
            }

            final String decl = blankJavaStringLiterals(head);
            final int len = decl.length();
            String name = null;
            String target = null;
            boolean understood = true;

            for (int i = 0; understood && i < len;) {
                if (Character.isWhitespace(decl.charAt(i))) {
                    i++;
                } else if (decl.charAt(i) == '@') {
                    int keyword = i + 1;

                    while (keyword < len && Character.isWhitespace(decl.charAt(keyword))) {
                        keyword++;
                    }

                    if (decl.startsWith("interface", keyword) && keyword + 9 < len && Character.isWhitespace(decl.charAt(keyword + 9))) {
                        name = decl.substring(keyword + 9).trim();
                        break;
                    }

                    final int afterAnnotation = skipLeadingJavaAnnotation(decl, i);

                    if (afterAnnotation <= i) {
                        understood = false;
                        break;
                    }

                    final String annotationName = getJavaAnnotationName(decl.substring(i, afterAnnotation));

                    if (annotationName.equals("Target") || annotationName.endsWith(".Target")) {
                        if (annotationName.equals("Target") && targetImported == null) {
                            targetImported = isSimpleNameCertainlyImported("Target", "java.lang.annotation.Target", className, declaredTypeNames,
                                    classNamesToImport);
                        }

                        // A second @Target, or one that is not certainly java.lang.annotation.Target, is not interpreted.
                        understood = target == null
                                && (annotationName.equals("Target") ? targetImported : annotationName.equals("java.lang.annotation.Target"));
                        target = decl.substring(i, afterAnnotation);
                    }

                    i = afterAnnotation;
                } else {
                    final int tokenStart = i;

                    while (i < len && Character.isJavaIdentifierPart(decl.charAt(i))) {
                        i++;
                    }

                    understood = JAVA_CLASS_MODIFIERS.contains(decl.substring(tokenStart, i));
                }
            }

            if (understood && name != null && target != null && Strings.isValidJavaIdentifier(name)
                    && isTypeUseOnlyTarget(target, className, declaredTypeNames, classNamesToImport)) {
                result = result == null ? new HashSet<>() : result;
                result.add(name);
            }
        }

        if (result == null) {
            return Collections.emptySet();
        }

        // A name declared more than once (which does not compile) is not interpreted.
        final Set<String> seen = new HashSet<>();

        for (final String head : bodyHeads) {
            final Matcher matcher = JAVA_TYPE_DECLARATION_PATTERN.matcher(blankJavaStringLiterals(head));

            while (matcher.find()) {
                if (!seen.add(matcher.group(1))) {
                    result.remove(matcher.group(1));
                }
            }
        }

        return result;
    }

    /**
     * Whether the given {@code @java.lang.annotation.Target} annotation, as written in the additional class body,
     * certainly lists {@code ElementType.TYPE_USE} and not {@code ElementType.FIELD}; see
     * {@link #getTypeUseOnlyBodyAnnotationNames(List, String, Set, Collection)} for the forms that are understood.
     *
     * @param target the annotation source, with empty string and character literals
     * @param className the generated class name
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param classNamesToImport the requested imports, or {@code null}
     * @return {@code false} if the annotation lists {@code FIELD}, doesn't list {@code TYPE_USE}, or is not understood
     */
    private static boolean isTypeUseOnlyTarget(final String target, final String className, final Set<String> declaredTypeNames,
            final Collection<String> classNamesToImport) {
        final int parenthesis = target.indexOf('(');

        if (parenthesis < 0) {
            return false;
        }

        String elements = WHITESPACE_PATTERN.matcher(target.substring(parenthesis + 1, target.length() - 1)).replaceAll("");

        if (elements.startsWith("value=")) {
            elements = elements.substring("value=".length());
        }

        if (elements.startsWith("{")) {
            if (!elements.endsWith("}")) {
                return false;
            }

            elements = elements.substring(1, elements.length() - (elements.endsWith(",}") ? 2 : 1));
        }

        if (elements.isEmpty()) {
            return false; // "@Target({})": applicable nowhere
        }

        final String qualifier = "java.lang.annotation.ElementType.";
        boolean typeUse = false;

        for (final String element : elements.split(",", -1)) {
            final String constant;

            if (element.startsWith(qualifier)) {
                constant = element.substring(qualifier.length());
            } else if (element.startsWith("ElementType.")) {
                if (!isSimpleNameCertainlyImported("ElementType", "java.lang.annotation.ElementType", className, declaredTypeNames, classNamesToImport)) {
                    return false;
                }

                constant = element.substring("ElementType.".length());
            } else {
                constant = element;
                boolean imported = false;

                // A statically imported constant: a field of that name in the generated class would shadow it, but it
                // is no enum constant, so "@Target(X)" does not compile then.
                for (final String classNameToImport : N.nullToEmpty(classNamesToImport)) {
                    // Compared as javac reads the import (see toJavacName), like the other requested imports.
                    final String name = classNameToImport == null ? "" : WHITESPACE_PATTERN.matcher(toJavacName(classNameToImport.trim())).replaceAll(" ");

                    if (name.equals("static " + qualifier + constant) || name.equals("static " + qualifier + "*")) {
                        imported = true;
                    } else if (name.endsWith("." + constant)) {
                        return false; // another member of that name
                    }
                }

                if (!imported) {
                    return false;
                }
            }

            if (!Strings.isValidJavaIdentifier(constant) || "FIELD".equals(constant)) {
                return false;
            }

            typeUse |= "TYPE_USE".equals(constant);
        }

        return typeUse;
    }

    /**
     * Loads, without initializing it, the class of the given canonical name by the thread context class loader or the
     * loader of this class, reading trailing segments as nested classes as needed ({@code p.Outer.A} as
     * {@code p.Outer$A}).
     *
     * @param canonicalName the canonical class name
     * @return the class, or {@code null} if it can't be loaded for whatever reason
     */
    private static Class<?> loadClassByCanonicalNameQuietly(final String canonicalName) {
        final ClassLoader[] loaders;

        try {
            loaders = new ClassLoader[] { Thread.currentThread().getContextClassLoader(), JdbcCodeGenerationUtil.class.getClassLoader() };
        } catch (final SecurityException e) {
            return null;
        }

        String name = canonicalName;

        while (true) {
            for (int i = 0; i < loaders.length; i++) {
                if (loaders[i] == null || (i > 0 && loaders[i] == loaders[0])) {
                    continue;
                }

                try {
                    return Class.forName(name, false, loaders[i]);
                } catch (ClassNotFoundException | LinkageError | RuntimeException e) {
                    // WHY everything but a VirtualMachineError is ignored: a missing or broken class only leaves the
                    // annotation's targets unknown, which keeps the annotation before the qualifier.
                }
            }

            final int lastDot = name.lastIndexOf('.');

            if (lastDot < 0) {
                return null;
            }

            name = name.substring(0, lastDot) + '$' + name.substring(lastDot + 1);
        }
    }

    /**
     * Checks one top-level member returned by {@link #splitTopLevelJavaMembers(String)}, as described by
     * {@link #checkAdditionalFieldLombokCollisions(String, boolean, String, Collection)}; a member that is not a plain field
     * declaration is ignored.
     *
     * @param member the member source, without its {@code ;}
     * @param builderExemptNames the names for which the builder class the body declares keeps Lombok from generating a
     *        colliding builder method (a builder method of such a name is not checked; see
     *        {@link #getBuilderExemptNames(JavaMembers, String, boolean, boolean)}), or {@code null} if the builder methods
     *        are not checked at all
     * @param objectShadowed whether the simple name {@code Object} may denote another type than {@code java.lang.Object}
     * @param lowerCaseDeclaredMethodNames the lower-cased names of the methods the body declares that can be called without
     *        arguments
     * @param className the generated class name, for the message
     * @throws IllegalArgumentException if a field of the member causes a collision
     */
    private static void checkAdditionalMemberLombokCollisions(final String member, final Set<String> builderExemptNames, final boolean objectShadowed,
            final Set<String> lowerCaseDeclaredMethodNames, final String className) throws IllegalArgumentException {
        for (final AdditionalBodyField field : parseAdditionalBodyFieldMember(member)) {
            if (field.isStatic() || field.carriesLombokAccessorAnnotation()) {
                // No Lombok accessor, or the accessor and builder method names are up to Lombok's annotation.
                return;
            }

            // Lombok's @Builder leaves out an initialized final field (@Builder.Default would bring it back, but a field
            // carrying a Lombok annotation is not checked).
            // WHY only the simple name: a field typed "java.lang.Object" means java.lang.Object however Object is shadowed,
            // so its Builder.equals(Object) still collides with equals(java.lang.Object).
            final boolean inBuilder = builderExemptNames != null && !builderExemptNames.contains(field.name()) && (!field.isFinal() || !field.initialized())
                    && !(objectShadowed && "equals".equals(field.name()) && "Object".equals(normalizeJavaType(field.type())));
            final String getterName = toLombokGetterName(field.name(), "boolean".equals(normalizeJavaType(field.type())));

            // Lombok generates no getter when the class declares a method of its name, ignoring case, that can be called
            // without arguments.
            checkLombokFieldMethodCollision(field.name(), field.type(),
                    lowerCaseDeclaredMethodNames.contains(getterName.toLowerCase(Locale.ROOT)) ? null : getterName, inBuilder ? field.name() : null, className,
                    true);
        }
    }

    /**
     * A field declared by a top-level member of the additional class body.
     *
     * @param name the field name
     * @param type the field type as written (with its annotations), including the array dimensions written after the name
     * @param isStatic whether the field is {@code static}
     * @param isFinal whether the field is {@code final}
     * @param isTransient whether the field is {@code transient}
     * @param initialized whether the field has an initializer
     * @param annotations the annotations written before or among the modifiers of the declaration
     */
    private record AdditionalBodyField(String name, String type, boolean isStatic, boolean isFinal, boolean isTransient, boolean initialized,
            List<String> annotations) {

        /** Whether the field carries an annotation that is, or may be, a Lombok annotation changing its accessors or builder methods. */
        boolean carriesLombokAccessorAnnotation() {
            for (final String annotation : annotations) {
                if (isLombokAccessorAnnotation(getJavaAnnotationName(annotation))) {
                    return true;
                }
            }

            return false;
        }
    }

    /**
     * Parses one top-level member returned by {@link #splitTopLevelJavaMembers(String)} as a field declaration. Array
     * dimensions after a variable name belong to its type ({@code long wait[]} declares a {@code long[]} field).
     *
     * @param member the member source, without its {@code ;}
     * @return the fields the member declares, in source order; empty if the member is not a field declaration (a method
     *         declaration without a body, an empty declaration) or can't be interpreted as one (a malformed annotation, a
     *         declaration that can't be parsed)
     */
    private static List<AdditionalBodyField> parseAdditionalBodyFieldMember(final String member) {
        final List<String> annotations = new ArrayList<>();
        String decl = member.trim();
        boolean isStatic = false;
        boolean isFinal = false;
        boolean isTransient = false;

        while (!decl.isEmpty()) {
            if (decl.charAt(0) == '@') {
                final int afterAnnotation = skipLeadingJavaAnnotation(decl, 0);

                if (afterAnnotation <= 0) {
                    return Collections.emptyList(); // a malformed annotation
                }

                annotations.add(decl.substring(0, afterAnnotation));
                decl = decl.substring(afterAnnotation).trim();
                continue;
            }

            int tokenEnd = 0;

            while (tokenEnd < decl.length() && Character.isJavaIdentifierPart(decl.charAt(tokenEnd))) {
                tokenEnd++;
            }

            final String token = decl.substring(0, tokenEnd);

            if (!JAVA_FIELD_MODIFIERS.contains(token)) {
                break;
            }

            isStatic |= "static".equals(token);
            isFinal |= "final".equals(token);
            isTransient |= "transient".equals(token);
            decl = decl.substring(tokenEnd).trim();
        }

        final String declarationHead = stripLeadingAndInlineAnnotations(stripJavaInitializer(decl));

        if (decl.isEmpty() || declarationHead.indexOf('(') >= 0 || declarationHead.indexOf('{') >= 0) {
            return Collections.emptyList(); // not a field: a method declaration without a body
        }

        final List<Tuple3<String, String, Boolean>> fields;

        try {
            fields = parseAdditionalFieldDeclaration(decl, false);
        } catch (final IllegalArgumentException e) {
            return Collections.emptyList(); // not a field declaration this scan can interpret
        }

        final List<String> declarators = splitJavaDeclarators(decl);
        final List<AdditionalBodyField> result = new ArrayList<>(fields.size());

        for (int i = 0; i < fields.size(); i++) {
            final Tuple3<String, String, Boolean> field = fields.get(i);
            final String declarator = declarators.get(i);
            final String uninitialized = stripJavaInitializer(declarator);
            final boolean initialized = uninitialized.length() < declarator.trim().length();
            // "long wait[]" declares a long[] field: the dimensions after the name belong to the type.
            final String nameDimensions = uninitialized.substring(stripTrailingArrayBrackets(uninitialized).length());
            final String fieldType = WHITESPACE_PATTERN.matcher(field._1).replaceAll(" ")
                    + "[]".repeat((int) nameDimensions.chars().filter(ch -> ch == '[').count());

            result.add(new AdditionalBodyField(field._2, fieldType, isStatic, isFinal, isTransient, initialized, annotations));
        }

        return result;
    }

    /**
     * Rejects, as a best effort, a field named {@code java} when the code Lombok generates for the class refers to a
     * {@code java.*} type in an expression, where a field of that name obscures the top-level package (JLS 6.4.2; a
     * qualified type name used as a type, such as a field type, is not affected). {@code @Data}, which is always emitted,
     * generates such code for:
     * <ul>
     * <li>a {@code float} or {@code double} field, in {@code equals}/{@code hashCode}
     * ({@code java.lang.Float.compare(...)}, {@code java.lang.Double.doubleToLongBits(...)});</li>
     * <li>an array field, in {@code equals}/{@code hashCode} and in {@code toString}
     * ({@code java.util.Arrays.equals(...)}, {@code java.util.Arrays.toString(...)}).</li>
     * </ul>
     *
     * <p>WHY: a class named {@code java} is rejected for obscuring the package, but a column named {@code java} next to
     * a REAL, DOUBLE or binary column (or the body field {@code private int java;}) broke the same generated code
     * ("float cannot be dereferenced"). Without a {@code float}, {@code double} or array field the class compiles, so
     * the name alone is not rejected.</p>
     *
     * <p>Only the certain cases are rejected: a generated field counts as a {@code float}/{@code double}/array field
     * unless its name begins with {@code $} (Lombok leaves such a field out of {@code equals}, {@code hashCode} and
     * {@code toString}); a field of the additional body counts as the field named {@code java} when it is a top-level
     * field (also a {@code static} one), and as a {@code float}/{@code double}/array field when it is a plain one, that
     * is not {@code static}, not named with a leading {@code $} and without a Lombok annotation (which may exclude it
     * from the generated methods); a {@code transient} one counts only as an array field, for {@code toString}. The
     * methods the body declares keep Lombok from generating {@code equals} and {@code hashCode} when one is named
     * {@code equals} and can be called with one argument, or is named {@code hashCode} and can be called without
     * arguments, and from generating {@code toString} when one is named {@code toString} and can be called without
     * arguments (see {@link #mayBeCallableWithArguments(String, int, int)}: a varargs parameter takes any number of
     * arguments, a receiver parameter doesn't count), unless it certainly carries Lombok's {@code @Tolerate} (see
     * {@link #carriesLombokTolerate(String, boolean)}); the fields are not counted for those methods then. A
     * {@code canEqual} method, which replaces only Lombok's {@code canEqual}, and methods of these names with other
     * parameters (such as {@code static boolean equals(Object a, Object b)} or {@code toString(int indent)}) don't
     * count. The {@code toString} of Lombok's builder class, which prints every array field of the builder the same
     * way, is not taken into account (a miss leaves the source uncompilable, as before).</p>
     *
     * @param className the generated class name, for the message
     * @param javaFieldNames the names of the generated fields, as javac reads them
     * @param fieldTypes the emitted types of the generated fields, parallel to {@code javaFieldNames}
     * @param columnNames the column names of the generated fields, parallel to {@code javaFieldNames}
     * @param additionalBody the top-level members of the additional class body (see
     *        {@link #splitAdditionalClassBodyMembers(String)}), or {@code null} if there is none
     * @param tolerateImported whether the simple name {@code Tolerate} certainly denotes Lombok's annotation
     * @throws IllegalArgumentException if a field named {@code java} certainly breaks the code Lombok generates
     */
    private static void checkFieldNamedJavaObscuresNoPackage(final String className, final List<String> javaFieldNames, final List<String> fieldTypes,
            final List<String> columnNames, final JavaMembers additionalBody, final boolean tolerateImported) throws IllegalArgumentException {
        final int generatedIndex = javaFieldNames.indexOf("java");

        if (generatedIndex < 0 && (additionalBody == null || additionalBody.source().indexOf("java") < 0)) {
            return; // no field named java: nothing to scan
        }

        boolean additionalField = false;
        boolean equalsGenerated = true;
        boolean toStringGenerated = true;
        final List<AdditionalBodyField> additionalFields = new ArrayList<>();

        if (additionalBody != null) {
            for (final String member : additionalBody.members()) {
                for (final AdditionalBodyField field : parseAdditionalBodyFieldMember(member)) {
                    additionalField |= "java".equals(field.name());
                    additionalFields.add(field);
                }
            }

            if (generatedIndex < 0 && !additionalField) {
                return;
            }

            for (final List<String> sources : List.of(additionalBody.bodyHeads(), additionalBody.members())) {
                for (final String source : sources) {
                    final String blanked = blankJavaStringLiterals(source);

                    if (JAVA_TYPE_DECLARATION_PATTERN.matcher(blanked).find()) {
                        continue; // a nested type (a record's head has a parameter list too)
                    }

                    final String decl = stripLeadingAndInlineAnnotations(blanked);
                    final String methodName = getJavaMethodDeclarationName(decl);

                    // WHY the parameters and @Tolerate count: Lombok skips equals/hashCode only for a method equals that
                    // can be called with one argument or hashCode without arguments, and toString only for a toString()
                    // callable without arguments, ignoring a method annotated @Tolerate; a canEqual method replaces only
                    // Lombok's canEqual. Any method of these names (and canEqual) counted, so "static boolean
                    // equals(Object a, Object b)" or "toString(int indent)" next to a field java was accepted while Lombok
                    // still generated the methods that don't compile ("int cannot be dereferenced").
                    if (methodName == null || carriesLombokTolerate(blanked, tolerateImported)) {
                        continue;
                    }

                    final int parenthesis = decl.indexOf('(');

                    if (("equals".equals(methodName) && mayBeCallableWithArguments(decl, parenthesis, 1))
                            || ("hashCode".equals(methodName) && mayBeCallableWithoutArguments(decl, parenthesis))) {
                        equalsGenerated = false;
                    } else if ("toString".equals(methodName) && mayBeCallableWithoutArguments(decl, parenthesis)) {
                        toStringGenerated = false;
                    }
                }
            }
        }

        if ((generatedIndex < 0 && !additionalField) || (!equalsGenerated && !toStringGenerated)) {
            return;
        }

        String brokenBy = null;

        for (int i = 0, size = fieldTypes.size(); i < size && brokenBy == null; i++) {
            // WHY: Lombok leaves a field whose name begins with '$' out of equals, hashCode and toString, as the body's
            // fields below are; a generated "$data" byte[] next to a field java compiles, and was rejected.
            if (javaFieldNames.get(i).startsWith("$")) {
                continue;
            }

            final String type = normalizeJavaType(fieldTypes.get(i));

            if (type.endsWith("]") || (equalsGenerated && Strings.equalsAny(type, "float", "double"))) {
                brokenBy = "generated field '" + javaFieldNames.get(i) + "' of type '" + fieldTypes.get(i) + "'";
            }
        }

        for (int i = 0, size = additionalFields.size(); i < size && brokenBy == null; i++) {
            final AdditionalBodyField field = additionalFields.get(i);

            if (field.isStatic() || field.name().startsWith("$") || field.annotations().stream().anyMatch(JdbcCodeGenerationUtil::mayBeLombokAnnotation)) {
                continue;
            }

            final String type = normalizeJavaType(field.type());

            if (type.endsWith("]") ? (toStringGenerated || (equalsGenerated && !field.isTransient()))
                    : (equalsGenerated && !field.isTransient() && Strings.equalsAny(type, "float", "double"))) {
                brokenBy = "additional field '" + field.name() + "' of type '" + field.type() + "'";
            }
        }

        if (brokenBy != null) {
            throw new IllegalArgumentException(
                    (generatedIndex >= 0 ? "Generated field 'java' for column '" + columnNames.get(generatedIndex) + "'" : "Additional field 'java'")
                            + " in entity class '" + className + "' obscures top-level package 'java' in the code Lombok @Data generates for " + brokenBy
                            + " (such as java.lang.Double.compare(...) or java.util.Arrays.equals(...))"
                            + (generatedIndex >= 0 ? ". Override EntityCodeConfig.fieldNameConverter or customFieldMappings"
                                    : ". Rename the field in EntityCodeConfig.additionalClassBodySource"));
        }
    }

    /**
     * Whether the given annotation source is, or may be, a Lombok annotation: its name is {@code lombok.}-qualified, or
     * its first or last segment names a Lombok annotation that may exclude a field from the generated {@code equals},
     * {@code hashCode} or {@code toString} ({@code EqualsAndHashCode.Exclude}, {@code ToString.Exclude}, {@code Exclude},
     * ...), or change how it is used there ({@code Getter}).
     *
     * @param annotation the annotation source, beginning with {@code @}
     * @return {@code true} if the field carrying it is not counted by
     *         {@link #checkFieldNamedJavaObscuresNoPackage(String, List, List, List, JavaMembers, boolean)}
     */
    private static boolean mayBeLombokAnnotation(final String annotation) {
        final String name = getJavaAnnotationName(annotation);

        return name.startsWith("lombok.") || name.startsWith("EqualsAndHashCode") || name.startsWith("ToString")
                || Strings.equalsAny(name, "Exclude", "Include", "Getter");
    }

    /**
     * Whether the given field annotation name (as returned by {@link #getJavaAnnotationName(String)}) is, or may be, a
     * Lombok annotation that changes the accessors or builder methods Lombok generates for the field: any
     * {@code lombok.}-qualified name, and the simple or partially qualified name of such a Lombok annotation
     * ({@code Getter}, {@code Setter}, {@code Accessors}, {@code Singular}, {@code Builder.Default}, {@code Default},
     * {@code Builder.ObtainVia}, {@code ObtainVia}, {@code With}, {@code Wither}, {@code WithBy}, {@code Delegate},
     * {@code NonFinal}, {@code PackagePrivate}, {@code FieldNameConstants.Include}/{@code Exclude}, {@code Tolerate}),
     * whichever type it denotes. Lombok's {@code NonNull}, {@code EqualsAndHashCode.Exclude}/{@code Include} and
     * {@code ToString.Exclude}/{@code Include}, also {@code lombok.}-qualified, don't count: they change no accessor or
     * builder method name (and the simple name {@code NonNull} is shared by many non-Lombok annotations).
     *
     * @param annotationName the annotation name, without whitespace
     * @return {@code true} if a field carrying the annotation is not checked for Lombok collisions
     */
    private static boolean isLombokAccessorAnnotation(final String annotationName) {
        if (annotationName.startsWith("lombok.")) {
            return !LOMBOK_ACCESSOR_NEUTRAL_ANNOTATION_NAMES.contains(annotationName.substring("lombok.".length()));
        }

        return LOMBOK_ACCESSOR_ANNOTATION_NAMES.contains(annotationName);
    }

    /**
     * Returns the name of the method or constructor a top-level member (or the head of a member with a body) declares:
     * the identifier before the first parenthesis after its annotations, unless a {@code =} precedes it (a field
     * initializer).
     *
     * @param member the member source, or the head of a member with a body
     * @return the declared name, or {@code null} if the member declares no method or constructor
     */
    private static String getJavaMethodDeclarationName(final String member) {
        final String decl = stripLeadingAndInlineAnnotations(member);
        final int parenthesis = decl.indexOf('(');

        if (parenthesis <= 0 || decl.lastIndexOf('=', parenthesis) >= 0) {
            return null;
        }

        int end = parenthesis;

        while (end > 0 && Character.isWhitespace(decl.charAt(end - 1))) {
            end--;
        }

        int start = end;

        while (start > 0 && Character.isJavaIdentifierPart(decl.charAt(start - 1))) {
            start--;
        }

        return start < end ? decl.substring(start, end) : null;
    }

    /**
     * The top-level members of a class body source, as split by {@link #splitTopLevelJavaMembers(String)}.
     *
     * @param source the scanned class body source
     * @param members the members ending with {@code ;} (field declarations, and method declarations without a body), each
     *        without its {@code ;} and with its comments replaced by spaces, in source order
     * @param bodyHeads the head of each member with a body (its source before the body's <code>{</code>, with its comments
     *        replaced by spaces), in source order
     * @param bodies for each head, the range of that member's body in {@code source}: the index after its <code>{</code>,
     *        the index of its <code>}</code> ({@code -1} for a body left open until the end of the source), and {@code 1}
     *        if the body holds nothing but whitespace and comments, otherwise {@code 0}
     * @param complete whether the source was split to its end: no parenthesis, brace, literal or block comment was left
     *        open, and nothing but whitespace and comments follows the last member
     */
    private record JavaMembers(String source, List<String> members, List<String> bodyHeads, List<int[]> bodies, boolean complete) {

        /** Whether the body of the given head is closed and holds nothing but whitespace and comments. */
        boolean isEmptyBody(final int headIndex) {
            return bodies.get(headIndex)[2] != 0;
        }
    }

    /**
     * Splits a class body source into its top-level members ending with {@code ;} (field declarations, and method
     * declarations without a body), each without its {@code ;}, with its comments replaced by spaces, and with the
     * annotations and modifiers that begin it, also on preceding lines. A member with a body (a nested type, method,
     * constructor or initializer block, whose body begins with a top-level <code>{</code> not preceded by a top-level
     * {@code =}) ends with that body and is left out of them: only its head and the range of its body are returned.
     * Braces after a top-level {@code =} (an array initializer, an anonymous class or lambda body) belong to the
     * initializer. Delimiters inside string and character literals (which end on their line), comments, and parentheses
     * (annotation arguments) don't end a member. The source after a parenthesis, brace or block comment left open until
     * its end is left out.
     *
     * @param source the class body source, without text blocks
     * @return the members, the heads and body ranges of the members with a body, and whether the source was split to its end
     */
    private static JavaMembers splitTopLevelJavaMembers(final String source) {
        final List<String> members = new ArrayList<>();
        final List<String> bodyHeads = new ArrayList<>();
        final List<int[]> bodies = new ArrayList<>();
        final StringBuilder member = new StringBuilder();
        int parenthesisDepth = 0;
        int braceDepth = 0;
        boolean inBody = false;
        boolean bodyBlank = false; // whether the current body held only whitespace and comments so far
        boolean inInitializer = false;
        boolean openComment = false;
        char quote = 0;

        // WHY nothing of a body is copied: only its range and whether it is blank are needed, and the bodies are most of a
        // class body source. Whether a body is blank is tracked while scanning it (a comment counts as blank); copying
        // every body into the member buffer, and once more to test it, allocated more than the source's size.
        for (int i = 0, len = source.length(); i < len; i++) {
            final char ch = source.charAt(i);

            if (quote != 0) {
                if (!inBody) {
                    member.append(ch);
                }

                if (ch == '\\' && i + 1 < len) {
                    i++;

                    if (!inBody) {
                        member.append(source.charAt(i));
                    }
                } else if (ch == quote || ch == '\n' || ch == '\r') {
                    quote = 0;
                }

                continue;
            }

            if (ch == '/' && i + 1 < len && source.charAt(i + 1) == '/') {
                while (i + 1 < len && source.charAt(i + 1) != '\n' && source.charAt(i + 1) != '\r') {
                    i++;
                }

                if (!inBody) {
                    member.append(' ');
                }

                continue;
            }

            if (ch == '/' && i + 1 < len && source.charAt(i + 1) == '*') {
                final int commentEnd = source.indexOf("*/", i + 2);

                if (commentEnd < 0) {
                    openComment = true;
                    break; // an unclosed comment runs to the end of the source
                }

                if (!inBody) {
                    member.append(' ');
                }

                i = commentEnd + 1;
                continue;
            }

            if (inBody) {
                // Only the braces (outside literals and comments) matter inside a body.
                if (ch == '}' && --braceDepth == 0) {
                    final int[] body = bodies.get(bodies.size() - 1);
                    body[1] = i;
                    body[2] = bodyBlank ? 1 : 0;
                    member.setLength(0);
                    inBody = false;
                    inInitializer = false;
                    parenthesisDepth = 0;
                    continue;
                }

                if (ch == '"' || ch == '\'') {
                    quote = ch;
                } else if (ch == '{') {
                    braceDepth++;
                }

                bodyBlank &= Character.isWhitespace(ch);
                continue;
            }

            if (ch == '"' || ch == '\'') {
                quote = ch;
            } else if (ch == '(') {
                parenthesisDepth++;
            } else if (ch == ')' && parenthesisDepth > 0) {
                parenthesisDepth--;
            } else if (ch == '{') {
                inBody = braceDepth++ == 0 && parenthesisDepth == 0 && !inInitializer;

                if (inBody) {
                    bodyHeads.add(member.toString());
                    bodies.add(new int[] { i + 1, -1, 0 });
                    bodyBlank = true;
                    continue;
                }
            } else if (ch == '}' && braceDepth > 0) {
                braceDepth--;
            } else if (ch == '=' && parenthesisDepth == 0 && braceDepth == 0) {
                inInitializer = true;
            } else if (ch == ';' && parenthesisDepth == 0 && braceDepth == 0) {
                members.add(member.toString());
                member.setLength(0);
                inInitializer = false;
                continue;
            }

            member.append(ch);
        }

        final boolean complete = !openComment && !inBody && quote == 0 && parenthesisDepth == 0 && braceDepth == 0 && Strings.isBlank(member);

        return new JavaMembers(source, members, bodyHeads, bodies, complete);
    }

    /**
     * Returns the name of the given annotation source (beginning with {@code @}), without whitespace, such as
     * {@code lombok.Getter}.
     *
     * @param annotation the annotation source
     * @return the annotation name
     */
    private static String getJavaAnnotationName(final String annotation) {
        final int parenthesis = annotation.indexOf('(');

        return WHITESPACE_PATTERN.matcher(parenthesis < 0 ? annotation.substring(1) : annotation.substring(1, parenthesis)).replaceAll("");
    }

    /**
     * Returns the name of the getter Lombok generates for a field without {@code @Accessors}.
     *
     * @param fieldName the field name
     * @param isBoolean whether the field type is {@code boolean}
     * @return the getter name
     */
    private static String toLombokGetterName(final String fieldName, final boolean isBoolean) {
        if (isBoolean && fieldName.length() > 2 && fieldName.startsWith("is") && !Character.isLowerCase(fieldName.charAt(2))) {
            return fieldName; // Lombok doesn't double the "is" of "isActive"
        }

        return (isBoolean ? "is" : "get") + Character.toTitleCase(fieldName.charAt(0)) + fieldName.substring(1);
    }

    /**
     * Returns the given Java type source without comments, annotations and whitespace, such as {@code java.lang.Object}
     * or {@code long[]}.
     *
     * @param type the type source
     * @return the normalized type
     */
    private static String normalizeJavaType(final String type) {
        // WHY the comments: a fieldTypeConverter may return "long /* epoch millis */" or "boolean /* primitive */", which is
        // the type long or boolean; compared with its comment, a long field named wait passed the builder check and a
        // boolean field named Class was rejected for a getter getClass() (Lombok generates isClass()).
        return WHITESPACE_PATTERN.matcher(stripLeadingAndInlineAnnotations(stripJavaTypeComments(type))).replaceAll("");
    }

    /**
     * Replaces each comment of a type source by a space; comment markers inside the string and character literals of its
     * annotation arguments are kept. Unlike {@link #stripJavaComments(String)}, the source may span lines: a line comment
     * ends at its line terminator.
     *
     * @param type the type source
     * @return the type source without comments, or {@code type} itself if it has none
     */
    private static String stripJavaTypeComments(final String type) {
        if (type.indexOf('/') < 0) {
            return type;
        }

        final StringBuilder sb = new StringBuilder(type.length());

        for (int i = 0, len = type.length(); i < len;) {
            final char ch = type.charAt(i);

            if (ch == '"' || ch == '\'') {
                final int end = skipJavaLiteral(type, i);
                sb.append(type, i, end);
                i = end;
            } else if (isJavaCommentStart(type, i)) {
                if (type.charAt(i + 1) == '/') {
                    while (i < len && type.charAt(i) != '\n' && type.charAt(i) != '\r') {
                        i++;
                    }
                } else {
                    final int end = type.indexOf("*/", i + 2);
                    i = end < 0 ? len : end + 2;
                }

                sb.append(' ');
            } else {
                sb.append(ch);
                i++;
            }
        }

        return sb.toString();
    }

    /**
     * Rejects a custom field type that cannot appear in generated source.
     *
     * <p>WHY the accessibility check depends on {@code packageName}: a package-private type (or a non-private nested type of
     * one) is accessible from an entity generated into its own package, so rejecting every non-public type in the
     * {@code FieldMapping} constructor broke such configurations, which generated compilable code. The constructor does
     * not know the target package and passes {@code null}; generation passes the configured package for each mapping
     * applied to a generated field.</p>
     *
     * @param fieldType the custom field type; {@code null} means no custom type
     * @param packageName the package the entity is generated into ({@code ""} for the unnamed package), or {@code null} to
     *        skip the accessibility check
     * @throws IllegalArgumentException if {@code fieldType} is {@code void.class}, lacks a canonical name, or is not
     *         accessible from {@code packageName} (a type, or array component type, in the unnamed package is not accessible
     *         from a named package)
     */
    private static void checkCustomFieldType(final Class<?> fieldType, final String packageName) throws IllegalArgumentException {
        if (fieldType == null) {
            return;
        }

        if (fieldType == void.class) {
            throw new IllegalArgumentException("FieldMapping.fieldType cannot be void.class");
        }

        if (fieldType.getCanonicalName() == null) {
            throw new IllegalArgumentException("FieldMapping.fieldType must have a canonical name: " + fieldType);
        }

        Class<?> componentType = fieldType;

        while (componentType.isArray()) {
            componentType = componentType.getComponentType();
        }

        if (packageName == null || componentType.isPrimitive()) {
            return;
        }

        final boolean samePackage = packageName.equals(componentType.getPackageName());

        // WHY: a type in the unnamed package can't be imported or named from a named package (JLS 7.5), even when public,
        // so the generated entity did not compile.
        if (!samePackage && componentType.getPackageName().isEmpty()) {
            throw new IllegalArgumentException("FieldMapping.fieldType in the unnamed package can't be referenced from generated source in package '"
                    + packageName + "': " + fieldType.getCanonicalName());
        }

        for (Class<?> enclosingType = componentType; enclosingType != null; enclosingType = enclosingType.getEnclosingClass()) {
            final int modifiers = enclosingType.getModifiers();

            if (!Modifier.isPublic(modifiers) && (!samePackage || Modifier.isPrivate(modifiers))) {
                throw new IllegalArgumentException(
                        "FieldMapping.fieldType must be accessible from generated source in package '" + packageName + "': " + fieldType.getCanonicalName());
            }
        }
    }

    /**
     * Generates an entity class from the column metadata of the given result set.
     * Primary keys are auto-detected from database metadata when no configured id field matches.
     * SQL identifier delimiters are decoded before the lookup; unquoted parts follow the database's identifier case-folding rules.
     * A two-part name is looked up as {@code schema.table}, or as {@code catalog.table} on databases that support catalogs but not
     * schemas in table definitions (for example MySQL).
     *
     * @param entityName the entity or table name: with surrounding whitespace and control characters removed, it is emitted as the {@code @Table}
     *        name and passed to the field name/type converters; it is also the source of the class name unless {@code config.className} is set, and
     *        the name primary keys are looked up under when no configured id field matches a generated field
     * @param rs the result set whose column metadata defines the generated fields
     * @param config the configuration for customizing the generated entity class. If {@code null}, default configuration is used
     * @return the generated entity class as a string containing the complete Java source code
     * @throws IllegalArgumentException if {@code entityName} is {@code null}, blank or only whitespace and control characters, {@code rs} is {@code null},
     *         {@code config.customFieldMappings} contains a {@code null} element, {@code config.fieldTypeAnnotationArguments} contains a
     *         {@code null} element, a {@code null} or blank target name or a {@code null} annotation argument, {@code config.srcDir} is non-empty
     *         but blank, or the configuration cannot produce valid Java source (for example, generated names are invalid or collide, an annotation
     *         is unusable, or a field is both read-only and non-updatable).
     *         Also thrown when the column metadata can't produce valid source: a column's label (or, when the label
     *         is {@code null} or empty, its name) is {@code null} or blank; a
     *         column name has leading or trailing whitespace while the abacus or JPA ({@code javax}/{@code jakarta.persistence})
     *         {@code @Column} annotation is emitted; the type of a {@code config.customFieldMappings} entry applied to a generated
     *         column is not accessible from {@code config.packageName} (also when it is in the unnamed package and
     *         {@code config.packageName} is set); or {@code config.className} obscures the package of a
     *         qualified type or annotation name the generator emits or finds in a field of {@code config.additionalClassBodySource}
     *         (for example class {@code com} with a field of type {@code com.acme.Money}, or with a built-in annotation emitted qualified,
     *         such as {@code @com.landawn.abacus.annotation.ReadOnly}; the additional class body is checked as a best effort, see
     *         {@code EntityCodeConfig.className}).
     * @throws UncheckedSQLException if reading {@code rs}'s column metadata fails, or if looking up the primary-key metadata through the
     *         statement/connection behind {@code rs} fails
     * @throws UncheckedIOException if {@code config.srcDir} is set and writing the generated source file fails
     */
    static String generateEntityClass(final String entityName, final ResultSet rs, final EntityCodeConfig config)
            throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        checkEntityNameNotBlank(entityName, cs.entityName);
        N.checkArgNotNull(rs, cs.rs);

        return generateEntityClass(entityName, rs, null, null, config, false);
    }

    /**
     * Generates an entity class from column metadata obtained either from an executed result set or from a prepared
     * statement that was described without being executed.
     *
     * @param entityName the entity or table name: with surrounding whitespace and control characters removed, it is emitted as the {@code @Table}
     *        name and passed to the field name/type converters; it is also the source of the class name unless {@code config.className} is set, and
     *        the name primary keys are looked up under when no configured id field matches a generated field
     * @param rs the executed result set, or {@code null} when {@code preparedMetadata} is supplied
     * @param preparedMetadata the column metadata of a described prepared statement, or {@code null} to read it from {@code rs}
     * @param sourceConnection the connection used for the primary-key lookup, or {@code null} to use the connection of
     *        {@code rs}'s statement; required when {@code rs} is {@code null} for primary keys to be detected
     * @param config the configuration for customizing the generated entity class. If {@code null}, default configuration is used
     * @param configChecked {@code true} if {@link #checkEntityCodeConfig(String, EntityCodeConfig)} was already executed by the caller
     * @return the generated entity class as a string containing the complete Java source code
     * @throws IllegalArgumentException if {@code config.customFieldMappings} or {@code config.fieldTypeAnnotationArguments} contains a {@code null}
     *         element, or the configuration cannot produce valid Java source
     * @throws UncheckedSQLException if reading the column metadata or looking up the primary-key metadata fails
     * @throws UncheckedIOException if {@code config.srcDir} is set and writing the generated source file fails
     */
    private static String generateEntityClass(final String entityName, final ResultSet rs, final ResultSetMetaData preparedMetadata,
            final Connection sourceConnection, final EntityCodeConfig config, final boolean configChecked)
            throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        if (!configChecked) {
            checkEntityCodeConfig(entityName, config);
        }

        final EntityCodeConfig configToUse = N.defaultIfNull(config, defaultEntityCodeConfig);

        final String className = configToUse.getClassName();
        final String packageName = configToUse.getPackageName();
        final String srcDir = configToUse.getSrcDir();

        final BiFunction<String, String, String> fieldNameConverter = N.defaultIfNull(configToUse.getFieldNameConverter(), (tn, cn) -> Strings.toCamelCase(cn));

        final QuadFunction<String, String, String, String, String> fieldTypeConverter = configToUse.getFieldTypeConverter();

        final Map<String, EntityCodeConfig.FieldMapping> customFieldMappingMap = N.toMap(N.nullToEmpty(configToUse.getCustomFieldMappings()),
                mapping -> mapping.columnName().toLowerCase(Locale.ROOT));

        final List<Tuple2<String, String>> fieldTypeAnnotationArgs = N.nullToEmpty(configToUse.getFieldTypeAnnotationArguments());
        final Map<String, Tuple2<String, String>> fieldTypeAnnotationArgumentMap = N.toMap(fieldTypeAnnotationArgs, tp -> tp._1);

        final Set<String> readOnlyFields = configToUse.getReadOnlyFields() == null ? new HashSet<>() : new HashSet<>(configToUse.getReadOnlyFields());

        final Set<String> nonUpdatableFields = configToUse.getNonUpdatableFields() == null ? new HashSet<>()
                : new HashSet<>(configToUse.getNonUpdatableFields());

        final Set<String> idFields = configToUse.getIdFields() == null ? new HashSet<>() : new HashSet<>(configToUse.getIdFields());

        final Class<? extends Annotation> tableAnnotationClass = configToUse.getTableAnnotationClass() == null ? Table.class
                : configToUse.getTableAnnotationClass();

        final Class<? extends Annotation> columnAnnotationClass = configToUse.getColumnAnnotationClass() == null ? Column.class
                : configToUse.getColumnAnnotationClass();

        final Class<? extends Annotation> idAnnotationClass = configToUse.getIdAnnotationClass() == null ? Id.class : configToUse.getIdAnnotationClass();

        final String tableAnnotationClassName = ClassUtil.getCanonicalClassName(tableAnnotationClass);
        final String columnAnnotationClassName = ClassUtil.getCanonicalClassName(columnAnnotationClass);
        final String idAnnotationClassName = ClassUtil.getCanonicalClassName(idAnnotationClass);

        final boolean isJavaPersistenceTable = "javax.persistence.Table".equals(tableAnnotationClassName)
                || "jakarta.persistence.Table".equals(tableAnnotationClassName);
        final boolean isJavaPersistenceColumn = "javax.persistence.Column".equals(columnAnnotationClassName)
                || "jakarta.persistence.Column".equals(columnAnnotationClassName);
        final boolean isJavaPersistenceId = "javax.persistence.Id".equals(idAnnotationClassName) || "jakarta.persistence.Id".equals(idAnnotationClassName);
        final boolean isAbacusTable = Table.class.getCanonicalName().equals(tableAnnotationClassName);
        final boolean isAbacusColumn = Column.class.getCanonicalName().equals(columnAnnotationClassName);
        final boolean isAbacusId = Id.class.getCanonicalName().equals(idAnnotationClassName);

        // Explicit imports can be used by the additional body even when another annotation is configured. Custom
        // annotations are emitted fully qualified; only the built-in annotations imported by simple name can clash.
        final Set<String> requestedImports = new HashSet<>(N.nullToEmpty(configToUse.getClassNamesToImport()));

        // Already validated by checkEntityCodeConfig, like the annotation classes, package name and read-only/non-updatable conflicts.
        // WHY toJavacName: the name javac reads (without identifier-ignorable characters, JLS 3.8) is the one checked, emitted
        // and used for the file name. A configured "Us<U+200B>er" declares the class User: as spelled, it passed the checks
        // against the imports ("Da<U+200B>ta" next to "import lombok.Data;") and the java.lang types it shadows, and was
        // written to a file javac rejects ("class User is public, should be declared in a file named User.java").
        final String finalClassName = toJavacName(Strings.isEmpty(className) ? deriveClassName(entityName) : className);
        // The single normalized entity name used for @Table, the converters and the primary-key lookup (deriveClassName
        // normalizes the same way): the @Table name must be the table the PK lookup searched, or a name that differs only in
        // a stripped character would emit @Table("users") but look up (and derive the class name from) U+0001 + "users".
        final String strippedEntityName = stripSurroundingWhitespaceAndControlChars(entityName);

        final String additionalClassBodySource = configToUse.getAdditionalClassBodySource();

        // (type, fieldName, skipInCopy): static/final fields can't be re-assigned by the generated copy(). java.util imports
        // are derived from every recognized declaration outside comments and text blocks (fields of a nested type need them
        // too), but copy() may only assign top-level fields: an assignment to a member of a nested type or anonymous class
        // body doesn't compile.
        // WHY translateJavaUnicodeEscapes: javac translates Unicode escapes before lexing, so the body is parsed as javac reads
        // it. On the raw source, a string literal delimited by the escape backslash-u0022 was not seen as one: a ';' in it
        // split off its content as a declaration that copy() assigned (a literal "; private long wait;" made
        // "copy.wait = this.wait;", which did not compile), and a ',' in it a malformed declarator. The translated names and
        // types are the ones javac sees, so the copy() assignments compile.
        final String translatedAdditionalClassBodySource = Strings.isEmpty(additionalClassBodySource) ? additionalClassBodySource
                : translateJavaUnicodeEscapes(additionalClassBodySource);

        final List<Tuple3<String, String, Boolean>> additionalFields = Strings.isEmpty(additionalClassBodySource) ? Collections.emptyList()
                : parseAdditionalFields(Stream.of(getSourceCodeLines(translatedAdditionalClassBodySource, false)));

        final List<Tuple3<String, String, Boolean>> copyableAdditionalFields = Strings.isEmpty(additionalClassBodySource) ? Collections.emptyList()
                : (configToUse.isGenerateCopyMethod() ? parseAdditionalFields(Stream.of(getSourceCodeLines(translatedAdditionalClassBodySource, true)))
                        : Collections.emptyList());

        // WHY: Lombok generates no getter for a generated field either when the class declares a method of its name ignoring
        // case that can be called without arguments ("public String getclass()" next to a generated field "Class" compiles,
        // "getclass(int a)" does not), as the additional-body check honors.
        // Likewise, when the body declares the builder class (<className>Builder), Lombok completes it and skips a builder
        // method whose name the class already declares as a method, so that builder collision is not checked for a generated
        // field either (as for an additional field): "wait(Long)" declared there made a compilable body with a field "wait"
        // rejected. So did a field of the name and another type declared there ("Long wait;"), from which Lombok takes
        // the builder method's parameter type. A builder class declaring neither (an empty one, or one with other members
        // only) gets the colliding method from Lombok, so the field is checked as if the body declared no builder class.
        final Set<String> lowerCaseAdditionalMethodNames;
        // The member types the additional body declares (top level only), for self-qualified type names (see obscuresLeadingPackageSegment).
        final Set<String> additionalMemberTypeNames;
        // The names for which the builder class the body declares keeps Lombok from generating a colliding builder method,
        // or null if the builder methods are not checked (no @Builder, or a builder class that can't be interpreted; see
        // getBuilderExemptNames).
        final Set<String> builderExemptNames;
        // The annotations the body declares with a @Target of TYPE_USE without FIELD (see qualifyShadowedJavaLangType).
        final Set<String> typeUseOnlyBodyAnnotationNames;
        // Whether the simple name Tolerate certainly denotes Lombok's @Tolerate (see isLombokTolerateImported).
        final boolean tolerateImported;
        // The top-level members of the additional body as javac reads them, or null without a body.
        final JavaMembers additionalBody = Strings.isEmpty(additionalClassBodySource) ? null : splitAdditionalClassBodyMembers(additionalClassBodySource);

        if (additionalBody == null) {
            lowerCaseAdditionalMethodNames = Collections.emptySet();
            additionalMemberTypeNames = Collections.emptySet();
            typeUseOnlyBodyAnnotationNames = Collections.emptySet();
            tolerateImported = false;
            builderExemptNames = configToUse.isGenerateBuilder() ? Collections.emptySet() : null;
        } else {
            final JavaMembers body = additionalBody;
            additionalMemberTypeNames = getDeclaredJavaTypeNames(body.bodyHeads());
            tolerateImported = isLombokTolerateImported(finalClassName, additionalMemberTypeNames, configToUse.getClassNamesToImport());
            lowerCaseAdditionalMethodNames = getLowerCaseNoArgCallableJavaMethodNames(body.bodyHeads(), body.members(), tolerateImported);
            builderExemptNames = configToUse.isGenerateBuilder()
                    ? getBuilderExemptNames(body, finalClassName + "Builder", tolerateImported,
                            isSimpleNameObjectShadowed(finalClassName, additionalMemberTypeNames, configToUse.getClassNamesToImport()))
                    : null;
            typeUseOnlyBodyAnnotationNames = getTypeUseOnlyBodyAnnotationNames(body.bodyHeads(), finalClassName, additionalMemberTypeNames,
                    configToUse.getClassNamesToImport());
        }

        // WHY: a java.lang type is emitted by its simple name, which a member type of the body or a requested import of that
        // simple name shadows (JLS 6.4.1): "private Object equals;" next to "class Object {}" (or "com.acme.String" imported
        // for a VARCHAR column) silently got the user's type. Such a field type is emitted qualified instead (see
        // qualifyShadowedJavaLangType), so its Builder.equals(java.lang.Object) of a field named equals still collides. (The
        // generated class name is not counted: a generated field referring to the java.lang type it shadows is rejected by
        // checkGeneratedClassNameShadowsOrObscuresTypes.)
        final Set<String> shadowedJavaLangTypeNames = getShadowedJavaLangTypeNames(additionalMemberTypeNames, configToUse.getClassNamesToImport());

        // WHY qualified: when classNamesToImport imports another type of a simple name the generator itself emits (e.g.
        // org.hibernate.annotations.Table or com.acme.ReadOnly), the built-in import is left out (two single-type imports of
        // one simple name don't compile, JLS 7.5.1) and the simple name means the requested type in the additional body. The
        // generator's own uses are then emitted fully qualified: by simple name, they silently resolved to the requested type
        // (a read-only field lost @ReadOnly) or did not compile. A requested Table/Column/Id of another built-in family is
        // not such a type: removeCompetingBuiltInImports drops it in favor of the selected annotation.
        final boolean qualifyTableAnnotation = (isJavaPersistenceTable || isAbacusTable)
                && isSimpleNameImportedFromElsewhere(tableAnnotationClassName, requestedImports, true);
        // WHY the member types of the additional body: inside the class body, where the field annotations are emitted, a
        // member type shadows the import of its simple name as well (JLS 6.4.1). With a nested "class Id" (a composite-key
        // holder), "class Column" or "enum Type", the "@Id"/"@Column(...)"/"@Type(...)" of a generated field did not compile
        // ("Id cannot be converted to Annotation"), and with a nested "@interface ReadOnly" the field silently carried that
        // annotation instead of abacus's. The class-level annotations (@Table, @JsonXmlConfig and Lombok's) precede the
        // body, where no member type is in scope, so they keep their simple names.
        final boolean qualifyColumnAnnotation = (isJavaPersistenceColumn || isAbacusColumn)
                && (isSimpleNameImportedFromElsewhere(columnAnnotationClassName, requestedImports, true) || additionalMemberTypeNames.contains("Column"));
        final boolean qualifyIdAnnotation = (isJavaPersistenceId || isAbacusId)
                && (isSimpleNameImportedFromElsewhere(idAnnotationClassName, requestedImports, true) || additionalMemberTypeNames.contains("Id"));
        // WHY the generated class name, as for ReadOnly/Type/... (see simpleNameUnlessTaken): a class named Table, Column or
        // Id can't import the selected annotation of its own simple name (JLS 7.5.1), and was rejected for colliding with
        // that import, while the annotation emitted fully qualified needs none. Its import is left to the final pruning
        // below, which keeps it only for an unqualified use in the additional body (that use means the class itself, so the
        // collision is still reported then).
        final boolean classNamedTable = (isJavaPersistenceTable || isAbacusTable) && "Table".equals(finalClassName);
        final boolean classNamedColumn = (isJavaPersistenceColumn || isAbacusColumn) && "Column".equals(finalClassName);
        final boolean classNamedId = (isJavaPersistenceId || isAbacusId) && "Id".equals(finalClassName);
        final String tableAnnotationName = (isJavaPersistenceTable || isAbacusTable) && !qualifyTableAnnotation && !classNamedTable ? "Table"
                : tableAnnotationClassName;
        final String columnAnnotationName = (isJavaPersistenceColumn || isAbacusColumn) && !qualifyColumnAnnotation && !classNamedColumn ? "Column"
                : columnAnnotationClassName;
        final String idAnnotationName = (isJavaPersistenceId || isAbacusId) && !qualifyIdAnnotation && !classNamedId ? "Id" : idAnnotationClassName;
        final String readOnlyAnnotationName = simpleNameUnlessTaken(READ_ONLY_CLASS_NAME, requestedImports, finalClassName, additionalMemberTypeNames);
        final String nonUpdatableAnnotationName = simpleNameUnlessTaken(NON_UPDATABLE_CLASS_NAME, requestedImports, finalClassName, additionalMemberTypeNames);
        final String typeAnnotationName = simpleNameUnlessTaken(TYPE_CLASS_NAME, requestedImports, finalClassName, additionalMemberTypeNames);
        final String jsonXmlConfigAnnotationName = simpleNameUnlessTaken(JSON_XML_CONFIG_CLASS_NAME, requestedImports, finalClassName, Collections.emptySet());
        final String namingPolicyTypeName = simpleNameUnlessTaken(NAMING_POLICY_CLASS_NAME, requestedImports, finalClassName, Collections.emptySet());
        final String enumTypeTypeName = simpleNameUnlessTaken(ENUM_TYPE_CLASS_NAME, requestedImports, finalClassName, Collections.emptySet());

        final Collection<String> excludedFields = configToUse.getExcludedFields();
        final List<String> columnNameList = new ArrayList<>();
        final List<String> columnClassNameList = new ArrayList<>();
        final List<String> fieldNameList = new ArrayList<>();
        // The generated fields whose type is a customFieldMappings class: a compiled class, never a member type of the generated class.
        final Set<String> classMappedFieldNames = new HashSet<>();
        final Map<String, String> fieldNameToColumnName = new HashMap<>();
        // The generated field names as javac reads them (see toJavacName), parallel to fieldNameList: the emitted names.
        final List<String> javaFieldNameList = new ArrayList<>();
        final Map<String, String> javaFieldNameToColumnName = new HashMap<>();

        try {
            final ResultSetMetaData rsmd = preparedMetadata == null ? rs.getMetaData() : preparedMetadata;
            final int columnCount = rsmd.getColumnCount();
            final String[] rawColumnNames = new String[columnCount];
            final Set<String> exactColumnNames = N.newHashSet(columnCount);

            for (int i = 1; i <= columnCount; i++) {
                // Prefer the column label: per JDBC it is the SQL alias when one is specified and the column
                // name otherwise, which is what query-result mapping keys on (see JdbcUtil.getColumnLabels).
                // Read it once per column: drivers may round-trip to the server per metadata call.
                final String columnLabel = rsmd.getColumnLabel(i);
                final String columnName = Strings.isEmpty(columnLabel) ? rsmd.getColumnName(i) : columnLabel;

                if (Strings.isBlank(columnName)) {
                    throw new IllegalArgumentException("Column at index " + i + " has a null or blank name/label");
                }

                rawColumnNames[i - 1] = columnName;
                exactColumnNames.add(columnName);
            }

            final EntityCodeConfig.FieldMapping[] customFieldMappings = new EntityCodeConfig.FieldMapping[columnCount];
            final String[] candidateFieldNames = new String[columnCount];
            final Set<String> exactCandidateFieldNames = N.newHashSet(columnCount);

            // Resolve every column's field name before the exclusion pass, so the case-insensitive fallback of excludedFields
            // can skip a selector that exactly names a field, like the idFields/readOnlyFields/nonUpdatableFields matching does.
            for (int i = 1; i <= columnCount; i++) {
                final String columnName = rawColumnNames[i - 1];

                final EntityCodeConfig.FieldMapping directFieldMapping = customFieldMappingMap.get(columnName.toLowerCase(Locale.ROOT));
                final EntityCodeConfig.FieldMapping customFieldMapping = directFieldMapping != null ? directFieldMapping
                        : customFieldMappingMap.get(Strings.toCamelCase(columnName).toLowerCase(Locale.ROOT));

                final String fieldName = customFieldMapping == null || Strings.isEmpty(customFieldMapping.fieldName())
                        ? fieldNameConverter.apply(strippedEntityName, columnName)
                        : customFieldMapping.fieldName();

                customFieldMappings[i - 1] = customFieldMapping;
                candidateFieldNames[i - 1] = fieldName;

                if (fieldName != null) {
                    exactCandidateFieldNames.add(fieldName);
                }
            }

            for (int i = 1; i <= columnCount; i++) {
                final String columnName = rawColumnNames[i - 1];
                final EntityCodeConfig.FieldMapping customFieldMapping = customFieldMappings[i - 1];
                final String fieldName = candidateFieldNames[i - 1];

                // Match exact field/column names first, then fall back to case-insensitive column-name matching when no
                // column or field in the result set has the selector's exact case (so H2 uppercase / PostgreSQL lowercase
                // metadata works).
                if (matchesFieldOrColumn(excludedFields, fieldName, columnName, exactColumnNames, exactCandidateFieldNames)) {
                    continue;
                }

                if ((isAbacusColumn || isJavaPersistenceColumn) && !columnName.equals(Strings.strip(columnName))) {
                    throw new IllegalArgumentException(
                            "Column '" + columnName + "' has leading or trailing whitespace, which is rejected by @" + columnAnnotationName);
                }

                final String previousColumnName = fieldNameToColumnName.putIfAbsent(fieldName, columnName);

                if (previousColumnName != null) {
                    throw new IllegalArgumentException("Columns '" + previousColumnName + "' and '" + columnName + "' both map to generated field '" + fieldName
                            + "'. Configure distinct names with fieldNameConverter or customFieldMappings");
                }

                if (customFieldMapping != null) {
                    checkCustomFieldType(customFieldMapping.fieldType(), Strings.nullToEmpty(packageName));
                }

                final String columnClassName = qualifyShadowedJavaLangType(
                        customFieldMapping == null || customFieldMapping.fieldType() == null
                                ? mapColumnClassName(
                                        (fieldTypeConverter == null ? getColumnClassName(rsmd, i)
                                                : fieldTypeConverter.apply(strippedEntityName, fieldName, columnName, getColumnClassName(rsmd, i))),
                                        false, configToUse)
                                : mapColumnClassName(ClassUtil.getCanonicalClassName(customFieldMapping.fieldType()), true, configToUse),
                        shadowedJavaLangTypeNames, finalClassName, additionalMemberTypeNames, configToUse.getClassNamesToImport(),
                        typeUseOnlyBodyAnnotationNames);

                if (!Strings.isValidJavaIdentifier(fieldName)) {
                    throw new IllegalArgumentException("Generated field name '" + fieldName + "' for column '" + columnName
                            + "' is not a valid Java identifier. Override EntityCodeConfig.fieldNameConverter or customFieldMappings");
                }

                // WHY: javac ignores the identifier-ignorable characters of a name (JLS 3.8), and so does Lombok: a field
                // name "wa<U+200B>it" (of customFieldMappings, the fieldNameConverter or a column label) declares the
                // field wait. Its spelling was checked, so such a name passed although it is a keyword to javac
                // ("i<U+200B>f"), the field of another column, or a field Lombok generates wait(long)/getClass()/
                // equals(Object) for, and the generated class did not compile. The name javac reads is checked and
                // emitted (the property-name constant then holds the name of the property that exists); the configured
                // selectors (idFields, excludedFields, ...) and the converters still see the name as supplied.
                final String javaFieldName = toJavacName(fieldName);

                if (javaFieldName != fieldName) { //NOSONAR same instance: the name has no such character
                    if (!Strings.isValidJavaIdentifier(javaFieldName)) {
                        throw new IllegalArgumentException("Generated field name for column '" + columnName + "' is read by javac as '" + javaFieldName
                                + "' (its identifier-ignorable characters are ignored), which is not a valid Java identifier. Override "
                                + "EntityCodeConfig.fieldNameConverter or customFieldMappings");
                    }
                }

                final String previousJavaFieldColumnName = javaFieldNameToColumnName.putIfAbsent(javaFieldName, columnName);

                if (previousJavaFieldColumnName != null) {
                    throw new IllegalArgumentException("Columns '" + previousJavaFieldColumnName + "' and '" + columnName + "' both map to generated field '"
                            + javaFieldName + "' (identifier-ignorable characters are ignored by javac). Configure distinct names with fieldNameConverter "
                            + "or customFieldMappings");
                }

                // The generator emits no fluent accessors or prefixes: the setter is set...(), named like no Object method.
                // WHY normalized: a converter result "@Deprecated boolean", " boolean" or "boolean /* primitive */" is the type
                // boolean, for which Lombok generates is...(); compared as returned, a field named Class of such a type
                // was rejected for a getter getClass() Lombok does not generate (the additional-body check normalizes too).
                final String getterName = toLombokGetterName(javaFieldName, "boolean".equals(normalizeJavaType(columnClassName)));

                // WHY the class named Object: a generated "Object" there means the class itself, whose builder method only
                // overloads equals(java.lang.Object); checkGeneratedClassNameShadowsOrObscuresTypes reports the actual problem.
                final boolean selfTypedEqualsField = "Object".equals(finalClassName) && "equals".equals(javaFieldName)
                        && "Object".equals(normalizeJavaType(columnClassName));

                checkLombokFieldMethodCollision(javaFieldName, columnClassName,
                        lowerCaseAdditionalMethodNames.contains(getterName.toLowerCase(Locale.ROOT)) ? null : getterName,
                        builderExemptNames != null && !builderExemptNames.contains(javaFieldName) && !selfTypedEqualsField ? javaFieldName : null,
                        finalClassName, false);

                columnNameList.add(columnName);
                fieldNameList.add(fieldName);
                javaFieldNameList.add(javaFieldName);
                columnClassNameList.add(columnClassName);

                if (customFieldMapping != null && customFieldMapping.fieldType() != null) {
                    classMappedFieldNames.add(fieldName);
                }
            }

            checkFieldNamedJavaObscuresNoPackage(finalClassName, javaFieldNameList, columnClassNameList, columnNameList, additionalBody, tolerateImported);

            final Set<String> exactFieldNames = fieldNameToColumnName.keySet();

            // Skip PK auto-detection when id fields were configured by Java field name OR by DB
            // column name (including case-folded column names).
            if (!hasAnyMatchingFieldOrColumn(idFields, fieldNameList, columnNameList, exactColumnNames, exactFieldNames)) {
                final Statement stmt = rs == null ? null : rs.getStatement();
                final Connection conn = sourceConnection != null ? sourceConnection : stmt == null ? null : stmt.getConnection();

                if (conn != null) {
                    final DatabaseMetaData metadata = conn.getMetaData();
                    // Metadata expects stored identifier spelling, not SQL source text. Preserve
                    // quoted case and normalize unquoted parts according to the driver's rules.
                    String pkCatalog = conn.getCatalog();
                    String pkSchema = null;
                    try {
                        pkSchema = conn.getSchema();
                    } catch (final java.sql.SQLFeatureNotSupportedException | AbstractMethodError ignored) {
                        // Older drivers may not expose the current schema.
                    }
                    String pkTable = strippedEntityName;
                    boolean unqualifiedTable = false;
                    try {
                        final String[] parts = JdbcUtil.splitQualifiedSqlIdentifier(strippedEntityName, cs.entityName);
                        unqualifiedTable = parts.length == 1;
                        final boolean[] delimitedParts = SqlIdentifierUtil.explicitlyDelimitedIdentifierParts(strippedEntityName, parts.length);
                        for (int i = 0; i < parts.length; i++) {
                            // Fold only a part the metadata query left unquoted: renderTableName delimits a part that is not a
                            // simple identifier (e.g. order-history), so the database resolved it case-exactly, not folded.
                            if (!delimitedParts[i] && SqlIdentifierUtil.isSimpleSqlIdentifier(parts[i])) {
                                if (metadata.storesUpperCaseIdentifiers()) {
                                    parts[i] = parts[i].toUpperCase(Locale.ROOT);
                                } else if (metadata.storesLowerCaseIdentifiers()) {
                                    parts[i] = parts[i].toLowerCase(Locale.ROOT);
                                }
                            }
                        }
                        pkTable = parts[parts.length - 1];
                        if (parts.length == 2) {
                            // On catalog-only databases (MySQL/MariaDB with the default CATALOG database term) a two-part
                            // name is database.table and getPrimaryKeys ignores its schema argument, so the qualifier
                            // belongs in the catalog slot; otherwise the lookup silently targets the current database.
                            if (!metadata.supportsSchemasInTableDefinitions() && metadata.supportsCatalogsInTableDefinitions()) {
                                pkCatalog = parts[0];
                                pkSchema = null;
                            } else {
                                pkSchema = parts[0];
                            }

                            pkTable = parts[1];
                        } else if (parts.length >= 3) {
                            pkCatalog = parts[0];
                            pkSchema = parts[1];
                            pkTable = parts[2];
                        }
                    } catch (final RuntimeException ignore) {
                        // entityName is not a parseable SQL identifier (e.g., a synthesized Java
                        // class name from the entityName+query overloads). Fall through with
                        // pkTable=entityName so the metadata query simply returns empty —
                        // matching the prior best-effort behavior.
                    }

                    if (unqualifiedTable) {
                        try {
                            // The current schema need not be the table's schema: an unqualified
                            // SELECT can resolve through a later entry in the SQL search path.
                            for (int i = 1; i <= columnCount; i++) {
                                final String resolvedTable = rsmd.getTableName(i);
                                if (pkTable.equals(resolvedTable)) {
                                    final String resolvedCatalog = rsmd.getCatalogName(i);
                                    final String resolvedSchema = rsmd.getSchemaName(i);
                                    if (Strings.isNotEmpty(resolvedCatalog)) {
                                        pkCatalog = resolvedCatalog;
                                    }
                                    if (Strings.isNotEmpty(resolvedSchema)) {
                                        pkSchema = resolvedSchema;
                                    }
                                    break;
                                }
                            }
                        } catch (final java.sql.SQLFeatureNotSupportedException | AbstractMethodError ignored) {
                            // Retain the connection's catalog/schema when origin metadata is unavailable.
                        }
                    }

                    // The xerial SQLite driver fails getPrimaryKeys with "Table not found" for a name that is not a table, such as
                    // a descriptive entity name of a query (other drivers return no rows), so a name that names no table is skipped.
                    if (namesExistingTable(metadata, pkCatalog, pkSchema, pkTable)) {
                        try (ResultSet pkColumns = metadata.getPrimaryKeys(pkCatalog, pkSchema, pkTable)) {
                            if (pkColumns != null) {
                                while (pkColumns.next()) {
                                    final String pkColumnName = pkColumns.getString("COLUMN_NAME");

                                    if (Strings.isNotEmpty(pkColumnName)) {
                                        idFields.add(pkColumnName);
                                    }
                                }
                            }
                        }
                    }
                }
            }

            final StringBuilder sb = new StringBuilder();

            if (Strings.isNotEmpty(packageName)) {
                sb.append("package ").append(packageName).append(";");
            }

            final StringBuilder headPartBuilder = new StringBuilder();

            // Deduplicated: two additional fields sharing the same generic collection type (e.g. two
            // List<...> fields) must not emit the same import line twice.
            final Set<String> importedJavaUtilTypes = new HashSet<>();

            // A simple name that classNamesToImport already imports must not also be auto-imported from java.util: two
            // single-type imports of the same simple name don't compile (JLS 7.5.1), e.g. Optional<String> together with
            // classNamesToImport "com.landawn.abacus.util.u.Optional".
            final Set<String> explicitlyImportedSimpleNames = new HashSet<>();

            for (final String classNameToImport : N.nullToEmpty(configToUse.getClassNamesToImport())) {
                if (Strings.isNotEmpty(classNameToImport)) {
                    // WHY toJavacName: javac reads "com.landawn.abacus.util.u.Opt<U+200B>ional" as an import of a type named
                    // Optional (JLS 3.8); compared as spelled, java.util.Optional was imported as well, and the two imports
                    // of one simple name did not compile.
                    final String name = toJavacName(classNameToImport.trim());
                    explicitlyImportedSimpleNames.add(name.substring(name.lastIndexOf('.') + 1).trim());
                }
            }

            for (final Tuple3<String, String, Boolean> tp : additionalFields) {
                if (tp._1.indexOf('<') > 0) { //NOSONAR
                    for (final String clsName : getParameterizedTypeFirstNameSegments(tp._1)) {
                        if (explicitlyImportedSimpleNames.contains(clsName)) {
                            continue;
                        }

                        try { //NOSONAR
                            final Class<?> javaUtilClass = ClassUtil.forName("java.util." + clsName);

                            // Class.forName also loads package-private classes (e.g. java.util.TaskQueue), which can't be
                            // imported: a same-package TaskQueue<T> must not be shadowed by an uncompilable import.
                            if (javaUtilClass != null && Modifier.isPublic(javaUtilClass.getModifiers()) && importedJavaUtilTypes.add(clsName)) {
                                headPartBuilder.append(LINE_SEPARATOR).append("import java.util.").append(clsName).append(';');
                            }
                        } catch (final Exception e) {
                            // ignore: not a java.util type.
                        }
                    }
                }
            }

            if (headPartBuilder.length() > 0) {
                headPartBuilder.append(LINE_SEPARATOR);
            }

            headPartBuilder.append(LINE_SEPARATOR).append(eccImports);

            String headPart = headPartBuilder.toString();

            String finalHeadPart = headPart;
            List<String> classNamesToImport = Stream.of(configToUse.getClassNamesToImport())
                    .filter(Strings::isNotEmpty)
                    .filter(it -> !finalHeadPart.contains("import " + it + ";"))
                    .distinct()
                    .toList();

            if (N.notEmpty(classNamesToImport)) {
                headPart += Stream.of(classNamesToImport).map(it -> "import " + it + ";").join(LINE_SEPARATOR, LINE_SEPARATOR, LINE_SEPARATOR);
            }

            headPart += LINE_SEPARATOR + lombokImports + LINE_SEPARATOR + eccClassAnnos;

            if (fieldNameList.isEmpty() && hasOnlyFieldsExcludedFromAllArgsConstructor(configToUse.getAdditionalClassBodySource())) {
                headPart = removeUnrequestedImport(headPart, "lombok.AllArgsConstructor", requestedImports).replace("@AllArgsConstructor\n", "");
            }

            if (isJavaPersistenceTable) {
                headPart = headPart.replace("import com.landawn.abacus.annotation.Table;\n", "");
                // Replace the whole default import line only: a bare prefix replace also rewrote requested imports such as
                // jakarta.persistence.TableGenerator into javax ones when javax.persistence is selected.
                headPart = headPart.replace("import jakarta.persistence.Table;" + LINE_SEPARATOR, "import " + tableAnnotationClassName + ";" + LINE_SEPARATOR);
                headPart = removeCompetingBuiltInImports(headPart, tableAnnotationClassName);
            } else {
                headPart = isAbacusTable ? removeCompetingBuiltInImports(headPart, tableAnnotationClassName)
                        : removeUnrequestedImport(headPart, "jakarta.persistence.Table", requestedImports);

                if (!isAbacusTable) {
                    headPart = removeUnrequestedImport(headPart, "com.landawn.abacus.annotation.Table", requestedImports);
                }
            }

            if (isJavaPersistenceColumn) {
                headPart = headPart.replace("import com.landawn.abacus.annotation.Column;\n", "");
                headPart = headPart.replace("import jakarta.persistence.Column;" + LINE_SEPARATOR,
                        "import " + columnAnnotationClassName + ";" + LINE_SEPARATOR);
                headPart = removeCompetingBuiltInImports(headPart, columnAnnotationClassName);
            } else {
                headPart = isAbacusColumn ? removeCompetingBuiltInImports(headPart, columnAnnotationClassName)
                        : removeUnrequestedImport(headPart, "jakarta.persistence.Column", requestedImports);

                if (!isAbacusColumn) {
                    headPart = removeUnrequestedImport(headPart, "com.landawn.abacus.annotation.Column", requestedImports);
                }
            }

            // Id fields may be specified using either Java field names (camelCase) or DB column names (including case-folded
            // names from DatabaseMetaData.getPrimaryKeys()). Match against both so the import is preserved whenever @Id is emitted.
            final boolean emitsAnyId = hasAnyMatchingFieldOrColumn(idFields, fieldNameList, columnNameList, exactColumnNames, exactFieldNames);

            if (!emitsAnyId) {
                headPart = removeUnrequestedImport(headPart, "jakarta.persistence.Id", requestedImports);
                headPart = removeUnrequestedImport(headPart, "com.landawn.abacus.annotation.Id", requestedImports);
            } else if (isJavaPersistenceId) {
                headPart = headPart.replace("import com.landawn.abacus.annotation.Id;\n", "");
                headPart = headPart.replace("import jakarta.persistence.Id;" + LINE_SEPARATOR, "import " + idAnnotationClassName + ";" + LINE_SEPARATOR);
                headPart = removeCompetingBuiltInImports(headPart, idAnnotationClassName);
            } else {
                headPart = isAbacusId ? removeCompetingBuiltInImports(headPart, idAnnotationClassName)
                        : removeUnrequestedImport(headPart, "jakarta.persistence.Id", requestedImports);

                if (!isAbacusId) {
                    headPart = removeUnrequestedImport(headPart, "com.landawn.abacus.annotation.Id", requestedImports);
                }
            }

            // A selected built-in annotation emitted fully qualified (see qualifyTableAnnotation) leaves its simple name to the
            // requested type of that name, so its own import must go. So must the import of a field annotation qualified
            // because a member type of the additional body has its simple name: nothing in the class body can use it (the
            // member type shadows it there). Only an import classNamesToImport requests itself is kept (an unused import).
            if (qualifyTableAnnotation) {
                headPart = headPart.replace("import " + tableAnnotationClassName + ";" + LINE_SEPARATOR, "");
            }

            if (qualifyColumnAnnotation) {
                headPart = removeUnrequestedImport(headPart, columnAnnotationClassName, requestedImports);
            }

            if (qualifyIdAnnotation) {
                headPart = removeUnrequestedImport(headPart, idAnnotationClassName, requestedImports);
            }

            // The table annotation is always emitted, fully qualified when custom (or qualified, see above), on the class
            // declaration, which is already in the scope of the class's own name (JLS 6.3): "@com.acme.MyTable(...) public class
            // com" does not compile.
            if (obscuresLeadingPackageSegment(finalClassName, tableAnnotationName)) {
                throw new IllegalArgumentException("Generated class name '" + finalClassName + "' obscures the package of annotation '" + tableAnnotationName
                        + "'. Configure EntityCodeConfig.className with a different name");
            }

            if (!columnNameList.isEmpty() && obscuresLeadingPackageSegment(finalClassName, columnAnnotationName)) {
                throw new IllegalArgumentException("Generated class name '" + finalClassName + "' obscures the package of annotation '" + columnAnnotationName
                        + "'. Configure EntityCodeConfig.className with a different name");
            }

            if (emitsAnyId && obscuresLeadingPackageSegment(finalClassName, idAnnotationName)) {
                throw new IllegalArgumentException("Generated class name '" + finalClassName + "' obscures the package of annotation '" + idAnnotationName
                        + "'. Configure EntityCodeConfig.className with a different name");
            }

            // Note: unused imports for @NonUpdatable/@ReadOnly/@Type/@JsonXmlConfig/NamingPolicy/EnumType are pruned later,
            // after the whole class is generated, by scanning the emitted class body.

            if (!configToUse.isGenerateBuilder()) {
                headPart = removeUnrequestedImport(headPart, "lombok.Builder", requestedImports).replace("@Builder\n", "");
            }

            if (!configToUse.isGenerateChainAccessors()) {
                headPart = removeUnrequestedImport(headPart, "lombok.experimental.Accessors", requestedImports).replace("@Accessors(chain = true)\n", "");
            }

            // WHY: a requested type with the simple name of a Lombok annotation (java.util.Locale.Builder for a Builder field)
            // was imported next to the Lombok import, and two single-type imports of one simple name don't compile (JLS 7.5.1).
            // The Lombok annotation is emitted fully qualified instead, so the simple name keeps meaning the requested type.
            for (final String lombokAnnotationClassName : LOMBOK_ANNOTATION_CLASS_NAMES) {
                if (isSimpleNameImportedFromElsewhere(lombokAnnotationClassName, requestedImports, false)) {
                    final String simpleName = lombokAnnotationClassName.substring(lombokAnnotationClassName.lastIndexOf('.') + 1);
                    final String annotatedLine = "\n@" + simpleName;

                    if (headPart.contains(annotatedLine + "\n") || headPart.contains(annotatedLine + "(")) {
                        // No checkPackageNotObscured(...) here: the only leading segment is "lombok", and a class named
                        // "lombok" is already rejected by checkEntityCodeConfig.
                        headPart = headPart.replace(annotatedLine + "\n", "\n@" + lombokAnnotationClassName + "\n")
                                .replace(annotatedLine + "(", "\n@" + lombokAnnotationClassName + "(");
                    }

                    headPart = removeUnrequestedImport(headPart, lombokAnnotationClassName, requestedImports);
                }
            }

            if (headPart.contains("jakarta.persistence.")) {
                sb.append(LINE_SEPARATOR);
            }

            sb.append(headPart);

            if (configToUse.getJsonXmlConfig() != null) {
                final EntityCodeConfig.JsonXmlConfig eccJsonXmlConfig = configToUse.getJsonXmlConfig();

                final List<String> tmp = new ArrayList<>();

                if (eccJsonXmlConfig.getNamingPolicy() != null) {
                    checkPackageNotObscured(finalClassName, namingPolicyTypeName, "type");
                    tmp.add("namingPolicy = " + namingPolicyTypeName + "." + eccJsonXmlConfig.getNamingPolicy().name());
                }

                if (Strings.isNotBlank(eccJsonXmlConfig.getIgnoredFields())) {
                    final List<String> ignoredFieldTokens = COMMA_TRIM_OMIT_SPLITTER.splitToStream(eccJsonXmlConfig.getIgnoredFields())
                            .map(it -> '\"' + EscapeUtil.escapeJava(it) + '\"')
                            .toList();

                    if (!ignoredFieldTokens.isEmpty()) {
                        tmp.add("ignoredFields = " + Strings.join(ignoredFieldTokens, ", ", "{ ", " }"));
                    }
                }

                if (Strings.isNotEmpty(eccJsonXmlConfig.getDateFormat())) {
                    tmp.add("dateFormat = \"" + EscapeUtil.escapeJava(eccJsonXmlConfig.getDateFormat()) + "\"");
                }

                if (Strings.isNotEmpty(eccJsonXmlConfig.getTimeZone())) {
                    tmp.add("timeZone = \"" + EscapeUtil.escapeJava(eccJsonXmlConfig.getTimeZone()) + "\"");
                }

                if (Strings.isNotEmpty(eccJsonXmlConfig.getNumberFormat())) {
                    tmp.add("numberFormat = \"" + EscapeUtil.escapeJava(eccJsonXmlConfig.getNumberFormat()) + "\"");
                }

                if (eccJsonXmlConfig.getEnumerated() != null) {
                    checkPackageNotObscured(finalClassName, enumTypeTypeName, "type");
                    tmp.add("enumerated = " + enumTypeTypeName + "." + eccJsonXmlConfig.getEnumerated().name());
                }

                // On the class declaration, already in the scope of the class's own name (JLS 6.3), like the table annotation.
                checkPackageNotObscured(finalClassName, jsonXmlConfigAnnotationName, "annotation");
                sb.append('@').append(jsonXmlConfigAnnotationName).append(Strings.join(tmp, ", ", "(", ")")).append(LINE_SEPARATOR);
            }

            // Surrounding whitespace is dropped: the table-name overloads accept and trim it like the SQL generators do, but
            // abacus-common's BeanInfo rejects a @Table name that starts or ends with whitespace, so every use of the
            // generated entity (DAO creation, row mapping) failed with IllegalArgumentException.
            sb.append('@')
                    .append(tableAnnotationName)
                    .append("(name = \"")
                    .append(EscapeUtil.escapeJava(strippedEntityName))
                    .append("\")")
                    .append(LINE_SEPARATOR)
                    .append("public class ")
                    .append(finalClassName)
                    .append(" {")
                    .append(LINE_SEPARATOR);

            for (int i = 0, size = columnNameList.size(); i < size; i++) {
                final String columnName = columnNameList.get(i);
                final String fieldName = fieldNameList.get(i);
                final String columnClassName = columnClassNameList.get(i);

                sb.append(LINE_SEPARATOR);

                if (removeMatchingFieldOrColumn(idFields, fieldName, columnName, exactColumnNames, exactFieldNames)) {
                    sb.append("    @").append(idAnnotationName).append(LINE_SEPARATOR); //NOSONAR
                }

                // Both name forms (and case-folded column names) are honored, so a field configured as read-only by one
                // spelling and non-updatable by another is rejected consistently with the up-front disjointness check.
                final boolean isReadOnlyField = removeMatchingFieldOrColumn(readOnlyFields, fieldName, columnName, exactColumnNames, exactFieldNames);
                final boolean isNonUpdatableField = removeMatchingFieldOrColumn(nonUpdatableFields, fieldName, columnName, exactColumnNames, exactFieldNames);

                if (isReadOnlyField && isNonUpdatableField) {
                    throw new IllegalArgumentException("Field '" + fieldName + "' (column '" + columnName
                            + "') can't be read-only and non-updatable at the same time in entity class: " + finalClassName);
                }

                if (isReadOnlyField) {
                    checkPackageNotObscured(finalClassName, readOnlyAnnotationName, "annotation");
                    sb.append("    @").append(readOnlyAnnotationName).append(LINE_SEPARATOR);
                } else if (isNonUpdatableField) {
                    checkPackageNotObscured(finalClassName, nonUpdatableAnnotationName, "annotation");
                    sb.append("    @").append(nonUpdatableAnnotationName).append(LINE_SEPARATOR);
                }

                sb.append("    @")
                        .append(columnAnnotationName)
                        .append("(name = \"")
                        .append(EscapeUtil.escapeJava(columnName))
                        .append("\")")
                        .append(LINE_SEPARATOR);

                final Tuple2<String, String> typeAnnoArg = findFieldTypeAnnotationArgument(fieldTypeAnnotationArgs, fieldTypeAnnotationArgumentMap, fieldName,
                        columnName, exactColumnNames, exactFieldNames);

                if (typeAnnoArg != null) {
                    checkPackageNotObscured(finalClassName, typeAnnotationName, "annotation");
                    sb.append("    @").append(typeAnnotationName).append('(').append(typeAnnoArg._2).append(")").append(LINE_SEPARATOR);
                }

                sb.append("    private ").append(columnClassName).append(" ").append(javaFieldNameList.get(i)).append(";").append(LINE_SEPARATOR);
            }

            // Note: configured id/read-only/non-updatable field names that do not match any generated column are
            // intentionally ignored (no validation/throw). This keeps generation lenient when the config lists
            // fields that don't exist in the target table.

            if (Strings.isNotEmpty(configToUse.getAdditionalClassBodySource())) {
                sb.append(LINE_SEPARATOR).append(configToUse.getAdditionalClassBodySource());
            }

            if (configToUse.isGenerateCopyMethod()) {
                // Supported additional field declarations parsed above are copied with generated fields.

                //
                sb.append(LINE_SEPARATOR)
                        .append("    public ")
                        .append(finalClassName)
                        .append(" copy() {")
                        .append(LINE_SEPARATOR)
                        .append("        final ")
                        .append(finalClassName)
                        .append(" copy = new ")
                        .append(finalClassName)
                        .append("();")
                        .append(LINE_SEPARATOR); //

                for (final String fieldName : javaFieldNameList) {
                    sb.append("        copy.").append(fieldName).append(" = this.").append(fieldName).append(";").append(LINE_SEPARATOR);
                }

                for (final Tuple3<String, String, Boolean> tp : copyableAdditionalFields) {
                    if (tp._3) { // static/final fields can't be re-assigned.
                        continue;
                    }

                    sb.append("        copy.").append(tp._2).append(" = this.").append(tp._2).append(";").append(LINE_SEPARATOR);
                }

                sb.append("        return copy;").append(LINE_SEPARATOR).append("    }").append(LINE_SEPARATOR);
            }

            if (configToUse.isGeneratePropNameTable()) {
                sb.append(LINE_SEPARATOR)
                        .append("    /*")
                        .append(LINE_SEPARATOR)
                        .append("     * Auto-generated class for property(field) name table by abacus-jdbc.")
                        .append(LINE_SEPARATOR)
                        .append("     */");

                sb.append(LINE_SEPARATOR)
                        .append("    public interface ")
                        .append(X)
                        .append(" {")
                        .append(Character.isLowerCase(X.charAt(0)) ? " // NOSONAR" : "")
                        .append(LINE_SEPARATOR)
                        .append(LINE_SEPARATOR); //

                // WHY qualified when shadowed: "String" there meant a body member type or requested import named String, to
                // which the constants' string literals can't be assigned.
                final String propNameType = qualifyShadowedJavaLangType("String", shadowedJavaLangTypeNames, finalClassName, additionalMemberTypeNames,
                        configToUse.getClassNamesToImport(), typeUseOnlyBodyAnnotationNames);

                for (final String fieldName : javaFieldNameList) {
                    sb.append("        /** Property(field) name {@code \"")
                            .append(fieldName)
                            .append("\"} */")
                            .append(LINE_SEPARATOR)
                            .append("        ")
                            .append(propNameType)
                            .append(' ')
                            .append(fieldName)
                            .append(" = \"")
                            .append(fieldName)
                            .append("\";")
                            .append(LINE_SEPARATOR)
                            .append(LINE_SEPARATOR);
                }

                sb.append("    }").append(LINE_SEPARATOR);
            }

            sb.append(LINE_SEPARATOR).append("}").append(LINE_SEPARATOR);

            String result = sb.toString();

            // Strip comments and string/char/text-block literals from the emitted class declaration and body so inline
            // annotations (e.g. "private @JoinedBy(...) X x;") and multi-line @Type/@JsonXmlConfig arguments retain their
            // imports without comments or string literals preventing unused-import pruning.
            // WHY translateJavaUnicodeEscapes: javac translates Unicode escapes before lexing, so a body annotation written as
            // "@" + backslash-u0054 + "ype(...)" is @Type and needs its import (the raw scan pruned it). Only the scan sees the translated
            // source (a no-op without an escape); the emitted source keeps the escapes.
            // WHY removeJavaIdentifierIgnorableChars: javac reads "@Read<U+200B>Only" as @ReadOnly and "Naming<U+200B>Policy"
            // as NamingPolicy (JLS 3.8), as the body's names are read elsewhere; scanned as spelled, such a use was not found,
            // its import was pruned, and the entity did not compile. Applied after the comments and literals are stripped,
            // so no text block is left in the source it scans.
            final String strippedTypeDeclarationAndBody = removeJavaIdentifierIgnorableChars(
                    stripCommentsAndLiteralsFromTypeDeclaration(translateJavaUnicodeEscapes(result)));

            // WHY isSimpleNameImportedFromElsewhere: a built-in import kept because the body uses its simple name must still be
            // removed when classNamesToImport imports another type of that simple name (e.g. com.acme.EnumType for a field
            // "private EnumType kind;"): two single-type imports of one simple name don't compile (JLS 7.5.1), and the
            // requested import is the one the body means. The generator's own uses of such a name are emitted fully
            // qualified (see readOnlyAnnotationName), so they need no import and are not counted here.
            // WHY the member types of the additional body: the field annotations are used only inside the class body, where a
            // member type named ReadOnly/NonUpdatable/Type shadows the import (JLS 6.4.1): an "@ReadOnly" there means the
            // member type (the generator's own use is emitted fully qualified, see readOnlyAnnotationName), so the import
            // would be unused.
            // WHY the generated class name for EnumType/NamingPolicy: the scanned source contains the class's own name
            // ("public class EnumType {", "public EnumType copy()"), which is no use of the built-in type. Counted as one, it
            // kept the import, and a table named enum_type or naming_policy was rejected for colliding with it, although
            // nothing in the class can refer to the import: the simple name means the class itself.
            final String body = strippedTypeDeclarationAndBody;
            result = pruneBuiltInImport(result, NON_UPDATABLE_CLASS_NAME,
                    !additionalMemberTypeNames.contains("NonUpdatable") && containsUnqualifiedAnnotation(body, "NonUpdatable"), requestedImports);
            result = pruneBuiltInImport(result, READ_ONLY_CLASS_NAME,
                    !additionalMemberTypeNames.contains("ReadOnly") && containsUnqualifiedAnnotation(body, "ReadOnly"), requestedImports);
            result = pruneBuiltInImport(result, "com.landawn.abacus.annotation.JoinedBy", containsUnqualifiedAnnotation(body, "JoinedBy"), requestedImports);
            result = pruneBuiltInImport(result, TYPE_CLASS_NAME, !additionalMemberTypeNames.contains("Type") && containsUnqualifiedAnnotation(body, "Type"),
                    requestedImports);
            result = pruneBuiltInImport(result, ENUM_TYPE_CLASS_NAME, !"EnumType".equals(finalClassName) && referencesUnqualifiedName(body, "EnumType"),
                    requestedImports);
            result = pruneBuiltInImport(result, JSON_XML_CONFIG_CLASS_NAME, containsUnqualifiedAnnotation(body, "JsonXmlConfig"), requestedImports);
            result = pruneBuiltInImport(result, NAMING_POLICY_CLASS_NAME,
                    !"NamingPolicy".equals(finalClassName) && referencesUnqualifiedName(body, "NamingPolicy"), requestedImports);

            // In a class named like the selected Table/Column/Id annotation, the generator's own uses are emitted fully
            // qualified (see classNamedTable), so the import is kept only for an unqualified use in the body, which means the
            // class itself there and is reported as a collision with the import below.
            if (classNamedTable && !containsUnqualifiedAnnotation(body, "Table")) {
                result = removeUnrequestedImport(result, tableAnnotationClassName, requestedImports);
            }

            if (classNamedColumn && !containsUnqualifiedAnnotation(body, "Column")) {
                result = removeUnrequestedImport(result, columnAnnotationClassName, requestedImports);
            }

            if (classNamedId && !containsUnqualifiedAnnotation(body, "Id")) {
                result = removeUnrequestedImport(result, idAnnotationClassName, requestedImports);
            }

            // Checked on the final (pruned) import list, before anything is written to srcDir.
            checkGeneratedClassNameCollision(finalClassName, Strings.split(result, LINE_SEPARATOR), configToUse.isGeneratePropNameTable());
            // WHY the generated member types: the property-name interface (X) and Lombok's builder class (<className>Builder) are
            // member types of the class as well, so a self-qualified "user.x" or "user.userBuilder" compiles.
            final Set<String> memberTypeNames;

            if (configToUse.isGeneratePropNameTable() || configToUse.isGenerateBuilder()) {
                memberTypeNames = new HashSet<>(additionalMemberTypeNames);

                if (configToUse.isGeneratePropNameTable()) {
                    memberTypeNames.add(X);
                }

                if (configToUse.isGenerateBuilder()) {
                    memberTypeNames.add(finalClassName + "Builder");
                }
            } else {
                memberTypeNames = additionalMemberTypeNames;
            }

            checkGeneratedClassNameShadowsOrObscuresTypes(finalClassName, fieldNameList, columnClassNameList, classMappedFieldNames, additionalFields,
                    additionalBody, memberTypeNames, configToUse.isGeneratePropNameTable());

            if (Strings.isNotEmpty(srcDir)) {
                String packageDir = srcDir;

                if (Strings.isNotEmpty(packageName)) {
                    if (!(packageDir.endsWith("/") || packageDir.endsWith("\\"))) {
                        packageDir += "/";
                    }

                    packageDir += Strings.replaceAll(packageName, ".", "/");
                }

                IOUtil.mkdirsIfNotExists(new File(packageDir));

                final File file = new File(packageDir + IOUtil.DIR_SEPARATOR + finalClassName + ".java");

                IOUtil.createFileIfNotExists(file);

                // Explicit UTF-8 instead of IOUtil's platform default (Cp1252 on Windows). Non-ASCII
                // characters in table/column names, dateFormat config, or additionalClassBodySource
                // otherwise become mojibake when the on-disk source is compiled with javac's standard
                // -encoding UTF-8.
                IOUtil.write(result, Charsets.UTF_8, file);

                logger.info("Generated entity class(className={}, file={})", finalClassName, file.getAbsolutePath());
            }

            logger.debug("Generated entity class(className={}, columns={})", finalClassName, fieldNameList.size());

            return result;
        } catch (final SQLException e) {
            logger.warn(e, "Failed to generate entity class(entityName={}, className={})", entityName, finalClassName);
            throw new UncheckedSQLException(e);
        } catch (final IOException e) {
            logger.warn(e, "Failed to write generated entity class(entityName={}, className={}, srcDir={})", entityName, finalClassName, srcDir);
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Removes the leading and trailing run of characters that are either control characters
     * ({@link Character#isISOControl(char)}: U+0000 to U+001F, as {@link String#trim()} removes them, and DEL and the C1
     * controls U+007F to U+009F) or whitespace ({@link Character#isWhitespace(char)}, such as the space and the em space,
     * as {@code Strings.strip} removes), in any interleaving (e.g. an em space, U+0001, {@code users}, U+0085 and a space
     * become {@code users}). Characters inside the name are kept.
     *
     * <p>This is the one normalization of the entity name: the {@code @Table} name, the name passed to the field name/type
     * converters, the derived class name and the primary-key lookup all use its result, so they always refer to the same
     * table. (abacus-common's BeanInfo rejects a {@code @Table} name with surrounding whitespace, so the name can't be emitted
     * unstripped; and a lookup under a differently stripped name finds no table, silently dropping {@code @Id}.)</p>
     *
     * @param str the string to strip; may be {@code null}
     * @return the stripped string, {@code str} itself if nothing was stripped, or {@code null} if {@code str} is {@code null}
     */
    private static String stripSurroundingWhitespaceAndControlChars(final String str) {
        if (str == null) {
            return null;
        }

        final int len = str.length();
        int start = 0;
        int end = len;

        // WHY isISOControl instead of "<= ' '": DEL (U+007F) and the C1 controls (U+0080 to U+009F, such as U+0085) are
        // control characters too, but were kept: an entity name made of U+007F passed the entity-name check, and with
        // className set an entity with that character as its @Table name was generated. (' ' itself is whitespace.)
        while (start < end) {
            final char ch = str.charAt(start);

            if (Character.isISOControl(ch) || Character.isWhitespace(ch)) {
                start++;
            } else {
                break;
            }
        }

        while (end > start) {
            final char ch = str.charAt(end - 1);

            if (Character.isISOControl(ch) || Character.isWhitespace(ch)) {
                end--;
            } else {
                break;
            }
        }

        return start == 0 && end == len ? str : str.substring(start, end);
    }

    private static boolean matchesFieldOrColumn(final Collection<String> configuredNames, final String fieldName, final String columnName,
            final Set<String> exactColumnNames, final Set<String> exactFieldNames) {
        if (N.isEmpty(configuredNames)) {
            return false;
        }

        // Guard contains(null) because immutable collections (List.of/Set.of) throw NullPointerException on null.
        if ((fieldName != null && configuredNames.contains(fieldName)) || configuredNames.contains(columnName)) {
            return true;
        }

        // A selector that exactly names a column or a field selects only that one: "fullName" (field of full_name) must not
        // also exclude column FULLNAME case-insensitively.
        for (final String selector : configuredNames) {
            if (selector != null && selector.equalsIgnoreCase(columnName) && !exactColumnNames.contains(selector) && !exactFieldNames.contains(selector)) {
                return true;
            }
        }

        return false;
    }

    private static boolean hasAnyMatchingFieldOrColumn(final Collection<String> configuredNames, final List<String> fieldNameList,
            final List<String> columnNameList, final Set<String> exactColumnNames, final Set<String> exactFieldNames) {
        if (N.isEmpty(configuredNames)) {
            return false;
        }

        for (int i = 0, size = columnNameList.size(); i < size; i++) {
            final String fieldName = fieldNameList.get(i);
            final String columnName = columnNameList.get(i);

            if ((fieldName != null && configuredNames.contains(fieldName)) || configuredNames.contains(columnName)) {
                return true;
            }

            for (final String selector : configuredNames) {
                if (selector != null && selector.equalsIgnoreCase(columnName) && !exactColumnNames.contains(selector) && !exactFieldNames.contains(selector)) {
                    return true;
                }
            }
        }

        return false;
    }

    /**
     * Whether a selector of {@code configuredNames} selects the given column, as
     * {@link #matchesFieldOrColumn(Collection, String, String, Set, Set)} decides, and removes a selector that names the
     * field or the column exactly: the field name first, and the column name only when the field name is not among them.
     * A selector matching the column name ignoring case is kept, so that it selects every column it matches.
     *
     * <p>WHY a case-insensitive selector is kept: removing it on its first match marked only the first of two columns
     * whose names differ in case ({@code "Name"} and {@code "NAME"} for {@code readOnlyFields("name")}), while
     * {@code excludedFields} and {@code fieldTypeAnnotationArguments} apply such a selector to every column it matches.
     * WHY an exact selector is removed by one name only: removing both names took a selector equal to the column name
     * away from another column whose field has that name, which it selected before the case-insensitive fallback was
     * added.</p>
     *
     * @param configuredNames the selectors not yet consumed by an exact match; modified
     * @param fieldName the field name of the column, or {@code null}
     * @param columnName the column name
     * @param exactColumnNames the column names of the result
     * @param exactFieldNames the generated field names
     * @return {@code true} if the column is selected
     */
    private static boolean removeMatchingFieldOrColumn(final Set<String> configuredNames, final String fieldName, final String columnName,
            final Set<String> exactColumnNames, final Set<String> exactFieldNames) {
        if (configuredNames.isEmpty()) {
            return false;
        }

        if ((fieldName != null && configuredNames.remove(fieldName)) || configuredNames.remove(columnName)) {
            return true;
        }

        for (final String selector : configuredNames) {
            if (selector != null && selector.equalsIgnoreCase(columnName) && !exactColumnNames.contains(selector) && !exactFieldNames.contains(selector)) {
                return true;
            }
        }

        return false;
    }

    private static Tuple2<String, String> findFieldTypeAnnotationArgument(final List<Tuple2<String, String>> arguments,
            final Map<String, Tuple2<String, String>> exactMap, final String fieldName, final String columnName, final Set<String> exactColumnNames,
            final Set<String> exactFieldNames) {
        if (exactMap.isEmpty()) {
            return null;
        }

        final Tuple2<String, String> byField = exactMap.get(fieldName);

        if (byField != null) {
            return byField;
        }

        final Tuple2<String, String> byColumn = exactMap.get(columnName);

        if (byColumn != null) {
            return byColumn;
        }

        Tuple2<String, String> matched = null;

        for (final Tuple2<String, String> arg : arguments) {
            if (arg._1.equalsIgnoreCase(columnName) && !exactColumnNames.contains(arg._1) && !exactFieldNames.contains(arg._1)) {
                matched = arg; // last matching entry wins, matching N.toMap behavior
            }
        }

        return matched;
    }

    /**
     * Rejects a field for which Lombok's {@code @Data} or {@code @Builder} would generate a method colliding with a
     * {@code java.lang.Object} method, which makes the generated source uncompilable: the getter {@code getClass()}, or
     * the builder method {@code wait(long)} of a {@code long} field or {@code equals(Object)} of an {@code Object} field.
     * The getter Lombok generates without {@code @Accessors} is named {@code get...} or {@code is...}, so no other
     * no-argument {@code Object} method can collide with it, and the setter {@code set...} collides with none.
     *
     * @param fieldName the field name
     * @param fieldType the field type as written in the generated source (comments, annotations and whitespace are ignored)
     * @param getterName the name of the getter {@code @Data} generates for the field, or {@code null} if none
     * @param builderMethodName the name of the method {@code @Builder} generates for the field, or {@code null} if
     *        {@code @Builder} is not emitted or leaves the field out
     * @param className the generated class name, for the message
     * @param additionalBodyField {@code true} for a field declared in the additional class body, {@code false} for a generated field
     * @throws IllegalArgumentException if the field causes such a collision
     */
    private static void checkLombokFieldMethodCollision(final String fieldName, final String fieldType, final String getterName, final String builderMethodName,
            final String className, final boolean additionalBodyField) throws IllegalArgumentException {
        final String fieldKind = additionalBodyField ? "Additional field '" : "Generated field '";
        final String suggestion = additionalBodyField ? ". Rename the field in EntityCodeConfig.additionalClassBodySource"
                : ". Override EntityCodeConfig.fieldNameConverter or customFieldMappings";
        final String type = normalizeJavaType(fieldType);
        final String field = fieldKind + fieldName + "' of type '" + fieldType + "' in entity class '" + className + "' causes Lombok ";

        // A getter getClass() overrides the final Object.getClass(). (Fluent getters named like another Object method are
        // never generated here: toLombokGetterName returns get.../is... names only.)
        if ("getClass".equals(getterName)) {
            throw new IllegalArgumentException(
                    field + "@Data to generate " + getterName + "(), colliding with java.lang.Object." + getterName + "()" + suggestion);
        }

        // A one-argument builder method named wait(long) overrides the final Object.wait(long); one named equals(Object)
        // returns the builder, not boolean.
        final String objectMethod = "long".equals(type) ? "wait(long)" : Strings.equalsAny(type, "Object", "java.lang.Object") ? "equals(Object)" : null;

        if (objectMethod != null && builderMethodName != null && objectMethod.startsWith(builderMethodName + "(")) {
            throw new IllegalArgumentException(
                    field + "@Builder to generate Builder." + objectMethod + ", colliding with java.lang.Object." + objectMethod + suggestion);
        }
    }

    private static String stripCommentsAndLiteralsFromTypeDeclaration(final String generatedSource) {
        // Find the start of the class-level annotations / class declaration after all package/import lines.
        int bodyStart = 0;

        for (int lineStart = 0, len = generatedSource.length(); lineStart < len;) {
            int lineEnd = generatedSource.indexOf('\n', lineStart);

            if (lineEnd < 0) {
                lineEnd = len;
            }

            final String trimmed = generatedSource.substring(lineStart, lineEnd).trim();

            if (!trimmed.isEmpty() && !trimmed.startsWith("package ") && !trimmed.startsWith("import ")) {
                bodyStart = lineStart;
                break;
            }

            lineStart = lineEnd + 1;
        }

        final StringBuilder sb = new StringBuilder(generatedSource.length() - bodyStart);
        boolean inBlockComment = false;
        boolean inLineComment = false;
        boolean inTextBlock = false;
        char quote = 0;

        for (int i = bodyStart, len = generatedSource.length(); i < len; i++) {
            final char ch = generatedSource.charAt(i);

            if (inBlockComment) {
                if (ch == '*' && i + 1 < len && generatedSource.charAt(i + 1) == '/') {
                    inBlockComment = false;
                    sb.append(' ');
                    i++;
                }
            } else if (inLineComment) {
                if (ch == '\n' || ch == '\r') {
                    inLineComment = false;
                    sb.append(ch);
                }
            } else if (inTextBlock) {
                if (ch == '\\') {
                    i++;
                } else if (generatedSource.startsWith("\"\"\"", i)) {
                    inTextBlock = false;
                    sb.append(" \"\" ");
                    i += 2;
                }
            } else if (quote != 0) {
                if (ch == '\\') {
                    i++;
                } else if (ch == quote || ch == '\n' || ch == '\r') {
                    quote = 0;
                    sb.append(' ');
                }
            } else if (ch == '/' && i + 1 < len && generatedSource.charAt(i + 1) == '/') {
                inLineComment = true;
                i++;
            } else if (ch == '/' && i + 1 < len && generatedSource.charAt(i + 1) == '*') {
                inBlockComment = true;
                i++;
            } else if (generatedSource.startsWith("\"\"\"", i)) {
                inTextBlock = true;
                i += 2;
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
                sb.append(' ');
            } else {
                sb.append(ch);
            }
        }

        return sb.toString();
    }

    private static boolean containsUnqualifiedAnnotation(final String strippedCode, final String simpleAnnotationName) {
        final int nameLen = simpleAnnotationName.length();

        for (int i = 0, len = strippedCode.length(); i < len; i++) {
            if (strippedCode.charAt(i) != '@') {
                continue;
            }

            int j = i + 1;

            while (j < len && Character.isWhitespace(strippedCode.charAt(j))) {
                j++;
            }

            if (j < len && strippedCode.charAt(j) == '@') {
                continue; // "@ @": not an annotation name here (an "@interface X" declaration is excluded by the name match below)
            }

            if (strippedCode.regionMatches(j, simpleAnnotationName, 0, nameLen)) {
                final int after = j + nameLen;

                if (after == len || (!Character.isJavaIdentifierPart(strippedCode.charAt(after)) && strippedCode.charAt(after) != '.')) {
                    return true;
                }
            }
        }

        return false;
    }

    /**
     * Removes the imports of the other built-in annotations ({@code com.landawn.abacus.annotation}, {@code jakarta.persistence},
     * {@code javax.persistence}) with the simple name of the selected one, also when {@code classNamesToImport} requested them:
     * the selected annotation is emitted by its simple name, so a competing import made it ambiguous ("reference to Table is
     * ambiguous"). A body that needs a competitor uses its fully qualified name.
     *
     * @param source the generated source
     * @param selectedClassName the fully qualified name of the selected built-in annotation
     * @return the source without the competing imports
     */
    private static String removeCompetingBuiltInImports(final String source, final String selectedClassName) {
        final String simpleName = selectedClassName.substring(selectedClassName.lastIndexOf('.') + 1);
        String result = source;

        for (final String annotationPackage : BUILT_IN_ANNOTATION_PACKAGES) {
            final String className = annotationPackage + "." + simpleName;

            if (!className.equals(selectedClassName)) {
                result = result.replace("import " + className + ";" + LINE_SEPARATOR, "");
            }
        }

        return result;
    }

    /**
     * Returns whether {@code requestedImports} (the configured {@code classNamesToImport}) imports a type other than
     * {@code className} with the same simple name. The built-in import of {@code className} must then be left out (two
     * single-type imports of one simple name don't compile, JLS 7.5.1), and the generator's own uses of {@code className}
     * are emitted fully qualified.
     *
     * @param className the fully qualified name of a built-in type the generator imports
     * @param requestedImports the requested imports
     * @param ignoreCompetingBuiltInAnnotations {@code true} to ignore a requested {@code Table}/{@code Column}/{@code Id} of
     *        another built-in annotation family, which {@link #removeCompetingBuiltInImports(String, String)} removes instead
     * @return {@code true} if another requested import has the simple name of {@code className} (as javac reads it, see
     *         {@link #toJavacName(String)}); {@code false} if none has, or if {@code className} itself is requested
     */
    private static boolean isSimpleNameImportedFromElsewhere(final String className, final Set<String> requestedImports,
            final boolean ignoreCompetingBuiltInAnnotations) {
        if (requestedImports.isEmpty() || requestedImports.contains(className)) {
            return false;
        }

        final String simpleName = className.substring(className.lastIndexOf('.') + 1);

        for (final String requestedImport : requestedImports) {
            if (requestedImport == null) {
                continue;
            }

            // WHY toJavacName: javac ignores the identifier-ignorable characters of a name (JLS 3.8), so a requested
            // "com.acme.Read<U+200B>Only" imports a type named ReadOnly; compared as spelled, the built-in import stayed
            // next to it (two single-type imports of one simple name).
            final String trimmed = toJavacName(requestedImport.trim());
            final int lastDot = trimmed.lastIndexOf('.');

            if (trimmed.equals(className) || !simpleName.equals(trimmed.substring(lastDot + 1))) {
                continue;
            }

            if (ignoreCompetingBuiltInAnnotations && lastDot > 0 && BUILT_IN_ANNOTATION_PACKAGES.contains(trimmed.substring(0, lastDot))) {
                continue;
            }

            return true;
        }

        return false;
    }

    /**
     * Returns the name the generator emits for a built-in type: its simple name, or its fully qualified name when the
     * simple name means another type where the generator emits it: {@code classNamesToImport} imports another type of
     * that simple name (see {@link #isSimpleNameImportedFromElsewhere(String, Set, boolean)}), the generated class itself
     * has that name, or the name is among {@code shadowingMemberTypeNames}.
     *
     * <p>WHY the generated class name: in a class named {@code EnumType} the simple name always means the class itself
     * (its import can't even be declared, JLS 7.5.1), so {@code enumerated = EnumType.NAME} of the generated
     * {@code @JsonXmlConfig} did not compile, and neither did {@code @ReadOnly} or {@code @Type(...)} on a field of a class
     * named {@code ReadOnly} or {@code Type}.</p>
     *
     * @param className the fully qualified name of the built-in type
     * @param requestedImports the requested imports
     * @param generatedClassName the generated class name
     * @param shadowingMemberTypeNames the member types the additional body declares, for a name emitted inside the class
     *        body (where they shadow an import, JLS 6.4.1); empty for a name emitted before the class declaration
     * @return the simple or fully qualified name to emit
     */
    private static String simpleNameUnlessTaken(final String className, final Set<String> requestedImports, final String generatedClassName,
            final Set<String> shadowingMemberTypeNames) {
        final String simpleName = className.substring(className.lastIndexOf('.') + 1);

        return simpleName.equals(generatedClassName) || shadowingMemberTypeNames.contains(simpleName)
                || isSimpleNameImportedFromElsewhere(className, requestedImports, false) ? className : simpleName;
    }

    /**
     * Removes the import of a built-in type unless the generated class uses its simple name and no other requested type
     * has that simple name; a requested import is always kept (see {@link #removeUnrequestedImport(String, String, Set)}).
     *
     * @param source the generated source
     * @param className the fully qualified name of the built-in type
     * @param usedBySimpleName whether the generated class declaration and body (without comments and literals) use the simple
     *        name to refer to the built-in type
     * @param requestedImports the class names listed in {@code classNamesToImport}
     * @return the source, without the import if it is not needed
     */
    private static String pruneBuiltInImport(final String source, final String className, final boolean usedBySimpleName, final Set<String> requestedImports) {
        return usedBySimpleName && !isSimpleNameImportedFromElsewhere(className, requestedImports, false) ? source
                : removeUnrequestedImport(source, className, requestedImports);
    }

    /**
     * Rejects a generated class name that obscures the leading package segment of a type the generator emits fully
     * qualified inside the class (JLS 6.4.2), such as {@code @com.landawn.abacus.annotation.ReadOnly} in a class named
     * {@code com}.
     *
     * @param className the generated class name
     * @param emittedName the simple or fully qualified name emitted
     * @param kind {@code "annotation"} or {@code "type"}, for the message
     * @throws IllegalArgumentException if {@code className} obscures the package of {@code emittedName}
     */
    private static void checkPackageNotObscured(final String className, final String emittedName, final String kind) throws IllegalArgumentException {
        if (obscuresLeadingPackageSegment(className, emittedName)) {
            throw new IllegalArgumentException("Generated class name '" + className + "' obscures the package of " + kind + " '" + emittedName
                    + "'. Configure EntityCodeConfig.className with a different name");
        }
    }

    /**
     * Removes the import of the given type from the generated source, unless {@code classNamesToImport} requested it. A
     * requested import that duplicates a default import is not emitted on its own line, and the additional class body may
     * use the type in a way the unused-import checks don't detect (e.g. {@code @Builder} on a nested class).
     *
     * @param source the generated source
     * @param className the fully qualified name of the imported type
     * @param requestedImports the class names listed in {@code classNamesToImport}
     * @return the source without the import, or {@code source} itself if the import was requested
     */
    private static String removeUnrequestedImport(final String source, final String className, final Set<String> requestedImports) {
        return requestedImports.contains(className) ? source : source.replace("import " + className + ";" + LINE_SEPARATOR, "");
    }

    /**
     * Returns the name that must be in scope for each parameterized type referenced by a field type: for every
     * (possibly dotted) type name directly followed by {@code <}, its first segment. For example,
     * {@code Map<String, List<String>>} yields {@code Map} and {@code List}; {@code Map.Entry<K, V>} yields {@code Map}
     * (importing {@code java.util.Map.Entry} would leave the qualifier {@code Map} unresolved); and a fully qualified
     * {@code java.util.List<String>} yields only {@code java}, which never names a {@code java.util} type.
     * Annotation names are ignored.
     *
     * @param type the field type source
     * @return the first name segments of the parameterized types, in order of appearance
     */
    private static List<String> getParameterizedTypeFirstNameSegments(final String type) {
        final List<String> result = new ArrayList<>();
        final int len = type.length();
        int i = 0;

        while (i < len) {
            if (!Character.isJavaIdentifierStart(type.charAt(i))) {
                i++;
                continue;
            }

            final int start = i;
            final boolean isAnnotation = start > 0 && type.charAt(start - 1) == '@';
            int firstSegmentEnd = -1;

            while (i < len && (Character.isJavaIdentifierPart(type.charAt(i)) || type.charAt(i) == '.')) {
                if (type.charAt(i) == '.' && firstSegmentEnd < 0) {
                    firstSegmentEnd = i;
                }

                i++;
            }

            int next = i;

            while (next < len && Character.isWhitespace(type.charAt(next))) {
                next++;
            }

            if (!isAnnotation && next < len && type.charAt(next) == '<') {
                result.add(type.substring(start, firstSegmentEnd < 0 ? i : firstSegmentEnd));
            }
        }

        return result;
    }

    /**
     * Recognizes the field declarations in the given lines of a class body source; see
     * {@link EntityCodeConfig#getAdditionalClassBodySource()} for the declarations that are recognized.
     *
     * @param lines the class body source lines
     * @return one tuple of (type, field name, skipInCopy) per recognized field, in source order
     */
    private static List<Tuple3<String, String, Boolean>> parseAdditionalFields(final Stream<String> lines) {
        return lines
                // Strip comments so a declaration written as "private Set<X> s; // note" still parses (and gets its
                // import + copy() assignment). Block comments are removed too: inside a declaration they were parsed as
                // code, so "private int a /* c */;" was rejected as malformed, "private /* c */ final int a = 1;" got a
                // copy() assignment to a final field, and a ',' inside a comment split off a declarator copy() assigned.
                // Comment markers inside a string/char literal are kept, so initializers like "https://..." are preserved.
                .map(JdbcCodeGenerationUtil::stripJavaComments)
                .map(Strings::strip)
                // .peek(Fn.println())
                .filter(Fn.notEmpty())
                .filter(it -> Strings.startsWithAny(it, "private ", "protected ", "public ") && it.endsWith(";"))
                // One physical line may contain multiple declarations. Split only at top-level
                // semicolons so literals and nested initializer expressions remain intact.
                .flatMap(line -> Stream.of(splitJavaFieldDeclarations(line)))
                .map(Strings::strip)
                .filter(declaration -> Strings.startsWithAny(declaration, "private ", "protected ", "public "))
                .map(declaration -> {
                    String decl = declaration.substring(declaration.indexOf(' ') + 1).trim();
                    boolean skipInCopy = false;

                    // Strip remaining modifiers AND any interspersed annotations (e.g. "private @Deprecated final int x = 1;")
                    // so static/final after an annotation still sets skipInCopy = true and leaves the bare type.
                    while (true) {
                        if (decl.startsWith("@")) {
                            final int afterAnnotation = skipLeadingJavaAnnotation(decl, 0);

                            if (afterAnnotation > 0) {
                                decl = decl.substring(afterAnnotation).trim();
                                continue;
                            }
                        }

                        if (Strings.startsWithAny(decl, "static ", "final ")) {
                            skipInCopy = true;
                            decl = decl.substring(decl.indexOf(' ') + 1).trim();
                        } else if (Strings.startsWithAny(decl, "transient ", "volatile ")) {
                            decl = decl.substring(decl.indexOf(' ') + 1).trim();
                        } else {
                            break;
                        }
                    }

                    return Tuple.of(decl, skipInCopy);
                })
                .flatMap(declAndSkip -> {
                    try {
                        return Stream.of(parseAdditionalFieldDeclaration(declAndSkip._1, declAndSkip._2));
                    } catch (final IllegalArgumentException e) {
                        // Not a field if a parameter list or body (outside annotations) precedes any initializer: a one-line type
                        // or method declaration (including native/abstract methods with a throws clause), e.g.
                        // "public enum Status { A, B };" or "public native void foo() throws IOException;".
                        final String declarationHead = stripLeadingAndInlineAnnotations(stripJavaInitializer(declAndSkip._1));

                        if (declarationHead.indexOf('(') >= 0 || declarationHead.indexOf('{') >= 0) {
                            return Stream.<Tuple3<String, String, Boolean>> empty();
                        }

                        throw e;
                    }
                })
                .toList();
    }

    private static int skipLeadingJavaAnnotation(final String src, final int atIndex) {
        final int len = src.length();
        int i = atIndex + 1;

        while (i < len && Character.isWhitespace(src.charAt(i))) {
            i++;
        }

        if (i >= len || !Character.isJavaIdentifierStart(src.charAt(i))) {
            return -1;
        }

        while (true) {
            while (i < len && Character.isJavaIdentifierPart(src.charAt(i))) {
                i++;
            }

            int j = i;

            while (j < len && Character.isWhitespace(src.charAt(j))) {
                j++;
            }

            if (j >= len || src.charAt(j) != '.') {
                i = j;
                break;
            }

            j++;

            while (j < len && Character.isWhitespace(src.charAt(j))) {
                j++;
            }

            if (j >= len || !Character.isJavaIdentifierStart(src.charAt(j))) {
                return -1;
            }

            i = j;
        }

        if (i < len && src.charAt(i) == '(') {
            int depth = 0;
            char quote = 0;

            for (; i < len; i++) {
                final char ch = src.charAt(i);

                if (quote != 0) {
                    if (ch == '\\') {
                        i++;
                    } else if (ch == quote) {
                        quote = 0;
                    }
                } else if (ch == '"' || ch == '\'') {
                    quote = ch;
                } else if (ch == '(') {
                    depth++;
                } else if (ch == ')' && --depth == 0) {
                    return i + 1;
                }
            }

            return -1;
        }

        return i;
    }

    private static String stripLeadingAndInlineAnnotations(final String src) {
        if (src.indexOf('@') < 0) {
            return src;
        }

        final StringBuilder sb = new StringBuilder(src.length());

        for (int i = 0, len = src.length(); i < len;) {
            if (src.charAt(i) == '@') {
                final int after = skipLeadingJavaAnnotation(src, i);

                if (after > i) {
                    sb.append(' ');
                    i = after;
                    continue;
                }
            }

            sb.append(src.charAt(i));
            i++;
        }

        return sb.toString().trim();
    }

    /**
     * Removes the comments from a single source line that begins in code: each block comment closed on the line is
     * replaced by a space, so the tokens it separated stay apart, and a line comment or a block comment left open at
     * the end of the line is removed to the end of the line. Comment markers inside a string or character literal are
     * kept.
     *
     * @param line the source line to process
     * @return the line without its comments
     */
    private static String stripJavaComments(final String line) {
        StringBuilder sb = null;
        int copiedTo = 0;
        char quote = 0;

        for (int i = 0, len = line.length(); i < len; i++) {
            final char ch = line.charAt(i);

            if (quote != 0) {
                if (ch == '\\') {
                    i++; // skip the escaped character
                } else if (ch == quote) {
                    quote = 0;
                }
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
            } else if (ch == '/' && i + 1 < len && (line.charAt(i + 1) == '/' || line.charAt(i + 1) == '*')) {
                if (sb == null) {
                    sb = new StringBuilder(len);
                }

                sb.append(line, copiedTo, i);

                final int commentEnd = line.charAt(i + 1) == '*' ? line.indexOf("*/", i + 2) : -1;

                if (commentEnd < 0) {
                    return sb.toString();
                }

                sb.append(' ');
                copiedTo = commentEnd + 2;
                i = copiedTo - 1;
            }
        }

        return sb == null ? line : sb.append(line, copiedTo, line.length()).toString();
    }

    /**
     * Returns the code lines of a class body source, split at the Java line terminators ({@code \r\n}, {@code \r} or
     * {@code \n}). Text block content is not mistaken for a field declaration: of a line that begins inside a text block,
     * only the code after the end of the statement that text block belongs to (its first {@code ;} after the closing
     * delimiter at the brace depth the line begins at or a lower one) is returned, preceded by a space (nothing if that
     * statement does not end on the line); the code after each later {@code ;} at a lower depth than the previous one is
     * returned as well, preceded by a space, so that a member following the body that statement lies in (an anonymous
     * class or lambda body, or an array initializer, closed on the line) is returned on its own. Of a line that begins
     * inside a block comment, only the code after the end of that comment is returned, preceded by a space in place of the
     * comment (nothing if the comment does not end on the line). With {@code topLevelOnly}, a line that begins inside a
     * brace-delimited body (a nested type, method, initializer block, array initializer, or anonymous class), whose
     * members are not fields of the enclosing class, is left out too, and of a line that begins inside a text block, only
     * the code after the first top-level {@code ;} (after the closing delimiter) is returned, whatever depth the line
     * begins at. Comments that begin in code on a returned line are kept;
     * see {@link #stripJavaComments(String)}.
     *
     * @param source the class body source
     * @param topLevelOnly whether to also leave out the lines that begin inside a brace-delimited body
     * @return the selected lines, in source order
     */
    private static List<String> getSourceCodeLines(final String source, final boolean topLevelOnly) {
        final List<String> result = new ArrayList<>();
        int braceDepth = 0;
        boolean inBlockComment = false;
        boolean inTextBlock = false;

        for (final String line : LINE_SPLITTER.split(source, -1)) {
            final boolean selected = braceDepth == 0 || !topLevelOnly;

            if (selected && !inBlockComment && !inTextBlock) {
                result.add(line);
            }

            // WHY: code may follow the end of a block comment begun on an earlier line ("*/ private List<String> tags;");
            // dropping the whole line lost that declaration (no java.util import, no copy() assignment). Comment content
            // does not change the brace depth, so the selection made at the start of the line applies to that code too.
            boolean addCodeAfterComment = selected && inBlockComment;
            // WHY: likewise after a text block ("""; private List<String> tags;"). The code right after its closing delimiter
            // continues the statement begun on an earlier line, so the code after that statement's ';' is returned.
            boolean addCodeAfterTextBlock = inTextBlock;
            // WHY: the statement may end at a lower brace depth than the line begins at ("""}; private List<String> tags;"
            // closing an array initializer), and may lie in a body the line closes ("""; } }; private List<String> tags;" in
            // an anonymous class or lambda block): only a ';' at the line's starting depth was taken, so that code was dropped
            // (no java.util import; the generated source did not compile). The code after each ';' that ends a statement
            // further out than the last one is returned too; with topLevelOnly, only the code after a top-level ';'.
            int statementEndDepth = topLevelOnly ? 0 : braceDepth;
            boolean textBlockStatementOpen = false;
            char quote = 0; // String and character literals end on their line; only text blocks span lines.

            for (int i = 0, len = line.length(); i < len; i++) {
                final char ch = line.charAt(i);

                if (inBlockComment) {
                    if (ch == '*' && i + 1 < len && line.charAt(i + 1) == '/') {
                        inBlockComment = false;
                        i++;

                        if (addCodeAfterComment) {
                            // A space replaces the comment, as stripJavaComments does, so tokens around it stay apart.
                            result.add(" " + line.substring(i + 1));
                            addCodeAfterComment = false;
                        }
                    }
                } else if (inTextBlock) {
                    if (ch == '\\') {
                        i++;
                    } else if (line.startsWith("\"\"\"", i)) {
                        inTextBlock = false;
                        textBlockStatementOpen = addCodeAfterTextBlock;
                        i += 2;
                    }
                } else if (quote != 0) {
                    if (ch == '\\') {
                        i++;
                    } else if (ch == quote) {
                        quote = 0;
                    }
                } else if (ch == '/' && i + 1 < len && line.charAt(i + 1) == '/') {
                    break;
                } else if (ch == '/' && i + 1 < len && line.charAt(i + 1) == '*') {
                    inBlockComment = true;
                    i++;
                } else if (line.startsWith("\"\"\"", i)) {
                    inTextBlock = true;
                    i += 2;
                } else if (ch == '"' || ch == '\'') {
                    quote = ch;
                } else if (ch == ';' && textBlockStatementOpen && braceDepth <= statementEndDepth) {
                    result.add(" " + line.substring(i + 1));
                    statementEndDepth = braceDepth - 1;
                    addCodeAfterTextBlock = false; // a text block opened later on the line is part of the code returned
                } else if (ch == '{') {
                    braceDepth++;
                } else if (ch == '}' && braceDepth > 0) {
                    braceDepth--;
                }
            }
        }

        return result;
    }

    /**
     * Builds a metadata-only query for the specified table under the fixed identifier-quoting policy.
     *
     * @param conn the connection; used to resolve the identifier delimiter only if quoting is enabled
     * @param tableName the name of the table to query
     * @return a {@code SELECT} statement that matches no rows, used to read column metadata
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or the table name is {@code null}, blank, or malformed, or
     *         a part is explicitly delimited, non-simple or a common reserved name while quoting is disabled
     * @throws UncheckedSQLException if reading database product or identifier quote metadata fails when quoting is enabled.
     */
    private static String createQueryByTableName(final Connection conn, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(tableName, cs.tableName);
        JdbcUtil.splitQualifiedSqlIdentifier(tableName, cs.tableName);

        return createQueryByTableName(tableName,
                SqlIdentifierUtil.isIdentifierQuotingEnabled() ? SqlIdentifierUtil.quoteString(conn, JdbcUtil.getDBProductInfo(conn)) : null);
    }

    /**
     * Builds a {@code SELECT} query with a {@code WHERE 1 > 2} condition that matches no rows; used to obtain
     * column metadata through {@link ResultSetMetaData} without reading any data.
     *
     * @param tableName the qualified table name; each part must be a simple undelimited name while quoting is disabled
     * @param identifierQuote the connection's identifier delimiter, or {@code null} when quoting is disabled or unsupported
     * @return a {@code SELECT} statement that matches no rows
     * @throws IllegalArgumentException if the table name is {@code null}, blank, malformed, or cannot be rendered under
     *         the current identifier-quoting policy.
     */
    private static String createQueryByTableName(final String tableName, final String identifierQuote) throws IllegalArgumentException {
        return "SELECT * FROM " + SqlIdentifierUtil.renderTableNameWithQuote(tableName, identifierQuote) + " WHERE 1 > 2";
    }

    /**
     * Rejects an entity or table name that is {@code null}, blank, or left empty by
     * {@link #stripSurroundingWhitespaceAndControlChars(String)}.
     *
     * <p>WHY the second check: {@code Strings.isBlank} only counts whitespace, so a name made of other control characters
     * (such as U+0001) passed it, although the name the generator uses is empty: with {@code config.className} set, the
     * entity was generated with {@code @Table(name = "")}.</p>
     *
     * @param entityName the entity or table name
     * @param argName the argument name for the error message
     * @throws IllegalArgumentException if {@code entityName} is {@code null}, blank, or consists only of whitespace and
     *         control characters
     */
    private static void checkEntityNameNotBlank(final String entityName, final String argName) throws IllegalArgumentException {
        N.checkArgNotBlank(entityName, argName);

        if (stripSurroundingWhitespaceAndControlChars(entityName).isEmpty()) {
            throw new IllegalArgumentException("'" + argName + "' cannot consist only of whitespace and control characters");
        }
    }

    /**
     * Rejects a table name that is malformed or, while identifier quoting is disabled, cannot be rendered under that
     * policy. Used by the {@code DataSource} overloads before they open a connection, and by the {@code Connection}
     * overloads that validate further arguments, so that both report an invalid table name before another invalid argument.
     *
     * @param tableName the non-blank, possibly qualified table name
     * @throws IllegalArgumentException if the table name is malformed, or a part is explicitly delimited, non-simple or
     *         a common reserved name while quoting is disabled
     */
    private static void checkTableName(final String tableName) throws IllegalArgumentException {
        if (SqlIdentifierUtil.isIdentifierQuotingEnabled()) {
            JdbcUtil.splitQualifiedSqlIdentifier(tableName, cs.tableName);
        } else {
            // Rendering under the disabled-quoting policy needs no connection, so a reserved (order), non-simple
            // (order-history) or delimited ("Users") name is rejected here instead of after ds.getConnection(), which could
            // otherwise fail or block first and report a connection problem for an argument that can never be rendered.
            SqlIdentifierUtil.renderTableNameWithQuote(tableName, null);
        }
    }

    /**
     * Resolves the Java type name for a result-set column. Driver-specific date/time classes are normalized to
     * the corresponding {@code java.sql} types, the {@code "java.lang."} prefix of a {@code java.lang} type is stripped, and wrapper
     * classes are mapped to their primitive names. An unresolvable class name is kept as reported. When the metadata
     * reports no class or {@code java.lang.Object}, the type is derived from the column's SQL type (see
     * {@link #getColumnClassNameBySqlType(ResultSetMetaData, int)}), and {@code Object} is used only if that is unknown too.
     *
     * @param rsmd the result-set metadata
     * @param columnIndex the 1-based column index
     * @return the Java type name to use for the column
     * @throws SQLException if the metadata cannot be read
     */
    private static String getColumnClassName(final ResultSetMetaData rsmd, final int columnIndex) throws SQLException {
        String columnClassName = rsmd.getColumnClassName(columnIndex);

        if (Strings.isEmpty(columnClassName) || Object.class.getName().equals(columnClassName)) {
            // Some drivers (e.g. SQLite) report a column's class from the value in the current row, so a result without
            // rows, such as the WHERE 1 > 2 metadata query, or a NULL first value reports every column as Object.
            columnClassName = getColumnClassNameBySqlType(rsmd, columnIndex);
        }

        try {
            columnClassName = ClassUtil.getCanonicalClassName(ClassUtil.forName(columnClassName));
        } catch (final Throwable e) {
            logger.debug(e, "Failed to resolve JDBC column class({}); using reported name", columnClassName);
        }

        // The case-insensitive suffix checks also cover oracle.sql.TIMESTAMP/DATE/TIME; only the
        // TZ/LTZ variants need explicit matches.
        if ("oracle.sql.TIMESTAMPTZ".equals(columnClassName) || "oracle.sql.TIMESTAMPLTZ".equals(columnClassName)
                || Strings.endsWithIgnoreCase(columnClassName, ".Timestamp") || Strings.endsWithIgnoreCase(columnClassName, ".DateTime")) {
            columnClassName = ClassUtil.getCanonicalClassName(java.sql.Timestamp.class);
        } else if (Strings.endsWithIgnoreCase(columnClassName, ".Date")) {
            columnClassName = ClassUtil.getCanonicalClassName(java.sql.Date.class);
        } else if (Strings.endsWithIgnoreCase(columnClassName, ".Time")) {
            columnClassName = ClassUtil.getCanonicalClassName(java.sql.Time.class);
        }

        // Strip only a LEADING "java.lang." package prefix: a global replace would corrupt any
        // (pathological) type whose qualified name merely contains that substring.
        columnClassName = removeJavaLangPackage(columnClassName);

        return eccClassNameMap.getOrDefault(columnClassName, columnClassName);
    }

    /**
     * Derives a column's Java class name from its {@link java.sql.Types SQL type}, for drivers that report no class or
     * {@code java.lang.Object}. The JDBC default mapping of {@link ResultSet#getObject(int)} is used, except that
     * {@code BLOB} maps to {@code byte[]} and {@code CLOB}/{@code NCLOB} to {@code String}, the values such drivers
     * return for them. A type the vendor type number doesn't identify (for example {@code OTHER}) is looked up by its
     * type name when that is a standard {@link JDBCType} name. The type name {@code DATETIME} maps to
     * {@code java.sql.Timestamp}, also when the driver reports it as {@code DATE} (as the SQLite driver does).
     *
     * @param rsmd the result-set metadata
     * @param columnIndex the 1-based column index
     * @return the Java class name for the column's SQL type, or {@code java.lang.Object} if the type is unknown
     * @throws SQLException if the metadata cannot be read
     */
    private static String getColumnClassNameBySqlType(final ResultSetMetaData rsmd, final int columnIndex) throws SQLException {
        final String columnTypeName = Strings.nullToEmpty(rsmd.getColumnTypeName(columnIndex));
        final int parenIndex = columnTypeName.indexOf('(');
        // Drop a length/precision suffix such as VARCHAR(20) or DECIMAL(10, 2).
        final String typeName = (parenIndex < 0 ? columnTypeName : columnTypeName.substring(0, parenIndex)).trim().toUpperCase(Locale.ROOT);

        if ("DATETIME".equals(typeName)) {
            return ClassUtil.getCanonicalClassName(java.sql.Timestamp.class);
        }

        String className = getClassNameBySqlType(rsmd.getColumnType(columnIndex));

        if (className == null && !typeName.isEmpty()) {
            try {
                className = getClassNameBySqlType(JDBCType.valueOf(typeName).getVendorTypeNumber());
            } catch (final IllegalArgumentException e) {
                // Not a standard JDBC type name.
            }
        }

        return className == null ? Object.class.getName() : className;
    }

    /**
     * Maps a {@link java.sql.Types} constant to the Java class name used for a column of that type.
     *
     * @param sqlType the {@link java.sql.Types} constant
     * @return the Java class name, or {@code null} if the type has no value type that generated entities can use
     */
    private static String getClassNameBySqlType(final int sqlType) {
        return switch (sqlType) {
            case Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR, Types.NCHAR, Types.NVARCHAR, Types.LONGNVARCHAR, Types.CLOB, Types.NCLOB -> "java.lang.String";
            case Types.BIT, Types.BOOLEAN -> "java.lang.Boolean";
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER -> "java.lang.Integer";
            case Types.BIGINT -> "java.lang.Long";
            case Types.REAL -> "java.lang.Float";
            case Types.FLOAT, Types.DOUBLE -> "java.lang.Double";
            case Types.NUMERIC, Types.DECIMAL -> "java.math.BigDecimal";
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> "byte[]";
            case Types.DATE -> "java.sql.Date";
            case Types.TIME -> "java.sql.Time";
            case Types.TIMESTAMP -> "java.sql.Timestamp";
            case Types.TIME_WITH_TIMEZONE -> "java.time.OffsetTime";
            case Types.TIMESTAMP_WITH_TIMEZONE -> "java.time.OffsetDateTime";
            default -> null;
        };
    }

    /**
     * Removes the {@code java.lang.} package prefix from a type name when the type is implicitly imported, that is,
     * declared in {@code java.lang} itself (including its nested types, such as {@code Character.UnicodeScript}).
     * A type of a {@code java.lang} subpackage keeps its qualified name: {@code java.lang.annotation.ElementType}
     * shortened to {@code annotation.ElementType} would not compile. The prefix is removed only when the type's simple
     * name follows it directly: a name written with a type annotation, whitespace or a comment after the prefix
     * ({@code java.lang.@A String}) is returned as it is.
     *
     * @param className the type name
     * @return the type name without the {@code java.lang.} prefix when that prefix is redundant
     */
    private static String removeJavaLangPackage(final String className) {
        final String name = Strings.removeStart(className, "java.lang.");

        // WHY: a fieldTypeConverter returns "java.lang.@A String" to place a TYPE_USE-only annotation, which must follow
        // the qualifier (JLS 9.7.4). Stripping the prefix left "@A String": emitted as that it is not the type as returned,
        // and when String is shadowed, the qualifier was put back before an annotation that can't be resolved
        // ("@A java.lang.String"), which does not compile.
        if (Strings.isEmpty(name) || !Character.isJavaIdentifierStart(name.charAt(0))) {
            return className;
        }

        // Package names are lower case and java.lang declares no lower-case type, so a lower-case qualifier is a subpackage.
        return name.indexOf('.') > 0 && Character.isLowerCase(name.charAt(0)) ? className : name;
    }

    /**
     * Rejects a generated class name that shadows a {@code java.lang} type referenced by its simple name (in generated
     * fields or the property-name interface) or obscures the leading package segment of a qualified type or annotation
     * name used inside the class body (JLS 6.4.2): the types of the generated fields and of the fields recognized in the
     * additional class body (with the annotations inside them), and the annotations written before or among the
     * modifiers of a top-level field of the additional class body. The rest of the additional class body is not checked
     * (best effort; a qualified name inside a method body, for example). A simple name in an additional field's type is
     * not checked for shadowing: that source is written inside the generated class, so the name means the class itself.
     *
     * <p>A qualified type whose leading segment is the class name and whose next segment names a member type of the class,
     * such as {@code user.Address} in a class {@code user} declaring {@code Address} in the additional class body (or the
     * generated property-name interface {@code user.x} or Lombok builder class {@code user.userBuilder}), refers to that
     * member type (a self-qualified name, JLS 6.5.5.2) and is accepted, except as the type of a {@code customFieldMappings}
     * class: that is a compiled class, which the member type would hide.</p>
     *
     * @param className the generated class name
     * @param fieldNames the names of the generated fields, parallel to {@code fieldTypes}
     * @param fieldTypes the emitted types of the generated fields
     * @param classMappedFieldNames the generated fields whose type is a {@code customFieldMappings} class
     * @param additionalFields the fields recognized in the additional class body, as (type, name, skipInCopy) tuples
     * @param additionalBody the top-level members of the additional class body (see
     *        {@link #splitAdditionalClassBodyMembers(String)}), or {@code null} if there is none
     * @param memberTypeNames the names of the member types of the class: those declared in the additional class body, and the
     *        generated property-name interface and builder class
     * @param generatePropNameTable whether the property-name interface (whose constants are of type {@code String}) is generated
     * @throws IllegalArgumentException if {@code className} obscures the leading package segment of a generated or additional field's
     *         type or of an additional field's annotation, or names a public {@code java.lang} type that a generated field's type (or the
     *         property-name interface) refers to by its simple name
     */
    private static void checkGeneratedClassNameShadowsOrObscuresTypes(final String className, final List<String> fieldNames, final List<String> fieldTypes,
            final Set<String> classMappedFieldNames, final List<Tuple3<String, String, Boolean>> additionalFields, final JavaMembers additionalBody,
            final Set<String> memberTypeNames, final boolean generatePropNameTable) throws IllegalArgumentException {
        final String suggestion = ". Configure EntityCodeConfig.className with a different name";

        for (int i = 0, size = fieldTypes.size(); i < size; i++) {
            if (obscuresLeadingPackageSegment(className, fieldTypes.get(i),
                    classMappedFieldNames.contains(fieldNames.get(i)) ? Collections.emptySet() : memberTypeNames)) {
                throw new IllegalArgumentException("Generated class name '" + className + "' obscures the package of type '" + fieldTypes.get(i)
                        + "' used by generated field '" + fieldNames.get(i) + "'" + suggestion);
            }
        }

        for (final Tuple3<String, String, Boolean> additionalField : additionalFields) {
            if (obscuresLeadingPackageSegment(className, additionalField._1, memberTypeNames)) {
                throw new IllegalArgumentException("Generated class name '" + className + "' obscures the package of type '" + additionalField._1
                        + "' used by additional field '" + additionalField._2 + "'" + suggestion);
            }
        }

        // WHY the annotations before or among the modifiers: the recognized field types above don't include them
        // ("private @user.acme.A String money;"), and a declaration beginning with one ("@user.acme.A private String
        // money;") is not recognized there at all, so a class user with such a field was accepted although javac reads
        // user as the class there. Only a lower-case class name can obscure a package (see obscuresLeadingPackageSegment).
        if (additionalBody != null && Character.isLowerCase(className.charAt(0))) {
            for (final String member : additionalBody.members()) {
                final List<AdditionalBodyField> fields = parseAdditionalBodyFieldMember(member);

                for (final String annotation : fields.isEmpty() ? Collections.<String> emptyList() : fields.get(0).annotations()) {
                    if (obscuresLeadingPackageSegment(className, annotation, memberTypeNames)) {
                        throw new IllegalArgumentException("Generated class name '" + className + "' obscures the package of annotation '"
                                + getJavaAnnotationName(annotation) + "' used by additional field '" + fields.get(0).name() + "'" + suggestion);
                    }
                }
            }
        }

        if (!isPublicJavaLangType(className)) {
            return;
        }

        if (generatePropNameTable && "String".equals(className)) {
            throw new IllegalArgumentException(
                    "Generated class name 'String' shadows java.lang.String, the type of the generated property-name constants" + suggestion);
        }

        for (int i = 0, size = fieldTypes.size(); i < size; i++) {
            if (referencesUnqualifiedName(fieldTypes.get(i), className)) {
                throw new IllegalArgumentException("Generated class name '" + className + "' shadows java.lang." + className
                        + ", which the type of generated field '" + fieldNames.get(i) + "' refers to" + suggestion);
            }
        }

        // The types of additional fields are deliberately not checked for shadowing: the user wrote that source inside the
        // generated class, where the simple name resolves to the class itself (JLS 6.4.1), so it compiles as a self-reference,
        // e.g. "private Record parent;" in a class named Record.
    }

    private static boolean obscuresLeadingPackageSegment(final String className, final String typeSource) {
        return obscuresLeadingPackageSegment(className, typeSource, Collections.emptySet());
    }

    /**
     * Tests whether {@code className} obscures the leading package segment of a qualified type name in {@code typeSource}.
     * Whitespace and comments around the {@code '.'} and type annotations after it ({@code user . @A Address}) are allowed,
     * as Java allows them; a segment after such an annotation ({@code org.acme.@A user.Inner}) is not a leading one. Of an annotation only the (possibly qualified) name is checked, not its argument list: the
     * arguments are expressions, in which {@code user.MAX} or {@code user.class} names the class itself; string and
     * character literals are not names.
     *
     * @param className the generated class name
     * @param typeSource the type source, which may contain several (e.g. generic) type names
     * @param memberTypeNames the member types of the generated class: {@code className.M} with {@code M} among them is a
     *        self-qualified member type name, not an obscured package
     * @return {@code true} if a qualified name in {@code typeSource} starts with {@code className} as an obscured package name
     */
    private static boolean obscuresLeadingPackageSegment(final String className, final String typeSource, final Set<String> memberTypeNames) {
        if (Strings.isEmpty(typeSource) || typeSource.indexOf('.') <= 0) {
            return false;
        }

        // WHY a token scan: Java allows whitespace, comments and type annotations around the '.', so "user .Address" must be
        // checked and "user. Address" or "user.@A Address" naming a declared member type Address must be accepted.
        char previousToken = 0; // the last character before the current token, outside whitespace and comments; 'a' for a name

        for (int i = 0, len = typeSource.length(); i < len;) {
            final char ch = typeSource.charAt(i);

            if (Character.isWhitespace(ch) || isJavaCommentStart(typeSource, i)) {
                i = skipJavaWhitespaceAndComments(typeSource, i);
                continue;
            }

            if (ch == '"' || ch == '\'') {
                i = skipJavaLiteral(typeSource, i);
                previousToken = ch;
                continue;
            }

            if (ch == '@') {
                final int afterAnnotation = skipLeadingJavaAnnotation(typeSource, i);

                // WHY skip the arguments: they are expressions, in which the class name is in scope as a type (JLS 6.3), so
                // "user.MAX" (a constant of the class) or "user.class" in @A(...) compiles in a class user; only the
                // annotation's own (possibly qualified) name is a type name to check.
                if (afterAnnotation > i) {
                    final int nameEnd = typeSource.charAt(afterAnnotation - 1) == ')' ? typeSource.indexOf('(', i) : afterAnnotation;

                    if (obscuresLeadingPackageSegment(className, typeSource.substring(i + 1, nameEnd), memberTypeNames)) {
                        return true;
                    }

                    // WHY previousToken is kept: a type annotation (with or without arguments) may stand between the '.' and
                    // the next segment, so in "org.acme.@A user.Inner" the segment user is still qualified by org.acme and is
                    // not a leading name; taking the annotation for the previous token rejected that type in a class user.
                    i = afterAnnotation;
                    continue;
                }
            }

            if (!Character.isJavaIdentifierStart(ch)) {
                previousToken = ch;
                i++;
                continue;
            }

            final int start = i;

            while (i < len && Character.isJavaIdentifierPart(typeSource.charAt(i))) {
                i++;
            }

            // Only a class name starting with a lower-case letter is taken for a package name it obscures (standard package
            // conventions: com, org, jakarta, javax, etc.); a capitalized qualifier such as Map in Map.Entry is taken for a
            // type name and not checked here.
            if (previousToken != '.' && Character.isLowerCase(className.charAt(0)) && className.contentEquals(typeSource.subSequence(start, i))) {
                final int dot = skipJavaWhitespaceAndComments(typeSource, i);

                // WHY the member types: inside the class its own name is in scope as a type (JLS 6.3), so className.M names its
                // member type M (JLS 6.5.5.2) and compiles; only without such a member is className taken for an obscured package.
                if (dot < len && typeSource.charAt(dot) == '.' && !memberTypeNames.contains(memberNameAfterDot(typeSource, dot))) {
                    return true;
                }
            }

            previousToken = 'a';
        }

        return false;
    }

    /**
     * Returns the identifier that follows the {@code '.'} at {@code dotIndex}, after whitespace, comments and type annotations.
     *
     * @param source the type source
     * @param dotIndex the index of the {@code '.'}
     * @return the identifier, or an empty string if none follows
     */
    private static String memberNameAfterDot(final String source, final int dotIndex) {
        final int len = source.length();
        int start = skipJavaWhitespaceAndComments(source, dotIndex + 1);

        while (start < len && source.charAt(start) == '@') {
            final int afterAnnotation = skipLeadingJavaAnnotation(source, start);

            if (afterAnnotation <= start) {
                return "";
            }

            start = skipJavaWhitespaceAndComments(source, afterAnnotation);
        }

        int end = start;

        if (end < len && Character.isJavaIdentifierStart(source.charAt(end))) {
            while (end < len && Character.isJavaIdentifierPart(source.charAt(end))) {
                end++;
            }
        }

        return source.substring(start, end);
    }

    private static boolean isJavaCommentStart(final String source, final int index) {
        return source.charAt(index) == '/' && index + 1 < source.length() && (source.charAt(index + 1) == '/' || source.charAt(index + 1) == '*');
    }

    /**
     * Skips the whitespace and Java comments starting at {@code index}.
     *
     * @param source the Java source
     * @param index the index to start at
     * @return the index of the first character that is neither whitespace nor part of a comment, or the source length
     */
    private static int skipJavaWhitespaceAndComments(final String source, int index) {
        final int len = source.length();

        while (index < len) {
            if (Character.isWhitespace(source.charAt(index))) {
                index++;
            } else if (isJavaCommentStart(source, index)) {
                if (source.charAt(index + 1) == '/') {
                    while (index < len && source.charAt(index) != '\n' && source.charAt(index) != '\r') {
                        index++;
                    }
                } else {
                    final int end = source.indexOf("*/", index + 2);
                    index = end < 0 ? len : end + 2;
                }
            } else {
                break;
            }
        }

        return index;
    }

    /**
     * Skips the string or character literal opening at {@code quoteIndex}. Text blocks are not recognized; a type source
     * contains none.
     *
     * @param source the Java source
     * @param quoteIndex the index of the opening quote
     * @return the index after the closing quote, or the source length if the literal is not closed
     */
    private static int skipJavaLiteral(final String source, final int quoteIndex) {
        final char quote = source.charAt(quoteIndex);

        for (int i = quoteIndex + 1, len = source.length(); i < len; i++) {
            final char ch = source.charAt(i);

            if (ch == '\\') {
                i++;
            } else if (ch == quote) {
                return i + 1;
            }
        }

        return source.length();
    }

    /**
     * Tests whether {@code simpleName} names a public type declared in {@code java.lang}, without initializing it.
     *
     * @param simpleName a valid Java type identifier
     * @return {@code true} if {@code java.lang.simpleName} is a public type
     */
    private static boolean isPublicJavaLangType(final String simpleName) {
        try {
            return Modifier.isPublic(Class.forName("java.lang." + simpleName, false, null).getModifiers());
        } catch (final ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    /**
     * Tests whether a type source refers to {@code simpleName} as an unqualified name: {@code String} is referenced by
     * {@code String[]} and {@code Map<String, Integer>}, but not by {@code java.lang.String}.
     *
     * @param type the type source
     * @param simpleName the simple name to look for
     * @return {@code true} if a name in {@code type} that is not preceded by a {@code .} qualifier equals {@code simpleName}
     */
    private static boolean referencesUnqualifiedName(final String type, final String simpleName) {
        for (int i = 0, len = type.length(); i < len;) {
            if (!Character.isJavaIdentifierStart(type.charAt(i))) {
                i++;
                continue;
            }

            final int start = i;

            while (i < len && Character.isJavaIdentifierPart(type.charAt(i))) {
                i++;
            }

            if ((start == 0 || type.charAt(start - 1) != '.') && type.substring(start, i).equals(simpleName)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Maps a column class name to the field type name used in generated source, applying the configured
     * conversions ({@code BigInteger} to {@code long}, {@code BigDecimal} to {@code double}, and boxing of
     * primitives). A customized type is returned unchanged apart from stripping the {@code "java.lang."} prefix of a
     * {@code java.lang} type.
     *
     * @param columnClassName the column class name; {@code java.lang.Object} is returned when empty
     * @param isCustomizedType whether a customized type is configured for the column
     * @param configToUse the effective entity code configuration
     * @return the Java type name for the generated field
     */
    private static String mapColumnClassName(final String columnClassName, final boolean isCustomizedType, final EntityCodeConfig configToUse) {
        if (Strings.isEmpty(columnClassName)) {
            return ClassUtil.getCanonicalClassName(Object.class);
        }

        String className = removeJavaLangPackage(columnClassName);

        if (isCustomizedType) {
            return className;
        }

        if (configToUse.isMapBigIntegerToLong() && ClassUtil.getCanonicalClassName(BigInteger.class).equals(columnClassName)) {
            className = "long";
        } else if (configToUse.isMapBigDecimalToDouble() && ClassUtil.getCanonicalClassName(BigDecimal.class).equals(columnClassName)) {
            className = "double";
        }

        if (configToUse.isUseBoxedTypes() && eccClassNameMap.containsValue(className)) {
            className = eccClassNameMap.getByValue(className);
        }

        return className;
    }

    /**
     * Generates a SELECT SQL statement for the specified table.
     * The generated SQL includes all columns from the table.
     * Column names are emitted without delimiters; names that require quoting are rejected.
     * See the class documentation for the fixed identifier-quoting policy.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * DataSource ds = getDataSource();
     * String selectSql = JdbcCodeGenerationUtil.generateSelectSql(ds, "employee");
     * // Returns: SELECT id, name, department, salary FROM employee
     * }</pre>
     *
     * @param ds the data source to connect to the database
     * @param tableName the name of the table for which to generate the SELECT statement
     * @return a SELECT SQL statement string with all columns from the table
     * @throws IllegalArgumentException if {@code ds} is {@code null}, if {@code tableName} is {@code null} or blank, or if the table has no columns.
     *         This also applies to malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     */
    public static String generateSelectSql(final DataSource ds, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);

        try (Connection conn = ds.getConnection()) {
            return generateSelectSql(conn, tableName);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates a SELECT SQL statement for the specified table using an existing connection.
     * Column names are emitted without delimiters; names that require quoting are rejected.
     * See the class documentation for the fixed identifier-quoting policy.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection conn = ds.getConnection()) {
     *     String selectSql = JdbcCodeGenerationUtil.generateSelectSql(conn, "user_profile");
     *     // Returns: SELECT user_id, first_name, last_name, created_date FROM user_profile
     * }
     * }</pre>
     *
     * @param conn the database connection to use
     * @param tableName the name of the table for which to generate the SELECT statement
     * @return a SELECT SQL statement string with all columns from the table
     * @throws IllegalArgumentException if {@code conn} is {@code null}, if {@code tableName} is {@code null} or blank, or if the table has no
     *         columns. This also applies to malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if reading database or column metadata, querying the table, or closing the query's JDBC resources fails
     */
    public static String generateSelectSql(final Connection conn, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(tableName, cs.tableName);
        JdbcUtil.splitQualifiedSqlIdentifier(tableName, cs.tableName);

        final String identifierQuote = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? SqlIdentifierUtil.quoteString(conn, JdbcUtil.getDBProductInfo(conn))
                : null;

        final String query = createQueryByTableName(tableName, identifierQuote);

        try (final PreparedStatement stmt = JdbcUtil.prepareStatement(conn, query);
             final ResultSet rs = stmt.executeQuery()) {

            final int unquotedIdentifierCase = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? 0 : getUnquotedIdentifierCase(conn);

            final List<String> columnLabelList = JdbcUtil.getColumnLabels(rs);

            // Guard the zero-column case (e.g. a view with no columns, or all columns filtered out) so we
            // throw a clear IAE here rather than emitting malformed "SELECT  FROM ...".
            checkColumnLabels(columnLabelList, tableName);

            return Strings.join(renderColumnLabels(columnLabelList, identifierQuote, unquotedIdentifierCase), ", ", "SELECT ",
                    " FROM " + SqlIdentifierUtil.renderTableNameWithQuote(tableName, identifierQuote));
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates a SELECT SQL statement for the specified table, excluding certain columns and applying a WHERE clause.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * DataSource ds = getDataSource();
     * List<String> excludedColumns = Arrays.asList("password", "ssn");
     * String whereClause = "status = 'active'";
     * String selectSql = JdbcCodeGenerationUtil.generateSelectSql(ds, "users", excludedColumns, whereClause);
     * // Returns: SELECT id, username, email, status FROM users WHERE status = 'active'
     * }</pre>
     *
     * @param ds the data source to connect to the database
     * @param tableName the name of the table for which to generate the SELECT statement
     * @param excludedColumnNames a collection of column names to exclude from the SELECT statement. Names are matched after camelCase normalization, so either the raw column name or its camelCase form can be supplied. Can be {@code null} or empty to include all columns
     * @param whereClause an optional WHERE clause to append to the SELECT statement (without the "WHERE" keyword); ignored when {@code null} or blank
     * @return a SELECT SQL statement string with specified columns excluded and an optional WHERE clause
     * @throws IllegalArgumentException if {@code ds} is {@code null}, or if {@code tableName} is {@code null} or blank, or if all columns are
     *         excluded leaving no columns for the SELECT statement. This also applies to malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     */
    public static String generateSelectSql(final DataSource ds, final String tableName, final Collection<String> excludedColumnNames, final String whereClause)
            throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);

        try (Connection conn = ds.getConnection()) {
            return generateSelectSql(conn, tableName, excludedColumnNames, whereClause);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates a SELECT SQL statement for the specified table using an existing connection,
     * excluding certain columns and applying a WHERE clause.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection conn = ds.getConnection()) {
     *     List<String> excludedColumns = Arrays.asList("salary", "birth_date");
     *     String whereClause = "department = 'Engineering'";
     *     String selectSql = JdbcCodeGenerationUtil.generateSelectSql(conn, "employees", excludedColumns, whereClause);
     *     // Returns: SELECT id, name, department, position FROM employees WHERE department = 'Engineering'
     * }
     * }</pre>
     *
     * @param conn the database connection to use
     * @param tableName the name of the table for which to generate the SELECT statement
     * @param excludedColumnNames a collection of column names to exclude from the SELECT statement. Names are matched after camelCase normalization, so either the raw column name or its camelCase form can be supplied. Can be {@code null} or empty to include all columns
     * @param whereClause an optional WHERE clause to append to the SELECT statement (without the "WHERE" keyword); ignored when {@code null} or blank
     * @return a SELECT SQL statement string with specified columns excluded and an optional WHERE clause
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or if {@code tableName} is {@code null} or blank, or if all columns are
     *         excluded leaving no columns for the SELECT statement. This also applies to malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if reading database or column metadata, querying the table, or closing the query's JDBC resources fails
     */
    public static String generateSelectSql(final Connection conn, final String tableName, final Collection<String> excludedColumnNames,
            final String whereClause) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(tableName, cs.tableName);
        JdbcUtil.splitQualifiedSqlIdentifier(tableName, cs.tableName);

        final String identifierQuote = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? SqlIdentifierUtil.quoteString(conn, JdbcUtil.getDBProductInfo(conn))
                : null;

        final String query = createQueryByTableName(tableName, identifierQuote);

        try (final PreparedStatement stmt = JdbcUtil.prepareStatement(conn, query);
             final ResultSet rs = stmt.executeQuery()) {

            final int unquotedIdentifierCase = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? 0 : getUnquotedIdentifierCase(conn);

            final Set<String> excludedColumnNameSet = toExcludedColumnNameSet(excludedColumnNames);

            final List<String> columnLabelList = Stream.of(JdbcUtil.getColumnLabels(rs))
                    .filter(columnLabel -> !(excludedColumnNameSet.contains(columnLabel) || excludedColumnNameSet.contains(Strings.toCamelCase(columnLabel))))
                    .toList();

            checkColumnLabels(columnLabelList, tableName);

            return Strings.join(renderColumnLabels(columnLabelList, identifierQuote, unquotedIdentifierCase), ", ", "SELECT ",
                    " FROM " + SqlIdentifierUtil.renderTableNameWithQuote(tableName, identifierQuote)
                            + (Strings.isBlank(whereClause) ? Strings.EMPTY : " WHERE " + whereClause));
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates an INSERT SQL statement for the specified table.
     * The generated SQL uses positional parameters (?) for all column values.
     * Column names are emitted without delimiters; names that require quoting are rejected.
     * See the class documentation for the fixed identifier-quoting policy.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * DataSource ds = getDataSource();
     * String insertSql = JdbcCodeGenerationUtil.generateInsertSql(ds, "product");
     * // Returns: INSERT INTO product(id, name, price, category) VALUES (?, ?, ?, ?)
     * }</pre>
     *
     * @param ds the data source to connect to the database
     * @param tableName the name of the table for which to generate the INSERT statement
     * @return an INSERT SQL statement string with positional parameters for all columns
     * @throws IllegalArgumentException if {@code ds} is {@code null}, if {@code tableName} is {@code null} or blank, or if the table has no columns.
     *         This also applies to malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     */
    public static String generateInsertSql(final DataSource ds, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);

        try (Connection conn = ds.getConnection()) {
            return generateInsertSql(conn, tableName);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates an INSERT SQL statement for the specified table using an existing connection.
     * Column names are emitted without delimiters; names that require quoting are rejected.
     * See the class documentation for the fixed identifier-quoting policy.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection conn = ds.getConnection()) {
     *     String insertSql = JdbcCodeGenerationUtil.generateInsertSql(conn, "order_items");
     *     // Returns: INSERT INTO order_items(order_id, item_id, quantity, price) VALUES (?, ?, ?, ?)
     * }
     * }</pre>
     *
     * @param conn the database connection to use
     * @param tableName the name of the table for which to generate the INSERT statement
     * @return an INSERT SQL statement string with positional parameters for all columns
     * @throws IllegalArgumentException if {@code conn} is {@code null}, if {@code tableName} is {@code null} or blank, or if the table has no
     *         columns. This also applies to malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if reading database or column metadata, querying the table, or closing the query's JDBC resources fails
     */
    public static String generateInsertSql(final Connection conn, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(tableName, cs.tableName);
        JdbcUtil.splitQualifiedSqlIdentifier(tableName, cs.tableName);

        final String identifierQuote = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? SqlIdentifierUtil.quoteString(conn, JdbcUtil.getDBProductInfo(conn))
                : null;

        final String query = createQueryByTableName(tableName, identifierQuote);

        try (final PreparedStatement stmt = JdbcUtil.prepareStatement(conn, query);
             final ResultSet rs = stmt.executeQuery()) {

            final int unquotedIdentifierCase = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? 0 : getUnquotedIdentifierCase(conn);

            final List<String> columnLabelList = JdbcUtil.getColumnLabels(rs);

            // Guard the zero-column case so we throw a clear IAE here rather than emitting malformed "INSERT INTO () VALUES ()".
            checkColumnLabels(columnLabelList, tableName);

            return Strings.join(renderColumnLabels(columnLabelList, identifierQuote, unquotedIdentifierCase), ", ",
                    "INSERT INTO " + SqlIdentifierUtil.renderTableNameWithQuote(tableName, identifierQuote) + "(",
                    ") VALUES (" + Strings.repeat("?", columnLabelList.size(), ", ") + ")");
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates an INSERT SQL statement for the specified table, excluding certain columns.
     * The generated SQL uses positional parameters (?) for the included column values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * DataSource ds = getDataSource();
     * List<String> excludedColumns = Arrays.asList("created_at", "updated_at");
     * String insertSql = JdbcCodeGenerationUtil.generateInsertSql(ds, "orders", excludedColumns);
     * // Returns: INSERT INTO orders(id, customer_id, total_amount) VALUES (?, ?, ?)
     * }</pre>
     *
     * @param ds the data source to connect to the database
     * @param tableName the name of the table for which to generate the INSERT statement
     * @param excludedColumnNames a collection of column names to exclude from the INSERT statement. Names are matched after camelCase normalization, so either the raw column name or its camelCase form can be supplied. Can be {@code null} or empty to include all columns
     * @return an INSERT SQL statement string with positional parameters for all included columns
     * @throws IllegalArgumentException if {@code ds} is {@code null}, or if {@code tableName} is {@code null} or blank, or if all columns are
     *         excluded leaving no columns for the INSERT statement. This also applies to malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     */
    public static String generateInsertSql(final DataSource ds, final String tableName, final Collection<String> excludedColumnNames)
            throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);

        try (Connection conn = ds.getConnection()) {
            return generateInsertSql(conn, tableName, excludedColumnNames);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates an INSERT SQL statement for the specified table, excluding certain columns.
     * The generated SQL uses positional parameters (?) for the included column values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection conn = ds.getConnection()) {
     *     List<String> excludedColumns = Arrays.asList("created_at", "updated_at");
     *     String insertSql = JdbcCodeGenerationUtil.generateInsertSql(conn, "orders", excludedColumns);
     *     // Returns: INSERT INTO orders(id, customer_id, total_amount) VALUES (?, ?, ?)
     * }
     * }</pre>
     *
     * @param conn the database connection to use
     * @param tableName the name of the table for which to generate the INSERT statement
     * @param excludedColumnNames a collection of column names to exclude from the INSERT statement. Names are matched after camelCase normalization, so either the raw column name or its camelCase form can be supplied. Can be {@code null} or empty to include all columns
     * @return an INSERT SQL statement string with positional parameters for all included columns
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or if {@code tableName} is {@code null} or blank, or if all columns are
     *         excluded leaving no columns for the INSERT statement. This also applies to malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if reading database or column metadata, querying the table, or closing the query's JDBC resources fails
     * @see #generateInsertSql(Connection, String)
     * @see #generateInsertSql(DataSource, String, Collection)
     * @see #generateNamedInsertSql(Connection, String, Collection)
     */
    public static String generateInsertSql(final Connection conn, final String tableName, final Collection<String> excludedColumnNames)
            throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(tableName, cs.tableName);
        JdbcUtil.splitQualifiedSqlIdentifier(tableName, cs.tableName);

        final String identifierQuote = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? SqlIdentifierUtil.quoteString(conn, JdbcUtil.getDBProductInfo(conn))
                : null;

        final String query = createQueryByTableName(tableName, identifierQuote);

        try (final PreparedStatement stmt = JdbcUtil.prepareStatement(conn, query);
             final ResultSet rs = stmt.executeQuery()) {

            final int unquotedIdentifierCase = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? 0 : getUnquotedIdentifierCase(conn);

            final Set<String> excludedColumnNameSet = toExcludedColumnNameSet(excludedColumnNames);

            final List<String> columnLabelList = Stream.of(JdbcUtil.getColumnLabels(rs))
                    .filter(columnLabel -> !(excludedColumnNameSet.contains(columnLabel) || excludedColumnNameSet.contains(Strings.toCamelCase(columnLabel))))
                    .toList();

            checkColumnLabels(columnLabelList, tableName);

            return Strings.join(renderColumnLabels(columnLabelList, identifierQuote, unquotedIdentifierCase), ", ",
                    "INSERT INTO " + SqlIdentifierUtil.renderTableNameWithQuote(tableName, identifierQuote) + "(",
                    ") VALUES (" + Strings.repeat("?", columnLabelList.size(), ", ") + ")");
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates a named INSERT SQL statement for the specified table.
     * The generated SQL uses named parameters (:paramName) based on camelCase column names.
     * Column names with underscores are converted to camelCase for parameter names.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * DataSource ds = getDataSource();
     * String insertSql = JdbcCodeGenerationUtil.generateNamedInsertSql(ds, "customer");
     * // Returns: INSERT INTO customer(customer_id, first_name, last_name) VALUES (:customerId, :firstName, :lastName)
     * }</pre>
     *
     * @param ds the data source to connect to the database
     * @param tableName the name of the table for which to generate the named INSERT statement
     * @return an INSERT SQL statement string with named parameters based on camelCase column names
     * @throws IllegalArgumentException if {@code ds} is {@code null}, or if {@code tableName} is {@code null} or blank, the table has no columns, or
     *         two column names map to the same (or an invalid) named parameter. This also applies to malformed qualified table names or blank column
     *         labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     */
    public static String generateNamedInsertSql(final DataSource ds, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);

        try (Connection conn = ds.getConnection()) {
            return generateNamedInsertSql(conn, tableName);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates a named INSERT SQL statement for the specified table using an existing connection.
     * Column names with underscores are converted to camelCase for parameter names.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection conn = ds.getConnection()) {
     *     String insertSql = JdbcCodeGenerationUtil.generateNamedInsertSql(conn, "user_settings");
     *     // Returns: INSERT INTO user_settings(user_id, theme_preference, notification_enabled)
     *     //           VALUES (:userId, :themePreference, :notificationEnabled)
     * }
     * }</pre>
     *
     * @param conn the database connection to use
     * @param tableName the name of the table for which to generate the named INSERT statement
     * @return an INSERT SQL statement string with named parameters based on camelCase column names
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or if {@code tableName} is {@code null} or blank, the table has no columns,
     *         or two column names map to the same (or an invalid) named parameter. This also applies to malformed qualified table names or blank column
     *         labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if reading database or column metadata, querying the table, or closing the query's JDBC resources fails
     */
    public static String generateNamedInsertSql(final Connection conn, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(tableName, cs.tableName);
        JdbcUtil.splitQualifiedSqlIdentifier(tableName, cs.tableName);

        final String identifierQuote = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? SqlIdentifierUtil.quoteString(conn, JdbcUtil.getDBProductInfo(conn))
                : null;

        final String query = createQueryByTableName(tableName, identifierQuote);

        try (final PreparedStatement stmt = JdbcUtil.prepareStatement(conn, query);
             final ResultSet rs = stmt.executeQuery()) {

            final int unquotedIdentifierCase = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? 0 : getUnquotedIdentifierCase(conn);

            final List<String> columnLabelList = JdbcUtil.getColumnLabels(rs);

            // Guard the zero-column case so we throw a clear IAE here rather than emitting malformed "INSERT INTO () VALUES ()".
            checkColumnLabels(columnLabelList, tableName);
            checkNamedParameterColumnLabels(columnLabelList, tableName);

            return Strings.join(renderColumnLabels(columnLabelList, identifierQuote, unquotedIdentifierCase), ", ",
                    "INSERT INTO " + SqlIdentifierUtil.renderTableNameWithQuote(tableName, identifierQuote) + "(",
                    Stream.of(columnLabelList).map(it -> ":" + Strings.toCamelCase(it)).join(", ", ") VALUES (", ")"));
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates a named INSERT SQL statement for the specified table, excluding certain columns.
     * The generated SQL uses named parameters (:paramName) based on camelCase column names.
     * Column names with underscores are converted to camelCase for parameter names.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * DataSource ds = getDataSource();
     * List<String> excludedColumns = Arrays.asList("created_at", "updated_at");
     * String insertSql = JdbcCodeGenerationUtil.generateNamedInsertSql(ds, "orders", excludedColumns);
     * // Returns: INSERT INTO orders(id, customer_id, total_amount) VALUES (:id, :customerId, :totalAmount)
     * }</pre>
     *
     * @param ds the data source to connect to the database
     * @param tableName the name of the table for which to generate the named INSERT statement
     * @param excludedColumnNames a collection of column names to exclude from the INSERT statement. Names are matched after camelCase normalization, so either the raw column name or its camelCase form can be supplied. Can be {@code null} or empty to include all columns
     * @return an INSERT SQL statement string with named parameters for all included columns
     * @throws IllegalArgumentException if {@code ds} is {@code null}, or if {@code tableName} is {@code null} or blank, all columns are excluded, or
     *         two included column names map to the same (or an invalid) named parameter. This also applies to malformed qualified table names or blank
     *         column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     */
    public static String generateNamedInsertSql(final DataSource ds, final String tableName, final Collection<String> excludedColumnNames)
            throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);

        try (Connection conn = ds.getConnection()) {
            return generateNamedInsertSql(conn, tableName, excludedColumnNames);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates a named INSERT SQL statement for the specified table using an existing connection,
     * excluding certain columns. Column names with underscores are converted to camelCase for parameter names.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection conn = ds.getConnection()) {
     *     List<String> excludedColumns = Arrays.asList("created_at", "updated_at");
     *     String insertSql = JdbcCodeGenerationUtil.generateNamedInsertSql(conn, "orders", excludedColumns);
     *     // Returns: INSERT INTO orders(id, customer_id, total_amount) VALUES (:id, :customerId, :totalAmount)
     * }
     * }</pre>
     *
     * @param conn the database connection to use
     * @param tableName the name of the table for which to generate the named INSERT statement
     * @param excludedColumnNames a collection of column names to exclude from the INSERT statement. Names are matched after camelCase normalization, so either the raw column name or its camelCase form can be supplied. Can be {@code null} or empty to include all columns
     * @return an INSERT SQL statement string with named parameters for all included columns
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or if {@code tableName} is {@code null} or blank, all columns are excluded,
     *         or two included column names map to the same (or an invalid) named parameter. This also applies to malformed qualified table names or
     *         blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if reading database or column metadata, querying the table, or closing the query's JDBC resources fails
     * @see #generateNamedInsertSql(Connection, String)
     * @see #generateNamedInsertSql(DataSource, String, Collection)
     * @see #generateInsertSql(Connection, String, Collection)
     */
    public static String generateNamedInsertSql(final Connection conn, final String tableName, final Collection<String> excludedColumnNames)
            throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(tableName, cs.tableName);
        JdbcUtil.splitQualifiedSqlIdentifier(tableName, cs.tableName);

        final String identifierQuote = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? SqlIdentifierUtil.quoteString(conn, JdbcUtil.getDBProductInfo(conn))
                : null;

        final String query = createQueryByTableName(tableName, identifierQuote);

        try (final PreparedStatement stmt = JdbcUtil.prepareStatement(conn, query);
             final ResultSet rs = stmt.executeQuery()) {

            final int unquotedIdentifierCase = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? 0 : getUnquotedIdentifierCase(conn);

            final Set<String> excludedColumnNameSet = toExcludedColumnNameSet(excludedColumnNames);

            final List<String> columnLabelList = Stream.of(JdbcUtil.getColumnLabels(rs))
                    .filter(columnLabel -> !(excludedColumnNameSet.contains(columnLabel) || excludedColumnNameSet.contains(Strings.toCamelCase(columnLabel))))
                    .toList();

            checkColumnLabels(columnLabelList, tableName);
            checkNamedParameterColumnLabels(columnLabelList, tableName);

            return Strings.join(renderColumnLabels(columnLabelList, identifierQuote, unquotedIdentifierCase), ", ",
                    "INSERT INTO " + SqlIdentifierUtil.renderTableNameWithQuote(tableName, identifierQuote) + "(",
                    Stream.of(columnLabelList).map(it -> ":" + Strings.toCamelCase(it)).join(", ", ") VALUES (", ")"));
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates an UPDATE SQL statement for the specified table.
     * The generated SQL includes all columns in the SET clause with positional parameters.
     * Note: Users should append an appropriate WHERE clause before executing.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * DataSource ds = getDataSource();
     * String updateSql = JdbcCodeGenerationUtil.generateUpdateSql(ds, "employee");
     * // Returns (example): UPDATE employee SET id = ?, name = ?, department = ?, salary = ?
     * // Note: Includes ALL columns from the table. No WHERE clause - must be added manually.
     * }</pre>
     *
     * @param ds the data source to connect to the database
     * @param tableName the name of the table for which to generate the UPDATE statement
     * @return an UPDATE SQL statement string with positional parameters for all columns (no WHERE clause)
     * @throws IllegalArgumentException if {@code ds} is {@code null}, or if {@code tableName} is {@code null} or blank, or the table has no columns
     *         for the SET clause. This also applies to malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     */
    public static String generateUpdateSql(final DataSource ds, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);

        try (Connection conn = ds.getConnection()) {
            return generateUpdateSql(conn, tableName);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates an UPDATE SQL statement for the specified table using an existing connection.
     * The generated SQL includes all columns in the SET clause with positional parameters.
     * Note: Users should append an appropriate WHERE clause before executing.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection conn = ds.getConnection()) {
     *     String updateSql = JdbcCodeGenerationUtil.generateUpdateSql(conn, "product");
     *     // Returns (example): UPDATE product SET id = ?, name = ?, description = ?, price = ?
     *     // Note: Includes ALL columns from the table.
     *     // Usage: updateSql += " WHERE id = ?";
     * }
     * }</pre>
     *
     * @param conn the database connection to use
     * @param tableName the name of the table for which to generate the UPDATE statement
     * @return an UPDATE SQL statement string with positional parameters for all columns (no WHERE clause)
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or if {@code tableName} is {@code null} or blank, or the table has no columns
     *         for the SET clause. This also applies to malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if reading database or column metadata, querying the table, or closing the query's JDBC resources fails
     */
    public static String generateUpdateSql(final Connection conn, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(tableName, cs.tableName);
        JdbcUtil.splitQualifiedSqlIdentifier(tableName, cs.tableName);

        final String identifierQuote = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? SqlIdentifierUtil.quoteString(conn, JdbcUtil.getDBProductInfo(conn))
                : null;
        final String query = createQueryByTableName(tableName, identifierQuote);

        try (final PreparedStatement stmt = JdbcUtil.prepareStatement(conn, query);
             final ResultSet rs = stmt.executeQuery()) {

            final int unquotedIdentifierCase = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? 0 : getUnquotedIdentifierCase(conn);

            final List<String> columnLabelList = JdbcUtil.getColumnLabels(rs);
            checkUpdateSetColumnLabels(columnLabelList, tableName);

            return "UPDATE " + SqlIdentifierUtil.renderTableNameWithQuote(tableName, identifierQuote) + " SET "
                    + Stream.of(columnLabelList)
                            .map(columnLabel -> renderStoredColumnLabel(columnLabel, identifierQuote, unquotedIdentifierCase) + " = ?")
                            .join(", ");
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates an UPDATE SQL statement for the specified table with a WHERE clause based on a single column.
     * The generated SQL includes all columns in the SET clause except the one used in the WHERE clause.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * DataSource ds = getDataSource();
     * String updateSql = JdbcCodeGenerationUtil.generateUpdateSql(ds, "employee", "id");
     * // Returns: UPDATE employee SET name = ?, department = ?, salary = ? WHERE id = ?
     * }</pre>
     *
     * @param ds the data source to connect to the database
     * @param tableName the name of the table for which to generate the UPDATE statement
     * @param keyColumnName the database column name for the WHERE clause, either in its metadata form (for example, {@code user_id}) or its unambiguous
     *            camel-case form ({@code userId}); the generated SQL uses the metadata spelling without delimiters
     * @return an UPDATE SQL statement string with positional parameters for the SET columns (all columns except the key column) and a WHERE clause on the key column
     * @throws IllegalArgumentException if {@code ds} is {@code null}, or if either name is {@code null} or blank, the key column is missing or
     *         ambiguous, or no columns remain for the SET clause. This also applies to malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     */
    public static String generateUpdateSql(final DataSource ds, final String tableName, final String keyColumnName)
            throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);
        N.checkArgNotBlank(keyColumnName, cs.keyColumnName);

        try (Connection conn = ds.getConnection()) {
            return generateUpdateSql(conn, tableName, keyColumnName);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates an UPDATE SQL statement for the specified table with a WHERE clause based on a single column using an existing connection.
     * The generated SQL includes all columns in the SET clause except the one used in the WHERE clause.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection conn = ds.getConnection()) {
     *     String updateSql = JdbcCodeGenerationUtil.generateUpdateSql(conn, "employee", "id");
     *     // Returns: UPDATE employee SET name = ?, department = ?, salary = ? WHERE id = ?
     * }
     * }</pre>
     *
     * @param conn the database connection to use
     * @param tableName the name of the table for which to generate the UPDATE statement
     * @param keyColumnName the database column name for the WHERE clause, either in its metadata form (for example, {@code user_id}) or its unambiguous
     *            camel-case form ({@code userId}); the generated SQL uses the metadata spelling without delimiters
     * @return an UPDATE SQL statement string with positional parameters for the SET columns (all columns except the key column) and a WHERE clause on the key column
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or if either name is {@code null} or blank, the key column is missing or
     *         ambiguous, or no columns remain for the SET clause. This also applies to malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if reading database or column metadata, querying the table, or closing the query's JDBC resources fails
     */
    public static String generateUpdateSql(final Connection conn, final String tableName, final String keyColumnName)
            throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);
        N.checkArgNotBlank(keyColumnName, cs.keyColumnName);

        final String identifierQuote = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? SqlIdentifierUtil.quoteString(conn, JdbcUtil.getDBProductInfo(conn))
                : null;

        final String query = createQueryByTableName(tableName, identifierQuote);

        try (final PreparedStatement stmt = JdbcUtil.prepareStatement(conn, query);
             final ResultSet rs = stmt.executeQuery()) {

            final int unquotedIdentifierCase = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? 0 : getUnquotedIdentifierCase(conn);

            final List<String> columnLabelList = JdbcUtil.getColumnLabels(rs);
            final String resolvedKeyColumnName = resolveKeyColumnNames(N.asList(keyColumnName), columnLabelList, tableName).get(0);
            final List<String> updateColumnLabelList = Stream.of(columnLabelList).filter(columnLabel -> !columnLabel.equals(resolvedKeyColumnName)).toList();

            checkUpdateSetColumnLabels(updateColumnLabelList, tableName);

            return "UPDATE " + SqlIdentifierUtil.renderTableNameWithQuote(tableName, identifierQuote) + " SET "
                    + Stream.of(updateColumnLabelList)
                            .map(columnLabel -> renderStoredColumnLabel(columnLabel, identifierQuote, unquotedIdentifierCase) + " = ?")
                            .join(", ")
                    + " WHERE " + renderStoredColumnLabel(resolvedKeyColumnName, identifierQuote, unquotedIdentifierCase) + " = ?";
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates an UPDATE SQL statement for the specified table through a data source,
     * excluding certain columns and applying WHERE conditions with an optional custom WHERE clause.
     * <p>
     * This method creates an UPDATE statement that includes columns in the SET clause (excluding the specified columns
     * and the key columns; a column referenced only by {@code whereClause} stays in the SET clause),
     * uses positional parameters (?) for all values,
     * and constructs a WHERE clause from the specified key columns plus an optional custom WHERE clause.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * DataSource ds = getDataSource();
     * List<String> excludedColumns = Arrays.asList("created_at", "updated_at");
     * List<String> keyColumnNames = Arrays.asList("id", "status");
     * String customWhere = "version > 1";
     * String updateSql = JdbcCodeGenerationUtil.generateUpdateSql(ds, "orders",
     *                                                            excludedColumns, keyColumnNames, customWhere);
     * // Returns: UPDATE orders SET customer_id = ?, total_amount = ?, version = ? WHERE id = ? AND status = ? AND (version > 1)
     * }</pre>
     *
     * @param ds the data source to connect to the database
     * @param tableName the name of the table for which to generate the UPDATE statement
     * @param excludedColumnNames a collection of column names to exclude from the SET clause. Names are matched after camelCase normalization, so either the raw column name or its camelCase form can be supplied. Can be {@code null} or empty
     * @param keyColumnNames column names to use in the WHERE clause, in metadata or unambiguous camel-case form; may be {@code null} or empty
     * @param whereClause an optional additional WHERE condition (without the "WHERE" keyword), grouped in parentheses when combined with key columns; ignored when {@code null} or blank
     * @return an UPDATE SQL statement string with positional parameters for SET clause and WHERE conditions
     * @throws IllegalArgumentException if {@code ds} is {@code null}, or if {@code tableName} is {@code null} or blank, a key column name is {@code null}, blank,
     *         missing, or ambiguous, or no columns remain for the SET clause after exclusions. This also applies to malformed qualified table names or
     *         blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     * @see #generateUpdateSql(Connection, String, String)
     * @see #generateUpdateSql(Connection, String, Collection, Collection, String)
     * @see #generateNamedUpdateSql(DataSource, String, Collection, Collection, String)
     */
    public static String generateUpdateSql(final DataSource ds, final String tableName, final Collection<String> excludedColumnNames,
            final Collection<String> keyColumnNames, final String whereClause) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);
        if (keyColumnNames != null) {
            for (final String keyColumnName : keyColumnNames) {
                N.checkArgNotBlank(keyColumnName, "An element of 'keyColumnNames' cannot be null or empty or blank");
            }
        }

        try (Connection conn = ds.getConnection()) {
            return generateUpdateSql(conn, tableName, excludedColumnNames, keyColumnNames, whereClause);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates an UPDATE SQL statement for the specified table using an existing connection,
     * excluding certain columns and applying WHERE conditions with an optional custom WHERE clause.
     * <p>
     * This method creates an UPDATE statement that includes columns in the SET clause (excluding the specified columns
     * and the key columns; a column referenced only by {@code whereClause} stays in the SET clause),
     * uses positional parameters (?) for all values,
     * and constructs a WHERE clause from the specified key columns plus an optional custom WHERE clause.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection conn = ds.getConnection()) {
     *     List<String> excludedColumns = Arrays.asList("created_at", "updated_at");
     *     List<String> keyColumnNames = Arrays.asList("id", "status");
     *     String customWhere = "version > 1";
     *     String updateSql = JdbcCodeGenerationUtil.generateUpdateSql(conn, "orders",
     *                                                                excludedColumns, keyColumnNames, customWhere);
     *     // Returns: UPDATE orders SET customer_id = ?, total_amount = ?, version = ? WHERE id = ? AND status = ? AND (version > 1)
     * }
     * }</pre>
     *
     * @param conn the database connection to use
     * @param tableName the name of the table for which to generate the UPDATE statement
     * @param excludedColumnNames a collection of column names to exclude from the SET clause. Names are matched after camelCase normalization, so either the raw column name or its camelCase form can be supplied. Can be {@code null} or empty
     * @param keyColumnNames column names to use in the WHERE clause, in metadata or unambiguous camel-case form; may be {@code null} or empty
     * @param whereClause an optional additional WHERE condition (without the "WHERE" keyword), grouped in parentheses when combined with key columns; ignored when {@code null} or blank
     * @return an UPDATE SQL statement string with positional parameters for SET clause and WHERE conditions
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or if {@code tableName} is {@code null} or blank, a key column name is {@code null}, blank,
     *         missing, or ambiguous, or no columns remain for the SET clause after exclusions. This also applies to malformed qualified table names or
     *         blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if reading database or column metadata, querying the table, or closing the query's JDBC resources fails
     * @see #generateUpdateSql(Connection, String, String)
     * @see #generateUpdateSql(DataSource, String, Collection, Collection, String)
     * @see #generateNamedUpdateSql(Connection, String, Collection, Collection, String)
     */
    public static String generateUpdateSql(final Connection conn, final String tableName, final Collection<String> excludedColumnNames,
            final Collection<String> keyColumnNames, final String whereClause) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);
        if (keyColumnNames != null) {
            for (final String keyColumnName : keyColumnNames) {
                N.checkArgNotBlank(keyColumnName, "An element of 'keyColumnNames' cannot be null or empty or blank");
            }
        }

        final String identifierQuote = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? SqlIdentifierUtil.quoteString(conn, JdbcUtil.getDBProductInfo(conn))
                : null;

        final String query = createQueryByTableName(tableName, identifierQuote);

        try (final PreparedStatement stmt = JdbcUtil.prepareStatement(conn, query);
             final ResultSet rs = stmt.executeQuery()) {

            final int unquotedIdentifierCase = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? 0 : getUnquotedIdentifierCase(conn);

            final List<String> allColumnLabels = JdbcUtil.getColumnLabels(rs);
            final List<String> resolvedKeyColumnNames = resolveKeyColumnNames(keyColumnNames, allColumnLabels, tableName);
            // Key columns are already resolved to actual labels, so drop exactly those from the SET clause (as the
            // single-key overload does); only the caller's excludedColumnNames are matched after camelCase
            // normalization, which would otherwise also drop a distinct column such as "userId" for key "user_id".
            final Set<String> excludedColumnNameSet = toExcludedColumnNameSet(excludedColumnNames);

            final List<String> columnLabelList = Stream.of(allColumnLabels)
                    .filter(columnLabel -> !(resolvedKeyColumnNames.contains(columnLabel) || excludedColumnNameSet.contains(columnLabel)
                            || excludedColumnNameSet.contains(Strings.toCamelCase(columnLabel))))
                    .toList();

            checkUpdateSetColumnLabels(columnLabelList, tableName);

            String whereSection = "";

            if (N.notEmpty(resolvedKeyColumnNames) || Strings.isNotBlank(whereClause)) {
                whereSection = " WHERE ";

                if (N.notEmpty(resolvedKeyColumnNames)) {
                    whereSection += Stream.of(resolvedKeyColumnNames)
                            .map(c -> renderStoredColumnLabel(c, identifierQuote, unquotedIdentifierCase) + " = ?")
                            .join(" AND ");

                    if (Strings.isNotBlank(whereClause)) {
                        whereSection += " AND (" + whereClause + ")";
                    }
                } else {
                    whereSection += whereClause;
                }
            }

            return "UPDATE " + SqlIdentifierUtil.renderTableNameWithQuote(tableName, identifierQuote) + " SET "
                    + Stream.of(columnLabelList)
                            .map(columnLabel -> renderStoredColumnLabel(columnLabel, identifierQuote, unquotedIdentifierCase) + " = ?")
                            .join(", ")
                    + whereSection;
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates a named UPDATE SQL statement for the specified table.
     * The generated SQL uses named parameters (:paramName) based on camelCase column names.
     * Column names with underscores are converted to camelCase for parameter names.
     * Note: Users should append an appropriate WHERE clause before executing.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * DataSource ds = getDataSource();
     * String updateSql = JdbcCodeGenerationUtil.generateNamedUpdateSql(ds, "user_profile");
     * // Returns (example): UPDATE user_profile SET user_id = :userId, first_name = :firstName,
     * //           last_name = :lastName, email = :email
     * // Note: Includes ALL columns from the table. No WHERE clause - must be added manually.
     * }</pre>
     *
     * @param ds the data source to connect to the database
     * @param tableName the name of the table for which to generate the named UPDATE statement
     * @return an UPDATE SQL statement string with named parameters based on camelCase column names (no WHERE clause)
     * @throws IllegalArgumentException if {@code ds} is {@code null}, or if {@code tableName} is {@code null} or blank, the table has no columns, or
     *         two column names map to the same (or an invalid) named parameter. This also applies to malformed qualified table names or blank column
     *         labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     */
    public static String generateNamedUpdateSql(final DataSource ds, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);

        try (Connection conn = ds.getConnection()) {
            return generateNamedUpdateSql(conn, tableName);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates a named UPDATE SQL statement for the specified table using an existing connection.
     * Column names with underscores are converted to camelCase for parameter names.
     * Note: Users should append an appropriate WHERE clause before executing.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection conn = ds.getConnection()) {
     *     String updateSql = JdbcCodeGenerationUtil.generateNamedUpdateSql(conn, "order_status");
     *     // Returns (example): UPDATE order_status SET order_id = :orderId, status = :status,
     *     //           updated_by = :updatedBy, updated_date = :updatedDate
     *     // Note: Includes ALL columns from the table.
     *     // Usage: updateSql += " WHERE order_id = :orderId";
     * }
     * }</pre>
     *
     * @param conn the database connection to use
     * @param tableName the name of the table for which to generate the named UPDATE statement
     * @return an UPDATE SQL statement string with named parameters based on camelCase column names (no WHERE clause)
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or if {@code tableName} is {@code null} or blank, the table has no columns,
     *         or two column names map to the same (or an invalid) named parameter. This also applies to malformed qualified table names or blank column
     *         labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if reading database or column metadata, querying the table, or closing the query's JDBC resources fails
     */
    public static String generateNamedUpdateSql(final Connection conn, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(tableName, cs.tableName);
        JdbcUtil.splitQualifiedSqlIdentifier(tableName, cs.tableName);

        final String identifierQuote = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? SqlIdentifierUtil.quoteString(conn, JdbcUtil.getDBProductInfo(conn))
                : null;

        final String query = createQueryByTableName(tableName, identifierQuote);

        try (final PreparedStatement stmt = JdbcUtil.prepareStatement(conn, query);
             final ResultSet rs = stmt.executeQuery()) {

            final int unquotedIdentifierCase = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? 0 : getUnquotedIdentifierCase(conn);

            final List<String> columnLabelList = JdbcUtil.getColumnLabels(rs);
            checkUpdateSetColumnLabels(columnLabelList, tableName);
            checkNamedParameterColumnLabels(columnLabelList, tableName);

            return "UPDATE " + SqlIdentifierUtil.renderTableNameWithQuote(tableName, identifierQuote) + " SET "
                    + Stream.of(columnLabelList)
                            .map(columnLabel -> renderStoredColumnLabel(columnLabel, identifierQuote, unquotedIdentifierCase) + " = :"
                                    + Strings.toCamelCase(columnLabel))
                            .join(", ");
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates a named UPDATE SQL statement for the specified table with a WHERE clause based on a single column.
     * The generated SQL includes all columns in the SET clause except the one used in the WHERE clause.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * DataSource ds = getDataSource();
     * String updateSql = JdbcCodeGenerationUtil.generateNamedUpdateSql(ds, "customer", "customer_id");
     * // Returns: UPDATE customer SET first_name = :firstName, last_name = :lastName, email = :email WHERE customer_id = :customerId
     * }</pre>
     *
     * @param ds the data source to connect to the database
     * @param tableName the name of the table for which to generate the named UPDATE statement
     * @param keyColumnName the database column name for the WHERE clause, either in its metadata form (for example, {@code user_id}) or its unambiguous
     *            camel-case form ({@code userId}); the generated SQL uses the metadata spelling without delimiters
     * @return an UPDATE SQL statement string with named parameters and a WHERE clause based on camelCase column names
     * @throws IllegalArgumentException if {@code ds} is {@code null}, or if either name is {@code null} or blank, the key column is missing or
     *         ambiguous, no columns remain for the SET clause, or generated named parameters are invalid or collide. This also applies to malformed
     *         qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     */
    public static String generateNamedUpdateSql(final DataSource ds, final String tableName, final String keyColumnName)
            throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);
        N.checkArgNotBlank(keyColumnName, cs.keyColumnName);

        try (Connection conn = ds.getConnection()) {
            return generateNamedUpdateSql(conn, tableName, keyColumnName);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates a named UPDATE SQL statement for the specified table with a WHERE clause based on a single column using an existing connection.
     * The generated SQL includes all columns in the SET clause except the one used in the WHERE clause.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection conn = ds.getConnection()) {
     *     String updateSql = JdbcCodeGenerationUtil.generateNamedUpdateSql(conn, "customer", "customer_id");
     *     // Returns: UPDATE customer SET first_name = :firstName, last_name = :lastName, email = :email WHERE customer_id = :customerId
     * }
     * }</pre>
     *
     * @param conn the database connection to use
     * @param tableName the name of the table for which to generate the named UPDATE statement
     * @param keyColumnName the database column name for the WHERE clause, either in its metadata form (for example, {@code user_id}) or its unambiguous
     *            camel-case form ({@code userId}); the generated SQL uses the metadata spelling without delimiters
     * @return an UPDATE SQL statement string with named parameters and a WHERE clause based on camelCase column names
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or if either name is {@code null} or blank, the key column is missing or
     *         ambiguous, no columns remain for the SET clause, or generated named parameters are invalid or collide. This also applies to malformed
     *         qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if reading database or column metadata, querying the table, or closing the query's JDBC resources fails
     */
    public static String generateNamedUpdateSql(final Connection conn, final String tableName, final String keyColumnName)
            throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);
        N.checkArgNotBlank(keyColumnName, cs.keyColumnName);

        final String identifierQuote = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? SqlIdentifierUtil.quoteString(conn, JdbcUtil.getDBProductInfo(conn))
                : null;

        final String query = createQueryByTableName(tableName, identifierQuote);

        try (final PreparedStatement stmt = JdbcUtil.prepareStatement(conn, query);
             final ResultSet rs = stmt.executeQuery()) {

            final int unquotedIdentifierCase = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? 0 : getUnquotedIdentifierCase(conn);

            final List<String> columnLabelList = JdbcUtil.getColumnLabels(rs);
            final String resolvedKeyColumnName = resolveKeyColumnNames(N.asList(keyColumnName), columnLabelList, tableName).get(0);
            final List<String> updateColumnLabelList = Stream.of(columnLabelList).filter(columnLabel -> !columnLabel.equals(resolvedKeyColumnName)).toList();

            checkUpdateSetColumnLabels(updateColumnLabelList, tableName);
            checkNamedParameterColumnLabels(Stream.of(updateColumnLabelList).append(resolvedKeyColumnName).toList(), tableName);

            return "UPDATE " + SqlIdentifierUtil.renderTableNameWithQuote(tableName, identifierQuote) + " SET "
                    + Stream.of(updateColumnLabelList)
                            .map(columnLabel -> renderStoredColumnLabel(columnLabel, identifierQuote, unquotedIdentifierCase) + " = :"
                                    + Strings.toCamelCase(columnLabel))
                            .join(", ")
                    + " WHERE " + renderStoredColumnLabel(resolvedKeyColumnName, identifierQuote, unquotedIdentifierCase) + " = :"
                    + Strings.toCamelCase(resolvedKeyColumnName);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates a named UPDATE SQL statement for the specified table through a data source,
     * excluding certain columns and applying WHERE conditions with an optional custom WHERE clause.
     * <p>
     * This method creates an UPDATE statement that includes columns in the SET clause (excluding the specified columns
     * and the key columns; a column referenced only by {@code whereClause} stays in the SET clause),
     * uses named parameters (:paramName) based on camelCase column names,
     * and constructs a WHERE clause from the specified key columns plus an optional custom WHERE clause.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * DataSource ds = getDataSource();
     * List<String> excludedColumns = Arrays.asList("created_at", "updated_at");
     * List<String> keyColumns = Arrays.asList("id", "status");
     * String updateSql = JdbcCodeGenerationUtil.generateNamedUpdateSql(ds, "orders", excludedColumns, keyColumns, "version > 1");
     * // Returns: UPDATE orders SET customer_id = :customerId, total_amount = :totalAmount, version = :version WHERE id = :id AND status = :status AND (version > 1)
     * }</pre>
     *
     * @param ds the data source to connect to the database
     * @param tableName the name of the table for which to generate the named UPDATE statement
     * @param excludedColumnNames a collection of column names to exclude from the SET clause. Names are matched after camelCase normalization, so either the raw column name or its camelCase form can be supplied. Can be {@code null} or empty
     * @param keyColumnNames column names to use in the WHERE clause, in metadata or unambiguous camel-case form; may be {@code null} or empty
     * @param whereClause an optional additional WHERE condition (without the "WHERE" keyword), grouped in parentheses when combined with key columns; ignored when {@code null} or blank
     * @return an UPDATE SQL statement string with named parameters for SET clause and WHERE conditions
     * @throws IllegalArgumentException if {@code ds} is {@code null}, or if {@code tableName} is {@code null} or blank, a key column name is {@code null}, blank,
     *         missing, or ambiguous, no columns remain for the SET clause, or generated named parameters are invalid or collide. This also applies to
     *         malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     * @see #generateNamedUpdateSql(Connection, String, String)
     * @see #generateNamedUpdateSql(Connection, String, Collection, Collection, String)
     * @see #generateUpdateSql(DataSource, String, Collection, Collection, String)
     */
    public static String generateNamedUpdateSql(final DataSource ds, final String tableName, final Collection<String> excludedColumnNames,
            final Collection<String> keyColumnNames, final String whereClause) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);
        if (keyColumnNames != null) {
            for (final String keyColumnName : keyColumnNames) {
                N.checkArgNotBlank(keyColumnName, "An element of 'keyColumnNames' cannot be null or empty or blank");
            }
        }

        try (Connection conn = ds.getConnection()) {
            return generateNamedUpdateSql(conn, tableName, excludedColumnNames, keyColumnNames, whereClause);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates a named UPDATE SQL statement for the specified table using an existing connection,
     * excluding certain columns and applying WHERE conditions with an optional custom WHERE clause.
     * <p>
     * This method creates an UPDATE statement that includes columns in the SET clause (excluding the specified columns
     * and the key columns; a column referenced only by {@code whereClause} stays in the SET clause),
     * uses named parameters (:paramName) based on camelCase column names,
     * and constructs a WHERE clause from the specified key columns plus an optional custom WHERE clause.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection conn = ds.getConnection()) {
     *     List<String> excludedColumns = Arrays.asList("created_at", "updated_at");
     *     List<String> keyColumnNames = Arrays.asList("id", "status");
     *     String customWhere = "version > 1";
     *     String updateSql = JdbcCodeGenerationUtil.generateNamedUpdateSql(conn, "orders",
     *                                                                      excludedColumns, keyColumnNames, customWhere);
     *     // Returns: UPDATE orders SET customer_id = :customerId, total_amount = :totalAmount, version = :version WHERE id = :id AND status = :status AND (version > 1)
     * }
     * }</pre>
     *
     * @param conn the database connection to use
     * @param tableName the name of the table for which to generate the named UPDATE statement
     * @param excludedColumnNames a collection of column names to exclude from the SET clause. Names are matched after camelCase normalization, so either the raw column name or its camelCase form can be supplied. Can be {@code null} or empty
     * @param keyColumnNames column names to use in the WHERE clause, in metadata or unambiguous camel-case form; may be {@code null} or empty
     * @param whereClause an optional additional WHERE condition (without the "WHERE" keyword), grouped in parentheses when combined with key columns; ignored when {@code null} or blank
     * @return an UPDATE SQL statement string with named parameters for SET clause and WHERE conditions
     * @throws IllegalArgumentException if {@code conn} is {@code null}, or if {@code tableName} is {@code null} or blank, a key column name is {@code null}, blank,
     *         missing, or ambiguous, no columns remain for the SET clause, or generated named parameters are invalid or collide. This also applies to
     *         malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if reading database or column metadata, querying the table, or closing the query's JDBC resources fails
     * @see #generateNamedUpdateSql(Connection, String, String)
     * @see #generateNamedUpdateSql(DataSource, String, Collection, Collection, String)
     * @see #generateUpdateSql(Connection, String, Collection, Collection, String)
     */
    public static String generateNamedUpdateSql(final Connection conn, final String tableName, final Collection<String> excludedColumnNames,
            final Collection<String> keyColumnNames, final String whereClause) throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);
        if (keyColumnNames != null) {
            for (final String keyColumnName : keyColumnNames) {
                N.checkArgNotBlank(keyColumnName, "An element of 'keyColumnNames' cannot be null or empty or blank");
            }
        }

        final String identifierQuote = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? SqlIdentifierUtil.quoteString(conn, JdbcUtil.getDBProductInfo(conn))
                : null;

        final String query = createQueryByTableName(tableName, identifierQuote);

        try (final PreparedStatement stmt = JdbcUtil.prepareStatement(conn, query);
             final ResultSet rs = stmt.executeQuery()) {

            final int unquotedIdentifierCase = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? 0 : getUnquotedIdentifierCase(conn);

            final List<String> allColumnLabels = JdbcUtil.getColumnLabels(rs);
            final List<String> resolvedKeyColumnNames = resolveKeyColumnNames(keyColumnNames, allColumnLabels, tableName);
            // Key columns are already resolved to actual labels, so drop exactly those from the SET clause (as the
            // single-key overload does); only the caller's excludedColumnNames are matched after camelCase
            // normalization, which would otherwise also drop a distinct column such as "userId" for key "user_id".
            final Set<String> excludedColumnNameSet = toExcludedColumnNameSet(excludedColumnNames);

            final List<String> columnLabelList = Stream.of(allColumnLabels)
                    .filter(columnLabel -> !(resolvedKeyColumnNames.contains(columnLabel) || excludedColumnNameSet.contains(columnLabel)
                            || excludedColumnNameSet.contains(Strings.toCamelCase(columnLabel))))
                    .toList();

            checkUpdateSetColumnLabels(columnLabelList, tableName);
            checkNamedParameterColumnLabels(Stream.of(columnLabelList).append(resolvedKeyColumnNames).toList(), tableName);

            String whereSection = "";

            if (N.notEmpty(resolvedKeyColumnNames) || Strings.isNotBlank(whereClause)) {
                whereSection = " WHERE ";

                if (N.notEmpty(resolvedKeyColumnNames)) {
                    whereSection += Stream.of(resolvedKeyColumnNames)
                            .map(c -> renderStoredColumnLabel(c, identifierQuote, unquotedIdentifierCase) + " = :" + Strings.toCamelCase(c))
                            .join(" AND ");

                    if (Strings.isNotBlank(whereClause)) {
                        whereSection += " AND (" + whereClause + ")";
                    }
                } else {
                    whereSection += whereClause;
                }
            }

            return "UPDATE " + SqlIdentifierUtil.renderTableNameWithQuote(tableName, identifierQuote) + " SET "
                    + Stream.of(columnLabelList)
                            .map(columnLabel -> renderStoredColumnLabel(columnLabel, identifierQuote, unquotedIdentifierCase) + " = :"
                                    + Strings.toCamelCase(columnLabel))
                            .join(", ")
                    + whereSection;

        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Converts an INSERT SQL statement to an UPDATE SQL statement without a WHERE clause.
     *
     * <p>This method delegates to {@link #convertInsertSqlToUpdateSql(DataSource, String, String)}
     * with a {@code null} where clause.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * DataSource ds = ...;
     * String insertSql = "INSERT INTO users(name, email) VALUES ('John', 'john@example.com')";
     * String updateSql = JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, insertSql);
     * // Returns: "UPDATE users SET name = 'John', email = 'john@example.com'"
     * }</pre>
     *
     * @param ds the data source used to resolve database-specific behavior
     * @param insertSql the INSERT SQL statement to convert
     * @return an UPDATE SQL statement derived from the INSERT statement
     * @throws IllegalArgumentException if {@code ds} is {@code null}, if the INSERT SQL is null/empty, invalid, or cannot be converted, or if
     *         the database metadata reports a {@code null} or blank product name.
     *         Identifier quoting is disabled: explicitly delimited, non-simple or common reserved table/column names are rejected.
     * @throws UncheckedSQLException if acquiring a connection from {@code ds} outside the Spring acquisition path, or reading
     *         its database product metadata, fails while resolving the database product info. On the Spring acquisition path,
     *         such a failure propagates as Spring's unchecked {@code CannotGetJdbcConnectionException} (not declared, so this
     *         class names no Spring type in a signature).
     */
    @Beta
    public static String convertInsertSqlToUpdateSql(final DataSource ds, final String insertSql) throws IllegalArgumentException, UncheckedSQLException {
        return convertInsertSqlToUpdateSql(ds, insertSql, null);
    }

    /**
     * Converts an INSERT SQL statement to an UPDATE SQL statement with an optional WHERE clause.
     *
     * <p>Expected single-row SQL pattern: {@code INSERT INTO <table>(<col1>, <col2>, ...) VALUES (<v1>, <v2>, ...)}.
     * The method parses table name, column list, and value list, then rebuilds SQL as:
     * {@code UPDATE <table> SET col1 = v1, col2 = v2, ... [WHERE ...]}.</p>
     *
     * <ul>
     *   <li>SQL whitespace such as spaces, tabs, and line breaks is accepted between {@code INSERT}, {@code INTO}, the table name, and the column list.</li>
     *   <li>Column and value counts must match or conversion fails.</li>
     *   <li>The parsed table name is validated as a qualified identifier. Identifier quoting is disabled, so each
     *       table-name part and column name must be a simple undelimited name. Explicit delimiters, non-simple names
     *       and common SQL reserved names cause conversion to fail.</li>
     *   <li>Value expressions are copied from the parsed {@code VALUES} list without re-quoting or re-escaping.
     *       Surrounding whitespace is trimmed, except that a trailing line comment is terminated by a newline
     *       (the supplied INSERT is assumed to already contain valid SQL expressions).</li>
     *   <li>The parser recognizes doubled quote escapes, backslash-escaped characters, bracketed identifiers,
     *       PostgreSQL dollar-quoted strings, and SQL line/block comments while locating commas and parentheses in the column and value lists.
     *       A {@code $} directly after an identifier character (as in {@code a$b$c}) is part of that identifier, not a dollar quote.
     *       Comments in the column list are removed before the column names are validated. Comments in the value list are kept;
     *       a terminating line break is retained after a trailing line comment so it cannot hide the next assignment or WHERE clause.</li>
     *   <li>Nested {@code ARRAY[...]} constructors, including {@code ARRAY[[...], [...]]}, and array subscripts are kept
     *       together. Array contents use the same literal and comment rules as other expressions. On SQL Server/ASE,
     *       brackets always delimit identifiers, so quotes or comment markers inside a bracketed alias remain literal.</li>
     *   <li>For MySQL/MariaDB, {@code #} also starts a line comment (except in a {@code #{name}} named-parameter placeholder,
     *       which is copied like any other value text), a {@code --} line comment must be followed by whitespace or a
     *       control character, and block comments do not nest. For PostgreSQL, SQL Server and H2, block comments nest.
     *       For other databases (for example Oracle, SQLite and HSQLDB), block comments do not nest. Outside MySQL/MariaDB,
     *       {@code --} always starts a line comment.</li>
     *   <li>Multi-row value tuples and trailing clauses are rejected rather than silently discarded. A single trailing
     *       semicolon is accepted.</li>
     *   <li>The WHERE clause is appended only when {@code whereClause} is not {@code null} or blank.</li>
     *   <li>All parsing and SQL assembly failures are converted to {@link IllegalArgumentException}.</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String insertSql = "INSERT INTO products(name, price, stock) VALUES ('Widget', 19.99, 100)";
     * String updateSql = JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(ds, insertSql, "id = 123");
     * // Returns: "UPDATE products SET name = 'Widget', price = 19.99, stock = 100 WHERE id = 123"
     * }</pre>
     *
     * @param ds the data source used to resolve database-specific behavior
     * @param insertSql the INSERT SQL statement to convert
     * @param whereClause the WHERE clause to append (without the {@code WHERE} keyword). Ignored when {@code null} or blank.
     * @return an UPDATE SQL statement derived from the INSERT statement with the specified WHERE clause
     * @throws IllegalArgumentException if {@code ds} is {@code null}, if the INSERT SQL is null/empty, invalid, or cannot be converted, or if
     *         the database metadata reports a {@code null} or blank product name.
     *         Identifier quoting is disabled: explicitly delimited, non-simple or common reserved table/column names are rejected.
     * @throws UncheckedSQLException if acquiring a connection from {@code ds} outside the Spring acquisition path, or reading
     *         its database product metadata, fails while resolving the database product info. On the Spring acquisition path,
     *         such a failure propagates as Spring's unchecked {@code CannotGetJdbcConnectionException} (not declared, so this
     *         class names no Spring type in a signature).
     */
    @Beta
    public static String convertInsertSqlToUpdateSql(final DataSource ds, final String insertSql, final String whereClause)
            throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotEmpty(insertSql, cs.insertSql);

        final ProductInfo dbProductInfo = JdbcUtil.getDBProductInfo(ds);

        final StringBuilder sb = Objectory.createStringBuilder();

        try {
            int keywordIndex = skipSqlWhitespace(insertSql, 0);

            if (!matchesSqlKeyword(insertSql, keywordIndex, "INSERT")) {
                throw new IllegalArgumentException("Not an INSERT INTO SQL: " + insertSql);
            }

            int nextIndex = keywordIndex + "INSERT".length();

            if (nextIndex >= insertSql.length() || !Character.isWhitespace(insertSql.charAt(nextIndex))) {
                throw new IllegalArgumentException("Not an INSERT INTO SQL: " + insertSql);
            }

            keywordIndex = skipSqlWhitespace(insertSql, nextIndex);

            if (!matchesSqlKeyword(insertSql, keywordIndex, "INTO")) {
                throw new IllegalArgumentException("Not an INSERT INTO SQL: " + insertSql);
            }

            nextIndex = keywordIndex + "INTO".length();

            if (nextIndex >= insertSql.length() || !Character.isWhitespace(insertSql.charAt(nextIndex))) {
                throw new IllegalArgumentException("Not an INSERT INTO SQL: " + insertSql);
            }

            final int tableNameStart = skipSqlWhitespace(insertSql, nextIndex);
            final int idx2 = findColumnListOpeningParenthesis(insertSql, tableNameStart);

            if (idx2 < 0) {
                throw new IllegalArgumentException("Missing column list in SQL: " + insertSql);
            }

            final String tableName = insertSql.substring(tableNameStart, idx2).trim();

            if (Strings.isEmpty(tableName)) {
                throw new IllegalArgumentException("Missing table name in SQL: " + insertSql);
            }

            final String checkedTableName = SqlIdentifierUtil.renderTableName(tableName, dbProductInfo);

            final SqlCommentStyle commentStyle = SqlCommentStyle.of(dbProductInfo);
            final boolean bracketIdentifiers = SqlIdentifierUtil.usesBracketQuotes(dbProductInfo.name());
            final int idx3 = findClosingParenthesis(insertSql, idx2, commentStyle, bracketIdentifiers);
            // Column names are validated and possibly quoted, so a retained comment would become part of the identifier.
            final List<String> columnNames = splitSqlList(insertSql.substring(idx2 + 1, idx3), insertSql, commentStyle, bracketIdentifiers, false);

            int valuesIdx = idx3 + 1;

            while (valuesIdx < insertSql.length() && Character.isWhitespace(insertSql.charAt(valuesIdx))) {
                valuesIdx++;
            }

            final int afterValuesIdx = valuesIdx + "VALUES".length();

            if (afterValuesIdx > insertSql.length() || !insertSql.regionMatches(true, valuesIdx, "VALUES", 0, "VALUES".length())
                    || (afterValuesIdx < insertSql.length() && Character.isJavaIdentifierPart(insertSql.charAt(afterValuesIdx)))) {
                throw new IllegalArgumentException("Missing VALUES clause in SQL: " + insertSql);
            }

            int idx4 = afterValuesIdx;

            while (idx4 < insertSql.length() && Character.isWhitespace(insertSql.charAt(idx4))) {
                idx4++;
            }

            if (idx4 >= insertSql.length() || insertSql.charAt(idx4) != '(') {
                throw new IllegalArgumentException("Missing VALUES list in SQL: " + insertSql);
            }

            final int idx5 = findClosingParenthesis(insertSql, idx4, commentStyle, bracketIdentifiers);
            final List<String> values = splitSqlList(insertSql.substring(idx4 + 1, idx5), insertSql, commentStyle, bracketIdentifiers, true);
            final String trailingSql = insertSql.substring(idx5 + 1).trim();

            if (Strings.isNotEmpty(trailingSql) && !";".equals(trailingSql)) {
                throw new IllegalArgumentException("Only a single VALUES tuple with no trailing clause can be converted: " + insertSql);
            }

            if (columnNames.size() != values.size()) {
                throw new IllegalArgumentException(
                        "Column count (" + columnNames.size() + ") does not match value count (" + values.size() + ") in SQL: " + insertSql);
            }

            sb.append("UPDATE ").append(checkedTableName).append(" SET ");

            for (int i = 0, len = columnNames.size(); i < len; i++) {
                if (i > 0) {
                    sb.append(", ");
                }

                final String columnName = columnNames.get(i);
                sb.append(SqlIdentifierUtil.checkColumnName(SqlIdentifierUtil.stripIdentifierDelimiters(columnName), dbProductInfo,
                        SqlIdentifierUtil.isDelimitedIdentifier(columnName)));
                sb.append(" = ").append(values.get(i));
            }

            if (Strings.isNotBlank(whereClause)) {
                sb.append(" WHERE ");
                sb.append(whereClause);
            }

            return sb.toString();
        } catch (final IllegalArgumentException e) {
            throw e;
        } catch (final Exception e) {
            throw new IllegalArgumentException("Failed to convert insert SQL to update SQL: " + insertSql, e);
        } finally {
            Objectory.recycle(sb);
        }
    }

    /**
     * Returns the index of the first non-whitespace character at or after {@code index}.
     *
     * @param sql the SQL text to scan
     * @param index the index to start from
     * @return the first non-whitespace index, or {@code sql.length()} if the remainder is all whitespace
     */
    private static int skipSqlWhitespace(final String sql, int index) {
        while (index < sql.length() && Character.isWhitespace(sql.charAt(index))) {
            index++;
        }

        return index;
    }

    /**
     * Checks whether {@code keyword} occurs in {@code sql} starting exactly at {@code startIndex},
     * case-insensitively. No word-boundary check is performed.
     *
     * @param sql the SQL text to inspect
     * @param startIndex the index at which the keyword is expected
     * @param keyword the keyword to match
     * @return {@code true} if the keyword occurs at {@code startIndex}
     */
    private static boolean matchesSqlKeyword(final String sql, final int startIndex, final String keyword) {
        final int endIndex = startIndex + keyword.length();
        return startIndex >= 0 && endIndex <= sql.length() && sql.regionMatches(true, startIndex, keyword, 0, keyword.length());
    }

    // Quote escaping below deliberately accepts the union of the dialect escaping styles:
    // doubled delimiters (SQL standard), backslash escapes
    // (MySQL/MariaDB), bracketed identifiers (SQL Server) and dollar-quoted bodies (PostgreSQL). This
    // follows the quote-escape conventions of com.landawn.abacus.query.SqlParser. Array expressions need
    // separate bracket nesting below, except on SQL Server/ASE where brackets always delimit names.
    // The cost is that a standard-SQL literal whose
    // body ends with a backslash (for example the two-character literal C: followed by a backslash) is
    // treated as an unterminated string and rejected.
    /**
     * Finds the opening parenthesis of the column list in an INSERT statement: the first {@code (} at or after
     * {@code startIndex} that is not inside a double-quoted, backtick-quoted, or bracketed identifier. Single-quoted strings
     * and comments are not recognized here; such text in the table-name position is rejected by table-name validation.
     *
     * @param sql the SQL text to scan
     * @param startIndex the index to start scanning from
     * @return the index of the opening parenthesis, or {@code -1} if none is found
     */
    private static int findColumnListOpeningParenthesis(final String sql, final int startIndex) {
        char quote = 0;
        boolean inBracketIdentifier = false;

        for (int i = startIndex, len = sql.length(); i < len; i++) {
            final char ch = sql.charAt(i);

            if (quote != 0) {
                if (ch == '\\' && i + 1 < len) {
                    i++;
                } else if (ch == quote) {
                    if (i + 1 < len && sql.charAt(i + 1) == quote) {
                        i++;
                    } else {
                        quote = 0;
                    }
                }
            } else if (inBracketIdentifier) {
                if (ch == ']') {
                    if (i + 1 < len && sql.charAt(i + 1) == ']') {
                        i++;
                    } else {
                        inBracketIdentifier = false;
                    }
                }
            } else if (ch == '"' || ch == '`') {
                quote = ch;
            } else if (ch == '[') {
                inBracketIdentifier = true;
            } else if (ch == '(') {
                return i;
            }
        }

        return -1;
    }

    /**
     * Finds the closing parenthesis matching the {@code (} at {@code openingParenthesisIndex}, skipping nested
     * parentheses and any quoted, dollar-quoted, bracketed, or commented content.
     *
     * @param sql the SQL text to scan
     * @param openingParenthesisIndex the index of the opening parenthesis to match
     * @param commentStyle the comment syntax of the target database
     * @param bracketIdentifiers whether brackets always delimit identifiers in the target dialect
     * @return the index of the matching closing parenthesis
     * @throws IllegalArgumentException if no matching closing parenthesis exists
     */
    private static int findClosingParenthesis(final String sql, final int openingParenthesisIndex, final SqlCommentStyle commentStyle,
            final boolean bracketIdentifiers) throws IllegalArgumentException {
        int parenthesisDepth = 0;
        char quote = 0;
        boolean inBracketIdentifier = false;
        String dollarQuoteDelimiter = null;
        int arrayDepth = 0;
        int previousTokenStart = -1;
        int previousTokenEnd = -1;

        for (int i = openingParenthesisIndex, len = sql.length(); i < len; i++) {
            final char ch = sql.charAt(i);

            if (dollarQuoteDelimiter != null) {
                if (sql.startsWith(dollarQuoteDelimiter, i)) {
                    i += dollarQuoteDelimiter.length() - 1;
                    dollarQuoteDelimiter = null;
                }
            } else if (quote != 0) {
                if (ch == '\\' && i + 1 < len) {
                    i++;
                } else if (ch == quote) {
                    if (i + 1 < len && sql.charAt(i + 1) == quote) {
                        i++;
                    } else {
                        quote = 0;
                    }
                }
            } else if (inBracketIdentifier) {
                if (ch == ']') {
                    if (i + 1 < len && sql.charAt(i + 1) == ']') {
                        i++;
                    } else {
                        inBracketIdentifier = false;
                        previousTokenStart = i;
                        previousTokenEnd = i + 1;
                    }
                }
            } else if (startsSqlComment(sql, i, commentStyle)) {
                i = skipSqlComment(sql, i, commentStyle) - 1;
            } else if (ch == '$') {
                dollarQuoteDelimiter = findDollarQuoteDelimiter(sql, i);

                if (dollarQuoteDelimiter != null) {
                    i += dollarQuoteDelimiter.length() - 1;
                }
            } else if (ch == '\'' || ch == '"' || ch == '`') {
                quote = ch;
                previousTokenStart = i;
                previousTokenEnd = i + 1;
            } else if (ch == '[') {
                if (arrayDepth > 0 || startsArrayExpression(sql, i, previousTokenStart, previousTokenEnd, commentStyle, bracketIdentifiers)) {
                    arrayDepth++;
                } else {
                    inBracketIdentifier = true;
                }
                previousTokenStart = i;
                previousTokenEnd = i + 1;
            } else if (ch == ']' && arrayDepth > 0) {
                arrayDepth--;
                previousTokenStart = i;
                previousTokenEnd = i + 1;
            } else if (ch == '(') {
                parenthesisDepth++;
                previousTokenStart = i;
                previousTokenEnd = i + 1;
            } else if (ch == ')') {
                parenthesisDepth--;

                if (parenthesisDepth == 0 && arrayDepth == 0) {
                    return i;
                }
                previousTokenStart = i;
                previousTokenEnd = i + 1;
            } else if (Character.isJavaIdentifierStart(ch)) {
                previousTokenStart = i;
                while (i + 1 < len && Character.isJavaIdentifierPart(sql.charAt(i + 1))) {
                    i++;
                }
                previousTokenEnd = i + 1;
            } else if (!Character.isWhitespace(ch)) {
                previousTokenStart = i;
                previousTokenEnd = i + 1;
            }
        }

        throw new IllegalArgumentException("SQL contains an unclosed parenthesis");
    }

    /**
     * Distinguishes an ARRAY constructor or chained subscript from a bracket-delimited identifier.
     * SQL Server/ASE brackets always delimit identifiers; their contents cannot be balanced as expressions because
     * quotes and comment markers are ordinary identifier characters. For other dialects, callers retain the previous
     * token across whitespace/comments. An explicit ARRAY prefix identifies a constructor;
     * an inferred subscript must also have a balanced body because a value can precede a bracketed alias.
     * Only the outermost inferred subscript is checked, so nested brackets do not repeatedly rescan its body.
     * Quoted text is read with code generation's rules: a backslash escapes the next character.
     *
     * @param sql the SQL text being scanned
     * @param openingBracketIndex the index of the opening {@code [} to classify
     * @param tokenStart the inclusive start of the preceding non-comment token, or a negative value when none exists
     * @param tokenEnd the exclusive end of that preceding token
     * @param commentStyle the dialect's comment syntax, used when checking an inferred subscript's body
     * @param bracketIdentifiers whether this dialect always treats brackets as identifier delimiters
     * @return {@code true} for an explicit {@code ARRAY} constructor or a balanced inferred subscript;
     *         {@code false} when the bracket should be treated as an identifier delimiter
     */
    static boolean startsArrayExpression(final String sql, final int openingBracketIndex, final int tokenStart, final int tokenEnd,
            final SqlCommentStyle commentStyle, final boolean bracketIdentifiers) {
        if (bracketIdentifiers || tokenStart < 0) {
            return false;
        }

        final char last = sql.charAt(tokenEnd - 1);
        if (last == ')' || last == ']' || last == '"' || last == '`') {
            return hasBalancedArrayBody(sql, openingBracketIndex, commentStyle);
        }

        if (!Character.isJavaIdentifierStart(sql.charAt(tokenStart))) {
            return false;
        }

        // A bracket after a value/name is a subscript; after a SQL clause or operator it starts an
        // identifier instead, as in (SELECT [a[b] FROM [t]). ARRAY is itself an expression prefix.
        return switch (sql.substring(tokenStart, tokenEnd).toUpperCase(Locale.ROOT)) {
            case "ARRAY" -> true;
            case "SELECT", "DISTINCT", "ALL", "FROM", "JOIN", "ON", "WHERE", "HAVING", "GROUP", "ORDER", "BY", "AS", "CASE", "WHEN", "THEN", "ELSE", "AND", "OR", "NOT", "IN", "IS", "LIKE", "ILIKE", "BETWEEN", "ESCAPE", "COLLATE", "AT", "TIME", "ZONE", "OVER", "PARTITION", "ROWS", "RANGE", "GROUPS", "PRECEDING", "FOLLOWING", "UNION", "INTERSECT", "EXCEPT", "EXISTS", "ANY", "SOME", "BOTH", "LEADING", "TRAILING", "LATERAL", "WINDOW", "WITH", "FILTER", "LIMIT", "OFFSET", "FETCH", "TOP", "INTO", "VALUES", "FOR" -> false;
            default -> hasBalancedArrayBody(sql, openingBracketIndex, commentStyle);
        };
    }

    /**
     * Checks an inferred subscript without exposing the contents of a bracketed identifier to the main scanner.
     * Names such as {@code [a[b]}, {@code [a]]b(c]} and {@code [a]]b'c]} remain opaque: an unmatched expression
     * delimiter or a doubled outer closing bracket rules out the inferred subscript and preserves identifier escapes. A
     * backslash escapes the next character inside quoted text, as code generation reads it. (The variations for other
     * escape rules, PostgreSQL {@code E'...'} strings and their continued segments, served only the transaction scanner
     * removed from {@code JdbcUtil}, and were unreachable here.)
     */
    private static boolean hasBalancedArrayBody(final String sql, final int openingBracketIndex, final SqlCommentStyle commentStyle) {
        int bracketDepth = 1;
        int parenthesisDepth = 0;
        char quote = 0;
        String dollarQuoteDelimiter = null;

        for (int i = openingBracketIndex + 1, len = sql.length(); i < len; i++) {
            final char ch = sql.charAt(i);

            if (dollarQuoteDelimiter != null) {
                if (sql.startsWith(dollarQuoteDelimiter, i)) {
                    i += dollarQuoteDelimiter.length() - 1;
                    dollarQuoteDelimiter = null;
                }
            } else if (quote != 0) {
                if (ch == '\\' && i + 1 < len) {
                    i++;
                } else if (ch == quote) {
                    if (i + 1 < len && sql.charAt(i + 1) == quote) {
                        i++;
                    } else {
                        quote = 0;
                    }
                }
            } else if (startsSqlComment(sql, i, commentStyle)) {
                try {
                    i = skipSqlComment(sql, i, commentStyle) - 1;
                } catch (final IllegalArgumentException e) {
                    // An apparent unclosed comment can be literal text in a bracketed identifier.
                    return false;
                }
            } else if (ch == '$') {
                dollarQuoteDelimiter = findDollarQuoteDelimiter(sql, i);
                if (dollarQuoteDelimiter != null) {
                    i += dollarQuoteDelimiter.length() - 1;
                }
            } else if (ch == '\'' || ch == '"' || ch == '`') {
                quote = ch;
            } else if (ch == '[') {
                bracketDepth++;
            } else if (ch == ']') {
                if (--bracketDepth == 0) {
                    return parenthesisDepth == 0 && (i + 1 == len || sql.charAt(i + 1) != ']');
                }
            } else if (ch == '(') {
                parenthesisDepth++;
            } else if (ch == ')') {
                if (parenthesisDepth == 0) {
                    return false;
                }
                parenthesisDepth--;
            }
        }

        return false;
    }

    /**
     * Returns the PostgreSQL dollar-quote delimiter starting at the {@code $} at {@code startIndex} (for
     * example {@code $$} or {@code $func$}), or {@code null} if that character does not begin a valid
     * dollar-quote tag, including when it directly follows an identifier character (it is then part of that identifier).
     *
     * @param sql the SQL text to inspect
     * @param startIndex the index of the opening {@code $}
     * @return the delimiter including both {@code $} characters, or {@code null}
     */
    private static String findDollarQuoteDelimiter(final String sql, final int startIndex) {
        // '$' is an identifier character in PostgreSQL, Oracle and MySQL, so the "$b$" in a$b$c is not a dollar quote
        // (PostgreSQL requires whitespace between an identifier and a dollar-quoted string, as SqlParser also assumes).
        // Treating it as one would swallow the rest of the statement and reject valid SQL.
        if (startIndex > 0) {
            final char previous = sql.charAt(startIndex - 1);

            if (previous == '_' || previous == '$' || Character.isLetterOrDigit(previous)) {
                return null;
            }
        }

        final int endIndex = sql.indexOf('$', startIndex + 1);

        if (endIndex < 0) {
            return null;
        }

        for (int i = startIndex + 1; i < endIndex; i++) {
            final char ch = sql.charAt(i);

            if (i == startIndex + 1 ? !(Character.isLetter(ch) || ch == '_') : !(Character.isLetterOrDigit(ch) || ch == '_')) {
                return null;
            }
        }

        return sql.substring(startIndex, endIndex + 1);
    }

    /**
     * The comment syntax used while distinguishing SQL arrays and bracketed identifiers.
     */
    enum SqlCommentStyle {
        /**
         * MySQL/MariaDB: {@code #} starts a line comment (a {@code #{name}} placeholder does not), {@code --} starts one
         * only when followed by whitespace or a control character, and block comments do not nest.
         */
        MYSQL,
        /**
         * PostgreSQL, SQL Server and H2: {@code --} starts a line comment and block comments nest.
         */
        NESTED_BLOCKS,
        /**
         * Every other database (for example Oracle, SQLite and HSQLDB): {@code --} starts a line comment and block
         * comments do not nest.
         */
        FLAT_BLOCKS;

        /**
         * Resolves the comment style of a database product.
         *
         * @param dbProductInfo the database product info; may be {@code null}
         * @return the comment style, {@link #FLAT_BLOCKS} for an unknown product
         */
        static SqlCommentStyle of(final ProductInfo dbProductInfo) {
            final String productName = dbProductInfo == null ? null : dbProductInfo.name();

            if (Strings.containsAnyIgnoreCase(productName, "MySQL", "MariaDB")) {
                return MYSQL;
            } else if (Strings.containsAnyIgnoreCase(productName, "PostgreSQL", "SQL Server") || "H2".equalsIgnoreCase(productName)) {
                return NESTED_BLOCKS;
            } else {
                return FLAT_BLOCKS;
            }
        }
    }

    /**
     * Returns whether a SQL line or block comment starts at {@code index}.
     *
     * <p>With {@link SqlCommentStyle#MYSQL}, {@code #} also starts a line comment (except in a {@code #{name}} named-parameter
     * placeholder), while {@code --} is a comment only when followed by whitespace or a control character, so {@code 1--1}
     * remains the expression {@code 1 - -1}.</p>
     *
     * @param sql the SQL text to inspect
     * @param index the position to test
     * @param commentStyle the comment syntax of the target database
     * @return {@code true} if a comment opens at {@code index}
     */
    private static boolean startsSqlComment(final String sql, final int index, final SqlCommentStyle commentStyle) {
        final char ch = sql.charAt(index);

        if (ch == '#') {
            // "#{name}" is an abacus named parameter (ParsedSql), not a comment: reading it as one hid the rest of the line, so
            // "VALUES (#{a}, #{b})" could not be converted on MySQL.
            return commentStyle == SqlCommentStyle.MYSQL && !(index + 1 < sql.length() && sql.charAt(index + 1) == '{');
        }

        if (index + 1 >= sql.length()) {
            return false;
        }

        final char next = sql.charAt(index + 1);

        if (ch == '/') {
            return next == '*';
        }

        if (ch != '-' || next != '-') {
            return false;
        }

        if (commentStyle != SqlCommentStyle.MYSQL || index + 2 >= sql.length()) {
            return true;
        }

        final char afterDashes = sql.charAt(index + 2);

        return Character.isWhitespace(afterDashes) || Character.isISOControl(afterDashes);
    }

    /**
     * Returns whether the comment starting at {@code index} is a line comment ({@code --} or MySQL {@code #}).
     *
     * @param sql the SQL text containing the comment
     * @param index the position of a comment accepted by {@link #startsSqlComment(String, int, SqlCommentStyle)}
     * @return {@code true} for a line comment, {@code false} for a block comment
     */
    private static boolean isLineComment(final String sql, final int index) {
        return sql.charAt(index) != '/';
    }

    /**
     * Finds the end of a SQL line comment or a block comment. Block comments nest only with
     * {@link SqlCommentStyle#NESTED_BLOCKS}; otherwise the first {@code *}{@code /} closes the comment.
     *
     * @param sql the SQL text containing the comment
     * @param startIndex the position of the opening {@code --}, {@code #} or {@code /*} delimiter
     * @param commentStyle the comment syntax of the target database
     * @return the position after a block comment, or at the line terminator/end of a line comment
     * @throws IllegalArgumentException if a block comment is not terminated
     */
    private static int skipSqlComment(final String sql, final int startIndex, final SqlCommentStyle commentStyle) {
        if (isLineComment(sql, startIndex)) {
            int index = startIndex + 1;

            while (index < sql.length() && sql.charAt(index) != '\n' && sql.charAt(index) != '\r') {
                index++;
            }

            return index;
        }

        final boolean nested = commentStyle == SqlCommentStyle.NESTED_BLOCKS;
        int index = startIndex + 2;
        int depth = 1;

        while (index + 1 < sql.length()) {
            if (nested && sql.charAt(index) == '/' && sql.charAt(index + 1) == '*') {
                depth++;
                index += 2;
            } else if (sql.charAt(index) == '*' && sql.charAt(index + 1) == '/') {
                index += 2;

                if (--depth == 0) {
                    return index;
                }
            } else {
                index++;
            }
        }

        throw new IllegalArgumentException("SQL contains an unclosed block comment");
    }

    /**
     * Splits one physical source line into top-level field declarations, excluding their terminal
     * semicolons. Semicolons inside literals, comments, or nested initializer expressions are ignored.
     */
    private static List<String> splitJavaFieldDeclarations(final String line) {
        final List<String> result = new ArrayList<>();
        int start = 0;
        int parenthesisDepth = 0;
        int bracketDepth = 0;
        int braceDepth = 0;
        char quote = 0;
        boolean inBlockComment = false;

        for (int i = 0, len = line.length(); i < len; i++) {
            final char ch = line.charAt(i);

            if (inBlockComment) {
                if (ch == '*' && i + 1 < len && line.charAt(i + 1) == '/') {
                    inBlockComment = false;
                    i++;
                }
            } else if (quote != 0) {
                if (ch == '\\' && i + 1 < len) {
                    i++;
                } else if (ch == quote) {
                    quote = 0;
                }
            } else if (ch == '/' && i + 1 < len && line.charAt(i + 1) == '*') {
                inBlockComment = true;
                i++;
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
            } else if (ch == '(') {
                parenthesisDepth++;
            } else if (ch == ')') {
                parenthesisDepth--;
            } else if (ch == '[') {
                bracketDepth++;
            } else if (ch == ']') {
                bracketDepth--;
            } else if (ch == '{') {
                braceDepth++;
            } else if (ch == '}') {
                braceDepth--;
            } else if (ch == ';' && parenthesisDepth == 0 && bracketDepth == 0 && braceDepth == 0) {
                final String declaration = line.substring(start, i).trim();

                if (Strings.isNotEmpty(declaration)) {
                    result.add(declaration);
                }

                start = i + 1;
            }
        }

        return result;
    }

    /**
     * Conservatively determines whether the additional body contributes no arguments to Lombok's
     * all-arguments constructor. Comments are ignored (line and block comments, including javadoc comments, also
     * when they span lines), as when fields are recognized. Only complete, single-line field declarations with an
     * explicit access modifier are recognized; a text block counts as an empty string literal, so a declaration whose
     * text block initializer spans lines counts as one line; Unicode escapes are translated first, as javac does. Each field
     * must be static or final with an initializer. Annotations,
     * braces (outside string and character literals), or unrecognized source retain the existing constructor annotation.
     *
     * @param source the additional class body, or {@code null} when no body is supplied
     * @return {@code true} if the body is blank or consists entirely of recognized constructor-excluded fields
     */
    private static boolean hasOnlyFieldsExcludedFromAllArgsConstructor(final String source) {
        if (Strings.isBlank(source)) {
            return true;
        }

        // WHY: comments are stripped as for field recognition. Rejecting every line that contained "/*" or "*/" kept
        // @AllArgsConstructor for a body such as "private static final long version = 1L; /* note */" (or a field
        // with a javadoc comment) when every column is excluded: next to @NoArgsConstructor, Lombok then generated
        // two no-argument constructors and the generated class did not compile. Text blocks are collapsed to "" first, so
        // a declaration initialized by one is checked as one line through its ';' ("private static final String SQL = "";").
        // Its opening line, which does not end with ';', rejected such a constant, with the same uncompilable result.
        // Unicode escapes are translated first, as javac does: a string literal delimited by escaped quotes is a literal.
        for (final String codeLine : getSourceCodeLines(collapseTextBlocks(translateJavaUnicodeEscapes(source)), false)) {
            final String line = stripJavaComments(codeLine).trim();

            if (line.isEmpty()) {
                continue;
            }

            // This is intentionally narrower than Java syntax: uncertain source must not cause a
            // constructor required by @Builder (for example an annotated field) to be removed.
            // WHY the literals are blanked for this test: an '@' or a brace inside a string or character literal is neither
            // an annotation nor a body. A constant such as "admin@example.com" or "{}" kept @AllArgsConstructor when every
            // column is excluded, and next to @NoArgsConstructor the generated class did not compile.
            final String code = blankJavaStringLiterals(line);

            if (!line.endsWith(";") || code.indexOf('@') >= 0 || code.indexOf('{') >= 0 || code.indexOf('}') >= 0) {
                return false;
            }

            final List<String> declarations = splitJavaFieldDeclarations(line);

            if (declarations.isEmpty()) {
                return false;
            }

            for (final String declaration : declarations) {
                if (!Strings.startsWithAny(declaration, "private ", "protected ", "public ")) {
                    return false;
                }

                String fieldDeclaration = declaration.substring(declaration.indexOf(' ') + 1).trim();
                boolean isStatic = false;
                boolean isFinal = false;

                while (Strings.startsWithAny(fieldDeclaration, "static ", "final ", "transient ", "volatile ")) {
                    isStatic |= fieldDeclaration.startsWith("static ");
                    isFinal |= fieldDeclaration.startsWith("final ");
                    fieldDeclaration = fieldDeclaration.substring(fieldDeclaration.indexOf(' ') + 1).trim();
                }

                if (!isStatic && !isFinal) {
                    return false;
                }

                try {
                    for (final Tuple3<String, String, Boolean> field : parseAdditionalFieldDeclaration(fieldDeclaration, true)) {
                        if (!Strings.isValidJavaIdentifier(field._2)) {
                            return false;
                        }
                    }
                } catch (final IllegalArgumentException e) {
                    return false;
                }

                if (!isStatic) {
                    for (final String declarator : splitJavaDeclarators(fieldDeclaration)) {
                        if (stripJavaInitializer(declarator).equals(declarator.trim())) {
                            return false;
                        }
                    }
                }
            }
        }

        return true;
    }

    /**
     * Replaces each text block of a class body source, from its opening through its closing delimiter, by an empty string
     * literal ({@code ""}), joining the lines it spans. Text block delimiters inside comments and string or character
     * literals are not text blocks. A text block that is not closed is removed to the end of the source.
     *
     * @param source the class body source
     * @return the source with its text blocks collapsed, or {@code source} itself if it has none
     */
    private static String collapseTextBlocks(final String source) {
        StringBuilder sb = null;
        int copiedTo = 0;
        boolean inBlockComment = false;
        boolean inLineComment = false;
        char quote = 0;

        for (int i = 0, len = source.length(); i < len; i++) {
            final char ch = source.charAt(i);

            if (inBlockComment) {
                if (ch == '*' && i + 1 < len && source.charAt(i + 1) == '/') {
                    inBlockComment = false;
                    i++;
                }
            } else if (inLineComment) {
                inLineComment = ch != '\n' && ch != '\r';
            } else if (quote != 0) {
                if (ch == '\\') {
                    i++;
                } else if (ch == quote || ch == '\n' || ch == '\r') { // a string or character literal ends on its line
                    quote = 0;
                }
            } else if (ch == '/' && i + 1 < len && source.charAt(i + 1) == '/') {
                inLineComment = true;
                i++;
            } else if (ch == '/' && i + 1 < len && source.charAt(i + 1) == '*') {
                inBlockComment = true;
                i++;
            } else if (source.startsWith("\"\"\"", i)) {
                int end = i + 3;

                while (end < len && !source.startsWith("\"\"\"", end)) {
                    end += source.charAt(end) == '\\' ? 2 : 1; // an escaped character, such as \""", doesn't close it
                }

                if (sb == null) {
                    sb = new StringBuilder(len);
                }

                sb.append(source, copiedTo, i).append("\"\"");
                copiedTo = Math.min(end + 3, len);
                i = copiedTo - 1;
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
            }
        }

        return sb == null ? source : sb.append(source, copiedTo, source.length()).toString();
    }

    /**
     * Parses a Java field declaration from {@link EntityCodeConfig#getAdditionalClassBodySource} into
     * (type, fieldName, skipInCopy) tuples. All variables of a multi-variable declaration share the type of
     * the first one.
     *
     * @param declaration the field declaration source to parse
     * @param skipInCopy whether the parsed fields are skipped by the generated {@code copy()} method
     * @return one tuple of (type, field name, skipInCopy) per declared variable
     * @throws IllegalArgumentException if the declaration cannot be parsed
     */
    private static List<Tuple3<String, String, Boolean>> parseAdditionalFieldDeclaration(final String declaration, final boolean skipInCopy)
            throws IllegalArgumentException {
        final List<String> declarators = splitJavaDeclarators(declaration);
        final List<Tuple3<String, String, Boolean>> result = new ArrayList<>(declarators.size());
        String type = null;

        for (int i = 0; i < declarators.size(); i++) {
            final String declarator = stripTrailingArrayBrackets(stripJavaInitializer(declarators.get(i)));
            final int nameStart = findJavaVariableNameStart(declarator);

            if (nameStart < 0) {
                throw new IllegalArgumentException("Cannot parse field declaration in additionalClassBodySource: " + declaration);
            }

            final String fieldName = declarator.substring(nameStart).trim();

            if (i == 0) {
                type = declarator.substring(0, nameStart).trim();
                final String bareType = stripLeadingAndInlineAnnotations(type);

                if (Strings.isEmpty(type) || Strings.isEmpty(bareType) || bareType.indexOf('(') >= 0 || bareType.indexOf('{') >= 0) {
                    throw new IllegalArgumentException("Cannot parse field declaration in additionalClassBodySource: " + declaration);
                }
            } else if (nameStart != 0 && Strings.isNotEmpty(declarator.substring(0, nameStart).trim())) {
                throw new IllegalArgumentException("Cannot parse field declaration in additionalClassBodySource: " + declaration);
            }

            result.add(Tuple.of(type, fieldName, skipInCopy));
        }

        return result;
    }

    /**
     * Splits a Java field declaration into its individual declarators at top-level commas, ignoring commas
     * inside generic type arguments, parentheses, brackets, braces, initializers, and string/character literals.
     *
     * @param declaration the field declaration source
     * @return the trimmed declarators in declaration order
     */
    private static List<String> splitJavaDeclarators(final String declaration) {
        final List<String> result = new ArrayList<>();
        int start = 0;
        int angleDepth = 0;
        int parenthesisDepth = 0;
        int bracketDepth = 0;
        int braceDepth = 0;
        char quote = 0;
        boolean inTopLevelInitializer = false;

        for (int i = 0, len = declaration.length(); i < len; i++) {
            final char ch = declaration.charAt(i);

            if (quote != 0) {
                if (ch == '\\') {
                    i++;
                } else if (ch == quote) {
                    quote = 0;
                }
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
            } else if (ch == '<' && (!inTopLevelInitializer || angleDepth > 0 || isGenericTypeArgumentStart(declaration, i))) {
                angleDepth++;
            } else if (ch == '>' && angleDepth > 0) {
                angleDepth--;
            } else if (ch == '(') {
                parenthesisDepth++;
            } else if (ch == ')') {
                parenthesisDepth--;
            } else if (ch == '[') {
                bracketDepth++;
            } else if (ch == ']') {
                bracketDepth--;
            } else if (ch == '{') {
                braceDepth++;
            } else if (ch == '}') {
                braceDepth--;
            } else if (ch == '=' && angleDepth == 0 && parenthesisDepth == 0 && bracketDepth == 0 && braceDepth == 0) {
                inTopLevelInitializer = true;
            } else if (ch == ',' && angleDepth == 0 && parenthesisDepth == 0 && bracketDepth == 0 && braceDepth == 0) {
                result.add(declaration.substring(start, i).trim());
                start = i + 1;
                inTopLevelInitializer = false;
            }
        }

        result.add(declaration.substring(start).trim());
        return result;
    }

    /**
     * Determines whether the {@code <} at {@code angleIndex} opens a generic type-argument list rather than
     * being a less-than operator, by examining the tokens before and after it.
     *
     * @param declaration the declaration source containing the character
     * @param angleIndex the index of the {@code <} character
     * @return {@code true} if the {@code <} starts generic type arguments
     */
    private static boolean isGenericTypeArgumentStart(final String declaration, final int angleIndex) {
        int typeNameEnd = angleIndex - 1;

        while (typeNameEnd >= 0 && Character.isWhitespace(declaration.charAt(typeNameEnd))) {
            typeNameEnd--;
        }

        if (typeNameEnd < 0) {
            return false;
        }

        if (declaration.charAt(typeNameEnd) == '.' && !isNumericLiteralDot(declaration, typeNameEnd)) {
            return true; // Explicit generic method invocation: Type.<A, B>method().
        }

        // WHY: the type arguments of a method reference follow its "::" ("Gen::<String, Integer>of"); no operand of a
        // comparison can precede a '<' there. Read as a less-than operator, the ',' between the arguments split off a
        // declarator and the valid field declaration was rejected.
        if (declaration.charAt(typeNameEnd) == ':' && typeNameEnd > 0 && declaration.charAt(typeNameEnd - 1) == ':') {
            return true;
        }

        int typeNameStart = typeNameEnd;

        while (typeNameStart >= 0 && Character.isJavaIdentifierPart(declaration.charAt(typeNameStart))) {
            typeNameStart--;
        }

        if (typeNameStart == typeNameEnd || !Character.isJavaIdentifierStart(declaration.charAt(typeNameStart + 1))) {
            return false;
        }

        if ("new".contentEquals(declaration.subSequence(typeNameStart + 1, typeNameEnd + 1))) {
            return true; // Constructor type arguments: new <A, B>Type().
        }

        // Walks back over the class to instantiate: new [<T>] {@Ann} Outer[<A>] . {@Ann} Inner<
        int previous = skipTypeAnnotationsBackward(declaration, typeNameStart);

        while (true) {
            while (previous >= 0 && Character.isWhitespace(declaration.charAt(previous))) {
                previous--;
            }

            if (previous < 0 || declaration.charAt(previous) != '.') {
                break;
            }

            previous--;

            while (previous >= 0 && Character.isWhitespace(declaration.charAt(previous))) {
                previous--;
            }

            if (previous >= 0 && declaration.charAt(previous) == '>') {
                previous = skipTypeArgumentsBackward(declaration, previous);

                while (previous >= 0 && Character.isWhitespace(declaration.charAt(previous))) {
                    previous--;
                }
            }

            while (previous >= 0 && Character.isJavaIdentifierPart(declaration.charAt(previous))) {
                previous--;
            }

            previous = skipTypeAnnotationsBackward(declaration, previous);
        }

        while (previous >= 0 && Character.isWhitespace(declaration.charAt(previous))) {
            previous--;
        }

        if (previous >= 0 && declaration.charAt(previous) == '>') {
            previous = skipTypeArgumentsBackward(declaration, previous);

            while (previous >= 0 && Character.isWhitespace(declaration.charAt(previous))) {
                previous--;
            }
        }

        final int previousWordEnd = previous;

        while (previous >= 0 && Character.isJavaIdentifierPart(declaration.charAt(previous))) {
            previous--;
        }

        if (previousWordEnd >= 0) {
            final CharSequence previousWord = declaration.subSequence(previous + 1, previousWordEnd + 1);

            if ("new".contentEquals(previousWord) || "instanceof".contentEquals(previousWord)) {
                return true;
            }
        }

        int nestedAngleDepth = 1;

        for (int i = angleIndex + 1, len = declaration.length(); i < len; i++) {
            final char ch = declaration.charAt(i);

            if (ch == '<') {
                nestedAngleDepth++;
            } else if (ch == '>' && --nestedAngleDepth == 0) {
                i++;

                // WHY the array dimensions: an array constructor reference names an array type, whose dimensions (each
                // possibly preceded by type annotations) stand between the type arguments and the "::"
                // ("Map<?, ?>[]::new"). Expecting the "::" right after the '>' read that '<' as a less-than operator and
                // rejected the valid field declaration.
                while (true) {
                    while (i < len && Character.isWhitespace(declaration.charAt(i))) {
                        i++;
                    }

                    if (i < len && declaration.charAt(i) == '@') {
                        final int afterAnnotation = skipLeadingJavaAnnotation(declaration, i);

                        if (afterAnnotation <= i) {
                            return false;
                        }

                        i = afterAnnotation;
                    } else if (i < len && declaration.charAt(i) == '[') {
                        i++;

                        while (i < len && Character.isWhitespace(declaration.charAt(i))) {
                            i++;
                        }

                        if (i >= len || declaration.charAt(i) != ']') {
                            return false;
                        }

                        i++;
                    } else {
                        break;
                    }
                }

                return i + 1 < len && declaration.charAt(i) == ':' && declaration.charAt(i + 1) == ':';
            }
        }

        return false;
    }

    private static boolean isNumericLiteralDot(final String declaration, final int dotIndex) {
        int i = dotIndex - 1;
        boolean hasDigit = false;

        while (i >= 0) {
            final char ch = declaration.charAt(i);

            if (Character.isDigit(ch)) {
                hasDigit = true;
                i--;
            } else if (ch == '_') {
                i--;
            } else {
                break;
            }
        }

        // A dot immediately after digits that do not belong to an identifier (e.g. "1. < 2.") is a float literal,
        // whereas "Type1.<T>of()" has an identifier start before the trailing digits.
        // A numeric literal starts with a digit, never with '_': a run such as "_1" (a class named _1, as in "_1.<String>of()")
        // is an identifier.
        return hasDigit && Character.isDigit(declaration.charAt(i + 1)) && (i < 0 || !Character.isJavaIdentifierPart(declaration.charAt(i)));
    }

    /**
     * Skips backward over the type annotations ({@code @Name}, {@code @a.b.Name}, {@code @Name(...)}) that end at
     * {@code end}, the index just before an annotated type name.
     *
     * @param declaration the declaration source
     * @param end the index of the last character before the annotated name
     * @return the index of the last character before the annotations, or {@code end} if none ends there
     */
    private static int skipTypeAnnotationsBackward(final String declaration, final int end) {
        int result = end;

        while (true) {
            int i = result;

            while (i >= 0 && Character.isWhitespace(declaration.charAt(i))) {
                i--;
            }

            if (i >= 0 && declaration.charAt(i) == ')') {
                int depth = 0;

                for (; i >= 0; i--) {
                    final char ch = declaration.charAt(i);

                    if (ch == ')') {
                        depth++;
                    } else if (ch == '(' && --depth == 0) {
                        break;
                    }
                }

                i--;

                while (i >= 0 && Character.isWhitespace(declaration.charAt(i))) {
                    i--;
                }
            }

            final int nameEnd = i;

            while (true) {
                while (i >= 0 && Character.isJavaIdentifierPart(declaration.charAt(i))) {
                    i--;
                }

                int j = i;

                while (j >= 0 && Character.isWhitespace(declaration.charAt(j))) {
                    j--;
                }

                if (j < 0 || declaration.charAt(j) != '.') {
                    break;
                }

                j--;

                while (j >= 0 && Character.isWhitespace(declaration.charAt(j))) {
                    j--;
                }

                i = j;
            }

            if (i == nameEnd) {
                return result;
            }

            while (i >= 0 && Character.isWhitespace(declaration.charAt(i))) {
                i--;
            }

            if (i < 0 || declaration.charAt(i) != '@') {
                return result;
            }

            result = i - 1;
        }
    }

    /**
     * Skips backward over the type-argument list that closes with the {@code >} at {@code closeIndex}.
     *
     * @param declaration the declaration source
     * @param closeIndex the index of the closing {@code >}
     * @return the index just before the matching {@code <}, or {@code -1} if there is none
     */
    private static int skipTypeArgumentsBackward(final String declaration, final int closeIndex) {
        int depth = 0;

        for (int i = closeIndex; i >= 0; i--) {
            final char ch = declaration.charAt(i);

            if (ch == '>') {
                depth++;
            } else if (ch == '<' && --depth == 0) {
                return i - 1;
            }
        }

        return -1;
    }

    /**
     * Removes a top-level {@code = ...} initializer from a field declarator, ignoring equals signs inside
     * generic type arguments, parentheses, brackets, braces, and literals.
     *
     * @param declarator the declarator to strip
     * @return the declarator without its initializer
     */
    private static String stripJavaInitializer(final String declarator) {
        int angleDepth = 0;
        int parenthesisDepth = 0;
        int bracketDepth = 0;
        int braceDepth = 0;
        char quote = 0;

        for (int i = 0, len = declarator.length(); i < len; i++) {
            final char ch = declarator.charAt(i);

            if (quote != 0) {
                if (ch == '\\') {
                    i++;
                } else if (ch == quote) {
                    quote = 0;
                }
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
            } else if (ch == '<') {
                angleDepth++;
            } else if (ch == '>' && angleDepth > 0) {
                angleDepth--;
            } else if (ch == '(') {
                parenthesisDepth++;
            } else if (ch == ')') {
                parenthesisDepth--;
            } else if (ch == '[') {
                bracketDepth++;
            } else if (ch == ']') {
                bracketDepth--;
            } else if (ch == '{') {
                braceDepth++;
            } else if (ch == '}') {
                braceDepth--;
            } else if (ch == '=' && angleDepth == 0 && parenthesisDepth == 0 && bracketDepth == 0 && braceDepth == 0) {
                return declarator.substring(0, i).trim();
            }
        }

        return declarator.trim();
    }

    /**
     * Returns the start index of the variable name (the trailing Java identifier) in a field declarator.
     *
     * @param declarator the declarator to inspect
     * @return the start index of the variable name, or {@code -1} if the declarator does not end with an identifier
     */
    private static int findJavaVariableNameStart(final String declarator) {
        int start = declarator.length();

        while (start > 0 && Character.isJavaIdentifierPart(declarator.charAt(start - 1))) {
            start--;
        }

        return start < declarator.length() && Character.isJavaIdentifierStart(declarator.charAt(start)) ? start : -1;
    }

    /**
     * Removes trailing empty array brackets from a declarator, normalizing C-style declarations such as
     * {@code int a[]} or {@code int a @NonNull []} to {@code int a}.
     *
     * @param declarator the declarator to strip
     * @return the declarator without trailing {@code []} pairs or preceding type-use annotations on those brackets
     */
    private static String stripTrailingArrayBrackets(final String declarator) {
        String result = declarator.trim();

        while (result.endsWith("]")) {
            final int openBracket = result.lastIndexOf('[');

            if (openBracket < 0 || Strings.isNotEmpty(result.substring(openBracket + 1, result.length() - 1).trim())) {
                break;
            }

            result = result.substring(0, openBracket).trim();
            result = result.substring(0, skipTypeAnnotationsBackward(result, result.length() - 1) + 1).trim();
        }

        return result;
    }

    /**
     * Splits a comma-separated SQL list (column names or VALUES items) at top-level commas, respecting nested
     * parentheses, quoted strings and identifiers, bracketed identifiers, dollar-quoted bodies, and SQL comments.
     *
     * @param sqlList the list text to split
     * @param insertSql the full SQL statement, used only in error messages
     * @param commentStyle the comment syntax of the target database
     * @param bracketIdentifiers whether brackets always delimit identifiers in the target dialect
     * @param keepComments {@code true} to keep comments in the items (value expressions); {@code false} to replace each
     *        comment with a single space (identifiers)
     * @return the trimmed list items, with a terminating newline retained after trailing line comments when comments are kept
     * @throws IllegalArgumentException if the list contains an empty item, an unmatched parenthesis, or an unclosed token
     */
    private static List<String> splitSqlList(final String sqlList, final String insertSql, final SqlCommentStyle commentStyle, final boolean bracketIdentifiers,
            final boolean keepComments) throws IllegalArgumentException {
        final List<String> result = new ArrayList<>();
        final StringBuilder token = Objectory.createStringBuilder();
        int parenthesisDepth = 0;
        char quote = 0;
        boolean inBracketIdentifier = false;
        String dollarQuoteDelimiter = null;
        boolean trailingLineComment = false;
        int arrayDepth = 0;
        int previousTokenStart = -1;
        int previousTokenEnd = -1;

        try {
            for (int i = 0, len = sqlList.length(); i < len; i++) {
                final char ch = sqlList.charAt(i);

                if (!Character.isWhitespace(ch) && ch != ',') {
                    trailingLineComment = false;
                }

                if (dollarQuoteDelimiter != null) {
                    if (sqlList.startsWith(dollarQuoteDelimiter, i)) {
                        token.append(dollarQuoteDelimiter);
                        i += dollarQuoteDelimiter.length() - 1;
                        dollarQuoteDelimiter = null;
                    } else {
                        token.append(ch);
                    }
                } else if (quote != 0) {
                    token.append(ch);

                    if (ch == '\\' && i + 1 < len) {
                        token.append(sqlList.charAt(++i));
                    } else if (ch == quote) {
                        if (i + 1 < len && sqlList.charAt(i + 1) == quote) {
                            token.append(sqlList.charAt(++i));
                        } else {
                            quote = 0;
                        }
                    }
                } else if (inBracketIdentifier) {
                    token.append(ch);

                    if (ch == ']') {
                        if (i + 1 < len && sqlList.charAt(i + 1) == ']') {
                            token.append(sqlList.charAt(++i));
                        } else {
                            inBracketIdentifier = false;
                            previousTokenStart = i;
                            previousTokenEnd = i + 1;
                        }
                    }
                } else if (startsSqlComment(sqlList, i, commentStyle)) {
                    final int end = skipSqlComment(sqlList, i, commentStyle);

                    if (keepComments) {
                        token.append(sqlList, i, end);
                        trailingLineComment = isLineComment(sqlList, i);
                    } else {
                        // Keep adjacent tokens separate; trimming removes the space at either end of an item.
                        token.append(' ');
                    }

                    i = end - 1;
                } else if (ch == '$') {
                    dollarQuoteDelimiter = findDollarQuoteDelimiter(sqlList, i);

                    if (dollarQuoteDelimiter == null) {
                        token.append(ch);
                    } else {
                        token.append(dollarQuoteDelimiter);
                        i += dollarQuoteDelimiter.length() - 1;
                    }
                } else if (ch == '\'' || ch == '"' || ch == '`') {
                    quote = ch;
                    token.append(ch);
                    previousTokenStart = i;
                    previousTokenEnd = i + 1;
                } else if (ch == '[') {
                    if (arrayDepth > 0 || startsArrayExpression(sqlList, i, previousTokenStart, previousTokenEnd, commentStyle, bracketIdentifiers)) {
                        arrayDepth++;
                    } else {
                        inBracketIdentifier = true;
                    }
                    token.append(ch);
                    previousTokenStart = i;
                    previousTokenEnd = i + 1;
                } else if (ch == ']' && arrayDepth > 0) {
                    arrayDepth--;
                    token.append(ch);
                    previousTokenStart = i;
                    previousTokenEnd = i + 1;
                } else if (ch == '(') {
                    parenthesisDepth++;
                    token.append(ch);
                    previousTokenStart = i;
                    previousTokenEnd = i + 1;
                } else if (ch == ')') {
                    if (parenthesisDepth == 0) {
                        throw new IllegalArgumentException("Unmatched closing parenthesis in SQL: " + insertSql);
                    }

                    parenthesisDepth--;
                    token.append(ch);
                    previousTokenStart = i;
                    previousTokenEnd = i + 1;
                } else if (ch == ',' && parenthesisDepth == 0 && arrayDepth == 0) {
                    addSqlListToken(result, token, insertSql, trailingLineComment);
                    trailingLineComment = false;
                    previousTokenStart = -1;
                    previousTokenEnd = -1;
                } else if (Character.isJavaIdentifierStart(ch)) {
                    previousTokenStart = i;
                    while (i + 1 < len && Character.isJavaIdentifierPart(sqlList.charAt(i + 1))) {
                        i++;
                    }
                    previousTokenEnd = i + 1;
                    token.append(sqlList, previousTokenStart, previousTokenEnd);
                } else {
                    token.append(ch);
                    if (!Character.isWhitespace(ch)) {
                        previousTokenStart = i;
                        previousTokenEnd = i + 1;
                    }
                }
            }

            if (dollarQuoteDelimiter != null || quote != 0 || inBracketIdentifier || parenthesisDepth != 0 || arrayDepth != 0) {
                throw new IllegalArgumentException("Unclosed SQL token in SQL: " + insertSql);
            }

            addSqlListToken(result, token, insertSql, trailingLineComment);
        } finally {
            Objectory.recycle(token);
        }

        return result;
    }

    /**
     * Appends the trimmed content of {@code token} to {@code result}, terminates a trailing line comment when
     * necessary, and clears the buffer.
     *
     * @param result the list collecting the items
     * @param token the accumulated characters of the current item; cleared afterwards
     * @param insertSql the full SQL statement, used only in error messages
     * @param trailingLineComment whether the item ends in a line comment and needs a terminating newline
     * @throws IllegalArgumentException if the token is empty
     */
    private static void addSqlListToken(final List<String> result, final StringBuilder token, final String insertSql, final boolean trailingLineComment)
            throws IllegalArgumentException {
        final String value = token.toString().trim();

        if (value.length() == 0) {
            throw new IllegalArgumentException("Empty item in SQL list: " + insertSql);
        }

        // Trimming the newline after '--' would let that comment swallow the generated WHERE clause.
        result.add(trailingLineComment ? value + '\n' : value);
        token.setLength(0);
    }

    /**
     * Reports how the database folds the letter case of unquoted identifiers.
     *
     * @param conn the connection whose database metadata is inspected
     * @return a positive value if unquoted identifiers are stored in upper case, a negative value if they are stored in
     *         lower case, or {@code 0} if their case is preserved or the database reports neither
     * @throws SQLException if the database metadata cannot be read
     */
    static int getUnquotedIdentifierCase(final Connection conn) throws SQLException {
        final DatabaseMetaData metadata = conn.getMetaData();

        return metadata.storesUpperCaseIdentifiers() ? 1 : (metadata.storesLowerCaseIdentifiers() ? -1 : 0);
    }

    /**
     * Renders the given exact column labels, read from result-set metadata, for generated SQL.
     *
     * @param columnLabelList the column labels to render
     * @param identifierQuote the connection's identifier delimiter, or {@code null} when quoting is disabled or unsupported
     * @param unquotedIdentifierCase positive for upper-case storage, negative for lower-case storage, or zero for no folding
     * @return the rendered column labels
     * @throws IllegalArgumentException if a column label is {@code null}, blank, or cannot retain its identity without quoting.
     */
    private static List<String> renderColumnLabels(final List<String> columnLabelList, final String identifierQuote, final int unquotedIdentifierCase)
            throws IllegalArgumentException {
        return N.map(columnLabelList, it -> renderStoredColumnLabel(it, identifierQuote, unquotedIdentifierCase));
    }

    /**
     * Renders a metadata column's exact spelling under the fixed identifier-quoting policy. With quoting disabled,
     * rejects non-simple names, common reserved names such as {@code USER}, and labels whose case would be folded.
     *
     * @param columnLabel the exact column label from metadata
     * @param identifierQuote the connection's identifier delimiter, or {@code null} when quoting is disabled or unsupported
     * @param unquotedIdentifierCase positive for upper-case storage, negative for lower-case storage, or zero for no folding
     * @return the rendered column label
     * @throws IllegalArgumentException if the label is {@code null}, blank, or cannot be rendered without quoting
     */
    private static String renderStoredColumnLabel(final String columnLabel, final String identifierQuote, final int unquotedIdentifierCase)
            throws IllegalArgumentException {
        return SqlIdentifierUtil.renderStoredIdentifier(columnLabel, identifierQuote, unquotedIdentifierCase);
    }

    /**
     * Renders a column label read from result-set metadata under the fixed identifier-quoting policy. With quoting
     * disabled, a non-simple or common reserved name is rejected. A label whose stored letter case would be folded
     * (for example {@code userId} on H2/Oracle or PostgreSQL) is also rejected because it could resolve to another column.
     *
     * @param columnLabel the column label to render
     * @param dbProductInfo the database product info, used to choose delimiters only if quoting is enabled
     * @param unquotedIdentifierCase the case folding of unquoted identifiers, as returned by {@link #getUnquotedIdentifierCase(Connection)}
     * @return the rendered column label
     * @throws IllegalArgumentException if {@code columnLabel} is {@code null}, blank, or cannot retain its identity without quoting.
     */
    static String renderColumnLabel(final String columnLabel, final ProductInfo dbProductInfo, final int unquotedIdentifierCase)
            throws IllegalArgumentException {
        final boolean caseWouldBeFolded = columnLabel != null && ((unquotedIdentifierCase > 0 && !columnLabel.equals(columnLabel.toUpperCase(Locale.ROOT)))
                || (unquotedIdentifierCase < 0 && !columnLabel.equals(columnLabel.toLowerCase(Locale.ROOT))));

        return SqlIdentifierUtil.checkColumnName(columnLabel, dbProductInfo, caseWouldBeFolded);
    }

    /**
     * Returns the names a column label or its camelCase form is matched against to exclude the column: each supplied
     * name as given and in camelCase.
     *
     * @param excludedColumnNames the caller's excluded column names; may be {@code null}
     * @return the names that exclude a column
     */
    private static Set<String> toExcludedColumnNameSet(final Collection<String> excludedColumnNames) {
        final Set<String> result = new HashSet<>();

        if (excludedColumnNames != null) {
            for (final String excludedColumnName : excludedColumnNames) {
                // Keep the name as given: camelCase conversion is not idempotent, so the camelCase form "posXY" of the
                // column pos_x_y converts again to "posXy" and would no longer match that column.
                result.add(excludedColumnName);
                result.add(Strings.toCamelCase(excludedColumnName));
            }
        }

        return result;
    }

    /**
     * Ensures at least one column is available for the {@code SET} clause of a generated UPDATE statement.
     *
     * @param columnLabelList the columns to be updated
     * @param tableName the table name, used only in the error message
     * @throws IllegalArgumentException if {@code columnLabelList} is {@code null} or empty
     */
    private static void checkUpdateSetColumnLabels(final Collection<String> columnLabelList, final String tableName) throws IllegalArgumentException {
        if (N.isEmpty(columnLabelList)) {
            throw new IllegalArgumentException("No columns available for UPDATE SET clause for table: " + tableName);
        }
    }

    /**
     * Ensures at least one column is available to generate a SQL statement for the table.
     *
     * @param columnLabelList the columns included in the statement
     * @param tableName the table name, used only in the error message
     * @throws IllegalArgumentException if {@code columnLabelList} is {@code null} or empty
     */
    private static void checkColumnLabels(final Collection<String> columnLabelList, final String tableName) throws IllegalArgumentException {
        if (N.isEmpty(columnLabelList)) {
            throw new IllegalArgumentException("No columns available to generate the SQL statement for table: " + tableName + " (all columns were excluded?)");
        }
    }

    /**
     * Ensures every column label maps to a valid and unique named parameter: the camelCase parameter name must
     * be a valid Java identifier that ParsedSql reads as one complete named parameter (so it must not contain {@code $} or another
     * currency symbol),
     * and no two distinct columns may map to the same parameter name.
     *
     * @param columnLabelList the column labels to check
     * @param tableName the table name, used only in error messages
     * @throws IllegalArgumentException if a column maps to an invalid or colliding named parameter
     */
    private static void checkNamedParameterColumnLabels(final Collection<String> columnLabelList, final String tableName) throws IllegalArgumentException {
        final Map<String, String> parameterNameToColumnName = new HashMap<>();

        for (final String columnLabel : columnLabelList) {
            final String parameterName = Strings.toCamelCase(columnLabel);

            if (!Strings.isValidJavaIdentifier(parameterName) || !isParsableNamedParameterName(parameterName)) {
                throw new IllegalArgumentException(
                        "Column '" + columnLabel + "' in table '" + tableName + "' does not map to a valid named parameter: " + parameterName);
            }

            final String previousColumnName = parameterNameToColumnName.putIfAbsent(parameterName, columnLabel);

            if (previousColumnName != null && !previousColumnName.equals(columnLabel)) {
                throw new IllegalArgumentException("Columns '" + previousColumnName + "' and '" + columnLabel + "' in table '" + tableName
                        + "' both map to named parameter ':" + parameterName + "'");
            }
        }
    }

    /**
     * Checks that ParsedSql reads {@code :parameterName} as one complete named parameter. Its parameter names use
     * Unicode (not Java) identifier characters, so a Java-legal name containing {@code $} or another currency symbol
     * would be cut short: {@code :price$usd} parses as {@code :price} followed by the literal text {@code $usd}.
     *
     * @param parameterName the non-empty parameter name, without the leading colon
     * @return {@code true} if every code point is accepted in a ParsedSql named parameter
     */
    private static boolean isParsableNamedParameterName(final String parameterName) {
        for (int i = 0, len = parameterName.length(); i < len;) {
            final int codePoint = parameterName.codePointAt(i);

            if (codePoint != '_' && !(i == 0 ? Character.isUnicodeIdentifierStart(codePoint) : Character.isUnicodeIdentifierPart(codePoint))) {
                return false;
            }

            i += Character.charCount(codePoint);
        }

        return true;
    }

    /**
     * Resolves user-supplied key column names against the table's actual columns. Matching is
     * case-insensitive, with a fallback to comparing camelCase-normalized names; the returned list contains
     * the actual column names without duplicates.
     *
     * @param keyColumnNames the requested key column names; an empty input yields an empty result
     * @param actualColumnNames the actual column names of the table
     * @param tableName the table name, used only in error messages
     * @return the resolved actual key column names
     * @throws IllegalArgumentException if a requested name is {@code null} or blank, matches no column, or matches more than one column
     */
    private static List<String> resolveKeyColumnNames(final Collection<String> keyColumnNames, final List<String> actualColumnNames, final String tableName)
            throws IllegalArgumentException {
        if (N.isEmpty(keyColumnNames)) {
            return N.emptyList();
        }

        final List<String> result = new ArrayList<>(keyColumnNames.size());
        String[] actualCamelCaseNames = null;

        for (final String requestedColumnName : keyColumnNames) {
            N.checkArgNotBlank(requestedColumnName, "An element of 'keyColumnNames' cannot be null or empty or blank");

            String resolvedColumnName = null;

            for (final String actualColumnName : actualColumnNames) {
                if (actualColumnName.equalsIgnoreCase(requestedColumnName)) {
                    if (resolvedColumnName != null && !resolvedColumnName.equals(actualColumnName)) {
                        throw new IllegalArgumentException("Ambiguous key column '" + requestedColumnName + "' for table: " + tableName);
                    }

                    resolvedColumnName = actualColumnName;
                }
            }

            if (resolvedColumnName == null) {
                if (actualCamelCaseNames == null) {
                    actualCamelCaseNames = new String[actualColumnNames.size()];

                    for (int i = 0; i < actualColumnNames.size(); i++) {
                        actualCamelCaseNames[i] = Strings.toCamelCase(actualColumnNames.get(i));
                    }
                }

                final String normalizedRequestedColumnName = Strings.toCamelCase(requestedColumnName);

                for (int i = 0; i < actualColumnNames.size(); i++) {
                    final String actualColumnName = actualColumnNames.get(i);

                    if (normalizedRequestedColumnName.equalsIgnoreCase(actualCamelCaseNames[i])) {
                        if (resolvedColumnName != null && !resolvedColumnName.equals(actualColumnName)) {
                            throw new IllegalArgumentException("Ambiguous key column '" + requestedColumnName + "' for table '" + tableName
                                    + "': it matches both '" + resolvedColumnName + "' and '" + actualColumnName + "'");
                        }

                        resolvedColumnName = actualColumnName;
                    }
                }
            }

            if (resolvedColumnName == null) {
                throw new IllegalArgumentException("Key column '" + requestedColumnName + "' does not exist in table: " + tableName);
            }

            if (!result.contains(resolvedColumnName)) {
                result.add(resolvedColumnName);
            }
        }

        return result;
    }

    /**
     * Validates that an annotation class configured for code generation can actually be emitted: it must be an
     * annotation interface with a canonical name, be publicly accessible, declare a no-arg {@code String} element named
     * {@code suppliedStringMember} when one is supplied, have no other elements without defaults, and be
     * applicable to {@code requiredTarget}.
     *
     * @param annotationClass the annotation class to validate
     * @param suppliedStringMember the name of the {@code String} member the generator supplies, or {@code null} if none
     * @param requiredTarget the element type the annotation must be applicable to
     * @param configName the configuration option name, used only in error messages
     * @throws IllegalArgumentException if the class has no canonical name, is not an annotation interface, is not publicly accessible, requires
     *         unsupported members, lacks the required String member, or does not support the required declaration target
     */
    private static void checkGeneratedAnnotationClass(final Class<? extends Annotation> annotationClass, final String suppliedStringMember,
            final ElementType requiredTarget, final String configName) throws IllegalArgumentException {
        if (annotationClass.getCanonicalName() == null) {
            throw new IllegalArgumentException(configName + " annotation must have a canonical name: " + annotationClass);
        }

        if (!annotationClass.isAnnotation()) {
            throw new IllegalArgumentException(configName + " must be an annotation interface: " + annotationClass.getCanonicalName());
        }

        for (Class<?> enclosingType = annotationClass; enclosingType != null; enclosingType = enclosingType.getEnclosingClass()) {
            if (!Modifier.isPublic(enclosingType.getModifiers())) {
                throw new IllegalArgumentException(
                        configName + " annotation must be publicly accessible from generated source: " + annotationClass.getCanonicalName());
            }
        }

        boolean suppliedMemberFound = suppliedStringMember == null;

        for (final Method member : annotationClass.getDeclaredMethods()) {
            // Only public abstract, non-synthetic methods are elements, as the JDK's annotation parser reads them: a lambda in
            // a constant's initializer compiles to a private static synthetic method of the annotation interface (so may a
            // coverage agent's instrumentation), which has no default value but is not a member the annotation requires.
            if (!Modifier.isPublic(member.getModifiers()) || !Modifier.isAbstract(member.getModifiers()) || member.isSynthetic()) {
                continue;
            }

            if (member.getName().equals(suppliedStringMember)) {
                if (member.getParameterCount() != 0 || member.getReturnType() != String.class) {
                    throw new IllegalArgumentException(
                            configName + " annotation " + annotationClass.getCanonicalName() + " must declare String " + suppliedStringMember + "()");
                }

                suppliedMemberFound = true;
            } else if (member.getDefaultValue() == null) {
                throw new IllegalArgumentException(configName + " annotation " + annotationClass.getCanonicalName() + " has required member '"
                        + member.getName() + "', but generated annotations only supply "
                        + (suppliedStringMember == null ? "no arguments" : "'" + suppliedStringMember + "'"));
            }
        }

        if (!suppliedMemberFound) {
            throw new IllegalArgumentException(
                    configName + " annotation " + annotationClass.getCanonicalName() + " must declare String " + suppliedStringMember + "()");
        }

        final Target target = annotationClass.getAnnotation(Target.class);

        if (target != null) {
            boolean supportedTarget = false;

            for (final ElementType elementType : target.value()) {
                if (elementType == requiredTarget) {
                    supportedTarget = true;
                    break;
                }
            }

            if (!supportedTarget) {
                throw new IllegalArgumentException(configName + " annotation " + annotationClass.getCanonicalName() + " cannot target " + requiredTarget);
            }
        }
    }

    /**
     * Rejects a generated class name that makes the generated source uncompilable: a top-level class can't share its
     * simple name with a single-type import (JLS 7.5.1; e.g. a table named {@code data} derives {@code Data}, which
     * clashes with {@code import lombok.Data;}) or with its nested property-name interface (JLS 8.1).
     *
     * @param className the generated class name, as javac reads it
     * @param lines the lines of the generated source, after unused imports have been pruned; their names are compared as
     *        javac reads them (see {@link #toJavacName(String)})
     * @param generatePropNameTable whether the nested property-name interface {@link #X} is generated
     * @throws IllegalArgumentException if the class name collides with an imported type or the nested interface
     */
    private static void checkGeneratedClassNameCollision(final String className, final String[] lines, final boolean generatePropNameTable)
            throws IllegalArgumentException {
        final String suggestion = ". Configure EntityCodeConfig.className with a different name";

        for (final String line : lines) {
            // WHY toJavacName: a requested import is emitted as supplied, and "com.acme.Us<U+200B>er" imports a type named
            // User (JLS 3.8), which collides with a class User like any other import of that simple name.
            final String trimmedLine = toJavacName(line.trim());

            if (trimmedLine.startsWith("public class ")) {
                break; // imports precede the class declaration.
            }

            if (trimmedLine.startsWith("import ") && !trimmedLine.startsWith("import static ") && trimmedLine.endsWith("." + className + ";")) {
                throw new IllegalArgumentException("Generated class name '" + className + "' collides with the imported type '"
                        + trimmedLine.substring("import ".length(), trimmedLine.length() - 1).trim() + "'" + suggestion);
            }
        }

        if (generatePropNameTable && X.equals(className)) {
            throw new IllegalArgumentException("Generated class name '" + className + "' collides with its nested property-name interface" + suggestion);
        }
    }

    /**
     * Derives the default class name for a generated entity from an entity or table name: after surrounding whitespace and
     * control characters are removed (see {@link #stripSurroundingWhitespaceAndControlChars(String)}), the unqualified
     * identifier is converted to camelCase and capitalized. Names that are not valid qualified SQL identifiers
     * (for example descriptive names used in query-based generation) are converted as-is.
     *
     * @param entityName the entity or table name
     * @return the derived class name
     */
    private static String deriveClassName(final String entityName) {
        // Same normalization as the @Table name and the primary-key lookup in generateEntityClass, so all three name the same table.
        final String strippedEntityName = stripSurroundingWhitespaceAndControlChars(entityName);
        String simpleEntityName = strippedEntityName;

        try {
            final String[] parts = JdbcUtil.splitQualifiedSqlIdentifier(strippedEntityName, cs.entityName);
            simpleEntityName = parts[parts.length - 1];
        } catch (final RuntimeException ignore) {
            // Query-based generation also accepts descriptive entity names that are not SQL identifiers.
            // Preserve the historical conversion for those names and let identifier validation report a
            // clear error when the result cannot be emitted as Java source.
        }

        return Strings.capitalize(Strings.toCamelCase(simpleEntityName));
    }

    /**
     * Configuration class for customizing entity code generation.
     * This class provides extensive options for controlling how entity classes are generated from database tables.
     *
     * <p>Instances can be created with a no-argument constructor, an all-arguments constructor,
     * or the Lombok-generated {@code builder()} method.</p>
     *
     * <p>A sample configuration example:</p>
     * <pre>{@code
     * EntityCodeConfig ecc = EntityCodeConfig.builder()
     *        .className("User")
     *        .packageName("codes.entity")
     *        .srcDir("./samples")
     *        .fieldNameConverter((entityOrTableName, columnName) -> Strings.toCamelCase(columnName))
     *        .fieldTypeConverter((entityOrTableName, fieldName, columnName, columnClassName) ->
     *                "int".equals(columnClassName) ? "Integer" : columnClassName)
     *        .useBoxedTypes(false)
     *        .readOnlyFields(N.asSet("id"))
     *        .nonUpdatableFields(N.asSet("create_time"))
     *        .idAnnotationClass(jakarta.persistence.Id.class)
     *        .columnAnnotationClass(jakarta.persistence.Column.class)
     *        .tableAnnotationClass(jakarta.persistence.Table.class)
     *        .customFieldMappings(N.asList(new EntityCodeConfig.FieldMapping("columnName", "fieldName", java.util.Date.class)))
     *        .fieldTypeAnnotationArguments(N.asList(Tuple.of("fieldName", "name = \"List<String>\"")))
     *        .generateBuilder(true)
     *        .generateCopyMethod(true)
     *        .build();
     * }</pre>
     *
     * @see JdbcCodeGenerationUtil#generateEntityClass(DataSource, String, EntityCodeConfig)
     */
    @Builder
    @Data
    @AllArgsConstructor
    @Accessors(chain = true)
    public static final class EntityCodeConfig {
        /**
         * Creates a configuration with all options unset or initialized to their Java default values.
         */
        public EntityCodeConfig() {
            // Default configuration.
        }

        /**
         * Maps a database column to an optional generated field name and Java field type.
         * A {@code null} field name or type leaves that part to the configured/default converter.
         *
         * @param columnName database column name used to select this mapping, matched case-insensitively against either the column
         *            name or its camelCase form; must not be {@code null} or blank
         * @param fieldName generated Java field name, or {@code null} to use the field-name converter
         * @param fieldType generated Java field type, or {@code null} to use the field-type converter; when non-{@code null},
         *            must not be {@code void.class}, must have a canonical name (a local or anonymous class, or an array of one, has
         *            none), and, when the mapping is applied to a generated field, must be accessible from the configured package: the
         *            type (for an array, its component type) and every type enclosing it must be public, or not private and in that
         *            package (so a protected or package-private nested type of that package is accepted, but not one nested in a
         *            private type), and a type in the unnamed package is accepted only when the entity is generated into the unnamed
         *            package too (it can't be imported or named from a named package); primitive types are always accepted
         */
        public record FieldMapping(String columnName, String fieldName, Class<?> fieldType) {
            /**
             * Rejects a mapping that can never select a column or emit valid Java source, so the mistake surfaces at the
             * construction site instead of later during code generation.
             *
             * @throws IllegalArgumentException if {@code columnName} is {@code null} or blank, or if {@code fieldType} is
             *         {@code void.class} or lacks a canonical name (whether the type is accessible from the generated
             *         entity, which a type in the unnamed package is only for an entity generated into the unnamed package, is
             *         checked against the configured package when the mapping is applied to a generated field, and reported by
             *         the {@code generateEntityClass} methods)
             */
            public FieldMapping(final String columnName, final String fieldName, final Class<?> fieldType) {
                N.checkArgNotBlank(columnName, cs.columnName);
                checkCustomFieldType(fieldType, null);
                this.columnName = columnName;
                this.fieldName = fieldName;
                this.fieldType = fieldType;
            }
        }

        /**
         * The source directory where the generated entity class file will be saved.
         * If specified, the generated class will be written to this directory following the package structure.
         * A {@code null} or empty value writes no file; a non-empty but blank value (only whitespace) is rejected with
         * {@code IllegalArgumentException} before anything is generated.
         * Example: "./src/main/java"
         */
        private String srcDir;

        /**
         * The package name for the generated entity class.
         * Example: "com.example.entity"
         */
        private String packageName;

        /**
         * The class name for the generated entity.
         * If not specified, it is derived by camel-case conversion from the final component of the
         * entity/table name (for example, {@code catalog.schema.user_account} becomes {@code UserAccount}).
         *
         * <p>The name is checked, emitted and used for the source file name as javac reads it: identifier-ignorable
         * characters (such as a zero-width space) are no part of it. It must be a valid Java type name and is rejected
         * with {@code IllegalArgumentException} when the generated source could not compile because of it: the names
         * {@code java} and {@code lombok} (which would obscure those top-level packages inside the class), a name that
         * collides with an imported type (for example {@code Data}, {@code Builder} with {@link #generateBuilder}, or a
         * type of {@link #classNamesToImport}), that shadows a {@code java.lang} type a generated field refers to, or that
         * obscures the package of a qualified type or annotation name (a lower-case name such as {@code com}). For the
         * last, the generated field types and the annotations the generator emits are checked, and, as a best effort, the
         * types of the fields recognized in {@link #additionalClassBodySource} and the annotations of its top-level fields
         * (a qualified name elsewhere in that body, such as inside a method, is not checked). A class may have the simple
         * name of a built-in type whose import it does not need (a table {@code enum_type} gives the class
         * {@code EnumType}): the generator then emits its own uses of that type ({@code EnumType}, {@code NamingPolicy},
         * {@code ReadOnly}, {@code NonUpdatable}, {@code Type}, {@code JsonXmlConfig}, and the selected {@code Table},
         * {@code Column} and {@code Id} annotations) fully qualified, and inside the class the simple name means the
         * class itself.</p>
         */
        private String className;

        /**
         * Function to convert database column names to Java field names.
         * First parameter is entity/table name (without surrounding whitespace or control characters), second is column name.
         * Default implementation converts column names to camelCase.
         * Example: (tableName, columnName) -> Strings.toCamelCase(columnName)
         *
         * <p>A generated field must not be named {@code java} when the entity has a {@code float}, {@code double} or array
         * field (generated, unless its name begins with {@code $}, as Lombok leaves such a field out of {@code equals},
         * {@code hashCode} and {@code toString}; or a plain top-level field of {@link #additionalClassBodySource}): such a
         * field name obscures
         * the top-level package {@code java} in the {@code equals}/{@code hashCode}/{@code toString} code Lombok generates
         * for those fields ({@code java.lang.Double.compare(...)}, {@code java.util.Arrays.equals(...)}), so the source
         * would not compile, and generation fails with {@code IllegalArgumentException}. Without such a field the name is
         * accepted. See {@link #additionalClassBodySource} for the other field names Lombok can't generate code for.</p>
         */
        private BiFunction<String, String, String> fieldNameConverter;

        /**
         * Function to convert database column types to Java field types.
         * Parameters: entity/table name (without surrounding whitespace or control characters), field name, column name, and the resolved
         * column class name.
         * The class name is already normalized before the converter runs: the {@code java.lang.} prefix is
         * stripped and boxed primitive types are reduced to primitives (for example {@code java.lang.Integer}
         * arrives as {@code int} and {@code oracle.sql.TIMESTAMP} as {@code java.sql.Timestamp}).
         * Example: (entity, field, column, className) -> "int".equals(className) ? "Integer" : className
         */
        private QuadFunction<String, String, String, String, String> fieldTypeConverter;

        /**
         * List of custom field mappings.
         * Allows overriding default field names and types for specific columns.
         * A {@code null} list supplies no overrides; {@code null} elements are rejected when generation starts.
         * A mapping that selects no generated column (another table's column, or an excluded one) is ignored, so one list
         * can be shared by the configurations of many tables.
         */
        private List<FieldMapping> customFieldMappings;

        /**
         * List of field-type annotation arguments.
         * Each tuple contains: (field or database-column name, {@code @Type} annotation argument expression).
         * The name selects a column when it equals the generated field name, or else the column name, exactly (case-sensitively);
         * otherwise it falls back to a case-insensitive match against the column name, the last matching tuple winning. The
         * fallback is skipped for a name that exactly names a column of the result or a generated field.
         * The second element is emitted verbatim as the argument to {@code @Type(...)}, so it must be
         * a valid annotation argument — {@code @Type} declares the type-name member as {@code String name()}
         * ({@code value()} is a deprecated alias), so use the explicit attribute form: e.g.,
         * {@code Tuple.of("tags", "name = \"List<String>\"")} produces {@code @Type(name = "List<String>")}.
         * Used to generate {@code @Type} annotations for fields whose database types
         * require explicit type mapping.
         * A {@code null} list supplies no annotations; a {@code null} element, a {@code null} or blank name, or a {@code null}
         * argument expression is rejected with {@code IllegalArgumentException} when generation starts.
         */
        private List<Tuple2<String, String>> fieldTypeAnnotationArguments;

        /**
         * Whether to use boxed types (Integer, Long, etc.) instead of primitives (int, long, etc.).
         * Default is {@code false} (uses primitives where possible).
         *
         * <p>Column nullability reported by the database is NOT consulted: with the default
         * {@code false}, a nullable numeric/boolean column still maps to a primitive field, so a SQL
         * {@code NULL} materializes as {@code 0}/{@code false} when the entity is loaded. Set this to
         * {@code true} when distinguishing {@code NULL} from the primitive default matters.</p>
         */
        private boolean useBoxedTypes;

        /**
         * Whether to map {@link BigInteger} columns to {@code long} type.
         * Default is {@code false}.
         */
        private boolean mapBigIntegerToLong;

        /**
         * Whether to map {@link BigDecimal} columns to {@code double} type.
         * Default is {@code false}.
         */
        private boolean mapBigDecimalToDouble;

        /**
         * Collection of field names or database-column names that should be annotated with {@code @ReadOnly}.
         * Read-only fields cannot be updated or inserted. A field cannot be both read-only and non-updatable.
         * A name selects a column when it equals the generated field name or the column name exactly (case-sensitively);
         * otherwise it falls back to a case-insensitive match against the column name, selecting every column it matches (so {@code "USER_ID"} selects column
         * {@code user_id}, for H2 upper-case or PostgreSQL lower-case metadata). The fallback is skipped for a name that exactly
         * names a column of the result or a generated field: such a name selects only that column/field, so {@code "fullName"}
         * (the field of column {@code full_name}) doesn't also select a column {@code FULLNAME}. Field names are matched only exactly.
         * A name that is the field name of one column and the name of another column selects only the first of them.
         */
        private Collection<String> readOnlyFields;

        /**
         * Collection of field names or database-column names that should be annotated with {@code @NonUpdatable}.
         * Non-updatable fields can be inserted but cannot be updated. A field cannot be both read-only and non-updatable.
         * A name selects a column when it equals the generated field name or the column name exactly (case-sensitively);
         * otherwise it falls back to a case-insensitive match against the column name, selecting every column it matches (so {@code "USER_ID"} selects column
         * {@code user_id}, for H2 upper-case or PostgreSQL lower-case metadata). The fallback is skipped for a name that exactly
         * names a column of the result or a generated field: such a name selects only that column/field, so {@code "fullName"}
         * (the field of column {@code full_name}) doesn't also select a column {@code FULLNAME}. Field names are matched only exactly.
         * A name that is the field name of one column and the name of another column selects only the first of them.
         */
        private Collection<String> nonUpdatableFields;

        /**
         * Collection of field names or database-column names that should be annotated with {@code @Id}.
         * These fields represent the primary key columns of the table.
         * A name selects a column when it equals the generated field name or the column name exactly (case-sensitively);
         * otherwise it falls back to a case-insensitive match against the column name, selecting every column it matches (so {@code "USER_ID"} selects column
         * {@code user_id}, for H2 upper-case or PostgreSQL lower-case metadata). The fallback is skipped for a name that exactly
         * names a column of the result or a generated field: such a name selects only that column/field, so {@code "fullName"}
         * (the field of column {@code full_name}) doesn't also select a column {@code FULLNAME}. Field names are matched only exactly.
         * A name that is the field name of one column and the name of another column selects only the first of them.
         * If no configured name matches a generated field/column, primary keys are auto-detected from database metadata
         * when the entity or table name names an existing table (otherwise no {@code @Id} field is generated).
         * For unqualified table names, the result columns' originating catalog and schema are used
         * when available, falling back to the connection's current catalog and schema. An explicit
         * catalog or schema takes precedence.
         */
        private Collection<String> idFields;

        /**
         * Collection of field names or database-column names to exclude from the generated entity class.
         * Fields in this collection will not appear in the generated code.
         * A name selects a column when it equals the generated field name or the column name exactly (case-sensitively);
         * otherwise it falls back to a case-insensitive match against the column name, selecting every column it matches (so {@code "USER_ID"} selects column
         * {@code user_id}, for H2 upper-case or PostgreSQL lower-case metadata). The fallback is skipped for a name that exactly
         * names a column of the result or the field name of any of its columns (excluded or not): such a name selects only that column/field, so {@code "fullName"}
         * (the field of column {@code full_name}) doesn't also select a column {@code FULLNAME}. Field names are matched only exactly.
         */
        private Collection<String> excludedFields;

        /**
         * Additional source code to append to the generated entity class body.
         * Each field declaration should follow standard Java syntax (e.g., {@code "private List<String> tags;"}).
         * The supplied source is appended unchanged. Field recognition for imports and {@code copy()} is
         * best effort: it handles complete declarations on one physical line beginning with
         * {@code private}, {@code protected}, or {@code public}. Comments are ignored during recognition: line
         * comments ({@code //...}), and block and javadoc comments (<code>/* ... *&#47;</code>), also inside a declaration
         * (<code>"private int /* note *&#47; count;"</code>) and when they span lines; a declaration that follows the end of a
         * multiline comment on the same line is recognized. Within recognized multi-variable declarations (e.g.,
         * {@code "private int width, height;"}), each variable receives its own {@code copy()} assignment when that method
         * is generated; {@code static}/{@code final} fields are skipped. Package-private, multiline, and annotated source
         * is not guaranteed to receive inferred imports or copy assignments. Source in text blocks is ignored; a declaration
         * that follows, on the text block's closing line, the {@code ;} ending the text block's statement is recognized
         * (<code>"""; private List&lt;String&gt; tags;</code>), also when that statement lies in an anonymous class or lambda
         * body or an array initializer closed before the declaration (<code>"""}; private List&lt;String&gt; tags;</code>).
         * The members of a nested type, method, initializer, or anonymous class body receive imports but no {@code copy()}
         * assignment. Unicode escapes are translated before recognition, as javac translates them before lexing (an escaped
         * quote delimits a string literal, and an escaped name is recognized by the name it denotes).
         *
         * <p>When no database fields are generated, {@code @AllArgsConstructor} is omitted only if the
         * additional body is blank or consists entirely of recognized static or initialized final fields
         * without annotations or other unrecognized content (comments and the content of string and character literals
         * don't count as such content; an initializer may be a text block, whose content is ignored). Arbitrary
         * additional source retains the annotation.</p>
         *
         * <p>Lombok's {@code @Data} and {@code @Builder} also generate accessors for the top-level fields of this body. As a
         * best effort, generation rejects, with {@code IllegalArgumentException}, a plain top-level field (non-{@code static},
         * with or without an access modifier, on one line or several, and carrying no Lombok annotation that may change its
         * accessor or builder method names) for which Lombok certainly generates a method colliding with a
         * {@code java.lang.Object} method, so that the source would not compile. Array dimensions after the name belong to
         * the type ({@code long wait[]} is a {@code long[]} field), annotations count wherever the lines break, and Unicode
         * escapes are read as javac reads them. Only these collisions are checked:</p>
         * <ul>
         * <li>a field named {@code Class} of a type other than {@code boolean} (also {@code boolean Class[]}, and also a
         * {@code final} or initialized one), for its getter {@code getClass()}, unless the body declares a method named
         * {@code getClass} ignoring case that can be called without arguments, having no parameter or a single varargs
         * parameter, a receiver parameter ({@code Type this}) not counting (Lombok then generates no getter; this also
         * exempts a generated field named {@code Class}). A method of that name requiring an argument, such as
         * {@code getClass(int)}, exempts neither, nor does one annotated {@code @lombok.experimental.Tolerate}, which Lombok
         * ignores (written qualified, or as {@code @Tolerate} when {@link #classNamesToImport} imports
         * {@code lombok.experimental.Tolerate} and nothing else named {@code Tolerate} is imported or declared);</li>
         * <li>when {@link #generateBuilder} is enabled, a {@code long} field named {@code wait} ({@code Builder.wait(long)})
         * or an {@code Object} field named {@code equals} ({@code Builder.equals(Object)}), unless it is an initialized
         * {@code final} field, which Lombok leaves out of the builder. A field is not checked when the body declares the
         * builder class ({@code static class <className>Builder}) itself with a method of exactly the field's name, whatever
         * its parameters, that is not annotated with Lombok's {@code @Tolerate}, or with a field of exactly the field's
         * name and another type than the colliding parameter type ({@code long} for {@code wait}, {@code Object} for
         * {@code equals}). Lombok completes that class: its own methods replace the builder methods of their names, and a
         * builder method takes its parameter type from the builder class's field of its name ({@code Long wait;} there
         * gives {@code wait(Long)}, which only overloads {@code Object.wait(long)}). This also exempts a generated field
         * named {@code wait} or {@code equals}. A builder class declaring neither (an empty one, one with only methods and
         * fields of other names, or one declaring the field as {@code long wait;} or {@code Object equals;}) exempts
         * nothing. Neither field is checked when the builder class is declared more than once, or is not empty and is
         * declared in a form the check does not interpret: with annotations, type parameters, a superclass or interfaces,
         * with nested types, with a field declaration that can't be parsed, or not as a {@code static} class. And {@code equals}
         * written with the simple type name {@code Object} is not checked when the generated class or a type the body
         * declares is named {@code Object}, or {@link #classNamesToImport} imports one other than {@code java.lang.Object}
         * (the builder method then overloads {@code equals(java.lang.Object)}). A generated {@code java.lang.Object} field
         * named {@code equals} is always checked: it is emitted as {@code java.lang.Object} when such a type shadows
         * {@code Object} (see below), and a generated class named {@code Object} is rejected for shadowing it.</li>
         * </ul>
         *
         * <p>A generated field of a {@code java.lang} type (such as {@code String}, {@code Integer} or {@code Object}) is
         * emitted with its qualified name when a type this body declares at its top level, or a type that
         * {@link #classNamesToImport} imports, has the same simple name, so that the field keeps the column's type; otherwise
         * it is emitted by its simple name. This also applies to a {@link #customFieldMappings} type, to a type that
         * {@link #fieldTypeConverter} returns, and to the {@code String} constants of the property-name interface. In a
         * converter's result every simple name of a {@code java.lang} type that is used as a type name is read as that
         * type, like the names the converter receives: the leading name, array element types, type arguments and bounds
         * ({@code List<String>} becomes {@code List<java.lang.String>}) and a name after an annotation. A type argument's
         * {@code List<@A String>} becomes {@code List<java.lang.@A String>}. An annotation before the field type itself is
         * placed by its {@code @Target}: {@code @A String} becomes {@code java.lang.@A String} when {@code A} is applicable
         * to {@code TYPE_USE} but not to {@code FIELD} (such an annotation can't precede a qualified name), and
         * {@code @A java.lang.String} otherwise (as for {@code @NonNull String}); with several annotations each is placed
         * by its own target, keeping their order otherwise. For this the annotation class is loaded, by its qualified name
         * as returned or, for a simple name, by the class of that simple name listed in {@link #classNamesToImport}, using
         * the thread context class loader or the loader of this library. For an annotation interface this body declares
         * at its top level (returned as {@code @A} or {@code @<className>.A}) the {@code @Target} written on that
         * declaration is read instead, when it is {@code @java.lang.annotation.Target} (or {@code @Target} with that
         * class listed in {@link #classNamesToImport}) of constants written
         * {@code java.lang.annotation.ElementType.TYPE_USE}, {@code ElementType.TYPE_USE} (that class listed in
         * {@link #classNamesToImport}) or {@code TYPE_USE} (statically imported through {@link #classNamesToImport}).
         * An annotation whose target can't be determined that way (not on the class path, imported on demand or from
         * the entity's package, or declared in this body with a {@code @Target} written otherwise or whose names this
         * body or another import may redefine) is kept in front
         * of the qualifier, which does not compile if it is applicable to {@code TYPE_USE} only; the converter can then
         * return {@code java.lang.@A String} itself. Names that are already qualified ({@code com.acme.String},
         * {@code java.lang.@A String}) and annotations (their names and arguments) are emitted as returned, except that the
         * redundant prefix of a plain {@code java.lang.String} is removed where that name is not shadowed; to use the
         * shadowing type, return its qualified name.</p>
         *
         * <p>A field carrying a Lombok annotation that may change its accessor or builder method names, such as
         * {@code @Getter}, {@code @Setter}, {@code @Accessors}, {@code @Singular}, {@code @Builder.Default} or any
         * {@code lombok.}-qualified annotation, is not checked (Lombok's {@code @NonNull},
         * {@code @EqualsAndHashCode.Exclude}/{@code Include} and {@code @ToString.Exclude}/{@code Include}, which don't
         * change them, and non-Lombok annotations don't exempt a field). Nor is anything else checked, such as fluent or
         * prefixed accessors, and neither are the members after a parenthesis, brace or comment left open until the end of
         * the body. A {@code lombok.config} file is not taken into account. So a body accepted here may still produce source
         * that does not compile. The names of the body's fields, methods and types are compared as javac reads them:
         * identifier-ignorable characters (such as a zero-width space, written as it is or as a Unicode escape) are no
         * part of a name.</p>
         *
         * <p>A top-level field of this body named {@code java} (also a {@code static} one) is rejected like a generated
         * field of that name (see {@link #fieldNameConverter}) when the entity has a {@code float}, {@code double} or array
         * field: it obscures the top-level package {@code java} in the code Lombok generates for those fields. As a best
         * effort again, a field of this body counts as such a field only when it is a plain one (not {@code static}, not
         * named with a leading {@code $}, carrying no Lombok annotation; a {@code transient} one only as an array field),
         * and not for the methods this body declares itself: a method {@code equals} that can be called with one argument
         * or {@code hashCode} that can be called without arguments keeps Lombok from generating {@code equals} and
         * {@code hashCode}, and a {@code toString} that can be called without arguments from generating that method (a
         * varargs parameter takes any number of arguments; a method annotated with Lombok's {@code @Tolerate}, written as
         * described for {@code getClass} above, doesn't count, nor does {@code canEqual} or a method of these names with other
         * parameters, such as {@code static boolean equals(Object a, Object b)}). A type this body declares at its top level
         * ({@code static class java { }}) must not be named {@code java} at all: like a class named {@code java} it obscures
         * that package throughout the class body, where Lombok annotates the methods it generates with
         * {@code @java.lang.SuppressWarnings}, so it is rejected with {@code IllegalArgumentException}.</p>
         *
         * <p>Imports are auto-added only for generic {@code java.util} types used by these fields
         * (e.g. {@code List}, {@code Map}); any other type (such as {@code java.time.LocalDate} or a
         * custom class) must be listed in {@link #classNamesToImport} or referenced by its fully
         * qualified name, otherwise the generated source will not compile. The imports of the built-in types in the
         * default template are kept only for the uses the generator detects: {@code Table} and {@code Column} of the
         * selected built-in annotation family always; {@code Id} of that family only when a generated field is annotated
         * with it; {@code ReadOnly}, {@code NonUpdatable}, {@code JoinedBy}, {@code Type} and {@code JsonXmlConfig} when
         * the generated class, including this body, uses the simple name as an annotation ({@code @JoinedBy(...)}); and
         * {@code NamingPolicy} and {@code EnumType} when it refers to the simple name at all. For any other use in this
         * body (for example {@code @Id} in an entity without a generated id field, or {@code Type.Scope} as a field type),
         * include the class, such as {@code com.landawn.abacus.annotation.Id}, in {@code classNamesToImport}, even if that
         * import appears in the default template.</p>
         *
         * <p>A type this body declares at its top level with the simple name of a built-in field annotation
         * ({@code Id}, {@code Column}, {@code ReadOnly}, {@code NonUpdatable} or {@code Type}; for example a nested
         * composite-key class {@code Id} or an {@code enum Type}) shadows that annotation inside the class body, so the
         * generator emits the annotations of the generated fields fully qualified
         * ({@code @com.landawn.abacus.annotation.Id}) and leaves the import out; in this body the simple name then means
         * the declared type. The class-level annotations ({@code @Table}, {@code @JsonXmlConfig} and Lombok's) are not
         * affected by the types this body declares.</p>
         */
        private String additionalClassBodySource;

        /**
         * List of fully qualified class names to add as import statements in the generated entity class.
         * Requested imports are retained when custom annotations are emitted fully qualified. A requested import of a
         * {@code Table}, {@code Column} or {@code Id} annotation of another built-in family (Abacus, {@code jakarta.persistence}
         * or {@code javax.persistence}) than the selected built-in annotation is removed, since the selected one is emitted by
         * the same simple name; use a fully qualified name in the additional body in that case. A requested import of any other
         * type with the simple name of a built-in type the generator emits or imports ({@code Table}, {@code Column}, {@code Id},
         * {@code ReadOnly}, {@code NonUpdatable}, {@code JoinedBy}, {@code Type}, {@code JsonXmlConfig}, {@code NamingPolicy},
         * {@code EnumType}, and the Lombok {@code Builder}, {@code Data}, {@code NoArgsConstructor}, {@code AllArgsConstructor}
         * and {@code Accessors}; for example {@code org.hibernate.annotations.Table} or {@code java.util.Locale.Builder}) is
         * kept and owns the simple name: the generator then emits its own uses of the built-in type fully qualified, and
         * rejects a class name that obscures their leading package segment (for example {@code com}). Do not request two
         * imports with the same simple name (for example both {@code com.landawn.abacus.annotation.Table} and
         * {@code jakarta.persistence.Table}): the generator does not reconcile them, and the generated source would not
         * compile. The imports are emitted as supplied and compared as javac reads them: identifier-ignorable characters
         * (such as a zero-width space) are no part of their names, so {@code com.acme.String} spelled with one imports a
         * type named {@code String} all the same.
         * Example: {@code Arrays.asList("java.time.LocalDate", "com.example.MyType")}
         */
        private List<String> classNamesToImport;

        /**
         * The annotation class to use for the {@code @Table} annotation on the generated entity.
         * Default is {@link com.landawn.abacus.annotation.Table}.
         * It can be set to {@code jakarta.persistence.Table}, {@code javax.persistence.Table}, or a publicly accessible custom
         * type-targeted annotation whose only required argument is {@code String name()}.
         */
        private Class<? extends Annotation> tableAnnotationClass;

        /**
         * The annotation class to use for the {@code @Column} annotation on generated fields.
         * Default is {@link com.landawn.abacus.annotation.Column}.
         * It can be set to {@code jakarta.persistence.Column}, {@code javax.persistence.Column}, or a publicly accessible custom
         * field-targeted annotation whose only required argument is {@code String name()}.
         */
        private Class<? extends Annotation> columnAnnotationClass;

        /**
         * The annotation class to use for the {@code @Id} annotation on primary key fields.
         * Default is {@link com.landawn.abacus.annotation.Id}.
         * It can be set to {@code jakarta.persistence.Id}, {@code javax.persistence.Id}, or a publicly accessible custom
         * field-targeted marker annotation with no required arguments.
         */
        private Class<? extends Annotation> idAnnotationClass;

        /**
         * Whether to generate Lombok {@code @Accessors(chain = true)} annotation on the entity class.
         * When {@code true}, setter methods return {@code this} for method chaining.
         * Default is {@code false}.
         */
        private boolean generateChainAccessors;

        /**
         * Whether to generate Lombok {@code @Builder} annotation on the entity class.
         * Default is {@code false}.
         */
        private boolean generateBuilder;

        /**
         * Whether to generate a {@code copy()} method in the entity class.
         * The copy method creates a shallow copy of the entity with all field values copied.
         * Default is {@code false}.
         */
        private boolean generateCopyMethod;

        /**
         * Whether to generate an inner interface containing property-name constants.
         * The interface is named {@code x} (see {@link JdbcCodeGenerationUtil#X}) and contains
         * {@code String} constants for each field name, providing compile-time-safe field-name references.
         * Default is {@code false}.
         */
        private boolean generatePropNameTable;

        //    /**
        //     * Reserved configuration flag intended to extend the field-name table class name with additional context.
        //     * Currently unused by the generator; retained for binary compatibility and future extension.
        //     * Default is {@code false}.
        //     */
        //    private boolean extendFieldNameTableClassName;
        // private String fieldNameTableClassName; // Always be "NT";

        // private List<Tuple2<String, String>> customizedJsonFields;

        /**
         * Configuration for JSON and XML serialization/deserialization annotations.
         * When set, a {@code @JsonXmlConfig} annotation is generated on the entity class
         * with the specified settings for naming policy, date format, etc.
         * This feature is marked as {@code @Beta} and may change in future releases.
         */
        @Beta
        private JsonXmlConfig jsonXmlConfig;

        /**
         * Configuration for JSON and XML serialization/deserialization settings.
         *
         * <p>This class allows customization of how entity fields are serialized to
         * and deserialized from JSON and XML formats. It includes settings for naming
         * conventions, field filtering, date/time formatting, and enum handling.</p>
         *
         * <p>This feature is experimental and may be subject to changes
         * in future releases.</p>
         */
        @Builder
        @Data
        @AllArgsConstructor
        @Accessors(chain = true)
        public static final class JsonXmlConfig {
            /**
             * The naming policy for JSON/XML serialization (e.g., {@code CAMEL_CASE}, {@code SNAKE_CASE}, {@code SCREAMING_SNAKE_CASE}).
             * Controls how Java field names are converted to JSON/XML property names.
             */
            private NamingPolicy namingPolicy;

            /**
             * Comma-separated list of field names to ignore during JSON/XML serialization.
             * Example: {@code "password, secretKey, internalId"}
             */
            private String ignoredFields;

            /**
             * The date format pattern used for serializing date/time fields.
             * Example: {@code "yyyy-MM-dd HH:mm:ss"}
             */
            private String dateFormat;

            /**
             * The time zone ID used for date/time formatting.
             * Example: {@code "UTC"}, {@code "America/New_York"}
             */
            private String timeZone;

            /**
             * The number format pattern used for serializing numeric fields.
             * Example: {@code "#,##0.00"}
             */
            private String numberFormat;

            /**
             * The enum serialization strategy.
             * Controls whether enums are serialized by name, ordinal or code (see {@link EnumType}).
             */
            private EnumType enumerated;

            /**
             * Constructs a new JsonXmlConfig instance with default values.
             */
            public JsonXmlConfig() {
            }
        }
    }
}
