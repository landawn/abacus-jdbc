package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.landawn.abacus.exception.UncheckedIOException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.DollarQuoteMode;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.SqlCommentStyle;

class JdbcCodeGenerationUtilD7FixesTest extends JdbcCodeGenerationUtilTestSupport {

    private static final String QUERY = "SELECT * FROM order_history WHERE 1 > 2";

    @BeforeEach
    void setUpMetadata() throws SQLException {
        doReturn(preparedStatement).when(connection).prepareStatement(QUERY);
        setupFullGenerateEntityClassMock();
    }

    private static URLClassLoader compileAndOpenLoader(final Path dir, final String... fileNamesAndSources) throws Exception {
        final List<String> paths = new java.util.ArrayList<>();
        for (int i = 0; i < fileNamesAndSources.length; i += 2) {
            final Path javaFile = dir.resolve(fileNamesAndSources[i]);
            Files.writeString(javaFile, fileNamesAndSources[i + 1], StandardCharsets.UTF_8);
            paths.add(javaFile.toString());
        }
        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final String[] args = new String[paths.size() + 4];
        args[0] = "-encoding";
        args[1] = "UTF-8";
        args[2] = "-d";
        args[3] = dir.toString();
        for (int i = 0; i < paths.size(); i++) {
            args[i + 4] = paths.get(i);
        }
        final int exit = TestJavaCompiler.run(diagnostics, args);
        assertEquals(0, exit, () -> diagnostics.toString(StandardCharsets.UTF_8));
        return new URLClassLoader(new URL[] { dir.toUri().toURL() }, JdbcCodeGenerationUtilD7FixesTest.class.getClassLoader());
    }

