package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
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
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.util.EnumType;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.Tuple;

/**
 * The simple name of a built-in type the entity generator emits ({@code EnumType}, {@code NamingPolicy}, {@code ReadOnly},
 * {@code NonUpdatable}, {@code Type}, {@code JsonXmlConfig}, {@code Table}, {@code Id}, {@code Column}) may mean another type where it is
 * emitted: the generated class itself, or (inside the class body) a member type the additional body declares. The
 * generator's own use is then emitted fully qualified and the unusable import is left out. Every generated source is
 * compiled with javac and Lombok.
 */
@Tag("integration")
class JdbcCodeGenerationBuiltInNameShadowingTest extends TestBase {

    private static final String PACKAGE = "com.example.shadowing";

    private static Connection conn;

    private final List<URLClassLoader> loaders = new ArrayList<>();

    @BeforeAll
    static void createTables() throws SQLException {
        conn = DriverManager.getConnection("jdbc:h2:mem:JdbcCodeGenerationBuiltInNameShadowingTest;DB_CLOSE_DELAY=-1");

        try (Statement stmt = conn.createStatement()) {
            for (final String table : List.of("orders", "enum_type", "naming_policy", "read_only", "non_updatable", "type", "json_xml_config", "joined_by")) {
                stmt.execute("CREATE TABLE " + table + " (id BIGINT PRIMARY KEY, kind VARCHAR(20), payload VARCHAR(200))");
            }
        }
    }

    @AfterAll
    static void dropDatabase() throws SQLException {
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
    }

    private static EntityCodeConfig.EntityCodeConfigBuilder config(final String className) {
        return EntityCodeConfig.builder().packageName(PACKAGE).className(className);
    }

    /** Compiles the generated class (with Lombok) into a new directory under {@code directory}, and loads it. */
    private Class<?> compileAndLoad(final Path directory, final String code) throws Exception {
        final java.util.regex.Matcher classMatcher = java.util.regex.Pattern.compile("(?m)^public class (\\S+) \\{").matcher(code);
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

        final URLClassLoader loader = new URLClassLoader(new URL[] { out.toUri().toURL() }, JdbcCodeGenerationBuiltInNameShadowingTest.class.getClassLoader());
        loaders.add(loader);
        return Class.forName(packageName.isEmpty() ? className : packageName + "." + className, false, loader);
    }

    private static String generate(final String table, final EntityCodeConfig config) {
        return config == null ? JdbcCodeGenerationUtil.generateEntityClass(conn, table) : JdbcCodeGenerationUtil.generateEntityClass(conn, table, config);
    }

