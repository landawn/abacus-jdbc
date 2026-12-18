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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;

/**
 * A generated class named like a Lombok annotation the generator emits (the default class {@code Data} of a table named
 * {@code data}, or {@code Builder}/{@code Accessors}) can't import that annotation (JLS 7.5.1). It used to be rejected;
 * the annotation is now emitted fully qualified, as {@code Table}/{@code Column}/{@code Id} already were.
 */
class JdbcCodeGenerationUtilLombokNamedClassTest extends JdbcCodeGenerationUtilTestSupport {

    private static final String QUERY = "SELECT * FROM order_history WHERE 1 > 2";

    @BeforeEach
    void setUpMetadata() throws SQLException {
        setupFullGenerateEntityClassMock();
        final ResultSet pkRs = Mockito.mock(ResultSet.class);
        when(databaseMetaData.getPrimaryKeys(null, null, "data")).thenReturn(pkRs);
    }

    /** Compiles the source with Lombok and returns the compiler output, empty if it compiled. */
    private static String compile(final Path directory, final String className, final String code) throws IOException {
        final Path source = directory.resolve(className + ".java");
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());

        return exitCode == 0 ? "" : diagnostics.toString(StandardCharsets.UTF_8);
    }

    @Test
    void aTableNamedDataGeneratesClassDataWithQualifiedLombokData(@TempDir final Path directory) throws IOException {
        final String code = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "data", QUERY, null);

        assertTrue(code.contains("@lombok.Data\n@NoArgsConstructor\n@AllArgsConstructor\n@Table(name = \"data\")\npublic class Data {"), code);
        assertFalse(code.contains("import lombok.Data;"), code);
        assertTrue(code.contains("import lombok.NoArgsConstructor;"), code);
        assertEquals("", compile(directory, "Data", code), code);
    }

    @Test
    void classesNamedBuilderAndAccessorsCompile(@TempDir final Path directory) throws IOException {
        final String builder = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                EntityCodeConfig.builder().className("Builder").generateBuilder(true).generateChainAccessors(true).build());

        assertTrue(builder.contains("@lombok.Builder\n@Data\n"), builder);
        assertFalse(builder.contains("import lombok.Builder;"), builder);
        assertEquals("", compile(directory, "Builder", builder), builder);

        final String accessors = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                EntityCodeConfig.builder().className("Accessors").generateChainAccessors(true).build());

        assertTrue(accessors.contains("@lombok.experimental.Accessors(chain = true)\n"), accessors);
        assertFalse(accessors.contains("import lombok.experimental.Accessors;"), accessors);
        assertEquals("", compile(directory, "Accessors", accessors), accessors);
    }

    @Test
    void theCollisionIsStillReportedWhenTheImportIsRequestedOrTheBodyUsesTheName() {
        final IllegalArgumentException requested = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil
                .generateEntityClassByQuery(connection, "data", QUERY, EntityCodeConfig.builder().classNamesToImport(List.of("lombok.Data")).build()));
        assertTrue(requested.getMessage().contains("collides with the imported type 'lombok.Data'"), requested.getMessage());

        // In class Builder, "@Builder.Default" can only mean Lombok's annotation if lombok.Builder is imported, which the
        // class name forbids: the collision is reported instead of emitting source in which it names the class itself.
        final IllegalArgumentException bodyUse = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                        EntityCodeConfig.builder()
                                .className("Builder")
                                .generateBuilder(true)
                                .additionalClassBodySource("    @Builder.Default\n    private int count = 1;")
                                .build()));
        assertTrue(bodyUse.getMessage().contains("collides with the imported type 'lombok.Builder'"), bodyUse.getMessage());
    }

    private void assertCollision(final String lombokClassName, final EntityCodeConfig config) {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY, config));
        assertTrue(e.getMessage().contains("collides with the imported type '" + lombokClassName + "'"), e.getMessage());
    }

    // The body's bare annotation names the generated class whether or not the generator emits that Lombok annotation itself.
    @Test
    void aBodyUseOfANotEmittedLombokAnnotationNamedLikeTheClassIsStillReported() {
        assertCollision("lombok.Builder",
                EntityCodeConfig.builder()
                        .className("Builder")
                        .generateBuilder(false)
                        .additionalClassBodySource("    @Builder\n    public static Builder of(final long id) {\n        return new Builder();\n    }")
                        .build());

        assertCollision("lombok.Builder",
                EntityCodeConfig.builder()
                        .className("Builder")
                        .generateBuilder(false)
                        .additionalClassBodySource("    @Builder.Default\n    private int count = 1;")
                        .build());

        assertCollision("lombok.experimental.Accessors",
                EntityCodeConfig.builder()
                        .className("Accessors")
                        .generateChainAccessors(false)
                        .additionalClassBodySource("    @Accessors(fluent = true)\n    private String nickname;")
                        .build());

        // @AllArgsConstructor is not emitted when every generated field begins with '$' and the body adds no field.
        assertCollision("lombok.AllArgsConstructor",
                EntityCodeConfig.builder()
                        .className("AllArgsConstructor")
                        .fieldNameConverter((table, column) -> "$" + column.replace("_", ""))
                        .additionalClassBodySource("    @AllArgsConstructor\n    static class Pair {\n        int left;\n    }")
                        .build());
    }

    // @Data and @NoArgsConstructor are always emitted; their bare use in the body of a class of that name still collides.
    @Test
    void aBodyUseOfAnAlwaysEmittedLombokAnnotationNamedLikeTheClassIsReported() {
        assertCollision("lombok.Data",
                EntityCodeConfig.builder().className("Data").additionalClassBodySource("    @Data\n    static class Inner {\n        int x;\n    }").build());

        assertCollision("lombok.NoArgsConstructor",
                EntityCodeConfig.builder()
                        .className("NoArgsConstructor")
                        .additionalClassBodySource("    @NoArgsConstructor\n    static class Inner {\n        int x;\n    }")
                        .build());
    }

    @Test
    void aQualifiedAnnotationMayBelongToTheGeneratedClass(@TempDir final Path directory) throws IOException {
        final String code = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                EntityCodeConfig.builder()
                        .className("Builder")
                        .generateBuilder(false)
                        .additionalClassBodySource("    public @interface Marker {}\n    @Builder.Marker public void example() {}")
                        .build());

        assertFalse(code.contains("import lombok.Builder;"), code);
        assertEquals("", compile(directory, "Builder", code), code);
    }

    // Without a bare use in the body, or with a qualified one, a class named like a not-emitted annotation still compiles.
    @Test
    void aClassNamedLikeANotEmittedAnnotationCompilesWithoutABareBodyUse(@TempDir final Path directory) throws IOException {
        final String builder = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                EntityCodeConfig.builder().className("Builder").generateBuilder(false).additionalClassBodySource("    private int count = 1;").build());

        assertFalse(builder.contains("lombok.Builder"), builder);
        assertEquals("", compile(Files.createDirectory(directory.resolve("builder")), "Builder", builder), builder);

        final String accessors = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                EntityCodeConfig.builder()
                        .className("Accessors")
                        .generateChainAccessors(false)
                        .additionalClassBodySource("    @lombok.experimental.Accessors(fluent = true)\n    private String nickname;")
                        .build());

        assertFalse(accessors.contains("import lombok.experimental.Accessors;"), accessors);
        assertEquals("", compile(Files.createDirectory(directory.resolve("accessors")), "Accessors", accessors), accessors);
    }
}
