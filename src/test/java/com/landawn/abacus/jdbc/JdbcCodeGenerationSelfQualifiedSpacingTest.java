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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;

/**
 * Entity code generation: the obscured-package check of a generated class name reads a qualified type name as Java does,
 * with whitespace and comments around the {@code '.'} and type annotations after it. A self-qualified member type name
 * written {@code user. Address} or {@code user.@A Address} was rejected (valid Java), and {@code user .Address} was not
 * checked at all (uncompilable output accepted when the class declares no member type {@code Address}).
 */
class JdbcCodeGenerationSelfQualifiedSpacingTest extends JdbcCodeGenerationUtilTestSupport {

    private static final String TYPE_USE_ANNOTATION = "@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE) public @interface A { }";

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

    private String generateUser(final String body) {
        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className("user").generateCopyMethod(true).additionalClassBodySource(body).build());
    }

    private void assertObscuresAddress(final String body) {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateUser(body));
        assertTrue(failure.getMessage().contains("Generated class name 'user' obscures the package of type")
                && failure.getMessage().contains("used by additional field 'address'"), failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = { "user.Address address;", "@Deprecated private user.Address address;", "private user.Address\n address;",
            "private int other; user.Address address;", "java.util.List<user.Address> address;" })
    void qualifiedTypesAreCheckedAcrossWholeFieldDeclarations(final String body) {
        assertObscuresAddress(body);
    }

    @Test
    void annotatedMultilineFieldMayUseAnActualMemberType(@TempDir final Path directory) throws IOException {
        final String code = generateUser("@Deprecated user.Address\n address;\npublic static class Address { }");
        assertTrue(code.contains("copy.address = this.address;"), code);
        assertCompiles(directory, "user", code);
    }

    @Test
    void memberTypeAfterWhitespaceFollowingTheDotIsAccepted(@TempDir final Path directory) throws IOException {
        final String code = generateUser("private user. Address address;\npublic static class Address { }");

        assertTrue(code.contains("private user. Address address;"), code);
        assertCompiles(directory, "user", code);
    }

    @Test
    void memberTypeAfterWhitespaceAndCommentsAroundTheDotIsAccepted(@TempDir final Path directory) throws IOException {
        final String code = generateUser("private user /* outer */ . /* member */ Address address;\npublic static class Address { }");

        assertCompiles(directory, "user", code);
    }

    @Test
    void memberTypeAfterATypeAnnotationIsAccepted(@TempDir final Path directory) throws IOException {
        final String code = generateUser("private user.@A Address address;\npublic static class Address { }\n" + TYPE_USE_ANNOTATION);

        assertTrue(code.contains("private user.@A Address address;"), code);
        assertCompiles(directory, "user", code);

        final String qualifiedAnnotation = generateUser("private user. @user.A() Address address;\npublic static class Address { }\n" + TYPE_USE_ANNOTATION);
        assertCompiles(directory, "user", qualifiedAnnotation);
    }

    // Whitespace before the dot used to skip the check: the generated source did not compile ("package user does not exist"
    // is obscured by the class user, which declares no Address).
    @Test
    void whitespaceBeforeTheDotIsCheckedWithoutSuchMemberType() {
        assertObscuresAddress("private user .Address address;");
        assertObscuresAddress("private user /* c */ .Address address;\npublic static class Street { }");
        assertObscuresAddress("private user.@A Other address;\npublic static class Address { }\n" + TYPE_USE_ANNOTATION);
        assertObscuresAddress("private java.util.List<user .Address> address;");
    }

    @Test
    void whitespaceBeforeTheDotIsAcceptedWithSuchMemberType(@TempDir final Path directory) throws IOException {
        final String code = generateUser("private user .Address address;\npublic static class Address { }");

        assertCompiles(directory, "user", code);
    }

    // A later segment of another qualified name is no leading segment, also after whitespace: java.util. user is not checked.
    @Test
    void nonLeadingSegmentIsNotChecked() {
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className("util").additionalClassBodySource("private java. util.List<String> address;").build());

        assertTrue(code.contains("private java. util.List<String> address;"), code);
    }
}
