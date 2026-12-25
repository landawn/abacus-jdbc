package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import javax.sql.DataSource;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.exception.UncheckedIOException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig.FieldMapping;
import com.landawn.abacus.util.EscapeUtil;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.Tuple;

class JdbcCodeGenerationUtilTest extends JdbcCodeGenerationUtilTestSupport {

    private static final String QUERY = "SELECT * FROM order_history WHERE 1 > 2";

    private static final List<Function<DataSource, String>> DATA_SOURCE_GENERATORS = List.of( //
            ds -> JdbcCodeGenerationUtil.generateEntityClass(ds, "account"), //
            ds -> JdbcCodeGenerationUtil.generateEntityClassByQuery(ds, "Account", "SELECT * FROM account"), //
            ds -> JdbcCodeGenerationUtil.generateSelectSql(ds, "account"), //
            ds -> JdbcCodeGenerationUtil.generateInsertSql(ds, "account"), //
            ds -> JdbcCodeGenerationUtil.generateNamedInsertSql(ds, "account"), //
            ds -> JdbcCodeGenerationUtil.generateUpdateSql(ds, "account"), //
            ds -> JdbcCodeGenerationUtil.generateUpdateSql(ds, "account", "id"), //
            ds -> JdbcCodeGenerationUtil.generateNamedUpdateSql(ds, "account"), //
            ds -> JdbcCodeGenerationUtil.generateNamedUpdateSql(ds, "account", "id"));

    // ---- Constants, helper functions & class loading ----

    @Test
    public void testMinFunc() {
        assertEquals("min(score)", JdbcCodeGenerationUtil.MIN_FUNC.apply(TestEntity.class, Integer.class, "score"));
        assertEquals("min(score)", JdbcCodeGenerationUtil.MIN_FUNC.apply(TestEntity.class, int.class, "score"));
        assertNull(JdbcCodeGenerationUtil.MIN_FUNC.apply(TestEntity.class, Object.class, "payload"));
    }

    @Test
    public void testMaxFunc() {
        assertEquals("max(createdAt)", JdbcCodeGenerationUtil.MAX_FUNC.apply(TestEntity.class, String.class, "createdAt"));
        assertEquals("max(createdAt)", JdbcCodeGenerationUtil.MAX_FUNC.apply(TestEntity.class, char.class, "createdAt"));
        assertNull(JdbcCodeGenerationUtil.MAX_FUNC.apply(TestEntity.class, Runnable.class, "handler"));
    }

    // Schema-controlled identifiers containing a double-quote, backslash, or newline must be escaped via EscapeUtil.escapeJava.
    @Test
    public void testEscapeJava_HandlesQuoteBackslashNewline() {
        assertEquals("plain", EscapeUtil.escapeJava("plain"));
        assertEquals("a\\\"b", EscapeUtil.escapeJava("a\"b"));
        assertEquals("a\\\\b", EscapeUtil.escapeJava("a\\b"));
        assertEquals("a\\nb", EscapeUtil.escapeJava("a\nb"));
        assertEquals("a\\rb", EscapeUtil.escapeJava("a\rb"));
        assertEquals("a\\tb", EscapeUtil.escapeJava("a\tb"));
        assertNull(EscapeUtil.escapeJava(null));
        assertEquals("", EscapeUtil.escapeJava(""));
    }

    @Test
    void loadClassByCanonicalNameQuietlyLoadsBootstrapClassesWhenBothLoadersAreNull() {
        assertSame(Map.Entry.class, JdbcCodeGenerationUtil.loadClassByCanonicalNameQuietly("java.util.Map.Entry", null, null));
    }

    // ---- Connection / DataSource validation & failure logging ----

