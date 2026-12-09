package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import javax.tools.ToolProvider;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping;

/**
 * BUG FIX (since 4.10.0, wrong field type): a generated field of a {@code java.lang} type was emitted by its simple name also
 * when a member type of the additional body or a type imported through {@code classNamesToImport} has that simple name, so the
 * field silently took the user's type. It is now emitted qualified ({@code java.lang.String}) in that case, and keeps the
 * column's type; otherwise the simple name is kept.
 */
class JdbcCodeGenerationShadowedJavaLangTypeTest extends JdbcCodeGenerationUtilTestSupport {

    // The mock columns: id BIGINT (java.lang.Long), created_at TIMESTAMP, status VARCHAR (java.lang.String).
    @BeforeEach
    void setUpMetadata() throws SQLException {
        setupFullGenerateEntityClassMock();
    }

    private static EntityCodeConfig.EntityCodeConfigBuilder builder(final String body) {
        return EntityCodeConfig.builder().packageName("com.landawn.abacus.jdbc").className("OrderHistory").additionalClassBodySource(body);
    }

    private String generate(final EntityCodeConfig config) {
        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
    }

    /** Compiles the generated class (with Lombok) and the given other sources, and loads the generated class. */
    private static Class<?> compileAndLoad(final Path directory, final String code, final String... otherSources) throws Exception {
        final Path out = directory.resolve("out");
        final List<String> args = new ArrayList<>(List.of("-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", out.toString()));
        final Path source = directory.resolve("src/com/landawn/abacus/jdbc/OrderHistory.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, code, StandardCharsets.UTF_8);
        args.add(source.toString());

        for (int i = 0; i < otherSources.length; i += 2) {
            final Path other = directory.resolve("src").resolve(otherSources[i]);
            Files.createDirectories(other.getParent());
            Files.writeString(other, otherSources[i + 1], StandardCharsets.UTF_8);
            args.add(other.toString());
        }

        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = ToolProvider.getSystemJavaCompiler().run(null, diagnostics, diagnostics, args.toArray(new String[0]));
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);

        final URLClassLoader loader = new URLClassLoader(new URL[] { out.toUri().toURL() }, JdbcCodeGenerationShadowedJavaLangTypeTest.class.getClassLoader());
        return Class.forName("com.landawn.abacus.jdbc.OrderHistory", false, loader);
    }

    @ParameterizedTest
    @ValueSource(strings = { "public static class String { }", "enum String { A }", "private int other; interface String { }" })
    void aStringFieldKeepsItsTypeWhenTheBodyDeclaresAStringType(final String body, @TempDir final Path directory) throws Exception {
        final String code = generate(builder(body).build());

        assertTrue(code.contains("private java.lang.String status;"), code);
        assertEquals(String.class, compileAndLoad(directory, code).getDeclaredField("status").getType());
    }

    @Test
    void aStringFieldKeepsItsTypeWhenAnotherStringTypeIsImported(@TempDir final Path directory) throws Exception {
        final String code = generate(builder(null).classNamesToImport(List.of("com.example.String")).generateBuilder(true).build());

        assertTrue(code.contains("import com.example.String;"), code);
        assertTrue(code.contains("private java.lang.String status;"), code);
        assertEquals(String.class,
                compileAndLoad(directory, code, "com/example/String.java", "package com.example;\n\npublic class String {\n}\n").getDeclaredField("status")
                        .getType());
    }

    // A boxed type, and the customFieldMappings types (also arrays and nested java.lang types).
    @Test
    void boxedArrayAndNestedJavaLangTypesAreQualifiedWhenShadowed(@TempDir final Path directory) throws Exception {
        final String body = "public static class Long { }\npublic static class Integer { }\npublic static class String { }\npublic static class Character { }";
        final EntityCodeConfig config = builder(body).useBoxedTypes(true)
                .customFieldMappings(List.of(new FieldMapping("created_at", "count", Integer.class), new FieldMapping("status", "tags", String[].class)))
                .build();

        String code = generate(config);

        assertTrue(code.contains("private java.lang.Long id;"), code);
        assertTrue(code.contains("private java.lang.Integer count;"), code);
        assertTrue(code.contains("private java.lang.String[] tags;"), code);

        final Class<?> cls = compileAndLoad(directory, code);
        assertEquals(Long.class, cls.getDeclaredField("id").getType());
        assertEquals(Integer.class, cls.getDeclaredField("count").getType());
        assertEquals(String[].class, cls.getDeclaredField("tags").getType());

        config.setCustomFieldMappings(List.of(new FieldMapping("status", "script", Character.UnicodeScript.class)));
        code = generate(config);
        assertTrue(code.contains("private java.lang.Character.UnicodeScript script;"), code);
    }

    // A converter's result follows the names it receives: a simple java.lang name means the java.lang type, and a
    // qualified name of the shadowing type selects it.
    @Test
    void aConverterResultIsQualifiedWhenShadowed(@TempDir final Path directory) throws Exception {
        final EntityCodeConfig config = builder("public static class String { }")
                .fieldTypeConverter(
                        (entity, field, column, type) -> "id".equals(field) ? "java.lang.String" : "status".equals(field) ? "OrderHistory.String" : type)
                .build();

        final String code = generate(config);

        assertTrue(code.contains("private java.lang.String id;"), code);
        assertTrue(code.contains("private OrderHistory.String status;"), code);

        final Class<?> cls = compileAndLoad(directory, code);
        assertEquals(String.class, cls.getDeclaredField("id").getType());
        assertEquals("com.landawn.abacus.jdbc.OrderHistory$String", cls.getDeclaredField("status").getType().getName());
    }

    // The String constants of the property-name interface can't be of the user's String type.
    @Test
    void thePropertyNameConstantsAreQualifiedWhenStringIsShadowed(@TempDir final Path directory) throws Exception {
        final String code = generate(builder("public static class String { }").generatePropNameTable(true).build());

        assertTrue(code.contains("java.lang.String status = \"status\";"), code);
        compileAndLoad(directory, code);
    }

    // Unshadowed (also when classNamesToImport imports the java.lang type itself, or a nested or other type), the simple
    // names are kept.
    @Test
    void simpleNamesAreKeptWhileNotShadowed() {
        for (final List<String> imports : List.of(List.of("java.lang.String"), List.of(" java.lang.String "), List.of("com.example.MyString"),
                List.of("com.example.*"), List.of("java.util.Map.Entry"))) {
            final String code = generate(
                    builder("public static class MyString { }\npublic static class Nested { public static class String { } }").classNamesToImport(imports)
                            .generatePropNameTable(true)
                            .build());

            assertTrue(code.contains("private String status;"), code);
            assertTrue(code.contains("        String status = \"status\";"), code);
            assertFalse(code.contains("private java.lang.String") || code.contains("java.lang.String status ="), code);
        }
    }
}
