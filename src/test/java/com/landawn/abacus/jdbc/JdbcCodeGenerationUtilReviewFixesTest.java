package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping;
import com.landawn.abacus.util.Tuple;

/**
 * Targeted regression tests for verified Stage 1 fixes in {@link JdbcCodeGenerationUtil}.
 */
class JdbcCodeGenerationUtilReviewFixesTest extends JdbcCodeGenerationUtilTestSupport {

    private static final String ZWSP = "\u200B";
    private static final String SUPP_IGNORABLE = Character.toString(0xE0001); // Unicode LANGUAGE TAG (> U+FFFF)

    private static int countOccurrences(final String text, final String token) {
        int count = 0;
        int from = 0;

        while ((from = text.indexOf(token, from)) >= 0) {
            count++;
            from += token.length();
        }

        return count;
    }

    private static ResultSet mockPrimaryKeyResultSet(final String columnName) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(true, false);
        when(rs.getString("COLUMN_NAME")).thenReturn(columnName);
        return rs;
    }

    private static void assertCompiles(final Path dir, final Path extraClasspathDir, final String className, final String code) throws IOException {
        final Path source = dir.resolve(className + ".java");
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final Path outDir = dir.resolve("classes");
        Files.createDirectories(outDir);
        final String classpath = extraClasspathDir == null ? System.getProperty("java.class.path")
                : extraClasspathDir + File.pathSeparator + System.getProperty("java.class.path");

        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", classpath, "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", outDir.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
    }

    // ---- Fix 1: classNamesToImport whitespace / blank / duplicate / ignorable-char / collision handling ----

    @Test
    void classNamesToImport_skipsNullBlankAndIgnorableOnlyAndTrimsEntries() throws SQLException {
        setupFullGenerateEntityClassMock();
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("OrderHistory")
                .classNamesToImport(Arrays.asList(null, "", "   ", "\t\n", ZWSP, "  com.acme.User  ", "com.acme.User"))
                .build();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertFalse(code.contains("import ;"), code);
        assertFalse(code.contains("import   "), code);
        assertFalse(code.contains("User ;"), code);
        assertEquals(1, countOccurrences(code, "import com.acme.User;"), code);
    }

    @Test
    void classNamesToImport_paddedAndIgnorableEntriesStillTriggerCollisionAndCompetingFilter() throws SQLException {
        setupFullGenerateEntityClassMock();

        // Padded requested import colliding with class name must be detected.
        final EntityCodeConfig paddedCollision = EntityCodeConfig.builder()
                .className("OrderHistory")
                .classNamesToImport(List.of("  com.acme.OrderHistory  "))
                .build();
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, paddedCollision))
                .getMessage()
                .contains("collides with the imported type 'com.acme.OrderHistory'"));

        // Whitespace around '.' colliding with class name must be detected.
        final EntityCodeConfig spacedDotCollision = EntityCodeConfig.builder()
                .className("OrderHistory")
                .classNamesToImport(List.of("com.acme . OrderHistory"))
                .build();
        assertTrue(
                assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, spacedDotCollision))
                        .getMessage()
                        .contains("collides with the imported type 'com.acme.OrderHistory'"));

        // Tab/extra whitespace after 'static' is a static import, NOT a single-type collision.
        final EntityCodeConfig staticTabImport = EntityCodeConfig.builder()
                .className("OrderHistory")
                .classNamesToImport(List.of("static\tcom.acme.Constants.OrderHistory"))
                .build();
        final String staticCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, staticTabImport);
        assertTrue(staticCode.contains("import static\tcom.acme.Constants.OrderHistory;"), staticCode);

        // Competing built-in imports with padding or identifier-ignorable chars must be filtered out.
        final EntityCodeConfig competingWithIgnorable = EntityCodeConfig.builder()
                .className("OrderHistory")
                .classNamesToImport(List.of("  jakarta.persistence.Ta" + ZWSP + "ble  ", "javax.persistence . Co" + ZWSP + "lumn"))
                .build();
        final String filteredCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, competingWithIgnorable);
        assertTrue(filteredCode.contains("import com.landawn.abacus.annotation.Table;"), filteredCode);
        assertFalse(filteredCode.contains("jakarta.persistence"), filteredCode);
        assertFalse(filteredCode.contains("javax.persistence"), filteredCode);
    }

    @Test
    void classNamesToImport_isSimpleNameImportedFromElsewhereHandlesSpaceAfterDot() throws SQLException {
        setupFullGenerateEntityClassMock();
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("OrderHistory")
                .readOnlyFields(List.of("status"))
                .classNamesToImport(List.of("com.acme. ReadOnly"))
                .build();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("    @com.landawn.abacus.annotation.ReadOnly\n"), code);
        assertFalse(code.contains("import com.landawn.abacus.annotation.ReadOnly;"), code);
        assertTrue(code.contains("import com.acme. ReadOnly;"), code);
    }

    @Test
    void classNamesToImport_deduplicatesAgainstLombokAndSelectedJavaxPersistenceImports() throws SQLException {
        setupFullGenerateEntityClassMock();
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(true)
                .idFields(List.of("id"))
                .tableAnnotationClass(javax.persistence.Table.class)
                .columnAnnotationClass(javax.persistence.Column.class)
                .idAnnotationClass(javax.persistence.Id.class)
                .classNamesToImport(
                        List.of("lombok.Data", "  lombok.Builder  ", "javax.persistence.Table", " javax.persistence.Column ", "javax.persistence.Id"))
                .build();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertEquals(1, countOccurrences(code, "import lombok.Data;"), code);
        assertEquals(1, countOccurrences(code, "import lombok.Builder;"), code);
        assertEquals(1, countOccurrences(code, "import javax.persistence.Table;"), code);
        assertEquals(1, countOccurrences(code, "import javax.persistence.Column;"), code);
        assertEquals(1, countOccurrences(code, "import javax.persistence.Id;"), code);

        // Also when generateBuilder=false and lombok.Builder is explicitly requested, emit once.
        final EntityCodeConfig builderDisabled = EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(false)
                .classNamesToImport(List.of("lombok.Builder"))
                .build();
        final String disabledCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, builderDisabled);
        assertEquals(1, countOccurrences(disabledCode, "import lombok.Builder;"), disabledCode);
    }

    // ---- Fix 2: skipLeadingJavaAnnotation comments & text blocks, getJavaAnnotationName, obscuresLeadingPackageSegment, omitJavaAnnotationArguments ----

    @Test
    void annotationParsing_handlesCommentsAndTextBlocksInsideAnnotationNameAndArguments() throws SQLException {
        setupFullGenerateEntityClassMock();

        // Comments around '.' and '(' in annotation name + comments/text-blocks containing ')' inside arguments
        // must not truncate skipLeadingJavaAnnotation or confuse obscuresLeadingPackageSegment.
        final EntityCodeConfig obscuredByCommentedAnno = EntityCodeConfig.builder()
                .className("com")
                .fieldTypeConverter((table, field, col,
                        type) -> "status".equals(field) ? "@com /* ( */ . /* c */ acme.MyAnno /* ( */ (value = /* ) */ \"\"\"\n ) \n\"\"\") String" : type)
                .build();
        final IllegalArgumentException obscured = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, obscuredByCommentedAnno));
        assertTrue(obscured.getMessage().contains("obscures the package"), obscured.getMessage());

        // Comment containing '(' before real arguments must not misidentify annotation name or cause SISOOBE,
        // and text block/comments with ')' in arguments of a non-obscuring annotation must be accepted.
        final EntityCodeConfig validCommentedAnno = EntityCodeConfig.builder()
                .className("com")
                .fieldTypeConverter((table, field, col,
                        type) -> "status".equals(field) ? "@org /* ( */ .acme.Tag(/* ) */\n // )\n value = \"\"\"\n ) com.ignored \n\"\"\") String" : type)
                .build();
        final String validCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, validCommentedAnno);
        assertTrue(validCode.contains("private @org /* ( */ .acme.Tag("), validCode);

        // Annotation without arguments followed by a line comment ending in ')' at EOF must not fail with SISOOBE.
        final EntityCodeConfig trailingLineComment = EntityCodeConfig.builder()
                .className("com")
                .fieldTypeConverter((table, field, col, type) -> "status".equals(field) ? "String @org.Tag // )" : type)
                .build();
        assertTrue(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, trailingLineComment).contains("String @org.Tag // ) status;"));

        // Additional body field with Lombok annotation whose name contains comments still exempts collision check.
        final EntityCodeConfig commentedLombokAnno = EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(true)
                .additionalClassBodySource("@/* c */ lombok /* ( */ . /* c */ Getter(lombok.AccessLevel.NONE) private Object Class;")
                .build();
        assertTrue(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, commentedLombokAnno).contains("private Object Class;"));
    }

    // ---- Fix 3: Supplementary Unicode identifier-ignorable code points (> U+FFFF) ----

    @Test
    void supplementaryIdentifierIgnorableCodePoints_areStrippedLikeBmpIgnorables() throws SQLException {
        setupFullGenerateEntityClassMock();

        // Class name "Da<U+E0001>ta" resolves to "Data" and collides with the requested import lombok.Data.
        final EntityCodeConfig dataCollision = EntityCodeConfig.builder()
                .className("Da" + SUPP_IGNORABLE + "ta")
                .classNamesToImport(List.of("lombok.Data"))
                .build();
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, dataCollision))
                .getMessage()
                .contains("Generated class name 'Data' collides with the imported type 'lombok.Data'"));

        // Class name "Order<U+E0001>History" is emitted cleanly without the supplementary ignorable code point.
        final String cleanClassCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className("Order" + SUPP_IGNORABLE + "History").build());
        assertTrue(cleanClassCode.contains("public class OrderHistory {"), cleanClassCode);
        assertFalse(cleanClassCode.contains(SUPP_IGNORABLE), cleanClassCode);

        // Additional body field "wa<U+E0001>it" collides with Builder.wait(long).
        final EntityCodeConfig waitCollision = EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(true)
                .additionalClassBodySource("private long wa" + SUPP_IGNORABLE + "it;")
                .build();
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, waitCollision))
                .getMessage()
                .contains("Builder.wait(long)"));

        // Requested import with supplementary ignorable char is caught by collision check and competing filter.
        final EntityCodeConfig importCollision = EntityCodeConfig.builder()
                .className("OrderHistory")
                .classNamesToImport(List.of("com.acme.Order" + SUPP_IGNORABLE + "History"))
                .build();
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, importCollision))
                .getMessage()
                .contains("collides with the imported type 'com.acme.OrderHistory'"));

        final EntityCodeConfig competingSupp = EntityCodeConfig.builder()
                .className("OrderHistory")
                .classNamesToImport(List.of("jakarta.persistence.Ta" + SUPP_IGNORABLE + "ble"))
                .build();
        assertFalse(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, competingSupp).contains("jakarta.persistence"));
    }

    // ---- Fix 4: checkGeneratedAnnotationClass unnamed package & class-name collision ----

    @Test
    void customAnnotationInUnnamedPackage_rejectedForNamedPackageOrCollidingClassName(@TempDir final Path dir) throws Exception {
        final Path tableSrc = dir.resolve("UnnamedTable.java");
        final Path outerSrc = dir.resolve("UnnamedOuter.java");
        Files.writeString(tableSrc, "import java.lang.annotation.*;\n@Target(ElementType.TYPE)\npublic @interface UnnamedTable { String name(); }\n",
                StandardCharsets.UTF_8);
        Files.writeString(outerSrc,
                "import java.lang.annotation.*;\npublic final class UnnamedOuter {\n"
                        + "  @Target(ElementType.TYPE) public @interface NestedTable { String name(); }\n"
                        + "  @Target(ElementType.FIELD) public @interface NestedColumn { String name(); }\n"
                        + "  public static class Group { @Target(ElementType.TYPE) public @interface DeepTable { String name(); } }\n"
                        + "  @Target(ElementType.FIELD) public @interface NestedId {}\n}\n",
                StandardCharsets.UTF_8);

        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-d", dir.toString(), tableSrc.toString(), outerSrc.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8));

        try (URLClassLoader loader = new URLClassLoader(new URL[] { dir.toUri().toURL() }, getClass().getClassLoader())) {
            final Class<? extends Annotation> unnamedTable = loader.loadClass("UnnamedTable").asSubclass(Annotation.class);
            final Class<? extends Annotation> nestedTable = loader.loadClass("UnnamedOuter$NestedTable").asSubclass(Annotation.class);
            final Class<? extends Annotation> nestedColumn = loader.loadClass("UnnamedOuter$NestedColumn").asSubclass(Annotation.class);
            final Class<? extends Annotation> nestedId = loader.loadClass("UnnamedOuter$NestedId").asSubclass(Annotation.class);
            final Class<? extends Annotation> deepTable = loader.loadClass("UnnamedOuter$Group$DeepTable").asSubclass(Annotation.class);

            final Connection unusedConn = mock(Connection.class);

            final EntityCodeConfig derivedName = EntityCodeConfig.builder().tableAnnotationClass(deepTable).build();
            final IllegalArgumentException collision = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(unusedConn, "unnamed_outer", "SELECT 1", derivedName));
            assertTrue(collision.getMessage().contains("collides with"), collision.getMessage());

            // Named package cannot reference unnamed-package annotations (rejected before DB access).
            for (final EntityCodeConfig cfg : List.of(
                    EntityCodeConfig.builder().packageName("com.example").className("Orders").tableAnnotationClass(unnamedTable).build(),
                    EntityCodeConfig.builder().packageName("com.example").className("Orders").tableAnnotationClass(nestedTable).build(),
                    EntityCodeConfig.builder().packageName("com.example").className("Orders").columnAnnotationClass(nestedColumn).build(),
                    EntityCodeConfig.builder().packageName("com.example").className("Orders").idAnnotationClass(nestedId).build())) {
                final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                        () -> JdbcCodeGenerationUtil.generateEntityClass(unusedConn, "orders", cfg));
                assertTrue(ex.getMessage().contains("unnamed package"), ex.getMessage());
            }

            // Unnamed package: rejected only when finalClassName equals the annotation's outermost enclosing type simple name.
            for (final EntityCodeConfig cfg : List.of(EntityCodeConfig.builder().className("UnnamedTable").tableAnnotationClass(unnamedTable).build(),
                    EntityCodeConfig.builder().className("UnnamedOuter").tableAnnotationClass(nestedTable).build(),
                    EntityCodeConfig.builder().className("UnnamedOuter").columnAnnotationClass(nestedColumn).build(),
                    EntityCodeConfig.builder().className("UnnamedOuter").idAnnotationClass(nestedId).build())) {
                final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                        () -> JdbcCodeGenerationUtil.generateEntityClass(unusedConn, "orders", cfg));
                assertTrue(ex.getMessage().contains("collides with"), ex.getMessage());
            }

            verifyNoInteractions(unusedConn);

            // Unnamed package: className matching a nested annotation's own simple name (not its outermost enclosing type)
            // is accepted because custom annotations are always emitted qualified via outermostType, and compiles cleanly.
            setupFullGenerateEntityClassMock();
            final String deepCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, derivedName);
            assertTrue(deepCode.contains("@UnnamedOuter.Group.DeepTable("), deepCode);
            assertCompiles(dir, dir, "OrderHistory", deepCode);

            final String nestedTableCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("NestedTable").tableAnnotationClass(nestedTable).build());
            assertTrue(nestedTableCode.contains("public class NestedTable {"), nestedTableCode);
            assertTrue(nestedTableCode.contains("@UnnamedOuter.NestedTable(name = \"order_history\")"), nestedTableCode);
            assertCompiles(dir, dir, "NestedTable", nestedTableCode);

            final String nestedColumnCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("NestedColumn").columnAnnotationClass(nestedColumn).build());
            assertTrue(nestedColumnCode.contains("public class NestedColumn {"), nestedColumnCode);
            assertTrue(nestedColumnCode.contains("@UnnamedOuter.NestedColumn(name = \"id\")"), nestedColumnCode);
            assertCompiles(dir, dir, "NestedColumn", nestedColumnCode);

            final String nestedIdCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("NestedId").idAnnotationClass(nestedId).idFields(List.of("id")).build());
            assertTrue(nestedIdCode.contains("public class NestedId {"), nestedIdCode);
            assertTrue(nestedIdCode.contains("@UnnamedOuter.NestedId"), nestedIdCode);
            assertCompiles(dir, dir, "NestedId", nestedIdCode);

            // Unnamed package + non-colliding class name is accepted and compiles cleanly.
            final EntityCodeConfig validUnnamed = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .tableAnnotationClass(unnamedTable)
                    .columnAnnotationClass(nestedColumn)
                    .idAnnotationClass(nestedId)
                    .idFields(List.of("id"))
                    .build();
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, validUnnamed);
            assertTrue(code.contains("@UnnamedTable(name = \"order_history\")"), code);
            assertTrue(code.contains("@UnnamedOuter.NestedColumn(name = \"id\")"), code);
            assertTrue(code.contains("@UnnamedOuter.NestedId"), code);
            assertCompiles(dir, dir, "OrderHistory", code);
        }
    }

    // ---- Fix 5: java.util.* auto-import (afterDot for Outer<A>.Optional<B>, skipping finalClassName & member types) ----

    @Test
    void javaUtilAutoImport_skipsMemberAfterParameterizedDotAndClassOrMemberTypeNames() throws SQLException {
        setupFullGenerateEntityClassMock();

        // Outer<A>.Optional<B> must NOT auto-import java.util.Optional, while type arguments still auto-import List/Map.
        final EntityCodeConfig qualifiedAfterGeneric = EntityCodeConfig.builder()
                .className("OrderHistory")
                .additionalClassBodySource("private Outer<List<String>>.Optional<Map<String, Integer>> field;")
                .build();
        final String code1 = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, qualifiedAfterGeneric);
        assertFalse(code1.contains("import java.util.Optional;"), code1);
        assertTrue(code1.contains("import java.util.List;"), code1);
        assertTrue(code1.contains("import java.util.Map;"), code1);

        // Class named Map using Map.Inner<T> must NOT auto-import java.util.Map (which would collide with class Map).
        final EntityCodeConfig classNamedMap = EntityCodeConfig.builder()
                .className("Map")
                .additionalClassBodySource("public static class Inner<T> {}\nprivate Map.Inner<String> inner;")
                .build();
        final String code2 = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, classNamedMap);
        assertFalse(code2.contains("import java.util.Map;"), code2);
        assertTrue(code2.contains("public class Map {"), code2);

        // Entity declaring nested member type List<T> must NOT auto-import java.util.List.
        final EntityCodeConfig nestedList = EntityCodeConfig.builder()
                .className("OrderHistory")
                .additionalClassBodySource("public static class List<T> {}\nprivate List<String> customList;")
                .build();
        final String code3 = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, nestedList);
        assertFalse(code3.contains("import java.util.List;"), code3);
    }

    // ---- Fix 6: AdditionalBodyField.contributesConstructorArgument static/whitespace-normalized @Default imports ----

    @ParameterizedTest
    @ValueSource(strings = { "lombok.Builder.Default", "lombok.Builder.*", "static lombok.Builder.Default", "static lombok.Builder.*",
            "  static\tlombok . Builder . Default  ", "static\tlombok.Builder.*", "static lombok.Bu\u200Bilder.Def\u200Bault" })
    void contributesConstructorArgument_recognizesAllBuilderDefaultImportForms(final String importEntry) {
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .excludedFields(List.of("id", "created_at", "status"))
                .generateBuilder(true)
                .classNamesToImport(List.of(importEntry))
                .additionalClassBodySource("@Default private final String tag = \"x\";")
                .build();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("@AllArgsConstructor"), "Expected @AllArgsConstructor for import '" + importEntry + "':\n" + code);
    }

    @Test
    void contributesConstructorArgument_ignoresNonLombokDefaultImport() {
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .excludedFields(List.of("id", "created_at", "status"))
                .generateBuilder(true)
                .classNamesToImport(List.of("static com.acme.Annotations.Default"))
                .additionalClassBodySource("@Default private final String tag = \"x\";")
                .build();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertFalse(code.contains("@AllArgsConstructor"), code);
    }

    // ---- Fix 7: Leading identifier-ignorable char on className ----

    @ParameterizedTest
    @ValueSource(strings = { "\u200BUser", "\u0001Order", "\u00ADItem" })
    void checkEntityCodeConfig_rejectsLeadingIgnorableCharOnClassName(final String badClassName) {
        final Connection unusedConn = mock(Connection.class);
        final EntityCodeConfig config = EntityCodeConfig.builder().className(badClassName).build();

        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass(unusedConn, "orders", config));
        assertTrue(ex.getMessage().contains("not a valid Java type name"), ex.getMessage());
        verifyNoInteractions(unusedConn);
    }

    @Test
    void checkEntityCodeConfig_rejectsLeadingSupplementaryIgnorableCharOnClassName() {
        final Connection unusedConn = mock(Connection.class);
        final EntityCodeConfig config = EntityCodeConfig.builder().className(SUPP_IGNORABLE + "User").build();

        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass(unusedConn, "orders", config));
        assertTrue(ex.getMessage().contains("not a valid Java type name"), ex.getMessage());
        verifyNoInteractions(unusedConn);
    }

    // ---- Fix 8: mapColumnClassName blank check ----

    @Test
    void mapColumnClassName_mapsBlankConverterResultToObject() throws SQLException {
        setupFullGenerateEntityClassMock();
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .fieldTypeConverter((table, field, col, type) -> "status".equals(field) ? "   \t  " : type)
                .build();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("private java.lang.Object status;"), code);
    }

    // ---- Fix 9: Column loop validates fieldName before duplicate check / checkCustomFieldType / fieldTypeConverter ----

    @Test
    void generateEntityClass_validatesFieldNameBeforeDuplicateCheckAndTypeConverter() throws SQLException {
        setupFullGenerateEntityClassMock();
        final AtomicInteger converterInvocations = new AtomicInteger();

        // Two columns both mapping to invalid "1bad" must report invalid identifier, not duplicate, and never call fieldTypeConverter.
        final EntityCodeConfig invalidNameConfig = EntityCodeConfig.builder()
                .fieldNameConverter((table, col) -> "1bad")
                .fieldTypeConverter((table, field, col, type) -> {
                    converterInvocations.incrementAndGet();
                    return type;
                })
                .build();

        final IllegalArgumentException ex1 = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, invalidNameConfig));
        assertTrue(ex1.getMessage().contains("is not a valid Java identifier"), ex1.getMessage());
        assertEquals(0, converterInvocations.get());

        // Null fieldName must report invalid identifier before putting null in fieldNameToColumnName or calling fieldTypeConverter.
        final EntityCodeConfig nullNameConfig = EntityCodeConfig.builder()
                .fieldNameConverter((table, col) -> null)
                .fieldTypeConverter((table, field, col, type) -> {
                    converterInvocations.incrementAndGet();
                    return type;
                })
                .build();

        final IllegalArgumentException ex2 = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, nullNameConfig));
        assertTrue(ex2.getMessage().contains("is not a valid Java identifier"), ex2.getMessage());
        assertEquals(0, converterInvocations.get());

        // Invalid fieldName with inaccessible customFieldMapping must report invalid field name before checkCustomFieldType.
        final EntityCodeConfig invalidWithPrivateType = EntityCodeConfig.builder()
                .packageName("com.other")
                .customFieldMappings(List.of(new FieldMapping("status", "class", TestEntity.class)))
                .build();
        final IllegalArgumentException ex3 = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, invalidWithPrivateType));
        assertTrue(ex3.getMessage().contains("is not a valid Java identifier"), ex3.getMessage());
    }

    // ---- Fix 10: Primary-key lookup foldedTable rule (unquoted storesMixedCaseIdentifiers or case-insensitive storesMixedCaseQuotedIdentifiers) ----

    @Test
    void primaryKeyLookup_foldsTableCaseOnlyWhenDatabaseComparesMixedCaseInsensitively() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(resultSetMetaData.getTableName(1)).thenReturn("Order_History");

        final ResultSet lowerKeys = mock(ResultSet.class);
        when(lowerKeys.next()).thenReturn(false);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(lowerKeys);

        // 1. PostgreSQL/default H2-like metadata: supportsMixedCaseQuotedIdentifiers() == true and storesMixedCaseIdentifiers() == false.
        // Neither unquoted order_history nor quoted "order_history" may fold onto "Order_History".
        when(databaseMetaData.storesUpperCaseIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesMixedCaseIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(databaseMetaData.supportsMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(databaseMetaData.storesLowerCaseIdentifiers()).thenReturn(true);
        final ResultSet mixedKeys1 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "Order_History")).thenReturn(mixedKeys1);

        final String unquotedCaseSensitive = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history",
                "SELECT * FROM order_history WHERE 1 > 2");
        assertFalse(unquotedCaseSensitive.contains("    @Id\n"), unquotedCaseSensitive);
        verify(databaseMetaData).getPrimaryKeys(null, null, "order_history");
        verify(databaseMetaData, never()).getPrimaryKeys(null, null, "Order_History");

        clearInvocations(databaseMetaData);
        final String quotedCaseSensitive = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "\"order_history\"",
                "SELECT * FROM order_history WHERE 1 > 2", EntityCodeConfig.builder().className("OrderHistory").build());
        assertFalse(quotedCaseSensitive.contains("    @Id\n"), quotedCaseSensitive);
        verify(databaseMetaData).getPrimaryKeys(null, null, "order_history");
        verify(databaseMetaData, never()).getPrimaryKeys(null, null, "Order_History");

        // 2. Case-insensitive mixed-case quoted identifiers without uppercase unquoted folding:
        // storesMixedCaseQuotedIdentifiers() == true && !supportsMixedCaseQuotedIdentifiers().
        // Both unquoted and quoted table names fold to recover "Order_History".
        when(databaseMetaData.storesUpperCaseIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesMixedCaseIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(databaseMetaData.supportsMixedCaseQuotedIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesLowerCaseIdentifiers()).thenReturn(false);

        clearInvocations(databaseMetaData);
        final ResultSet mixedKeys2 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "Order_History")).thenReturn(mixedKeys2);
        final String unquotedCaseInsensitiveQuoted = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history",
                "SELECT * FROM order_history WHERE 1 > 2");
        assertTrue(unquotedCaseInsensitiveQuoted.contains("    @Id\n"), unquotedCaseInsensitiveQuoted);
        verify(databaseMetaData).getPrimaryKeys(null, null, "Order_History");

        clearInvocations(databaseMetaData);
        final ResultSet mixedKeys3 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "Order_History")).thenReturn(mixedKeys3);
        final String quotedCaseInsensitiveQuoted = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "\"order_history\"",
                "SELECT * FROM order_history WHERE 1 > 2", EntityCodeConfig.builder().className("OrderHistory").build());
        assertTrue(quotedCaseInsensitiveQuoted.contains("    @Id\n"), quotedCaseInsensitiveQuoted);
        verify(databaseMetaData).getPrimaryKeys(null, null, "Order_History");

        // 3. storesMixedCaseIdentifiers() == true && supportsMixedCaseQuotedIdentifiers() == true.
        // Unquoted table name folds to recover "Order_History", while quoted table name stays exact.
        when(databaseMetaData.storesUpperCaseIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesMixedCaseIdentifiers()).thenReturn(true);
        when(databaseMetaData.storesMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(databaseMetaData.supportsMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(databaseMetaData.storesLowerCaseIdentifiers()).thenReturn(false);

        clearInvocations(databaseMetaData);
        final ResultSet mixedKeys4 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "Order_History")).thenReturn(mixedKeys4);
        final String unquotedMixedIdentifiers = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history",
                "SELECT * FROM order_history WHERE 1 > 2");
        assertTrue(unquotedMixedIdentifiers.contains("    @Id\n"), unquotedMixedIdentifiers);
        verify(databaseMetaData).getPrimaryKeys(null, null, "Order_History");

        clearInvocations(databaseMetaData);
        final ResultSet mixedKeys5 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "Order_History")).thenReturn(mixedKeys5);
        final String quotedMixedIdentifiers = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "\"order_history\"",
                "SELECT * FROM order_history WHERE 1 > 2", EntityCodeConfig.builder().className("OrderHistory").build());
        assertFalse(quotedMixedIdentifiers.contains("    @Id\n"), quotedMixedIdentifiers);
        verify(databaseMetaData).getPrimaryKeys(null, null, "order_history");
        verify(databaseMetaData, never()).getPrimaryKeys(null, null, "Order_History");

        // 4. H2 CASE_INSENSITIVE_IDENTIFIERS=TRUE with storesUpperCaseIdentifiers() == true:
        // storesMixedCaseQuotedIdentifiers() == true && !supportsMixedCaseQuotedIdentifiers().
        // Unquoted order_history normalizes to ORDER_HISTORY and still folds to recover "Order_History", as does quoted "order_history".
        when(databaseMetaData.storesUpperCaseIdentifiers()).thenReturn(true);
        when(databaseMetaData.storesLowerCaseIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesMixedCaseIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(databaseMetaData.supportsMixedCaseQuotedIdentifiers()).thenReturn(false);

        clearInvocations(databaseMetaData);
        final ResultSet mixedKeys6 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "Order_History")).thenReturn(mixedKeys6);
        final String unquotedUpperWithCaseInsensitiveQuoted = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history",
                "SELECT * FROM order_history WHERE 1 > 2");
        assertTrue(unquotedUpperWithCaseInsensitiveQuoted.contains("    @Id\n"), unquotedUpperWithCaseInsensitiveQuoted);
        verify(databaseMetaData).getPrimaryKeys(null, null, "Order_History");

        clearInvocations(databaseMetaData);
        final ResultSet mixedKeys7 = mockPrimaryKeyResultSet("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "Order_History")).thenReturn(mixedKeys7);
        final String quotedUpperWithCaseInsensitiveQuoted = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "\"order_history\"",
                "SELECT * FROM order_history WHERE 1 > 2", EntityCodeConfig.builder().className("OrderHistory").build());
        assertTrue(quotedUpperWithCaseInsensitiveQuoted.contains("    @Id\n"), quotedUpperWithCaseInsensitiveQuoted);
        verify(databaseMetaData).getPrimaryKeys(null, null, "Order_History");
    }

    // ---- Fix 11: Header blank-line formatting after package declaration ----

    @Test
    void generatedHeader_hasConsistentSingleBlankLineAfterPackageAcrossAllImportCombinations() throws SQLException {
        setupFullGenerateEntityClassMock();

        // 1. javax.persistence.* (previously missed blank line after package)
        final String javaxCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .packageName("com.example.entity")
                        .tableAnnotationClass(javax.persistence.Table.class)
                        .columnAnnotationClass(javax.persistence.Column.class)
                        .build());
        assertTrue(javaxCode.startsWith("package com.example.entity;\n\nimport javax.persistence."), javaxCode);

        // 2. Auto-imported java.util.* (previously missed blank line after package & doubled blank line before abacus)
        final String javaUtilCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().packageName("com.example.entity").additionalClassBodySource("private List<String> tags;").build());
        assertTrue(javaUtilCode.startsWith("package com.example.entity;\n\nimport java.util.List;\n\nimport com.landawn.abacus."), javaUtilCode);

        // 3. Default Abacus + requested jakarta.persistence.Entity (previously produced double blank line "\n\n\n")
        final String requestedJakartaCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().packageName("com.example.entity").classNamesToImport(List.of("jakarta.persistence.Entity")).build());
        assertTrue(requestedJakartaCode.startsWith("package com.example.entity;\n\nimport com.landawn.abacus."), requestedJakartaCode);
        assertFalse(requestedJakartaCode.contains("\n\n\n"), requestedJakartaCode);

        // 4. jakarta.persistence.* selected
        final String jakartaCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .packageName("com.example.entity")
                        .tableAnnotationClass(jakarta.persistence.Table.class)
                        .columnAnnotationClass(jakarta.persistence.Column.class)
                        .build());
        assertTrue(jakartaCode.startsWith("package com.example.entity;\n\nimport jakarta.persistence."), jakartaCode);

        // 5. Unnamed package starts cleanly with import (no leading blank lines)
        final String unnamedCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className("OrderHistory").build());
        assertTrue(unnamedCode.startsWith("import com.landawn.abacus."), unnamedCode);
    }

    // ---- Fix 12: parseAdditionalFields tab-separated modifiers ----

    @Test
    void parseAdditionalFields_handlesTabSeparatedVisibilityAndFieldModifiers() throws SQLException {
        setupFullGenerateEntityClassMock();
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("OrderHistory")
                .additionalClassBodySource("static class Nested {\n" + "\tprivate\tList<String> tags;\n"
                        + "\tprotected\tstatic\tfinal\tMap<String, Integer> counts = null;\n" + "\tpublic\ttransient\tvolatile\tSet<String>\tflags;\n" + "}")
                .build();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("import java.util.List;"), code);
        assertTrue(code.contains("import java.util.Map;"), code);
        assertTrue(code.contains("import java.util.Set;"), code);
    }

    // ---- Fix 13a: resolveKeyColumnNames prefers exact match before case-insensitive scan ----

    @Test
    void resolveKeyColumnNames_prefersExactMatchOverCaseVariant() throws SQLException {
        when(resultSetMetaData.getColumnCount()).thenReturn(3);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("USER_ID");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("user_id");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("status");

        assertEquals("UPDATE order_history SET USER_ID = ?, status = ? WHERE user_id = ?",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", "user_id"));
        assertEquals("UPDATE order_history SET user_id = ?, status = ? WHERE USER_ID = ?",
                JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", "USER_ID"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(connection, "order_history", "User_Id"))
                .getMessage()
                .contains("Ambiguous key column"));
    }

    // ---- Fix 13b: convertInsertSqlToUpdateSql pre-validation & Connection overloads ----

    @Test
    void convertInsertSqlToUpdateSql_validatesBlankAndInsertIntoPrefixBeforeProductLookup() {
        final DataSource unusedDs = mock(DataSource.class);
        final Connection unusedConn = mock(Connection.class);

        for (final String invalidSql : Arrays.asList(null, "", "   ", "\t\n", "SELECT 1", "UPDATE t SET a = 1", "INSERT t(a) VALUES (1)", "INSERT INTO")) {
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(unusedDs, invalidSql));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(unusedDs, invalidSql, "id = 1"));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(unusedConn, invalidSql));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(unusedConn, invalidSql, "id = 1"));
        }

        verifyNoInteractions(unusedDs, unusedConn);
    }

    @Test
    void convertInsertSqlToUpdateSql_connectionOverloadsConvertAndValidateConnection() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql((Connection) null, "INSERT INTO t(a) VALUES (1)")).getMessage().contains("conn"));

        assertEquals("UPDATE order_history SET id = 1, status = 'OPEN'",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO order_history(id, status) VALUES (1, 'OPEN')"));
        assertEquals("UPDATE order_history SET status = 'CLOSED' WHERE id = 42",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO order_history(status) VALUES ('CLOSED')", "id = 42"));
        assertEquals("UPDATE order_history SET status = 'CLOSED'",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO order_history(status) VALUES ('CLOSED')", "   "));
    }

    // ---- Fix 13c: getSourceCodeLines captures nested-class field on closing line of method with text block ----

    @Test
    void nestedClassFieldOnClosingLineOfMethodContainingTextBlock_isCapturedForJavaUtilImport() throws SQLException {
        setupFullGenerateEntityClassMock();
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .className("OrderHistory")
                .additionalClassBodySource("static class Nested {\n" + "    String sql() {\n" + "        return \"\"\"\n" + "            SELECT 1\n"
                        + "            \"\"\"; } private List<String> tags;\n" + "}")
                .build();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("import java.util.List;"), code);
    }

    // ---- Fix 14: Standardized checkTableName rejects invalid/reserved table names before Connection access ----

    @Test
    void generateSelectAndInsertSql_rejectInvalidTableNamesBeforeConnectionAccess() {
        final Connection unusedConn = mock(Connection.class);

        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateSelectSql(unusedConn, "order"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateSelectSql(unusedConn, "order", null, null));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateInsertSql(unusedConn, "order"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateInsertSql(unusedConn, "order", null));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedInsertSql(unusedConn, "order"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedInsertSql(unusedConn, "order", null));

        verifyNoInteractions(unusedConn);
    }

    // ---- Fix 15 (Bug #6): stripJavaTypeComments / normalizeJavaType / shadowing with text-block annotation arguments ----

    @Test
    void stripJavaTypeComments_handlesTextBlockAnnotationArgumentsWithQuotesAndComments() throws SQLException {
        setupFullGenerateEntityClassMock();

        // Unescaped '"' + "/*" inside a text-block annotation argument followed by a trailing block comment must not
        // swallow the closing delimiter or the field type "String" during shadowing checks.
        final EntityCodeConfig blockCommentInTextBlock = EntityCodeConfig.builder()
                .className("String")
                .fieldTypeConverter((table, field, col, type) -> "status".equals(field) ? "@Label(\"\"\"\n \"/* \n \"\"\") String /* note */" : type)
                .build();
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, blockCommentInTextBlock)).getMessage()
                        .contains("shadows java.lang.String"));

        // Unescaped '"' + "//" on the closing text-block line must not eat the closing delimiter or the field type "String".
        final EntityCodeConfig lineCommentInTextBlock = EntityCodeConfig.builder()
                .className("String")
                .fieldTypeConverter((table, field, col, type) -> "status".equals(field) ? "@Label(\"\"\"\n \"// \"\"\") String" : type)
                .build();
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, lineCommentInTextBlock)).getMessage()
                        .contains("shadows java.lang.String"));

        // Text block with an odd number of unescaped '"' followed by a trailing "/* epoch millis */" comment must still
        // strip the trailing comment so normalizeJavaType yields "long" and catches the Builder.wait(long) collision.
        final EntityCodeConfig trailingCommentWaitCollision = EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(true)
                .fieldNameConverter((table, col) -> "id".equals(col) ? "wait" : col)
                .fieldTypeConverter((table, field, col, type) -> "wait".equals(field) ? "@Label(\"\"\"\n say \"hi\n \"\"\") /* epoch millis */ long" : type)
                .build();
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, trailingCommentWaitCollision)).getMessage()
                        .contains("Builder.wait(long)"));

        // Text block with an odd number of unescaped '"' followed by a trailing "/* primitive */" comment must normalize
        // to "boolean" so a field named "Class" generates isClass() rather than colliding with Object.getClass().
        final EntityCodeConfig trailingCommentBooleanClassField = EntityCodeConfig.builder()
                .className("OrderHistory")
                .fieldNameConverter((table, col) -> "status".equals(col) ? "Class" : col)
                .fieldTypeConverter((table, field, col, type) -> "Class".equals(field) ? "@Label(\"\"\"\n say \"hi\n \"\"\") /* primitive */ boolean" : type)
                .build();
        final String booleanCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, trailingCommentBooleanClassField);
        assertTrue(booleanCode.contains("/* primitive */ boolean Class;"), booleanCode);

        // Escaped triple quotes (\""" and \"\"\") followed by /* ... */ or // ... inside a text block must not close the
        // text block early or let the comment markers swallow the real closing delimiter and field type "String".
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

        // An escaped backslash immediately before the closing delimiter (\\""") closes the text block, so the trailing
        // "/* epoch millis */" comment is stripped, normalizeJavaType yields "long", and Builder.wait(long) is caught.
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

    @Test
    void malformedAnnotationDoesNotExposePackageNamesInsideTextBlocks() throws Exception {
        final var check = JdbcCodeGenerationUtil.class.getDeclaredMethod("obscuresLeadingPackageSegment", String.class, String.class);
        check.setAccessible(true);
        final String malformed = "@A(\"\"\"\n \" java.lang.String\n \"\"\"";
        assertFalse((boolean) check.invoke(null, "java", malformed));
        assertTrue((boolean) check.invoke(null, "java", malformed + " java.lang.String"));
        assertFalse((boolean) check.invoke(null, "java", "@A(\"\"\"\n \" java.lang.String\\"));
    }

    @Test
    void nestedFieldsAfterInstanceofAndAnnotationsKeepTheirImports(@TempDir final Path dir) throws Exception {
        setupFullGenerateEntityClassMock();
        final String body = "static class Nested {\n"
                + "    boolean b = (new String[] { \"\"\"\n x\n \"\"\" } /* tail */ instanceof String[]); private List<String> tags; // more\n"
                + "    String text() { return \"\"\"\n x\n \"\"\"; } /* next */ @Deprecated void other() {} private Set<String> ids;\n"
                + "    int count; protected Map<String, Integer> counts;\n" + "    void clear() {\n        counts.clear();\n    }\n"
                + "    String escaped = \"\"\"\n x\\\"\"\"\"; private Queue<Long> pending;\n" + "}";
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className("OrderHistoryInstanceOf").additionalClassBodySource(body).build());
        for (final String name : List.of("List", "Set", "Map", "Queue")) {
            assertTrue(code.contains("import java.util." + name + ";"), code);
        }
        assertCompiles(dir, null, "OrderHistoryInstanceOf", code);
    }

    @Test
    void fieldScanAllowsLaterVisibilityModifiersAndSkipsOrdinaryStatements() throws Exception {
        final var parse = JdbcCodeGenerationUtil.class.getDeclaredMethod("parseAdditionalFields", List.class);
        parse.setAccessible(true);
        final List<String> lines = List.of("counts.clear();", "return \"private int ignored;\";", "int publicCount;", "int a; private int first;",
                "int b; protected long second;", "int c; public String third;");
        final List<?> fields = (List<?>) parse.invoke(null, lines);
        assertEquals(List.of(Tuple.of("int", "first"), Tuple.of("long", "second"), Tuple.of("String", "third")), fields);
    }

    @Test
    void textBlockClosingLineEmitsOnlyCodeAtDeclarationBoundaries() throws Exception {
        final var lines = JdbcCodeGenerationUtil.class.getDeclaredMethod("getSourceCodeLines", String.class);
        lines.setAccessible(true);
        // An annotation puts the closing brace before any semicolon on this line.
        final String method = "@Label(\"\"\"";
        final String body = method + "\n x\n \"\"\") void text() {}";
        // Assert the actual tails. A later closing brace or semicolon could otherwise recover
        // a following field and hide the loss of the annotation or the identifier.
        for (final String declaration : List.of("@Deprecated int count;", "instanceofFoo field;")) {
            final String tail = " /* next */ " + declaration;
            assertEquals(List.of(method, " " + tail), lines.invoke(null, body + tail));
        }
        for (final String comment : List.of(" // nothing follows", " /* comment */   ", " /* first */ // last")) {
            assertEquals(List.of(method), lines.invoke(null, body + comment));
            assertEquals(List.of("String text = \"\"\""), lines.invoke(null, "String text = \"\"\"\n x\n \"\"\";" + comment));
        }
        assertEquals(List.of("String text = \"\"\""), lines.invoke(null, "String text = \"\"\"\n unfinished\\"));
    }

    // ---- Fix 16 (Bug #7): getSourceCodeLines expression tails and declarations/sibling blocks after '}' or ';' ----

    @Test
    void getSourceCodeLines_handlesExpressionTailsAndDeclarationsAfterClosingBrace(@TempDir final Path dir) throws Exception {
        setupFullGenerateEntityClassMock();

        // 1. Array indexing tail "[0];" after closing '}' of array initializer containing a text block.
        final String arrayTailCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .className("OrderHistoryArrayTail")
                        .additionalClassBodySource("static class Nested {\n" + "    String s = new String[] { \"\"\"\n" + "        x\n"
                                + "        \"\"\" }[0]; private List<String> tags;\n" + "}")
                        .build());
        assertTrue(arrayTailCode.contains("import java.util.List;"), arrayTailCode);
        assertCompiles(dir, null, "OrderHistoryArrayTail", arrayTailCode);

        // 2. Binary operator tail "+ \"\";" after anonymous class closing '}' containing a text block.
        final String concatTailCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .className("OrderHistoryConcatTail")
                        .additionalClassBodySource("static class Nested {\n" + "    String s = new Object() { String m() { return \"\"\"\n" + "        x\n"
                                + "        \"\"\"; } } + \"\"; private List<String> tags;\n" + "}")
                        .build());
        assertTrue(concatTailCode.contains("import java.util.List;"), concatTailCode);
        assertCompiles(dir, null, "OrderHistoryConcatTail", concatTailCode);

        // 3. Package-private declaration between method closing '}' and "private List<String> tags;".
        final String declAfterBraceCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .className("OrderHistoryDeclAfterBrace")
                        .additionalClassBodySource("static class Nested {\n" + "    String m() { return \"\"\"\n" + "        x\n"
                                + "        \"\"\"; } int a = 1; private List<String> tags;\n" + "}")
                        .build());
        assertTrue(declAfterBraceCode.contains("import java.util.List;"), declAfterBraceCode);
        assertCompiles(dir, null, "OrderHistoryDeclAfterBrace", declAfterBraceCode);

        // 4. Multiple package-private declarations between method closing '}' and "private List<String> tags;".
        final String multiDeclAfterBraceCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .className("OrderHistoryMultiDeclAfterBrace")
                        .additionalClassBodySource("static class Nested {\n" + "    String m() { return \"\"\"\n" + "        x\n"
                                + "        \"\"\"; } int a = 1; int b = 2; private List<String> tags;\n" + "}")
                        .build());
        assertTrue(multiDeclAfterBraceCode.contains("import java.util.List;"), multiDeclAfterBraceCode);
        assertCompiles(dir, null, "OrderHistoryMultiDeclAfterBrace", multiDeclAfterBraceCode);

        // 5. Package-private declaration between text-block ';' and "private List<String> tags;".
        final String declAfterSemicolonCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, EntityCodeConfig.builder()
                .className("OrderHistoryDeclAfterSemicolon")
                .additionalClassBodySource(
                        "static class Nested {\n" + "    String s = \"\"\"\n" + "        x\n" + "        \"\"\"; int a = 1; private List<String> tags;\n" + "}")
                .build());
        assertTrue(declAfterSemicolonCode.contains("import java.util.List;"), declAfterSemicolonCode);
        assertCompiles(dir, null, "OrderHistoryDeclAfterSemicolon", declAfterSemicolonCode);

        // 6. Sibling package-private method at the same brace depth before "private List<String> tags;".
        final String siblingMethodCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .className("OrderHistorySiblingMethod")
                        .additionalClassBodySource("static class Nested {\n" + "    String m() { return \"\"\"\n" + "        x\n"
                                + "        \"\"\"; } void n() {} private List<String> tags;\n" + "}")
                        .build());
        assertTrue(siblingMethodCode.contains("import java.util.List;"), siblingMethodCode);
        assertCompiles(dir, null, "OrderHistorySiblingMethod", siblingMethodCode);

        // 7. Sibling public method at the same brace depth before "private List<String> tags;".
        final String siblingPublicMethodCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .className("OrderHistorySiblingPublicMethod")
                        .additionalClassBodySource("static class Nested {\n" + "    String m() { return \"\"\"\n" + "        x\n"
                                + "        \"\"\"; } public void n() {} private List<String> tags;\n" + "}")
                        .build());
        assertTrue(siblingPublicMethodCode.contains("import java.util.List;"), siblingPublicMethodCode);
        assertCompiles(dir, null, "OrderHistorySiblingPublicMethod", siblingPublicMethodCode);

        // 8. Sibling instance initializer block at the same brace depth before "private List<String> tags;".
        final String siblingInitializerCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .className("OrderHistorySiblingInitializer")
                        .additionalClassBodySource("static class Nested {\n" + "    String m() { return \"\"\"\n" + "        x\n"
                                + "        \"\"\"; } {} private List<String> tags;\n" + "}")
                        .build());
        assertTrue(siblingInitializerCode.contains("import java.util.List;"), siblingInitializerCode);
        assertCompiles(dir, null, "OrderHistorySiblingInitializer", siblingInitializerCode);

        // 9. Method annotated with a text block (no ';' inside the method) before "private List<String> tags;".
        final String annotatedMethodCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .className("OrderHistoryAnnotatedMethod")
                        .additionalClassBodySource("@interface Label { String value(); }\n" + "static class Nested {\n" + "    @Label(\"\"\"\n" + "        x\n"
                                + "        \"\"\") void m() {} private List<String> tags;\n" + "}")
                        .build());
        assertTrue(annotatedMethodCode.contains("import java.util.List;"), annotatedMethodCode);
        assertCompiles(dir, null, "OrderHistoryAnnotatedMethod", annotatedMethodCode);
    }

    // ---- Fix 17 (Bug #20): keepSelectedIdImport import-group placement when emitsAnyId == false ----

    @Test
    void keepSelectedIdImport_placesExplicitIdImportInBuiltInGroupWhenNoIdEmitted() throws SQLException {
        setupFullGenerateEntityClassMock();

        // Abacus @Id explicitly requested when no primary key exists -> grouped in abacusImports before customImports.
        final String abacusCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .packageName("com.example.entity")
                        .className("OrderHistory")
                        .classNamesToImport(List.of("com.landawn.abacus.annotation.Id", "com.acme.CustomType"))
                        .build());
        assertFalse(abacusCode.contains("    @Id\n"), abacusCode);
        assertTrue(abacusCode
                .startsWith("package com.example.entity;\n\n" + "import com.landawn.abacus.annotation.Column;\n" + "import com.landawn.abacus.annotation.Id;\n"
                        + "import com.landawn.abacus.annotation.Table;\n\n" + "import com.acme.CustomType;\n\n" + "import lombok.AllArgsConstructor;\n"),
                abacusCode);
        assertEquals(1, countOccurrences(abacusCode, "import com.landawn.abacus.annotation.Id;"), abacusCode);

        // jakarta.persistence.Id selected and explicitly requested when no primary key exists -> grouped in persistenceImports.
        final String jakartaCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .packageName("com.example.entity")
                        .className("OrderHistory")
                        .tableAnnotationClass(jakarta.persistence.Table.class)
                        .columnAnnotationClass(jakarta.persistence.Column.class)
                        .idAnnotationClass(jakarta.persistence.Id.class)
                        .classNamesToImport(List.of("jakarta.persistence.Id", "com.acme.CustomType"))
                        .build());
        assertFalse(jakartaCode.contains("    @Id\n"), jakartaCode);
        assertTrue(jakartaCode.startsWith("package com.example.entity;\n\n" + "import jakarta.persistence.Column;\n" + "import jakarta.persistence.Id;\n"
                + "import jakarta.persistence.Table;\n\n" + "import com.acme.CustomType;\n\n" + "import lombok.AllArgsConstructor;\n"), jakartaCode);
        assertEquals(1, countOccurrences(jakartaCode, "import jakarta.persistence.Id;"), jakartaCode);

        // Mixed families: jakarta.persistence.Id selected + requested while Table/Column stay Abacus -> placed in persistenceImports before abacusImports.
        final String mixedFamilyCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder()
                        .packageName("com.example.entity")
                        .className("OrderHistory")
                        .idAnnotationClass(jakarta.persistence.Id.class)
                        .classNamesToImport(List.of("jakarta.persistence.Id"))
                        .build());
        assertTrue(mixedFamilyCode.startsWith("package com.example.entity;\n\n" + "import jakarta.persistence.Id;\n\n"
                + "import com.landawn.abacus.annotation.Column;\n" + "import com.landawn.abacus.annotation.Table;\n\n" + "import lombok.AllArgsConstructor;\n"),
                mixedFamilyCode);
        assertEquals(1, countOccurrences(mixedFamilyCode, "import jakarta.persistence.Id;"), mixedFamilyCode);
    }
}
