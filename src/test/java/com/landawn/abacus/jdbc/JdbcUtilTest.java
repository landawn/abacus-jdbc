package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.StringReader;
import java.lang.invoke.MethodHandles;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.support.AbstractTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.jdbc.JdbcUtil.SpringRollbackActions;
import com.landawn.abacus.jdbc.annotation.NonDBOperation;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.jdbc.dao.DaoBase;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.ContinuableFuture;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Strings;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple.Tuple2;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.u.Nullable;
import com.landawn.abacus.util.u.Optional;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.MemberRemoval;
import net.bytebuddy.matcher.ElementMatchers;

class JdbcUtilTest extends JdbcUtilTestSupport {

    private static final Timestamp TIMESTAMP = Timestamp.valueOf("2026-10-15 12:34:56.123456789");
    private static final Date DATE = Date.valueOf("2026-10-15");

    @TempDir
    Path directory;

    // ---- Constants & Defaults ----

    @Test
    public void testDefaultConstants() {
        assertEquals(1000, JdbcUtil.DEFAULT_CACHE_CAPACITY);
        assertEquals(3 * 1000, JdbcUtil.DEFAULT_CACHE_EVICT_DELAY);
        assertEquals(30 * 60 * 1000, JdbcUtil.DEFAULT_CACHE_LIVE_TIME);
        assertEquals(3 * 60 * 1000, JdbcUtil.DEFAULT_CACHE_MAX_IDLE_TIME);
        assertEquals(1000, JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET);
    }

    // ---- SQL Parsing & Value/Result Predicates ----

    @Test
    public void testParseSql() {
        final String sql = "SELECT * FROM users WHERE id = :id";
        final ParsedSql parsed = JdbcUtil.parseSql(sql);

        assertNotNull(parsed);
        assertEquals(1, parsed.parameterCount());
        assertTrue(parsed.namedParameters().contains("id"));
    }

    @Test
    public void testIsNullOrDefault() {
        assertTrue(JdbcUtil.isNullOrDefault(null));
        assertTrue(JdbcUtil.isNullOrDefault(0));
        assertTrue(JdbcUtil.isNullOrDefault(0L));
        assertTrue(JdbcUtil.isNullOrDefault(0D));
        assertTrue(JdbcUtil.isNullOrDefault(0.0f));
        assertTrue(JdbcUtil.isNullOrDefault((short) 0));
        assertTrue(JdbcUtil.isNullOrDefault((byte) 0));
        assertTrue(JdbcUtil.isNullOrDefault(false));

        assertFalse(JdbcUtil.isNullOrDefault(1));
        assertFalse(JdbcUtil.isNullOrDefault(0.1f));
        assertFalse(JdbcUtil.isNullOrDefault((short) 1));
        assertFalse(JdbcUtil.isNullOrDefault(new BigDecimal("1E-400")));
        assertFalse(JdbcUtil.isNullOrDefault(new BigInteger("1" + "0".repeat(400))));
        assertFalse(JdbcUtil.isNullOrDefault(""));
        assertFalse(JdbcUtil.isNullOrDefault("test"));
        assertFalse(JdbcUtil.isNullOrDefault(true));
    }

    // Documented: a type whose default value is an empty instance (java.util.Optional and its primitive siblings, abacus
    // Optional/Nullable) is default when empty, and only then.
    @Test
    public void testIsNullOrDefault_EmptyOptionalsAreDefault() {
        assertTrue(JdbcUtil.isNullOrDefault(java.util.Optional.empty()));
        assertTrue(JdbcUtil.isNullOrDefault(OptionalInt.empty()));
        assertTrue(JdbcUtil.isNullOrDefault(OptionalLong.empty()));
        assertTrue(JdbcUtil.isNullOrDefault(OptionalDouble.empty()));
        assertTrue(JdbcUtil.isNullOrDefault(Optional.empty()));
        assertTrue(JdbcUtil.isNullOrDefault(Nullable.empty()));

        assertFalse(JdbcUtil.isNullOrDefault(java.util.Optional.of(1)));
        assertFalse(JdbcUtil.isNullOrDefault(java.util.Optional.of(0)));
        assertFalse(JdbcUtil.isNullOrDefault(OptionalInt.of(0)));
        assertFalse(JdbcUtil.isNullOrDefault(OptionalLong.of(1L)));
        assertFalse(JdbcUtil.isNullOrDefault(OptionalDouble.of(0D)));
        assertFalse(JdbcUtil.isNullOrDefault(Optional.of(1)));
        assertFalse(JdbcUtil.isNullOrDefault(Nullable.of("x")));
        assertFalse(JdbcUtil.isNullOrDefault(Nullable.of(null)));
    }

    @Test
    public void testIsNotEmptyResult_NullAndCollections() {
        assertFalse(JdbcUtil.isNotEmptyResult(null));

        assertFalse(JdbcUtil.isNotEmptyResult(new ArrayList<>()));
        assertTrue(JdbcUtil.isNotEmptyResult(List.of("a")));

        assertFalse(JdbcUtil.isNotEmptyResult(new java.util.HashMap<>()));
        assertTrue(JdbcUtil.isNotEmptyResult(Map.of("k", "v")));
    }

    @Test
    public void testIsNotEmptyResult_DatasetIterableIterator() {
        final Dataset empty = Dataset.rows(List.of("id"), new Object[][] {});
        final Dataset nonEmpty = Dataset.rows(List.of("id"), new Object[][] { { 1L } });
        assertFalse(JdbcUtil.isNotEmptyResult(empty));
        assertTrue(JdbcUtil.isNotEmptyResult(nonEmpty));

        // a bare Iterable (lambda) that is not a Collection/Map/Dataset
        final Iterable<String> emptyIterable = () -> java.util.Collections.<String> emptyIterator();
        final Iterable<String> nonEmptyIterable = () -> List.of("x").iterator();
        assertFalse(JdbcUtil.isNotEmptyResult(emptyIterable));
        assertTrue(JdbcUtil.isNotEmptyResult(nonEmptyIterable));

        // an Iterator (not an Iterable)
        assertFalse(JdbcUtil.isNotEmptyResult(java.util.Collections.emptyIterator()));
        assertTrue(JdbcUtil.isNotEmptyResult(List.of("x").iterator()));

        // any other object type -> treated as a non-empty result.
        assertTrue(JdbcUtil.isNotEmptyResult("scalar"));
    }

    // ---- Core Execute & CLOB/Date Helpers ----

    @Test
    public void testExecuteQuery() throws SQLException {
        final String sql = "SELECT * FROM users";
        when(mockResultSetMetaData.getColumnCount()).thenReturn(2);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSetMetaData.getColumnLabel(2)).thenReturn("name");
        when(mockResultSet.next()).thenReturn(false);

