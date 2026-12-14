package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping;

/**
 * What exempts a field from the Lombok collision check, as Lombok itself decides: its getter {@code getClass()} is skipped
 * only for a body method of that name (ignoring case) that can be called without arguments and is not annotated with
 * Lombok's {@code @Tolerate}, and its builder methods {@code wait(long)}/{@code equals(Object)} are still added to a builder
 * class the body declares unless that class declares a method of exactly that name, or a field of that name and another
 * type (which the builder method's parameter then takes).
 */
class JdbcCodeGenerationLombokExemptionTest extends JdbcCodeGenerationUtilTestSupport {

    private static final String GET_CLASS_MESSAGE = "' in entity class 'OrderHistory' causes Lombok @Data to generate getClass(), colliding with "
            + "java.lang.Object.getClass()";

    private String generate(final String body, final boolean generateBuilder) {
        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className("OrderHistory").generateBuilder(generateBuilder).additionalClassBodySource(body).build());
    }

    private String generate(final String body, final List<String> classNamesToImport) {
        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .className("OrderHistory")
                        .generateBuilder(true)
                        .classNamesToImport(classNamesToImport)
                        .additionalClassBodySource(body)
                        .build());
    }

    private String generateWithMappedColumn(final String column, final String fieldName, final Class<?> fieldType, final String body) {
        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .className("OrderHistory")
                        .generateBuilder(true)
                        .customFieldMappings(List.of(new FieldMapping(column, fieldName, fieldType)))
                        .additionalClassBodySource(body)
                        .build());
    }

    @Test
    void aMalformedAnnotationCannotHideALaterTolerateAnnotation() {
        for (final String prefix : List.of("@ ", "@invalid. ", "@@")) {
            final String body = "private String Class;\n" + prefix + "@lombok.experimental.Tolerate public Object getclass() { return null; }";
            assertRejected(body, GET_CLASS_MESSAGE);
        }
    }

    private void assertRejected(final String body, final String expectedMessageFragment) {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(body, true), body);
        assertTrue(failure.getMessage().contains(expectedMessageFragment), failure.getMessage());
    }

    /** Compiles the source with Lombok and returns the compiler output, empty if it compiled. */
    private static String compile(final Path directory, final String code) throws IOException {
        final Path source = directory.resolve("OrderHistory.java");
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        final String output = diagnostics.toString(StandardCharsets.UTF_8);

        if (exitCode == 0) {
            return "";
        }

        assertNotEquals("", output, "a failed compilation reports diagnostics");
        return output;
    }

    // BUG FIX (miss): a body method named getClass ignoring case that requires an argument doesn't stop Lombok from
    // generating getClass(), which overrides the final Object.getClass(). Any method of that name exempted the field.
    @ParameterizedTest
    @ValueSource(strings = { "public native Object GETCLASS(int a);", "@Deprecated public <T> T getClass(T t) { return t; }",
            "public Object getClass(int a) { return null; }", "public native Object GETCLASS(int a, int... b);",
            "public Object getclass(java.util.Map<String, Integer> m) { return null; }", "Object getclass(final @Deprecated int a) { return null; }",
            "public Object getclass(int[] a) { return null; }", "public Object getclass(/* none */ String s // ...\n) { return null; }",
            "public Object getclass(@SuppressWarnings(\"...\") String s) { return null; }",
            // BUG FIX (miss): a receiver parameter is no formal parameter; the parameters after it decide.
            "public Object getclass(OrderHistory this, int a) { return null; }", "public Object getclass(OrderHistory this, int a, int... b) { return null; }",
            "public Object getclass(final @Deprecated OrderHistory this, java.util.Map<String, Integer> m) { return null; }",
            // BUG FIX (miss): Lombok ignores a method annotated with its @Tolerate.
            "@lombok.experimental.Tolerate public Object getclass() { return null; }",
            "public @lombok . experimental . Tolerate Object GETCLASS(int... a) { return null; }",
            "@Deprecated @lombok.experimental.Tolerate() public native Object getClass(OrderHistory this);",
            // BUG FIX (miss): the head of a nested record has a parameter list too, but declares a type, not a method.
            "public record GetClass() { }", "record getclass(int... values) { }", "public record GETCLASS() implements Runnable { public void run() { } }",
            // A method callable without arguments of another name doesn't count.
            "public Object getClazz() { return null; }\npublic Object GetClass(String s) { return null; }" })
    void aGetterNamedMethodRequiringAnArgumentDoesNotExemptAClassField(final String methods) {
        assertRejected(methods + "\nprivate Object Class;", "Additional field 'Class' of type 'Object" + GET_CLASS_MESSAGE);
        assertRejected("private Object Class;\n" + methods, "Additional field 'Class' of type 'Object" + GET_CLASS_MESSAGE);

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> generateWithMappedColumn("status", "Class", String.class, methods), methods);
        assertTrue(failure.getMessage().contains("Generated field 'Class' of type 'String" + GET_CLASS_MESSAGE), failure.getMessage());
    }

    // Still exempt: no parameter or a single varargs parameter (static or not, after a receiver parameter or not), and, on
    // doubt, a parameter list the check can't interpret or a @Tolerate that can't be attributed to Lombok.
    @ParameterizedTest
    @ValueSource(strings = { "public Object GETCLASS() { return null; }", "public native Object GETCLASS( );", "public native Object getclass  ();",
            "public static Object GetClass() { return null; }", "public native Object GETCLASS(int... a);",
            "public Object getclass(final @Deprecated String ... s) { return null; }",
            "public static <T> T GetClass(java.util.List<? extends T>... t) { return null; }", "public Object getclass(/* none */) { return null; }",
            "public Object getclass(OrderHistory this) { return null; }", "public Object getclass(OrderHistory this, int... a) { return null; }",
            "public Object getclass(final @Deprecated OrderHistory this, final String ... s) { return null; }",
            // Not interpreted: "this" is not the name of the first parameter.
            "public Object getclass(int a, OrderHistory this) { return null; }", "public Object getclass(this, int a) { return null; }",
            // No Lombok annotation, as far as the check can tell.
            "@Tolerate public Object getclass() { return null; }", "@interface Tolerate { }\n@Tolerate public Object getclass() { return null; }",
            "@com.acme.Tolerate public Object getclass() { return null; }",
            // One tolerated, another not.
            "@lombok.experimental.Tolerate public Object getclass() { return null; }\npublic Object GetClass() { return null; }",
            // One of several overloads is callable without arguments.
            "public Object getclass(int a) { return null; }\npublic Object GetClass() { return null; }" })
    void aGetterNamedMethodCallableWithoutArgumentsExemptsAClassField(final String methods) {
        final String body = methods + "\nprivate Object Class;";

        assertTrue(generate(body, true).contains(body));
        assertTrue(generateWithMappedColumn("status", "Class", String.class, methods).contains("private String Class;"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "int value = 0", "List<String value", "OrderHistory this," })
    void doesNotReportGetterCollisionsForAnUnresolvedParameterList(final String parameters) {
        final String body = "public native Object getclass(" + parameters + ");\nprivate Object Class;";
        assertTrue(generate(body, true).contains(body));
    }

    @Test
    void recognizesIsPrefixedBooleanFieldsInAdditionalAndMappedDeclarations() {
        final String body = "private boolean isEnabled;\npublic boolean isEnabled() { return isEnabled; }";
        final String code = generateWithMappedColumn("status", "isActive", boolean.class, body);
        assertTrue(code.contains(body), code);
        assertTrue(code.contains("private boolean isActive;"), code);
    }

    @Test
    void theGetterExemptionMatchesWhatCompiles(@TempDir final Path directory) throws IOException {
        for (final String methods : List.of("public static Object GetClass(int... a) { return null; }", "public Object GETCLASS() { return null; }",
                "public Object getclass(OrderHistory this) { return null; }", "public Object getclass(OrderHistory this, int... a) { return null; }",
                "@interface Tolerate { }\n@Tolerate public Object getclass() { return null; }",
                "@lombok.experimental.Tolerate public Object getclass() { return null; }\npublic Object GetClass() { return null; }")) {
            assertEquals("", compile(directory, generate(methods + "\nprivate Object Class;", true)), methods);
        }

        // The rejected shape, generated with a placeholder field name: javac rejects Lombok's getClass().
        final String rejectedBody = "public Object GETCLASS(int a) { return null; }\nprivate Object Class;";
        assertRejected(rejectedBody, GET_CLASS_MESSAGE);

        final String code = generate(rejectedBody.replace("Object Class;", "Object Klass;"), true).replace("Object Klass;", "Object Class;");
        final String output = compile(directory, code);
        assertTrue(output.contains("getClass()"), output);

        for (final String methods : List.of("public Object getclass(OrderHistory this, int a) { return null; }",
                "public Object getclass(OrderHistory this, int a, int... b) { return null; }",
                "@lombok.experimental.Tolerate public Object getclass() { return null; }", "public record GetClass() { }",
                "public record getClass(int... values) { }")) {
            assertRejected(methods + "\nprivate Object Class;", GET_CLASS_MESSAGE);

            final String rejected = generate(methods + "\nprivate Object Klass;", true).replace("Object Klass;", "Object Class;");
            assertTrue(compile(directory, rejected).contains("getClass() in OrderHistory cannot override getClass()"), methods);
        }
    }

    // The simple name @Tolerate counts only when classNamesToImport imports exactly Lombok's annotation and nothing else
    // named Tolerate is imported or declared.
    @Test
    void anImportedTolerateDoesNotExemptAClassField(@TempDir final Path directory) throws IOException {
        final String methods = "@Tolerate public Object getclass() { return null; }";
        final String body = methods + "\nprivate Object Class;";
        final List<String> lombokImport = List.of(" lombok.experimental.Tolerate ");

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(body, lombokImport));
        assertTrue(failure.getMessage().contains("Additional field 'Class' of type 'Object" + GET_CLASS_MESSAGE), failure.getMessage());

        failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        EntityCodeConfig.builder()
                                .className("OrderHistory")
                                .classNamesToImport(lombokImport)
                                .customFieldMappings(List.of(new FieldMapping("status", "Class", String.class)))
                                .additionalClassBodySource(methods)
                                .build()));
        assertTrue(failure.getMessage().contains("Generated field 'Class' of type 'String" + GET_CLASS_MESSAGE), failure.getMessage());

        final String rejected = generate(methods + "\nprivate Object Klass;", List.of("lombok.experimental.Tolerate")).replace("Object Klass;",
                "Object Class;");
        assertTrue(compile(directory, rejected).contains("getClass() in OrderHistory cannot override getClass()"));

        // Skip on doubt: an on-demand import, another Tolerate imported, or one the body declares.
        assertTrue(generate(body, List.of("lombok.experimental.*")).contains(body));
        assertTrue(generate(body, List.of("lombok.experimental.Tolerate", "com.acme.Tolerate")).contains(body));
        assertTrue(generate(body, List.of("com.acme.Tolerate")).contains(body));
        assertTrue(generate("@interface Tolerate { }\n" + body, List.of("lombok.experimental.Tolerate")).contains(body));
        // The qualified name needs no import.
        assertThrows(IllegalArgumentException.class,
                () -> generate("@lombok.experimental.Tolerate public Object getclass() { return null; }\nprivate Object Class;", List.of("com.acme.Tolerate")));
    }

    // BUG FIX (miss): Lombok adds wait(long)/equals(Object) to a builder class the body declares unless that class declares
    // a member of the name, so an empty one (whitespace and comments only) exempts nothing. Any declared builder class
    // skipped the builder checks.
    @ParameterizedTest
    @ValueSource(strings = { "public static class OrderHistoryBuilder { }", "public static class OrderHistoryBuilder {}",
            "public static class OrderHistoryBuilder {\n    // int wait;\n    /* equals */\n}", "static class OrderHistoryBuilder\n{\n}" })
    void anEmptyBuilderClassExemptsNothing(final String builder) {
        assertRejected(builder + "\nprivate long wait;", "Additional field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to "
                + "generate Builder.wait(long), colliding with java.lang.Object.wait(long)");
        assertRejected("private long wait;\n" + builder, "Builder.wait(long)");
        assertRejected(builder + "\nprivate Object equals;", "Additional field 'equals' of type 'Object' in entity class 'OrderHistory' causes Lombok "
                + "@Builder to generate Builder.equals(Object), colliding with java.lang.Object.equals(Object)");
        assertRejected("private java.lang.Object equals;\n" + builder, "Builder.equals(Object)");

        // Without @Builder nothing is generated into it.
        assertTrue(generate(builder + "\nprivate long wait; private Object equals;", false).contains("private long wait;"));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("id", "wait", long.class, builder));
        assertTrue(failure.getMessage()
                .contains("Generated field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate " + "Builder.wait(long)"),
                failure.getMessage());

        failure = assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("status", "equals", Object.class, builder));
        assertTrue(failure.getMessage()
                .contains("Generated field 'equals' of type 'Object' in entity class 'OrderHistory' causes Lombok @Builder to generate "
                        + "Builder.equals(Object)"),
                failure.getMessage());
    }

    // BUG FIX (miss): Lombok skips a builder method only for a method of exactly its name that the builder class declares.
    // A builder class with other members (fields, also of that name when of the colliding type long/Object, methods of
    // other names, initializers), or whose method of that name carries Lombok's @Tolerate, still receives
    // wait(long)/equals(Object). Any non-empty builder class skipped the builder checks.
    @ParameterizedTest
    @ValueSource(strings = { "public static class OrderHistoryBuilder { private long wait; private Object equals; }",
            "public static class OrderHistoryBuilder { @Deprecated long /* millis */ wait = 1L; final java . lang . Object equals = null; }",
            "public static class OrderHistoryBuilder { Long Wait; String EQUALS; long other, wait; java.lang.Object equals, more; }",
            "public static class OrderHistoryBuilder { int other; }", "public static class OrderHistoryBuilder { ; }",
            "public static class OrderHistoryBuilder { String s = \"void wait() { } void equals() { }\"; }", "public static class OrderHistoryBuilder { { } }",
            "private static final class OrderHistoryBuilder { void other() { } /* void wait() { } void equals() { } */ }",
            "static abstract class OrderHistoryBuilder { public void WAIT(long w) { } public void Equals(String s) { } }",
            "static class OrderHistoryBuilder { Runnable r = () -> { wait(1, 2); equals(1); }; int n = wait(3) + equals(4); }",
            "static class OrderHistoryBuilder { @lombok.experimental.Tolerate void wait(Long w) { } @lombok.experimental.Tolerate void equals(String s) { } }" })
    void aBuilderClassWithoutAMethodOfTheFieldNameExemptsNothing(final String builder) {
        assertRejected(builder + "\nprivate long wait;", "Additional field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to "
                + "generate Builder.wait(long), colliding with java.lang.Object.wait(long)");
        assertRejected("private long wait;\n" + builder, "Builder.wait(long)");
        assertRejected(builder + "\nprivate Object equals;", "Builder.equals(Object)");
        assertRejected("private java.lang.Object equals;\n" + builder, "Builder.equals(Object)");

        // Without @Builder nothing is generated into it.
        assertTrue(generate(builder + "\nprivate long wait; private Object equals;", false).contains("private long wait;"));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("id", "wait", long.class, builder));
        assertTrue(failure.getMessage()
                .contains("Generated field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate " + "Builder.wait(long)"),
                failure.getMessage());

        failure = assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("status", "equals", Object.class, builder));
        assertTrue(failure.getMessage().contains("Builder.equals(Object)"), failure.getMessage());
    }

    // A method of exactly the field's name, whatever its parameters and modifiers, replaces the builder method of that
    // name only: the other field is still checked.
    @ParameterizedTest
    @ValueSource(strings = { "public OrderHistoryBuilder wait(Long w) { return this; }", "void wait(int a, int b) { }", "static void wait(String s) { }",
            "@Deprecated public <T> T wait(T t) { return t; }", "abstract void wait(String s);", "int other; void wait(String s) { }",
            // The user's own override of Object.wait(long) is the user's error, not Lombok's.
            "public void wait(long w) { }" })
    void aBuilderMethodNamedLikeTheFieldExemptsThatField(final String method) {
        final String builder = "public static class OrderHistoryBuilder { " + method + " }";
        final String body = builder + "\nprivate long wait;";

        assertTrue(generate(body, true).contains(body), body);
        assertTrue(generate("private long wait;\n" + builder, true).contains(builder), body);
        assertTrue(generateWithMappedColumn("id", "wait", long.class, builder).contains("private long wait;"));

        assertRejected(builder + "\nprivate Object equals;", "Builder.equals(Object)");
        assertRejected(body + " private Object equals;", "Builder.equals(Object)");
        assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("status", "equals", Object.class, builder));

        final String equalsBuilder = builder.replace("wait(", "equals(");
        final String equalsBody = equalsBuilder + "\nprivate Object equals;";

        assertTrue(generate(equalsBody, true).contains(equalsBody), equalsBody);
        assertTrue(generateWithMappedColumn("status", "equals", Object.class, equalsBuilder).contains("private Object equals;"));
        assertRejected(equalsBuilder + "\nprivate long wait;", "Builder.wait(long)");
    }

    // Skip on doubt: a builder class the check can't interpret with confidence switches the builder checks off, as any
    // non-empty builder class did. (Most of these don't compile, or fail for Lombok's wait(long); they are accepted misses.)
    @ParameterizedTest
    @ValueSource(strings = { "public static class OrderHistoryBuilder { int x = foo(; }", "public static class OrderHistoryBuilder { int other }",
            "public static class OrderHistoryBuilder { void m() { } int other", "static class OrderHistoryBuilder<T> { int other; }",
            "@Deprecated public static class OrderHistoryBuilder { int other; }", "public static class OrderHistoryBuilder extends Thread { int other; }",
            "public static class OrderHistoryBuilder implements Runnable { public void run() { } }", "public class OrderHistoryBuilder { int other; }",
            "public static class OrderHistoryBuilder { static class Object { } }", "public static class OrderHistoryBuilder { enum E { A } int other; }",
            "public interface OrderHistoryBuilder { int OTHER = 1; }", "public record OrderHistoryBuilder(int other) { static int x; }",
            "static class OrderHistoryBuilder { int a; }\nstatic class Other { static class OrderHistoryBuilder { int b; } }\nstatic class OrderHistoryBuilder { }",
            "public static class OrderHistoryBuilder { int other; /* unclosed", "public static class OrderHistoryBuilder { @Ann( void m() { } }",
            // A field declaration that can't be parsed may declare a field of the name and another type.
            "public static class OrderHistoryBuilder { int 1x; }", "static class OrderHistoryBuilder { public <T> (T value) { } }" })
    void aBuilderClassThatCannotBeInterpretedStillExemptsTheBuilderChecks(final String builder) {
        for (final String field : List.of("private long wait;", "private Object equals;")) {
            assertTrue(generate(field + "\n" + builder, true).contains(field), builder);
        }

        assertTrue(generateWithMappedColumn("id", "wait", long.class, builder).contains("private long wait;"));
    }

    // FALSE REJECTION FIX: Lombok adds no builder field when the builder class declares a field of the name, and takes the
    // parameter type of the builder method from that declared field. Next to "Long wait;" it generates wait(Long), which
    // only overloads Object.wait(long), so the source compiles; it was rejected for a wait(long) Lombok does not generate.
    // Only a declared field of the colliding type (long, Object) still fails in javac, see
    // aBuilderClassWithoutAMethodOfTheFieldNameExemptsNothing and theBuilderExemptionMatchesWhatCompiles.
    @ParameterizedTest
    @ValueSource(strings = { "Long wait; String equals;", "int wait; String equals;", "private @Deprecated Long wait = null; Object[] equals;",
            "short other, wait; Integer equals, more;", "java.lang.Long\n wait; java.util.List<Object> equals = new java.util.ArrayList<>();" })
    void aBuilderFieldOfAnotherTypeNamedLikeTheFieldExemptsThatField(final String fields, @TempDir final Path directory) throws IOException {
        final String builder = "public static class OrderHistoryBuilder { " + fields + " }";
        final String body = builder + "\nprivate long wait; private Object equals; private java.lang.Object other;";

        final String code = generate(body, true);
        assertTrue(code.contains(body), body);
        assertEquals("", compile(directory, code), fields);

        // A generated field is exempt as well.
        final String generatedWait = generateWithMappedColumn("id", "wait", long.class, builder);
        assertTrue(generatedWait.contains("private long wait;"), generatedWait);
        assertEquals("", compile(directory, generatedWait), fields);

        final String generatedEquals = generateWithMappedColumn("status", "equals", Object.class, builder);
        assertTrue(generatedEquals.contains("private Object equals;"), generatedEquals);
        assertEquals("", compile(directory, generatedEquals), fields);
    }

    @Test
    void arrayDimensionsAfterTheBuilderFieldNameChangeItsParameterType() {
        final String builder = "public static class OrderHistoryBuilder { Object equals[][]; }";
        final String code = generateWithMappedColumn("status", "equals", Object.class, builder);
        assertTrue(code.contains("private Object equals;"), code);
        assertTrue(code.contains(builder), code);
        assertRejected(builder.replace("[][]", "") + "\nprivate Object equals;", "Builder.equals(Object)");
    }

    // Each name is decided by its own builder field: a field of the colliding type next to an exempting one is still rejected.
    @Test
    void aBuilderFieldExemptsOnlyTheFieldOfItsName(@TempDir final Path directory) throws IOException {
        final String waitOnly = "public static class OrderHistoryBuilder { Long wait; Object equals; }";

        assertTrue(generate(waitOnly + "\nprivate long wait;", true).contains("private long wait;"));
        assertRejected(waitOnly + "\nprivate long wait; private Object equals;", "Builder.equals(Object)");
        assertRejected(waitOnly + "\nprivate java.lang.Object equals;", "Builder.equals(Object)");
        assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("status", "equals", Object.class, waitOnly));

        final String equalsOnly = "public static class OrderHistoryBuilder { long wait; String equals; }";

        assertTrue(generate(equalsOnly + "\nprivate Object equals;", true).contains("private Object equals;"));
        assertRejected(equalsOnly + "\nprivate long wait;", "Builder.wait(long)");
        assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("id", "wait", long.class, equalsOnly));

        // A builder field written "Object" is of another type where that simple name is shadowed: Lombok's
        // equals(OrderHistory.Object) only overloads equals(java.lang.Object).
        final String shadowed = "public static class Object { }\npublic static class OrderHistoryBuilder { Object equals; }\nprivate java.lang.Object equals;";
        final String code = generate(shadowed, true);
        assertTrue(code.contains(shadowed), code);
        assertEquals("", compile(directory, code));

        // Qualified, it is java.lang.Object however Object is shadowed.
        assertRejected(shadowed.replace("{ Object equals; }", "{ java.lang.Object equals; }"), "Builder.equals(Object)");
    }

    @Test
    void theBuilderExemptionMatchesWhatCompiles(@TempDir final Path directory) throws IOException {
        // Lombok skips the builder methods named like methods the builder class declares.
        final String accepted = "public static class OrderHistoryBuilder { public OrderHistoryBuilder wait(Long w) { return this; } "
                + "public OrderHistoryBuilder equals(String s) { return this; } }\nprivate long wait; private Object equals;";
        assertEquals("", compile(directory, generate(accepted, true)));

        // The rejected shape, generated with a placeholder field name: javac rejects the wait(long) Lombok adds to the
        // empty builder class.
        final String rejectedBody = "public static class OrderHistoryBuilder { }\nprivate long wait;";
        assertRejected(rejectedBody, "Builder.wait(long)");

        final String code = generate(rejectedBody.replace("long wait;", "long wait0;"), true).replace("wait0", "wait");
        final String output = compile(directory, code);
        assertTrue(output.contains("wait(long)"), output);

        // A method of exactly the field's name, whatever its parameters, replaces Lombok's builder method.
        for (final String methods : List.of("void wait(int a, int b) { } public boolean equals() { return true; }",
                "static void wait(String s) { } static void equals(String s) { }", "public <T> T wait(T t) { return t; } void equals(int a, int b) { }",
                "int other; private void wait(String s) { } public boolean equals(Object o) { return true; }")) {
            final String body = "public static class OrderHistoryBuilder { " + methods + " }\nprivate long wait; private Object equals;";
            assertEquals("", compile(directory, generate(body, true)), methods);
        }

        // The rejected shapes, generated with placeholder field names: javac rejects the methods Lombok adds to a builder
        // class with unrelated members, a field of the name, a method differing in case, or a tolerated method.
        for (final String members : List.of("int other;", "private long wait; private Object equals;", "void other() { }",
                "public void WAIT(long w) { } public void EQUALS(Object o) { }",
                "@lombok.experimental.Tolerate public OrderHistoryBuilder wait(Long w) { return this; } "
                        + "@lombok.experimental.Tolerate public OrderHistoryBuilder equals(String s) { return this; }")) {
            final String builder = "public static class OrderHistoryBuilder { " + members + " }\n";
            assertRejected(builder + "private long wait;", "Builder.wait(long)");
            assertRejected(builder + "private Object equals;", "Builder.equals(Object)");

            final String waitCode = generate(builder + "private long wait0;", true).replace("long wait0;", "long wait;");
            assertTrue(compile(directory, waitCode).contains("wait(long) in OrderHistoryBuilder cannot override wait(long)"), members);

            final String equalsCode = generate(builder + "private Object equals0;", true).replace("Object equals0;", "Object equals;");
            assertTrue(compile(directory, equalsCode).contains("equals(Object) in OrderHistoryBuilder cannot override equals(Object)"), members);
        }
    }
}
