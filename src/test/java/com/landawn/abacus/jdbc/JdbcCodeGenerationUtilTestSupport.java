package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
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
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;

abstract class JdbcCodeGenerationUtilTestSupport extends TestBase {

    protected Connection connection;

    protected PreparedStatement preparedStatement;

    protected ResultSet resultSet;

    protected ResultSetMetaData resultSetMetaData;

    protected DatabaseMetaData databaseMetaData;

    @BeforeEach
    public void setUp() throws SQLException {
        connection = Mockito.mock(Connection.class);
        preparedStatement = Mockito.mock(PreparedStatement.class);
        resultSet = Mockito.mock(ResultSet.class);
        resultSetMetaData = Mockito.mock(ResultSetMetaData.class);
        databaseMetaData = Mockito.mock(DatabaseMetaData.class);

        when(connection.getMetaData()).thenReturn(databaseMetaData);
        when(databaseMetaData.getDatabaseProductName()).thenReturn("MySQL");
        when(databaseMetaData.getIdentifierQuoteString()).thenReturn("`");
        when(databaseMetaData.getDatabaseProductVersion()).thenReturn("8.0");
        when(connection.prepareStatement("SELECT * FROM order_history WHERE 1 > 2")).thenReturn(preparedStatement);
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.getMetaData()).thenReturn(resultSetMetaData);
        when(resultSetMetaData.getColumnCount()).thenReturn(3);
        when(resultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("created_at");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("status");
    }

    // Setup helper for a full generateEntityClass mock
    protected void setupFullGenerateEntityClassMock() throws SQLException {
        Statement stmt = Mockito.mock(Statement.class);
        ResultSet pkRs = Mockito.mock(ResultSet.class);
        when(resultSet.getStatement()).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(connection);
        when(databaseMetaData.getPrimaryKeys(null, null, "order_history")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(false);
        when(resultSetMetaData.getColumnName(1)).thenReturn("id");
        when(resultSetMetaData.getColumnName(2)).thenReturn("created_at");
        when(resultSetMetaData.getColumnName(3)).thenReturn("status");
        when(resultSetMetaData.getColumnType(1)).thenReturn(Types.BIGINT);
        when(resultSetMetaData.getColumnType(2)).thenReturn(Types.TIMESTAMP);
        when(resultSetMetaData.getColumnType(3)).thenReturn(Types.VARCHAR);
        when(resultSetMetaData.getColumnClassName(1)).thenReturn("java.lang.Long");
        when(resultSetMetaData.getColumnClassName(2)).thenReturn("java.sql.Timestamp");
        when(resultSetMetaData.getColumnClassName(3)).thenReturn("java.lang.String");
    }

    protected static String compileWithLombok(final Path directory, final String className, final String code) throws IOException {
        final Path source = directory.resolve(className + ".java");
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

    protected static void assertCompilesWithLombok(final Path directory, final String className, final String code) throws IOException {
        assertCompilesWithLombok(directory, null, className, code);
    }

    protected static void assertCompilesWithLombok(final Path directory, final Path extraClasspathDir, final String className, final String code)
            throws IOException {
        final Path source = directory.resolve(className + ".java");
        Files.writeString(source, code, StandardCharsets.UTF_8);
        final Path outDir = directory.resolve("classes");
        Files.createDirectories(outDir);
        final String classpath = extraClasspathDir == null ? System.getProperty("java.class.path")
                : extraClasspathDir + File.pathSeparator + System.getProperty("java.class.path");

        final ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        final int exitCode = TestJavaCompiler.run(diagnostics, "-encoding", "UTF-8", "-classpath", classpath, "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", outDir.toString(), source.toString());
        assertEquals(0, exitCode, () -> diagnostics.toString(StandardCharsets.UTF_8) + "\n" + code);
    }

    protected static String compileWithLombokAndSources(final Path directory, final String className, final String code, final String... otherSources)
            throws IOException {
        Files.createDirectories(directory.resolve("out"));
        final List<String> args = new ArrayList<>(List.of("-encoding", "UTF-8", "-classpath", System.getProperty("java.class.path"), "-processor",
                "lombok.launch.AnnotationProcessorHider$AnnotationProcessor", "-d", directory.resolve("out").toString()));
        final Path source = directory.resolve(className + ".java");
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

    protected static URLClassLoader compileAndOpenLoader(final Path dir, final String... fileNamesAndSources) throws Exception {
        final List<String> paths = new ArrayList<>();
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
        return new URLClassLoader(new URL[] { dir.toUri().toURL() }, JdbcCodeGenerationUtilTestSupport.class.getClassLoader());
    }

    protected static int countOccurrences(final String text, final String token) {
        int count = 0;
        int from = 0;

        while ((from = text.indexOf(token, from)) >= 0) {
            count++;
            from += token.length();
        }

        return count;
    }

    static final class TestEntity {
    }
}