    // F147
    @Test
    void nonLombokBuilderDefaultAndShadowedDefaultDoNotEmitAllArgsConstructor() {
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

    // F148
    @Test
    void constructorsDoNotSuppressLombokCollisionChecks() throws SQLException {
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

    // F149
    @Test
    void nullMetadataAndUnsupportedGetStatementSkipAutoPkDetectionGracefully() throws SQLException {
        when(connection.getMetaData()).thenReturn(null);
        final String withoutMeta = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY, null);
        assertTrue(withoutMeta.contains("public class OrderHistory"), withoutMeta);
        assertFalse(withoutMeta.contains("@Id"), withoutMeta);

        final ResultSet detachedRs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        when(detachedRs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(1);
        when(rsmd.getColumnLabel(1)).thenReturn("id");
        when(rsmd.getColumnName(1)).thenReturn("id");
        when(rsmd.getColumnClassName(1)).thenReturn("java.lang.Long");
        when(rsmd.getColumnType(1)).thenReturn(Types.BIGINT);
        doThrow(new SQLFeatureNotSupportedException("unsupported")).when(detachedRs).getStatement();
        assertFalse(JdbcCodeGenerationUtil.generateEntityClass("order_history", detachedRs, null).contains("@Id"));

        doThrow(new UnsupportedOperationException("unsupported")).when(detachedRs).getStatement();
        assertFalse(JdbcCodeGenerationUtil.generateEntityClass("order_history", detachedRs, null).contains("@Id"));
    }

    // F150
    @Test
    void unnamedPackageCustomFieldTypeChecksCollisionsAndShadowing(@TempDir final Path dir) throws Exception {
        try (URLClassLoader loader = compileAndOpenLoader(dir, "Money.java", "public class Money { public static class Amount {} }")) {
            final Class<?> moneyAmountClass = loader.loadClass("Money$Amount");

            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                    EntityCodeConfig.builder().className("Money").customFieldMappings(List.of(new FieldMapping("id", "amount", moneyAmountClass))).build()));

            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                            EntityCodeConfig.builder()
                                    .className("OrderItem")
                                    .additionalClassBodySource("    static class Money {}\n")
                                    .customFieldMappings(List.of(new FieldMapping("id", "amount", moneyAmountClass)))
                                    .build()));

            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                            EntityCodeConfig.builder()
                                    .className("OrderItem")
                                    .classNamesToImport(List.of("com.acme.Money"))
                                    .customFieldMappings(List.of(new FieldMapping("id", "amount", moneyAmountClass)))
                                    .build()));
        }
    }

    // F151
    @Test
    void loadClassByCanonicalNameQuietlyLoadsBootstrapClassesWhenBothLoadersAreNull() {
        assertSame(Map.Entry.class, JdbcCodeGenerationUtil.loadClassByCanonicalNameQuietly("java.util.Map.Entry", null, null));
    }

    // F152
    @Test
    void nonUnicodeUnquotedTableNameDoesNotFoldCaseForPkLookup() throws SQLException {
        when(databaseMetaData.storesMixedCaseIdentifiers()).thenReturn(true);
        when(databaseMetaData.supportsMixedCaseQuotedIdentifiers()).thenReturn(true);
        when(resultSetMetaData.getTableName(1)).thenReturn("ORDER-HISTORY");
        when(resultSetMetaData.getTableName(2)).thenReturn("ORDER-HISTORY");
        final ResultSet tablesRs = mock(ResultSet.class);
        when(databaseMetaData.getTables(null, null, "ORDER-HISTORY", new String[] { "TABLE", "VIEW" })).thenReturn(tablesRs);
        when(tablesRs.next()).thenReturn(true, false);
        when(tablesRs.getString("TABLE_NAME")).thenReturn("ORDER-HISTORY");
        final ResultSet pkRs = mock(ResultSet.class);
        when(databaseMetaData.getPrimaryKeys(null, null, "ORDER-HISTORY")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(true, false);
        when(pkRs.getString("COLUMN_NAME")).thenReturn("id");

        final String code = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order-history", QUERY,
                EntityCodeConfig.builder().className("OrderHistory").build());
        assertFalse(code.contains("@Id"), code);
    }

    // F153 & F162
    @Test
    void failureCatchBlocksUseLogBeforeThrowingForErrors(@TempDir final Path tempDir) throws SQLException {
        final SQLException sqlFailure = new SQLException("boom");
        when(connection.prepareStatement(any(String.class))).thenThrow(sqlFailure);

        final AssertionError logAssertion = new AssertionError("logger assertion error");
        try (var failures = mockStatic(JdbcFailures.class, CALLS_REAL_METHODS)) {
            failures.when(() -> JdbcFailures.logBeforeThrowing(any(Runnable.class), any(Throwable.class))).thenAnswer(inv -> {
                final Throwable primary = inv.getArgument(1);
                JdbcFailures.propagateCleanupFailure(primary, logAssertion);
                return null;
            });

            final UncheckedSQLException thrown = assertThrows(UncheckedSQLException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY, null));
            assertSame(sqlFailure, thrown.getCause());
            assertTrue(Arrays.asList(thrown.getCause().getSuppressed()).contains(logAssertion));
        }

        doReturn(preparedStatement).when(connection).prepareStatement(QUERY);
        setupFullGenerateEntityClassMock();
        final Path occupied = tempDir.resolve("OrderHistory.java");
        try {
            Files.createDirectory(occupied);
        } catch (final IOException e) {
            throw new RuntimeException(e);
        }
        final OutOfMemoryError oom = new OutOfMemoryError("logger oom");
        try (var failures = mockStatic(JdbcFailures.class, CALLS_REAL_METHODS)) {
            failures.when(() -> JdbcFailures.logBeforeThrowing(any(Runnable.class), any(Throwable.class))).thenAnswer(inv -> {
                final Throwable primary = inv.getArgument(1);
                JdbcFailures.propagateCleanupFailure(primary, oom);
                throw JdbcFailures.mergePreservingVmError(primary, oom);
            });

            final OutOfMemoryError thrownOom = assertThrows(OutOfMemoryError.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection,
                    "order_history", QUERY, EntityCodeConfig.builder().srcDir(tempDir.toString()).build()));
            assertSame(oom, thrownOom);
            assertEquals(1, thrownOom.getSuppressed().length);
            assertTrue(thrownOom.getSuppressed()[0] instanceof IOException);
        }
        assertThrows(UncheckedIOException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                EntityCodeConfig.builder().srcDir(tempDir.toString()).build()));
    }

    // F154
    @Test
    void lowercaseMemberTypeInAdditionalBodyObscuringFieldTypePackageIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                        EntityCodeConfig.builder()
                                .className("OrderItem")
                                .additionalClassBodySource("    public static class com {}\n")
                                .customFieldMappings(List.of(new FieldMapping("id", "orderId", com.landawn.abacus.util.NamingPolicy.class)))
                                .build()));
    }

    // F158
    @Test
    void isPublicJavaLangTypeIgnoresNestedBinaryNamesWithDollarSign() {
        final String withNestedMember = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                EntityCodeConfig.builder()
                        .className("OrderItem")
                        .additionalClassBodySource("    static class Thread$State {}\n")
                        .fieldTypeConverter((t, f, c, type) -> "id".equals(c) ? "Thread$State" : type)
                        .build());
        assertTrue(withNestedMember.contains("private Thread$State id;"), withNestedMember);
        assertFalse(withNestedMember.contains("java.lang.Thread$State"), withNestedMember);

        final String classNamedThreadState = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                EntityCodeConfig.builder().className("Thread$State").fieldTypeConverter((t, f, c, type) -> "id".equals(c) ? "Thread$State" : type).build());
        assertTrue(classNamedThreadState.contains("private Thread$State id;"), classNamedThreadState);
    }

    // F159
    @Test
    void mysqlAndMariaDbExecutableCommentsInColumnListAreRejected() throws SQLException {
        for (final String product : List.of("MySQL", "MariaDB")) {
            when(databaseMetaData.getDatabaseProductName()).thenReturn(product);
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO t(a /*!50000 , b */) VALUES (1)", null));
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO t(a, /*M!100100 b, */ c) VALUES (1, 2)", null));
        }
    }

    // F160
    @Test
    void arrayBodyHandlesOracleQLiteralsAndDialectDollarQuoteMode() throws SQLException {
        when(databaseMetaData.getDatabaseProductName()).thenReturn("Oracle");
        final String update = JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO t(a, b) VALUES (arr[q'(a'(b], 99)'], 2)", null);
        assertEquals("UPDATE t SET a = arr[q'(a'(b], 99)'], b = 2", update);

        final String h2Expr = "arr[$tag$ + '] ORDER BY id']";
        assertTrue(JdbcCodeGenerationUtil.startsArrayExpression(h2Expr, 3, 0, 3, SqlCommentStyle.H2, false, -1, DollarQuoteMode.UNTAGGED_ONLY));

        final String nonDollarExpr = "arr[$price$ + '] ORDER BY id']";
        assertTrue(JdbcCodeGenerationUtil.startsArrayExpression(nonDollarExpr, 3, 0, 3, SqlCommentStyle.ORACLE, false, -1, DollarQuoteMode.NONE));
        assertTrue(JdbcCodeGenerationUtil.startsArrayExpression(nonDollarExpr, 3, 0, 3, SqlCommentStyle.MYSQL, false, -1, DollarQuoteMode.NONE));
        assertTrue(JdbcCodeGenerationUtil.startsArrayExpression(nonDollarExpr, 3, 0, 3, SqlCommentStyle.HSQLDB, false, -1, DollarQuoteMode.NONE));

        final String oracleQExpr = "arr[q'(a'(b] ORDER BY id)']";
        assertTrue(JdbcCodeGenerationUtil.startsArrayExpression(oracleQExpr, 3, 0, 3, SqlCommentStyle.ORACLE, false, -1, DollarQuoteMode.NONE));

        final String midIdentifierQ = "arr[seq'x] ORDER BY id']";
        assertTrue(JdbcCodeGenerationUtil.startsArrayExpression(midIdentifierQ, 3, 0, 3, SqlCommentStyle.ORACLE, false, -1, DollarQuoteMode.NONE));
    }

    // F161
    @Test
    void arraySubscriptsAfterSupplementaryUnicodeHashAndPositionalParamsWork() throws SQLException {
        when(databaseMetaData.getDatabaseProductName()).thenReturn("PostgreSQL");
        assertEquals("UPDATE t SET a = \uD801\uDC00['a], b'], b = 2",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO t(a, b) VALUES (\uD801\uDC00['a], b'], 2)", null));
        assertEquals("UPDATE t SET a = col\uD801\uDC00['a], b'], b = 2",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO t(a, b) VALUES (col\uD801\uDC00['a], b'], 2)", null));
        assertEquals("UPDATE t SET a = $1['a], b'], b = 2",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO t(a, b) VALUES ($1['a], b'], 2)", null));
        assertEquals("UPDATE t SET a = #{arr}['a], b'], b = 2",
                JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql(connection, "INSERT INTO t(a, b) VALUES (#{arr}['a], b'], 2)", null));

        final String hashExpr = "#{arr}['] ORDER BY id']";
        assertTrue(JdbcCodeGenerationUtil.startsArrayExpression(hashExpr, 6, 0, 6, SqlCommentStyle.NESTED_BLOCKS, false, -1, DollarQuoteMode.FULL));
    }

    // F166
    @Test
    void checkGeneratedClassNameCollisionDetectsPackagePrivateStaticTypeInUnnamedPackage(@TempDir final Path dir) throws Exception {
        final Thread thread = Thread.currentThread();
        final ClassLoader original = thread.getContextClassLoader();
        try (URLClassLoader loader = compileAndOpenLoader(dir, "UnnamedStaticHost.java",
                "public class UnnamedStaticHost { static class CollidingEntity {} }")) {
            thread.setContextClassLoader(loader);
            assertThrows(IllegalArgumentException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                            EntityCodeConfig.builder()
                                    .className("CollidingEntity")
                                    .packageName(null)
                                    .classNamesToImport(List.of("static UnnamedStaticHost.CollidingEntity"))
                                    .build()));
        } finally {
            thread.setContextClassLoader(original);
        }
    }

    // F167
    @Test
    @SuppressWarnings("unchecked")
    void unnamedPackageCustomAnnotationsAreRejectedWhenShadowed(@TempDir final Path dir) throws Exception {
        try (URLClassLoader loader = compileAndOpenLoader(dir, "Data.java",
                "import java.lang.annotation.*; @Target(ElementType.TYPE) public @interface Data { String name(); }", "Table.java",
                "import java.lang.annotation.*; @Target(ElementType.FIELD) public @interface Table { String name(); }", "UnnamedTable.java",
                "import java.lang.annotation.*; @Target(ElementType.TYPE) public @interface UnnamedTable { String name(); }", "UnnamedHost.java",
                "import java.lang.annotation.*; public class UnnamedHost { @Target(ElementType.FIELD) public @interface MyCol { String name(); } }")) {
            final Class<? extends Annotation> dataAnno = (Class<? extends Annotation>) loader.loadClass("Data");
            final Class<? extends Annotation> tableAnno = (Class<? extends Annotation>) loader.loadClass("Table");
            final Class<? extends Annotation> unnamedTableAnno = (Class<? extends Annotation>) loader.loadClass("UnnamedTable");
            final Class<? extends Annotation> myColAnno = (Class<? extends Annotation>) loader.loadClass("UnnamedHost$MyCol");

            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                    EntityCodeConfig.builder().tableAnnotationClass(dataAnno).build()));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                    EntityCodeConfig.builder().columnAnnotationClass(tableAnno).build()));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                    EntityCodeConfig.builder().tableAnnotationClass(unnamedTableAnno).classNamesToImport(List.of("com.acme.UnnamedTable")).build()));
            assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY,
                    EntityCodeConfig.builder().columnAnnotationClass(myColAnno).additionalClassBodySource("    static class UnnamedHost {}\n").build()));
        }
    }

    // F168
    @Test
    void emptyCamelCaseNormalizationDoesNotMatchOrExcludeUnderscoreColumns() throws SQLException {
        when(connection.prepareStatement("SELECT * FROM t WHERE 1 > 2")).thenReturn(preparedStatement);
        when(resultSetMetaData.getColumnCount()).thenReturn(2);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("_");
        when(resultSetMetaData.getColumnName(1)).thenReturn("_");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("name");
        when(resultSetMetaData.getColumnName(2)).thenReturn("name");

        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(connection, "t", "---"));
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateUpdateSql(connection, "t", "__"));
        assertEquals("UPDATE t SET name = ? WHERE _ = ?", JdbcCodeGenerationUtil.generateUpdateSql(connection, "t", "_"));
        assertEquals("SELECT _, name FROM t", JdbcCodeGenerationUtil.generateSelectSql(connection, "t", List.of(""), null));
        assertEquals("SELECT _, name FROM t", JdbcCodeGenerationUtil.generateSelectSql(connection, "t", List.of("   "), null));
    }

    // F170
    @Test
    void namedParametersRejectEmptyAndIdentifierIgnorableCodePoints() throws SQLException {
        when(connection.prepareStatement("SELECT * FROM t WHERE 1 > 2")).thenReturn(preparedStatement);
        when(resultSetMetaData.getColumnCount()).thenReturn(1);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("a\u00ADb");
        when(resultSetMetaData.getColumnName(1)).thenReturn("a\u00ADb");
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "t"));

        when(resultSetMetaData.getColumnLabel(1)).thenReturn("_");
        when(resultSetMetaData.getColumnName(1)).thenReturn("_");
        assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateNamedUpdateSql(connection, "t"));
    }

    // F172 (@Beta has CLASS retention, so verify the descriptor in the compiled classfile bytes)
    @Test
    void jsonXmlConfigIsAnnotatedWithBeta() throws IOException {
        try (InputStream in = EntityCodeConfig.JsonXmlConfig.class.getResourceAsStream("JdbcCodeGenerationUtil$EntityCodeConfig$JsonXmlConfig.class")) {
            final String bytes = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
            assertTrue(bytes.contains("Lcom/landawn/abacus/annotation/Beta;"));
        }
    }

    // F173
    @Test
    void skipTypeAnnotationsBackwardHandlesParenthesesInsideStringAndCharLiterals() throws Exception {
        final var method = JdbcCodeGenerationUtil.class.getDeclaredMethod("isGenericTypeArgumentStart", String.class, int.class);
        method.setAccessible(true);
        final String withStrParen = "new @Tag(\"(\") Pair<String, Integer>()";
        assertTrue((boolean) method.invoke(null, withStrParen, withStrParen.lastIndexOf('<')), withStrParen);
        final String withCharParen = "new @Tag('(') Pair<String, Integer>()";
        assertTrue((boolean) method.invoke(null, withCharParen, withCharParen.lastIndexOf('<')), withCharParen);
    }
}
