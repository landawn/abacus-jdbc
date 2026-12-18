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

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping;

/**
 * The Lombok collision check of entity code generation compares the names of the additional class body as javac reads
 * them (JLS 3.8): identifier-ignorable characters, such as the zero-width space, are no part of an identifier or keyword,
 * whether written as they are or as Unicode escapes. Every rule is backed by a compilation with javac and Lombok.
 */
class JdbcCodeGenerationIgnorableIdentifierTest extends JdbcCodeGenerationUtilTestSupport {

    // Written with casts: the zero-width space, its Unicode escape (a backslash, 'u' and four digits), a control
    // character and the soft hyphen.
    private static final String ZWSP = String.valueOf((char) 0x200B);
    private static final String ESCAPED_ZWSP = (char) 92 + "u200B";
    private static final List<String> IGNORABLES = List.of(ZWSP, ESCAPED_ZWSP, String.valueOf((char) 1), String.valueOf((char) 0xAD));

    private static final String WAIT_MESSAGE = "Additional field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate "
            + "Builder.wait(long)";

    private String generate(final String className, final String body) {
        return JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className(className).generateBuilder(true).additionalClassBodySource(body).build());
    }

    private String generate(final String body) {
        return generate("OrderHistory", body);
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

    private void assertRejected(final String body, final String expectedMessageFragment) {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate(body), body);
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

    /** The source javac rejects for the given body: generated with a placeholder field, which is then replaced. */
    private String generateUnchecked(final String body, final String field) {
        return generate(body + "\nprivate int placeHolder;").replace("private int placeHolder;", field);
    }

    // A builder method "wa<U+200B>it(Long)" is the method wait: Lombok generates no wait(long) next to it. Its spelling
    // was compared, so the field "long wait" was rejected although the source compiles.
    @Tag("integration")
    @Test
    void aBuilderMethodSpelledWithAnIgnorableCharacterExemptsTheField(@TempDir final Path directory) throws IOException {
        for (final String ignorable : IGNORABLES) {
            final String builder = "public static class OrderHistoryBuilder { public OrderHistoryBuilder wa" + ignorable + "it(Long value) { return this; } }";
            final String body = "private long wait;\n" + builder;

            final String code = generate(body);
            assertTrue(code.contains(body), code);
            assertEquals("", compile(directory, code), body);

            // The same for a generated field.
            final String mapped = generateWithMappedColumn("wait", long.class, builder);
            assertTrue(mapped.contains("private long wait;"), mapped);
            assertEquals("", compile(directory, mapped), builder);

            // Also when the keyword and the name of the builder class are spelled with one.
            final String spelled = "private long wait;\npublic static cl" + ignorable + "ass OrderHistoryBui" + ignorable
                    + "lder { public OrderHistoryBuilder wait(Long value) { return this; } }";
            assertEquals("", compile(directory, generate(spelled)), spelled);

            // A method of another name exempts nothing.
            assertRejected("private long wait;\n" + builder.replace("it(Long", "iting(Long"), WAIT_MESSAGE);
        }
    }

    // A method "getcl<U+200B>ass()" is the method getclass, for which Lombok generates no getClass().
    @Tag("integration")
    @Test
    void aGetterNamedMethodSpelledWithAnIgnorableCharacterExemptsAClassField(@TempDir final Path directory) throws IOException {
        for (final String ignorable : IGNORABLES) {
            final String method = "public Object getcl" + ignorable + "ass() { return null; }";
            final String body = method + "\nprivate Object Class;";

            final String code = generate(body);
            assertTrue(code.contains(body), code);
            assertEquals("", compile(directory, code), body);

            final String mapped = generateWithMappedColumn("Class", String.class, method);
            assertTrue(mapped.contains("private String Class;"), mapped);
            assertEquals("", compile(directory, mapped), method);

            // One requiring an argument still exempts nothing.
            assertRejected("public Object getcl" + ignorable + "ass(int a) { return null; }\nprivate Object Class;", "to generate getClass()");
        }
    }

    // A field "wa<U+200B>it" is the field wait to javac and Lombok, so it collides like one; so do a type written
    // "lo<U+200B>ng" and the fields Class and equals.
    @Tag("integration")
    @Test
    void aFieldSpelledWithAnIgnorableCharacterIsCheckedAsJavacReadsIt(@TempDir final Path directory) throws IOException {
        for (final String ignorable : IGNORABLES) {
            for (final String field : List.of("private long wa" + ignorable + "it;", "private long wait" + ignorable + ";",
                    "private lo" + ignorable + "ng wait;")) {
                assertRejected(field, WAIT_MESSAGE);
                assertTrue(compile(directory, generateUnchecked("", field)).contains("wait(long) in OrderHistoryBuilder cannot override wait(long)"), field);
            }

            final String classField = "private Object Cl" + ignorable + "ass;";
            assertRejected(classField, "Additional field 'Class' of type 'Object' in entity class 'OrderHistory' causes Lombok @Data to generate getClass()");
            assertTrue(compile(directory, generateUnchecked("", classField)).contains("getClass() in OrderHistory cannot override getClass()"), classField);

            final String equalsField = "private Obj" + ignorable + "ect eq" + ignorable + "uals;";
            assertRejected(equalsField, "causes Lombok @Builder to generate Builder.equals(Object)");
            assertTrue(compile(directory, generateUnchecked("", equalsField)).contains("equals(Object) in OrderHistoryBuilder cannot override equals(Object)"),
                    equalsField);

            // Exempt, as the plainly spelled field is: the builder declares the method, or the field is static.
            final String exempt = "private long wa" + ignorable + "it;\npublic static class OrderHistoryBuilder { public OrderHistoryBuilder wait(Long value) "
                    + "{ return this; } }\nprivate sta" + ignorable + "tic long equals;";
            assertEquals("", compile(directory, generate(exempt)), exempt);
        }
    }

    // Comments and literals keep their ignorable characters: a block comment doesn't end at a '*' and '/' separated by
    // one, and a string literal holding one is no declaration.
    @Tag("integration")
    @Test
    void ignorableCharactersInCommentsAndLiteralsAreKept(@TempDir final Path directory) throws IOException {
        for (final String ignorable : List.of(ZWSP, ESCAPED_ZWSP)) {
            for (final String body : List.of("/* *" + ignorable + "/ private long wait; */\nprivate int other;",
                    "private String s = \"" + ignorable + "\\\"; private long wait; //\";", "// " + ignorable + "\nprivate char c = '" + ignorable + "';")) {
                final String code = generate(body);
                assertTrue(code.contains(body), code);
                assertEquals("", compile(directory, code), body);
            }
        }
    }

    // The generated class name is compared as javac reads it as well: "<className>Builder" is the builder class.
    @Tag("integration")
    @Test
    void aClassNameSpelledWithAnIgnorableCharacterNamesTheBuilderClass(@TempDir final Path directory) throws IOException {
        final String body = "private long wait;\npublic static class OrderHistoryBuilder { public OrderHistoryBuilder wait(Long value) { return this; } }";
        final String code = generate("Order" + ZWSP + "History", body);

        assertTrue(code.contains(body), code);
        assertEquals("", compile(directory, code));
    }

    // ---- generated field names (customFieldMappings, fieldNameConverter, column labels) ----

    // The ignorable characters as they can be written in a field name (an escape is no valid name there).
    private static final List<String> RAW_IGNORABLES = List.of(ZWSP, String.valueOf((char) 1), String.valueOf((char) 0xAD));

    /** The source that was generated for the given field name: generated with a placeholder name, which is then replaced. */
    private String generateUncheckedMapped(final String fieldName, final Class<?> fieldType) {
        return generateWithMappedColumn("placeHolder", fieldType, "").replace("placeHolder", fieldName);
    }

    // A mapped field name "wa<U+200B>it" declares the field wait. Its spelling was checked, so the collision with
    // Lombok's wait(long), getClass() or equals(Object) was missed and the generated class did not compile.
    @Tag("integration")
    @Test
    void aMappedFieldNameSpelledWithAnIgnorableCharacterIsCheckedAsJavacReadsIt(@TempDir final Path directory) throws IOException {
        for (final String ignorable : RAW_IGNORABLES) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> generateWithMappedColumn("wa" + ignorable + "it", long.class, ""));
            assertTrue(failure.getMessage()
                    .contains("Generated field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate Builder.wait(long)"),
                    failure.getMessage());
            assertTrue(compile(directory, generateUncheckedMapped("wa" + ignorable + "it", long.class))
                    .contains("wait(long) in OrderHistoryBuilder cannot override wait(long)"));

            failure = assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("Cl" + ignorable + "ass", String.class, ""));
            assertTrue(
                    failure.getMessage()
                            .contains("Generated field 'Class' of type 'String' in entity class 'OrderHistory' causes Lombok @Data to generate getClass()"),
                    failure.getMessage());
            assertTrue(compile(directory, generateUncheckedMapped("Cl" + ignorable + "ass", String.class))
                    .contains("getClass() in OrderHistory cannot override getClass()"));

            failure = assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("equals" + ignorable, Object.class, ""));
            assertTrue(failure.getMessage().contains("causes Lombok @Builder to generate Builder.equals(Object)"), failure.getMessage());
            assertTrue(compile(directory, generateUncheckedMapped("equals" + ignorable, Object.class))
                    .contains("equals(Object) in OrderHistoryBuilder cannot override equals(Object)"));

            // A keyword to javac.
            failure = assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("i" + ignorable + "f", String.class, ""));
            assertTrue(failure.getMessage().contains("is read by javac as 'if'"), failure.getMessage());
            assertNotEquals("", compile(directory, generateUncheckedMapped("i" + ignorable + "f", String.class)));

            // The field of another column (id).
            failure = assertThrows(IllegalArgumentException.class, () -> generateWithMappedColumn("i" + ignorable + "d", String.class, ""));
            assertTrue(failure.getMessage().contains("both map to generated field 'id'"), failure.getMessage());
            assertTrue(compile(directory, generateUncheckedMapped("i" + ignorable + "d", String.class)).contains("variable id is already defined"));

            // Exempt, as the plainly spelled name is: the body's builder class declares the method.
            final String exempt = generateWithMappedColumn("wa" + ignorable + "it", long.class,
                    "public static class OrderHistoryBuilder { public OrderHistoryBuilder wait(Long value) { return this; } }");
            assertTrue(exempt.contains("private long wait;"), exempt);
            assertEquals("", compile(directory, exempt));
        }
    }

    // Any other such name is accepted and emitted as the name javac reads, whatever supplies it, so that the copy()
    // assignments and the property-name constants name the field that exists; selectors still match the supplied name.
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
                assertEquals("", compile(directory, code));
            }
        }
    }

    // BUG FIX: the generated class name was used as spelled. A configured "Order<U+200B>History" declares the class
    // OrderHistory to javac, so the source was written to a file javac rejects ("class OrderHistory is public, should be
    // declared in a file named OrderHistory.java"), and a name such as "ja<U+200B>va", "Da<U+200B>ta" or "Str<U+200B>ing"
    // passed the checks against the top-level packages, the imports and the java.lang types it shadows. The name javac
    // reads is now checked, emitted and used for the file name.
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
                            "public static class OrderHistoryBuilder { public OrderHistoryBuilder wait(Long value) { return this; } }\n" + "private long wait;")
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
            assertEquals("", compile(directory, code));

            // The checks of the class name see the name javac reads.
            assertClassNameRejected("ja" + ignorable + "va", null, "Generated class name 'java' obscures top-level package 'java'");
            assertClassNameRejected("lom" + ignorable + "bok", null, "Generated class name 'lombok' obscures top-level package 'lombok'");
            assertClassNameRejected("Da" + ignorable + "ta", List.of("lombok.Data"),
                    "Generated class name 'Data' collides with the imported type 'lombok.Data'");
            assertClassNameRejected("Str" + ignorable + "ing", null, "Generated class name 'String' shadows java.lang.String");
            assertClassNameRejected("v" + ignorable + "ar", null, "Generated class name 'var' is not a valid Java type name");
            assertClassNameRejected(ignorable, null, "is not a valid Java type name");
            // So do the requested imports: "com.acme.Order<U+200B>History" imports a type named OrderHistory.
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
        assertEquals("", compile(directory, code));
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
        // Neither method replaces the no-arg getter Lombok would generate.
        assertRejected("private String Class; public String " + letter + "getClass() { return null; }", "to generate getClass()");
        assertRejected("private String Class; public String getClass(int " + letter + ") { return null; }", "to generate getClass()");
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
        final String body = "/* *" + ZWSP + "/ private long wait; */\nprivate char mark = '" + ZWSP + "';\n" + "private String value = \"\\\"; private long wa"
                + ZWSP + "it;\";";
        assertTrue(generate(body).contains(body));
        assertRejected(body + "\nprivate long wa" + ZWSP + "it;", WAIT_MESSAGE);
    }

    @Test
    void blankOrIgnorableImportsProduceTheSameImportsAsAnEmptyConfiguration() {
        final EntityCodeConfig config = EntityCodeConfig.builder().classNamesToImport(List.of("  ", "\t", ZWSP, " " + ZWSP + " ")).build();
        final String actual = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        final String expected = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, EntityCodeConfig.builder().build());

        assertEquals(expected.lines().filter(line -> line.startsWith("import ")).toList(), actual.lines().filter(line -> line.startsWith("import ")).toList());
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
        assertEquals("", compileWith(directory, code), code);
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

    private void assertClassNameRejected(final String className, final List<String> classNamesToImport, final String expectedMessageFragment) {
        final EntityCodeConfig config = EntityCodeConfig.builder().className(className).classNamesToImport(classNamesToImport).build();
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config), expectedMessageFragment);

        assertTrue(failure.getMessage().contains(expectedMessageFragment), failure.getMessage());
    }

    private void setupFullGenerateEntityClassMockQuietly() {
        try {
            setupFullGenerateEntityClassMock();
        } catch (final java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    // A requested import spelled with an identifier-ignorable character has the simple name javac reads: the built-in
    // import of that simple name is left out and the generator's own use is emitted fully qualified, as for any other
    // requested import of the name (two single-type imports of one simple name don't compile).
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

    /** Compiles the source with Lombok, next to the given other sources (path, content pairs); returns the output, empty if it compiled. */
    private static String compileWith(final Path directory, final String code, final String... otherSources) throws IOException {
        Files.createDirectories(directory.resolve("out"));
        final List<String> args = new java.util.ArrayList<>(List.of("-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.resolve("out").toString()));
        final Path source = directory.resolve("OrderHistory.java");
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

        return exitCode == 0 ? "" : diagnostics.toString(StandardCharsets.UTF_8);
    }

    private static final String[] ACME_OBJECT = { "com/acme/Object.java", "package com.acme;\n\npublic class Object {\n}\n" };
    private static final String[] ACME_STRING = { "com/acme/String.java", "package com.acme;\n\npublic class String {\n}\n" };

    // BUG FIX (false rejection): a requested "com.acme.Obj<U+200B>ect" imports a type named Object, so the builder method
    // equals(Object) of "private Object equals;" only overloads equals(java.lang.Object), as for the plain spelling. The
    // import was compared as spelled, and the body was rejected for a collision that does not exist.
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
                assertEquals("", compileWith(directory.resolve("c" + (int) ignorable.charAt(0) + requested.length()), code, ACME_OBJECT), code);
            }
        }
    }

    // BUG FIX (silently wrong type): a requested "com.acme.Str<U+200B>ing" imports a type named String, which shadows
    // java.lang.String; the String field of a VARCHAR column was emitted unqualified and silently got that type. It is
    // emitted qualified now, as for the plain spelling.
    @Tag("integration")
    @Test
    void aRequestedImportShadowingAJavaLangTypeIsReadAsJavacReadsIt(@TempDir final Path directory) throws Exception {
        setupFullGenerateEntityClassMockQuietly();

        for (final String ignorable : RAW_IGNORABLES) {
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").classNamesToImport(List.of("com.acme.Str" + ignorable + "ing")).build());

            assertTrue(code.contains("    private java.lang.String status;"), code);

            final Path caseDirectory = directory.resolve("c" + (int) ignorable.charAt(0));
            assertEquals("", compileWith(caseDirectory, code, ACME_STRING), code);

            try (java.net.URLClassLoader loader = new java.net.URLClassLoader(new java.net.URL[] { caseDirectory.resolve("out").toUri().toURL() },
                    JdbcCodeGenerationIgnorableIdentifierTest.class.getClassLoader())) {
                assertEquals(String.class, Class.forName("OrderHistory", false, loader).getDeclaredField("status").getType());
            }
        }
    }

    // BUG FIX: a requested "com.landawn.abacus.util.u.Opt<U+200B>ional" imports a type named Optional, so java.util.Optional
    // must not be imported for a body field "Optional<String>" (two imports of one simple name don't compile). It was, as
    // the requested import was compared as spelled.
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
            assertEquals("", compileWith(directory.resolve("c" + (int) ignorable.charAt(0)), code), code);
        }
    }

    // BUG FIX: the scan that decides whether a built-in import is used read the body's names as spelled, so a use written
    // "@Read<U+200B>Only" or "Naming<U+200B>Policy" (javac reads ReadOnly and NamingPolicy) lost its import and the entity
    // did not compile.
    @Tag("integration")
    @Test
    void aBuiltInTypeUsedWithAnIgnorableCharacterKeepsItsImport(@TempDir final Path directory) throws IOException {
        for (final String ignorable : List.of(ZWSP, ESCAPED_ZWSP, String.valueOf((char) 1), String.valueOf((char) 0xAD))) {
            final String body = "@Read" + ignorable + "Only private String extra;\nprivate Naming" + ignorable + "Policy policy;\n@Ty" + ignorable
                    + "pe(name = \"json\") private String payload;";
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource(body).build());

            assertTrue(code.contains(body), code);
            assertTrue(code.contains("import com.landawn.abacus.annotation.ReadOnly;"), code);
            assertTrue(code.contains("import com.landawn.abacus.util.NamingPolicy;"), code);
            assertTrue(code.contains("import com.landawn.abacus.annotation.Type;"), code);
            assertEquals("", compileWith(directory.resolve("c" + (int) ignorable.charAt(0) + ignorable.length()), code), code);
        }
    }
}
