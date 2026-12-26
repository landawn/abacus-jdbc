package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Array;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.u.Nullable;
import com.landawn.abacus.util.u.Optional;
import com.landawn.abacus.util.u.OptionalBoolean;
import com.landawn.abacus.util.u.OptionalByte;
import com.landawn.abacus.util.u.OptionalChar;
import com.landawn.abacus.util.u.OptionalDouble;
import com.landawn.abacus.util.u.OptionalFloat;
import com.landawn.abacus.util.u.OptionalInt;
import com.landawn.abacus.util.u.OptionalLong;
import com.landawn.abacus.util.u.OptionalShort;

class DaoImplReadOperationsTest extends DaoImplReadOperationsTestSupport {
    private static final long ID = 37L;
    private static final Condition BY_ID = Filters.eq("id", ID);

    private final DataSource source = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final PreparedStatement statement = mock(PreparedStatement.class);
    private final ResultSet rows = mock(ResultSet.class);

    @BeforeEach
    void setUpDriver() throws SQLException {
        final DatabaseMetaData database = mock(DatabaseMetaData.class);
        when(database.getDatabaseProductName()).thenReturn("H2");
        when(database.getDatabaseProductVersion()).thenReturn("2");
        when(source.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(database);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.getConnection()).thenReturn(connection);
        when(statement.executeQuery()).thenReturn(rows);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(COLUMNS.size());
        for (int i = 0; i < COLUMNS.size(); i++) {
            when(metadata.getColumnLabel(i + 1)).thenReturn(COLUMNS.get(i));
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("callbackReads")
    void collectionRead_onlyAcceptedRowsReachTheMapperOrConsumer(final String name, final ReadOperation operation) throws SQLException {
        final var dao = dao(DaoStyle.MAPPED);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getInt("score")).thenReturn(21, 9);
        when(rows.getString("name")).thenReturn("first", "second");

        assertEquals(operation.filtered() ? List.of("first") : List.of("first", "second"), operation.action().apply(dao, BY_ID));
        verifyRead();
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("singleReads")
    void singleRead_emptyCursorDoesNotCallTheMapper(final DaoStyle style, final String name, final SingleOperation operation) throws SQLException {
        final var dao = dao(style);

        assertEquals(Optional.empty(), operation.action().apply(dao, BY_ID));
        verify(rows, never()).getString("name");
        verify(rows, never()).getString(1);
        verify(statement).setFetchSize(operation.unique() ? 2 : 1);
        verifyRead();
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("collectionReads")
    void collectionRead_cursorFailure_preservesCauseAndClosesAllResources(final DaoStyle style, final String name, final ReadOperation operation)
            throws SQLException {
        final var dao = dao(style);
        final SQLException failure = new SQLException("cursor failed", "08006");
        when(rows.next()).thenThrow(failure);

        assertFailure(style == DaoStyle.UNCHECKED || operation.streaming(), failure, () -> operation.action().apply(dao, BY_ID));
        verifyRead();
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("singleReads")
    void singleRead_mapperFailure_keepsTheFetchHintAndClosesAllResources(final DaoStyle style, final String name, final SingleOperation operation)
            throws SQLException {
        final var dao = dao(style);
        final SQLException failure = new SQLException("conversion failed", "22018");
        when(rows.next()).thenReturn(true, false);
        when(rows.getString("name")).thenThrow(failure);
        when(rows.getString(1)).thenThrow(failure);

        assertFailure(style == DaoStyle.UNCHECKED, failure, () -> operation.action().apply(dao, BY_ID));
        verify(statement).setFetchSize(operation.unique() ? 2 : 1);
        verifyRead();
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("paginationForms")
    void paginate_emptyFirstPage_bindsOnceAndReleasesTheCursor(final DaoStyle style, final PaginationForm form) throws SQLException {
        final var dao = dao(style);
        try (var pages = paginate(dao, form, (q, previous) -> {
            assertNull(previous);
            q.setLong(1, ID);
        }, rs -> rs.next() ? List.of(rs.getLong(1)) : List.of())) {
            verify(statement, never()).executeQuery();
            assertTrue(pages.limit(2).toList().isEmpty());
        }
        verifyRead();
    }

    @ParameterizedTest(name = "{0} by {1}")
    @MethodSource("scalarReads")
    void scalarRead_bindsTheRequestedIdAndUsesTheTypedGetter(final String operation, final String selector, final Object expected,
            final Throwables.Function<CrudDao<Record, Long, ?>, Object, SQLException> read) throws SQLException {
        final var dao = dao(DaoStyle.MAPPED);
        when(rows.next()).thenReturn(true, false);
        when(rows.getBoolean(1)).thenReturn(true);
        when(rows.getString(1)).thenReturn("Z");
        when(rows.getByte(1)).thenReturn((byte) 7);
        when(rows.getShort(1)).thenReturn((short) 808);
        when(rows.getInt(1)).thenReturn(91);
        when(rows.getLong(1)).thenReturn(5_000_000_000L);
        when(rows.getFloat(1)).thenReturn(3.25f);
        when(rows.getDouble(1)).thenReturn(-4.75d);
        when(rows.getDate(1)).thenReturn(Date.valueOf("2024-02-29"));
        when(rows.getTime(1)).thenReturn(Time.valueOf("01:23:45"));
        when(rows.getTimestamp(1)).thenReturn(Timestamp.valueOf("2024-02-29 01:23:45.123456789"));
        when(rows.getBytes(1)).thenReturn(new byte[] { 0, -1 });

        final Object actual = read.apply(dao);
        if (expected instanceof final byte[] bytes) {
            assertArrayEquals(bytes, (byte[]) actual);
        } else {
            assertEquals(expected, actual);
        }
        verifyRead();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void queryForUniqueNonNull_duplicateRowsRejectSecondValueForIdOrCondition(final boolean byId) throws SQLException {
        final var dao = dao(DaoStyle.MAPPED);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getString(1)).thenReturn("first");

        final Jdbc.RowMapper<String> mapper = rs -> rs.getString(1);
        assertThrows(DuplicateResultException.class,
                byId ? () -> dao.queryForUniqueNonNull("name", ID, mapper) : () -> dao.queryForUniqueNonNull("name", BY_ID, mapper));
        verify(rows).getString(1);
        verifyRead();
    }

    @ParameterizedTest(name = "unique = {0}")
    @ValueSource(booleans = { false, true })
    void mappedIdRead_missingRow_doesNotInvokeTheMapper(final boolean unique) throws SQLException {
        final var dao = dao(DaoStyle.MAPPED);
        final Jdbc.RowMapper<String> mapper = rs -> {
            throw new AssertionError("no row to map");
        };

        assertEquals(Optional.empty(), unique ? dao.queryForUniqueNonNull("name", ID, mapper) : dao.queryForSingleNonNull("name", ID, mapper));
        verifyRead();
    }

    @Test
    void exists_andFindFirst_emptyCursor_preserveAbsence() throws SQLException {
        final var dao = dao(DaoStyle.MAPPED);
        assertFalse(dao.exists(BY_ID));
        verifyRead();
        clearInvocations(source, connection, statement, rows);
        assertEquals(Optional.empty(), dao.findFirst(BY_ID));
        verifyRead();
    }

    private CrudDao<Record, Long, ?> dao(final DaoStyle style) throws SQLException {
        final CrudDao<Record, Long, ?> dao = switch (style) {
            case MAPPED -> JdbcUtil.createDao(RecordDao.class, source);
            case DRIVER_TYPES -> JdbcUtil.createDao(RawRecordDao.class, source);
            case UNCHECKED -> JdbcUtil.createDao(UncheckedRecordDao.class, source);
        };
        // Exclude the connection used for dialect discovery.
        clearInvocations(source, connection, statement, rows);
        return dao;
    }

    private void verifyRead() throws SQLException {
        verify(source).getConnection();
        verify(statement).setLong(1, ID);
        verify(statement).executeQuery();
        verify(rows).close();
        verify(statement).close();
        verify(connection).close();
    }

    private static void assertFailure(final boolean unchecked, final SQLException failure, final Executable operation) {
        if (unchecked) {
            assertSame(failure, assertThrows(UncheckedSQLException.class, operation).getCause());
        } else {
            assertSame(failure, assertThrows(SQLException.class, operation));
        }
    }

    private static Stream<Arguments> scalarReads() {
        return Stream.of(scalar("boolean", OptionalBoolean.of(true), d -> d.queryForBoolean("score", ID), d -> d.queryForBoolean("score", BY_ID)),
                scalar("char", OptionalChar.of('Z'), d -> d.queryForChar("name", ID), d -> d.queryForChar("name", BY_ID)),
                scalar("byte", OptionalByte.of((byte) 7), d -> d.queryForByte("score", ID), d -> d.queryForByte("score", BY_ID)),
                scalar("short", OptionalShort.of((short) 808), d -> d.queryForShort("score", ID), d -> d.queryForShort("score", BY_ID)),
                scalar("int", OptionalInt.of(91), d -> d.queryForInt("score", ID), d -> d.queryForInt("score", BY_ID)),
                scalar("long", OptionalLong.of(5_000_000_000L), d -> d.queryForLong("id", ID), d -> d.queryForLong("id", BY_ID)),
                scalar("float", OptionalFloat.of(3.25f), d -> d.queryForFloat("score", ID), d -> d.queryForFloat("score", BY_ID)),
                scalar("double", OptionalDouble.of(-4.75d), d -> d.queryForDouble("score", ID), d -> d.queryForDouble("score", BY_ID)),
                scalar("string", Nullable.of("Z"), d -> d.queryForString("name", ID), d -> d.queryForString("name", BY_ID)),
                scalar("date", Nullable.of(Date.valueOf("2024-02-29")), d -> d.queryForDate("name", ID), d -> d.queryForDate("name", BY_ID)),
                scalar("time", Nullable.of(Time.valueOf("01:23:45")), d -> d.queryForTime("name", ID), d -> d.queryForTime("name", BY_ID)),
                scalar("timestamp", Nullable.of(Timestamp.valueOf("2024-02-29 01:23:45.123456789")), d -> d.queryForTimestamp("name", ID),
                        d -> d.queryForTimestamp("name", BY_ID)),
                scalar("bytes", new byte[] { 0, -1 }, d -> d.queryForBytes("name", ID).orElseNull(), d -> d.queryForBytes("name", BY_ID).orElseNull()),
                scalar("single value", Nullable.of("Z"), d -> d.queryForSingleValue("name", ID, String.class),
                        d -> d.queryForSingleValue("name", BY_ID, String.class)),
                scalar("unique value", Nullable.of("Z"), d -> d.queryForUniqueValue("name", ID, String.class),
                        d -> d.queryForUniqueValue("name", BY_ID, String.class)),
                scalar("single non-null", Optional.of("Z"), d -> d.queryForSingleNonNull("name", ID, String.class),
                        d -> d.queryForSingleNonNull("name", BY_ID, String.class)),
                scalar("unique non-null", Optional.of("Z"), d -> d.queryForUniqueNonNull("name", ID, String.class),
                        d -> d.queryForUniqueNonNull("name", BY_ID, String.class)),
                scalar("mapped single", Optional.of("Z"), d -> d.queryForSingleNonNull("name", ID, rs -> rs.getString(1)),
                        d -> d.queryForSingleNonNull("name", BY_ID, rs -> rs.getString(1))),
                scalar("mapped unique", Optional.of("Z"), d -> d.queryForUniqueNonNull("name", ID, rs -> rs.getString(1)),
                        d -> d.queryForUniqueNonNull("name", BY_ID, rs -> rs.getString(1))))
                .flatMap(s -> s);
    }

    private static Stream<Arguments> scalar(final String operation, final Object expected,
            final Throwables.Function<CrudDao<Record, Long, ?>, Object, SQLException> byId,
            final Throwables.Function<CrudDao<Record, Long, ?>, Object, SQLException> byCondition) {
        return Stream.of(Arguments.of(operation, "id", expected, byId), Arguments.of(operation, "condition", expected, byCondition));
    }

    // ---- Lazy stream failure & resource cleanup ----

    private static final Condition STREAM_CONDITION = Filters.gt("id", 0L);

    @ParameterizedTest(name = "{0}, preparation failure={1}")
    @MethodSource("streamFailureCases")
    void stream_executionIsLazyAndSqlFailureClosesOwnedResources(final StreamCase scenario, final boolean preparationFailure) throws SQLException {
        final DataSource dataSource = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final SQLException failure = new SQLException("stream execution failed", "42000");
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("H2");
        when(metadata.getDatabaseProductVersion()).thenReturn("2");
        if (preparationFailure) {
            when(conn.prepareStatement(anyString())).thenThrow(failure);
        } else {
            when(conn.prepareStatement(anyString())).thenReturn(stmt);
        }
        when(stmt.getConnection()).thenReturn(conn);
        when(stmt.executeQuery()).thenThrow(failure);
        final RecordDao dao = JdbcUtil.createDao(RecordDao.class, dataSource);
        clearInvocations(dataSource, conn, stmt);

        try (com.landawn.abacus.util.stream.Stream<?> streamRows = scenario.create.apply(dao)) {
            verify(dataSource, never()).getConnection();
            verify(conn, never()).prepareStatement(anyString());
            assertSame(failure, assertThrows(UncheckedSQLException.class, streamRows::toList).getCause());
        }

        if (preparationFailure) {
            verify(stmt, never()).close();
        } else {
            verify(stmt).close();
        }
        verify(conn).close();
    }

    private static Stream<Arguments> streamFailureCases() {
        return Stream
                .of(new StreamCase("entity", d -> d.stream(STREAM_CONDITION)),
                        new StreamCase("row mapper", d -> d.stream(STREAM_CONDITION, rs -> rs.getString("name"))),
                        new StreamCase("bi-row mapper", d -> d.stream(STREAM_CONDITION, (rs, labels) -> rs.getString("name"))),
                        new StreamCase("row filter", d -> d.stream(STREAM_CONDITION, rs -> true, rs -> rs.getString("name"))),
                        new StreamCase("bi-row filter", d -> d.stream(STREAM_CONDITION, (rs, labels) -> true, (rs, labels) -> rs.getString("name"))),
                        new StreamCase("selected entity", d -> d.stream(COLUMNS, STREAM_CONDITION)),
                        new StreamCase("selected row mapper", d -> d.stream(COLUMNS, STREAM_CONDITION, rs -> rs.getString("name"))),
                        new StreamCase("selected bi-row mapper", d -> d.stream(COLUMNS, STREAM_CONDITION, (rs, labels) -> rs.getString("name"))),
                        new StreamCase("selected row filter", d -> d.stream(COLUMNS, STREAM_CONDITION, rs -> true, rs -> rs.getString("name"))),
                        new StreamCase("selected bi-row filter",
                                d -> d.stream(COLUMNS, STREAM_CONDITION, (rs, labels) -> true, (rs, labels) -> rs.getString("name"))))
                .flatMap(scenario -> Stream.of(Arguments.of(scenario, false), Arguments.of(scenario, true)));
    }

    private record StreamCase(String name, Function<RecordDao, com.landawn.abacus.util.stream.Stream<?>> create) {
        @Override
        public String toString() {
            return name;
        }
    }

    // ---- Driver fetch-hint capabilities & row limits ----

    @Table("fetch_items")
    public record FetchItem(@Id long id) {
    }

    interface FetchItemDao extends ReadOnlyDao<FetchItem, FetchItemDao> {
        @Query("select count(*) from fetch_items where id = ?")
        long countFor(long id) throws SQLException;

        @Query(value = "select count(*) from fetch_items", fetchSize = 10)
        long countWithExplicitFetchSize() throws SQLException;
    }

    @Nested
    @Tag("integration")
    class FetchHintsTests {
        @ParameterizedTest
        @ValueSource(strings = { "getFetchDirection", "setFetchDirection", "getFetchSize", "setFetchSize", "getMaxRows", "positiveLimit" })
        void implicitHintsRespectDriverCapabilitiesAndRowLimits(final String scenario) throws SQLException {
            final JdbcDataSource database = new JdbcDataSource();
            database.setURL("jdbc:h2:mem:hints_" + UUID.randomUUID());
            final List<PreparedStatement> statements = new ArrayList<>();
            final List<Connection> connections = new ArrayList<>();

            try (Connection keeper = database.getConnection();
                 Statement setup = keeper.createStatement()) {
                setup.execute("create table fetch_items (id bigint primary key)");
                setup.execute("insert into fetch_items values (1), (2)");

                final DataSource ds = mock(DataSource.class);
                doAnswer(open -> {
                    final Connection physical = database.getConnection();
                    connections.add(physical);
                    final Connection conn = mock(Connection.class, delegatesTo(physical));
                    doAnswer(prepare -> {
                        final PreparedStatement driver = physical.prepareStatement(prepare.getArgument(0, String.class));
                        final PreparedStatement stmt = mock(PreparedStatement.class, delegatesTo(driver));
                        statements.add(stmt);
                        final SQLFeatureNotSupportedException unsupported = new SQLFeatureNotSupportedException(scenario);
                        switch (scenario) {
                            case "getFetchDirection" -> doThrow(unsupported).when(stmt).getFetchDirection();
                            case "setFetchDirection" -> doThrow(unsupported).when(stmt).setFetchDirection(anyInt());
                            case "getFetchSize" -> doThrow(unsupported).when(stmt).getFetchSize();
                            case "setFetchSize" -> doThrow(unsupported).when(stmt).setFetchSize(anyInt());
                            case "getMaxRows" -> doThrow(unsupported).when(stmt).getMaxRows();
                            case "positiveLimit" -> {
                                driver.setFetchSize(1);
                                driver.setMaxRows(1);
                            }
                            default -> throw new AssertionError(scenario);
                        }
                        return stmt;
                    }).when(conn).prepareStatement(anyString());
                    return conn;
                }).when(ds).getConnection();

                final FetchItemDao dao = JdbcUtil.createDao(FetchItemDao.class, ds);
                assertEquals(1, dao.countFor(1));
                assertEquals(List.of(new FetchItem(1)), dao.list(Filters.eq("id", 1)));
                assertEquals(new FetchItem(1), dao.findOnlyOne(Filters.eq("id", 1)).get());
                try (var stream = dao.stream(Filters.eq("id", 1))) {
                    assertEquals(1, stream.count());
                }

                if (scenario.endsWith("FetchSize")) {
                    assertThrows(SQLFeatureNotSupportedException.class, dao::countWithExplicitFetchSize);
                } else if (scenario.equals("positiveLimit")) {
                    assertThrows(SQLException.class, dao::countWithExplicitFetchSize);
                }
                assertTrue(statements.size() >= 4);
                for (final PreparedStatement stmt : statements) {
                    verify(stmt).close();
                }
                for (final Connection conn : connections) {
                    assertTrue(conn.isClosed());
                }
            }
        }
    }

    // ---- Forwarded collection & selection mutability across cache scopes ----

    private static final long PROTECTED_ID = 1L;

    @Table(name = "fwd_item")
    public static final class ForwardedItem {
        @Id
        public long id;
        public String name;

        static ForwardedItem of(final long id, final String name) {
            final ForwardedItem item = new ForwardedItem();
            item.id = id;
            item.name = name;
            return item;
        }
    }

    public interface FilteringForwardDao extends CrudDao<ForwardedItem, Long, FilteringForwardDao> {
        @Override
        default List<Long> batchInsert(final Collection<? extends ForwardedItem> items, final int batchSize) throws SQLException {
            items.removeIf(item -> item.name == null);
            return batchInsert(items, List.of("id", "name"), batchSize);
        }

        @Override
        default int batchDeleteByIds(final Collection<? extends Long> ids, final int batchSize) throws SQLException {
            ids.removeIf(id -> id == PROTECTED_ID);
            int deleted = 0;
            for (final Long id : ids) {
                deleted += deleteById(id);
            }
            return deleted;
        }

        @Override
        default ForwardedItem getOrNull(final Long id, final Collection<String> selectPropNames) throws SQLException {
            selectPropNames.remove("name");
            return findFirst(selectPropNames, Filters.eq("id", id)).orElseNull();
        }
    }

    @Handler(qualifier = "DROP_UNNAMED", filter = "batchInsert")
    public interface HandledForwardDao extends CrudDao<ForwardedItem, Long, HandledForwardDao> {
        @SuppressWarnings("unchecked")
        Jdbc.Handler<HandledForwardDao> DROP_UNNAMED = Jdbc.HandlerFactory.createForBeforeInvoke((proxy, args, signature) -> {
            if (args.length == 2) {
                ((Collection<ForwardedItem>) args[0]).removeIf(item -> item.name == null);
            }
        });
    }

    @Table(name = "fwd_sel_item")
    public static final class ForwardedSelectionItem {
        @Id
        public long id;
        public String name;
    }

    public interface FilteringSelectionDao extends CrudDao<ForwardedSelectionItem, Long, FilteringSelectionDao> {
        @Override
        default List<ForwardedSelectionItem> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            selectPropNames.remove("name");
            return prepareQuery(selectPropNames, cond).list(ForwardedSelectionItem.class);
        }
    }

    @Nested
    @Tag("integration")
    class ForwardedCollectionMutabilityTests {
        private JdbcDataSource dataSource;
        private Connection keeper;

        @BeforeEach
        void createTables() throws SQLException {
            dataSource = new JdbcDataSource();
            dataSource.setURL("jdbc:h2:mem:forwarded_collection_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            keeper = dataSource.getConnection();
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("CREATE TABLE fwd_item (id BIGINT PRIMARY KEY, name VARCHAR(40))");
                stmt.execute("CREATE TABLE fwd_sel_item (id BIGINT PRIMARY KEY, name VARCHAR(40))");
                stmt.execute("INSERT INTO fwd_sel_item VALUES (1, 'first'), (2, 'second')");
            }
        }

        @AfterEach
        void dropDatabase() throws SQLException {
            try (Statement stmt = keeper.createStatement()) {
                stmt.execute("DROP ALL OBJECTS");
            } finally {
                keeper.close();
            }
        }

        private List<Long> storedIds() throws SQLException {
            final List<Long> ids = new ArrayList<>();
            try (Statement stmt = keeper.createStatement();
                 var rs = stmt.executeQuery("SELECT id FROM fwd_item ORDER BY id")) {
                while (rs.next()) {
                    ids.add(rs.getLong(1));
                }
            }
            return ids;
        }

        private List<ForwardedItem> rowsWithOneUnnamed() {
            return new ArrayList<>(List.of(ForwardedItem.of(1, "first"), ForwardedItem.of(2, null), ForwardedItem.of(3, "third")));
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void anOverrideOfTheInnerOverloadMayEditTheForwardedRows(final boolean cacheScope) throws SQLException {
            final FilteringForwardDao dao = JdbcUtil.createDao(FilteringForwardDao.class, dataSource);

            try (var scope = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
                assertEquals(List.of(1L, 3L), dao.batchInsert(rowsWithOneUnnamed()));
                assertEquals(List.of(1L, 3L), storedIds());

                assertEquals(1, dao.batchDeleteByIds(new ArrayList<>(List.of(1L, 3L))));
                assertEquals(List.of(1L), storedIds());

                final ForwardedItem item = dao.get(1L, new ArrayList<>(List.of("id", "name"))).orElseNull();
                assertEquals(1L, item.id);
                assertNull(item.name);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void aHandlerOfTheNestedCallMayEditTheForwardedRows(final boolean cacheScope) throws SQLException {
            final HandledForwardDao dao = JdbcUtil.createDao(HandledForwardDao.class, dataSource);

            try (var scope = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
                assertEquals(List.of(1L, 3L), dao.batchInsert(rowsWithOneUnnamed()));
            }
            assertEquals(List.of(1L, 3L), storedIds());
        }

        @ParameterizedTest
        @ValueSource(booleans = { false, true })
        void anOverrideOfListMayEditTheSelectionForwardedByBatchGet(final boolean cacheScope) throws SQLException {
            final FilteringSelectionDao dao = JdbcUtil.createDao(FilteringSelectionDao.class, dataSource);

            try (var scope = cacheScope ? JdbcUtil.openDaoCacheScope() : null) {
                final List<ForwardedSelectionItem> items = dao.batchGet(List.of(1L, 2L), new ArrayList<>(List.of("id", "name")), 10);

                assertEquals(2, items.size());
                for (final ForwardedSelectionItem item : items) {
                    assertNull(item.name);
                }
            }
        }
    }

    // ---- Fetch hints, stream fetch size, blank single-property rejection, and count overflow ----

    @Table("ro_fetch_user")
    public static class FetchUser {
        @Id
        private long id;
        private String name;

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
    }

    public interface FetchUserDao extends UncheckedCrudDao<FetchUser, Long, FetchUserDao> {
        @Query("SELECT id, name FROM ro_fetch_user ORDER BY id")
        List<FetchUser> listCustomEntities();
    }

    public interface FetchCheckedUserDao extends CrudDao<FetchUser, Long, FetchCheckedUserDao> {
    }

    public interface FetchUniqueNameDao extends UncheckedCrudDao<FetchUser, Long, FetchUniqueNameDao> {
        @Query("SELECT id, name FROM ro_fetch_user WHERE id >= :minId")
        com.landawn.abacus.util.stream.Stream<FetchUser> findOnlyOneOrMoreFromId(@Bind("minId") long minId);

        @Query("SELECT id, name FROM ro_fetch_user WHERE id = :id")
        List<Object> findOnlyOneRowAsList(@Bind("id") long id);

        @Query("SELECT id, name FROM ro_fetch_user WHERE id = :id")
        FetchUser findOnlyOneById(@Bind("id") long id);

        @Query("SELECT name FROM ro_fetch_user WHERE id = :id")
        String queryForUniqueName(@Bind("id") long id);

        @Query("SELECT name FROM ro_fetch_user WHERE id = :id")
        Optional<String> queryForUniqueNameIfPresent(@Bind("id") long id);

        @Query("SELECT name FROM ro_fetch_user WHERE id >= :minId ORDER BY id")
        List<String> queryForUniqueNamesFromId(@Bind("minId") long minId);
    }

    @Test
    void readOpsCountCondition_throwsArithmeticExceptionOnIntOverflow() throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        final DatabaseMetaData meta = mock(DatabaseMetaData.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn("H2");
        when(meta.getDatabaseProductVersion()).thenReturn("2");
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.getConnection()).thenReturn(conn);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(1);
        when(rs.next()).thenReturn(true, false);
        when(rs.getLong(1)).thenReturn((long) Integer.MAX_VALUE + 1L);

        final FetchCheckedUserDao dao = JdbcUtil.createDao(FetchCheckedUserDao.class, ds);
        assertThrows(ArithmeticException.class, () -> dao.count(Filters.alwaysTrue()));
    }

    @Nested
    @Tag("integration")
    class FetchSizeAndSinglePropertyValidationTests {
        private JdbcDataSource h2;
        private Connection keeper;
        private FetchUserDao userDao;

        @BeforeEach
        void setUp() throws SQLException {
            h2 = new JdbcDataSource();
            h2.setURL("jdbc:h2:mem:ro_fetch_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            keeper = h2.getConnection();
            try (Statement st = keeper.createStatement()) {
                st.execute("CREATE TABLE ro_fetch_user (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            }
            userDao = JdbcUtil.createDao(FetchUserDao.class, h2);
        }

        @AfterEach
        void tearDown() throws SQLException {
            if (keeper != null) {
                try (Statement st = keeper.createStatement()) {
                    st.execute("SHUTDOWN");
                } finally {
                    keeper.close();
                }
            }
        }

        private DataSource fetchTrackingDataSource(final List<int[]> closedStates, final List<int[]> seenStates) {
            return fetchTrackingDataSource(closedStates, seenStates, 17);
        }

        private DataSource fetchTrackingDataSource(final List<int[]> closedStates, final List<int[]> seenStates, final int initialFetchSize) {
            return (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { DataSource.class }, (dsProxy, dsMethod, dsArgs) -> {
                final Object result = invokeUnwrapped(h2, dsMethod, dsArgs);

                if (!(result instanceof final Connection conn)) {
                    return result;
                }

                return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Connection.class }, (connProxy, connMethod, connArgs) -> {
                    final Object connResult = invokeUnwrapped(conn, connMethod, connArgs);

                    if (!(connResult instanceof final PreparedStatement stmt) || !connMethod.getName().equals("prepareStatement")) {
                        return connResult;
                    }

                    final int[] state = { initialFetchSize, ResultSet.FETCH_REVERSE };

                    return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { PreparedStatement.class }, (stProxy, stMethod, stArgs) -> {
                        switch (stMethod.getName()) {
                            case "getFetchSize":
                                return state[0];
                            case "getFetchDirection":
                                return state[1];
                            case "setFetchSize":
                                state[0] = (Integer) stArgs[0];
                                seenStates.add(state.clone());
                                return null;
                            case "setFetchDirection":
                                state[1] = (Integer) stArgs[0];
                                seenStates.add(state.clone());
                                return null;
                            case "close":
                                closedStates.add(state.clone());
                                break;
                            default:
                                break;
                        }

                        return invokeUnwrapped(stmt, stMethod, stArgs);
                    });
                });
            });
        }

        private Object invokeUnwrapped(final Object target, final Method method, final Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (final InvocationTargetException e) {
                throw e.getCause();
            }
        }

        @Test
        void paginateAppliesOnlyThePageSizeAndRestoresFetchHints() {
            for (final int initial : new int[] { 0, 2, 17, Integer.MIN_VALUE }) {
                final List<int[]> closed = new ArrayList<>();
                final List<int[]> seen = new ArrayList<>();
                final FetchUserDao dao = JdbcUtil.createDao(FetchUserDao.class, fetchTrackingDataSource(closed, seen, initial));
                final int expected = initial < 0 ? initial : 2;

                try (var pages = dao.paginate(Filters.orderBy("id"), 2, (query, previous) -> {
                    assertNull(previous);
                    query.configureStatement(stmt -> {
                        assertEquals(expected, stmt.getFetchSize());
                        assertEquals(ResultSet.FETCH_FORWARD, stmt.getFetchDirection());
                    });
                })) {
                    assertTrue(seen.isEmpty(), "no statement before consumption");
                    assertEquals(0, pages.count());
                }

                assertTrue(seen.stream().allMatch(state -> state[0] == initial || state[0] == expected), "unexpected fetch size for " + initial);
                assertEquals(1, closed.size());
                assertArrayEquals(new int[] { initial, ResultSet.FETCH_REVERSE }, closed.get(0));
            }
        }

        @Test
        void daoLargeResultAndStreamQueriesRestoreStatementFetchPropertiesOnClose() {
            final FetchUser u1 = new FetchUser();
            u1.setId(41L);
            u1.setName("F1");
            userDao.insert(u1);

            final List<int[]> closedStates = new CopyOnWriteArrayList<>();
            final List<int[]> seenStates = new CopyOnWriteArrayList<>();
            final FetchUserDao trackedDao = JdbcUtil.createDao(FetchUserDao.class, fetchTrackingDataSource(closedStates, seenStates));

            assertEquals(1, trackedDao.list(Filters.eq("id", 41L)).size());
            assertTrue(seenStates.stream().anyMatch(s -> s[0] == JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET && s[1] == ResultSet.FETCH_FORWARD));
            seenStates.clear();

            try (com.landawn.abacus.util.stream.Stream<FetchUser> stream = trackedDao.stream(Filters.eq("id", 41L))) {
                assertEquals(1, stream.count());
            }
            assertTrue(seenStates.stream().anyMatch(s -> s[0] == JdbcUtil.DEFAULT_FETCH_SIZE_FOR_STREAM && s[1] == ResultSet.FETCH_FORWARD));

            assertEquals(1, trackedDao.listCustomEntities().size());
            assertTrue(closedStates.size() >= 3, "statements closed: " + closedStates.size());

            for (final int[] closed : closedStates) {
                assertEquals(17, closed[0], "fetch size restored before close");
                assertEquals(ResultSet.FETCH_REVERSE, closed[1], "fetch direction restored before close");
            }
        }

        @Test
        void findOnlyOneNamePrefixGivesUniqueFetchSizeOnlyToSingleResultMethods() {
            final FetchUser u1 = new FetchUser();
            u1.setId(51L);
            u1.setName("U1");
            userDao.insert(u1);

            final List<int[]> closedStates = new CopyOnWriteArrayList<>();
            final List<int[]> seenStates = new CopyOnWriteArrayList<>();
            final FetchUniqueNameDao trackedDao = JdbcUtil.createDao(FetchUniqueNameDao.class, fetchTrackingDataSource(closedStates, seenStates));

            try (com.landawn.abacus.util.stream.Stream<FetchUser> stream = trackedDao.findOnlyOneOrMoreFromId(51L)) {
                assertEquals(1, stream.filter(it -> it.getId() == 51L).count());
            }
            assertTrue(seenStates.stream().anyMatch(s -> s[0] == JdbcUtil.DEFAULT_FETCH_SIZE_FOR_STREAM), "streaming fetch size expected");
            assertTrue(seenStates.stream().noneMatch(s -> s[0] == 2), "the unique fetch size must not be used for a Stream method");
            seenStates.clear();

            assertEquals(2, trackedDao.findOnlyOneRowAsList(51L).size());
            assertTrue(seenStates.stream().anyMatch(s -> s[0] == 2), "a findOnlyOne row-as-List method is a unique query");
            seenStates.clear();

            assertEquals("U1", trackedDao.findOnlyOneById(51L).getName());
            assertTrue(seenStates.stream().anyMatch(s -> s[0] == 2), "a single-result findOnlyOne method keeps the unique fetch size");
        }

        @Test
        void queryForUniqueNamePrefixGivesUniqueFetchSizeOnlyToSingleResultMethods() {
            final FetchUser u1 = new FetchUser();
            u1.setId(61L);
            u1.setName("Q1");
            userDao.insert(u1);
            final FetchUser u2 = new FetchUser();
            u2.setId(62L);
            u2.setName("Q2");
            userDao.insert(u2);

            final List<int[]> closedStates = new CopyOnWriteArrayList<>();
            final List<int[]> seenStates = new CopyOnWriteArrayList<>();
            final FetchUniqueNameDao trackedDao = JdbcUtil.createDao(FetchUniqueNameDao.class, fetchTrackingDataSource(closedStates, seenStates));

            assertEquals("Q1", trackedDao.queryForUniqueName(61L));
            assertTrue(seenStates.stream().anyMatch(s -> s[0] == 2), "a single-value queryForUnique method is a unique query");
            assertTrue(seenStates.stream().noneMatch(s -> s[0] == JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET));
            seenStates.clear();

            assertEquals("Q2", trackedDao.queryForUniqueNameIfPresent(62L).orElseNull());
            assertTrue(seenStates.stream().anyMatch(s -> s[0] == 2), "an Optional queryForUnique method is a unique query");
            seenStates.clear();

            assertEquals(List.of("Q1", "Q2"), trackedDao.queryForUniqueNamesFromId(61L));
            assertTrue(seenStates.stream().anyMatch(s -> s[0] == JdbcUtil.DEFAULT_FETCH_SIZE_FOR_LARGE_RESULT_SET),
                    "a Collection-returning queryForUnique method is a list query");
            assertTrue(seenStates.stream().noneMatch(s -> s[0] == 2), "the unique fetch size must not be used for a list query");
        }

        @Test
        void daoStreamFetchSize_KeepsNegativeAndLargeRaisesSmallAndRestoresOnClose() {
            final FetchUser u1 = new FetchUser();
            u1.setId(61L);
            u1.setName("S1");
            userDao.insert(u1);

            final int large = JdbcUtil.DEFAULT_FETCH_SIZE_FOR_STREAM * 3;

            for (final int initialFetchSize : new int[] { Integer.MIN_VALUE, -1, 0, 1, large }) {
                final boolean raised = initialFetchSize >= 0 && initialFetchSize < JdbcUtil.DEFAULT_FETCH_SIZE_FOR_STREAM;
                final List<int[]> closedStates = new CopyOnWriteArrayList<>();
                final List<int[]> seenStates = new CopyOnWriteArrayList<>();
                final DataSource trackingDs = fetchTrackingDataSource(closedStates, seenStates, initialFetchSize);
                final FetchUserDao trackedDao = JdbcUtil.createDao(FetchUserDao.class, trackingDs);
                final FetchUniqueNameDao trackedQueryDao = JdbcUtil.createDao(FetchUniqueNameDao.class, trackingDs);

                try (com.landawn.abacus.util.stream.Stream<FetchUser> stream = trackedDao.stream(Filters.eq("id", 61L))) {
                    assertEquals(1, stream.count(), "fetch size " + initialFetchSize);
                }

                try (com.landawn.abacus.util.stream.Stream<FetchUser> stream = trackedQueryDao.findOnlyOneOrMoreFromId(61L)) {
                    assertEquals(1, stream.filter(it -> it.getId() == 61L).count(), "fetch size " + initialFetchSize);
                }

                assertTrue(seenStates.stream().anyMatch(s -> s[1] == ResultSet.FETCH_FORWARD),
                        "forward fetch direction expected, fetch size " + initialFetchSize);

                if (raised) {
                    assertTrue(seenStates.stream().anyMatch(s -> s[0] == JdbcUtil.DEFAULT_FETCH_SIZE_FOR_STREAM && s[1] == ResultSet.FETCH_FORWARD),
                            "fetch size " + initialFetchSize + " must be raised to the stream default");
                } else {
                    assertTrue(seenStates.stream().allMatch(s -> s[0] == initialFetchSize), "fetch size " + initialFetchSize + " must be kept");
                }

                assertTrue(closedStates.size() >= 2, "statements closed: " + closedStates.size() + ", fetch size " + initialFetchSize);

                for (final int[] closed : closedStates) {
                    assertEquals(initialFetchSize, closed[0], "fetch size restored before close");
                    assertEquals(ResultSet.FETCH_REVERSE, closed[1], "fetch direction restored before close");
                }
            }
        }

        @Test
        void singlePropertyQueriesRejectBlankPropertyName() {
            final Condition cond = Filters.eq("id", 1L);
            final List<Executable> calls = List.of(() -> userDao.queryForInt(" ", cond), () -> userDao.queryForString("\t", cond),
                    () -> userDao.queryForBoolean(" ", cond), () -> userDao.queryForSingleValue(" ", cond, String.class),
                    () -> userDao.queryForUniqueNonNull(" ", cond, String.class), () -> userDao.queryForInt(" ", 1L), () -> userDao.queryForString(" ", 1L),
                    () -> userDao.queryForSingleValue(" ", 1L, String.class));

            for (final Executable call : calls) {
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call);
                assertTrue(e.getMessage().contains("singleSelectPropName"), e.getMessage());
            }
        }

        @Test
        void everySinglePropertyQueryRejectsBlankPropertyNameWithoutAConnection() throws Exception {
            final AtomicInteger connectionCount = new AtomicInteger();
            final DataSource countingDs = (DataSource) Proxy.newProxyInstance(DaoImplReadOperationsTest.class.getClassLoader(),
                    new Class<?>[] { DataSource.class }, (proxy, method, args) -> {
                        if ("getConnection".equals(method.getName())) {
                            connectionCount.incrementAndGet();
                        }

                        try {
                            return method.invoke(h2, args);
                        } catch (final InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });

            final Map<Class<?>, Object> daos = new LinkedHashMap<>();
            daos.put(FetchCheckedUserDao.class, JdbcUtil.createDao(FetchCheckedUserDao.class, countingDs));
            daos.put(FetchUserDao.class, JdbcUtil.createDao(FetchUserDao.class, countingDs));

            final Condition cond = Filters.eq("id", 1L);
            final Jdbc.RowMapper<String> rowMapper = rs -> rs.getString(1);

            for (final Map.Entry<Class<?>, Object> daoEntry : daos.entrySet()) {
                final Map<String, Method> singlePropertyQueries = new TreeMap<>();

                for (final Method method : daoEntry.getKey().getMethods()) {
                    if (method.getName().startsWith("queryFor") && method.getParameterCount() >= 2 && String.class.equals(method.getParameterTypes()[0])) {
                        singlePropertyQueries.putIfAbsent(method.getName() + Arrays.toString(method.getParameterTypes()), method);
                    }
                }

                assertEquals(38, singlePropertyQueries.size(), singlePropertyQueries.keySet().toString());

                final int connectionsBefore = connectionCount.get();

                for (final String blank : new String[] { " ", "\t", " \n " }) {
                    for (final Map.Entry<String, Method> queryEntry : singlePropertyQueries.entrySet()) {
                        final Method method = queryEntry.getValue();
                        final Class<?>[] paramTypes = method.getParameterTypes();
                        final Object[] args = new Object[paramTypes.length];
                        args[0] = blank;

                        for (int i = 1; i < paramTypes.length; i++) {
                            args[i] = Condition.class.equals(paramTypes[i]) ? cond
                                    : (Class.class.equals(paramTypes[i]) ? String.class : (Jdbc.RowMapper.class.equals(paramTypes[i]) ? rowMapper : 1L));
                        }

                        method.setAccessible(true);

                        final String label = daoEntry.getKey().getSimpleName() + "." + queryEntry.getKey();
                        final InvocationTargetException e = assertThrows(InvocationTargetException.class, () -> method.invoke(daoEntry.getValue(), args),
                                label);

                        assertTrue(e.getCause() instanceof IllegalArgumentException, label + ": " + e.getCause());
                        assertTrue(e.getCause().getMessage().contains("singleSelectPropName"), label + ": " + e.getCause().getMessage());
                    }
                }

                assertEquals(connectionsBefore, connectionCount.get(), "a rejected call must not obtain a connection");
            }
        }

        @Test
        void conditionRead_nullConditionOrCallback_isRejectedInDeclarationOrderWithoutAConnection() throws Exception {
            final DataSource untouched = mock(DataSource.class);
            final Map<Class<?>, Object> daos = new LinkedHashMap<>();
            daos.put(FetchCheckedUserDao.class, JdbcUtil.createDao(FetchCheckedUserDao.class, untouched));
            daos.put(FetchUserDao.class, JdbcUtil.createDao(FetchUserDao.class, untouched));

            // The arguments that must not be null, with the name each is reported under. A null projection selects every property.
            final Map<Class<?>, String> argNames = new LinkedHashMap<>();
            argNames.put(Condition.class, "cond");
            argNames.put(Jdbc.RowFilter.class, "rowFilter");
            argNames.put(Jdbc.BiRowFilter.class, "rowFilter");
            argNames.put(Jdbc.RowMapper.class, "rowMapper");
            argNames.put(Jdbc.BiRowMapper.class, "rowMapper");
            argNames.put(Jdbc.ResultExtractor.class, "resultExtractor");
            argNames.put(Jdbc.BiResultExtractor.class, "resultExtractor");
            argNames.put(Class.class, "targetValueType");

            final Map<Class<?>, Object> argValues = new LinkedHashMap<>();
            argValues.put(Collection.class, List.of("name"));
            argValues.put(String.class, "name");
            argValues.put(Condition.class, Filters.eq("id", 1L));
            argValues.put(Jdbc.RowFilter.class, (Jdbc.RowFilter) rs -> true);
            argValues.put(Jdbc.BiRowFilter.class, (Jdbc.BiRowFilter) (rs, labels) -> true);
            argValues.put(Jdbc.RowMapper.class, (Jdbc.RowMapper<String>) rs -> rs.getString(1));
            argValues.put(Jdbc.BiRowMapper.class, (Jdbc.BiRowMapper<String>) (rs, labels) -> rs.getString(1));
            argValues.put(Jdbc.ResultExtractor.class, (Jdbc.ResultExtractor<String>) rs -> "rows");
            argValues.put(Jdbc.BiResultExtractor.class, (Jdbc.BiResultExtractor<String>) (rs, labels) -> "rows");
            argValues.put(Class.class, String.class);

            final List<String> rowReads = List.of("findFirst", "findOnlyOne", "list", "query");
            final List<String> valueReads = List.of("queryForSingleValue", "queryForSingleNonNull", "queryForUniqueValue", "queryForUniqueNonNull");

            for (final Map.Entry<Class<?>, Object> daoEntry : daos.entrySet()) {
                final Map<String, Method> reads = new TreeMap<>();

                for (final Method method : daoEntry.getKey().getMethods()) {
                    final Class<?>[] paramTypes = method.getParameterTypes();
                    final boolean rowRead = rowReads.contains(method.getName()) && Arrays.asList(paramTypes).contains(Condition.class)
                            && Stream.of(paramTypes).allMatch(type -> type == Collection.class || (type != Class.class && argNames.containsKey(type)));
                    final boolean valueRead = valueReads.contains(method.getName()) && paramTypes.length == 3 && paramTypes[0] == String.class
                            && paramTypes[1] == Condition.class;

                    if (rowRead || valueRead) {
                        reads.putIfAbsent(method.getName() + Arrays.toString(paramTypes), method);
                    }
                }

                // findFirst and findOnlyOne: 6 each; list: 10; query: 6; the value reads: 4 by type and 2 by row mapper.
                assertEquals(34, reads.size(), reads.keySet().toString());

                for (final Map.Entry<String, Method> readEntry : reads.entrySet()) {
                    final Method method = readEntry.getValue();
                    final Class<?>[] paramTypes = method.getParameterTypes();
                    method.setAccessible(true);

                    for (int nullIndex = 0; nullIndex < paramTypes.length; nullIndex++) {
                        if (!argNames.containsKey(paramTypes[nullIndex])) {
                            continue;
                        }

                        // Every later argument is null as well: the first one in declaration order is the one reported.
                        final Object[] args = new Object[paramTypes.length];
                        for (int i = 0; i < nullIndex; i++) {
                            args[i] = argValues.get(paramTypes[i]);
                        }

                        final String label = daoEntry.getKey().getSimpleName() + "." + readEntry.getKey() + " with null from argument " + nullIndex;
                        final InvocationTargetException e = assertThrows(InvocationTargetException.class, () -> method.invoke(daoEntry.getValue(), args),
                                label);

                        assertTrue(e.getCause() instanceof IllegalArgumentException, label + ": " + e.getCause());
                        assertTrue(e.getCause().getMessage().contains("'" + argNames.get(paramTypes[nullIndex]) + "'"),
                                label + ": " + e.getCause().getMessage());
                    }
                }
            }

            Mockito.verifyNoInteractions(untouched);
        }
    }

    @Table(name = "paginate_array_row")
    public static class PaginateArrayRow {
        @Id
        public long id;
        public Array tags;
    }

    public interface PaginateArrayRowDao extends CrudDao<PaginateArrayRow, Long, PaginateArrayRowDao> {
    }

    @Test
    void daoPaginateReleasesPrefetchedUndeliveredPageHandlesOnClose() throws SQLException {
        final Array undeliveredArray = mock(Array.class);
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData dbmd = mock(DatabaseMetaData.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(dbmd);
        when(dbmd.getDatabaseProductName()).thenReturn("H2");
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(1);
        when(rsmd.getColumnLabel(1)).thenReturn("tags");
        when(rs.next()).thenReturn(true, false);
        when(rs.getObject(1)).thenReturn(undeliveredArray);

        final PaginateArrayRowDao dao = JdbcUtil.createDao(PaginateArrayRowDao.class, ds);

        try (com.landawn.abacus.util.stream.Stream<Dataset> pages = dao.paginate(Filters.expr("id > 0 ORDER BY id"), 10, (q, prev) -> {
        }, Jdbc.ResultExtractor.TO_DATASET)) {
            final Iterator<Dataset> it = pages.iterator();
            assertTrue(it.hasNext());
        }
        verify(undeliveredArray, times(1)).free();
    }

    // ---- Additional read-operation, countCondFunc, paginate, and result-mapping branch coverage ----

    private static final ThreadLocal<DataSource> READ_ROUTED_DS = new ThreadLocal<>();

    public interface RoutedReadForEachDao extends CrudDao<Record, Long, RoutedReadForEachDao> {
        @Override
        default DataSource dataSource() {
            return READ_ROUTED_DS.get();
        }
    }

    public interface ResultMappingOpVariantsDao extends CrudDao<Record, Long, ResultMappingOpVariantsDao> {
        @com.landawn.abacus.jdbc.annotation.MappedByKey("id")
        @Query(value = "SELECT id, name FROM coverage_record", op = QueryOperation.list)
        Map<Long, Record> listMappedByKey() throws SQLException;

        @com.landawn.abacus.jdbc.annotation.MergedById("id")
        @Query(value = "SELECT id, name FROM coverage_record", op = QueryOperation.list)
        List<Record> listMergedById() throws SQLException;

        @com.landawn.abacus.jdbc.annotation.MergedById("id")
        @Query(value = "SELECT id, name FROM coverage_record", op = QueryOperation.findFirst)
        Optional<Record> findFirstMergedById() throws SQLException;

        @com.landawn.abacus.jdbc.annotation.MergedById("id")
        @Query(value = "SELECT id, name FROM coverage_record", op = QueryOperation.findOnlyOne)
        Optional<Record> findOnlyOneMergedById() throws SQLException;

        @com.landawn.abacus.jdbc.annotation.PrefixFieldMapping("n = name")
        @Query(value = "SELECT name AS n FROM coverage_record", op = QueryOperation.findFirst)
        Optional<Record> prefixFindFirst() throws SQLException;

        @com.landawn.abacus.jdbc.annotation.PrefixFieldMapping("n = name")
        @Query(value = "SELECT name AS n FROM coverage_record", op = QueryOperation.findOnlyOne)
        Optional<Record> prefixFindOnlyOne() throws SQLException;

        @com.landawn.abacus.jdbc.annotation.PrefixFieldMapping("n = name")
        @Query(value = "SELECT name AS n FROM coverage_record", op = QueryOperation.list)
        List<Record> prefixList() throws SQLException;

        @com.landawn.abacus.jdbc.annotation.PrefixFieldMapping("n = name")
        @Query(value = "SELECT name AS n FROM coverage_record", op = QueryOperation.query)
        Dataset prefixQuery() throws SQLException;

        @com.landawn.abacus.jdbc.annotation.PrefixFieldMapping("n = name")
        @Query(value = "SELECT name AS n FROM coverage_record", op = QueryOperation.stream)
        com.landawn.abacus.util.stream.Stream<Record> prefixStream();

        @Query("SELECT id, name FROM coverage_record WHERE id = :ids AND name = :tag")
        List<Record> list(@Bind("ids") Collection<Long> ids, @Bind("tag") String tag) throws SQLException;
    }

    public interface InvalidMergedByIdListWithFindFirstDao extends CrudDao<Record, Long, InvalidMergedByIdListWithFindFirstDao> {
        @com.landawn.abacus.jdbc.annotation.MergedById("id")
        @Query(value = "SELECT id, name FROM coverage_record", op = QueryOperation.findFirst)
        List<Record> invalidListFindFirst() throws SQLException;
    }

    public interface InvalidMergedByIdOptionalWithListDao extends CrudDao<Record, Long, InvalidMergedByIdOptionalWithListDao> {
        @com.landawn.abacus.jdbc.annotation.MergedById("id")
        @Query(value = "SELECT id, name FROM coverage_record", op = QueryOperation.list)
        Optional<Record> invalidOptionalList() throws SQLException;
    }

    @Test
    void count_withLiteralWhereAndNonWhereClauseAndLimit_stripsLimitKeepingOtherClauses() throws SQLException {
        final var dao = dao(DaoStyle.MAPPED);
        when(rows.next()).thenReturn(true, false);
        when(rows.getObject(1)).thenReturn(3L);
        when(rows.getLong(1)).thenReturn(3L);

        final Condition cond = com.landawn.abacus.query.condition.Criteria.builder()
                .where(Filters.expr("id > 0"))
                .having(Filters.expr("COUNT(*) >= 0"))
                .limit(1)
                .build();

        assertEquals(3, dao.count(cond));
    }

    @Test
    void paginate_withNullSelectPropNames_andRoutedForEachDiscoveringThenReusingDialect() throws SQLException {
        final var dao = dao(DaoStyle.MAPPED);
        when(rows.next()).thenReturn(false);

        try (com.landawn.abacus.util.stream.Stream<Dataset> pages = dao.paginate((Collection<String>) null, Filters.expr("id > 0 ORDER BY id"), 5,
                (q, prev) -> {
                })) {
            assertEquals(List.of(), pages.toList());
        }

        READ_ROUTED_DS.set(source);
        try {
            final RoutedReadForEachDao routedDao = JdbcUtil.createDao(RoutedReadForEachDao.class, source);
            final AtomicInteger seen = new AtomicInteger();
            routedDao.forEach(List.of("id"), Filters.expr("id > 0"), rs -> seen.incrementAndGet());
            routedDao.forEach(List.of("id"), Filters.expr("id > 0"), rs -> seen.incrementAndGet());
            assertEquals(0, seen.get());
        } finally {
            READ_ROUTED_DS.remove();
        }
    }

    @Test
    void resultMappingQueryOperationVariants_validateAndInitializeCorrectly() {
        final ResultMappingOpVariantsDao dao = JdbcUtil.createDao(ResultMappingOpVariantsDao.class, source);
        assertTrue(dao != null);

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(InvalidMergedByIdListWithFindFirstDao.class, source));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(InvalidMergedByIdOptionalWithListDao.class, source));
    }
}
