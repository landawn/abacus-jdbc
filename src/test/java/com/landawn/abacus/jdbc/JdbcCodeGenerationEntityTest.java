package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import com.landawn.abacus.exception.UncheckedIOException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.function.QuadFunction;

public class JdbcCodeGenerationEntityTest extends JdbcCodeGenerationUtilTestSupport {

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.FIELD)
    public @interface LambdaConstantColumn {
        Runnable HELPER = () -> {
        };

        String name();
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.FIELD)
    public @interface IntNameColumn {
        int name();
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.FIELD)
    public @interface RequiredMemberId {
        String value();
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.FIELD)
    public @interface ExtraRequiredColumn {
        String name();

        String extra();
    }

    @Retention(RetentionPolicy.RUNTIME)
    public @interface UntargetedId {
    }

    public class NonStaticMemberClass {
    }

    private static class PrivateStaticMemberClass {
    }

    static class PackagePrivateStaticMemberClass {
    }

    public static class PublicStaticMemberClass {
    }

    @Test
    void unusedImportPruningLeavesTextBlocksAndCommentsIntact() {
        final String additionalBody = "    private static final String SOURCE = \"\"\"\n" + "        import com.landawn.abacus.annotation.Type;\n"
                + "        import com.landawn.abacus.util.NamingPolicy;\n" + "        \"\"\";\n" + "    // import com.landawn.abacus.annotation.ReadOnly;\n";
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .additionalClassBodySource(additionalBody)
                .build();

        final String source = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertTrue(source.contains(additionalBody), source);
        final String header = source.substring(0, source.indexOf("public class"));
        assertFalse(header.contains("import com.landawn.abacus.annotation.Type;"), source);
        assertFalse(header.contains("import com.landawn.abacus.util.NamingPolicy;"), source);
        assertFalse(header.contains("import com.landawn.abacus.annotation.ReadOnly;"), source);
    }

    @ParameterizedTest
    @ValueSource(strings = { "Table", "Column", "Id" })
    void entityNameQualifiesOnlyTheMatchingPersistenceAnnotation(final String name) throws SQLException {
        setupFullGenerateEntityClassMock();
        final var config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className(name)
                .tableAnnotationClass(jakarta.persistence.Table.class)
                .columnAnnotationClass(jakarta.persistence.Column.class)
                .idAnnotationClass(jakarta.persistence.Id.class)
                .idFields(List.of("id"))
                .build();

        final String source = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertTrue(source.contains("public class " + name + " {"), source);
        for (final String annotation : List.of("Table", "Column", "Id")) {
            final String qualified = "jakarta.persistence." + annotation;
            assertEquals(!annotation.equals(name), source.contains("import " + qualified + ";"), source);
            assertTrue(source.contains("@" + (annotation.equals(name) ? qualified : annotation) + (annotation.equals("Id") ? "\n" : "(name = ")), source);
        }
    }

    @Test
    void memberTypesShadowFieldAnnotationsButLeaveTheTableAnnotationInScope() throws SQLException {
        setupFullGenerateEntityClassMock();
        final var config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .idFields(List.of("id"))
                .readOnlyFields(List.of("status"))
                .nonUpdatableFields(List.of("created_at"))
                .additionalClassBodySource(
                        "static class Id {}\nstatic class Table {}\nstatic class Column {}\n" + "static class ReadOnly {}\nstatic class NonUpdatable {}")
                .build();
        final String source = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertTrue(source.contains("@Table(name = \"order_history\")"), source);
        assertTrue(source.contains("import com.landawn.abacus.annotation.Table;"), source);
        for (final String annotation : List.of("Id", "Column", "ReadOnly", "NonUpdatable")) {
            assertTrue(source.contains("@com.landawn.abacus.annotation." + annotation), source);
            assertFalse(source.contains("import com.landawn.abacus.annotation." + annotation + ";"), source);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "com.acme", "jakarta.persistence", "javax.persistence" })
    void customImportsShadowGeneratedAnnotationsButCompetingBuiltInsAreFiltered(final String requested) throws SQLException {
        setupFullGenerateEntityClassMock();
        final var config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .idFields(List.of("id"))
                .classNamesToImport(List.of(requested + ".Table", requested + ".Id", requested + ".Column"))
                .additionalClassBodySource("@Table(name = \"extra\") static class Extra { @Id @Column(name = \"pk\") long key; }")
                .build();

        final String source = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        final boolean custom = "com.acme".equals(requested);
        for (final String annotation : List.of("Table", "Column", "Id")) {
            final String qualified = "com.landawn.abacus.annotation." + annotation;
            assertEquals(custom, source.contains("import " + requested + "." + annotation + ";"), source);
            assertEquals(custom, source.contains("@" + qualified), source);
            assertEquals(!custom, source.contains("import " + qualified + ";"), source);
        }
    }

    @Test
    void additionalFieldsCannotRedeclareGeneratedFields() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .additionalClassBodySource("private String extra,\n    sta" + (char) 0x200B + "tus;\nstatic class Nested { long id; }")
                .build();

        final IllegalArgumentException conflict = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
        assertTrue(conflict.getMessage().contains("Additional field 'status'"), conflict.getMessage());

        config.setExcludedFields(List.of("status"));
        final String source = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertTrue(source.contains("private long id;"), source);
        assertTrue(source.contains("static class Nested { long id; }"), source);
    }

    @Test
    void propertyNameTableReservesItsMemberTypeNameOnlyWhenEnabled() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .additionalClassBodySource("static class x {}")
                .generatePropNameTable(true)
                .build();

        final IllegalArgumentException conflict = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
        assertTrue(conflict.getMessage().contains("Additional member type 'x'"), conflict.getMessage());

        config.setGeneratePropNameTable(false);
        assertTrue(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config).contains("static class x {}"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "private transient int extra = 1;", "private volatile long extra;", "private int extra[] = new int[0];",
            "private java.util.List<String> extra = java.util.Collections.<String>emptyList();",
            "private java.util.List<java.util.List<String>> extra = new java.util.ArrayList< java.util.List<String> >();",
            "private char extra = '\\''; // a quoted character" })
    void copyMethodRecognizesModifiersArraysAndGenericInitializers(final String declaration) {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateCopyMethod(true)
                .additionalClassBodySource(declaration)
                .build();

        final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(generated.contains(declaration), generated);
        assertTrue(generated.contains("copy.extra = this.extra;"), generated);
    }

    // NotAnAnnotationTable is an interface extending Annotation: it passed every element check, and the generated
    // "@...NotAnAnnotationTable(name = ...)" did not compile.
    @ParameterizedTest
    @ValueSource(classes = { WrongTableMember.class, ExtraRequiredTableMember.class, FieldOnlyTable.class, NotAnAnnotationTable.class })
    void rejectsAnnotationsThatCannotRepresentTheGeneratedTable(final Class<? extends Annotation> annotation) {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().tableAnnotationClass(annotation).build();

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));

        assertTrue(failure.getMessage().contains("tableAnnotationClass"), failure.getMessage());
        assertTrue(failure.getMessage().contains(annotation.getCanonicalName()), failure.getMessage());
    }

    @Test
    void rejectsLocalAnnotationImplementationsWithoutACanonicalName() {
        abstract class LocalTable implements Annotation {
        }
        final var config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().tableAnnotationClass(LocalTable.class).build();
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
        assertTrue(failure.getMessage().contains("tableAnnotationClass annotation must have a canonical name"), failure.getMessage());
    }

    @Test
    void malformedQualifiedEntityNameReportsAnInvalidJavaClassNameBeforeReadingMetadata() {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("[unclosed", resultSet, null));
        assertTrue(failure.getMessage().contains("is not a valid Java type name"), failure.getMessage());
        Mockito.verifyNoInteractions(resultSet);
    }

    // The annotation-interface check applies to the column and id annotation classes too, not only to the table one.
    @Test
    void rejectsNonAnnotationColumnAndIdAnnotationClasses() {
        final JdbcCodeGenerationUtil.EntityCodeConfig columnConfig = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .columnAnnotationClass(NotAnAnnotationTable.class)
                .build();
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, columnConfig));
        assertTrue(failure.getMessage().contains("columnAnnotationClass must be an annotation interface"), failure.getMessage());

        final JdbcCodeGenerationUtil.EntityCodeConfig idConfig = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .idAnnotationClass(NotAnAnnotationTable.class)
                .build();
        failure = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, idConfig));
        assertTrue(failure.getMessage().contains("idAnnotationClass must be an annotation interface"), failure.getMessage());
    }

    // The converters got the entity name with its surrounding whitespace, while @Table, the class name and the primary-key
    // lookup used it without: a converter keyed on the table name did not recognize " padded_table ".
    @Test
    void convertersReceiveEntityNameWithoutSurroundingWhitespace() {
        final List<String> namesSeen = new java.util.ArrayList<>();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().fieldNameConverter((tableName, columnName) -> {
            namesSeen.add(tableName);
            return com.landawn.abacus.util.Strings.toCamelCase(columnName);
        }).fieldTypeConverter((tableName, fieldName, columnName, className) -> {
            namesSeen.add(tableName);
            return className;
        }).build();

        final String code = JdbcCodeGenerationUtil.generateEntityClass(" padded_table ", resultSet, config);

        assertTrue(code.contains("@Table(name = \"padded_table\")"), code);
        assertEquals(6, namesSeen.size(), namesSeen.toString());
        assertTrue(namesSeen.stream().allMatch("padded_table"::equals), namesSeen.toString());
    }

    // Test generateEntityClass(Connection, tableName) overload
    @Test
    public void testGenerateEntityClass_Connection_TableName() throws SQLException {
        setupFullGenerateEntityClassMock();
        String result = JdbcCodeGenerationUtil.generateEntityClass(connection, "order_history");
        assertNotNull(result);
        assertTrue(result.contains("OrderHistory") || result.contains("class "));
    }

    // Test generateEntityClass(Connection, tableName, EntityCodeConfig) overload
    @Test
    public void testGenerateEntityClass_Connection_TableName_Config() throws SQLException {
        setupFullGenerateEntityClassMock();
        JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .useBoxedTypes(true)
                .build();
        String result = JdbcCodeGenerationUtil.generateEntityClass(connection, "order_history", config);
        assertNotNull(result);
        assertTrue(result.contains("OrderHistory"));
    }

    // Test generateEntityClass(Connection, entityName, query) overload
    @Test
    public void testGenerateEntityClass_Connection_EntityName_Query() throws SQLException {
        setupFullGenerateEntityClassMock();
        String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2");
        assertNotNull(result);
    }

    // Test generateEntityClass with DataSource overload
    @Test
    public void testGenerateEntityClass_DataSource_TableName() throws SQLException {
        setupFullGenerateEntityClassMock();
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);
        String result = JdbcCodeGenerationUtil.generateEntityClass(dataSource, "order_history");
        assertNotNull(result);
    }

    // Test generateEntityClass with DataSource and config overload
    @Test
    public void testGenerateEntityClass_DataSource_TableName_Config() throws SQLException {
        setupFullGenerateEntityClassMock();
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);
        JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("OrderHist").build();
        String result = JdbcCodeGenerationUtil.generateEntityClass(dataSource, "order_history", config);
        assertNotNull(result);
    }

    // Test generateEntityClass with DataSource, query, and config
    @Test
    public void testGenerateEntityClass_DataSource_EntityName_Query_Config() throws SQLException {
        setupFullGenerateEntityClassMock();
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);
        String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(dataSource, "order_history", "SELECT * FROM order_history WHERE 1 > 2", null);
        assertNotNull(result);
    }

    // Test generateEntityClass with packageName config
    @Test
    public void testGenerateEntityClass_WithPackageName() throws SQLException {
        setupFullGenerateEntityClassMock();
        JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().packageName("com.example.model").build();
        String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("package com.example.model"));
    }

    // Test generateEntityClass with idField config
    @Test
    public void testGenerateEntityClass_WithIdField() throws SQLException {
        setupFullGenerateEntityClassMock();
        JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().idFields(List.of("id")).build();
        String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("@Id"));
    }

    // Test generateEntityClass with readOnlyFields config
    @Test
    public void testGenerateEntityClass_WithReadOnlyFields() throws SQLException {
        setupFullGenerateEntityClassMock();
        JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().readOnlyFields(Arrays.asList("created_at")).build();
        String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("@ReadOnly"));
    }

    // Test generateEntityClass with excludedFields config
    @Test
    public void testGenerateEntityClass_WithExcludedFields() throws SQLException {
        setupFullGenerateEntityClassMock();
        JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().excludedFields(Arrays.asList("status")).build();
        String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
    }

    // Test generateEntityClass with generateCopyMethod config
    @Test
    public void testGenerateEntityClass_WithCopyMethod() throws SQLException {
        setupFullGenerateEntityClassMock();
        JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .generateCopyMethod(true)
                .className("OrderHistory")
                .build();
        String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
    }

    @Test
    public void testGenerateEntityClass_CopyMethodParsesInitializedAdditionalFieldName() throws SQLException {
        setupFullGenerateEntityClassMock();
        JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .generateCopyMethod(true)
                .className("OrderHistory")
                .additionalClassBodySource("    private int retryCount = 1;")
                .build();

        String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);

        assertTrue(result.contains("private int retryCount = 1;"));
        assertTrue(result.contains("copy.retryCount = this.retryCount;"));
        assertFalse(result.contains("copy.1 = this.1;"));
    }

    @Test
    public void testGenerateEntityClass_AdditionalFieldWithGenericTypeComma() throws SQLException {
        setupFullGenerateEntityClassMock();
        JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .generateCopyMethod(true)
                .className("OrderHistory")
                .additionalClassBodySource("    private Map<String, Object> attrs;")
                .build();

        // A generic type with a comma (Map<String, Object>) must not be mis-parsed as a multi-variable declaration.
        String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);

        assertTrue(result.contains("private Map<String, Object> attrs;"));
        assertTrue(result.contains("copy.attrs = this.attrs;"));
        assertFalse(result.contains("copy.Object> = this.Object>;"));
    }

    // Test generateEntityClass with conflicting readOnly and nonUpdatable for same field

    @Test
    public void testGenerateEntityClass_ConflictingReadOnlyAndNonUpdatable() throws SQLException {
        setupFullGenerateEntityClassMock();
        JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .readOnlyFields(Arrays.asList("id"))
                .nonUpdatableFields(Arrays.asList("id"))
                .build();
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config));
    }

    // Same conflict as above, but spelled with the two accepted name forms: read-only by column name
    // ("created_at") and non-updatable by field name ("createdAt"). The up-front commonSet check only
    // catches identical spellings, so the per-field emission pass must reject this instead of silently
    // dropping @NonUpdatable.
    @Test
    public void testGenerateEntityClass_ConflictingReadOnlyAndNonUpdatableMixedNameForms() throws SQLException {
        setupFullGenerateEntityClassMock();
        JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .readOnlyFields(Arrays.asList("created_at"))
                .nonUpdatableFields(Arrays.asList("createdAt"))
                .build();
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config));
    }

    // generateEntityClass(DataSource, entityName, query) - line 261
    @Test
    public void testGenerateEntityClass_DataSource_EntityName_Query() throws SQLException {
        setupFullGenerateEntityClassMock();
        final Statement stmt = Mockito.mock(Statement.class);
        final ResultSet pkRs = Mockito.mock(ResultSet.class);
        when(resultSet.getStatement()).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(connection);
        when(databaseMetaData.getPrimaryKeys(null, null, "MyEntity")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(false);
        when(connection.prepareStatement("SELECT * FROM v WHERE 1 > 2")).thenReturn(preparedStatement);

        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);

        String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(dataSource, "MyEntity", "SELECT * FROM v WHERE 1 > 2");
        assertNotNull(result);
        assertTrue(result.contains("MyEntity"));
    }

    @Test
    public void testGenerateEntityClassDetectsPrimaryKeyOfDelimitedSinglePartName() throws SQLException {
        final ResultSet pkRs = Mockito.mock(ResultSet.class);
        final ResultSet noPrimaryKeys = Mockito.mock(ResultSet.class);
        when(resultSet.getStatement()).thenReturn(preparedStatement);
        when(preparedStatement.getConnection()).thenReturn(connection);
        when(databaseMetaData.getPrimaryKeys(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyString())).thenReturn(noPrimaryKeys);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(true, false);
        when(pkRs.getString("COLUMN_NAME")).thenReturn("id");

        final String source = JdbcCodeGenerationUtil.generateEntityClass("\"order_history\"", resultSet, null);

        assertTrue(source.contains("    @Id\n"), source);
        Mockito.verify(databaseMetaData).getPrimaryKeys(null, null, "order_history");
    }

    @Test
    public void testGenerateEntityClassPrimaryKeysFallBackWhenColumnOriginIsUnsupported() throws SQLException {
        final ResultSet pkRs = Mockito.mock(ResultSet.class);
        when(resultSet.getStatement()).thenReturn(preparedStatement);
        when(preparedStatement.getConnection()).thenReturn(connection);
        when(connection.getCatalog()).thenReturn("current_catalog");
        when(connection.getSchema()).thenReturn("current_schema");
        when(resultSetMetaData.getTableName(1)).thenThrow(new java.sql.SQLFeatureNotSupportedException("column origin unavailable"));
        when(databaseMetaData.getPrimaryKeys("current_catalog", "current_schema", "order_history")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(true, false);
        when(pkRs.getString("COLUMN_NAME")).thenReturn("id");

        final String source = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, null);

        assertTrue(source.contains("    @Id\n"), source);
        Mockito.verify(databaseMetaData).getPrimaryKeys("current_catalog", "current_schema", "order_history");
    }

    // generateEntityClass with custom tableAnnotationClass and columnAnnotationClass (L418, L421)
    @Test
    public void testGenerateEntityClass_WithCustomAnnotationClasses() throws SQLException {
        setupFullGenerateEntityClassMock();

        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .tableAnnotationClass(jakarta.persistence.Table.class)
                .columnAnnotationClass(jakarta.persistence.Column.class)
                .build();

        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
    }

    // generateEntityClass with additionalClassBodySource set (L444-455)
    @Test
    public void testGenerateEntityClass_WithAdditionalFieldsOrLines() throws SQLException {
        setupFullGenerateEntityClassMock();

        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .additionalClassBodySource("private String extraField; // extra\nprivate int extraCount;")
                .build();

        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
    }

    // Primary key column populates idFields (L496)
    @Test
    public void testGenerateEntityClass_WithPrimaryKey() throws SQLException {
        final Statement stmt = Mockito.mock(Statement.class);
        final ResultSet pkRs = Mockito.mock(ResultSet.class);
        when(resultSet.getStatement()).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(connection);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(true, false);
        when(pkRs.getString("COLUMN_NAME")).thenReturn("id");
        when(resultSetMetaData.getColumnName(1)).thenReturn("id");
        when(resultSetMetaData.getColumnName(2)).thenReturn("created_at");
        when(resultSetMetaData.getColumnName(3)).thenReturn("status");
        when(resultSetMetaData.getColumnType(1)).thenReturn(Types.BIGINT);
        when(resultSetMetaData.getColumnType(2)).thenReturn(Types.TIMESTAMP);
        when(resultSetMetaData.getColumnType(3)).thenReturn(Types.VARCHAR);
        when(resultSetMetaData.getColumnClassName(1)).thenReturn("java.lang.Long");
        when(resultSetMetaData.getColumnClassName(2)).thenReturn("java.sql.Timestamp");
        when(resultSetMetaData.getColumnClassName(3)).thenReturn("java.lang.String");

        final String result = JdbcCodeGenerationUtil.generateEntityClass(connection, "order_history");
        assertNotNull(result);
        assertTrue(result.contains("@Id") || result.contains("id"));
    }

    // classNamesToImport adds custom imports (L535)
    @Test
    public void testGenerateEntityClass_WithClassNamesToImport() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .classNamesToImport(Arrays.asList("com.example.MyAnnotation"))
                .build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("import com.example.MyAnnotation;"));
    }

    @Test
    public void testGenerateEntityClass_CustomImportUsesExactDuplicateMatching() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                // This is a prefix of the built-in ReadOnly import but is still a distinct requested import.
                .classNamesToImport(Arrays.asList("com.landawn.abacus.annotation.Read"))
                .build();

        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);

        assertTrue(result.contains("import com.landawn.abacus.annotation.Read;"));
    }

    // Jakarta annotation in headPart triggers extra LINE_SEPARATOR (L597)
    // and custom tableAnnotationClass = jakarta.persistence.Table covers L542 path
    @Test
    public void testGenerateEntityClass_WithJakartaAnnotations_AddsLineSeparator() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .tableAnnotationClass(jakarta.persistence.Table.class)
                .columnAnnotationClass(jakarta.persistence.Column.class)
                .idAnnotationClass(jakarta.persistence.Id.class)
                .build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("jakarta.persistence"));
    }

    @Test
    public void testGenerateEntityClass_UsesCompatibleCustomAnnotationClasses() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .tableAnnotationClass(CustomTable.class)
                .columnAnnotationClass(CustomColumn.class)
                .idAnnotationClass(CustomId.class)
                .idFields(List.of("id"))
                .build();

        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);

        assertTrue(result.contains("@" + CustomTable.class.getCanonicalName() + "(name = \"order_history\")"));
        assertTrue(result.contains("@" + CustomColumn.class.getCanonicalName() + "(name = \"id\")"));
        assertTrue(result.contains("@" + CustomId.class.getCanonicalName()));
        assertFalse(result.contains("import com.landawn.abacus.annotation.Table;"));
        assertFalse(result.contains("import com.landawn.abacus.annotation.Column;"));
        assertFalse(result.contains("import com.landawn.abacus.annotation.Id;"));
    }

    // The lambda of a constant compiles to a private static synthetic method of the annotation interface; it is not an
    // element, but was rejected as a "required member" because it has no default value.
    @Test
    public void testGenerateEntityClass_IgnoresNonElementMethodsOfCustomAnnotationClass() throws SQLException {
        assertTrue(Arrays.stream(LambdaConstantTable.class.getDeclaredMethods()).anyMatch(java.lang.reflect.Method::isSynthetic));
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .tableAnnotationClass(LambdaConstantTable.class)
                .build();

        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);

        assertTrue(result.contains("@" + LambdaConstantTable.class.getCanonicalName() + "(name = \"order_history\")"), result);
    }

    // nonUpdatableFields marks a field @NonUpdatable (L661)
    @Test
    public void testGenerateEntityClass_WithNonUpdatableField() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .nonUpdatableFields(Arrays.asList("status"))
                .build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("@NonUpdatable"));
    }

    // fieldTypeAnnotationArguments adds @Type annotation (L669)
    @Test
    public void testGenerateEntityClass_WithCustomizedFieldDbType() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .fieldTypeAnnotationArguments(Arrays.asList(Tuple.of("status", "VARCHAR(255)")))
                .build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
    }

    // generateCopyMethod=true and additionalClassBodySource generates copy() with extra fields (L715)
    @Test
    public void testGenerateEntityClass_WithCopyMethodAndAdditionalFields() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .generateCopyMethod(true)
                .additionalClassBodySource("private String extra; // extra")
                .build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("copy()"));
    }

    // generatePropNameTable=true generates X interface with property name constants (L722-751)
    @Test
    public void testGenerateEntityClass_WithFieldNameTable() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().generatePropNameTable(true).build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("public interface "));
    }

    // jsonXmlConfig with namingPolicy generates @JsonXmlConfig (L603-635)
    @Test
    public void testGenerateEntityClass_WithJsonXmlConfig() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig.JsonXmlConfig jsonXmlConfig = new JdbcCodeGenerationUtil.EntityCodeConfig.JsonXmlConfig();
        jsonXmlConfig.setNamingPolicy(NamingPolicy.CAMEL_CASE);
        jsonXmlConfig.setIgnoredFields("createdAt");
        jsonXmlConfig.setDateFormat("yyyy-MM-dd");
        jsonXmlConfig.setTimeZone("UTC");
        jsonXmlConfig.setNumberFormat("#.##");

        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().jsonXmlConfig(jsonXmlConfig).build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("@JsonXmlConfig"));
    }

    @Test
    public void testGenerateEntityClass_EscapesJsonXmlConfigStringLiterals() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig.JsonXmlConfig jsonXmlConfig = new JdbcCodeGenerationUtil.EntityCodeConfig.JsonXmlConfig();
        jsonXmlConfig.setIgnoredFields("raw\"field, path\\field, line\nfield");
        jsonXmlConfig.setDateFormat("yyyy\"MM");
        jsonXmlConfig.setTimeZone("UTC\\GMT");
        jsonXmlConfig.setNumberFormat("#\n##");

        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().jsonXmlConfig(jsonXmlConfig).build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);

        assertTrue(result.contains("ignoredFields = { \"raw\\\"field\", \"path\\\\field\", \"line\\nfield\" }"), result);
        assertTrue(result.contains("dateFormat = \"yyyy\\\"MM\""), result);
        assertTrue(result.contains("timeZone = \"UTC\\\\GMT\""), result);
        assertTrue(result.contains("numberFormat = \"#\\n##\""), result);
        assertFalse(result.contains("dateFormat = \"yyyy\"MM\""), result);
    }

    // generateEntityClass — excludedFields filters out a column (lines 475-476).
    @Test
    public void testGenerateEntityClass_ExcludedFieldsFiltersColumn() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .excludedFields(Arrays.asList("status"))
                .build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        // 'status' field should be filtered out
        assertTrue(!result.contains("private String status"));
    }

    // generateEntityClass — additionalFields with a parameterized java.util collection
    // exercises the import-resolution branch (lines 511-526).
    @Test
    public void testGenerateEntityClass_AdditionalFieldsImportsJavaUtilCollection() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .additionalClassBodySource("private List<String> tags;")
                .build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("import java.util.List;"));
    }

    // A fully qualified non-java.util generic type and annotation names never trigger a java.util import.
    @Test
    public void testGenerateEntityClass_AdditionalGenericFieldImportsIgnoreQualifiedAndAnnotationNames() {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .additionalClassBodySource(String.join("\n", //
                        "    private com.acme.List<String> acmeList;", //
                        "    private @Nullable com.acme.Map<String, Integer> annotated;"))
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertFalse(code.contains("import java.util.List;"), code);
        assertFalse(code.contains("import java.util.Map;"), code);
        assertFalse(code.contains("import java.util.com;"), code);
    }

    // Class.forName also loads package-private java.util classes, so a generic type named like one of them (for example
    // a same-package TaskQueue<T>) got an inaccessible "import java.util.TaskQueue;" that does not compile.
    @Test
    public void testGenerateEntityClass_AdditionalGenericFieldDoesNotImportNonPublicJavaUtilClass() {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .additionalClassBodySource(
                        "    private TaskQueue<String> tasks;\n    private KeyValueHolder<String, Integer> pair;\n    private List<String> tags;")
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertFalse(code.contains("import java.util.TaskQueue;"), code);
        assertFalse(code.contains("import java.util.KeyValueHolder;"), code);
        assertTrue(code.contains("import java.util.List;"), code);
    }

    // generateEntityClass — jsonXmlConfig with enumerated set (line 631-632).
    @Test
    public void testGenerateEntityClass_JsonXmlConfigWithEnumerated() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig.JsonXmlConfig jx = new JdbcCodeGenerationUtil.EntityCodeConfig.JsonXmlConfig();
        jx.setEnumerated(com.landawn.abacus.util.EnumType.ORDINAL);

        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().jsonXmlConfig(jx).build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("enumerated = "));
    }

    // generateBuilder=false — L593
    @Test
    public void testGenerateEntityClass_WithGenerateBuilderFalse() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().generateBuilder(false).build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertFalse(result.contains("import lombok.Builder;"));
        assertFalse(result.contains("\n@Builder\n"));
    }

    // generateChainAccessors=false — L597
    @Test
    public void testGenerateEntityClass_WithChainAccessorFalse() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().generateChainAccessors(false).build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertFalse(result.contains("import lombok.experimental.Accessors;"));
        assertFalse(result.contains("@Accessors(chain = true)"));
    }

    // customizedField._2 (field name override) — L478
    @Test
    public void testGenerateEntityClass_WithCustomizedFieldName() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .customFieldMappings(Arrays.asList(new FieldMapping("created_at", "createdAtOverride", null)))
                .build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("createdAtOverride"));
    }

    // Pins what EntityCodeConfig.customFieldMappings documents for several mappings of one column: the column's own
    // name is preferred to its camelCase form, and of mappings with the same column name (ignoring case) the last is used.
    @Test
    public void generateEntityClass_severalCustomFieldMappingsForOneColumn_prefersColumnNameThenLastMapping() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .customFieldMappings(List.of(new FieldMapping("createdAt", "byCamelCaseFirst", null), new FieldMapping("created_at", "byColumnFirst", null),
                        new FieldMapping("CREATED_AT", "byColumnLast", null), new FieldMapping("CREATEDAT", "byCamelCaseLast", null),
                        new FieldMapping("STATUS", "firstStatus", null), new FieldMapping("status", "lastStatus", null)))
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);

        assertTrue(code.contains(" byColumnLast;"), code);
        assertTrue(code.contains(" lastStatus;"), code);
        assertFalse(code.contains("byColumnFirst") || code.contains("byCamelCase") || code.contains("firstStatus"), code);
    }

    // customizedField._3 (field type override via customized class) — L484-L487
    @Test
    public void testGenerateEntityClass_WithCustomizedFieldType() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .customFieldMappings(Arrays.asList(new FieldMapping("status", null, String.class)))
                .build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("String status"));
    }

    // Only types declared in java.lang itself are implicitly imported: a java.lang subpackage type such as
    // java.lang.annotation.ElementType was shortened to the uncompilable "annotation.ElementType".
    @Test
    public void testGenerateEntityClass_CustomizedFieldTypeKeepsJavaLangSubpackageQualifier() {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .customFieldMappings(
                        List.of(new FieldMapping("status", null, ElementType.class), new FieldMapping("created_at", null, Character.UnicodeScript.class)))
                .build();
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(code.contains("    private java.lang.annotation.ElementType status;"), code);
        assertTrue(code.contains("    private Character.UnicodeScript createdAt;"), code);
    }

    // idFields non-null in config — L416
    @Test
    public void testGenerateEntityClass_WithIdFieldsList() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().idFields(Arrays.asList("id")).build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("@Id"));
    }

    // A jakarta.persistence Id annotation with configured idFields.
    @Test
    public void testGenerateEntityClass_WithJakartaIdAndIdFields() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .idAnnotationClass(jakarta.persistence.Id.class)
                .idFields(Arrays.asList("id"))
                .build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("jakarta.persistence.Id"));
        assertFalse(result.contains("import com.landawn.abacus.annotation.Id;"));
    }

    // srcDir — writes generated file to disk — L793-L812
    @Test
    public void testGenerateEntityClass_WithSrcDir_WritesFile() throws Exception {
        setupFullGenerateEntityClassMock();
        final Path tempDir = Files.createTempDirectory("jdbcCodeGenTest");
        try {
            final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                    .srcDir(tempDir.toString())
                    .className("OrderHistory")
                    .packageName("com.test.entity")
                    .build();
            final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2",
                    config);
            assertNotNull(result);
            final File expectedFile = new File(tempDir.toFile(), "com/test/entity/OrderHistory.java");
            assertTrue(expectedFile.exists(), "Expected generated file at " + expectedFile.getAbsolutePath());
        } finally {
            deleteRecursively(tempDir.toFile());
        }
    }

    // javax.persistence annotations (non-jakarta) — L434, L436, L438
    @Test
    public void testGenerateEntityClass_WithJavaxPersistenceAnnotations() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .tableAnnotationClass(javax.persistence.Table.class)
                .columnAnnotationClass(javax.persistence.Column.class)
                .idAnnotationClass(javax.persistence.Id.class)
                .build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("javax.persistence"));
    }

    // Selecting the javax annotations rewrites only the default jakarta Table/Column/Id imports: a requested jakarta import that
    // merely starts with one of those names (TableGenerator, ColumnResult, IdClass) used to be turned into a javax import.
    @Test
    public void testGenerateEntityClass_JavaxSelectionKeepsRequestedJakartaImportsWithSamePrefix() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .tableAnnotationClass(javax.persistence.Table.class)
                .columnAnnotationClass(javax.persistence.Column.class)
                .idAnnotationClass(javax.persistence.Id.class)
                .idFields(java.util.Set.of("id"))
                .classNamesToImport(List.of("jakarta.persistence.TableGenerator", "jakarta.persistence.ColumnResult", "jakarta.persistence.IdClass"))
                .build();
        final String result = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        for (final String annotation : List.of("Table", "Column", "Id")) {
            assertTrue(result.contains("import javax.persistence." + annotation + ";"), result);
            assertFalse(result.contains("import jakarta.persistence." + annotation + ";"), result);
        }

        for (final String requested : List.of("TableGenerator", "ColumnResult", "IdClass")) {
            assertTrue(result.contains("import jakarta.persistence." + requested + ";"), result);
            assertFalse(result.contains("import javax.persistence." + requested + ";"), result);
        }
    }

    // mapBigIntegerToLong — L873-L874
    @Test
    public void testGenerateEntityClass_WithMapBigIntegerToLong() throws SQLException {
        final Statement stmt = Mockito.mock(Statement.class);
        final ResultSet pkRs = Mockito.mock(ResultSet.class);
        when(resultSet.getStatement()).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(connection);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(false);
        when(resultSetMetaData.getColumnName(1)).thenReturn("value");
        when(resultSetMetaData.getColumnType(1)).thenReturn(Types.BIGINT);
        when(resultSetMetaData.getColumnClassName(1)).thenReturn("java.math.BigInteger");
        when(resultSetMetaData.getColumnName(2)).thenReturn("created_at");
        when(resultSetMetaData.getColumnType(2)).thenReturn(Types.TIMESTAMP);
        when(resultSetMetaData.getColumnClassName(2)).thenReturn("java.sql.Timestamp");
        when(resultSetMetaData.getColumnName(3)).thenReturn("status");
        when(resultSetMetaData.getColumnType(3)).thenReturn(Types.VARCHAR);
        when(resultSetMetaData.getColumnClassName(3)).thenReturn("java.lang.String");

        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().mapBigIntegerToLong(true).build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("long value") || result.contains("long "));
    }

    // mapBigDecimalToDouble — L875-L876
    @Test
    public void testGenerateEntityClass_WithMapBigDecimalToDouble() throws SQLException {
        final Statement stmt = Mockito.mock(Statement.class);
        final ResultSet pkRs = Mockito.mock(ResultSet.class);
        when(resultSet.getStatement()).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(connection);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(false);
        when(resultSetMetaData.getColumnName(1)).thenReturn("amount");
        when(resultSetMetaData.getColumnType(1)).thenReturn(Types.DECIMAL);
        when(resultSetMetaData.getColumnClassName(1)).thenReturn("java.math.BigDecimal");
        when(resultSetMetaData.getColumnName(2)).thenReturn("created_at");
        when(resultSetMetaData.getColumnType(2)).thenReturn(Types.TIMESTAMP);
        when(resultSetMetaData.getColumnClassName(2)).thenReturn("java.sql.Timestamp");
        when(resultSetMetaData.getColumnName(3)).thenReturn("status");
        when(resultSetMetaData.getColumnType(3)).thenReturn(Types.VARCHAR);
        when(resultSetMetaData.getColumnClassName(3)).thenReturn("java.lang.String");

        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().mapBigDecimalToDouble(true).build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("double amount") || result.contains("double "));
    }

    // oracle.sql.TIMESTAMP — maps to java.sql.Timestamp — L848-L850
    @Test
    public void testGenerateEntityClass_WithOracleTimestampColumnName() throws SQLException {
        final Statement stmt = Mockito.mock(Statement.class);
        final ResultSet pkRs = Mockito.mock(ResultSet.class);
        when(resultSet.getStatement()).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(connection);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(false);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("ts");
        when(resultSetMetaData.getColumnType(1)).thenReturn(Types.TIMESTAMP);
        when(resultSetMetaData.getColumnClassName(1)).thenReturn("oracle.sql.TIMESTAMP");
        when(resultSetMetaData.getColumnName(2)).thenReturn("created_at");
        when(resultSetMetaData.getColumnType(2)).thenReturn(Types.TIMESTAMP);
        when(resultSetMetaData.getColumnClassName(2)).thenReturn("java.sql.Timestamp");
        when(resultSetMetaData.getColumnName(3)).thenReturn("status");
        when(resultSetMetaData.getColumnType(3)).thenReturn(Types.VARCHAR);
        when(resultSetMetaData.getColumnClassName(3)).thenReturn("java.lang.String");

        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", null);
        assertNotNull(result);
        assertTrue(result.contains("Timestamp ts"));
    }

    // oracle.sql.DATE — maps to java.sql.Date — L851-L852
    @Test
    public void testGenerateEntityClass_WithOracleDateColumnName() throws SQLException {
        final Statement stmt = Mockito.mock(Statement.class);
        final ResultSet pkRs = Mockito.mock(ResultSet.class);
        when(resultSet.getStatement()).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(connection);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(false);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("myDate");
        when(resultSetMetaData.getColumnType(1)).thenReturn(Types.DATE);
        when(resultSetMetaData.getColumnClassName(1)).thenReturn("oracle.sql.DATE");
        when(resultSetMetaData.getColumnName(2)).thenReturn("created_at");
        when(resultSetMetaData.getColumnType(2)).thenReturn(Types.TIMESTAMP);
        when(resultSetMetaData.getColumnClassName(2)).thenReturn("java.sql.Timestamp");
        when(resultSetMetaData.getColumnName(3)).thenReturn("status");
        when(resultSetMetaData.getColumnType(3)).thenReturn(Types.VARCHAR);
        when(resultSetMetaData.getColumnClassName(3)).thenReturn("java.lang.String");

        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", null);
        assertNotNull(result);
        assertTrue(result.contains("Date myDate"));
    }

    // oracle.sql.TIME — maps to java.sql.Time — L853-L854
    @Test
    public void testGenerateEntityClass_WithOracleTimeColumnName() throws SQLException {
        final Statement stmt = Mockito.mock(Statement.class);
        final ResultSet pkRs = Mockito.mock(ResultSet.class);
        when(resultSet.getStatement()).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(connection);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(false);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("myTime");
        when(resultSetMetaData.getColumnType(1)).thenReturn(Types.TIME);
        when(resultSetMetaData.getColumnClassName(1)).thenReturn("oracle.sql.TIME");
        when(resultSetMetaData.getColumnName(2)).thenReturn("created_at");
        when(resultSetMetaData.getColumnType(2)).thenReturn(Types.TIMESTAMP);
        when(resultSetMetaData.getColumnClassName(2)).thenReturn("java.sql.Timestamp");
        when(resultSetMetaData.getColumnName(3)).thenReturn("status");
        when(resultSetMetaData.getColumnType(3)).thenReturn(Types.VARCHAR);
        when(resultSetMetaData.getColumnClassName(3)).thenReturn("java.lang.String");

        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", null);
        assertNotNull(result);
        assertTrue(result.contains("Time myTime"));
    }

    // Exercise continue on line 481 when excludedFields match by column name (snake_case)
    @Test
    public void testGenerateEntityClass_ExcludedFieldsByColumnName() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().excludedFields(List.of("created_at")).build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertFalse(result.contains("createdAt"));
    }

    // A converter that returns null for a column (e.g. a lookup in an incomplete map) is reported as an invalid field name
    // also when excludedFields is an immutable collection, whose contains(null) throws NullPointerException.
    @Test
    public void testGenerateEntityClass_NullConvertedFieldNameWithImmutableExcludedFieldsIsRejected() throws SQLException {
        setupFullGenerateEntityClassMock();

        for (final java.util.Collection<String> excludedFields : List.of(List.of("created_at"), java.util.Set.of("created_at"))) {
            final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                    .fieldNameConverter((tableName, columnName) -> "status".equals(columnName) ? null : columnName)
                    .excludedFields(excludedFields)
                    .build();

            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
            assertTrue(e.getMessage().contains("column 'status'"), e.getMessage());
        }
    }

    // Exercise catch block at line 524 — Class.forName throw on non-java.util type with generics
    @Test
    public void testGenerateEntityClass_AdditionalFieldsWithNonJavaUtilParameterizedType() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .additionalClassBodySource("private javax.sql.DataSource<String> ds;")
                .build();
        assertDoesNotThrow(
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config));
    }

    // BUG FIX: entity generation used to prefer the physical column name over the SQL alias (result-set
    // label), so generateEntityClassByQuery produced fields that did not match the labels the query
    // actually returns. The label (alias-or-name per JDBC) must win; every other generation path in
    // this class already keys on column labels.
    @Test
    @Tag("2025")
    public void testGenerateEntityClass_PrefersSqlAliasLabelOverPhysicalColumnName() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnName(1)).thenReturn("user_id");
        when(metadata.getColumnLabel(1)).thenReturn("uid");
        when(metadata.getColumnClassName(1)).thenReturn(Long.class.getName());
        when(metadata.getColumnType(1)).thenReturn(Types.BIGINT);

        final String code = JdbcCodeGenerationUtil.generateEntityClass("UserQueryResult", rs, null);

        assertTrue(code.contains(" uid;"), () -> "generated field should be named after the SQL alias 'uid':\n" + code);
        assertFalse(code.contains("userId"), () -> "physical column name must not override the alias:\n" + code);
    }

    // BUG FIX: two additional fields sharing the same generic java.util collection type used to emit
    // the identical "import java.util.List;" line twice (harmless to javac per JLS 7.5.1, but wrong
    // output). The auto-import must be emitted once per type.
    @Test
    @Tag("2025")
    public void testGenerateEntityClass_DuplicateJavaUtilAutoImportEmittedOnce() throws SQLException {
        setupFullGenerateEntityClassMock();
        JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .additionalClassBodySource("private List<String> tags;\nprivate List<Integer> scores;")
                .build();

        String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);

        final int first = result.indexOf("import java.util.List;");
        assertTrue(first >= 0, () -> "expected a java.util.List import:\n" + result);
        assertEquals(-1, result.indexOf("import java.util.List;", first + 1), () -> "duplicate java.util.List import:\n" + result);
    }

    // Regression: when an @Id field is identified by raw snake_case column name (e.g. from
    // DatabaseMetaData.getPrimaryKeys returning COLUMN_NAME='order_id'), the import for @Id must
    // be preserved because the field-emission pass matches against both fieldName and columnName.
    @Test
    public void testGenerateEntityClass_IdImportPreservedWhenIdFieldUsesColumnName() throws SQLException {
        final Connection conn = Mockito.mock(Connection.class);
        final DatabaseMetaData metaData = Mockito.mock(DatabaseMetaData.class);
        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData rsMetaData = Mockito.mock(ResultSetMetaData.class);
        final Statement jdbcStmt = Mockito.mock(Statement.class);
        final ResultSet pkRs = Mockito.mock(ResultSet.class);

        when(conn.getMetaData()).thenReturn(metaData);
        when(metaData.getDatabaseProductName()).thenReturn("MySQL");
        when(metaData.getIdentifierQuoteString()).thenReturn("`");
        when(metaData.getDatabaseProductVersion()).thenReturn("8.0");
        when(conn.prepareStatement("SELECT * FROM orders WHERE 1 > 2")).thenReturn(stmt);
        when(stmt.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsMetaData);
        when(rs.getStatement()).thenReturn(jdbcStmt);
        when(jdbcStmt.getConnection()).thenReturn(conn);
        when(metaData.getPrimaryKeys(null, null, "orders")).thenReturn(pkRs);
        // Primary key auto-detect returns the raw snake_case column name.
        when(pkRs.next()).thenReturn(true, false);
        when(pkRs.getString("COLUMN_NAME")).thenReturn("order_id");
        when(rsMetaData.getColumnCount()).thenReturn(2);
        when(rsMetaData.getColumnName(1)).thenReturn("order_id");
        when(rsMetaData.getColumnName(2)).thenReturn("status");
        when(rsMetaData.getColumnLabel(1)).thenReturn("order_id");
        when(rsMetaData.getColumnLabel(2)).thenReturn("status");
        when(rsMetaData.getColumnType(1)).thenReturn(Types.BIGINT);
        when(rsMetaData.getColumnType(2)).thenReturn(Types.VARCHAR);
        when(rsMetaData.getColumnClassName(1)).thenReturn("java.lang.Long");
        when(rsMetaData.getColumnClassName(2)).thenReturn("java.lang.String");

        final String result = JdbcCodeGenerationUtil.generateEntityClass(conn, "orders");

        assertNotNull(result);
        // @Id annotation must be emitted on the id field.
        assertTrue(result.contains("@Id"), "Expected @Id annotation in: " + result);
        // The matching import statement must also be present so the generated source compiles.
        assertTrue(result.contains("import com.landawn.abacus.annotation.Id;"), "Expected '@Id' import in generated class: " + result);
    }

    @Test
    public void testGenerateEntityClass_EscapesColumnNameWithEmbeddedQuote() throws SQLException {
        final Connection conn = Mockito.mock(Connection.class);
        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData rsMd = Mockito.mock(ResultSetMetaData.class);
        final DatabaseMetaData md = Mockito.mock(DatabaseMetaData.class);
        final Statement jdbcStmt = Mockito.mock(Statement.class);
        final ResultSet pkRs = Mockito.mock(ResultSet.class);

        when(conn.getMetaData()).thenReturn(md);
        when(md.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(md.getIdentifierQuoteString()).thenReturn("\"");
        when(md.getDatabaseProductVersion()).thenReturn("15");
        when(conn.prepareStatement(ArgumentMatchers.anyString())).thenReturn(stmt);
        when(stmt.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsMd);
        when(rs.getStatement()).thenReturn(jdbcStmt);
        when(jdbcStmt.getConnection()).thenReturn(conn);
        when(md.getPrimaryKeys(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyString())).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(false);
        when(rsMd.getColumnCount()).thenReturn(1);
        // Column name with an embedded double-quote — pathological but legal in PostgreSQL/Oracle.
        when(rsMd.getColumnLabel(1)).thenReturn("my\"col");
        when(rsMd.getColumnName(1)).thenReturn("my\"col");
        when(rsMd.getColumnType(1)).thenReturn(Types.VARCHAR);
        when(rsMd.getColumnClassName(1)).thenReturn("java.lang.String");

        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .fieldNameConverter((table, column) -> "myCol")
                .build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "weird_tbl", "SELECT * FROM weird_tbl WHERE 1 > 2", config);
        assertNotNull(result);
        // The raw column-name quote must be escaped; pre-fix the annotation broke compilation.
        assertTrue(result.contains("@Column(name = \"my\\\"col\")"), "Expected escaped @Column annotation, got:\n" + result);
        // The unescaped form (broken Java) must NOT appear.
        assertFalse(result.contains("@Column(name = \"my\"col\")"), "Unescaped column name leaked into generated source");
    }

    // Regression: generated .java files used to be written with IOUtil's platform-default charset
    // (Cp1252 on Windows). Non-ASCII identifiers / comments became mojibake when the file was
    // later compiled by javac with -encoding UTF-8 (Maven/Gradle default). Fix forces UTF-8.
    @Test
    public void testGenerateEntityClass_WritesGeneratedFileAsUtf8() throws Exception {
        // Non-ASCII characters in column name to force a non-ASCII byte in the generated source.
        final Connection conn = Mockito.mock(Connection.class);
        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData rsMd = Mockito.mock(ResultSetMetaData.class);
        final DatabaseMetaData md = Mockito.mock(DatabaseMetaData.class);
        final Statement jdbcStmt = Mockito.mock(Statement.class);
        final ResultSet pkRs = Mockito.mock(ResultSet.class);

        when(conn.getMetaData()).thenReturn(md);
        when(md.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(md.getIdentifierQuoteString()).thenReturn("\"");
        when(md.getDatabaseProductVersion()).thenReturn("15");
        when(conn.prepareStatement(ArgumentMatchers.anyString())).thenReturn(stmt);
        when(stmt.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsMd);
        when(rs.getStatement()).thenReturn(jdbcStmt);
        when(jdbcStmt.getConnection()).thenReturn(conn);
        when(md.getPrimaryKeys(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyString())).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(false);
        when(rsMd.getColumnCount()).thenReturn(1);
        // German umlaut and Japanese characters: 2 bytes in UTF-8, single byte in Cp1252-or-broken.
        final String exoticColumn = "größe漢字";
        when(rsMd.getColumnLabel(1)).thenReturn(exoticColumn);
        when(rsMd.getColumnName(1)).thenReturn(exoticColumn);
        when(rsMd.getColumnType(1)).thenReturn(Types.VARCHAR);
        when(rsMd.getColumnClassName(1)).thenReturn("java.lang.String");

        final Path tempDir = Files.createTempDirectory("jdbcCodeGenCharset");
        try {
            final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                    .srcDir(tempDir.toString())
                    .className("Exotic")
                    .packageName("p")
                    .build();
            JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "weird_tbl", "SELECT * FROM weird_tbl WHERE 1 > 2", config);

            final File expectedFile = new File(tempDir.toFile(), "p/Exotic.java");
            assertTrue(expectedFile.exists());
            // Read the file as UTF-8 bytes and confirm the non-ASCII column name round-trips
            // exactly. Pre-fix, Cp1252 encoding would have replaced 漢字 with `??`.
            final String onDisk = new String(Files.readAllBytes(expectedFile.toPath()), java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(onDisk.contains(exoticColumn), "Expected UTF-8 round-trip of exotic column name; on-disk content:\n" + onDisk);
        } finally {
            deleteRecursively(tempDir.toFile());
        }
    }

    // Regression: PK auto-detection used to pass `entityName` verbatim to getPrimaryKeys, so a
    // qualified name like "myschema.users" was queried as a literal table named "myschema.users"
    // (drivers never match); @Id annotations were silently missing. Fix splits the qualified
    // identifier into catalog/schema/table.
    @Test
    public void testGenerateEntityClass_QualifiedTableName_SplitsCatalogSchemaTableForPkLookup() throws SQLException {
        final Connection conn = Mockito.mock(Connection.class);
        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData rsMd = Mockito.mock(ResultSetMetaData.class);
        final DatabaseMetaData md = Mockito.mock(DatabaseMetaData.class);
        final Statement jdbcStmt = Mockito.mock(Statement.class);
        final ResultSet pkRs = Mockito.mock(ResultSet.class);

        when(conn.getMetaData()).thenReturn(md);
        when(md.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(md.getIdentifierQuoteString()).thenReturn("\"");
        when(md.getDatabaseProductVersion()).thenReturn("15");
        when(conn.prepareStatement(ArgumentMatchers.anyString())).thenReturn(stmt);
        when(stmt.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsMd);
        when(rs.getStatement()).thenReturn(jdbcStmt);
        when(jdbcStmt.getConnection()).thenReturn(conn);
        // Fix routes the call to (null, "myschema", "users") rather than (null, null, "myschema.users").
        when(md.getPrimaryKeys(null, "myschema", "users")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(true, false);
        when(pkRs.getString("COLUMN_NAME")).thenReturn("id");

        when(rsMd.getColumnCount()).thenReturn(2);
        when(rsMd.getColumnLabel(1)).thenReturn("id");
        when(rsMd.getColumnName(1)).thenReturn("id");
        when(rsMd.getColumnType(1)).thenReturn(Types.BIGINT);
        when(rsMd.getColumnClassName(1)).thenReturn("java.lang.Long");
        when(rsMd.getColumnLabel(2)).thenReturn("name");
        when(rsMd.getColumnName(2)).thenReturn("name");
        when(rsMd.getColumnType(2)).thenReturn(Types.VARCHAR);
        when(rsMd.getColumnClassName(2)).thenReturn("java.lang.String");

        final String result = JdbcCodeGenerationUtil.generateEntityClass(conn, "myschema.users");
        assertNotNull(result);
        assertTrue(result.contains("public class Users"), "Expected class name to be derived from the unqualified table name; got:\n" + result);
        // The PK column "id" should have produced an @Id annotation, proving the schema-qualified
        // metadata lookup succeeded. Pre-fix, getPrimaryKeys(null, null, "myschema.users") matched
        // nothing and no @Id was emitted.
        assertTrue(result.contains("@Id"), "Expected @Id annotation from schema-qualified PK lookup; got:\n" + result);
        // Verify the call signature exactly.
        Mockito.verify(md).getPrimaryKeys(null, "myschema", "users");
    }

    // BUG FIX: on a catalog-only database (MySQL/MariaDB with the default CATALOG database term) "mydb.users" is
    // database.table and getPrimaryKeys ignores its schema argument. The qualifier used to go into the schema slot, so
    // the lookup searched the connection's current database instead and the @Id was missing (or taken from another
    // table of the same name).
    @Test
    public void testGenerateEntityClass_TwoPartTableNameUsesCatalogSlotOnCatalogOnlyDatabase() throws SQLException {
        final Connection conn = Mockito.mock(Connection.class);
        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData rsMd = Mockito.mock(ResultSetMetaData.class);
        final DatabaseMetaData md = Mockito.mock(DatabaseMetaData.class);
        final Statement jdbcStmt = Mockito.mock(Statement.class);
        final ResultSet pkRs = Mockito.mock(ResultSet.class);
        final ResultSet noPrimaryKeys = Mockito.mock(ResultSet.class);

        when(conn.getMetaData()).thenReturn(md);
        when(conn.getCatalog()).thenReturn("currentdb");
        when(md.getDatabaseProductName()).thenReturn("MySQL");
        when(md.getIdentifierQuoteString()).thenReturn("`");
        when(md.getDatabaseProductVersion()).thenReturn("8.0");
        when(md.supportsSchemasInTableDefinitions()).thenReturn(false);
        when(md.supportsCatalogsInTableDefinitions()).thenReturn(true);
        when(conn.prepareStatement(ArgumentMatchers.anyString())).thenReturn(stmt);
        when(stmt.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsMd);
        when(rs.getStatement()).thenReturn(jdbcStmt);
        when(jdbcStmt.getConnection()).thenReturn(conn);
        when(md.getPrimaryKeys(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyString())).thenReturn(noPrimaryKeys);
        when(md.getPrimaryKeys("mydb", null, "users")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(true, false);
        when(pkRs.getString("COLUMN_NAME")).thenReturn("id");

        when(rsMd.getColumnCount()).thenReturn(2);
        when(rsMd.getColumnLabel(1)).thenReturn("id");
        when(rsMd.getColumnClassName(1)).thenReturn("java.lang.Long");
        when(rsMd.getColumnLabel(2)).thenReturn("name");
        when(rsMd.getColumnClassName(2)).thenReturn("java.lang.String");

        final String result = JdbcCodeGenerationUtil.generateEntityClass(conn, "mydb.users");

        assertTrue(result.contains("@Id"), () -> "Expected @Id from the database-qualified PK lookup; got:\n" + result);
        Mockito.verify(md).getPrimaryKeys("mydb", null, "users");
    }

    // Guard: a database that supports schemas in table definitions (MySQL with databaseTerm=SCHEMA, or SQL Server/H2
    // which support both) keeps the two-part qualifier in the schema slot.
    @Test
    public void testGenerateEntityClass_TwoPartTableNameUsesSchemaSlotWhenSchemasSupported() throws SQLException {
        for (final boolean catalogsSupported : new boolean[] { false, true }) {
            final Connection conn = Mockito.mock(Connection.class);
            final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
            final ResultSet rs = Mockito.mock(ResultSet.class);
            final ResultSetMetaData rsMd = Mockito.mock(ResultSetMetaData.class);
            final DatabaseMetaData md = Mockito.mock(DatabaseMetaData.class);
            final Statement jdbcStmt = Mockito.mock(Statement.class);
            final ResultSet pkRs = Mockito.mock(ResultSet.class);
            final ResultSet noPrimaryKeys = Mockito.mock(ResultSet.class);

            when(conn.getMetaData()).thenReturn(md);
            when(conn.getCatalog()).thenReturn("currentdb");
            when(md.getDatabaseProductName()).thenReturn("MySQL");
            when(md.getIdentifierQuoteString()).thenReturn("`");
            when(md.getDatabaseProductVersion()).thenReturn("8.0");
            when(md.supportsSchemasInTableDefinitions()).thenReturn(true);
            when(md.supportsCatalogsInTableDefinitions()).thenReturn(catalogsSupported);
            when(conn.prepareStatement(ArgumentMatchers.anyString())).thenReturn(stmt);
            when(stmt.executeQuery()).thenReturn(rs);
            when(rs.getMetaData()).thenReturn(rsMd);
            when(rs.getStatement()).thenReturn(jdbcStmt);
            when(jdbcStmt.getConnection()).thenReturn(conn);
            when(md.getPrimaryKeys(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyString())).thenReturn(noPrimaryKeys);
            when(md.getPrimaryKeys("currentdb", "mydb", "users")).thenReturn(pkRs);
            when(pkRs.next()).thenReturn(true, false);
            when(pkRs.getString("COLUMN_NAME")).thenReturn("id");

            when(rsMd.getColumnCount()).thenReturn(2);
            when(rsMd.getColumnLabel(1)).thenReturn("id");
            when(rsMd.getColumnClassName(1)).thenReturn("java.lang.Long");
            when(rsMd.getColumnLabel(2)).thenReturn("name");
            when(rsMd.getColumnClassName(2)).thenReturn("java.lang.String");

            final String result = JdbcCodeGenerationUtil.generateEntityClass(conn, "mydb.users");

            assertTrue(result.contains("@Id"), () -> "catalogsSupported=" + catalogsSupported + ", got:\n" + result);
            Mockito.verify(md).getPrimaryKeys("currentdb", "mydb", "users");
        }
    }

    // A three-part qualified name (catalog.schema.table) routes all three slots to getPrimaryKeys
    // (JdbcCodeGenerationUtil L529-533, the parts.length >= 3 branch). The existing fixture only
    // covered the two-part schema.table case.
    @Test
    public void testGenerateEntityClass_QualifiedTableName_CatalogSchemaTable() throws SQLException {
        final Connection conn = Mockito.mock(Connection.class);
        final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData rsMd = Mockito.mock(ResultSetMetaData.class);
        final DatabaseMetaData md = Mockito.mock(DatabaseMetaData.class);
        final Statement jdbcStmt = Mockito.mock(Statement.class);
        final ResultSet pkRs = Mockito.mock(ResultSet.class);

        when(conn.getMetaData()).thenReturn(md);
        when(md.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(md.getIdentifierQuoteString()).thenReturn("\"");
        when(md.getDatabaseProductVersion()).thenReturn("15");
        when(conn.prepareStatement(ArgumentMatchers.anyString())).thenReturn(stmt);
        when(stmt.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsMd);
        when(rs.getStatement()).thenReturn(jdbcStmt);
        when(jdbcStmt.getConnection()).thenReturn(conn);
        // catalog.schema.table -> getPrimaryKeys("mycatalog", "myschema", "users").
        when(md.getPrimaryKeys("mycatalog", "myschema", "users")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(true, false);
        when(pkRs.getString("COLUMN_NAME")).thenReturn("id");

        when(rsMd.getColumnCount()).thenReturn(2);
        when(rsMd.getColumnLabel(1)).thenReturn("id");
        when(rsMd.getColumnName(1)).thenReturn("id");
        when(rsMd.getColumnType(1)).thenReturn(Types.BIGINT);
        when(rsMd.getColumnClassName(1)).thenReturn("java.lang.Long");
        when(rsMd.getColumnLabel(2)).thenReturn("name");
        when(rsMd.getColumnName(2)).thenReturn("name");
        when(rsMd.getColumnType(2)).thenReturn(Types.VARCHAR);
        when(rsMd.getColumnClassName(2)).thenReturn("java.lang.String");

        final String result = JdbcCodeGenerationUtil.generateEntityClass(conn, "mycatalog.myschema.users");
        assertNotNull(result);
        assertTrue(result.contains("public class Users"), "Expected class name to be derived from the unqualified table name; got:\n" + result);
        assertTrue(result.contains("@Id"), "Expected @Id annotation from catalog/schema-qualified PK lookup; got:\n" + result);
        Mockito.verify(md).getPrimaryKeys("mycatalog", "myschema", "users");
    }

    // ----------------------------------------------------------------------------------------------------
    // Additional coverage for previously-uncovered lines in JdbcCodeGenerationUtil.
    // ----------------------------------------------------------------------------------------------------

    // additionalClassBodySource with a multi-variable declaration ("int a, b") must include every
    // declared instance field in the generated copy method.
    @Test
    public void testGenerateEntityClass_AdditionalFieldMultiVariableDeclaration() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .generateCopyMethod(true)
                .className("OrderHistory")
                .additionalClassBodySource("    private int a, b;")
                .build();

        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);

        assertTrue(result.contains("private int a, b;"), result);
        assertTrue(result.contains("copy.a = this.a;"), result);
        assertTrue(result.contains("copy.b = this.b;"), result);
    }

    @Test
    public void testGenerateEntityClass_InitializedAdditionalFieldMultiVariableDeclaration() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .generateCopyMethod(true)
                .className("OrderHistory")
                .additionalClassBodySource("    private int low = Math.min(1, 2), high = Math.max(3, 4);")
                .build();

        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);

        assertTrue(result.contains("private int low = Math.min(1, 2), high = Math.max(3, 4);"), result);
        assertTrue(result.contains("copy.low = this.low;"), result);
        assertTrue(result.contains("copy.high = this.high;"), result);
    }

    @Test
    public void testGenerateEntityClass_AdditionalFieldInitializerContainingSemicolon() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .generateCopyMethod(true)
                .className("OrderHistory")
                .additionalClassBodySource("    private String first = \"a;b\", second = \"c\";")
                .build();

        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);

        assertTrue(result.contains("copy.first = this.first;"), result);
        assertTrue(result.contains("copy.second = this.second;"), result);
    }

    @Test
    public void testGenerateEntityClass_MultipleAdditionalFieldDeclarationsOnOneLine() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .generateCopyMethod(true)
                .className("OrderHistory")
                .additionalClassBodySource("    private int first; private int second;")
                .build();

        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);

        assertTrue(result.contains("copy.first = this.first;"), result);
        assertTrue(result.contains("copy.second = this.second;"), result);
    }

    @ParameterizedTest
    @ValueSource(strings = { "true", "\">::\".isEmpty()", "'>' == 0", "Integer.MAX_VALUE > .5" })
    void relationalInitializerDoesNotHideFollowingField(final String secondInitializer) throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .generateCopyMethod(true)
                .className("OrderHistory")
                .additionalClassBodySource("    private boolean first = Integer.MIN_VALUE < 2, second = " + secondInitializer + ";")
                .build();

        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);

        assertTrue(result.contains("copy.first = this.first;"), result);
        assertTrue(result.contains("copy.second = this.second;"), result);
    }

    @Test
    void parameterizedEnclosingTypeInMethodReferenceKeepsAllDeclarators() {
        final String body = "public static class Outer<K, V> { public class Inner { public int size() { return 1; } } }\n"
                + "private java.util.function.ToIntFunction<Outer<String, Long>.Inner> size = Outer<String, Long>.Inner::size, other;";
        final var config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().generateCopyMethod(true).additionalClassBodySource(body).build();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertTrue(code.contains("copy.size = this.size;"), code);
        assertTrue(code.contains("copy.other = this.other;"), code);
    }

    @Test
    public void testGenerateEntityClass_GenericMethodReferencesRemainSingleDeclarators() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .generateCopyMethod(true)
                .className("OrderHistory")
                .additionalClassBodySource(
                        "    private java.util.function.Supplier<java.util.Map<String, Integer>> factory = java.util.HashMap<String, Integer>::new, other = java.util.HashMap<String, Integer>::new;")
                .build();

        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);

        assertTrue(result.contains("copy.factory = this.factory;"), result);
        assertTrue(result.contains("copy.other = this.other;"), result);
    }

    // A one-line type or method declaration followed by a stray ';' (an empty member) is valid source, but it was parsed
    // as a field declaration and rejected with "Cannot parse field declaration".
    @Test
    public void testGenerateEntityClass_AdditionalTypeOrMethodDeclarationWithStraySemicolonIsAccepted() {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateCopyMethod(true)
                .additionalClassBodySource("    public enum Kind { ONLINE, STORE }; private Kind kind;\n    public String label() { return \"x\"; };")
                .build();

        final String code = assertDoesNotThrow(() -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));

        assertTrue(code.contains("copy.kind = this.kind;"), code);
        assertFalse(code.contains("copy.label"), code);
    }

    // entityName that is not a parseable SQL identifier (4-part "a.b.c.d") makes
    // JdbcUtil.splitQualifiedSqlIdentifier throw; the PK-lookup falls back to best-effort
    // (L566: catch (RuntimeException ignore)).
    @Test
    public void testGenerateEntityClass_UnparseableEntityName_FallsBackToBestEffort() throws SQLException {
        setupFullGenerateEntityClassMock();
        final ResultSet pkRs = Mockito.mock(ResultSet.class);
        when(databaseMetaData.getPrimaryKeys(null, null, "a.b.c.d")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(false);

        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("MyEntity").build();

        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "a.b.c.d", "SELECT * FROM order_history WHERE 1 > 2", config);

        assertNotNull(result);
        assertTrue(result.contains("MyEntity"), result);
        // PK lookup used the verbatim entityName as the table after the parse failure fell through.
        Mockito.verify(databaseMetaData).getPrimaryKeys(null, null, "a.b.c.d");
    }

    @Test
    public void testMalformedTableNamesAreRejectedBeforeDatabaseAccess() {
        final DataSource unusedSource = Mockito.mock(DataSource.class);
        final Connection unusedConnection = Mockito.mock(Connection.class);
        for (final String tableName : List.of("schema..users", "\"users")) {
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(unusedSource, tableName));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateSelectSql(unusedSource, tableName));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateInsertSql(unusedSource, tableName));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedInsertSql(unusedSource, tableName));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(unusedConnection, tableName, "id"));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(unusedConnection, tableName, "id"));
        }
        Mockito.verifyNoInteractions(unusedSource, unusedConnection);
    }

    // The DataSource overloads only checked the table-name syntax before ds.getConnection(); a well-formed name that the
    // disabled-quoting policy rejects (explicitly delimited, reserved or non-simple) was rejected only after a connection
    // had been opened, so an unreachable database reported a connection failure instead of the invalid argument.
    @Test
    public void testUnrenderableTableNamesAreRejectedBeforeDataSourceConnection() {
        final DataSource unusedSource = Mockito.mock(DataSource.class);
        for (final String tableName : List.of("\"users\"", "order", "order-history", "app.\"Users\"")) {
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(unusedSource, tableName), tableName);
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(unusedSource, tableName, null), tableName);
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateSelectSql(unusedSource, tableName), tableName);
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateSelectSql(unusedSource, tableName, null, null), tableName);
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateInsertSql(unusedSource, tableName), tableName);
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateInsertSql(unusedSource, tableName, null), tableName);
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedInsertSql(unusedSource, tableName), tableName);
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedInsertSql(unusedSource, tableName, null), tableName);
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(unusedSource, tableName), tableName);
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(unusedSource, tableName, "id"), tableName);
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(unusedSource, tableName, null, List.of("id"), null),
                    tableName);
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(unusedSource, tableName), tableName);
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(unusedSource, tableName, "id"), tableName);
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(unusedSource, tableName, null, List.of("id"), null), tableName);
        }
        Mockito.verifyNoInteractions(unusedSource);
    }

    // The Connection overloads only checked the table-name syntax before validating the other arguments, so with both a
    // table name the disabled-quoting policy rejects and another invalid argument they reported the other argument, while
    // the DataSource overloads reported the table name.
    @Test
    public void testConnectionAndDataSourceOverloadsReportUnrenderableTableNameBeforeOtherInvalidArguments() {
        final DataSource unusedSource = Mockito.mock(DataSource.class);
        final Connection unusedConnection = Mockito.mock(Connection.class);
        final JdbcCodeGenerationUtil.EntityCodeConfig invalidConfig = JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("1Invalid").build();
        final List<String> blankKeys = List.of(" ");

        for (final String tableName : List.of("order", "order-history", "\"users\"")) {
            final String tableNameMessage = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass(unusedSource, tableName, invalidConfig)).getMessage();
            assertFalse(tableNameMessage.contains("1Invalid"), tableNameMessage);

            assertEquals(tableNameMessage,
                    assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(unusedConnection, tableName, invalidConfig))
                            .getMessage());
            assertEquals(tableNameMessage,
                    assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(unusedSource, tableName, " ")).getMessage());
            assertEquals(tableNameMessage,
                    assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(unusedConnection, tableName, " "))
                            .getMessage());
            assertEquals(tableNameMessage, assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateUpdateSql(unusedConnection, tableName, null, blankKeys, null)).getMessage());
            assertEquals(tableNameMessage,
                    assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(unusedConnection, tableName, " "))
                            .getMessage());
            assertEquals(tableNameMessage, assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(unusedConnection, tableName, null, blankKeys, null)).getMessage());
        }

        // A renderable table name still lets the other invalid argument be reported.
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(unusedConnection, "users", invalidConfig))
                .getMessage()
                .contains("1Invalid"));
        Mockito.verifyNoInteractions(unusedSource, unusedConnection);
    }

    @Test
    public void testInvalidTableIsRejectedBeforeConnectionMetadata() {
        final Connection unusedConnection = Mockito.mock(Connection.class);
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(unusedConnection, " "));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateSelectSql(unusedConnection, " "));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateInsertSql(unusedConnection, " "));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedInsertSql(unusedConnection, " "));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(unusedConnection, " "));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(unusedConnection, " "));
        Mockito.verifyNoInteractions(unusedConnection);
    }

    @Test
    public void testNullDataSourceOrConnectionIsRejectedBeforeAnyDatabaseAccess() {
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass((DataSource) null, "users"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass((Connection) null, "users"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery((DataSource) null, "users", "SELECT 1"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery((Connection) null, "users", "SELECT 1"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateSelectSql((DataSource) null, "users"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateSelectSql((Connection) null, "users"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateInsertSql((DataSource) null, "users"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateInsertSql((Connection) null, "users"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedInsertSql((DataSource) null, "users"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedInsertSql((Connection) null, "users"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql((DataSource) null, "users"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql((Connection) null, "users"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql((DataSource) null, "users"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql((Connection) null, "users"));
    }

    @Test
    public void testGenerateEntityClass_RejectsInvalidGeneratedFieldName() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("class");

        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", null));

        assertTrue(ex.getMessage().contains("field name 'class'"), ex.getMessage());
    }

    @Test
    public void testGenerateEntityClass_RejectsInvalidConfiguredClassName() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("123Entity").build();

        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config));
    }

    // var/yield/record/sealed/permits are valid identifiers but not type identifiers: "public class record {"
    // does not compile, so the class name must be rejected like any other invalid name.
    @Test
    public void testGenerateEntityClass_RejectsRestrictedIdentifierAsClassName() throws SQLException {
        setupFullGenerateEntityClassMock();

        for (final String className : List.of("record", "var", "yield", "sealed", "permits")) {
            final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().className(className).build();

            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config),
                    className);
        }
    }

    // A top-level class can't share its simple name with a single-type import (JLS 7.5.1): a table named "data"
    // derives class "Data", so Lombok's @Data is emitted fully qualified instead of imported (see
    // JdbcCodeGenerationUtilLombokNamedClassTest); a requested "import lombok.Data;" still collides.
    @Test
    public void testGenerateEntityClass_RejectsClassNameCollidingWithImport() throws SQLException {
        setupFullGenerateEntityClassMock();
        final ResultSet pkRs = Mockito.mock(ResultSet.class);
        when(databaseMetaData.getPrimaryKeys(null, null, "data")).thenReturn(pkRs);

        final String data = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "data", "SELECT * FROM order_history WHERE 1 > 2", null);
        assertTrue(data.contains("@lombok.Data\n") && !data.contains("import lombok.Data;"), data);

        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "data", "SELECT * FROM order_history WHERE 1 > 2",
                        JdbcCodeGenerationUtil.EntityCodeConfig.builder().classNamesToImport(List.of("lombok.Data")).build()));
        assertTrue(ex.getMessage().contains("lombok.Data"), ex.getMessage());

        // A class named like the always-used column annotation can't import it: the annotation is emitted fully qualified
        // instead. The nested property-name interface still collides (JLS 8.1).
        final String column = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2",
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("Column").build());
        assertTrue(column.contains("public class Column {") && column.contains("    @com.landawn.abacus.annotation.Column(name = \"id\")"), column);
        assertTrue(!column.contains("import com.landawn.abacus.annotation.Column;"), column);
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2",
                        JdbcCodeGenerationUtil.EntityCodeConfig.builder().className(JdbcCodeGenerationUtil.X).generatePropNameTable(true).build()));

        // An import pruned as unused doesn't collide: no @Id field is generated here, so class "Id" is fine.
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2",
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("Id").build());
        assertTrue(result.contains("public class Id {"), result);
    }

    @ParameterizedTest
    @ValueSource(strings = { "java.util./* legacy */Date", "java.util." + (char) 92 + "u0044ate" })
    void importChecksUseJavaTokensAndKeepTheFirstSpelling(final String dateImport) {
        final var config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .classNamesToImport(List.of(dateImport, "java.util.Date", "jakarta.persistence./* other family */Column"))
                .build();

        final String source = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertEquals(List.of("import " + dateImport + ";"), source.lines().filter(line -> line.startsWith("import java.util.")).toList());
        assertTrue(source.contains("import com.landawn.abacus.annotation.Column;"), source);
        assertFalse(source.contains("jakarta.persistence"), source);

        config.setClassName("Date").setClassNamesToImport(List.of(dateImport));
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
        assertTrue(failure.getMessage().contains("collides with the imported type 'java.util.Date'"), failure.getMessage());
    }

    @Test
    void onlyAStaticallyImportedTypeConflictsWithTheEntityName() {
        final var config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("Entry")
                .classNamesToImport(List.of("static java.util.Map.Entry"))
                .build();
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
        assertTrue(failure.getMessage().contains("static java.util.Map.Entry"), failure.getMessage());

        config.setClassName("entry").setClassNamesToImport(List.of("static java.util.Map.entry"));
        final String source = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertTrue(source.contains("import static java.util.Map.entry;"), source);
        assertTrue(source.contains("public class entry {"), source);
    }

    public static final class SharedNames {
        public static final int KEY = 1;

        static final class KEY {
        }
    }

    @Test
    void staticImportOfAFieldCanShareTheNameOfAnInaccessibleType() {
        final String target = "static " + SharedNames.class.getCanonicalName() + ".KEY";
        final var config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("KEY").classNamesToImport(List.of(target)).build();
        final String source = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertTrue(source.contains("import " + target + ";"), source);

        config.setPackageName(SharedNames.class.getPackageName());
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
    }

    // A java.lang field type is emitted by its simple name, so a class of the same name (derived from a table named "object"
    // or "string") shadowed it: the fields silently took the entity type, and the property-name constants did not compile.
    @Test
    public void testGenerateEntityClass_RejectsClassNameShadowingReferencedJavaLangType() {
        // The default mock reports no column class names, so every generated field is an Object.
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("object", resultSet, null));
        assertTrue(ex.getMessage().contains("java.lang.Object"), ex.getMessage());

        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("string", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().generatePropNameTable(true).build()));
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                                .className("Integer")
                                .customFieldMappings(List.of(new FieldMapping("id", null, Integer.class)))
                                .build()));

        // A java.lang name the generated source doesn't refer to by its simple name is not shadowed.
        assertTrue(
                JdbcCodeGenerationUtil
                        .generateEntityClass("order_history", resultSet,
                                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                                        .className("Integer")
                                        .customFieldMappings(List.of(new FieldMapping("id", null, java.math.BigInteger.class)))
                                        .build())
                        .contains("public class Integer {"));

        // A type argument refers to the name as well; a qualified name doesn't (this last case passed before the fix too).
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                                .className("String")
                                .fieldTypeConverter((entity, field, column, type) -> "java.util.List<String>")
                                .build()));
        final String qualified = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .className("String")
                        .fieldTypeConverter((entity, field, column, type) -> "java.util.List<java.lang.String>")
                        .build());
        assertTrue(qualified.contains("    private java.util.List<java.lang.String> status;"), qualified);
    }

    @Test
    public void testGenerateEntityClass_RejectsInvalidConfiguredPackageName() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().packageName("com.example.bad-package").build();

        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config));
    }

    @Test
    public void testGenerateEntityClass_RejectsSpecialTableNameBeforeMetadataQuery() throws SQLException {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass(connection, "order-history"));

        assertTrue(failure.getMessage().contains("quoting is disabled"), failure.getMessage());
        Mockito.verify(connection, Mockito.never()).prepareStatement(ArgumentMatchers.anyString());
        Mockito.verify(databaseMetaData, Mockito.never()).getIdentifierQuoteString();
    }

    // A configured annotation must be structurally usable at the generated location. Silently
    // falling back to Abacus @Table made the configuration appear to work while ignoring it.
    @Test
    public void testGenerateEntityClass_RejectsIncompatibleCustomAnnotationClass() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .tableAnnotationClass(org.junit.jupiter.api.Test.class)
                .build();

        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config));
    }

    @Test
    public void testGenerateEntityClass_RejectsInaccessibleCustomAnnotationClass() throws SQLException {
        setupFullGenerateEntityClassMock();
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .tableAnnotationClass(PrivateTable.class)
                .build();

        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config));
    }

    // empty columnClassName — falls back to Object.class — L839
    @Test
    public void testGenerateEntityClass_WithEmptyColumnClassName() throws SQLException {
        final Statement stmt = Mockito.mock(Statement.class);
        final ResultSet pkRs = Mockito.mock(ResultSet.class);
        when(resultSet.getStatement()).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(connection);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(false);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("payload");
        when(resultSetMetaData.getColumnType(1)).thenReturn(Types.OTHER);
        when(resultSetMetaData.getColumnClassName(1)).thenReturn(""); // empty → Object.class fallback
        when(resultSetMetaData.getColumnName(2)).thenReturn("created_at");
        when(resultSetMetaData.getColumnType(2)).thenReturn(Types.TIMESTAMP);
        when(resultSetMetaData.getColumnClassName(2)).thenReturn("java.sql.Timestamp");
        when(resultSetMetaData.getColumnName(3)).thenReturn("status");
        when(resultSetMetaData.getColumnType(3)).thenReturn(Types.VARCHAR);
        when(resultSetMetaData.getColumnClassName(3)).thenReturn("java.lang.String");

        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", null);
        assertNotNull(result);
        assertTrue(result.contains("Object payload"));
    }

    @Test
    public void testGenerateEntityClassRejectsColumnsThatMapToDuplicateFieldNames() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        final ResultSetMetaData metadata = Mockito.mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);
        when(metadata.getColumnName(1)).thenReturn("user_id");
        when(metadata.getColumnName(2)).thenReturn("userId");
        when(metadata.getColumnClassName(1)).thenReturn(String.class.getName());
        when(metadata.getColumnClassName(2)).thenReturn(String.class.getName());
        when(metadata.getColumnType(1)).thenReturn(Types.VARCHAR);
        when(metadata.getColumnType(2)).thenReturn(Types.VARCHAR);

        final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("TestEntity", rs, null));

        assertTrue(thrown.getMessage().contains("user_id"));
        assertTrue(thrown.getMessage().contains("userId"));
    }

    // Only a declaration with a parameter list or body (before any initializer) is skipped as a non-field: a malformed field
    // declaration is still rejected with the parse error, as before. Bodiless methods and annotation elements (here of nested
    // types) are skipped, and source in a block comment or text block is not parsed at all (before, it was parsed: "private
    // int;" failed and Deque got imported).
    @Test
    public void testGenerateEntityClass_MalformedAdditionalFieldDeclarationIsStillRejected() {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("OrderHistory").build();

        for (final String malformed : List.of("    private int;", "    private int a, int b;", "    private int = 1;", "    private int = foo();")) {
            config.setAdditionalClassBodySource(malformed);

            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config), malformed);
            assertTrue(ex.getMessage().contains("Cannot parse field declaration"), ex.getMessage());
        }

        config.setAdditionalClassBodySource(String.join("\n", //
                "    public interface Visitor {", //
                "        public void visit(String value);", //
                "    }", //
                "    public @interface Marker {", //
                "        public String value() default \"\";", //
                "        public int order() default 1;", //
                "    }", //
                "    /*", //
                "    private int;", //
                "    private Deque<String> legacy;", //
                "    */", //
                "    private static final String SQL = \"\"\"", //
                "        public select;", //
                "        \"\"\";"));

        final String code = assertDoesNotThrow(() -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));

        assertFalse(code.contains("import java.util.Deque;"), code);
    }

    // Block comments in an additional field declaration were parsed as code: one after the variable name was rejected as a
    // malformed declaration ("Cannot parse field declaration"), one before "final" gave the final field a copy() assignment
    // (uncompilable), a ',' inside one split off a declarator that copy() assigned although no such field exists, and a
    // declaration after one was not recognized. Comment markers inside literals are not comments.
    @Test
    public void testGenerateEntityClass_BlockCommentsInAdditionalFieldDeclarationsAreIgnored() {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateCopyMethod(true)
                .build();

        config.setAdditionalClassBodySource("    private int count /* items */;");
        String code = assertDoesNotThrow(() -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
        assertTrue(code.contains("copy.count = this.count;"), code);

        config.setAdditionalClassBodySource("    private /* constant */ final String label = \"/* kept */ // kept\";");
        code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertFalse(code.contains("copy.label"), code);
        assertTrue(code.contains("\"/* kept */ // kept\""), code);

        config.setAdditionalClassBodySource("    private int width = 1 /*, ghost = 2 */, height = 3;");
        code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertTrue(code.contains("copy.width = this.width;"), code);
        assertTrue(code.contains("copy.height = this.height;"), code);
        assertFalse(code.contains("copy.ghost"), code);

        config.setAdditionalClassBodySource("    private int first; /* note */ private List<String> tags; private String url = \"http://x/*y\";");
        code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertTrue(code.contains("copy.first = this.first;"), code);
        assertTrue(code.contains("copy.tags = this.tags;"), code);
        assertTrue(code.contains("import java.util.List;"), code);
        assertTrue(code.contains("copy.url = this.url;"), code);

        // Adjacent tokens stay apart once the comment is removed ("private inta;" is malformed).
        config.setAdditionalClassBodySource("    private int/*x*/a;");
        code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertTrue(code.contains("copy.a = this.a;"), code);

        // A javadoc comment on the declaration's line.
        config.setAdditionalClassBodySource("    /** doc */ private Set<String> s;");
        code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertTrue(code.contains("copy.s = this.s;"), code);
        assertTrue(code.contains("import java.util.Set;"), code);

        // Char literals hold no comment marker or brace: '{' does not open a body (which would keep the next field out of
        // copy()), and '/' is kept.
        config.setAdditionalClassBodySource("    private char open = '{', slash = '/';\n    private List<String> tags; // note");
        code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertTrue(code.contains("'{'") && code.contains("'/'"), code);
        assertTrue(code.contains("copy.open = this.open;"), code);
        assertTrue(code.contains("copy.slash = this.slash;"), code);
        assertTrue(code.contains("copy.tags = this.tags;"), code);

        // Still a malformed declaration once the comment is ignored.
        config.setAdditionalClassBodySource("    private int /* count */;");
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
        assertTrue(ex.getMessage().contains("Cannot parse field declaration"), ex.getMessage());
    }

    // A line that began inside a block comment was dropped entirely, also the code after the comment's end: the declaration
    // there was not recognized (no java.util import, so the generated source did not compile; no copy() assignment). A
    // declaration line that opens a block comment at its end is still recognized, and the comment's content is not.
    @Test
    public void testGenerateEntityClass_CodeAfterMultiLineBlockCommentIsRecognized() {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateCopyMethod(true)
                .build();

        config.setAdditionalClassBodySource("/* header\n */ private List<String> tags;");
        String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertTrue(code.contains("import java.util.List;"), code);
        assertTrue(code.contains("copy.tags = this.tags;"), code);

        config.setAdditionalClassBodySource(String.join("\r\n", //
                "    private List<String> a; /* starts", //
                "    private Deque<String> ghost;", //
                "    */ private Set<String> b; /* another", //
                "    */", //
                "    public static class Inner {", //
                "        /* nested", //
                "        */ private Map<String, String> inner;", //
                "    }"));
        code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertTrue(code.contains("copy.a = this.a;"), code);
        assertTrue(code.contains("copy.b = this.b;"), code);
        assertTrue(code.contains("import java.util.List;"), code);
        assertTrue(code.contains("import java.util.Set;"), code);
        assertFalse(code.contains("import java.util.Deque;"), code);
        assertFalse(code.contains("copy.ghost"), code);
        // A field of a nested type gets its import, but no copy() assignment.
        assertTrue(code.contains("import java.util.Map;"), code);
        assertFalse(code.contains("copy.inner"), code);
    }

    // Test generateEntityClass DataSource wraps SQL exceptions for entity overload
    @Test
    public void testGenerateEntityClass_DataSource_WrapsSQLException() throws SQLException {
        DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenThrow(new SQLException("connection failed"));
        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(dataSource, "order_history"));
    }

    // generateEntityClass(DataSource, entityName, query, config) wraps SQLException from getConnection (L291-292)
    @Test
    public void testGenerateEntityClass_DataSourceEntityNameQueryConfig_WrapsSQLException() throws SQLException {
        final DataSource dataSource = Mockito.mock(DataSource.class);
        when(dataSource.getConnection()).thenThrow(new SQLException("connection failed"));

        assertThrows(UncheckedSQLException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(dataSource, "MyEntity", "SELECT * FROM t WHERE 1=2", null));
    }

    // generateEntityClass(Connection, entityName, query, config) wraps SQLException from prepareStatement (L385-386)
    @Test
    public void testGenerateEntityClass_ConnectionEntityNameQueryConfig_WrapsSQLException() throws SQLException {
        final Connection conn = Mockito.mock(Connection.class);
        when(conn.prepareStatement(ArgumentMatchers.anyString())).thenThrow(new SQLException("prepare failed"));

        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(conn, "MyEntity", "SELECT * FROM t WHERE 1=2", null));
    }

    // Exercise catch blocks at lines 818–820 (SQLException → UncheckedSQLException)
    @Test
    public void testGenerateEntityClass_ResultSetMetaData_WrapsSQLException() throws SQLException {
        final ResultSet rs = Mockito.mock(ResultSet.class);
        when(rs.getMetaData()).thenThrow(new SQLException("metadata failed"));

        assertThrows(UncheckedSQLException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("TestEntity", rs, null));
    }

    // A destination .java path occupied by a directory: see JdbcCodeGenerationSrcDirWriteTest.

    // srcDir set but the on-disk write fails (destination .java pre-created read-only) -> the
    // IOException is wrapped as UncheckedIOException (L1019-1021).
    @Test
    public void testGenerateEntityClass_SrcDirWriteFails_ThrowsUncheckedIOException() throws Exception {
        setupFullGenerateEntityClassMock();
        final Path tempDir = Files.createTempDirectory("jdbcCodeGenIoFail");
        try {
            // Pre-create the destination .java file read-only so opening it for writing fails. Unlike a
            // directory sitting at that path (which IOUtil reports as IllegalArgumentException), this
            // keeps the failure a genuine IOException.
            final Path pkgDir = Files.createDirectories(tempDir.resolve("pkg"));
            final File blocked = pkgDir.resolve("OrderHistory.java").toFile();
            assertTrue(blocked.createNewFile());
            assertTrue(blocked.setReadOnly());
            // A privileged user (root) is not bound by the read-only flag; there is nothing to assert then.
            assumeTrue(!blocked.canWrite(), "the filesystem does not enforce the read-only flag for this user");

            final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                    .srcDir(tempDir.toString())
                    .packageName("pkg")
                    .className("OrderHistory")
                    .build();

            final UncheckedIOException ex = assertThrows(UncheckedIOException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config));
            assertInstanceOf(IOException.class, ex.getCause());
        } finally {
            deleteRecursively(tempDir.toFile());
        }
    }

    @Test
    public void testInvalidKeyColumnsAreRejectedBeforeDatabaseAccess() {
        final DataSource unusedSource = Mockito.mock(DataSource.class);
        final Connection unusedConnection = Mockito.mock(Connection.class);
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(unusedSource, "users", " "));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(unusedSource, "users", " "));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(unusedConnection, "users", " "));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(unusedConnection, "users", " "));
        // A blank element of the keyColumnNames collection is reported under that parameter, not as 'keyColumnName'.
        for (final IllegalArgumentException e : List.of(
                assertThrows(IllegalArgumentException.class,
                        () -> JdbcCodeGenerationUtil.generateUpdateSql(unusedSource, "users", null, Arrays.asList("id", null), null)),
                assertThrows(IllegalArgumentException.class,
                        () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(unusedSource, "users", null, List.of("id", " "), null)),
                assertThrows(IllegalArgumentException.class,
                        () -> JdbcCodeGenerationUtil.generateUpdateSql(unusedConnection, "users", null, List.of("id", " "), null)),
                assertThrows(IllegalArgumentException.class,
                        () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(unusedConnection, "users", null, Arrays.asList("id", null), null)))) {
            assertEquals("An element of 'keyColumnNames' cannot be null or empty or blank", e.getMessage());
        }
        Mockito.verifyNoInteractions(unusedSource, unusedConnection);
    }

    @Test
    public void testNullConfigurationEntriesAreRejectedBeforeDatabaseAccess() {
        final DataSource unusedSource = Mockito.mock(DataSource.class);
        final Connection unusedConnection = Mockito.mock(Connection.class);
        final ResultSet unusedResultSet = Mockito.mock(ResultSet.class);
        final List<JdbcCodeGenerationUtil.EntityCodeConfig> configurations = List.of(
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().customFieldMappings(Arrays.asList((FieldMapping) null)).build(),
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().fieldTypeAnnotationArguments(Arrays.asList((Tuple.Tuple2<String, String>) null)).build());

        for (final JdbcCodeGenerationUtil.EntityCodeConfig config : configurations) {
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(unusedSource, "users", config));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(unusedConnection, "users", config));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(unusedSource, "Users", "SELECT 1", config));
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(unusedConnection, "Users", "SELECT 1", config));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("Users", unusedResultSet, config));
        }

        Mockito.verifyNoInteractions(unusedSource, unusedConnection, unusedResultSet);
    }

    // The class/package name, annotation-class, read-only/non-updatable and additional-body checks don't depend on column
    // metadata but ran only after the public overloads had opened a connection and prepared (on the fallback path even
    // executed) the caller's query, which can be expensive, before rejecting the configuration.
    @Test
    public void testInvalidConfigurationIsRejectedBeforeDatabaseAccess() {
        final DataSource unusedSource = Mockito.mock(DataSource.class);
        final Connection unusedConnection = Mockito.mock(Connection.class);
        final List<JdbcCodeGenerationUtil.EntityCodeConfig> configurations = List.of(
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("123Entity").build(),
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("record").build(),
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().packageName("com.example.bad-package").build(),
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().readOnlyFields(List.of("status")).nonUpdatableFields(List.of("status")).build(),
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().tableAnnotationClass(FieldOnlyTable.class).build(),
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().idAnnotationClass(PrivateTable.class).build(),
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().additionalClassBodySource("    private int;").build());

        for (final JdbcCodeGenerationUtil.EntityCodeConfig config : configurations) {
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(unusedSource, "users", config));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass(unusedConnection, "users", config));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(unusedSource, "Users", "SELECT 1", config));
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(unusedConnection, "Users", "SELECT 1", config));
        }

        // Without a configured class name, the default derived from the entity name is checked as well.
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(unusedSource, "1st report", "SELECT 1"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(unusedConnection, "1st report", "SELECT 1"));

        Mockito.verifyNoInteractions(unusedSource, unusedConnection);
    }

    @Test
    public void testNullOptionalConfigurationListsStillMeanNoOverrides() {
        final JdbcCodeGenerationUtil.EntityCodeConfig emptyConfig = JdbcCodeGenerationUtil.EntityCodeConfig.builder().build();
        final JdbcCodeGenerationUtil.EntityCodeConfig nullLists = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .customFieldMappings(null)
                .fieldTypeAnnotationArguments(null)
                .build();

        assertEquals(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, emptyConfig),
                JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, nullLists));
        assertEquals(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, emptyConfig),
                JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, new JdbcCodeGenerationUtil.EntityCodeConfig()));
    }

    @Test
    public void testBlankEntityNameIsRejectedEvenWhenClassNameIsConfigured() {
        // A blank entityName used to reach the generator and emit an empty @Table name instead of failing.
        final Connection unusedConnection = Mockito.mock(Connection.class);
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("Users").build();

        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(unusedConnection, " ", "SELECT * FROM users WHERE 1 > 2", config));
        Mockito.verifyNoInteractions(unusedConnection);
    }

    @Test
    public void testMinAndMaxFunctionsValidateArguments() {
        assertEquals("min(score)", JdbcCodeGenerationUtil.MIN_FUNC.apply(Object.class, int.class, "score"));
        assertEquals("max(score)", JdbcCodeGenerationUtil.MAX_FUNC.apply(Object.class, String.class, "score"));
        assertEquals(null, JdbcCodeGenerationUtil.MIN_FUNC.apply(Object.class, Object.class, "payload"));
        assertEquals(null, JdbcCodeGenerationUtil.MAX_FUNC.apply(Object.class, Object.class, "payload"));

        assertEquals(null, JdbcCodeGenerationUtil.MIN_FUNC.apply(Object.class, null, "score"));
        assertEquals(null, JdbcCodeGenerationUtil.MAX_FUNC.apply(Object.class, null, "score"));
        assertEquals(null, JdbcCodeGenerationUtil.MIN_FUNC.apply(Object.class, Integer.class, " "));
        assertEquals(null, JdbcCodeGenerationUtil.MAX_FUNC.apply(Object.class, Integer.class, ""));
    }

    @Test
    public void testCaseFoldedMetadataMatchesFieldFiltersAndAnnotations() throws SQLException {
        setupFullGenerateEntityClassMock();
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("ID");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("CREATED_AT");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("STATUS");

        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .idFields(List.of("id"))
                .readOnlyFields(List.of("created_at"))
                .excludedFields(List.of("status"))
                .fieldTypeAnnotationArguments(List.of(Tuple.of("created_at", "name = \"Timestamp\"")))
                .build();

        final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(generated.contains("@Id"), generated);
        assertTrue(generated.contains("@ReadOnly"), generated);
        assertTrue(generated.contains("@Type(name = \"Timestamp\")"), generated);
        assertFalse(generated.contains("status") || generated.contains("STATUS"), generated);

        final JdbcCodeGenerationUtil.EntityCodeConfig conflictingConfig = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .readOnlyFields(List.of("CREATED_AT"))
                .nonUpdatableFields(List.of("created_at"))
                .build();
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, conflictingConfig));
    }

    @Test
    public void testStripsMixedUnicodeWhitespaceAndControlCharsFromEntityName() throws SQLException {
        setupFullGenerateEntityClassMock();
        final String[] observedEntityName = new String[1];
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .fieldNameConverter((table, col) -> {
                    observedEntityName[0] = table;
                    return col;
                })
                .build();

        final String generated = JdbcCodeGenerationUtil.generateEntityClass("\u2003\u0001order_history\u0000 ", resultSet, config);

        assertEquals("order_history", observedEntityName[0]);
        assertTrue(generated.contains("order_history"), generated);
    }

    @Test
    public void testRejectsInvalidColumnLabelsSrcDirClassNamesAndLombokCollisions() throws SQLException {
        setupFullGenerateEntityClassMock();

        // Each case checks a message fragment, so it can't pass on an unrelated IllegalArgumentException.
        assertIaeContains("entityName", () -> JdbcCodeGenerationUtil.generateEntityClass(" ", resultSet, null));
        assertIaeContains("rs", () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", null, null));

        final JdbcCodeGenerationUtil.EntityCodeConfig blankSrcDir = JdbcCodeGenerationUtil.EntityCodeConfig.builder().srcDir("   ").build();
        assertIaeContains("config.srcDir must not be blank", () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, blankSrcDir));

        for (final String reservedPkgClass : List.of("java", "lombok")) {
            final JdbcCodeGenerationUtil.EntityCodeConfig pkgConfig = JdbcCodeGenerationUtil.EntityCodeConfig.builder().className(reservedPkgClass).build();
            assertIaeContains("obscures top-level package '" + reservedPkgClass + "'",
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, pkgConfig));
        }

        // A field named "java" obscures that package too, in the expressions of the equals/hashCode/toString Lombok
        // generates for a float, double or array field ("java.lang.Double.compare(...)"); the source did not compile.
        // (JdbcCodeGenerationJavaNamedFieldTest compiles each case.)
        final JdbcCodeGenerationUtil.EntityCodeConfig javaFieldConfig = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .customFieldMappings(List.of(new FieldMapping("status", "java", null), new FieldMapping("id", "score", double.class)))
                .build();
        assertIaeContains(
                "Generated field 'java' for column 'status' in entity class 'OrderHistory' obscures top-level package 'java' in the code Lombok @Data "
                        + "generates for generated field 'score' of type 'double'",
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, javaFieldConfig));

        final JdbcCodeGenerationUtil.EntityCodeConfig additionalJavaFieldConfig = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .additionalClassBodySource("private int java;\nprivate byte[] data;")
                .build();
        assertIaeContains(
                "Additional field 'java' in entity class 'OrderHistory' obscures top-level package 'java' in the code Lombok @Data generates "
                        + "for additional field 'data' of type 'byte[]'",
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, additionalJavaFieldConfig));

        // Still accepted: without a float, double or array field the class compiles, and a field named "lombok" obscures
        // nothing in the generated code.
        assertTrue(JdbcCodeGenerationUtil
                .generateEntityClass("order_history", resultSet,
                        JdbcCodeGenerationUtil.EntityCodeConfig.builder().customFieldMappings(List.of(new FieldMapping("status", "java", null))).build())
                .contains("    private String java;"));
        assertTrue(
                JdbcCodeGenerationUtil
                        .generateEntityClass("order_history", resultSet,
                                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                                        .customFieldMappings(List.of(new FieldMapping("status", "lombok", null), new FieldMapping("id", "score", double.class)))
                                        .build())
                        .contains("    private String lombok;"));

        final JdbcCodeGenerationUtil.EntityCodeConfig obscuringAdditional = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("com")
                .additionalClassBodySource("private com.landawn.abacus.util.NamingPolicy policy;")
                .build();
        assertIaeContains("Generated class name 'com' obscures the package of type 'com.landawn.abacus.util.NamingPolicy' used by additional field 'policy'",
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, obscuringAdditional));

        // An additional field's simple type naming the generated class is a self-reference written inside the class (it
        // compiles), not a java.lang.Integer reference shadowed by the class: accepted (see JdbcCodeGenerationBodyResolutionTest).
        final JdbcCodeGenerationUtil.EntityCodeConfig selfReferencingAdditional = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .excludedFields(List.of("id", "created_at", "status"))
                .className("Integer")
                .additionalClassBodySource("private Integer extra;")
                .build();
        assertTrue(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, selfReferencingAdditional).contains("private Integer extra;"));

        // Lombok getter/builder collisions with java.lang.Object methods:
        final JdbcCodeGenerationUtil.EntityCodeConfig getClassCollision = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .customFieldMappings(List.of(new FieldMapping("status", "Class", String.class)))
                .build();
        assertIaeContains("causes Lombok @Data to generate getClass(), colliding with java.lang.Object.getClass()",
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, getClassCollision));

        final JdbcCodeGenerationUtil.EntityCodeConfig waitBuilderCollision = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(true)
                .customFieldMappings(List.of(new FieldMapping("id", "wait", long.class)))
                .build();
        assertIaeContains("causes Lombok @Builder to generate Builder.wait(long), colliding with java.lang.Object.wait(long)",
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, waitBuilderCollision));

        final JdbcCodeGenerationUtil.EntityCodeConfig equalsBuilderCollision = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(true)
                .customFieldMappings(List.of(new FieldMapping("status", "equals", Object.class)))
                .build();
        assertIaeContains("causes Lombok @Builder to generate Builder.equals(Object), colliding with java.lang.Object.equals(Object)",
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, equalsBuilderCollision));

        // Blank or whitespace-padded column labels cannot round-trip through Abacus @Column:
        when(resultSetMetaData.getColumnLabel(3)).thenReturn(" status ");
        assertIaeContains("Column ' status ' has leading or trailing whitespace, which is rejected by @Column",
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, null));

        when(resultSetMetaData.getColumnLabel(3)).thenReturn("   ");
        assertIaeContains("Column at index 3 has a null or blank name/label",
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, null));
    }

    // The obscuring check also covers the types of the generated fields (not only additional fields and annotations): a field
    // of type com.acme.Money inside a class named "com" doesn't compile (JLS 6.4.2).
    @Test
    public void testRejectsClassNameObscuringThePackageOfAGeneratedFieldType() throws SQLException {
        setupFullGenerateEntityClassMock();

        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("com")
                .fieldTypeConverter((entity, field, column, className) -> "status".equals(column) ? "com.acme.Money" : className)
                .build();

        assertIaeContains("Generated class name 'com' obscures the package of type 'com.acme.Money' used by generated field 'status'",
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));

        // Another lower-case class name doesn't obscure the com package.
        final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .className("acme")
                        .fieldTypeConverter((entity, field, column, className) -> "status".equals(column) ? "com.acme.Money" : className)
                        .build());
        assertTrue(generated.contains("private com.acme.Money status;"), generated);
    }

    private static void assertIaeContains(final String expectedMessageFragment, final org.junit.jupiter.api.function.Executable executable) {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, executable);
        assertNotNull(failure.getMessage());
        assertTrue(failure.getMessage().contains(expectedMessageFragment), failure.getMessage());
    }

    @Test
    public void testFieldMappingAndFieldTypeAnnotationValidation() {
        assertThrows(IllegalArgumentException.class, () -> new FieldMapping("status", "status", void.class));
        assertThrows(IllegalArgumentException.class, () -> new FieldMapping("status", "status", new Object() {
        }.getClass()));
        // Accessibility depends on the package the entity is generated into: checked at generation (see the test below).
        assertDoesNotThrow(() -> new FieldMapping("status", "status", PrivateType.class));

        final JdbcCodeGenerationUtil.EntityCodeConfig blankTarget = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .fieldTypeAnnotationArguments(List.of(Tuple.of(" ", "name = \"String\"")))
                .build();
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, blankTarget));

        final JdbcCodeGenerationUtil.EntityCodeConfig nullValue = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .fieldTypeAnnotationArguments(List.of(Tuple.of("status", null)))
                .build();
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, nullValue));
    }

    @Test
    public void testAdditionalClassBodySourceParsingImportsAndJsonXmlConfig() throws SQLException {
        setupFullGenerateEntityClassMock();

        final String additionalBody = """
                private @Deprecated final int constantVal = 1;
                public native void helperMethod() throws java.io.IOException;
                private int annotatedCArray @Deprecated [];
                private boolean ok = 1. < 2., flag = true;
                private @JoinedBy("id=orderId") List<String> items;
                @Type(
                    enumerated = EnumType.ORDINAL
                )
                private NamingPolicy policy;
                """;

        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateCopyMethod(true)
                .classNamesToImport(List.of("com.landawn.abacus.util.NamingPolicy"))
                .additionalClassBodySource(additionalBody)
                .jsonXmlConfig(JdbcCodeGenerationUtil.EntityCodeConfig.JsonXmlConfig.builder()
                        .namingPolicy(NamingPolicy.SNAKE_CASE)
                        .ignoredFields("id, , status, ")
                        .build())
                .build();

        final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertFalse(generated.contains("copy.constantVal"), generated);
        assertFalse(generated.contains("copy.IOException"), generated);
        assertTrue(generated.contains("copy.annotatedCArray = this.annotatedCArray;"), generated);
        assertTrue(generated.contains("copy.ok = this.ok;"), generated);
        assertTrue(generated.contains("copy.flag = this.flag;"), generated);
        assertTrue(generated.contains("copy.items = this.items;"), generated);
        assertTrue(generated.contains("import com.landawn.abacus.annotation.JoinedBy;"), generated);
        assertTrue(generated.contains("import com.landawn.abacus.annotation.Type;"), generated);
        assertTrue(generated.contains("import com.landawn.abacus.util.EnumType;"), generated);
        assertTrue(generated.contains("ignoredFields = { \"id\", \"status\" }"), generated);
    }

    // BUG FIX: the package-obscuring check covered the column and id annotations but not the table annotation, which is
    // emitted fully qualified on the class declaration (already in the scope of the class's own name, JLS 6.3):
    // "@com.landawn...CustomTable(name = ...) public class com" did not compile, and no IllegalArgumentException was thrown.
    @Test
    public void rejectsClassNameObscuringThePackageOfACustomTableAnnotation() {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("com")
                .tableAnnotationClass(CustomTable.class)
                .build();

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));

        assertTrue(failure.getMessage().contains("obscures the package of annotation '" + CustomTable.class.getCanonicalName() + "'"), failure.getMessage());

        // A class name that does not match the annotation's leading package segment is fine.
        final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("Landawn").tableAnnotationClass(CustomTable.class).build());
        assertTrue(generated.contains("@" + CustomTable.class.getCanonicalName() + "(name = \"order_history\")"), generated);
    }

    // The same check for a custom column annotation (emitted on every field) and a custom id annotation (emitted only when
    // an id field is generated).
    @Test
    public void rejectsClassNameObscuringThePackageOfACustomColumnOrIdAnnotation() {
        final JdbcCodeGenerationUtil.EntityCodeConfig columnConfig = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("com")
                .columnAnnotationClass(CustomColumn.class)
                .build();
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, columnConfig));
        assertTrue(failure.getMessage().contains("obscures the package of annotation '" + CustomColumn.class.getCanonicalName() + "'"), failure.getMessage());

        final JdbcCodeGenerationUtil.EntityCodeConfig idConfig = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("com")
                .idAnnotationClass(CustomId.class)
                .idFields(List.of("id"))
                .build();
        failure = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, idConfig));
        assertTrue(failure.getMessage().contains("obscures the package of annotation '" + CustomId.class.getCanonicalName() + "'"), failure.getMessage());

        // Without an id field, the custom id annotation is not emitted, so it obscures nothing.
        final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("com").idAnnotationClass(CustomId.class).build());
        assertTrue(generated.contains("public class com"), generated);
        assertFalse(generated.contains("@" + CustomId.class.getCanonicalName()), generated);
    }

    // BUG FIX: the case-insensitive fallback of excludedFields only skipped a selector that exactly names a column, not one
    // that exactly names a field (as idFields/readOnlyFields/nonUpdatableFields do): "fullName", the field of full_name, also
    // excluded column FULLNAME (field fullname).
    @Test
    public void excludedFieldsSelectorExactlyNamingAFieldDoesNotAlsoExcludeAnotherColumnCaseInsensitively() throws SQLException {
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("full_name");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("FULLNAME");
        when(resultSetMetaData.getColumnClassName(1)).thenReturn("java.lang.Long");
        when(resultSetMetaData.getColumnClassName(2)).thenReturn("java.lang.String");
        when(resultSetMetaData.getColumnClassName(3)).thenReturn("java.lang.String");
        final java.util.Map<String, String> fieldNames = java.util.Map.of("id", "id", "full_name", "fullName", "FULLNAME", "fullname");

        final java.util.function.Function<List<String>, String> generate = excluded -> JdbcCodeGenerationUtil.generateEntityClass("people", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .className("People")
                        .fieldNameConverter((table, column) -> fieldNames.get(column))
                        .excludedFields(excluded)
                        .build());

        String generated = generate.apply(List.of("fullName"));
        assertFalse(generated.contains(" fullName;"), generated);
        assertTrue(generated.contains(" fullname;"), generated);

        generated = generate.apply(List.of("fullname"));
        assertTrue(generated.contains(" fullName;"), generated);
        assertFalse(generated.contains(" fullname;"), generated);

        // A selector that names no column or field exactly still falls back to case-insensitive column-name matching.
        generated = generate.apply(List.of("Full_Name"));
        assertFalse(generated.contains(" fullName;"), generated);
        assertTrue(generated.contains(" fullname;"), generated);

        generated = generate.apply(List.of("ID"));
        assertFalse(generated.contains(" id;"), generated);
        assertTrue(generated.contains(" fullName;"), generated);
        assertTrue(generated.contains(" fullname;"), generated);
    }

    @Test
    public void excludedFieldsSelectorNamingAMappedFieldDoesNotAlsoExcludeAColumnSpelledLikeIt() throws SQLException {
        // FOO is mapped to field "other" and BAR to field "foo": excluding "foo" names field foo exactly, so column FOO
        // (spelled like the selector ignoring case) must keep its field "other".
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("FOO");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("BAR");
        when(resultSetMetaData.getColumnClassName(1)).thenReturn("java.lang.Long");
        when(resultSetMetaData.getColumnClassName(2)).thenReturn("java.lang.String");
        when(resultSetMetaData.getColumnClassName(3)).thenReturn("java.lang.String");

        final String generated = JdbcCodeGenerationUtil.generateEntityClass("things", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .className("Things")
                        .customFieldMappings(List.of(new FieldMapping("FOO", "other", null), new FieldMapping("BAR", "foo", null)))
                        .excludedFields(List.of("foo"))
                        .build());

        assertTrue(generated.contains(" other;"), generated);
        assertFalse(generated.contains(" foo;"), generated);
    }

    private static final class PrivateType {
    }

    static final class PackagePrivateNestedType {
    }

    static final class PackagePrivateOuterType {
        public static final class PublicNestedType {
        }
    }

    // A public nested type is only as accessible as its enclosing types: inside a package-private outer class it can't be
    // named from another package. An array type is accessible exactly when its component type is.
    @Test
    public void testFieldMappingTypeAccessibilityChecksEnclosingTypesAndArrayComponents() {
        final String ownPackage = JdbcCodeGenerationEntityTest.class.getPackageName();
        final FieldMapping publicInPackagePrivate = new FieldMapping("status", "status", PackagePrivateOuterType.PublicNestedType.class);

        assertIaeContains(
                "must be accessible from generated source in package 'com.example.other': " + PackagePrivateOuterType.PublicNestedType.class.getCanonicalName(),
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                                .packageName("com.example.other")
                                .customFieldMappings(List.of(publicInPackagePrivate))
                                .build()));

        final String samePackage = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().packageName(ownPackage).customFieldMappings(List.of(publicInPackagePrivate)).build());
        assertTrue(samePackage.contains("PackagePrivateOuterType.PublicNestedType status;"), samePackage);

        final FieldMapping packagePrivateArray = new FieldMapping("status", "status", PackagePrivateNestedType[][].class);

        assertIaeContains("must be accessible from generated source in package 'com.example.other': " + PackagePrivateNestedType[][].class.getCanonicalName(),
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                                .packageName("com.example.other")
                                .customFieldMappings(List.of(packagePrivateArray))
                                .build()));

        final String arrayInSamePackage = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().packageName(ownPackage).customFieldMappings(List.of(packagePrivateArray)).build());
        assertTrue(arrayInSamePackage.contains("PackagePrivateNestedType[][] status;"), arrayInSamePackage);

        // A private component type is rejected in its own package too.
        assertIaeContains("must be accessible from generated source in package '" + ownPackage + "'",
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                                .packageName(ownPackage)
                                .customFieldMappings(List.of(new FieldMapping("status", "status", PrivateType[].class)))
                                .build()));
    }

    // A package-private type is accessible from an entity generated into its own package: the FieldMapping constructor
    // rejected every non-public type although such a configuration generated compilable code.
    @Test
    public void testFieldMappingTypeAccessibilityIsCheckedAgainstTargetPackage() {
        final FieldMapping packagePrivate = new FieldMapping("status", "status", PackagePrivateNestedType.class);
        final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .packageName(JdbcCodeGenerationEntityTest.class.getPackageName())
                        .customFieldMappings(List.of(packagePrivate))
                        .build());
        assertTrue(generated.contains("PackagePrivateNestedType status;"), generated);

        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().packageName("com.example.other").customFieldMappings(List.of(packagePrivate)).build()));

        // A private nested type is accessible from no other class, whatever the package.
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                                .packageName(JdbcCodeGenerationEntityTest.class.getPackageName())
                                .customFieldMappings(List.of(new FieldMapping("status", "status", PrivateType.class)))
                                .build()));
    }

    // A built-in import kept because the class body uses its simple name is dropped when classNamesToImport imports another
    // type of that simple name: two single-type imports of one simple name don't compile (JLS 7.5.1).
    @Test
    public void testBuiltInImportDroppedWhenRequestedImportHasSameSimpleName() {
        final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .className("OrderHistory")
                        .classNamesToImport(List.of("com.acme.EnumType", "com.acme.NamingPolicy", "com.acme.Type"))
                        .additionalClassBodySource("private EnumType kind;\nprivate NamingPolicy policy;\n@Type private String typed;")
                        .build());

        assertTrue(generated.contains("import com.acme.EnumType;"), generated);
        assertTrue(generated.contains("import com.acme.NamingPolicy;"), generated);
        assertTrue(generated.contains("import com.acme.Type;"), generated);
        assertFalse(generated.contains("import com.landawn.abacus.util.EnumType;"), generated);
        assertFalse(generated.contains("import com.landawn.abacus.util.NamingPolicy;"), generated);
        assertFalse(generated.contains("import com.landawn.abacus.annotation.Type;"), generated);
    }

    // BUG FIX: a requested import of another type with the simple name of a built-in type the generator emits dropped the
    // built-in import, but the generator's own uses stayed simple names and resolved to the requested type (readOnlyFields
    // silently produced a field annotated with com.acme.ReadOnly). Only the built-in type whose simple name is requested
    // elsewhere is emitted fully qualified; the others keep their simple names and imports.
    @ParameterizedTest
    @ValueSource(strings = { "com.landawn.abacus.annotation.ReadOnly", "com.landawn.abacus.annotation.NonUpdatable", "com.landawn.abacus.annotation.Type",
            "com.landawn.abacus.annotation.JsonXmlConfig", "com.landawn.abacus.util.NamingPolicy", "com.landawn.abacus.util.EnumType" })
    void onlyTheBuiltInTypeWhoseSimpleNameIsRequestedElsewhereIsQualified(final String qualifiedBuiltIn) {
        final String requestedSimpleName = qualifiedBuiltIn.substring(qualifiedBuiltIn.lastIndexOf('.') + 1);
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .readOnlyFields(List.of("status"))
                .nonUpdatableFields(List.of("created_at"))
                .fieldTypeAnnotationArguments(List.of(Tuple.of("id", "\"long\"")))
                .jsonXmlConfig(JdbcCodeGenerationUtil.EntityCodeConfig.JsonXmlConfig.builder()
                        .namingPolicy(NamingPolicy.SNAKE_CASE)
                        .enumerated(com.landawn.abacus.util.EnumType.NAME)
                        .build())
                .classNamesToImport(List.of("com.acme." + requestedSimpleName))
                .build();

        final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(generated.contains("import com.acme." + requestedSimpleName + ";"), generated);

        for (final String builtIn : List.of("com.landawn.abacus.annotation.ReadOnly", "com.landawn.abacus.annotation.NonUpdatable",
                "com.landawn.abacus.annotation.Type", "com.landawn.abacus.annotation.JsonXmlConfig", "com.landawn.abacus.util.NamingPolicy",
                "com.landawn.abacus.util.EnumType")) {
            final String simpleName = builtIn.substring(builtIn.lastIndexOf('.') + 1);
            final String emitted = builtIn.equals(qualifiedBuiltIn) ? builtIn : simpleName;
            final String expectedUse = switch (simpleName) {
                case "ReadOnly" -> "    @" + emitted + "\n    @Column(name = \"status\")";
                case "NonUpdatable" -> "    @" + emitted + "\n    @Column(name = \"created_at\")";
                case "Type" -> "    @" + emitted + "(\"long\")\n";
                case "JsonXmlConfig" -> "\n@" + emitted + "(namingPolicy = ";
                case "NamingPolicy" -> "(namingPolicy = " + emitted + ".SNAKE_CASE";
                default -> "enumerated = " + emitted + ".NAME)";
            };

            assertTrue(generated.contains(expectedUse), expectedUse + "\n" + generated);
            assertEquals(!builtIn.equals(qualifiedBuiltIn), generated.contains("import " + builtIn + ";"), generated);
        }
    }

    // The same for the selected built-in Table/Column/Id annotation and a requested import from outside the built-in
    // families: the default Abacus Table next to org.hibernate.annotations.Table emitted both imports.
    @Test
    void selectedBuiltInTableColumnIdAreQualifiedWhenTheirSimpleNameIsRequestedFromElsewhere() {
        final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .className("OrderHistory")
                        .idFields(List.of("id"))
                        .classNamesToImport(List.of("org.hibernate.annotations.Table", "com.acme.Column"))
                        .build());

        assertTrue(generated.contains("import org.hibernate.annotations.Table;"), generated);
        assertTrue(generated.contains("import com.acme.Column;"), generated);
        assertFalse(generated.contains("import com.landawn.abacus.annotation.Table;"), generated);
        assertFalse(generated.contains("import com.landawn.abacus.annotation.Column;"), generated);
        assertTrue(generated.contains("@com.landawn.abacus.annotation.Table(name = \"order_history\")\npublic class OrderHistory"), generated);
        assertTrue(generated.contains("    @Id\n    @com.landawn.abacus.annotation.Column(name = \"id\")"), generated);
        // Id is not requested from elsewhere: it keeps its simple name and import.
        assertTrue(generated.contains("import com.landawn.abacus.annotation.Id;"), generated);

        // A requested competitor of another built-in family is still removed in favor of the simple name (not qualified).
        final String withCompetitor = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("OrderHistory").classNamesToImport(List.of("jakarta.persistence.Table")).build());
        assertTrue(withCompetitor.contains("import com.landawn.abacus.annotation.Table;"), withCompetitor);
        assertFalse(withCompetitor.contains("import jakarta.persistence.Table;"), withCompetitor);
        assertTrue(withCompetitor.contains("\n@Table(name = \"order_history\")"), withCompetitor);
    }

    // A built-in type emitted fully qualified in a class named after its leading package segment would not compile
    // ("@com.landawn.abacus.annotation.ReadOnly" inside "class com", JLS 6.4.2), so the class name is rejected - only when
    // the qualified type is actually emitted.
    @Test
    void rejectsClassNameObscuringThePackageOfAQualifiedBuiltInType() {
        final java.util.function.Function<JdbcCodeGenerationUtil.EntityCodeConfig.EntityCodeConfigBuilder, String> generate = builder -> JdbcCodeGenerationUtil
                .generateEntityClass("order_history", resultSet, builder.className("com").build());

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> generate
                .apply(JdbcCodeGenerationUtil.EntityCodeConfig.builder().classNamesToImport(List.of("org.acme.ReadOnly")).readOnlyFields(List.of("status"))));
        assertTrue(failure.getMessage().contains("obscures the package of annotation 'com.landawn.abacus.annotation.ReadOnly'"), failure.getMessage());

        failure = assertThrows(IllegalArgumentException.class,
                () -> generate.apply(JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .classNamesToImport(List.of("org.acme.NamingPolicy"))
                        .jsonXmlConfig(JdbcCodeGenerationUtil.EntityCodeConfig.JsonXmlConfig.builder().namingPolicy(NamingPolicy.SNAKE_CASE).build())));
        assertTrue(failure.getMessage().contains("obscures the package of type 'com.landawn.abacus.util.NamingPolicy'"), failure.getMessage());

        failure = assertThrows(IllegalArgumentException.class,
                () -> generate.apply(JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .classNamesToImport(List.of("org.acme.JsonXmlConfig"))
                        .jsonXmlConfig(JdbcCodeGenerationUtil.EntityCodeConfig.JsonXmlConfig.builder().dateFormat("yyyy").build())));
        assertTrue(failure.getMessage().contains("obscures the package of annotation 'com.landawn.abacus.annotation.JsonXmlConfig'"), failure.getMessage());

        failure = assertThrows(IllegalArgumentException.class,
                () -> generate.apply(JdbcCodeGenerationUtil.EntityCodeConfig.builder().classNamesToImport(List.of("org.hibernate.annotations.Table"))));
        assertTrue(failure.getMessage().contains("obscures the package of annotation 'com.landawn.abacus.annotation.Table'"), failure.getMessage());

        // Not emitted (no read-only field, no NamingPolicy): nothing is obscured.
        final String generated = generate.apply(JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .classNamesToImport(List.of("org.acme.ReadOnly", "org.acme.NamingPolicy"))
                .jsonXmlConfig(JdbcCodeGenerationUtil.EntityCodeConfig.JsonXmlConfig.builder().dateFormat("yyyy").build()));
        assertTrue(generated.contains("public class com"), generated);
        assertTrue(generated.contains("@JsonXmlConfig(dateFormat = \"yyyy\")"), generated);
    }

    // BUG FIX: the accessibility of every customFieldMappings type was checked against the target package, also for mappings
    // that select no generated column: one configuration shared by many tables, with a type that is package-private in another
    // package mapped for one table, failed for every table.
    @Test
    public void testFieldMappingTypeAccessibilityIsCheckedOnlyForAppliedMappings() {
        final FieldMapping packagePrivate = new FieldMapping("other_table_column", "other", PackagePrivateNestedType.class);
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .packageName("com.example.other")
                .customFieldMappings(List.of(packagePrivate))
                .build();
        final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertFalse(generated.contains("PackagePrivateNestedType"), generated);

        // A mapping of an excluded column is not applied either.
        final String excluded = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .packageName("com.example.other")
                        .customFieldMappings(List.of(new FieldMapping("status", "status", PackagePrivateNestedType.class)))
                        .excludedFields(List.of("status"))
                        .build());
        assertFalse(excluded.contains("PackagePrivateNestedType"), excluded);

        // Applied (matched by the camelCase form of the column name), it is still rejected.
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                                .packageName("com.example.other")
                                .customFieldMappings(List.of(packagePrivate, new FieldMapping("createdAt", null, PackagePrivateNestedType.class)))
                                .build()));
        assertTrue(failure.getMessage().contains("must be accessible from generated source in package 'com.example.other'"), failure.getMessage());
    }

    @Target(ElementType.TYPE)
    public @interface WrongTableMember {
        int name();
    }

    @Target(ElementType.TYPE)
    public @interface ExtraRequiredTableMember {
        String name();

        String required();
    }

    @Target(ElementType.FIELD)
    public @interface FieldOnlyTable {
        String name();
    }

    @Target(ElementType.TYPE)
    public @interface CustomTable {
        String name();
    }

    @Target(ElementType.FIELD)
    public @interface CustomColumn {
        String name();
    }

    @Target(ElementType.FIELD)
    public @interface CustomId {
    }

    @Target(ElementType.TYPE)
    public @interface LambdaConstantTable {
        java.util.function.Supplier<String> DEFAULT_NAME = () -> "order_history";

        String name();
    }

    public interface NotAnAnnotationTable extends Annotation {
        String name();
    }

    @Target(ElementType.TYPE)
    private @interface PrivateTable {
        String name();
    }

    private static void deleteRecursively(final File file) {
        if (file.isDirectory()) {
            final File[] children = file.listFiles();
            if (children != null) {
                for (final File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        // A read-only file (see testGenerateEntityClass_SrcDirWriteFails_ThrowsUncheckedIOException)
        // cannot be deleted on Windows until the flag is cleared.
        file.setWritable(true);
        file.delete();
    }

    // BUG FIX: a requested import of another type with the simple name of a Lombok annotation the generator emits (for example
    // java.util.Locale.Builder) was emitted next to the Lombok import: two single-type imports of one simple name did not
    // compile. Only that Lombok annotation is now emitted fully qualified, without its import; the others keep their simple
    // names and imports, and the requested import owns the simple name.
    @ParameterizedTest
    @ValueSource(strings = { "lombok.Builder", "lombok.Data", "lombok.NoArgsConstructor", "lombok.AllArgsConstructor", "lombok.experimental.Accessors" })
    void onlyTheLombokAnnotationWhoseSimpleNameIsRequestedElsewhereIsQualified(final String qualifiedLombok) {
        final String requestedSimpleName = qualifiedLombok.substring(qualifiedLombok.lastIndexOf('.') + 1);
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(true)
                .generateChainAccessors(true)
                .classNamesToImport(List.of("com.acme." + requestedSimpleName))
                .build();

        final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(generated.contains("import com.acme." + requestedSimpleName + ";"), generated);

        for (final String lombok : List.of("lombok.Builder", "lombok.Data", "lombok.NoArgsConstructor", "lombok.AllArgsConstructor",
                "lombok.experimental.Accessors")) {
            final String simpleName = lombok.substring(lombok.lastIndexOf('.') + 1);
            final String emitted = lombok.equals(qualifiedLombok) ? lombok : simpleName;
            final String expectedUse = "\n@" + emitted + ("Accessors".equals(simpleName) ? "(chain = true)\n" : "\n");

            assertTrue(generated.contains(expectedUse), expectedUse + " expected in:\n" + generated);
            assertEquals(!lombok.equals(qualifiedLombok), generated.contains("import " + lombok + ";"), generated);
        }
    }

    // The requested import of the Lombok annotation itself is not a conflict: the annotation keeps its simple name.
    @Test
    void requestedImportOfTheLombokAnnotationItselfKeepsItsSimpleName() {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(true)
                .classNamesToImport(List.of("lombok.Builder"))
                .build();

        final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(generated.contains("\n@Builder\n"), generated);
        assertFalse(generated.contains("@lombok.Builder"), generated);
        assertTrue(generated.contains("import lombok.Builder;"), generated);
    }

    // With @Builder / @Accessors disabled, a requested type of the same simple name owns it: no Lombok annotation of that name
    // is emitted (qualified or not), its Lombok import is dropped, and the requested import is kept.
    @ParameterizedTest
    @ValueSource(strings = { "lombok.Builder", "lombok.experimental.Accessors" })
    void aDisabledLombokAnnotationIsNotEmittedNextToARequestedTypeOfItsSimpleName(final String disabledLombok) {
        final String simpleName = disabledLombok.substring(disabledLombok.lastIndexOf('.') + 1);
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .className("OrderHistory")
                .generateBuilder(false)
                .generateChainAccessors(false)
                .classNamesToImport(List.of("com.acme." + simpleName))
                .build();

        final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

        assertTrue(generated.contains("import com.acme." + simpleName + ";"), generated);
        assertFalse(generated.contains("@" + disabledLombok), generated);
        assertFalse(generated.contains("\n@" + simpleName), generated);
        assertFalse(generated.contains("import " + disabledLombok + ";"), generated);
        assertTrue(generated.contains("\n@Data\n"), generated);
        assertTrue(generated.contains("import lombok.Data;"), generated);
    }

    // Lombok's @Data/@Builder also generate accessors for the top-level fields of the additional body: a field whose accessor
    // collides with a java.lang.Object method is rejected as a generated column field is (the source did not compile).
    @Test
    void additionalBodyFieldsWhoseLombokAccessorCollidesWithAnObjectMethodAreRejected() {
        assertIaeContains("Additional field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate Builder.wait(long)",
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                                .className("OrderHistory")
                                .generateBuilder(true)
                                .additionalClassBodySource("private long wait;")
                                .build()));

        assertIaeContains("Additional field 'Class' of type 'Object' in entity class 'OrderHistory' causes Lombok @Data to generate getClass()",
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                                .className("OrderHistory")
                                .additionalClassBodySource("private Object Class;")
                                .build()));

        assertIaeContains("Rename the field in EntityCodeConfig.additionalClassBodySource",
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                                .className("OrderHistory")
                                .generateBuilder(true)
                                .additionalClassBodySource("private java.lang.Object equals;")
                                .build()));
    }

    // Only fields Lombok generates such an accessor for are rejected: wait(long) only with @Builder; a static field (no Lombok
    // accessor) and a field of a nested type are accepted.
    @Test
    void additionalBodyFieldsWithoutACollidingLombokAccessorAreAccepted() {
        for (final String body : List.of("private static long wait;", "private static Object Class;",
                "public static class Nested {\nprivate Object Class;\nprivate long wait;\n}", "private boolean Class;")) {
            final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("OrderHistory").generateBuilder(true).additionalClassBodySource(body).build());
            assertTrue(generated.contains(body.lines().findFirst().orElseThrow()), generated);
        }

        final String withoutBuilder = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                        .className("OrderHistory")
                        .generateBuilder(false)
                        .additionalClassBodySource("private long wait;")
                        .build());
        assertTrue(withoutBuilder.contains("private long wait;"), withoutBuilder);
    }

    // BUG FIX: final additional-body fields were never checked, but @Data generates a getter also for a final field and
    // @Builder includes an uninitialized final field: the source did not compile. Non-Lombok annotations on the field's line
    // or the preceding lines don't exempt the field (a field carrying a Lombok annotation is not checked).
    @Test
    void finalOrAnnotatedAdditionalBodyFieldsWithACollidingLombokAccessorAreRejected() {
        for (final String body : List.of("private final long wait;", "private transient final long wait;", "@Deprecated\nprivate long wait;",
                "@Deprecated private long wait;", "private @Deprecated final long wait, other = 2L;")) {
            assertIaeContains("Additional field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate Builder.wait(long)",
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                            JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                                    .className("OrderHistory")
                                    .generateBuilder(true)
                                    .additionalClassBodySource(body)
                                    .build()));
        }

        assertIaeContains("Additional field 'equals' of type 'Object' in entity class 'OrderHistory' causes Lombok @Builder to generate Builder.equals(Object)",
                () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                                .className("OrderHistory")
                                .generateBuilder(true)
                                .additionalClassBodySource("private final Object equals;")
                                .build()));

        for (final String body : List.of("private final Object Class = null;", "private final Object Class;",
                "@lombok.Getter(lombok.AccessLevel.NONE)\nprivate Object other;\nprivate Object Class;",
                "@lombok.Getter(lombok.AccessLevel.NONE) private Object other; private Object Class;", "@Deprecated\n\n/* note */\nprivate Object Class;")) {
            assertIaeContains("Additional field 'Class' of type 'Object' in entity class 'OrderHistory' causes Lombok @Data to generate getClass()",
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                            JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                                    .className("OrderHistory")
                                    .generateBuilder(false)
                                    .additionalClassBodySource(body)
                                    .build()));
        }
    }

    // An initialized final field is left out of @Builder (Lombok's only per-field builder exclusion), a static field gets no
    // accessor, and a field carrying a Lombok annotation (such as @Getter(AccessLevel.NONE) on its own line or the preceding
    // ones, or @Builder.Default) is not checked.
    @Test
    void additionalBodyFieldsWhoseCollidingLombokAccessorIsNotGeneratedAreAccepted() {
        for (final String body : List.of("private final long wait = 1L;", "private final Object equals = null;", "private static final long wait = 1L;",
                "@lombok.Builder.Default private final long wait = 1L;", "@lombok.Getter(lombok.AccessLevel.PRIVATE)\nprivate Object Class;",
                "private static final Object Class = null;", "@lombok.Getter(lombok.AccessLevel.NONE)\nprivate Object Class;",
                "@lombok.Getter(lombok.AccessLevel.NONE) private Object Class;",
                "@Getter(value = AccessLevel.NONE) @Deprecated\nprivate final Object Class = null;",
                "@Deprecated\n@Getter( AccessLevel.NONE )\n// note\nprivate Object Class;", "private @lombok.Getter(lombok.AccessLevel.NONE) Object Class;",
                "@lombok.Getter(\n        lombok.AccessLevel.NONE)\nprivate Object Class;")) {
            final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    JdbcCodeGenerationUtil.EntityCodeConfig.builder().className("OrderHistory").generateBuilder(true).additionalClassBodySource(body).build());
            assertTrue(generated.contains(body), generated);
        }
    }

    // A public type in the unnamed package can't be referenced from a named package (JLS 7.5): an entity generated into one
    // did not compile. It is accepted for an entity generated into the unnamed package.
    @Test
    void aCustomFieldTypeInTheUnnamedPackageIsRejectedForANamedPackage() throws ClassNotFoundException {
        final Class<?> defaultPackageType = Class.forName("JdbcCodeGenerationDefaultPackageType");

        for (final Class<?> fieldType : List.of(defaultPackageType, defaultPackageType.arrayType())) {
            final FieldMapping mapping = new FieldMapping("status", "status", fieldType);

            assertIaeContains(
                    "FieldMapping.fieldType in the unnamed package can't be referenced from generated source in package 'com.example': "
                            + fieldType.getCanonicalName(),
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                            JdbcCodeGenerationUtil.EntityCodeConfig.builder().packageName("com.example").customFieldMappings(List.of(mapping)).build()));

            final String unnamedPackage = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    JdbcCodeGenerationUtil.EntityCodeConfig.builder().customFieldMappings(List.of(mapping)).build());
            assertTrue(unnamedPackage.contains(fieldType.getCanonicalName() + " status;"), unnamedPackage);
        }
    }

    @Test
    public void testGenerateEntityClass_WithFieldTypeConverter() throws SQLException {
        setupFullGenerateEntityClassMock();
        final QuadFunction<String, String, String, String, String> converter = (entity, field, col, cls) -> "java.lang.Object";
        final EntityCodeConfig config = EntityCodeConfig.builder().fieldTypeConverter(converter).build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("Object id") || result.contains("Object created_at"));
    }

    @Test
    public void testGenerateEntityClass_FieldTypeConverterReturnsEmptyString() throws SQLException {
        setupFullGenerateEntityClassMock();
        final QuadFunction<String, String, String, String, String> converter = (entity, field, col, cls) -> "";
        final EntityCodeConfig config = EntityCodeConfig.builder().fieldTypeConverter(converter).build();
        final String result = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", "SELECT * FROM order_history WHERE 1 > 2", config);
        assertNotNull(result);
        assertTrue(result.contains("Object "));
    }

    // ---- TYPE_USE table / column annotations ----

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE_USE)
    public @interface TypeUseTable {
        String name();
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE_USE)
    public @interface TypeUseColumn {
        String name();
    }

    @Test
    void aTypeUseAnnotationIsAcceptedAsTheTableAnnotation(@TempDir final Path directory) throws SQLException, IOException {
        setupFullGenerateEntityClassMock();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className("OrderHistory").tableAnnotationClass(TypeUseTable.class).build());

        assertTrue(code.contains("@" + TypeUseTable.class.getCanonicalName() + "(name = \"order_history\")\npublic class OrderHistory"), code);
        assertEquals("", compileWithLombok(directory, "OrderHistory", code), code);
    }

    @Test
    void aTypeUseOnlyAnnotationIsStillRejectedAsTheColumnAnnotation() throws SQLException {
        setupFullGenerateEntityClassMock();

        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history",
                resultSet, EntityCodeConfig.builder().className("OrderHistory").columnAnnotationClass(TypeUseColumn.class).build()));
        assertTrue(failure.getMessage().contains("cannot target FIELD"), failure.getMessage());
    }

    // ---- Field & column selector fallback rules ----

    @Nested
    class SelectorFallback {

        private static final Map<String, String> FIELD_NAMES = Map.of("id", "id", "full_name", "fullName", "FULLNAME", "fullname", "Other", "other");

        private static final Pattern FIELD_PATTERN = Pattern.compile("((?:    @\\S.*\\n)+)    private \\S+ (\\w+);");

        @BeforeEach
        void setUpColumns() throws SQLException {
            when(resultSetMetaData.getColumnCount()).thenReturn(4);
            when(resultSetMetaData.getColumnLabel(2)).thenReturn("full_name");
            when(resultSetMetaData.getColumnLabel(3)).thenReturn("FULLNAME");
            when(resultSetMetaData.getColumnLabel(4)).thenReturn("Other");

            for (int i = 1; i <= 4; i++) {
                when(resultSetMetaData.getColumnClassName(i)).thenReturn("java.lang.String");
            }
        }

        private EntityCodeConfig.EntityCodeConfigBuilder config() {
            return EntityCodeConfig.builder().className("People").fieldNameConverter((table, column) -> FIELD_NAMES.get(column));
        }

        private String generate(final EntityCodeConfig config) {
            return JdbcCodeGenerationUtil.generateEntityClass("people", resultSet, config);
        }

        private List<String> fieldsAnnotatedWith(final String code, final String annotationStart) {
            final List<String> result = new ArrayList<>();
            final Matcher matcher = FIELD_PATTERN.matcher(code);

            while (matcher.find()) {
                if (("\n" + matcher.group(1)).contains("\n    " + annotationStart)) {
                    result.add(matcher.group(2));
                }
            }

            return result;
        }

        private List<String> idFieldsOf(final Collection<String> idFields) {
            return fieldsAnnotatedWith(generate(config().idFields(idFields).build()), "@Id\n");
        }

        @SafeVarargs
        private String generateWithTypeArguments(final Tuple2<String, String>... arguments) {
            return generate(config().fieldTypeAnnotationArguments(List.of(arguments)).build());
        }

        private Tuple2<String, String> argument(final String name, final String typeName) {
            return Tuple.of(name, "name = \"" + typeName + "\"");
        }

        @Test
        void exactExclusionDoesNotUseTheCallersCaseInsensitiveComparator() {
            final Set<String> excluded = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            excluded.add("fullName");
            final String code = generate(config().excludedFields(excluded).build());
            assertEquals(List.of("id", "fullname", "other"), fieldsAnnotatedWith(code, "@Column("));
            assertEquals(Set.of("fullName"), excluded);
        }

        @Test
        void aConverterCannotChangeTheValidatedSelectionOrClassBodyMidGeneration() {
            final List<String> excluded = new ArrayList<>(List.of("Other"));
            final List<Tuple2<String, String>> typeArguments = new ArrayList<>(List.of(argument("FullName", "Original")));
            final EntityCodeConfig config = config().excludedFields(excluded)
                    .fieldTypeAnnotationArguments(typeArguments)
                    .additionalClassBodySource("private long extra;")
                    .generateCopyMethod(true)
                    .build();
            config.setFieldNameConverter((table, column) -> {
                excluded.clear();
                typeArguments.clear();
                config.setAdditionalClassBodySource("private long replacement;");
                return FIELD_NAMES.get(column);
            });

            final String first = generate(config);
            assertEquals(List.of("id", "fullName", "fullname"), fieldsAnnotatedWith(first, "@Column("));
            assertEquals(List.of("fullname"), fieldsAnnotatedWith(first, "@Type(name = \"Original\")"));
            assertTrue(first.contains("private long extra;") && first.contains("copy.extra = this.extra;"), first);

            final String next = generate(config);
            assertEquals(List.of("id", "fullName", "fullname", "other"), fieldsAnnotatedWith(next, "@Column("));
            assertTrue(next.contains("private long replacement;") && next.contains("copy.replacement = this.replacement;"), next);
        }

        @Test
        void anIdSelectorExactlyNamingAFieldOrColumnSelectsOnlyThatOne() {
            assertEquals(List.of("fullName"), idFieldsOf(List.of("fullName")));
            assertEquals(List.of("fullname"), idFieldsOf(List.of("fullname")));
            assertEquals(List.of("fullname"), idFieldsOf(List.of("FULLNAME")));
            assertEquals(List.of("fullName"), idFieldsOf(List.of("full_name")));
            assertEquals(List.of("fullName", "fullname"), idFieldsOf(Set.of("fullName", "FULLNAME")));
        }

        @Test
        void anIdSelectorNamingNothingExactlyFallsBackToTheColumnNameIgnoringCase() {
            assertEquals(List.of("fullname"), idFieldsOf(List.of("FullName")));
            assertEquals(List.of("fullName"), idFieldsOf(List.of("FULL_NAME")));
            assertEquals(List.of("other"), idFieldsOf(List.of("OTHER")));
            assertEquals(List.of("id", "other"), idFieldsOf(List.of("ID", "oTHER")));
            assertEquals(List.of(), idFieldsOf(List.of("full-name", "Fullname2")));
        }

        @Test
        void anIdSelectorExactlyNamingAnExcludedColumnSelectsNothingSoPrimaryKeysAreDetected() throws SQLException {
            final Statement stmt = Mockito.mock(Statement.class);
            final ResultSet pkRs = Mockito.mock(ResultSet.class);
            when(resultSet.getStatement()).thenReturn(stmt);
            when(stmt.getConnection()).thenReturn(connection);
            when(databaseMetaData.getPrimaryKeys(null, null, "people")).thenReturn(pkRs);
            when(pkRs.next()).thenReturn(true, false, true, false);
            when(pkRs.getString("COLUMN_NAME")).thenReturn("id");
            when(resultSetMetaData.getColumnLabel(2)).thenReturn("name");
            when(resultSetMetaData.getColumnLabel(3)).thenReturn("NAME");
            final Map<String, String> fieldNames = Map.of("id", "id", "name", "lowerName", "NAME", "upperName", "Other", "other");
            final EntityCodeConfig.EntityCodeConfigBuilder config = EntityCodeConfig.builder()
                    .className("People")
                    .fieldNameConverter((table, column) -> fieldNames.get(column));

            String code = generate(config.excludedFields(List.of("NAME")).idFields(List.of("NAME")).build());
            assertTrue(code.contains(" lowerName;") && !code.contains(" upperName;"), code);
            assertEquals(List.of("id"), fieldsAnnotatedWith(code, "@Id\n"));

            code = generate(config.excludedFields(List.of("NAME")).idFields(List.of("Name")).build());
            assertEquals(List.of("lowerName"), fieldsAnnotatedWith(code, "@Id\n"));

            code = generate(config.excludedFields(List.of("NAME")).idFields(List.of("nothing")).build());
            assertEquals(List.of("id"), fieldsAnnotatedWith(code, "@Id\n"));
        }

        @Test
        void aReadOnlyOrNonUpdatableSelectorExactlyNamingAFieldOrColumnSelectsOnlyThatOne() {
            String code = generate(config().readOnlyFields(List.of("fullName")).nonUpdatableFields(List.of("fullname")).build());
            assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@ReadOnly\n"));
            assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@NonUpdatable\n"));

            code = generate(config().readOnlyFields(List.of("FULLNAME")).nonUpdatableFields(List.of("full_name")).build());
            assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@ReadOnly\n"));
            assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@NonUpdatable\n"));
        }

        @Test
        void aReadOnlyOrNonUpdatableSelectorNamingNothingExactlyFallsBackToTheColumnNameIgnoringCase() {
            String code = generate(config().readOnlyFields(List.of("FullName", "OTHER")).nonUpdatableFields(List.of("Full_Name")).build());
            assertEquals(List.of("fullname", "other"), fieldsAnnotatedWith(code, "@ReadOnly\n"));
            assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@NonUpdatable\n"));

            code = generate(config().readOnlyFields(List.of("Full_Name")).nonUpdatableFields(List.of("FullName", "Id")).build());
            assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@ReadOnly\n"));
            assertEquals(List.of("id", "fullname"), fieldsAnnotatedWith(code, "@NonUpdatable\n"));

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> generate(config().readOnlyFields(List.of("fullname")).nonUpdatableFields(List.of("FullName")).build()));
            assertTrue(failure.getMessage().contains("Field 'fullname' (column 'FULLNAME') can't be read-only and non-updatable at the same time"),
                    failure.getMessage());

            code = generate(config().readOnlyFields(List.of("fullName")).nonUpdatableFields(List.of("FULLNAME")).build());
            assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@ReadOnly\n"));
            assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@NonUpdatable\n"));
        }

        @Test
        void aFallbackSelectorSelectsEveryColumnItMatches() throws SQLException {
            when(resultSetMetaData.getColumnLabel(2)).thenReturn("Name");
            when(resultSetMetaData.getColumnLabel(3)).thenReturn("NAME");
            final Map<String, String> fieldNames = Map.of("id", "id", "Name", "name1", "NAME", "name2", "Other", "other");
            final EntityCodeConfig.EntityCodeConfigBuilder config = EntityCodeConfig.builder()
                    .className("People")
                    .fieldNameConverter((table, column) -> fieldNames.get(column));

            String code = generate(config.idFields(List.of("name")).build());
            assertEquals(List.of("name1", "name2"), fieldsAnnotatedWith(code, "@Id\n"));

            code = generate(config.idFields(null).readOnlyFields(List.of("name")).build());
            assertEquals(List.of("name1", "name2"), fieldsAnnotatedWith(code, "@ReadOnly\n"));

            code = generate(config.readOnlyFields(null).nonUpdatableFields(List.of("name")).build());
            assertEquals(List.of("name1", "name2"), fieldsAnnotatedWith(code, "@NonUpdatable\n"));

            code = generate(config.nonUpdatableFields(null).fieldTypeAnnotationArguments(List.of(argument("name", "A"))).build());
            assertEquals(List.of("name1", "name2"), fieldsAnnotatedWith(code, "@Type(name = \"A\")\n"));

            code = generate(config.fieldTypeAnnotationArguments(null).excludedFields(List.of("name")).build());
            assertTrue(!code.contains(" name1;") && !code.contains(" name2;") && code.contains(" other;"), code);

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> generate(config.excludedFields(null).readOnlyFields(List.of("name")).nonUpdatableFields(List.of("NAME")).build()));
            assertTrue(failure.getMessage().contains("Field 'name2' (column 'NAME') can't be read-only and non-updatable at the same time"),
                    failure.getMessage());
        }

        @Test
        void anExactSelectorOfOneColumnsFieldNameAndAnotherColumnsColumnName() {
            final Map<String, String> fieldNames = Map.of("id", "id", "full_name", "fullName", "FULLNAME", "fullname", "Other", "full_name");
            final EntityCodeConfig.EntityCodeConfigBuilder config = EntityCodeConfig.builder()
                    .className("People")
                    .fieldNameConverter((table, column) -> fieldNames.get(column));
            final List<String> selectors = List.of("fullName", "full_name");

            assertEquals(List.of("fullName", "full_name"), fieldsAnnotatedWith(generate(config.idFields(selectors).build()), "@Id\n"));
            assertEquals(List.of("fullName", "full_name"),
                    fieldsAnnotatedWith(generate(config.idFields(null).readOnlyFields(selectors).build()), "@ReadOnly\n"));
            assertEquals(List.of("fullName", "full_name"),
                    fieldsAnnotatedWith(generate(config.readOnlyFields(null).nonUpdatableFields(selectors).build()), "@NonUpdatable\n"));

            assertEquals(List.of("fullName"), fieldsAnnotatedWith(generate(config.nonUpdatableFields(null).idFields(List.of("full_name")).build()), "@Id\n"));
            assertEquals(List.of("fullName"), fieldsAnnotatedWith(generate(config.idFields(null).readOnlyFields(List.of("full_name")).build()), "@ReadOnly\n"));
        }

        @Test
        void aTypeArgumentSelectorExactlyNamingAFieldOrColumnSelectsOnlyThatOne() {
            String code = generateWithTypeArguments(argument("fullName", "A"));
            assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@Type(name = \"A\")\n"));
            assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@Type("));

            code = generateWithTypeArguments(argument("FULLNAME", "A"), argument("full_name", "B"));
            assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type(name = \"A\")\n"));
            assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@Type(name = \"B\")\n"));
        }

        @Test
        void aTypeArgumentSelectorNamingNothingExactlyFallsBackToTheColumnNameIgnoringCase() {
            String code = generateWithTypeArguments(argument("FullName", "A"), argument("OTHER", "B"));
            assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type(name = \"A\")\n"));
            assertEquals(List.of("other"), fieldsAnnotatedWith(code, "@Type(name = \"B\")\n"));
            assertEquals(List.of("fullname", "other"), fieldsAnnotatedWith(code, "@Type("));

            code = generateWithTypeArguments(argument("FullName", "A"), argument("fULLNAME", "B"));
            assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type(name = \"B\")\n"));
            assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type("));

            code = generateWithTypeArguments(argument("fULLNAME", "B"), argument("FullName", "A"));
            assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type(name = \"A\")\n"));
            assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type("));
        }

        @Test
        void anExactTypeArgumentTupleBeatsTheFallbackTuples() {
            String code = generateWithTypeArguments(argument("FullName", "A"), argument("fullname", "C"), argument("fULLNAME", "B"));
            assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type(name = \"C\")\n"));
            assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type("));

            code = generateWithTypeArguments(argument("FULLNAME", "D"), argument("FullName", "A"), argument("fULLNAME", "B"));
            assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type(name = \"D\")\n"));
            assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type("));

            code = generateWithTypeArguments(argument("FULLNAME", "D"), argument("fullname", "C"), argument("FullName", "A"));
            assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type(name = \"C\")\n"));

            code = generateWithTypeArguments(argument("FullName", "A"), argument("fullName", "E"));
            assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@Type(name = \"E\")\n"));
            assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type(name = \"A\")\n"));
        }
    }

    // ---- Additional class body field parsing, declarators & source-line scanning ----

    @Nested
    class FieldParsing {

        @SuppressWarnings("unchecked")
        private List<String> sourceCodeLines(final String source) throws Exception {
            final Method method = JdbcCodeGenerationUtil.class.getDeclaredMethod("getSourceCodeLines", String.class);
            method.setAccessible(true);
            return (List<String>) method.invoke(null, source);
        }

        private boolean invokeGenericTypePredicate(final String source, final int index) throws Exception {
            final Method method = JdbcCodeGenerationUtil.class.getDeclaredMethod("isGenericTypeArgumentStart", String.class, int.class);
            method.setAccessible(true);
            return (boolean) method.invoke(null, source, index);
        }

        static Stream<Arguments> constructorExclusionCases() {
            return Stream.of(Arguments.of("\n \n", true), Arguments.of(";", true), Arguments.of("int unfinished", false),
                    Arguments.of("private final String x;", false), Arguments.of("private static final int numbers @Label(\"x\\\"=y\") [] = { 1, 2 };", true),
                    Arguments.of("private String name @Label(\"first\\\"=last\") [], other;", false), Arguments.of("String value = \"unfinished", false),
                    Arguments.of("char ch = 'x\r\nprivate int count;", false),
                    Arguments.of("@Label(value = \"a\\\"=b\", names = { \"a\", \"b\" }) private String key, value;", false),
                    Arguments.of("private static final long version = 1L; /* note */", true),
                    Arguments.of("/** Version. @since 1 */\nprivate static final long version = 1L;", true),
                    Arguments.of("/**\n * Version.\n */\nprivate static final long version = 1L;", true),
                    Arguments.of("/* header\r\n */ private static final long version = 1L; // trailing", true),
                    Arguments.of("private static final long version = 1L; /* starts\n private String ghost;\n */", true),
                    Arguments.of("/* header\n */ private String note;", false), Arguments.of("/* a */ private String note; /* b */", false),
                    Arguments.of("private static final String S = \"\"\"\n  x\n  \"\"\"; private String note;", false),
                    Arguments.of("private static final String SQL = \"\"\"\n  SELECT * FROM t\n  \"\"\";", true),
                    Arguments.of("private final String note = \"\"\"\r\n  @Deprecated { private int ghost; } \\\"\"\"\r\n  \"\"\"; // c", true),
                    Arguments.of("private static final String A = \"\"\"\r  a\r  \"\"\", B = \"b\"; private static final long V = 1L;", true),
                    Arguments.of("// \"\"\"\nprivate static final String Q = \"\\\"\\\"\\\"\"; /* \"\"\" */", true),
                    Arguments.of("private static final String S = \"\"\"\n  x\n  \"\"\"\n  .strip();", true),
                    Arguments.of("/** doc */ @Deprecated private static final long version = 1L;", true),
                    Arguments.of("public static final String ADMIN = \"admin@example.com\";", true),
                    Arguments.of("public static final String TEMPLATE = \"{}\", OPEN = \"\\\"{\"; private static final char AT = '@', CLOSE = '}';", true),
                    Arguments.of("public static final String ADMIN = \"admin@example.com\"; @Deprecated private static final int N = 1;", true),
                    Arguments.of("private static final String[] NAMES = { \"a\" };", true), Arguments.of("private static final Runnable R = () -> { };", true));
        }

        static Stream<Arguments> instanceCreationDeclarations() {
            return Stream.of(Arguments.of("private Map<String, Integer> m = new @NonNull HashMap<String, Integer>(), n = null", List.of("m", "n")),
                    Arguments.of("String a = \"\"\"\n  @Example(value = 1), text\n  \"\"\", b = null", List.of("a", "b")),
                    Arguments.of("String a = /* @Note(value = 2) */ \"text\", b = \"done\"", List.of("a", "b")),
                    Arguments.of("String a @Tag(\"a\\\"b\") [] = new String[0], b @Tag(\"c\") []", List.of("a", "b")),
                    Arguments.of("@Label(value = \"a\\\"=b\", aliases = {\"x,y\", \"z\"}) String first = \"a\", second", List.of("first", "second")),
                    Arguments.of("private Map<String, Integer> m = new java.util.@Size(max = 3) HashMap<String, Integer>(), n", List.of("m", "n")),
                    Arguments.of("private Map<String, Integer> m = new @a.b.NonNull @Size(max = 3)HashMap<String, Integer>()", List.of("m")),
                    Arguments.of("private Gen g = new <String, Integer>Gen(), h = null", List.of("g", "h")),
                    Arguments.of("private Object o = new Outer<String, Long>.Inner<String, Integer>(), p", List.of("o", "p")),
                    Arguments.of("private Object o = new Outer<String, Long> . Inner<String, Integer>(), p", List.of("o", "p")),
                    Arguments.of("private Gen<String, Integer> g = new <Long> Gen<String, Integer>(), h = null", List.of("g", "h")),
                    Arguments.of("private Object o = new Outer<String>. @NonNull Inner<String, Integer>()", List.of("o")),
                    Arguments.of("private Object o = outer.new @NonNull Inner<String, Integer>()", List.of("o")),
                    Arguments.of("Map<@Flag(value = 2 > 1) String, Long> first = null, last", List.of("first", "last")),
                    Arguments.of("String first @Text(\")\") [] = new String[0], last @Flag(1 < 2) []", List.of("first", "last")),
                    Arguments.of("Object a = new @Text(\")\") Outer<@Flag(1 < 2) String>.Inner<String, Long>(), b", List.of("a", "b")),
                    Arguments.of("String a = \"@Flag(1 < 2)\", b = \"(x), @Tag\"", List.of("a", "b")),
                    Arguments.of("Object a = new " + Character.toString(0x10400) + "1<Integer, String>(), b", List.of("a", "b")),
                    Arguments.of("private boolean a = x < y, b = y > x", List.of("a", "b")),
                    Arguments.of("private boolean a = f(x) < y, b = y > x", List.of("a", "b")));
        }

        static Stream<Arguments> methodReferenceDeclarations() {
            return Stream.of(Arguments.of("java.util.function.Supplier<Object> s = Gen::<String, Integer>of", List.of("s")),
                    Arguments.of("java.util.function.Supplier<Object> s = Gen :: <String, Integer> of, t = null", List.of("s", "t")),
                    Arguments.of("java.util.function.Supplier<Object> s = this::<String, Integer>make, t = Gen<Long, Long>::<String, Integer>new",
                            List.of("s", "t")),
                    Arguments.of("java.util.function.IntFunction<java.util.Map<?, ?>[]> af = java.util.Map<?, ?>[]::new", List.of("af")),
                    Arguments.of("java.util.function.IntFunction<java.util.Map<?, ?>[]> af = java.util.Map<?, ?>[]::new, ag = null", List.of("af", "ag")),
                    Arguments.of("java.util.function.IntFunction<Map<?, ?>[][]> af = Map<?, ?> [] [ ] :: new, ag", List.of("af", "ag")),
                    Arguments.of("java.util.function.IntFunction<Map<?, ?>[][]> af = Map<?, ?> @NonNull [] @Size(max = 3) []::new, ag", List.of("af", "ag")),
                    Arguments.of("Object af = Map<@Flag(1 < 2) ?, ?> @Text(\")\") []::new, ag", List.of("af", "ag")),
                    Arguments.of("boolean a = x < y, b = y > x", List.of("a", "b")),
                    Arguments.of("boolean a = x < y, b = y > z[0], c = Objects::isNull == null", List.of("a", "b", "c")),
                    Arguments.of("boolean a = x < y[0], b = y[1] > x", List.of("a", "b")),
                    Arguments.of("boolean a = x < y, b = \">::\".isEmpty()", List.of("a", "b")),
                    Arguments.of("ToIntFunction<Outer<String, Long>.Inner> a = Outer<String, Long>.Inner::size, b", List.of("a", "b")), Arguments
                            .of("java.util.function.Supplier<Object> s = a < b ? Gen::of : Gen::<String, Integer>of, t = c > d ? null : s", List.of("s", "t")));
        }

        @ParameterizedTest
        @MethodSource("constructorExclusionCases")
        void generatedConstructorReflectsTheAdditionalFields(final String source, final boolean omitConstructor) {
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .excludedFields(List.of("id", "created_at", "status"))
                    .generateBuilder(true)
                    .additionalClassBodySource(source)
                    .build();

            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
            assertEquals(omitConstructor, !code.contains("@AllArgsConstructor"), code);
        }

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

        @Test
        void getSourceCodeLines_keepsCodeAfterTheStatementOfATextBlock() throws Exception {
            assertEquals(List.of("private String t = \"\"\"", "  private List<String> tags;", "private int after;"),
                    sourceCodeLines("private String t = \"\"\"\n  a; b \\\"\"\"\n  \"\"\".strip(); private List<String> tags;\nprivate int after;"));
            assertEquals(List.of("x = \"\"\"", " .strip(); private int y;"), sourceCodeLines("x = \"\"\"\n a\n \"\"\"\n .strip(); private int y;"));
            assertEquals(List.of("a = \"\"\"", "  private String b = \"\"\"", "  private int c;"),
                    sourceCodeLines("a = \"\"\"\n x\n \"\"\"; private String b = \"\"\"\n y\n \"\"\"; private int c;"));
        }

        @Test
        void getSourceCodeLines_keepsCodeAfterATextBlockStatementEndingAtALowerDepth() throws Exception {
            final String arrayInitializer = "private static final String[] A = {\"\"\"\n x\n \"\"\"}; private List<String> tags;";
            assertEquals(List.of("private static final String[] A = {\"\"\"", "  private List<String> tags;"), sourceCodeLines(arrayInitializer));

            final String anonymousClass = "private Runnable r = new Runnable() {\n public void run() { String s = \"\"\"\n x\n \"\"\"; } }; private Set<String> s;";
            assertEquals(List.of("private Runnable r = new Runnable() {", " public void run() { String s = \"\"\"", "  } }; private Set<String> s;",
                    "  private Set<String> s;"), sourceCodeLines(anonymousClass));

            final String lambda = "private Runnable r = () -> { run(\"\"\"\n x\n \"\"\"); run(); }; private Map<String, String> m; int n;";
            assertEquals(List.of("private Runnable r = () -> { run(\"\"\"", "  run(); }; private Map<String, String> m; int n;",
                    "  private Map<String, String> m; int n;"), sourceCodeLines(lambda));

            final String methodInNestedClass = "static class Nested {\n String m() { return \"\"\"\n x\n \"\"\"; } private List<String> tags;\n}";
            assertEquals(List.of("static class Nested {", " String m() { return \"\"\"", "  } private List<String> tags;", "  private List<String> tags;", "}"),
                    sourceCodeLines(methodInNestedClass));
        }

        @Test
        void getSourceCodeLines_splitsAtCarriageReturnsAlone() throws Exception {
            assertEquals(List.of("// c", "private List<String> a;", "private int b;"), sourceCodeLines("// c\rprivate List<String> a;\rprivate int b;"));
            assertEquals(List.of("/* c", "  private List<String> a;"), sourceCodeLines("/* c\r */ private List<String> a;"));
            assertEquals(List.of("s = \"\"\"", "  private List<String> a;"), sourceCodeLines("s = \"\"\"\r x\r \"\"\"; private List<String> a;"));
        }

        @Test
        void splitJavaFieldDeclarations_ignoresSemicolonsInLiterals() throws Exception {
            final Method method = JdbcCodeGenerationUtil.class.getDeclaredMethod("splitJavaFieldDeclarations", String.class);
            method.setAccessible(true);
            final String source = "a = \"x;\\\"y\"; b = ';';";

            @SuppressWarnings("unchecked")
            final List<String> declarations = (List<String>) method.invoke(null, source);

            assertEquals(2, declarations.size());
            assertEquals("a = \"x;\\\"y\"", declarations.get(0));
            assertEquals("b = ';'", declarations.get(1));
        }

        @Test
        void splitJavaDeclaratorsHandlesParenthesesInsideAnnotationStringAndCharLiterals() throws Exception {
            final Method method = JdbcCodeGenerationUtil.class.getDeclaredMethod("splitJavaDeclarators", String.class);
            method.setAccessible(true);
            assertEquals(List.of("Object a = new @Tag  Pair<String, Integer>()", "b"),
                    method.invoke(null, "Object a = new @Tag(\"(\") Pair<String, Integer>(), b"));
            assertEquals(List.of("Object a = new @Tag  Pair<String, Integer>()", "b"),
                    method.invoke(null, "Object a = new @Tag('(') Pair<String, Integer>(), b"));
        }

        @Test
        void parseAdditionalFields_ignoresSemicolonsInCommentsBetweenDeclarations() throws Exception {
            final Method method = JdbcCodeGenerationUtil.class.getDeclaredMethod("parseAdditionalFields", List.class);
            method.setAccessible(true);
            final String line = "private String a = \"/* ; */\"; /* ; private int ghost; */ private int b /* ; */ = 1; // ; private int ghost;";

            assertEquals(List.of(Tuple.of("String", "a"), Tuple.of("int", "b")), method.invoke(null, List.of(line)));
        }

        @Test
        void parseAdditionalFields_handlesTabSeparatedVisibilityAndFieldModifiers() throws SQLException {
            setupFullGenerateEntityClassMock();
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .additionalClassBodySource(
                            "static class Nested {\n" + "\tprivate\tList<String> tags;\n" + "\tprotected\tstatic\tfinal\tMap<String, Integer> counts = null;\n"
                                    + "\tpublic\ttransient\tvolatile\tSet<String>\tflags;\n" + "}")
                    .build();

            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

            assertTrue(code.contains("import java.util.List;"), code);
            assertTrue(code.contains("import java.util.Map;"), code);
            assertTrue(code.contains("import java.util.Set;"), code);
        }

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
            assertCompilesWithLombok(dir, "OrderHistoryInstanceOf", code);
        }

        @Test
        void fieldScanAllowsLaterVisibilityModifiersAndSkipsOrdinaryStatements() throws Exception {
            final Method parse = JdbcCodeGenerationUtil.class.getDeclaredMethod("parseAdditionalFields", List.class);
            parse.setAccessible(true);
            final List<String> lines = List.of("counts.clear();", "return \"private int ignored;\";", "int publicCount;", "int a; private int first;",
                    "int b; protected long second;", "int c; public String third;");
            final List<?> fields = (List<?>) parse.invoke(null, lines);
            assertEquals(List.of(Tuple.of("int", "first"), Tuple.of("long", "second"), Tuple.of("String", "third")), fields);
        }

        @Test
        void textBlockClosingLineEmitsOnlyCodeAtDeclarationBoundaries() throws Exception {
            final String method = "@Label(\"\"\"";
            final String body = method + "\n x\n \"\"\") void text() {}";
            for (final String declaration : List.of("@Deprecated int count;", "instanceofFoo field;")) {
                final String tail = " /* next */ " + declaration;
                assertEquals(List.of(method, " " + tail), sourceCodeLines(body + tail));
            }
            for (final String comment : List.of(" // nothing follows", " /* comment */   ", " /* first */ // last")) {
                assertEquals(List.of(method), sourceCodeLines(body + comment));
                assertEquals(List.of("String text = \"\"\""), sourceCodeLines("String text = \"\"\"\n x\n \"\"\";" + comment));
            }
            assertEquals(List.of("String text = \"\"\""), sourceCodeLines("String text = \"\"\"\n unfinished\\"));
        }

        @Test
        void getSourceCodeLines_handlesExpressionTailsAndDeclarationsAfterClosingBrace(@TempDir final Path dir) throws Exception {
            setupFullGenerateEntityClassMock();

            final String arrayTailCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistoryArrayTail")
                            .additionalClassBodySource("static class Nested {\n" + "    String s = new String[] { \"\"\"\n" + "        x\n"
                                    + "        \"\"\" }[0]; private List<String> tags;\n" + "}")
                            .build());
            assertTrue(arrayTailCode.contains("import java.util.List;"), arrayTailCode);
            assertCompilesWithLombok(dir, "OrderHistoryArrayTail", arrayTailCode);

            final String concatTailCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistoryConcatTail")
                            .additionalClassBodySource("static class Nested {\n" + "    String s = new Object() { String m() { return \"\"\"\n" + "        x\n"
                                    + "        \"\"\"; } } + \"\"; private List<String> tags;\n" + "}")
                            .build());
            assertTrue(concatTailCode.contains("import java.util.List;"), concatTailCode);
            assertCompilesWithLombok(dir, "OrderHistoryConcatTail", concatTailCode);

            final String declAfterBraceCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistoryDeclAfterBrace")
                            .additionalClassBodySource("static class Nested {\n" + "    String m() { return \"\"\"\n" + "        x\n"
                                    + "        \"\"\"; } int a = 1; private List<String> tags;\n" + "}")
                            .build());
            assertTrue(declAfterBraceCode.contains("import java.util.List;"), declAfterBraceCode);
            assertCompilesWithLombok(dir, "OrderHistoryDeclAfterBrace", declAfterBraceCode);

            final String multiDeclAfterBraceCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistoryMultiDeclAfterBrace")
                            .additionalClassBodySource("static class Nested {\n" + "    String m() { return \"\"\"\n" + "        x\n"
                                    + "        \"\"\"; } int a = 1; int b = 2; private List<String> tags;\n" + "}")
                            .build());
            assertTrue(multiDeclAfterBraceCode.contains("import java.util.List;"), multiDeclAfterBraceCode);
            assertCompilesWithLombok(dir, "OrderHistoryMultiDeclAfterBrace", multiDeclAfterBraceCode);

            final String declAfterSemicolonCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistoryDeclAfterSemicolon")
                            .additionalClassBodySource("static class Nested {\n" + "    String s = \"\"\"\n" + "        x\n"
                                    + "        \"\"\"; int a = 1; private List<String> tags;\n" + "}")
                            .build());
            assertTrue(declAfterSemicolonCode.contains("import java.util.List;"), declAfterSemicolonCode);
            assertCompilesWithLombok(dir, "OrderHistoryDeclAfterSemicolon", declAfterSemicolonCode);

            final String siblingMethodCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistorySiblingMethod")
                            .additionalClassBodySource("static class Nested {\n" + "    String m() { return \"\"\"\n" + "        x\n"
                                    + "        \"\"\"; } void n() {} private List<String> tags;\n" + "}")
                            .build());
            assertTrue(siblingMethodCode.contains("import java.util.List;"), siblingMethodCode);
            assertCompilesWithLombok(dir, "OrderHistorySiblingMethod", siblingMethodCode);

            final String siblingPublicMethodCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistorySiblingPublicMethod")
                            .additionalClassBodySource("static class Nested {\n" + "    String m() { return \"\"\"\n" + "        x\n"
                                    + "        \"\"\"; } public void n() {} private List<String> tags;\n" + "}")
                            .build());
            assertTrue(siblingPublicMethodCode.contains("import java.util.List;"), siblingPublicMethodCode);
            assertCompilesWithLombok(dir, "OrderHistorySiblingPublicMethod", siblingPublicMethodCode);

            final String siblingInitializerCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistorySiblingInitializer")
                            .additionalClassBodySource("static class Nested {\n" + "    String m() { return \"\"\"\n" + "        x\n"
                                    + "        \"\"\"; } {} private List<String> tags;\n" + "}")
                            .build());
            assertTrue(siblingInitializerCode.contains("import java.util.List;"), siblingInitializerCode);
            assertCompilesWithLombok(dir, "OrderHistorySiblingInitializer", siblingInitializerCode);

            final String annotatedMethodCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistoryAnnotatedMethod")
                            .additionalClassBodySource("@interface Label { String value(); }\n" + "static class Nested {\n" + "    @Label(\"\"\"\n"
                                    + "        x\n" + "        \"\"\") void m() {} private List<String> tags;\n" + "}")
                            .build());
            assertTrue(annotatedMethodCode.contains("import java.util.List;"), annotatedMethodCode);
            assertCompilesWithLombok(dir, "OrderHistoryAnnotatedMethod", annotatedMethodCode);
        }

        @ParameterizedTest
        @ValueSource(strings = { "new @Size (1 + (2 * 3)) Pair<String, Integer>()", "new @p . Mark(value = 4) @Other(true) Pair<String, Integer>()",
                "new Outer <Long> . Inner<String, Integer>()", "new <Long> Outer.Inner<String, Integer>()",
                "new   @p.Mark(7)   Outer . @q.Tag Inner<String, Integer>()", "new <Long>   @p.Mark Outer . Inner<String, Integer>()",
                "value instanceof @p.Mark (count = 1) Pair<String, Integer>", "Outer.Inner<String, Integer> @Marker [] :: new" })
        void isGenericTypeArgumentStart_skipsNestedAnnotationsAndEnclosingTypeArguments(final String declaration) throws Exception {
            final Method omitArguments = JdbcCodeGenerationUtil.class.getDeclaredMethod("omitJavaAnnotationArguments", String.class);
            omitArguments.setAccessible(true);
            final String source = (String) omitArguments.invoke(null, declaration);
            assertTrue(invokeGenericTypePredicate(source, source.lastIndexOf('<')), declaration);
        }

        @ParameterizedTest
        @ValueSource(strings = { "a < b > @", "a < b > @pkg.", "a < b > @pkg.7 [] ::new", "a < b > @A(\"unfinished) [] ::new",
                "a < b > @A(/* unfinished) [] ::new", "T> . Inner<Integer, Long>()", "a) Pair<Integer, Long>()" })
        void isGenericTypeArgumentStart_malformedTypeContextsDoNotBecomeMethodReferences(final String declaration) throws Exception {
            assertFalse(invokeGenericTypePredicate(declaration, declaration.indexOf('<')), declaration);
        }

        @ParameterizedTest
        @ValueSource(strings = { "@", "@@Tag int number", "@broken. String.", "@Ann(\"unfinished) int count", "@Ann(/* unfinished) int count", "int bad[4]",
                "int bad @Label(\"a\\\"=b\") [4]", "int unmatched]", "int a, String b", "private transient field", "protected abstract int count()" })
        void additionalBodyParser_skipsUnrecognizableMembersWithoutReturningPartialFields(final String source) throws Exception {
            final Method parser = JdbcCodeGenerationUtil.class.getDeclaredMethod("parseAdditionalBodyFieldMember", String.class);
            parser.setAccessible(true);

            assertEquals(List.of(), parser.invoke(null, source), source);
        }

        @Test
        void isGenericTypeArgumentStart_rejectsMissingOrInvalidTypeNames() throws Exception {
            assertFalse(invokeGenericTypePredicate("<", 0));
            assertFalse(invokeGenericTypePredicate("1 < 2", 2));
        }

        @Test
        void isGenericTypeArgumentStart_handlesQualifiedNamesAndNestedArguments() throws Exception {
            assertFalse(invokeGenericTypePredicate(" a . b <C>", " a . b <C>".indexOf('<')));
            assertTrue(invokeGenericTypePredicate("Type<A<B>, B>  ::method", "Type<A<B>, B>  ::method".indexOf('<')));
        }

        @ParameterizedTest
        @MethodSource("instanceCreationDeclarations")
        void parseAdditionalFieldDeclaration_keepsTypeArgumentsOfInstanceCreations(final String declaration, final List<String> expectedFieldNames)
                throws Exception {
            final Method method = JdbcCodeGenerationUtil.class.getDeclaredMethod("parseAdditionalFieldDeclaration", String.class);
            method.setAccessible(true);

            @SuppressWarnings("unchecked")
            final List<Tuple2<String, String>> fields = (List<Tuple2<String, String>>) method.invoke(null, declaration);

            assertEquals(expectedFieldNames, fields.stream().map(it -> it._2).toList());
            assertTrue(fields.stream().allMatch(it -> it._1.equals(fields.get(0)._1)));
        }

        @Test
        void parseAdditionalFieldDeclaration_keepsTypeArgumentsOfAGenericCallOnAnUnderscoreDigitClassName() throws Exception {
            final Method method = JdbcCodeGenerationUtil.class.getDeclaredMethod("parseAdditionalFieldDeclaration", String.class);
            method.setAccessible(true);

            @SuppressWarnings("unchecked")
            final List<Tuple2<String, String>> fields = (List<Tuple2<String, String>>) method.invoke(null,
                    "private Map<String, Integer> m = _1.<String, Integer>of(), n = null");

            assertEquals(List.of("m", "n"), fields.stream().map(it -> it._2).toList());

            assertTrue(invokeGenericTypePredicate("_1.<String>of()", 3));
            assertTrue(invokeGenericTypePredicate("__1_2.<String>of()", 6));
            assertFalse(invokeGenericTypePredicate("1. <x", 3));
            assertFalse(invokeGenericTypePredicate("1_000. <x", 7));
        }

        @ParameterizedTest
        @MethodSource("methodReferenceDeclarations")
        void parseAdditionalFieldDeclaration_keepsTypeArgumentsOfMethodReferences(final String declaration, final List<String> expectedFieldNames)
                throws Exception {
            final Method method = JdbcCodeGenerationUtil.class.getDeclaredMethod("parseAdditionalFieldDeclaration", String.class);
            method.setAccessible(true);

            @SuppressWarnings("unchecked")
            final List<Tuple2<String, String>> fields = (List<Tuple2<String, String>>) method.invoke(null, declaration);

            assertEquals(expectedFieldNames, fields.stream().map(it -> it._2).toList());
            assertTrue(fields.stream().allMatch(it -> it._1.equals(fields.get(0)._1)));
        }

        @Test
        void isGenericTypeArgumentStart_recognizesMethodReferenceTypeArguments() throws Exception {
            assertTrue(invokeGenericTypePredicate("Gen::<String, Integer>of", "Gen::<String, Integer>of".indexOf('<')));
            assertTrue(invokeGenericTypePredicate("Gen :: <String>of", "Gen :: <String>of".indexOf('<')));
            assertTrue(invokeGenericTypePredicate("Map<?, ?>[]::new", 3));
            assertTrue(invokeGenericTypePredicate("Map<?, ?> [ ] @A(1) [] :: new", 3));
            assertFalse(invokeGenericTypePredicate("a < b, c > [0]::new", 2));
            assertFalse(invokeGenericTypePredicate("a < b, c > d[0]", 2));
            assertFalse(invokeGenericTypePredicate("a < b, c > [", 2));
            assertFalse(invokeGenericTypePredicate("x ? y : z < w, c > d", "x ? y : z < w, c > d".indexOf('<')));
            assertFalse(invokeGenericTypePredicate("x ? y :< w", "x ? y :< w".indexOf('<')));
        }

        @ParameterizedTest
        @ValueSource(strings = { "private boolean first = SOURCE instanceof final Map<?, ?> m && m.isEmpty(), second;",
                "private boolean first = SOURCE instanceof final @Marker(1) Map<?, ?> m && m.isEmpty(), second;",
                "private boolean first = SOURCE instanceof final java.util.Map<?, ?> m\n    && m.isEmpty(), second;",
                "private boolean first = SOURCE instanceof Map<?, ?> m && m.isEmpty(), second;" })
        void typePatternKeepsItsTypeArguments(final String declaration) throws SQLException {
            setupFullGenerateEntityClassMock();
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().generateCopyMethod(true).additionalClassBodySource(declaration).build());

            final String copyMethod = code.substring(code.indexOf(" copy()"));
            assertTrue(copyMethod.contains("copy.first = this.first;"), code);
            assertTrue(copyMethod.contains("copy.second = this.second;"), code);
            assertEquals(1, code.split("copy\\.second", -1).length - 1, code);
        }
    }

    // ---- Body resolution (self-referencing fields, body builder class, escaped annotations, blank labels) ----

    @Nested
    class BodyResolution {

        private static final String ESCAPED_T = "\\u0054";

        @BeforeEach
        void setUpMetadata() throws SQLException {
            setupFullGenerateEntityClassMock();
        }

        private EntityCodeConfig waitFieldConfig(final String body) {
            return EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .generateBuilder(true)
                    .customFieldMappings(List.of(new FieldMapping("id", "wait", long.class)))
                    .additionalClassBodySource(body)
                    .build();
        }

        @Tag("integration")
        @ParameterizedTest
        @CsvSource(delimiter = '|', value = { "Record|private Record parent;", "Error|private java.util.List<Error> children;",
                "Error|private List<Error> children;", "Integer|private Integer extra;" })
        void additionalFieldsReferringToTheGeneratedClassAreAccepted(final String className, final String body, @TempDir final Path directory)
                throws IOException {
            final EntityCodeConfig config = EntityCodeConfig.builder().className(className).generateCopyMethod(true).additionalClassBodySource(body).build();

            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

            assertTrue(code.contains("public class " + className), code);
            assertTrue(code.contains(body), code);
            assertCompilesWithLombok(directory, className, code);
        }

        @Test
        void generatedFieldTypesShadowedByTheClassNameAreStillRejected() {
            final EntityCodeConfig config = EntityCodeConfig.builder().className("String").additionalClassBodySource("private String note;").build();

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
            assertTrue(
                    failure.getMessage()
                            .contains("Generated class name 'String' shadows java.lang.String, which the type of generated field 'status' refers to"),
                    failure.getMessage());
        }

        @Tag("integration")
        @Test
        void aQualifiedJavaLangTypeAndAnAnnotationStringDoNotReferToTheGeneratedClass(@TempDir final Path directory) throws IOException {
            final String body = "@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE) @interface Label { String value(); }";
            final String fieldType = "java.lang. @Label(\"Error\") Error";
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .className("Error")
                    .additionalClassBodySource(body)
                    .fieldTypeConverter((table, field, column, type) -> "status".equals(field) ? fieldType : type)
                    .build();

            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
            assertTrue(code.contains("private " + fieldType + " status;"), code);
            assertCompilesWithLombok(directory, "Error", code);
        }

        @Test
        void unqualifiedJavaLangTypeIsCheckedAsJavacReadsIt() {
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .className("Error")
                    .fieldTypeConverter((table, field, column, type) -> "status".equals(field) ? "java.util.List<Er" + (char) 0x200B + "ror>" : type)
                    .build();

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config));
            assertTrue(failure.getMessage().contains("shadows java.lang.Error"), failure.getMessage());
        }

        @Tag("integration")
        @Test
        void aGeneratedWaitFieldIsAcceptedWhenTheBodyDeclaresTheBuilderClass(@TempDir final Path directory) throws IOException {
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    waitFieldConfig("public static class OrderHistoryBuilder { public OrderHistoryBuilder wait(Long w) { return this; } }"));

            assertTrue(code.contains("private long wait;"), code);
            assertCompilesWithLombok(directory, "OrderHistory", code);
        }

        @Test
        void aGeneratedWaitFieldIsStillRejectedWithoutTheBodyBuilderClass() {
            for (final String body : List.of("private int other;", "public static class OtherBuilder { }",
                    "@SuppressWarnings(\"class OrderHistoryBuilder\") void m() { }")) {
                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                        () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, waitFieldConfig(body)), body);
                assertTrue(failure.getMessage()
                        .contains("Generated field 'wait' of type 'long' in entity class 'OrderHistory' causes Lombok @Builder to generate "
                                + "Builder.wait(long), colliding with java.lang.Object.wait(long)"),
                        failure.getMessage());
            }

            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, waitFieldConfig(null)));
            assertTrue(failure.getMessage().contains("Builder.wait(long)"), failure.getMessage());
        }

        @Tag("integration")
        @Test
        void aUnicodeEscapedBodyAnnotationKeepsItsImport(@TempDir final Path directory) throws IOException {
            final String body = "@" + ESCAPED_T + "ype(name = \"String\") private String note;";
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource(body).build());

            assertTrue(code.contains("import com.landawn.abacus.annotation.Type;"), code);
            assertTrue(code.contains(body), code);
            assertCompilesWithLombok(directory, "OrderHistory", code);

            for (final String other : List.of("private String note = \"@" + ESCAPED_T + "ype\";", "private String note;")) {
                final String otherCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource(other).build());
                assertFalse(otherCode.contains("import com.landawn.abacus.annotation.Type;"), otherCode);
            }
        }

        @Test
        void aBlankLabelIsRejectedAndOnlyANullOrEmptyLabelFallsBackToTheName() throws SQLException {
            when(resultSetMetaData.getColumnLabel(3)).thenReturn(" ");
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, null));
            assertTrue(failure.getMessage().contains("Column at index 3 has a null or blank name/label"), failure.getMessage());

            for (final String emptyLabel : new String[] { "", null }) {
                when(resultSetMetaData.getColumnLabel(3)).thenReturn(emptyLabel);
                assertTrue(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, null).contains("private String status;"));
            }

            when(resultSetMetaData.getColumnLabel(3)).thenReturn(null);
            when(resultSetMetaData.getColumnName(3)).thenReturn("  ");
            failure = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, null));
            assertTrue(failure.getMessage().contains("Column at index 3 has a null or blank name/label"), failure.getMessage());
        }
    }

    // ---- Unicode-escaped additional class bodies ----

    @Nested
    class EscapedBody {

        private static final String QUOTE = "\\u0022";

        @BeforeEach
        void setUpMetadata() throws SQLException {
            setupFullGenerateEntityClassMock();
        }

        private EntityCodeConfig.EntityCodeConfigBuilder builder(final String className, final String body) {
            return EntityCodeConfig.builder().className(className).additionalClassBodySource(body);
        }

        @ParameterizedTest
        @ValueSource(strings = { "private Object equals;", "private Object equals[];", "private int other;\nprivate Object equals, more;" })
        void anObjectFieldNamedEqualsIsAcceptedInAClassNamedObject(final String body, @TempDir final Path directory) throws IOException {
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, builder("Object", body).generateBuilder(true).build());

            assertTrue(code.contains("public class Object"), code);
            assertTrue(code.contains(body), code);
            assertCompilesWithLombok(directory, "Object", code);
        }

        @Test
        void otherCollisionsAreStillRejected() {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history",
                    resultSet, builder("Object", "private long wait;").generateBuilder(true).build()));
            assertTrue(
                    failure.getMessage()
                            .contains("Additional field 'wait' of type 'long' in entity class 'Object' causes Lombok @Builder to generate Builder.wait(long)"),
                    failure.getMessage());

            failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, builder("Object", "private int Class;").build()));
            assertTrue(
                    failure.getMessage().contains("Additional field 'Class' of type 'int' in entity class 'Object' causes Lombok @Data to generate getClass()"),
                    failure.getMessage());

            for (final String className : List.of("Objects", "OrderHistory")) {
                failure = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                        builder(className, "private Object equals;").generateBuilder(true).build()));
                assertTrue(
                        failure.getMessage()
                                .contains("causes Lombok @Builder to generate Builder.equals(Object), colliding with java.lang.Object.equals(Object)"),
                        failure.getMessage());
            }
        }

        @Test
        void aStringLiteralDelimitedByEscapedQuotesIsAccepted(@TempDir final Path directory) throws IOException {
            final String body = "private String s = " + QUOTE + "a,b" + QUOTE + ";";
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    builder("OrderHistory", body).generateCopyMethod(true).build());

            assertTrue(code.contains(body), code);
            assertTrue(code.contains("copy.s = this.s;"), code);
            assertFalse(code.contains("copy.b"), code);
            assertCompilesWithLombok(directory, "OrderHistory", code);
        }

        @Test
        void theContentOfAStringLiteralDelimitedByEscapedQuotesGetsNoCopyAssignment(@TempDir final Path directory) throws IOException {
            final String body = "private String s = " + QUOTE + "; private long wait;" + QUOTE + ";";
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    builder("OrderHistory", body).generateCopyMethod(true).build());

            assertTrue(code.contains("copy.s = this.s;"), code);
            assertFalse(code.contains("copy.wait"), code);
            assertCompilesWithLombok(directory, "OrderHistory", code);
        }

        @Test
        void escapedNamesAndTypesAreRecognized(@TempDir final Path directory) throws IOException {
            final String body = "private int \\u0061bc;\nprivate \\u004cist<String> tags;";
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    builder("OrderHistory", body).generateCopyMethod(true).build());

            assertTrue(code.contains("copy.abc = this.abc;"), code);
            assertTrue(code.contains("import java.util.List;"), code);
            assertCompilesWithLombok(directory, "OrderHistory", code);
        }

        @Tag("integration")
        @Test
        void translatedBackslashesCountWhenDecidingWhetherToEndALineComment(@TempDir final Path directory) throws IOException {
            final String slash = "\\u005c";
            final String newline = "\\u000a";
            final String body = "// " + slash + newline + " private int direct;\n" + "// " + slash + "\\" + newline + " private int visible;\n" + "// " + slash
                    + "\\\\" + newline + " private int hidden;\n" + "// " + slash + slash + "\\" + newline + " private int alsoHidden;";
            final String source = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    builder("OrderHistory", body).generateCopyMethod(true).build());

            assertTrue(source.contains(body), source);
            assertTrue(source.contains("copy.direct = this.direct;"), source);
            assertTrue(source.contains("copy.visible = this.visible;"), source);
            assertFalse(source.contains("copy.hidden"), source);
            assertFalse(source.contains("copy.alsoHidden"), source);
            assertCompilesWithLombok(directory, "OrderHistory", source);
        }

        @Test
        void aMalformedEscapeDoesNotHideTheNextDeclaration() {
            final String body = "// incomplete \\uu00xz\nprivate int next;";
            final String generated = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    builder("OrderHistory", body).generateCopyMethod(true).build());

            assertTrue(generated.contains(body), generated);
            assertTrue(generated.contains("copy.next = this.next;"), generated);
        }

        @Test
        void aMalformedTranslatedDeclarationIsStillRejected() {
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, builder("OrderHistory", "private int a, \\u0031b;").build()));
            assertTrue(failure.getMessage().contains("Cannot parse field declaration in additionalClassBodySource"), failure.getMessage());
        }

        @Test
        void aConstantDelimitedByEscapedQuotesDropsAllArgsConstructorWithoutColumns(@TempDir final Path directory) throws IOException {
            final String body = "private static final String S = " + QUOTE + "a; b" + QUOTE + ";";
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    builder("OrderHistory", body).excludedFields(List.of("id", "created_at", "status")).build());

            assertFalse(code.contains("@AllArgsConstructor"), code);
            assertCompilesWithLombok(directory, "OrderHistory", code);

            final String withField = "private static final String S = \"x" + QUOTE + "; private int b; //\";";
            final String fieldCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    builder("OrderHistory", withField).generateBuilder(true).excludedFields(List.of("id", "created_at", "status")).build());

            assertTrue(fieldCode.contains("@AllArgsConstructor"), fieldCode);
            assertCompilesWithLombok(directory, "OrderHistory", fieldCode);
        }
    }

    // ---- Imports, header formatting, annotation parsing & field validation order ----

    @Nested
    class ImportsHeadersAndValidation {

        private static final String ZWSP = "\u200B";

        @BeforeEach
        void setUpMetadata() throws SQLException {
            setupFullGenerateEntityClassMock();
        }

        @Test
        void classNamesToImport_skipsNullBlankAndIgnorableOnlyAndTrimsEntries() {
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
        void classNamesToImport_paddedAndIgnorableEntriesStillTriggerCollisionAndCompetingFilter() {
            final EntityCodeConfig paddedCollision = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .classNamesToImport(List.of("  com.acme.OrderHistory  "))
                    .build();
            assertTrue(
                    assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, paddedCollision))
                            .getMessage()
                            .contains("collides with the imported type 'com.acme.OrderHistory'"));

            final EntityCodeConfig spacedDotCollision = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .classNamesToImport(List.of("com.acme . OrderHistory"))
                    .build();
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, spacedDotCollision)).getMessage()
                            .contains("collides with the imported type 'com.acme.OrderHistory'"));

            final EntityCodeConfig staticTabImport = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .classNamesToImport(List.of("static\tcom.acme.Constants.OrderHistory"))
                    .build();
            final String staticCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, staticTabImport);
            assertTrue(staticCode.contains("import static\tcom.acme.Constants.OrderHistory;"), staticCode);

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
        void classNamesToImport_isSimpleNameImportedFromElsewhereHandlesSpaceAfterDot() {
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
        void classNamesToImport_deduplicatesAgainstLombokAndSelectedJavaxPersistenceImports() {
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

            final EntityCodeConfig builderDisabled = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .generateBuilder(false)
                    .classNamesToImport(List.of("lombok.Builder"))
                    .build();
            final String disabledCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, builderDisabled);
            assertEquals(1, countOccurrences(disabledCode, "import lombok.Builder;"), disabledCode);
        }

        @Test
        void annotationParsing_handlesCommentsAndTextBlocksInsideAnnotationNameAndArguments() {
            final EntityCodeConfig obscuredByCommentedAnno = EntityCodeConfig.builder()
                    .className("com")
                    .fieldTypeConverter((table, field, col,
                            type) -> "status".equals(field) ? "@com /* ( */ . /* c */ acme.MyAnno /* ( */ (value = /* ) */ \"\"\"\n ) \n\"\"\") String" : type)
                    .build();
            final IllegalArgumentException obscured = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, obscuredByCommentedAnno));
            assertTrue(obscured.getMessage().contains("obscures the package"), obscured.getMessage());

            final EntityCodeConfig validCommentedAnno = EntityCodeConfig.builder()
                    .className("com")
                    .fieldTypeConverter((table, field, col,
                            type) -> "status".equals(field) ? "@org /* ( */ .acme.Tag(/* ) */\n // )\n value = \"\"\"\n ) com.ignored \n\"\"\") String" : type)
                    .build();
            final String validCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, validCommentedAnno);
            assertTrue(validCode.contains("private @org /* ( */ .acme.Tag("), validCode);

            final EntityCodeConfig trailingLineComment = EntityCodeConfig.builder()
                    .className("com")
                    .fieldTypeConverter((table, field, col, type) -> "status".equals(field) ? "String @org.Tag // )" : type)
                    .build();
            assertTrue(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, trailingLineComment).contains("String @org.Tag // ) status;"));

            final EntityCodeConfig commentedLombokAnno = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .generateBuilder(true)
                    .additionalClassBodySource("@/* c */ lombok /* ( */ . /* c */ Getter(lombok.AccessLevel.NONE) private Object Class;")
                    .build();
            assertTrue(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, commentedLombokAnno).contains("private Object Class;"));
        }

        @Test
        void javaUtilAutoImport_skipsMemberAfterParameterizedDotAndClassOrMemberTypeNames() {
            final EntityCodeConfig qualifiedAfterGeneric = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .additionalClassBodySource("private Outer<List<String>>.Optional<Map<String, Integer>> field;")
                    .build();
            final String code1 = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, qualifiedAfterGeneric);
            assertFalse(code1.contains("import java.util.Optional;"), code1);
            assertTrue(code1.contains("import java.util.List;"), code1);
            assertTrue(code1.contains("import java.util.Map;"), code1);

            final EntityCodeConfig classNamedMap = EntityCodeConfig.builder()
                    .className("Map")
                    .additionalClassBodySource("public static class Inner<T> {}\nprivate Map.Inner<String> inner;")
                    .build();
            final String code2 = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, classNamedMap);
            assertFalse(code2.contains("import java.util.Map;"), code2);
            assertTrue(code2.contains("public class Map {"), code2);

            final EntityCodeConfig nestedList = EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .additionalClassBodySource("public static class List<T> {}\nprivate List<String> customList;")
                    .build();
            final String code3 = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, nestedList);
            assertFalse(code3.contains("import java.util.List;"), code3);
        }

        @Test
        void mapColumnClassName_mapsBlankConverterResultToObject() {
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .fieldTypeConverter((table, field, col, type) -> "status".equals(field) ? "   \t  " : type)
                    .build();

            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);

            assertTrue(code.contains("private java.lang.Object status;"), code);
        }

        @Test
        void generateEntityClass_validatesFieldNameBeforeDuplicateCheckAndTypeConverter() {
            final AtomicInteger converterInvocations = new AtomicInteger();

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

            final EntityCodeConfig invalidWithPrivateType = EntityCodeConfig.builder()
                    .packageName("com.other")
                    .customFieldMappings(List.of(new FieldMapping("status", "class", TestEntity.class)))
                    .build();
            final IllegalArgumentException ex3 = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, invalidWithPrivateType));
            assertTrue(ex3.getMessage().contains("is not a valid Java identifier"), ex3.getMessage());
        }

        @Test
        void generatedHeader_hasConsistentSingleBlankLineAfterPackageAcrossAllImportCombinations() {
            final String javaxCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .packageName("com.example.entity")
                            .tableAnnotationClass(javax.persistence.Table.class)
                            .columnAnnotationClass(javax.persistence.Column.class)
                            .build());
            assertTrue(javaxCode.startsWith("package com.example.entity;\n\nimport javax.persistence."), javaxCode);

            final String javaUtilCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().packageName("com.example.entity").additionalClassBodySource("private List<String> tags;").build());
            assertTrue(javaUtilCode.startsWith("package com.example.entity;\n\nimport java.util.List;\n\nimport com.landawn.abacus."), javaUtilCode);

            final String requestedJakartaCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().packageName("com.example.entity").classNamesToImport(List.of("jakarta.persistence.Entity")).build());
            assertTrue(requestedJakartaCode.startsWith("package com.example.entity;\n\nimport com.landawn.abacus."), requestedJakartaCode);
            assertFalse(requestedJakartaCode.contains("\n\n\n"), requestedJakartaCode);

            final String jakartaCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .packageName("com.example.entity")
                            .tableAnnotationClass(jakarta.persistence.Table.class)
                            .columnAnnotationClass(jakarta.persistence.Column.class)
                            .build());
            assertTrue(jakartaCode.startsWith("package com.example.entity;\n\nimport jakarta.persistence."), jakartaCode);

            final String unnamedCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").build());
            assertTrue(unnamedCode.startsWith("import com.landawn.abacus."), unnamedCode);
        }

        @Test
        void explicitIdImportStaysInTheBuiltInGroupWhenNoIdIsEmitted() {
            final String abacusCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .packageName("com.example.entity")
                            .className("OrderHistory")
                            .classNamesToImport(List.of("com.landawn.abacus.annotation.Id", "com.acme.CustomType"))
                            .build());
            assertFalse(abacusCode.contains("    @Id\n"), abacusCode);
            assertTrue(abacusCode.startsWith(
                    "package com.example.entity;\n\n" + "import com.landawn.abacus.annotation.Column;\n" + "import com.landawn.abacus.annotation.Id;\n"
                            + "import com.landawn.abacus.annotation.Table;\n\n" + "import com.acme.CustomType;\n\n" + "import lombok.AllArgsConstructor;\n"),
                    abacusCode);
            assertEquals(1, countOccurrences(abacusCode, "import com.landawn.abacus.annotation.Id;"), abacusCode);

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
            assertTrue(jakartaCode.startsWith("package com.example.entity;\n\nimport jakarta.persistence.Column;\nimport jakarta.persistence.Id;\n"
                    + "import jakarta.persistence.Table;\n\nimport com.acme.CustomType;\n\nimport lombok.AllArgsConstructor;\n"), jakartaCode);
            assertEquals(1, countOccurrences(jakartaCode, "import jakarta.persistence.Id;"), jakartaCode);

            final String mixedFamilyCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .packageName("com.example.entity")
                            .className("OrderHistory")
                            .idAnnotationClass(jakarta.persistence.Id.class)
                            .classNamesToImport(List.of("jakarta.persistence.Id"))
                            .build());
            assertTrue(mixedFamilyCode.startsWith("package com.example.entity;\n\nimport jakarta.persistence.Id;\n\n"
                    + "import com.landawn.abacus.annotation.Column;\nimport com.landawn.abacus.annotation.Table;\n\nimport lombok.AllArgsConstructor;\n"),
                    mixedFamilyCode);
            assertEquals(1, countOccurrences(mixedFamilyCode, "import jakarta.persistence.Id;"), mixedFamilyCode);
        }

        // ---- Coverage edge cases: imports, body scanning, declarators, annotations & shadowing ----

        @Test
        void normalizeImportEntryAndEmptySrcDirAndPackageNameEdgeCases() {
            // Exercises "static" alone, "staticpkg.*", multiple spaces after static & around '.',
            // non-dot-adjacent internal spaces, empty srcDir, and empty/null packageName.
            final String code1 = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .srcDir("")
                            .packageName("")
                            .className("OrderHistory")
                            .classNamesToImport(List.of("static", "staticpkg.Helper", "static   com.acme . Helper", "com.acme.Foo   bar", "Table"))
                            .build());
            assertTrue(code1.contains("import static;"), code1);
            assertTrue(code1.contains("import staticpkg.Helper;"), code1);
            assertTrue(code1.contains("import static   com.acme . Helper;"), code1);
            assertTrue(code1.contains("import com.acme.Foo   bar;"), code1);
            assertTrue(code1.contains("import Table;"), code1);

            final String code2 = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().packageName(null).className("OrderHistory").build());
            assertTrue(code2.contains("public class OrderHistory {"), code2);
        }

        @Test
        void jsonXmlConfigIgnoredFieldsOnlyCommasOmitsIgnoredFieldsAttribute() {
            final EntityCodeConfig.JsonXmlConfig jsonXml = EntityCodeConfig.JsonXmlConfig.builder().ignoredFields(" , , ").build();
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").jsonXmlConfig(jsonXml).build());

            assertTrue(code.contains("@JsonXmlConfig()"), code);
            assertFalse(code.contains("ignoredFields"), code);
        }

        @Test
        void additionalBodyScanning_unicodeEscapesIgnorablesCommentsLiteralsAndMembers() {
            // Unicode escapes: uppercase/lowercase hex, non-hex boundaries ('/', ':', 'G', 'g'), short backslash-u12, trailing backslash-u and backslash.
            final String unicodeBody = "// \\u004A \\u004f \\u000/ \\u000: \\u000G \\u000g \\u12\nprivate int ok = 10 / 2;";
            assertTrue(JdbcCodeGenerationUtil
                    .generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource(unicodeBody).build())
                    .contains("private int ok = 10 / 2;"));
            assertTrue(JdbcCodeGenerationUtil
                    .generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource("// \\u0041 \\u").build())
                    .contains("public class OrderHistory {"));
            assertTrue(JdbcCodeGenerationUtil
                    .generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource("// \\u0041 \\").build())
                    .contains("public class OrderHistory {"));

            // Identifier-ignorable char with escaped string, unterminated literals at \n, \r, and EOF.
            final String ignorableWithLiterals = "private String s\u200B = \"a\\\"b\";\n// x\nprivate String u1 = \"unterm\nprivate String u2 = \"unterm\rprivate String u3 = \"unterm";
            assertTrue(JdbcCodeGenerationUtil
                    .generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource(ignorableWithLiterals).build())
                    .contains("public class OrderHistory {"));

            // splitTopLevelJavaMembers & blankJavaStringLiterals edge cases: escaped quote & char literal in body,
            // blank member ';', native method, malformed member, unmatched ')' and '}', trailing '\' in string, trailing '/'.
            final String mixedMembers = ";\npublic native void ping();\n@Ann(\"a\\\"b\") void m() { String x = \"a\\\"b\"; char c = 'q'; }\n"
                    + "void u() {}\nprivate ;\nprivate int { };\nint a = 1; ) }\nString bad = \"unterm\n;\nString bad2 = \"unterm\r;\nString bad3 = \"eof\\";
            assertTrue(JdbcCodeGenerationUtil
                    .generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource(mixedMembers).build())
                    .contains("public class OrderHistory {"));

            // Trailing '/' at EOF and unclosed block comment ending with '*' at EOF.
            assertTrue(JdbcCodeGenerationUtil
                    .generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource("int x = 10 /").build())
                    .contains("public class OrderHistory {"));
            assertTrue(JdbcCodeGenerationUtil
                    .generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource("/* *").build())
                    .contains("public class OrderHistory {"));
            assertTrue(JdbcCodeGenerationUtil
                    .generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource("@Ann(\"unterm").build())
                    .contains("public class OrderHistory {"));
        }

        @Test
        void additionalBodyScanning_annotationsParameterizedTypesAndTextBlocks() {
            // containsUnqualifiedAnnotation: dotted non-member when memberTypes == null (@ReadOnly.Foo alone -> no ReadOnly import).
            final String dottedReadOnlyCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource("@ReadOnly.Foo\nprivate String d;").build());
            assertFalse(dottedReadOnlyCode.contains("import com.landawn.abacus.annotation.ReadOnly;"), dottedReadOnlyCode);

            // containsUnqualifiedAnnotation: whitespace after '@', '@ @', identifier suffix, and memberTypes on class Builder.
            final String bodyAnnotations = "@ ReadOnly\nprivate String a;\n@ @ReadOnly\nprivate String b;\n@ReadOnlyExtra\nprivate String c;\nint ratio = 10 / 2;";
            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource(bodyAnnotations).build());
            assertTrue(code.contains("import com.landawn.abacus.annotation.ReadOnly;"), code);

            final String builderBody = "public static @interface Marker {}\n@Builder.Marker\nprivate int m;";
            final String builderClassCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("Builder").generateBuilder(false).additionalClassBodySource(builderBody).build());
            assertFalse(builderClassCode.contains("import lombok.Builder;"), builderClassCode);

            final String builderDefaultBody = "@Builder.Default\nprivate int m = 1;";
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("Builder").generateBuilder(false).additionalClassBodySource(builderDefaultBody).build()));

            // getParameterizedTypeFirstNameSegments: whitespace around '.', '<', qualified tail, trailing '.' after identifier,
            // and stripJavaTypeComments + skipJavaLiteral (char literal, escaped quote, unclosed literal, \r / \n / EOF line comments).
            final String genericBody = "private java . util . Map <String, List<String>> m1;\n" + "private Outer<String>.Inner<Integer> m2;\n"
                    + "private Map<String, Object>.Entry m3;\n" + "private List<String>.Foo. m4;\n" + "private Map<String, Integer> Bar m5;";
            final String genericCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .classNamesToImport(List.of("com.acme.Foo // eof", "com.acme.Bar // cr\r"))
                            .additionalClassBodySource(genericBody)
                            .build());
            assertTrue(genericCode.contains("import java.util.List;"), genericCode);
            assertTrue(genericCode.contains("import java.util.Map;"), genericCode);

            // getSourceCodeLines: text block closing followed by nested braces '{ { } }' on same line, unmatched '}',
            // and stripJavaTypeComments with char literal '/' and \r line comment.
            final String textBlockBody = "private String tb = \"\"\"\n  hello\n  \"\"\" + new Object() { int a() { return 1; } };\n}\n"
                    + "private int a = 10 / 2;;\n" + "private Runnable r = () -> { int y = 1; };\n"
                    + "private int arr = foo(new int[1], new Runnable() { public void run() { int z = 1; } });";
            assertTrue(
                    JdbcCodeGenerationUtil
                            .generateEntityClass("order_history", resultSet,
                                    EntityCodeConfig.builder()
                                            .className("OrderHistory")
                                            .additionalClassBodySource(textBlockBody)
                                            .fieldTypeConverter((t, f, c, type) -> "status".equals(f) ? "@Ann('/') String // note\r" : type)
                                            .build())
                            .contains("@Ann('/') String // note\r status;"));
        }

        @Test
        void additionalBodyScanning_malformedModifiersAnnotationsAndFieldDeclarators() {
            // stripLeadingVisibilityModifier and parseAdditionalFields branches.
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource("private final ;").build()));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource("private @Foo;").build()));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource("private int a, String b;").build()));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource("private int eq4[x = 1];").build()));
            assertTrue(JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, EntityCodeConfig.builder()
                    .className("OrderHistory")
                    .additionalClassBodySource(
                            "private @123 int x;\nprivate @123 int malformedAnn = foo();\nprivate Map<A=B> badEq;\nprivate a{x = 1} c;\nprivate a(b) c;")
                    .build()).contains("public class OrderHistory {"));

            // Non-field lines ignored by stripLeadingVisibilityModifier ('private;', 'private.x;', 'private final[] x;').
            final String nonFields = "private;\nprivate.x;\nprivate @Ann(\"a\\\"b\") int ok;\nprivate @Ann(\"unclosed\n) int u1;\nprivate @Ann(\"unclosed\r) int u2;";
            assertTrue(JdbcCodeGenerationUtil
                    .generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource(nonFields).build())
                    .contains("public class OrderHistory {"));
            assertTrue(JdbcCodeGenerationUtil
                    .generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource("private @Ann(\"eof").build())
                    .contains("public class OrderHistory {"));
        }

        @Test
        void additionalBodyScanning_declaratorsGenericsInitializersAndNumericDots() {
            // Exercises splitJavaDeclarators, omitJavaAnnotationArguments, isGenericTypeArgumentStart,
            // isNumericLiteralDot, skipTypeAnnotationsBackward, skipTypeArgumentsBackward, stripJavaInitializer.
            final String declaratorBody = String.join("\n",
                    "private int a = foo(1 < 2, 3 > 1), b = arr[1 < 2 ? 0 : 1], c = new int[]{ 1 < 2 ? 1 : 0, 2 > 1 ? 2 : 0 };",
                    "private Object o1 = foo(x = 1), o2 = arr[x = 1], o3 = new Object(){ int z = 1; };",
                    "private int s1 = foo(a; b), s2 = arr[a; b], s3 = arr[a, b];",
                    "private java.util.Map<String, java.util.List<Integer>> m = new java.util.HashMap<String, java.util.List<Integer>>();",
                    "private Object mGt = new java.util.HashMap<A, (1 > 0), [1 > 0], {1 > 0}>();",
                    "private java.util.List<@Ann(\"x\") String> str = \"hello\" + 'a';", "private java.util.List<@123 String> badA = foo();",
                    "private boolean b1 = flag ? x : < 1;", "private Object g0 = new <String> Outer<Integer>();",
                    "private Object g1 = new Outer <String> . Inner<Integer>();", "private Object g2 = > . Mid . Inner<Integer>();",
                    "private Object g2b = > Inner<Integer>();", "private boolean b2 = a < c;", "private boolean b3 = x < \"hi\".length();",
                    "private boolean b4 = x < 'a';", "private Object g3 = Outer<String, Integer>.@Ann Inner::toString;", "private boolean b5 = a < b > .5;",
                    "private boolean b6 = a < b > .;", "private boolean b7 = a < b > :;", "private int b8 = a < b > : 1;",
                    "private Object n1 = _.<String>of();", "private Object n2 = _1.<String>of();", "private Object n3 = Type1.<String>of();",
                    "private boolean n4 = 1. < 2;", "private Object a1 = new @pkg . Ann Foo<String>();",
                    "private Object a2 = new Outer<List<String>>.Inner<Integer>();", "private @Ann(\"x=y\") int eq0;", "private @Ann('=') int eq1;",
                    "private @Ann(a = { 1 }) int eq2 = 1;", "private int eq3 = arr[x = 1];");

            final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").generateCopyMethod(true).additionalClassBodySource(declaratorBody).build());

            assertTrue(code.contains("copy.g1 = this.g1;"), code);
            assertTrue(code.contains("copy.a2 = this.a2;"), code);
            assertTrue(code.contains("copy.eq1 = this.eq1;"), code);
        }

        @Test
        void checkGeneratedAnnotationClass_lambdaConstantInvalidMembersAndUntargetedAnnotation() {
            // Lambda in constant initializer generates a private static synthetic method -> ignored.
            final String okCode = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder()
                            .className("OrderHistory")
                            .columnAnnotationClass(LambdaConstantColumn.class)
                            .idAnnotationClass(UntargetedId.class)
                            .idFields(List.of("id"))
                            .build());
            assertTrue(okCode.contains("LambdaConstantColumn(name = \"id\")"), okCode);
            assertTrue(okCode.contains("UntargetedId"), okCode);

            // Wrong return type for supplied member 'name'.
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                    EntityCodeConfig.builder().className("OrderHistory").columnAnnotationClass(IntNameColumn.class).build()));

            // Required member on idAnnotationClass (suppliedStringMember == null -> "no arguments").
            final IllegalArgumentException idEx = assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history",
                    resultSet, EntityCodeConfig.builder().className("OrderHistory").idAnnotationClass(RequiredMemberId.class).build()));
            assertTrue(idEx.getMessage().contains("no arguments"), idEx.getMessage());

            // Extra required member on columnAnnotationClass (suppliedStringMember == "name" -> "'name'").
            final IllegalArgumentException colEx = assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder().className("OrderHistory").columnAnnotationClass(ExtraRequiredColumn.class).build()));
            assertTrue(colEx.getMessage().contains("'name'"), colEx.getMessage());
        }

        @Test
        void findShadowingImport_checksStaticAndVisibilityModifiers() {
            final String prefix = "static " + JdbcCodeGenerationEntityTest.class.getName() + ".";

            // Non-static inner class, private static inner class, and package-private static inner class from another package do NOT shadow.
            assertTrue(
                    JdbcCodeGenerationUtil
                            .generateEntityClass("order_history", resultSet,
                                    EntityCodeConfig.builder()
                                            .packageName("com.other.pkg")
                                            .className("NonStaticMemberClass")
                                            .classNamesToImport(List.of(prefix + "NonStaticMemberClass"))
                                            .build())
                            .contains("public class NonStaticMemberClass {"));
            assertTrue(
                    JdbcCodeGenerationUtil
                            .generateEntityClass("order_history", resultSet,
                                    EntityCodeConfig.builder()
                                            .packageName("com.other.pkg")
                                            .className("PrivateStaticMemberClass")
                                            .classNamesToImport(List.of(prefix + "PrivateStaticMemberClass"))
                                            .build())
                            .contains("public class PrivateStaticMemberClass {"));
            assertTrue(
                    JdbcCodeGenerationUtil
                            .generateEntityClass("order_history", resultSet,
                                    EntityCodeConfig.builder()
                                            .packageName("com.other.pkg")
                                            .className("PackagePrivateStaticMemberClass")
                                            .classNamesToImport(List.of(prefix + "PackagePrivateStaticMemberClass"))
                                            .build())
                            .contains("public class PackagePrivateStaticMemberClass {"));

            // Package-private static inner class in the SAME package DOES shadow and collides with the class name.
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder()
                                    .packageName("com.landawn.abacus.jdbc")
                                    .className("PackagePrivateStaticMemberClass")
                                    .classNamesToImport(List.of(prefix + "PackagePrivateStaticMemberClass"))
                                    .build()));

            // Public static inner class DOES shadow in any package.
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                            EntityCodeConfig.builder()
                                    .packageName("com.other.pkg")
                                    .className("PublicStaticMemberClass")
                                    .classNamesToImport(List.of(prefix + "PublicStaticMemberClass"))
                                    .build()));
        }
    }
}