    private static void assertCollision(final String expectedImport, final String table, final EntityCodeConfig config) {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(table, config));
        assertTrue(failure.getMessage().contains("collides with the imported type '" + expectedImport + "'"), failure.getMessage());
    }

    // ---- the generated class has the simple name of a built-in type ----

    // REGRESSION FIX: the generated class's own name ("public class EnumType {") was counted as a use of the built-in
    // com.landawn.abacus.util.EnumType/NamingPolicy, so the import was kept and the class name rejected for colliding with
    // it: a table named enum_type or naming_policy could not be generated any more (it could in 4.10.0).
    @ParameterizedTest
    @ValueSource(strings = { "enum_type", "naming_policy", "read_only", "non_updatable", "type", "json_xml_config", "joined_by" })
    void aTableNamedLikeABuiltInTypeGeneratesACompilableEntity(final String table, @TempDir final Path directory) throws Exception {
        for (final EntityCodeConfig config : new EntityCodeConfig[] { null,
                EntityCodeConfig.builder().generateCopyMethod(true).generateBuilder(true).generatePropNameTable(true).build() }) {
            final String code = generate(table, config);
            final Class<?> cls = compileAndLoad(directory, code);

            assertFalse(code.contains("import com.landawn.abacus.util."), code);
            assertFalse(code.contains("import com.landawn.abacus.annotation." + cls.getSimpleName() + ";"), code);
            assertEquals(table, cls.getAnnotation(com.landawn.abacus.annotation.Table.class).name());
            assertNotNull(cls.getDeclaredField("id").getAnnotation(com.landawn.abacus.annotation.Id.class));
        }
    }

    // Inside a class named EnumType the simple name always means the class itself (its import can't even be declared), so
    // a body referring to it compiles and gets no import.
    @Test
    void aClassNamedLikeABuiltInTypeMayReferToItself(@TempDir final Path directory) throws Exception {
        for (final String className : List.of("EnumType", "NamingPolicy", "Type", "ReadOnly")) {
            final String code = generate("orders",
                    config(className).generateCopyMethod(true)
                            .additionalClassBodySource("    private " + className + " parent;\n    private java.util.List<" + className + "> children;\n")
                            .build());

            assertFalse(code.contains("import com.landawn.abacus.util." + className + ";"), code);
            assertFalse(code.contains("import com.landawn.abacus.annotation." + className + ";"), code);

            final Class<?> cls = compileAndLoad(directory, code);
            assertEquals(cls, cls.getDeclaredField("parent").getType());
        }
    }

    // The generator's own uses of such a name are emitted fully qualified: "enumerated = EnumType.NAME" in a class named
    // EnumType did not compile (the class name collided with the import that use kept).
    @Test
    void theGeneratorsOwnUsesAreQualifiedInAClassNamedLikeTheBuiltInType(@TempDir final Path directory) throws Exception {
        final EntityCodeConfig.JsonXmlConfig jsonXmlConfig = EntityCodeConfig.JsonXmlConfig.builder()
                .namingPolicy(NamingPolicy.SNAKE_CASE)
                .enumerated(EnumType.ORDINAL)
                .build();

        String code = generate("orders", config("EnumType").jsonXmlConfig(jsonXmlConfig).additionalClassBodySource("    private EnumType parent;\n").build());
        assertTrue(code.contains("@JsonXmlConfig(namingPolicy = NamingPolicy.SNAKE_CASE, enumerated = com.landawn.abacus.util.EnumType.ORDINAL)\n"), code);
        assertTrue(code.contains("import com.landawn.abacus.util.NamingPolicy;"), code);
        assertFalse(code.contains("import com.landawn.abacus.util.EnumType;"), code);
        Class<?> cls = compileAndLoad(directory, code);
        assertEquals(EnumType.ORDINAL, cls.getAnnotation(com.landawn.abacus.annotation.JsonXmlConfig.class).enumerated());
        assertEquals(cls, cls.getDeclaredField("parent").getType());

        code = generate("orders", config("NamingPolicy").jsonXmlConfig(jsonXmlConfig).build());
        assertTrue(code.contains("@JsonXmlConfig(namingPolicy = com.landawn.abacus.util.NamingPolicy.SNAKE_CASE, enumerated = EnumType.ORDINAL)\n"), code);
        assertFalse(code.contains("import com.landawn.abacus.util.NamingPolicy;"), code);
        cls = compileAndLoad(directory, code);
        assertEquals(NamingPolicy.SNAKE_CASE, cls.getAnnotation(com.landawn.abacus.annotation.JsonXmlConfig.class).namingPolicy());

        code = generate("orders", config("JsonXmlConfig").jsonXmlConfig(jsonXmlConfig).build());
        assertTrue(code.contains("@com.landawn.abacus.annotation.JsonXmlConfig(namingPolicy = NamingPolicy.SNAKE_CASE, enumerated = EnumType.ORDINAL)\n"),
                code);
        assertFalse(code.contains("import com.landawn.abacus.annotation.JsonXmlConfig;"), code);
        cls = compileAndLoad(directory, code);
        assertEquals(EnumType.ORDINAL, cls.getAnnotation(com.landawn.abacus.annotation.JsonXmlConfig.class).enumerated());

        code = generate("orders", config("ReadOnly").readOnlyFields(List.of("kind")).build());
        assertTrue(code.contains("    @com.landawn.abacus.annotation.ReadOnly\n    @Column(name = \"KIND\")"), code);
        assertFalse(code.contains("import com.landawn.abacus.annotation.ReadOnly;"), code);
        cls = compileAndLoad(directory, code);
        assertNotNull(cls.getDeclaredField("kind").getAnnotation(com.landawn.abacus.annotation.ReadOnly.class));

        code = generate("orders", config("NonUpdatable").nonUpdatableFields(List.of("kind")).build());
        assertTrue(code.contains("    @com.landawn.abacus.annotation.NonUpdatable\n    @Column(name = \"KIND\")"), code);
        cls = compileAndLoad(directory, code);
        assertNotNull(cls.getDeclaredField("kind").getAnnotation(com.landawn.abacus.annotation.NonUpdatable.class));

        code = generate("orders", config("Type").fieldTypeAnnotationArguments(List.of(Tuple.of("payload", "name = \"json\""))).build());
        assertTrue(code.contains("    @com.landawn.abacus.annotation.Type(name = \"json\")\n    private String payload;"), code);
        assertFalse(code.contains("import com.landawn.abacus.annotation.Type;"), code);
        cls = compileAndLoad(directory, code);
        assertEquals("json", cls.getDeclaredField("payload").getAnnotation(com.landawn.abacus.annotation.Type.class).name());
    }

    // Still rejected, with the documented collision: an import that classNamesToImport requests, the body's own unqualified
    // use of the annotation (which can only mean the built-in one).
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
        // A class named Data emits @lombok.Data fully qualified (JdbcCodeGenerationUtilLombokNamedClassTest), unless requested.
        assertCollision("lombok.Data", "orders", config("Data").classNamesToImport(List.of("lombok.Data")).build());
    }

    // BUG FIX (consistency): a class named like the selected Table, Column or Id annotation was rejected for colliding with
    // that annotation's import, while a class named ReadOnly or Type gets the generator's own uses emitted fully qualified.
    // So does such a class now, in every built-in annotation family; the other annotations keep their simple names.
    @ParameterizedTest
    @ValueSource(strings = { "com.landawn.abacus.annotation", "jakarta.persistence", "javax.persistence" })
    void aClassNamedLikeTheSelectedTableColumnOrIdAnnotationGetsItQualified(final String annotationPackage, @TempDir final Path directory) throws Exception {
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

            final Class<?> cls = compileAndLoad(directory, code);
            assertEquals(className, cls.getSimpleName());
            assertNotNull(cls.getAnnotation(table));
            assertNotNull(cls.getDeclaredField("id").getAnnotation(id));
            assertNotNull(cls.getDeclaredField("kind").getAnnotation(column));
        }
    }

    // ---- the additional body declares a member type with the simple name of a built-in field annotation ----

    // BUG FIX: a member type of the additional body shadows the import of its simple name inside the class body (JLS
    // 6.4.1), like a requested import replaces it. With a nested "class Id" (a composite-key holder) the "@Id" of the
    // primary-key field did not compile ("Id cannot be converted to Annotation"). The annotation is emitted fully qualified.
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

            final Class<?> cls = compileAndLoad(directory, code);
            assertNotNull(cls.getDeclaredField("id").getAnnotation(idAnnotationClass));
            assertEquals(PACKAGE + ".Orders$Id", cls.getDeclaredField("key").getType().getName());
        }
    }

    @Test
    void theColumnAnnotationIsQualifiedNextToAMemberTypeNamedColumn(@TempDir final Path directory) throws Exception {
        for (final Class<? extends Annotation> columnAnnotationClass : List.of(com.landawn.abacus.annotation.Column.class, jakarta.persistence.Column.class)) {
            final String annotationName = columnAnnotationClass.getCanonicalName();
            final String code = generate("orders",
                    config("Orders").columnAnnotationClass(columnAnnotationClass)
                            .generateCopyMethod(true)
                            .additionalClassBodySource("    public static class Column { String name; }\n    private java.util.List<Column> columns;\n")
                            .build());

            assertTrue(code.contains("    @Id\n    @" + annotationName + "(name = \"ID\")\n    private long id;"), code);
            assertTrue(code.contains("    @" + annotationName + "(name = \"PAYLOAD\")\n    private String payload;"), code);
            assertFalse(code.contains("import " + annotationName + ";"), code);

            final Class<?> cls = compileAndLoad(directory, code);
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

        final Class<?> cls = compileAndLoad(directory, code);
        assertEquals("json", cls.getDeclaredField("payload").getAnnotation(com.landawn.abacus.annotation.Type.class).name());
        assertEquals(PACKAGE + ".Orders$Type", cls.getDeclaredField("orderType").getType().getName());
    }

    // BUG FIX (wrong annotation): next to a nested "@interface ReadOnly" the generated "@ReadOnly" compiled, but meant the
    // nested annotation: the read-only field silently lost abacus's @ReadOnly. The body's own "@ReadOnly" still means the
    // nested one.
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

        final Class<?> cls = compileAndLoad(directory, code);
        final Field kind = cls.getDeclaredField("kind");
        final Field payload = cls.getDeclaredField("payload");
        final Field note = cls.getDeclaredField("note");

        assertNotNull(kind.getAnnotation(com.landawn.abacus.annotation.ReadOnly.class));
        assertNotNull(payload.getAnnotation(com.landawn.abacus.annotation.NonUpdatable.class));
        assertEquals(java.util.Set.of("com.landawn.abacus.annotation.ReadOnly", "com.landawn.abacus.annotation.Column"), annotationTypeNames(kind));
        assertEquals(java.util.Set.of("com.landawn.abacus.annotation.NonUpdatable", "com.landawn.abacus.annotation.Column"), annotationTypeNames(payload));
        assertNull(note.getAnnotation(com.landawn.abacus.annotation.ReadOnly.class));
        assertNull(note.getAnnotation(com.landawn.abacus.annotation.NonUpdatable.class));
        assertEquals(java.util.Set.of(PACKAGE + ".Orders$ReadOnly", PACKAGE + ".Orders$NonUpdatable"), annotationTypeNames(note));
    }

    private static java.util.Set<String> annotationTypeNames(final Field field) {
        final java.util.Set<String> names = new java.util.HashSet<>();

        for (final Annotation annotation : field.getAnnotations()) {
            names.add(annotation.annotationType().getName());
        }

        return names;
    }

    // The class-level annotations precede the class body, where no member type is in scope: they keep their simple names
    // and their imports, also next to member types of those names.
    @Test
    void classLevelAnnotationsKeepTheirSimpleNamesNextToMemberTypesOfTheirNames(@TempDir final Path directory) throws Exception {
        final String code = generate("orders", config("Orders")
                .jsonXmlConfig(EntityCodeConfig.JsonXmlConfig.builder().namingPolicy(NamingPolicy.SNAKE_CASE).enumerated(EnumType.ORDINAL).build())
                .additionalClassBodySource("    public static class Table { }\n    public static class JsonXmlConfig { }\n    public enum EnumType { A }\n"
                        + "    public enum NamingPolicy { B }\n    private EnumType enumType = EnumType.A;\n"
                        + "    private NamingPolicy policy = NamingPolicy.B;\n")
                .build());

        assertTrue(code.contains("@JsonXmlConfig(namingPolicy = NamingPolicy.SNAKE_CASE, enumerated = EnumType.ORDINAL)\n@Table(name = \"orders\")\n"), code);

        for (final String imported : List.of("com.landawn.abacus.annotation.Table", "com.landawn.abacus.annotation.JsonXmlConfig",
                "com.landawn.abacus.util.EnumType", "com.landawn.abacus.util.NamingPolicy")) {
            assertTrue(code.contains("import " + imported + ";"), code);
        }

        final Class<?> cls = compileAndLoad(directory, code);
        assertEquals("orders", cls.getAnnotation(com.landawn.abacus.annotation.Table.class).name());
        assertEquals(EnumType.ORDINAL, cls.getAnnotation(com.landawn.abacus.annotation.JsonXmlConfig.class).enumerated());
        assertEquals(NamingPolicy.SNAKE_CASE, cls.getAnnotation(com.landawn.abacus.annotation.JsonXmlConfig.class).namingPolicy());
        assertEquals(PACKAGE + ".Orders$EnumType", cls.getDeclaredField("enumType").getType().getName());
    }

    // An import of the built-in annotation that classNamesToImport requests is kept (unused); a member type of a nested
    // type shadows nothing in the generated fields; and the qualified name is still checked against the class name.
    @Test
    void requestedImportsNestedMembersAndObscuringClassNames(@TempDir final Path directory) throws Exception {
        String code = generate("orders",
                config("Orders").classNamesToImport(List.of("com.landawn.abacus.annotation.Id"))
                        .additionalClassBodySource("    public static class Id { long a; }\n")
                        .build());
        assertTrue(code.contains("import com.landawn.abacus.annotation.Id;"), code);
        assertTrue(code.contains("    @com.landawn.abacus.annotation.Id\n"), code);
        compileAndLoad(directory, code);

        code = generate("orders",
                config("Orders").readOnlyFields(List.of("kind"))
                        .additionalClassBodySource(
                                "    public static class Keys { public static class Id { } public @interface ReadOnly { } public static class Column { } }\n")
                        .build());
        assertTrue(code.contains("    @Id\n    @Column(name = \"ID\")\n    private long id;"), code);
        assertTrue(code.contains("    @ReadOnly\n    @Column(name = \"KIND\")"), code);
        Class<?> cls = compileAndLoad(directory, code);
        assertNotNull(cls.getDeclaredField("kind").getAnnotation(com.landawn.abacus.annotation.ReadOnly.class));

        // A member type of another name changes nothing.
        code = generate("orders", config("Orders").additionalClassBodySource("    public static class Identity { }\n").build());
        assertTrue(code.contains("    @Id\n    @Column(name = \"ID\")\n    private long id;"), code);
        cls = compileAndLoad(directory, code);
        assertNotNull(cls.getDeclaredField("id").getAnnotation(com.landawn.abacus.annotation.Id.class));

        final EntityCodeConfig obscuring = EntityCodeConfig.builder().className("com").additionalClassBodySource("    public static class Id { }\n").build();
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate("orders", obscuring));
        assertTrue(failure.getMessage().contains("Generated class name 'com' obscures the package of annotation 'com.landawn.abacus.annotation."),
                failure.getMessage());
    }
}
