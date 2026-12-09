package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import javax.tools.ToolProvider;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping;

/**
 * Entity code generation: self-qualified member type names ({@code user.Address} in a class {@code user} declaring
 * {@code Address}), built-in import pruning by exact annotation name, and primary-key metadata without usable rows.
 */
class JdbcCodeGenerationSelfQualifiedTypeTest extends JdbcCodeGenerationUtilTestSupport {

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

    // BUG FIX (false rejection): a qualified type whose first segment is the generated class itself names a member type of
    // that class (valid Java), but was rejected as "Generated class name 'user' obscures the package of type 'user.Address'".
    @Test
    void selfQualifiedMemberTypeOfAnAdditionalFieldIsAccepted(@TempDir final Path directory) throws IOException {
        final String body = "private user.Address address;\npublic static class Address { }";
        final EntityCodeConfig config = EntityCodeConfig.builder().className("user").generateCopyMethod(true).additionalClassBodySource(body).build();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("public class user"), code);
        assertTrue(code.contains(body), code);
        assertCompiles(directory, "user", code);
    }

    @Test
    void selfQualifiedMemberTypeOfAGeneratedFieldFromTheTypeConverterIsAccepted(@TempDir final Path directory) throws IOException {
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("user")
                .additionalClassBodySource("public static class Address { }")
                .fieldTypeConverter((entity, field, column, className) -> "status".equals(column) ? "java.util.List<user.Address>" : className)
                .build();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("private java.util.List<user.Address> status;"), code);
        assertCompiles(directory, "user", code);
    }

    // Without a member type of that name, the class name really obscures the package: still rejected.
    @Test
    void qualifiedTypeWithoutSuchMemberTypeIsStillRejected() {
        final EntityCodeConfig additional = EntityCodeConfig.builder()
                .className("user")
                .additionalClassBodySource("private user.Address address;\npublic static class Street { }\nvoid m() { class Address { } }")
                .build();
        final IllegalArgumentException additionalFailure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, additional));
        assertTrue(
                additionalFailure.getMessage()
                        .contains("Generated class name 'user' obscures the package of type 'user.Address' used by additional field 'address'"),
                additionalFailure.getMessage());

        final EntityCodeConfig converted = EntityCodeConfig.builder()
                .className("user")
                .fieldTypeConverter((entity, field, column, className) -> "status".equals(column) ? "user.Address" : className)
                .build();
        final IllegalArgumentException convertedFailure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, converted));
        assertTrue(
                convertedFailure.getMessage()
                        .contains("Generated class name 'user' obscures the package of type 'user.Address' used by generated field 'status'"),
                convertedFailure.getMessage());

        // A member type only shields its own name.
        final EntityCodeConfig otherMember = EntityCodeConfig.builder()
                .className("user")
                .additionalClassBodySource("private user.Other other;\npublic static class Address { }")
                .build();
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, otherMember));
    }

    // A customFieldMappings type is a compiled class whose package the class name obscures; a member type of the same simple
    // name would hide it, so it is still rejected.
    @Test
    void customFieldMappingClassIsStillRejectedWhenTheBodyDeclaresAMemberOfItsName() {
        final String obscuredPackage = Address.class.getPackageName();
        final String className = obscuredPackage.substring(0, obscuredPackage.indexOf('.'));
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .packageName(obscuredPackage)
                .className(className)
                .additionalClassBodySource("public static class landawn { }")
                .customFieldMappings(List.of(new FieldMapping("status", null, Address.class)))
                .build();

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
        assertTrue(failure.getMessage().contains("obscures the package of type '" + Address.class.getCanonicalName() + "' used by generated field 'status'"),
                failure.getMessage());
    }

    public static final class Address {
    }

    // The Type import is kept only for an @Type annotation: @TypeAlias is another annotation.
    @Test
    void bodyAnnotationStartingWithTypeDoesNotKeepTheTypeImport() {
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("OrderHistory")
                .classNamesToImport(List.of("com.acme.TypeAlias"))
                .additionalClassBodySource("@TypeAlias(\"x\") private String alias;")
                .build();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("import com.acme.TypeAlias;"), code);
        assertFalse(code.contains("import com.landawn.abacus.annotation.Type;"), code);

        final String withType = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource("@Type(name = \"x\") private String typed;").build());
        assertTrue(withType.contains("import com.landawn.abacus.annotation.Type;"), withType);
    }

    // A requested type named JoinedBy owns the simple name: the built-in JoinedBy import is dropped although the body uses @JoinedBy.
    @Test
    void requestedJoinedByImportReplacesTheBuiltInOne() {
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("OrderHistory")
                .classNamesToImport(List.of("com.acme.JoinedBy"))
                .additionalClassBodySource("@JoinedBy(\"id=orderId\") private List<String> items;")
                .build();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("import com.acme.JoinedBy;"), code);
        assertFalse(code.contains("import com.landawn.abacus.annotation.JoinedBy;"), code);

        final String builtIn = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .className("OrderHistory")
                        .additionalClassBodySource("@JoinedBy(\"id=orderId\") private List<String> items;")
                        .build());
        assertTrue(builtIn.contains("import com.landawn.abacus.annotation.JoinedBy;"), builtIn);
    }

    // getPrimaryKeys may return null (some drivers/proxies): no id is detected and generation proceeds.
    @Test
    void nullPrimaryKeyResultSetDetectsNoId() throws SQLException {
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(null);

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, null);

        assertFalse(code.contains("@Id"), code);
        assertTrue(code.contains("private long id;"), code);
    }

    // A primary-key row with a null or empty COLUMN_NAME is skipped; the other rows still mark their columns.
    @Test
    void primaryKeyRowsWithoutColumnNameAreSkipped() throws SQLException {
        final ResultSet pkRs = Mockito.mock(ResultSet.class);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(true, true, true, false);
        when(pkRs.getString("COLUMN_NAME")).thenReturn(null, "", "id");

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, null);

        assertEquals(1, code.split("@Id\n", -1).length - 1, code);
        final int idAnnotation = code.indexOf("@Id\n");
        assertEquals(code.indexOf("private long id;"), code.indexOf("private", idAnnotation), code);

        final ResultSet blankOnly = Mockito.mock(ResultSet.class);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(blankOnly);
        when(blankOnly.next()).thenReturn(true, true, false);
        when(blankOnly.getString("COLUMN_NAME")).thenReturn(null, "");

        final String noId = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, null);
        assertFalse(noId.contains("@Id"), noId);
    }
}