        final Dataset result = JdbcUtil.executeQuery(mockDataSource, sql);
        assertNotNull(result);
        assertEquals(0, result.size(), "dataset should have zero rows when ResultSet is empty");
    }

    @Test
    public void testExecuteUpdate() throws SQLException {
        final String sql = "UPDATE users SET name = ? WHERE id = ?";
        when(mockPreparedStatement.executeUpdate()).thenReturn(1);

        final int affected = JdbcUtil.executeUpdate(mockDataSource, sql, "John", 1L);
        assertEquals(1, affected);
    }

    @Test
    public void testExecute() throws SQLException {
        final String sql = "CREATE TABLE test (id INT)";
        when(mockPreparedStatement.execute()).thenReturn(false);

        final boolean hasResultSet = JdbcUtil.execute(mockDataSource, sql);
        assertFalse(hasResultSet);
    }

    // SQL or parameters that can't be bound are rejected before a connection is acquired (or a statement prepared): checked
    // only when binding, a data source that couldn't hand out a connection reported its own failure instead.
    @Test
    public void testExecuteFamilyRejectsUnbindableArgumentsBeforeAcquiringConnection() throws SQLException {
        when(mockDataSource.getConnection()).thenThrow(new SQLException("pool exhausted"));

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.executeQuery(mockDataSource, "   "));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.executeQuery(mockDataSource, "SELECT * FROM users WHERE id = :id", Map.of("name", "x")));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.executeUpdate(mockDataSource, "UPDATE users SET name = ? WHERE id = ?", "John"))
                .getMessage()
                .contains("but only 1 specified"));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.executeUpdate(mockDataSource, "UPDATE users SET name = ? WHERE id = ?"));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.execute(mockDataSource, "UPDATE users SET name = :name WHERE id = ?", "John", 1));
        verify(mockDataSource, never()).getConnection();

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.executeQuery(mockConnection, "SELECT * FROM users WHERE id = ?"));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.executeUpdate(mockConnection, "UPDATE users SET name = ? WHERE id = ?", List.of("John")));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.execute(mockConnection, "SELECT * FROM users WHERE id = :id", Map.of()));
        verify(mockConnection, never()).prepareStatement(org.mockito.ArgumentMatchers.anyString());

        // Arguments that can be bound still reach the statement: a single array or collection supplies the values.
        when(mockPreparedStatement.executeUpdate()).thenReturn(1);
        assertEquals(1, JdbcUtil.executeUpdate(mockConnection, "UPDATE users SET name = ? WHERE id = ?", List.of("John", 1L)));
        assertEquals(1, JdbcUtil.executeUpdate(mockConnection, "UPDATE users SET name = :name WHERE id = :id", Map.of("name", "John", "id", 1L)));
    }

    @Test
    void testWriteClobToFileUsesUtf8Encoding(@TempDir final Path tempDir) throws Exception {
        final String unicodeContent = "Привет 世界 🚀 café";
        final Clob clob = mock(Clob.class);
        when(clob.getCharacterStream()).thenReturn(new StringReader(unicodeContent));

        final File out = tempDir.resolve("clob_utf8.txt").toFile();
        final long written = JdbcUtil.writeClobToFile(clob, out);

        assertEquals(unicodeContent.length(), written);
        assertArrayEquals(unicodeContent.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(out.toPath()));
        verify(clob).free();
    }

    @Test
    void testCheckDateTypeHandlesNullStatementAndNullConnection() throws SQLException {
        assertTrue(JdbcUtil.checkDateType((Statement) null));
        final Statement detachedStmt = mock(Statement.class);
        when(detachedStmt.getConnection()).thenReturn(null);
        assertTrue(JdbcUtil.checkDateType(detachedStmt));
    }

    @Test
    public void testIsTableNotExistsException_VendorErrorCodes() throws Exception {
        final Method m = JdbcUtil.class.getDeclaredMethod("isTableNotExistsException", Throwable.class);
        m.setAccessible(true);

        // Oracle ORA-00942 — message is in a non-English form so the message check would miss it.
        final SQLException oracle = new SQLException("ORA-00942: opaque error", "72000", 942);
        assertEquals(Boolean.TRUE, m.invoke(null, oracle));

        // SQL Server error 208 ("Invalid object name") with non-matching SQLState
        final SQLException mssql = new SQLException("Invalid object name 'dbo.foo'", "S0002", 208);
        assertEquals(Boolean.TRUE, m.invoke(null, mssql));

        // MySQL ER_NO_SUCH_TABLE
        final SQLException mysql = new SQLException("Table 'db.foo' doesn't exist", "42S02", 1146);
        assertEquals(Boolean.TRUE, m.invoke(null, mysql));

        // DB2 SQLState 42704
        final SQLException db2 = new SQLException("undefined name", "42704", -204);
        assertEquals(Boolean.TRUE, m.invoke(null, db2));

        // Unrelated SQLException must NOT match.
        final SQLException unrelated = new SQLException("primary key violation", "23000", 1062);
        assertEquals(Boolean.FALSE, m.invoke(null, unrelated));
    }

    // ---- Async Helpers ----

    @Test
    public void testRunAsync() throws Exception {
        final boolean[] executed = { false };
        final ContinuableFuture<Void> future = JdbcUtil.runAsync(() -> {
            executed[0] = true;
        });

        assertNotNull(future);
        final Void result = future.get(1, TimeUnit.SECONDS);
        assertNull(result, "a Runnable-based future should resolve to null");
        assertTrue(executed[0], "the async action should have been executed");
    }

    @Test
    public void testRunAsyncMultiple() throws Exception {
        final boolean[] executed = { false, false };
        final Tuple2<ContinuableFuture<Void>, ContinuableFuture<Void>> futures = JdbcUtil.runAsync(() -> {
            executed[0] = true;
        }, () -> {
            executed[1] = true;
        });

        assertNotNull(futures._1);
        assertNotNull(futures._2);

        futures._1.get(1, TimeUnit.SECONDS);
        futures._2.get(1, TimeUnit.SECONDS);
        assertTrue(executed[0], "first async action should have been executed");
        assertTrue(executed[1], "second async action should have been executed");
    }

    @Test
    public void testRunAsyncTriple() throws Exception {
        final boolean[] executed = { false, false, false };
        final Tuple3<ContinuableFuture<Void>, ContinuableFuture<Void>, ContinuableFuture<Void>> futures = JdbcUtil.runAsync(() -> {
            executed[0] = true;
        }, () -> {
            executed[1] = true;
        }, () -> {
            executed[2] = true;
        });

        assertNotNull(futures._1);
        assertNotNull(futures._2);
        assertNotNull(futures._3);

        futures._1.get(1, TimeUnit.SECONDS);
        futures._2.get(1, TimeUnit.SECONDS);
        futures._3.get(1, TimeUnit.SECONDS);
        assertTrue(executed[0], "first async action should have been executed");
        assertTrue(executed[1], "second async action should have been executed");
        assertTrue(executed[2], "third async action should have been executed");
    }

    @Test
    public void testRunAsyncWithParameter() throws Exception {
        final ContinuableFuture<Void> future = JdbcUtil.runAsync("test", str -> {
            assertEquals("test", str);
        });

        assertNotNull(future);
        future.get(1, TimeUnit.SECONDS);
    }

    @Test
    public void testRunAsyncWithTwoParameters() throws Exception {
        final ContinuableFuture<Void> future = JdbcUtil.runAsync("test", 123, (str, num) -> {
            assertEquals("test", str);
            assertEquals(123, num);
        });

        assertNotNull(future);
        future.get(1, TimeUnit.SECONDS);
    }

    @Test
    public void testRunAsyncWithThreeParameters() throws Exception {
        final ContinuableFuture<Void> future = JdbcUtil.runAsync("a", "b", "c", (p1, p2, p3) -> {
            assertEquals("a", p1);
            assertEquals("b", p2);
            assertEquals("c", p3);
        });

        assertNotNull(future);
        future.get(1, TimeUnit.SECONDS);
    }

    @Test
    public void testCallAsync() throws Exception {
        final ContinuableFuture<String> future = JdbcUtil.callAsync(() -> "result");

        assertNotNull(future);
        assertEquals("result", future.get(1, TimeUnit.SECONDS));
    }

    @Test
    public void testCallAsyncMultiple() throws Exception {
        final Tuple2<ContinuableFuture<String>, ContinuableFuture<Integer>> futures = JdbcUtil.callAsync(() -> "test", () -> 123);

        assertEquals("test", futures._1.get(1, TimeUnit.SECONDS));
        assertEquals(123, futures._2.get(1, TimeUnit.SECONDS));
    }

    @Test
    public void testCallAsyncTriple() throws Exception {
        final Tuple3<ContinuableFuture<String>, ContinuableFuture<Integer>, ContinuableFuture<Boolean>> futures = JdbcUtil.callAsync(() -> "test", () -> 123,
                () -> true);

        assertEquals("test", futures._1.get(1, TimeUnit.SECONDS));
        assertEquals(123, futures._2.get(1, TimeUnit.SECONDS));
        assertTrue(futures._3.get(1, TimeUnit.SECONDS));
    }

    @Test
    public void testCallAsyncWithParameter() throws Exception {
        final ContinuableFuture<String> future = JdbcUtil.callAsync("input", str -> str + "!");

        assertEquals("input!", future.get(1, TimeUnit.SECONDS));
    }

    @Test
    public void testCallAsyncWithTwoParameters() throws Exception {
        final ContinuableFuture<String> future = JdbcUtil.callAsync("a", "b", (p1, p2) -> p1 + p2);

        assertEquals("ab", future.get(1, TimeUnit.SECONDS));
    }

    @Test
    public void testCallAsyncWithThreeParameters() throws Exception {
        final ContinuableFuture<String> future = JdbcUtil.callAsync("a", "b", "c", (p1, p2, p3) -> p1 + p2 + p3);

        assertEquals("abc", future.get(1, TimeUnit.SECONDS));
    }

    // ---- Throwable Callback Bounds ----

    private static final class CheckedThrowable extends Throwable {
        private static final long serialVersionUID = 1L;

        CheckedThrowable() {
            super("checked, not an Exception");
        }
    }

    @Test
    void sqlLogDisabledWrappersPropagateACheckedThrowableAndRestoreTheLog() {
        final boolean enabled = JdbcUtil.isSqlLogEnabled();
        final CheckedThrowable failure = new CheckedThrowable();
        final Throwables.Runnable<CheckedThrowable> runnable = () -> {
            throw failure;
        };
        final Throwables.Callable<String, CheckedThrowable> callable = () -> {
            throw failure;
        };

        assertSame(failure, assertThrows(CheckedThrowable.class, () -> JdbcUtil.runWithSqlLogDisabled(runnable)));
        assertEquals(enabled, JdbcUtil.isSqlLogEnabled());
        assertSame(failure, assertThrows(CheckedThrowable.class, () -> JdbcUtil.callWithSqlLogDisabled(callable)));
        assertEquals(enabled, JdbcUtil.isSqlLogEnabled());
    }

    @Test
    void ignoringSpringTransactionWrappersPropagateACheckedThrowable() throws CheckedThrowable {
        final CheckedThrowable failure = new CheckedThrowable();
        final Throwables.Runnable<CheckedThrowable> runnable = () -> {
            throw failure;
        };
        final Throwables.Callable<String, CheckedThrowable> callable = () -> {
            throw failure;
        };

        assertSame(failure, assertThrows(CheckedThrowable.class, () -> JdbcUtil.runIgnoringSpringTransaction(runnable)));
        assertSame(failure, assertThrows(CheckedThrowable.class, () -> JdbcUtil.callIgnoringSpringTransaction(callable)));
        assertEquals("ok", JdbcUtil.<String, CheckedThrowable> callIgnoringSpringTransaction(() -> "ok"));
    }

    // ---- Property Name Exclusion (SortedSet & @JoinedBy) ----

    private static Set<String> caseInsensitive(final String... names) {
        final TreeSet<String> set = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        set.addAll(List.of(names));
        return set;
    }

    @Test
    public void caseInsensitiveExclusionMatchesOnEntityWithoutJoinedBy() {
        final Collection<String> names = JdbcUtil.getSelectPropNames(PlainAccount.class, caseInsensitive("EMAIL"));

        assertFalse(names.contains("email"), names.toString());
        assertTrue(names.contains("name"), names.toString());
    }

    @Test
    public void caseInsensitiveExclusionMatchesOnEntityWithJoinedBy() {
        final Set<String> excluded = caseInsensitive("EMAIL");

        final Collection<String> select = JdbcUtil.getSelectPropNames(JoinedAccount.class, excluded);
        final Collection<String> insert = JdbcUtil.getInsertPropNames(JoinedAccount.class, excluded);
        final Collection<String> update = JdbcUtil.getUpdatePropNames(JoinedAccount.class, excluded);

        for (final Collection<String> names : List.of(select, insert, update)) {
            assertFalse(names.contains("email"), names.toString());
            assertFalse(names.contains("orders"), names.toString());
            assertTrue(names.contains("name"), names.toString());
        }

        assertEquals(1, excluded.size());
    }

    @Test
    public void caseInsensitiveExclusionOfSubEntityPathsOnEntityWithJoinedBy() {
        final Collection<String> names = JdbcUtil.getSelectPropNames(JoinedAccount.class, true, caseInsensitive("ADDRESS"));

        assertTrue(names.stream().noneMatch(name -> name.startsWith("address")), names.toString());
        assertFalse(names.contains("orders"), names.toString());
        assertTrue(names.contains("email"), names.toString());
    }

    // The caller's comparator must not apply to the @JoinedBy names: a case-insensitive set excluding an unrelated property
    // removed the persistent STATUS property because the entity also declares a "status" relationship.
    @Test
    public void caseInsensitiveExclusionDoesNotApplyToJoinedByNames() {
        final Set<String> excluded = caseInsensitive("EMAIL");

        final Collection<String> select = JdbcUtil.getSelectPropNames(CaseClashAccount.class, excluded);
        final Collection<String> nestedSelect = JdbcUtil.getSelectPropNames(CaseClashAccount.class, true, excluded);
        final Collection<String> insert = JdbcUtil.getInsertPropNames(CaseClashAccount.class, excluded);
        final Collection<String> update = JdbcUtil.getUpdatePropNames(CaseClashAccount.class, excluded);

        for (final Collection<String> names : List.of(select, nestedSelect, insert, update)) {
            assertTrue(names.contains("STATUS"), names.toString());
            assertTrue(names.contains("name"), names.toString());
            assertFalse(names.contains("email"), names.toString());
            assertFalse(names.contains("status"), names.toString());
            assertTrue(names.stream().noneMatch(name -> name.startsWith("manager")), names.toString());
        }

        assertEquals(1, excluded.size());
    }

    @Test
    public void caseInsensitiveExclusionStillMatchesPersistentPropertyOfJoinedByEntity() {
        final Set<String> excluded = caseInsensitive("status");

        for (final Collection<String> names : List.of(JdbcUtil.getSelectPropNames(CaseClashAccount.class, excluded),
                JdbcUtil.getSelectPropNames(CaseClashAccount.class, true, excluded), JdbcUtil.getInsertPropNames(CaseClashAccount.class, excluded),
                JdbcUtil.getUpdatePropNames(CaseClashAccount.class, excluded))) {
            assertFalse(names.contains("STATUS"), names.toString());
            assertFalse(names.contains("status"), names.toString());
            assertTrue(names.contains("email"), names.toString());
        }

        final Collection<String> nested = JdbcUtil.getSelectPropNames(CaseClashAccount.class, true, caseInsensitive("HOME"));
        assertTrue(nested.stream().noneMatch(name -> name.startsWith("home")), nested.toString());
        assertTrue(nested.contains("STATUS"), nested.toString());
    }

    @Test
    public void exactExclusionOnEntityWithCaseClashingJoinedBy() {
        final Set<String> excluded = new HashSet<>(Set.of("email"));

        for (final Collection<String> names : List.of(JdbcUtil.getSelectPropNames(CaseClashAccount.class, excluded),
                JdbcUtil.getSelectPropNames(CaseClashAccount.class, true, excluded), JdbcUtil.getInsertPropNames(CaseClashAccount.class, excluded),
                JdbcUtil.getUpdatePropNames(CaseClashAccount.class, excluded), JdbcUtil.getSelectPropNames(CaseClashAccount.class))) {
            assertTrue(names.contains("STATUS"), names.toString());
            assertFalse(names.contains("status"), names.toString());
            assertTrue(names.stream().noneMatch(name -> name.startsWith("manager")), names.toString());
        }

        final Collection<String> nested = JdbcUtil.getSelectPropNames(CaseClashAccount.class, true, excluded);
        assertTrue(nested.contains("home.street"), nested.toString());
        assertFalse(nested.contains("email"), nested.toString());
    }

    // ---- Column Helpers & Conversion ----

    @Test
    public void testColumnHelpersPreserveNullValuesAndSkipNoOps() throws SQLException {
        assertEquals(0, JdbcUtil.skip(null, 0));
        assertEquals(0L, JdbcUtil.skip(null, -1L));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.skip(null, 1));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.skip(null, 1L));
        when(mockResultSet.getMetaData()).thenReturn(mockResultSetMetaData);
        when(mockResultSetMetaData.getColumnCount()).thenReturn(1);
        when(mockResultSetMetaData.getColumnLabel(1)).thenReturn("id");
        when(mockResultSetMetaData.getColumnName(1)).thenReturn("id");
        assertEquals(-1, JdbcUtil.getColumnIndex(mockResultSet, null));
        assertEquals(-1, JdbcUtil.getColumnIndex(mockResultSetMetaData, null));
        assertNull(JdbcUtil.getColumnValue(mockResultSet, 1));
    }

    @Test
    public void testColumnHelpersRejectNullResourcesInSignatureOrder() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getColumnCount(null));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getColumnLabels(null));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getColumnLabel(null, 1));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getColumnIndex((ResultSet) null, "id"));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getColumnIndex((ResultSetMetaData) null, "id"));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getColumnValue(null, 1));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getColumnValue(null, "id"));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getAllColumnValues(null, 1));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getAllColumnValues(null, "id"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getColumnValue(null, 1, null)).getMessage().contains("rs"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getColumnValue(null, "id", null)).getMessage().contains("rs"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JdbcUtil.getColumnValue(mockResultSet, 1, null)).getMessage().contains("targetClass"));
        verifyNoInteractions(mockResultSet);
    }

    @ParameterizedTest
    @MethodSource("scalarValues")
    void getColumnValue_byLabelPreservesSimpleDriverValuesWithoutConsultingMetadata(final Object value) throws SQLException {
        final ResultSet cursor = mock(ResultSet.class);
        when(cursor.getObject("value")).thenReturn(value);
        assertSame(value, JdbcUtil.getColumnValue(cursor, "value"));
        verify(cursor, never()).findColumn("value");
        verify(cursor, never()).getMetaData();
    }

    private static Stream<Object> scalarValues() {
        return Stream.of(null, "value", 123L, TIMESTAMP, Boolean.FALSE);
    }

    @Test
    void getColumnValue_labelConversionCanBeDisabledForVendorDates() throws SQLException {
        final oracle.sql.DATE raw = new oracle.sql.DATE(TIMESTAMP);
        final ResultSet cursor = columnResultSet(raw, "java.sql.Timestamp");

        assertSame(raw, JdbcUtil.getColumnValue(cursor, "created", false));
        verify(cursor, never()).findColumn("created");
        assertSame(TIMESTAMP, JdbcUtil.getColumnValue(cursor, "created", true));
    }

    @ParameterizedTest
    @EnumSource(ColumnAccess.class)
    void getColumnValue_resultSetProxyOwnsDateConversion(final ColumnAccess access) throws SQLException {
        final ResultSet cursor = columnResultSet(new oracle.sql.DATE(TIMESTAMP), "java.sql.Date");
        try (ResultSet proxy = ResultSetProxy.wrap(cursor)) {
            assertEquals(DATE, access.read(proxy));
            verify(cursor, never()).getStatement();
        }
        verify(cursor).close();
    }

    @ParameterizedTest(name = "binary LOB: {0}")
    @ValueSource(booleans = { true, false })
    void getColumnValue_lobFreeFailsAfterSuccessfulRead_propagatesDriverFailure(final boolean binary) throws SQLException {
        final SQLException failure = new SQLException("LOB free failed");
        final ResultSet cursor = mock(ResultSet.class);
        if (binary) {
            final Blob blob = mock(Blob.class);
            when(cursor.getObject(1)).thenReturn(blob);
            when(blob.length()).thenReturn(1L);
            when(blob.getBytes(1, 1)).thenReturn(new byte[] { 42 });
            doThrow(failure).when(blob).free();
        } else {
            final Clob clob = mock(Clob.class);
            when(cursor.getObject(1)).thenReturn(clob);
            when(clob.length()).thenReturn(1L);
            when(clob.getSubString(1, 1)).thenReturn("x");
            doThrow(failure).when(clob).free();
        }

        assertSame(failure, assertThrows(SQLException.class, () -> JdbcUtil.getColumnValue(cursor, 1)));
    }

    @ParameterizedTest(name = "driver fails while getting its statement: {0}")
    @ValueSource(booleans = { true, false })
    void getColumnValue_statementMetadataCannotBeReached_stillNormalizesOracleTimestamp(final boolean statementUnavailable) throws SQLException {
        final ResultSet cursor = columnResultSet(new oracle.sql.TIMESTAMP(TIMESTAMP), "oracle.sql.TIMESTAMP");
        final SQLException failure = new SQLException("connection metadata unavailable");
        if (statementUnavailable) {
            when(cursor.getStatement()).thenThrow(failure);
        } else {
            final Statement statement = mock(Statement.class);
            when(cursor.getStatement()).thenReturn(statement);
            when(statement.getConnection()).thenThrow(failure);
        }

        assertEquals(TIMESTAMP, JdbcUtil.getColumnValue(cursor, 1));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ColumnAccess.class)
    void getColumnValue_oracleTimestamp_preservesNanoseconds(final ColumnAccess access) throws SQLException {
        final ResultSet resultSet = columnResultSet(new oracle.sql.TIMESTAMP(TIMESTAMP), "oracle.sql.TIMESTAMP");

        assertEquals(TIMESTAMP, access.read(resultSet));
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("timezoneTypes")
    void getColumnValue_oracleTimezone_delegatesToDriver(final ColumnAccess access, final boolean localTimezone) throws SQLException {
        final Object value = localTimezone ? new oracle.sql.TIMESTAMPLTZ() : new oracle.sql.TIMESTAMPTZ();
        final ResultSet resultSet = columnResultSet(value, value.getClass().getName());

        assertSame(TIMESTAMP, access.read(resultSet));
        if (access == ColumnAccess.LABEL) {
            verify(resultSet).getTimestamp("created");
        } else {
            verify(resultSet).getTimestamp(1);
        }
    }

    @ParameterizedTest(name = "{0}, metadata={1}")
    @MethodSource("dateTypes")
    void getColumnValue_oracleDate_usesMetadataToPreserveTime(final ColumnAccess access, final String metadataClass) throws SQLException {
        final ResultSet resultSet = columnResultSet(new oracle.sql.DATE(TIMESTAMP), metadataClass);
        final boolean timestampColumn = !metadataClass.equals("java.sql.Date");

        assertSame(timestampColumn ? TIMESTAMP : DATE, access.read(resultSet));
        if (timestampColumn) {
            verify(resultSet, never()).getDate(1);
        } else {
            verify(resultSet, never()).getTimestamp(1);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = ColumnAccess.class, names = { "INDEX", "ALL_VALUES" })
    void getColumnValue_driverConversionFails_preservesSqlException(final ColumnAccess access) throws SQLException {
        final ResultSet resultSet = columnResultSet(new oracle.sql.TIMESTAMPTZ(), "oracle.sql.TIMESTAMPTZ");
        final SQLException failure = new SQLException("timezone unavailable");
        when(resultSet.getTimestamp(1)).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> access.read(resultSet)));
    }

    @ParameterizedTest(name = "known label = {0}")
    @ValueSource(booleans = { false, true })
    void getColumnValue_oracleDateByLabel_handlesMissingMetadata(final boolean knownLabel) throws SQLException {
        final oracle.sql.DATE value = new oracle.sql.DATE(TIMESTAMP);
        final ResultSet resultSet = columnResultSet(value, "java.sql.Date");
        when(resultSet.findColumn("created")).thenThrow(new SQLException("Label lookup unsupported"));
        when(resultSet.getMetaData().getColumnLabel(1)).thenReturn(knownLabel ? "created" : "another_column");

        assertSame(knownLabel ? DATE : value, JdbcUtil.getColumnValue(resultSet, "created"));
    }

    @ParameterizedTest(name = "oracle={0}, fallback={1}, label={2}")
    @MethodSource("labelResolutionScenarios")
    void getColumnValue_byLabel_resolvesTheSameColumnAsTheLabel(final boolean oracleValue, final boolean useFallback, final String columnLabel)
            throws SQLException {
        final ResultSetMetaData metadata = (ResultSetMetaData) Proxy.newProxyInstance(ResultSetMetaData.class.getClassLoader(),
                new Class<?>[] { ResultSetMetaData.class }, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getColumnCount":
                            return 2;
                        case "getColumnLabel":
                            return ((Integer) args[0]) == 1 ? "c" : "created";
                        case "getColumnName":
                            return ((Integer) args[0]) == 1 ? "created" : "shipped";
                        case "getColumnClassName":
                            return ((Integer) args[0]) == 1 ? "java.sql.Timestamp" : "java.sql.Date";
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });

        final Object value = oracleValue ? new oracle.sql.DATE(TIMESTAMP) : DATE;
        final ResultSet resultSet = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getMetaData":
                            return metadata;
                        case "getObject":
                            return columnLabel.equals(args[0]) ? value : null;
                        case "findColumn":
                            if (useFallback) {
                                throw new SQLFeatureNotSupportedException("Label lookup unsupported");
                            }
                            return 2;
                        case "getDate":
                            return ((Integer) args[0]) == 2 ? DATE : null;
                        case "getTimestamp":
                            return ((Integer) args[0]) == 1 ? TIMESTAMP : null;
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });

        assertSame(DATE, JdbcUtil.getColumnValue(resultSet, columnLabel));
        assertEquals(1, JdbcUtil.getColumnIndex(metadata, columnLabel));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void getColumnValue_labelFallback_retainsNameOnlyLookup(final boolean oracleValue) throws SQLException {
        final Object value = oracleValue ? new oracle.sql.DATE(TIMESTAMP) : DATE;
        final ResultSet resultSet = columnResultSet(value, "java.sql.Timestamp");
        final ResultSetMetaData metadata = resultSet.getMetaData();
        when(resultSet.findColumn("created")).thenThrow(new SQLFeatureNotSupportedException("Label lookup unsupported"));
        when(metadata.getColumnCount()).thenReturn(2);
        when(metadata.getColumnLabel(1)).thenReturn(null);
        when(metadata.getColumnName(1)).thenReturn("CrEaTeD");
        when(metadata.getColumnLabel(2)).thenReturn("another_label");

        assertSame(TIMESTAMP, JdbcUtil.getColumnValue(resultSet, "created"));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void getColumnValue_labelFallback_usesFirstDuplicateLabel(final boolean oracleValue) throws SQLException {
        final Object value = oracleValue ? new oracle.sql.DATE(TIMESTAMP) : DATE;
        final ResultSet resultSet = columnResultSet(value, "java.sql.Timestamp");
        final ResultSetMetaData metadata = resultSet.getMetaData();
        when(resultSet.findColumn("created")).thenThrow(new SQLFeatureNotSupportedException("Label lookup unsupported"));
        when(metadata.getColumnCount()).thenReturn(2);
        when(metadata.getColumnLabel(1)).thenReturn("CREATED");
        when(metadata.getColumnLabel(2)).thenReturn("created");
        when(metadata.getColumnClassName(2)).thenReturn("java.sql.Date");
        when(resultSet.getDate(2)).thenReturn(DATE);

        assertSame(TIMESTAMP, JdbcUtil.getColumnValue(resultSet, "created"));
        verify(metadata, never()).getColumnName(1);
    }

    @ParameterizedTest(name = "failure during name lookup = {0}")
    @ValueSource(booleans = { false, true })
    void getColumnValue_labelFallback_preservesMetadataFailure(final boolean nameLookup) throws SQLException {
        final ResultSet resultSet = columnResultSet(DATE, "java.sql.Timestamp");
        final ResultSetMetaData metadata = resultSet.getMetaData();
        final SQLException failure = new SQLException("Metadata unavailable");
        when(resultSet.findColumn("created")).thenThrow(new SQLFeatureNotSupportedException("Label lookup unsupported"));
        if (nameLookup) {
            when(metadata.getColumnLabel(1)).thenReturn("another_label");
            when(metadata.getColumnName(1)).thenThrow(failure);
        } else {
            when(metadata.getColumnLabel(1)).thenThrow(failure);
        }

        assertSame(failure, assertThrows(SQLException.class, () -> JdbcUtil.getColumnValue(resultSet, "created")));
    }

    // ---- Column Converter Lifecycle & ClassLoader Isolation ----

    @Test
    @Tag("integration")
    void getColumnValue_disposableValueClass_doesNotRetainItsLoader() throws Exception {
        assertProbePasses(RetentionProbe.class, "COLUMN CONVERTER RETENTION PROBE PASSED");
    }

    @Test
    @Tag("integration")
    void getColumnValue_childLoadedJdbcUtilReadsBootstrapValue_doesNotRetainJdbcUtilLoader() throws Exception {
        final Path quietLogging = directory.resolve("log4j2-quiet.xml");
        Files.writeString(quietLogging, "<Configuration status=\"OFF\"><Loggers><Root level=\"error\"/></Loggers></Configuration>");

        assertProbePasses(ChildLoadedJdbcUtilProbe.class, "CHILD-LOADED JDBCUTIL PROBE PASSED", "-Dlog4j2.configurationFile=" + quietLogging.toUri());
    }

    @Test
    void isSameOrAncestorClassLoader_followsParentChainOnly() {
        final ClassLoader application = JdbcUtilTest.class.getClassLoader();
        final ClassLoader child = new ClassLoader(application) {
        };
        final ClassLoader unrelated = new ClassLoader(null) {
        };

        assertTrue(JdbcUtil.isSameOrAncestorClassLoader(null, application), "The bootstrap loader is every loader's ancestor");
        assertTrue(JdbcUtil.isSameOrAncestorClassLoader(null, null));
        assertTrue(JdbcUtil.isSameOrAncestorClassLoader(application, application));
        assertTrue(JdbcUtil.isSameOrAncestorClassLoader(application, child));
        assertTrue(JdbcUtil.isSameOrAncestorClassLoader(ClassLoader.getPlatformClassLoader(), child));
        assertFalse(JdbcUtil.isSameOrAncestorClassLoader(child, application));
        assertFalse(JdbcUtil.isSameOrAncestorClassLoader(application, null));
        assertFalse(JdbcUtil.isSameOrAncestorClassLoader(application, unrelated));
        assertFalse(JdbcUtil.isSameOrAncestorClassLoader(unrelated, application));
    }

    @Test
    void columnConvertersOf_everyLoaderRelation_selectsSameConverters() {
        final Class<?> unrelatedClass = Proxy.newProxyInstance(new ClassLoader(null) {
        }, new Class<?>[] { Runnable.class }, (proxy, method, args) -> null).getClass();
        final Class<?> descendantClass = Proxy.newProxyInstance(new ClassLoader(JdbcUtil.class.getClassLoader()) {
        }, new Class<?>[] { Runnable.class }, (proxy, method, args) -> null).getClass();

        assertSame(JdbcUtil.columnConvertersOf(UUID.class), JdbcUtil.columnConvertersOf(unrelatedClass));
        assertSame(JdbcUtil.columnConvertersOf(UUID.class), JdbcUtil.columnConvertersOf(descendantClass));
        assertSame(JdbcUtil.columnConvertersOf(java.sql.Date.class), JdbcUtil.columnConvertersOf(java.sql.Date.class));
        assertFalse(JdbcUtil.columnConvertersOf(java.sql.Date.class) == JdbcUtil.columnConvertersOf(UUID.class),
                "java.sql.Date values keep their timestamp-aware conversion");
    }

    @Test
    void builtInDaoUpdateMethods_childLoadedJdbcUtil_areFoundWithoutClassPathScan() throws Exception {
        final URL classes = JdbcUtil.class.getProtectionDomain().getCodeSource().getLocation();

        try (URLClassLoader loader = new URLClassLoader(new URL[] { classes }, JdbcUtilTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                if (!name.startsWith("com.landawn.abacus.jdbc.")) {
                    return super.loadClass(name, resolve);
                }

                synchronized (getClassLoadingLock(name)) {
                    final Class<?> loaded = findLoadedClass(name);
                    return loaded != null ? loaded : findClass(name);
                }
            }
        }) {
            final Class<?> jdbcUtil = loader.loadClass(JdbcUtil.class.getName());
            assertSame(loader, jdbcUtil.getClassLoader());

            final java.lang.reflect.Field field = jdbcUtil.getDeclaredField("BUILT_IN_DAO_UPDATE_METHODS");
            field.setAccessible(true);
            final Set<?> methods = (Set<?>) field.get(null);
            final Set<String> signatures = new HashSet<>();

            for (final Object method : methods) {
                final Method m = (Method) method;
                assertSame(loader, m.getDeclaringClass().getClassLoader(), m.toString());
                signatures.add(m.toString());
            }

            assertEquals(signaturesOf(JdbcUtil.BUILT_IN_DAO_UPDATE_METHODS), signatures);
        }
    }

    @Test
    void builtInDaoUpdateMethods_matchPackageScan() {
        final Set<String> scanned = new HashSet<>();

        for (final Class<?> cls : ClassUtil.findClassesInPackage(Dao.class.getPackageName(), false, true)) {
            if (!DaoBase.class.isAssignableFrom(cls)) {
                continue;
            }

            for (final Method method : cls.getDeclaredMethods()) {
                if (Modifier.isPublic(method.getModifiers()) && !Modifier.isStatic(method.getModifiers()) && method.getAnnotation(NonDBOperation.class) == null
                        && JdbcUtil.UPDATE_METHOD_NAME_SET.stream().anyMatch(e -> Strings.containsIgnoreCase(method.getName(), e))) {
                    scanned.add(method.toString());
                }
            }
        }

        assertFalse(scanned.isEmpty());
        assertEquals(scanned, signaturesOf(JdbcUtil.BUILT_IN_DAO_UPDATE_METHODS));
    }

    // ---- Runtime Isolation (Optional/Variant Spring & Isolated Async Executor) ----

    @ParameterizedTest(name = "Spring JDBC present = {0}")
    @ValueSource(booleans = { false, true })
    @SuppressWarnings("unchecked")
    void localTransactionsRemainIndependentOfAbsentOrIncompleteSpring(final boolean jdbcPresent) throws Exception {
        final DataSource source = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);

        try (var loader = new IsolatedJdbcLoader(jdbcPresent)) {
            if (jdbcPresent) {
                assertSame(loader, Class.forName(DataSourceUtils.class.getName(), false, loader).getClassLoader());
            }
            final Class<?> caller = Class.forName(LocalCaller.class.getName(), true, loader);
            final var probe = (Consumer<DataSource>) caller.getConstructor().newInstance();
            probe.accept(source);
        }

        verify(source).getConnection();
        verify(connection).commit();
        verify(connection).close();
    }

    @ParameterizedTest(name = "Spring API without {0}")
    @ValueSource(strings = { "isTransactionActive", "setConnection", "savepoint", "getSavepoint" })
    @SuppressWarnings("unchecked")
    void missingSpringMethods_preserveResourceAndSavepointOwnership(final String missing) throws Exception {
        final Class<?> api = switch (missing) {
            case "savepoint" -> TransactionSynchronization.class;
            case "getSavepoint" -> AbstractTransactionStatus.class;
            default -> ConnectionHolder.class;
        };
        final String[] methods = "savepoint".equals(missing) ? new String[] { "savepoint", "savepointRollback" } : new String[] { missing };
        final byte[] definition = new ByteBuddy().redefine(api).visit(new MemberRemoval().stripMethods(ElementMatchers.namedOneOf(methods))).make().getBytes();

        try (var loader = new IsolatedJdbcLoader(true, Map.of(api.getName(), definition))) {
            assertSame(loader, Class.forName(api.getName(), false, loader).getClassLoader());
            final Class<?> caller = Class.forName(SpringCaller.class.getName(), true, loader);
            ((Consumer<String>) caller.getConstructor().newInstance()).accept(missing);
        }
    }

    @Test
    void rejectedAsyncSubmission_closesAutomaticQueriesAndPreservesCleanupErrors() throws Exception {
        final var sharedPool = JdbcUtil.asyncExecutor.getExecutor();
        try (var loader = new IsolatedJdbcLoader(false)) {
            final Class<?> caller = Class.forName(AsyncCaller.class.getName(), true, loader);
            assertSame(loader, caller.getClassLoader());
            assertSame(loader, Class.forName(JdbcUtil.class.getName(), false, loader).getClassLoader());
            ((Runnable) caller.getConstructor().newInstance()).run();
        }
        assertSame(sharedPool, JdbcUtil.asyncExecutor.getExecutor());
    }

    // ---- Helpers & Fixtures ----

    private static Stream<Arguments> timezoneTypes() {
        return Stream.of(ColumnAccess.values()).flatMap(access -> Stream.of(false, true).map(local -> Arguments.of(access, local)));
    }

    private static Stream<Arguments> dateTypes() {
        return Stream.of(ColumnAccess.values())
                .flatMap(access -> Stream.of("java.sql.Timestamp", "oracle.sql.TIMESTAMP", "java.sql.Date")
                        .map(metadataClass -> Arguments.of(access, metadataClass)));
    }

    private static Stream<Arguments> labelResolutionScenarios() {
        return Stream.of(false, true)
                .flatMap(oracle -> Stream.of(false, true)
                        .flatMap(fallback -> Stream.of("created", "CrEaTeD").map(label -> Arguments.of(oracle, fallback, label))));
    }

    private static Object defaultValue(final Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        } else if (type == boolean.class) {
            return false;
        } else if (type == char.class) {
            return (char) 0;
        } else if (type == byte.class) {
            return (byte) 0;
        } else if (type == short.class) {
            return (short) 0;
        } else if (type == int.class) {
            return 0;
        } else if (type == long.class) {
            return 0L;
        } else if (type == float.class) {
            return 0F;
        } else {
            return 0D;
        }
    }

    private static ResultSet columnResultSet(final Object value, final String metadataClass) throws SQLException {
        final ResultSet resultSet = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(resultSet.getMetaData()).thenReturn(metadata);
        when(resultSet.findColumn("created")).thenReturn(1);
        when(metadata.getColumnCount()).thenReturn(1);
        when(metadata.getColumnLabel(1)).thenReturn("created");
        when(metadata.getColumnClassName(1)).thenReturn(metadataClass);
        when(resultSet.getObject(1)).thenReturn(value);
        when(resultSet.getObject("created")).thenReturn(value);
        when(resultSet.getTimestamp(1)).thenReturn(TIMESTAMP);
        when(resultSet.getTimestamp("created")).thenReturn(TIMESTAMP);
        when(resultSet.getDate(1)).thenReturn(DATE);
        when(resultSet.next()).thenReturn(true, false);
        return resultSet;
    }

    private enum ColumnAccess {
        INDEX, LABEL, ALL_VALUES;

        Object read(final ResultSet resultSet) throws SQLException {
            return switch (this) {
                case INDEX -> JdbcUtil.getColumnValue(resultSet, 1);
                case LABEL -> JdbcUtil.getColumnValue(resultSet, "created");
                case ALL_VALUES -> {
                    final List<?> values = JdbcUtil.getAllColumnValues(resultSet, 1);
                    assertEquals(1, values.size());
                    yield values.get(0);
                }
            };
        }
    }

    private static Set<String> signaturesOf(final Set<Method> methods) {
        final Set<String> signatures = new HashSet<>();

        for (final Method method : methods) {
            signatures.add(method.toString());
        }

        return signatures;
    }

    private void assertProbePasses(final Class<?> probe, final String successMessage, final String... jvmOptions) throws Exception {
        final Path output = directory.resolve(probe.getSimpleName() + ".log");
        final String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        final List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", executable).toString(), "-Xms16m", "-Xmx64m",
                "-XX:+UseSerialGC", "-XX:ActiveProcessorCount=2", "-XX:-DisableExplicitGC"));
        command.addAll(List.of(jvmOptions));
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), probe.getName()));
        final Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();

        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), probe.getSimpleName() + " did not finish");
            final String diagnostic = Files.readString(output);
            assertEquals(0, process.exitValue(), diagnostic);
            assertTrue(diagnostic.contains(successMessage), diagnostic);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    private static void awaitCollection(final WeakReference<?> reference, final String failure) throws InterruptedException {
        for (int attempt = 0; attempt < 50 && reference.get() != null; attempt++) {
            System.gc();
            Thread.sleep(20);
        }

        if (reference.get() != null) {
            throw new AssertionError(failure);
        }
    }

    private static ResultSet resultSetReturning(final Object value) {
        return (ResultSet) Proxy.newProxyInstance(JdbcUtilTest.class.getClassLoader(), new Class<?>[] { ResultSet.class }, (proxy, method, args) -> {
            if (method.getName().equals("getObject")) {
                return value;
            }
            if (method.getName().equals("close")) {
                return null;
            }
            throw new AssertionError("Unexpected ResultSet operation: " + method.getName());
        });
    }

    public static final class RetentionProbe {
        public static void main(final String[] args) throws Exception {
            awaitCollection(readDisposableValue(new ClassLoader(RetentionProbe.class.getClassLoader()) {
            }), "The column converter cache retains a discarded value class loader");
            awaitCollection(readDisposableValue(new ClassLoader(null) {
            }), "The column converter cache retains a discarded unrelated value class loader");
            awaitCollection(readHiddenValue(false), "The column converter cache retains a discarded hidden class");
            awaitCollection(readHiddenValue(true), "The column converter cache retains a discarded hidden array component");

            System.out.println("COLUMN CONVERTER RETENTION PROBE PASSED");
        }

        private static WeakReference<ClassLoader> readDisposableValue(final ClassLoader loader) throws Exception {
            final Object value = Proxy.newProxyInstance(loader, new Class<?>[] { Runnable.class }, (proxy, method, args) -> null);

            try (ResultSet resultSet = resultSetReturning(value)) {
                if (JdbcUtil.getColumnValue(resultSet, 1) != value || JdbcUtil.getColumnValue(resultSet, "value") != value) {
                    throw new AssertionError("The converter must preserve unrecognized driver values by identity");
                }
            }

            return new WeakReference<>(loader);
        }

        private static WeakReference<Class<?>> readHiddenValue(final boolean array) throws Exception {
            final Class<?> type;
            try (var bytes = RetentionProbe.class.getResourceAsStream("JdbcUtilTest$HiddenValue.class")) {
                type = MethodHandles.lookup().defineHiddenClass(bytes.readAllBytes(), true).lookupClass();
            }
            final Object value = array ? java.lang.reflect.Array.newInstance(type, 0, 0) : type.getDeclaredConstructor().newInstance();
            try (ResultSet rows = resultSetReturning(value)) {
                if (JdbcUtil.getColumnValue(rows, 1) != value) {
                    throw new AssertionError("The hidden class value must be returned by identity");
                }
            }
            return new WeakReference<>(type);
        }
    }

    static final class HiddenValue {
    }

    public static final class ChildLoadedJdbcUtilProbe {
        public static void main(final String[] args) throws Exception {
            Class.forName(JdbcUtil.class.getName(), true, JdbcUtil.class.getClassLoader());

            awaitCollection(readThroughChildLoadedJdbcUtil(), "Reading a bootstrap-class value retains the loader of a child-loaded JdbcUtil");

            System.out.println("CHILD-LOADED JDBCUTIL PROBE PASSED");
        }

        private static WeakReference<ClassLoader> readThroughChildLoadedJdbcUtil() throws Exception {
            final URL classes = JdbcUtil.class.getProtectionDomain().getCodeSource().getLocation();
            final URLClassLoader loader = new URLClassLoader(new URL[] { classes }, ChildLoadedJdbcUtilProbe.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
                    if (!name.startsWith("com.landawn.abacus.jdbc.")) {
                        return super.loadClass(name, resolve);
                    }

                    synchronized (getClassLoadingLock(name)) {
                        final Class<?> loaded = findLoadedClass(name);
                        return loaded != null ? loaded : findClass(name);
                    }
                }
            };

            final UUID value = UUID.randomUUID();
            final Throwable[] failure = new Throwable[1];
            final Thread reader = new Thread(() -> {
                try (ResultSet resultSet = resultSetReturning(value)) {
                    final Class<?> jdbcUtil = loader.loadClass(JdbcUtil.class.getName());

                    if (jdbcUtil.getClassLoader() != loader) {
                        throw new AssertionError("JdbcUtil was not loaded by the child loader");
                    }

                    final Method byIndex = jdbcUtil.getMethod("getColumnValue", ResultSet.class, int.class);
                    final Method byLabel = jdbcUtil.getMethod("getColumnValue", ResultSet.class, String.class);

                    if (byIndex.invoke(null, resultSet, 1) != value || byLabel.invoke(null, resultSet, "value") != value) {
                        throw new AssertionError("The converter must preserve bootstrap-class values by identity");
                    }
                } catch (final Throwable e) {
                    failure[0] = e;
                }
            });
            reader.start();
            reader.join();

            if (failure[0] != null) {
                throw new AssertionError(failure[0]);
            }

            loader.close();

            return new WeakReference<>(loader);
        }
    }

    public static final class SpringCaller implements Consumer<String> {
        @Override
        public void accept(final String missing) {
            assertTrue(JdbcUtil.isInSpring);
            switch (missing) {
                case "setConnection", "isTransactionActive" -> checkConnectionOwnership(missing);
                case "savepoint", "getSavepoint" -> checkNestedRollback("getSavepoint".equals(missing));
                default -> throw new AssertionError(missing);
            }
        }

        private static void checkConnectionOwnership(final String missing) {
            final DataSource source = mock(DataSource.class);
            final Connection connection = mock(Connection.class);
            final ConnectionHolder holder = new ConnectionHolder(connection);
            TransactionSynchronizationManager.bindResource(source, holder);
            try {
                if ("isTransactionActive".equals(missing)) {
                    assertTrue(JdbcUtil.mayRunInTransaction(source));
                    assertFalse(JdbcUtil.hasSpringTransactionCompleted(holder));
                    final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> JdbcUtil.isInTransaction(source));
                    assertTrue(failure.getMessage().contains("isTransactionActive"), failure::getMessage);
                } else {
                    JdbcUtil.detachAbortedSpringConnection(connection, source);
                    assertSame(connection, holder.getConnection());
                    assertDoesNotThrow(() -> verify(connection, never()).close());
                }
            } finally {
                TransactionSynchronizationManager.unbindResource(source);
            }
        }

        private static void checkNestedRollback(final boolean callbacksAvailable) {
            final var owner = new SpringTransactionOwners.Owner(() -> false, "nested");
            final List<String> calls = new ArrayList<>();
            final Object source = new Object();
            final Object scope = new Object();
            TransactionSynchronizationManager.initSynchronization();
            try {
                final SpringRollbackActions actions = SpringRollbackActions.registerFirst(owner);
                assertTrue(SpringRollbackActions.register(source, () -> calls.add("outer")));
                SpringRollbackActions.preparingNestedScope(owner, scope);
                if (callbacksAvailable) {
                    actions.savepoint(new Object());
                    actions.savepoint(new Object());
                }
                SpringRollbackActions.nestedScopeStarted(owner, scope, true);
                assertTrue(SpringRollbackActions.register(source, () -> calls.add("nested")));

                actions.nestedScopeRolledBack(scope);
                assertTrue(calls.isEmpty());
                actions.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
                assertEquals(List.of("nested", "outer"), calls);
            } finally {
                TransactionSynchronizationManager.clearSynchronization();
            }
        }
    }

    public static final class AsyncCaller implements Runnable {
        @Override
        public void run() {
            final ExecutorService pool = (ExecutorService) JdbcUtil.asyncExecutor.getExecutor();
            try {
                JdbcUtil.asyncExecutor.shutdown();
                final PreparedStatement owned = mock(PreparedStatement.class);
                final PreparedStatement retained = mock(PreparedStatement.class);
                final IllegalStateException cleanup = new IllegalStateException("close failed");
                final PreparedQuery automatic = new PreparedQuery(owned).onClose(() -> {
                    throw cleanup;
                });

                final IllegalStateException rejected = assertThrows(IllegalStateException.class, () -> automatic.callAsync(q -> 1));
                assertTrue(rejected.getMessage().contains("shut down"), rejected::getMessage);
                assertArrayEquals(new Throwable[] { cleanup }, rejected.getSuppressed());
                assertDoesNotThrow(() -> verify(owned).close());

                try (PreparedQuery reusable = new PreparedQuery(retained).closeAfterExecution(false)) {
                    assertThrows(IllegalStateException.class, () -> reusable.runAsync(q -> {
                        throw new AssertionError("rejected task was run");
                    }));
                    assertDoesNotThrow(() -> verify(retained, never()).close());
                }
                assertDoesNotThrow(() -> verify(retained).close());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    public static final class LocalCaller implements Consumer<DataSource> {
        @Override
        public void accept(final DataSource source) {
            assertFalse(JdbcUtil.isInSpring);
            final Connection left = mock(Connection.class);
            assertTrue(DataTransferUtil.isSameConnection(left, left));
            assertFalse(DataTransferUtil.isSameConnection(left, mock(Connection.class)));
            assertSame(source, JdbcUtil.dataSourceOutsideSpringTransaction(source));
            assertFalse(JdbcUtil.isSpringTransactionalUsed(source));
            assertNull(JdbcUtil.boundSpringResource(source));
            assertNull(JdbcUtil.suspendSpringTransactional(source));
            assertNull(JdbcUtil.springResourceRecordingCompletion(source));
            assertFalse(JdbcUtil.hasSpringTransactionCompleted(new Object()));
            assertFalse(JdbcUtil.registerSpringRollbackAction(source, () -> {
                throw new AssertionError("no Spring transaction");
            }));
            JdbcUtil.doNotUseSpringTransactional(true);
            JdbcUtil.doNotUseSpringTransactional(false);
            assertNull(Jdbc.HandlerFactory.get("unregistered"));
            assertNull(Jdbc.HandlerFactory.get(EmptyHandler.class));
            final var handler = Jdbc.HandlerFactory.getOrCreate(EmptyHandler.class);
            try {
                assertTrue(handler instanceof EmptyHandler);
                assertSame(handler, Jdbc.HandlerFactory.get(EmptyHandler.class));
            } finally {
                Jdbc.HandlerFactory.unregister(EmptyHandler.class.getName());
            }

            assertDoesNotThrow(() -> {
                final SqlTransaction transaction = JdbcUtil.beginTransaction(source, IsolationLevel.READ_COMMITTED);
                try {
                    assertTrue(JdbcUtil.isInTransaction(source));
                    assertTrue(JdbcUtil.callIgnoringSpringTransaction(() -> JdbcUtil.isInTransaction(source)));
                    transaction.commit();
                } finally {
                    transaction.rollbackIfNotCommitted();
                }
                assertFalse(JdbcUtil.isInTransaction(source));
            });
        }
    }

    private static final class IsolatedJdbcLoader extends URLClassLoader {
        private final boolean jdbcPresent;
        private final Map<String, byte[]> springTypes;

        IsolatedJdbcLoader(final boolean jdbcPresent) {
            this(jdbcPresent, Map.of());
        }

        IsolatedJdbcLoader(final boolean jdbcPresent, final Map<String, byte[]> springTypes) {
            super(new URL[] { location(JdbcUtil.class), location(LocalCaller.class), location(DataSourceUtils.class),
                    location(TransactionSynchronization.class) }, JdbcUtil.class.getClassLoader());
            this.jdbcPresent = jdbcPresent;
            this.springTypes = springTypes;
        }

        private static URL location(final Class<?> type) {
            return type.getProtectionDomain().getCodeSource().getLocation();
        }

        @Override
        protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
            final boolean springJdbc = jdbcPresent && name.startsWith("org.springframework.jdbc.");
            final boolean springTx = !springTypes.isEmpty() && name.startsWith("org.springframework.transaction.");
            if (springTypes.isEmpty() && !springJdbc && name.startsWith("org.springframework.")) {
                throw new ClassNotFoundException(name);
            }
            if (!springJdbc && !springTx && !name.startsWith("com.landawn.abacus.jdbc.")) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> type = findLoadedClass(name);
                if (type == null) {
                    final byte[] definition = springTypes.get(name);
                    type = definition == null ? findClass(name) : defineClass(name, definition, 0, definition.length);
                }
                if (resolve) {
                    resolveClass(type);
                }
                return type;
            }
        }
    }

    public static class CaseClashAccount {
        @Id
        public long id;
        public String name;
        public String email;
        public String STATUS;
        public SortedExclusionAddress home;

        @JoinedBy("id=SortedExclusionOrder.accountId")
        public List<SortedExclusionOrder> status;

        @JoinedBy("id=SortedExclusionAddress.street")
        public SortedExclusionAddress manager;
    }

    public static class PlainAccount {
        @Id
        private long id;
        private String name;
        private String email;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public String getEmail() {
            return email;
        }

        public void setEmail(final String email) {
            this.email = email;
        }
    }

    public static class JoinedAccount {
        @Id
        private long id;
        private String name;
        private String email;
        private SortedExclusionAddress address;

        @JoinedBy("id=SortedExclusionOrder.accountId")
        private List<SortedExclusionOrder> orders;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public String getEmail() {
            return email;
        }

        public void setEmail(final String email) {
            this.email = email;
        }

        public SortedExclusionAddress getAddress() {
            return address;
        }

        public void setAddress(final SortedExclusionAddress address) {
            this.address = address;
        }

        public List<SortedExclusionOrder> getOrders() {
            return orders;
        }

        public void setOrders(final List<SortedExclusionOrder> orders) {
            this.orders = orders;
        }
    }

    public static class SortedExclusionAddress {
        private String street;
        private String city;

        public String getStreet() {
            return street;
        }

        public void setStreet(final String street) {
            this.street = street;
        }

        public String getCity() {
            return city;
        }

        public void setCity(final String city) {
            this.city = city;
        }
    }

    public static class SortedExclusionOrder {
        @Id
        private long id;
        private long accountId;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public long getAccountId() {
            return accountId;
        }

        public void setAccountId(final long accountId) {
            this.accountId = accountId;
        }
    }
}
