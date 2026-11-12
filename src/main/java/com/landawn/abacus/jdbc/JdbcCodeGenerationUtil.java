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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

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
     * when {@code propClass}, after primitive boxing, implements {@link Comparable}; otherwise it
     * returns {@code null}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String minExpr = MIN_FUNC.apply(User.class, Integer.class, "age");
     * // Returns: "min(age)"
     * }</pre>
     *
     */
    public static final TriFunction<Class<?>, Class<?>, String, String> MIN_FUNC = (entityClass, propClass, propName) -> {
        if (Comparable.class.isAssignableFrom(ClassUtil.wrap(propClass))) {
            return "min(" + propName + ")";
        }

        return null;
    };

    /**
     * Pre-defined function for generating a MAX SQL aggregate expression.
     * The function takes (entityClass, propClass, propName) and returns {@code "max(propName)"}
     * when {@code propClass}, after primitive boxing, implements {@link Comparable}; otherwise it
     * returns {@code null}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String maxExpr = MAX_FUNC.apply(User.class, BigDecimal.class, "salary");
     * // Returns: "max(salary)"
     * }</pre>
     *
     */
    public static final TriFunction<Class<?>, Class<?>, String, String> MAX_FUNC = (entityClass, propClass, propName) -> {
        if (Comparable.class.isAssignableFrom(ClassUtil.wrap(propClass))) {
            return "max(" + propName + ")";
        }

        return null;
    };

    /**
     * Line separator used in the generated source code; always the Unix {@code '\n'} regardless of the host platform.
     */
    private static final String LINE_SEPARATOR = IOUtil.LINE_SEPARATOR_UNIX;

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

    /**
     * Import statements for the Lombok annotations emitted into generated entity classes.
     */
    private static final String lombokImports = """
            import lombok.AllArgsConstructor;
            import lombok.Builder;
            import lombok.Data;
            import lombok.NoArgsConstructor;
            import lombok.experimental.Accessors;
            """;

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
     *         non-updatable), or {@code config.customFieldMappings} or {@code config.fieldTypeAnnotationArguments} contains a {@code null} element.
     *         Identifier quoting is disabled: explicitly delimited, non-simple or common reserved table-name parts are rejected.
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
            return generateEntityClassByQuery(conn, tableName, createQueryByTableName(conn, tableName), config);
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
     *         non-updatable), or {@code config.customFieldMappings} or {@code config.fieldTypeAnnotationArguments} contains a {@code null} element.
     *         Identifier quoting is disabled: explicitly delimited, non-simple or common reserved table-name parts are rejected.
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

        return generateEntityClassByQuery(conn, tableName, createQueryByTableName(conn, tableName), config);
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
     * @throws IllegalArgumentException if {@code ds} is {@code null}, {@code entityName} is {@code null} or blank, {@code query} is {@code null} or
     *         empty, or if a generated class or field name is not a valid Java identifier or collides with another generated or imported name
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
     * @throws IllegalArgumentException if {@code ds} is {@code null}, {@code entityName} is {@code null} or blank, {@code query} is {@code null} or
     *         empty, or if the configuration cannot produce valid Java source (for example, generated names are invalid or collide, an annotation is
     *         unusable, or a field is both read-only and non-updatable), or {@code config.customFieldMappings} or
     *         {@code config.fieldTypeAnnotationArguments} contains a {@code null} element
     * @throws UncheckedSQLException if opening the connection, querying rows or metadata, or closing JDBC resources fails
     * @throws UncheckedIOException if {@code config.srcDir} is set and writing the generated source file fails
     */
    public static String generateEntityClassByQuery(final DataSource ds, final String entityName, final String query, final EntityCodeConfig config)
            throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        N.checkArgNotNull(ds, cs.ds);
        N.checkArgNotBlank(entityName, cs.entityName);
        N.checkArgNotEmpty(query, cs.query);
        checkEntityCodeConfig(entityName, config);

        try (Connection conn = ds.getConnection()) {
            return generateEntityClassByQuery(conn, entityName, query, config);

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
     * @throws IllegalArgumentException if {@code conn} is {@code null}, {@code entityName} is {@code null} or blank, {@code query} is {@code null} or
     *         empty, or if a generated class or field name is not a valid Java identifier or collides with another generated or imported name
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
     * @throws IllegalArgumentException if {@code conn} is {@code null}, {@code entityName} is {@code null} or blank, {@code query} is {@code null} or
     *         empty, or if the configuration cannot produce valid Java source (for example, generated names are invalid or collide, an annotation is
     *         unusable, or a field is both read-only and non-updatable), or {@code config.customFieldMappings} or
     *         {@code config.fieldTypeAnnotationArguments} contains a {@code null} element
     * @throws UncheckedSQLException if querying rows or metadata, or closing the query's JDBC resources fails
     * @throws UncheckedIOException if {@code config.srcDir} is set and writing the generated source file fails
     */
    public static String generateEntityClassByQuery(final Connection conn, final String entityName, final String query, final EntityCodeConfig config)
            throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        N.checkArgNotNull(conn, cs.conn);
        N.checkArgNotBlank(entityName, cs.entityName);
        N.checkArgNotEmpty(query, cs.query);
        checkEntityCodeConfig(entityName, config);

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
                return generateEntityClass(entityName, null, metadata, conn, config);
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
                    return generateEntityClass(entityName, rs, config);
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
     * fields that are both read-only and non-updatable, and malformed field declarations in the additional class body.
     *
     * @param entityName the entity or table name the default class name is derived from
     * @param config the generation configuration; {@code null} uses the default configuration
     * @throws IllegalArgumentException if any of the checks above fails
     */
    private static void checkEntityCodeConfig(final String entityName, final EntityCodeConfig config) throws IllegalArgumentException {
        final EntityCodeConfig configToUse = N.defaultIfNull(config, defaultEntityCodeConfig);

        for (final EntityCodeConfig.FieldMapping mapping : N.nullToEmpty(configToUse.getCustomFieldMappings())) {
            N.checkArgNotNull(mapping, "config.customFieldMappings must not contain null elements");
        }

        for (final Tuple2<String, String> argument : N.nullToEmpty(configToUse.getFieldTypeAnnotationArguments())) {
            N.checkArgNotNull(argument, "config.fieldTypeAnnotationArguments must not contain null elements");
        }

        checkGeneratedAnnotationClass(configToUse.getTableAnnotationClass() == null ? Table.class : configToUse.getTableAnnotationClass(), "name",
                ElementType.TYPE, "tableAnnotationClass");
        checkGeneratedAnnotationClass(configToUse.getColumnAnnotationClass() == null ? Column.class : configToUse.getColumnAnnotationClass(), "name",
                ElementType.FIELD, "columnAnnotationClass");
        checkGeneratedAnnotationClass(configToUse.getIdAnnotationClass() == null ? Id.class : configToUse.getIdAnnotationClass(), null, ElementType.FIELD,
                "idAnnotationClass");

        final String className = configToUse.getClassName();
        final String finalClassName = Strings.isEmpty(className) ? deriveClassName(entityName) : className;

        // A type name must be a TypeIdentifier: the restricted identifiers var/yield/record/sealed/permits are
        // legal variable names but can't name a class ("public class record {" does not compile on JDK 17+).
        if (!Strings.isValidJavaTypeIdentifier(finalClassName)) {
            throw new IllegalArgumentException(
                    "Generated class name '" + finalClassName + "' is not a valid Java type name. Configure EntityCodeConfig.className with a valid name");
        }

        final String packageName = configToUse.getPackageName();

        if (Strings.isNotEmpty(packageName)) {
            for (final String packagePart : packageName.split("\\.", -1)) {
                if (!Strings.isValidJavaIdentifier(packagePart)) {
                    throw new IllegalArgumentException("Package name '" + packageName + "' is not a valid Java package name");
                }
            }
        }

        final Set<String> readOnlyFields = configToUse.getReadOnlyFields() == null ? new HashSet<>() : new HashSet<>(configToUse.getReadOnlyFields());
        final Set<String> nonUpdatableFields = configToUse.getNonUpdatableFields() == null ? new HashSet<>()
                : new HashSet<>(configToUse.getNonUpdatableFields());

        if (N.commonSet(readOnlyFields, nonUpdatableFields).size() > 0) {
            throw new IllegalArgumentException("Fields: " + N.commonSet(readOnlyFields, nonUpdatableFields)
                    + " can't be read-only and non-updatable at the same time in entity class: " + finalClassName);
        }

        final String additionalClassBodySource = configToUse.getAdditionalClassBodySource();

        if (Strings.isNotEmpty(additionalClassBodySource)) {
            // Parsed only to reject a malformed field declaration up front; the generator parses the body again.
            parseAdditionalFields(Stream.of(getSourceCodeLines(additionalClassBodySource, false)));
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
     * @throws IllegalArgumentException if {@code config.customFieldMappings} or {@code config.fieldTypeAnnotationArguments} contains a {@code null}
     *         element, or the configuration cannot produce valid Java source (for example, generated names are invalid or collide, an annotation is
     *         unusable, or a field is both read-only and non-updatable)
     * @throws UncheckedSQLException if reading {@code rs}'s column metadata fails, or if looking up the primary-key metadata through the
     *         statement/connection behind {@code rs} fails
     * @throws UncheckedIOException if {@code config.srcDir} is set and writing the generated source file fails
     */
    static String generateEntityClass(final String entityName, final ResultSet rs, final EntityCodeConfig config)
            throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        return generateEntityClass(entityName, rs, null, null, config);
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
     * @return the generated entity class as a string containing the complete Java source code
     * @throws IllegalArgumentException if {@code config.customFieldMappings} or {@code config.fieldTypeAnnotationArguments} contains a {@code null}
     *         element, or the configuration cannot produce valid Java source
     * @throws UncheckedSQLException if reading the column metadata or looking up the primary-key metadata fails
     * @throws UncheckedIOException if {@code config.srcDir} is set and writing the generated source file fails
     */
    private static String generateEntityClass(final String entityName, final ResultSet rs, final ResultSetMetaData preparedMetadata,
            final Connection sourceConnection, final EntityCodeConfig config) throws IllegalArgumentException, UncheckedSQLException, UncheckedIOException {
        checkEntityCodeConfig(entityName, config);

        final EntityCodeConfig configToUse = N.defaultIfNull(config, defaultEntityCodeConfig);

        final String className = configToUse.getClassName();
        final String packageName = configToUse.getPackageName();
        final String srcDir = configToUse.getSrcDir();

        final BiFunction<String, String, String> fieldNameConverter = N.defaultIfNull(configToUse.getFieldNameConverter(), (tn, cn) -> Strings.toCamelCase(cn));

        final QuadFunction<String, String, String, String, String> fieldTypeConverter = configToUse.getFieldTypeConverter();

        final Map<String, EntityCodeConfig.FieldMapping> customFieldMappingMap = N.toMap(N.nullToEmpty(configToUse.getCustomFieldMappings()),
                mapping -> mapping.columnName().toLowerCase(Locale.ROOT));

        final Map<String, Tuple2<String, String>> fieldTypeAnnotationArgumentMap = N.toMap(N.nullToEmpty(configToUse.getFieldTypeAnnotationArguments()),
                tp -> tp._1);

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
        final String tableAnnotationName = isJavaPersistenceTable || isAbacusTable ? "Table" : tableAnnotationClassName;
        final String columnAnnotationName = isJavaPersistenceColumn || isAbacusColumn ? "Column" : columnAnnotationClassName;
        final String idAnnotationName = isJavaPersistenceId || isAbacusId ? "Id" : idAnnotationClassName;

        // Already validated by checkEntityCodeConfig, like the annotation classes, package name and read-only/non-updatable conflicts.
        final String finalClassName = Strings.isEmpty(className) ? deriveClassName(entityName) : className;
        // The table-name overloads accept surrounding whitespace; @Table and the converters use the name without it (the
        // converters received the padded name). WHY trim() first: the class name and the primary-key lookup parse the name
        // with splitQualifiedSqlIdentifier, which also drops outer control characters (as String.trim() does); stripping
        // whitespace alone kept a leading U+0001 in the @Table name of a class named and looked up as "users".
        final String strippedEntityName = entityName == null ? null : Strings.strip(entityName.trim());

        final String additionalClassBodySource = configToUse.getAdditionalClassBodySource();

        // (type, fieldName, skipInCopy): static/final fields can't be re-assigned by the generated copy(). java.util imports
        // are derived from every recognized declaration outside comments and text blocks (fields of a nested type need them
        // too), but copy() may only assign top-level fields: an assignment to a member of a nested type or anonymous class
        // body doesn't compile.
        final List<Tuple3<String, String, Boolean>> additionalFields = Strings.isEmpty(additionalClassBodySource) ? new ArrayList<>()
                : parseAdditionalFields(Stream.of(getSourceCodeLines(additionalClassBodySource, false)));

        final List<Tuple3<String, String, Boolean>> copyableAdditionalFields = Strings.isEmpty(additionalClassBodySource) ? new ArrayList<>()
                : parseAdditionalFields(Stream.of(getSourceCodeLines(additionalClassBodySource, true)));

        final Collection<String> excludedFields = configToUse.getExcludedFields();
        final List<String> columnNameList = new ArrayList<>();
        final List<String> columnClassNameList = new ArrayList<>();
        final List<String> fieldNameList = new ArrayList<>();
        final Map<String, String> fieldNameToColumnName = new HashMap<>();

        try {
            final ResultSetMetaData rsmd = preparedMetadata == null ? rs.getMetaData() : preparedMetadata;
            final int columnCount = rsmd.getColumnCount();

            for (int i = 1; i <= columnCount; i++) {
                // Prefer the column label: per JDBC it is the SQL alias when one is specified and the column
                // name otherwise, which is what query-result mapping keys on (see JdbcUtil.getColumnLabels).
                // Read it once per column: drivers may round-trip to the server per metadata call.
                final String columnLabel = rsmd.getColumnLabel(i);
                final String columnName = Strings.isEmpty(columnLabel) ? rsmd.getColumnName(i) : columnLabel;

                final EntityCodeConfig.FieldMapping directFieldMapping = customFieldMappingMap.get(columnName.toLowerCase(Locale.ROOT));
                final EntityCodeConfig.FieldMapping customFieldMapping = directFieldMapping != null ? directFieldMapping
                        : customFieldMappingMap.get(Strings.toCamelCase(columnName).toLowerCase(Locale.ROOT));

                final String fieldName = customFieldMapping == null || Strings.isEmpty(customFieldMapping.fieldName())
                        ? fieldNameConverter.apply(strippedEntityName, columnName)
                        : customFieldMapping.fieldName();

                // A converter may return null (reported below as an invalid field name); List.of/Set.of throw on contains(null).
                if (N.notEmpty(excludedFields) && ((fieldName != null && excludedFields.contains(fieldName)) || excludedFields.contains(columnName))) {
                    continue;
                }

                final String previousColumnName = fieldNameToColumnName.putIfAbsent(fieldName, columnName);

                if (previousColumnName != null) {
                    throw new IllegalArgumentException("Columns '" + previousColumnName + "' and '" + columnName + "' both map to generated field '" + fieldName
                            + "'. Configure distinct names with fieldNameConverter or customFieldMappings");
                }

                final String columnClassName = customFieldMapping == null || customFieldMapping.fieldType() == null
                        ? mapColumnClassName((fieldTypeConverter == null ? getColumnClassName(rsmd, i)
                                : fieldTypeConverter.apply(strippedEntityName, fieldName, columnName, getColumnClassName(rsmd, i))), false, configToUse)
                        : mapColumnClassName(ClassUtil.getCanonicalClassName(customFieldMapping.fieldType()), true, configToUse);

                if (!Strings.isValidJavaIdentifier(fieldName)) {
                    throw new IllegalArgumentException("Generated field name '" + fieldName + "' for column '" + columnName
                            + "' is not a valid Java identifier. Override EntityCodeConfig.fieldNameConverter or customFieldMappings");
                }

                columnNameList.add(columnName);
                fieldNameList.add(fieldName);
                columnClassNameList.add(columnClassName);
            }

            // Skip PK auto-detection when id fields were configured by Java field name OR by raw DB
            // column name (both forms are honored by the @Id emission below); checking only field
            // names made column-name-form configs trigger auto-detection and merge unintended @Ids.
            if (N.isEmpty(idFields) || (N.intersection(idFields, fieldNameList).isEmpty() && N.intersection(idFields, columnNameList).isEmpty())) {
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
                    String pkTable = entityName;
                    boolean unqualifiedTable = false;
                    try {
                        final String[] parts = JdbcUtil.splitQualifiedSqlIdentifier(entityName, cs.entityName);
                        unqualifiedTable = parts.length == 1;
                        final boolean[] delimitedParts = SqlIdentifierUtil.explicitlyDelimitedIdentifierParts(entityName, parts.length);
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
                            for (int i = 1; i <= rsmd.getColumnCount(); i++) {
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
                            while (pkColumns.next()) {
                                idFields.add(pkColumns.getString("COLUMN_NAME"));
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
                    explicitlyImportedSimpleNames.add(classNameToImport.substring(classNameToImport.lastIndexOf('.') + 1).trim());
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

            // Explicit imports can be used by the additional body even when another annotation is configured. Custom
            // annotations are emitted fully qualified; only the built-in annotations imported by simple name can clash.
            final Set<String> requestedImports = new HashSet<>(N.nullToEmpty(configToUse.getClassNamesToImport()));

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

            // Id fields may be specified using either Java field names (camelCase) or raw DB column names (often snake_case),
            // particularly when auto-detected from JDBC metadata via getPrimaryKeys(). Match against both lists so the
            // import is preserved whenever the field-emission pass below will actually emit @Id.
            if (N.isEmpty(idFields) || (N.intersection(idFields, fieldNameList).isEmpty() && N.intersection(idFields, columnNameList).isEmpty())) {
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

            // Note: unused imports for @NonUpdatable/@ReadOnly/@Type/@JsonXmlConfig/NamingPolicy/EnumType are pruned later,
            // after the whole class is generated, by scanning the emitted lines for the corresponding annotations
            // (see the N.noneMatch(...) blocks near the end of this method).

            if (!configToUse.isGenerateBuilder()) {
                headPart = removeUnrequestedImport(headPart, "lombok.Builder", requestedImports).replace("@Builder\n", "");
            }

            if (!configToUse.isGenerateChainAccessors()) {
                headPart = removeUnrequestedImport(headPart, "lombok.experimental.Accessors", requestedImports).replace("@Accessors(chain = true)\n", "");
            }

            if (headPart.contains("jakarta.persistence.")) {
                sb.append(LINE_SEPARATOR);
            }

            sb.append(headPart);

            if (configToUse.getJsonXmlConfig() != null) {
                final EntityCodeConfig.JsonXmlConfig eccJsonXmlConfig = configToUse.getJsonXmlConfig();

                final List<String> tmp = new ArrayList<>();

                if (eccJsonXmlConfig.getNamingPolicy() != null) {
                    tmp.add("namingPolicy = NamingPolicy." + eccJsonXmlConfig.getNamingPolicy().name());
                }

                if (Strings.isNotEmpty(eccJsonXmlConfig.getIgnoredFields())) {
                    tmp.add("ignoredFields = " + Splitter.with(",")
                            .trimResults()
                            .splitToStream(eccJsonXmlConfig.getIgnoredFields())
                            .map(it -> '\"' + EscapeUtil.escapeJava(it) + '\"')
                            .join(", ", "{ ", " }"));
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
                    tmp.add("enumerated = EnumType." + eccJsonXmlConfig.getEnumerated().name());
                }

                sb.append("@JsonXmlConfig").append(Strings.join(tmp, ", ", "(", ")")).append(LINE_SEPARATOR);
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

                if (idFields.remove(fieldName) || idFields.remove(columnName)) {
                    sb.append("    @").append(idAnnotationName).append(LINE_SEPARATOR); //NOSONAR
                }

                // Both name forms are honored (mirroring the @Id handling above), so a field configured as
                // read-only by one name form and non-updatable by the other is the same conflict the up-front
                // commonSet check rejects when both configs spell the name identically.
                final boolean isReadOnlyField = readOnlyFields.remove(fieldName) || readOnlyFields.remove(columnName);
                final boolean isNonUpdatableField = nonUpdatableFields.remove(fieldName) || nonUpdatableFields.remove(columnName);

                if (isReadOnlyField && isNonUpdatableField) {
                    throw new IllegalArgumentException("Field '" + fieldName + "' (column '" + columnName
                            + "') can't be read-only and non-updatable at the same time in entity class: " + finalClassName);
                }

                if (isReadOnlyField) {
                    sb.append("    @ReadOnly").append(LINE_SEPARATOR);
                } else if (isNonUpdatableField) {
                    sb.append("    @NonUpdatable").append(LINE_SEPARATOR);
                }

                sb.append("    @")
                        .append(columnAnnotationName)
                        .append("(name = \"")
                        .append(EscapeUtil.escapeJava(columnName))
                        .append("\")")
                        .append(LINE_SEPARATOR);

                final Tuple2<String, String> fieldTypeAnnoArg = fieldTypeAnnotationArgumentMap.get(fieldName);
                final Tuple2<String, String> typeAnnoArg = fieldTypeAnnoArg != null ? fieldTypeAnnoArg : fieldTypeAnnotationArgumentMap.get(columnName);

                if (typeAnnoArg != null) {
                    sb.append("    @Type(").append(typeAnnoArg._2).append(")").append(LINE_SEPARATOR);
                }

                sb.append("    private ").append(columnClassName).append(" ").append(fieldName).append(";").append(LINE_SEPARATOR);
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

                for (final String fieldName : fieldNameList) {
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

                for (final String fieldName : fieldNameList) {
                    sb.append("        /** Property(field) name {@code \"")
                            .append(fieldName)
                            .append("\"} */")
                            .append(LINE_SEPARATOR)
                            .append("        String ")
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

            final String[] lines = Strings.split(result, LINE_SEPARATOR);

            if (N.noneMatch(lines, e -> Strings.startsWith(e.trim(), "@NonUpdatable"))) {
                result = removeUnrequestedImport(result, "com.landawn.abacus.annotation.NonUpdatable", requestedImports);
            }

            if (N.noneMatch(lines, e -> Strings.startsWith(e.trim(), "@ReadOnly"))) {
                result = removeUnrequestedImport(result, "com.landawn.abacus.annotation.ReadOnly", requestedImports);
            }

            if (N.noneMatch(lines, e -> Strings.startsWith(e.trim(), "@JoinedBy"))) {
                result = removeUnrequestedImport(result, "com.landawn.abacus.annotation.JoinedBy", requestedImports);
            }

            if (N.noneMatch(lines, e -> Strings.startsWith(e.trim(), "@Type"))) {
                result = removeUnrequestedImport(result, "com.landawn.abacus.annotation.Type", requestedImports);
            }

            if (N.noneMatch(lines, e -> Strings.startsWithAny(e.trim(), "@Type", "@JsonXmlConfig") && Strings.contains(e, "EnumType"))) {
                result = removeUnrequestedImport(result, "com.landawn.abacus.util.EnumType", requestedImports);
            }

            if (N.noneMatch(lines, e -> Strings.startsWith(e.trim(), "@JsonXmlConfig"))) {
                result = removeUnrequestedImport(result, "com.landawn.abacus.annotation.JsonXmlConfig", requestedImports);
            }

            if (N.noneMatch(lines, e -> Strings.startsWith(e.trim(), "@JsonXmlConfig") && Strings.contains(e, "NamingPolicy"))) {
                result = removeUnrequestedImport(result, "com.landawn.abacus.util.NamingPolicy", requestedImports);
            }

            // Checked on the final (pruned) import list, before anything is written to srcDir.
            checkGeneratedClassNameCollision(finalClassName, Strings.split(result, LINE_SEPARATOR), configToUse.isGeneratePropNameTable());
            checkGeneratedClassNameShadowsJavaLangType(finalClassName, fieldNameList, columnClassNameList, configToUse.isGeneratePropNameTable());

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

        for (final String annotationPackage : List.of("com.landawn.abacus.annotation", "jakarta.persistence", "javax.persistence")) {
            final String className = annotationPackage + "." + simpleName;

            if (!className.equals(selectedClassName)) {
                result = result.replace("import " + className + ";" + LINE_SEPARATOR, "");
            }
        }

        return result;
    }

    /**
     * Removes the import of the given type from the generated source, unless {@code classNamesToImport} requested it. A
     * requested import that duplicates a default import is not emitted on its own line, and the additional class body may
     * use the type in a way the unused-import checks don't detect (e.g. {@code private NamingPolicy policy;}, an annotation
     * that doesn't start its line, or {@code @Builder} on a nested class).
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

                    // Strip remaining modifiers so the parsed "type" is the bare type ("private static
                    // final long serialVersionUID = 1L;" would otherwise parse as type "static final long"
                    // and, worse, get a copy.serialVersionUID assignment that doesn't compile).
                    while (true) {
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
                        // Not a field if a parameter list or body precedes any initializer: a one-line type or method
                        // declaration followed by an (empty) ';' member, e.g. "public enum Status { A, B };", or a bodiless
                        // interface/abstract/native method or annotation element (e.g. "public String value() default "";").
                        // Recognition is best effort, so such valid source is skipped; a malformed field declaration such as
                        // "private int;" is still rejected.
                        final String declarationHead = stripJavaInitializer(declAndSkip._1);

                        if (declarationHead.indexOf('(') >= 0 || declarationHead.indexOf('{') >= 0) {
                            return Stream.<Tuple3<String, String, Boolean>> empty();
                        }

                        throw e;
                    }
                })
                .toList();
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

        for (final String line : source.split("\r\n|\r|\n", -1)) {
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
     * shortened to {@code annotation.ElementType} would not compile.
     *
     * @param className the type name
     * @return the type name without the {@code java.lang.} prefix when that prefix is redundant
     */
    private static String removeJavaLangPackage(final String className) {
        final String name = Strings.removeStart(className, "java.lang.");

        // Package names are lower case and java.lang declares no lower-case type, so a lower-case qualifier is a subpackage.
        return name.indexOf('.') > 0 && Character.isLowerCase(name.charAt(0)) ? className : name;
    }

    /**
     * Rejects a generated class name that shadows a {@code java.lang} type which the generated source references by its
     * simple name: a field type such as {@code String}, {@code Object} or {@code Integer} (emitted without its
     * {@code java.lang.} prefix), or the {@code String} constants of the property-name interface. A table named
     * {@code string} would otherwise generate {@code public class String { private String name; }}, whose fields silently
     * take the type of the entity itself.
     *
     * @param className the generated class name
     * @param fieldNames the generated field names
     * @param fieldTypes the generated field types, in the same order as {@code fieldNames}
     * @param generatePropNameTable whether the nested property-name interface {@link #X} is generated
     * @throws IllegalArgumentException if the class name shadows a {@code java.lang} type referenced by the generated source
     */
    private static void checkGeneratedClassNameShadowsJavaLangType(final String className, final List<String> fieldNames, final List<String> fieldTypes,
            final boolean generatePropNameTable) throws IllegalArgumentException {
        if (!isPublicJavaLangType(className)) {
            return;
        }

        final String suggestion = ". Configure EntityCodeConfig.className with a different name";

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
     * text block initializer spans lines counts as one line. Each field must be static or final with an initializer. Annotations,
     * braces, or unrecognized source retain the existing constructor annotation.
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
        for (final String codeLine : getSourceCodeLines(collapseTextBlocks(source), false)) {
            final String line = stripJavaComments(codeLine).trim();

            if (line.isEmpty()) {
                continue;
            }

            // This is intentionally narrower than Java syntax: uncertain source must not cause a
            // constructor required by @Builder (for example an annotated field) to be removed.
            if (!line.endsWith(";") || line.indexOf('@') >= 0 || line.indexOf('{') >= 0 || line.indexOf('}') >= 0) {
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

                if (Strings.isEmpty(type)) {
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

        if (declaration.charAt(typeNameEnd) == '.') {
            return true; // Explicit generic method invocation: Type.<A, B>method().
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

                while (i < len && Character.isWhitespace(declaration.charAt(i))) {
                    i++;
                }

                return i + 1 < len && declaration.charAt(i) == ':' && declaration.charAt(i + 1) == ':';
            }
        }

        return false;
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
     * {@code int a[]} to {@code int a}.
     *
     * @param declarator the declarator to strip
     * @return the declarator without trailing {@code []} pairs
     */
    private static String stripTrailingArrayBrackets(final String declarator) {
        String result = declarator.trim();

        while (result.endsWith("]")) {
            final int openBracket = result.lastIndexOf('[');

            if (openBracket < 0 || Strings.isNotEmpty(result.substring(openBracket + 1, result.length() - 1).trim())) {
                break;
            }

            result = result.substring(0, openBracket).trim();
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
                final String normalizedRequestedColumnName = Strings.toCamelCase(requestedColumnName);

                for (final String actualColumnName : actualColumnNames) {
                    if (normalizedRequestedColumnName.equalsIgnoreCase(Strings.toCamelCase(actualColumnName))) {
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
     * @param className the generated class name
     * @param lines the lines of the generated source, after unused imports have been pruned
     * @param generatePropNameTable whether the nested property-name interface {@link #X} is generated
     * @throws IllegalArgumentException if the class name collides with an imported type or the nested interface
     */
    private static void checkGeneratedClassNameCollision(final String className, final String[] lines, final boolean generatePropNameTable)
            throws IllegalArgumentException {
        final String suggestion = ". Configure EntityCodeConfig.className with a different name";

        for (final String line : lines) {
            final String trimmedLine = line.trim();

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
     * Derives the default class name for a generated entity from an entity or table name: the unqualified
     * identifier is converted to camelCase and capitalized. Names that are not valid qualified SQL identifiers
     * (for example descriptive names used in query-based generation) are converted as-is.
     *
     * @param entityName the entity or table name
     * @return the derived class name
     */
    private static String deriveClassName(final String entityName) {
        String simpleEntityName = entityName;

        try {
            final String[] parts = JdbcUtil.splitQualifiedSqlIdentifier(entityName, cs.entityName);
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
         * @param fieldType generated Java field type, or {@code null} to use the field-type converter
         */
        public record FieldMapping(String columnName, String fieldName, Class<?> fieldType) {
            /**
             * Rejects a mapping that can never select a column, so the mistake surfaces at the
             * construction site instead of as a deep {@code NullPointerException} while the mapping
             * table is being built.
             *
             * @throws IllegalArgumentException if {@code columnName} is {@code null} or blank
             */
            public FieldMapping(final String columnName, final String fieldName, final Class<?> fieldType) {
                N.checkArgNotBlank(columnName, cs.columnName);
                this.columnName = columnName;
                this.fieldName = fieldName;
                this.fieldType = fieldType;
            }
        }

        /**
         * The source directory where the generated entity class file will be saved.
         * If specified, the generated class will be written to this directory following the package structure.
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
         */
        private String className;

        /**
         * Function to convert database column names to Java field names.
         * First parameter is entity/table name (without surrounding whitespace or control characters), second is column name.
         * Default implementation converts column names to camelCase.
         * Example: (tableName, columnName) -> Strings.toCamelCase(columnName)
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
         */
        private List<FieldMapping> customFieldMappings;

        /**
         * List of field-type annotation arguments.
         * Each tuple contains: (field or database-column name, {@code @Type} annotation argument expression).
         * The second element is emitted verbatim as the argument to {@code @Type(...)}, so it must be
         * a valid annotation argument — {@code @Type} declares the type-name member as {@code String name()}
         * ({@code value()} is a deprecated alias), so use the explicit attribute form: e.g.,
         * {@code Tuple.of("tags", "name = \"List<String>\"")} produces {@code @Type(name = "List<String>")}.
         * Used to generate {@code @Type} annotations for fields whose database types
         * require explicit type mapping.
         * A {@code null} list supplies no annotations; {@code null} elements are rejected when generation starts.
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
         */
        private Collection<String> readOnlyFields;

        /**
         * Collection of field names or database-column names that should be annotated with {@code @NonUpdatable}.
         * Non-updatable fields can be inserted but cannot be updated. A field cannot be both read-only and non-updatable.
         */
        private Collection<String> nonUpdatableFields;

        /**
         * Collection of field names or database-column names that should be annotated with {@code @Id}.
         * These fields represent the primary key columns of the table.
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
         * assignment.
         *
         * <p>When no database fields are generated, {@code @AllArgsConstructor} is omitted only if the
         * additional body is blank or consists entirely of recognized static or initialized final fields
         * without annotations or other unrecognized content (comments don't count as such content; an initializer may be a
         * text block, whose content is ignored). Arbitrary
         * additional source retains the annotation.</p>
         *
         * <p>Imports are auto-added only for generic {@code java.util} types used by these fields
         * (e.g. {@code List}, {@code Map}); any other type (such as {@code java.time.LocalDate} or a
         * custom class) must be listed in {@link #classNamesToImport} or referenced by its fully
         * qualified name, otherwise the generated source will not compile. This also applies to annotations used only
         * in the additional body: for {@code @Id}, include {@code com.landawn.abacus.annotation.Id} in
         * {@code classNamesToImport}, even if that import appears in the default template.</p>
         */
        private String additionalClassBodySource;

        /**
         * List of fully qualified class names to add as import statements in the generated entity class.
         * Requested imports are retained when custom annotations are emitted fully qualified. A requested import of a
         * {@code Table}, {@code Column} or {@code Id} annotation of another built-in family (Abacus, {@code jakarta.persistence}
         * or {@code javax.persistence}) than the selected built-in annotation is removed, since the selected one is emitted by
         * the same simple name; use a fully qualified name in the additional body in that case. Do not request two imports
         * with the same simple name (for example both
         * {@code com.landawn.abacus.annotation.Table} and {@code jakarta.persistence.Table}): the generator does not
         * reconcile them, and the generated source would not compile.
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
