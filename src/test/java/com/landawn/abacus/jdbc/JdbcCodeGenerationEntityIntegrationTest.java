package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.util.EnumType;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.Tuple;

@Tag("integration")
class JdbcCodeGenerationEntityIntegrationTest extends JdbcCodeGenerationUtilTestSupport {

    // Built-in annotations are emitted by simple name, so their imports must win even over explicitly requested competitors,
    // whichever of the three built-in families is selected and requested (a requested javax.persistence import used to survive
    // an Abacus or Jakarta selection: "reference to Table is ambiguous").
    @ParameterizedTest
    @CsvSource({ "com.landawn.abacus.annotation, jakarta.persistence", "com.landawn.abacus.annotation, javax.persistence",
            "jakarta.persistence, com.landawn.abacus.annotation", "jakarta.persistence, javax.persistence", "javax.persistence, com.landawn.abacus.annotation",
            "javax.persistence, jakarta.persistence" })
    void selectedBuiltInAnnotationsTakePrecedenceOverRequestedImports(final String annotationPackage, final String competingPackage,
            @TempDir final Path directory) throws IOException, ClassNotFoundException {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .tableAnnotationClass(Class.forName(annotationPackage + ".Table").asSubclass(Annotation.class))
                .columnAnnotationClass(Class.forName(annotationPackage + ".Column").asSubclass(Annotation.class))
                .idAnnotationClass(Class.forName(annotationPackage + ".Id").asSubclass(Annotation.class))
                .idFields(java.util.Set.of("id"))
                .classNamesToImport(List.of(competingPackage + ".Table", competingPackage + ".Column", competingPackage + ".Id"))
                .additionalClassBodySource("@" + competingPackage + ".Table(name = \"nested\")\npublic static class Nested {\n@" + competingPackage + ".Id\n@"
                        + competingPackage + ".Column(name = \"nested_id\")\nprivate long nestedId;\n}")
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        for (final String annotation : List.of("Table", "Column", "Id")) {
            final String selectedImport = "import " + annotationPackage + "." + annotation + ";";
            assertTrue(code.contains(selectedImport), code);
            assertEquals(code.indexOf(selectedImport), code.lastIndexOf(selectedImport), code); // imported once
            assertFalse(code.contains("import " + competingPackage + "." + annotation + ";"), code);
        }
        final Path source = directory.resolve("OrderHistory.java");
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
    }

    // Custom annotations are emitted fully qualified, so requested defaults used in the additional body do not clash.
    @ParameterizedTest
    @ValueSource(strings = { "com.landawn.abacus.annotation", "jakarta.persistence" })
    void requestedDefaultAnnotationsSurviveCustomAnnotations(final String annotationPackage, @TempDir final Path directory) throws IOException {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .tableAnnotationClass(JdbcCodeGenerationEntityTest.CustomTable.class)
                .columnAnnotationClass(JdbcCodeGenerationEntityTest.CustomColumn.class)
                .idAnnotationClass(JdbcCodeGenerationEntityTest.CustomId.class)
                .idFields(java.util.Set.of("id"))
                .classNamesToImport(List.of(annotationPackage + ".Table", annotationPackage + ".Column", annotationPackage + ".Id"))
                .additionalClassBodySource(
                        "@Table(name = \"nested\")\npublic static class Nested {\n@Id\n@Column(name = \"nested_id\")\nprivate long nestedId;\n}")
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        for (final String annotation : List.of("Table", "Column", "Id")) {
            assertTrue(code.contains("import " + annotationPackage + "." + annotation + ";"), code);
        }
        final Path source = directory.resolve("OrderHistory.java");
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
    }

    // A selected built-in annotation keeps its simple-name import and removes the competing default import, even when
    // that default is listed in classNamesToImport: importing both would give two types with the same simple name.
    @Test
    void selectedBuiltInAnnotationsRemoveConflictingRequestedDefaultImports(@TempDir final Path directory) throws IOException {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .tableAnnotationClass(jakarta.persistence.Table.class)
                .columnAnnotationClass(jakarta.persistence.Column.class)
                .idAnnotationClass(jakarta.persistence.Id.class)
                .idFields(java.util.Set.of("id"))
                .classNamesToImport(List.of("com.landawn.abacus.annotation.Table", "com.landawn.abacus.annotation.Column", "com.landawn.abacus.annotation.Id"))
                .additionalClassBodySource(
                        "@Table(name = \"nested\")\npublic static class Nested {\n@Id\n@Column(name = \"nested_id\")\nprivate long nestedId;\n}")
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        for (final String annotation : List.of("Table", "Column", "Id")) {
            assertTrue(code.contains("import jakarta.persistence." + annotation + ";"), code);
            assertFalse(code.contains("import com.landawn.abacus.annotation." + annotation + ";"), code);
        }
        final Path source = directory.resolve("OrderHistory.java");
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
    }

    @Test
    void primaryKeyMetadataMatchesColumnNamesEvenWhenAnotherFieldHasTheKeyName() throws SQLException {
        try (Connection conn = java.sql.DriverManager.getConnection("jdbc:h2:mem:codegen_pk_mapping;DATABASE_TO_LOWER=TRUE", "sa", "");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE key_mapping (external_id INT, id INT PRIMARY KEY)");
            final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                    .fieldNameConverter((table, column) -> "external_id".equals(column) ? "id" : "keyValue")
                    .build();

            final String source = JdbcCodeGenerationUtil.generateEntityClass(conn, "key_mapping", config);
            assertTrue(source.contains("@Id\n    @Column(name = \"id\")\n    private int keyValue;"), source);
            assertFalse(source.contains("@Id\n    @Column(name = \"external_id\")"), source);

            config.setExcludedFields(List.of("keyValue"));
            final String withoutKey = JdbcCodeGenerationUtil.generateEntityClass(conn, "key_mapping", config);
            assertFalse(withoutKey.contains("@Id\n"), withoutKey);
            assertFalse(withoutKey.contains("import com.landawn.abacus.annotation.Id;"), withoutKey);

            // An explicit selector can still choose the Java field "id".
            config.setIdFields(List.of("id"));
            final String explicit = JdbcCodeGenerationUtil.generateEntityClass(conn, "key_mapping", config);
            assertTrue(explicit.contains("@Id\n    @Column(name = \"external_id\")"), explicit);
        }
    }

