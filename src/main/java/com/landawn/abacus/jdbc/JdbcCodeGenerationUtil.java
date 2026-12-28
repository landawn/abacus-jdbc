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
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Predicate;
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
import com.landawn.abacus.util.IOUtil;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.Objectory;
import com.landawn.abacus.util.Splitter;
import com.landawn.abacus.util.Strings;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.function.QuadFunction;
import com.landawn.abacus.util.function.TriFunction;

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
 * <p>While quoting is disabled, the SQL generators skip identifier-quote lookups. They use column and
 * identifier-case metadata to validate names. They may also check the database product to decide whether a
 * metadata query needs a savepoint and whether its column names are folded. INSERT-to-UPDATE conversion reads the product to select the SQL dialect.</p>
 *
 * <p>SQL generators capture exclusions and update keys before opening a connection or reading metadata.
 * Keep these collections stable during that step. A mismatch between the reported size and the number of
 * names read causes an {@link IllegalArgumentException}. Key predicates follow request order, with repeated
 * keys emitted once. With no keys and a blank or absent {@code whereClause}, the UPDATE applies to every row.</p>
 *
 * <p>SQL-generation examples assume PostgreSQL with lower-case column names unless another database is specified.</p>
 *
 * <p>Use {@link EntityCodeConfig} to customize field names, type mappings, annotations and additional
 * class members. The generator captures the settings before it calls JDBC or invokes a converter.
 * A change made from a converter applies to the next generation. The converter objects themselves
 * are shared.</p>
 *
 * <p>For a query, a column alias determines the generated field and {@code @Column} name.
 * Automatic {@code @Id} detection uses the underlying column and table when the driver identifies them.
 * If any result column identifies a table, columns without a table are treated as expressions and
 * excluded from key detection. Without a physical column name, a case-insensitive label match is
 * used only for a unique key name with no exact label in the result. When the driver reports no tables,
 * even a constant aliased as a key can appear to be that key. Set {@code idFields} explicitly for ambiguous projections. A class
 * generated from aliases may require different column mappings for writes to the underlying table.</p>
 *
 * <p>Entity generation can fall back to executing a query if the prepared statement
 * cannot describe its columns. After execution, entity and SQL generation require
 * a result set with column metadata. If either is missing, they throw
 * {@link UncheckedSQLException}. A driver that reports zero columns has supplied
 * metadata and the usual column validation applies.</p>
 *
 * <p><b>Source that would not be valid:</b> every {@code generateEntityClass(...)} and
 * {@code generateEntityClassByQuery(...)} overload throws {@link IllegalArgumentException} when the configuration or the
 * column metadata cannot produce valid Java source, in particular when:</p>
 * <ul>
 * <li>the class name or a field name is not a valid Java name, or collides with another generated, declared or imported
 * name;</li>
 * <li>the label of a column (its name, if the label is {@code null} or empty) is {@code null} or blank, or has leading or
 * trailing whitespace while the abacus or JPA ({@code javax}/{@code jakarta.persistence}) {@code @Column} annotation, which
 * rejects such a name, is emitted;</li>
 * <li>a configured annotation class is unusable, or a field is both read-only and non-updatable;</li>
 * <li>{@code customFieldMappings} or {@code fieldTypeAnnotationArguments} contains a {@code null} element, or an annotation
 * argument has a {@code null} or blank target name or a {@code null} value;</li>
 * <li>the type of a {@code customFieldMappings} entry applied to a generated column is not accessible from
 * {@code packageName};</li>
 * <li>{@code className} obscures the package of a qualified type or annotation name, such as a class {@code com} with a
 * field of type {@code com.acme.Money} (the additional class body is checked as a best effort, see
 * {@code EntityCodeConfig.className}), or a type the additional class body declares at its top level does so for a
 * generated field or annotation (a field type that {@code fieldTypeConverter} returns can still name a type nested in such a
 * type, such as {@code address.Kind});</li>
 * <li>the additional class body declares a type named {@code java} at its top level or, as far as the generator recognizes
 * it, a malformed field; or a field makes Lombok generate code that does not compile, such as {@code getClass()} for a
 * field {@code Class} (a best effort, see {@code EntityCodeConfig.fieldNameConverter} and
 * {@code EntityCodeConfig.additionalClassBodySource});</li>
 * <li>{@code srcDir} is non-empty but blank.</li>
 * </ul>
 *
 * <p><b>Exceptions thrown by the {@code generate*Sql(...)} family:</b> in addition to the
 * {@link UncheckedSQLException} these methods may throw on a database-access error, every {@code generateSelectSql} /
 * {@code generateInsertSql} / {@code generateNamedInsertSql} / {@code generateUpdateSql} /
 * {@code generateNamedUpdateSql} overload throws {@link IllegalArgumentException} when the supplied
 * {@code ds}/{@code conn} is {@code null}, when a supplied {@code ds} returns a {@code null} connection, or when a supplied
 * {@code tableName} (or {@code keyColumnName}) is {@code null}/blank; every overload additionally
 * throws {@link IllegalArgumentException} when no columns remain to build the statement, whether
 * because the table itself reports none or because all of them were excluded, or when an identifier cannot be rendered
 * under the disabled-quoting policy described above.</p>
 *
 * <p>When generating SQL or an entity class from a table name in an open transaction on a PostgreSQL-compatible
 * or unidentified database, the generator attempts to place a savepoint before its column query. If generation
 * fails, it rolls back to the savepoint and propagates the failure. If the driver cannot create or roll back to
 * the savepoint, the transaction may remain aborted. The {@code generateEntityClassByQuery(...)} overloads run the
 * supplied query without a savepoint.</p>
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
     * The inner-type name {@code "s"}, the same as {@link CodeGenerationUtil#S}. This generator does not use it: it emits
     * only {@link #X}.
     */
    public static final String S = "s";

    /**
     * The inner-type name {@code "sf"}, the same as {@link CodeGenerationUtil#SF}. This generator does not use it: it emits
     * only {@link #X}.
     */
    public static final String SF = "sf";

    /**
     * Name of the inner interface of a generated entity class that declares a {@code String} constant for each field
     * (property) name. It is generated only when {@code EntityCodeConfig.generatePropNameTable} is enabled.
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

    /** The identifier {@code Tolerate}, as a whole token: a method mentioning it may carry Lombok's {@code @Tolerate}. */
    private static final Pattern JAVA_TOLERATE_NAME_PATTERN = Pattern.compile("(?<!\\p{javaJavaIdentifierPart})Tolerate(?!\\p{javaJavaIdentifierPart})");

    // The keyword "this" as a token of a parameter list: a receiver parameter.
    private static final Pattern JAVA_RECEIVER_PARAMETER_PATTERN = Pattern.compile("(?<!\\p{javaJavaIdentifierPart})this(?!\\p{javaJavaIdentifierPart})");

    private static final Splitter COMMA_TRIM_OMIT_SPLITTER = Splitter.with(",").trimResults().omitEmptyStrings();

    // Built-in types the generator itself emits by simple name (unless that simple name means another type where it is
    // emitted, see simpleNameUnlessTaken); their imports are emitted only when used or explicitly requested.
    private static final String JOINED_BY_CLASS_NAME = "com.landawn.abacus.annotation.JoinedBy";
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
     * Bounded cache of {@code java.lang.*} public top-level type lookups. Genuine {@code java.lang} types are always
     * retained (small fixed JDK set); negative lookups are capped to avoid unbounded growth from dynamic names.
     */
    private static final int MAX_JAVA_LANG_TYPE_CACHE_SIZE = 1024;
    private static final ConcurrentHashMap<String, Boolean> PUBLIC_JAVA_LANG_TYPE_CACHE = new ConcurrentHashMap<>();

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

    // Keep failures from obtaining or closing the owned connection distinct from failures in the generator.
    // Drivers can rethrow the same exception on close, which try-with-resources would try to suppress on itself.
    // A data source that returns no connection is rejected here, before any generator dereferences it (an NPE otherwise).
    private static String withConnection(final DataSource ds, final Throwables.Function<Connection, String, SQLException> generator)
            throws IllegalArgumentException {
        try {
            final Connection conn = ds.getConnection();
            if (conn == null) {
                throw new IllegalArgumentException("The data source returned a null connection");
            }
            return JdbcFailures.useAndClose(conn, generator);
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
    }

    /**
     * Generates an entity class for the specified table using default configuration.
     * The generated class includes Lombok annotations, field mappings, and Abacus entity annotations
     * ({@code @Table}, {@code @Column}, {@code @Id}); JPA annotations require passing an {@link EntityCodeConfig}.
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
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection, {@code tableName} is
     *         {@code null}, blank or malformed, or has a part that is explicitly delimited, not a simple identifier or a common
     *         reserved name, or the derived names or the column metadata cannot produce valid Java source (see the class
     *         description)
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
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection, {@code tableName} is
     *         {@code null}, blank or malformed, or has a part that is explicitly delimited, not a simple identifier or a common
     *         reserved name, or {@code config} or the column metadata cannot produce valid Java source (see the class
     *         description)
     * @throws UncheckedSQLException if opening the connection, reading database, column or primary-key metadata, querying the table, or closing
     *         JDBC resources fails
     * @throws UncheckedIOException if {@code config.srcDir} is set and writing the generated source file fails
     */
    public static String generateEntityClass(final DataSource ds, final String tableName, final EntityCodeConfig config)
            throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);
        final ValidatedEntityConfig validatedConfig = checkEntityCodeConfig(tableName, config);

        return withConnection(ds, conn -> generateEntityClassByTable(conn, tableName, validatedConfig));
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
     * @throws IllegalArgumentException if {@code conn} is {@code null}, {@code tableName} is {@code null}, blank or malformed, or has
     *         a part that is explicitly delimited, not a simple identifier or a common reserved name, or the derived names or the
     *         column metadata cannot produce valid Java source (see the class description)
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
     * @throws IllegalArgumentException if {@code conn} is {@code null}, {@code tableName} is {@code null}, blank or malformed, or has
     *         a part that is explicitly delimited, not a simple identifier or a common reserved name, or {@code config} or the
     *         column metadata cannot produce valid Java source (see the class description)
     * @throws UncheckedSQLException if reading database, column or primary-key metadata, querying the table, or closing the query's JDBC resources
     *         fails
     * @throws UncheckedIOException if {@code config.srcDir} is set and writing the generated source file fails
     */
    public static String generateEntityClass(final Connection conn, final String tableName, final EntityCodeConfig config)
            throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);
        final ValidatedEntityConfig validatedConfig = checkEntityCodeConfig(tableName, config);

        return generateEntityClassByTable(conn, tableName, validatedConfig);
    }

    private static String generateEntityClassByTable(final Connection conn, final String tableName, final ValidatedEntityConfig validatedConfig)
            throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        final String query = createQueryByTableName(conn, tableName);

        try {
            // As in withTableColumns, describing a missing table can abort the caller's PostgreSQL transaction.
            // A query supplied by the caller (generateEntityClassByQuery) is not guarded: it can have effects of its own.
            return JdbcUtil.runWithTableProbeSavepoint(conn, () -> generateEntityClassByQuery(conn, tableName, query, validatedConfig));
        } catch (final SQLException e) {
            throw new UncheckedSQLException(e);
        }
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
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection, {@code entityName} is
     *         {@code null}, blank or only whitespace and control characters, {@code query} is {@code null} or blank, or the derived
     *         names or the column metadata cannot produce valid Java source (see the class description)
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
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection, {@code entityName} is
     *         {@code null}, blank or only whitespace and control characters, {@code query} is {@code null} or blank, or
     *         {@code config} or the column metadata cannot produce valid Java source (see the class description)
     * @throws UncheckedSQLException if opening the connection, querying rows or metadata, or closing JDBC resources fails
     * @throws UncheckedIOException if {@code config.srcDir} is set and writing the generated source file fails
     */
    public static String generateEntityClassByQuery(final DataSource ds, final String entityName, final String query, final EntityCodeConfig config)
            throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        N.checkArgNotNull(ds, cs.ds);
        checkEntityNameNotBlank(entityName, cs.entityName);
        N.checkArgNotBlank(query, cs.query);
        final ValidatedEntityConfig validatedConfig = checkEntityCodeConfig(entityName, config);

        return withConnection(ds, conn -> generateEntityClassByQuery(conn, entityName, query, validatedConfig));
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
     * @throws IllegalArgumentException if {@code conn} is {@code null}, {@code entityName} is {@code null}, blank or only whitespace
     *         and control characters, {@code query} is {@code null} or blank, or the derived names or the column metadata cannot
     *         produce valid Java source (see the class description)
     * @throws UncheckedSQLException if querying rows or metadata, or closing the query's JDBC resources fails
     */
    public static String generateEntityClassByQuery(final Connection conn, final String entityName, final String query)
            throws IllegalArgumentException, UncheckedSQLException {
        return generateEntityClassByQuery(conn, entityName, query, (EntityCodeConfig) null);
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
     *     .className("ComplexEntity")
     *     .fieldNameConverter((table, column) -> Strings.toCamelCase(column.toLowerCase(Locale.ROOT)))
     *     .build();
     * String entityCode = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "complex_view", query, config);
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
     * @throws IllegalArgumentException if {@code conn} is {@code null}, {@code entityName} is {@code null}, blank or only whitespace
     *         and control characters, {@code query} is {@code null} or blank, or {@code config} or the column metadata cannot
     *         produce valid Java source (see the class description)
     * @throws UncheckedSQLException if querying rows or metadata, or closing the query's JDBC resources fails
     * @throws UncheckedIOException if {@code config.srcDir} is set and writing the generated source file fails
     */
    public static String generateEntityClassByQuery(final Connection conn, final String entityName, final String query, final EntityCodeConfig config)
            throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        N.checkArgNotNull(conn, cs.conn);
        checkEntityNameNotBlank(entityName, cs.entityName);
        N.checkArgNotBlank(query, cs.query);

        return generateEntityClassByQuery(conn, entityName, query, checkEntityCodeConfig(entityName, config));
    }

    private static String generateEntityClassByQuery(final Connection conn, final String entityName, final String query,
            final ValidatedEntityConfig validatedConfig) throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        try {
            return JdbcFailures.useAndClose(JdbcUtil.prepareStatement(conn, query), stmt -> generateFromStatement(conn, stmt, entityName, validatedConfig));
        } catch (final SQLException e) {
            JdbcFailures.logBeforeThrowing(() -> logger.warn(e, "Failed to generate entity class(entityName={}, queryLength={})", entityName, query.length()),
                    e);
            throw new UncheckedSQLException(e);
        }
    }

    private static String generateFromStatement(final Connection conn, final PreparedStatement stmt, final String entityName,
            final ValidatedEntityConfig validatedConfig) throws SQLException {
        PreparedColumns description = null;
        Throwable describeFailure = null;

        try {
            description = describeColumns(stmt.getMetaData());
        } catch (final SQLException | UnsupportedOperationException | AbstractMethodError e) {
            // A driver may need to execute the query before describing it, for example for SQL Server temp tables.
            describeFailure = e;
        }

        if (description != null) {
            return generateEntityClass(entityName, null, description, conn, validatedConfig);
        }

        try {
            try {
                // A first row may be needed for dynamic column types, but no subsequent rows are used.
                stmt.setMaxRows(1);
            } catch (final SQLException e) {
                // Older drivers report an unsupported limit with an SQLState on a plain SQLException.
                if (!JdbcFailures.isFeatureNotSupported(e)) {
                    throw e;
                }
            } catch (final UnsupportedOperationException | AbstractMethodError e) {
                // Keep the execution fallback for drivers without row-limit support. Other failures must propagate.
            }

            return JdbcFailures.useAndClose(stmt.executeQuery(), rs -> generateEntityClass(entityName, rs, null, conn, validatedConfig));
        } catch (final SQLException | UncheckedSQLException e) {
            // The failure of the executed path stays primary, also when the query ran and a later step (column or
            // primary-key metadata, closing the result set) failed: a describe failure is often only a driver
            // limitation (as in the SQL Server temp-table case above), so it is attached for diagnosis only.
            if (describeFailure != null && describeFailure != e.getCause()) {
                JdbcFailures.addSuppressed(e, describeFailure);
            }

            throw e;
        }
    }

    private record PreparedColumns(ResultSetMetaData metadata, String[] classNames) {
    }

    /**
     * Returns a usable prepared statement description or {@code null} when execution is needed. Some drivers,
     * including SQLite, can only report a column's Java type from the value in the first row.
     */
    private static PreparedColumns describeColumns(final ResultSetMetaData metadata) throws SQLException {
        final int columnCount = metadata == null ? 0 : metadata.getColumnCount();
        if (columnCount <= 0) {
            return null;
        }

        // Retain the names we have to inspect anyway. Some drivers round-trip on every metadata access.
        final String[] classNames = new String[columnCount];
        for (int i = 0; i < columnCount; i++) {
            final String className = JdbcUtil.declaredColumnClassName(metadata, i + 1);
            if (className.isEmpty() || Object.class.getName().equals(className)) {
                return null;
            }

            classNames[i] = className;
        }

        return new PreparedColumns(metadata, classNames);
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

            return JdbcFailures.useAndClose(metadata.getTables(catalog, schema, table, null), tables -> {
                if (tables == null) {
                    return true;
                }

                while (tables.next()) {
                    if (table.equalsIgnoreCase(tables.getString("TABLE_NAME"))) {
                        return true;
                    }
                }

                return false;
            });
        } catch (final SQLException | UnsupportedOperationException | AbstractMethodError e) {
            // The existence check only spares drivers that fail the lookup for an unknown name; without it, look up as before.
            JdbcUtil.logSafely(() -> logger.debug(e, "Failed to check whether table {} exists; looking up its primary keys anyway", table));
            return true;
        }
    }

    private record ConfiguredNames(Set<String> readOnly, Set<String> nonUpdatable, Set<String> ids, Set<String> excluded) {
    }

    /**
     * Carries the validated entity configuration and the parsed structures of {@code additionalClassBodySource} and
     * {@code classNamesToImport} computed once by {@link #checkEntityCodeConfig(String, EntityCodeConfig)}, so
     * {@link #generateEntityClass(String, ResultSet, PreparedColumns, Connection, ValidatedEntityConfig)} reuses them
     * without parsing the additional class body a second time.
     *
     * @param config the effective entity code configuration
     * @param finalClassName the validated entity class name as javac reads it
     * @param packageName the validated package name as javac reads it, or {@code null}/empty
     * @param selectors per-generation copies of the field and column name selectors
     * @param requestedImports normalized import targets mapped to the first requested spelling, in encounter order
     * @param additionalFields fields parsed by the line scan (including nested classes) for generic {@code java.util} imports
     * @param additionalBody top-level members of the translated additional body, or {@code null} if none
     * @param topLevelFields top-level fields recognized in the additional body
     * @param allFieldsRecognized whether every top-level member of the additional body was recognized
     * @param additionalMemberTypeNames top-level member type names declared by the additional body
     * @param tolerateImported whether simple name {@code Tolerate} certainly denotes Lombok's {@code @Tolerate}
     * @param lowerCaseAdditionalMethodNames lower-cased names of no-arg-callable non-{@code @Tolerate} methods in the additional body
     * @param builderExemptNames field names exempted by a body-declared builder class, or {@code null} when no builder is generated or the
     *        declared builder class can't be interpreted (the builder methods are then not checked)
     * @param typeUseOnlyBodyAnnotationNames top-level annotation interfaces declared by the body with {@code TYPE_USE} and without {@code FIELD}
     */
    private record ValidatedEntityConfig(EntityCodeConfig config, String finalClassName, String packageName, ConfiguredNames selectors,
            Map<String, String> requestedImports, List<Tuple2<String, String>> additionalFields, JavaMembers additionalBody,
            List<AdditionalBodyField> topLevelFields, boolean allFieldsRecognized, Set<String> additionalMemberTypeNames, boolean tolerateImported,
            Set<String> lowerCaseAdditionalMethodNames, Set<String> builderExemptNames, Set<String> typeUseOnlyBodyAnnotationNames) {
    }

    /** Capture the text to emit and its javac spelling together so later checks never need to parse it again. */
    private static Map<String, String> collectRequestedImports(final Collection<String> entries) {
        if (N.isEmpty(entries)) {
            return Collections.emptyMap();
        }

        final Map<String, String> imports = LinkedHashMap.newLinkedHashMap(entries.size());
        for (final String entry : entries) {
            if (Strings.isBlank(entry)) {
                continue;
            }

            final String spelling = entry.trim();
            final String translated = translateJavaUnicodeEscapes(spelling);
            final String normalized = normalizeImportEntry(translated);
            if (normalized.isEmpty() || imports.containsKey(normalized)) {
                continue;
            }

            // Trimming can remove the newline terminating a // comment. Test the actual
            // delimiter so a slash pair inside a block comment does not change the spelling.
            // Normalization also ends an unclosed block comment at the end of the entry. Emitted as is,
            // that comment swallowed the ';' and the rest of the generated file, so close it there too.
            final String terminated;

            if (translated.indexOf('/') < 0 || stripJavaTypeComments(translated + ';').endsWith(";")) {
                terminated = spelling;
            } else if (stripJavaTypeComments(translated + LINE_SEPARATOR + ';').endsWith(";")) {
                terminated = spelling + LINE_SEPARATOR;
            } else {
                terminated = spelling + " */";
            }

            imports.put(normalized, terminated);
        }

        return imports;
    }

    /**
     * Normalizes an import after Unicode translation. Comments count as whitespace and
     * identifier-ignorable characters do not contribute to names (JLS 3.8).
     *
     * @param translated import target after Java Unicode escape processing
     * @return the normalized target or an empty string for an entry with no tokens
     */
    private static String normalizeImportEntry(final String translated) {
        final String javacName = toJavacName(stripJavaTypeComments(translated)).trim();

        if (javacName.isEmpty()) {
            return "";
        }

        final int len = javacName.length();
        int start = 0;
        boolean isStatic = false;

        if (javacName.startsWith("static") && len > 6 && Character.isWhitespace(javacName.charAt(6))) {
            isStatic = true;
            start = 7;

            while (start < len && Character.isWhitespace(javacName.charAt(start))) {
                start++;
            }
        }

        boolean hasInternalWhitespace = false;

        for (int i = start; i < len; i++) {
            if (Character.isWhitespace(javacName.charAt(i))) {
                hasInternalWhitespace = true;
                break;
            }
        }

        if (!hasInternalWhitespace) {
            if (!isStatic) {
                return javacName;
            }

            return start == 7 && javacName.charAt(6) == ' ' ? javacName : "static " + javacName.substring(start);
        }

        final StringBuilder sb = new StringBuilder(len);

        if (isStatic) {
            sb.append("static ");
        }

        for (int i = start; i < len;) {
            if (Character.isWhitespace(javacName.charAt(i))) {
                int next = i + 1;

                while (next < len && Character.isWhitespace(javacName.charAt(next))) {
                    next++;
                }

                // Omit whitespace adjacent to '.' (e.g. "com.acme . User" -> "com.acme.User"); collapse any other run to one space.
                final boolean adjacentToDot = (sb.length() > (isStatic ? 7 : 0) && sb.charAt(sb.length() - 1) == '.')
                        || (next < len && javacName.charAt(next) == '.');

                if (!adjacentToDot && next < len) {
                    sb.append(' ');
                }

                i = next;
            } else {
                sb.append(javacName.charAt(i));
                i++;
            }
        }

        return sb.toString();
    }

    /**
     * Validates the parts of entity generation that don't depend on column metadata, so that the public entry points
     * reject an unusable configuration before opening a connection or preparing/executing the query: {@code null}
     * entries in the field-mapping and annotation-argument lists (and annotation arguments with a {@code null} or blank
     * target or a {@code null} value), a non-empty but blank {@code srcDir}, the annotation classes, the class and package names,
     * fields that are both read-only and non-updatable, and malformed field declarations in the additional class body,
     * fields in it for which Lombok would generate a method colliding with a {@code java.lang.Object} method, or a member
     * type named {@code java} declared in it.
     *
     * <p>The parsed additional class body and normalized requested imports are returned inside a
     * {@link ValidatedEntityConfig} so generation reuses them without re-parsing.</p>
     *
     * @param entityName the entity or table name the default class name is derived from
     * @param config the generation configuration; {@code null} uses the default configuration
     * @return the validated configuration and pre-parsed body/import structures
     * @throws IllegalArgumentException if any of the checks above fails
     */
    private static ValidatedEntityConfig checkEntityCodeConfig(final String entityName, final EntityCodeConfig config) throws IllegalArgumentException {
        final EntityCodeConfig configToUse = config == null ? defaultEntityCodeConfig : config.snapshotForGeneration();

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

        final String className = configToUse.getClassName();
        final String rawClassName = Strings.isEmpty(className) ? deriveClassName(entityName) : className;

        // A type name must be a TypeIdentifier: the restricted identifiers var/yield/record/sealed/permits are
        // legal variable names but can't name a class ("public class record {" does not compile on JDK 17+).
        // WHY toJavacName: javac ignores the identifier-ignorable characters of a name (JLS 3.8), so a class name
        // "ja<U+200B>va" or "Da<U+200B>ta" is the class java or Data. Checked as spelled, such a name passed the checks
        // below and the collision checks of generateEntityClass, which emits (and names the file after) the name javac reads.
        final String finalClassName = toJavacName(rawClassName);

        // Checked before the name as spelled, so the message shows the keyword: the characters that hide it are invisible.
        if (finalClassName != rawClassName && !finalClassName.isEmpty() && !Strings.isValidJavaTypeIdentifier(finalClassName)) { //NOSONAR same instance: no ignorable code points
            throw new IllegalArgumentException(
                    "Generated class name '" + finalClassName + "' is not a valid Java type name. Configure EntityCodeConfig.className with a valid name");
        }

        // WHY validate rawClassName too: per JLS 3.8 an identifier cannot start with an identifier-ignorable
        // character (e.g. "\u200BUser"), matching packageName and fieldName validation.
        if (!Strings.isValidJavaTypeIdentifier(rawClassName)) {
            throw new IllegalArgumentException(
                    "Generated class name '" + rawClassName + "' is not a valid Java type name. Configure EntityCodeConfig.className with a valid name");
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
                // A valid spelling may become a keyword when javac removes identifier-ignorable characters.
                if (!Strings.isValidJavaIdentifier(packagePart) || !Strings.isValidJavaIdentifier(toJavacName(packagePart))) {
                    throw new IllegalArgumentException("Package name '" + packageName + "' is not a valid Java package name");
                }
            }
        }

        // Use the same package for source placement, annotation accessibility, and access to package-private types as javac will use.
        final String finalPackageName = toJavacName(packageName);

        checkGeneratedAnnotationClass(configToUse.getTableAnnotationClass() == null ? Table.class : configToUse.getTableAnnotationClass(), "name",
                ElementType.TYPE, "tableAnnotationClass", finalClassName, finalPackageName);
        checkGeneratedAnnotationClass(configToUse.getColumnAnnotationClass() == null ? Column.class : configToUse.getColumnAnnotationClass(), "name",
                ElementType.FIELD, "columnAnnotationClass", finalClassName, finalPackageName);
        checkGeneratedAnnotationClass(configToUse.getIdAnnotationClass() == null ? Id.class : configToUse.getIdAnnotationClass(), null, ElementType.FIELD,
                "idAnnotationClass", finalClassName, finalPackageName);

        final Set<String> readOnlyFields = selectorNames(configToUse.getReadOnlyFields());
        final Set<String> nonUpdatableFields = selectorNames(configToUse.getNonUpdatableFields());

        if (!Collections.disjoint(readOnlyFields, nonUpdatableFields)) {
            throw new IllegalArgumentException("Fields: " + N.commonSet(readOnlyFields, nonUpdatableFields)
                    + " can't be read-only and non-updatable at the same time in entity class: " + finalClassName);
        }

        final ConfiguredNames selectors = new ConfiguredNames(readOnlyFields, nonUpdatableFields, selectorNames(configToUse.getIdFields()),
                selectorNames(configToUse.getExcludedFields()));
        final Map<String, String> requestedImports = collectRequestedImports(configToUse.getClassNamesToImport());
        final Set<String> normalizedRequestedImports = requestedImports.keySet();

        final String additionalClassBodySource = configToUse.getAdditionalClassBodySource();

        if (Strings.isEmpty(additionalClassBodySource)) {
            return new ValidatedEntityConfig(configToUse, finalClassName, finalPackageName, selectors, requestedImports, Collections.emptyList(), null,
                    Collections.emptyList(), true, Collections.emptySet(), false, Collections.emptySet(),
                    configToUse.isGenerateBuilder() ? Collections.emptySet() : null, Collections.emptySet());
        }

        // WHY translateJavaUnicodeEscapes once: javac translates Unicode escapes before lexing, so both the line scan
        // (for nested-class generic java.util imports) and the top-level member split see the translated source, and
        // the parsed structures are retained in ValidatedEntityConfig for generateEntityClass.
        final String translatedAdditionalClassBodySource = translateJavaUnicodeEscapes(additionalClassBodySource);
        final List<Tuple2<String, String>> additionalFields = parseAdditionalFields(getSourceCodeLines(translatedAdditionalClassBodySource));
        final JavaMembers additionalBody = splitTranslatedAdditionalClassBodyMembers(translatedAdditionalClassBodySource);
        final Set<String> additionalMemberTypeNames = getDeclaredJavaTypeNames(additionalBody.bodyHeads());

        // WHY: a member type named java obscures the top-level package java throughout the class body (JLS 6.4.2), as a
        // class named java does (rejected above), and Lombok annotates every method it generates with
        // @java.lang.SuppressWarnings, which then names a member of that type ("cannot find symbol").
        if (additionalMemberTypeNames.contains("java")) {
            throw new IllegalArgumentException("Additional member type 'java' in entity class '" + finalClassName
                    + "' obscures top-level package 'java' in the class body (such as in the @java.lang.SuppressWarnings Lombok adds to the methods it "
                    + "generates). Rename the type in EntityCodeConfig.additionalClassBodySource");
        }

        final boolean tolerateImported = isLombokTolerateImported(finalClassName, additionalMemberTypeNames, normalizedRequestedImports);
        final Set<String> lowerCaseAdditionalMethodNames = getLowerCaseNoArgCallableJavaMethodNames(additionalBody.bodyHeads(), additionalBody.members(),
                tolerateImported);
        final boolean objectShadowed = isSimpleNameObjectShadowed(finalClassName, additionalMemberTypeNames, normalizedRequestedImports);
        // WHY the methods of a declared builder class: Lombok skips a builder method only when the builder class declares
        // a method of its name. An empty "<className>Builder { }", or one declaring only "int other;", declares none, so
        // Lombok still adds wait(long)/equals(Object) to it and the source does not compile.
        final Set<String> builderExemptNames = configToUse.isGenerateBuilder()
                ? getBuilderExemptNames(additionalBody, finalClassName + "Builder", tolerateImported, objectShadowed)
                : null;

        // Parse each top-level member once for both Lombok collision checks and copy() / constructor analysis.
        final List<AdditionalBodyField> topLevelFields = new ArrayList<>();
        boolean allFieldsRecognized = additionalBody.complete();

        for (final String member : additionalBody.members()) {
            final List<AdditionalBodyField> fields = parseAdditionalBodyFieldMember(member);
            // A native method ends in a semicolon like a field, but never contributes a constructor argument.
            allFieldsRecognized &= !fields.isEmpty() || member.isBlank() || getJavaMethodDeclarationName(member) != null;
            checkAdditionalFieldsLombokCollisions(fields, builderExemptNames, objectShadowed, lowerCaseAdditionalMethodNames, finalClassName);
            topLevelFields.addAll(fields);
        }

        final Set<String> typeUseOnlyBodyAnnotationNames = getTypeUseOnlyBodyAnnotationNames(additionalBody.bodyHeads(), finalClassName,
                additionalMemberTypeNames, normalizedRequestedImports);

        return new ValidatedEntityConfig(configToUse, finalClassName, finalPackageName, selectors, requestedImports, additionalFields, additionalBody,
                topLevelFields, allFieldsRecognized, additionalMemberTypeNames, tolerateImported, lowerCaseAdditionalMethodNames, builderExemptNames,
                typeUseOnlyBodyAnnotationNames);
    }

    /**
     * Splits an already Unicode-escape-translated additional class body into its top-level members, as
     * {@link #splitTopLevelJavaMembers(String)} does, after collapsing its text blocks (see
     * {@link #collapseTextBlocks(String)}) and removing the identifier-ignorable characters of its identifiers and
     * keywords (see {@link #removeJavaIdentifierIgnorableChars(String)}), so that the names of the members are the ones
     * javac reads.
     *
     * @param translatedAdditionalClassBodySource the additional class body source after {@link #translateJavaUnicodeEscapes(String)}
     * @return the top-level members of the translated source
     */
    private static JavaMembers splitTranslatedAdditionalClassBodyMembers(final String translatedAdditionalClassBodySource) {
        return splitTopLevelJavaMembers(removeJavaIdentifierIgnorableChars(collapseTextBlocks(translatedAdditionalClassBodySource)));
    }

    /**
     * Removes the identifier-ignorable characters ({@link Character#isIdentifierIgnorable(int)}: the zero-width space
     * U+200B, the soft hyphen, most control characters, supplementary format controls such as U+E0001, ...) of a class
     * body source outside its comments and its string and character literals, written as they are or (already translated)
     * as Unicode escapes.
     *
     * <p>WHY: javac ignores such a character inside an identifier or keyword (JLS 3.8; two identifiers that differ only
     * in them are the same), and so does Lombok: a builder method {@code wa<U+200B>it(Long)} is the method {@code wait}
     * that keeps Lombok from generating {@code wait(long)}, a method {@code getcl<U+200B>ass()} keeps it from generating
     * {@code getClass()}, and a field {@code wa<U+200B>it} is the field {@code wait}. Outside an identifier javac rejects
     * such a character, so removing it there changes no source that compiles; comments and literals keep theirs, as their
     * delimiters must stay what javac reads (a block comment doesn't end at a {@code *} and {@code /} separated by one).</p>
     *
     * @param source the class body source, without text blocks
     * @return the source without those characters, or {@code source} itself if it has none
     */
    private static String removeJavaIdentifierIgnorableChars(final String source) {
        final int len = source.length();
        int first = 0;

        while (first < len) {
            final int cp = source.codePointAt(first);

            if (Character.isIdentifierIgnorable(cp)) {
                break;
            }

            first += Character.charCount(cp);
        }

        if (first == len) {
            return source;
        }

        final StringBuilder sb = new StringBuilder(len);

        for (int i = 0; i < len;) {
            final char ch = source.charAt(i);
            int end;

            if (ch == '"' || ch == '\'') {
                // A string or character literal ends on its line, as for splitTopLevelJavaMembers.
                end = i + 1;

                while (end < len && source.charAt(end) != ch && source.charAt(end) != '\n' && source.charAt(end) != '\r') {
                    end += source.charAt(end) == '\\' ? 2 : 1;
                }

                end = Math.min(end + 1, len);
            } else if (isJavaCommentStart(source, i)) {
                end = Math.max(skipJavaWhitespaceAndComments(source, i), i + 1);
            } else {
                final int cp = source.codePointAt(i);
                final int charCount = Character.charCount(cp);

                if (Character.isIdentifierIgnorable(cp)) {
                    i += charCount;
                    continue;
                }

                end = i + charCount;
            }

            sb.append(source, i, end);
            i = end;
        }

        return sb.toString();
    }

    /**
     * Returns the given (possibly qualified) name as javac reads it: without its identifier-ignorable characters
     * ({@link Character#isIdentifierIgnorable(int)}, JLS 3.8), see {@link #removeJavaIdentifierIgnorableChars(String)}.
     * Unlike that method, every such character (including supplementary Unicode code points {@code > U+FFFF}) is
     * removed: {@code name} is a name, not a source with comments and literals.
     *
     * <p>WHY: a name that does not come from the additional class body (a generated field name, a name in a
     * {@code fieldTypeConverter} result, the generated class name, a requested import) is emitted as it is supplied, so
     * {@code wa<U+200B>it} is the name {@code wait} in the generated source, and has to be compared as that.</p>
     *
     * @param name the name, or {@code null}
     * @return the name without those characters, or {@code name} itself if it has none
     */
    private static String toJavacName(final String name) {
        if (name == null || name.isEmpty()) {
            return name;
        }

        final int len = name.length();
        int first = 0;

        while (first < len) {
            final int cp = name.codePointAt(first);

            if (Character.isIdentifierIgnorable(cp)) {
                break;
            }

            first += Character.charCount(cp);
        }

        if (first == len) {
            return name;
        }

        final int firstCharCount = Character.charCount(name.codePointAt(first));
        final StringBuilder sb = new StringBuilder(len - firstCharCount).append(name, 0, first);

        for (int i = first + firstCharCount; i < len;) {
            final int cp = name.codePointAt(i);
            final int charCount = Character.charCount(cp);

            if (!Character.isIdentifierIgnorable(cp)) {
                sb.append(name, i, i + charCount);
            }

            i += charCount;
        }

        return sb.toString();
    }

    /**
     * Returns the names of the types declared by the given member heads, as returned by
     * {@link #splitTranslatedAdditionalClassBodyMembers(String)}; their string and character literals are ignored.
     *
     * @param bodyHeads the heads of the members with a body
     * @return the declared type names
     */
    private static Set<String> getDeclaredJavaTypeNames(final List<String> bodyHeads) {
        final Set<String> declaredTypeNames = new HashSet<>();

        for (final String head : bodyHeads) {
            // WHY blanked: "@Ann("class Object") void m() {}" declares no type named Object.
            final Matcher matcher = JAVA_TYPE_DECLARATION_PATTERN.matcher(blankJavaStringLiterals(head));

            while (matcher.find()) {
                declaredTypeNames.add(matcher.group(1));
            }
        }

        return declaredTypeNames;
    }

    /**
     * Resolves a qualified member name one segment at a time. Only open a nested body when it is used.
     * Keep this lookup local to one generation so repeated columns can reuse parsed bodies.
     */
    private static final class MemberTypeScope {
        private final ValidatedEntityConfig config;
        private final MemberTypeScope enclosing;
        private final String declaration;
        private final JavaMembers body;
        private final Map<String, MemberTypeScope> children = new HashMap<>();

        MemberTypeScope(final ValidatedEntityConfig config) {
            this(config, null, "", config.additionalBody());
        }

        private MemberTypeScope(final ValidatedEntityConfig config, final MemberTypeScope enclosing, final String declaration, final JavaMembers body) {
            this.config = config;
            this.enclosing = enclosing;
            this.declaration = declaration;
            this.body = body;
        }

        private MemberTypeScope declared(final String name) {
            return children.computeIfAbsent(name, this::readDeclaration);
        }

        private MemberTypeScope readDeclaration(final String name) {
            for (int i = 0; i < body.bodyHeads().size(); i++) {
                final String head = body.bodyHeads().get(i);
                final int[] range = body.bodies().get(i);
                final Matcher matcher = JAVA_TYPE_DECLARATION_PATTERN.matcher(blankJavaStringLiterals(head));
                if (range[1] >= 0 && matcher.find() && name.equals(matcher.group(1))) {
                    return new MemberTypeScope(config, this, head, splitTopLevelJavaMembers(body.source().substring(range[0], range[1])));
                }
            }
            return null;
        }

        // The owner and result are either a source scope or a compiled Class. Both identify a declaration
        // by identity, so a diamond reaches one member while two independent declarations are ambiguous.
        private record Lookup(Object owner, String name) {
        }

        private static final Object AMBIGUOUS = new Object();

        boolean contains(final String first, final List<String> rest) {
            Object scope = declared(first);
            final Map<Lookup, Object> members = new HashMap<>();
            for (final String name : rest) {
                scope = member(scope, name, members);
                if (scope == null || scope == AMBIGUOUS) {
                    return false;
                }
            }
            return scope != null;
        }

        private static Object member(final Object owner, final String name, final Map<Lookup, Object> members) {
            if (owner == null || owner == AMBIGUOUS) {
                return owner;
            }
            final Lookup lookup = new Lookup(owner, name);
            if (members.containsKey(lookup)) {
                return members.get(lookup);
            }
            // A qualified base name can itself require inheritance lookup. Break cycles in incomplete source.
            members.put(lookup, null);
            final Object result = resolveMember(owner, name, members);
            members.put(lookup, result);
            return result;
        }

        private static Object resolveMember(final Object owner, final String name, final Map<Lookup, Object> members) {
            Object inherited = null;
            if (owner instanceof final MemberTypeScope source) {
                final MemberTypeScope declared = source.declared(name);
                if (declared != null) {
                    return declared;
                }
                for (final String base : superTypeNames(source.declaration)) {
                    inherited = mergeInherited(inherited, member(source.findBase(base, members), name, members));
                    if (inherited == AMBIGUOUS) {
                        break;
                    }
                }
            } else {
                final Class<?> type = (Class<?>) owner;
                try {
                    // Class.getClasses() omits inherited interface members such as SortedMap.Entry.
                    for (final Class<?> nested : type.getDeclaredClasses()) {
                        if (name.equals(nested.getSimpleName())) {
                            return Modifier.isPublic(nested.getModifiers()) ? nested : null;
                        }
                    }
                    inherited = member(type.getSuperclass(), name, members);
                    for (final Class<?> base : type.getInterfaces()) {
                        inherited = mergeInherited(inherited, member(base, name, members));
                    }
                } catch (final LinkageError | SecurityException ignored) {
                    return null; // An unavailable member cannot establish that the name is valid.
                }
            }
            return inherited;
        }

        private static Object mergeInherited(final Object previous, final Object candidate) {
            if (candidate == null || candidate instanceof final MemberTypeScope source
                    && PRIVATE_MODIFIER.matcher(stripLeadingAndInlineAnnotations(source.declaration)).find()) {
                return previous;
            }
            return previous == null || previous == candidate ? candidate : AMBIGUOUS;
        }

        // A qualified superclass can itself be inherited, including from an enclosing type's interface.
        private Object findBase(final String baseName, final Map<Lookup, Object> members) {
            final String[] names = baseName.split("\\.");
            Object base = null;
            for (MemberTypeScope owner = enclosing; owner != null && base == null; owner = owner.enclosing) {
                base = owner.enclosing == null && names[0].equals(config.finalClassName()) ? owner : member(owner, names[0], members);
            }
            if (base == null) {
                return loadBase(baseName);
            }
            for (int i = 1; base != null && i < names.length; i++) {
                base = member(base, names[i], members);
            }
            return base;
        }

        private Class<?> loadBase(final String name) {
            final int dot = name.indexOf('.');
            final String first = dot < 0 ? name : name.substring(0, dot);
            for (final String imported : config.requestedImports().keySet()) {
                if (imported.endsWith("." + first)) {
                    final String type = imported.startsWith("static ") ? imported.substring(7) : imported;
                    return loadClassByCanonicalNameQuietly(type + name.substring(first.length()));
                }
            }
            // The first segment of a qualified name is not always a package: "System.Logger" is java.lang.System.Logger. A name
            // that is no class as written is therefore looked up like a simple one: in the generated package, which shadows
            // the on-demand imports (JLS 6.4.1), then in java.lang and those imports. If several of them supply the name,
            // javac reports it as ambiguous whichever is taken here.
            Class<?> base = dot < 0 ? null : loadClassByCanonicalNameQuietly(name);
            if (base == null) {
                base = loadClassByCanonicalNameQuietly(Strings.isEmpty(config.packageName()) ? name : config.packageName() + "." + name);
            }
            if (base == null) {
                base = loadClassByCanonicalNameQuietly("java.lang." + name);
            }
            if (base == null) {
                for (final String imported : config.requestedImports().keySet()) {
                    if (imported.endsWith(".*")) {
                        base = loadClassByCanonicalNameQuietly(imported.substring(imported.startsWith("static ") ? 7 : 0, imported.length() - 1) + name);
                        if (base != null) {
                            break;
                        }
                    }
                }
            }
            return base;
        }
    }

    private static final Pattern PRIVATE_MODIFIER = Pattern.compile("(?<!\\p{javaJavaIdentifierPart})private(?!\\p{javaJavaIdentifierPart})");

    /** Read the extends and implements clauses, ignoring bounds of type parameters and arguments of annotations. */
    private static List<String> superTypeNames(final String head) {
        final List<String> names = new ArrayList<>();
        final String source = stripLeadingAndInlineAnnotations(head);
        boolean reading = false;
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < source.length();) {
            final char ch = source.charAt(i);
            if (ch == '<') {
                i = skipJavaTypeArguments(source, i);
            } else if (Character.isJavaIdentifierStart(source.codePointAt(i))) {
                final int end = javaIdentifierEnd(source, i);
                final String token = source.substring(i, end);
                if ("permits".equals(token)) {
                    break;
                }
                if ("extends".equals(token) || "implements".equals(token)) {
                    if (!name.isEmpty()) {
                        names.add(name.toString());
                        name = new StringBuilder();
                    }
                    reading = true;
                } else if (reading) {
                    name.append(token);
                }
                i = end;
            } else {
                if (ch == ',' && !name.isEmpty()) {
                    names.add(name.toString());
                    name = new StringBuilder();
                } else if (ch == '.' && reading) {
                    name.append(ch);
                }
                i++;
            }
        }
        if (!name.isEmpty()) {
            names.add(name.toString());
        }
        return names;
    }

    /**
     * Returns the lower-cased names of the methods (excluding constructors) declared by the given members and member heads (as
     * returned by {@link #splitTranslatedAdditionalClassBodyMembers(String)}) that can, or may, be called without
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
                // a type, not a method: Lombok still generates getClass() for a field named Class next to it.
                if (heads && JAVA_TYPE_DECLARATION_PATTERN.matcher(blanked).find()) {
                    continue;
                }

                final String decl = stripLeadingAndInlineAnnotations(blanked);
                final String methodName = getJavaMethodDeclarationName(decl);

                // WHY only methods callable without arguments: Lombok skips its getter only for such a method, so
                // "GETCLASS(int a)" or "<T> T getClass(T t)" next to a field named Class still gets a generated getClass(),
                // which javac rejects (it overrides the final Object.getClass()). Likewise Lombok ignores a method annotated
                // @lombok.experimental.Tolerate.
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
            } else if (Character.isJavaIdentifierPart(decl.codePointAt(i))) {
                i = javaIdentifierEnd(decl, i) - 1;
            } else if (!(Character.isWhitespace(ch) || ch == '.' || ch == '[' || ch == ']' || ch == '?' || ch == '&')) {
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
            // argument, so Lombok still generates getClass() next to it.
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
     * class: {@code normalizedRequestedImports} imports exactly that class, and neither the generated class, a type the additional
     * body declares at its top level, nor another requested import is named {@code Tolerate}. An on-demand import
     * ({@code lombok.experimental.*}) doesn't count: a type of the generated class's package may take precedence.
     *
     * @param className the generated class name
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param normalizedRequestedImports the normalized requested imports
     * @return {@code true} if {@code @Tolerate} is certainly Lombok's annotation
     */
    private static boolean isLombokTolerateImported(final String className, final Set<String> declaredTypeNames, final Set<String> normalizedRequestedImports) {
        return isSimpleNameCertainlyImported("Tolerate", LOMBOK_TOLERATE_CLASS_NAME, className, declaredTypeNames, normalizedRequestedImports);
    }

    /**
     * Whether the given simple name certainly denotes the class of the given qualified name in the generated class:
     * {@code normalizedRequestedImports} imports exactly that class, and neither the generated class, a type the additional body
     * declares at its top level, nor another requested import has that simple name. An on-demand import doesn't count: a
     * type of the generated class's package may take precedence.
     *
     * @param simpleName the simple name
     * @param qualifiedName the qualified name of the class
     * @param className the generated class name
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param normalizedRequestedImports the normalized requested imports
     * @return {@code true} if the simple name certainly denotes that class
     */
    private static boolean isSimpleNameCertainlyImported(final String simpleName, final String qualifiedName, final String className,
            final Set<String> declaredTypeNames, final Set<String> normalizedRequestedImports) {
        if (simpleName.equals(className) || declaredTypeNames.contains(simpleName)) {
            return false;
        }

        boolean imported = false;

        for (final String name : normalizedRequestedImports) {
            if (qualifiedName.equals(name)) {
                imported = true;
            } else if (simpleName.equals(name.substring(name.lastIndexOf('.') + 1))) {
                return false;
            }
        }

        return imported;
    }

    /**
     * Whether a method declaration certainly carries Lombok's {@code @Tolerate}, which makes Lombok ignore the method
     * when it decides whether to generate a getter or a builder method of that name: an annotation written
     * {@code @lombok.experimental.Tolerate}, or {@code @Tolerate} when that simple name certainly denotes Lombok's
     * annotation (see {@link #isLombokTolerateImported(String, Set, Set)}). A {@code @Tolerate} that can't be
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
     * A field of another name, a constructor or a method of another name doesn't stop Lombok.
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
     * @param builderClassName the javac-normalized builder class name
     * @param tolerateImported whether the simple name {@code Tolerate} certainly denotes Lombok's annotation
     * @param objectShadowed whether the simple name {@code Object} may denote another type than {@code java.lang.Object}
     * @return the names of the fields whose builder method is not checked (possibly empty), or {@code null} on doubt
     */
    private static Set<String> getBuilderExemptNames(final JavaMembers body, final String builderClassName, final boolean tolerateImported,
            final boolean objectShadowed) {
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

                final String declarationHead = decl.substring(0, parenthesis).stripTrailing();
                final int nameStart = javaIdentifierStart(declarationHead, declarationHead.length());

                if (nameStart == declarationHead.length() || decl.indexOf('@') >= 0) {
                    return null; // not a method or constructor declaration this check can interpret
                }

                // A constructor replaces no builder method, but it is no reason to give up on the class either.
                if (!isConstructorDeclaration(declarationHead, nameStart) && !carriesLombokTolerate(blanked, tolerateImported)) {
                    exemptNames.add(declarationHead.substring(nameStart));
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
     * type of the builder method from that declared field. Next to {@code Long wait;} (or {@code int wait;},
     * {@code String equals;}) in the builder class it generates {@code wait(Long)}, which only overloads
     * {@code Object.wait(long)}, so the source compiles.</p>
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
            final int tokenEnd = javaIdentifierEnd(decl, 0);

            if (!JAVA_FIELD_MODIFIERS.contains(decl.substring(0, tokenEnd))) {
                break;
            }

            decl = decl.substring(tokenEnd).trim();
        }

        if (decl.isEmpty()) {
            return true; // an empty declaration (";")
        }

        final List<String> declarators = splitJavaDeclarators(decl);
        final List<Tuple2<String, String>> fields;

        try {
            fields = parseAdditionalFieldDeclaration(decl, declarators);
        } catch (final IllegalArgumentException e) {
            return false;
        }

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
     * <code>&#92;uuuu0022</code>) into the characters they denote, as javac does before lexing (JLS 3.3).
     * A raw backslash may begin an escape immediately after a translated character or after an even number of
     * contiguous backslashes in the translation. An escape's result is never itself translated again.
     * Malformed escapes are left as written.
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
        boolean translated = false;

        for (int i = 0, len = source.length(); i < len; i++) {
            final char ch = source.charAt(i);

            if (ch == '\\' && (translated || precedingBackslashes % 2 == 0) && i + 1 < len && source.charAt(i + 1) == 'u') {
                int digitsStart = i + 1;

                while (digitsStart < len && source.charAt(digitsStart) == 'u') {
                    digitsStart++;
                }

                if (digitsStart + 4 <= len && isHexDigits(source, digitsStart, digitsStart + 4)) {
                    final char decoded = (char) Integer.parseInt(source, digitsStart, digitsStart + 4, 16);
                    sb.append(decoded);
                    i = digitsStart + 3;
                    // An escaped backslash makes the next raw one eligible, but still counts towards the parity
                    // of a longer run. Dropping it can move a field into or out of a line comment.
                    precedingBackslashes = decoded == '\\' ? precedingBackslashes + 1 : 0;
                    translated = true;
                    continue;
                }
            }

            translated = false;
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
     * {@code normalizedRequestedImports} imports another type of that simple name. A builder method {@code equals(Object)} of an
     * additional field written with the simple type name {@code Object} then overloads {@code equals(java.lang.Object)}
     * instead of colliding with it.
     *
     * @param className the generated class name
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param normalizedRequestedImports the normalized requested imports
     * @return {@code true} if {@code Object} may denote another type
     */
    private static boolean isSimpleNameObjectShadowed(final String className, final Set<String> declaredTypeNames,
            final Set<String> normalizedRequestedImports) {
        // WHY the class name: the body is written inside the generated class, so in a class named Object the simple name
        // Object means the class itself (JLS 6.4.1), and Builder.equals(Object) then only overloads equals(java.lang.Object).
        if ("Object".equals(className) || declaredTypeNames.contains("Object")) {
            return true;
        }

        for (final String name : normalizedRequestedImports) {
            if (!"java.lang.Object".equals(name) && "Object".equals(name.substring(name.lastIndexOf('.') + 1))) {
                return true;
            }
        }

        return false;
    }

    /**
     * Returns the simple names of the public {@code java.lang} types that are shadowed inside the generated class (JLS 6.4.1)
     * by a type the additional body declares at its top level, or by a type of that simple name that
     * {@code normalizedRequestedImports} imports (other than the {@code java.lang} type itself). The generated class name is not
     * counted: a generated field referring to a {@code java.lang} type it shadows is rejected (see
     * {@link #checkGeneratedClassNameShadowsOrObscuresTypes(String, List, List, Set, ValidatedEntityConfig, MemberTypeScope, Set, boolean)}).
     *
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param normalizedRequestedImports the normalized requested imports
     * @return the shadowed {@code java.lang} type names, possibly empty
     */
    private static Set<String> getShadowedJavaLangTypeNames(final Set<String> declaredTypeNames, final Set<String> normalizedRequestedImports) {
        Set<String> result = null;

        for (final String declaredTypeName : declaredTypeNames) {
            if (isPublicJavaLangType(declaredTypeName)) {
                result = result == null ? new HashSet<>() : result;
                result.add(declaredTypeName);
            }
        }

        for (final String name : normalizedRequestedImports) {
            final String simpleName = name.substring(name.lastIndexOf('.') + 1);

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
     * {@link #isTypeUseOnlyAnnotation(String, String, Set, Set, Set) resolves} to an annotation applicable to
     * {@code TYPE_USE} but not to {@code FIELD} (a loadable class, or an annotation interface the additional body
     * declares with such a {@code @Target}) goes after the qualifier ({@code java.lang.@A String}), with its
     * arguments as written; every other one (applicable to fields, without {@code @Target}, or not resolvable) stays in
     * front ({@code @A java.lang.String}), the order within each group being kept. Nothing is moved when the name is
     * itself a qualifier ({@code @A Character.UnicodeScript}, where a type annotation is misplaced already).</p>
     *
     * <p>Every name counts, not only the leading one: the {@code String} of a {@code fieldTypeConverter} result such as
     * {@code List<String>} would silently mean the shadowing type. A type the scan does not understand (a
     * literal outside an annotation, a malformed annotation) is returned unchanged.</p>
     *
     * @param type the generated field type
     * @param shadowedJavaLangTypeNames the shadowed {@code java.lang} type names, see
     *        {@link #getShadowedJavaLangTypeNames(Set, Set)}
     * @param className the generated class name
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param normalizedRequestedImports the normalized requested imports
     * @param typeUseOnlyBodyAnnotationNames the names of the annotations the additional body declares for type uses only,
     *        see {@link #getTypeUseOnlyBodyAnnotationNames(List, String, Set, Set)}
     * @return the type, with the simple names of shadowed {@code java.lang} types qualified
     */
    private static String qualifyShadowedJavaLangType(final String type, final Set<String> shadowedJavaLangTypeNames, final String className,
            final Set<String> declaredTypeNames, final Set<String> normalizedRequestedImports, final Set<String> typeUseOnlyBodyAnnotationNames) {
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
            } else if (Character.isJavaIdentifierStart(type.codePointAt(i))) {
                final int start = i;
                i = javaIdentifierEnd(type, i);

                // WHY toJavacName: "Str<U+200B>ing" is the name String to javac, so it means the shadowing type as well.
                // The qualified name keeps its spelling.
                if (!afterDot && shadowedJavaLangTypeNames.contains(toJavacName(type.substring(start, i)))) {
                    final int insertAt = angleDepth > 0 && annotationsStart >= 0 ? annotationsStart : start;
                    final String[] placedAnnotations = angleDepth == 0 && annotationsStart >= 0
                            ? placeFieldLevelAnnotations(type, annotationsStart, start, i, className, declaredTypeNames, normalizedRequestedImports,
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
     * {@link #qualifyShadowedJavaLangType(String, Set, String, Set, Set, Set)}. Each annotation is returned with the
     * whitespace and comments following it.
     *
     * @param type the generated field type
     * @param annotationsStart the start of the annotations
     * @param nameStart the start of the simple name
     * @param nameEnd the end of the simple name
     * @param className the generated class name
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param normalizedRequestedImports the normalized requested imports
     * @param typeUseOnlyBodyAnnotationNames the names of the annotations the additional body declares for type uses only
     * @return the annotations staying in front and the annotations going after the qualifier, or {@code null} if none goes
     *         after it
     */
    private static String[] placeFieldLevelAnnotations(final String type, final int annotationsStart, final int nameStart, final int nameEnd,
            final String className, final Set<String> declaredTypeNames, final Set<String> normalizedRequestedImports,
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
                    normalizedRequestedImports, typeUseOnlyBodyAnnotationNames);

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
            if (annotations.length() > 0 && Character.isJavaIdentifierPart(annotations.codePointBefore(annotations.length()))) {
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
     * the first segment of a qualified one) through an explicit import, including a static import of a member
     * annotation, in {@code normalizedRequestedImports}. A single-type import takes precedence over a static import of the
     * same simple name, which then names a method or field; of several such static imports, only one whose class loads
     * is used. Other qualified names are used as written. A simple
     * name that is not imported there (a type of the generated class's package, of an on-demand import or of
     * {@code java.lang}, whose annotations are all applicable to declarations) and a class neither the thread context
     * class loader nor this class's loader can load are not resolved, giving {@code false}. An annotation interface the
     * additional body declares at its top level, written by its simple name ({@code @A}) or qualified by the generated
     * class ({@code @<className>.A}), can't be loaded; its {@code @Target} is read from the body source instead (see
     * {@link #getTypeUseOnlyBodyAnnotationNames(List, String, Set, Set)}). Any other name beginning with the
     * generated class or a type the body declares gives {@code false}. Resolving never fails the generation: a class
     * whose {@code @Target} can't be read (a broken class, or malformed annotations) gives {@code false} as well.</p>
     *
     * @param writtenAnnotationName the annotation name as written, without whitespace
     * @param className the javac-normalized generated class name
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param normalizedRequestedImports the normalized requested imports
     * @param typeUseOnlyBodyAnnotationNames the names of the annotations the additional body declares for type uses only
     * @return {@code true} if the annotation is resolved and applicable to {@code TYPE_USE} but not to {@code FIELD}
     */
    private static boolean isTypeUseOnlyAnnotation(final String writtenAnnotationName, final String className, final Set<String> declaredTypeNames,
            final Set<String> normalizedRequestedImports, final Set<String> typeUseOnlyBodyAnnotationNames) {
        // WHY toJavacName: the names the body declares are held as javac reads them, and a class is loaded by that name.
        final String annotationName = toJavacName(writtenAnnotationName);
        final int firstDot = annotationName.indexOf('.');
        final String firstSegment = firstDot < 0 ? annotationName : annotationName.substring(0, firstDot);

        // The generated class and its member types shadow imports and obscure packages, and can't be loaded yet, so their
        // targets come from the body source.
        if (firstSegment.equals(className)) {
            return firstDot >= 0 && typeUseOnlyBodyAnnotationNames.contains(annotationName.substring(firstDot + 1));
        } else if (declaredTypeNames.contains(firstSegment)) {
            return firstDot < 0 && typeUseOnlyBodyAnnotationNames.contains(annotationName);
        }

        String importedName = null;
        List<String> staticImportedNames = null;

        final String suffix = "." + firstSegment;
        for (final String imported : normalizedRequestedImports) {
            if (imported.endsWith(suffix)) {
                if (imported.startsWith("static ")) {
                    // Nested annotations are implicitly static. Both import forms denote the same canonical type.
                    final String candidate = imported.substring("static ".length());
                    if (staticImportedNames == null) {
                        staticImportedNames = new ArrayList<>(1);
                    }
                    if (!staticImportedNames.contains(candidate)) {
                        staticImportedNames.add(candidate);
                    }
                } else {
                    if (importedName != null && !importedName.equals(imported)) {
                        return false; // ambiguous
                    }

                    importedName = imported;
                }
            }
        }

        // A static import also imports methods and fields, so one that names no loadable class is no competing type.
        // A single-type import wins: a static import of a different type with the same simple name does not compile.
        if (importedName == null && staticImportedNames != null) {
            if (staticImportedNames.size() == 1) {
                importedName = staticImportedNames.get(0);
            } else {
                for (final String candidate : staticImportedNames) {
                    if (loadClassByCanonicalNameQuietly(candidate) != null) {
                        if (importedName != null) {
                            return false; // ambiguous
                        }

                        importedName = candidate;
                    }
                }

                if (importedName == null) {
                    return false; // no importable type
                }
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
            // class, such as one with two @Target annotations. An annotation whose targets can't be read stays before the
            // qualifier.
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
     * {@code normalizedRequestedImports} certainly imports that class (see
     * {@link #isSimpleNameCertainlyImported(String, String, String, Set, Set)}), with one constant or a braced list
     * of constants, optionally after {@code value =}; and each constant must be written
     * {@code java.lang.annotation.ElementType.X}, {@code ElementType.X} when that class is certainly imported, or
     * {@code X} when {@code normalizedRequestedImports} lists {@code static java.lang.annotation.ElementType.X} (or
     * {@code .*}) and no other import of a member named {@code X}. Nothing is returned when the body declares a type
     * named {@code java} (such a body is rejected before generation anyway, see
     * {@link #checkEntityCodeConfig(String, EntityCodeConfig)}).</p>
     *
     * @param bodyHeads the heads of the members with a body, see {@link #splitTranslatedAdditionalClassBodyMembers(String)}
     * @param className the generated class name
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param normalizedRequestedImports the normalized requested imports
     * @return the names of the body's annotation interfaces for type uses only, possibly empty
     */
    private static Set<String> getTypeUseOnlyBodyAnnotationNames(final List<String> bodyHeads, final String className, final Set<String> declaredTypeNames,
            final Set<String> normalizedRequestedImports) {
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
                                    normalizedRequestedImports);
                        }

                        // A second @Target, or one that is not certainly java.lang.annotation.Target, is not interpreted.
                        understood = target == null
                                && (annotationName.equals("Target") ? targetImported : annotationName.equals("java.lang.annotation.Target"));
                        target = decl.substring(i, afterAnnotation);
                    }

                    i = afterAnnotation;
                } else {
                    final int tokenStart = i;

                    i = javaIdentifierEnd(decl, i);

                    understood = JAVA_CLASS_MODIFIERS.contains(decl.substring(tokenStart, i));
                }
            }

            if (understood && name != null && target != null && Strings.isValidJavaIdentifier(name)
                    && isTypeUseOnlyTarget(target, className, declaredTypeNames, normalizedRequestedImports)) {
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
     * {@link #getTypeUseOnlyBodyAnnotationNames(List, String, Set, Set)} for the forms that are understood.
     *
     * @param target the annotation source, with empty string and character literals
     * @param className the generated class name
     * @param declaredTypeNames the names of the types the additional body declares at its top level
     * @param normalizedRequestedImports the normalized requested imports
     * @return {@code false} if the annotation lists {@code FIELD}, doesn't list {@code TYPE_USE}, or is not understood
     */
    private static boolean isTypeUseOnlyTarget(final String target, final String className, final Set<String> declaredTypeNames,
            final Set<String> normalizedRequestedImports) {
        final int parenthesis = findJavaAnnotationArgumentsStart(target, 0);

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
                if (!isSimpleNameCertainlyImported("ElementType", "java.lang.annotation.ElementType", className, declaredTypeNames,
                        normalizedRequestedImports)) {
                    return false;
                }

                constant = element.substring("ElementType.".length());
            } else {
                constant = element;
                boolean imported = false;

                // A statically imported constant: a field of that name in the generated class would shadow it, but it
                // is no enum constant, so "@Target(X)" does not compile then.
                for (final String name : normalizedRequestedImports) {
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
        final ClassLoader contextClassLoader;
        final ClassLoader classClassLoader;

        try {
            contextClassLoader = Thread.currentThread().getContextClassLoader();
            classClassLoader = JdbcCodeGenerationUtil.class.getClassLoader();
        } catch (final SecurityException e) {
            return null;
        }

        return loadClassByCanonicalNameQuietly(canonicalName, contextClassLoader, classClassLoader);
    }

    /**
     * Loads the class of the given canonical name by the first of the given loaders that finds it.
     *
     * @param canonicalName the canonical class name
     * @param contextClassLoader the thread context class loader, or {@code null}
     * @param classClassLoader the loader of this class, or {@code null}
     * @return the class, or {@code null} if it can't be loaded for whatever reason
     */
    static Class<?> loadClassByCanonicalNameQuietly(final String canonicalName, final ClassLoader contextClassLoader, final ClassLoader classClassLoader) {
        final ClassLoader firstLoader = contextClassLoader == null ? classClassLoader : contextClassLoader;
        // A null loader is the bootstrap loader, which every other loader delegates to: it is tried only if there is no other.
        final ClassLoader[] loaders = classClassLoader == null || classClassLoader == firstLoader ? new ClassLoader[] { firstLoader }
                : new ClassLoader[] { firstLoader, classClassLoader };
        String name = canonicalName;

        while (true) {
            for (final ClassLoader loader : loaders) {
                try {
                    return Class.forName(name, false, loader);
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
     * Checks the parsed fields of one top-level member returned by {@link #splitTopLevelJavaMembers(String)} for
     * certain Lombok {@code @Data}/{@code @Builder} collisions with {@code java.lang.Object} methods.
     *
     * @param fields the fields parsed from one top-level member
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
    private static void checkAdditionalFieldsLombokCollisions(final List<AdditionalBodyField> fields, final Set<String> builderExemptNames,
            final boolean objectShadowed, final Set<String> lowerCaseDeclaredMethodNames, final String className) throws IllegalArgumentException {
        if (fields.isEmpty() || fields.get(0).isStatic() || fields.get(0).carriesLombokAccessorAnnotation()) {
            // All declarators from one member share static modifiers and annotations; skip re-parsing per variable.
            return;
        }

        for (final AdditionalBodyField field : fields) {
            // Lombok leaves initialized final fields out of the builder. A @Builder.Default field carries a Lombok accessor
            // annotation, so the declaration was skipped above.
            final boolean inBuilder = builderExemptNames != null && !builderExemptNames.contains(field.name()) && (!field.isFinal() || !field.initialized());
            checkLombokFieldMethodCollision(field.name(), field.type(), lowerCaseDeclaredMethodNames, inBuilder, objectShadowed, className, true);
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

        /** Lombok skips initialized final fields unless the builder supplies their default value. */
        boolean contributesConstructorArgument(final boolean generateBuilder, final String finalClassName, final Set<String> additionalMemberTypeNames,
                final Set<String> normalizedRequestedImports) {
            if (isStatic || name.startsWith("$")) {
                return false;
            }

            if (!isFinal || !initialized) {
                return true;
            }

            if (generateBuilder) {
                for (final String annotation : annotations) {
                    final String annotationName = getJavaAnnotationName(annotation);
                    // When the generated class itself is named Builder, lombok.Builder is omitted and @Builder.Default
                    // resolves to a nested Builder.Default rather than Lombok's annotation. Bare @Default only means
                    // lombok.Builder.Default when imported and not shadowed by the class, a member type, or another import.
                    if ("lombok.Builder.Default".equals(annotationName)
                            || ("Builder.Default".equals(annotationName) && !"Builder".equals(finalClassName)
                                    && !isSimpleNameImportedFromElsewhere("lombok.Builder", normalizedRequestedImports, false))
                            || ("Default".equals(annotationName)
                                    && isLombokBuilderDefaultImported(finalClassName, additionalMemberTypeNames, normalizedRequestedImports))) {
                        return true;
                    }
                }
            }

            return false;
        }
    }

    private static boolean isLombokBuilderDefaultImported(final String finalClassName, final Set<String> additionalMemberTypeNames,
            final Set<String> normalizedRequestedImports) {
        if ("Default".equals(finalClassName) || additionalMemberTypeNames.contains("Default")) {
            return false;
        }
        if (normalizedRequestedImports.contains("lombok.Builder.Default") || normalizedRequestedImports.contains("static lombok.Builder.Default")) {
            return true;
        }
        if (!normalizedRequestedImports.contains("lombok.Builder.*") && !normalizedRequestedImports.contains("static lombok.Builder.*")) {
            return false;
        }
        // Any explicit single-type or static import declaring simple name Default shadows on-demand lombok.Builder.* (JLS 7.5.1/7.5.3).
        for (final String imported : normalizedRequestedImports) {
            if (imported.endsWith(".Default")) {
                return false;
            }
        }
        return true;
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

            final int tokenEnd = javaIdentifierEnd(decl, 0);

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

        final List<String> declarators = splitJavaDeclarators(decl);
        final List<Tuple2<String, String>> fields;

        try {
            fields = parseAdditionalFieldDeclaration(decl, declarators);
        } catch (final IllegalArgumentException e) {
            return Collections.emptyList(); // not a field declaration this scan can interpret
        }

        final List<AdditionalBodyField> result = new ArrayList<>(fields.size());

        for (int i = 0; i < fields.size(); i++) {
            final Tuple2<String, String> field = fields.get(i);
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
     * count. The {@code toString} of Lombok's builder class prints every array field of the builder the same way
     * ({@code java.util.Arrays.toString(...)}), whatever methods the entity declares. When {@code builderToStringGenerated},
     * any array field that contributes a builder constructor argument counts, including annotated fields.</p>
     *
     * @param className the generated class name, for the message
     * @param javaFieldNames the names of the generated fields, as javac reads them
     * @param fieldTypes the emitted types of the generated fields, parallel to {@code javaFieldNames}
     * @param columnNames the column names of the generated fields, parallel to {@code javaFieldNames}
     * @param additionalFields the top-level fields recognized in the additional class body
     * @param additionalBody the top-level members of the additional class body (see
     *        {@link #splitTranslatedAdditionalClassBodyMembers(String)}), or {@code null} if there is none
     * @param tolerateImported whether the simple name {@code Tolerate} certainly denotes Lombok's annotation
     * @param builderToStringGenerated whether Lombok may generate the {@code toString} of the builder class: the builder
     *        is generated, and the additional body declares no builder class with a {@code toString} callable without arguments
     *        (see {@link #builderClassDeclaresToString(JavaMembers, String)})
     * @param additionalMemberTypeNames the names of the types the additional body declares at its top level, one of which may
     *        shadow the {@code Default} of {@code @Builder.Default}
     * @param normalizedRequestedImports the requested imports used to resolve {@code @Builder.Default}
     * @throws IllegalArgumentException if a field named {@code java} certainly breaks the code Lombok generates
     */
    private static void checkFieldNamedJavaObscuresNoPackage(final String className, final List<String> javaFieldNames, final List<String> fieldTypes,
            final List<String> columnNames, final List<AdditionalBodyField> additionalFields, final JavaMembers additionalBody, final boolean tolerateImported,
            final boolean builderToStringGenerated, final Set<String> additionalMemberTypeNames, final Set<String> normalizedRequestedImports)
            throws IllegalArgumentException {
        final int generatedIndex = javaFieldNames.indexOf("java");

        if (generatedIndex < 0 && (additionalFields.isEmpty() || additionalFields.stream().noneMatch(field -> "java".equals(field.name())))) {
            return; // no field named java: nothing to scan
        }

        boolean equalsGenerated = true;
        boolean toStringGenerated = true;

        if (additionalBody != null) {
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
                    // Lombok's canEqual. Next to "static boolean equals(Object a, Object b)" or "toString(int indent)" it
                    // still generates the methods that don't compile ("int cannot be dereferenced").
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

        // WHY the builder: its toString prints the builder's array fields with java.util.Arrays.toString(...) whatever
        // equals/hashCode/toString the entity declares.
        if (!equalsGenerated && !toStringGenerated && !builderToStringGenerated) {
            return;
        }

        final boolean dataPrintsArrays = equalsGenerated || toStringGenerated;
        String brokenBy = null;
        boolean brokenByBuilderOnly = false;

        for (int i = 0, size = fieldTypes.size(); i < size && brokenBy == null; i++) {
            // Lombok leaves a field whose name begins with '$' out of equals, hashCode and toString.
            if (javaFieldNames.get(i).startsWith("$")) {
                continue;
            }

            final String type = normalizeJavaType(fieldTypes.get(i));

            // A generated field is always a builder field (not static, final or initialized).
            if (type.endsWith("]") || (equalsGenerated && Strings.equalsAny(type, "float", "double"))) {
                brokenBy = "generated field '" + javaFieldNames.get(i) + "' of type '" + fieldTypes.get(i) + "'";
                brokenByBuilderOnly = type.endsWith("]") && !dataPrintsArrays;
            }
        }

        for (int i = 0, size = additionalFields.size(); i < size && brokenBy == null; i++) {
            final AdditionalBodyField field = additionalFields.get(i);

            if (field.isStatic() || field.name().startsWith("$")) {
                continue;
            }

            final String type = normalizeJavaType(field.type());
            final boolean plain = field.annotations().stream().noneMatch(JdbcCodeGenerationUtil::mayBeLombokAnnotation);

            if (type.endsWith("]")) {
                final boolean byData = plain && (toStringGenerated || (equalsGenerated && !field.isTransient()));

                // Entity exclusions do not affect the builder. @Builder.Default also includes initialized final fields.
                if (byData || (builderToStringGenerated
                        && field.contributesConstructorArgument(true, className, additionalMemberTypeNames, normalizedRequestedImports))) {
                    brokenBy = "additional field '" + field.name() + "' of type '" + field.type() + "'";
                    brokenByBuilderOnly = !byData;
                }
            } else if (plain && equalsGenerated && !field.isTransient() && Strings.equalsAny(type, "float", "double")) {
                brokenBy = "additional field '" + field.name() + "' of type '" + field.type() + "'";
            }
        }

        if (brokenBy != null) {
            // WHY equalsGenerated: when the body declares equals/hashCode, only a toString (of @Data or the builder)
            // breaks, through java.util.Arrays.toString(...); the equals/hashCode examples misled the reader.
            final boolean brokenByToStringOnly = brokenByBuilderOnly || !equalsGenerated;

            throw new IllegalArgumentException(
                    (generatedIndex >= 0 ? "Generated field 'java' for column '" + columnNames.get(generatedIndex) + "'" : "Additional field 'java'")
                            + " in entity class '" + className + "' obscures top-level package 'java' in the code Lombok "
                            + (brokenByBuilderOnly ? "@Builder" : "@Data") + " generates for " + brokenBy
                            + (brokenByToStringOnly ? " (such as java.util.Arrays.toString(...) or java.util.Arrays.deepToString(...))"
                                    : " (such as java.lang.Double.compare(...) or java.util.Arrays.equals(...))")
                            + (generatedIndex >= 0 ? ". Override EntityCodeConfig.fieldNameConverter or customFieldMappings"
                                    : ". Rename the field in EntityCodeConfig.additionalClassBodySource"));
        }
    }

    /**
     * Whether the builder class ({@code <className>Builder}) that the additional class body declares at its top level
     * declares a {@code toString} callable without arguments, so that Lombok's {@code @Builder} generates no
     * {@code toString} for it. The answer is {@code false} whenever that can't be told with confidence: the body declares
     * no such class or declares it more than once, its body is empty, left open or can't be split to its end, or its only
     * {@code toString} methods require arguments, or mention {@code Tolerate} (which may be Lombok's {@code @Tolerate}, for
     * which Lombok ignores the method). A {@code toString} of a nested type of the builder class doesn't count.
     *
     * <p>WHY: Lombok completes a builder class the body declares, and adds its {@code toString} (which prints the array
     * fields with {@code java.util.Arrays.toString(...)}) unless that class declares one.</p>
     *
     * @param body the top-level members of the additional class body, or {@code null} if there is none
     * @param builderClassName the javac-normalized builder class name
     * @return {@code true} if Lombok certainly generates no {@code toString} for the builder class
     */
    private static boolean builderClassDeclaresToString(final JavaMembers body, final String builderClassName) {
        if (body == null) {
            return false;
        }

        final List<String> bodyHeads = body.bodyHeads();
        int builderIndex = -1;

        for (int i = 0, size = bodyHeads.size(); i < size; i++) {
            final Matcher matcher = JAVA_TYPE_DECLARATION_PATTERN.matcher(blankJavaStringLiterals(bodyHeads.get(i)));

            while (matcher.find()) {
                if (builderClassName.equals(matcher.group(1))) {
                    // The class name need not end the declaration. Annotations and extends/implements clauses
                    // have no bearing on whether Lombok will find the builder's own toString().
                    if (builderIndex >= 0 || !matcher.group().startsWith("class")) {
                        return false;
                    }

                    builderIndex = i;
                }
            }
        }

        if (builderIndex < 0 || body.isEmptyBody(builderIndex)) {
            return false;
        }

        final int[] range = body.bodies().get(builderIndex);
        if (range[1] < 0) {
            return false;
        }

        final JavaMembers builderMembers = splitTopLevelJavaMembers(body.source().substring(range[0], range[1]));

        if (!builderMembers.complete()) {
            return false;
        }

        for (final List<String> sources : List.of(builderMembers.bodyHeads(), builderMembers.members())) {
            for (final String source : sources) {
                final String blanked = blankJavaStringLiterals(source);

                if (JAVA_TYPE_DECLARATION_PATTERN.matcher(blanked).find() || JAVA_TOLERATE_NAME_PATTERN.matcher(blanked).find()) {
                    continue; // a nested type, or a method Lombok may ignore
                }

                final String decl = stripLeadingAndInlineAnnotations(blanked);

                if ("toString".equals(getJavaMethodDeclarationName(decl)) && mayBeCallableWithoutArguments(decl, decl.indexOf('('))) {
                    return true;
                }
            }
        }

        return false;
    }

    /**
     * Whether the given annotation source is, or may be, a Lombok annotation: its name is {@code lombok.}-qualified, or
     * its first or last segment names a Lombok annotation that may exclude a field from the generated {@code equals},
     * {@code hashCode} or {@code toString} ({@code EqualsAndHashCode.Exclude}, {@code ToString.Exclude}, {@code Exclude},
     * ...), or change how it is used there ({@code Getter}).
     *
     * @param annotation the annotation source, beginning with {@code @}
     * @return {@code true} if the field is excluded from the {@code @Data} part of {@link #checkFieldNamedJavaObscuresNoPackage}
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
     * Returns the name of the method (excluding constructors) a top-level member (or the head of a member with a body)
     * declares: the identifier before the first parenthesis after its annotations, unless a {@code =} precedes it (a field
     * initializer) or the declaration has no return type (a constructor, which never suppresses Lombok-generated methods).
     *
     * @param member the member source, or the head of a member with a body
     * @return the declared method name, or {@code null} if the member declares no method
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

        // A method whose full name merely ends in getClass cannot suppress Lombok's getter.
        final int start = javaIdentifierStart(decl, end);
        if (start >= end || isConstructorDeclaration(decl, start)) {
            return null;
        }
        return decl.substring(start, end);
    }

    /** Constructors have no return type: only optional access modifiers and type parameters precede the name. */
    private static boolean isConstructorDeclaration(final String decl, final int nameStart) {
        int i = 0;

        while (i < nameStart) {
            while (i < nameStart && Character.isWhitespace(decl.charAt(i))) {
                i++;
            }

            if (i >= nameStart) {
                return true;
            }

            if (decl.charAt(i) == '<') {
                int depth = 1;
                i++;

                while (i < nameStart && depth > 0) {
                    final char ch = decl.charAt(i++);

                    if (ch == '<') {
                        depth++;
                    } else if (ch == '>') {
                        depth--;
                    }
                }

                if (depth != 0) {
                    return false;
                }

                continue;
            }

            final int tokenEnd = javaIdentifierEnd(decl, i);

            if (tokenEnd == i) {
                return false;
            }

            final String token = decl.substring(i, tokenEnd);

            if (!"public".equals(token) && !"protected".equals(token) && !"private".equals(token)) {
                return false;
            }

            i = tokenEnd;
        }

        return true;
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
     * Returns the name of the given annotation source (beginning with {@code @}), without whitespace or comments, such as
     * {@code lombok.Getter}.
     *
     * @param annotation the annotation source
     * @return the annotation name
     */
    private static String getJavaAnnotationName(final String annotation) {
        final int parenthesis = findJavaAnnotationArgumentsStart(annotation, 0);
        final String rawName = parenthesis < 0 ? annotation.substring(1) : annotation.substring(1, parenthesis);

        return WHITESPACE_PATTERN.matcher(stripJavaTypeComments(rawName)).replaceAll("");
    }

    /**
     * Returns the given Java type source without comments, annotations and whitespace, such as {@code java.lang.Object}
     * or {@code long[]}.
     *
     * @param type the type source
     * @return the normalized type
     */
    private static String normalizeJavaType(final String type) {
        // WHY the comments: a fieldTypeConverter may return "long /* epoch millis */", which is the type long.
        return WHITESPACE_PATTERN.matcher(stripLeadingAndInlineAnnotations(stripJavaTypeComments(type))).replaceAll("");
    }

    /**
     * Replaces each comment of a type source by a space; comment markers inside the string, text block, and character
     * literals of its annotation arguments are kept. Unlike {@link #stripJavaComments(String)}, the source may span lines:
     * a line comment ends at its line terminator.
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

            // WHY: annotation arguments in a type source may contain text blocks (Java 15+); handling """ before '"'
            // prevents unescaped quotes inside a text block from desynchronizing string scanning and eating comment
            // markers inside the text block or leaving trailing comments unstripped after it.
            if (type.startsWith("\"\"\"", i)) {
                final int end = skipJavaTextBlock(type, i);
                sb.append(type, i, end);
                i = end;
            } else if (ch == '"' || ch == '\'') {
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
     * Rejects a custom field type that cannot be named in Java source, whatever the package it is used in.
     *
     * @param fieldType the custom field type; {@code null} means no custom type
     * @throws IllegalArgumentException if {@code fieldType} is {@code void.class} or lacks a canonical name
     */
    private static void checkCustomFieldType(final Class<?> fieldType) throws IllegalArgumentException {
        if (fieldType == null) {
            return;
        }

        if (fieldType == void.class) {
            throw new IllegalArgumentException("FieldMapping.fieldType cannot be void.class");
        }

        if (fieldType.getCanonicalName() == null) {
            throw new IllegalArgumentException("FieldMapping.fieldType must have a canonical name: " + fieldType);
        }
    }

    /**
     * Rejects a custom field type that the generated source cannot access or name, for a mapping applied to a generated field.
     *
     * <p>A type in the unnamed package has no qualified name, so in the generated source its simple name (or that of its
     * outermost class) must not mean the generated class, a member type of the additional body or an imported type.</p>
     *
     * @param fieldType the type of a {@code FieldMapping}; {@code null} means no custom type
     * @param packageName the package the entity is generated into ({@code ""} for the unnamed package)
     * @param finalClassName the generated class name
     * @param additionalMemberTypeNames the names of the types the additional body declares at its top level
     * @param normalizedRequestedImports the normalized requested imports
     * @throws IllegalArgumentException if {@code fieldType} is not accessible from {@code packageName} (a type, or array
     *         component type, in the unnamed package is not accessible from a named package), or is a shadowed type of the
     *         unnamed package
     */
    private static void checkCustomFieldTypeAccessible(final Class<?> fieldType, final String packageName, final String finalClassName,
            final Set<String> additionalMemberTypeNames, final Set<String> normalizedRequestedImports) throws IllegalArgumentException {
        if (fieldType == null) {
            return;
        }

        Class<?> componentType = fieldType;

        while (componentType.isArray()) {
            componentType = componentType.getComponentType();
        }

        if (componentType.isPrimitive()) {
            return;
        }

        final boolean samePackage = packageName.equals(componentType.getPackageName());

        // WHY: a type in the unnamed package can't be imported or named from a named package (JLS 7.5), even when public,
        // so the generated entity did not compile.
        if (!samePackage && componentType.getPackageName().isEmpty()) {
            throw new IllegalArgumentException("FieldMapping.fieldType in the unnamed package can't be referenced from generated source in package '"
                    + packageName + "': " + fieldType.getCanonicalName());
        }

        Class<?> outermostType = componentType;

        for (Class<?> enclosingType = componentType; enclosingType != null; enclosingType = enclosingType.getEnclosingClass()) {
            final int modifiers = enclosingType.getModifiers();

            if (!Modifier.isPublic(modifiers) && (!samePackage || Modifier.isPrivate(modifiers))) {
                throw new IllegalArgumentException(
                        "FieldMapping.fieldType must be accessible from generated source in package '" + packageName + "': " + fieldType.getCanonicalName());
            }

            outermostType = enclosingType;
        }

        if (componentType.getPackageName().isEmpty()) {
            final String outermostName = outermostType.getSimpleName();

            if (outermostName.equals(finalClassName)) {
                throw new IllegalArgumentException("Generated class name '" + finalClassName + "' collides with FieldMapping.fieldType '"
                        + fieldType.getCanonicalName() + "' in the unnamed package. Configure EntityCodeConfig.className with a different name");
            }

            if (additionalMemberTypeNames.contains(outermostName)) {
                throw new IllegalArgumentException("Additional member type '" + outermostName + "' shadows FieldMapping.fieldType '"
                        + fieldType.getCanonicalName() + "' in the unnamed package. Rename the type in EntityCodeConfig.additionalClassBodySource");
            }

            final String shadowingImport = findShadowingImport(outermostName, packageName, normalizedRequestedImports);

            if (shadowingImport != null) {
                throw new IllegalArgumentException("Imported type '" + shadowingImport + "' shadows FieldMapping.fieldType '" + fieldType.getCanonicalName()
                        + "' in the unnamed package. Remove the conflicting import from EntityCodeConfig.classNamesToImport");
            }
        }
    }

    /**
     * Generates an entity class from the column metadata of the given result set.
     * Primary keys are auto-detected from database metadata when no configured id field matches.
     * SQL identifier delimiters are decoded before the lookup; unquoted parts follow the database's identifier case-folding rules.
     * A two-part name is looked up as {@code schema.table}, or as {@code catalog.table} on databases that support catalogs but not
     * schemas in table definitions (for example MySQL). Generated names follow result labels, including
     * aliases. Primary-key detection uses the physical column name and its table of origin when available.
     *
     * @param entityName the entity or table name: with surrounding whitespace and control characters removed, it is emitted as the {@code @Table}
     *        name and passed to the field name/type converters; it is also the source of the class name unless {@code config.className} is set, and
     *        the name primary keys are looked up under when no configured id field matches a generated field
     * @param rs the result set whose column metadata defines the generated fields
     * @param config the configuration for customizing the generated entity class. If {@code null}, default configuration is used
     * @return the generated entity class as a string containing the complete Java source code
     * @throws IllegalArgumentException if {@code entityName} is {@code null}, blank or only whitespace and control characters,
     *         {@code rs} is {@code null}, or {@code config} or the column metadata cannot produce valid Java source (see the class
     *         description)
     * @throws UncheckedSQLException if reading {@code rs}'s column metadata fails, or if looking up the primary-key metadata through the
     *         statement/connection behind {@code rs} fails
     * @throws UncheckedIOException if {@code config.srcDir} is set and writing the generated source file fails
     */
    static String generateEntityClass(final String entityName, final ResultSet rs, final EntityCodeConfig config)
            throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        checkEntityNameNotBlank(entityName, cs.entityName);
        N.checkArgNotNull(rs, cs.rs);

        return generateEntityClass(entityName, rs, null, null, checkEntityCodeConfig(entityName, config));
    }

    /**
     * The configured table, column or id annotation, and how the generated source names it.
     *
     * @param annotationClass the annotation class
     * @param className its canonical name
     * @param simpleName the simple name of the built-in annotations of its kind: {@code Table}, {@code Column} or {@code Id}
     * @param builtIn whether it is abacus's or JPA's annotation of that kind; a custom one is always emitted fully qualified
     * @param javaPersistence whether it is the {@code javax.persistence} or {@code jakarta.persistence} annotation
     * @param simpleNameTaken whether a requested import or a member type claims the simple name of the built-in annotation
     * @param classNamedAlike whether the generated class has the simple name of the built-in annotation
     * @param emittedName the simple or fully qualified name to emit
     */
    private record EntityAnnotation(Class<? extends Annotation> annotationClass, String className, String simpleName, boolean builtIn, boolean javaPersistence,
            boolean simpleNameTaken, boolean classNamedAlike, String emittedName) {
    }

    /** The configured annotations and the names, simple or fully qualified, to emit for the other built-in types. */
    private record AnnotationNames(EntityAnnotation table, EntityAnnotation column, EntityAnnotation id, String readOnlyAnnotationName,
            String nonUpdatableAnnotationName, String typeAnnotationName, String jsonXmlConfigAnnotationName, String namingPolicyTypeName,
            String enumTypeTypeName) {
    }

    /**
     * The columns of the result and the fields generated for them. The arrays hold every result column in JDBC order; the
     * lists are parallel and hold only the columns that are not excluded.
     *
     * @param rawColumnNames the label of each column, or its name if it has none
     * @param physicalNames the physical column names read so far; {@code null} for a column with a label
     * @param exactColumnNames the distinct elements of {@code rawColumnNames}
     * @param candidateFieldNames the field name of each column; {@code null} for an excluded one
     * @param columnNameList the names of the emitted columns
     * @param columnClassNameList the emitted field types
     * @param fieldNameList the field names as configured or converted, which the selectors are matched against
     * @param javaFieldNameList the field names as javac reads them, which are emitted
     * @param classMappedFieldNames the names (as in {@code fieldNameList}) of the fields whose type is a mapped class
     */
    private record GeneratedColumns(String[] rawColumnNames, String[] physicalNames, Set<String> exactColumnNames, String[] candidateFieldNames,
            List<String> columnNameList, List<String> columnClassNameList, List<String> fieldNameList, List<String> javaFieldNameList,
            Set<String> classMappedFieldNames) {
    }

    private record PreparedImportsAndAnnotations(List<Collection<String>> importGroups, Set<String> emittedNormalizedImports, List<String> classAnnotations,
            Set<String> memberTypeNames) {
    }

    /**
     * Generates an entity class from column metadata obtained either from an executed result set or from a prepared
     * statement that was described without being executed.
     *
     * @param entityName the entity or table name: with surrounding whitespace and control characters removed, it is emitted as the {@code @Table}
     *        name and passed to the field name/type converters; it is also the source of the class name unless {@code config.className} is set, and
     *        the name primary keys are looked up under when no configured id field matches a generated field
     * @param rs the executed result set, or {@code null} when {@code preparedMetadata} is supplied
     * @param preparedMetadata the statement metadata and previously read column types, or {@code null} to read them from {@code rs}
     * @param sourceConnection the connection used for the primary-key lookup, or {@code null} to use the connection of
     *        {@code rs}'s statement; required when {@code rs} is {@code null} for primary keys to be detected
     * @param validatedConfig the configuration and pre-parsed body/import structures returned by
     *        {@link #checkEntityCodeConfig(String, EntityCodeConfig)}
     * @return the generated entity class as a string containing the complete Java source code
     * @throws IllegalArgumentException if the column metadata or configuration cannot produce valid Java source
     * @throws UncheckedSQLException if reading the column metadata or looking up the primary-key metadata fails
     * @throws UncheckedIOException if {@code config.srcDir} is set and writing the generated source file fails
     */
    private static String generateEntityClass(final String entityName, final ResultSet rs, final PreparedColumns preparedMetadata,
            final Connection sourceConnection, final ValidatedEntityConfig validatedConfig)
            throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        final EntityCodeConfig configToUse = validatedConfig.config();
        // Already validated and normalized by checkEntityCodeConfig (including the parsed additional class body and imports).
        final String finalClassName = validatedConfig.finalClassName();
        final String packageName = validatedConfig.packageName();
        final String srcDir = configToUse.getSrcDir();
        final ConfiguredNames selectors = validatedConfig.selectors();
        final Map<String, String> requestedImports = validatedConfig.requestedImports();
        final Set<String> normalizedRequestedImports = requestedImports.keySet();
        // The single normalized entity name used for @Table, the converters and the primary-key lookup (deriveClassName
        // normalizes the same way): the @Table name must be the table the PK lookup searched, or a name that differs only in
        // a stripped character would emit @Table("users") but look up (and derive the class name from) U+0001 + "users".
        final String strippedEntityName = stripSurroundingWhitespaceAndControlChars(entityName);
        final Set<String> additionalMemberTypeNames = validatedConfig.additionalMemberTypeNames();
        final AnnotationNames annotations = resolveAnnotationNames(configToUse, finalClassName, normalizedRequestedImports, additionalMemberTypeNames);
        final Set<String> shadowedJavaLangTypeNames = getShadowedJavaLangTypeNames(additionalMemberTypeNames, normalizedRequestedImports);

        try {
            final ResultSetMetaData rsmd = preparedMetadata == null ? JdbcUtil.requireColumnMetadata(rs) : preparedMetadata.metadata();
            final int columnCount = preparedMetadata == null ? rsmd.getColumnCount() : preparedMetadata.classNames().length;
            final MemberTypeScope memberTypes = additionalMemberTypeNames.isEmpty() ? null : new MemberTypeScope(validatedConfig);
            final GeneratedColumns columns = extractGeneratedColumns(rsmd, columnCount, preparedMetadata, validatedConfig, strippedEntityName, annotations,
                    shadowedJavaLangTypeNames, memberTypes);

            final boolean needsFieldLookup = !selectors.ids().isEmpty() || !selectors.readOnly().isEmpty() || !selectors.nonUpdatable().isEmpty()
                    || N.notEmpty(configToUse.getFieldTypeAnnotationArguments());
            final Set<String> exactFieldNames = needsFieldLookup ? new HashSet<>(columns.fieldNameList()) : Collections.emptySet();
            final FieldSelectors ids = FieldSelectors.of(selectors.ids(), columns.exactColumnNames(), exactFieldNames);
            final FieldSelectors readOnly = FieldSelectors.of(selectors.readOnly(), columns.exactColumnNames(), exactFieldNames);
            final FieldSelectors nonUpdatable = FieldSelectors.of(selectors.nonUpdatable(), columns.exactColumnNames(), exactFieldNames);
            final TypeArguments typeArguments = TypeArguments.of(configToUse.getFieldTypeAnnotationArguments(), columns.exactColumnNames(), exactFieldNames);

            final Set<String> idFieldNames = resolvePrimaryKeyFieldNames(rs, rsmd, columnCount, sourceConnection, strippedEntityName, columns, ids);
            final boolean emitsAnyId = !idFieldNames.isEmpty();

            final String classBody = emitEntityClassBody(validatedConfig, strippedEntityName, annotations, columns, idFieldNames, readOnly, nonUpdatable,
                    typeArguments, shadowedJavaLangTypeNames);

            final PreparedImportsAndAnnotations prepared = collectImportsAndLombokAnnotations(validatedConfig, annotations, columns, classBody, emitsAnyId);

            // Checked on the final (pruned) import list, before anything is written to srcDir.
            checkGeneratedClassNameCollision(finalClassName, packageName, prepared.emittedNormalizedImports(), configToUse.isGeneratePropNameTable());
            checkUnnamedPackageAnnotationShadowing(annotations, !columns.columnNameList().isEmpty(), emitsAnyId, Strings.nullToEmpty(packageName),
                    prepared.emittedNormalizedImports(), prepared.memberTypeNames());
            checkGeneratedClassNameShadowsOrObscuresTypes(finalClassName, columns.fieldNameList(), columns.columnClassNameList(),
                    columns.classMappedFieldNames(), validatedConfig, memberTypes, prepared.memberTypeNames(), configToUse.isGeneratePropNameTable());

            final String result = assembleEntitySource(packageName, prepared.importGroups(), prepared.classAnnotations(), classBody);

            if (Strings.isNotEmpty(srcDir)) {
                writeEntitySourceFile(srcDir, packageName, finalClassName, result);
            }

            JdbcUtil.logSafely(() -> logger.debug("Generated entity class(className={}, columns={})", finalClassName, columns.fieldNameList().size()));

            return result;
        } catch (final SQLException e) {
            JdbcFailures.logBeforeThrowing(() -> logger.warn(e, "Failed to generate entity class(entityName={}, className={})", entityName, finalClassName), e);
            throw new UncheckedSQLException(e);
        } catch (final IOException e) {
            JdbcFailures.logBeforeThrowing(
                    () -> logger.warn(e, "Failed to write generated entity class(entityName={}, className={}, srcDir={})", entityName, finalClassName, srcDir),
                    e);
            throw new UncheckedIOException(e);
        }
    }

    private static AnnotationNames resolveAnnotationNames(final EntityCodeConfig configToUse, final String finalClassName,
            final Set<String> normalizedRequestedImports, final Set<String> additionalMemberTypeNames) {
        // Inside the class body, a member type shadows the import of its simple name as well (JLS 6.4.1).
        // Class-level annotations (@Table, @JsonXmlConfig and Lombok's) precede the body, so they keep simple names.
        final EntityAnnotation table = resolveEntityAnnotation(configToUse.getTableAnnotationClass(), Table.class, finalClassName, normalizedRequestedImports,
                Collections.emptySet());
        final EntityAnnotation column = resolveEntityAnnotation(configToUse.getColumnAnnotationClass(), Column.class, finalClassName,
                normalizedRequestedImports, additionalMemberTypeNames);
        final EntityAnnotation id = resolveEntityAnnotation(configToUse.getIdAnnotationClass(), Id.class, finalClassName, normalizedRequestedImports,
                additionalMemberTypeNames);
        final String readOnlyAnnotationName = simpleNameUnlessTaken(READ_ONLY_CLASS_NAME, normalizedRequestedImports, finalClassName,
                additionalMemberTypeNames);
        final String nonUpdatableAnnotationName = simpleNameUnlessTaken(NON_UPDATABLE_CLASS_NAME, normalizedRequestedImports, finalClassName,
                additionalMemberTypeNames);
        final String typeAnnotationName = simpleNameUnlessTaken(TYPE_CLASS_NAME, normalizedRequestedImports, finalClassName, additionalMemberTypeNames);
        final String jsonXmlConfigAnnotationName = simpleNameUnlessTaken(JSON_XML_CONFIG_CLASS_NAME, normalizedRequestedImports, finalClassName,
                Collections.emptySet());
        final String namingPolicyTypeName = simpleNameUnlessTaken(NAMING_POLICY_CLASS_NAME, normalizedRequestedImports, finalClassName, Collections.emptySet());
        final String enumTypeTypeName = simpleNameUnlessTaken(ENUM_TYPE_CLASS_NAME, normalizedRequestedImports, finalClassName, Collections.emptySet());

        return new AnnotationNames(table, column, id, readOnlyAnnotationName, nonUpdatableAnnotationName, typeAnnotationName, jsonXmlConfigAnnotationName,
                namingPolicyTypeName, enumTypeTypeName);
    }

    /**
     * Resolves how the table, column or id annotation is named in the generated source.
     *
     * <p>When {@code classNamesToImport} imports another type of the built-in annotation's simple name (e.g.
     * {@code org.hibernate.annotations.Table}), the built-in import is left out (two single-type imports of one simple name
     * don't compile, JLS 7.5.1) and the generator's own uses are emitted fully qualified. A requested
     * {@code Table}/{@code Column}/{@code Id} of another built-in family is not such a type: competing built-in imports are
     * dropped in favor of the selected annotation.</p>
     *
     * @param configuredClass the configured annotation class, or {@code null} for the default
     * @param defaultClass abacus's annotation of that kind
     * @param finalClassName the generated class name
     * @param normalizedRequestedImports the normalized requested imports
     * @param shadowingMemberTypeNames the member types in scope where the annotation is emitted
     * @return the resolved annotation
     */
    private static EntityAnnotation resolveEntityAnnotation(final Class<? extends Annotation> configuredClass, final Class<? extends Annotation> defaultClass,
            final String finalClassName, final Set<String> normalizedRequestedImports, final Set<String> shadowingMemberTypeNames) {
        final Class<? extends Annotation> annotationClass = configuredClass == null ? defaultClass : configuredClass;
        final String className = ClassUtil.getCanonicalClassName(annotationClass);
        final String simpleName = defaultClass.getSimpleName();
        final boolean javaPersistence = ("javax.persistence." + simpleName).equals(className) || ("jakarta.persistence." + simpleName).equals(className);
        final boolean builtIn = javaPersistence || defaultClass.getCanonicalName().equals(className);
        final boolean simpleNameTaken = builtIn
                && (isSimpleNameImportedFromElsewhere(className, normalizedRequestedImports, true) || shadowingMemberTypeNames.contains(simpleName));
        final boolean classNamedAlike = builtIn && simpleName.equals(finalClassName);

        return new EntityAnnotation(annotationClass, className, simpleName, builtIn, javaPersistence, simpleNameTaken, classNamedAlike,
                builtIn && !simpleNameTaken && !classNamedAlike ? simpleName : className);
    }

    private static GeneratedColumns extractGeneratedColumns(final ResultSetMetaData rsmd, final int columnCount, final PreparedColumns preparedMetadata,
            final ValidatedEntityConfig validatedConfig, final String strippedEntityName, final AnnotationNames annotations,
            final Set<String> shadowedJavaLangTypeNames, final MemberTypeScope memberTypes) throws SQLException {
        final EntityCodeConfig configToUse = validatedConfig.config();
        final String finalClassName = validatedConfig.finalClassName();
        final String packageName = validatedConfig.packageName();
        final Set<String> additionalMemberTypeNames = validatedConfig.additionalMemberTypeNames();
        final Set<String> normalizedRequestedImports = validatedConfig.requestedImports().keySet();
        final BiFunction<String, String, String> fieldNameConverter = N.defaultIfNull(configToUse.getFieldNameConverter(), (tn, cn) -> Strings.toCamelCase(cn));
        final QuadFunction<String, String, String, String, String> fieldTypeConverter = configToUse.getFieldTypeConverter();
        final Map<String, EntityCodeConfig.FieldMapping> customFieldMappingMap = N.toMap(N.nullToEmpty(configToUse.getCustomFieldMappings()),
                mapping -> mapping.columnName().toLowerCase(Locale.ROOT));
        final Set<String> excludedFields = validatedConfig.selectors().excluded();

        final List<String> columnNameList = new ArrayList<>(columnCount);
        final List<String> columnClassNameList = new ArrayList<>(columnCount);
        final List<String> fieldNameList = new ArrayList<>(columnCount);
        final List<String> javaFieldNameList = new ArrayList<>(columnCount);
        // A mapped class is a compiled type, never a member type of the generated class.
        final Set<String> classMappedFieldNames = new HashSet<>();
        final Map<String, String> javaFieldNameToColumnName = new HashMap<>();

        final String[] rawColumnNames = new String[columnCount];
        final String[] physicalNames = new String[columnCount];
        final Set<String> exactColumnNames = N.newHashSet(columnCount);

        for (int i = 1; i <= columnCount; i++) {
            // Prefer the column label: per JDBC it is the SQL alias when one is specified and the column
            // name otherwise, which is what query-result mapping keys on (see JdbcUtil.getColumnLabels).
            // Read it once per column: drivers may round-trip to the server per metadata call.
            final int index = i;
            final String columnLabel = optionalMetadata(() -> rsmd.getColumnLabel(index));
            final String columnName;
            if (Strings.isEmpty(columnLabel)) {
                columnName = rsmd.getColumnName(i);
                physicalNames[i - 1] = columnName;
            } else {
                columnName = columnLabel;
            }

            if (Strings.isBlank(columnName)) {
                throw new IllegalArgumentException("Column at index " + i + " has a null or blank name/label");
            }

            rawColumnNames[i - 1] = columnName;
            exactColumnNames.add(columnName);
        }

        final EntityCodeConfig.FieldMapping[] customFieldMappings = customFieldMappingMap.isEmpty() ? null : new EntityCodeConfig.FieldMapping[columnCount];
        final String[] candidateFieldNames = new String[columnCount];
        final boolean hasExclusions = !N.isEmpty(excludedFields);
        final Set<String> exactCandidateFieldNames = hasExclusions ? N.newHashSet(columnCount) : Collections.emptySet();

        // Resolve every column's field name before the exclusion pass, so the case-insensitive fallback of excludedFields
        // can skip a selector that exactly names a field, like the idFields/readOnlyFields/nonUpdatableFields matching does.
        for (int i = 1; i <= columnCount; i++) {
            final String columnName = rawColumnNames[i - 1];

            EntityCodeConfig.FieldMapping customFieldMapping = null;
            if (customFieldMappings != null) {
                customFieldMapping = customFieldMappingMap.get(columnName.toLowerCase(Locale.ROOT));
                if (customFieldMapping == null) {
                    customFieldMapping = customFieldMappingMap.get(Strings.toCamelCase(columnName).toLowerCase(Locale.ROOT));
                }
                customFieldMappings[i - 1] = customFieldMapping;
            }

            final String fieldName = customFieldMapping == null || Strings.isEmpty(customFieldMapping.fieldName())
                    ? fieldNameConverter.apply(strippedEntityName, columnName)
                    : customFieldMapping.fieldName();
            candidateFieldNames[i - 1] = fieldName;

            if (hasExclusions && fieldName != null) {
                exactCandidateFieldNames.add(fieldName);
            }
        }

        final FieldSelectors exclusions = FieldSelectors.of(excludedFields, exactColumnNames, exactCandidateFieldNames);
        for (int i = 1; i <= columnCount; i++) {
            final String columnName = rawColumnNames[i - 1];
            final EntityCodeConfig.FieldMapping customFieldMapping = customFieldMappings == null ? null : customFieldMappings[i - 1];
            final String fieldName = candidateFieldNames[i - 1];

            if (exclusions.matches(fieldName, columnName)) {
                candidateFieldNames[i - 1] = null; // Keep JDBC indexes aligned for primary-key discovery.
                continue;
            }

            if (annotations.column().builtIn() && !columnName.equals(Strings.strip(columnName))) {
                throw new IllegalArgumentException(
                        "Column '" + columnName + "' has leading or trailing whitespace, which is rejected by @" + annotations.column().emittedName());
            }

            // WHY validate fieldName before duplicate tracking / custom type checks / fieldTypeConverter: an invalid
            // or null fieldName must report the identifier error directly rather than colliding on null/invalid keys
            // or invoking user callbacks (fieldTypeConverter) with an invalid name.
            // javac ignores identifier-ignorable characters (JLS 3.8); validate and emit the name javac reads. Checked before
            // the name as spelled, so the message shows the keyword that those invisible characters hide.
            final String javaFieldName = toJavacName(fieldName);

            if (javaFieldName != fieldName && !javaFieldName.isEmpty() && !Strings.isValidJavaIdentifier(javaFieldName)) { //NOSONAR same instance: the name has no such character
                throw new IllegalArgumentException("Generated field name for column '" + columnName + "' is read by javac as '" + javaFieldName
                        + "' (its identifier-ignorable characters are ignored), which is not a valid Java identifier. Override "
                        + "EntityCodeConfig.fieldNameConverter or customFieldMappings");
            }

            if (!Strings.isValidJavaIdentifier(fieldName)) {
                throw new IllegalArgumentException("Generated field name '" + fieldName + "' for column '" + columnName
                        + "' is not a valid Java identifier. Override EntityCodeConfig.fieldNameConverter or customFieldMappings");
            }

            final String previousColumnName = javaFieldNameToColumnName.putIfAbsent(javaFieldName, columnName);
            if (previousColumnName != null) {
                final boolean exact = fieldNameList.contains(fieldName);
                final String detail = exact ? "" : " (identifier-ignorable characters are ignored by javac)";
                throw new IllegalArgumentException("Columns '" + previousColumnName + "' and '" + columnName + "' both map to generated field '"
                        + (exact ? fieldName : javaFieldName) + "'" + detail + ". Configure distinct names with fieldNameConverter or customFieldMappings");
            }

            final String fieldType;
            if (customFieldMapping != null && customFieldMapping.fieldType() != null) {
                checkCustomFieldTypeAccessible(customFieldMapping.fieldType(), Strings.nullToEmpty(packageName), finalClassName, additionalMemberTypeNames,
                        normalizedRequestedImports);
                fieldType = mapColumnClassName(ClassUtil.getCanonicalClassName(customFieldMapping.fieldType()), true, configToUse);
                classMappedFieldNames.add(fieldName);
            } else {
                final String declaredType = getColumnClassName(rsmd, i, preparedMetadata);
                fieldType = mapColumnClassName(
                        fieldTypeConverter == null ? declaredType : fieldTypeConverter.apply(strippedEntityName, fieldName, columnName, declaredType), false,
                        configToUse);
            }

            final String columnClassName = qualifyShadowedJavaLangType(fieldType, shadowedJavaLangTypeNames, finalClassName, additionalMemberTypeNames,
                    normalizedRequestedImports, validatedConfig.typeUseOnlyBodyAnnotationNames());
            // A converter may name a type nested in a member type of the body; a mapped class is never one.
            checkPackageNotObscuredByMemberTypes(additionalMemberTypeNames, classMappedFieldNames.contains(fieldName) ? null : memberTypes, finalClassName,
                    columnClassName, "type of generated field '" + javaFieldName + "'");
            checkLombokFieldMethodCollision(javaFieldName, columnClassName, validatedConfig.lowerCaseAdditionalMethodNames(),
                    validatedConfig.builderExemptNames() != null && !validatedConfig.builderExemptNames().contains(javaFieldName),
                    "Object".equals(finalClassName), finalClassName, false);

            columnNameList.add(columnName);
            fieldNameList.add(fieldName);
            javaFieldNameList.add(javaFieldName);
            columnClassNameList.add(columnClassName);
        }

        // Check only emitted columns and top-level fields. An excluded column can be replaced by hand,
        // and a nested type has its own field namespace.
        for (final AdditionalBodyField field : validatedConfig.topLevelFields()) {
            final String columnName = javaFieldNameToColumnName.get(field.name());

            if (columnName != null) {
                throw new IllegalArgumentException("Additional field '" + field.name() + "' duplicates the field generated for column '" + columnName
                        + "' in entity class '" + finalClassName + "'. Rename the field or exclude the column");
            }
        }

        if (configToUse.isGeneratePropNameTable() && additionalMemberTypeNames.contains(X)) {
            throw new IllegalArgumentException("Additional member type '" + X + "' duplicates the property-name interface in entity class '" + finalClassName
                    + "'. Rename the member type or disable generatePropNameTable");
        }

        checkFieldNamedJavaObscuresNoPackage(finalClassName, javaFieldNameList, columnClassNameList, columnNameList, validatedConfig.topLevelFields(),
                validatedConfig.additionalBody(), validatedConfig.tolerateImported(),
                configToUse.isGenerateBuilder() && !builderClassDeclaresToString(validatedConfig.additionalBody(), finalClassName + "Builder"),
                additionalMemberTypeNames, normalizedRequestedImports);

        return new GeneratedColumns(rawColumnNames, physicalNames, exactColumnNames, candidateFieldNames, columnNameList, columnClassNameList, fieldNameList,
                javaFieldNameList, classMappedFieldNames);
    }

    /**
     * Returns the names (as in {@code fieldNameList}) of the fields emitted with the id annotation: those the configured id
     * selectors match or, if there is none, those of the primary-key columns the database metadata reports for the table.
     */
    private static Set<String> resolvePrimaryKeyFieldNames(final ResultSet rs, final ResultSetMetaData rsmd, final int columnCount,
            final Connection sourceConnection, final String strippedEntityName, final GeneratedColumns columns, final FieldSelectors ids) throws SQLException {
        // Configured IDs can name Java fields or database columns. Resolve them in column order so a
        // selector shared by two columns keeps its documented first match.
        final Set<String> idFieldNames = new HashSet<>();
        final List<String> columnNameList = columns.columnNameList();
        final List<String> fieldNameList = columns.fieldNameList();

        for (int i = 0; i < columnNameList.size() && !ids.isEmpty(); i++) {
            if (ids.consume(fieldNameList.get(i), columnNameList.get(i))) {
                idFieldNames.add(fieldNameList.get(i));
            }
        }

        if (!idFieldNames.isEmpty() || columnNameList.isEmpty()) {
            return idFieldNames;
        }

        // A driver may return a detached ResultSet whose getStatement/getConnection/getMetaData is absent or unsupported.
        final Statement stmt = sourceConnection != null || rs == null ? null : optionalMetadata(rs::getStatement);
        final Connection conn = sourceConnection != null ? sourceConnection : stmt == null ? null : optionalMetadata(stmt::getConnection);
        final DatabaseMetaData metadata = conn == null ? null : optionalMetadata(conn::getMetaData);

        if (metadata == null) {
            return idFieldNames;
        }

        // Metadata expects stored identifier spelling, not SQL source text. Preserve
        // quoted case and normalize unquoted parts according to the driver's rules.
        String pkCatalog = optionalMetadata(conn::getCatalog);
        String pkSchema = optionalMetadata(conn::getSchema);
        String pkTable = strippedEntityName;
        boolean unqualifiedTable = false;
        boolean unquotedTable = false;
        try {
            final SqlIdentifierUtil.QualifiedName name = SqlIdentifierUtil.parseQualifiedName(strippedEntityName, cs.entityName);
            final String[] parts = name.parts();
            unqualifiedTable = parts.length == 1;
            final boolean[] delimitedParts = name.exact();
            for (int i = 0; i < parts.length; i++) {
                // Caller-written SQL can contain undelimited Unicode identifiers even though the SQL generator
                // accepts only ASCII names. Preserve exact spelling for names requiring quotes (e.g. order-history).
                if (!delimitedParts[i] && !isUnicodeIdentifier(parts[i])) {
                    delimitedParts[i] = true;
                }
            }
            // Capture after marking non-Unicode names exact (and before foldUnquotedParts sets exact=true for folded parts).
            unquotedTable = !delimitedParts[parts.length - 1];
            name.foldUnquotedParts(metadata);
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
            } else if (parts.length >= 3) {
                pkCatalog = SqlIdentifierUtil.metadataCatalog(metadata, parts[0], pkCatalog);
                pkSchema = parts[1];
            }
        } catch (final RuntimeException ignore) {
            // entityName is not a parseable SQL identifier (e.g., a synthesized Java
            // class name from the entityName+query overloads). Fall through with
            // pkTable=entityName so the metadata query simply returns empty.
        }

        final ProjectedTables tables = new ProjectedTables(rsmd, columnCount);
        int resolvedColumn = 0;
        final String requestedTable = pkTable;
        final boolean isUnquotedTable = unquotedTable;
        // When the database stores mixed case but compares names ignoring case, the key lookup can still require the stored
        // spelling: recover it from a matching projected table. Catalog and schema comparisons stay exact, as H2 can
        // distinguish schema names that differ only in case.
        final String foldedTable = optionalMetadata(() -> ((isUnquotedTable && metadata.storesMixedCaseIdentifiers())
                || (metadata.storesMixedCaseQuotedIdentifiers() && !metadata.supportsMixedCaseQuotedIdentifiers())) ? requestedTable.toUpperCase(Locale.ROOT)
                        : null);
        if (unqualifiedTable || foldedTable != null) {
            // A join may project another schema's table of the same name first: prefer the one in the current schema and
            // catalog, and keep the first other one for a table resolved through a search path.
            final String currentCatalog = pkCatalog;
            final String currentSchema = pkSchema;
            for (int i = 1; i <= columnCount; i++) {
                final int index = i;
                final String table = tables.name(index);
                if (requestedTable.equals(table) || (foldedTable != null && foldedTable.equals(table.toUpperCase(Locale.ROOT)))) {
                    final String resolvedCatalog = optionalMetadata(() -> rsmd.getCatalogName(index));
                    final String resolvedSchema = optionalMetadata(() -> rsmd.getSchemaName(index));
                    final boolean current = sameOrUnknown(currentCatalog, resolvedCatalog) && sameOrUnknown(currentSchema, resolvedSchema);
                    if (current || (unqualifiedTable && resolvedColumn == 0)) {
                        if (unqualifiedTable) {
                            pkCatalog = Strings.isEmpty(resolvedCatalog) ? currentCatalog : resolvedCatalog;
                            pkSchema = Strings.isEmpty(resolvedSchema) ? currentSchema : resolvedSchema;
                        }
                        pkTable = table;
                        resolvedColumn = index;
                    }
                    if (current) {
                        break;
                    }
                }
            }
        }

        final Set<String> primaryKeys = primaryKeyColumnNames(metadata, pkCatalog, pkSchema, pkTable);
        if (primaryKeys.isEmpty()) {
            return idFieldNames;
        }

        final Map<String, String> fieldsByKey = new HashMap<>();
        final Set<String> confirmedKeys = new HashSet<>();
        final String[] candidateFieldNames = columns.candidateFieldNames();
        final String[] physicalNames = columns.physicalNames();
        final String[] rawColumnNames = columns.rawColumnNames();
        final Set<String> exactColumnNames = columns.exactColumnNames();

        for (int i = 0; i < columnCount && confirmedKeys.size() < primaryKeys.size(); i++) {
            final String fieldName = candidateFieldNames[i];
            if (fieldName == null) {
                continue; // Excluded from the entity.
            }

            final int index = i + 1;
            final String physicalName = physicalNames[i] == null ? optionalMetadata(() -> rsmd.getColumnName(index)) : physicalNames[i];
            final String key = projectedKeyName(primaryKeys, physicalName, rawColumnNames[i], exactColumnNames);
            if (key == null || confirmedKeys.contains(key)) {
                continue;
            }

            // In a join, another table (or the same table name in another schema) can have its own column of that name.
            final String table = tables.name(index);
            if (index != resolvedColumn && ((table.isEmpty() ? tables.hasAnyOrigin() : !pkTable.equals(table))
                    || !matchesOrigin(pkSchema, () -> rsmd.getSchemaName(index)) || !matchesOrigin(pkCatalog, () -> rsmd.getCatalogName(index)))) {
                continue;
            }

            // Prefer an identified source, and never turn a repeated projection of one key column into a composite id.
            if (table.isEmpty() || Strings.isEmpty(physicalName)) {
                fieldsByKey.putIfAbsent(key, fieldName);
            } else {
                fieldsByKey.put(key, fieldName);
                confirmedKeys.add(key);
            }
        }
        idFieldNames.addAll(fieldsByKey.values());
        return idFieldNames;
    }

    /** Returns the class declaration with its non-Lombok annotations and its body, without package, imports and Lombok annotations. */
    private static String emitEntityClassBody(final ValidatedEntityConfig validatedConfig, final String strippedEntityName, final AnnotationNames annotations,
            final GeneratedColumns columns, final Set<String> idFieldNames, final FieldSelectors readOnly, final FieldSelectors nonUpdatable,
            final TypeArguments typeArguments, final Set<String> shadowedJavaLangTypeNames) {
        final EntityCodeConfig configToUse = validatedConfig.config();
        final String finalClassName = validatedConfig.finalClassName();
        final Set<String> additionalMemberTypeNames = validatedConfig.additionalMemberTypeNames();
        final List<String> columnNameList = columns.columnNameList();
        final List<String> fieldNameList = columns.fieldNameList();
        final List<String> javaFieldNameList = columns.javaFieldNameList();
        final List<String> columnClassNameList = columns.columnClassNameList();

        // Class-level annotations are in scope of the class's own name (JLS 6.3), not member types.
        checkPackageNotObscured(finalClassName, annotations.table().emittedName(), "annotation");

        if (!columnNameList.isEmpty()) {
            checkPackageNotObscured(finalClassName, annotations.column().emittedName(), "annotation");
            checkPackageNotObscuredByMemberTypes(additionalMemberTypeNames, finalClassName, annotations.column().emittedName(), "annotation");
        }

        if (!idFieldNames.isEmpty()) {
            checkPackageNotObscured(finalClassName, annotations.id().emittedName(), "annotation");
            checkPackageNotObscuredByMemberTypes(additionalMemberTypeNames, finalClassName, annotations.id().emittedName(), "annotation");
        }

        // Keep generated imports separate from the declaration and body.
        final StringBuilder sb = new StringBuilder();

        if (configToUse.getJsonXmlConfig() != null) {
            final EntityCodeConfig.JsonXmlConfig eccJsonXmlConfig = configToUse.getJsonXmlConfig();
            final List<String> tmp = new ArrayList<>();

            if (eccJsonXmlConfig.getNamingPolicy() != null) {
                checkPackageNotObscured(finalClassName, annotations.namingPolicyTypeName(), "type");
                tmp.add("namingPolicy = " + annotations.namingPolicyTypeName() + "." + eccJsonXmlConfig.getNamingPolicy().name());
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
                checkPackageNotObscured(finalClassName, annotations.enumTypeTypeName(), "type");
                tmp.add("enumerated = " + annotations.enumTypeTypeName() + "." + eccJsonXmlConfig.getEnumerated().name());
            }

            checkPackageNotObscured(finalClassName, annotations.jsonXmlConfigAnnotationName(), "annotation");
            sb.append('@').append(annotations.jsonXmlConfigAnnotationName()).append(Strings.join(tmp, ", ", "(", ")")).append(LINE_SEPARATOR);
        }

        sb.append('@')
                .append(annotations.table().emittedName())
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

            if (idFieldNames.contains(fieldName)) {
                sb.append("    @").append(annotations.id().emittedName()).append(LINE_SEPARATOR); //NOSONAR
            }

            final boolean isReadOnlyField = readOnly.consume(fieldName, columnName);
            final boolean isNonUpdatableField = nonUpdatable.consume(fieldName, columnName);

            if (isReadOnlyField && isNonUpdatableField) {
                throw new IllegalArgumentException("Field '" + fieldName + "' (column '" + columnName
                        + "') can't be read-only and non-updatable at the same time in entity class: " + finalClassName);
            }

            if (isReadOnlyField) {
                checkPackageNotObscured(finalClassName, annotations.readOnlyAnnotationName(), "annotation");
                checkPackageNotObscuredByMemberTypes(additionalMemberTypeNames, finalClassName, annotations.readOnlyAnnotationName(), "annotation");
                sb.append("    @").append(annotations.readOnlyAnnotationName()).append(LINE_SEPARATOR);
            } else if (isNonUpdatableField) {
                checkPackageNotObscured(finalClassName, annotations.nonUpdatableAnnotationName(), "annotation");
                checkPackageNotObscuredByMemberTypes(additionalMemberTypeNames, finalClassName, annotations.nonUpdatableAnnotationName(), "annotation");
                sb.append("    @").append(annotations.nonUpdatableAnnotationName()).append(LINE_SEPARATOR);
            }

            sb.append("    @")
                    .append(annotations.column().emittedName())
                    .append("(name = \"")
                    .append(EscapeUtil.escapeJava(columnName))
                    .append("\")")
                    .append(LINE_SEPARATOR);

            final String typeAnnoArg = typeArguments.find(fieldName, columnName);

            if (typeAnnoArg != null) {
                checkPackageNotObscured(finalClassName, annotations.typeAnnotationName(), "annotation");
                checkPackageNotObscuredByMemberTypes(additionalMemberTypeNames, finalClassName, annotations.typeAnnotationName(), "annotation");
                sb.append("    @").append(annotations.typeAnnotationName()).append('(').append(typeAnnoArg).append(")").append(LINE_SEPARATOR);
            }

            sb.append("    private ").append(columnClassName).append(" ").append(javaFieldNameList.get(i)).append(";").append(LINE_SEPARATOR);
        }

        if (Strings.isNotEmpty(configToUse.getAdditionalClassBodySource())) {
            sb.append(LINE_SEPARATOR).append(configToUse.getAdditionalClassBodySource());
        }

        if (configToUse.isGenerateCopyMethod()) {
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
                    .append(LINE_SEPARATOR);

            for (final String fieldName : javaFieldNameList) {
                sb.append("        copy.").append(fieldName).append(" = this.").append(fieldName).append(";").append(LINE_SEPARATOR);
            }

            for (final AdditionalBodyField field : validatedConfig.topLevelFields()) {
                if (field.isStatic() || field.isFinal()) {
                    continue;
                }

                sb.append("        copy.").append(field.name()).append(" = this.").append(field.name()).append(";").append(LINE_SEPARATOR);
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
                    .append(LINE_SEPARATOR);

            final String propNameType = shadowedJavaLangTypeNames.contains("String") ? "java.lang.String" : "String";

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
        return sb.toString();
    }

    private static PreparedImportsAndAnnotations collectImportsAndLombokAnnotations(final ValidatedEntityConfig validatedConfig,
            final AnnotationNames annotations, final GeneratedColumns columns, final String classBody, final boolean emitsAnyId) {
        final EntityCodeConfig configToUse = validatedConfig.config();
        final String finalClassName = validatedConfig.finalClassName();
        final Map<String, String> requestedImports = validatedConfig.requestedImports();
        final Set<String> normalizedRequestedImports = requestedImports.keySet();
        final Set<String> additionalMemberTypeNames = validatedConfig.additionalMemberTypeNames();
        final List<AdditionalBodyField> topLevelFields = validatedConfig.topLevelFields();

        // The names of the body as javac reads them, to find which built-in imports are used. The emitted source keeps its spelling.
        final String body = removeJavaIdentifierIgnorableChars(stripCommentsAndLiteralsFromTypeDeclaration(translateJavaUnicodeEscapes(classBody)));
        final Set<String> javaUtilImports = new LinkedHashSet<>();
        final Set<String> genericTypeNames = new LinkedHashSet<>();
        final Set<String> explicitlyImportedSimpleNames = normalizedRequestedImports.isEmpty() ? Collections.emptySet()
                : N.newHashSet(normalizedRequestedImports.size());

        for (final String name : normalizedRequestedImports) {
            explicitlyImportedSimpleNames.add(name.substring(name.lastIndexOf('.') + 1));
        }

        for (final Tuple2<String, String> tp : validatedConfig.additionalFields()) {
            if (tp._1.indexOf('<') > 0) {
                genericTypeNames.addAll(getParameterizedTypeFirstNameSegments(tp._1));
            }
        }

        for (final AdditionalBodyField field : topLevelFields) {
            if (field.type().indexOf('<') > 0) {
                genericTypeNames.addAll(getParameterizedTypeFirstNameSegments(field.type()));
            }
        }

        for (final String clsName : genericTypeNames) {
            final String simpleName = toJavacName(clsName);

            if (simpleName.isEmpty() || !isAsciiUpperCase(simpleName.charAt(0)) || explicitlyImportedSimpleNames.contains(simpleName)
                    || simpleName.equals(finalClassName) || additionalMemberTypeNames.contains(simpleName)) {
                continue;
            }

            try {
                final Class<?> javaUtilClass = Class.forName("java.util." + simpleName, false, null);

                if (Modifier.isPublic(javaUtilClass.getModifiers())) {
                    javaUtilImports.add("java.util." + simpleName);
                }
            } catch (final ClassNotFoundException | LinkageError | RuntimeException e) {
                // Not a java.util type.
            }
        }

        final Set<String> competingBuiltInImports = new HashSet<>();

        if (annotations.table().builtIn()) {
            addCompetingBuiltInImports(competingBuiltInImports, annotations.table().className());
        }

        if (annotations.column().builtIn()) {
            addCompetingBuiltInImports(competingBuiltInImports, annotations.column().className());
        }

        if (emitsAnyId && annotations.id().builtIn()) {
            addCompetingBuiltInImports(competingBuiltInImports, annotations.id().className());
        }

        final Set<String> persistenceImports = new LinkedHashSet<>();
        final Set<String> abacusImports = new LinkedHashSet<>();

        // The imports of each group are added in alphabetical order.
        addEntityAnnotationImportIfNeeded(persistenceImports, abacusImports, annotations.column(), true, body, normalizedRequestedImports);
        addEntityAnnotationImportIfNeeded(persistenceImports, abacusImports, annotations.id(), emitsAnyId, body, normalizedRequestedImports);
        addBuiltInImportIfNeeded(abacusImports, JOINED_BY_CLASS_NAME, containsUnqualifiedAnnotation(body, "JoinedBy"), normalizedRequestedImports);
        addBuiltInImportIfNeeded(abacusImports, JSON_XML_CONFIG_CLASS_NAME, containsUnqualifiedAnnotation(body, "JsonXmlConfig"), normalizedRequestedImports);
        addBuiltInImportIfNeeded(abacusImports, NON_UPDATABLE_CLASS_NAME,
                !additionalMemberTypeNames.contains("NonUpdatable") && containsUnqualifiedAnnotation(body, "NonUpdatable"), normalizedRequestedImports);
        addBuiltInImportIfNeeded(abacusImports, READ_ONLY_CLASS_NAME,
                !additionalMemberTypeNames.contains("ReadOnly") && containsUnqualifiedAnnotation(body, "ReadOnly"), normalizedRequestedImports);

        addEntityAnnotationImportIfNeeded(persistenceImports, abacusImports, annotations.table(), true, body, normalizedRequestedImports);
        addBuiltInImportIfNeeded(abacusImports, TYPE_CLASS_NAME, !additionalMemberTypeNames.contains("Type") && containsUnqualifiedAnnotation(body, "Type"),
                normalizedRequestedImports);
        addBuiltInImportIfNeeded(abacusImports, ENUM_TYPE_CLASS_NAME, !"EnumType".equals(finalClassName) && referencesUnqualifiedName(body, "EnumType"),
                normalizedRequestedImports);
        addBuiltInImportIfNeeded(abacusImports, NAMING_POLICY_CLASS_NAME,
                !"NamingPolicy".equals(finalClassName) && referencesUnqualifiedName(body, "NamingPolicy"), normalizedRequestedImports);

        final boolean emitAllArgsConstructor = !(columns.javaFieldNameList().stream().allMatch(name -> name.startsWith("$"))
                && validatedConfig.allFieldsRecognized()
                && topLevelFields.stream()
                        .noneMatch(f -> f.contributesConstructorArgument(configToUse.isGenerateBuilder(), finalClassName, additionalMemberTypeNames,
                                normalizedRequestedImports)));
        final boolean emitBuilder = configToUse.isGenerateBuilder();
        final boolean emitAccessors = configToUse.isGenerateChainAccessors();

        final Set<String> lombokImports = new LinkedHashSet<>();
        final Set<String> qualifiedLombokAnnotations = new HashSet<>();

        for (final String lombokAnnotationClassName : LOMBOK_ANNOTATION_CLASS_NAMES) {
            final boolean active = switch (lombokAnnotationClassName) {
                case "lombok.AllArgsConstructor" -> emitAllArgsConstructor;
                case "lombok.Builder" -> emitBuilder;
                case "lombok.experimental.Accessors" -> emitAccessors;
                default -> true; // @Data and @NoArgsConstructor are always retained
            };

            final String lombokSimpleName = lombokAnnotationClassName.substring(lombokAnnotationClassName.lastIndexOf('.') + 1);
            final boolean classNamedLikeAnnotation = lombokSimpleName.equals(finalClassName);
            final boolean annotationNameUsedInClassOfThatName = classNamedLikeAnnotation && (normalizedRequestedImports.contains(lombokAnnotationClassName)
                    || containsUnqualifiedAnnotation(body, lombokSimpleName, additionalMemberTypeNames));

            if ((classNamedLikeAnnotation && !annotationNameUsedInClassOfThatName)
                    || isSimpleNameImportedFromElsewhere(lombokAnnotationClassName, normalizedRequestedImports, false)) {
                qualifiedLombokAnnotations.add(lombokAnnotationClassName);
            } else if (active || annotationNameUsedInClassOfThatName || normalizedRequestedImports.contains(lombokAnnotationClassName)) {
                lombokImports.add(lombokAnnotationClassName);
            }
        }

        final List<String> classAnnotations = new ArrayList<>(5);

        if (emitBuilder) {
            classAnnotations.add(qualifiedLombokAnnotations.contains("lombok.Builder") ? "@lombok.Builder" : "@Builder");
        }

        classAnnotations.add(qualifiedLombokAnnotations.contains("lombok.Data") ? "@lombok.Data" : "@Data");
        classAnnotations.add(qualifiedLombokAnnotations.contains("lombok.NoArgsConstructor") ? "@lombok.NoArgsConstructor" : "@NoArgsConstructor");

        if (emitAllArgsConstructor) {
            classAnnotations.add(qualifiedLombokAnnotations.contains("lombok.AllArgsConstructor") ? "@lombok.AllArgsConstructor" : "@AllArgsConstructor");
        }

        if (emitAccessors) {
            classAnnotations.add(qualifiedLombokAnnotations.contains("lombok.experimental.Accessors") ? "@lombok.experimental.Accessors(chain = true)"
                    : "@Accessors(chain = true)");
        }

        final Set<String> emittedNormalizedImports = LinkedHashSet
                .newLinkedHashSet(javaUtilImports.size() + persistenceImports.size() + abacusImports.size() + lombokImports.size() + requestedImports.size());
        emittedNormalizedImports.addAll(javaUtilImports);
        emittedNormalizedImports.addAll(persistenceImports);
        emittedNormalizedImports.addAll(abacusImports);
        emittedNormalizedImports.addAll(lombokImports);

        final List<String> customImports = new ArrayList<>(requestedImports.size());

        for (final Map.Entry<String, String> entry : requestedImports.entrySet()) {
            if (!competingBuiltInImports.contains(entry.getKey()) && emittedNormalizedImports.add(entry.getKey())) {
                customImports.add(entry.getValue());
            }
        }

        final List<Collection<String>> importGroups = List.of(javaUtilImports, persistenceImports, abacusImports, customImports, lombokImports);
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

        return new PreparedImportsAndAnnotations(importGroups, emittedNormalizedImports, classAnnotations, memberTypeNames);
    }

    private static String assembleEntitySource(final String packageName, final List<Collection<String>> importGroups, final List<String> classAnnotations,
            final String classBody) {
        final StringBuilder resultBuilder = new StringBuilder(classBody.length() + 512);
        boolean hasPreviousSection = false;

        if (Strings.isNotEmpty(packageName)) {
            resultBuilder.append("package ").append(packageName).append(';').append(LINE_SEPARATOR);
            hasPreviousSection = true;
        }

        for (final Collection<String> importGroup : importGroups) {
            if (importGroup.isEmpty()) {
                continue;
            }

            if (hasPreviousSection) {
                resultBuilder.append(LINE_SEPARATOR);
            }

            for (final String importTarget : importGroup) {
                resultBuilder.append("import ").append(importTarget).append(';').append(LINE_SEPARATOR);
            }

            hasPreviousSection = true;
        }

        if (hasPreviousSection) {
            resultBuilder.append(LINE_SEPARATOR);
        }

        for (final String classAnnotation : classAnnotations) {
            resultBuilder.append(classAnnotation).append(LINE_SEPARATOR);
        }

        return resultBuilder.append(classBody).toString();
    }

    private static void writeEntitySourceFile(final String srcDir, final String packageName, final String finalClassName, final String result)
            throws IOException {
        File dir = new File(srcDir);

        if (Strings.isNotEmpty(packageName)) {
            dir = new File(dir, Strings.replaceAll(packageName, ".", "/"));
        }

        final File file = new File(dir, finalClassName + ".java");

        try {
            IOUtil.write(result, Charsets.UTF_8, file);
        } catch (final IllegalArgumentException e) {
            // IOUtil reports a target path occupied by a directory as IllegalArgumentException.
            throw new IOException("Failed to write generated entity class to: " + file.getAbsolutePath(), e);
        }

        JdbcUtil.logSafely(() -> logger.info("Generated entity class(className={}, file={})", finalClassName, file.getAbsolutePath()));
    }

    private static void checkPackageNotObscuredByMemberTypes(final Set<String> memberTypeNames, final String finalClassName, final String emittedName,
            final String kind) throws IllegalArgumentException {
        checkPackageNotObscuredByMemberTypes(memberTypeNames, null, finalClassName, emittedName, kind);
    }

    /**
     * Rejects a member type of the additional body that obscures the leading package segment of a qualified name the
     * generator emits inside the class body (JLS 6.4.2), such as {@code com.acme.Money} next to a member type {@code com}.
     *
     * @param memberTypeNames the names of the types the additional body declares at its top level
     * @param nestingBody the additional body, to accept a name such as {@code address.Kind} of a type nested in a member type
     *        {@code address}; {@code null} if the emitted name can't mean such a type
     * @param finalClassName the generated class name, for the message
     * @param emittedName the emitted type or annotation name
     * @param kind what {@code emittedName} is, for the message
     * @throws IllegalArgumentException if a member type obscures the package of {@code emittedName}
     */
    private static void checkPackageNotObscuredByMemberTypes(final Set<String> memberTypeNames, final MemberTypeScope nestingBody, final String finalClassName,
            final String emittedName, final String kind) throws IllegalArgumentException {
        if (memberTypeNames.isEmpty() || emittedName.indexOf('.') <= 0) {
            return;
        }

        for (final String memberTypeName : memberTypeNames) {
            if (obscuresLeadingPackageSegment(memberTypeName, emittedName,
                    names -> nestingBody != null && !names.isEmpty() && nestingBody.contains(memberTypeName, names))) {
                throw new IllegalArgumentException("Additional member type '" + memberTypeName + "' in entity class '" + finalClassName
                        + "' obscures the package of " + kind + " '" + emittedName + "'. Rename the type in EntityCodeConfig.additionalClassBodySource");
            }
        }
    }

    private static void checkUnnamedPackageAnnotationShadowing(final AnnotationNames annotations, final boolean emitsColumns, final boolean emitsAnyId,
            final String targetPackage, final Set<String> emittedNormalizedImports, final Set<String> memberTypeNames) throws IllegalArgumentException {
        checkUnnamedPackageAnnotationNotShadowed(annotations.table().annotationClass(), "tableAnnotationClass", targetPackage, emittedNormalizedImports,
                Collections.emptySet());

        if (emitsColumns) {
            checkUnnamedPackageAnnotationNotShadowed(annotations.column().annotationClass(), "columnAnnotationClass", targetPackage, emittedNormalizedImports,
                    memberTypeNames);
        }

        if (emitsAnyId) {
            checkUnnamedPackageAnnotationNotShadowed(annotations.id().annotationClass(), "idAnnotationClass", targetPackage, emittedNormalizedImports,
                    memberTypeNames);
        }
    }

    private static void checkUnnamedPackageAnnotationNotShadowed(final Class<? extends Annotation> annotationClass, final String configName,
            final String targetPackage, final Set<String> emittedNormalizedImports, final Set<String> memberTypeNames) throws IllegalArgumentException {
        if (!annotationClass.getPackageName().isEmpty()) {
            return;
        }

        Class<?> outermostType = annotationClass;
        for (Class<?> enclosingType = annotationClass; enclosingType != null; enclosingType = enclosingType.getEnclosingClass()) {
            outermostType = enclosingType;
        }

        final String outermostName = outermostType.getSimpleName();
        final String shadowingImport = findShadowingImport(outermostName, targetPackage, emittedNormalizedImports);

        if (shadowingImport != null) {
            throw new IllegalArgumentException("Imported type '" + shadowingImport + "' shadows " + configName + " annotation '"
                    + annotationClass.getCanonicalName() + "' in the unnamed package. Configure a different annotation or import");
        }

        if (memberTypeNames.contains(outermostName)) {
            throw new IllegalArgumentException("Member type '" + outermostName + "' shadows " + configName + " annotation '"
                    + annotationClass.getCanonicalName() + "' in the unnamed package. Rename the member type or configure a different annotation");
        }
    }

    /** Reads the physical key names before inspecting projected columns, releasing the metadata cursor first. */
    private static Set<String> primaryKeyColumnNames(final DatabaseMetaData metadata, final String catalog, final String schema, final String table)
            throws SQLException {
        // SQLite rejects getPrimaryKeys for a descriptive entity name that does not name a table.
        if (!namesExistingTable(metadata, catalog, schema, table)) {
            return Collections.emptySet();
        }

        return JdbcFailures.useAndClose(metadata.getPrimaryKeys(catalog, schema, table), keys -> {
            final Set<String> names = new HashSet<>();
            if (keys != null) {
                while (keys.next()) {
                    final String name = keys.getString("COLUMN_NAME");
                    if (Strings.isNotEmpty(name)) {
                        names.add(name);
                    }
                }
            }
            return names;
        });
    }

    /** Only a missing physical name permits fallback to the label. Never choose between two differently quoted keys. */
    private static String projectedKeyName(final Set<String> keys, final String physicalName, final String label, final Set<String> exactLabels) {
        final String name = Strings.isEmpty(physicalName) ? label : physicalName;
        if (keys.contains(name)) {
            return name;
        }
        if (Strings.isNotEmpty(physicalName)) {
            return null;
        }

        String match = null;
        for (final String key : keys) {
            // An exact label elsewhere doesn't disambiguate this label. It might be a second projection
            // of that same key, not another component of the primary key.
            if (key.equalsIgnoreCase(label)) {
                if (match != null) {
                    return null;
                }
                match = key;
            }
        }
        return match != null && !exactLabels.contains(match) ? match : null;
    }

    /** Cache table names as needed. Some drivers make a server round trip for every metadata call. */
    private static final class ProjectedTables {
        private final ResultSetMetaData metadata;
        private final String[] names;
        private boolean anyOrigin;
        private int readCount;

        ProjectedTables(final ResultSetMetaData metadata, final int columnCount) {
            this.metadata = metadata;
            names = new String[columnCount];
        }

        String name(final int index) throws SQLException {
            if (names[index - 1] == null) {
                names[index - 1] = Strings.nullToEmpty(optionalMetadata(() -> metadata.getTableName(index)));
                anyOrigin |= !names[index - 1].isEmpty();
                readCount++;
            }
            return names[index - 1];
        }

        // SELECT 0 AS id, name FROM people can report "id" as the physical name of the expression.
        // Use an originless candidate only when the driver supplies no table information at all.
        boolean hasAnyOrigin() throws SQLException {
            if (!anyOrigin && readCount < names.length) {
                for (int i = 1; i <= names.length && !anyOrigin; i++) {
                    name(i);
                }
            }
            return anyOrigin;
        }
    }

    private static boolean sameOrUnknown(final String expected, final String reported) {
        return Strings.isEmpty(expected) || Strings.isEmpty(reported) || expected.equals(reported);
    }

    /** Unknown schema or catalog metadata cannot rule out an otherwise matching column. */
    private static boolean matchesOrigin(final String expected, final Throwables.Supplier<String, SQLException> readName) throws SQLException {
        return Strings.isEmpty(expected) || sameOrUnknown(expected, optionalMetadata(readName));
    }

    /** Missing optional accessors are independent. Propagate other driver failures, including connection errors. */
    private static <T> T optionalMetadata(final Throwables.Supplier<T, SQLException> read) throws SQLException {
        try {
            return read.get();
        } catch (final UnsupportedOperationException | AbstractMethodError ignored) {
            return null;
        } catch (final SQLException e) {
            if (JdbcFailures.isFeatureNotSupported(e)) {
                return null;
            }
            throw e;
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
        // control characters too. (' ' itself is whitespace.)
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

    private static Set<String> selectorNames(final Collection<String> selectors) {
        // Exact matches must use String.equals even if the caller supplies a sorted set with its own comparator.
        return N.isEmpty(selectors) ? Collections.emptySet() : new HashSet<>(selectors);
    }

    /**
     * Resolve fallback eligibility once per selector. A selector that names any field or column
     * exactly must never match a second column merely because the spelling differs in case.
     */
    private record FieldSelectors(Set<String> names, Set<String> fallback) {
        private static final FieldSelectors NONE = new FieldSelectors(Collections.emptySet(), Collections.emptySet());

        static FieldSelectors of(final Set<String> names, final Set<String> columns, final Set<String> fields) {
            if (names.isEmpty()) {
                return NONE;
            }

            Set<String> fallback = null;
            for (final String name : names) {
                if (name != null && !columns.contains(name) && !fields.contains(name)) {
                    if (fallback == null) {
                        fallback = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
                    }
                    fallback.add(name);
                }
            }

            return new FieldSelectors(names, fallback == null ? Collections.emptySet() : fallback);
        }

        boolean isEmpty() {
            return names.isEmpty();
        }

        boolean matches(final String field, final String column) {
            return !names.isEmpty() && ((field != null && names.contains(field)) || names.contains(column) || fallback.contains(column));
        }

        boolean consume(final String field, final String column) {
            // Exact selectors select the first occurrence, field before column. A fallback selector
            // applies to every case variant, so it stays available for the rest of the projection.
            return !names.isEmpty() && (names.remove(field) || names.remove(column) || fallback.contains(column));
        }
    }

    /** Field annotations have the same fallback rule, with the last argument for a given spelling winning. */
    private record TypeArguments(Map<String, String> exact, Map<String, String> fallback) {
        private static final TypeArguments NONE = new TypeArguments(Collections.emptyMap(), Collections.emptyMap());

        static TypeArguments of(final List<Tuple2<String, String>> arguments, final Set<String> columns, final Set<String> fields) {
            if (N.isEmpty(arguments)) {
                return NONE;
            }

            final Map<String, String> exact = HashMap.newHashMap(arguments.size());
            Map<String, String> fallback = null;
            for (final Tuple2<String, String> argument : arguments) {
                final String name = argument._1;
                if (columns.contains(name) || fields.contains(name)) {
                    exact.put(name, argument._2);
                } else {
                    if (fallback == null) {
                        fallback = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                    }
                    fallback.put(name, argument._2);
                }
            }

            return new TypeArguments(exact, fallback == null ? Collections.emptyMap() : fallback);
        }

        String find(final String field, final String column) {
            final String byField = exact.get(field);
            if (byField != null) {
                return byField;
            }

            final String byColumn = exact.get(column);
            return byColumn != null ? byColumn : fallback.get(column);
        }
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
     * @param declaredMethods lower-case names of methods that can suppress a getter
     * @param inBuilder whether Lombok generates a builder method for this field
     * @param objectShadowed whether the simple type name {@code Object} refers to a different class
     * @param className the generated class name, for the message
     * @param additionalBodyField {@code true} for a field declared in the additional class body, {@code false} for a generated field
     * @throws IllegalArgumentException if the field causes such a collision
     */
    private static void checkLombokFieldMethodCollision(final String fieldName, final String fieldType, final Set<String> declaredMethods,
            final boolean inBuilder, final boolean objectShadowed, final String className, final boolean additionalBodyField) {
        // Only three names can collide. Avoid building getter names, parsing types and formatting diagnostics
        // for every other column. A boolean Class has an isClass() getter, including an annotated boolean.
        final String collision;
        if ("Class".equals(fieldName) && !declaredMethods.contains("getclass") && !"boolean".equals(normalizeJavaType(fieldType))) {
            collision = "@Data to generate getClass(), colliding with java.lang.Object.getClass()";
        } else if (inBuilder && "wait".equals(fieldName) && "long".equals(normalizeJavaType(fieldType))) {
            collision = "@Builder to generate Builder.wait(long), colliding with java.lang.Object.wait(long)";
        } else if (inBuilder && "equals".equals(fieldName)) {
            final String type = normalizeJavaType(fieldType);
            // A qualified java.lang.Object remains the colliding type even if the simple name is shadowed.
            if (!"java.lang.Object".equals(type) && (objectShadowed || !"Object".equals(type))) {
                return;
            }
            collision = "@Builder to generate Builder.equals(Object), colliding with java.lang.Object.equals(Object)";
        } else {
            return;
        }

        final String fieldKind = additionalBodyField ? "Additional field '" : "Generated field '";
        final String suggestion = additionalBodyField ? ". Rename the field in EntityCodeConfig.additionalClassBodySource"
                : ". Override EntityCodeConfig.fieldNameConverter or customFieldMappings";
        throw new IllegalArgumentException(
                fieldKind + fieldName + "' of type '" + fieldType + "' in entity class '" + className + "' causes Lombok " + collision + suggestion);
    }

    private static String stripCommentsAndLiteralsFromTypeDeclaration(final String generatedSource) {
        final StringBuilder sb = new StringBuilder(generatedSource.length());
        boolean inBlockComment = false;
        boolean inLineComment = false;
        boolean inTextBlock = false;
        char quote = 0;

        for (int i = 0, len = generatedSource.length(); i < len; i++) {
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
        return containsUnqualifiedAnnotation(strippedCode, simpleAnnotationName, null);
    }

    /**
     * Tests whether the stripped source uses {@code simpleAnnotationName} unqualified after an {@code '@'}.
     *
     * @param strippedCode the source without comments and literals
     * @param simpleAnnotationName the simple name to look for
     * @param memberTypes when non-null, also check qualifiers of member annotations such as {@code @Builder.Default},
     *        except for member types declared by the generated class itself
     * @return {@code true} if the name is used that way
     */
    private static boolean containsUnqualifiedAnnotation(final String strippedCode, final String simpleAnnotationName, final Set<String> memberTypes) {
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

                if (after < len && Character.isJavaIdentifierPart(strippedCode.codePointAt(after))) {
                    continue;
                }
                final int dot = skipJavaWhitespaceAndComments(strippedCode, after);
                if (dot == len || strippedCode.charAt(dot) != '.') {
                    return true;
                }

                // In a generated Builder, @Builder.Marker may name a nested type from the additional body.
                final int member = skipJavaWhitespaceAndComments(strippedCode, dot + 1);
                if (memberTypes != null && member < len && !memberTypes.contains(strippedCode.substring(member, javaIdentifierEnd(strippedCode, member)))) {
                    return true;
                }
            }
        }

        return false;
    }

    /**
     * Collects the competing built-in annotation class names ({@code com.landawn.abacus.annotation},
     * {@code jakarta.persistence}, {@code javax.persistence}) sharing the simple name of {@code selectedClassName}, so
     * that any requested import resolving to one of them is dropped in favor of the selected annotation.
     *
     * @param competingBuiltInImports the destination set of normalized competing class names
     * @param selectedClassName the fully qualified name of the selected built-in annotation
     */
    private static void addCompetingBuiltInImports(final Set<String> competingBuiltInImports, final String selectedClassName) {
        final String simpleName = selectedClassName.substring(selectedClassName.lastIndexOf('.') + 1);

        for (final String annotationPackage : BUILT_IN_ANNOTATION_PACKAGES) {
            final String className = annotationPackage + "." + simpleName;

            if (!className.equals(selectedClassName)) {
                competingBuiltInImports.add(className);
            }
        }
    }

    /**
     * Adds the import of the selected built-in table, column or id annotation to the imports of its family when it is
     * explicitly requested, or when its simple name is used for it.
     *
     * <p>In a class of that simple name, the generator emits the annotation fully qualified, and its import is kept only
     * if the additional body uses the simple name as an annotation: that use would mean the class itself, so the collision
     * of the import with the class name is reported.</p>
     *
     * @param persistenceImports the destination for a {@code javax.persistence} or {@code jakarta.persistence} annotation
     * @param abacusImports the destination for an abacus annotation
     * @param annotation the selected annotation; a custom one is never imported
     * @param emitted whether the generator emits the annotation
     * @param body the class body, without comments and literals
     * @param normalizedRequestedImports the normalized requested imports
     */
    private static void addEntityAnnotationImportIfNeeded(final Set<String> persistenceImports, final Set<String> abacusImports,
            final EntityAnnotation annotation, final boolean emitted, final String body, final Set<String> normalizedRequestedImports) {
        if (annotation.builtIn() && (normalizedRequestedImports.contains(annotation.className()) || (emitted && !annotation.simpleNameTaken()
                && (!annotation.classNamedAlike() || containsUnqualifiedAnnotation(body, annotation.simpleName()))))) {
            (annotation.javaPersistence() ? persistenceImports : abacusImports).add(annotation.className());
        }
    }

    /**
     * Adds a built-in type import to {@code targetImports} when explicitly requested, or when the generated class uses
     * its simple name and no other requested import claims that simple name.
     *
     * @param targetImports the destination import set
     * @param className the fully qualified name of the built-in type
     * @param usedBySimpleName whether the generated class uses the simple name to refer to the built-in type
     * @param normalizedRequestedImports the normalized requested imports
     */
    private static void addBuiltInImportIfNeeded(final Set<String> targetImports, final String className, final boolean usedBySimpleName,
            final Set<String> normalizedRequestedImports) {
        if (normalizedRequestedImports.contains(className)
                || (usedBySimpleName && !isSimpleNameImportedFromElsewhere(className, normalizedRequestedImports, false))) {
            targetImports.add(className);
        }
    }

    /**
     * Returns whether {@code normalizedRequestedImports} (the normalized entries of {@code classNamesToImport}) imports
     * a type other than {@code className} with the same simple name. The built-in import of {@code className} must then
     * be left out (two single-type imports of one simple name don't compile, JLS 7.5.1), and the generator's own uses of
     * {@code className} are emitted fully qualified.
     *
     * @param className the fully qualified name of a built-in type the generator imports
     * @param normalizedRequestedImports the normalized requested imports
     * @param ignoreCompetingBuiltInAnnotations {@code true} to ignore a requested {@code Table}/{@code Column}/{@code Id} of
     *        another built-in annotation family, which {@link #addCompetingBuiltInImports(Set, String)} filters out instead
     * @return {@code true} if another requested import has the simple name of {@code className} (as javac reads it, see
     *         {@link #toJavacName(String)}); {@code false} if none has, or if {@code className} itself is requested
     */
    private static boolean isSimpleNameImportedFromElsewhere(final String className, final Set<String> normalizedRequestedImports,
            final boolean ignoreCompetingBuiltInAnnotations) {
        if (normalizedRequestedImports.isEmpty() || normalizedRequestedImports.contains(className)) {
            return false;
        }

        final String simpleName = className.substring(className.lastIndexOf('.') + 1);

        for (final String imported : normalizedRequestedImports) {
            final int lastDot = imported.lastIndexOf('.');

            if (!simpleName.equals(imported.substring(lastDot + 1))
                    || (ignoreCompetingBuiltInAnnotations && lastDot > 0 && BUILT_IN_ANNOTATION_PACKAGES.contains(imported.substring(0, lastDot)))) {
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
     * @param normalizedRequestedImports the normalized requested imports
     * @param generatedClassName the generated class name
     * @param shadowingMemberTypeNames the member types the additional body declares, for a name emitted inside the class
     *        body (where they shadow an import, JLS 6.4.1); empty for a name emitted before the class declaration
     * @return the simple or fully qualified name to emit
     */
    private static String simpleNameUnlessTaken(final String className, final Set<String> normalizedRequestedImports, final String generatedClassName,
            final Set<String> shadowingMemberTypeNames) {
        final String simpleName = className.substring(className.lastIndexOf('.') + 1);

        return simpleName.equals(generatedClassName) || shadowingMemberTypeNames.contains(simpleName)
                || isSimpleNameImportedFromElsewhere(className, normalizedRequestedImports, false) ? className : simpleName;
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
     * Returns the name that must be in scope for each parameterized type referenced by a field type: for every
     * unqualified (possibly dotted) type name directly followed by {@code <}, its first segment. For example,
     * {@code Map<String, List<String>>} yields {@code Map} and {@code List}; {@code Map.Entry<K, V>} yields {@code Map}
     * (importing {@code java.util.Map.Entry} would leave the qualifier {@code Map} unresolved); a member type after
     * parameterized qualification such as {@code Outer<A>.Optional<B>} yields only {@code Outer} (not {@code Optional});
     * and a fully qualified {@code java.util.List<String>} yields only {@code java}, which never names a
     * {@code java.util} type. Annotation names are ignored.
     *
     * @param type the field type source
     * @return the first name segments of the parameterized types, in order of appearance
     */
    private static List<String> getParameterizedTypeFirstNameSegments(final String type) {
        final List<String> result = new ArrayList<>();
        // Strip comments before annotations so a line comment containing '@' cannot swallow the type that follows it.
        final String source = stripLeadingAndInlineAnnotations(stripJavaTypeComments(type));
        final int len = source.length();
        boolean afterDot = false;
        int i = 0;

        while (i < len) {
            final char ch = source.charAt(i);

            if (Character.isWhitespace(ch)) {
                i++;
                continue;
            }

            final int cp = source.codePointAt(i);

            if (!Character.isJavaIdentifierStart(cp)) {
                afterDot = ch == '.';
                i += Character.charCount(cp);
                continue;
            }

            final int start = i;
            final int firstSegmentEnd = javaIdentifierEnd(source, start);
            i = firstSegmentEnd;

            while (i < len && Character.isWhitespace(source.charAt(i))) {
                i++;
            }

            // A qualified type can have whitespace on either side of the dot.
            while (i < len && source.charAt(i) == '.') {
                int segment = i + 1;

                while (segment < len && Character.isWhitespace(source.charAt(segment))) {
                    segment++;
                }

                i = javaIdentifierEnd(source, segment);

                while (i < len && Character.isWhitespace(source.charAt(i))) {
                    i++;
                }
            }

            // WHY !afterDot: in "Outer<A>.Optional<B>", Optional follows ">." so it is a member type of Outer<A>
            // rather than an unqualified reference to java.util.Optional.
            if (!afterDot && i < len && source.charAt(i) == '<') {
                result.add(source.substring(start, firstSegmentEnd));
            }

            afterDot = false;
        }

        return result;
    }

    /**
     * Recognizes the field declarations described by {@link EntityCodeConfig#additionalClassBodySource}.
     *
     * @param lines the class body source lines
     * @return one tuple of (type, field name) per recognized field, in source order
     */
    private static List<Tuple2<String, String>> parseAdditionalFields(final List<String> lines) {
        final List<Tuple2<String, String>> result = new ArrayList<>();

        for (final String rawLine : lines) {
            // Strip comments from declarations without changing literals such as "https://...".
            // The line scan also collects generic java.util imports for fields in nested types.
            final String line = Strings.strip(stripJavaComments(rawLine));

            // Avoid allocating a list of declarations for ordinary statements. Search the entire line
            // because a package-private declaration can precede a visible field on the same line.
            // The per-declaration check below still rejects matches in literals and identifiers.
            if (!line.endsWith(";") || (!line.contains("private") && !line.contains("protected") && !line.contains("public"))) {
                continue;
            }

            // One physical line may contain multiple declarations. Split only at top-level
            // semicolons so literals and nested initializer expressions remain intact.
            for (final String rawDeclaration : splitJavaFieldDeclarations(line)) {
                final String declaration = Strings.strip(rawDeclaration);
                final int afterVisibility = stripLeadingVisibilityModifier(declaration);

                if (afterVisibility < 0) {
                    continue;
                }

                String decl = declaration.substring(afterVisibility).stripLeading();

                // Strip modifiers and interspersed annotations to leave the bare type.
                while (!decl.isEmpty()) {
                    if (decl.charAt(0) == '@') {
                        final int afterAnnotation = skipLeadingJavaAnnotation(decl, 0);

                        if (afterAnnotation > 0) {
                            decl = decl.substring(afterAnnotation).stripLeading();
                            continue;
                        }
                    }

                    final int tokenEnd = javaIdentifierEnd(decl, 0);

                    if (tokenEnd > 0 && tokenEnd < decl.length() && Character.isWhitespace(decl.charAt(tokenEnd))
                            && Strings.equalsAny(decl.substring(0, tokenEnd), "static", "final", "transient", "volatile")) {
                        decl = decl.substring(tokenEnd).stripLeading();
                    } else {
                        break;
                    }
                }

                try {
                    result.addAll(parseAdditionalFieldDeclaration(decl));
                } catch (final IllegalArgumentException e) {
                    // Not a field if a parameter list or body (outside annotations) precedes any initializer: a one-line type
                    // or method declaration (including native/abstract methods with a throws clause), e.g.
                    // "public enum Status { A, B };" or "public native void foo() throws IOException;".
                    final String declarationHead = stripLeadingAndInlineAnnotations(stripJavaInitializer(decl));

                    if (declarationHead.indexOf('(') < 0 && declarationHead.indexOf('{') < 0) {
                        throw e;
                    }
                }
            }
        }

        return result;
    }

    /**
     * Returns the index directly after a leading {@code private}, {@code protected}, or {@code public} modifier (before
     * the whitespace that must follow it), or {@code -1} if {@code declaration} does not start with such a modifier
     * followed by Java whitespace (spaces, tabs, etc.).
     */
    private static int stripLeadingVisibilityModifier(final String declaration) {
        final int tokenEnd = javaIdentifierEnd(declaration, 0);

        if (tokenEnd == 0 || tokenEnd >= declaration.length() || !Character.isWhitespace(declaration.charAt(tokenEnd))) {
            return -1;
        }

        final String token = declaration.substring(0, tokenEnd);
        return "private".equals(token) || "protected".equals(token) || "public".equals(token) ? tokenEnd : -1;
    }

    /**
     * Skips {@code '@'} and the (possibly qualified) annotation name starting at {@code atIndex}, including
     * interspersed whitespace and Java comments. Returns the index right after the name and trailing whitespace/comments
     * (pointing at {@code '('} when an argument list follows), or {@code -1} if malformed.
     */
    private static int skipJavaAnnotationName(final String src, final int atIndex) {
        final int len = src.length();
        int i = skipJavaWhitespaceAndComments(src, atIndex + 1);

        if (i >= len || !Character.isJavaIdentifierStart(src.codePointAt(i))) {
            return -1;
        }

        while (true) {
            i = javaIdentifierEnd(src, i);
            final int j = skipJavaWhitespaceAndComments(src, i);

            if (j >= len || src.charAt(j) != '.') {
                return j;
            }

            final int next = skipJavaWhitespaceAndComments(src, j + 1);

            if (next >= len || !Character.isJavaIdentifierStart(src.codePointAt(next))) {
                return -1;
            }

            i = next;
        }
    }

    /**
     * Returns the index of the opening {@code '('} of the annotation argument list starting at {@code atIndex}
     * (skipping whitespace and comments around the annotation name), or {@code -1} if the annotation has no arguments.
     */
    private static int findJavaAnnotationArgumentsStart(final String src, final int atIndex) {
        final int afterName = skipJavaAnnotationName(src, atIndex);
        return afterName >= 0 && afterName < src.length() && src.charAt(afterName) == '(' ? afterName : -1;
    }

    private static int skipLeadingJavaAnnotation(final String src, final int atIndex) {
        int i = skipJavaAnnotationName(src, atIndex);

        if (i < 0) {
            return -1;
        }

        final int len = src.length();

        if (i < len && src.charAt(i) == '(') {
            int depth = 0;

            while (i < len) {
                final char ch = src.charAt(i);

                if (isJavaCommentStart(src, i)) {
                    i = skipJavaWhitespaceAndComments(src, i); // an unclosed comment ends the scan without a ')'
                } else if (src.startsWith("\"\"\"", i)) {
                    i = skipJavaTextBlock(src, i);
                } else if (ch == '"' || ch == '\'') {
                    int end = i + 1;

                    while (end < len && src.charAt(end) != ch && src.charAt(end) != '\n' && src.charAt(end) != '\r') {
                        end += src.charAt(end) == '\\' ? 2 : 1;
                    }

                    if (end >= len || src.charAt(end) != ch) {
                        return -1; // unclosed literal
                    }

                    i = end + 1;
                } else if (ch == '(') {
                    depth++;
                    i++;
                } else if (ch == ')') {
                    if (--depth == 0) {
                        return i + 1;
                    }

                    i++;
                } else {
                    i++;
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
     * only the non-whitespace, non-comment code after the end of the statement that text block belongs to (its first
     * {@code ;} after the closing delimiter at the brace depth the line begins at or a lower one) is returned, preceded by
     * a space (nothing if that statement does not end on the line or only whitespace/comments follow); the code after each
     * later {@code ;} at a lower depth than the previous one is returned as well when non-whitespace, non-comment code
     * follows, preceded by a space. Likewise, code following the closing brace of an enclosing or sibling block is
     * returned, preceded by a space, only when the next non-whitespace, non-comment token can start a declaration or statement
     * (skipping expression tails such as {@code [0];}, {@code instanceof String[]} or {@code + ""}), which also
     * lowers the subsequent {@code ;} emission depth below that brace depth. Of a line that begins inside a block comment,
     * only the code after the end of that comment is returned, preceded by a space in place of the comment (nothing if the
     * comment does not end on the line). Comments that begin in code on a returned line are kept; see
     * {@link #stripJavaComments(String)}.
     *
     * @param source the class body source
     * @return the selected lines, in source order
     */
    private static List<String> getSourceCodeLines(final String source) {
        final List<String> result = new ArrayList<>();
        int braceDepth = 0;
        boolean inBlockComment = false;
        boolean inTextBlock = false;

        for (final String line : LINE_SPLITTER.split(source, -1)) {
            if (!inBlockComment && !inTextBlock) {
                result.add(line);
            }

            // WHY: code may follow the end of a block comment begun on an earlier line ("*/ private List<String> tags;");
            // dropping the whole line lost that declaration (no java.util import, no copy() assignment).
            boolean addCodeAfterComment = inBlockComment;
            // WHY: likewise after a text block ("""; private List<String> tags;"). The code right after its closing delimiter
            // continues the statement begun on an earlier line, so the code after that statement's ';' is returned.
            boolean addCodeAfterTextBlock = inTextBlock;
            // WHY: the statement may end at a lower brace depth than the line begins at ("""}; private List<String> tags;"
            // closing an array initializer), lie in a body closed by "};" (anonymous class/lambda), or lie in a method
            // closed by "}" followed directly by a field ("""; } private List<String> tags;"). Track both statementEndDepth
            // (for ';') and blockCloseDepth (for '}') so fields after either delimiter are captured.
            int statementEndDepth = braceDepth;
            int blockCloseDepth = braceDepth;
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
                    if (skipJavaWhitespaceAndComments(line, i + 1) < len) {
                        result.add(" " + line.substring(i + 1));
                    }
                    statementEndDepth = braceDepth - 1;
                    addCodeAfterTextBlock = false; // a text block opened later on the line is part of the code returned
                } else if (ch == '{') {
                    braceDepth++;
                } else if (ch == '}' && braceDepth > 0) {
                    braceDepth--;

                    if (textBlockStatementOpen && braceDepth <= blockCloseDepth) {
                        blockCloseDepth = braceDepth;
                        final int nextCode = skipJavaWhitespaceAndComments(line, i + 1);

                        // WHY: A method or initializer block ends with '}' without a trailing ';': emit the code following
                        // '}' only when another declaration/statement starts there (annotation or identifier), skipping
                        // array/operator/lambda/anonymous-class tails like "[0];" or "+ \"\";". Checking
                        // braceDepth <= blockCloseDepth also captures declarations after sibling blocks at the same depth
                        // (e.g. '"""; } void n() {} private List<String> tags;', '"""; } {} private List<String> tags;', or
                        // '@Label("""\n x\n """) void m() {} private List<String> tags;'). Setting statementEndDepth to
                        // braceDepth - 1 avoids redundant re-emission on a later ';' at the same depth because
                        // parseAdditionalFields now splits multi-declaration lines via splitJavaFieldDeclarations.
                        if (nextCode < len) {
                            final char nextCh = line.charAt(nextCode);

                            // An instanceof tail can still close parentheses opened before the text block.
                            // Starting a fresh declaration there would hide the next field's semicolon.
                            final boolean instanceOf = line.startsWith("instanceof", nextCode)
                                    && javaIdentifierEnd(line, nextCode) == nextCode + "instanceof".length();
                            if (nextCh == '@' || (Character.isJavaIdentifierStart(line.codePointAt(nextCode)) && !instanceOf)) {
                                result.add(" " + line.substring(i + 1));
                                statementEndDepth = braceDepth - 1;
                                addCodeAfterTextBlock = false;
                            }
                        }
                    }
                }
            }
        }

        return result;
    }

    /**
     * Builds a metadata-only query for the specified table under the fixed identifier-quoting policy. The public
     * overloads validate {@code tableName} with {@link #checkTableName(String)} before they obtain the connection.
     *
     * @param conn the connection; used to resolve the identifier delimiter only if quoting is enabled
     * @param tableName the validated name of the table to query
     * @return a {@code SELECT} statement that matches no rows, used to read column metadata
     * @throws UncheckedSQLException if reading database product or identifier quote metadata fails when quoting is enabled.
     */
    private static String createQueryByTableName(final Connection conn, final String tableName) throws UncheckedSQLException {
        return createQueryByRenderedTableName(SqlIdentifierUtil.renderTableNameWithQuote(tableName, identifierQuote(conn)));
    }

    /**
     * Returns the connection's identifier delimiter, or {@code null} without accessing the connection while identifier
     * quoting is disabled.
     *
     * @param conn the connection
     * @return the identifier delimiter, or {@code null} when quoting is disabled or unsupported
     * @throws UncheckedSQLException if reading database product or identifier quote metadata fails when quoting is enabled.
     */
    private static String identifierQuote(final Connection conn) throws UncheckedSQLException {
        return SqlIdentifierUtil.isIdentifierQuotingEnabled() ? SqlIdentifierUtil.quoteString(conn, JdbcUtil.getDBProductInfo(conn)) : null;
    }

    /**
     * Builds a {@code SELECT} query with a {@code WHERE 1 > 2} condition that matches no rows; used to obtain
     * column metadata through {@link ResultSetMetaData} without reading any data.
     *
     * @param renderedTableName the table name as rendered for SQL
     * @return a {@code SELECT} statement that matches no rows
     */
    private static String createQueryByRenderedTableName(final String renderedTableName) {
        return "SELECT * FROM " + renderedTableName + " WHERE 1 > 2";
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
     * classes are mapped to their primitive names. An unresolvable class name is kept as reported. When the driver
     * cannot supply a class name or reports {@code java.lang.Object}, the SQL type code or name supplies the type
     * (see {@link #getColumnClassNameBySqlType(ResultSetMetaData, int)}), falling back to {@code Object}.
     *
     * @param rsmd the result-set metadata
     * @param columnIndex the 1-based column index
     * @param description the previously inspected column types, or {@code null} for an executed result set
     * @return the Java type name to use for the column
     * @throws SQLException if the metadata cannot be read
     */
    private static String getColumnClassName(final ResultSetMetaData rsmd, final int columnIndex, final PreparedColumns description) throws SQLException {
        String columnClassName = description == null ? optionalMetadata(() -> JdbcUtil.declaredColumnClassName(rsmd, columnIndex))
                : description.classNames()[columnIndex - 1];

        if (Strings.isBlank(columnClassName) || Object.class.getName().equals(columnClassName)) {
            // Some drivers (e.g. SQLite) report a column's class from the value in the current row, so a result without
            // rows, such as the WHERE 1 > 2 metadata query, or a NULL first value reports every column as Object.
            columnClassName = getColumnClassNameBySqlType(rsmd, columnIndex);
        }

        try {
            columnClassName = ClassUtil.getCanonicalClassName(ClassUtil.forName(columnClassName));
        } catch (final Exception | LinkageError e) {
            final String reportedName = columnClassName;
            JdbcUtil.logSafely(() -> logger.debug(e, "Failed to resolve JDBC column class({}); using reported name", reportedName));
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
        final String columnTypeName = Strings.nullToEmpty(optionalMetadata(() -> rsmd.getColumnTypeName(columnIndex)));
        final int parenIndex = columnTypeName.indexOf('(');
        // Drop a length/precision suffix such as VARCHAR(20) or DECIMAL(10, 2).
        final String typeName = (parenIndex < 0 ? columnTypeName : columnTypeName.substring(0, parenIndex)).trim().toUpperCase(Locale.ROOT);

        if ("DATETIME".equals(typeName)) {
            return ClassUtil.getCanonicalClassName(java.sql.Timestamp.class);
        }

        final Integer sqlType = optionalMetadata(() -> rsmd.getColumnType(columnIndex));
        String className = sqlType == null ? null : getClassNameBySqlType(sqlType);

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
        if (Strings.isEmpty(name) || !Character.isJavaIdentifierStart(name.codePointAt(0))) {
            return className;
        }

        // Package names are lower case and java.lang declares no lower-case type, so a lower-case qualifier is a subpackage.
        return name.indexOf('.') > 0 && Character.isLowerCase(name.codePointAt(0)) ? className : name;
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
     * <p>A self-qualified name such as {@code user.Address} in a class {@code user} must name a member type.
     * This includes the generated property-name interface and Lombok builder. Check all subsequent segments
     * against the additional body. A compiled {@code customFieldMappings} class cannot denote a member type.</p>
     *
     * @param className the generated class name
     * @param fieldNames the names of the generated fields, parallel to {@code fieldTypes}
     * @param fieldTypes the emitted types of the generated fields
     * @param classMappedFieldNames the generated fields whose type is a {@code customFieldMappings} class
     * @param validatedConfig the parsed additional fields and their annotations
     * @param memberTypes the additional member types, or {@code null} when none were declared
     * @param memberTypeNames the names of the member types of the class: those declared in the additional class body, and the
     *        generated property-name interface and builder class
     * @param generatePropNameTable whether the property-name interface (whose constants are of type {@code String}) is generated
     * @throws IllegalArgumentException if {@code className} obscures the leading package segment of a generated or additional field's
     *         type or of an additional field's annotation, or names a public {@code java.lang} type that a generated field's type (or the
     *         property-name interface) refers to by its simple name
     */
    private static void checkGeneratedClassNameShadowsOrObscuresTypes(final String className, final List<String> fieldNames, final List<String> fieldTypes,
            final Set<String> classMappedFieldNames, final ValidatedEntityConfig validatedConfig, final MemberTypeScope memberTypes,
            final Set<String> memberTypeNames, final boolean generatePropNameTable) throws IllegalArgumentException {
        final String suggestion = ". Configure EntityCodeConfig.className with a different name";
        final Predicate<List<String>> isMemberType = names -> !names.isEmpty() && memberTypeNames.contains(names.getFirst())
                && (names.size() == 1 || memberTypes != null && memberTypes.contains(names.getFirst(), names.subList(1, names.size())));

        for (int i = 0, size = fieldTypes.size(); i < size; i++) {
            if (obscuresLeadingPackageSegment(className, fieldTypes.get(i),
                    classMappedFieldNames.contains(fieldNames.get(i)) ? names -> false : isMemberType)) {
                throw new IllegalArgumentException("Generated class name '" + className + "' obscures the package of type '" + fieldTypes.get(i)
                        + "' used by generated field '" + fieldNames.get(i) + "'" + suggestion);
            }
        }

        if (Character.isLowerCase(className.codePointAt(0))) {
            // The line scan also finds declarations in nested classes, but can miss a top-level field
            // that starts with an annotation, has package access or spans lines. Check the same complete
            // declarations used by copy() so javac cannot resolve a package name to the generated class.
            for (final Tuple2<String, String> field : validatedConfig.additionalFields()) {
                checkAdditionalFieldType(className, field._1, field._2, isMemberType);
            }

            for (final AdditionalBodyField field : validatedConfig.topLevelFields()) {
                checkAdditionalFieldType(className, field.type(), field.name(), isMemberType);

                for (final String annotation : field.annotations()) {
                    if (obscuresLeadingPackageSegment(className, annotation, isMemberType)) {
                        throw new IllegalArgumentException("Generated class name '" + className + "' obscures the package of annotation '"
                                + getJavaAnnotationName(annotation) + "' used by additional field '" + field.name() + "'" + suggestion);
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
            // Type annotations and comments may separate a qualifier from its name. A name in an annotation
            // argument, such as the "Error" in java.lang.@Label("Error") Error, isn't a field type.
            // Only remove annotations here. Import pruning also needs the enum names in annotation arguments.
            final String fieldType = toJavacName(stripLeadingAndInlineAnnotations(stripJavaTypeComments(fieldTypes.get(i))));
            if (referencesUnqualifiedName(fieldType, className)) {
                throw new IllegalArgumentException("Generated class name '" + className + "' shadows java.lang." + className
                        + ", which the type of generated field '" + fieldNames.get(i) + "' refers to" + suggestion);
            }
        }

        // The types of additional fields are deliberately not checked for shadowing: the user wrote that source inside the
        // generated class, where the simple name resolves to the class itself (JLS 6.4.1), so it compiles as a self-reference,
        // e.g. "private Record parent;" in a class named Record.
    }

    private static void checkAdditionalFieldType(final String className, final String type, final String fieldName,
            final Predicate<List<String>> isMemberType) {
        if (obscuresLeadingPackageSegment(className, type, isMemberType)) {
            throw new IllegalArgumentException("Generated class name '" + className + "' obscures the package of type '" + type + "' used by additional field '"
                    + fieldName + "'. Configure EntityCodeConfig.className with a different name");
        }
    }

    private static boolean obscuresLeadingPackageSegment(final String className, final String typeSource) {
        return obscuresLeadingPackageSegment(className, typeSource, names -> false);
    }

    /**
     * Tests whether {@code className} obscures the leading package segment of a qualified type name in {@code typeSource}.
     * Whitespace and comments around the {@code '.'} and type annotations after it ({@code user . @A Address}) are allowed,
     * as Java allows them; a segment after such an annotation ({@code org.acme.@A user.Inner}) is not a leading one.
     * Of an annotation only the (possibly qualified) name is checked, not its argument list: the arguments are
     * expressions, in which {@code user.MAX} or {@code user.class} names the class itself; string and character literals
     * are not names.
     *
     * @param className the generated class name
     * @param typeSource the type source, which may contain several (e.g. generic) type names
     * @param isMemberType whether the names that follow {@code className} (never {@code null}, possibly empty) name a member type of
     *        it: {@code className.M} then is a self-qualified member type name, not an obscured package
     * @return {@code true} if a qualified name in {@code typeSource} starts with {@code className} as an obscured package name
     */
    private static boolean obscuresLeadingPackageSegment(final String className, final String typeSource, final Predicate<List<String>> isMemberType) {
        // A capitalized qualifier (for example Map in Map.Entry) is treated as a type, following Java package conventions.
        if (!Character.isLowerCase(className.codePointAt(0)) || Strings.isEmpty(typeSource) || typeSource.indexOf('.') <= 0) {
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
                // A malformed annotation can fall through the annotation scanner with its arguments intact.
                i = typeSource.startsWith("\"\"\"", i) ? skipJavaTextBlock(typeSource, i) : skipJavaLiteral(typeSource, i);
                previousToken = ch;
                continue;
            }

            if (ch == '@') {
                final int afterAnnotation = skipLeadingJavaAnnotation(typeSource, i);

                // WHY skip the arguments: they are expressions, in which the class name is in scope as a type (JLS 6.3), so
                // "user.MAX" (a constant of the class) or "user.class" in @A(...) compiles in a class user; only the
                // annotation's own (possibly qualified) name is a type name to check.
                if (afterAnnotation > i) {
                    final int argsStart = findJavaAnnotationArgumentsStart(typeSource, i);
                    final int nameEnd = argsStart >= 0 ? argsStart : afterAnnotation;

                    if (obscuresLeadingPackageSegment(className, typeSource.substring(i + 1, nameEnd), isMemberType)) {
                        return true;
                    }

                    // WHY previousToken is kept: a type annotation (with or without arguments) may stand between the '.' and
                    // the next segment, so in "org.acme.@A user.Inner" the segment user is still qualified by org.acme and is
                    // not a leading name; taking the annotation for the previous token rejected that type in a class user.
                    i = afterAnnotation;
                    continue;
                }
            }

            if (!Character.isJavaIdentifierStart(typeSource.codePointAt(i))) {
                previousToken = ch;
                i++;
                continue;
            }

            final int start = i;
            i = javaIdentifierEnd(typeSource, i);

            if (previousToken != '.' && className.equals(toJavacName(typeSource.substring(start, i)))) {
                final int dot = afterJavaTypeSegment(typeSource, i);

                // WHY the member types: inside the class its own name is in scope as a type (JLS 6.3), so className.M names its
                // member type M (JLS 6.5.5.2) and compiles; only without such a member is className taken for an obscured package.
                if (dot < len && typeSource.charAt(dot) == '.' && !isMemberType.test(memberNamesAfterDot(typeSource, dot))) {
                    return true;
                }
            }

            previousToken = 'a';
        }

        return false;
    }

    /**
     * Returns the identifiers after the dot in a qualified type, including those after a parameterized segment.
     * The outer scan independently checks the names inside its type arguments.
     *
     * @param source the type source
     * @param dotIndex the index of the {@code '.'}
     * @return the identifiers; empty if none follows
     */
    private static List<String> memberNamesAfterDot(final String source, final int dotIndex) {
        final int len = source.length();
        final List<String> names = new ArrayList<>(2);

        for (int dot = dotIndex; dot < len && source.charAt(dot) == '.';) {
            int start = skipJavaWhitespaceAndComments(source, dot + 1);

            while (start < len && source.charAt(start) == '@') {
                final int afterAnnotation = skipLeadingJavaAnnotation(source, start);

                if (afterAnnotation <= start) {
                    return names;
                }

                start = skipJavaWhitespaceAndComments(source, afterAnnotation);
            }

            if (start >= len || !Character.isJavaIdentifierStart(source.codePointAt(start))) {
                break;
            }

            final int end = javaIdentifierEnd(source, start);
            names.add(toJavacName(source.substring(start, end)));
            dot = afterJavaTypeSegment(source, end);
        }

        return names;
    }

    private static int afterJavaTypeSegment(final String source, final int end) {
        final int next = skipJavaWhitespaceAndComments(source, end);
        return next < source.length() && source.charAt(next) == '<' ? skipJavaWhitespaceAndComments(source, skipJavaTypeArguments(source, next)) : next;
    }

    // An annotation argument can contain comparisons, strings and comments with angle brackets.
    private static int skipJavaTypeArguments(final String source, final int opening) {
        int depth = 1;
        int i = opening + 1;
        while (i < source.length() && depth > 0) {
            final char ch = source.charAt(i);
            if (isJavaCommentStart(source, i)) {
                i = skipJavaWhitespaceAndComments(source, i);
            } else if (ch == '@') {
                final int after = skipLeadingJavaAnnotation(source, i);
                i = after > i ? after : i + 1;
            } else {
                if (ch == '<') {
                    depth++;
                } else if (ch == '>') {
                    depth--;
                }
                i++;
            }
        }
        return i;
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
     * Skips the single-line string or character literal opening at {@code quoteIndex}. Text blocks ({@code """}) are not
     * handled here; callers that may encounter text blocks (for example in annotation arguments) must check for
     * {@code """} and call {@link #skipJavaTextBlock(String, int)} before calling this method.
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
     * Skips the Java text block ({@code """..."""}) opening at {@code startIndex}, honoring backslash escapes
     * (such as {@code \"""} and {@code \\}).
     *
     * @param source the Java source
     * @param startIndex the index of the opening {@code """} delimiter
     * @return the index after the closing {@code """}, or the source length if the text block is not closed
     */
    private static int skipJavaTextBlock(final String source, final int startIndex) {
        final int len = source.length();
        int end = startIndex + 3;

        while (end < len && !source.startsWith("\"\"\"", end)) {
            end += source.charAt(end) == '\\' ? 2 : 1; // an escaped character, such as \""", doesn't close it
        }

        return end < len ? end + 3 : len;
    }

    /**
     * Tests whether {@code ch} is an ASCII uppercase letter ({@code 'A'} through {@code 'Z'}).
     *
     * @param ch the character to test
     * @return {@code true} if {@code ch} is between {@code 'A'} and {@code 'Z'} inclusive
     */
    private static boolean isAsciiUpperCase(final char ch) {
        return ch >= 'A' && ch <= 'Z';
    }

    /**
     * Tests whether {@code simpleName} names a public top-level type declared in {@code java.lang}, without initializing it.
     *
     * @param simpleName a valid Java type identifier
     * @return {@code true} if {@code java.lang.simpleName} is a public top-level type
     */
    private static boolean isPublicJavaLangType(final String simpleName) {
        if (Strings.isEmpty(simpleName) || !isAsciiUpperCase(simpleName.charAt(0))) {
            return false;
        }

        final Boolean cached = PUBLIC_JAVA_LANG_TYPE_CACHE.get(simpleName);

        if (cached != null) {
            return cached;
        }

        boolean isPublic;

        try {
            // Class.forName resolves binary names like Thread$State; only top-level java.lang types are implicitly imported (JLS 7.3).
            final Class<?> cls = Class.forName("java.lang." + simpleName, false, null);
            isPublic = cls.getEnclosingClass() == null && Modifier.isPublic(cls.getModifiers());
        } catch (final ClassNotFoundException | LinkageError e) {
            isPublic = false;
        }

        if (isPublic || PUBLIC_JAVA_LANG_TYPE_CACHE.size() < MAX_JAVA_LANG_TYPE_CACHE_SIZE) {
            PUBLIC_JAVA_LANG_TYPE_CACHE.putIfAbsent(simpleName, isPublic);
        }

        return isPublic;
    }

    /**
     * Tests whether Java source refers to {@code simpleName} as an unqualified name: {@code String} is referenced by
     * {@code String[]} and {@code Map<String, Integer>}, but not by {@code java.lang.String}.
     *
     * @param source the source without comments and literal contents
     * @param simpleName the simple name to look for
     * @return {@code true} if a name in {@code source} that is not preceded by a {@code .} qualifier equals {@code simpleName}
     */
    private static boolean referencesUnqualifiedName(final String source, final String simpleName) {
        boolean afterDot = false;

        for (int i = 0, len = source.length(); i < len;) {
            if (Character.isWhitespace(source.charAt(i))) {
                i++;
                continue;
            }

            if (!Character.isJavaIdentifierStart(source.codePointAt(i))) {
                afterDot = source.charAt(i++) == '.';
                continue;
            }

            final int start = i;
            i = javaIdentifierEnd(source, i);
            if (!afterDot && i - start == simpleName.length() && source.startsWith(simpleName, start)) {
                return true;
            }
            afterDot = false;
        }

        return false;
    }

    /**
     * Maps a column class name to the field type name used in generated source, applying the configured
     * conversions ({@code BigInteger} to {@code long}, {@code BigDecimal} to {@code double}, and boxing of
     * primitives). A customized type is returned unchanged apart from stripping the {@code "java.lang."} prefix of a
     * {@code java.lang} type.
     *
     * @param columnClassName the column class name; {@code java.lang.Object} is returned when {@code null} or blank
     * @param isCustomizedType whether a customized type is configured for the column
     * @param configToUse the effective entity code configuration
     * @return the Java type name for the generated field
     */
    private static String mapColumnClassName(final String columnClassName, final boolean isCustomizedType, final EntityCodeConfig configToUse) {
        if (Strings.isBlank(columnClassName)) {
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
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection, if {@code tableName} is {@code null} or blank, or if the table has no columns.
     *         This also applies to malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     */
    public static String generateSelectSql(final DataSource ds, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        return generateSelectSql(ds, tableName, null, null);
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
        return generateSelectSql(conn, tableName, null, null);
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
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection, or if {@code tableName} is {@code null} or blank, or if all columns are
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

        final Set<String> excluded = toExcludedColumnNameSet(excludedColumnNames);
        return withConnection(ds, conn -> buildSelectSql(conn, tableName, excluded, whereClause));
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
        checkTableName(tableName);

        return buildSelectSql(conn, tableName, toExcludedColumnNameSet(excludedColumnNames), whereClause);
    }

    private static String buildSelectSql(final Connection conn, final String tableName, final Set<String> excluded, final String whereClause) {
        return withTableColumns(conn, tableName, (allColumnLabels, renderedTableName, identifierQuote, unquotedIdentifierCase) -> {
            final List<String> columnLabelList = filterColumnLabels(allColumnLabels, excluded, Collections.emptySet());
            checkColumnLabels(columnLabelList, tableName);

            return Strings.join(renderColumnLabels(columnLabelList, identifierQuote, unquotedIdentifierCase), ", ", "SELECT ",
                    " FROM " + renderedTableName + (Strings.isBlank(whereClause) ? Strings.EMPTY : " WHERE " + whereClause));
        });
    }

    // A table probe owns its statement and result set, but never the caller's connection. Generate inside
    // their scope so that a validation failure stays primary even if the driver also fails during cleanup.
    private static String withTableColumns(final Connection conn, final String tableName,
            final QuadFunction<List<String>, String, String, Integer, String> generator) {
        final String identifierQuote = identifierQuote(conn);
        final String renderedTableName = SqlIdentifierUtil.renderTableNameWithQuote(tableName, identifierQuote);
        final String query = createQueryByRenderedTableName(renderedTableName);

        try {
            // The zero-row metadata query can still abort a PostgreSQL transaction if the table is missing.
            return JdbcUtil.runWithTableProbeSavepoint(conn,
                    () -> JdbcFailures.useAndClose(JdbcUtil.prepareStatement(conn, query), stmt -> JdbcFailures.useAndClose(stmt.executeQuery(), rs -> {
                        final int unquotedIdentifierCase = SqlIdentifierUtil.isIdentifierQuotingEnabled() ? 0 : getUnquotedIdentifierCase(conn);
                        return generator.apply(JdbcUtil.requireColumnLabels(rs), renderedTableName, identifierQuote, unquotedIdentifierCase);
                    })));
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
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection, if {@code tableName} is {@code null} or blank, or if the table has no columns.
     *         This also applies to malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     */
    public static String generateInsertSql(final DataSource ds, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        return generateInsertSql(ds, tableName, null);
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
        return generateInsertSql(conn, tableName, null);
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
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection, or if {@code tableName} is {@code null} or blank, or if all columns are
     *         excluded leaving no columns for the INSERT statement. This also applies to malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     * @see #generateInsertSql(DataSource, String)
     * @see #generateInsertSql(Connection, String, Collection)
     * @see #generateNamedInsertSql(DataSource, String, Collection)
     */
    public static String generateInsertSql(final DataSource ds, final String tableName, final Collection<String> excludedColumnNames)
            throws IllegalArgumentException, UncheckedSQLException {
        return generateInsertSql(ds, tableName, excludedColumnNames, false);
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
        return generateInsertSql(conn, tableName, excludedColumnNames, false);
    }

    private static String generateInsertSql(final DataSource ds, final String tableName, final Collection<String> excludedColumnNames, final boolean named) {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);

        final Set<String> excluded = toExcludedColumnNameSet(excludedColumnNames);
        return withConnection(ds, conn -> buildInsertSql(conn, tableName, excluded, named));
    }

    private static String generateInsertSql(final Connection conn, final String tableName, final Collection<String> excludedColumnNames, final boolean named) {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);

        return buildInsertSql(conn, tableName, toExcludedColumnNameSet(excludedColumnNames), named);
    }

    private static String buildInsertSql(final Connection conn, final String tableName, final Set<String> excluded, final boolean named) {
        return withTableColumns(conn, tableName, (allColumnLabels, renderedTableName, identifierQuote, unquotedIdentifierCase) -> {
            final List<String> columns = filterColumnLabels(allColumnLabels, excluded, Collections.emptySet());
            checkColumnLabels(columns, tableName);

            final String values;
            if (named) {
                final NamedParameters parameters = new NamedParameters(tableName);
                final StringBuilder placeholders = new StringBuilder();

                for (final String column : columns) {
                    if (!placeholders.isEmpty()) {
                        placeholders.append(", ");
                    }

                    placeholders.append(':').append(parameters.name(column));
                }
                values = placeholders.toString();
            } else {
                values = Strings.repeat("?", columns.size(), ", ");
            }

            return Strings.join(renderColumnLabels(columns, identifierQuote, unquotedIdentifierCase), ", ", "INSERT INTO " + renderedTableName + "(",
                    ") VALUES (" + values + ")");
        });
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
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection, or if {@code tableName} is {@code null} or blank, the table has no columns, or
     *         two column names map to the same (or an invalid) named parameter. This also applies to malformed qualified table names or blank column
     *         labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     */
    public static String generateNamedInsertSql(final DataSource ds, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        return generateNamedInsertSql(ds, tableName, null);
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
        return generateNamedInsertSql(conn, tableName, null);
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
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection, or if {@code tableName} is {@code null} or blank, all columns are excluded, or
     *         two included column names map to the same (or an invalid) named parameter. This also applies to malformed qualified table names or blank
     *         column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     */
    public static String generateNamedInsertSql(final DataSource ds, final String tableName, final Collection<String> excludedColumnNames)
            throws IllegalArgumentException, UncheckedSQLException {
        return generateInsertSql(ds, tableName, excludedColumnNames, true);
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
        return generateInsertSql(conn, tableName, excludedColumnNames, true);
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
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection, or if {@code tableName} is {@code null} or blank, or the table has no columns
     *         for the SET clause. This also applies to malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     */
    public static String generateUpdateSql(final DataSource ds, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        return generateUpdateSql(ds, tableName, null, null, null, false);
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
        return generateUpdateSql(conn, tableName, null, null, null, false);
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
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection, or if either name is {@code null} or blank, the key column is missing or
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

        return withConnection(ds, conn -> buildUpdateSql(conn, tableName, Collections.emptySet(), List.of(keyColumnName), null, false));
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
        return buildUpdateSql(conn, tableName, Collections.emptySet(), List.of(keyColumnName), null, false);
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
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection, or if {@code tableName} is {@code null} or blank, a key column name is {@code null}, blank,
     *         missing, or ambiguous, or no columns remain for the SET clause after exclusions. This also applies to malformed qualified table names or
     *         blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     * @see #generateUpdateSql(DataSource, String, String)
     * @see #generateUpdateSql(Connection, String, Collection, Collection, String)
     * @see #generateNamedUpdateSql(DataSource, String, Collection, Collection, String)
     */
    public static String generateUpdateSql(final DataSource ds, final String tableName, final Collection<String> excludedColumnNames,
            final Collection<String> keyColumnNames, final String whereClause) throws IllegalArgumentException, UncheckedSQLException {
        return generateUpdateSql(ds, tableName, excludedColumnNames, keyColumnNames, whereClause, false);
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
        return generateUpdateSql(conn, tableName, excludedColumnNames, keyColumnNames, whereClause, false);
    }

    private static String generateUpdateSql(final DataSource ds, final String tableName, final Collection<String> excludedColumnNames,
            final Collection<String> keyColumnNames, final String whereClause, final boolean named) {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);

        final List<String> keys = snapshotKeyColumnNames(keyColumnNames);
        final Set<String> excluded = toExcludedColumnNameSet(excludedColumnNames);
        return withConnection(ds, conn -> buildUpdateSql(conn, tableName, excluded, keys, whereClause, named));
    }

    private static String generateUpdateSql(final Connection conn, final String tableName, final Collection<String> excludedColumnNames,
            final Collection<String> keyColumnNames, final String whereClause, final boolean named) {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(tableName, cs.tableName);
        checkTableName(tableName);
        final List<String> keys = snapshotKeyColumnNames(keyColumnNames);
        return buildUpdateSql(conn, tableName, toExcludedColumnNameSet(excludedColumnNames), keys, whereClause, named);
    }

    private static List<String> snapshotKeyColumnNames(final Collection<String> keyColumnNames) {
        if (keyColumnNames == null) {
            return Collections.emptyList();
        }

        // A shrinking live view could silently remove part or all of the WHERE predicate.
        final int expected = keyColumnNames.size();
        final List<String> keys = new ArrayList<>(expected);
        for (final String keyColumnName : keyColumnNames) {
            N.checkArgNotBlank(keyColumnName, "An element of 'keyColumnNames' cannot be null or empty or blank");
            keys.add(keyColumnName);
        }

        N.checkArgument(keys.size() == expected, "The size of 'keyColumnNames' changed while it was copied");
        return keys;
    }

    private static String buildUpdateSql(final Connection conn, final String tableName, final Set<String> excluded, final List<String> keys,
            final String whereClause, final boolean named) {
        return withTableColumns(conn, tableName, (allColumnLabels, renderedTableName, identifierQuote, unquotedIdentifierCase) -> {
            final Set<String> resolvedKeyColumnNames = resolveKeyColumnNames(keys, allColumnLabels, tableName);
            final List<String> columns = filterColumnLabels(allColumnLabels, excluded, resolvedKeyColumnNames);
            checkUpdateSetColumnLabels(columns, tableName);

            // The SET and WHERE clauses share a parameter namespace, even when spelled differently in metadata.
            final NamedParameters parameters = named ? new NamedParameters(tableName) : null;
            final StringBuilder sql = new StringBuilder("UPDATE ").append(renderedTableName).append(" SET ");
            appendColumnAssignments(sql, columns, ", ", identifierQuote, unquotedIdentifierCase, parameters);

            if (!resolvedKeyColumnNames.isEmpty()) {
                sql.append(" WHERE ");
                appendColumnAssignments(sql, resolvedKeyColumnNames, " AND ", identifierQuote, unquotedIdentifierCase, parameters);

                if (Strings.isNotBlank(whereClause)) {
                    sql.append(" AND (").append(whereClause);
                    if (mayEndInLineComment(whereClause)) {
                        sql.append('\n');
                    }
                    sql.append(')');
                }
            } else if (Strings.isNotBlank(whereClause)) {
                sql.append(" WHERE ").append(whereClause);
            }

            return sql.toString();
        });
    }

    // Only a comment on the last line can hide the generated ')'. Include MySQL's # and the // of H2 and Snowflake.
    // A marker inside a literal adds harmless whitespace outside it, avoiding dialect-specific quote parsing.
    private static boolean mayEndInLineComment(final String condition) {
        for (int i = condition.length() - 1; i >= 0; i--) {
            final char ch = condition.charAt(i);
            // In LF-only dialects a bare CR is still part of the comment. An extra LF is
            // harmless on drivers that already considered the comment closed at the CR.
            if (ch == '\n') {
                break;
            }
            if (ch == '#' || ((ch == '-' || ch == '/') && i > 0 && condition.charAt(i - 1) == ch)) {
                return true;
            }
        }
        return false;
    }

    private static void appendColumnAssignments(final StringBuilder sql, final Collection<String> labels, final String delimiter, final String identifierQuote,
            final int unquotedIdentifierCase, final NamedParameters parameters) {
        boolean first = true;

        for (final String label : labels) {
            if (!first) {
                sql.append(delimiter);
            }

            first = false;
            final String parameter = parameters == null ? null : parameters.name(label);
            sql.append(SqlIdentifierUtil.renderStoredIdentifier(label, identifierQuote, unquotedIdentifierCase)).append(" = ");

            if (parameter != null) {
                sql.append(':').append(parameter);
            } else {
                sql.append('?');
            }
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
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection, or if {@code tableName} is {@code null} or blank, the table has no columns, or
     *         two column names map to the same (or an invalid) named parameter. This also applies to malformed qualified table names or blank column
     *         labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     */
    public static String generateNamedUpdateSql(final DataSource ds, final String tableName) throws IllegalArgumentException, UncheckedSQLException {
        return generateUpdateSql(ds, tableName, null, null, null, true);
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
        return generateUpdateSql(conn, tableName, null, null, null, true);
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
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection, or if either name is {@code null} or blank, the key column is missing or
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

        return withConnection(ds, conn -> buildUpdateSql(conn, tableName, Collections.emptySet(), List.of(keyColumnName), null, true));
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
        return buildUpdateSql(conn, tableName, Collections.emptySet(), List.of(keyColumnName), null, true);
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
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection, or if {@code tableName} is {@code null} or blank, a key column name is {@code null}, blank,
     *         missing, or ambiguous, no columns remain for the SET clause, or generated named parameters are invalid or collide. This also applies to
     *         malformed qualified table names or blank column labels.
     *         Identifier quoting is disabled: explicit delimiters, non-simple names, common reserved names, and
     *         metadata labels whose exact case would be folded are rejected.
     * @throws UncheckedSQLException if opening the connection, reading database or column metadata, querying the table, or closing JDBC resources
     *         fails
     * @see #generateNamedUpdateSql(DataSource, String, String)
     * @see #generateNamedUpdateSql(Connection, String, Collection, Collection, String)
     * @see #generateUpdateSql(DataSource, String, Collection, Collection, String)
     */
    public static String generateNamedUpdateSql(final DataSource ds, final String tableName, final Collection<String> excludedColumnNames,
            final Collection<String> keyColumnNames, final String whereClause) throws IllegalArgumentException, UncheckedSQLException {
        return generateUpdateSql(ds, tableName, excludedColumnNames, keyColumnNames, whereClause, true);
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
        return generateUpdateSql(conn, tableName, excludedColumnNames, keyColumnNames, whereClause, true);
    }

    /**
     * Converts an INSERT SQL statement to an UPDATE SQL statement without a WHERE clause.
     *
     * <p>This method delegates to {@link #convertInsertSqlToUpdateSql(DataSource, String, String)}
     * with a {@code null} where clause.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String insertSql = "INSERT INTO users(name, email) VALUES ('John', 'john@example.com')";
     * String updateSql = JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(dataSource, insertSql);
     * // UPDATE users SET name = 'John', email = 'john@example.com'
     * // The generated UPDATE has no WHERE clause and would affect every row.
     * }</pre>
     *
     * @param ds the data source used to resolve database-specific behavior
     * @param insertSql the INSERT SQL statement to convert
     * @return an UPDATE SQL statement derived from the INSERT statement
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection,
     *         if the INSERT SQL is {@code null}, blank, invalid, or cannot be converted, or if
     *         the database metadata reports a {@code null} or blank product name.
     *         Identifier quoting is disabled: explicitly delimited, non-simple or common reserved table/column names are rejected.
     * @throws UncheckedSQLException if acquiring a connection from {@code ds} outside the Spring acquisition path, or reading
     *         its database product metadata, fails while resolving the database product info. On the Spring acquisition path,
     *         such a failure propagates as Spring's unchecked {@code CannotGetJdbcConnectionException} (not declared, so this
     *         class names no Spring type in a signature).
     * @see #convertInsertSqlToUpdateSql(DataSource, String, String)
     * @see #convertInsertSqlToUpdateSql(Connection, String)
     */
    @Beta
    public static String convertInsertSqlToUpdateSql(final DataSource ds, final String insertSql) throws IllegalArgumentException, UncheckedSQLException {
        return convertInsertSqlToUpdateSql(ds, insertSql, null);
    }

    /**
     * Converts an INSERT SQL statement to an UPDATE SQL statement without a WHERE clause using an existing database connection.
     *
     * <p>This method delegates to {@link #convertInsertSqlToUpdateSql(Connection, String, String)}
     * with a {@code null} where clause.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection conn = ds.getConnection()) {
     *     String insertSql = "INSERT INTO users(name, email) VALUES ('John', 'john@example.com')";
     *     String updateSql = JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(conn, insertSql);
     *     // Returns: "UPDATE users SET name = 'John', email = 'john@example.com'"
     * }
     * }</pre>
     *
     * @param conn the database connection used to resolve database-specific behavior
     * @param insertSql the INSERT SQL statement to convert
     * @return an UPDATE SQL statement derived from the INSERT statement
     * @throws IllegalArgumentException if {@code conn} is {@code null}, if the INSERT SQL is {@code null}, blank, invalid, or cannot be converted, or if
     *         the database metadata reports a {@code null} or blank product name.
     *         Identifier quoting is disabled: explicitly delimited, non-simple or common reserved table/column names are rejected.
     * @throws UncheckedSQLException if reading database product metadata from {@code conn} fails
     * @see #convertInsertSqlToUpdateSql(Connection, String, String)
     * @see #convertInsertSqlToUpdateSql(DataSource, String)
     */
    @Beta
    public static String convertInsertSqlToUpdateSql(final Connection conn, final String insertSql) throws IllegalArgumentException, UncheckedSQLException {
        return convertInsertSqlToUpdateSql(conn, insertSql, null);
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
     *       and common SQL reserved names cause conversion to fail. In SQLite, non-ASCII spaces are part of
     *       an undelimited identifier, so a name containing one also fails this check.</li>
     *   <li>Value expressions are copied from the parsed {@code VALUES} list without re-quoting or re-escaping.
     *       The input expressions must be valid SQL. Conversion trims surrounding whitespace and keeps the
     *       terminating line break after a trailing line comment. On HSQLDB, appending a WHERE clause that
     *       contains a carriage return can extend a line comment. In that case, conversion uses CRLF for
     *       line comments previously terminated by LF alone. SQLite, MySQL, MariaDB, CockroachDB and Snowflake end a
     *       line comment only at LF.</li>
     *   <li>Both quotes in a doubled quote escape belong to the literal. Backslashes escape characters in MySQL/MariaDB
     *       strings, single-quoted Snowflake strings, and explicit {@code E'...'} escape strings on supporting databases.
     *       Continuations on a new line retain the first segment's escape rules, including in array subscripts.
     *       In SQLite a column called {@code e} can be followed by a single-quoted alias with a literal backslash.
     *       H2 also reads an apostrophe after a backslash as the end of an {@code E} string.
     *       On Oracle, {@code q} and {@code nq} literals may contain apostrophes and list delimiters.
     *       The parser also recognizes bracketed identifiers,
     *       PostgreSQL dollar-quoted strings, and SQL line/block comments while locating commas and parentheses in the column and value lists.
     *       A {@code $} after an identifier character (as in {@code a$b$c}) belongs to the identifier. SQLite
     *       accepts bind names such as {@code $name$} and {@code $ns::name(suffix)}. Non-ASCII spaces in a
     *       SQLite bind name and punctuation inside its suffix are preserved. Named placeholders such as
     *       {@code #{amount, jdbcType=BIGINT}} are copied together with their attributes.
     *       Comments in the column list are removed before the column names are validated. Comments in the value list are kept.</li>
     *   <li>Nested {@code ARRAY[...]} constructors, including {@code ARRAY[[...], [...]]}, and array subscripts are kept
     *       together. DuckDB and Snowflake also accept standalone arrays, and their struct, map and object
     *       literals in braces ({@code {'x': 1, 'y': 2}}) are kept together as well. Array elements follow the same literal
     *       and comment rules as other expressions. Parentheses, array brackets and braces must be
     *       paired and close in reverse order. On SQLite, SQL Server and ASE, brackets always delimit
     *       identifiers, so quotes or comment markers inside a bracketed alias remain literal.</li>
     *   <li>For MySQL/MariaDB, {@code #} also starts a line comment (except in a {@code #{name}} named-parameter placeholder,
     *       which is copied like any other value text), a {@code --} line comment must be followed by whitespace or a
     *       control character, and block comments do not nest. For PostgreSQL, CockroachDB, DuckDB, Vertica,
     *       Db2, Derby, SQL Server and H2, block comments nest. For other databases (for example Oracle, SQLite and HSQLDB),
     *       block comments do not nest. Outside MySQL/MariaDB, {@code --} always starts a line comment. H2 and Snowflake
     *       also accept {@code //} line comments.</li>
     *   <li>Multi-row value tuples and trailing clauses are rejected rather than silently discarded. A single trailing
     *       semicolon is accepted. Comments between the column list, {@code VALUES} and the value list are skipped, and
     *       comments after the value list or its semicolon are dropped. A MySQL/MariaDB executable comment in these
     *       positions or in the column list is SQL, so it is rejected like any other clause there.</li>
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
     * @throws IllegalArgumentException if {@code ds} is {@code null} or returns a {@code null} connection,
     *         if the INSERT SQL is {@code null}, blank, invalid, or cannot be converted, or if
     *         the database metadata reports a {@code null} or blank product name.
     *         Identifier quoting is disabled: explicitly delimited, non-simple or common reserved table/column names are rejected.
     * @throws UncheckedSQLException if acquiring a connection from {@code ds} outside the Spring acquisition path, or reading
     *         its database product metadata, fails while resolving the database product info. On the Spring acquisition path,
     *         such a failure propagates as Spring's unchecked {@code CannotGetJdbcConnectionException} (not declared, so this
     *         class names no Spring type in a signature).
     * @see #convertInsertSqlToUpdateSql(DataSource, String)
     * @see #convertInsertSqlToUpdateSql(Connection, String, String)
     */
    @Beta
    public static String convertInsertSqlToUpdateSql(final DataSource ds, final String insertSql, final String whereClause)
            throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(ds, cs.ds);
        final int tableNameStart = validateInsertIntoPrefix(insertSql);

        return convertInsertSqlToUpdateSql(JdbcUtil.getDBProductInfo(ds), insertSql, tableNameStart, whereClause);
    }

    /**
     * Converts an INSERT SQL statement to an UPDATE SQL statement with an optional WHERE clause using an existing database connection.
     *
     * <p>Applies the same parsing, validation, and dialect rules as
     * {@link #convertInsertSqlToUpdateSql(DataSource, String, String)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * try (Connection conn = ds.getConnection()) {
     *     String insertSql = "INSERT INTO products(name, price, stock) VALUES ('Widget', 19.99, 100)";
     *     String updateSql = JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(conn, insertSql, "id = 123");
     *     // Returns: "UPDATE products SET name = 'Widget', price = 19.99, stock = 100 WHERE id = 123"
     * }
     * }</pre>
     *
     * @param conn the database connection used to resolve database-specific behavior
     * @param insertSql the INSERT SQL statement to convert
     * @param whereClause the WHERE clause to append (without the {@code WHERE} keyword). Ignored when {@code null} or blank.
     * @return an UPDATE SQL statement derived from the INSERT statement with the specified WHERE clause
     * @throws IllegalArgumentException if {@code conn} is {@code null}, if the INSERT SQL is {@code null}, blank, invalid, or cannot be converted, or if
     *         the database metadata reports a {@code null} or blank product name.
     *         Identifier quoting is disabled: explicitly delimited, non-simple or common reserved table/column names are rejected.
     * @throws UncheckedSQLException if reading database product metadata from {@code conn} fails
     * @see #convertInsertSqlToUpdateSql(Connection, String)
     * @see #convertInsertSqlToUpdateSql(DataSource, String, String)
     */
    @Beta
    public static String convertInsertSqlToUpdateSql(final Connection conn, final String insertSql, final String whereClause)
            throws IllegalArgumentException, UncheckedSQLException {
        N.checkArgNotNull(conn, cs.conn);
        final int tableNameStart = validateInsertIntoPrefix(insertSql);

        return convertInsertSqlToUpdateSql(JdbcUtil.getDBProductInfo(conn), insertSql, tableNameStart, whereClause);
    }

    // Returns the index of the first non-whitespace character after "INSERT INTO".
    private static int validateInsertIntoPrefix(final String insertSql) throws IllegalArgumentException {
        N.checkArgNotBlank(insertSql, cs.insertSql);

        int index = 0;

        for (final String keyword : new String[] { "INSERT", "INTO" }) {
            index = skipSqlWhitespace(insertSql, index);
            final int keywordEnd = index + keyword.length();

            if (!insertSql.regionMatches(true, index, keyword, 0, keyword.length()) || keywordEnd >= insertSql.length()
                    || !Character.isWhitespace(insertSql.charAt(keywordEnd))) {
                throw new IllegalArgumentException("Not an INSERT INTO SQL: " + insertSql);
            }

            index = keywordEnd;
        }

        return skipSqlWhitespace(insertSql, index);
    }

    private static String convertInsertSqlToUpdateSql(final ProductInfo dbProductInfo, final String insertSql, final int tableNameStart,
            final String whereClause) throws IllegalArgumentException {
        final StringBuilder sb = Objectory.createStringBuilder();

        try {
            final int idx2 = findColumnListOpeningParenthesis(insertSql, tableNameStart);

            if (idx2 < 0) {
                throw new IllegalArgumentException("Missing column list in SQL: " + insertSql);
            }

            final String tableName = insertSql.substring(tableNameStart, idx2).trim();

            if (Strings.isEmpty(tableName)) {
                throw new IllegalArgumentException("Missing table name in SQL: " + insertSql);
            }

            if (dbProductInfo.isSQLite()) {
                // Include the whitespace skipped after INTO. Removing a non-ASCII space can select another SQLite table.
                for (int i = 0; i < idx2; i++) {
                    if (insertSql.charAt(i) >= 0x80 && Character.isWhitespace(insertSql.charAt(i))) {
                        throw new IllegalArgumentException("Non-ASCII space in SQLite INSERT target: " + insertSql);
                    }
                }
            }

            final String checkedTableName = SqlIdentifierUtil.renderTableName(tableName, dbProductInfo);

            final boolean appendWhere = Strings.isNotBlank(whereClause);
            final InsertSyntax syntax = InsertSyntax.of(dbProductInfo, insertSql, appendWhere ? whereClause : null);
            final List<String> columnNames = new ArrayList<>();
            // The output buffer is still empty. Reuse it for the delimiter stack, which is empty again
            // after each complete list. Independent depth counters would accept crossed delimiters.
            final int idx3 = readSqlList(insertSql, idx2, syntax, false, columnNames, sb);

            final int valuesIdx = skipSqlWhitespaceAndComments(insertSql, idx3 + 1, syntax);
            final int afterValuesIdx = valuesIdx + "VALUES".length();

            if (!insertSql.regionMatches(true, valuesIdx, "VALUES", 0, "VALUES".length())
                    || (afterValuesIdx < insertSql.length() && Character.isJavaIdentifierPart(insertSql.charAt(afterValuesIdx)))) {
                throw new IllegalArgumentException("Missing VALUES clause in SQL: " + insertSql);
            }

            final int idx4 = skipSqlWhitespaceAndComments(insertSql, afterValuesIdx, syntax);

            if (idx4 >= insertSql.length() || insertSql.charAt(idx4) != '(') {
                throw new IllegalArgumentException("Missing VALUES list in SQL: " + insertSql);
            }

            final List<String> values = new ArrayList<>(columnNames.size());
            final int idx5 = readSqlList(insertSql, idx4, syntax, true, values, sb);
            // A comment after the tuple or its semicolon is dropped: the WHERE clause is appended after the last value.
            int trailingIdx = skipSqlWhitespaceAndComments(insertSql, idx5 + 1, syntax);

            if (trailingIdx < insertSql.length() && insertSql.charAt(trailingIdx) == ';') {
                trailingIdx = skipSqlWhitespaceAndComments(insertSql, trailingIdx + 1, syntax);
            }

            if (trailingIdx < insertSql.length()) {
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

            if (appendWhere) {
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
     * Returns the index of the first character at or after {@code index} that is neither whitespace nor part of a comment
     * of the statement's dialect. A MySQL/MariaDB executable comment (<code>/*!...*&#47;</code>, <code>/*M!...*&#47;</code>) is SQL,
     * not a comment, so the scan stops at it.
     *
     * @param sql the SQL text to scan
     * @param index the index to start from
     * @param syntax the dialect rules of the statement
     * @return the first index outside whitespace and comments, or {@code sql.length()} if none remains
     * @throws IllegalArgumentException if a block comment is not closed
     */
    private static int skipSqlWhitespaceAndComments(final String sql, int index, final InsertSyntax syntax) throws IllegalArgumentException {
        while (true) {
            index = skipSqlWhitespace(sql, index);

            if (index >= sql.length() || (syntax.comments == SqlCommentStyle.MYSQL && (sql.startsWith("/*!", index) || sql.startsWith("/*M!", index)))) {
                return index;
            }

            final int commentEnd = skipSqlComment(sql, index, syntax.comments, syntax.lastHsqlCarriageReturn);

            if (commentEnd < 0) {
                throw new IllegalArgumentException("SQL contains an unclosed block comment");
            } else if (commentEnd == index) {
                return index;
            }

            index = commentEnd;
        }
    }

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
        for (int i = startIndex, len = sql.length(); i < len; i++) {
            final char ch = sql.charAt(i);

            if (ch == '"' || ch == '`' || ch == '[') {
                // The table-name position contains only identifiers, so only doubled delimiters escape a quote.
                i = findSqlQuoteEnd(sql, i, SqlCommentStyle.FLAT_BLOCKS);
                if (i < 0) {
                    return -1;
                }
            } else if (ch == '(') {
                return i;
            }
        }

        return -1;
    }

    /** The string-literal escapes are independent of whether block comments nest. */
    enum StringEscapes {
        STANDARD, E_PREFIX, SNOWFLAKE, MYSQL
    }

    /** Returns the closing quote index or {@code -1} if the literal or identifier is unterminated. */
    static int findSqlQuoteEnd(final String sql, final int start, final SqlCommentStyle style) {
        return findSqlQuoteEnd(sql, start, style.escapes);
    }

    static int findSqlQuoteEnd(final String sql, final int start, final StringEscapes escapes) {
        final char quote = sql.charAt(start) == '[' ? ']' : sql.charAt(start);
        // In SQLite e'path\' can be a column followed by an alias. Only an escape-string dialect
        // treats the E as a prefix and the backslash as escaping the following apostrophe.
        final boolean backslashEscapes = switch (escapes) {
            case STANDARD -> false;
            case MYSQL -> quote == '\'' || quote == '"';
            case SNOWFLAKE -> quote == '\'';
            case E_PREFIX -> quote == '\'' && hasEscapePrefix(sql, start);
        };

        for (int i = start + 1, len = sql.length(); i < len; i++) {
            final char ch = sql.charAt(i);
            if (backslashEscapes && ch == '\\') {
                i++;
            } else if (ch == quote) {
                if (i + 1 == len || sql.charAt(i + 1) != quote) {
                    return i;
                }
                i++;
            }
        }

        return -1;
    }

    /** Returns the last closing quote of a token, including newline-separated escape string continuations. */
    static int findSqlQuotedTokenEnd(final String sql, final int start, final StringEscapes escapes, final SqlCommentStyle style) {
        final int end = findSqlQuoteEnd(sql, start, escapes);
        if (end >= 0 && escapes == StringEscapes.E_PREFIX && sql.charAt(start) == '\'' && hasEscapePrefix(sql, start)) {
            // Only the first segment has an E prefix. A backslash in a continuation can hide a quote
            // before a comma, closing bracket or SQL keyword. Keep the source text intact.
            return DaoSqlLiterals.escapeStringEnd(sql, end, false, style);
        }
        return end;
    }

    static boolean hasEscapePrefix(final String sql, final int quote) {
        return quote > 0 && (sql.charAt(quote - 1) == 'e' || sql.charAt(quote - 1) == 'E')
                && (quote == 1 || !Character.isJavaIdentifierPart(sql.codePointBefore(quote - 1)));
    }

    static boolean mayHaveEscapedEString(final String sql) {
        return sql.contains("\\'") && (sql.contains("E'") || sql.contains("e'"));
    }

    /**
     * Skips an Oracle q or nq literal, including apostrophes and delimiters inside it. Returns the exclusive
     * end index, {@code i} for an ordinary identifier or {@code -1} for an unterminated literal.
     */
    static int skipOracleQQuotedString(final String sql, final int i, final int len) {
        final char ch = sql.charAt(i);
        final int quoteIndex;
        if ((ch == 'q' || ch == 'Q') && i + 1 < len && sql.charAt(i + 1) == '\'') {
            quoteIndex = i + 1;
        } else if ((ch == 'n' || ch == 'N') && i + 2 < len && (sql.charAt(i + 1) == 'q' || sql.charAt(i + 1) == 'Q') && sql.charAt(i + 2) == '\'') {
            quoteIndex = i + 2;
        } else {
            return i;
        }

        final int delimIndex = quoteIndex + 1;
        if (delimIndex >= len) {
            return -1;
        }

        // A single delimiter can span two UTF-16 code units.
        final int openDelim = sql.codePointAt(delimIndex);
        final int width = Character.charCount(openDelim);
        final int closeDelim = switch (openDelim) {
            case '[' -> ']';
            case '(' -> ')';
            case '{' -> '}';
            case '<' -> '>';
            default -> openDelim;
        };

        for (int j = delimIndex + width; j + width < len; j++) {
            if (sql.charAt(j + width) == '\'' && sql.codePointAt(j) == closeDelim) {
                return j + width + 1;
            }
        }
        return -1;
    }

    private record InsertSyntax(SqlCommentStyle comments, boolean bracketIdentifiers, boolean standaloneArrays, int lastHsqlCarriageReturn,
            boolean hsqlWhereHasCarriageReturn) {
        static InsertSyntax of(final ProductInfo product, final String insert, final String where) {
            final boolean brackets = product.isSQLite() || product.isSQLServer() || SqlIdentifierUtil.usesBracketQuotes(product.name());
            final SqlCommentStyle comments = SqlCommentStyle.of(product);
            final boolean standaloneArrays = usesStandaloneArrays(product, comments);
            return new InsertSyntax(comments, brackets, standaloneArrays, comments.lastHsqlCarriageReturn(insert),
                    comments == SqlCommentStyle.HSQLDB && where != null && where.indexOf('\r') >= 0);
        }
    }

    /**
     * Reads the items in a parenthesized column or value list and returns its closing parenthesis index.
     * Delimiters inside comments, literals, arrays, DuckDB/Snowflake struct or object literals ({@code {'x': 1, 'y': 2}})
     * and nested expressions belong to the current item.
     */
    private static int readSqlList(final String sql, final int opening, final InsertSyntax syntax, final boolean values, final List<String> result,
            final StringBuilder closers) {
        final SqlCommentStyle commentStyle = syntax.comments;
        int arrayDepth = 0;
        int previousTokenStart = -1;
        int previousTokenEnd = -1;
        int start = opening + 1;
        int itemEnd = -1;
        StringBuilder rewritten = null;

        // Copy the original span directly unless removing a column comment or adjusting a line ending.
        for (int i = start, len = sql.length(); i < len; i++) {
            final char ch = sql.charAt(i);
            if (Character.isWhitespace(ch)) {
                if (commentStyle != SqlCommentStyle.SQLITE || ch < 0x80) {
                    if (i == start && rewritten == null) {
                        start++;
                    }
                    continue;
                }
                if (!values) {
                    // SQLite keeps these characters in identifiers. Stripping one could update a different column.
                    throw new IllegalArgumentException("Non-ASCII space in SQLite column name: " + sql);
                }
            }

            if ((ch == ',' || ch == ')') && closers.isEmpty()) {
                if (previousTokenStart < 0) {
                    throw new IllegalArgumentException("Empty item in SQL list: " + sql);
                }

                if (rewritten == null) {
                    result.add(sql.substring(start, itemEnd));
                } else {
                    final String item = rewritten.append(sql, start, values ? itemEnd : i).toString();
                    result.add(values ? item.stripLeading() : item.strip());
                    rewritten = null;
                }

                if (ch == ')') {
                    return i;
                }

                start = i + 1;
                previousTokenStart = -1;
                previousTokenEnd = -1;
                itemEnd = -1;
                continue;
            }

            final int commentEnd = skipSqlComment(sql, i, commentStyle, syntax.lastHsqlCarriageReturn);
            if (commentEnd < 0) {
                throw new IllegalArgumentException("SQL contains an unclosed block comment");
            } else if (commentEnd > i) {
                final boolean lineComment = isLineComment(sql, i);

                if (values) {
                    itemEnd = commentEnd;
                    if (lineComment && commentEnd < len) {
                        // Preserve the terminator. A CR added by WHERE would otherwise turn subsequent
                        // assignments or the predicate into comment text on HSQLDB. Leave quoted text intact.
                        if (syntax.hsqlWhereHasCarriageReturn && sql.charAt(commentEnd) == '\n') {
                            if (rewritten == null) {
                                rewritten = new StringBuilder();
                            }
                            rewritten.append(sql, start, commentEnd).append('\r');
                            start = commentEnd;
                        }
                        itemEnd += sql.startsWith("\r\n", commentEnd) ? 2 : 1;
                    }

                    // MySQL and MariaDB can execute a version comment as an expression.
                    if (commentStyle == SqlCommentStyle.MYSQL && (sql.startsWith("/*!", i) || sql.startsWith("/*M!", i))) {
                        previousTokenStart = i;
                        previousTokenEnd = commentEnd;
                    }
                } else {
                    // MySQL/MariaDB executable comments contain SQL fragments and must not be silently stripped from column lists.
                    if (commentStyle == SqlCommentStyle.MYSQL && (sql.startsWith("/*!", i) || sql.startsWith("/*M!", i))) {
                        throw new IllegalArgumentException("Executable comments are not supported in column lists: " + sql);
                    }
                    if (rewritten == null) {
                        rewritten = new StringBuilder();
                    }
                    rewritten.append(sql, start, i).append(' ');
                    start = commentEnd;
                }
                i = commentEnd - 1;
                continue;
            }

            final int tokenStart = i;
            final int parameterEnd = commentStyle == SqlCommentStyle.SQLITE ? skipSqliteParameter(sql, i) : i;
            if (parameterEnd > i) {
                i = parameterEnd - 1;
            } else if (ch == '[' && (arrayDepth > 0 || syntax.standaloneArrays || startsArrayExpression(sql, i, previousTokenStart, previousTokenEnd,
                    commentStyle, syntax.bracketIdentifiers, syntax.lastHsqlCarriageReturn, DollarQuoteMode.FULL))) {
                closers.append(']');
                arrayDepth++;
            } else if (ch == '\'' || ch == '"' || ch == '`' || ch == '[') {
                i = findSqlQuotedTokenEnd(sql, i, commentStyle.escapes, commentStyle);
                if (i < 0) {
                    break;
                }
            } else if (ch == '#' && sql.startsWith("#{", i)) {
                // The commas in #{name, jdbcType=...} separate parameter attributes, not SQL values.
                i = findHashParameterEnd(sql, i);
                if (i < 0) {
                    throw new IllegalArgumentException("Incomplete named parameter in SQL list");
                }
            } else if (ch == '$' && commentStyle != SqlCommentStyle.SQLITE) {
                // Conversion also accepts PostgreSQL literals in portable INSERT templates.
                // SQLite instead accepts $a$ as a bind name, including in adjacent values.
                final int end = skipDollarQuotedString(sql, i, DollarQuoteMode.FULL, commentStyle);
                if (end < 0) {
                    break;
                } else if (end > i) {
                    i = end - 1;
                } else {
                    // Consume PostgreSQL positional parameters ($1, $2, ...) as a single token so $1[...] is a subscript.
                    while (i + 1 < len && Character.isDigit(sql.charAt(i + 1))) {
                        i++;
                    }
                }
            } else if (ch == '{') {
                // JDBC escapes such as {fn CONCAT('a', 'b')} use braces in every dialect.
                // Named #{...} parameters have already been consumed as a single token.
                closers.append('}');
            } else if (ch == ',' && !syntax.standaloneArrays && closers.length() == 1 && closers.charAt(0) == '}') {
                // Only DuckDB and Snowflake group comma-separated object fields with braces.
                throw new IllegalArgumentException("Unexpected comma inside braces at index " + i + " in SQL: " + sql);
            } else if (ch == '(') {
                closers.append(')');
            } else if (ch == ')' || ch == ']' || ch == '}') {
                final int top = closers.length() - 1;
                if (top < 0) {
                    throw new IllegalArgumentException("Unmatched '" + ch + "' at index " + i + " in SQL: " + sql);
                }
                if (closers.charAt(top) != ch) {
                    throw new IllegalArgumentException("Expected '" + closers.charAt(top) + "' before '" + ch + "' at index " + i + " in SQL: " + sql);
                }
                closers.setLength(top);
                if (ch == ']') {
                    arrayDepth--;
                }
            } else if (Character.isJavaIdentifierStart(sql.codePointAt(i))) {
                final int afterLiteral = commentStyle == SqlCommentStyle.ORACLE ? skipOracleQQuotedString(sql, i, len) : i;
                if (afterLiteral < 0) {
                    break;
                } else if (afterLiteral > i) {
                    i = afterLiteral - 1;
                } else {
                    i = javaIdentifierEnd(sql, i) - 1;
                }
            }
            previousTokenStart = tokenStart;
            previousTokenEnd = i + 1;
            itemEnd = previousTokenEnd;
        }

        throw new IllegalArgumentException("SQL contains an unclosed parenthesis");
    }

    // Both INSERT conversion and DAO predicates must follow strings inside a standalone array,
    // even when the first closing bracket is part of a string rather than the end of the array.
    static boolean usesStandaloneArrays(final ProductInfo product, final SqlCommentStyle comments) {
        return comments == SqlCommentStyle.SNOWFLAKE || Strings.containsIgnoreCase(product.name(), "DuckDB");
    }

    /**
     * Distinguishes an ARRAY constructor or chained subscript from a bracket-delimited identifier.
     * SQL Server/ASE brackets always delimit identifiers; their contents cannot be balanced as expressions because
     * quotes and comment markers are ordinary identifier characters. For other dialects, callers retain the previous
     * token across whitespace/comments. An explicit ARRAY prefix identifies a constructor;
     * an inferred subscript must also have a balanced body because a value can precede a bracketed alias.
     * Only the outermost inferred subscript is checked, so nested brackets do not repeatedly rescan its body.
     * Quoted text follows the same escape rules as the enclosing VALUES list.
     *
     * @param sql the SQL text being scanned
     * @param openingBracketIndex the index of the opening {@code [} to classify
     * @param tokenStart the inclusive start of the preceding non-comment token, or a negative value when none exists
     * @param tokenEnd the exclusive end of that preceding token
     * @param commentStyle the dialect's comment syntax, used when checking an inferred subscript's body
     * @param bracketIdentifiers whether this dialect always treats brackets as identifier delimiters
     * @param lastHsqlCarriageReturn the last CR in an HSQLDB statement, otherwise {@code -1}; computed once per statement
     * @param dollarQuoteMode the dollar-quoted strings recognized in an inferred subscript's body
     * @return {@code true} for an explicit {@code ARRAY} constructor or a balanced inferred subscript;
     *         {@code false} when the bracket should be treated as an identifier delimiter
     */
    static boolean startsArrayExpression(final String sql, final int openingBracketIndex, final int tokenStart, final int tokenEnd,
            final SqlCommentStyle commentStyle, final boolean bracketIdentifiers, final int lastHsqlCarriageReturn, final DollarQuoteMode dollarQuoteMode) {
        if (bracketIdentifiers || tokenStart < 0) {
            return false;
        }

        final char last = sql.charAt(tokenEnd - 1);
        if (last == ')' || last == ']' || last == '"' || last == '`' || (last == '}' && sql.startsWith("#{", tokenStart))) {
            return hasBalancedArrayBody(sql, openingBracketIndex, commentStyle, lastHsqlCarriageReturn, dollarQuoteMode);
        }

        if (!Character.isJavaIdentifierStart(sql.codePointAt(tokenStart))) {
            return false;
        }

        // A bracket after a value/name is a subscript; after a SQL clause or operator it starts an
        // identifier instead, as in (SELECT [a[b] FROM [t]). ARRAY is itself an expression prefix.
        return switch (sql.substring(tokenStart, tokenEnd).toUpperCase(Locale.ROOT)) {
            case "ARRAY" -> true;
            case "SELECT", "DISTINCT", "ALL", "FROM", "JOIN", "ON", "WHERE", "HAVING", "GROUP", "ORDER", "BY", "AS", "CASE", "WHEN", "THEN", "ELSE", "AND", "OR", "NOT", "IN", "IS", "LIKE", "ILIKE", "BETWEEN", "ESCAPE", "COLLATE", "AT", "TIME", "ZONE", "OVER", "PARTITION", "ROWS", "RANGE", "GROUPS", "PRECEDING", "FOLLOWING", "UNION", "INTERSECT", "EXCEPT", "EXISTS", "ANY", "SOME", "BOTH", "LEADING", "TRAILING", "LATERAL", "WINDOW", "WITH", "FILTER", "LIMIT", "OFFSET", "FETCH", "TOP", "INTO", "VALUES", "FOR" -> false;
            default -> hasBalancedArrayBody(sql, openingBracketIndex, commentStyle, lastHsqlCarriageReturn, dollarQuoteMode);
        };
    }

    /**
     * Checks an inferred subscript without exposing the contents of a bracketed identifier to the main scanner.
     * Names such as {@code [a[b]}, {@code [a]]b(c]} and {@code [a]]b'c]} remain opaque: an unmatched expression
     * delimiter or a doubled outer closing bracket rules out the inferred subscript and preserves identifier escapes.
     */
    private static boolean hasBalancedArrayBody(final String sql, final int openingBracketIndex, final SqlCommentStyle commentStyle,
            final int lastHsqlCarriageReturn, final DollarQuoteMode dollarQuoteMode) {
        int bracketDepth = 1;
        int parenthesisDepth = 0;
        boolean afterInnerBracket = false;

        for (int i = openingBracketIndex + 1, len = sql.length(); i < len; i++) {
            final char ch = sql.charAt(i);
            if (Character.isWhitespace(ch)) {
                continue;
            }

            final int commentEnd = skipSqlComment(sql, i, commentStyle, lastHsqlCarriageReturn);
            if (commentEnd < 0) {
                return false; // An apparent unclosed comment can be literal text in a bracketed identifier.
            } else if (commentEnd > i) {
                i = commentEnd - 1;
                continue;
            }

            // In SELECT TOP (1) [a[b] FROM [c]]d], the escaped ]] in the table name would
            // otherwise appear to balance a subscript that spans two separate identifiers.
            if (afterInnerBracket && sql.regionMatches(true, i, "FROM", 0, 4) && javaIdentifierEnd(sql, i) == i + 4) {
                return false;
            }
            afterInnerBracket = false;

            if (ch == '#' && sql.startsWith("#{", i)) {
                i = findHashParameterEnd(sql, i);
                if (i < 0) {
                    return false;
                }
            } else if (ch == '$') {
                final int end = skipDollarQuotedString(sql, i, dollarQuoteMode, commentStyle);
                if (end < 0) {
                    return false;
                } else if (end > i) {
                    i = end - 1;
                }
            } else if (ch == '\'' || ch == '"' || ch == '`') {
                i = findSqlQuotedTokenEnd(sql, i, commentStyle.escapes, commentStyle);
                if (i < 0) {
                    return false;
                }
            } else if (ch == '[') {
                bracketDepth++;
            } else if (ch == ']') {
                if (--bracketDepth == 0) {
                    return parenthesisDepth == 0 && (i + 1 == len || sql.charAt(i + 1) != ']');
                }
                afterInnerBracket = bracketDepth == 1 && parenthesisDepth == 0;
            } else if (ch == '(') {
                parenthesisDepth++;
            } else if (ch == ')') {
                if (parenthesisDepth == 0) {
                    return false;
                }
                parenthesisDepth--;
            } else if (Character.isJavaIdentifierStart(sql.codePointAt(i))) {
                // Consume whole identifiers so a mid-identifier q' (such as seq'...') is not treated as an Oracle q-literal.
                final int afterLiteral = commentStyle == SqlCommentStyle.ORACLE ? skipOracleQQuotedString(sql, i, len) : i;
                if (afterLiteral < 0) {
                    return false;
                } else if (afterLiteral > i) {
                    i = afterLiteral - 1;
                } else {
                    i = javaIdentifierEnd(sql, i) - 1;
                }
            }
        }

        return false;
    }

    enum DollarQuoteMode {
        NONE, UNTAGGED_ONLY, FULL;

        static DollarQuoteMode of(final ProductInfo productInfo) {
            // Keep $price$ and $$ available as identifiers on dialects without dollar quoting.
            if (productInfo == null || productInfo.isPostgreSQL() || Strings.containsAnyIgnoreCase(productInfo.name(), "DuckDB", "CockroachDB")) {
                return FULL;
            }
            return productInfo.isH2() || Strings.containsIgnoreCase(productInfo.name(), "Snowflake") ? UNTAGGED_ONLY : NONE;
        }
    }

    /**
     * Skips a dollar-quoted string at {@code start}. Returns {@code start} for a parameter or identifier,
     * {@code -1} for an unterminated string, or the index after the closing delimiter.
     */
    static int skipDollarQuotedString(final String sql, final int start, final DollarQuoteMode mode, final SqlCommentStyle style) {
        final int len = sql.length();
        int end = start + 1;
        // H2 uses Java identifier characters. PostgreSQL can include any non-ASCII
        // character in an identifier, even a separator that H2 treats as whitespace.
        if (mode == DollarQuoteMode.NONE || end >= len || start > 0 && (style == SqlCommentStyle.H2 ? Character.isJavaIdentifierPart(sql.codePointBefore(start))
                : sql.charAt(start - 1) == '$' || isDollarTagPart(sql.charAt(start - 1)))) {
            return start;
        }

        if (sql.charAt(end) != '$') {
            if (mode == DollarQuoteMode.UNTAGGED_ONLY || !isDollarTagStart(sql.charAt(end))) {
                return start;
            }
            do {
                end++;
            } while (end < len && isDollarTagPart(sql.charAt(end)));
            if (end == len || sql.charAt(end) != '$') {
                return start;
            }
        }

        // Compare only at dollar signs. Region matching avoids allocating a copy of the tag.
        final int width = end + 1 - start;
        for (int i = sql.indexOf('$', end + 1); i >= 0; i = sql.indexOf('$', i + 1)) {
            if (sql.regionMatches(i, sql, start, width)) {
                return i + width;
            }
        }
        return -1;
    }

    // PostgreSQL accepts non-ASCII characters in tags, including combining marks and supplementary characters.
    private static boolean isDollarTagStart(final char ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || ch == '_' || ch >= 0x80;
    }

    private static boolean isDollarTagPart(final char ch) {
        return isDollarTagStart(ch) || (ch >= '0' && ch <= '9');
    }

    /**
     * Returns the exclusive end of a SQLite named parameter, or {@code start} if no complete parameter starts there.
     * SQLite accepts namespace separators and a parenthesized suffix in the same token as the name.
     */
    static int skipSqliteParameter(final String sql, final int start) {
        final char marker = sql.charAt(start);
        if (marker != '$' && marker != ':' && marker != '@' && marker != '#') {
            return start;
        }

        // A dollar sign can also continue an identifier, even after a non-ASCII character that Java sees as whitespace.
        if (marker == '$' && start > 0 && isSqliteNameChar(sql.charAt(start - 1))) {
            return start;
        }

        int i = start + 1;
        if (marker == '#' && i < sql.length() && sql.charAt(i) >= '0' && sql.charAt(i) <= '9') {
            return start; // SQLite reserves # followed by digits for internal registers.
        }

        boolean hasName = false;
        while (i < sql.length()) {
            final char ch = sql.charAt(i);
            if (isSqliteNameChar(ch)) {
                hasName = true;
                i++;
            } else if (ch == ':' && sql.startsWith("::", i)) {
                i += 2;
            } else {
                break;
            }
        }

        if (!hasName) {
            return start;
        }

        if (i < sql.length() && sql.charAt(i) == '(') {
            // The first ')' closes the suffix. Quotes, comment markers and even '(' are ordinary name characters here.
            while (++i < sql.length()) {
                final char ch = sql.charAt(i);
                if (ch == ')') {
                    return i + 1;
                }
                if (ch == ' ' || (ch >= '\t' && ch <= '\r')) {
                    break;
                }
            }
            return start;
        }

        return i;
    }

    private static boolean isSqliteNameChar(final char ch) {
        return ch == '$' || isDollarTagPart(ch);
    }

    /**
     * Dialect-specific comment and literal rules shared by SQL generation and projection scanning.
     */
    enum SqlCommentStyle {
        /**
         * MySQL/MariaDB: {@code #} starts a line comment (a {@code #{name}} placeholder does not), {@code --} starts one
         * only when followed by whitespace or a control character, and block comments do not nest.
         */
        MYSQL(StringEscapes.MYSQL),
        /** H2 collapses doubled backslashes in E strings after tokenizing standard SQL quotes. */
        H2(StringEscapes.STANDARD),
        /** HSQLDB ends a line comment at the next CR if present, otherwise at the next LF. */
        HSQLDB(StringEscapes.STANDARD),
        /** PostgreSQL, DuckDB, Vertica, Db2 and Derby nest block comments. Explicit escape strings are recognized. */
        NESTED_BLOCKS(StringEscapes.E_PREFIX),
        /** CockroachDB nests block comments and keeps CR inside a line comment. */
        COCKROACHDB(StringEscapes.E_PREFIX),
        /** SQL Server nests comments and uses doubled quotation marks. */
        SQL_SERVER(StringEscapes.STANDARD),
        /** Oracle uses flat block comments and supports alternative quotation marks. */
        ORACLE(StringEscapes.STANDARD),
        /** SQLite keeps a carriage return inside a line comment until the next LF. */
        SQLITE(StringEscapes.STANDARD),
        /**
         * Snowflake: {@code //} also starts a line comment, single-quoted strings accept backslash escapes,
         * and a line comment is assumed to continue through a bare CR until the next LF.
         */
        SNOWFLAKE(StringEscapes.SNOWFLAKE),
        /** Flat block comments, including when scanning a statement of unknown origin. */
        FLAT_BLOCKS(StringEscapes.E_PREFIX);

        final StringEscapes escapes;

        SqlCommentStyle(final StringEscapes escapes) {
            this.escapes = escapes;
        }

        boolean nestsBlockComments() {
            return this == NESTED_BLOCKS || this == COCKROACHDB || this == SQL_SERVER || this == H2;
        }

        // These dialects treat a bare CR as comment text. Stopping early could trim the
        // actual LF and make an appended assignment or WHERE part of the comment.
        // Snowflake does not document whether a bare CR ends a comment. Scanning to the LF keeps the
        // real terminator in both readings; if a CR does end it, conversion at worst fails.
        boolean lineFeedOnly() {
            return this == MYSQL || this == SQLITE || this == COCKROACHDB || this == SNOWFLAKE;
        }

        // Cache this once per scan so each comment in a long LF-only statement need not search to the end.
        int lastHsqlCarriageReturn(final String sql) {
            return this == HSQLDB ? sql.lastIndexOf('\r') : -1;
        }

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
            } else if (dbProductInfo != null && dbProductInfo.isH2()) {
                return H2;
            } else if (productName != null && productName.regionMatches(true, 0, "HSQL", 0, 4)) {
                return HSQLDB;
            } else if (dbProductInfo != null && dbProductInfo.isOracle()) {
                return ORACLE;
            } else if (dbProductInfo != null && dbProductInfo.isSQLite()) {
                return SQLITE;
            } else if (dbProductInfo != null && dbProductInfo.isSQLServer()) {
                return SQL_SERVER;
            } else if (Strings.containsIgnoreCase(productName, "CockroachDB")) {
                return COCKROACHDB;
            } else if (dbProductInfo != null
                    && (dbProductInfo.isPostgreSQL() || dbProductInfo.isDB2() || Strings.containsAnyIgnoreCase(productName, "DuckDB", "Derby", "Vertica"))) {
                return NESTED_BLOCKS;
            } else if (Strings.containsIgnoreCase(productName, "Snowflake")) {
                return SNOWFLAKE;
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
     * remains the expression {@code 1 - -1}. {@code //} starts a line comment only with {@link SqlCommentStyle#H2} and
     * {@link SqlCommentStyle#SNOWFLAKE}; other databases such as DuckDB use it as an operator.</p>
     *
     * @param sql the SQL text to inspect
     * @param index the position to test
     * @param commentStyle the comment syntax of the target database
     * @return {@code true} if a comment opens at {@code index}
     */
    static boolean startsSqlComment(final String sql, final int index, final SqlCommentStyle commentStyle) {
        final char ch = sql.charAt(index);

        if (ch == '#') {
            if (commentStyle != SqlCommentStyle.MYSQL) {
                return false;
            } else if (!sql.startsWith("#{", index)) {
                return true;
            }

            // ParsedSql leaves blank markers such as #{} in the SQL. MySQL treats these as
            // comments, so preserving the line break protects any following assignment or WHERE.
            final int first = skipSqlWhitespace(sql, index + 2);
            return first < sql.length() && sql.charAt(first) == '}';
        }

        if (index + 1 >= sql.length()) {
            return false;
        }

        final char next = sql.charAt(index + 1);

        if (ch == '/') {
            // In H2 and Snowflake trimming the newline after a trailing // comment would comment out the generated WHERE.
            // Snowflake used to read the comment as ordinary tokens, so a converted UPDATE could lose its WHERE clause.
            return next == '*' || (next == '/' && (commentStyle == SqlCommentStyle.H2 || commentStyle == SqlCommentStyle.SNOWFLAKE));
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

    /** Find the closing brace outside quoted property keys and comments, as in ParsedSql. */
    static int findHashParameterEnd(final String sql, final int start) {
        for (int i = start + 2; i < sql.length(); i++) {
            final char ch = sql.charAt(i);
            if (ch == '}') {
                return i;
            } else if (ch == '#' && sql.startsWith("#{", i)) {
                return -1;
            } else if (ch == '\'' || ch == '"' || ch == '`') {
                i = findSqlQuoteEnd(sql, i, StringEscapes.STANDARD);
                if (i < 0) {
                    return -1;
                }
            } else if (ch == '/' || ch == '-') {
                final int end = skipSqlComment(sql, i, SqlCommentStyle.NESTED_BLOCKS, -1);
                if (end < 0) {
                    return -1;
                } else if (end > i) {
                    i = end - 1;
                }
            }
        }
        return -1;
    }

    /**
     * Returns whether the comment starting at {@code index} is a line comment ({@code --}, H2/Snowflake {@code //} or MySQL {@code #}).
     *
     * @param sql the SQL text containing the comment
     * @param index the position of a comment accepted by {@link #startsSqlComment(String, int, SqlCommentStyle)}
     * @return {@code true} for a line comment, {@code false} for a block comment
     */
    private static boolean isLineComment(final String sql, final int index) {
        return !sql.startsWith("/*", index);
    }

    /**
     * Finds the end of a SQL line comment or a block comment. Where block comments do not nest
     * ({@link SqlCommentStyle#nestsBlockComments()}), the first {@code *}{@code /} closes the comment.
     *
     * @param sql the SQL text containing the comment
     * @param startIndex the position to inspect
     * @param commentStyle the dialect's comment syntax
     * @param lastHsqlCarriageReturn the last CR in an HSQLDB statement, otherwise {@code -1}
     * @return the position after the block comment or at the line terminator, {@code startIndex} if no comment
     *         starts there, or {@code -1} if a block comment is unterminated
     */
    static int skipSqlComment(final String sql, final int startIndex, final SqlCommentStyle commentStyle, final int lastHsqlCarriageReturn) {
        if (!startsSqlComment(sql, startIndex, commentStyle)) {
            return startIndex;
        }

        if (isLineComment(sql, startIndex)) {
            if (commentStyle.lineFeedOnly()) {
                final int lf = sql.indexOf('\n', startIndex);
                return lf < 0 ? sql.length() : lf;
            }
            if (startIndex < lastHsqlCarriageReturn) {
                return sql.indexOf('\r', startIndex);
            }

            int index = startIndex + 1;

            while (index < sql.length() && sql.charAt(index) != '\n' && sql.charAt(index) != '\r') {
                index++;
            }

            return index;
        }

        final boolean nested = commentStyle.nestsBlockComments();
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

        return -1;
    }

    /**
     * Splits one physical source line, without comments, into top-level field declarations, excluding their terminal
     * semicolons. Semicolons inside literals or nested initializer expressions are ignored.
     */
    private static List<String> splitJavaFieldDeclarations(final String line) {
        final List<String> result = new ArrayList<>();
        int start = 0;
        int parenthesisDepth = 0;
        int bracketDepth = 0;
        int braceDepth = 0;
        char quote = 0;

        for (int i = 0, len = line.length(); i < len; i++) {
            final char ch = line.charAt(i);

            if (quote != 0) {
                if (ch == '\\') {
                    i++;
                } else if (ch == quote) {
                    quote = 0;
                }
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
                if (sb == null) {
                    sb = new StringBuilder(len);
                }

                sb.append(source, copiedTo, i).append("\"\"");
                copiedTo = skipJavaTextBlock(source, i);
                i = copiedTo - 1;
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
            }
        }

        return sb == null ? source : sb.append(source, copiedTo, source.length()).toString();
    }

    /**
     * Parses a Java field declaration from {@link EntityCodeConfig#additionalClassBodySource} into
     * (type, fieldName) tuples. All variables of a multi-variable declaration share the type of
     * the first one.
     *
     * @param declaration the field declaration source to parse
     * @return one tuple of (type, field name) per declared variable
     * @throws IllegalArgumentException if the declaration cannot be parsed
     */
    private static List<Tuple2<String, String>> parseAdditionalFieldDeclaration(final String declaration) throws IllegalArgumentException {
        return parseAdditionalFieldDeclaration(declaration, splitJavaDeclarators(declaration));
    }

    private static List<Tuple2<String, String>> parseAdditionalFieldDeclaration(final String declaration, final List<String> declarators) {
        final List<Tuple2<String, String>> result = new ArrayList<>(declarators.size());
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

            result.add(Tuple.of(type, fieldName));
        }

        return result;
    }

    /**
     * Splits a Java field declaration into its individual declarators at top-level commas, ignoring commas
     * inside generic type arguments, parentheses, brackets, braces, initializers, and string/character literals.
     *
     * @param source the field declaration source
     * @return the trimmed declarators in declaration order with annotation arguments omitted for analysis
     */
    private static List<String> splitJavaDeclarators(final String source) {
        // Compare and match delimiters only outside annotation arguments. For example, treating the '<' of
        // Map<@Flag(1 < 2) String, Long> m = null as a type argument hid the initializer and produced "copy.null".
        final String declaration = omitJavaAnnotationArguments(source);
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
            } else if (ch == '<' && parenthesisDepth == 0 && bracketDepth == 0 && braceDepth == 0
                    && (!inTopLevelInitializer || angleDepth > 0 || isGenericTypeArgumentStart(declaration, i))) {
                angleDepth++;
            } else if (ch == '>' && angleDepth > 0 && parenthesisDepth == 0 && bracketDepth == 0 && braceDepth == 0) {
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

    // The forward annotation scan understands nested expressions and quoted delimiters. Keep annotation names
    // for type resolution, but omit their arguments from the analysis copy used by both forward and backward scans.
    private static String omitJavaAnnotationArguments(final String source) {
        if (source.indexOf('@') < 0 || source.indexOf('(') < 0) {
            return source;
        }

        StringBuilder sb = null;
        int copiedTo = 0;
        for (int i = 0, len = source.length(); i < len;) {
            final char ch = source.charAt(i);
            if (isJavaCommentStart(source, i)) {
                i = skipJavaWhitespaceAndComments(source, i);
            } else if (source.startsWith("\"\"\"", i)) {
                i = skipJavaTextBlock(source, i);
            } else if (ch == '"' || ch == '\'') {
                i = skipJavaLiteral(source, i);
            } else if (ch == '@') {
                final int end = skipLeadingJavaAnnotation(source, i);
                final int argsStart = end > i ? findJavaAnnotationArgumentsStart(source, i) : -1;

                if (argsStart >= 0) {
                    if (sb == null) {
                        sb = new StringBuilder(len);
                    }
                    sb.append(source, copiedTo, argsStart).append(' ');
                    copiedTo = end;
                }
                i = Math.max(i + 1, end);
            } else {
                i++;
            }
        }

        return sb == null ? source : sb.append(source, copiedTo, source.length()).toString();
    }

    /**
     * Determines whether the {@code <} at {@code angleIndex} opens a generic type-argument list rather than
     * being a less-than operator, by examining the tokens before and after it.
     *
     * @param declaration the declaration source containing the character, without annotation arguments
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

        final int typeNameStart = javaIdentifierStart(declaration, typeNameEnd + 1) - 1;

        if (typeNameStart == typeNameEnd || !Character.isJavaIdentifierStart(declaration.codePointAt(typeNameStart + 1))) {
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

            previous = skipTypeAnnotationsBackward(declaration, javaIdentifierStart(declaration, previous + 1) - 1);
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

        previous = javaIdentifierStart(declaration, previous + 1) - 1;

        if (previousWordEnd >= 0) {
            final CharSequence previousWord = declaration.subSequence(previous + 1, previousWordEnd + 1);

            // In an expression only a type pattern ("o instanceof final Map<?, ?> m") has a "final" before a type.
            if ("new".contentEquals(previousWord) || "instanceof".contentEquals(previousWord) || "final".contentEquals(previousWord)) {
                return true;
            }
        }

        int nestedAngleDepth = 1;

        for (int i = angleIndex + 1, len = declaration.length(); i < len; i++) {
            final char ch = declaration.charAt(i);

            // Annotation arguments have already been removed. Neither a literal nor an assignment
            // can occur in a type argument. Searching past one can read ">::" in the next field's
            // initializer as the end of a generic reference and lose that field from copy().
            if (ch == '=' || ch == '"' || ch == '\'') {
                return false;
            }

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

                // The parameterized type can enclose the referenced member type, as in
                // Outer<K, V>.Inner::size. A decimal fraction after a comparison is not a member name.
                if (i < len && declaration.charAt(i) == '.') {
                    final int member = skipJavaWhitespaceAndComments(declaration, i + 1);
                    return member < len && (declaration.charAt(member) == '@' || Character.isJavaIdentifierStart(declaration.codePointAt(member)));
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
        return hasDigit && Character.isDigit(declaration.charAt(i + 1)) && (i < 0 || !Character.isJavaIdentifierPart(declaration.codePointBefore(i + 1)));
    }

    /**
     * Skips backward over the type annotations ({@code @Name}, {@code @a.b.Name}) that end at {@code end}, the index
     * just before an annotated type name.
     *
     * @param declaration the declaration source, whose annotation arguments {@link #omitJavaAnnotationArguments(String)} removed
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

            final int nameEnd = i;

            while (true) {
                i = javaIdentifierStart(declaration, i + 1) - 1;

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
        // A type argument can only contain '=' inside an annotation's parentheses. Tracking '<' here would
        // mistake comparisons in those same parentheses for type arguments.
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
            } else if (ch == '=' && parenthesisDepth == 0 && bracketDepth == 0 && braceDepth == 0) {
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
        final int start = javaIdentifierStart(declarator, declarator.length());
        return start < declarator.length() && Character.isJavaIdentifierStart(declarator.codePointAt(start)) ? start : -1;
    }

    // A supplementary identifier character occupies two UTF-16 units. Scanning individual chars could leave
    // only the suffix of a field name in copy(), or lose the entire field when it ended with a surrogate pair.
    private static int javaIdentifierStart(final String source, int end) {
        while (end > 0 && Character.isJavaIdentifierPart(source.codePointBefore(end))) {
            end -= Character.charCount(source.codePointBefore(end));
        }

        return end;
    }

    private static int javaIdentifierEnd(final String source, int start) {
        while (start < source.length() && Character.isJavaIdentifierPart(source.codePointAt(start))) {
            start += Character.charCount(source.codePointAt(start));
        }

        return start;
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
     * Reports how the database folds the letter case of unquoted column names.
     *
     * @param conn the connection whose database metadata is inspected
     * @return a positive value if unquoted column names are stored in upper case, a negative value if they are stored in
     *         lower case, or {@code 0} if their case is preserved (always on MySQL/MariaDB) or the database reports neither
     * @throws SQLException if the database metadata cannot be read
     */
    static int getUnquotedIdentifierCase(final Connection conn) throws SQLException {
        final DatabaseMetaData metadata = conn.getMetaData();
        if (metadata == null) {
            throw new SQLException("Database metadata is not available");
        }

        final int identifierCase = SqlIdentifierUtil.unquotedIdentifierCase(metadata);

        // WHY: with lower_case_table_names=1 (the default on Windows) the MySQL and MariaDB drivers report lower-case storage,
        // but the setting covers table names only. Column names keep their case and are matched ignoring it on every platform,
        // so a column "userId" is not folded and must not be rejected.
        return identifierCase < 0 && Strings.containsAnyIgnoreCase(metadata.getDatabaseProductName(), "MySQL", "MariaDB") ? 0 : identifierCase;
    }

    // withTableColumns owns a fresh, mutable list of metadata labels. Render only after named
    // parameters have been derived from the original labels, reusing that same list for the join.
    private static List<String> renderColumnLabels(final List<String> labels, final String identifierQuote, final int unquotedIdentifierCase) {
        labels.replaceAll(label -> SqlIdentifierUtil.renderStoredIdentifier(label, identifierQuote, unquotedIdentifierCase));
        return labels;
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
        final boolean caseWouldBeFolded = columnLabel != null && SqlIdentifierUtil.isMismatchedUnquotedCase(columnLabel, unquotedIdentifierCase);

        return SqlIdentifierUtil.checkColumnName(columnLabel, dbProductInfo, caseWouldBeFolded);
    }

    private static List<String> filterColumnLabels(final List<String> labels, final Set<String> excluded, final Set<String> keyColumns) {
        if (!excluded.isEmpty() || !keyColumns.isEmpty()) {
            // The metadata list belongs to this SQL statement. Compact it in place, preserving column order.
            labels.removeIf(label -> {
                if (keyColumns.contains(label) || excluded.contains(label)) {
                    return true;
                }
                if (excluded.isEmpty()) {
                    return false;
                }
                final String camelCase = Strings.toCamelCase(label);
                return !camelCase.isEmpty() && excluded.contains(camelCase);
            });
        }
        return labels;
    }

    /**
     * Returns the names a column label or its camelCase form is matched against to exclude the column: each supplied
     * name as given and in camelCase.
     *
     * @param excludedColumnNames the caller's excluded column names; may be {@code null}
     * @return the names that exclude a column
     */
    private static Set<String> toExcludedColumnNameSet(final Collection<String> excludedColumnNames) {
        if (excludedColumnNames == null) {
            return Collections.emptySet();
        }

        final int expected = excludedColumnNames.size();
        int count = 0;
        final Set<String> result = new HashSet<>();

        for (final String excludedColumnName : excludedColumnNames) {
            count++;
            if (excludedColumnName == null) {
                continue;
            }
            // Keep the name as given: camelCase conversion is not idempotent, so the camelCase form "posXY" of the
            // column pos_x_y converts again to "posXy" and would no longer match that column.
            result.add(excludedColumnName);
            final String camelCase = Strings.toCamelCase(excludedColumnName);
            // Separator-only names (e.g. "_", "---") normalize to "", which must not exclude unrelated underscore-only columns.
            if (!camelCase.isEmpty()) {
                result.add(camelCase);
            }
        }

        N.checkArgument(count == expected, "The size of 'excludedColumnNames' changed while it was copied");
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

    /** Validates each named parameter as it is emitted, detecting collisions across the entire statement. */
    private static final class NamedParameters {
        private final String tableName;
        private final Map<String, String> parameterNameToColumnName = new HashMap<>();

        NamedParameters(final String tableName) {
            this.tableName = tableName;
        }

        String name(final String columnLabel) {
            final String parameterName = Strings.toCamelCase(columnLabel);

            // A parameter name need not be a Java identifier: ParsedSql reads a Java keyword such as :class like any other name.
            if (!isUnicodeIdentifier(parameterName) || containsIdentifierIgnorable(parameterName)) {
                throw new IllegalArgumentException(
                        "Column '" + columnLabel + "' in table '" + tableName + "' does not map to a valid named parameter: " + parameterName);
            }

            final String previousColumnName = parameterNameToColumnName.putIfAbsent(parameterName, columnLabel);

            if (previousColumnName != null && !previousColumnName.equals(columnLabel)) {
                throw new IllegalArgumentException("Columns '" + previousColumnName + "' and '" + columnLabel + "' in table '" + tableName
                        + "' both map to named parameter ':" + parameterName + "'");
            }

            return parameterName;
        }
    }

    private static boolean containsIdentifierIgnorable(final String name) {
        for (int i = 0, len = name.length(); i < len;) {
            final int codePoint = name.codePointAt(i);
            if (Character.isIdentifierIgnorable(codePoint)) {
                return true;
            }
            i += Character.charCount(codePoint);
        }
        return false;
    }

    /**
     * Recognizes an identifier starting with an underscore or a Unicode identifier start character. Used for
     * metadata case folding and for named parameters, where ParsedSql reads a Java name such as {@code :price$usd}
     * as {@code :price} followed by the literal text {@code $usd}.
     *
     * @param name the identifier to test
     * @return {@code true} if {@code name} is non-empty and all code points are valid at their positions
     */
    private static boolean isUnicodeIdentifier(final String name) {
        if (Strings.isEmpty(name)) {
            return false;
        }

        for (int i = 0, len = name.length(); i < len;) {
            final int codePoint = name.codePointAt(i);

            if (codePoint != '_' && !(i == 0 ? Character.isUnicodeIdentifierStart(codePoint) : Character.isUnicodeIdentifierPart(codePoint))) {
                return false;
            }

            i += Character.charCount(codePoint);
        }

        return true;
    }

    /**
     * Resolves user-supplied key column names against the table's actual columns. Matching prefers an exact
     * case-sensitive match, then falls back to a unique case-insensitive match, and finally to a unique column whose
     * camelCase form equals the requested name's camelCase form, ignoring case. The returned set preserves request order
     * and holds each resolved column once.
     *
     * @param keyColumnNames the requested key column names; an empty input yields an empty result
     * @param actualColumnNames the actual column names of the table
     * @param tableName the table name, used only in error messages
     * @return the resolved actual key column names
     * @throws IllegalArgumentException if a requested name matches no column, or matches more than one column
     */
    private static Set<String> resolveKeyColumnNames(final List<String> keyColumnNames, final List<String> actualColumnNames, final String tableName)
            throws IllegalArgumentException {
        if (keyColumnNames.isEmpty()) {
            return Collections.emptySet();
        }

        // SQL predicates retain request order. Filtering the SET list also needs fast exact membership checks.
        final Set<String> result = LinkedHashSet.newLinkedHashSet(Math.min(keyColumnNames.size(), actualColumnNames.size()));
        String[] actualCamelCaseNames = null;

        for (final String requestedColumnName : keyColumnNames) {
            if (result.contains(requestedColumnName)) {
                continue; // Already resolved to this exact metadata spelling, possibly through another alias.
            }

            // Prefer an exact match before case-insensitive fallback, consistent with entity selector matching.
            String resolvedColumnName = actualColumnNames.contains(requestedColumnName) ? requestedColumnName : null;

            if (resolvedColumnName == null) {
                for (final String actualColumnName : actualColumnNames) {
                    if (actualColumnName.equalsIgnoreCase(requestedColumnName)) {
                        if (resolvedColumnName != null && !resolvedColumnName.equals(actualColumnName)) {
                            throw new IllegalArgumentException("Ambiguous key column '" + requestedColumnName + "' for table: " + tableName);
                        }

                        resolvedColumnName = actualColumnName;
                    }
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

                if (!normalizedRequestedColumnName.isEmpty()) {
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
            }

            if (resolvedColumnName == null) {
                throw new IllegalArgumentException("Key column '" + requestedColumnName + "' does not exist in table: " + tableName);
            }

            result.add(resolvedColumnName);
        }

        return result;
    }

    /**
     * Validates that an annotation class configured for code generation can be emitted. It must:
     * <ul>
     * <li>be a publicly accessible annotation interface with a canonical name;</li>
     * <li>if it is in the unnamed package, be used by a class generated into that package whose name differs from the
     * annotation's outermost enclosing type (shadowing by imports and member types is checked separately, when these are
     * known; see {@link #checkUnnamedPackageAnnotationShadowing});</li>
     * <li>declare a no-arg {@code String} element named {@code suppliedStringMember}, if one is supplied, and no other
     * element without a default;</li>
     * <li>be applicable to {@code requiredTarget} (an annotation without {@code @Target} is applicable to every
     * declaration; {@code TYPE_USE} satisfies {@code TYPE}, but not {@code FIELD}).</li>
     * </ul>
     *
     * @param annotationClass the annotation class to validate
     * @param suppliedStringMember the name of the {@code String} member the generator supplies, or {@code null} if none
     * @param requiredTarget the element type the annotation must be applicable to
     * @param configName the configuration option name, used only in error messages
     * @param finalClassName the javac-normalized generated entity class name
     * @param packageName the javac-normalized target package name, or {@code null}/empty for the unnamed package
     * @throws IllegalArgumentException if the class has no canonical name, is not an annotation interface, is not publicly accessible, is in
     *         the unnamed package and inaccessible or collides with {@code finalClassName}, requires unsupported members, lacks the required String
     *         member, or does not support the required declaration target
     */
    private static void checkGeneratedAnnotationClass(final Class<? extends Annotation> annotationClass, final String suppliedStringMember,
            final ElementType requiredTarget, final String configName, final String finalClassName, final String packageName) throws IllegalArgumentException {
        if (annotationClass.getCanonicalName() == null) {
            throw new IllegalArgumentException(configName + " annotation must have a canonical name: " + annotationClass);
        }

        if (!annotationClass.isAnnotation()) {
            throw new IllegalArgumentException(configName + " must be an annotation interface: " + annotationClass.getCanonicalName());
        }

        Class<?> outermostType = annotationClass;

        for (Class<?> enclosingType = annotationClass; enclosingType != null; enclosingType = enclosingType.getEnclosingClass()) {
            if (!Modifier.isPublic(enclosingType.getModifiers())) {
                throw new IllegalArgumentException(
                        configName + " annotation must be publicly accessible from generated source: " + annotationClass.getCanonicalName());
            }

            outermostType = enclosingType;
        }

        // WHY: a type in the unnamed package cannot be referenced from a named package (JLS 7.5), and custom
        // annotations are always emitted by canonical name (starting with outermostType), so in the unnamed package
        // a generated class only collides when its name equals outermostType's simple name (which is annotationClass
        // itself for top-level annotations) (JLS 6.3).
        if (annotationClass.getPackageName().isEmpty()) {
            if (Strings.isNotEmpty(packageName)) {
                throw new IllegalArgumentException(configName + " annotation in the unnamed package can't be referenced from generated source in package '"
                        + packageName + "': " + annotationClass.getCanonicalName());
            }

            if (finalClassName.equals(outermostType.getSimpleName())) {
                throw new IllegalArgumentException("Generated class name '" + finalClassName + "' collides with " + configName + " annotation '"
                        + annotationClass.getCanonicalName() + "' in the unnamed package. Configure EntityCodeConfig.className with a different name");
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
                // TYPE_USE also covers class declarations (JLS 9.6.4.1), so such an annotation can annotate the generated class.
                // On a field it would annotate the field's type, which can't be done before a qualified type name.
                if (elementType == requiredTarget || (requiredTarget == ElementType.TYPE && elementType == ElementType.TYPE_USE)) {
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
     * Returns the first normalized import in {@code normalizedImports} that brings an accessible type with the given
     * simple name into scope (either via a single-type import or an accessible static member-type import), or
     * {@code null} if none matches.
     */
    private static String findShadowingImport(final String simpleName, final String targetPackage, final Set<String> normalizedImports) {
        final String suffix = "." + simpleName;

        for (final String normalized : normalizedImports) {
            if (!normalized.endsWith(suffix)) {
                continue;
            }

            if (normalized.startsWith("static ")) {
                // A static import can bring in a field or method even when a type of the same name is inaccessible.
                final Class<?> member = loadClassByCanonicalNameQuietly(normalized.substring("static ".length()));
                if (member == null) {
                    continue;
                }

                final int modifiers = member.getModifiers();
                if (!Modifier.isStatic(modifiers) || Modifier.isPrivate(modifiers)
                        || !Modifier.isPublic(modifiers) && !member.getPackageName().equals(targetPackage)) {
                    continue;
                }
            }

            return normalized;
        }

        return null;
    }

    /**
     * Rejects a generated class name that makes the generated source uncompilable: a top-level class can't share its
     * simple name with an explicitly imported type (JLS 7.5.1 and 7.5.3), including a statically imported
     * member type that can be resolved, or with its nested property-name interface (JLS 8.1).
     *
     * @param className the generated class name, as javac reads it
     * @param packageName the generated package, used to check access to a statically imported type
     * @param normalizedImports the normalized targets of all imports remaining after pruning
     * @param generatePropNameTable whether the nested property-name interface {@link #X} is generated
     * @throws IllegalArgumentException if the class name collides with an imported type or the nested interface
     */
    private static void checkGeneratedClassNameCollision(final String className, final String packageName, final Set<String> normalizedImports,
            final boolean generatePropNameTable) throws IllegalArgumentException {
        final String suggestion = ". Configure EntityCodeConfig.className with a different name";
        final String targetPackage = Strings.nullToEmpty(packageName);
        final String collidingImport = findShadowingImport(className, targetPackage, normalizedImports);

        if (collidingImport != null) {
            throw new IllegalArgumentException(
                    "Generated class name '" + className + "' collides with the imported type '" + collidingImport + "'" + suggestion);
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
     * <p>Generation snapshots the options and collection contents before accessing JDBC. A converter
     * can update the configuration for a later call without changing the source currently being generated.</p>
     *
     * <p><b>Selecting columns:</b> a name in {@code readOnlyFields}, {@code nonUpdatableFields}, {@code idFields} or
     * {@code excludedFields} selects a column when it equals the generated field name or the column name exactly
     * (case-sensitively). A name that exactly names neither a column of the result nor a generated field selects every
     * column whose name it matches ignoring case, so {@code "USER_ID"} selects column {@code user_id}. Field names are
     * only matched exactly: {@code "fullName"}, the field of column {@code full_name}, doesn't also select a column
     * {@code FULLNAME}.</p>
     *
     * <p>For ID, read-only and non-updatable annotations, each column consumes at most one exact selector.
     * The generated field name takes precedence over the column name. If both names are configured, the
     * unused column-name selector can still match a later field. Exclusions apply to every match.</p>
     *
     * <p><b>Example configuration:</b></p>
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

        private EntityCodeConfig snapshotForGeneration() {
            // Validation indexes selectors and imports before invoking external code. The mapping lists
            // and formatting options are still needed during emission and must survive callbacks intact.
            final JsonXmlConfig json = jsonXmlConfig;
            final JsonXmlConfig formatting = json == null ? null
                    : new JsonXmlConfig(json.namingPolicy, json.ignoredFields, json.dateFormat, json.timeZone, json.numberFormat, json.enumerated);

            return new EntityCodeConfig(srcDir, packageName, className, fieldNameConverter, fieldTypeConverter,
                    N.isEmpty(customFieldMappings) ? null : new ArrayList<>(customFieldMappings),
                    N.isEmpty(fieldTypeAnnotationArguments) ? null : new ArrayList<>(fieldTypeAnnotationArguments), useBoxedTypes, mapBigIntegerToLong,
                    mapBigDecimalToDouble, readOnlyFields, nonUpdatableFields, idFields, excludedFields, additionalClassBodySource, classNamesToImport,
                    tableAnnotationClass, columnAnnotationClass, idAnnotationClass, generateChainAccessors, generateBuilder, generateCopyMethod,
                    generatePropNameTable, formatting);
        }

        /**
         * Maps a database column to an optional generated field name and Java field type.
         * A {@code null} or empty field name, or a {@code null} field type, leaves that part to the configured/default converter.
         *
         * @param columnName database column name used to select this mapping, matched case-insensitively against either the column
         *            name or its camelCase form; must not be {@code null} or blank
         * @param fieldName generated Java field name, or {@code null} or empty to use the field-name converter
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
             * Creates a column mapping. The generator checks type accessibility when it knows the target package.
             *
             * @param columnName the database column to match
             * @param fieldName the generated field name, or {@code null} or empty to use the configured name converter
             * @param fieldType the generated field type, or {@code null} to use the configured type converter
             * @throws IllegalArgumentException if {@code columnName} is {@code null} or blank, or if {@code fieldType} is
             *         {@code void.class} or lacks a canonical name
             */
            public FieldMapping(final String columnName, final String fieldName, final Class<?> fieldType) {
                N.checkArgNotBlank(columnName, cs.columnName);
                checkCustomFieldType(fieldType);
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
         * The package name for the generated entity class. Each segment must be a valid Java identifier.
         * Identifier-ignorable characters such as a zero-width space are removed before checking access,
         * emitting the package declaration and creating the package directory.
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
         * collides with an imported type (a type of {@link #classNamesToImport}), that shadows a {@code java.lang} type a
         * generated field refers to, or that obscures the package of a qualified type or annotation name (a lower-case
         * name such as {@code com}). For the last, the generated field types and the annotations the generator emits are checked, and, as a best effort, the
         * types of the fields recognized in {@link #additionalClassBodySource} and the annotations of its top-level fields
         * (a qualified name elsewhere in that body, such as inside a method, is not checked). A class may have the simple
         * name of a built-in type whose import it does not need (a table {@code enum_type} gives the class
         * {@code EnumType}): the generator then emits its own uses of that type ({@code EnumType}, {@code NamingPolicy},
         * {@code ReadOnly}, {@code NonUpdatable}, {@code Type}, {@code JsonXmlConfig}, the selected {@code Table},
         * {@code Column} and {@code Id} annotations, and Lombok's {@code Data}, {@code Builder}, {@code NoArgsConstructor},
         * {@code AllArgsConstructor} and {@code Accessors}; a table {@code data} gives the class {@code Data} with
         * {@code @lombok.Data}) fully qualified, and inside the class the simple name means the class itself. Such an import
         * requested in {@link #classNamesToImport}, or a use of the simple name as an annotation in
         * {@link #additionalClassBodySource} (such as {@code @Builder} or {@code @Builder.Default} in a class
         * {@code Builder}, also when the generator emits no {@code @Builder} itself), still collides.</p>
         */
        private String className;

        /**
         * Function to convert database column names to Java field names.
         * First parameter is entity/table name (without surrounding whitespace or control characters), second is column name.
         * Default implementation converts column names to camelCase.
         * Example: {@code (tableName, columnName) -> Strings.toCamelCase(columnName)}
         *
         * <p>A generated field must not be named {@code java} when the entity has a {@code float}, {@code double} or array
         * field (generated, unless its name begins with {@code $}, as Lombok leaves such a field out of {@code equals},
         * {@code hashCode} and {@code toString}; or a plain top-level field of {@link #additionalClassBodySource}): such a
         * field name obscures the top-level package {@code java} in the {@code equals}/{@code hashCode}/{@code toString}
         * code Lombok generates for those fields ({@code java.lang.Double.compare(...)}, {@code java.util.Arrays.equals(...)}), so the source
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
         * Example: {@code (entity, field, column, className) -> "int".equals(className) ? "Integer" : className}
         *
         * <p>When a lower-case qualifier names the generated class or one of its member types, the generator checks
         * the remaining member names, including those after type arguments, as in {@code address.Box<String>.Value}.
         * It recognizes types declared in {@link #additionalClassBodySource} and inherited members of types declared
         * there. For a compiled superclass or interface, only public members of a loadable type are recognized.
         * An inherited name must identify one declaration. Multiple paths to that same declaration are allowed.
         * This check is best effort and does not validate the entire Java type expression.</p>
         */
        private QuadFunction<String, String, String, String, String> fieldTypeConverter;

        /**
         * List of custom field mappings.
         * Allows overriding default field names and types for specific columns.
         * A {@code null} list supplies no overrides; {@code null} elements are rejected when generation starts.
         * A mapping that selects no generated column (another table's column, or an excluded one) is ignored, so one list
         * can be shared by the configurations of many tables.
         * When several mappings select the same column, one that names the column itself is preferred to one that names
         * its camelCase form, and of mappings with the same column name (ignoring case) the last one in the list is used.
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
         * Whether to map {@link BigInteger} columns to {@code long} type ({@code Long} with {@link #useBoxedTypes}).
         * A {@link #customFieldMappings} type takes precedence. Default is {@code false}.
         */
        private boolean mapBigIntegerToLong;

        /**
         * Whether to map {@link BigDecimal} columns to {@code double} type ({@code Double} with {@link #useBoxedTypes}).
         * A {@link #customFieldMappings} type takes precedence. Default is {@code false}.
         */
        private boolean mapBigDecimalToDouble;

        /**
         * Collection of field names or database-column names that should be annotated with {@code @ReadOnly}.
         * Read-only fields cannot be updated or inserted. A field cannot be both read-only and non-updatable.
         * The names are matched as described under "Selecting columns" in {@link EntityCodeConfig}; a name that is the field
         * name of one column and the name of another column selects only the first of them.
         */
        private Collection<String> readOnlyFields;

        /**
         * Collection of field names or database-column names that should be annotated with {@code @NonUpdatable}.
         * Non-updatable fields can be inserted but cannot be updated. A field cannot be both read-only and non-updatable.
         * The names are matched as described under "Selecting columns" in {@link EntityCodeConfig}; a name that is the field
         * name of one column and the name of another column selects only the first of them.
         */
        private Collection<String> nonUpdatableFields;

        /**
         * Collection of field names or database-column names that should be annotated with {@code @Id}.
         * These fields represent the primary key columns of the table.
         * The names are matched as described under "Selecting columns" in {@link EntityCodeConfig}; a name that is the field
         * name of one column and the name of another column selects only the first of them.
         * If no configured name matches a generated field/column, primary keys are auto-detected from database metadata
         * when the entity or table name names an existing table (otherwise no {@code @Id} field is generated).
         * Primary keys reported by JDBC are matched against the exact physical column names and the originating
         * table, schema and catalog when available. The generated fields and configured selectors still use result
         * labels, including aliases. A driver that cannot report a physical column name falls back to its label.
         * Each physical key component selects at most one field. When the driver supplies any table
         * names, a projection without a table is excluded from automatic detection. If no result column
         * reports a table, detection falls back to column names alone. Configure the ID explicitly if
         * the driver reports aliases as physical names or omits join origins.
         * For unqualified table names, a matching origin in the connection's current catalog and schema
         * takes precedence over a known different one. If the table resolves elsewhere on the search path,
         * the generator uses its first reported origin. An explicit catalog or schema takes precedence.
         */
        private Collection<String> idFields;

        /**
         * Collection of field names or database-column names to exclude from the generated entity class.
         * Fields in this collection will not appear in the generated code.
         * The names are matched as described under "Selecting columns" in {@link EntityCodeConfig}; here the field name of an
         * excluded column counts as well.
         */
        private Collection<String> excludedFields;

        /**
         * Additional source code to append to the generated entity class body.
         * Each field declaration should follow standard Java syntax (e.g., {@code "private List<String> tags;"}).
         * The supplied source is appended unchanged. The generator recognizes ordinary top-level field declarations
         * for imports, qualified type checks and {@code copy()}, including package-private fields, annotated fields and declarations
         * spanning multiple lines. Recognition is best effort. The generator ignores line
         * comments ({@code //...}), and block and javadoc comments (<code>/* ... *&#47;</code>), also inside a declaration
         * (<code>"private int /* note *&#47; count;"</code>) and when they span lines; a declaration that follows the end of a
         * multiline comment on the same line is recognized. Within recognized multi-variable declarations (e.g.,
         * {@code "private int width, height;"}), each variable receives its own {@code copy()} assignment when that method
         * is generated. Static and final fields are skipped. Source in text blocks is ignored. A declaration
         * that follows, on the text block's closing line, the {@code ;} ending the text block's statement is recognized
         * (<code>"""; private List&lt;String&gt; tags;</code>), also when that statement lies in an anonymous class or lambda
         * body or an array initializer closed before the declaration (<code>"""}; private List&lt;String&gt; tags;</code>).
         * For nested types and anonymous classes, only single-line fields beginning with {@code private}, {@code protected}
         * or {@code public} are considered for imports. Their fields receive no {@code copy()} assignment.
         * Unicode escapes are translated before recognition, as javac translates them before lexing (an escaped
         * quote delimits a string literal, and an escaped name is recognized by the name it denotes).
         * Field names may contain supplementary Unicode characters. Comparisons and quoted delimiters inside
         * type annotations do not affect the recognition of field names, initializers or imports.
         *
         * <p>A recognized top-level field must have a different name from every generated column field.
         * To supply a field yourself, add its column to {@link #excludedFields}. When {@link #generatePropNameTable}
         * is enabled, the generator also reserves the member type name {@code x}. Either conflict causes an
         * {@link IllegalArgumentException} before any source file is written.</p>
         *
         * <p>When no database fields are generated, {@code @AllArgsConstructor} is omitted if no
         * top-level field contributes a constructor argument. Static fields, fields beginning with
         * {@code $} and initialized final fields are excluded. With {@link #generateBuilder}, an
         * initialized final field annotated with Lombok's {@code @Builder.Default} still contributes an argument.
         * That annotation requires a builder, so enable {@link #generateBuilder} when using it.
         * A method declaration, including a {@code native} method, contributes no arguments.
         * Incomplete or unrecognized declarations retain the annotation.</p>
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
         * named {@code wait} or {@code equals}. A builder class declaring neither (an empty one, one with only constructors,
         * methods and fields of other names, or one declaring the field as {@code long wait;} or {@code Object equals;}) exempts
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
         * as returned or, for a simple name, by the explicit import in {@link #classNamesToImport} (including a
         * static import of a nested type), using the thread context class loader or the loader of this library.
         * For an annotation interface this body declares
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
         * parameters, such as {@code static boolean equals(Object a, Object b)}). With {@link #generateBuilder}, Lombok also
         * prints array fields in the builder's own {@code toString()}, including annotated builder fields such as those
         * with {@code @ToString.Exclude} or {@code @Builder.Default}. A {@code toString} callable without arguments declared
         * by that builder suppresses this check, including on annotated builders and those extending a class or implementing
         * interfaces. A type this body declares at its top level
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
         * Fully qualified types or static members to import, for example
         * {@code List.of("java.time.LocalDate", "static java.util.Map.entry")}. Blank entries, {@code null}
         * and entries containing only identifier-ignorable characters are skipped. The generator trims entries
         * and removes duplicates by normalized import target, including duplicates of automatic imports.
         * Matching accounts for comments, Unicode escapes and identifier-ignorable characters.
         * If the first spelling ends in a line comment, the semicolon is emitted on the next line. A block comment that the
         * entry leaves open ends at the end of the entry: it is closed before the semicolon.
         * An explicitly imported static member type that can be loaded and accessed conflicts with a generated class
         * of the same name. Static methods and fields may share that name.
         *
         * <p>For a built-in {@code Table} or {@code Column} annotation, the selected family (Abacus,
         * {@code jakarta.persistence} or {@code javax.persistence}) takes precedence. Imports of the same
         * annotation from the other families are omitted. The same applies to {@code Id} when the generator
         * emits it. Use a fully qualified name in the additional class body to refer to another family.</p>
         *
         * <p>A different type such as {@code org.hibernate.annotations.Table} keeps its requested simple name.
         * The generator qualifies its own uses of that name and rejects a class name that obscures the leading
         * package segment. Avoid conflicting imports that remain after filtering, such as {@code java.util.Date}
         * and {@code java.sql.Date}. Java cannot resolve both by simple name.</p>
         */
        private List<String> classNamesToImport;

        /**
         * The annotation class to use for the {@code @Table} annotation on the generated entity.
         * Default is {@link com.landawn.abacus.annotation.Table}.
         * It can be set to {@code jakarta.persistence.Table}, {@code javax.persistence.Table}, or a publicly accessible custom
         * annotation applicable to classes ({@code @Target} absent or including {@code TYPE} or {@code TYPE_USE}) whose only
         * required argument is {@code String name()}.
         * Custom annotations declared in the unnamed package cannot be referenced when generating into a named package,
         * when the generated class name (configured via {@link #className} or derived from the entity/table name) collides
         * with the annotation's outermost enclosing type name, or when an emitted import shadows that type name.
         */
        private Class<? extends Annotation> tableAnnotationClass;

        /**
         * The annotation class to use for the {@code @Column} annotation on generated fields.
         * Default is {@link com.landawn.abacus.annotation.Column}.
         * It can be set to {@code jakarta.persistence.Column}, {@code javax.persistence.Column}, or a publicly accessible custom
         * annotation applicable to fields ({@code @Target} absent or including {@code FIELD}) whose only required argument is
         * {@code String name()}.
         * Custom annotations declared in the unnamed package cannot be referenced when generating into a named package,
         * when the generated class name (configured via {@link #className} or derived from the entity/table name) collides
         * with the annotation's outermost enclosing type name, or when an emitted import or class member type shadows
         * that type name.
         */
        private Class<? extends Annotation> columnAnnotationClass;

        /**
         * The annotation class to use for the {@code @Id} annotation on primary key fields.
         * Default is {@link com.landawn.abacus.annotation.Id}.
         * It can be set to {@code jakarta.persistence.Id}, {@code javax.persistence.Id}, or a publicly accessible custom
         * marker annotation applicable to fields ({@code @Target} absent or including {@code FIELD}) with no required arguments.
         * Custom annotations declared in the unnamed package cannot be referenced when generating into a named package,
         * when the generated class name (configured via {@link #className} or derived from the entity/table name) collides
         * with the annotation's outermost enclosing type name, or when an emitted import or class member type shadows
         * that type name.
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
         * The copy method assigns the generated fields and recognized non-static, non-final fields of
         * {@link #additionalClassBodySource} to a new instance. Referenced objects are shared.
         * Default is {@code false}.
         */
        private boolean generateCopyMethod;

        /**
         * Whether to generate an inner interface containing property-name constants.
         * The interface is named {@code x} (see {@link JdbcCodeGenerationUtil#X}) and contains
         * {@code String} constants for each field name, providing compile-time-safe field-name references.
         * Inside the class the interface hides a top-level package named {@code x}: an entity that names a type of such
         * a package does not compile with it.
         * Default is {@code false}.
         */
        private boolean generatePropNameTable;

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
        @Beta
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
