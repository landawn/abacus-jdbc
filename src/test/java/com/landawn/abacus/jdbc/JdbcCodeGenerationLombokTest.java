package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping;

/**
 * Lombok accessor/builder collision checks, exemptions, builder class members, {@code java}-named fields,
 * generated {@code equals} fields, Lombok-named entity classes, and identifier-ignorable characters.
 */
class JdbcCodeGenerationLombokTest extends JdbcCodeGenerationUtilTestSupport {

    private static final String QUERY = "SELECT * FROM order_history WHERE 1 > 2";

    private static final String QUOTE_ESCAPE = "\\u0022";

    private String generate(final String body, final boolean generateBuilder) {
        return generate(body, generateBuilder, null);
    }

    private String generate(final String body, final boolean generateBuilder, final List<String> classNamesToImport) {
        final EntityCodeConfig config = EntityCodeConfig.builder()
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

    private String generateWithClassColumn(final String body) {
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("OrderHistory")
                .customFieldMappings(List.of(new FieldMapping("status", "Class", String.class)))
                .additionalClassBodySource(body)
                .build();

        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
    }

    private String generateWithConvertedType(final String fieldName, final String type, final boolean generateBuilder) {
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(generateBuilder)
                .customFieldMappings(List.of(new FieldMapping("status", fieldName, null)))
                .fieldTypeConverter((entityName, field, column, columnClassName) -> fieldName.equals(field) ? type : columnClassName)
                .build();

        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
    }

    // ---- Additional body Lombok accessor & builder collisions ----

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

    @ParameterizedTest
    @ValueSource(strings = { "@lombok.experimental.Accessors(fluent = true) private Object toString;\npublic String toString() { return \"x\"; }",
            "@lombok.experimental.Accessors(fluent = true) @lombok.Getter(lombok.AccessLevel.PACKAGE) private Object clone;",
            "@lombok.Singular(\"equals\") private java.util.List<Object> items;", "public static class Object {}\nprivate Object equals;" })
    void fluentAccessorSingularAndShadowedObjectCasesAreAccepted(final String body) {
        assertAccepted(body, true);
    }

    @ParameterizedTest
    @ValueSource(strings = { "@lombok.NonNull private Object Class;", "@NonNull private Object Class;", "@ToString.Exclude private Object Class;",
            "@lombok.ToString.Include\nprivate Object Class;", "@EqualsAndHashCode.Exclude private Object Class;",
            "@lombok.EqualsAndHashCode.Include private Object Class;", "@javax.annotation.Nonnull @Deprecated private Object Class;",
            "@com.example.Getter private Object Class;", "@SuppressWarnings(\"unused\") private Object Class;" })
    void accessorNeutralAndNonLombokAnnotationsDoNotExemptAField(final String body) {
        assertRejected(body, false, "Additional field 'Class' of type 'Object' in entity class 'OrderHistory' causes Lombok @Data to generate getClass()");
    }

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

    @ParameterizedTest
    @ValueSource(strings = { "@SuppressWarnings({\n\"unused\"})\nprivate long wait;",
            "@SuppressWarnings({\n    \"unused\",\n    \"rawtypes\" })\nprivate long wait;", "@SuppressWarnings(\n\"}\") private long wait;",
            "@SuppressWarnings(/* ) */\n\"unused\")\nprivate long wait;", "@SuppressWarnings({ \"unused\", // ) }\n\"rawtypes\" })\nprivate long wait;",
            "private int other; @Deprecated private long wait;", "private int other; @Deprecated\nprivate long wait;",
            "@Deprecated private int other; @SuppressWarnings(\"x\") @Deprecated private long wait;", "private int other;@Deprecated private long wait;",
            "private final long wait;", "private transient final long wait;", "long wait;", "@Deprecated long wait;", "private\nlong wait;",
            "private long\n    wait;", "private final\nlong wait;",
            "@lombok.Getter(lombok.AccessLevel.NONE)\npublic Object getOther() { return null; }\nprivate long wait;",
            "private final Runnable task = new Runnable() { public void run() { } }; private long wait;",
            "@lombok.Getter private int other; private long wait;", "public void wait(String s) { }\nprivate long wait;",
            "public static class Object {}\nprivate long wait;" })
    void aWaitFieldIsRejectedWhereverTheLinesOfItsAnnotationsBreak(final String body) {
        assertRejected(body, true,
                "Additional field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate Builder.wait(long)");
    }

    @ParameterizedTest
    @ValueSource(strings = { "private Object equals;", "private java.lang.Object equals;", "private final Object equals;",
            "public boolean equals(String s) { return false; }\nprivate Object equals;", "public interface Object { }\nprivate java.lang.Object equals;",
            "private java . lang . Object equals; enum Object { A }", "public static class Object { }\nprivate @Deprecated java.lang.Object equals;" })
    void anEqualsObjectFieldIsRejectedWithBuilder(final String body) {
        assertRejected(body, true, "causes Lombok @Builder to generate Builder.equals(Object), colliding with java.lang.Object.equals(Object)");
    }

    @ParameterizedTest
    @ValueSource(strings = { "@SuppressWarnings({\n\"unused\"})\nprivate Object Class;", "private int other; @Deprecated private Object Class;",
            "@lombok.Getter(lombok.AccessLevel.NONE) private Object other; @Deprecated private Object Class;", "Object Class;",
            "private final Object Class = null;", "private final Object Class;", "private Boolean Class;",
            "public String name() { return getClass().getName(); }\nprivate Object Class;",
            "private final String name = getClass().getName(); private Object Class;" })
    void aClassFieldIsRejectedWhereverTheLinesOfItsAnnotationsBreak(final String body) {
        assertRejected(body, false, "Additional field 'Class' of type '");
        assertRejected(body, false, "' in entity class 'OrderHistory' causes Lombok @Data to generate getClass(), colliding with java.lang.Object.getClass()");
    }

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
        assertThrows(IllegalArgumentException.class, () -> generate("private java.lang.Object equals;", true, List.of("com.example.Object")));
        assertThrows(IllegalArgumentException.class, () -> generate("private long wait;", true, List.of("com.example.Object")));
    }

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

    @ParameterizedTest
    @ValueSource(strings = { "@SuppressWarnings(\nprivate long wait;", "@Deprecated(\"\nprivate long wait;", "/* private long wait;",
            "public void m() {\nprivate long wait;" })
    void sourceTheCheckCannotInterpretIsNotRejected(final String body) {
        assertAccepted(body, true);
    }

    @Test
    void aStaticFieldIsNotChecked() {
        assertAccepted("private static long wait; static Object Class; static Object equals;", true);
        assertAccepted("private long wait; private Object equals;", false);
    }

    @ParameterizedTest
    @ValueSource(strings = { "private String s = \\u0022; private long wait;\\u0022;", "private String s = \\uuuu0022; private long wait;\\uuuu0022;" })
    void aStringLiteralDelimitedByUnicodeEscapesHidesItsContent(final String body) {
        assertAccepted(body, true);
    }

    @Test
    void aBodyWithUnicodeEscapedQuotesCompiles(@TempDir final Path directory) throws IOException {
        final String body = "private String s = " + QUOTE_ESCAPE + "; private long wait;" + QUOTE_ESCAPE + ";";

        assertCompilesWithLombok(directory, "OrderHistory", generate(body, true));
    }

    @ParameterizedTest
    @ValueSource(strings = { "private String s = \"\\\\u0022\"; private long wait;", "private long w\\u0061it;", "private \\u006cong wait;",
            "private String s = \"\\\\\\u0022; private long wait;" })
    void unicodeEscapesAreTranslatedAsJavacDoes(final String body) {
        assertRejected(body, true,
                "Additional field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate Builder.wait(long)");
    }

    @Test
    void aGeneratedClassFieldIsAcceptedWhenTheBodyDeclaresItsGetterIgnoringCase(@TempDir final Path directory) throws IOException {
        final String code = generateWithClassColumn("public String getclass() { return null; }");

        assertTrue(code.contains("private String Class;"), code);
        assertCompilesWithLombok(directory, "OrderHistory", code);
        assertTrue(generateWithClassColumn("public native Object GETCLASS(int... a);").contains("private String Class;"));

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

    @ParameterizedTest
    @ValueSource(strings = { "boolean", "@Deprecated boolean", " boolean", "boolean /* primitive */", "/* flag */ boolean // primitive\n",
            "@SuppressWarnings(\"/* boolean[] */\") boolean" })
    void aGeneratedBooleanClassFieldIsAcceptedHoweverItsTypeIsWritten(final String type, @TempDir final Path directory) throws IOException {
        final String code = generateWithConvertedType("Class", type, true);

        assertTrue(code.contains("    private " + type + " Class;"), code);
        assertCompilesWithLombok(directory, "OrderHistory", code);
    }

    @Test
    void aGeneratedFieldTypeIsComparedWithoutItsCommentsAndAnnotations() {
        for (final String type : List.of("Boolean", "@Deprecated Boolean", "boolean[]", "boolean /* flags */ []", "/* boolean */ int")) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateWithConvertedType("Class", type, false), type);
            assertTrue(failure.getMessage()
                    .contains("Generated field 'Class' of type '" + type + "' in entity class 'OrderHistory' causes Lombok @Data to generate getClass()"),
                    failure.getMessage());
        }

