package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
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
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping;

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

        // Class name "Da<U+E0001>ta" resolves to "Data" and collides with import lombok.Data.
        final EntityCodeConfig dataCollision = EntityCodeConfig.builder().className("Da" + SUPP_IGNORABLE + "ta").build();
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
                        + "  @Target(ElementType.FIELD) public @interface NestedColumn { String name(); }\n"
                        + "  @Target(ElementType.FIELD) public @interface NestedId {}\n}\n",
                StandardCharsets.UTF_8);

        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = ToolProvider.getSystemJavaCompiler()
                .run(null, diagnostics, diagnostics, "-encoding", "UTF-8", "-d", dir.toString(), tableSrc.toString(), outerSrc.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8));

        try (URLClassLoader loader = new URLClassLoader(new URL[] { dir.toUri().toURL() }, getClass().getClassLoader())) {
            final Class<? extends Annotation> unnamedTable = loader.loadClass("UnnamedTable").asSubclass(Annotation.class);
            final Class<? extends Annotation> nestedColumn = loader.loadClass("UnnamedOuter$NestedColumn").asSubclass(Annotation.class);
            final Class<? extends Annotation> nestedId = loader.loadClass("UnnamedOuter$NestedId").asSubclass(Annotation.class);

            final Connection unusedConn = mock(Connection.class);

            // Named package cannot reference unnamed-package annotations (rejected before DB access).
            for (final EntityCodeConfig cfg : List.of(
                    EntityCodeConfig.builder().packageName("com.example").className("Orders").tableAnnotationClass(unnamedTable).build(),
                    EntityCodeConfig.builder().packageName("com.example").className("Orders").columnAnnotationClass(nestedColumn).build(),
                    EntityCodeConfig.builder().packageName("com.example").className("Orders").idAnnotationClass(nestedId).build())) {
                final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                        () -> JdbcCodeGenerationUtil.generateEntityClass(unusedConn, "orders", cfg));
                assertTrue(ex.getMessage().contains("unnamed package"), ex.getMessage());
            }

            // Unnamed package: rejected when finalClassName equals annotation simple name or outermost enclosing type simple name.
            for (final EntityCodeConfig cfg : List.of(EntityCodeConfig.builder().className("UnnamedTable").tableAnnotationClass(unnamedTable).build(),
                    EntityCodeConfig.builder().className("NestedColumn").columnAnnotationClass(nestedColumn).build(),
                    EntityCodeConfig.builder().className("UnnamedOuter").columnAnnotationClass(nestedColumn).build(),
                    EntityCodeConfig.builder().className("NestedId").idAnnotationClass(nestedId).build(),
                    EntityCodeConfig.builder().className("UnnamedOuter").idAnnotationClass(nestedId).build())) {
                final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                        () -> JdbcCodeGenerationUtil.generateEntityClass(unusedConn, "orders", cfg));
                assertTrue(ex.getMessage().contains("collides with"), ex.getMessage());
            }

            verifyNoInteractions(unusedConn);

            // Unnamed package + non-colliding class name is accepted.
            setupFullGenerateEntityClassMock();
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

    // ---- Fix 10: Primary-key lookup gates storesMixedCaseIdentifiers vs storesMixedCaseQuotedIdentifiers mutually exclusively ----

    @Test
    void primaryKeyLookup_gatesMixedCaseMetadataChecksMutuallyExclusivelyOnUnquotedTable() throws SQLException {
        setupFullGenerateEntityClassMock();
        // PostgreSQL/H2-like metadata: unquoted identifiers fold (not mixed-case), quoted identifiers preserve mixed case and are case-sensitive.
        when(databaseMetaData.storesMixedCaseIdentifiers()).thenReturn(false);
        when(databaseMetaData.storesMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(databaseMetaData.supportsMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(databaseMetaData.storesLowerCaseIdentifiers()).thenReturn(true);
        when(resultSetMetaData.getTableName(1)).thenReturn("Order_History");

        final ResultSet mixedKeys = mock(ResultSet.class);
        when(mixedKeys.next()).thenReturn(true, false);
        when(mixedKeys.getString("COLUMN_NAME")).thenReturn("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "Order_History")).thenReturn(mixedKeys);

        final ResultSet lowerKeys = mock(ResultSet.class);
        when(lowerKeys.next()).thenReturn(false);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(lowerKeys);

        // Unquoted table must NOT fall through to storesMixedCaseQuotedIdentifiers() and fold to "Order_History".
        final String unquotedCode = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2");
        assertFalse(unquotedCode.contains("    @Id\n"), unquotedCode);
        verify(databaseMetaData).getPrimaryKeys(null, null, "order_history");
        verify(databaseMetaData, never()).getPrimaryKeys(null, null, "Order_History");

        // Quoted table uses storesMixedCaseQuotedIdentifiers() == true and recovers "Order_History" from projection.
        final ResultSet quotedKeys = mock(ResultSet.class);
        when(quotedKeys.next()).thenReturn(true, false);
        when(quotedKeys.getString("COLUMN_NAME")).thenReturn("id");
        when(databaseMetaData.getPrimaryKeys(null, null, "Order_History")).thenReturn(quotedKeys);

        final String quotedCode = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "\"order_history\"", "SELECT * FROM order_history WHERE 1 > 2",
                EntityCodeConfig.builder().className("OrderHistory").build());
        assertTrue(quotedCode.contains("    @Id\n"), quotedCode);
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
}
