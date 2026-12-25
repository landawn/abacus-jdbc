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
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping;
import com.landawn.abacus.util.Dataset;

/**
 * A lower-case member type of the additional body obscures the package of that name, unless the qualified name denotes a
 * type nested in the member type: {@code address.Kind} next to {@code class address { enum Kind { A } }} compiles.
 */
class JdbcCodeGenerationNestedMemberTypeTest extends JdbcCodeGenerationUtilTestSupport {

    @BeforeEach
    void setUpMetadata() throws SQLException {
        setupFullGenerateEntityClassMock();
    }

    private String generate(final String statusType, final String body) {
        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .className("OrderHistory")
                        .fieldTypeConverter((entity, field, column, type) -> "status".equals(column) ? statusType : type)
                        .additionalClassBodySource(body)
                        .build());
    }

    @ParameterizedTest
    @ValueSource(strings = { "address.Kind", "address . Kind[]", "java.util.List<address.Kind>" })
    void aTypeNestedInAMemberTypeIsAccepted(final String type, @TempDir final Path directory) throws IOException {
        assertCompiles(type, generate(type, "public static class address {\n    private int no;\n\n    public enum Kind { A }\n}"), directory);
    }

    private static void assertCompiles(final String type, final String code, final Path directory) throws IOException {
        assertCompiles("OrderHistory", type, code, directory);
    }

    private static void assertCompiles(final String className, final String type, final String code, final Path directory) throws IOException {
        assertTrue(code.contains("private " + type + " status;"), code);

        final Path source = directory.resolve(className + ".java");
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, diagnostics.toString(StandardCharsets.UTF_8));
    }

    @ParameterizedTest
    @ValueSource(strings = { "address.Kind.Code", "java.util.Map<address.Kind, address . /* c */ Kind . Code[]>", "address.Geo.Point.Axis", "address.Geo" })
    void aTypeNestedMoreDeeplyIsAccepted(final String type, @TempDir final Path directory) throws IOException {
        assertCompiles(type, generate(type, """
                public static class address {
                    public enum Kind {
                        A { @Override public String toString() { return "Code {"; } }, B;

                        public interface Code { }
                    }

                    public record Geo(int x) {
                        public static class Point { public enum Axis { X } }
                    }
                }"""), directory);
    }

    @Test
    void inheritedMembersAreValidAtAnyDepth(@TempDir final Path directory) throws IOException {
        final String type = "java.util.Map<address.Kind.Code, address.Kind.Value.Tag>";
        assertCompiles(type, generate(type, """
                public static class Base<T> { public enum Code { A } }
                public interface Flags { class Value { public enum Tag { X } } }
                public static class address {
                    static class Parent extends Base<String> { }
                    public static class Kind extends Parent implements Flags { }
                }"""), directory);
    }

    @Test
    void inheritedPublicTypesOfCompiledBasesAreAccepted(@TempDir final Path directory) throws IOException {
        final String type = "address.Kind.State";
        assertCompiles(type, generate(type, "public static class address { public static class Kind extends Thread { } }"), directory);
    }

    @Test
    void compiledSuperinterfacesSupplyMemberTypes(@TempDir final Path directory) throws IOException {
        final String type = "address.Kind.Entry<String, String>";
        assertCompiles(type, generate(type, """
                public static class address {
                    public interface Kind extends java.util.SortedMap<String, String> { }
                }"""), directory);
    }

    @Test
    void sealedMemberInheritsEntryFromAnImportedMapBeforeThePermitsClause(@TempDir final Path directory) throws IOException {
        final String type = "address.Entry<String, String>";
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .className("OrderHistory")
                        .classNamesToImport(List.of("java.util.List", "java.util.SortedMap"))
                        .fieldTypeConverter((entity, field, column, original) -> "status".equals(column) ? type : original)
                        .additionalClassBodySource("""
                                public sealed interface address extends SortedMap<String, /* value */ List<String>> permits LocalAddress { }
                                public non-sealed interface LocalAddress extends address { }
                                """)
                        .build());

        assertCompiles(type, code, directory);
    }

    @Test
    void qualifiedBaseCanUseTheSameInheritedMemberAlongTwoPaths(@TempDir final Path directory) throws IOException {
        final String type = "address.Kind.Code";
        assertCompiles(type, generate(type, """
                public interface Base { class Inner { public enum Code { X } } }
                public interface Left extends Base { }
                public interface Right extends Base { }
                public static class Derived implements Left, Right { }
                public static class address { public static class Kind extends Derived.Inner { } }"""), directory);
    }

    @Test
    void independentDeclarationsAreAmbiguousUnlessHiddenLocally(@TempDir final Path directory) throws IOException {
        final String type = "address.Kind.Code";
        final String body = """
                public interface Left { enum Code { X } }
                public interface Right { enum Code { Y } }
                public static class address { public static class Kind implements Left, Right { %s } }""";
        assertThrows(IllegalArgumentException.class, () -> generate(type, body.formatted("")));
        assertCompiles(type, generate(type, body.formatted("public enum Code { Z }")), directory);
    }

    @Test
    void invalidInheritanceDoesNotSupplyAMissingMember() {
        for (final String base : List.of("static class Base<T extends Number> { }", "static class Base { private enum Code { X } }",
                "static class Base extends Other { } static class Other extends Base { }")) {
            assertThrows(IllegalArgumentException.class,
                    () -> generate("address.Kind.Code", base + " static class address { static class Kind extends Base { } }"));
        }
    }

    @Test
    void aParameterizedQualifierDoesNotEndTheName(@TempDir final Path directory) throws IOException {
        final String body = "public static class address { public static class Box<T> { public class Present { } } }";
        final String valid = "address.Box<java.util.List<String>>.Present";
        assertCompiles(valid, generate(valid, body), directory);
        for (final String type : List.of("address.Box<String>.Missing", "address.Box<java.util.List<String>> /* c */ . Missing",
                "address.Box<@A(value = 1 > 0) String>.Missing", "address.Box<address.Box<String>.Missing>.Present", "address.Box<String>.Present.Missing")) {
            assertThrows(IllegalArgumentException.class, () -> generate(type, body), type);
        }
        assertThrows(IllegalArgumentException.class, () -> generate("address<String>.Missing", "static class address<T> { }"));
    }

    @Test
    void aSelfQualifiedParameterizedMemberCanInheritItsLastSegment(@TempDir final Path directory) throws IOException {
        final String type = "address.Box<String>.Value";
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("address")
                .fieldTypeConverter((entity, field, column, declared) -> "status".equals(column) ? type : declared)
                .additionalClassBodySource("public static class Base<T> { public class Value { } }\npublic static class Box<T> extends Base<T> { }")
                .build();
        assertCompiles("address", type, JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config), directory);
    }

    @Test
    void selfQualifiedNamesRequireEveryMember() {
        for (final String type : List.of("com.acme.Money", "com.acme<String>.Money", "java.util.List<com.acme.Money>")) {
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .className("com")
                    .fieldTypeConverter((entity, field, column, declared) -> "status".equals(column) ? type : declared)
                    .additionalClassBodySource("public static class acme<T> { }")
                    .build();
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
            assertTrue(e.getMessage().contains("obscures the package of type '" + type + "'"), e.getMessage());
        }
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("com")
                .additionalClassBodySource("static class acme { }\nprivate com.acme.Money amount;")
                .build();
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
    }

    /** A mapped class is a compiled type, so it can't be the type nested in the member type, whatever the member type declares. */
    @Test
    void theClassOfAFieldMappingNeverDenotesANestedType() {
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("OrderHistory")
                .customFieldMappings(List.of(new FieldMapping("status", "status", Dataset.class)))
                .additionalClassBodySource("static class com { static class landawn { } }")
                .build();

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
        assertTrue(failure.getMessage()
                .startsWith("Additional member type 'com' in entity class 'OrderHistory' obscures the package of type of generated field 'status' "
                        + "'com.landawn.abacus.util.Dataset'"),
                failure.getMessage());
    }

    /** The names may stand inside type arguments, where the first one can be a nested type and a later one not. */
    @Test
    void everyQualifiedNameOfATypeIsChecked() {
        final String body = "static class com { static class acme { enum Kind { A } } }";

        assertTrue(generate("java.util.List<com.acme.Kind>", body).contains("private java.util.List<com.acme.Kind> status;"));
        for (final String type : new String[] { "java.util.Map<com.acme.Kind, com.acme.Money>", "com.acme.Kind.Money", "com.acme.Money.Kind" }) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(type, body), type);
            assertTrue(failure.getMessage().contains("obscures the package of type of generated field 'status' '" + type + "'"), failure.getMessage());
        }
    }

    @Test
    void aPackageObscuredByAMemberTypeIsStillRejected() {
        for (final String body : new String[] { "static class java2 { }\nstatic class com { enum Kind { A } }", "static class com { }",
                "static class com { static class Other { static class acme { } } }",
                // The name is a nested type only as a whole: Money is missing, is declared elsewhere, or is no type.
                "static class com { static class acme { } }", "static class com { static class acme { enum Other { A } } }",
                "static class com { static class acme { } static class Money { } }", "static class com { static class acme { int Money; void Money() { } } }",
                "static class com { static class acme { static class Other { static class Money { } } } }", "static class com { interface acme; }" }) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate("com.acme.Money", body));
            assertTrue(failure.getMessage()
                    .startsWith("Additional member type 'com' in entity class 'OrderHistory' obscures the package of type of generated field 'status' "
                            + "'com.acme.Money'"),
                    failure.getMessage());
        }
    }
}