        for (final String type : List.of("long", "long /* epoch millis */", "/* epoch */ @Deprecated long // millis\n")) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateWithConvertedType("wait", type, true), type);
            assertTrue(failure.getMessage().contains("causes Lombok @Builder to generate Builder.wait(long)"), failure.getMessage());
            assertTrue(generateWithConvertedType("wait", type, false).contains("    private " + type + " wait;"));
        }

        for (final String type : List.of("Object", "Object /* anything */", "java.lang./* anything */Object")) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateWithConvertedType("equals", type, true), type);
            assertTrue(failure.getMessage().contains("causes Lombok @Builder to generate Builder.equals(Object)"), failure.getMessage());
        }

        assertTrue(generateWithConvertedType("wait", "Long /* not long */", true).contains("    private Long /* not long */ wait;"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = { "@SuppressWarnings(\"class Object\") void m() {} private Object equals;|Builder.equals(Object)",
            "@SuppressWarnings({ \"unused\", \"enum Object\" }) void m() {} private Object equals;|Builder.equals(Object)",
            "@SuppressWarnings(\"class OrderHistoryBuilder\") void m() {} private long wait;|Builder.wait(long)",
            "void m() { } @SuppressWarnings(\"interface Object\") class Nested {} private Object equals;|Builder.equals(Object)" })
    void typeNamesInStringLiteralsDeclareNoType(final String body, final String expectedMethod) {
        assertRejected(body, true, "causes Lombok @Builder to generate " + expectedMethod);
    }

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
        assertRejected("private String s = \"\"\"\n  public static class OrderHistoryBuilder { }\n  \"\"\"; private long wait;", true, "Builder.wait(long)");
    }

    @Test
    void stripJavaTypeComments_handlesTextBlockAnnotationArgumentsWithQuotesAndComments() throws SQLException {
        setupFullGenerateEntityClassMock();

        final EntityCodeConfig blockCommentInTextBlock = EntityCodeConfig.builder()
                .className("String")
                .fieldTypeConverter((table, field, col, type) -> "status".equals(field) ? "@Label(\"\"\"\n \"/* \n \"\"\") String /* note */" : type)
                .build();
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, blockCommentInTextBlock)).getMessage()
                        .contains("shadows java.lang.String"));

        final EntityCodeConfig lineCommentInTextBlock = EntityCodeConfig.builder()
                .className("String")
                .fieldTypeConverter((table, field, col, type) -> "status".equals(field) ? "@Label(\"\"\"\n \"// \"\"\") String" : type)
                .build();
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, lineCommentInTextBlock)).getMessage()
                        .contains("shadows java.lang.String"));

        final EntityCodeConfig trailingCommentWaitCollision = EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(true)
                .fieldNameConverter((table, col) -> "id".equals(col) ? "wait" : col)
                .fieldTypeConverter((table, field, col, type) -> "wait".equals(field) ? "@Label(\"\"\"\n say \"hi\n \"\"\") /* epoch millis */ long" : type)
                .build();
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, trailingCommentWaitCollision)).getMessage()
                        .contains("Builder.wait(long)"));

        final EntityCodeConfig trailingCommentBooleanClassField = EntityCodeConfig.builder()
                .className("OrderHistory")
                .fieldNameConverter((table, col) -> "status".equals(col) ? "Class" : col)
                .fieldTypeConverter((table, field, col, type) -> "Class".equals(field) ? "@Label(\"\"\"\n say \"hi\n \"\"\") /* primitive */ boolean" : type)
                .build();
        final String booleanCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, trailingCommentBooleanClassField);
        assertTrue(booleanCode.contains("/* primitive */ boolean Class;"), booleanCode);

        for (final String escapedTripleQuoteType : List.of("@Label(\"\"\"\n \\\"\"\" /* still inside \n \"\"\") String",
                "@Label(\"\"\"\n \\\"\"\" // \"\"\") String", "@Label(\"\"\"\n \\\"\\\"\\\" /* still inside \n \"\"\") String",
                "@Label(\"\"\"\n \\\"\\\"\\\" // \"\"\") String")) {
            final EntityCodeConfig escapedTripleQuotes = EntityCodeConfig.builder()
                    .className("String")
                    .fieldTypeConverter((table, field, col, type) -> "status".equals(field) ? escapedTripleQuoteType : type)
                    .build();
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, escapedTripleQuotes)).getMessage()
                            .contains("shadows java.lang.String"),
                    escapedTripleQuoteType);
        }

        final EntityCodeConfig escapedBackslashBeforeClose = EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(true)
                .fieldNameConverter((table, col) -> "id".equals(col) ? "wait" : col)
                .fieldTypeConverter((table, field, col, type) -> "wait".equals(field) ? "@Label(\"\"\"\n path\\\\\"\"\") /* epoch millis */ long" : type)
                .build();
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, escapedBackslashBeforeClose)).getMessage()
                        .contains("Builder.wait(long)"));
    }

    // ---- Lombok collision exemptions (@Tolerate, getters, builder methods & fields) ----

    @Nested
    class Exemptions {

        private static final String GET_CLASS_MESSAGE = "' in entity class 'OrderHistory' causes Lombok @Data to generate getClass(), colliding with "
                + "java.lang.Object.getClass()";

        private String generateWithMappedColumn(final String column, final String fieldName, final Class<?> fieldType, final String body) {
            return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .generateBuilder(true)
                            .customFieldMappings(List.of(new FieldMapping(column, fieldName, fieldType)))
                            .additionalClassBodySource(body)
                            .build());
        }

        private void assertRejectedBody(final String body, final String expectedMessageFragment) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(body, true), body);
            assertTrue(failure.getMessage().contains(expectedMessageFragment), failure.getMessage());
        }

        @Test
        void aMalformedAnnotationCannotHideALaterTolerateAnnotation() {
            for (final String prefix : List.of("@ ", "@invalid. ", "@@")) {
                final String body = "private String Class;\n" + prefix + "@lombok.experimental.Tolerate public Object getclass() { return null; }";
                assertRejectedBody(body, GET_CLASS_MESSAGE);
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "public native Object GETCLASS(int a);", "@Deprecated public <T> T getClass(T t) { return t; }",
                "public Object getClass(int a) { return null; }", "public native Object GETCLASS(int a, int... b);",
                "public Object getclass(java.util.Map<String, Integer> m) { return null; }", "Object getclass(final @Deprecated int a) { return null; }",
                "public Object getclass(int[] a) { return null; }", "public Object getclass(/* none */ String s // ...\n) { return null; }",
                "public Object getclass(@SuppressWarnings(\"...\") String s) { return null; }",
                "public Object getclass(OrderHistory this, int a) { return null; }",
                "public Object getclass(OrderHistory this, int a, int... b) { return null; }",
                "public Object getclass(final @Deprecated OrderHistory this, java.util.Map<String, Integer> m) { return null; }",
                "@lombok.experimental.Tolerate public Object getclass() { return null; }",
                "public @lombok . experimental . Tolerate Object GETCLASS(int... a) { return null; }",
                "@Deprecated @lombok.experimental.Tolerate() public native Object getClass(OrderHistory this);", "public record GetClass() { }",
                "record getclass(int... values) { }", "public record GETCLASS() implements Runnable { public void run() { } }",
                "public Object getClazz() { return null; }\npublic Object GetClass(String s) { return null; }" })
        void aGetterNamedMethodRequiringAnArgumentDoesNotExemptAClassField(final String methods) {
            assertRejectedBody(methods + "\nprivate Object Class;", "Additional field 'Class' of type 'Object" + GET_CLASS_MESSAGE);
            assertRejectedBody("private Object Class;\n" + methods, "Additional field 'Class' of type 'Object" + GET_CLASS_MESSAGE);

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> generateWithMappedColumn("status", "Class", String.class, methods), methods);
            assertTrue(failure.getMessage().contains("Generated field 'Class' of type 'String" + GET_CLASS_MESSAGE), failure.getMessage());
        }

        @ParameterizedTest
        @ValueSource(strings = { "public Object GETCLASS() { return null; }", "public native Object GETCLASS( );", "public native Object getclass  ();",
                "public static Object GetClass() { return null; }", "public native Object GETCLASS(int... a);",
                "public Object getclass(final @Deprecated String ... s) { return null; }",
                "public static <T> T GetClass(java.util.List<? extends T>... t) { return null; }", "public Object getclass(/* none */) { return null; }",
                "public Object getclass(OrderHistory this) { return null; }", "public Object getclass(OrderHistory this, int... a) { return null; }",
                "public Object getclass(final @Deprecated OrderHistory this, final String ... s) { return null; }",
                "public Object getclass(int a, OrderHistory this) { return null; }", "public Object getclass(this, int a) { return null; }",
                "@Tolerate public Object getclass() { return null; }", "@interface Tolerate { }\n@Tolerate public Object getclass() { return null; }",
                "@com.acme.Tolerate public Object getclass() { return null; }",
                "@lombok.experimental.Tolerate public Object getclass() { return null; }\npublic Object GetClass() { return null; }",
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
                assertEquals("", compileWithLombok(directory, "OrderHistory", generate(methods + "\nprivate Object Class;", true)), methods);
            }

            final String rejectedBody = "public Object GETCLASS(int a) { return null; }\nprivate Object Class;";
            assertRejectedBody(rejectedBody, GET_CLASS_MESSAGE);

            final String code = generate(rejectedBody.replace("Object Class;", "Object Klass;"), true).replace("Object Klass;", "Object Class;");
            final String output = compileWithLombok(directory, "OrderHistory", code);
            assertTrue(output.contains("getClass()"), output);

            for (final String methods : List.of("public Object getclass(OrderHistory this, int a) { return null; }",
                    "public Object getclass(OrderHistory this, int a, int... b) { return null; }",
                    "@lombok.experimental.Tolerate public Object getclass() { return null; }", "public record GetClass() { }",
                    "public record getClass(int... values) { }")) {
                assertRejectedBody(methods + "\nprivate Object Class;", GET_CLASS_MESSAGE);

                final String rejected = generate(methods + "\nprivate Object Klass;", true).replace("Object Klass;", "Object Class;");
                assertTrue(compileWithLombok(directory, "OrderHistory", rejected).contains("getClass() in OrderHistory cannot override getClass()"), methods);
            }
        }

        @Test
        void anImportedTolerateDoesNotExemptAClassField(@TempDir final Path directory) throws IOException {
            final String methods = "@Tolerate public Object getclass() { return null; }";
            final String body = methods + "\nprivate Object Class;";
            final List<String> lombokImport = List.of(" lombok.experimental.Tolerate ");

            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(body, true, lombokImport));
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

            final String rejected = generate(methods + "\nprivate Object Klass;", true, List.of("lombok.experimental.Tolerate")).replace("Object Klass;",
                    "Object Class;");
            assertTrue(compileWithLombok(directory, "OrderHistory", rejected).contains("getClass() in OrderHistory cannot override getClass()"));

            assertTrue(generate(body, true, List.of("lombok.experimental.*")).contains(body));
            assertTrue(generate(body, true, List.of("lombok.experimental.Tolerate", "com.acme.Tolerate")).contains(body));
            assertTrue(generate(body, true, List.of("com.acme.Tolerate")).contains(body));
            assertTrue(generate("@interface Tolerate { }\n" + body, true, List.of("lombok.experimental.Tolerate")).contains(body));
            assertThrows(IllegalArgumentException.class,
                    () -> generate("@lombok.experimental.Tolerate public Object getclass() { return null; }\nprivate Object Class;", true,
                            List.of("com.acme.Tolerate")));
        }

        @ParameterizedTest
        @ValueSource(strings = { "public static class OrderHistoryBuilder { }", "public static class OrderHistoryBuilder {}",
                "public static class OrderHistoryBuilder {\n    // int wait;\n    /* equals */\n}", "static class OrderHistoryBuilder\n{\n}" })
        void anEmptyBuilderClassExemptsNothing(final String builder) {
            assertRejectedBody(builder + "\nprivate long wait;",
                    "Additional field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to "
                            + "generate Builder.wait(long), colliding with java.lang.Object.wait(long)");
            assertRejectedBody("private long wait;\n" + builder, "Builder.wait(long)");
            assertRejectedBody(builder + "\nprivate Object equals;", "Additional field 'equals' of type 'Object' in entity class 'OrderHistory' causes Lombok "
                    + "@Builder to generate Builder.equals(Object), colliding with java.lang.Object.equals(Object)");
            assertRejectedBody("private java.lang.Object equals;\n" + builder, "Builder.equals(Object)");

            assertTrue(generate(builder + "\nprivate long wait; private Object equals;", false).contains("private long wait;"));

            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("id", "wait", long.class, builder));
            assertTrue(failure.getMessage()
                    .contains("Generated field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate Builder.wait(long)"),
                    failure.getMessage());

            failure = assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("status", "equals", Object.class, builder));
            assertTrue(failure.getMessage()
                    .contains("Generated field 'equals' of type 'Object' in entity class 'OrderHistory' causes Lombok @Builder to generate "
                            + "Builder.equals(Object)"),
                    failure.getMessage());
        }

        @ParameterizedTest
        @ValueSource(strings = { "public static class OrderHistoryBuilder { private long wait; private Object equals; }",
                "public static class OrderHistoryBuilder { @Deprecated long /* millis */ wait = 1L; final java . lang . Object equals = null; }",
                "public static class OrderHistoryBuilder { Long Wait; String EQUALS; long other, wait; java.lang.Object equals, more; }",
                "public static class OrderHistoryBuilder { int other; }", "public static class OrderHistoryBuilder { ; }",
                "public static class OrderHistoryBuilder { String s = \"void wait() { } void equals() { }\"; }",
                "public static class OrderHistoryBuilder { { } }",
                "private static final class OrderHistoryBuilder { void other() { } /* void wait() { } void equals() { } */ }",
                "static abstract class OrderHistoryBuilder { public void WAIT(long w) { } public void Equals(String s) { } }",
                "static class OrderHistoryBuilder { Runnable r = () -> { wait(1, 2); equals(1); }; int n = wait(3) + equals(4); }",
                "static class OrderHistoryBuilder { @lombok.experimental.Tolerate void wait(Long w) { } @lombok.experimental.Tolerate void equals(String s) { } }" })
        void aBuilderClassWithoutAMethodOfTheFieldNameExemptsNothing(final String builder) {
            assertRejectedBody(builder + "\nprivate long wait;",
                    "Additional field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to "
                            + "generate Builder.wait(long), colliding with java.lang.Object.wait(long)");
            assertRejectedBody("private long wait;\n" + builder, "Builder.wait(long)");
            assertRejectedBody(builder + "\nprivate Object equals;", "Builder.equals(Object)");
            assertRejectedBody("private java.lang.Object equals;\n" + builder, "Builder.equals(Object)");

            assertTrue(generate(builder + "\nprivate long wait; private Object equals;", false).contains("private long wait;"));

            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("id", "wait", long.class, builder));
            assertTrue(failure.getMessage()
                    .contains("Generated field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate Builder.wait(long)"),
                    failure.getMessage());

            failure = assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("status", "equals", Object.class, builder));
            assertTrue(failure.getMessage().contains("Builder.equals(Object)"), failure.getMessage());
        }

        @ParameterizedTest
        @ValueSource(strings = { "public OrderHistoryBuilder wait(Long w) { return this; }", "void wait(int a, int b) { }", "static void wait(String s) { }",
                "@Deprecated public <T> T wait(T t) { return t; }", "abstract void wait(String s);", "int other; void wait(String s) { }",
                "public void wait(long w) { }" })
        void aBuilderMethodNamedLikeTheFieldExemptsThatField(final String method) {
            final String builder = "public static class OrderHistoryBuilder { " + method + " }";
            final String body = builder + "\nprivate long wait;";

            assertTrue(generate(body, true).contains(body), body);
            assertTrue(generate("private long wait;\n" + builder, true).contains(builder), body);
            assertTrue(generateWithMappedColumn("id", "wait", long.class, builder).contains("private long wait;"));

            assertRejectedBody(builder + "\nprivate Object equals;", "Builder.equals(Object)");
            assertRejectedBody(body + " private Object equals;", "Builder.equals(Object)");
            assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("status", "equals", Object.class, builder));

            final String equalsBuilder = builder.replace("wait(", "equals(");
            final String equalsBody = equalsBuilder + "\nprivate Object equals;";

            assertTrue(generate(equalsBody, true).contains(equalsBody), equalsBody);
            assertTrue(generateWithMappedColumn("status", "equals", Object.class, equalsBuilder).contains("private Object equals;"));
            assertRejectedBody(equalsBuilder + "\nprivate long wait;", "Builder.wait(long)");
        }

        @ParameterizedTest
        @ValueSource(strings = { "public static class OrderHistoryBuilder { int x = foo(; }", "public static class OrderHistoryBuilder { int other }",
                "public static class OrderHistoryBuilder { void m() { } int other", "static class OrderHistoryBuilder<T> { int other; }",
                "@Deprecated public static class OrderHistoryBuilder { int other; }", "public static class OrderHistoryBuilder extends Thread { int other; }",
                "public static class OrderHistoryBuilder implements Runnable { public void run() { } }", "public class OrderHistoryBuilder { int other; }",
                "public static class OrderHistoryBuilder { static class Object { } }", "public static class OrderHistoryBuilder { enum E { A } int other; }",
                "public interface OrderHistoryBuilder { int OTHER = 1; }", "public record OrderHistoryBuilder(int other) { static int x; }",
                "static class OrderHistoryBuilder { int a; }\nstatic class Other { static class OrderHistoryBuilder { int b; } }\nstatic class OrderHistoryBuilder { }",
                "public static class OrderHistoryBuilder { int other; /* unclosed", "public static class OrderHistoryBuilder { @Ann( void m() { } }",
                "public static class OrderHistoryBuilder { int 1x; }", "static class OrderHistoryBuilder { public <T> (T value) { } }" })
        void aBuilderClassThatCannotBeInterpretedStillExemptsTheBuilderChecks(final String builder) {
            for (final String field : List.of("private long wait;", "private Object equals;")) {
                assertTrue(generate(field + "\n" + builder, true).contains(field), builder);
            }

            assertTrue(generateWithMappedColumn("id", "wait", long.class, builder).contains("private long wait;"));
        }

        @ParameterizedTest
        @ValueSource(strings = { "Long wait; String equals;", "int wait; String equals;", "private @Deprecated Long wait = null; Object[] equals;",
                "short other, wait; Integer equals, more;", "java.lang.Long\n wait; java.util.List<Object> equals = new java.util.ArrayList<>();" })
        void aBuilderFieldOfAnotherTypeNamedLikeTheFieldExemptsThatField(final String fields, @TempDir final Path directory) throws IOException {
            final String builder = "public static class OrderHistoryBuilder { " + fields + " }";
            final String body = builder + "\nprivate long wait; private Object equals; private java.lang.Object other;";

            final String code = generate(body, true);
            assertTrue(code.contains(body), body);
            assertEquals("", compileWithLombok(directory, "OrderHistory", code), fields);

            final String generatedWait = generateWithMappedColumn("id", "wait", long.class, builder);
            assertTrue(generatedWait.contains("private long wait;"), generatedWait);
            assertEquals("", compileWithLombok(directory, "OrderHistory", generatedWait), fields);

            final String generatedEquals = generateWithMappedColumn("status", "equals", Object.class, builder);
            assertTrue(generatedEquals.contains("private Object equals;"), generatedEquals);
            assertEquals("", compileWithLombok(directory, "OrderHistory", generatedEquals), fields);
        }

        @Test
        void arrayDimensionsAfterTheBuilderFieldNameChangeItsParameterType() {
            final String builder = "public static class OrderHistoryBuilder { Object equals[][]; }";
            final String code = generateWithMappedColumn("status", "equals", Object.class, builder);
            assertTrue(code.contains("private Object equals;"), code);
            assertTrue(code.contains(builder), code);
            assertRejectedBody(builder.replace("[][]", "") + "\nprivate Object equals;", "Builder.equals(Object)");
        }

        @Test
        void aBuilderFieldExemptsOnlyTheFieldOfItsName(@TempDir final Path directory) throws IOException {
            final String waitOnly = "public static class OrderHistoryBuilder { Long wait; Object equals; }";

            assertTrue(generate(waitOnly + "\nprivate long wait;", true).contains("private long wait;"));
            assertRejectedBody(waitOnly + "\nprivate long wait; private Object equals;", "Builder.equals(Object)");
            assertRejectedBody(waitOnly + "\nprivate java.lang.Object equals;", "Builder.equals(Object)");
            assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("status", "equals", Object.class, waitOnly));

            final String equalsOnly = "public static class OrderHistoryBuilder { long wait; String equals; }";

            assertTrue(generate(equalsOnly + "\nprivate Object equals;", true).contains("private Object equals;"));
            assertRejectedBody(equalsOnly + "\nprivate long wait;", "Builder.wait(long)");
            assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("id", "wait", long.class, equalsOnly));

            final String shadowed = "public static class Object { }\npublic static class OrderHistoryBuilder { Object equals; }\nprivate java.lang.Object equals;";
            final String code = generate(shadowed, true);
            assertTrue(code.contains(shadowed), code);
            assertEquals("", compileWithLombok(directory, "OrderHistory", code));

            assertRejectedBody(shadowed.replace("{ Object equals; }", "{ java.lang.Object equals; }"), "Builder.equals(Object)");
        }

        @Test
        void theBuilderExemptionMatchesWhatCompiles(@TempDir final Path directory) throws IOException {
            final String accepted = "public static class OrderHistoryBuilder { public OrderHistoryBuilder wait(Long w) { return this; } "
                    + "public OrderHistoryBuilder equals(String s) { return this; } }\nprivate long wait; private Object equals;";
            assertEquals("", compileWithLombok(directory, "OrderHistory", generate(accepted, true)));

            final String rejectedBody = "public static class OrderHistoryBuilder { }\nprivate long wait;";
            assertRejectedBody(rejectedBody, "Builder.wait(long)");

            final String code = generate(rejectedBody.replace("long wait;", "long wait0;"), true).replace("wait0", "wait");
            final String output = compileWithLombok(directory, "OrderHistory", code);
            assertTrue(output.contains("wait(long)"), output);

            for (final String methods : List.of("void wait(int a, int b) { } public boolean equals() { return true; }",
                    "static void wait(String s) { } static void equals(String s) { }", "public <T> T wait(T t) { return t; } void equals(int a, int b) { }",
                    "int other; private void wait(String s) { } public boolean equals(Object o) { return true; }")) {
                final String body = "public static class OrderHistoryBuilder { " + methods + " }\nprivate long wait; private Object equals;";
                assertEquals("", compileWithLombok(directory, "OrderHistory", generate(body, true)), methods);
            }

            for (final String members : List.of("int other;", "private long wait; private Object equals;", "void other() { }",
                    "public void WAIT(long w) { } public void EQUALS(Object o) { }",
                    "@lombok.experimental.Tolerate public OrderHistoryBuilder wait(Long w) { return this; } "
                            + "@lombok.experimental.Tolerate public OrderHistoryBuilder equals(String s) { return this; }")) {
                final String builder = "public static class OrderHistoryBuilder { " + members + " }\n";
                assertRejectedBody(builder + "private long wait;", "Builder.wait(long)");
                assertRejectedBody(builder + "private Object equals;", "Builder.equals(Object)");

                final String waitCode = generate(builder + "private long wait0;", true).replace("long wait0;", "long wait;");
                assertTrue(compileWithLombok(directory, "OrderHistory", waitCode).contains("wait(long) in OrderHistoryBuilder cannot override wait(long)"),
                        members);

                final String equalsCode = generate(builder + "private Object equals0;", true).replace("Object equals0;", "Object equals;");
                assertTrue(compileWithLombok(directory, "OrderHistory", equalsCode)
                        .contains("equals(Object) in OrderHistoryBuilder cannot override equals(Object)"), members);
            }
        }
    }

    // ---- Builder class constructors ----

    @Nested
    class BuilderClassConstructors {

        @ParameterizedTest
        @ValueSource(strings = { "OrderHistoryBuilder() { }", "private OrderHistoryBuilder ( ) { }", "@Deprecated protected OrderHistoryBuilder() { }",
                "<T> OrderHistoryBuilder(T a, T b) { } public OrderHistoryBuilder() { }",
                "public <T extends Comparable<T>> OrderHistoryBuilder(T a) { } OrderHistoryBuilder() { }",
                "int other; OrderHistoryBuilder() { other = 1; } void reset() { }" })
        void aBuilderClassWithAConstructorIsStillChecked(final String members, @TempDir final Path directory) throws IOException {
            final String builder = "public static class OrderHistoryBuilder { " + members + " }\n";

            for (final String field : List.of("private long wait;", "private Object equals;")) {
                final String method = field.contains("wait") ? "Builder.wait(long)" : "Builder.equals(Object)";
                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(builder + field, true));
                assertTrue(failure.getMessage().contains(method), failure.getMessage());

                final String code = generate(builder + field.replace(";", "0;"), true).replace("wait0;", "wait;").replace("equals0;", "equals;");
                final String output = compileWithLombok(directory, "OrderHistory", code);
                assertTrue(output.contains("cannot override"), output);
            }

            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .generateBuilder(true)
                    .customFieldMappings(List.of(new FieldMapping("id", "wait", long.class)))
                    .additionalClassBodySource(builder)
                    .build();
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
        }

        @Test
        void theOtherMembersNextToAConstructorStillExemptTheirFields(@TempDir final Path directory) throws IOException {
            final String body = "public static class OrderHistoryBuilder { OrderHistoryBuilder() { } "
                    + "public OrderHistoryBuilder wait(Long w) { return this; } String equals; }\nprivate long wait; private Object equals;";
            final String code = generate(body, true);

            assertTrue(code.contains(body), code);
            assertEquals("", compileWithLombok(directory, "OrderHistory", code));
        }

        @Test
        void constructorsDoNotSuppressLombokCollisionChecks() throws SQLException {
            setupFullGenerateEntityClassMock();
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                            EntityCodeConfig.builder()
                                    .className("getClass")
                                    .fieldNameConverter((t, c) -> "id".equals(c) ? "Class" : c)
                                    .fieldTypeConverter((t, f, c, type) -> "id".equals(c) ? "String" : type)
                                    .additionalClassBodySource("    public getClass(int... args) {}\n")
                                    .build()));

            when(resultSetMetaData.getColumnName(1)).thenReturn("java");
            when(resultSetMetaData.getColumnLabel(1)).thenReturn("java");
            when(resultSetMetaData.getColumnName(2)).thenReturn("amount");
            when(resultSetMetaData.getColumnLabel(2)).thenReturn("amount");
            when(resultSetMetaData.getColumnClassName(2)).thenReturn("java.lang.Double");
            when(resultSetMetaData.getColumnType(2)).thenReturn(Types.DOUBLE);

            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                    EntityCodeConfig.builder().className("hashCode").additionalClassBodySource("    public hashCode(int... args) {}\n").build()));

            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                    EntityCodeConfig.builder().className("hashCode").additionalClassBodySource("    public <T> hashCode(T... args) {}\n").build()));
        }

        @Test
        void nonLombokBuilderDefaultAndShadowedDefaultDoNotEmitAllArgsConstructor() throws SQLException {
            setupFullGenerateEntityClassMock();
            final List<String> allMockColumns = List.of("id", "created_at", "status");
            final String builderClassCode = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                    EntityCodeConfig.builder()
                            .className("Builder")
                            .generateBuilder(true)
                            .excludedFields(allMockColumns)
                            .additionalClassBodySource("    @interface Default {}\n    @Builder.Default\n    private final String tag = \"x\";\n")
                            .build());
            assertFalse(builderClassCode.contains("@AllArgsConstructor"), builderClassCode);

            final String shadowedByImport = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                    EntityCodeConfig.builder()
                            .className("OrderItem")
                            .generateBuilder(true)
                            .excludedFields(allMockColumns)
                            .classNamesToImport(List.of("lombok.Builder.*", "com.example.Default"))
                            .additionalClassBodySource("    @Default\n    private final String tag = \"x\";\n")
                            .build());
            assertFalse(shadowedByImport.contains("@AllArgsConstructor"), shadowedByImport);

            final String shadowedByNested = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                    EntityCodeConfig.builder()
                            .className("OrderItem")
                            .generateBuilder(true)
                            .excludedFields(allMockColumns)
                            .classNamesToImport(List.of("lombok.Builder.*"))
                            .additionalClassBodySource("    @interface Default {}\n    @Default\n    private final String tag = \"x\";\n")
                            .build());
            assertFalse(shadowedByNested.contains("@AllArgsConstructor"), shadowedByNested);

            final String genuineOnDemandDefault = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                    EntityCodeConfig.builder()
                            .className("OrderItem")
                            .generateBuilder(true)
                            .excludedFields(allMockColumns)
                            .classNamesToImport(List.of("lombok.Builder.*"))
                            .additionalClassBodySource("    @Default\n    private final String tag = \"x\";\n")
                            .build());
            assertTrue(genuineOnDemandDefault.contains("@AllArgsConstructor"), genuineOnDemandDefault);
        }
    }

    // ---- Builder toString() & java-named fields next to arrays/floats/doubles ----

    @Nested
    class JavaNamedFieldsAndBuilderToString {

        private static final String OVERRIDES = "public boolean equals(Object o) { return o == this; }\npublic int hashCode() { return 1; }\n"
                + "public String toString() { return \"\"; }\n";

        private static final String FIELDS = "private int java;\nprivate int[] values;\n";

        @BeforeEach
        void setUpMetadata() throws SQLException {
            setupFullGenerateEntityClassMock();
        }

        private String generateMapped(final String body, final FieldMapping... mappings) {
            return generateMapped(true, body, mappings);
        }

        private String generateMapped(final boolean generateBuilder, final String body, final FieldMapping... mappings) {
            return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .generateBuilder(generateBuilder)
                            .customFieldMappings(List.of(mappings))
                            .additionalClassBodySource(body)
                            .build());
        }

        private IllegalArgumentException rejectBody(final String body) {
            return assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource(body).build()));
        }

        private void assertRejectedLikeJavac(final Path directory, final String expectedMessageFragment, final String body, final FieldMapping... mappings)
                throws IOException {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateMapped(body, mappings), body);
            assertTrue(failure.getMessage().contains(expectedMessageFragment), failure.getMessage());
            assertTrue(failure.getMessage().contains("obscures top-level package 'java' in the code Lombok @Data generates for "), failure.getMessage());

            final List<FieldMapping> renamed = new ArrayList<>();

            for (final FieldMapping mapping : mappings) {
                renamed.add("java".equals(mapping.fieldName()) ? new FieldMapping(mapping.columnName(), "java0", mapping.fieldType()) : mapping);
            }

            final String code = generateMapped(body == null ? null : body.replace(" java;", " java0;").replace(" java =", " java0 ="),
                    renamed.toArray(new FieldMapping[0])).replace("java0", "java");
            assertTrue(code.contains(" java;") || code.contains(" java ="), code);
            assertNotEquals("", compileWithLombok(directory, "OrderHistory", code), code);
        }

        @Test
        void aToStringOnlyBreakNamesTheToStringCalls() {
            final IllegalArgumentException failure = rejectBody(
                    "public boolean equals(Object o) { return o == this; }\npublic int hashCode() { return 1; }\nprivate int java;\nprivate int[] values;");

            assertTrue(failure.getMessage()
                    .contains("Lombok @Data generates for additional field 'values' of type 'int[]'"
                            + " (such as java.util.Arrays.toString(...) or java.util.Arrays.deepToString(...))"),
                    failure.getMessage());
        }

        @Test
        void anEqualsBreakStillNamesTheEqualsCalls() {
            final IllegalArgumentException failure = rejectBody("private int java;\nprivate double ratio;");

            assertTrue(failure.getMessage()
                    .contains("Lombok @Data generates for additional field 'ratio' of type 'double'"
                            + " (such as java.lang.Double.compare(...) or java.util.Arrays.equals(...))"),
                    failure.getMessage());
        }

        @ParameterizedTest
        @ValueSource(strings = { "public static class OrderHistoryBuilder { }", "public static class OrderHistoryBuilder {\n}",
                "public static class OrderHistoryBuilder implements java.io.Serializable { }",
                "@Deprecated public static class OrderHistoryBuilder extends Object { public String toString(int i) { return \"\"; } }",
                "public static class OrderHistoryBuilder { public String describe() { return \"\"; } }",
                "public static class OrderHistoryBuilder { public String toString(int indent) { return \"\"; } }",
                "public static class OrderHistoryBuilder { @lombok.experimental.Tolerate public String toString(Object... args) { return \"\"; } }",
                "public static class OrderHistoryBuilder { static class Inner { public String toString() { return \"\"; } } }" })
        void aBuilderClassWithoutItsOwnToStringIsRejected(final String builderClass, @TempDir final Path directory) throws IOException {
            final String body = OVERRIDES + FIELDS + builderClass;

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(body, true));
            assertTrue(failure.getMessage()
                    .startsWith("Additional field 'java' in entity class 'OrderHistory' obscures top-level package 'java' in the code "
                            + "Lombok @Builder generates for additional field 'values' of type 'int[]'"),
                    failure.getMessage());

            final String code = generate(body.replace(" java;", " java0;"), true).replace("java0", "java");
            assertTrue(code.contains("private int java;") && code.contains(builderClass), code);
            final String output = compileWithLombok(directory, "OrderHistory", code);
            assertTrue(output.contains("int cannot be dereferenced"), output);
        }

        @ParameterizedTest
        @ValueSource(strings = { "public static class OrderHistoryBuilder { public String toString() { return \"\"; } }",
                "public static class OrderHistoryBuilder { public String toString(Object... args) { return \"\"; } }",
                "public static class OrderHistoryBuilder { public String toString(OrderHistoryBuilder this) { return \"\"; } }",
                "public static class OrderHistoryBuilder implements java.io.Serializable { @Override public String toString() { return \"b\"; } }",
                "public static class OrderHistoryBuilder extends Object { @Override public String toString() { return \"b\"; } }",
                "@Deprecated public static class OrderHistoryBuilder { @Override public String toString() { return \"b\"; } }",
                "public static class OrderHistoryBuilder {\n    private int other;\n\n    @Override\n    public String toString( ) {\n        return \"b\";\n    }\n}" })
        void aBuilderClassDeclaringItsOwnToStringIsAccepted(final String builderClass, @TempDir final Path directory) throws IOException {
            final String body = OVERRIDES + FIELDS + builderClass;
            final String code = generate(body, true);

            assertTrue(code.contains(builderClass), code);
            assertEquals("", compileWithLombok(directory, "OrderHistory", code), body);
        }

        @Test
        void aFieldNamedJavaIsRejectedNextToAnArrayFieldOfTheBuilder(@TempDir final Path directory) throws IOException {
            final String body = OVERRIDES + "private int java;\nprivate int[] values;";

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateMapped(true, body));
            assertTrue(failure.getMessage()
                    .startsWith("Additional field 'java' in entity class 'OrderHistory' obscures top-level package 'java' in the code "
                            + "Lombok @Builder generates for additional field 'values' of type 'int[]'"),
                    failure.getMessage());

            final String code = generateMapped(true, body.replace(" java;", " java0;")).replace("java0", "java");
            assertTrue(code.contains("private int java;"), code);
            assertNotEquals("", compileWithLombok(directory, "OrderHistory", code), code);

            final IllegalArgumentException generatedArray = assertThrows(IllegalArgumentException.class,
                    () -> generateMapped(true, OVERRIDES + "private int java;", new FieldMapping("created_at", "data", byte[].class)));
            assertTrue(generatedArray.getMessage().contains("Lombok @Builder generates for generated field 'data' of type 'byte[]'"),
                    generatedArray.getMessage());

            final String staticJava = OVERRIDES + "private static int java;\nprivate transient int[] values;";
            final IllegalArgumentException transientArray = assertThrows(IllegalArgumentException.class, () -> generateMapped(true, staticJava));
            assertTrue(transientArray.getMessage().contains("Lombok @Builder generates for additional field 'values' of type 'int[]'"),
                    transientArray.getMessage());

            final String transientCode = generateMapped(true, staticJava.replace(" java;", " java0;")).replace("java0", "java");
            assertNotEquals("", compileWithLombok(directory, "OrderHistory", transientCode), transientCode);
        }

        @ParameterizedTest
        @ValueSource(strings = { "@lombok.ToString.Exclude private int[] values;", "@lombok.Getter private int[] values;",
                "@lombok.Builder.Default private final int[] values = new int[0];" })
        void annotatedArraysStillAppearInTheBuilder(final String field, @TempDir final Path directory) throws IOException {
            final String body = OVERRIDES + "private int java;\n" + field;
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateMapped(true, body));
            assertTrue(failure.getMessage().contains("@Builder"));
            assertTrue(failure.getMessage().contains("java.util.Arrays.toString"));

            final String code = generateMapped(true, body.replace(" java;", " java0;")).replace("java0", "java");
            final String output = compileWithLombok(directory, "OrderHistory", code);
            assertTrue(output.contains("int cannot be dereferenced"), output);
        }

        @ParameterizedTest
        @ValueSource(strings = { OVERRIDES + "private int java;", OVERRIDES + "private int java;\nprivate final int[] values = { 1 };",
                OVERRIDES + "private int java;\nprivate int[] values;\npublic static class OrderHistoryBuilder { public String toString() { return \"\"; } }" })
        void aFieldNamedJavaIsAcceptedWhereTheBuilderPrintsNoArray(final String body, @TempDir final Path directory) throws IOException {
            final String code = generateMapped(true, body);

            assertTrue(code.contains(body), code);
            assertEquals("", compileWithLombok(directory, "OrderHistory", code), body);
        }

        @Test
        void anArrayFieldNextToAFieldNamedJavaIsAcceptedWithoutBuilder(@TempDir final Path directory) throws IOException {
            final String body = OVERRIDES + "private int java;\nprivate int[] values;";
            final String code = generateMapped(false, body);

            assertEquals("", compileWithLombok(directory, "OrderHistory", code), body);
        }

        @Test
        void aGeneratedFieldNamedJavaIsRejectedNextToAFloatDoubleOrArrayField(@TempDir final Path directory) throws IOException {
            final String message = "Generated field 'java' for column 'status' in entity class 'OrderHistory' obscures top-level package 'java'";

            assertRejectedLikeJavac(directory, message, null, new FieldMapping("status", "java", null), new FieldMapping("id", "score", double.class));
            assertRejectedLikeJavac(directory, message, null, new FieldMapping("status", "java", float.class));
            assertRejectedLikeJavac(directory, message, null, new FieldMapping("status", "java", null), new FieldMapping("created_at", "data", byte[].class));
            assertRejectedLikeJavac(directory, message, null, new FieldMapping("status", "java", null), new FieldMapping("id", "tags", String[][].class));
            assertRejectedLikeJavac(directory, message, "private float ratio;", new FieldMapping("status", "java", null));
            assertRejectedLikeJavac(directory, message, "double ratio = 1.5d, other;", new FieldMapping("status", "java", null));
            assertRejectedLikeJavac(directory, message, "private java.util.List<String> names[];", new FieldMapping("status", "java", null));

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> generateMapped(null, new FieldMapping("status", "java", null), new FieldMapping("id", "score", double.class)));
            assertTrue(failure.getMessage().contains("generated field 'score' of type 'double'"), failure.getMessage());
            assertTrue(failure.getMessage().endsWith("Override EntityCodeConfig.fieldNameConverter or customFieldMappings"), failure.getMessage());
        }

        @Test
        void aGeneratedFieldNamedJavaWithAnIgnorableCharacterIsRejected() {
            final String name = "ja" + (char) 0x200B + "va";
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> generateMapped(null, new FieldMapping("status", name, null), new FieldMapping("id", "score", double.class)));

            assertTrue(failure.getMessage().contains("Generated field 'java' for column 'status'"), failure.getMessage());
        }

        @Test
        void anAdditionalFieldNamedJavaIsRejectedNextToAFloatDoubleOrArrayField(@TempDir final Path directory) throws IOException {
            final String message = "Additional field 'java' in entity class 'OrderHistory' obscures top-level package 'java'";

            assertRejectedLikeJavac(directory, message, "private int java;", new FieldMapping("id", "score", double.class));
            assertRejectedLikeJavac(directory, message, "private int java;\nprivate float ratio;");
            assertRejectedLikeJavac(directory, message, "String java = \"x\"; @Deprecated private double ratio;");
            assertRejectedLikeJavac(directory, message, "private static final int java = 1;\nprivate long[] counts;");
            assertRejectedLikeJavac(directory, message, "private String java;\nprivate transient int[] cache;");
            assertRejectedLikeJavac(directory, message, "private int java;\nprivate double[] ratios;\npublic String toString() { return \"\"; }");
            assertRejectedLikeJavac(directory, message,
                    "private int java;\nprivate double[] ratios;\npublic boolean equals(Object o) { return o == this; }\npublic int hashCode() { return 1; }");
            assertRejectedLikeJavac(directory, message, "private int java;\nprivate double ratio;\npublic String toString() { return \"\"; }");

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> generateMapped("private int java;\nprivate float ratio;"));
            assertTrue(failure.getMessage().contains("additional field 'ratio' of type 'float'"), failure.getMessage());
            assertTrue(failure.getMessage().endsWith("Rename the field in EntityCodeConfig.additionalClassBodySource"), failure.getMessage());
        }

        @Test
        void methodsLombokDoesNotTakeForItsOwnDontExemptTheFields(@TempDir final Path directory) throws IOException {
            final String message = "Additional field 'java' in entity class 'OrderHistory' obscures top-level package 'java'";

            assertRejectedLikeJavac(directory, message, "private int java;\nprivate double[] ratios;\n"
                    + "protected boolean canEqual(final Object other) { return other instanceof OrderHistory; }\npublic String toString() { return \"\"; }");
            assertRejectedLikeJavac(directory, message,
                    "private int java;\nprivate double ratio;\npublic static boolean equals(Object a, Object b) { return a == b; }\n"
                            + "public String toString() { return \"\"; }");
            assertRejectedLikeJavac(directory, message, "private int java;\nprivate float ratio;\npublic static int hashCode(int value) { return value; }");
            assertRejectedLikeJavac(directory, message, "private int java;\nprivate double ratio;\npublic boolean equals() { return false; }");
            assertRejectedLikeJavac(directory, message, "private int java;\nprivate long[] counts;\npublic boolean equals(Object o) { return o == this; }\n"
                    + "public int hashCode() { return 1; }\npublic String toString(int indent) { return \"\"; }");
            assertRejectedLikeJavac(directory, message,
                    "private int java;\nprivate double ratio;\n@lombok.experimental.Tolerate public static boolean equals(Object... others) { return false; }");
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .classNamesToImport(List.of("lombok.experimental.Tolerate"))
                            .additionalClassBodySource(
                                    "private int java;\nprivate double ratio;\n@Tolerate public static boolean equals(Object... others) { return false; }")
                            .build()));
            assertTrue(failure.getMessage().contains(message), failure.getMessage());
        }

        @Test
        void aGeneratedDollarFieldIsNotCounted(@TempDir final Path directory) throws IOException {
            for (final Class<?> type : List.of(byte[].class, double.class, float.class)) {
                final String code = generateMapped(null, new FieldMapping("status", "java", null), new FieldMapping("created_at", "$data", type));

                assertTrue(code.contains("    private String java;"), code);
                assertTrue(code.contains("    private " + type.getSimpleName() + " $data;"), code);
                assertEquals("", compileWithLombok(directory, "OrderHistory", code), code);
            }

            assertRejectedLikeJavac(directory, "Generated field 'java' for column 'status'", null, new FieldMapping("status", "java", null),
                    new FieldMapping("created_at", "data", byte[].class));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void generatedDollarFieldsDoNotProduceTwoNoArgConstructors(final boolean builder, @TempDir final Path directory) throws IOException {
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").fieldNameConverter((table, column) -> "$" + column).generateBuilder(builder).build());
            assertTrue(code.contains("    private String $status;"), code);
            assertEquals("", compileWithLombok(directory, "OrderHistory", code), code);
        }

        @Test
        void aMemberTypeNamedJavaIsRejected(@TempDir final Path directory) throws IOException {
            for (final String member : List.of("static class java { }", "public interface java { }", "enum java { A }", "record java(int a) { }",
                    "public @interface java { }", "public static class ja" + (char) 0x200B + "va { }")) {
                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateMapped(false, member), member);

                assertTrue(failure.getMessage().contains("Additional member type 'java' in entity class 'OrderHistory' obscures top-level package 'java'"),
                        failure.getMessage());
                assertTrue(failure.getMessage().endsWith("Rename the type in EntityCodeConfig.additionalClassBodySource"), failure.getMessage());
            }

            final String code = generateMapped(false, "static class java0 { }").replace("java0", "java");
            assertTrue(compileWithLombok(directory, "OrderHistory", code).contains("cannot find symbol"), code);

            for (final String member : List.of("static class Java { }", "static class javax { }", "public static class Holder { static class java { } }")) {
                final String accepted = generateMapped(false, member);

                assertTrue(accepted.contains(member), accepted);
                assertEquals("", compileWithLombok(directory, "OrderHistory", accepted), member);
            }
        }

        @Test
        void aGeneratedFieldNamedJavaIsAcceptedWhereItBreaksNothing(@TempDir final Path directory) throws IOException {
            String code = generateMapped("private java.util.List<java.lang.String> names;", new FieldMapping("status", "java", null));
            assertTrue(code.contains("    private String java;"), code);
            assertEquals("", compileWithLombok(directory, "OrderHistory", code));

            code = generateMapped("private Double ratio;\nprivate java.lang.Float other;", new FieldMapping("status", "java", null),
                    new FieldMapping("id", "score", Double.class));
            assertEquals("", compileWithLombok(directory, "OrderHistory", code));

            code = generateMapped("private float ratio;", new FieldMapping("status", "lombok", null), new FieldMapping("id", "score", double.class));
            assertTrue(code.contains("    private String lombok;"), code);
            assertEquals("", compileWithLombok(directory, "OrderHistory", code));

            code = generateMapped("private float[] ratios;", new FieldMapping("status", "javax", null), new FieldMapping("id", "Java", double.class));
            assertEquals("", compileWithLombok(directory, "OrderHistory", code));
        }

        @ParameterizedTest
        @ValueSource(strings = { "private int java;\nprivate static double RATE = 1.5d;\nprivate static final byte[] EMPTY = { };",
                "private int java;\nprivate double $ratio;", "private int java;\nprivate transient double ratio;",
                "private int java;\n@lombok.EqualsAndHashCode.Exclude private double ratio;",
                "private int java;\n@lombok.EqualsAndHashCode.Exclude @lombok.ToString.Exclude private byte[] data;",
                "private int java;\nprivate double ratio;\npublic boolean equals(Object o) { return o == this; }\npublic int hashCode() { return 1; }",
                "private int java;\nprivate double[] ratios;\npublic boolean equals(Object o) { return o == this; }\npublic int hashCode() { return 1; }\n"
                        + "public String toString() { return \"\"; }",
                "private int java;\npublic static class Nested { double ratio; byte[] data; }",
                "public static class Nested { int java; }\nprivate double ratio;",
                "private int java;\nprivate double ratio;\npublic boolean equals(Object... others) { return false; }",
                "private int java;\nprivate double[] ratios;\npublic boolean equals(OrderHistory this, Object o) { return o == this; }\n"
                        + "public int hashCode(int... seeds) { return 1; }\npublic String toString(String... parts) { return \"\"; }" })
        void anAdditionalFieldNamedJavaIsAcceptedWhereLombokGeneratesNoAffectedCode(final String body, @TempDir final Path directory) throws IOException {
            final String code = generateMapped(false, body);

            assertTrue(code.contains(body), code);
            assertEquals("", compileWithLombok(directory, "OrderHistory", code), body);
        }
    }

    // ---- Generated java.lang.Object field named equals ----

    @Nested
    class GeneratedEqualsField {

        private static final String EQUALS_FIELD = "private Object equals;";

        @BeforeEach
        void setUpEqualsColumn() throws SQLException {
            setupFullGenerateEntityClassMock();
            when(resultSetMetaData.getColumnLabel(3)).thenReturn("equals");
            when(resultSetMetaData.getColumnName(3)).thenReturn("equals");
            when(resultSetMetaData.getColumnType(3)).thenReturn(Types.JAVA_OBJECT);
            when(resultSetMetaData.getColumnClassName(3)).thenReturn("java.lang.Object");
        }

        private String generateEquals(final String body, final List<String> classNamesToImport) {
            return generateEquals("OrderHistory", body, classNamesToImport);
        }

        private String generateEquals(final String className, final String body, final List<String> classNamesToImport) {
            return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config(className, body, classNamesToImport));
        }

        private EntityCodeConfig config(final String className, final String body, final List<String> classNamesToImport) {
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .packageName("com.landawn.abacus.jdbc")
                    .className(className)
                    .generateBuilder(true)
                    .additionalClassBodySource(body)
                    .build();

            if (classNamesToImport != null) {
                config.setClassNamesToImport(classNamesToImport);
            }

            return config;
        }

        private void assertCompilesBuilder(final Path directory, final String code, final String... otherSources) throws IOException {
            final List<String> args = new ArrayList<>(List.of("-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                    "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.resolve("out").toString()));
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
            final int exitCode = TestJavaCompiler.run(diagnostics, args.toArray(new String[0]));
            assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
            assertTrue(Files.exists(directory.resolve("out/com/landawn/abacus/jdbc/OrderHistory$OrderHistoryBuilder.class")), "Lombok builder generated");
        }

        private void assertEqualsCollisionRejected(final String type, final Runnable generation) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, generation::run);
            assertTrue(failure.getMessage()
                    .contains("Generated field 'equals' of type '" + type + "' in entity class 'OrderHistory' causes Lombok @Builder to "
                            + "generate Builder.equals(Object), colliding with java.lang.Object.equals(Object)"),
                    failure.getMessage());
        }

        @ParameterizedTest
        @ValueSource(strings = { "public static class Object { }", "enum Object { A }", "private int other; static final class Object { }" })
        void aGeneratedEqualsFieldIsRejectedWhenTheBodyDeclaresAnObjectType(final String body) {
            assertEqualsCollisionRejected("java.lang.Object", () -> generateEquals(body, null));
        }

        @Test
        void aGeneratedEqualsFieldIsRejectedWhenAnotherObjectTypeIsImported() {
            assertEqualsCollisionRejected("java.lang.Object", () -> generateEquals(null, List.of("com.example.Object")));
            assertEqualsCollisionRejected("java.lang.Object", () -> generateEquals(null, List.of(" com.example.Object ")));
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void aGeneratedJavaLangObjectEqualsFieldIsRejectedWhileObjectIsShadowed(final boolean nullType) {
            final EntityCodeConfig config = config("OrderHistory", null, List.of("com.acme.Object"));
            config.setFieldTypeConverter((entity, field, column, type) -> "equals".equals(field) ? (nullType ? null : "") : type);

            assertEqualsCollisionRejected("java.lang.Object", () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));

            config.setClassNamesToImport(null);
            config.setAdditionalClassBodySource("public static class Object { }");
            assertEqualsCollisionRejected("java.lang.Object", () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
        }

        @Test
        void aMappedEqualsFieldIsRejectedWhenTheBodyDeclaresAnObjectType() throws SQLException {
            when(resultSetMetaData.getColumnLabel(3)).thenReturn("status");
            when(resultSetMetaData.getColumnName(3)).thenReturn("status");
            when(resultSetMetaData.getColumnType(3)).thenReturn(Types.VARCHAR);
            when(resultSetMetaData.getColumnClassName(3)).thenReturn("java.lang.String");

            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .generateBuilder(true)
                    .customFieldMappings(List.of(new FieldMapping("status", "equals", Object.class)))
                    .additionalClassBodySource("public static class Object { }")
                    .build();

            assertEqualsCollisionRejected("java.lang.Object", () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));

            config.setAdditionalClassBodySource("public static class MyObject { }");
            assertEqualsCollisionRejected("Object", () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
        }

        @Test
        void aGeneratedEqualsFieldOfTheOwnObjectTypeIsAccepted(@TempDir final Path directory) throws IOException {
            final EntityCodeConfig config = config("OrderHistory", null, List.of("com.example.Object"));
            config.setFieldTypeConverter((entity, field, column, type) -> "equals".equals(field) ? "com.example.Object" : type);

            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

            assertTrue(code.contains("private com.example.Object equals;"), code);
            assertCompilesBuilder(directory, code, "com/example/Object.java", "package com.example;\n\npublic class Object {\n}\n");
        }

        @Test
        void aGeneratedEqualsFieldIsStillRejectedWhileObjectMeansJavaLangObject() {
            assertEqualsCollisionRejected("Object", () -> generateEquals(null, null));

            for (final String body : List.of("private int other;", "public static class MyObject { }", "@SuppressWarnings(\"class Object\") void m() { }")) {
                assertEqualsCollisionRejected("Object", () -> generateEquals(body, null));
            }

            assertEqualsCollisionRejected("Object", () -> generateEquals(null, List.of("java.lang.Object")));
            assertEqualsCollisionRejected("Object", () -> generateEquals(null, List.of("com.example.MyObject")));
        }

        @Test
        void aGeneratedObjectFieldIsEmittedQualifiedWithoutBuilder() {
            final EntityCodeConfig config = config("OrderHistory", "public static class Object { }", null);
            config.setGenerateBuilder(false);

            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

            assertTrue(code.contains("private java.lang.Object equals;"), code);
            assertTrue(!code.contains(EQUALS_FIELD), code);
        }

        @Test
        void aGeneratedWaitFieldIsStillRejectedWhenTheBodyDeclaresAnObjectType() {
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .generateBuilder(true)
                    .customFieldMappings(List.of(new FieldMapping("id", "wait", long.class)))
                    .additionalClassBodySource("public static class Object { }")
                    .build();

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
            assertTrue(failure.getMessage()
                    .contains("Generated field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate Builder.wait(long)"),
                    failure.getMessage());
        }

        @Test
        void aGeneratedObjectFieldInAClassNamedObjectIsStillRejected() {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateEquals("Object", null, null));
            assertTrue(failure.getMessage().contains("Generated class name 'Object' shadows java.lang.Object"), failure.getMessage());
        }
    }

    // ---- Entity classes named like Lombok annotations ----

    @Nested
    class LombokNamedClasses {

        @BeforeEach
        void setUpMetadata() throws SQLException {
            setupFullGenerateEntityClassMock();
            final ResultSet pkRs = Mockito.mock(ResultSet.class);
            when(databaseMetaData.getPrimaryKeys(null, null, "data")).thenReturn(pkRs);
        }

        private void assertCollision(final String lombokClassName, final EntityCodeConfig config) {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY, config));
            assertTrue(e.getMessage().contains("collides with the imported type '" + lombokClassName + "'"), e.getMessage());
        }

        @Test
        void aTableNamedDataGeneratesClassDataWithQualifiedLombokData(@TempDir final Path directory) throws IOException {
            final String code = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "data", QUERY, null);

            assertTrue(code.contains("@lombok.Data\n@NoArgsConstructor\n@AllArgsConstructor\n@Table(name = \"data\")\npublic class Data {"), code);
            assertFalse(code.contains("import lombok.Data;"), code);
            assertTrue(code.contains("import lombok.NoArgsConstructor;"), code);
            assertEquals("", compileWithLombok(directory, "Data", code), code);
        }

        @Test
        void classesNamedBuilderAndAccessorsCompile(@TempDir final Path directory) throws IOException {
            final String builder = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                    EntityCodeConfig.builder().className("Builder").generateBuilder(true).generateChainAccessors(true).build());

            assertTrue(builder.contains("@lombok.Builder\n@Data\n"), builder);
            assertFalse(builder.contains("import lombok.Builder;"), builder);
            assertEquals("", compileWithLombok(directory, "Builder", builder), builder);

            final String accessors = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                    EntityCodeConfig.builder().className("Accessors").generateChainAccessors(true).build());

            assertTrue(accessors.contains("@lombok.experimental.Accessors(chain = true)\n"), accessors);
            assertFalse(accessors.contains("import lombok.experimental.Accessors;"), accessors);
            assertEquals("", compileWithLombok(directory, "Accessors", accessors), accessors);
        }

        @Test
        void theCollisionIsStillReportedWhenTheImportIsRequestedOrTheBodyUsesTheName() {
            final IllegalArgumentException requested = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil
                    .generateEntityClassByQuery(connection, "data", QUERY, EntityCodeConfig.builder().classNamesToImport(List.of("lombok.Data")).build()));
            assertTrue(requested.getMessage().contains("collides with the imported type 'lombok.Data'"), requested.getMessage());

            final IllegalArgumentException bodyUse = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                            EntityCodeConfig.builder()
                                    .className("Builder")
                                    .generateBuilder(true)
                                    .additionalClassBodySource("    @Builder.Default\n    private int count = 1;")
                                    .build()));
            assertTrue(bodyUse.getMessage().contains("collides with the imported type 'lombok.Builder'"), bodyUse.getMessage());
        }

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

            assertCollision("lombok.AllArgsConstructor",
                    EntityCodeConfig.builder()
                            .className("AllArgsConstructor")
                            .fieldNameConverter((table, column) -> "$" + column.replace("_", ""))
                            .additionalClassBodySource("    @AllArgsConstructor\n    static class Pair {\n        int left;\n    }")
                            .build());
        }

        @Test
        void aBodyUseOfAnAlwaysEmittedLombokAnnotationNamedLikeTheClassIsReported() {
            assertCollision("lombok.Data",
                    EntityCodeConfig.builder()
                            .className("Data")
                            .additionalClassBodySource("    @Data\n    static class Inner {\n        int x;\n    }")
                            .build());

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
            assertEquals("", compileWithLombok(directory, "Builder", code), code);
        }

        @Test
        void aClassNamedLikeANotEmittedAnnotationCompilesWithoutABareBodyUse(@TempDir final Path directory) throws IOException {
            final String builder = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                    EntityCodeConfig.builder().className("Builder").generateBuilder(false).additionalClassBodySource("    private int count = 1;").build());

            assertFalse(builder.contains("lombok.Builder"), builder);
            assertEquals("", compileWithLombok(Files.createDirectory(directory.resolve("builder")), "Builder", builder), builder);

            final String accessors = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                    EntityCodeConfig.builder()
                            .className("Accessors")
                            .generateChainAccessors(false)
                            .additionalClassBodySource("    @lombok.experimental.Accessors(fluent = true)\n    private String nickname;")
                            .build());

            assertFalse(accessors.contains("import lombok.experimental.Accessors;"), accessors);
            assertEquals("", compileWithLombok(Files.createDirectory(directory.resolve("accessors")), "Accessors", accessors), accessors);
        }
    }

    // ---- Identifier-ignorable characters in Lombok checks, class/field/package/import names ----

    @Nested
    class IgnorableIdentifiers {

        private static final String ZWSP = String.valueOf((char) 0x200B);
        private static final String ESCAPED_ZWSP = (char) 92 + "u200B";
        private static final String SUPP_IGNORABLE = Character.toString(0xE0001);
        private static final List<String> IGNORABLES = List.of(ZWSP, ESCAPED_ZWSP, String.valueOf((char) 1), String.valueOf((char) 0xAD));
        private static final List<String> RAW_IGNORABLES = List.of(ZWSP, String.valueOf((char) 1), String.valueOf((char) 0xAD));

        private static final String WAIT_MESSAGE = "Additional field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate "
                + "Builder.wait(long)";

        private static final String[] ACME_OBJECT = { "com/acme/Object.java", "package com.acme;\n\npublic class Object {\n}\n" };
        private static final String[] ACME_STRING = { "com/acme/String.java", "package com.acme;\n\npublic class String {\n}\n" };

        private String generateForClass(final String className, final String body) {
            return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className(className).generateBuilder(true).additionalClassBodySource(body).build());
        }

        private String generateBody(final String body) {
            return generateForClass("OrderHistory", body);
        }

        private String generateWithMappedColumn(final String fieldName, final Class<?> fieldType, final String body) {
            return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .generateBuilder(true)
                            .customFieldMappings(List.of(new FieldMapping("status", fieldName, fieldType)))
                            .additionalClassBodySource(body)
                            .build());
        }

        private void assertRejectedBody(final String body, final String expectedMessageFragment) {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generateBody(body), body);
            assertTrue(failure.getMessage().contains(expectedMessageFragment), failure.getMessage());
        }

        private String generateUnchecked(final String body, final String field) {
            return generateBody(body + "\nprivate int placeHolder;").replace("private int placeHolder;", field);
        }

        private String generateUncheckedMapped(final String fieldName, final Class<?> fieldType) {
            return generateWithMappedColumn("placeHolder", fieldType, "").replace("placeHolder", fieldName);
        }

        private void assertClassNameRejected(final String className, final List<String> classNamesToImport, final String expectedMessageFragment) {
            final EntityCodeConfig config = EntityCodeConfig.builder().className(className).classNamesToImport(classNamesToImport).build();
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config), expectedMessageFragment);

            assertTrue(failure.getMessage().contains(expectedMessageFragment), failure.getMessage());
        }

        private void setupFullGenerateEntityClassMockQuietly() {
            try {
                setupFullGenerateEntityClassMock();
            } catch (final SQLException e) {
                throw new IllegalStateException(e);
            }
        }

        static Stream<String> leadingIgnorableClassNames() {
            return Stream.of("\u200BUser", "\u0001Order", "\u00ADItem", SUPP_IGNORABLE + "User");
        }

        @ParameterizedTest
        @MethodSource("leadingIgnorableClassNames")
        void checkEntityCodeConfig_rejectsLeadingIgnorableCharOnClassName(final String badClassName) {
            final Connection unusedConn = mock(Connection.class);
            final EntityCodeConfig config = EntityCodeConfig.builder().className(badClassName).build();

            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass(unusedConn, "orders", config));
            assertTrue(ex.getMessage().contains("not a valid Java type name"), ex.getMessage());
            verifyNoInteractions(unusedConn);
        }

        @Test
        void supplementaryIdentifierIgnorableCodePoints_areStrippedLikeBmpIgnorables() throws SQLException {
            setupFullGenerateEntityClassMock();

            final EntityCodeConfig dataCollision = EntityCodeConfig.builder()
                    .className("Da" + SUPP_IGNORABLE + "ta")
                    .classNamesToImport(List.of("lombok.Data"))
                    .build();
            assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, dataCollision))
                    .getMessage()
                    .contains("Generated class name 'Data' collides with the imported type 'lombok.Data'"));

            final String cleanClassCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("Order" + SUPP_IGNORABLE + "History").build());
            assertTrue(cleanClassCode.contains("public class OrderHistory {"), cleanClassCode);
            assertFalse(cleanClassCode.contains(SUPP_IGNORABLE), cleanClassCode);

            final EntityCodeConfig waitCollision = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .generateBuilder(true)
                    .additionalClassBodySource("private long wa" + SUPP_IGNORABLE + "it;")
                    .build();
            assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, waitCollision))
                    .getMessage()
                    .contains("Builder.wait(long)"));

            final EntityCodeConfig importCollision = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .classNamesToImport(List.of("com.acme.Order" + SUPP_IGNORABLE + "History"))
                    .build();
            assertTrue(
                    assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, importCollision))
                            .getMessage()
                            .contains("collides with the imported type 'com.acme.OrderHistory'"));

            final EntityCodeConfig competingSupp = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .classNamesToImport(List.of("jakarta.persistence.Ta" + SUPP_IGNORABLE + "ble"))
                    .build();
            assertFalse(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, competingSupp).contains("jakarta.persistence"));
        }

        @Tag("integration")
        @Test
        void aBuilderMethodSpelledWithAnIgnorableCharacterExemptsTheField(@TempDir final Path directory) throws IOException {
            for (final String ignorable : IGNORABLES) {
                final String builder = "public static class OrderHistoryBuilder { public OrderHistoryBuilder wa" + ignorable
                        + "it(Long value) { return this; } }";
                final String body = "private long wait;\n" + builder;

                final String code = generateBody(body);
                assertTrue(code.contains(body), code);
                assertEquals("", compileWithLombok(directory, "OrderHistory", code), body);

                final String mapped = generateWithMappedColumn("wait", long.class, builder);
                assertTrue(mapped.contains("private long wait;"), mapped);
                assertEquals("", compileWithLombok(directory, "OrderHistory", mapped), builder);

                final String spelled = "private long wait;\npublic static cl" + ignorable + "ass OrderHistoryBui" + ignorable
                        + "lder { public OrderHistoryBuilder wait(Long value) { return this; } }";
                assertEquals("", compileWithLombok(directory, "OrderHistory", generateBody(spelled)), spelled);

                assertRejectedBody("private long wait;\n" + builder.replace("it(Long", "iting(Long"), WAIT_MESSAGE);
            }
        }

        @Tag("integration")
        @Test
        void aGetterNamedMethodSpelledWithAnIgnorableCharacterExemptsAClassField(@TempDir final Path directory) throws IOException {
            for (final String ignorable : IGNORABLES) {
                final String method = "public Object getcl" + ignorable + "ass() { return null; }";
                final String body = method + "\nprivate Object Class;";

                final String code = generateBody(body);
                assertTrue(code.contains(body), code);
                assertEquals("", compileWithLombok(directory, "OrderHistory", code), body);

                final String mapped = generateWithMappedColumn("Class", String.class, method);
                assertTrue(mapped.contains("private String Class;"), mapped);
                assertEquals("", compileWithLombok(directory, "OrderHistory", mapped), method);

                assertRejectedBody("public Object getcl" + ignorable + "ass(int a) { return null; }\nprivate Object Class;", "to generate getClass()");
            }
        }

        @Tag("integration")
        @Test
        void aFieldSpelledWithAnIgnorableCharacterIsCheckedAsJavacReadsIt(@TempDir final Path directory) throws IOException {
            for (final String ignorable : IGNORABLES) {
                for (final String field : List.of("private long wa" + ignorable + "it;", "private long wait" + ignorable + ";",
                        "private lo" + ignorable + "ng wait;")) {
                    assertRejectedBody(field, WAIT_MESSAGE);
                    assertTrue(compileWithLombok(directory, "OrderHistory", generateUnchecked("", field))
                            .contains("wait(long) in OrderHistoryBuilder cannot override wait(long)"), field);
                }

                final String classField = "private Object Cl" + ignorable + "ass;";
                assertRejectedBody(classField,
                        "Additional field 'Class' of type 'Object' in entity class 'OrderHistory' causes Lombok @Data to generate getClass()");
                assertTrue(compileWithLombok(directory, "OrderHistory", generateUnchecked("", classField))
                        .contains("getClass() in OrderHistory cannot override getClass()"), classField);

                final String equalsField = "private Obj" + ignorable + "ect eq" + ignorable + "uals;";
                assertRejectedBody(equalsField, "causes Lombok @Builder to generate Builder.equals(Object)");
                assertTrue(compileWithLombok(directory, "OrderHistory", generateUnchecked("", equalsField))
                        .contains("equals(Object) in OrderHistoryBuilder cannot override equals(Object)"), equalsField);

                final String exempt = "private long wa" + ignorable
                        + "it;\npublic static class OrderHistoryBuilder { public OrderHistoryBuilder wait(Long value) " + "{ return this; } }\nprivate sta"
                        + ignorable + "tic long equals;";
                assertEquals("", compileWithLombok(directory, "OrderHistory", generateBody(exempt)), exempt);
            }
        }

        @Tag("integration")
        @Test
        void ignorableCharactersInCommentsAndLiteralsAreKept(@TempDir final Path directory) throws IOException {
            for (final String ignorable : List.of(ZWSP, ESCAPED_ZWSP)) {
                for (final String body : List.of("/* *" + ignorable + "/ private long wait; */\nprivate int other;",
                        "private String s = \"" + ignorable + "\\\"; private long wait; //\";",
                        "// " + ignorable + "\nprivate char c = '" + ignorable + "';")) {
                    final String code = generateBody(body);
                    assertTrue(code.contains(body), code);
                    assertEquals("", compileWithLombok(directory, "OrderHistory", code), body);
                }
            }
        }

        @Tag("integration")
        @Test
        void aClassNameSpelledWithAnIgnorableCharacterNamesTheBuilderClass(@TempDir final Path directory) throws IOException {
            final String body = "private long wait;\npublic static class OrderHistoryBuilder { public OrderHistoryBuilder wait(Long value) { return this; } }";
            final String code = generateForClass("Order" + ZWSP + "History", body);

            assertTrue(code.contains(body), code);
            assertEquals("", compileWithLombok(directory, "OrderHistory", code));
        }

        @Tag("integration")
        @Test
        void aMappedFieldNameSpelledWithAnIgnorableCharacterIsCheckedAsJavacReadsIt(@TempDir final Path directory) throws IOException {
            for (final String ignorable : RAW_IGNORABLES) {
                IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                        () -> generateWithMappedColumn("wa" + ignorable + "it", long.class, ""));
                assertTrue(failure.getMessage()
                        .contains("Generated field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate Builder.wait(long)"),
                        failure.getMessage());
                assertTrue(compileWithLombok(directory, "OrderHistory", generateUncheckedMapped("wa" + ignorable + "it", long.class))
                        .contains("wait(long) in OrderHistoryBuilder cannot override wait(long)"));

                failure = assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("Cl" + ignorable + "ass", String.class, ""));
                assertTrue(
                        failure.getMessage()
                                .contains("Generated field 'Class' of type 'String' in entity class 'OrderHistory' causes Lombok @Data to generate getClass()"),
                        failure.getMessage());
                assertTrue(compileWithLombok(directory, "OrderHistory", generateUncheckedMapped("Cl" + ignorable + "ass", String.class))
                        .contains("getClass() in OrderHistory cannot override getClass()"));

                failure = assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("equals" + ignorable, Object.class, ""));
                assertTrue(failure.getMessage().contains("causes Lombok @Builder to generate Builder.equals(Object)"), failure.getMessage());
                assertTrue(compileWithLombok(directory, "OrderHistory", generateUncheckedMapped("equals" + ignorable, Object.class))
                        .contains("equals(Object) in OrderHistoryBuilder cannot override equals(Object)"));

                failure = assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("i" + ignorable + "f", String.class, ""));
                assertTrue(failure.getMessage().contains("is read by javac as 'if'"), failure.getMessage());
                assertNotEquals("", compileWithLombok(directory, "OrderHistory", generateUncheckedMapped("i" + ignorable + "f", String.class)));

                failure = assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("i" + ignorable + "d", String.class, ""));
                assertTrue(failure.getMessage().contains("both map to generated field 'id'"), failure.getMessage());
                assertTrue(compileWithLombok(directory, "OrderHistory", generateUncheckedMapped("i" + ignorable + "d", String.class))
                        .contains("variable id is already defined"));

                final String exempt = generateWithMappedColumn("wa" + ignorable + "it", long.class,
                        "public static class OrderHistoryBuilder { public OrderHistoryBuilder wait(Long value) { return this; } }");
                assertTrue(exempt.contains("private long wait;"), exempt);
                assertEquals("", compileWithLombok(directory, "OrderHistory", exempt));
            }
        }

        @Tag("integration")
        @Test
        void aGeneratedFieldNameIsEmittedAsJavacReadsIt(@TempDir final Path directory) throws IOException {
            for (final String ignorable : RAW_IGNORABLES) {
                final String supplied = "sta" + ignorable + "te";

                for (final boolean mapped : new boolean[] { true, false }) {
                    final EntityCodeConfig.EntityCodeConfigBuilder config = EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .generateBuilder(true)
                            .generateCopyMethod(true)
                            .generatePropNameTable(true)
                            .idFields(List.of(supplied));

                    if (mapped) {
                        config.customFieldMappings(List.of(new FieldMapping("status", supplied, String.class)));
                    } else {
                        config.fieldNameConverter((entity, column) -> "status".equalsIgnoreCase(column) ? supplied : column.toLowerCase().replace("_", ""));
                    }

                    final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config.build());

                    assertTrue(code.contains("    @Id"), code);
                    assertTrue(code.contains(mapped ? "private String state;" : "private Object state;"), code);
                    assertTrue(code.contains("copy.state = this.state;"), code);
                    assertTrue(code.contains("String state = \"state\";"), code);
                    assertTrue(code.indexOf(ignorable) < 0, code);
                    assertEquals("", compileWithLombok(directory, "OrderHistory", code));
                }
            }
        }

        @Tag("integration")
        @Test
        void theGeneratedClassNameIsCheckedAndEmittedAsJavacReadsIt(@TempDir final Path directory) throws IOException {
            setupFullGenerateEntityClassMockQuietly();

            for (final String ignorable : RAW_IGNORABLES) {
                final Path srcDir = directory.resolve("src" + (int) ignorable.charAt(0));
                final EntityCodeConfig config = EntityCodeConfig.builder()
                        .className("Order" + ignorable + "History")
                        .packageName("com.example.entity")
                        .srcDir(srcDir.toString())
                        .generateBuilder(true)
                        .generateCopyMethod(true)
                        .additionalClassBodySource(
                                "public static class OrderHistoryBuilder { public OrderHistoryBuilder wait(Long value) { return this; } }\nprivate long wait;")
                        .build();

                final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

                assertTrue(code.contains("public class OrderHistory {"), code);
                assertTrue(code.contains("public OrderHistory copy() {"), code);
                assertTrue(code.indexOf(ignorable) < 0, code);

                final Path packageDir = srcDir.resolve("com/example/entity");
                try (java.util.stream.Stream<Path> files = Files.list(packageDir)) {
                    assertEquals(List.of("OrderHistory.java"), files.map(file -> file.getFileName().toString()).toList());
                }
                assertEquals(code, Files.readString(packageDir.resolve("OrderHistory.java"), StandardCharsets.UTF_8));
                assertEquals("", compileWithLombok(directory, "OrderHistory", code));

                assertClassNameRejected("ja" + ignorable + "va", null, "Generated class name 'java' obscures top-level package 'java'");
                assertClassNameRejected("lom" + ignorable + "bok", null, "Generated class name 'lombok' obscures top-level package 'lombok'");
                assertClassNameRejected("Da" + ignorable + "ta", List.of("lombok.Data"),
                        "Generated class name 'Data' collides with the imported type 'lombok.Data'");
                assertClassNameRejected("Str" + ignorable + "ing", null, "Generated class name 'String' shadows java.lang.String");
                assertClassNameRejected("v" + ignorable + "ar", null, "Generated class name 'var' is not a valid Java type name");
                assertClassNameRejected(ignorable, null, "is not a valid Java type name");
                assertClassNameRejected("OrderHistory", List.of("com.acme.Order" + ignorable + "History"),
                        "Generated class name 'OrderHistory' collides with the imported type 'com.acme.OrderHistory'");
            }
        }

        @Tag("integration")
        @Test
        void packageNamesUseTheSameSpellingForAccessChecksSourceAndDirectories(@TempDir final Path directory) throws IOException {
            setupFullGenerateEntityClassMockQuietly();
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .packageName("com.landawn.abacus.jd" + ZWSP + "bc")
                    .srcDir(directory.toString())
                    .customFieldMappings(List.of(new FieldMapping("status", "status", TestEntity.class)))
                    .build();

            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
            assertTrue(code.startsWith("package com.landawn.abacus.jdbc;"), code);
            assertEquals(code, Files.readString(directory.resolve("com/landawn/abacus/jdbc/OrderHistory.java")));
            assertEquals("", compileWithLombok(directory, "OrderHistory", code));
        }

        @Test
        void aPackageSegmentThatJavacReadsAsAKeywordIsRejected() {
            for (final String ignorable : RAW_IGNORABLES) {
                final EntityCodeConfig config = EntityCodeConfig.builder().packageName("example.cl" + ignorable + "ass").build();
                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                        () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
                assertTrue(failure.getMessage().contains("not a valid Java package name"), failure.getMessage());
            }
        }

        @Test
        void aSupplementaryLetterIsPartOfTheMethodNameOrParameter() {
            final String letter = Character.toString(0x10400);
            assertRejectedBody("private String Class; public String " + letter + "getClass() { return null; }", "to generate getClass()");
            assertRejectedBody("private String Class; public String getClass(int " + letter + ") { return null; }", "to generate getClass()");
        }

        @Test
        void validatesKeywordsAndDetectsColumnCollisionsAfterRemovingIgnorableCharacters() {
            assertClassNameRejected("cl" + ZWSP + "ass", null, "Generated class name 'class' is not a valid Java type name");

            final IllegalArgumentException keyword = assertThrows(IllegalArgumentException.class,
                    () -> generateWithMappedColumn("n" + ZWSP + "ew", String.class, ""));
            assertTrue(keyword.getMessage().contains("column 'status' is read by javac as 'new'"), keyword.getMessage());

            final IllegalArgumentException collision = assertThrows(IllegalArgumentException.class,
                    () -> generateWithMappedColumn("i" + ZWSP + "d", String.class, ""));
            assertTrue(collision.getMessage().contains("Columns 'id' and 'status' both map to generated field 'id'"), collision.getMessage());
        }

        @Test
        void ignoresApparentDeclarationsInCommentsAndEscapedLiteralsWhenNormalizingIdentifiers() {
            final String body = "/* *" + ZWSP + "/ private long wait; */\nprivate char mark = '" + ZWSP + "';\n"
                    + "private String value = \"\\\"; private long wa" + ZWSP + "it;\";";
            assertTrue(generateBody(body).contains(body));
            assertRejectedBody(body + "\nprivate long wa" + ZWSP + "it;", WAIT_MESSAGE);
        }

        @Test
        void blankOrIgnorableImportsProduceTheSameImportsAsAnEmptyConfiguration() {
            final EntityCodeConfig config = EntityCodeConfig.builder().classNamesToImport(List.of("  ", "\t", ZWSP, " " + ZWSP + " ")).build();
            final String actual = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
            final String expected = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, EntityCodeConfig.builder().build());

            assertEquals(expected.lines().filter(line -> line.startsWith("import ")).toList(),
                    actual.lines().filter(line -> line.startsWith("import ")).toList());
        }

        @Test
        void equivalentImportsWithEmbeddedCommentsKeepTheirFirstSpelling() {
            final String first = "java.util /* ordered   type */ . SortedMap";
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .classNamesToImport(List.of(first, "java.util /* ordered type */.SortedMap", "static\tjava.util.Map . entry", "static java.util.Map.entry"))
                    .build();

            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

            assertEquals(List.of("import " + first + ";"), code.lines().filter(line -> line.endsWith("SortedMap;")).toList());
            assertEquals(1, code.lines().filter(line -> line.endsWith("entry;")).count());
        }

        @Test
        @Tag("integration")
        void aTrailingLineCommentCannotHideTheImportTerminator(@TempDir final Path directory) throws IOException {
            final String type = "java.util.SortedMap // first spelling";
            final String member = "static java.util.Map.entry " + "\\u002f\\u002f" + " factory";
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .classNamesToImport(List.of(type + "\r\n", "java.util.SortedMap", member, "static java.util.Map.entry",
                                    "java.util.// an internal comment\nSortedSet", "java.util./* // */Objects"))
                            .build());

            assertTrue(code.contains("import " + type + "\n;"), code);
            assertTrue(code.contains("import " + member + "\n;"), code);
            assertTrue(code.contains("import java.util.// an internal comment\nSortedSet;"), code);
            assertTrue(code.contains("import java.util./* // */Objects;"), code);
            assertEquals(1, code.lines().filter(line -> line.contains("SortedMap")).count());
            assertEquals("", compileWithLombokAndSources(directory, "OrderHistory", code), code);
        }

        @Test
        void deduplicatesImportsIgnoringWhitespaceButRetainsTheFirstSpelling() {
            final String type = "java \t. math.  BigDecimal";
            final String member = "static  java.util . Objects . requireNonNull";
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .classNamesToImport(List.of(type, "java.math.BigDecimal", member, "static java.util.Objects.requireNonNull"))
                    .build();
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
            assertEquals(List.of("import " + type + ";", "import " + member + ";"),
                    code.lines().filter(line -> line.endsWith("BigDecimal;") || line.endsWith("requireNonNull;")).toList());
        }

        @Test
        void aRequestedImportIsComparedByTheSimpleNameJavacReads() {
            for (final String ignorable : RAW_IGNORABLES) {
                final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        EntityCodeConfig.builder()
                                .className("OrderHistory")
                                .classNamesToImport(List.of("com.acme.Read" + ignorable + "Only"))
                                .readOnlyFields(List.of("status"))
                                .build());

                assertTrue(code.contains("    @com.landawn.abacus.annotation.ReadOnly\n"), code);
                assertTrue(!code.contains("import com.landawn.abacus.annotation.ReadOnly;"), code);
            }
        }

        @Tag("integration")
        @Test
        void aRequestedImportShadowingObjectIsReadAsJavacReadsIt(@TempDir final Path directory) throws IOException {
            for (final String ignorable : RAW_IGNORABLES) {
                for (final String requested : List.of("com.acme.Object", "com.acme.Obj" + ignorable + "ect")) {
                    final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder()
                                    .className("OrderHistory")
                                    .generateBuilder(true)
                                    .classNamesToImport(List.of(requested))
                                    .additionalClassBodySource("private Object equals;")
                                    .build());

                    assertTrue(code.contains("private Object equals;"), code);
                    assertEquals("", compileWithLombokAndSources(directory.resolve("c" + (int) ignorable.charAt(0) + requested.length()), "OrderHistory", code,
                            ACME_OBJECT), code);
                }
            }
        }

        @Tag("integration")
        @Test
        void aRequestedImportShadowingAJavaLangTypeIsReadAsJavacReadsIt(@TempDir final Path directory) throws Exception {
            setupFullGenerateEntityClassMockQuietly();

            for (final String ignorable : RAW_IGNORABLES) {
                final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        EntityCodeConfig.builder().className("OrderHistory").classNamesToImport(List.of("com.acme.Str" + ignorable + "ing")).build());

                assertTrue(code.contains("    private java.lang.String status;"), code);

                final Path caseDirectory = directory.resolve("c" + (int) ignorable.charAt(0));
                assertEquals("", compileWithLombokAndSources(caseDirectory, "OrderHistory", code, ACME_STRING), code);

                try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new java.net.URL[] { caseDirectory.resolve("out").toUri().toURL() },
                        JdbcCodeGenerationLombokTest.class.getClassLoader())) {
                    assertEquals(String.class, Class.forName("OrderHistory", false, loader).getDeclaredField("status").getType());
                }
            }
        }

        @Tag("integration")
        @Test
        void aRequestedImportKeepsTheJavaUtilImportOutAsJavacReadsIt(@TempDir final Path directory) throws IOException {
            for (final String ignorable : RAW_IGNORABLES) {
                final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        EntityCodeConfig.builder()
                                .className("OrderHistory")
                                .classNamesToImport(List.of("com.landawn.abacus.util.u.Opt" + ignorable + "ional"))
                                .additionalClassBodySource("private Optional<String> note;")
                                .build());

                assertTrue(!code.contains("import java.util.Optional;"), code);
                assertEquals("", compileWithLombokAndSources(directory.resolve("c" + (int) ignorable.charAt(0)), "OrderHistory", code), code);
            }
        }

        @Tag("integration")
        @Test
        void aBuiltInTypeUsedWithAnIgnorableCharacterKeepsItsImport(@TempDir final Path directory) throws IOException {
            for (final String ignorable : IGNORABLES) {
                final String body = "@Read" + ignorable + "Only private String extra;\nprivate Naming" + ignorable + "Policy policy;\n@Ty" + ignorable
                        + "pe(name = \"json\") private String payload;";
                final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource(body).build());

                assertTrue(code.contains(body), code);
                assertTrue(code.contains("import com.landawn.abacus.annotation.ReadOnly;"), code);
                assertTrue(code.contains("import com.landawn.abacus.util.NamingPolicy;"), code);
                assertTrue(code.contains("import com.landawn.abacus.annotation.Type;"), code);
                assertEquals("", compileWithLombokAndSources(directory.resolve("c" + (int) ignorable.charAt(0) + ignorable.length()), "OrderHistory", code),
                        code);
            }
        }
    }

    @Nested
    class MethodParameterAndBuilderEdgeCases {

        @BeforeEach
        void setupColumns() throws SQLException {
            setupFullGenerateEntityClassMock();
        }

        @Test
        void mayBeCallableWithArguments_handlesMalformedListsIntersectionsAndReceiverVariants() {
            // Unclosed '<', malformed '(' inside params, receiver variants:
            // "OrderHistory this []", bare "this", duplicate "this", and spaced method name "getClass ()".
            for (final String methodDecl : List.of("void getClass(List<String x) {}", "void getClass((int) x) {}", "void getClass(OrderHistory this []) {}",
                    "void getClass(this) {}", "void getClass(OrderHistory this, int this) {}", "void getClass () {}")) {
                final String code = generate("private int Class;\n" + methodDecl, false);
                assertTrue(code.contains("private int Class;"), methodDecl + "\n" + code);
            }

            // Intersection parameter requires 1 argument -> Lombok still generates getClass() -> rejected.
            assertThrows(IllegalArgumentException.class, () -> generate("private int Class;\nvoid getClass(A & B x) {}", false));

            // equals(OrderHistory this) takes 0 formal args (not 1), so Lombok STILL generates equals(Object) and rejects field 'java' with double.
            assertThrows(IllegalArgumentException.class,
                    () -> generate("private int java;\nprivate double amount;\npublic boolean equals(OrderHistory this) { return true; }", false));
        }

        @Test
        void tolerateImportAndClassShadowingEdgeCases() {
            // Class named Tolerate shadows simple name Tolerate (isSimpleNameCertainlyImported L1577); importing lombok.experimental.Tolerate then collides.
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder()
                                    .className("Tolerate")
                                    .classNamesToImport(List.of("lombok.experimental.Tolerate"))
                                    .additionalClassBodySource("private int Class;\n@Tolerate public void getClass() {}")
                                    .build()));

            // Tolerate imported, but method has a different annotation (@Override) -> carriesLombokTolerate L1616 false branch.
            final String otherAnn = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .classNamesToImport(List.of("lombok.experimental.Tolerate"))
                            .additionalClassBodySource("private int Class;\n@Override public void getClass() {}")
                            .build());
            assertTrue(otherAnn.contains("private int Class;"), otherAnn);
        }

        @Test
        void builderExemptNames_handlesUnclosedBuilderAndMalformedBuilderMembers() {
            // Unclosed builder class (range[1] < 0) -> builder checks skipped (returns null).
            assertTrue(generate("private long wait;\npublic static class OrderHistoryBuilder { int x;", true).contains("private long wait;"));
            // Builder member with no identifier before '(' (nameStart == declarationHead.length()).
            assertTrue(generate("private long wait;\npublic static class OrderHistoryBuilder { () {} }", true).contains("private long wait;"));
            // Builder member with malformed '@' left in declaration (decl.indexOf('@') >= 0).
            assertTrue(generate("private long wait;\npublic static class OrderHistoryBuilder { void m(@123) {} }", true).contains("private long wait;"));
        }

        @Test
        void builderDefaultAndConstructorContributionEdgeCases() throws SQLException {
            when(resultSetMetaData.getColumnCount()).thenReturn(1);
            when(resultSetMetaData.getColumnLabel(1)).thenReturn("$id");
            when(resultSetMetaData.getColumnName(1)).thenReturn("$id");
            when(resultSetMetaData.getColumnClassName(1)).thenReturn("java.lang.Long");

            // Initialized final field with generateBuilder = false -> does NOT contribute constructor arg -> no @AllArgsConstructor.
            final String noBuilderCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").generateBuilder(false).additionalClassBodySource("private final int x = 1;").build());
            assertFalse(noBuilderCode.contains("@AllArgsConstructor"), noBuilderCode);

            // @Builder.Default without competing Builder import -> contributes constructor arg -> emits @AllArgsConstructor.
            final String validBuilderDefault = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .generateBuilder(true)
                            .additionalClassBodySource("@Builder.Default private final int x = 1;")
                            .build());
            assertTrue(validBuilderDefault.contains("@AllArgsConstructor"), validBuilderDefault);

            // @Builder.Default when simple name Builder is imported from elsewhere -> not Lombok's @Builder.Default.
            final String foreignBuilderCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .generateBuilder(true)
                            .classNamesToImport(List.of("com.acme.Builder"))
                            .additionalClassBodySource("@Builder.Default private final int x = 1;")
                            .build());
            assertFalse(foreignBuilderCode.contains("@AllArgsConstructor"), foreignBuilderCode);

            // Bare @Default when class is named Default -> shadowed, does NOT contribute constructor arg.
            final String defaultClassCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("Default")
                            .generateBuilder(true)
                            .classNamesToImport(List.of("lombok.Builder.*"))
                            .additionalClassBodySource("@Default private final int x = 1;")
                            .build());
            assertFalse(defaultClassCode.contains("@AllArgsConstructor"), defaultClassCode);

            // Bare @Default when a member type is named Default -> shadowed.
            final String defaultMemberCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .generateBuilder(true)
                            .classNamesToImport(List.of("lombok.Builder.Default"))
                            .additionalClassBodySource("public static @interface Default {}\n@Default private final int x = 1;")
                            .build());
            assertFalse(defaultMemberCode.contains("@AllArgsConstructor"), defaultMemberCode);
        }

        @Test
        void fieldNamedJavaAndMayBeLombokAnnotationEdgeCases() {
            // toString declared, equalsGenerated = true, transient array field -> byData is false (equals skips transient, toString is user-defined).
            final String transientArrayOk = generate("private int java;\nprivate transient byte[] data;\npublic String toString() { return \"\"; }", false);
            assertTrue(transientArrayOk.contains("private transient byte[] data;"), transientArrayOk);

            // Both toString and hashCode declared, builder enabled -> byData is false, builder still breaks on array field.
            final IllegalArgumentException builderOnlyEx = assertThrows(IllegalArgumentException.class,
                    () -> generate("private int java;\nprivate byte[] data;\npublic String toString() { return \"\"; }\npublic int hashCode() { return 0; }",
                            true));
            assertTrue(builderOnlyEx.getMessage().contains("@Builder"), builderOnlyEx.getMessage());

            // mayBeLombokAnnotation: @EqualsAndHashCode.Exclude, @ToString.Exclude, @Exclude, @lombok.ToString.Exclude vs @Deprecated.
            for (final String ann : List.of("@lombok.ToString.Exclude", "@EqualsAndHashCode.Exclude", "@ToString.Exclude", "@Exclude")) {
                final String ok = generate("private int java;\n" + ann + " private double d;", false);
                assertTrue(ok.contains(ann), ok);
            }
            assertThrows(IllegalArgumentException.class, () -> generate("private int java;\n@Deprecated private double d;", false));
        }

        @Test
        void constructorDeclarationEdgeCases_packagePrivateNestedGenericsAndUnclosedAngle() {
            // Package-private constructor (nameStart == 0 -> hits return true at end of isConstructorDeclaration),
            // nested generic type param constructor, and unclosed '<' before method name (hits depth != 0 -> return false).
            final String code = generate(
                    "OrderHistory() {}\npublic <T extends java.util.List<String>> OrderHistory(T t) {}\nprivate int Class;\n<T getClass() {}", false);
            assertTrue(code.contains("OrderHistory() {}"), code);
        }
    }
}
