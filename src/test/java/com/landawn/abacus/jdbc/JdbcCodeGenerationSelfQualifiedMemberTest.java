package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;

import javax.tools.ToolProvider;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;

/**
 * Entity code generation: the obscured-package check of a generated class name does not read the arguments of a type
 * annotation as type names ({@code @A(user.MAX)}, {@code @C(user.class)} compile in a class {@code user}), and counts the
 * generated property-name interface {@code x} and Lombok builder class {@code <className>Builder} as member types of the
 * class ({@code user.x}, {@code user.userBuilder} compile).
 */
class JdbcCodeGenerationSelfQualifiedMemberTest extends JdbcCodeGenerationUtilTestSupport {

    private static final String INT_ANNOTATION = "@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE) public @interface A { int value(); }";
    private static final String CLASS_ANNOTATION = "@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE) public @interface C { Class<?> value(); }";

    @BeforeEach
    void setUpMetadata() throws SQLException {
        setupFullGenerateEntityClassMock();
    }

    private static void assertCompiles(final Path directory, final String className, final String code) throws IOException {
        final Path source = directory.resolve(className + ".java");
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = ToolProvider.getSystemJavaCompiler()
                .run(null, diagnostics, diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                        "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
    }

    private String generateUser(final String body, final boolean generatePropNameTable, final boolean generateBuilder) {
        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .className("user")
                        .generateCopyMethod(true)
                        .generatePropNameTable(generatePropNameTable)
                        .generateBuilder(generateBuilder)
                        .additionalClassBodySource(body)
                        .build());
    }

    private void assertObscures(final String body, final String fieldName, final boolean generatePropNameTable, final boolean generateBuilder) {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateUser(body, generatePropNameTable, generateBuilder));
        assertTrue(failure.getMessage().contains("Generated class name 'user' obscures the package of type")
                && failure.getMessage().contains("used by additional field '" + fieldName + "'"), failure.getMessage());
    }

    @Test
    void selfQualifiedConstantInATypeAnnotationArgumentIsAccepted(@TempDir final Path directory) throws IOException {
        final String code = generateUser("private java.util.List<@A(user.MAX) String> names;\npublic static final int MAX = 1;\n" + INT_ANNOTATION, false,
                false);

        assertTrue(code.contains("private java.util.List<@A(user.MAX) String> names;"), code);
        assertCompiles(directory, "user", code);
    }

    @Test
    void selfClassLiteralInATypeAnnotationArgumentIsAccepted(@TempDir final Path directory) throws IOException {
        final String code = generateUser("private java.util.List<@C(user.class) String> names;\n" + CLASS_ANNOTATION, false, false);

        assertCompiles(directory, "user", code);

        // Also with whitespace and a comment, and before a self-qualified member type.
        final String spaced = generateUser(
                "private java.util.List<user. @C( user /* c */ .class ) Address> names;\npublic static class Address { }\n" + CLASS_ANNOTATION, false, false);
        assertCompiles(directory, "user", spaced);
    }

    // The annotation's own name, and a type after the arguments, are still checked.
    @Test
    void annotationNameAndTypesAfterTheArgumentsAreStillChecked() {
        assertObscures("private java.util.List<@user.B(1) String> names;", "names", false, false);
        assertObscures("private java.util.List<@A(user.MAX) user.Address> names;\npublic static final int MAX = 1;\n" + INT_ANNOTATION, "names", false, false);
        assertObscures("private java.util.Map<@A(1) String, user.Address> names;\n" + INT_ANNOTATION, "names", false, false);
    }

    @Test
    void generatedPropertyNameInterfaceAndBuilderAreMemberTypes(@TempDir final Path directory) throws IOException {
        final String code = generateUser("private static java.util.List<user.x> a;\nprivate static user.userBuilder b;", true, true);

        assertTrue(code.contains("public interface x"), code);
        assertTrue(code.contains("@Builder"), code);
        assertCompiles(directory, "user", code);
    }

    // Without the generated member type, the qualified name is taken for an obscured package, as before.
    @Test
    void notGeneratedPropertyNameInterfaceOrBuilderIsNoMemberType() {
        assertObscures("private static java.util.List<user.x> a;", "a", false, true);
        assertObscures("private static user.userBuilder b;", "b", true, false);
    }
}