    @Test
    public void testInsertConversionValidatesDataSourceBeforeSql() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.convertInsertSqlToUpdateSql((DataSource) null, null)).getMessage()
                .contains("ds"));
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2, 3, 4, 5, 6, 7, 8 })
    void aNullConnectionIsRejectedWithIllegalArgumentException(final int generator) throws SQLException {
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(null);

        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> DATA_SOURCE_GENERATORS.get(generator).apply(ds));
        assertEquals("The data source returned a null connection", e.getMessage());
    }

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

    // ---- EntityCodeConfig, FieldMapping & JsonXmlConfig ----

    @Test
    public void testEntityCodeConfigBuilder() {
        EntityCodeConfig.JsonXmlConfig jsonXmlConfig = EntityCodeConfig.JsonXmlConfig.builder()
                .namingPolicy(NamingPolicy.CAMEL_CASE)
                .ignoredFields("secret")
                .build();

        EntityCodeConfig config = EntityCodeConfig.builder().className("DemoEntity").useBoxedTypes(true).jsonXmlConfig(jsonXmlConfig).build();

        assertEquals("DemoEntity", config.getClassName());
        assertEquals(true, config.isUseBoxedTypes());
        assertEquals(jsonXmlConfig, config.getJsonXmlConfig());
    }

    @Test
    public void testEntityCodeConfig_GettersAndSetters() {
        EntityCodeConfig config = EntityCodeConfig.builder()
                .className("TestEntity")
                .packageName("com.test")
                .useBoxedTypes(false)
                .idFields(Arrays.asList("id"))
                .readOnlyFields(Arrays.asList("createdAt"))
                .nonUpdatableFields(Arrays.asList("version"))
                .build();

        assertEquals("TestEntity", config.getClassName());
        assertEquals("com.test", config.getPackageName());
        assertNull(config.getSrcDir());
    }

    @Test
    public void testFieldMappingRejectsBlankColumnName() {
        assertThrows(IllegalArgumentException.class, () -> new FieldMapping(null, "createdAt", java.util.Date.class));
        assertThrows(IllegalArgumentException.class, () -> new FieldMapping(" ", "createdAt", java.util.Date.class));
    }

    @Test
    public void testEntityCodeConfigPublicOptionNames() throws NoSuchFieldException, NoSuchMethodException {
        final FieldMapping mapping = new FieldMapping("created_at", "createdAt", java.util.Date.class);
        final EntityCodeConfig config = EntityCodeConfig.builder()
                .customFieldMappings(List.of(mapping))
                .fieldTypeAnnotationArguments(List.of(Tuple.of("createdAt", "name = \"Date\"")))
                .useBoxedTypes(true)
                .additionalClassBodySource("private String extra;")
                .generateChainAccessors(true)
                .generatePropNameTable(true)
                .build();

        assertEquals("created_at", config.getCustomFieldMappings().get(0).columnName());
        assertEquals("createdAt", config.getCustomFieldMappings().get(0).fieldName());
        assertEquals(java.util.Date.class, config.getCustomFieldMappings().get(0).fieldType());
        assertTrue(config.isUseBoxedTypes());
        assertTrue(config.isGenerateChainAccessors());
        assertTrue(config.isGeneratePropNameTable());

        assertThrows(NoSuchFieldException.class, () -> EntityCodeConfig.class.getDeclaredField("customizedFields"));
        assertThrows(NoSuchFieldException.class, () -> EntityCodeConfig.class.getDeclaredField("customizedFieldDbTypes"));
        assertThrows(NoSuchFieldException.class, () -> EntityCodeConfig.class.getDeclaredField("useBoxedType"));
        assertThrows(NoSuchFieldException.class, () -> EntityCodeConfig.class.getDeclaredField("additionalFieldsOrLines"));
        assertThrows(NoSuchFieldException.class, () -> EntityCodeConfig.class.getDeclaredField("chainAccessor"));
        assertThrows(NoSuchFieldException.class, () -> EntityCodeConfig.class.getDeclaredField("generateFieldNameTable"));

        assertThrows(NoSuchFieldException.class, () -> EntityCodeConfig.class.getDeclaredField("idField"));
        assertThrows(NoSuchMethodException.class, () -> EntityCodeConfig.class.getMethod("getIdField"));
        assertThrows(NoSuchMethodException.class, () -> EntityCodeConfig.class.getMethod("setIdField", String.class));
        assertThrows(NoSuchMethodException.class, () -> EntityCodeConfig.EntityCodeConfigBuilder.class.getMethod("idField", String.class));
    }

    // @Beta has CLASS retention, so verify the descriptor in the compiled classfile bytes.
    @Test
    void jsonXmlConfigIsAnnotatedWithBeta() throws IOException {
        try (InputStream in = EntityCodeConfig.JsonXmlConfig.class.getResourceAsStream("JdbcCodeGenerationUtil$EntityCodeConfig$JsonXmlConfig.class")) {
            final String bytes = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
            assertTrue(bytes.contains("Lcom/landawn/abacus/annotation/Beta;"));
        }
    }

    // ---- Writing generated source to srcDir ----

    @Nested
    class SrcDirWrite {

        @TempDir
        Path tempDir;

        @Test
        public void targetPathOccupiedByDirectoryIsUncheckedIOException() throws Exception {
            setupFullGenerateEntityClassMock();
            final Path target = Files.createDirectories(tempDir.resolve("pkg").resolve("OrderHistory.java"));
            final EntityCodeConfig config = EntityCodeConfig.builder().srcDir(tempDir.toString()).packageName("pkg").className("OrderHistory").build();

            final UncheckedIOException ex = assertThrows(UncheckedIOException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY, config));
            final IOException cause = assertInstanceOf(IOException.class, ex.getCause());
            assertTrue(cause.getMessage().contains(target.toFile().getAbsolutePath()), cause.getMessage());
            assertInstanceOf(IllegalArgumentException.class, cause.getCause());
            assertTrue(Files.isDirectory(target));
        }

        @Test
        public void srcDirOccupiedByRegularFileIsUncheckedIOException() throws Exception {
            setupFullGenerateEntityClassMock();
            final Path srcDir = Files.writeString(tempDir.resolve("not-a-directory"), "x");
            final EntityCodeConfig config = EntityCodeConfig.builder().srcDir(srcDir.toString()).className("OrderHistory").build();

            final UncheckedIOException ex = assertThrows(UncheckedIOException.class,
                    () -> JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY, config));
            assertInstanceOf(IOException.class, ex.getCause());
            assertEquals("x", Files.readString(srcDir));
        }

        @Test
        public void missingPackageDirectoriesAreCreatedAndTheSourceIsWrittenAsUtf8() throws Exception {
            setupFullGenerateEntityClassMock();
            final Path srcDir = tempDir.resolve("src");
            assertFalse(Files.exists(srcDir));
            final EntityCodeConfig config = EntityCodeConfig.builder()
                    .srcDir(srcDir.toString())
                    .packageName("com.example.entity")
                    .className("OrderHistory")
                    .additionalClassBodySource("    // café")
                    .build();

            final String source = JdbcCodeGenerationUtil.generateEntityClassByQuery(connection, "order_history", QUERY, config);

            final Path file = srcDir.resolve("com/example/entity/OrderHistory.java");
            assertEquals(source, Files.readString(file, StandardCharsets.UTF_8));
            assertTrue(source.contains("café"));
        }
    }
}