    @Test
    void projectedPrimaryKeysFollowPhysicalNamesAndKeepTheirAliases() throws SQLException {
        try (Connection conn = java.sql.DriverManager.getConnection("jdbc:h2:mem:codegen_key_aliases;DATABASE_TO_LOWER=TRUE", "sa", "");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE key_projection (id INT PRIMARY KEY, name VARCHAR(20), \"ID\" INT)");
            final String query = "SELECT name AS id, id AS person_key, \"ID\" AS other_case FROM key_projection";
            final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                    .customFieldMappings(List.of(new JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping("person_key", "storageId", null)))
                    .build();

            final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "key_projection", query, config);
            assertTrue(source.contains("@Id\n    @Column(name = \"person_key\")\n    private int storageId;"), source);
            assertTrue(source.contains("@Column(name = \"id\")\n    private String id;"), source);
            assertEquals(source.indexOf("@Id\n"), source.lastIndexOf("@Id\n"), source);

            // Neither the alias nor the physical column whose name differs only in case is the key.
            config.setExcludedFields(List.of("storageId"));
            final String excluded = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "key_projection", query, config);
            assertFalse(excluded.contains("@Id\n"), excluded);
        }
    }

    @Test
    void repeatedKeyProjectionsIdentifyEachPhysicalComponentOnce() throws SQLException {
        try (Connection conn = java.sql.DriverManager.getConnection("jdbc:h2:mem:codegen_key_duplicates;DATABASE_TO_LOWER=TRUE", "sa", "");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE simple_key (id INT PRIMARY KEY)");
            stmt.execute("CREATE TABLE composite_key (tenant INT, id INT, PRIMARY KEY (tenant, id))");
            final String simple = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "simple_key", "SELECT id, id AS person_key FROM simple_key");
            assertTrue(simple.contains("@Id\n    @Column(name = \"id\")"), simple);
            assertFalse(simple.contains("@Id\n    @Column(name = \"person_key\")"), simple);

            final String composite = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "composite_key",
                    "SELECT id, id AS person_key, tenant FROM composite_key");
            assertTrue(composite.contains("@Id\n    @Column(name = \"id\")"), composite);
            assertTrue(composite.contains("@Id\n    @Column(name = \"tenant\")"), composite);
            assertFalse(composite.contains("@Id\n    @Column(name = \"person_key\")"), composite);

            final String expression = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "simple_key", "SELECT 0 AS id, id AS person_key FROM simple_key");
            assertFalse(expression.contains("@Id\n    @Column(name = \"id\")"), expression);
            assertTrue(expression.contains("@Id\n    @Column(name = \"person_key\")"), expression);
        }
    }

    @Test
    void joinedColumnsFromOtherTablesOrSchemasDoNotAcquireTheEntityKey() throws SQLException {
        try (Connection conn = java.sql.DriverManager.getConnection("jdbc:h2:mem:codegen_join_keys;DATABASE_TO_LOWER=TRUE", "sa", "");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE people (id INT PRIMARY KEY, name VARCHAR(20))");
            stmt.execute("CREATE TABLE roles (id INT PRIMARY KEY, person_id INT)");
            stmt.execute("CREATE SCHEMA archive");
            stmt.execute("CREATE TABLE archive.people (id INT PRIMARY KEY)");

            final String joined = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "people",
                    "SELECT p.name, r.id FROM people p JOIN roles r ON p.id = r.person_id");
            assertFalse(joined.contains("@Id\n"), joined);

            final String qualified = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "public.people",
                    "SELECT a.id, p.id AS person_key FROM archive.people a JOIN public.people p ON p.id = a.id");
            assertTrue(qualified.contains("@Id\n    @Column(name = \"person_key\")"), qualified);
            assertFalse(qualified.contains("@Id\n    @Column(name = \"id\")"), qualified);
        }
    }

    @Test
    void explicitIdSelectionDisambiguatesRepeatedResultLabels() throws SQLException {
        try (Connection conn = java.sql.DriverManager.getConnection("jdbc:h2:mem:codegen_repeated_labels;DATABASE_TO_LOWER=TRUE", "sa", "");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE people (id INT PRIMARY KEY, role_id INT)");
            stmt.execute("CREATE TABLE roles (id INT PRIMARY KEY)");
            final var ordinal = new java.util.concurrent.atomic.AtomicInteger();
            final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                    .fieldNameConverter((table, label) -> ordinal.incrementAndGet() == 1 ? "personId" : "roleId")
                    .idFields(List.of("roleId"))
                    .build();
            final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "people",
                    "SELECT p.id, r.id FROM people p JOIN roles r ON p.role_id = r.id", config);
            assertTrue(source.contains("@Id\n    @Column(name = \"id\")\n    private int roleId;"), source);
            assertFalse(source.contains("@Id\n    @Column(name = \"id\")\n    private int personId;"), source);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "jdbc:h2:mem:projected_key_sources", "jdbc:hsqldb:mem:projected_key_sources" })
    void projectedKeysPreferCurrentSchemaAndIgnoreExpressionsWhenOriginsAreAvailable(final String url) throws SQLException {
        try (Connection conn = java.sql.DriverManager.getConnection(url + System.nanoTime(), "sa", "");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE people (id INT PRIMARY KEY, name VARCHAR(20))");
            stmt.execute(url.startsWith("jdbc:h2:") ? "CREATE SCHEMA archive" : "CREATE SCHEMA archive AUTHORIZATION DBA");
            stmt.execute("CREATE TABLE archive.people (id INT PRIMARY KEY)");

            final String sql = "SELECT a.id, p.id AS person_key FROM archive.people a JOIN people p ON a.id = p.id";
            final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "people", sql);
            assertTrue(source.contains("@Id\n    @Column(name = \"PERSON_KEY\")"), source);
            assertFalse(source.contains("@Id\n    @Column(name = \"ID\")"), source);

            // The current table is still the target even if the only projected key belongs to the other schema.
            final String foreign = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "people",
                    "SELECT a.id, p.name FROM archive.people a JOIN people p ON a.id = p.id");
            assertFalse(foreign.contains("@Id\n"), foreign);

            for (final String table : List.of("people", "public.people")) {
                final String expression = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, table, "SELECT 0 AS id, name FROM people");
                assertFalse(expression.contains("@Id\n"), expression);
            }
        }
    }

    @Test
    public void testGenerateEntityClassPrimaryKeysFollowIdentifierCaseRules() throws SQLException {
        try (Connection conn = java.sql.DriverManager.getConnection("jdbc:h2:mem:codegen_primary_key_case", "sa", "");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE case_fold_table (pk_code INT PRIMARY KEY, value_text VARCHAR(20))");
            stmt.execute("CREATE SCHEMA fold_schema");
            stmt.execute("CREATE TABLE fold_schema.case_fold_table (pk_code INT PRIMARY KEY, value_text VARCHAR(20))");
            stmt.execute("CREATE SCHEMA \"MixedSchema\"");
            stmt.execute("CREATE TABLE \"MixedSchema\".\"MixedTable\" (\"customKey\" INT PRIMARY KEY, value_text VARCHAR(20))");

            for (String tableName : List.of("case_fold_table", "fold_schema.case_fold_table")) {
                final String source = JdbcCodeGenerationUtil.generateEntityClass(conn, tableName);
                assertTrue(source.contains("    @Id\n"), source);
                assertTrue(source.contains("public class CaseFoldTable"), source);
                assertTrue(source.contains("    private int pkCode;"), source);
            }

            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(conn, "\"MixedSchema\".\"MixedTable\""));
            final String quotedSource = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "\"MixedSchema\".\"MixedTable\"",
                    "SELECT * FROM \"MixedSchema\".\"MixedTable\" WHERE 1 > 2");
            assertTrue(quotedSource.contains("    @Id\n"), quotedSource);
            assertTrue(quotedSource.contains("@Column(name = \"customKey\")"), quotedSource);
        }
    }

    // BUG FIX: @Table and the converters got the entity name with mixed surrounding Unicode whitespace and control characters
    // removed, but the primary-key lookup and the derived class name only trimmed it: with an em space before U+0001, the
    // lookup searched a table named U+0001 + "codegen_strip_users" (no @Id emitted) and the derived class name was invalid.
    @Test
    public void testPrimaryKeyLookupAndClassNameUseTheStrippedEntityName() throws SQLException {
        try (Connection conn = java.sql.DriverManager.getConnection("jdbc:h2:mem:codegen_primary_key_stripped_" + System.nanoTime(), "sa", "");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE codegen_strip_users (user_key INT PRIMARY KEY, note VARCHAR(20))");
            final String entityName = "\u2003\u0001codegen_strip_users\u0000 ";

            final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, entityName, "SELECT * FROM codegen_strip_users WHERE 1 > 2");

            assertTrue(source.contains("@Table(name = \"codegen_strip_users\")"), source);
            assertTrue(source.contains("public class CodegenStripUsers"), source);
            assertTrue(source.contains("    @Id\n    @Column(name = \"USER_KEY\")"), source);

            // With an explicit class name, the primary key is found as well.
            final String namedSource = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, entityName, "SELECT * FROM codegen_strip_users WHERE 1 > 2",
                    JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("StrippedUser").build());

            assertTrue(namedSource.contains("public class StrippedUser"), namedSource);
            assertTrue(namedSource.contains("    @Id\n    @Column(name = \"USER_KEY\")"), namedSource);
        }
    }

    // Caller-supplied SQL can still address exact table names; primary-key lookup must retain their case.
    @Test
    public void testGenerateEntityClassPrimaryKeysOfSpecialTableNameAreNotCaseFolded() throws SQLException {
        try (Connection conn = java.sql.DriverManager.getConnection("jdbc:h2:mem:codegen_primary_key_special_" + System.nanoTime(), "sa", "");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE \"order-history\" (order_key INT PRIMARY KEY, note VARCHAR(20))");

            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(conn, "order-history"));
            final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "order-history", "SELECT * FROM \"order-history\" WHERE 1 > 2");

            assertTrue(source.contains("public class OrderHistory"), source);
            assertTrue(source.contains("    @Id\n    @Column(name = \"ORDER_KEY\")"), source);

            // Folding is decided per part: the simple schema name is still folded (to SPECIAL_SCHEMA), the table name is not.
            stmt.execute("CREATE SCHEMA special_schema");
            stmt.execute("CREATE TABLE special_schema.\"order-history\" (other_key INT PRIMARY KEY, note VARCHAR(20))");

            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(conn, "special_schema.order-history"));
            final String qualifiedSource = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "special_schema.order-history",
                    "SELECT * FROM special_schema.\"order-history\" WHERE 1 > 2");

            assertTrue(qualifiedSource.contains("    @Id\n    @Column(name = \"OTHER_KEY\")"), qualifiedSource);
        }
    }

    @Test
    public void testGenerateEntityClassPrimaryKeysStayInCurrentSchema() throws SQLException {
        try (Connection conn = java.sql.DriverManager.getConnection("jdbc:h2:mem:codegen_primary_key_schema_" + System.nanoTime(), "sa", "");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE SCHEMA other_schema");
            stmt.execute("CREATE TABLE public.shared_table (local_key INT PRIMARY KEY, other_key INT)");
            stmt.execute("CREATE TABLE other_schema.shared_table (local_key INT, other_key INT PRIMARY KEY)");

            final String localSource = JdbcCodeGenerationUtil.generateEntityClass(conn, "shared_table");
            assertTrue(localSource.contains("    @Id\n    @Column(name = \"LOCAL_KEY\")"), localSource);
            assertFalse(localSource.contains("    @Id\n    @Column(name = \"OTHER_KEY\")"), localSource);

            final String qualifiedSource = JdbcCodeGenerationUtil.generateEntityClass(conn, "other_schema.shared_table");
            assertFalse(qualifiedSource.contains("    @Id\n    @Column(name = \"LOCAL_KEY\")"), qualifiedSource);
            assertTrue(qualifiedSource.contains("    @Id\n    @Column(name = \"OTHER_KEY\")"), qualifiedSource);

            conn.setSchema("OTHER_SCHEMA");
            final String switchedSource = JdbcCodeGenerationUtil.generateEntityClass(conn, "shared_table");
            assertFalse(switchedSource.contains("    @Id\n    @Column(name = \"LOCAL_KEY\")"), switchedSource);
            assertTrue(switchedSource.contains("    @Id\n    @Column(name = \"OTHER_KEY\")"), switchedSource);
        }
    }

    @Test
    public void testGenerateEntityClassPrimaryKeysFollowSchemaSearchPath() throws SQLException {
        try (Connection conn = java.sql.DriverManager.getConnection("jdbc:h2:mem:codegen_primary_key_search_path_" + System.nanoTime(), "sa", "");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE SCHEMA other_schema");
            stmt.execute("CREATE TABLE other_schema.path_table (other_key INT PRIMARY KEY, payload VARCHAR(20))");
            stmt.execute("SET SCHEMA_SEARCH_PATH PUBLIC, OTHER_SCHEMA");
            assertEquals("PUBLIC", conn.getSchema());

            final String source = JdbcCodeGenerationUtil.generateEntityClass(conn, "path_table");

            assertTrue(source.contains("    @Id\n    @Column(name = \"OTHER_KEY\")"), source);
            assertEquals("PUBLIC", conn.getSchema());
        }
    }

    // The table-name overloads accept surrounding whitespace (trimmed for the metadata query, the class name and the
    // primary-key lookup), but emitted it in @Table, which abacus-common's BeanInfo rejects ("must not start or end with any
    // whitespace"): the generated entity compiled, yet every use of it failed.
    @Test
    public void testGenerateEntityClass_TableNameWithSurroundingWhitespaceGivesUsableEntity(@TempDir final Path directory) throws Exception {
        try (Connection conn = java.sql.DriverManager.getConnection("jdbc:h2:mem:codegen_padded_table_" + System.nanoTime(), "sa", "");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE padded_table (padded_key INT PRIMARY KEY, note VARCHAR(20))");

            final String code = JdbcCodeGenerationUtil.generateEntityClass(conn, " padded_table ");
            assertTrue(code.contains("@Table(name = \"padded_table\")"), code);
            assertTrue(code.contains("    @Id\n    @Column(name = \"PADDED_KEY\")"), code);

            final String queryCode = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "\tpadded_table\n", "SELECT * FROM padded_table WHERE 1 > 2");
            assertTrue(queryCode.contains("@Table(name = \"padded_table\")"), queryCode);

            // Outer control characters are dropped as by the class name and primary-key lookup (String.trim()): stripping
            // whitespace alone kept a leading U+0001 in the @Table name.
            final String controlCode = JdbcCodeGenerationUtil.generateEntityClass(conn, "\u0001padded_table");
            assertTrue(controlCode.contains("@Table(name = \"padded_table\")"), controlCode);
            assertTrue(controlCode.contains("public class PaddedTable"), controlCode);
            assertTrue(controlCode.contains("    @Id\n    @Column(name = \"PADDED_KEY\")"), controlCode);
            final String controlQueryCode = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, " \u0001padded_table",
                    "SELECT * FROM padded_table WHERE 1 > 2");
            assertTrue(controlQueryCode.contains("@Table(name = \"padded_table\")"), controlQueryCode);

            final Path source = directory.resolve("PaddedTable.java");
            final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
            Files.writeString(source, code, StandardCharsets.UTF_8);
            final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                    "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
            assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);

            try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new java.net.URL[] { directory.toUri().toURL() }, getClass().getClassLoader())) {
                final Class<?> entityClass = loader.loadClass("PaddedTable");
                assertEquals("padded_table", com.landawn.abacus.parser.ParserUtil.getBeanInfo(entityClass).tableName.orElseThrow());
            }
        }
    }

    // A requested import that equals a default import was skipped as a duplicate, and the default import was then pruned
    // as unused (the scans only recognize annotation lines), so a body using the type did not compile.
    @Test
    public void testGenerateEntityClass_RequestedDefaultImportIsNotPrunedAsUnused(@TempDir final Path directory) throws IOException {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .classNamesToImport(List.of("com.landawn.abacus.util.NamingPolicy", "com.landawn.abacus.annotation.ReadOnly"))
                .additionalClassBodySource("    private NamingPolicy namingPolicy = NamingPolicy.CAMEL_CASE;\n    @Deprecated @ReadOnly private String note;")
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("import com.landawn.abacus.util.NamingPolicy;\n"), code);
        assertTrue(code.contains("import com.landawn.abacus.annotation.ReadOnly;\n"), code);

        final Path source = directory.resolve("OrderHistory.java");
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
    }

    // The same holds for the imports pruned up front: Id when no generated field gets @Id (here the key column is excluded and
    // re-declared in the body), and Builder/Accessors when the class-level annotations are disabled (here used by a nested class).
    @Test
    public void testGenerateEntityClass_RequestedIdAndLombokImportsAreNotPrunedAsUnused(@TempDir final Path directory) throws IOException {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .excludedFields(List.of("id"))
                .classNamesToImport(List.of("com.landawn.abacus.annotation.Id", "lombok.Builder", "lombok.experimental.Accessors"))
                .additionalClassBodySource(String.join("\n", //
                        "    @Id", //
                        "    @Column(name = \"id\")", //
                        "    private long id;", //
                        "    @Builder", //
                        "    @Accessors(fluent = true)", //
                        "    public static class Item {", //
                        "        private String name;", //
                        "    }"))
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("import com.landawn.abacus.annotation.Id;\n"), code);
        assertTrue(code.contains("import lombok.Builder;\n"), code);
        assertTrue(code.contains("import lombok.experimental.Accessors;\n"), code);
        // The disabled class-level annotations are still left out.
        assertFalse(code.contains("\n@Builder\n"), code);
        assertFalse(code.contains("\n@Accessors(chain = true)\n"), code);

        final Path source = directory.resolve("OrderHistory.java");
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
    }

    // BUG FIX: the java.util auto-import only looked at the raw type before the first '<'. A nested parameterized
    // type (List in Map<String, List<String>>) was never imported; Map.Entry<K, V> imported java.util.Map.Entry, which
    // leaves the qualifier Map unresolved; and Optional<String> was auto-imported from java.util even when
    // classNamesToImport already imports another Optional. Each generated class must compile.
    @Test
    public void testGenerateEntityClass_AdditionalGenericFieldImportsCompile(@TempDir final Path directory) throws IOException {
        final Path source = directory.resolve("OrderHistory.java");
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();

        final List<JdbcCodeGenerationUtil.EntityCodeConfig> configs = List.of(
                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .className("OrderHistory")
                        .additionalClassBodySource("private Map<String, List<String>> index;")
                        .build(),
                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .className("OrderHistory")
                        .additionalClassBodySource("private Map.Entry<String, Integer> entry;")
                        .build(),
                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .className("OrderHistory")
                        .classNamesToImport(List.of("com.landawn.abacus.util.u.Optional"))
                        .additionalClassBodySource("private Optional<String> maybe = Optional.of(\"x\");")
                        .build());

        for (final JdbcCodeGenerationUtil.EntityCodeConfig config : configs) {
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
            Files.writeString(source, code, StandardCharsets.UTF_8);
            diagnostics.reset();
            final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                    "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
            assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
        }
    }

    // Arrays, wildcards/bounds, whitespace before '<', fully qualified generic types and an explicitly imported
    // java.util type: every parameterized java.util simple name is imported exactly once, and nothing else.
    @Test
    public void testGenerateEntityClass_AdditionalGenericFieldImportsEdgeCasesCompile(@TempDir final Path directory) throws IOException {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .classNamesToImport(List.of("java.util.Queue"))
                .additionalClassBodySource(String.join("\n", //
                        "    private Set<String>[] sets;", //
                        "    private Map<String, ? extends Deque<Integer>> bounded;", //
                        "    private TreeMap <String, Comparable<String>> spaced;", //
                        "    private java.util.List<NavigableSet<Long>> qualified;", //
                        "    private java.util.Map.Entry<String, Integer> qualifiedEntry;", //
                        "    private Queue<String> explicitlyImported;"))
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        for (final String simpleName : List.of("Set", "Map", "Deque", "TreeMap", "NavigableSet", "Queue")) {
            assertEquals(1, code.split("import java\\.util\\." + simpleName + ";", -1).length - 1, () -> simpleName + " import count:\n" + code);
        }

        assertFalse(code.contains("import java.util.List;"), code);
        assertFalse(code.contains("import java.util.Comparable;"), code);
        assertFalse(code.contains("import java.util.java;"), code);

        final Path source = directory.resolve("OrderHistory.java");
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
    }

    // BUG FIX: the NonUpdatable import was dropped up front whenever no configured non-updatable field matched a
    // column, so an additionalClassBodySource using @NonUpdatable did not compile. It is now pruned only by the final
    // scan of the emitted lines, like the other annotation imports.
    @Test
    public void testGenerateEntityClass_AdditionalBodyNonUpdatableKeepsImport(@TempDir final Path directory) throws IOException {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .additionalClassBodySource("    @NonUpdatable\n    private String note;")
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        final Path source = directory.resolve("OrderHistory.java");
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        Files.writeString(source, code, StandardCharsets.UTF_8);

        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
        assertFalse(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, null).contains("NonUpdatable"));
    }

    // Members of a nested type body (and block-commented declarations) were recognized as fields of the generated class,
    // so copy() assigned copy.street = this.street and the source did not compile. A nested body's generic fields still get
    // their java.util imports.
    @Test
    public void testGenerateEntityClass_CopyMethodSkipsMembersOfNestedBodies(@TempDir final Path directory) throws IOException {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateCopyMethod(true)
                .additionalClassBodySource(String.join("\n", //
                        "    private Address address;", //
                        "    /*", //
                        "    private String legacyNote;", //
                        "    */", //
                        "    @lombok.Data", //
                        "    public static class Address {", //
                        "        private String street;", //
                        "        private List<String> lines;", //
                        "    }"))
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("copy.address = this.address;"), code);
        assertFalse(code.contains("copy.street"), code);
        assertFalse(code.contains("copy.lines"), code);
        assertFalse(code.contains("copy.legacyNote"), code);
        assertTrue(code.contains("import java.util.List;"), code);

        final Path source = directory.resolve("OrderHistory.java");
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
    }

    // Edge cases of the top-level detection: braces in char/string literals, an escaped quote and "//" inside a string, braces
    // of an annotation and an array initializer closed on their line, a text block holding braces, an escaped """ and a
    // field-like line, an anonymous class body spanning lines, and CRLF line ends.
    @Test
    public void testGenerateEntityClass_CopyMethodTopLevelDetectionHandlesLiteralsAndCrlf(@TempDir final Path directory) throws IOException {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateCopyMethod(true)
                .additionalClassBodySource(String.join("\r\n", //
                        "    private char open = '{';", //
                        "    @Deprecated List<", //
                        "        String> tags;", //
                        "    private int", //
                        "        first, second;", //
                        "    String extra;", //
                        "    private static int shared;", //
                        "    private final String fixed = \"same\";", //
                        "    private String close = \"}\\\" // {\";", //
                        "    @SuppressWarnings({ \"unused\", \"rawtypes\" })", //
                        "    private int[] codes = { 1, 2 };", //
                        "    private Runnable task = new Runnable() {", //
                        "        private int runs;", //
                        "        public void run() { runs++; }", //
                        "    };", //
                        "    private String sql = \"\"\"", //
                        "        } \\\"\"\" {", //
                        "        private String fake;", //
                        "        \"\"\";", //
                        "    private String note;"))
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        for (final String field : List.of("open", "close", "codes", "note", "tags", "first", "second", "extra", "task", "sql")) {
            assertTrue(code.contains("copy." + field + " = this." + field + ";"), code);
        }

        assertTrue(code.contains("import java.util.List;"), code);
        assertFalse(code.contains("copy.shared"), code);
        assertFalse(code.contains("copy.fixed"), code);
        assertFalse(code.contains("copy.runs"), code);
        assertFalse(code.contains("copy.fake"), code);

        final Path source = directory.resolve("OrderHistory.java");
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
    }

    // A declaration after the ';' ending a text block's statement on the closing line gets its java.util import and copy()
    // assignment, also when that statement ends further out than the line begins (an array initializer, an anonymous class
    // method or a lambda body closed on the line): only a ';' at the line's starting brace depth was taken, so Map, Set and
    // Deque were not imported and the source did not compile.
    @Test
    public void testGenerateEntityClass_DeclarationsAfterTextBlockStatementsCompile(@TempDir final Path directory) throws IOException {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateCopyMethod(true)
                .additionalClassBodySource(String.join("\n", //
                        "    private String sql = \"\"\"", //
                        "        SELECT 1", //
                        "        \"\"\"; private List<String> tags;", //
                        "    private static final String[] QUERIES = { \"\"\"", //
                        "        SELECT 2", //
                        "        \"\"\" }; private Map<String, Integer> counts;", //
                        "    private final Runnable task = new Runnable() {", //
                        "        public void run() { String s = \"\"\"", //
                        "            x", //
                        "            \"\"\"; s.length(); } }; private Set<String> names;", //
                        "    private final Runnable lambda = () -> { String s = \"\"\"", //
                        "            y", //
                        "            \"\"\"; }; private Deque<String> queue;"))
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        for (final String type : List.of("List", "Map", "Set", "Deque")) {
            assertTrue(code.contains("import java.util." + type + ";"), code);
        }

        for (final String field : List.of("tags", "counts", "names", "queue")) {
            assertTrue(code.contains("copy." + field + " = this." + field + ";"), code);
        }

        assertFalse(code.contains("copy.s "), code);

        final Path source = directory.resolve("OrderHistory.java");
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
    }

    // A '\r' alone ends a line, as in Java source: a declaration after a line comment is recognized (import, copy()).
    @Test
    public void testGenerateEntityClass_CarriageReturnLineEndsCompile(@TempDir final Path directory) throws IOException {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateCopyMethod(true)
                .additionalClassBodySource(String.join("\r", //
                        "    // tags", //
                        "    private List<String> tags;", //
                        "    private String sql = \"\"\"", //
                        "        SELECT 1", //
                        "        \"\"\"; private Map<String, Integer> counts;"))
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("import java.util.List;"), code);
        assertTrue(code.contains("import java.util.Map;"), code);

        for (final String field : List.of("tags", "counts")) {
            assertTrue(code.contains("copy." + field + " = this." + field + ";"), code);
        }

        final Path source = directory.resolve("OrderHistory.java");
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
    }

    // Block comments inside additional field declarations are ignored by the recognition: the declarations used to be
    // rejected, or copy() assigned a final field and a declarator inside a comment, so the source did not compile.
    @Test
    public void testGenerateEntityClass_BlockCommentsInAdditionalFieldDeclarationsCompile(@TempDir final Path directory) throws IOException {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateCopyMethod(true)
                .additionalClassBodySource(String.join("\n", //
                        "    private int count /* items */;", //
                        "    private /* constant */ final String label = \"/* kept */\";", //
                        "    private int width = 1 /*, ghost = 2 */, height = 3;", //
                        "    private int first; /* note */ private List<String> tags;"))
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        for (final String field : List.of("count", "width", "height", "first", "tags")) {
            assertTrue(code.contains("copy." + field + " = this." + field + ";"), code);
        }

        final Path source = directory.resolve("OrderHistory.java");
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
    }

    @Test
    public void testGeneratedClassCompilesWhenEveryColumnIsExcluded(@TempDir final Path directory) throws IOException {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .excludedFields(List.of("id", "created_at", "status"))
                .generateBuilder(true)
                .generateCopyMethod(true)
                .build();
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        // Compile the matrix together so javac and Lombok only need to start once.
        final List<String> args = new java.util.ArrayList<>(List.of("-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString()));
        int index = 0;

        for (final String additionalFields : List.of("", "private static final long version = 1L;", "private final String note = \"fixed\";",
                "private String note;", "String note;", "@Deprecated private String note;", "@lombok.Builder.Default private final String note = \"fixed\";",
                "@lombok.Builder.Default\nprivate final String note = \"fixed\";", "private String\n    note;",
                "private static int first; private final String note = \"fixed\", other = \"second\"; // recognized fields",
                // Block comments (a trailing one, a javadoc comment, one spanning lines) kept @AllArgsConstructor next to
                // @NoArgsConstructor: "constructor EmptyEntity() is already defined".
                "private static final long version = 1L; /* note */", "/** The version. */\nprivate static final long version = 1L;",
                "/*\n * header\n */ private static final long version = 1L;", "/* note */ private String note;",
                // So did a constant initialized by a text block, whose opening line does not end with ';'.
                "private static final String SQL = \"\"\"\n    SELECT * FROM t WHERE x = '{' -- @y\n    \"\"\";",
                "private final String note = \"\"\"\r\n    fixed\r\n    \"\"\"; private static final long version = 1L;",
                "private static final String SQL = \"\"\"\n    SELECT 1\n    \"\"\"; private String note;",
                // So did a constant whose string or character literal holds an '@' or a brace, taken for an annotation or
                // a body.
                "public static final String ADMIN = \"admin@example.com\";", "public static final String TEMPLATE = \"{}\";",
                "private static final String OPEN = \"{\", QUOTED = \"\\\"@{\"; private static final char AT = '@', CLOSE = '}';",
                // None of these top-level members contributes an argument to the Lombok constructor.
                "private static final String[] NAMES = { \"a\" };", "@Deprecated private static final int N = 1;",
                "private static final Runnable R = () -> { };", "public static class Nested { int n; } public int helper() { return 1; }",
                "public native int count();", "@interface Default {} @Default private final String name = \"x\";",
                "static class Builder { @interface Default {} } @Builder.Default private final String name = \"x\";", "private String $state;",
                "@Deprecated final String fixed = \"x\";", "private static final String S = \"\"\"\n    x\n    \"\"\"\n    .strip();",
                // A mutable instance field still needs a constructor argument.
                "private static final String ADMIN = \"admin@example.com\"; @Deprecated private String note;",
                "private final String[] names = { \"a\" }; private String note;")) {
            config.setClassName("EmptyEntity" + index++);
            config.setAdditionalClassBodySource(additionalFields);
            final Path source = directory.resolve(config.getClassName() + ".java");
            Files.writeString(source, JdbcCodeGenerationUtil.generateEntityClass("empty_entity", resultSet, config), StandardCharsets.UTF_8);
            args.add(source.toString());
        }

        final int exitCode = TestJavaCompiler.run(diagnostics, args.toArray(String[]::new));
        assertEquals(0, exitCode, diagnostics.toString(StandardCharsets.UTF_8));
    }

    @Test
    void generatedCopyIncludesSupplementaryIdentifiersAndFieldsWithAnnotatedTypes(@TempDir final Path directory) throws Exception {
        final String first = Character.toString(0x10400);
        final String second = "tag" + first;
        final String third = first + "count";
        final String body = """
                @java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE)
                @interface Flag { boolean value(); }
                @java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE)
                @interface Text { String value(); }
                private java.util.Map<@Flag(1 < 2) String, Integer> one = null, two = null;
                java.util.Map<@Flag(2 > 1) String, Integer> three;
                Map . @Text("Set<") Entry<String, Integer> pair;
                String names @Text(")") [] = {};
                private int %s, %s;
                int %s;
                """.formatted(first, second, third);
        final var config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("AnnotatedFields")
                .packageName("com.landawn.abacus.jdbc")
                .excludedFields(List.of("id", "created_at", "status"))
                .additionalClassBodySource(body)
                .generateBuilder(true)
                .generateCopyMethod(true)
                .build();
        final String source = JdbcCodeGenerationUtil.generateEntityClass("empty_entity", resultSet, config);
        assertTrue(source.contains("import java.util.Map;"));
        assertFalse(source.contains("import java.util.Set;"));
        final Class<?> type = compileAndLoad(directory, config.getClassName(), source);
        final Object original = type.getConstructor().newInstance();

        for (final String name : List.of(first, second, third, "one", "two", "three", "names", "pair")) {
            final var field = type.getDeclaredField(name);
            field.setAccessible(true);
            final Object value = switch (name) {
                case "names" -> new String[] { "abc" };
                case "pair" -> java.util.Map.entry("x", 1);
                case "one", "two", "three" -> java.util.Map.of("x", 1);
                default -> 42;
            };
            field.set(original, value);
            assertEquals(value, field.get(type.getMethod("copy").invoke(original)), name);
        }
    }

    @Test
    void importedBuilderDefaultSuppliesAnArgumentWhenAllColumnsAreExcluded(@TempDir final Path directory) throws Exception {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("DefaultName")
                .packageName("com.landawn.abacus.jdbc")
                .excludedFields(List.of("id", "created_at", "status"))
                .classNamesToImport(List.of("lombok.Builder.Default"))
                .additionalClassBodySource("@Default private final String name = \"original\";")
                .generateBuilder(true)
                .build();
        final String source = JdbcCodeGenerationUtil.generateEntityClass("empty_entity", resultSet, config);
        compileAndLoad(directory, "DefaultName", source);
        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new java.net.URL[] { directory.toUri().toURL() }, getClass().getClassLoader())) {
            final Class<?> entity = loader.loadClass("com.landawn.abacus.jdbc.DefaultName");
            final Object builder = entity.getMethod("builder").invoke(null);
            final var build = builder.getClass().getMethod("build");
            final var getName = entity.getMethod("getName");
            assertEquals("original", getName.invoke(build.invoke(builder)));
            builder.getClass().getMethod("name", String.class).invoke(builder, "changed");
            assertEquals("changed", getName.invoke(build.invoke(builder)));
        }
    }

    // Types sharing the simple names of the built-in types the generator emits. Requested through classNamesToImport, they
    // own the simple name; the generator's own uses of the built-in types are then emitted fully qualified.
    static final class SameSimpleNames {
        public @interface ReadOnly {
        }

        public @interface NonUpdatable {
        }

        public @interface Type {
        }

        public @interface JsonXmlConfig {
        }

        public @interface Table {
        }

        public @interface Column {
        }

        public @interface Id {
        }

        public enum NamingPolicy {
            OTHER
        }

        public enum EnumType {
            OTHER
        }

        public static final class Data {
        }

        public static final class Accessors {
        }

        static String importOf(final String simpleName) {
            return SameSimpleNames.class.getCanonicalName() + "." + simpleName;
        }
    }

    private static Class<?> compileAndLoad(final Path directory, final String className, final String code) throws IOException, ClassNotFoundException {
        final Path source = directory.resolve(className + ".java");
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);

        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new java.net.URL[] { directory.toUri().toURL() },
                JdbcCodeGenerationEntityIntegrationTest.class.getClassLoader())) {
            final Class<?> cls = loader.loadClass("com.landawn.abacus.jdbc." + className);
            // Resolve the builder return type as well, so copy() can be looked up after closing the loader.
            cls.getDeclaredMethods();
            for (final java.lang.reflect.Field field : cls.getDeclaredFields()) {
                field.getAnnotations();
            }
            cls.getAnnotations();
            return cls;
        }
    }

    // BUG FIX: a requested import of another type with the simple name of ReadOnly/NonUpdatable/Type/JsonXmlConfig/NamingPolicy/
    // EnumType dropped the built-in import, but the generator still emitted its own uses by simple name, which then resolved
    // to the requested type: a read-only field silently got the requested @ReadOnly instead of Abacus's, and
    // "namingPolicy = NamingPolicy.SNAKE_CASE" did not compile. They are now emitted fully qualified.
    @Test
    void generatorUsesOfBuiltInTypesAreQualifiedWhenARequestedImportHasTheirSimpleName(@TempDir final Path directory) throws Exception {
        final List<String> simpleNames = List.of("ReadOnly", "NonUpdatable", "Type", "JsonXmlConfig", "NamingPolicy", "EnumType");
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .packageName("com.landawn.abacus.jdbc")
                .className("SameSimpleNameEntity")
                .readOnlyFields(List.of("status"))
                .nonUpdatableFields(List.of("createdAt"))
                .fieldTypeAnnotationArguments(List.of(com.landawn.abacus.util.Tuple.of("id", "\"long\"")))
                .jsonXmlConfig(JdbcCodeGenerationUtil.EntityCodeConfig.JsonXmlConfig.builder()
                        .namingPolicy(com.landawn.abacus.util.NamingPolicy.SNAKE_CASE)
                        .enumerated(com.landawn.abacus.util.EnumType.NAME)
                        .build())
                .classNamesToImport(simpleNames.stream().map(SameSimpleNames::importOf).toList())
                // The body's simple names mean the requested types.
                .additionalClassBodySource("@ReadOnly @NonUpdatable @Type @JsonXmlConfig private String extra;\n"
                        + "private NamingPolicy policy = NamingPolicy.OTHER;\nprivate EnumType kind = EnumType.OTHER;")
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("@com.landawn.abacus.annotation.JsonXmlConfig(namingPolicy = com.landawn.abacus.util.NamingPolicy.SNAKE_CASE, "
                + "enumerated = com.landawn.abacus.util.EnumType.NAME)\n"), code);
        assertTrue(code.contains("    @com.landawn.abacus.annotation.Type(\"long\")\n    private Object id;"), code);
        assertTrue(code.contains("    @com.landawn.abacus.annotation.NonUpdatable\n    @Column(name = \"created_at\")"), code);
        assertTrue(code.contains("    @com.landawn.abacus.annotation.ReadOnly\n    @Column(name = \"status\")"), code);

        for (final String simpleName : simpleNames) {
            assertTrue(code.contains("import " + SameSimpleNames.importOf(simpleName) + ";"), code);
            assertFalse(code.contains("import com.landawn.abacus.annotation." + simpleName + ";"), code);
            assertFalse(code.contains("import com.landawn.abacus.util." + simpleName + ";"), code);
        }

        final Class<?> entityClass = compileAndLoad(directory, "SameSimpleNameEntity", code);
        assertTrue(entityClass.getDeclaredField("status").isAnnotationPresent(com.landawn.abacus.annotation.ReadOnly.class));
        assertTrue(entityClass.getDeclaredField("createdAt").isAnnotationPresent(com.landawn.abacus.annotation.NonUpdatable.class));
        assertEquals("long", entityClass.getDeclaredField("id").getAnnotation(com.landawn.abacus.annotation.Type.class).value());
        final com.landawn.abacus.annotation.JsonXmlConfig jsonXmlConfig = entityClass.getAnnotation(com.landawn.abacus.annotation.JsonXmlConfig.class);
        assertEquals(com.landawn.abacus.util.NamingPolicy.SNAKE_CASE, jsonXmlConfig.namingPolicy());
        assertEquals(com.landawn.abacus.util.EnumType.NAME, jsonXmlConfig.enumerated());
        assertEquals(SameSimpleNames.NamingPolicy.class, entityClass.getDeclaredField("policy").getType());
        assertEquals(SameSimpleNames.EnumType.class, entityClass.getDeclaredField("kind").getType());
    }

    // The reported case: jakarta.persistence.EnumType requested (for the body) next to jsonXmlConfig.enumerated did not compile.
    @Test
    void jsonXmlConfigEnumeratedCompilesNextToRequestedJakartaEnumType(@TempDir final Path directory) throws Exception {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .packageName("com.landawn.abacus.jdbc")
                .className("JakartaEnumTypeEntity")
                .jsonXmlConfig(JdbcCodeGenerationUtil.EntityCodeConfig.JsonXmlConfig.builder().enumerated(com.landawn.abacus.util.EnumType.ORDINAL).build())
                .classNamesToImport(List.of("jakarta.persistence.EnumType"))
                .additionalClassBodySource("private EnumType kind = EnumType.STRING;")
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("@JsonXmlConfig(enumerated = com.landawn.abacus.util.EnumType.ORDINAL)"), code);
        assertTrue(code.contains("import com.landawn.abacus.annotation.JsonXmlConfig;"), code);

        final Class<?> entityClass = compileAndLoad(directory, "JakartaEnumTypeEntity", code);
        assertEquals(com.landawn.abacus.util.EnumType.ORDINAL, entityClass.getAnnotation(com.landawn.abacus.annotation.JsonXmlConfig.class).enumerated());
        assertEquals(jakarta.persistence.EnumType.class, entityClass.getDeclaredField("kind").getType());
    }

    // BUG FIX: a selected built-in Table/Column/Id annotation kept its import next to a requested import of another type of
    // that simple name (for example org.hibernate.annotations.Table) from outside the built-in families: two single-type
    // imports of one simple name did not compile. The selected annotation is now emitted fully qualified.
    @ParameterizedTest
    @ValueSource(strings = { "com.landawn.abacus.annotation", "jakarta.persistence", "javax.persistence" })
    void selectedBuiltInAnnotationsAreQualifiedWhenARequestedImportFromElsewhereHasTheirSimpleName(final String annotationPackage,
            @TempDir final Path directory) throws Exception {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .packageName("com.landawn.abacus.jdbc")
                .className("SameSimpleNameTableEntity")
                .tableAnnotationClass(Class.forName(annotationPackage + ".Table").asSubclass(Annotation.class))
                .columnAnnotationClass(Class.forName(annotationPackage + ".Column").asSubclass(Annotation.class))
                .idAnnotationClass(Class.forName(annotationPackage + ".Id").asSubclass(Annotation.class))
                .idFields(java.util.Set.of("id"))
                .classNamesToImport(List.of(SameSimpleNames.importOf("Table"), SameSimpleNames.importOf("Column"), SameSimpleNames.importOf("Id")))
                .additionalClassBodySource("@Table\npublic static class Nested {\n@Id\n@Column\nprivate long nestedId;\n}")
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("@" + annotationPackage + ".Table(name = \"order_history\")\npublic class SameSimpleNameTableEntity"), code);
        assertTrue(code.contains("    @" + annotationPackage + ".Id\n    @" + annotationPackage + ".Column(name = \"id\")"), code);

        for (final String simpleName : List.of("Table", "Column", "Id")) {
            assertTrue(code.contains("import " + SameSimpleNames.importOf(simpleName) + ";"), code);

            for (final String builtInPackage : List.of("com.landawn.abacus.annotation", "jakarta.persistence", "javax.persistence")) {
                assertFalse(code.contains("import " + builtInPackage + "." + simpleName + ";"), code);
            }
        }

        final Class<?> entityClass = compileAndLoad(directory, "SameSimpleNameTableEntity", code);
        assertTrue(entityClass.isAnnotationPresent(Class.forName(annotationPackage + ".Table").asSubclass(Annotation.class)));
        assertTrue(entityClass.getDeclaredField("id").isAnnotationPresent(Class.forName(annotationPackage + ".Id").asSubclass(Annotation.class)));
        assertTrue(entityClass.getDeclaredField("status").isAnnotationPresent(Class.forName(annotationPackage + ".Column").asSubclass(Annotation.class)));
    }

    // BUG FIX (reported case): generateBuilder(true) with java.util.Locale.Builder in classNamesToImport emitted both
    // `import java.util.Locale.Builder;` and `import lombok.Builder;`, which javac rejects as ambiguous. @lombok.Builder is now
    // emitted fully qualified: the entity compiles, Lombok still generates its builder, and the body's Builder field keeps
    // the requested type.
    @Test
    void lombokBuilderCompilesNextToRequestedLocaleBuilder(@TempDir final Path directory) throws Exception {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .packageName("com.landawn.abacus.jdbc")
                .className("LocaleBuilderEntity")
                .generateBuilder(true)
                .classNamesToImport(List.of("java.util.Locale.Builder"))
                .additionalClassBodySource("private Builder localeBuilder;")
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("\n@lombok.Builder\n"), code);
        assertFalse(code.contains("import lombok.Builder;"), code);
        assertTrue(code.contains("import java.util.Locale.Builder;"), code);

        final Class<?> entityClass = compileAndLoad(directory, "LocaleBuilderEntity", code);
        assertEquals(java.util.Locale.Builder.class, entityClass.getDeclaredField("localeBuilder").getType());
        // Lombok generated the builder (checked by its class file: compileAndLoad closes its loader, so it can't be reflected on).
        assertTrue(Files.exists(directory.resolve("com/landawn/abacus/jdbc/LocaleBuilderEntity$LocaleBuilderEntityBuilder.class")), "Lombok builder generated");
    }

    // The fully qualified @lombok.experimental.Accessors(chain = true) emitted next to a requested Accessors type compiles,
    // and Lombok still generates chained setters; the body's Accessors field keeps the requested type.
    @Test
    void qualifiedLombokAccessorsCompilesNextToRequestedAccessorsType(@TempDir final Path directory) throws Exception {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .packageName("com.landawn.abacus.jdbc")
                .className("SameNameAccessorsEntity")
                .generateChainAccessors(true)
                .classNamesToImport(List.of(SameSimpleNames.importOf("Accessors")))
                .additionalClassBodySource("private Accessors helper;")
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("\n@lombok.experimental.Accessors(chain = true)\n"), code);
        assertFalse(code.contains("import lombok.experimental.Accessors;"), code);

        final Class<?> entityClass = compileAndLoad(directory, "SameNameAccessorsEntity", code);
        assertEquals(SameSimpleNames.Accessors.class, entityClass.getDeclaredField("helper").getType());
        assertEquals(entityClass, entityClass.getDeclaredMethod("setHelper", SameSimpleNames.Accessors.class).getReturnType(), "chained setter");
    }

    // The fully qualified @lombok.Data emitted next to a requested Data type compiles, and Lombok still generates the accessors.
    @Test
    void qualifiedLombokDataCompilesNextToRequestedDataType(@TempDir final Path directory) throws Exception {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .packageName("com.landawn.abacus.jdbc")
                .className("SameNameDataEntity")
                .classNamesToImport(List.of(SameSimpleNames.importOf("Data")))
                .additionalClassBodySource("private Data payload;")
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("\n@lombok.Data\n"), code);
        assertFalse(code.contains("import lombok.Data;"), code);

        final Class<?> entityClass = compileAndLoad(directory, "SameNameDataEntity", code);
        assertEquals(SameSimpleNames.Data.class, entityClass.getDeclaredField("payload").getType());
        assertEquals(SameSimpleNames.Data.class, entityClass.getDeclaredMethod("getPayload").getReturnType(), "Lombok getter generated");
    }

    // REGRESSION: an additional-body field "Class" whose getter is disabled by @Getter(AccessLevel.NONE) on the preceding line
    // was rejected as colliding with Object.getClass() (only the same-line layout was accepted), although Lombok generates no
    // getter for it and the source compiles. Both layouts are accepted and compile, with @Builder.
    @ParameterizedTest
    @ValueSource(strings = { "@lombok.Getter(lombok.AccessLevel.NONE)\nprivate Object Class;", "@lombok.Getter(lombok.AccessLevel.NONE) private Object Class;",
            "@lombok.Getter(value = lombok.AccessLevel.NONE)\n\nprivate final Object Class = null;" })
    void additionalBodyClassFieldWithDisabledGetterCompiles(final String body, @TempDir final Path directory) throws Exception {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .packageName("com.landawn.abacus.jdbc")
                .className("NoneGetterEntity")
                .generateBuilder(true)
                .additionalClassBodySource(body)
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains(body), code);

        compileAndLoad(directory, "NoneGetterEntity", code);

        // Reflected on through an open loader: the methods reference the builder class.
        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new java.net.URL[] { directory.toUri().toURL() },
                JdbcCodeGenerationEntityIntegrationTest.class.getClassLoader())) {
            final Class<?> entityClass = loader.loadClass("com.landawn.abacus.jdbc.NoneGetterEntity");
            assertEquals(Object.class, entityClass.getDeclaredField("Class").getType());
            assertThrows(NoSuchMethodException.class, () -> entityClass.getDeclaredMethod("getClass"));
        }

        assertTrue(Files.exists(directory.resolve("com/landawn/abacus/jdbc/NoneGetterEntity$NoneGetterEntityBuilder.class")), "Lombok builder generated");
    }

    // An initialized final field is left out of Lombok's @Builder, so "private final long wait = 1L;" generates no
    // Builder.wait(long) and is accepted; @Data still generates its getter.
    @Test
    void additionalBodyInitializedFinalWaitFieldCompilesWithBuilder(@TempDir final Path directory) throws Exception {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .packageName("com.landawn.abacus.jdbc")
                .className("FinalWaitEntity")
                .generateBuilder(true)
                .additionalClassBodySource("private final long wait = 1L;")
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        compileAndLoad(directory, "FinalWaitEntity", code);

        // Reflected on through an open loader: the methods reference the builder class.
        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new java.net.URL[] { directory.toUri().toURL() },
                JdbcCodeGenerationEntityIntegrationTest.class.getClassLoader())) {
            final Class<?> entityClass = loader.loadClass("com.landawn.abacus.jdbc.FinalWaitEntity");
            assertEquals(long.class, entityClass.getDeclaredMethod("getWait").getReturnType(), "Lombok getter generated");
            final Class<?> builderClass = loader.loadClass("com.landawn.abacus.jdbc.FinalWaitEntity$FinalWaitEntityBuilder");
            assertThrows(NoSuchMethodException.class, () -> builderClass.getDeclaredMethod("wait", long.class),
                    "initialized final field left out of the builder");
        }
        assertTrue(Files.exists(directory.resolve("com/landawn/abacus/jdbc/FinalWaitEntity$FinalWaitEntityBuilder.class")), "Lombok builder generated");
    }

    // BUG FIX (false rejection): a fluent getter is named after the field, so "@Accessors(fluent = true) private Object Class;"
    // generates Class(), not getClass(), and compiles; it was rejected. With @Builder, the builder method is Class(Object).
    @Test
    void additionalBodyFluentClassFieldCompilesWithBuilder(@TempDir final Path directory) throws Exception {
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .packageName("com.landawn.abacus.jdbc")
                        .className("FluentClassEntity")
                        .generateBuilder(true)
                        .additionalClassBodySource("@lombok.experimental.Accessors(fluent = true)\nprivate Object Class;")
                        .build());

        compileAndLoad(directory, "FluentClassEntity", code);

        // Reflected on through an open loader: the methods reference the builder class.
        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new java.net.URL[] { directory.toUri().toURL() },
                JdbcCodeGenerationEntityIntegrationTest.class.getClassLoader())) {
            final Class<?> entityClass = loader.loadClass("com.landawn.abacus.jdbc.FluentClassEntity");
            assertEquals(Object.class, entityClass.getDeclaredMethod("Class").getReturnType(), "fluent getter");
            assertEquals(entityClass, entityClass.getDeclaredMethod("Class", Object.class).getReturnType(), "fluent chained setter");
            assertThrows(NoSuchMethodException.class, () -> entityClass.getDeclaredMethod("getClass"));
            final Class<?> builderClass = loader.loadClass("com.landawn.abacus.jdbc.FluentClassEntity$FluentClassEntityBuilder");
            assertEquals(builderClass, builderClass.getDeclaredMethod("Class", Object.class).getReturnType(), "builder method");
        }
    }

    // BUG FIX (false rejection): "long wait[]" declares a long[] field, so @Builder generates Builder.wait(long[]), a legal
    // overload of Object.wait(long); it was rejected as a long field.
    @Test
    void additionalBodyWaitFieldWithArrayDimensionsAfterTheNameCompilesWithBuilder(@TempDir final Path directory) throws Exception {
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .packageName("com.landawn.abacus.jdbc")
                        .className("WaitArrayEntity")
                        .generateBuilder(true)
                        .additionalClassBodySource("@Deprecated private long wait[];")
                        .build());

        compileAndLoad(directory, "WaitArrayEntity", code);

        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new java.net.URL[] { directory.toUri().toURL() },
                JdbcCodeGenerationEntityIntegrationTest.class.getClassLoader())) {
            final Class<?> entityClass = loader.loadClass("com.landawn.abacus.jdbc.WaitArrayEntity");
            assertEquals(long[].class, entityClass.getDeclaredMethod("getWait").getReturnType(), "Lombok getter generated");
            final Class<?> builderClass = loader.loadClass("com.landawn.abacus.jdbc.WaitArrayEntity$WaitArrayEntityBuilder");
            assertEquals(builderClass, builderClass.getDeclaredMethod("wait", long[].class).getReturnType(), "builder method");
        }
    }

    // Additional-body fields the Lombok collision check accepts compile with @Data and @Builder: fluent and prefixed
    // accessors not named like an Object method (or compatible with it), array dimensions after the name, and a getter
    // disabled by an access level of NONE next to other arguments or after an annotation spanning lines (a field carrying a
    // Lombok annotation is not checked at all).
    @ParameterizedTest
    @ValueSource(strings = { "@lombok.experimental.Accessors(fluent = true, chain = false) private Object Class;", "private Object equals[];",
            "private long a, wait[][];", "@lombok.experimental.Accessors(prefix = \"f\") private long fwait;",
            "@lombok.experimental.Accessors(prefix = {\"m\", \"f\"}) private Object mValue;",
            "@lombok.experimental.Accessors(fluent = true) private Object clone;", "@lombok.experimental.Accessors(fluent = true) private String toString;",
            "@lombok.Getter(lazy = false, value = lombok.AccessLevel.NONE)\nprivate Object Class;",
            "@SuppressWarnings({\n        \"unused\" })\n@lombok.Getter(\n        lombok.AccessLevel.NONE)\nprivate Object Class;",
            "private int other; @Deprecated @lombok.Getter(lombok.AccessLevel.NONE) private Object Class;" })
    void additionalBodyFieldsAcceptedByTheLombokCollisionCheckCompile(final String body, @TempDir final Path directory) throws Exception {
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .packageName("com.landawn.abacus.jdbc")
                        .className("AcceptedLombokFieldEntity")
                        .generateBuilder(true)
                        .additionalClassBodySource(body)
                        .build());

        assertTrue(code.contains(body), code);
        compileAndLoad(directory, "AcceptedLombokFieldEntity", code);
        assertTrue(Files.exists(directory.resolve("com/landawn/abacus/jdbc/AcceptedLombokFieldEntity$AcceptedLombokFieldEntityBuilder.class")),
                "Lombok builder generated");
    }

    // NARROWED (false rejections): the latest review cases compile and are accepted. A fluent getter toString() is not
    // generated when the class declares toString() (Lombok skips an existing method), and with a nested type named Object,
    // Builder.equals(Object) overloads equals(java.lang.Object) instead of colliding with it.
    @ParameterizedTest
    @ValueSource(strings = { "@lombok.experimental.Accessors(fluent = true) private Object toString;\npublic String toString() { return \"x\"; }",
            "public static class Object {}\nprivate Object equals;" })
    void additionalBodyFieldsTheNarrowedLombokCollisionCheckAcceptsCompile(final String body, @TempDir final Path directory) throws Exception {
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .packageName("com.landawn.abacus.jdbc")
                        .className("NarrowedLombokCheckEntity")
                        .generateBuilder(true)
                        .additionalClassBodySource(body)
                        .build());

        assertTrue(code.contains(body), code);
        compileAndLoad(directory, "NarrowedLombokCheckEntity", code);
        assertTrue(Files.exists(directory.resolve("com/landawn/abacus/jdbc/NarrowedLombokCheckEntity$NarrowedLombokCheckEntityBuilder.class")),
                "Lombok builder generated");
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    class BuiltInNameShadowing {

        private static final String PACKAGE = "com.example.shadowing";

        private Connection conn;

        private final List<URLClassLoader> loaders = new ArrayList<>();

        @BeforeAll
        void createTables() throws SQLException {
            conn = DriverManager.getConnection("jdbc:h2:mem:JdbcCodeGenerationBuiltInNameShadowingTest;DB_CLOSE_DELAY=-1");

            try (Statement stmt = conn.createStatement()) {
                for (final String table : List.of("orders", "enum_type", "naming_policy", "read_only", "non_updatable", "type", "json_xml_config",
                        "joined_by")) {
                    stmt.execute("CREATE TABLE " + table + " (id BIGINT PRIMARY KEY, kind VARCHAR(20), payload VARCHAR(200))");
                }
            }
        }

        @AfterAll
        void dropDatabase() throws SQLException {
            try (Connection c = conn;
                 Statement stmt = c.createStatement()) {
                stmt.execute("SHUTDOWN");
            }
        }

        @AfterEach
        void closeLoaders() throws Exception {
            for (final URLClassLoader loader : loaders) {
                loader.close();
            }
            loaders.clear();
        }

        private EntityCodeConfig.EntityCodeConfigBuilder config(final String className) {
            return EntityCodeConfig.builder().packageName(PACKAGE).className(className);
        }

        private Class<?> compileAndLoadShadowed(final Path directory, final String code) throws Exception {
            final Matcher classMatcher = Pattern.compile("(?m)^public class (\\S+) \\{").matcher(code);
            assertTrue(classMatcher.find(), code);
            final String className = classMatcher.group(1);
            final String packageName = code.startsWith("package ") ? code.substring("package ".length(), code.indexOf(';')) : "";

            final Path caseDirectory = Files.createTempDirectory(directory, "case");
            final Path out = caseDirectory.resolve("out");
            Files.createDirectories(out);
            final Path source = caseDirectory.resolve("src").resolve(packageName.replace('.', '/')).resolve(className + ".java");
            Files.createDirectories(source.getParent());
            Files.writeString(source, code, StandardCharsets.UTF_8);

            final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
            final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                    "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", out.toString(), source.toString());
            assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);

            final URLClassLoader loader = new URLClassLoader(new URL[] { out.toUri().toURL() }, JdbcCodeGenerationEntityIntegrationTest.class.getClassLoader());
            loaders.add(loader);
            return Class.forName(packageName.isEmpty() ? className : packageName + "." + className, false, loader);
        }

        private String generate(final String table, final EntityCodeConfig config) {
            return config == null ? JdbcCodeGenerationUtil.generateEntityClass(conn, table) : JdbcCodeGenerationUtil.generateEntityClass(conn, table, config);
        }

        private void assertCollision(final String expectedImport, final String table, final EntityCodeConfig config) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(table, config));
            assertTrue(failure.getMessage().contains("collides with the imported type '" + expectedImport + "'"), failure.getMessage());
        }

        private Set<String> annotationTypeNames(final Field field) {
            final Set<String> names = new HashSet<>();

            for (final Annotation annotation : field.getAnnotations()) {
                names.add(annotation.annotationType().getName());
            }

            return names;
        }

        @ParameterizedTest
        @ValueSource(strings = { "enum_type", "naming_policy", "read_only", "non_updatable", "type", "json_xml_config", "joined_by" })
        void aTableNamedLikeABuiltInTypeGeneratesACompilableEntity(final String table, @TempDir final Path directory) throws Exception {
            for (final EntityCodeConfig config : new EntityCodeConfig[] { null,
                    EntityCodeConfig.builder().generateCopyMethod(true).generateBuilder(true).generatePropNameTable(true).build() }) {
                final String code = generate(table, config);
                final Class<?> cls = compileAndLoadShadowed(directory, code);

                assertFalse(code.contains("import com.landawn.abacus.util."), code);
                assertFalse(code.contains("import com.landawn.abacus.annotation." + cls.getSimpleName() + ";"), code);
                assertEquals(table, cls.getAnnotation(com.landawn.abacus.annotation.Table.class).name());
                assertNotNull(cls.getDeclaredField("id").getAnnotation(com.landawn.abacus.annotation.Id.class));
            }
        }

        @Test
        void aClassNamedLikeABuiltInTypeMayReferToItself(@TempDir final Path directory) throws Exception {
            for (final String className : List.of("EnumType", "NamingPolicy", "Type", "ReadOnly")) {
                final String code = generate("orders",
                        config(className).generateCopyMethod(true)
                                .additionalClassBodySource("    private " + className + " parent;\n    private java.util.List<" + className + "> children;\n")
                                .build());

                assertFalse(code.contains("import com.landawn.abacus.util." + className + ";"), code);
                assertFalse(code.contains("import com.landawn.abacus.annotation." + className + ";"), code);

                final Class<?> cls = compileAndLoadShadowed(directory, code);
                assertEquals(cls, cls.getDeclaredField("parent").getType());
            }
        }

        @Test
        void theGeneratorsOwnUsesAreQualifiedInAClassNamedLikeTheBuiltInType(@TempDir final Path directory) throws Exception {
            final EntityCodeConfig.JsonXmlConfig jsonXmlConfig = EntityCodeConfig.JsonXmlConfig.builder()
                    .namingPolicy(NamingPolicy.SNAKE_CASE)
                    .enumerated(EnumType.ORDINAL)
                    .build();

            String code = generate("orders",
                    config("EnumType").jsonXmlConfig(jsonXmlConfig).additionalClassBodySource("    private EnumType parent;\n").build());
            assertTrue(code.contains("@JsonXmlConfig(namingPolicy = NamingPolicy.SNAKE_CASE, enumerated = com.landawn.abacus.util.EnumType.ORDINAL)\n"), code);
            assertTrue(code.contains("import com.landawn.abacus.util.NamingPolicy;"), code);
            assertFalse(code.contains("import com.landawn.abacus.util.EnumType;"), code);
            Class<?> cls = compileAndLoadShadowed(directory, code);
            assertEquals(EnumType.ORDINAL, cls.getAnnotation(com.landawn.abacus.annotation.JsonXmlConfig.class).enumerated());
            assertEquals(cls, cls.getDeclaredField("parent").getType());

            code = generate("orders", config("NamingPolicy").jsonXmlConfig(jsonXmlConfig).build());
            assertTrue(code.contains("@JsonXmlConfig(namingPolicy = com.landawn.abacus.util.NamingPolicy.SNAKE_CASE, enumerated = EnumType.ORDINAL)\n"), code);
            assertFalse(code.contains("import com.landawn.abacus.util.NamingPolicy;"), code);
            cls = compileAndLoadShadowed(directory, code);
            assertEquals(NamingPolicy.SNAKE_CASE, cls.getAnnotation(com.landawn.abacus.annotation.JsonXmlConfig.class).namingPolicy());

            code = generate("orders", config("JsonXmlConfig").jsonXmlConfig(jsonXmlConfig).build());
            assertTrue(code.contains("@com.landawn.abacus.annotation.JsonXmlConfig(namingPolicy = NamingPolicy.SNAKE_CASE, enumerated = EnumType.ORDINAL)\n"),
                    code);
            assertFalse(code.contains("import com.landawn.abacus.annotation.JsonXmlConfig;"), code);
            cls = compileAndLoadShadowed(directory, code);
            assertEquals(EnumType.ORDINAL, cls.getAnnotation(com.landawn.abacus.annotation.JsonXmlConfig.class).enumerated());

            code = generate("orders", config("ReadOnly").readOnlyFields(List.of("kind")).build());
            assertTrue(code.contains("    @com.landawn.abacus.annotation.ReadOnly\n    @Column(name = \"KIND\")"), code);
            assertFalse(code.contains("import com.landawn.abacus.annotation.ReadOnly;"), code);
            cls = compileAndLoadShadowed(directory, code);
            assertNotNull(cls.getDeclaredField("kind").getAnnotation(com.landawn.abacus.annotation.ReadOnly.class));

            code = generate("orders", config("NonUpdatable").nonUpdatableFields(List.of("kind")).build());
            assertTrue(code.contains("    @com.landawn.abacus.annotation.NonUpdatable\n    @Column(name = \"KIND\")"), code);
            cls = compileAndLoadShadowed(directory, code);
            assertNotNull(cls.getDeclaredField("kind").getAnnotation(com.landawn.abacus.annotation.NonUpdatable.class));

            code = generate("orders", config("Type").fieldTypeAnnotationArguments(List.of(Tuple.of("payload", "name = \"json\""))).build());
            assertTrue(code.contains("    @com.landawn.abacus.annotation.Type(name = \"json\")\n    private String payload;"), code);
            assertFalse(code.contains("import com.landawn.abacus.annotation.Type;"), code);
            cls = compileAndLoadShadowed(directory, code);
            assertEquals("json", cls.getDeclaredField("payload").getAnnotation(com.landawn.abacus.annotation.Type.class).name());
        }

        @Test
        void aClassNameStillCollidesWithAnImportThatIsRequestedOrUsed() {
            assertCollision("com.landawn.abacus.util.EnumType", "orders",
                    config("EnumType").classNamesToImport(List.of("com.landawn.abacus.util.EnumType")).build());
            assertCollision("com.acme.NamingPolicy", "orders", config("NamingPolicy").classNamesToImport(List.of("com.acme.NamingPolicy")).build());
            assertCollision("com.landawn.abacus.annotation.ReadOnly", "orders",
                    config("ReadOnly").additionalClassBodySource("    @ReadOnly private String note;\n").build());
            assertCollision("com.landawn.abacus.annotation.Type", "orders",
                    config("Type").additionalClassBodySource("    @Type(name = \"json\") private String note;\n").build());
            assertCollision("com.landawn.abacus.annotation.Table", "orders",
                    config("Table").additionalClassBodySource("    @Table(name = \"t\") public static class Nested { }\n").build());
            assertCollision("com.landawn.abacus.annotation.Column", "orders",
                    config("Column").classNamesToImport(List.of("com.landawn.abacus.annotation.Column")).build());
            assertCollision("jakarta.persistence.Id", "orders",
                    config("Id").idAnnotationClass(jakarta.persistence.Id.class).additionalClassBodySource("    @Id private long other;\n").build());
            assertCollision("lombok.Data", "orders", config("Data").classNamesToImport(List.of("lombok.Data")).build());
        }

        @ParameterizedTest
        @ValueSource(strings = { "com.landawn.abacus.annotation", "jakarta.persistence", "javax.persistence" })
        void aClassNamedLikeTheSelectedTableColumnOrIdAnnotationGetsItQualified(final String annotationPackage, @TempDir final Path directory)
                throws Exception {
            final Class<? extends Annotation> table = Class.forName(annotationPackage + ".Table").asSubclass(Annotation.class);
            final Class<? extends Annotation> column = Class.forName(annotationPackage + ".Column").asSubclass(Annotation.class);
            final Class<? extends Annotation> id = Class.forName(annotationPackage + ".Id").asSubclass(Annotation.class);
            final String expected = "@" + annotationPackage + ".Table(name = \"orders\")\npublic class Table {";

            for (final String className : List.of("Table", "Column", "Id")) {
                final String code = generate("orders",
                        config(className).tableAnnotationClass(table)
                                .columnAnnotationClass(column)
                                .idAnnotationClass(id)
                                .generateBuilder(true)
                                .generateCopyMethod(true)
                                .generatePropNameTable(true)
                                .build());

                assertFalse(code.contains("import " + annotationPackage + "." + className + ";"), code);
                assertTrue(code.contains(switch (className) {
                    case "Table" -> expected;
                    case "Column" -> "    @Id\n    @" + annotationPackage + ".Column(name = \"ID\")\n    private long id;";
                    default -> "    @" + annotationPackage + ".Id\n    @Column(name = \"ID\")\n    private long id;";
                }), code);

                final Class<?> cls = compileAndLoadShadowed(directory, code);
                assertEquals(className, cls.getSimpleName());
                assertNotNull(cls.getAnnotation(table));
                assertNotNull(cls.getDeclaredField("id").getAnnotation(id));
                assertNotNull(cls.getDeclaredField("kind").getAnnotation(column));
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "com.landawn.abacus.annotation", "jakarta.persistence", "javax.persistence" })
        void theIdAnnotationIsQualifiedNextToAMemberTypeNamedId(final String annotationPackage, @TempDir final Path directory) throws Exception {
            final Class<? extends Annotation> idAnnotationClass = Class.forName(annotationPackage + ".Id").asSubclass(Annotation.class);

            for (final String member : List.of("public static class Id { long a; long b; }", "public record Id(long a, long b) { }", "enum Id { A }",
                    "public @interface Id { }")) {
                final String code = generate("orders",
                        config("Orders").idAnnotationClass(idAnnotationClass).additionalClassBodySource("    " + member + "\n    private Id key;\n").build());

                assertTrue(code.contains("    @" + annotationPackage + ".Id\n    @Column(name = \"ID\")\n    private long id;"), code);
                assertFalse(code.contains("import " + annotationPackage + ".Id;"), code);
                assertTrue(code.contains("import com.landawn.abacus.annotation.Column;"), code);

                final Class<?> cls = compileAndLoadShadowed(directory, code);
                assertNotNull(cls.getDeclaredField("id").getAnnotation(idAnnotationClass));
                assertEquals(PACKAGE + ".Orders$Id", cls.getDeclaredField("key").getType().getName());
            }
        }

        @Test
        void theColumnAnnotationIsQualifiedNextToAMemberTypeNamedColumn(@TempDir final Path directory) throws Exception {
            for (final Class<? extends Annotation> columnAnnotationClass : List.of(com.landawn.abacus.annotation.Column.class,
                    jakarta.persistence.Column.class)) {
                final String annotationName = columnAnnotationClass.getCanonicalName();
                final String code = generate("orders",
                        config("Orders").columnAnnotationClass(columnAnnotationClass)
                                .generateCopyMethod(true)
                                .additionalClassBodySource("    public static class Column { String name; }\n    private java.util.List<Column> columns;\n")
                                .build());

                assertTrue(code.contains("    @Id\n    @" + annotationName + "(name = \"ID\")\n    private long id;"), code);
                assertTrue(code.contains("    @" + annotationName + "(name = \"PAYLOAD\")\n    private String payload;"), code);
                assertFalse(code.contains("import " + annotationName + ";"), code);

                final Class<?> cls = compileAndLoadShadowed(directory, code);
                assertNotNull(cls.getDeclaredField("payload").getAnnotation(columnAnnotationClass));
            }
        }

        @Test
        void theTypeAnnotationIsQualifiedNextToAMemberTypeNamedType(@TempDir final Path directory) throws Exception {
            final String code = generate("orders",
                    config("Orders").fieldTypeAnnotationArguments(List.of(Tuple.of("payload", "name = \"json\"")))
                            .additionalClassBodySource("    public enum Type { A, B }\n    private Type orderType;\n")
                            .build());

            assertTrue(code.contains("    @com.landawn.abacus.annotation.Type(name = \"json\")\n    private String payload;"), code);
            assertFalse(code.contains("import com.landawn.abacus.annotation.Type;"), code);

            final Class<?> cls = compileAndLoadShadowed(directory, code);
            assertEquals("json", cls.getDeclaredField("payload").getAnnotation(com.landawn.abacus.annotation.Type.class).name());
            assertEquals(PACKAGE + ".Orders$Type", cls.getDeclaredField("orderType").getType().getName());
        }

        @Test
        void theReadOnlyAndNonUpdatableAnnotationsAreQualifiedNextToMemberTypesOfTheirNames(@TempDir final Path directory) throws Exception {
            final String retention = "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) ";
            final String code = generate("orders",
                    config("Orders").readOnlyFields(List.of("kind"))
                            .nonUpdatableFields(List.of("payload"))
                            .additionalClassBodySource("    " + retention + "public @interface ReadOnly { }\n    " + retention
                                    + "public @interface NonUpdatable { }\n" + "    @ReadOnly @NonUpdatable private String note;\n")
                            .build());

            assertTrue(code.contains("    @com.landawn.abacus.annotation.ReadOnly\n    @Column(name = \"KIND\")\n    private String kind;"), code);
            assertTrue(code.contains("    @com.landawn.abacus.annotation.NonUpdatable\n    @Column(name = \"PAYLOAD\")\n    private String payload;"), code);
            assertFalse(code.contains("import com.landawn.abacus.annotation.ReadOnly;"), code);
            assertFalse(code.contains("import com.landawn.abacus.annotation.NonUpdatable;"), code);

            final Class<?> cls = compileAndLoadShadowed(directory, code);
            final Field kind = cls.getDeclaredField("kind");
            final Field payload = cls.getDeclaredField("payload");
            final Field note = cls.getDeclaredField("note");

            assertNotNull(kind.getAnnotation(com.landawn.abacus.annotation.ReadOnly.class));
            assertNotNull(payload.getAnnotation(com.landawn.abacus.annotation.NonUpdatable.class));
            assertEquals(Set.of("com.landawn.abacus.annotation.ReadOnly", "com.landawn.abacus.annotation.Column"), annotationTypeNames(kind));
            assertEquals(Set.of("com.landawn.abacus.annotation.NonUpdatable", "com.landawn.abacus.annotation.Column"), annotationTypeNames(payload));
            assertNull(note.getAnnotation(com.landawn.abacus.annotation.ReadOnly.class));
            assertNull(note.getAnnotation(com.landawn.abacus.annotation.NonUpdatable.class));
            assertEquals(Set.of(PACKAGE + ".Orders$ReadOnly", PACKAGE + ".Orders$NonUpdatable"), annotationTypeNames(note));
        }

        @Test
        void classLevelAnnotationsKeepTheirSimpleNamesNextToMemberTypesOfTheirNames(@TempDir final Path directory) throws Exception {
            final String code = generate("orders", config("Orders")
                    .jsonXmlConfig(EntityCodeConfig.JsonXmlConfig.builder().namingPolicy(NamingPolicy.SNAKE_CASE).enumerated(EnumType.ORDINAL).build())
                    .additionalClassBodySource("    public static class Table { }\n    public static class JsonXmlConfig { }\n    public enum EnumType { A }\n"
                            + "    public enum NamingPolicy { B }\n    private EnumType enumType = EnumType.A;\n"
                            + "    private NamingPolicy policy = NamingPolicy.B;\n")
                    .build());

            assertTrue(code.contains("@JsonXmlConfig(namingPolicy = NamingPolicy.SNAKE_CASE, enumerated = EnumType.ORDINAL)\n@Table(name = \"orders\")\n"),
                    code);

            for (final String imported : List.of("com.landawn.abacus.annotation.Table", "com.landawn.abacus.annotation.JsonXmlConfig",
                    "com.landawn.abacus.util.EnumType", "com.landawn.abacus.util.NamingPolicy")) {
                assertTrue(code.contains("import " + imported + ";"), code);
            }

            final Class<?> cls = compileAndLoadShadowed(directory, code);
            assertEquals("orders", cls.getAnnotation(com.landawn.abacus.annotation.Table.class).name());
            assertEquals(EnumType.ORDINAL, cls.getAnnotation(com.landawn.abacus.annotation.JsonXmlConfig.class).enumerated());
            assertEquals(NamingPolicy.SNAKE_CASE, cls.getAnnotation(com.landawn.abacus.annotation.JsonXmlConfig.class).namingPolicy());
            assertEquals(PACKAGE + ".Orders$EnumType", cls.getDeclaredField("enumType").getType().getName());
        }

        @Test
        void requestedImportsNestedMembersAndObscuringClassNames(@TempDir final Path directory) throws Exception {
            String code = generate("orders",
                    config("Orders").classNamesToImport(List.of("com.landawn.abacus.annotation.Id"))
                            .additionalClassBodySource("    public static class Id { long a; }\n")
                            .build());
            assertTrue(code.contains("import com.landawn.abacus.annotation.Id;"), code);
            assertTrue(code.contains("    @com.landawn.abacus.annotation.Id\n"), code);
            compileAndLoadShadowed(directory, code);

            code = generate("orders", config("Orders").readOnlyFields(List.of("kind"))
                    .additionalClassBodySource(
                            "    public static class Keys { public static class Id { } public @interface ReadOnly { } public static class Column { } }\n")
                    .build());
            assertTrue(code.contains("    @Id\n    @Column(name = \"ID\")\n    private long id;"), code);
            assertTrue(code.contains("    @ReadOnly\n    @Column(name = \"KIND\")"), code);
            Class<?> cls = compileAndLoadShadowed(directory, code);
            assertNotNull(cls.getDeclaredField("kind").getAnnotation(com.landawn.abacus.annotation.ReadOnly.class));

            code = generate("orders", config("Orders").additionalClassBodySource("    public static class Identity { }\n").build());
            assertTrue(code.contains("    @Id\n    @Column(name = \"ID\")\n    private long id;"), code);
            cls = compileAndLoadShadowed(directory, code);
            assertNotNull(cls.getDeclaredField("id").getAnnotation(com.landawn.abacus.annotation.Id.class));

            final EntityCodeConfig obscuring = EntityCodeConfig.builder()
                    .className("com")
                    .additionalClassBodySource("    public static class Id { }\n")
                    .build();
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate("orders", obscuring));
            assertTrue(failure.getMessage().contains("Generated class name 'com' obscures the package of annotation 'com.landawn.abacus.annotation."),
                    failure.getMessage());
        }
    }

    @Nested
    class IdentifierCasePrimaryKeys {

        @ParameterizedTest
        @ValueSource(strings = { "", ";DATABASE_TO_UPPER=FALSE", ";DATABASE_TO_LOWER=TRUE" })
        void caseInsensitiveTableLookupsUseTheStoredSpelling(final String settings) throws SQLException {
            try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:;CASE_INSENSITIVE_IDENTIFIERS=TRUE" + settings);
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE \"LineItem\" (\"StorageKey\" INT PRIMARY KEY)");
                for (final String table : List.of("lineitem", conn.getSchema() + ".LINEITEM", conn.getCatalog() + "." + conn.getSchema() + ".lineitem")) {
                    final String source = JdbcCodeGenerationUtil.generateEntityClass(conn, table);
                    assertTrue(source.contains("@Id\n    @Column(name = \"StorageKey\")"), source);
                }
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { ";DATABASE_TO_UPPER=FALSE", ";DATABASE_TO_LOWER=TRUE", ";DATABASE_TO_UPPER=FALSE;CASE_INSENSITIVE_IDENTIFIERS=TRUE" })
        void catalogSpellingFollowsH2ResolutionIndependentlyOfTableCase(final String settings) throws SQLException {
            final String catalog = "TenantDb" + System.nanoTime();
            try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:" + catalog + settings);
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE ledger (id INT PRIMARY KEY)");
                final String table = "\"" + catalog.toUpperCase(Locale.ROOT) + "\"." + conn.getSchema() + ".ledger";
                final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, table, "SELECT * FROM " + table);
                assertTrue(source.contains("@Id\n"), source);
            }
        }

        @Test
        void explicitlyDifferentCatalogDoesNotSelectTheCurrentKeyWhenH2FoldsToUpperCase() throws SQLException {
            final String catalog = "TenantDb" + System.nanoTime();
            try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:" + catalog + ";CASE_INSENSITIVE_IDENTIFIERS=TRUE");
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE ledger (id INT PRIMARY KEY)");
                final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "\"" + catalog + "\".public.ledger", "SELECT * FROM ledger");
                assertFalse(source.contains("@Id\n"), source);
            }
        }

        @Test
        void caseInsensitiveTablesStillRespectDistinctQuotedSchemasAndLetters() throws SQLException {
            try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:;CASE_INSENSITIVE_IDENTIFIERS=TRUE");
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE SCHEMA \"Billing\"");
                stmt.execute("CREATE SCHEMA \"BILLING\"");
                stmt.execute("CREATE TABLE \"Billing\".\"LineItem\" (id INT PRIMARY KEY)");
                stmt.execute("CREATE TABLE \"BILLING\".\"LineItem\" (id INT PRIMARY KEY)");
                stmt.execute("CREATE TABLE \"Billing\".\"L\u0130neItem\" (id INT PRIMARY KEY)");
                final String sql = "SELECT s.id AS other_schema, t.id AS other_table, p.id AS own_key FROM \"BILLING\".lineitem s "
                        + "CROSS JOIN \"Billing\".\"L\u0130neItem\" t CROSS JOIN \"Billing\".lineitem p";
                final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "\"Billing\".\"lineitem\"", sql);
                assertTrue(source.contains("@Id\n    @Column(name = \"OWN_KEY\")"), source);
                assertFalse(source.contains("@Id\n    @Column(name = \"OTHER_"), source);
            }
        }

        @Test
        void unquotedUnicodeNamesFollowIdentifierFoldingWhileQuotedNamesRemainDistinct() throws SQLException {
            try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:");
                 Statement stmt = conn.createStatement()) {
                stmt.execute("CREATE TABLE STRASSE (id INT PRIMARY KEY)");
                stmt.execute("CREATE TABLE \"stra\u00dfe\" (id INT PRIMARY KEY)");
                final String sql = "SELECT q.id AS quoted_key, p.id AS plain_key FROM \"stra\u00dfe\" q CROSS JOIN stra\u00dfe p";
                final String plain = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "stra\u00dfe", sql);
                assertTrue(plain.contains("@Id\n    @Column(name = \"PLAIN_KEY\")"), plain);
                assertFalse(plain.contains("@Id\n    @Column(name = \"QUOTED_KEY\")"), plain);
                final String quoted = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "\"stra\u00dfe\"", sql);
                assertTrue(quoted.contains("@Id\n    @Column(name = \"QUOTED_KEY\")"), quoted);
                assertFalse(quoted.contains("@Id\n    @Column(name = \"PLAIN_KEY\")"), quoted);
            }
        }
    }
}
