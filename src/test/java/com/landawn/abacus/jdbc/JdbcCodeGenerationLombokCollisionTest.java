package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The best-effort check of the additional class body's top-level fields whose Lombok accessor would collide with a
 * {@code java.lang.Object} method: only plain fields (non-static, no Lombok annotation) and only the certain collisions
 * ({@code getClass()}, {@code Builder.wait(long)}, {@code Builder.equals(Object)}) are checked; array dimensions after the
 * name and annotations wherever lines break are honored.
 */
class JdbcCodeGenerationLombokCollisionTest extends JdbcCodeGenerationUtilTestSupport {

    private String generate(final String body, final boolean generateBuilder) {
        return generate(body, generateBuilder, null);
    }

    private String generate(final String body, final boolean generateBuilder, final List<String> classNamesToImport) {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(generateBuilder)
                .additionalClassBodySource(body)
                .build();

        if (classNamesToImport != null) {
            config.setClassNamesToImport(classNamesToImport);
        }

        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
    }

    private void assertRejected(final String body, final boolean generateBuilder, final String expectedMessageFragment) {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(body, generateBuilder), body);
        assertNotNull(failure.getMessage());
        assertTrue(failure.getMessage().contains(expectedMessageFragment), failure.getMessage());
        assertTrue(failure.getMessage().contains("Rename the field in EntityCodeConfig.additionalClassBodySource"), failure.getMessage());
    }

    private void assertAccepted(final String body, final boolean generateBuilder) {
        final String generated = generate(body, generateBuilder);
        assertTrue(generated.contains(body), generated);
    }

    // NARROWED (false rejections): predicting Lombok's accessor names kept rejecting valid input (fluent/prefixed accessors,
    // @Getter access levels, @Singular, methods the class declares). A field carrying a Lombok annotation that may change
    // its accessor or builder method names is not checked any more, also where Lombok does generate a colliding method (a
    // documented miss: the source does not compile, as before 4.10.1).
    @ParameterizedTest
    @ValueSource(strings = { "@lombok.experimental.Accessors(fluent = true)\nprivate Object Class;", "@Accessors(fluent = true) private Object Class;",
            "@Accessors(prefix = \"f\") private Object fClass;", "@Accessors(prefix = \"_\") private Object _Class;",
            "@Accessors(fluent = false) private Object Class;", "@Accessors private Object Class;", "@Accessors(fluent = true) private Object getClass;",
            "@Accessors(prefix = \"f\") private long fWait;", "@Accessors(fluent = true) @Getter(AccessLevel.NONE) private final long wait;",
            "@lombok.experimental.Accessors(fluent = true) private Object notify;", "@Accessors(fluent = true) private long wait;",
            "@Accessors(fluent = true) private Integer hashCode;", "@Accessors(fluent = true) private Object toString;",
            "@Accessors(fluent = true) private long clone;", "@Accessors(fluent = true) private Object equals;", "@Getter private Object Class;",
            "@Getter(lombok.AccessLevel.PUBLIC) private Object Class;", "@lombok.Getter(onMethod_ = @SuppressWarnings(\"NONE\"))\nprivate Object Class;",
            "@Setter(AccessLevel.NONE) private Object Class;", "@Getter(AccessLevel.NONE) private Object Class;",
            "@lombok.Builder.Default private final long wait = 1L;", "@Builder.Default private long wait = 1L;", "@Default private Object equals = null;",
            "@lombok.Singular private java.util.List<Object> Class;", "@With private long wait;", "@lombok.experimental.Delegate private Object Class;",
            "@lombok.experimental.NonFinal private long wait;", "@lombok.Anything private long wait;", "@Deprecated @lombok.Setter private long wait;",
            "private @Getter Object Class;", "@Accessors(fluent = FLUENT) private Object Class;" })
    void fieldsCarryingALombokAccessorAnnotationAreNotChecked(final String body) {
        assertAccepted(body, true);
    }

    // The four review cases of the narrowed check are accepted: (1) and (4) compile (see
    // JdbcCodeGenerationEntityIntegrationTest), (2) and (3) are documented misses.
    @ParameterizedTest
    @ValueSource(strings = { "@lombok.experimental.Accessors(fluent = true) private Object toString;\npublic String toString() { return \"x\"; }",
            "@lombok.experimental.Accessors(fluent = true) @lombok.Getter(lombok.AccessLevel.PACKAGE) private Object clone;",
            "@lombok.Singular(\"equals\") private java.util.List<Object> items;", "public static class Object {}\nprivate Object equals;" })
    void theLatestReviewCasesAreAccepted(final String body) {
        assertAccepted(body, true);
    }

    // Annotations that change no accessor or builder method name (Lombok's @NonNull, @EqualsAndHashCode/@ToString
    // Exclude/Include) and non-Lombok annotations (also a fully qualified one named like a Lombok annotation) don't exempt
    // a plain field.
    @ParameterizedTest
    @ValueSource(strings = { "@lombok.NonNull private Object Class;", "@NonNull private Object Class;", "@ToString.Exclude private Object Class;",
            "@lombok.ToString.Include\nprivate Object Class;", "@EqualsAndHashCode.Exclude private Object Class;",
            "@lombok.EqualsAndHashCode.Include private Object Class;", "@javax.annotation.Nonnull @Deprecated private Object Class;",
            "@com.example.Getter private Object Class;", "@SuppressWarnings(\"unused\") private Object Class;" })
    void accessorNeutralAndNonLombokAnnotationsDoNotExemptAField(final String body) {
        assertRejected(body, false, "Additional field 'Class' of type 'Object' in entity class 'OrderHistory' causes Lombok @Data to generate getClass()");
    }

    // BUG FIX: array dimensions after the name belong to the type. "long wait[]" (Builder.wait(long[]), a legal overload)
    // was rejected, and "boolean Class[]" (a boolean[] field, whose getter is getClass()) accepted.
    @ParameterizedTest
    @ValueSource(strings = { "private long wait[];", "@Deprecated private long wait[];", "@Deprecated\nprivate long wait[];", "private long a, wait[];",
            "private long wait[][] = {};", "private long wait @Deprecated [];", "private Object equals[];", "private java.lang.Object equals[] = null;" })
    void aWaitOrEqualsFieldWithArrayDimensionsAfterTheNameIsAccepted(final String body) {
        assertAccepted(body, true);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = { "private boolean Class[];|'Class' of type 'boolean[]'",
            "@Deprecated private boolean Class[];|'Class' of type 'boolean[]'", "private boolean a, Class[];|'Class' of type 'boolean[]'",
            "private boolean Class @Deprecated [] [];|'Class' of type 'boolean[][]'" })
    void aBooleanClassFieldWithArrayDimensionsAfterTheNameIsRejected(final String body, final String expectedMessageFragment) {
        assertRejected(body, false, expectedMessageFragment + " in entity class 'OrderHistory' causes Lombok @Data to generate getClass()");
    }

    // BUG FIX (miss): a field after an annotation spanning lines was not checked, and neither was an annotated later
    // declaration on a line: generation succeeded and the source didn't compile. Non-Lombok annotations don't exempt a
    // field.
    @ParameterizedTest
    @ValueSource(strings = { "@SuppressWarnings({\n\"unused\"})\nprivate long wait;",
            "@SuppressWarnings({\n    \"unused\",\n    \"rawtypes\" })\nprivate long wait;", "@SuppressWarnings(\n\"}\") private long wait;",
            "@SuppressWarnings(/* ) */\n\"unused\")\nprivate long wait;", "@SuppressWarnings({ \"unused\", // ) }\n\"rawtypes\" })\nprivate long wait;",
            "private int other; @Deprecated private long wait;", "private int other; @Deprecated\nprivate long wait;",
            "@Deprecated private int other; @SuppressWarnings(\"x\") @Deprecated private long wait;", "private int other;@Deprecated private long wait;",
            "private final long wait;", "private transient final long wait;",
            // Lombok sees package-private and multiline fields too.
            "long wait;", "@Deprecated long wait;", "private\nlong wait;", "private long\n    wait;", "private final\nlong wait;",
            // A member with a body ends with it, so its annotations don't reach the next field.
            "@lombok.Getter(lombok.AccessLevel.NONE)\npublic Object getOther() { return null; }\nprivate long wait;",
            "private final Runnable task = new Runnable() { public void run() { } }; private long wait;",
            // The annotation of another field on the line doesn't exempt this one.
            "@lombok.Getter private int other; private long wait;",
            // The builder methods are generated into the builder class: the body's methods and an unrelated nested type
            // don't change them.
            "public void wait(String s) { }\nprivate long wait;", "public static class Object {}\nprivate long wait;" })
    void aWaitFieldIsRejectedWhereverTheLinesOfItsAnnotationsBreak(final String body) {
        assertRejected(body, true,
                "Additional field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate Builder.wait(long)");
    }

    @ParameterizedTest
    @ValueSource(strings = { "private Object equals;", "private java.lang.Object equals;", "private final Object equals;",
            "public boolean equals(String s) { return false; }\nprivate Object equals;",
            // BUG FIX (miss): a type named Object in scope doesn't change what java.lang.Object denotes.
            "public interface Object { }\nprivate java.lang.Object equals;", "private java . lang . Object equals; enum Object { A }",
            "public static class Object { }\nprivate @Deprecated java.lang.Object equals;" })
    void anEqualsObjectFieldIsRejectedWithBuilder(final String body) {
        assertRejected(body, true, "causes Lombok @Builder to generate Builder.equals(Object), colliding with java.lang.Object.equals(Object)");
    }

    @ParameterizedTest
    @ValueSource(strings = { "@SuppressWarnings({\n\"unused\"})\nprivate Object Class;", "private int other; @Deprecated private Object Class;",
            "@lombok.Getter(lombok.AccessLevel.NONE) private Object other; @Deprecated private Object Class;", "Object Class;",
            "private final Object Class = null;", "private final Object Class;", "private Boolean Class;",
            // A getClass() call in a method body or an initializer declares no method of that name.
            "public String name() { return getClass().getName(); }\nprivate Object Class;",
            "private final String name = getClass().getName(); private Object Class;" })
    void aClassFieldIsRejectedWhereverTheLinesOfItsAnnotationsBreak(final String body) {
        assertRejected(body, false, "Additional field 'Class' of type '");
        assertRejected(body, false, "' in entity class 'OrderHistory' causes Lombok @Data to generate getClass(), colliding with java.lang.Object.getClass()");
    }

    // Skip on doubt: Lombok generates no getter when the class declares a method of its name ignoring case that can be
    // called without arguments, completes a builder class the body declares (whose method of the field's name replaces
    // the builder method), and a type named Object turns Builder.equals(Object) into an overload. (The getter methods
    // requiring an argument and the builder classes declaring no method of the field's name, formerly accepted here, are
    // rejected: see JdbcCodeGenerationLombokExemptionTest.)
    @ParameterizedTest
    @ValueSource(strings = { "public Object getclass() { return null; }\nprivate Object Class;", "public native Object GETCLASS();\nprivate Object Class;",
            "@Deprecated public static <T> T GetClass(T... t) { return null; }\nprivate Object Class;",
            "public static class OrderHistoryBuilder { void wait(int a, int b) { } }\nprivate long wait;",
            "public static class OrderHistoryBuilder { public OrderHistoryBuilder equals(String s) { return this; } }\nprivate Object equals;",
            "public interface Object { }\nprivate Object equals;", "enum Object { A }\nprivate Object equals;", "record Object() { }\nprivate Object equals;",
            "@interface Object { }\nprivate Object equals;", "private Object equals; static final class Object { }" })
    void collisionsTheBodyCanAvoidAreNotChecked(final String body) {
        assertAccepted(body, true);
    }

    @Test
    void anEqualsFieldIsNotCheckedWhenAnotherObjectTypeIsImported() {
        final String body = "private Object equals;";

        assertTrue(generate(body, true, List.of("com.example.Object")).contains(body));
        assertTrue(generate(body, true, List.of(" com.example.Object ")).contains(body));
        assertThrows(IllegalArgumentException.class, () -> generate(body, true, List.of("java.lang.Object")));
        assertThrows(IllegalArgumentException.class, () -> generate(body, true, List.of("com.example.MyObject")));
        // BUG FIX (miss): a field of the type java.lang.Object still collides.
        assertThrows(IllegalArgumentException.class, () -> generate("private java.lang.Object equals;", true, List.of("com.example.Object")));
        // Only the equals check is skipped.
        assertThrows(IllegalArgumentException.class, () -> generate("private long wait;", true, List.of("com.example.Object")));
    }

    // The annotations are attached to their own field wherever the lines break, and members that aren't fields are ignored.
    @ParameterizedTest
    @ValueSource(strings = { "@lombok.Getter(\n    value = lombok.AccessLevel.NONE)\nprivate Object Class;",
            "@SuppressWarnings({\n\"unused\"}) @lombok.Getter(lombok.AccessLevel.NONE)\nprivate Object Class;",
            "private int other; @lombok.Getter(lombok.AccessLevel.NONE) private Object Class;",
            "@lombok.Getter(lombok.AccessLevel.NONE)\n/* ; */ // ;\nprivate Object Class;", "public Object Class() { return null; }",
            "public static class Nested {\n    @Deprecated\n    private long wait;\n}", "static {\n    long wait = 1L;\n}",
            "private final Runnable task = () -> {\n    long wait = 1L;\n};", "private final String text = \"; private long wait;\";",
            "private final char c = ';'; private int other;", "public native long wait(long a, int b, int c);", "private boolean Class;",
            "private final long wait = 1L;", "private final Object equals = null;" })
    void annotationsAndNonFieldMembersAreAttributedToTheirOwnMember(final String body) {
        assertAccepted(body, true);
    }

    // Conservative fallback: source the check can't interpret is not rejected.
    @ParameterizedTest
    @ValueSource(strings = { "@SuppressWarnings(\nprivate long wait;", "@Deprecated(\"\nprivate long wait;", "/* private long wait;",
            "public void m() {\nprivate long wait;" })
    void sourceTheCheckCannotInterpretIsNotRejected(final String body) {
        assertAccepted(body, true);
    }

    // Lombok generates no accessor for a static field, and Builder.wait(long) only with @Builder.
    @Test
    void aStaticFieldIsNotChecked() {
        assertAccepted("private static long wait; static Object Class; static Object equals;", true);
        assertAccepted("private long wait; private Object equals;", false);
    }

    // Backslash-u escapes are written as "\\u" here: javac would translate a real escape in this test source.
    private static final String QUOTE_ESCAPE = "\\u0022";

    private String generateWithClassColumn(final String body) {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .customFieldMappings(List.of(new JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping("status", "Class", String.class)))
                .additionalClassBodySource(body)
                .build();

        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
    }

    private static void assertCompiles(final Path directory, final String code) throws IOException {
        final Path source = directory.resolve("OrderHistory.java");
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = ToolProvider.getSystemJavaCompiler()
                .run(null, diagnostics, diagnostics, "-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                        "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
    }

    // BUG FIX (false rejection): javac translates Unicode escapes before lexing, so an escaped quote delimits a string
    // literal and "private long wait;" between two of them is part of the literal. The raw source was scanned, and the
    // compilable body was rejected. Several u's still make an escape.
    @ParameterizedTest
    @ValueSource(strings = { "private String s = \\u0022; private long wait;\\u0022;", "private String s = \\uuuu0022; private long wait;\\uuuu0022;" })
    void aStringLiteralDelimitedByUnicodeEscapesHidesItsContent(final String body) {
        assertAccepted(body, true);
    }

    @Test
    void aBodyWithUnicodeEscapedQuotesCompiles(@TempDir final Path directory) throws IOException {
        final String body = "private String s = " + QUOTE_ESCAPE + "; private long wait;" + QUOTE_ESCAPE + ";";

        assertCompiles(directory, generate(body, true));
    }

    // An escaped backslash before "u0022" makes no escape (an odd number of backslashes precedes the "u"'s backslash), a
    // backslash after an escaped one makes one, and an escape in a field name or type is read as javac reads it.
    @ParameterizedTest
    @ValueSource(strings = { "private String s = \"\\\\u0022\"; private long wait;", "private long w\\u0061it;", "private \\u006cong wait;",
            "private String s = \"\\\\\\u0022; private long wait;" })
    void unicodeEscapesAreTranslatedAsJavacDoes(final String body) {
        assertRejected(body, true,
                "Additional field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate Builder.wait(long)");
    }

    // BUG FIX (false rejection): a generated field named Class gets no getter when the additional body declares a method
    // named getClass ignoring case (callable without arguments), as for a field of the additional body; it was rejected
    // although the source compiles.
    @Test
    void aGeneratedClassFieldIsAcceptedWhenTheBodyDeclaresItsGetterIgnoringCase(@TempDir final Path directory) throws IOException {
        final String code = generateWithClassColumn("public String getclass() { return null; }");

        assertTrue(code.contains("private String Class;"), code);
        assertCompiles(directory, code);
        assertTrue(generateWithClassColumn("public native Object GETCLASS(int... a);").contains("private String Class;"));

        // Another method, one requiring an argument, a call in a body, or a name in a string literal doesn't exempt it.
        for (final String body : List.of("public String getOther() { return null; }", "public native Object GETCLASS(int a);",
                "public String name() { return getClass().getName(); }", "@SuppressWarnings(\"getclass(\") public void m() { }",
                "private String note = \"getclass()\";")) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateWithClassColumn(body), body);
            assertTrue(failure.getMessage().contains("Generated field 'Class' of type '"), failure.getMessage());
            assertTrue(
                    failure.getMessage()
                            .contains("' in entity class 'OrderHistory' causes Lombok @Data to generate getClass(), colliding with "
                                    + "java.lang.Object.getClass(). Override EntityCodeConfig.fieldNameConverter or customFieldMappings"),
                    failure.getMessage());
        }
    }

    private String generateWithConvertedType(final String fieldName, final String type, final boolean generateBuilder) {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(generateBuilder)
                .customFieldMappings(List.of(new JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping("status", fieldName, null)))
                .fieldTypeConverter((entityName, field, column, columnClassName) -> fieldName.equals(field) ? type : columnClassName)
                .build();

        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
    }

    // BUG FIX (false rejection): a fieldTypeConverter result such as "@Deprecated boolean", " boolean" or
    // "boolean /* primitive */" is the type boolean, for which Lombok generates isClass(). The result was compared as
    // returned, so a generated field named Class of such a type was rejected for a getClass() Lombok does not generate (the
    // same field written in the additional body was accepted).
    @ParameterizedTest
    @ValueSource(strings = { "boolean", "@Deprecated boolean", " boolean", "boolean /* primitive */", "/* flag */ boolean // primitive\n",
            "@SuppressWarnings(\"/* boolean[] */\") boolean" })
    void aGeneratedBooleanClassFieldIsAcceptedHoweverItsTypeIsWritten(final String type, @TempDir final Path directory) throws IOException {
        final String code = generateWithConvertedType("Class", type, true);

        assertTrue(code.contains("    private " + type + " Class;"), code);
        assertCompiles(directory, code);
    }

    // Any other type still gets getClass(); and the comments of a type are ignored by the builder checks too (a miss: a
    // "long /* millis */" field named wait passed although Lombok generates Builder.wait(long) for it).
    @Test
    void aGeneratedFieldTypeIsComparedWithoutItsCommentsAndAnnotations() {
        for (final String type : List.of("Boolean", "@Deprecated Boolean", "boolean[]", "boolean /* flags */ []", "/* boolean */ int")) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateWithConvertedType("Class", type, false), type);
            assertTrue(failure.getMessage()
                    .contains("Generated field 'Class' of type '" + type + "' in entity class 'OrderHistory' causes Lombok @Data to " + "generate getClass()"),
                    failure.getMessage());
        }

        for (final String type : List.of("long", "long /* epoch millis */", "/* epoch */ @Deprecated long // millis\n")) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateWithConvertedType("wait", type, true), type);
            assertTrue(failure.getMessage().contains("causes Lombok @Builder to generate Builder.wait(long)"), failure.getMessage());
            // Without @Builder there is no builder method.
            assertTrue(generateWithConvertedType("wait", type, false).contains("    private " + type + " wait;"));
        }

        for (final String type : List.of("Object", "Object /* anything */", "java.lang./* anything */Object")) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateWithConvertedType("equals", type, true), type);
            assertTrue(failure.getMessage().contains("causes Lombok @Builder to generate Builder.equals(Object)"), failure.getMessage());
        }

        // A comment naming the type is no type.
        assertTrue(generateWithConvertedType("wait", "Long /* not long */", true).contains("    private Long /* not long */ wait;"));
    }

    // BUG FIX (miss): a type name in a string literal of a member head ("@Ann("class Object")") declares no type, so it no
    // longer turns Builder.equals(Object) into an overload or the builder class into a declared one.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = { "@SuppressWarnings(\"class Object\") void m() {} private Object equals;|Builder.equals(Object)",
            "@SuppressWarnings({ \"unused\", \"enum Object\" }) void m() {} private Object equals;|Builder.equals(Object)",
            "@SuppressWarnings(\"class OrderHistoryBuilder\") void m() {} private long wait;|Builder.wait(long)",
            "void m() { } @SuppressWarnings(\"interface Object\") class Nested {} private Object equals;|Builder.equals(Object)" })
    void typeNamesInStringLiteralsDeclareNoType(final String body, final String expectedMethod) {
        assertRejected(body, true, "causes Lombok @Builder to generate " + expectedMethod);
    }

    // Text blocks count as empty string literals: their content declares nothing, an escaped quote doesn't close one, a
    // text block in an annotation argument leaves the annotated field checked, and the members after an unterminated one
    // are not checked.
    @ParameterizedTest
    @ValueSource(strings = { "private String s = \"\"\"\n private long wait;\n\"\"\"; private int x;",
            "private final String t = \"\"\"\n  \\\"\"\" ; private long wait;\n  \"\"\";", "private String s = \"\"\"\n unterminated private long wait;" })
    void textBlockContentDeclaresNoField(final String body) {
        assertAccepted(body, true);
    }

    @Test
    void aFieldAnnotatedWithATextBlockArgumentIsChecked() {
        assertRejected("@A(\"\"\"\n)\n\"\"\") private long wait;", true,
                "Additional field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate Builder.wait(long)");
        assertAccepted("@A(\"\"\"\n)\n\"\"\") private long wait;", false);
        // A text block declaring the builder class doesn't skip the builder checks.
        assertRejected("private String s = \"\"\"\n  public static class OrderHistoryBuilder { }\n  \"\"\"; private long wait;", true, "Builder.wait(long)");
    }
}
