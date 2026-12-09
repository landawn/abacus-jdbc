/*
 * Copyright (C) 2015 HaiYang Li
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */

package com.landawn.abacus.jdbc;

/**
 * Archived placeholder for the historical {@code SqlExecutor} implementation.
 *
 * <p>This class is no longer functional: its public API and supporting state have been removed,
 * and the original implementation is preserved only as commented-out source below for historical
 * reference. None of the archived code can be invoked, and the class itself cannot be instantiated.</p>
 *
 * <p>The original {@code SqlExecutor} was a general-purpose JDBC helper that has since been
 * superseded by {@link PreparedQuery}, {@link NamedQuery}, and the
 * annotation-driven DAO interfaces under {@code com.landawn.abacus.jdbc.dao}. The archived
 * source documented support for:</p>
 * <ul>
 *   <li>Multiple SQL parameter formats: indexed ({@code ?}), named ({@code #{name}}), and
 *       colon-prefixed ({@code :name})</li>
 *   <li>CRUD operations with entity-to-row mapping</li>
 *   <li>Transaction management, including Spring Framework integration</li>
 *   <li>Batch processing</li>
 *   <li>Thread-safe access to the underlying {@link javax.sql.DataSource}</li>
 * </ul>
 *
 * <p><b>Historical SQL Format Examples:</b></p>
 * <pre>{@code
 * // Indexed parameters
 * INSERT INTO account (first_name, last_name) VALUES (?, ?)
 *
 * // Named parameters (hash-style)
 * INSERT INTO account (first_name, last_name) VALUES (#{firstName}, #{lastName})
 *
 * // Named parameters (colon-style)
 * INSERT INTO account (first_name, last_name) VALUES (:firstName, :lastName)
 * }</pre>
 *
 * <p><b>Historical CRUD Pattern (no longer compilable):</b></p>
 * <pre>{@code
 * static final DataSource dataSource = JdbcUtil.createHikariDataSource(url, user, password);
 * static final SqlExecutor sqlExecutor = new SqlExecutor(dataSource);
 *
 * Account account = createAccount();
 *
 * // Create
 * String sql_insert = NE.insert(FIRST_NAME, LAST_NAME).into(Account.class).sql();
 * sqlExecutor.insert(sql_insert, account);
 *
 * // Read
 * String sql_select = NE.selectFrom(Account.class).where(L.eq(ID, L.QME)).sql();
 * Account dbAccount = sqlExecutor.findFirst(Account.class, sql_select, account).orElse(null);
 *
 * // Update
 * String sql_update = NE.update(Account.class).set(FIRST_NAME).where(L.eq(ID, L.QME)).sql();
 * sqlExecutor.update(sql_update, account);
 *
 * // Delete
 * String sql_delete = NE.deleteFrom(Account.class).where(L.eq(ID, L.QME)).sql();
 * sqlExecutor.update(sql_delete, account);
 * }</pre>
 *
 * <p><b>Historical Transaction Pattern (no longer compilable):</b></p>
 * <pre>{@code
 * final SqlTransaction tran = JdbcUtil.beginTransaction(dataSource, IsolationLevel.READ_COMMITTED);
 * try {
 *     sqlExecutor.insert(...);
 *     sqlExecutor.update(...);
 *     tran.commit();
 * } finally {
 *     tran.rollbackIfNotCommitted();
 * }
 * }</pre>
 *
 * <p>For current JDBC operations, prefer:</p>
 * <ul>
 *   <li>{@link JdbcUtil#prepareQuery(javax.sql.DataSource, String)} and its overloads — for fluent
 *       positional-parameter SELECT/INSERT/UPDATE/DELETE execution against a {@link javax.sql.DataSource} or
 *       {@link java.sql.Connection}</li>
 *   <li>{@link JdbcUtil#prepareNamedQuery(javax.sql.DataSource, String)} and its overloads — for fluent
 *       named-parameter ({@code :paramName}) query and update execution</li>
 *   <li>{@link JdbcUtil#prepareCallableQuery(javax.sql.DataSource, String)} and its overloads — for stored
 *       procedure and function execution</li>
 *   <li>{@link JdbcUtil#createDao(Class, javax.sql.DataSource)} and its overloads — for annotation-driven
 *       DAO-based data access</li>
 *   <li>{@link JdbcUtil#beginTransaction(javax.sql.DataSource)} and its overloads — for explicit
 *       transaction management</li>
 * </ul>
 *
 * @deprecated This class is archived and no longer functional. Use {@link JdbcUtil} together with
 *     {@link PreparedQuery}, {@link NamedQuery}, {@link CallableQuery}, or the DAO interfaces instead.
 *
 * @see JdbcUtil
 * @see PreparedQuery
 * @see NamedQuery
 * @see CallableQuery
 * @see com.landawn.abacus.jdbc.dao.Dao
 * @see com.landawn.abacus.jdbc.dao.CrudDao
 */
@Deprecated
// Archive for history. Replaced by PreparedQuery, NamedQuery, CallableQuery, and Dao.
final class SqlExecutor {
    /**
     * Private no-arg constructor that prevents instantiation of this archived class.
     */
    private SqlExecutor() {
        throw new AssertionError("No SqlExecutor instances for you!");
    }
    //
    //    /** The Constant logger. */
    //    private static final Logger logger = LoggerFactory.getLogger(SqlExecutor.class);
    //
    //    /** The Constant ID. */
    //    static final String ID = "id";
    //
    //    /** The Constant QUERY_WITH_DATA_SOURCE. */
    //    static final String QUERY_WITH_DATA_SOURCE = "queryWithDataSource";
    //
    //    /** The Constant EXISTS_RESULT_SET_EXTRACTOR. */
    //    private static final Jdbc.ResultExtractor<Boolean> EXISTS_RESULT_SET_EXTRACTOR = ResultSet::next;
    //
    //    /** The Constant COUNT_RESULT_SET_EXTRACTOR. */
    //    private static final Jdbc.ResultExtractor<Integer> COUNT_RESULT_SET_EXTRACTOR = rs -> {
    //        int cnt = 0;
    //
    //        while (rs.next()) {
    //            cnt++;
    //        }
    //
    //        return cnt;
    //    };
    //
    //    /** The Constant SINGLE_BOOLEAN_EXTRACTOR. */
    //    private static final Jdbc.ResultExtractor<OptionalBoolean> SINGLE_BOOLEAN_EXTRACTOR = rs -> {
    //        if (rs.next()) {
    //            return OptionalBoolean.of(rs.getBoolean(1));
    //        }
    //
    //        return OptionalBoolean.empty();
    //    };
    //
    //    /** The Constant charType. */
    //    private static final Type<Character> charType = TypeFactory.getType(char.class);
    //
    //    /** The Constant SINGLE_CHAR_EXTRACTOR. */
    //    private static final Jdbc.ResultExtractor<OptionalChar> SINGLE_CHAR_EXTRACTOR = rs -> {
    //        if (rs.next()) {
    //            return OptionalChar.of(charType.get(rs, 1));
    //        }
    //
    //        return OptionalChar.empty();
    //    };
    //
    //    /** The Constant SINGLE_BYTE_EXTRACTOR. */
    //    private static final Jdbc.ResultExtractor<OptionalByte> SINGLE_BYTE_EXTRACTOR = rs -> {
    //        if (rs.next()) {
    //            return OptionalByte.of(rs.getByte(1));
    //        }
    //
    //        return OptionalByte.empty();
    //    };
    //
    //    /** The Constant SINGLE_SHORT_EXTRACTOR. */
    //    private static final Jdbc.ResultExtractor<OptionalShort> SINGLE_SHORT_EXTRACTOR = rs -> {
    //        if (rs.next()) {
    //            return OptionalShort.of(rs.getShort(1));
    //        }
    //
    //        return OptionalShort.empty();
    //    };
    //
    //    /** The Constant SINGLE_INT_EXTRACTOR. */
    //    private static final Jdbc.ResultExtractor<OptionalInt> SINGLE_INT_EXTRACTOR = rs -> {
    //        if (rs.next()) {
    //            return OptionalInt.of(rs.getInt(1));
    //        }
    //
    //        return OptionalInt.empty();
    //    };
    //
    //    /** The Constant SINGLE_LONG_EXTRACTOR. */
    //    private static final Jdbc.ResultExtractor<OptionalLong> SINGLE_LONG_EXTRACTOR = rs -> {
    //        if (rs.next()) {
    //            return OptionalLong.of(rs.getLong(1));
    //        }
    //
    //        return OptionalLong.empty();
    //    };
    //
    //    /** The Constant SINGLE_FLOAT_EXTRACTOR. */
    //    private static final Jdbc.ResultExtractor<OptionalFloat> SINGLE_FLOAT_EXTRACTOR = rs -> {
    //        if (rs.next()) {
    //            return OptionalFloat.of(rs.getFloat(1));
    //        }
    //
    //        return OptionalFloat.empty();
    //    };
    //
    //    /** The Constant SINGLE_DOUBLE_EXTRACTOR. */
    //    private static final Jdbc.ResultExtractor<OptionalDouble> SINGLE_DOUBLE_EXTRACTOR = rs -> {
    //        if (rs.next()) {
    //            return OptionalDouble.of(rs.getDouble(1));
    //        }
    //
    //        return OptionalDouble.empty();
    //    };
    //
    //    /** The Constant SINGLE_BIG_DECIMAL_EXTRACTOR. */
    //    private static final Jdbc.ResultExtractor<Nullable<BigDecimal>> SINGLE_BIG_DECIMAL_EXTRACTOR = rs -> {
    //        if (rs.next()) {
    //            return Nullable.of(rs.getBigDecimal(1));
    //        }
    //
    //        return Nullable.empty();
    //    };
    //
    //    /** The Constant SINGLE_STRING_EXTRACTOR. */
    //    private static final Jdbc.ResultExtractor<Nullable<String>> SINGLE_STRING_EXTRACTOR = rs -> {
    //        if (rs.next()) {
    //            return Nullable.of(rs.getString(1));
    //        }
    //
    //        return Nullable.empty();
    //    };
    //
    //    /** The Constant SINGLE_DATE_EXTRACTOR. */
    //    private static final Jdbc.ResultExtractor<Nullable<Date>> SINGLE_DATE_EXTRACTOR = rs -> {
    //        if (rs.next()) {
    //            return Nullable.of(rs.getDate(1));
    //        }
    //
    //        return Nullable.empty();
    //    };
    //
    //    /** The Constant SINGLE_TIME_EXTRACTOR. */
    //    private static final Jdbc.ResultExtractor<Nullable<Time>> SINGLE_TIME_EXTRACTOR = rs -> {
    //        if (rs.next()) {
    //            return Nullable.of(rs.getTime(1));
    //        }
    //
    //        return Nullable.empty();
    //    };
    //
    //    /** The Constant SINGLE_TIMESTAMP_EXTRACTOR. */
    //    private static final Jdbc.ResultExtractor<Nullable<Timestamp>> SINGLE_TIMESTAMP_EXTRACTOR = rs -> {
    //        if (rs.next()) {
    //            return Nullable.of(rs.getTimestamp(1));
    //        }
    //
    //        return Nullable.empty();
    //    };
    //
    //    /** The Constant factor. */
    //    private static final int factor = Math.min(Math.max(1, IOUtil.MAX_MEMORY_IN_MB / 1024), 8);
    //
    //    /** The Constant CACHED_SQL_LENGTH. */
    //    private static final int CACHED_SQL_LENGTH = 1024 * factor;
    //
    //    /** The Constant SQL_CACHE_SIZE. */
    //    private static final int SQL_CACHE_SIZE = 1000 * factor;
    //
    //    /** The Constant _sqlColumnLabelPool. */
    //    private static final Map<String, ImmutableList<String>> _sqlColumnLabelPool = new ConcurrentHashMap<>();
    //
    //    /** The table column name pool. */
    //    private final Map<String, ImmutableList<String>> _tableColumnNamePool = new ConcurrentHashMap<>();
    //
    //    /** The ds. */
    //    private final DataSource _ds;
    //
    //    /** The jdbc settings. */
    //    private final JdbcSettings _jdbcSettings;
    //
    //    /** The sql mapper. */
    //    private final SqlMapper _sqlMapper;
    //
    //    /** The default isolation level. */
    //    private final IsolationLevel _defaultIsolationLevel;
    //
    //    /**
    //     * Instantiates a new SQL executor.
    //     *
    //     * @param dataSource
    //     * @see JdbcUtil#createDataSource(String)
    //     * @see JdbcUtil#createDataSource(java.io.InputStream)
    //     */
    //    public SqlExecutor(final DataSource dataSource) {
    //        this(dataSource, null);
    //    }
    //
    //    /**
    //     * Instantiates a new SQL executor.
    //     *
    //     * @param dataSource
    //     * @param jdbcSettings
    //     * @see JdbcUtil#createDataSource(String)
    //     * @see JdbcUtil#createDataSource(java.io.InputStream)
    //     */
    //    public SqlExecutor(final DataSource dataSource, final JdbcSettings jdbcSettings) {
    //        this(dataSource, jdbcSettings, null);
    //    }
    //
    //    /**
    //     * Instantiates a new SQL executor.
    //     *
    //     * @param dataSource
    //     * @param jdbcSettings
    //     * @param sqlMapper
    //     * @see JdbcUtil#createDataSource(String)
    //     * @see JdbcUtil#createDataSource(java.io.InputStream)
    //     */
    //    public SqlExecutor(final DataSource dataSource, final JdbcSettings jdbcSettings, final SqlMapper sqlMapper) {
    //        N.checkArgNotNull(dataSource, "dataSource");
    //
    //        this._ds = dataSource;
    //
    //        this._jdbcSettings = (jdbcSettings == null) ? JdbcSettings.create() : jdbcSettings.copy();
    //
    //        if (_jdbcSettings.getBatchSize() == 0) {
    //            _jdbcSettings.setBatchSize(JdbcSettings.DEFAULT_BATCH_SIZE);
    //        }
    //
    //        _jdbcSettings.freeze();
    //
    //        this._sqlMapper = sqlMapper == null ? new SqlMapper() : sqlMapper;
    //
    //        IsolationLevel defaultIsolationLevel = IsolationLevel.DEFAULT;
    //        final Connection conn = getConnection();
    //
    //        try {
    //            defaultIsolationLevel = IsolationLevel.valueOf(conn.getTransactionIsolation());
    //        } catch (SQLException e) {
    //            throw new UncheckedSQLException(e);
    //        } finally {
    //            closeConnection(conn);
    //        }
    //
    //        _defaultIsolationLevel = defaultIsolationLevel;
    //    }
    //
    //    /**
    //     *
    //     * @param url
    //     * @param user
    //     * @param password
    //     * @return
    //     */
    //    @Beta
    //    public static SqlExecutor create(final String url, final String user, final String password) {
    //        return new SqlExecutor(JdbcUtil.createHikariDataSource(url, user, password));
    //    }
    //
    //    /**
    //     *
    //     * @param driverClass
    //     * @param url
    //     * @param user
    //     * @param password
    //     * @return
    //     */
    //    @Beta
    //    public static SqlExecutor create(final DataSource dataSource) {
    //        return new SqlExecutor(dataSource);
    //    }
    //
    //    /**
    //     *
    //     * @return
    //     */
    //    public DataSource dataSource() {
    //        return _ds;
    //    }
    //
    //    /**
    //     *
    //     * @return
    //     * @deprecated should not update the returned {@code JdbcSettings}
    //     */
    //    @Deprecated
    //    @Beta
    //    public JdbcSettings jdbcSettings() {
    //        return _jdbcSettings;
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    @SafeVarargs
    //    public final <ID> ID insert(final String sql, final Object... parameters) throws UncheckedSQLException {
    //        return insert(sql, StatementSetter.DEFAULT, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    @SafeVarargs
    //    public final <ID> ID insert(final String sql, final StatementSetter statementSetter, final Object... parameters) throws UncheckedSQLException {
    //        return insert(sql, statementSetter, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    @SafeVarargs
    //    public final <ID> ID insert(final String sql, final JdbcSettings jdbcSettings, final Object... parameters) throws UncheckedSQLException {
    //        return insert(sql, StatementSetter.DEFAULT, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    @SafeVarargs
    //    public final <ID> ID insert(final String sql, final StatementSetter statementSetter, final JdbcSettings jdbcSettings, final Object... parameters)
    //            throws UncheckedSQLException {
    //        return insert(sql, statementSetter, null, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param sql
    //     * @param statementSetter
    //     * @param autoGeneratedKeyExtractor
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    @SafeVarargs
    //    public final <ID> ID insert(final String sql, final StatementSetter statementSetter, final Jdbc.BiRowMapper<? extends ID> autoGeneratedKeyExtractor,
    //            final JdbcSettings jdbcSettings, final Object... parameters) throws UncheckedSQLException {
    //        return insert(null, sql, statementSetter, autoGeneratedKeyExtractor, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param conn
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    @SafeVarargs
    //    public final <ID> ID insert(final Connection conn, final String sql, final Object... parameters) throws UncheckedSQLException {
    //        return insert(conn, sql, StatementSetter.DEFAULT, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    @SafeVarargs
    //    public final <ID> ID insert(final Connection conn, final String sql, final StatementSetter statementSetter, final Object... parameters)
    //            throws UncheckedSQLException {
    //        return insert(conn, sql, statementSetter, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param conn
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public final <ID> ID insert(final Connection conn, final String sql, final JdbcSettings jdbcSettings, final Object... parameters)
    //            throws UncheckedSQLException {
    //        return insert(conn, sql, StatementSetter.DEFAULT, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    @SafeVarargs
    //    public final <ID> ID insert(final Connection conn, final String sql, StatementSetter statementSetter, JdbcSettings jdbcSettings, final Object... parameters)
    //            throws UncheckedSQLException {
    //        return insert(conn, sql, statementSetter, null, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param autoGeneratedKeyExtractor
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     * @see #batchInsert(Connection, String, StatementSetter, JdbcSettings, String, Object[])
    //     */
    //    @SuppressWarnings({ "unchecked", "deprecation" })
    //    @SafeVarargs
    //    public final <ID> ID insert(final Connection conn, final String sql, StatementSetter statementSetter, Jdbc.BiRowMapper<? extends ID> autoGeneratedKeyExtractor,
    //            JdbcSettings jdbcSettings, final Object... parameters) throws UncheckedSQLException {
    //        final ParsedSql parsedSql = getParsedSql(sql);
    //        final boolean isEntityOrMapParameter = JdbcUtil.isEntityOrMapParameter(parsedSql, parameters);
    //        final boolean isEntity = isEntityOrMapParameter && Beans.isBeanClass(parameters[0].getClass());
    //        final Collection<String> idPropNames = isEntity ? QueryUtil.idPropNames(parameters[0].getClass()) : null;
    //        final boolean autoGeneratedKeys = !isEntity || (N.notEmpty(idPropNames) && !parsedSql.namedParameters().containsAll(idPropNames));
    //
    //        statementSetter = checkStatementSetter(parsedSql, statementSetter);
    //        jdbcSettings = checkJdbcSettings(jdbcSettings, parsedSql, _sqlMapper.getAttrs(sql));
    //        autoGeneratedKeyExtractor = checkGeneratedKeysExtractor(autoGeneratedKeyExtractor, jdbcSettings, parameters);
    //
    //        DataSource ds = null;
    //        Connection localConn = null;
    //        Object id = null;
    //        PreparedStatement stmt = null;
    //
    //        try {
    //            ds = getDataSource(parsedSql.parameterizedSql(), parameters, jdbcSettings);
    //
    //            localConn = getConnection(conn, ds, jdbcSettings, SqlOperation.INSERT);
    //
    //            stmt = prepareStatement(ds, localConn, parsedSql, statementSetter, jdbcSettings, autoGeneratedKeys, false, parameters);
    //
    //            id = executeInsert(parsedSql, stmt, autoGeneratedKeyExtractor, autoGeneratedKeys);
    //        } catch (SQLException e) {
    //            String msg = ExceptionUtil.getMessage(e) + ". [SQL] " + parsedSql.sql();
    //            throw new UncheckedSQLException(msg, e);
    //        } finally {
    //            close(stmt);
    //            close(localConn, conn, ds);
    //        }
    //
    //        if (isEntityOrMapParameter && isEntity) {
    //            final Object entity = parameters[0];
    //
    //            if (id == null) {
    //                id = getIdGetter(entity).apply(entity);
    //            } else {
    //                getIdSetter(entity).accept(id, entity);
    //            }
    //        }
    //
    //        return (ID) id;
    //    }
    //
    //    static <ID> Jdbc.BiRowMapper<? extends ID> checkGeneratedKeysExtractor(Jdbc.BiRowMapper<? extends ID> autoGeneratedKeyExtractor, final JdbcSettings jdbcSettings,
    //            final Object... parameters) {
    //        if ((autoGeneratedKeyExtractor == null || autoGeneratedKeyExtractor == JdbcUtil.SINGLE_BI_GENERATED_KEY_EXTRACTOR
    //                || autoGeneratedKeyExtractor == JdbcUtil.MULTI_BI_GENERATED_KEY_EXTRACTOR) //
    //                && N.notEmpty(parameters) && parameters.length == 1 && parameters[0] != null && Beans.isBeanClass(parameters[0].getClass())) {
    //            return (Jdbc.BiRowMapper<ID>) JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, parameters[0].getClass(), NamingPolicy.SNAKE_CASE,
    //                    EntityId.class)._1;
    //        } else if (autoGeneratedKeyExtractor == null) {
    //            if (jdbcSettings != null && ((N.notEmpty(jdbcSettings.getReturnedColumnIndexes()) && jdbcSettings.getReturnedColumnIndexes().length > 1)
    //                    || (N.notEmpty(jdbcSettings.getReturnedColumnNames()) && jdbcSettings.getReturnedColumnNames().length > 1))) {
    //                return (Jdbc.BiRowMapper<ID>) JdbcUtil.MULTI_BI_GENERATED_KEY_EXTRACTOR;
    //            } else {
    //                return (Jdbc.BiRowMapper<ID>) JdbcUtil.SINGLE_BI_GENERATED_KEY_EXTRACTOR;
    //            }
    //        }
    //
    //        return autoGeneratedKeyExtractor;
    //    }
    //
    //    static <ID> com.landawn.abacus.util.function.Function<Object, ID> getIdGetter(final Object entity) {
    //        return (com.landawn.abacus.util.function.Function<Object, ID>) JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class,
    //                entity == null ? null : entity.getClass(), NamingPolicy.SNAKE_CASE, EntityId.class)._2;
    //    }
    //
    //    static <ID> BiConsumer<ID, Object> getIdSetter(final Object entity) {
    //        return (BiConsumer<ID, Object>) JdbcUtil.getIdGeneratorGetterSetter(CrudDao.class, entity == null ? null : entity.getClass(),
    //                NamingPolicy.SNAKE_CASE, EntityId.class)._3;
    //    }
    //
    //    protected <ID> ID executeInsert(@SuppressWarnings("unused") final ParsedSql parsedSql, final PreparedStatement stmt,
    //            final Jdbc.BiRowMapper<? extends ID> autoGeneratedKeyExtractor, final boolean autoGeneratedKeys) throws SQLException {
    //        JdbcUtil.executeUpdate(stmt);
    //
    //        ID id = null;
    //
    //        if (autoGeneratedKeys) {
    //            ResultSet rs = null;
    //
    //            try {
    //                rs = stmt.getGeneratedKeys();
    //                id = rs.next() ? autoGeneratedKeyExtractor.apply(rs, JdbcUtil.getColumnLabelList(rs)) : null;
    //            } catch (SQLException e) {
    //                logger.error("Failed to retrieve the auto-generated Ids", e);
    //            } finally {
    //                close(rs);
    //            }
    //        }
    //
    //        return id;
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param sql
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public <ID> List<ID> batchInsert(final String sql, final List<?> parametersList) throws UncheckedSQLException {
    //        return batchInsert(sql, StatementSetter.DEFAULT, parametersList);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param sql
    //     * @param statementSetter
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public <ID> List<ID> batchInsert(final String sql, final StatementSetter statementSetter, final List<?> parametersList) throws UncheckedSQLException {
    //        return batchInsert(sql, statementSetter, null, parametersList);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public <ID> List<ID> batchInsert(final String sql, final JdbcSettings jdbcSettings, final List<?> parametersList) throws UncheckedSQLException {
    //        return batchInsert(sql, StatementSetter.DEFAULT, jdbcSettings, parametersList);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public <ID> List<ID> batchInsert(final String sql, final StatementSetter statementSetter, final JdbcSettings jdbcSettings, final List<?> parametersList)
    //            throws UncheckedSQLException {
    //        return batchInsert(sql, statementSetter, null, jdbcSettings, parametersList);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param sql
    //     * @param statementSetter
    //     * @param autoGeneratedKeyExtractor
    //     * @param jdbcSettings
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public <ID> List<ID> batchInsert(final String sql, final StatementSetter statementSetter, final Jdbc.BiRowMapper<? extends ID> autoGeneratedKeyExtractor,
    //            final JdbcSettings jdbcSettings, final List<?> parametersList) throws UncheckedSQLException {
    //        return batchInsert(null, sql, statementSetter, autoGeneratedKeyExtractor, jdbcSettings, parametersList);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param conn
    //     * @param sql
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public <ID> List<ID> batchInsert(final Connection conn, final String sql, final List<?> parametersList) throws UncheckedSQLException {
    //        return batchInsert(conn, sql, StatementSetter.DEFAULT, parametersList);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public <ID> List<ID> batchInsert(final Connection conn, final String sql, final StatementSetter statementSetter, final List<?> parametersList)
    //            throws UncheckedSQLException {
    //        return batchInsert(conn, sql, statementSetter, null, parametersList);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param conn
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public <ID> List<ID> batchInsert(final Connection conn, final String sql, final JdbcSettings jdbcSettings, final List<?> parametersList)
    //            throws UncheckedSQLException {
    //        return batchInsert(conn, sql, StatementSetter.DEFAULT, jdbcSettings, parametersList);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public <ID> List<ID> batchInsert(final Connection conn, final String sql, StatementSetter statementSetter, JdbcSettings jdbcSettings,
    //            final List<?> parametersList) throws UncheckedSQLException {
    //        return batchInsert(conn, sql, statementSetter, null, jdbcSettings, parametersList);
    //    }
    //
    //    /**
    //     *
    //     * @param <ID>
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param autoGeneratedKeyExtractor
    //     * @param jdbcSettings
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    @SuppressWarnings({ "deprecation", "null" })
    //    public <ID> List<ID> batchInsert(final Connection conn, final String sql, StatementSetter statementSetter, Jdbc.BiRowMapper<? extends ID> autoGeneratedKeyExtractor,
    //            JdbcSettings jdbcSettings, final List<?> parametersList) throws UncheckedSQLException {
    //        N.checkArgNotEmpty(parametersList, "parametersList");
    //
    //        final ParsedSql parsedSql = getParsedSql(sql);
    //        final Object parameters_0 = parametersList.get(0);
    //        final boolean isEntityOrMapParameter = JdbcUtil.isEntityOrMapParameter(parsedSql, parameters_0);
    //        final boolean isEntity = isEntityOrMapParameter && Beans.isBeanClass(parameters_0.getClass());
    //        final Collection<String> idPropNames = isEntity ? QueryUtil.idPropNames(parameters_0.getClass()) : null;
    //        final boolean autoGeneratedKeys = !isEntity || (N.notEmpty(idPropNames) && !parsedSql.namedParameters().containsAll(idPropNames));
    //
    //        statementSetter = checkStatementSetter(parsedSql, statementSetter);
    //        jdbcSettings = checkJdbcSettings(jdbcSettings, parsedSql, _sqlMapper.getAttrs(sql));
    //        autoGeneratedKeyExtractor = checkGeneratedKeysExtractor(autoGeneratedKeyExtractor, jdbcSettings, parametersList.get(0));
    //
    //        final int len = parametersList.size();
    //        final int batchSize = getBatchSize(jdbcSettings);
    //
    //        List<ID> ids = new ArrayList<>(len);
    //
    //        DataSource ds = null;
    //        Connection localConn = null;
    //        PreparedStatement stmt = null;
    //        int originalIsolationLevel = 0;
    //        boolean autoCommit = true;
    //        final Object[] parameters = new Object[1];
    //
    //        try {
    //            ds = getDataSource(parsedSql.parameterizedSql(), parametersList, jdbcSettings);
    //
    //            localConn = getConnection(conn, ds, jdbcSettings, SqlOperation.INSERT);
    //
    //            try {
    //                originalIsolationLevel = localConn.getTransactionIsolation();
    //                autoCommit = localConn.getAutoCommit();
    //            } catch (SQLException e) {
    //                close(localConn, conn, ds);
    //                throw new UncheckedSQLException(e);
    //            }
    //
    //            if ((conn == null) && (len > batchSize)) {
    //                localConn.setAutoCommit(false);
    //
    //                setIsolationLevel(jdbcSettings, localConn);
    //            }
    //
    //            stmt = prepareStatement(ds, localConn, parsedSql, statementSetter, jdbcSettings, autoGeneratedKeys, true, parametersList);
    //
    //            if (len <= batchSize) {
    //                for (int i = 0; i < len; i++) {
    //                    parameters[0] = parametersList.get(i);
    //
    //                    statementSetter.accept(parsedSql, stmt, parameters);
    //                    stmt.addBatch();
    //                }
    //
    //                executeBatchInsert(ids, parsedSql, stmt, autoGeneratedKeyExtractor, autoGeneratedKeys);
    //            } else {
    //                int num = 0;
    //
    //                for (int i = 0; i < len; i++) {
    //                    parameters[0] = parametersList.get(i);
    //
    //                    statementSetter.accept(parsedSql, stmt, parameters);
    //                    stmt.addBatch();
    //                    num++;
    //
    //                    if ((num % batchSize) == 0) {
    //                        executeBatchInsert(ids, parsedSql, stmt, autoGeneratedKeyExtractor, autoGeneratedKeys);
    //                    }
    //                }
    //
    //                if ((num % batchSize) > 0) {
    //                    executeBatchInsert(ids, parsedSql, stmt, autoGeneratedKeyExtractor, autoGeneratedKeys);
    //                }
    //            }
    //
    //            if ((conn == null) && (len > batchSize) && autoCommit) {
    //                localConn.commit();
    //            }
    //        } catch (SQLException e) {
    //            if ((conn == null) && (len > batchSize) && autoCommit) {
    //                if (logger.isWarnEnabled()) {
    //                    logger.warn("Trying to roll back ...");
    //                }
    //
    //                try {
    //                    localConn.rollback();
    //
    //                    if (logger.isWarnEnabled()) {
    //                        logger.warn("succeeded to roll back");
    //                    }
    //                } catch (SQLException e1) {
    //                    logger.error("Failed to roll back", e1);
    //                }
    //            }
    //
    //            String msg = ExceptionUtil.getMessage(e) + ". [SQL] " + parsedSql.sql();
    //            throw new UncheckedSQLException(msg, e);
    //        } finally {
    //            if ((conn == null) && (len > batchSize)) {
    //                try {
    //                    localConn.setAutoCommit(autoCommit);
    //                    localConn.setTransactionIsolation(originalIsolationLevel);
    //                } catch (SQLException e) {
    //                    logger.error("Failed to reset AutoCommit", e);
    //                }
    //            }
    //
    //            close(stmt);
    //            close(localConn, conn, ds);
    //        }
    //
    //        if (N.notEmpty(ids) && Stream.of(ids).allMatch(Fn.isNull())) {
    //            ids = new ArrayList<>();
    //        }
    //
    //        if ((N.notEmpty(ids) && ids.size() != parametersList.size()) && logger.isWarnEnabled()) {
    //            logger.warn("The size of returned id list: {} is different from the size of input parameter list: {}", ids.size(), parametersList.size());
    //        }
    //
    //        if (parametersList.get(0) != null && JdbcUtil.isEntityOrMapParameter(parsedSql, parametersList.get(0))
    //                && Beans.isBeanClass(parametersList.get(0).getClass())) {
    //            final Object entity = parametersList.get(0);
    //
    //            if (N.isEmpty(ids)) {
    //                final com.landawn.abacus.util.function.Function<Object, ID> idGetter = getIdGetter(entity);
    //
    //                ids = Stream.of(parametersList).map(idGetter).toList();
    //            } else {
    //                final BiConsumer<ID, Object> idSetter = getIdSetter(entity);
    //
    //                if (ids.size() == len) {
    //                    for (int i = 0; i < len; i++) {
    //                        idSetter.accept(ids.get(i), parametersList.get(i));
    //                    }
    //                } else {
    //                    if (logger.isWarnEnabled()) {
    //                        logger.warn(
    //                                "Failed to set the returned id property to entity/map. because the size of returned key not equals the length of the input array");
    //                    }
    //                }
    //            }
    //        }
    //
    //        return ids;
    //    }
    //
    //    /**
    //     * Sets the isolation level.
    //     *
    //     * @param jdbcSettings
    //     * @param localConn
    //     * @throws SQLException the SQL exception
    //     */
    //    private void setIsolationLevel(JdbcSettings jdbcSettings, Connection localConn) throws SQLException {
    //        final int isolationLevel = jdbcSettings.getIsolationLevel() == null || jdbcSettings.getIsolationLevel() == IsolationLevel.DEFAULT
    //                ? _defaultIsolationLevel.intValue()
    //                : jdbcSettings.getIsolationLevel().intValue();
    //
    //        if (isolationLevel == localConn.getTransactionIsolation()) {
    //            // ignore.
    //        } else {
    //            localConn.setTransactionIsolation(isolationLevel);
    //        }
    //    }
    //
    //    /**
    //     * Execute batch insert.
    //     *
    //     * @param <ID>
    //     * @param resultIdList
    //     * @param parsedSql
    //     * @param stmt
    //     * @param autoGeneratedKeyExtractor
    //     * @param autoGeneratedKeys
    //     * @throws SQLException the SQL exception
    //     */
    //    protected <ID> void executeBatchInsert(final List<ID> resultIdList, @SuppressWarnings("unused") final ParsedSql parsedSql, final PreparedStatement stmt,
    //            final Jdbc.BiRowMapper<? extends ID> autoGeneratedKeyExtractor, final boolean autoGeneratedKeys) throws SQLException {
    //        executeBatch(stmt);
    //
    //        if (autoGeneratedKeys) {
    //            ResultSet rs = null;
    //
    //            try {
    //                rs = stmt.getGeneratedKeys();
    //                final List<String> columnLabels = JdbcUtil.getColumnLabelList(rs);
    //
    //                while (rs.next()) {
    //                    resultIdList.add(autoGeneratedKeyExtractor.apply(rs, columnLabels));
    //                }
    //            } catch (SQLException e) {
    //                logger.error("Failed to retrieve the auto-generated Ids", e);
    //            } finally {
    //                close(rs);
    //            }
    //        }
    //    }
    //
    //    @SuppressWarnings("static-method")
    //    private int[] executeBatch(final PreparedStatement stmt) throws SQLException {
    //        return JdbcUtil.executeBatch(stmt);
    //    }
    //
    //    /**
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    @SafeVarargs
    //    public final int update(final String sql, final Object... parameters) throws UncheckedSQLException {
    //        return update(sql, StatementSetter.DEFAULT, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    @SafeVarargs
    //    public final int update(final String sql, final StatementSetter statementSetter, final Object... parameters) throws UncheckedSQLException {
    //        return update(sql, statementSetter, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    @SafeVarargs
    //    public final int update(final String sql, final JdbcSettings jdbcSettings, final Object... parameters) throws UncheckedSQLException {
    //        return update(sql, StatementSetter.DEFAULT, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    @SafeVarargs
    //    public final int update(final String sql, final StatementSetter statementSetter, final JdbcSettings jdbcSettings, final Object... parameters)
    //            throws UncheckedSQLException {
    //        return update(null, sql, statementSetter, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    @SafeVarargs
    //    public final int update(final Connection conn, final String sql, final Object... parameters) throws UncheckedSQLException {
    //        return update(conn, sql, StatementSetter.DEFAULT, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    @SafeVarargs
    //    public final int update(final Connection conn, final String sql, final StatementSetter statementSetter, final Object... parameters)
    //            throws UncheckedSQLException {
    //        return update(conn, sql, statementSetter, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    @SafeVarargs
    //    public final int update(final Connection conn, final String sql, final JdbcSettings jdbcSettings, final Object... parameters) throws UncheckedSQLException {
    //        return update(conn, sql, StatementSetter.DEFAULT, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     * @see #batchUpdate(Connection, String, StatementSetter, JdbcSettings, Object[])
    //     */
    //    @SafeVarargs
    //    public final int update(final Connection conn, final String sql, StatementSetter statementSetter, JdbcSettings jdbcSettings, final Object... parameters)
    //            throws UncheckedSQLException {
    //        final ParsedSql parsedSql = getParsedSql(sql);
    //        statementSetter = checkStatementSetter(parsedSql, statementSetter);
    //        jdbcSettings = checkJdbcSettings(jdbcSettings, parsedSql, _sqlMapper.getAttrs(sql));
    //
    //        DataSource ds = null;
    //        Connection localConn = null;
    //        PreparedStatement stmt = null;
    //
    //        try {
    //            ds = getDataSource(parsedSql.parameterizedSql(), parameters, jdbcSettings);
    //
    //            localConn = getConnection(conn, ds, jdbcSettings, SqlOperation.UPDATE);
    //
    //            stmt = prepareStatement(ds, localConn, parsedSql, statementSetter, jdbcSettings, false, false, parameters);
    //
    //            return executeUpdate(parsedSql, stmt);
    //        } catch (SQLException e) {
    //            String msg = ExceptionUtil.getErrorMessage(e, true) + ". [SQL] " + parsedSql.sql();
    //            throw new UncheckedSQLException(msg, e);
    //        } finally {
    //            close(stmt);
    //            close(localConn, conn, ds);
    //        }
    //    }
    //
    //    /**
    //     *
    //     * @param parsedSql
    //     * @param stmt
    //     * @return
    //     * @throws SQLException the SQL exception
    //     */
    //    @SuppressWarnings("static-method")
    //    protected int executeUpdate(@SuppressWarnings("unused") final ParsedSql parsedSql, final PreparedStatement stmt) throws SQLException {
    //        return JdbcUtil.executeUpdate(stmt);
    //    }
    //
    //    /**
    //     *
    //     * @param sql
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public int batchUpdate(final String sql, final List<?> parametersList) throws UncheckedSQLException {
    //        return batchUpdate(sql, StatementSetter.DEFAULT, parametersList);
    //    }
    //
    //    /**
    //     *
    //     * @param sql
    //     * @param statementSetter
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public int batchUpdate(final String sql, final StatementSetter statementSetter, final List<?> parametersList) throws UncheckedSQLException {
    //        return batchUpdate(sql, statementSetter, null, parametersList);
    //    }
    //
    //    /**
    //     *
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public int batchUpdate(final String sql, final JdbcSettings jdbcSettings, final List<?> parametersList) throws UncheckedSQLException {
    //        return batchUpdate(sql, StatementSetter.DEFAULT, jdbcSettings, parametersList);
    //    }
    //
    //    /**
    //     *
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public int batchUpdate(final String sql, final StatementSetter statementSetter, final JdbcSettings jdbcSettings, final List<?> parametersList)
    //            throws UncheckedSQLException {
    //        return batchUpdate(null, sql, statementSetter, jdbcSettings, parametersList);
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     * @param sql
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public int batchUpdate(final Connection conn, final String sql, final List<?> parametersList) throws UncheckedSQLException {
    //        return batchUpdate(conn, sql, StatementSetter.DEFAULT, parametersList);
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public int batchUpdate(final Connection conn, final String sql, final StatementSetter statementSetter, final List<?> parametersList)
    //            throws UncheckedSQLException {
    //        return batchUpdate(conn, sql, statementSetter, null, parametersList);
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public int batchUpdate(final Connection conn, final String sql, final JdbcSettings jdbcSettings, final List<?> parametersList)
    //            throws UncheckedSQLException {
    //        return batchUpdate(conn, sql, StatementSetter.DEFAULT, jdbcSettings, parametersList);
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parametersList
    //     * @return
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     * @see #batchUpdate(Connection, String, StatementSetter, JdbcSettings, Object[])
    //     */
    //    @SuppressWarnings("null")
    //    public int batchUpdate(final Connection conn, final String sql, StatementSetter statementSetter, JdbcSettings jdbcSettings, final List<?> parametersList)
    //            throws UncheckedSQLException {
    //        final ParsedSql parsedSql = getParsedSql(sql);
    //        statementSetter = checkStatementSetter(parsedSql, statementSetter);
    //        jdbcSettings = checkJdbcSettings(jdbcSettings, parsedSql, _sqlMapper.getAttrs(sql));
    //
    //        final int len = parametersList.size();
    //        final int batchSize = getBatchSize(jdbcSettings);
    //
    //        DataSource ds = null;
    //        Connection localConn = null;
    //        PreparedStatement stmt = null;
    //        int originalIsolationLevel = 0;
    //        boolean autoCommit = true;
    //
    //        try {
    //            ds = getDataSource(parsedSql.parameterizedSql(), parametersList, jdbcSettings);
    //
    //            localConn = getConnection(conn, ds, jdbcSettings, SqlOperation.UPDATE);
    //
    //            try {
    //                originalIsolationLevel = localConn.getTransactionIsolation();
    //                autoCommit = localConn.getAutoCommit();
    //            } catch (SQLException e) {
    //                close(localConn, conn, ds);
    //                throw new UncheckedSQLException(e);
    //            }
    //
    //            if ((conn == null) && (len > batchSize)) {
    //                localConn.setAutoCommit(false);
    //
    //                setIsolationLevel(jdbcSettings, localConn);
    //            }
    //
    //            stmt = prepareStatement(ds, localConn, parsedSql, statementSetter, jdbcSettings, false, true, parametersList);
    //
    //            int result = 0;
    //            final Object[] parameters = new Object[1];
    //
    //            if (len <= batchSize) {
    //                for (int i = 0; i < len; i++) {
    //                    parameters[0] = parametersList.get(i);
    //
    //                    statementSetter.accept(parsedSql, stmt, parameters);
    //                    stmt.addBatch();
    //                }
    //
    //                result += executeBatchUpdate(parsedSql, stmt);
    //            } else {
    //                int num = 0;
    //
    //                for (int i = 0; i < len; i++) {
    //                    parameters[0] = parametersList.get(i);
    //
    //                    statementSetter.accept(parsedSql, stmt, parameters);
    //                    stmt.addBatch();
    //                    num++;
    //
    //                    if ((num % batchSize) == 0) {
    //                        result += executeBatchUpdate(parsedSql, stmt);
    //                    }
    //                }
    //
    //                if ((num % batchSize) > 0) {
    //                    result += executeBatchUpdate(parsedSql, stmt);
    //                }
    //            }
    //
    //            if ((conn == null) && (len > batchSize) && autoCommit) {
    //                localConn.commit();
    //            }
    //
    //            return result;
    //        } catch (SQLException e) {
    //            if ((conn == null) && (len > batchSize) && autoCommit) {
    //                if (logger.isWarnEnabled()) {
    //                    logger.warn("Trying to roll back ...");
    //                }
    //
    //                try {
    //                    localConn.rollback();
    //
    //                    if (logger.isWarnEnabled()) {
    //                        logger.warn("succeeded to roll back");
    //                    }
    //                } catch (SQLException e1) {
    //                    logger.error("Failed to roll back", e1);
    //                }
    //            }
    //
    //            String msg = ExceptionUtil.getErrorMessage(e, true) + ". [SQL] " + parsedSql.sql();
    //            throw new UncheckedSQLException(msg, e);
    //        } finally {
    //            if ((conn == null) && (len > batchSize)) {
    //                try {
    //                    localConn.setAutoCommit(autoCommit);
    //                    localConn.setTransactionIsolation(originalIsolationLevel);
    //                } catch (SQLException e) {
    //                    logger.error("Failed to reset AutoCommit", e);
    //                }
    //            }
    //
    //            close(stmt);
    //            close(localConn, conn, ds);
    //        }
    //    }
    //
    //    /**
    //     * Execute batch update.
    //     *
    //     * @param parsedSql
    //     * @param stmt
    //     * @return
    //     * @throws SQLException the SQL exception
    //     */
    //    protected int executeBatchUpdate(@SuppressWarnings("unused") final ParsedSql parsedSql, final PreparedStatement stmt) throws SQLException {
    //        final int[] results = executeBatch(stmt);
    //
    //        if ((results == null) || (results.length == 0)) {
    //            return 0;
    //        }
    //
    //        int sum = 0;
    //
    //        for (int result : results) {
    //            sum += result;
    //        }
    //
    //        return sum;
    //    }
    //
    //    //    // mess up. To uncomment this method, also need to modify getNamingPolicy/setNamingPolicy in JdbcSettings.
    //    //    int update(final EntityId entityId, final Map<String, Object> props) {
    //    //        return update(null, entityId, props);
    //    //    }
    //    //
    //    //    // mess up. To uncomment this method, also need to modify getNamingPolicy/setNamingPolicy in JdbcSettings.
    //    //    int update(final Connection conn, final EntityId entityId, final Map<String, Object> props) {
    //    //        final Pair2 pair = generateUpdateSQL(entityId, props);
    //    //
    //    //        return update(conn, sp.query(), sp.parameters());
    //    //    }
    //    //
    //    //    private Pair2 generateUpdateSQL(final EntityId entityId, final Map<String, Object> props) {
    //    //        final Condition cond = EntityManagerUtil.entityId2Condition(entityId);
    //    //        final NamingPolicy namingPolicy = _jdbcSettings.getNamingPolicy();
    //    //
    //    //        if (namingPolicy == null) {
    //    //            return NE.update(entityId.entityName()).set(props).where(cond).build();
    //    //        }
    //    //
    //    //        switch (namingPolicy) {
    //    //            case SNAKE_CASE: {
    //    //                return NE.update(entityId.entityName()).set(props).where(cond).build();
    //    //            }
    //    //
    //    //            case SCREAMING_SNAKE_CASE: {
    //    //                return NE2.update(entityId.entityName()).set(props).where(cond).build();
    //    //            }
    //    //
    //    //            case CAMEL_CASE: {
    //    //                return NE3.update(entityId.entityName()).set(props).where(cond).build();
    //    //            }
    //    //
    //    //            default:
    //    //                throw new IllegalArgumentException("Unsupported naming policy");
    //    //        }
    //    //    }
    //    //
    //    //    // mess up. To uncomment this method, also need to modify getNamingPolicy/setNamingPolicy in JdbcSettings.
    //    //    int delete(final EntityId entityId) {
    //    //        return delete(null, entityId);
    //    //    }
    //    //
    //    //    // mess up. To uncomment this method, also need to modify getNamingPolicy/setNamingPolicy in JdbcSettings.
    //    //    int delete(final Connection conn, final EntityId entityId) {
    //    //        final Pair2 pair = generateDeleteSQL(entityId);
    //    //
    //    //        return update(conn, sp.query(), sp.parameters());
    //    //    }
    //    //
    //    //    private Pair2 generateDeleteSQL(final EntityId entityId) {
    //    //        final Condition cond = EntityManagerUtil.entityId2Condition(entityId);
    //    //        final NamingPolicy namingPolicy = _jdbcSettings.getNamingPolicy();
    //    //
    //    //        if (namingPolicy == null) {
    //    //            return NE.deleteFrom(entityId.entityName()).where(cond).build();
    //    //        }
    //    //
    //    //        switch (namingPolicy) {
    //    //            case SNAKE_CASE: {
    //    //                return NE.deleteFrom(entityId.entityName()).where(cond).build();
    //    //            }
    //    //
    //    //            case SCREAMING_SNAKE_CASE: {
    //    //                return NE2.deleteFrom(entityId.entityName()).where(cond).build();
    //    //            }
    //    //
    //    //            case CAMEL_CASE: {
    //    //                return NE3.deleteFrom(entityId.entityName()).where(cond).build();
    //    //            }
    //    //
    //    //            default:
    //    //                throw new IllegalArgumentException("Unsupported naming policy");
    //    //        }
    //    //    }
    //    //
    //    //    // mess up. To uncomment this method, also need to modify getNamingPolicy/setNamingPolicy in JdbcSettings.
    //    //    boolean exists(final EntityId entityId) {
    //    //        return exists(null, entityId);
    //    //    }
    //    //
    //    //    // mess up. To uncomment this method, also need to modify getNamingPolicy/setNamingPolicy in JdbcSettings.
    //    //    boolean exists(final Connection conn, final EntityId entityId) {
    //    //        final Pair2 pair = generateQuerySQL(entityId, NE._1_list);
    //    //
    //    //        return query(conn, sp.query(), StatementSetter.DEFAULT, EXISTS_RESULT_SET_EXTRACTOR, null, sp.parameters());
    //    //    }
    //
    //    /**
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @return true, if successful
    //     */
    //    @SafeVarargs
    //    public final boolean exists(final String sql, final Object... parameters) {
    //        return exists(null, sql, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     * @param sql
    //     * @param parameters
    //     * @return true, if successful
    //     */
    //    @SafeVarargs
    //    public final boolean exists(final Connection conn, final String sql, final Object... parameters) {
    //        return query(conn, sql, StatementSetter.DEFAULT, EXISTS_RESULT_SET_EXTRACTOR, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @return true, if successful
    //     */
    //    @Beta
    //    @SafeVarargs
    //    public final boolean notExists(final String sql, final Object... parameters) {
    //        return !exists(sql, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     * @param sql
    //     * @param parameters
    //     * @return true, if successful
    //     */
    //    @Beta
    //    @SafeVarargs
    //    public final boolean notExists(final Connection conn, final String sql, final Object... parameters) {
    //        return !exists(conn, sql, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param sql
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @deprecated may be misused and it's inefficient.
    //     */
    //    @Deprecated
    //    @SafeVarargs
    //    final int count(final String sql, final Object... parameters) {
    //        return count(null, sql, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     * @param sql
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @deprecated may be misused and it's inefficient.
    //     */
    //    @Deprecated
    //    @SafeVarargs
    //    final int count(final Connection conn, final String sql, final Object... parameters) {
    //        return query(conn, sql, StatementSetter.DEFAULT, COUNT_RESULT_SET_EXTRACTOR, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> get(final Class<? extends T> targetClass, final String sql, final Object... parameters) throws DuplicateResultException {
    //        return Optional.ofNullable(getOrNull(targetClass, sql, parameters));
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> get(final Class<? extends T> targetClass, final String sql, final StatementSetter statementSetter, final Object... parameters)
    //            throws DuplicateResultException {
    //        return Optional.ofNullable(getOrNull(targetClass, sql, statementSetter, parameters));
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> get(final Class<? extends T> targetClass, final String sql, final JdbcSettings jdbcSettings, final Object... parameters)
    //            throws DuplicateResultException {
    //        return Optional.ofNullable(getOrNull(targetClass, sql, jdbcSettings, parameters));
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> get(final Class<? extends T> targetClass, final String sql, final StatementSetter statementSetter, final JdbcSettings jdbcSettings,
    //            final Object... parameters) throws DuplicateResultException {
    //        return Optional.ofNullable(getOrNull(targetClass, sql, statementSetter, jdbcSettings, parameters));
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> get(final Class<? extends T> targetClass, final Connection conn, final String sql, final Object... parameters)
    //            throws DuplicateResultException {
    //        return Optional.ofNullable(getOrNull(targetClass, conn, sql, parameters));
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> get(final Class<? extends T> targetClass, final Connection conn, final String sql, final StatementSetter statementSetter,
    //            final Object... parameters) throws DuplicateResultException {
    //        return Optional.ofNullable(getOrNull(targetClass, conn, sql, statementSetter, parameters));
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> get(final Class<? extends T> targetClass, final Connection conn, final String sql, final JdbcSettings jdbcSettings,
    //            final Object... parameters) throws DuplicateResultException {
    //        return Optional.ofNullable(getOrNull(targetClass, conn, sql, jdbcSettings, parameters));
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> get(final Class<? extends T> targetClass, final Connection conn, final String sql, final StatementSetter statementSetter,
    //            JdbcSettings jdbcSettings, final Object... parameters) throws DuplicateResultException {
    //        return Optional.ofNullable(getOrNull(targetClass, conn, sql, statementSetter, jdbcSettings, parameters));
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param rowMapper
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> get(final String sql, final Jdbc.RowMapper<? extends T> rowMapper, final Object... parameters) throws DuplicateResultException {
    //        return Optional.ofNullable(getOrNull(sql, rowMapper, parameters));
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    public final <T> Optional<T> get(final String sql, final StatementSetter statementSetter, final Jdbc.RowMapper<? extends T> rowMapper, final Object... parameters)
    //            throws DuplicateResultException {
    //        return Optional.ofNullable(getOrNull(sql, statementSetter, rowMapper, parameters));
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    public final <T> Optional<T> get(final String sql, final Jdbc.RowMapper<? extends T> rowMapper, final JdbcSettings jdbcSettings, final Object... parameters)
    //            throws DuplicateResultException {
    //        return Optional.ofNullable(getOrNull(sql, rowMapper, jdbcSettings, parameters));
    //    }
    //
    //    /**
    //     *
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> get(final String sql, final StatementSetter statementSetter, final Jdbc.RowMapper<? extends T> rowMapper,
    //            final JdbcSettings jdbcSettings, final Object... parameters) throws DuplicateResultException {
    //        return Optional.ofNullable(getOrNull(sql, statementSetter, rowMapper, jdbcSettings, parameters));
    //    }
    //
    //    /**
    //     *
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param rowMapper
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> get(final Connection conn, final String sql, final Jdbc.RowMapper<? extends T> rowMapper, final Object... parameters)
    //            throws DuplicateResultException {
    //        return Optional.ofNullable(getOrNull(conn, sql, rowMapper, parameters));
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> get(final Connection conn, final String sql, final StatementSetter statementSetter, final Jdbc.RowMapper<? extends T> rowMapper,
    //            final Object... parameters) {
    //        return Optional.ofNullable(getOrNull(conn, sql, statementSetter, rowMapper, parameters));
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> get(final Connection conn, final String sql, final Jdbc.RowMapper<? extends T> rowMapper, JdbcSettings jdbcSettings,
    //            final Object... parameters) throws DuplicateResultException {
    //        return Optional.ofNullable(getOrNull(conn, sql, rowMapper, jdbcSettings, parameters));
    //    }
    //
    //    /**
    //     *
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> get(final Connection conn, final String sql, final StatementSetter statementSetter, final Jdbc.RowMapper<? extends T> rowMapper,
    //            final JdbcSettings jdbcSettings, final Object... parameters) throws DuplicateResultException {
    //        return Optional.ofNullable(getOrNull(conn, sql, statementSetter, rowMapper, jdbcSettings, parameters));
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> T getOrNull(final Class<? extends T> targetClass, final String sql, final Object... parameters) throws DuplicateResultException {
    //        return getOrNull(targetClass, sql, StatementSetter.DEFAULT, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> T getOrNull(final Class<? extends T> targetClass, final String sql, final StatementSetter statementSetter, final Object... parameters)
    //            throws DuplicateResultException {
    //        return getOrNull(targetClass, sql, statementSetter, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> T getOrNull(final Class<? extends T> targetClass, final String sql, final JdbcSettings jdbcSettings, final Object... parameters)
    //            throws DuplicateResultException {
    //        return getOrNull(targetClass, sql, StatementSetter.DEFAULT, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> T getOrNull(final Class<? extends T> targetClass, final String sql, final StatementSetter statementSetter, final JdbcSettings jdbcSettings,
    //            final Object... parameters) throws DuplicateResultException {
    //        return getOrNull(targetClass, null, sql, statementSetter, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> T getOrNull(final Class<? extends T> targetClass, final Connection conn, final String sql, final Object... parameters) throws DuplicateResultException {
    //        return getOrNull(targetClass, conn, sql, StatementSetter.DEFAULT, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> T getOrNull(final Class<? extends T> targetClass, final Connection conn, final String sql, final StatementSetter statementSetter,
    //            final Object... parameters) throws DuplicateResultException {
    //        return getOrNull(targetClass, conn, sql, statementSetter, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> T getOrNull(final Class<? extends T> targetClass, final Connection conn, final String sql, final JdbcSettings jdbcSettings, final Object... parameters)
    //            throws DuplicateResultException {
    //        return getOrNull(targetClass, conn, sql, StatementSetter.DEFAULT, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SuppressWarnings("unchecked")
    //    @SafeVarargs
    //    public final <T> T getOrNull(final Class<? extends T> targetClass, final Connection conn, final String sql, final StatementSetter statementSetter,
    //            JdbcSettings jdbcSettings, final Object... parameters) throws DuplicateResultException {
    //        N.checkArgNotNull(targetClass, "targetClass");
    //
    //        final Jdbc.RowMapper<? extends T> rowMapper = toRowMapper(targetClass);
    //
    //        return getOrNull(conn, sql, statementSetter, rowMapper, jdbcSettings, parameters);
    //    }
    //
    //    private <T> Jdbc.RowMapper<T> toRowMapper(final Class<? extends T> targetClass) {
    //        N.checkArgNotNull(targetClass, "targetClass");
    //
    //        final Jdbc.BiRowMapper<T> biRowMapper = Jdbc.BiRowMapper.to(targetClass);
    //
    //        return new Jdbc.RowMapper<>() {
    //            private List<String> columnLabels = null;
    //
    //            @Override
    //            public T apply(ResultSet rs) throws SQLException {
    //                if (columnLabels == null) {
    //                    columnLabels = JdbcUtil.getColumnLabelList(rs);
    //                }
    //
    //                return biRowMapper.apply(rs, columnLabels);
    //            }
    //        };
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param rowMapper
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> T getOrNull(final String sql, final Jdbc.RowMapper<? extends T> rowMapper, final Object... parameters) throws DuplicateResultException {
    //        return getOrNull(sql, StatementSetter.DEFAULT, rowMapper, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> T getOrNull(final String sql, final StatementSetter statementSetter, final Jdbc.RowMapper<? extends T> rowMapper, final Object... parameters)
    //            throws DuplicateResultException {
    //        return getOrNull(sql, statementSetter, rowMapper, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> T getOrNull(final String sql, final Jdbc.RowMapper<? extends T> rowMapper, final JdbcSettings jdbcSettings, final Object... parameters)
    //            throws DuplicateResultException {
    //        return getOrNull(sql, StatementSetter.DEFAULT, rowMapper, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> T getOrNull(final String sql, final StatementSetter statementSetter, final Jdbc.RowMapper<? extends T> rowMapper, final JdbcSettings jdbcSettings,
    //            final Object... parameters) throws DuplicateResultException {
    //        return getOrNull(null, sql, statementSetter, rowMapper, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param rowMapper
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <T> T getOrNull(final Connection conn, final String sql, final Jdbc.RowMapper<? extends T> rowMapper, final Object... parameters)
    //            throws DuplicateResultException {
    //        return getOrNull(conn, sql, StatementSetter.DEFAULT, rowMapper, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    public final <T> T getOrNull(final Connection conn, final String sql, final StatementSetter statementSetter, final Jdbc.RowMapper<? extends T> rowMapper,
    //            final Object... parameters) throws DuplicateResultException {
    //        return getOrNull(conn, sql, statementSetter, rowMapper, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    public final <T> T getOrNull(final Connection conn, final String sql, final Jdbc.RowMapper<? extends T> rowMapper, JdbcSettings jdbcSettings, final Object... parameters)
    //            throws DuplicateResultException {
    //        return getOrNull(conn, sql, StatementSetter.DEFAULT, rowMapper, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SuppressWarnings("unchecked")
    //    @SafeVarargs
    //    public final <T> T getOrNull(final Connection conn, final String sql, final StatementSetter statementSetter, final Jdbc.RowMapper<? extends T> rowMapper,
    //            JdbcSettings jdbcSettings, final Object... parameters) throws DuplicateResultException {
    //        N.checkArgNotNull(rowMapper, "rowMapper");
    //
    //        final Jdbc.ResultExtractor<T> resultExtractor = rs -> {
    //            T result = null;
    //
    //            if (rs.next()) {
    //                result = Objects.requireNonNull(rowMapper.apply(rs));
    //
    //                if (rs.next()) {
    //                    throw new DuplicateResultException("More than one records found by sql: " + sql);
    //                }
    //            }
    //
    //            return result;
    //        };
    //
    //        return query(conn, sql, statementSetter, resultExtractor, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> findFirst(final Class<? extends T> targetClass, final String sql, final Object... parameters) {
    //        return findFirst(targetClass, sql, StatementSetter.DEFAULT, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> findFirst(final Class<? extends T> targetClass, final String sql, final StatementSetter statementSetter, final Object... parameters) {
    //        return findFirst(targetClass, sql, statementSetter, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> findFirst(final Class<? extends T> targetClass, final String sql, final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return findFirst(targetClass, sql, StatementSetter.DEFAULT, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> findFirst(final Class<? extends T> targetClass, final String sql, final StatementSetter statementSetter, final JdbcSettings jdbcSettings,
    //            final Object... parameters) {
    //        return findFirst(targetClass, null, sql, statementSetter, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> findFirst(final Class<? extends T> targetClass, final Connection conn, final String sql, final Object... parameters) {
    //        return findFirst(targetClass, conn, sql, StatementSetter.DEFAULT, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters
    //     * @return
    //     */
    //    public final <T> Optional<T> findFirst(final Class<? extends T> targetClass, final Connection conn, final String sql, final StatementSetter statementSetter,
    //            final Object... parameters) {
    //        return findFirst(targetClass, conn, sql, statementSetter, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    public final <T> Optional<T> findFirst(final Class<? extends T> targetClass, final Connection conn, final String sql, final JdbcSettings jdbcSettings,
    //            final Object... parameters) {
    //        return findFirst(targetClass, conn, sql, StatementSetter.DEFAULT, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Just fetch the result in the 1st row. {@code null} is returned if no result is found. This method will try to
    //     * convert the column value to the type of mapping entity property if the mapping entity property is not assignable
    //     * from column value.
    //     *
    //     * Remember to add {@code limit} condition if big result will be returned by the query.
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SuppressWarnings("unchecked")
    //    @SafeVarargs
    //    public final <T> Optional<T> findFirst(final Class<? extends T> targetClass, final Connection conn, final String sql, final StatementSetter statementSetter,
    //            final JdbcSettings jdbcSettings, final Object... parameters) {
    //        N.checkArgNotNull(targetClass, "targetClass");
    //
    //        final Jdbc.RowMapper<? extends T> rowMapper = toRowMapper(targetClass);
    //
    //        return findFirst(conn, sql, statementSetter, rowMapper, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param rowMapper
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> findFirst(final String sql, final Jdbc.RowMapper<? extends T> rowMapper, final Object... parameters) {
    //        return findFirst(sql, StatementSetter.DEFAULT, rowMapper, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> findFirst(final String sql, final StatementSetter statementSetter, final Jdbc.RowMapper<? extends T> rowMapper,
    //            final Object... parameters) {
    //        return findFirst(sql, statementSetter, rowMapper, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> findFirst(final String sql, final Jdbc.RowMapper<? extends T> rowMapper, final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return findFirst(sql, StatementSetter.DEFAULT, rowMapper, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> findFirst(final String sql, final StatementSetter statementSetter, final Jdbc.RowMapper<? extends T> rowMapper,
    //            final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return findFirst(null, sql, statementSetter, rowMapper, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param rowMapper
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> Optional<T> findFirst(final Connection conn, final String sql, final Jdbc.RowMapper<? extends T> rowMapper, final Object... parameters) {
    //        return findFirst(conn, sql, StatementSetter.DEFAULT, rowMapper, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param parameters
    //     * @return
    //     */
    //    public final <T> Optional<T> findFirst(final Connection conn, final String sql, final StatementSetter statementSetter, final Jdbc.RowMapper<? extends T> rowMapper,
    //            final Object... parameters) {
    //        return findFirst(conn, sql, statementSetter, rowMapper, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    public final <T> Optional<T> findFirst(final Connection conn, final String sql, final Jdbc.RowMapper<? extends T> rowMapper, final JdbcSettings jdbcSettings,
    //            final Object... parameters) {
    //        return findFirst(conn, sql, StatementSetter.DEFAULT, rowMapper, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Remember to add {@code limit} condition if big result will be returned by the query.
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SuppressWarnings("unchecked")
    //    @SafeVarargs
    //    public final <T> Optional<T> findFirst(final Connection conn, final String sql, final StatementSetter statementSetter, final Jdbc.RowMapper<? extends T> rowMapper,
    //            final JdbcSettings jdbcSettings, final Object... parameters) {
    //        N.checkArgNotNull(rowMapper, "rowMapper");
    //
    //        final Jdbc.ResultExtractor<T> resultExtractor = rs -> rs.next() ? Objects.requireNonNull(rowMapper.apply(rs)) : null;
    //
    //        return Optional.ofNullable(query(conn, sql, statementSetter, resultExtractor, jdbcSettings, parameters));
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> List<T> list(final Class<? extends T> targetClass, final String sql, final Object... parameters) {
    //        return list(targetClass, sql, StatementSetter.DEFAULT, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> List<T> list(final Class<? extends T> targetClass, final String sql, final StatementSetter statementSetter, final Object... parameters) {
    //        return list(targetClass, sql, statementSetter, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> List<T> list(final Class<? extends T> targetClass, final String sql, final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return list(targetClass, sql, StatementSetter.DEFAULT, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> List<T> list(final Class<? extends T> targetClass, final String sql, final StatementSetter statementSetter, final JdbcSettings jdbcSettings,
    //            final Object... parameters) {
    //        return list(targetClass, null, sql, statementSetter, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> List<T> list(final Class<? extends T> targetClass, final Connection conn, final String sql, final Object... parameters) {
    //        return list(targetClass, conn, sql, StatementSetter.DEFAULT, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters
    //     * @return
    //     */
    //    public final <T> List<T> list(final Class<? extends T> targetClass, final Connection conn, final String sql, final StatementSetter statementSetter,
    //            final Object... parameters) {
    //        return list(targetClass, conn, sql, statementSetter, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    public final <T> List<T> list(final Class<? extends T> targetClass, final Connection conn, final String sql, final JdbcSettings jdbcSettings,
    //            final Object... parameters) {
    //        return list(targetClass, conn, sql, StatementSetter.DEFAULT, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SuppressWarnings("unchecked")
    //    @SafeVarargs
    //    public final <T> List<T> list(final Class<? extends T> targetClass, final Connection conn, final String sql, final StatementSetter statementSetter,
    //            final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return list(conn, sql, statementSetter, Jdbc.BiRowMapper.to(targetClass), jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param rowMapper
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> List<T> list(final String sql, final Jdbc.BiRowMapper<? extends T> rowMapper, final Object... parameters) {
    //        return list(sql, StatementSetter.DEFAULT, rowMapper, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> List<T> list(final String sql, final StatementSetter statementSetter, final Jdbc.BiRowMapper<? extends T> rowMapper, final Object... parameters) {
    //        return list(sql, statementSetter, rowMapper, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> List<T> list(final String sql, final Jdbc.BiRowMapper<? extends T> rowMapper, final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return list(sql, StatementSetter.DEFAULT, rowMapper, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> List<T> list(final String sql, final StatementSetter statementSetter, final Jdbc.BiRowMapper<? extends T> rowMapper, final JdbcSettings jdbcSettings,
    //            final Object... parameters) {
    //        return list(null, sql, statementSetter, rowMapper, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param rowMapper
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> List<T> list(final Connection conn, final String sql, final Jdbc.BiRowMapper<? extends T> rowMapper, final Object... parameters) {
    //        return list(conn, sql, StatementSetter.DEFAULT, rowMapper, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param parameters
    //     * @return
    //     */
    //    public final <T> List<T> list(final Connection conn, final String sql, final StatementSetter statementSetter, final Jdbc.BiRowMapper<? extends T> rowMapper,
    //            final Object... parameters) {
    //        return list(conn, sql, statementSetter, rowMapper, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    public final <T> List<T> list(final Connection conn, final String sql, final Jdbc.BiRowMapper<? extends T> rowMapper, final JdbcSettings jdbcSettings,
    //            final Object... parameters) {
    //        return list(conn, sql, StatementSetter.DEFAULT, rowMapper, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SuppressWarnings("unchecked")
    //    @SafeVarargs
    //    public final <T> List<T> list(final Connection conn, final String sql, final StatementSetter statementSetter, final Jdbc.BiRowMapper<? extends T> rowMapper,
    //            final JdbcSettings jdbcSettings, final Object... parameters) {
    //        N.checkArgNotNull(rowMapper);
    //
    //        final Jdbc.ResultExtractor<List<T>> resultExtractor = rs -> {
    //
    //            final List<T> result = new ArrayList<>();
    //            final List<String> columnLabels = JdbcUtil.getColumnLabelList(rs);
    //
    //            while (rs.next()) {
    //                result.add(rowMapper.apply(rs, columnLabels));
    //            }
    //
    //            return result;
    //        };
    //
    //        return query(conn, sql, statementSetter, resultExtractor, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Execute the query in one or more data sources specified by {@code jdbcSettings} and merge the results.
    //     * It's designed for partition.
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sqls
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> List<T> listAll(final Class<? extends T> targetClass, final List<String> sqls, final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return listAll(targetClass, sqls, null, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Execute the query in one or more data sources specified by {@code jdbcSettings} and merge the results.
    //     * It's designed for partition.
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sqls
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> List<T> listAll(final Class<? extends T> targetClass, final List<String> sqls, final StatementSetter statementSetter,
    //            final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return listAll(sqls, statementSetter, Jdbc.BiRowMapper.to(targetClass), jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Execute one or more queries in one or more data sources specified by {@code jdbcSettings} and merge the results.
    //     * It's designed for partition.
    //     *
    //     * @param <T>
    //     * @param sqls
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> List<T> listAll(final List<String> sqls, final Jdbc.BiRowMapper<? extends T> rowMapper, final JdbcSettings jdbcSettings,
    //            final Object... parameters) {
    //        return listAll(sqls, null, rowMapper, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Execute one or more queries in one or more data sources specified by {@code jdbcSettings} and merge the results.
    //     * It's designed for partition.
    //     *
    //     * @param <T>
    //     * @param sqls
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> List<T> listAll(final List<String> sqls, final StatementSetter statementSetter, final Jdbc.BiRowMapper<? extends T> rowMapper,
    //            final JdbcSettings jdbcSettings, final Object... parameters) {
    //        if (sqls.size() == 1) {
    //            return list(sqls.get(0), statementSetter, rowMapper, jdbcSettings, parameters);
    //        }
    //
    //        List<List<T>> resultList = null;
    //
    //        if (jdbcSettings != null && jdbcSettings.isQueryInParallel()) {
    //            resultList = Stream.of(sqls).parallel(sqls.size()).map(sql -> list(sql, statementSetter, rowMapper, jdbcSettings, parameters)).toList();
    //        } else {
    //            resultList = new ArrayList<>(sqls.size());
    //
    //            for (String sql : sqls) {
    //                resultList.add(list(sql, statementSetter, rowMapper, jdbcSettings, parameters));
    //            }
    //        }
    //
    //        return N.concat(resultList);
    //    }
    //
    //    /**
    //     * Query for boolean.
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     * @see SqlExecutor#queryForSingleValue(Class, Connection, String, Object...).
    //     */
    //    @SafeVarargs
    //    public final OptionalBoolean queryForBoolean(final String sql, final Object... parameters) {
    //        return query(sql, StatementSetter.DEFAULT, SINGLE_BOOLEAN_EXTRACTOR, null, parameters);
    //    }
    //
    //    /**
    //     * Query for char.
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     * @see SqlExecutor#queryForSingleValue(Class, Connection, String, Object...).
    //     */
    //    @SafeVarargs
    //    public final OptionalChar queryForChar(final String sql, final Object... parameters) {
    //        return query(sql, StatementSetter.DEFAULT, SINGLE_CHAR_EXTRACTOR, null, parameters);
    //    }
    //
    //    /**
    //     * Query for byte.
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     * @see SqlExecutor#queryForSingleValue(Class, Connection, String, Object...).
    //     */
    //    @SafeVarargs
    //    public final OptionalByte queryForByte(final String sql, final Object... parameters) {
    //        return query(sql, StatementSetter.DEFAULT, SINGLE_BYTE_EXTRACTOR, null, parameters);
    //    }
    //
    //    /**
    //     * Query for short.
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     * @see SqlExecutor#queryForSingleValue(Class, Connection, String, Object...).
    //     */
    //    @SafeVarargs
    //    public final OptionalShort queryForShort(final String sql, final Object... parameters) {
    //        return query(sql, StatementSetter.DEFAULT, SINGLE_SHORT_EXTRACTOR, null, parameters);
    //    }
    //
    //    /**
    //     * Query for int.
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     * @see SqlExecutor#queryForSingleValue(Class, Connection, String, Object...).
    //     */
    //    @SafeVarargs
    //    public final OptionalInt queryForInt(final String sql, final Object... parameters) {
    //        return query(sql, StatementSetter.DEFAULT, SINGLE_INT_EXTRACTOR, null, parameters);
    //    }
    //
    //    /**
    //     * Query for long.
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     * @see SqlExecutor#queryForSingleValue(Class, Connection, String, Object...).
    //     */
    //    @SafeVarargs
    //    public final OptionalLong queryForLong(final String sql, final Object... parameters) {
    //        return query(sql, StatementSetter.DEFAULT, SINGLE_LONG_EXTRACTOR, null, parameters);
    //    }
    //
    //    /**
    //     * Query for float.
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     * @see SqlExecutor#queryForSingleValue(Class, Connection, String, Object...).
    //     */
    //    @SafeVarargs
    //    public final OptionalFloat queryForFloat(final String sql, final Object... parameters) {
    //        return query(sql, StatementSetter.DEFAULT, SINGLE_FLOAT_EXTRACTOR, null, parameters);
    //    }
    //
    //    /**
    //     * Query for double.
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     * @see SqlExecutor#queryForSingleValue(Class, Connection, String, Object...).
    //     */
    //    @SafeVarargs
    //    public final OptionalDouble queryForDouble(final String sql, final Object... parameters) {
    //        return query(sql, StatementSetter.DEFAULT, SINGLE_DOUBLE_EXTRACTOR, null, parameters);
    //    }
    //
    //    /**
    //     * Query for big decimal.
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     * @see SqlExecutor#queryForSingleValue(Class, Connection, String, Object...).
    //     */
    //    @SafeVarargs
    //    public final Nullable<BigDecimal> queryForBigDecimal(final String sql, final Object... parameters) {
    //        return query(sql, StatementSetter.DEFAULT, SINGLE_BIG_DECIMAL_EXTRACTOR, null, parameters);
    //    }
    //
    //    /**
    //     * Query for string.
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     * @see SqlExecutor#queryForSingleValue(Class, Connection, String, Object...).
    //     */
    //    @SafeVarargs
    //    public final Nullable<String> queryForString(final String sql, final Object... parameters) {
    //        return query(sql, StatementSetter.DEFAULT, SINGLE_STRING_EXTRACTOR, null, parameters);
    //    }
    //
    //    /**
    //     * Query for date.
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     * @see SqlExecutor#queryForSingleValue(Class, String, Object...).
    //     */
    //    @SafeVarargs
    //    public final Nullable<Date> queryForDate(final String sql, final Object... parameters) {
    //        return query(sql, StatementSetter.DEFAULT, SINGLE_DATE_EXTRACTOR, null, parameters);
    //    }
    //
    //    /**
    //     * Query for time.
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     * @see SqlExecutor#queryForSingleValue(Class, String, Object...).
    //     */
    //    @SafeVarargs
    //    public final Nullable<Time> queryForTime(final String sql, final Object... parameters) {
    //        return query(sql, StatementSetter.DEFAULT, SINGLE_TIME_EXTRACTOR, null, parameters);
    //    }
    //
    //    /**
    //     * Query for timestamp.
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     * @see SqlExecutor#queryForSingleValue(Class, String, Object...).
    //     */
    //    @SafeVarargs
    //    public final Nullable<Timestamp> queryForTimestamp(final String sql, final Object... parameters) {
    //        return query(sql, StatementSetter.DEFAULT, SINGLE_TIMESTAMP_EXTRACTOR, null, parameters);
    //    }
    //
    //    /**
    //     * Query for single result.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <V> Nullable<V> queryForSingleValue(final Class<? extends V> targetClass, final String sql, final Object... parameters) {
    //        return queryForSingleValue(targetClass, sql, StatementSetter.DEFAULT, parameters);
    //    }
    //
    //    /**
    //     * Query for single result.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <V> Nullable<V> queryForSingleValue(final Class<? extends V> targetClass, final String sql, final StatementSetter statementSetter,
    //            final Object... parameters) {
    //        return queryForSingleValue(targetClass, sql, statementSetter, null, parameters);
    //    }
    //
    //    /**
    //     * Query for single result.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <V> Nullable<V> queryForSingleValue(final Class<? extends V> targetClass, final String sql, final JdbcSettings jdbcSettings,
    //            final Object... parameters) {
    //        return queryForSingleValue(targetClass, sql, StatementSetter.DEFAULT, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Query for single result.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <V> Nullable<V> queryForSingleValue(final Class<? extends V> targetClass, final String sql, final StatementSetter statementSetter,
    //            final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return queryForSingleValue(targetClass, null, sql, statementSetter, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Query for single result.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <V> Nullable<V> queryForSingleValue(final Class<? extends V> targetClass, final Connection conn, final String sql, final Object... parameters) {
    //        return queryForSingleValue(targetClass, conn, sql, StatementSetter.DEFAULT, parameters);
    //    }
    //
    //    /**
    //     * Query for single result.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters
    //     * @return
    //     */
    //    public final <V> Nullable<V> queryForSingleValue(final Class<? extends V> targetClass, final Connection conn, final String sql,
    //            final StatementSetter statementSetter, final Object... parameters) {
    //        return queryForSingleValue(targetClass, conn, sql, statementSetter, null, parameters);
    //    }
    //
    //    /**
    //     * Query for single result.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    public final <V> Nullable<V> queryForSingleValue(final Class<? extends V> targetClass, final Connection conn, final String sql, final JdbcSettings jdbcSettings,
    //            final Object... parameters) {
    //        return queryForSingleValue(targetClass, conn, sql, StatementSetter.DEFAULT, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Returns a {@code Nullable} describing the value in the first row/column if it exists, otherwise return an empty {@code Nullable}.
    //     * <br />
    //     *
    //     * Special note for type conversion for {@code boolean} or {@code Boolean} type: {@code true} is returned if the
    //     * {@code String} value of the target column is {@code "true"}, case insensitive. or it's an integer with value > 0.
    //     * Otherwise, {@code false} is returned.
    //     *
    //     * Remember to add {@code limit} condition if big result will be returned by the query.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass set result type to avoid the NullPointerException if result is null and T is primitive type
    //     *            "int, long. short ... char, boolean..".
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SuppressWarnings("unchecked")
    //    @SafeVarargs
    //    public final <V> Nullable<V> queryForSingleValue(final Class<? extends V> targetClass, final Connection conn, final String sql,
    //            final StatementSetter statementSetter, final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return query(conn, sql, statementSetter, createSingleResultExtractor(targetClass), jdbcSettings, parameters);
    //    }
    //
    //    /** The single result extractor pool. */
    //    private final ObjectPool<Class<?>, Jdbc.ResultExtractor<Nullable<?>>> singleResultExtractorPool = new ObjectPool<>(64);
    //
    //    /**
    //     * Creates the single result extractor.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass
    //     * @return
    //     */
    //    private <V> Jdbc.ResultExtractor<Nullable<V>> createSingleResultExtractor(final Class<? extends V> targetClass) {
    //        @SuppressWarnings("rawtypes")
    //        Jdbc.ResultExtractor result = singleResultExtractorPool.get(targetClass);
    //
    //        if (result == null) {
    //            final Jdbc.ResultExtractor<Nullable<V>> tmp = rs -> {
    //                if (rs.next()) {
    //                    return Nullable.of(N.convert(JdbcUtil.getColumnValue(rs, 1), targetClass));
    //                }
    //
    //                return Nullable.empty();
    //            };
    //
    //            result = tmp;
    //
    //            singleResultExtractorPool.put(targetClass, result);
    //        }
    //
    //        return result;
    //    }
    //
    //    /**
    //     * Query for unique result.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass
    //     * @param sql
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <V> Nullable<V> queryForUniqueValue(final Class<? extends V> targetClass, final String sql, final Object... parameters)
    //            throws DuplicateResultException {
    //        return queryForUniqueValue(targetClass, sql, StatementSetter.DEFAULT, parameters);
    //    }
    //
    //    /**
    //     * Query for unique result.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <V> Nullable<V> queryForUniqueValue(final Class<? extends V> targetClass, final String sql, final StatementSetter statementSetter,
    //            final Object... parameters) throws DuplicateResultException {
    //        return queryForUniqueValue(targetClass, sql, statementSetter, null, parameters);
    //    }
    //
    //    /**
    //     * Query for unique result.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <V> Nullable<V> queryForUniqueValue(final Class<? extends V> targetClass, final String sql, final JdbcSettings jdbcSettings, final Object... parameters)
    //            throws DuplicateResultException {
    //        return queryForUniqueValue(targetClass, sql, StatementSetter.DEFAULT, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Query for unique result.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <V> Nullable<V> queryForUniqueValue(final Class<? extends V> targetClass, final String sql, final StatementSetter statementSetter,
    //            final JdbcSettings jdbcSettings, final Object... parameters) throws DuplicateResultException {
    //        return queryForUniqueValue(targetClass, null, sql, statementSetter, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Query for unique result.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    @SafeVarargs
    //    public final <V> Nullable<V> queryForUniqueValue(final Class<? extends V> targetClass, final Connection conn, final String sql, final Object... parameters)
    //            throws DuplicateResultException {
    //        return queryForUniqueValue(targetClass, conn, sql, StatementSetter.DEFAULT, parameters);
    //    }
    //
    //    /**
    //     * Query for unique result.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    public final <V> Nullable<V> queryForUniqueValue(final Class<? extends V> targetClass, final Connection conn, final String sql,
    //            final StatementSetter statementSetter, final Object... parameters) throws DuplicateResultException {
    //        return queryForUniqueValue(targetClass, conn, sql, statementSetter, null, parameters);
    //    }
    //
    //    /**
    //     * Query for unique result.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass
    //     * @param conn
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if two or more records are found.
    //     */
    //    public final <V> Nullable<V> queryForUniqueValue(final Class<? extends V> targetClass, final Connection conn, final String sql, final JdbcSettings jdbcSettings,
    //            final Object... parameters) throws DuplicateResultException {
    //        return queryForUniqueValue(targetClass, conn, sql, StatementSetter.DEFAULT, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Returns a {@code Nullable} describing the value in the first row/column if it exists, otherwise return an empty {@code Nullable}.
    //     * And throws {@code DuplicateResultException} if more than one record found.
    //     * <br />
    //     *
    //     * Special note for type conversion for {@code boolean} or {@code Boolean} type: {@code true} is returned if the
    //     * {@code String} value of the target column is {@code "true"}, case insensitive. or it's an integer with value > 0.
    //     * Otherwise, {@code false} is returned.
    //     *
    //     * Remember to add {@code limit} condition if big result will be returned by the query.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass set result type to avoid the NullPointerException if result is null and T is primitive type
    //     *            "int, long. short ... char, boolean..".
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     * @throws DuplicateResultException if more than one record found.
    //     */
    //    @SuppressWarnings("unchecked")
    //    @SafeVarargs
    //    public final <V> Nullable<V> queryForUniqueValue(final Class<? extends V> targetClass, final Connection conn, final String sql,
    //            final StatementSetter statementSetter, final JdbcSettings jdbcSettings, final Object... parameters) throws DuplicateResultException {
    //        return query(conn, sql, statementSetter, createUniqueResultExtractor(targetClass), jdbcSettings, parameters);
    //    }
    //
    //    /** The unique result extractor pool. */
    //    private final ObjectPool<Class<?>, Jdbc.ResultExtractor<Nullable<?>>> uniqueResultExtractorPool = new ObjectPool<>(64);
    //
    //    /**
    //     * Creates the unique result extractor.
    //     *
    //     * @param <V> the value type
    //     * @param targetClass
    //     * @return
    //     */
    //    private <V> Jdbc.ResultExtractor<Nullable<V>> createUniqueResultExtractor(final Class<? extends V> targetClass) {
    //        N.checkArgNotNull(targetClass, "targetClass");
    //
    //        @SuppressWarnings("rawtypes")
    //        Jdbc.ResultExtractor result = uniqueResultExtractorPool.get(targetClass);
    //
    //        if (result == null) {
    //            final Jdbc.ResultExtractor<Nullable<V>> tmp = rs -> {
    //                if (rs.next()) {
    //                    final Nullable<V> ret = Nullable.of(N.convert(JdbcUtil.getColumnValue(rs, 1), targetClass));
    //
    //                    if (ret.isPresent() && rs.next()) {
    //                        throw new DuplicateResultException(
    //                                "At least two results found: " + Strings.concat(ret.get(), ", ", N.convert(JdbcUtil.getColumnValue(rs, 1), targetClass)));
    //                    }
    //
    //                    return ret;
    //                }
    //
    //                return Nullable.empty();
    //            };
    //
    //            result = tmp;
    //
    //            uniqueResultExtractorPool.put(targetClass, result);
    //        }
    //
    //        return result;
    //    }
    //
    //    /**
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final Dataset query(final String sql, final Object... parameters) {
    //        return query(sql, StatementSetter.DEFAULT, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final Dataset query(final String sql, final StatementSetter statementSetter, final Object... parameters) {
    //        return query(sql, statementSetter, (JdbcSettings) null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final Dataset query(final String sql, final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return query(sql, StatementSetter.DEFAULT, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final Dataset query(final String sql, final StatementSetter statementSetter, final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return query(sql, statementSetter, Jdbc.ResultExtractor.TO_DATASET, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param resultExtractor Don't save/return {@code ResultSet}. It will be closed after this call.
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> T query(final String sql, final Jdbc.ResultExtractor<T> resultExtractor, final Object... parameters) {
    //        return query(sql, StatementSetter.DEFAULT, resultExtractor, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param statementSetter
    //     * @param resultExtractor Don't save/return {@code ResultSet}. It will be closed after this call.
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> T query(final String sql, final StatementSetter statementSetter, final Jdbc.ResultExtractor<T> resultExtractor,
    //            final Object... parameters) {
    //        return query(sql, statementSetter, resultExtractor, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param resultExtractor Don't save/return {@code ResultSet}. It will be closed after this call.
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> T query(final String sql, final Jdbc.ResultExtractor<T> resultExtractor, final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return query(sql, StatementSetter.DEFAULT, resultExtractor, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * Remember to close the <code>ResultSet</code>, <code>Statement</code> and <code>Connection</code> if the return type <code>T</code> is <code>ResultSet</code> or <code>RowIterator</code>.
    //     *
    //     * If <code>T</code> is <code>RowIterator</code>, call <code>rowIterator.close()</code> to close <code>ResultSet</code>, <code>Statement</code> and <code>Connection</code>.
    //     * <br></br>
    //     * If <code>T</code> is <code>ResultSet</code>, call below codes to close <code>ResultSet</code>, <code>Statement</code> and <code>Connection</code>.
    //     *
    //     * <pre>
    //     * <code>
    //     * Connection conn = null;
    //     * Statement stmt = null;
    //     *
    //     * try {
    //     *     stmt = rs.getStatement();
    //     *     conn = stmt.getConnection();
    //     * } catch (SQLException e) {
    //     *     // TODO.
    //     * } finally {
    //     *     JdbcUtil.closeQuietly(rs, stmt, conn);
    //     * }
    //     * </code>
    //     * </pre>
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param statementSetter
    //     * @param resultExtractor Don't save/return {@code ResultSet}. It will be closed after this call.
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> T query(final String sql, final StatementSetter statementSetter, final Jdbc.ResultExtractor<T> resultExtractor,
    //            final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return query(null, sql, statementSetter, resultExtractor, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     * @param sql
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final Dataset query(final Connection conn, final String sql, final Object... parameters) {
    //        return query(conn, sql, StatementSetter.DEFAULT, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final Dataset query(final Connection conn, final String sql, final StatementSetter statementSetter, final Object... parameters) {
    //        return query(conn, sql, statementSetter, (JdbcSettings) null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final Dataset query(final Connection conn, final String sql, final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return query(conn, sql, StatementSetter.DEFAULT, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final Dataset query(final Connection conn, final String sql, final StatementSetter statementSetter, final JdbcSettings jdbcSettings,
    //            final Object... parameters) {
    //        return query(conn, sql, statementSetter, Jdbc.ResultExtractor.TO_DATASET, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param resultExtractor Don't save/return {@code ResultSet}. It will be closed after this call.
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> T query(final Connection conn, final String sql, final Jdbc.ResultExtractor<T> resultExtractor, final Object... parameters) {
    //        return query(conn, sql, StatementSetter.DEFAULT, resultExtractor, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param resultExtractor Don't save/return {@code ResultSet}. It will be closed after this call.
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> T query(final Connection conn, final String sql, final StatementSetter statementSetter, final Jdbc.ResultExtractor<T> resultExtractor,
    //            final Object... parameters) {
    //        return query(conn, sql, statementSetter, resultExtractor, null, parameters);
    //    }
    //
    //    /**
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param resultExtractor Don't save/return {@code ResultSet}. It will be closed after this call.
    //     * @param jdbcSettings
    //     * @param parameters
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> T query(final Connection conn, final String sql, final Jdbc.ResultExtractor<T> resultExtractor, final JdbcSettings jdbcSettings,
    //            final Object... parameters) {
    //        return query(conn, sql, StatementSetter.DEFAULT, resultExtractor, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Remember to close the <code>ResultSet</code>, <code>Statement</code> and <code>Connection</code> if the return type <code>T</code> is <code>ResultSet</code> or <code>RowIterator</code>.
    //     *
    //     * If <code>T</code> is <code>RowIterator</code>, call <code>rowIterator.close()</code> to close <code>ResultSet</code>, <code>Statement</code> and <code>Connection</code>.
    //     * <br></br>
    //     * If <code>T</code> is <code>ResultSet</code>, call below codes to close <code>ResultSet</code>, <code>Statement</code> and <code>Connection</code>.
    //     *
    //     * <pre>
    //     * <code>
    //     * Connection conn = null;
    //     * Statement stmt = null;
    //     *
    //     * try {
    //     *     stmt = rs.getStatement();
    //     *     conn = stmt.getConnection();
    //     * } catch (SQLException e) {
    //     *     // TODO.
    //     * } finally {
    //     *     JdbcUtil.closeQuietly(rs, stmt, conn);
    //     * }
    //     * </code>
    //     * </pre>
    //     *
    //     *
    //     * @param <T>
    //     * @param conn
    //     * @param sql
    //     * @param statementSetter
    //     * @param resultExtractor Don't save/return {@code ResultSet}. It will be closed after this call.
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final <T> T query(final Connection inputConn, final String sql, final StatementSetter statementSetter, final Jdbc.ResultExtractor<T> resultExtractor,
    //            final JdbcSettings jdbcSettings, final Object... parameters) {
    //        N.checkArgNotNull(resultExtractor, "resultExtractor");
    //
    //        final ParsedSql parsedSql = getParsedSql(sql);
    //        final StatementSetter statementSetterToUse = checkStatementSetter(parsedSql, statementSetter);
    //        final JdbcSettings jdbcSettingsToUse = checkJdbcSettings(jdbcSettings, parsedSql, _sqlMapper.getAttrs(sql));
    //        final boolean isFromStreamQuery = resultExtractor == RESULT_EXTRACTOR_FOR_STREAM_ONLY;
    //
    //        boolean noException = false;
    //
    //        T result = null;
    //
    //        DataSource ds = null;
    //        Connection localConn = null;
    //        PreparedStatement stmt = null;
    //        ResultSet rs = null;
    //
    //        try {
    //            ds = getDataSource(parsedSql.parameterizedSql(), parameters, jdbcSettingsToUse);
    //
    //            localConn = getConnection(inputConn, ds, jdbcSettingsToUse, SqlOperation.SELECT);
    //
    //            stmt = prepareStatement(ds, localConn, parsedSql, statementSetterToUse, jdbcSettingsToUse, false, false, parameters);
    //
    //            if (jdbcSettingsToUse == null || jdbcSettingsToUse.getFetchDirection() == -1) {
    //                stmt.setFetchDirection(ResultSet.FETCH_FORWARD);
    //            }
    //
    //            rs = JdbcUtil.executeQuery(stmt);
    //
    //            result = resultExtractor.apply(rs);
    //
    //            noException = true;
    //        } catch (SQLException e) {
    //            String msg = ExceptionUtil.getErrorMessage(e, true) + ". [SQL] " + parsedSql.sql();
    //            throw new UncheckedSQLException(msg, e);
    //        } finally {
    //            if (noException && result instanceof ResultSet) {
    //                if (isFromStreamQuery) {
    //                    // will be closed in stream.
    //                } else {
    //                    try {
    //                        close(rs, stmt);
    //                    } finally {
    //                        close(localConn, inputConn, ds);
    //                    }
    //
    //                    throw new UnsupportedOperationException("The return type of 'ResultSetExtractor' can't be 'ResultSet'.");
    //                }
    //            } else {
    //                try {
    //                    close(rs, stmt);
    //                } finally {
    //                    close(localConn, inputConn, ds);
    //                }
    //            }
    //        }
    //
    //        return result;
    //    }
    //
    //    /**
    //     * Execute one or more queries in one or more data sources specified by {@code jdbcSettings} and merge the results.
    //     * It's designed for partition.
    //     *
    //     * @param sqls
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final Dataset queryAll(final List<String> sqls, final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return queryAll(sqls, null, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Execute one or more queries in one or more data sources specified by {@code jdbcSettings} and merge the results.
    //     * It's designed for partition.
    //     *
    //     * @param sqls
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    public final Dataset queryAll(final List<String> sqls, final StatementSetter statementSetter, final JdbcSettings jdbcSettings, final Object... parameters) {
    //        if (sqls.size() == 1) {
    //            return query(sqls.get(0), statementSetter, jdbcSettings, parameters);
    //        }
    //
    //        if (jdbcSettings != null && jdbcSettings.isQueryInParallel()) {
    //            final List<Dataset> resultList = Stream.of(sqls).parallel(sqls.size()).map(sql -> query(sql, statementSetter, jdbcSettings, parameters)).toList();
    //
    //            return Beans.copyInto(resultList);
    //        } else {
    //            final List<Dataset> resultList = new ArrayList<>(sqls.size());
    //
    //            for (String sql : sqls) {
    //                resultList.add(query(sql, statementSetter, jdbcSettings, parameters));
    //            }
    //
    //            return Beans.copyInto(resultList);
    //        }
    //    }
    //
    //    /**
    //     *
    //     * Lazy execution, lazy fetching. No connection fetching/creating, no statement preparing or execution, no result fetching until {@code @TerminalOp} or {@code @TerminalOpTriggered} stream operation is called.
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    @LazyEvaluation
    //    public final <T> Stream<T> stream(final Class<? extends T> targetClass, final String sql, final Object... parameters) {
    //        return stream(targetClass, sql, StatementSetter.DEFAULT, parameters);
    //    }
    //
    //    /**
    //     * Lazy execution, lazy fetching. No connection fetching/creating, no statement preparing or execution, no result fetching until {@code @TerminalOp} or {@code @TerminalOpTriggered} stream operation is called.
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param statementSetter
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    @LazyEvaluation
    //    public final <T> Stream<T> stream(final Class<? extends T> targetClass, final String sql, final StatementSetter statementSetter, final Object... parameters) {
    //        return stream(targetClass, sql, statementSetter, null, parameters);
    //    }
    //
    //    /**
    //     * Lazy execution, lazy fetching. No connection fetching/creating, no statement preparing or execution, no result fetching until {@code @TerminalOp} or {@code @TerminalOpTriggered} stream operation is called.
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @LazyEvaluation
    //    public final <T> Stream<T> stream(final Class<? extends T> targetClass, final String sql, final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return stream(targetClass, sql, StatementSetter.DEFAULT, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Lazy execution, lazy fetching. No connection fetching/creating, no statement preparing or execution, no result fetching until {@code @TerminalOp} or {@code @TerminalOpTriggered} stream operation is called.
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    @LazyEvaluation
    //    public final <T> Stream<T> stream(final Class<? extends T> targetClass, final String sql, final StatementSetter statementSetter, final JdbcSettings jdbcSettings,
    //            final Object... parameters) {
    //        return stream(sql, statementSetter, Jdbc.BiRowMapper.to(targetClass), jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Lazy execution, lazy fetching. No connection fetching/creating, no statement preparing or execution, no result fetching until {@code @TerminalOp} or {@code @TerminalOpTriggered} stream operation is called.
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param rowMapper
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    @LazyEvaluation
    //    public final <T> Stream<T> stream(final String sql, final Jdbc.BiRowMapper<? extends T> rowMapper, final Object... parameters) {
    //        return stream(sql, StatementSetter.DEFAULT, rowMapper, parameters);
    //    }
    //
    //    /**
    //     * Lazy execution, lazy fetching. No connection fetching/creating, no statement preparing or execution, no result fetching until {@code @TerminalOp} or {@code @TerminalOpTriggered} stream operation is called.
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    @LazyEvaluation
    //    public final <T> Stream<T> stream(final String sql, final StatementSetter statementSetter, final Jdbc.BiRowMapper<? extends T> rowMapper,
    //            final Object... parameters) {
    //        return stream(sql, statementSetter, rowMapper, null, parameters);
    //    }
    //
    //    /**
    //     * Lazy execution, lazy fetching. No connection fetching/creating, no statement preparing or execution, no result fetching until {@code @TerminalOp} or {@code @TerminalOpTriggered} stream operation is called.
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    @LazyEvaluation
    //    public final <T> Stream<T> stream(final String sql, final Jdbc.BiRowMapper<? extends T> rowMapper, final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return stream(sql, StatementSetter.DEFAULT, rowMapper, jdbcSettings, parameters);
    //    }
    //
    //    /** The Constant RESULT_SET_EXTRACTOR. */
    //    private static final Jdbc.ResultExtractor<ResultSet> RESULT_EXTRACTOR_FOR_STREAM_ONLY = rs -> rs;
    //
    //    /**
    //     * Lazy execution, lazy fetching. No connection fetching/creating, no statement preparing or execution, no result fetching until {@code @TerminalOp} or {@code @TerminalOpTriggered} stream operation is called.
    //     *
    //     * @param <T>
    //     * @param sql
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    @LazyEvaluation
    //    public final <T> Stream<T> stream(final String sql, final StatementSetter statementSetter, final Jdbc.BiRowMapper<? extends T> rowMapper,
    //            final JdbcSettings jdbcSettings, final Object... parameters) {
    //        N.checkArgNotNull(rowMapper, "rowMapper");
    //
    //        final ObjIteratorEx<T> lazyIter = ObjIteratorEx.defer(new com.landawn.abacus.util.function.Supplier<ObjIteratorEx<T>>() {
    //            private ObjIteratorEx<T> internalIter = null;
    //
    //            @Override
    //            public ObjIteratorEx<T> get() {
    //                if (internalIter == null) {
    //                    final Connection inputConn = null;
    //
    //                    final JdbcSettings newJdbcSettings = jdbcSettings == null ? _jdbcSettings.copy() : jdbcSettings.copy();
    //
    //                    final boolean noTransactionForStream = newJdbcSettings.noTransactionForStream();
    //                    final ParsedSql parsedSql = ParsedSql.parse(sql);
    //                    final DataSource ds = getDataSource(parsedSql.parameterizedSql(), parameters, newJdbcSettings);
    //                    final Connection localConn = noTransactionForStream ? directGetConnectionFromPool(ds)
    //                            : getConnection(inputConn, ds, newJdbcSettings, SqlOperation.SELECT);
    //                    ResultSet resultSet = null;
    //
    //                    try {
    //                        resultSet = query(localConn, sql, statementSetter, RESULT_EXTRACTOR_FOR_STREAM_ONLY, newJdbcSettings, parameters);
    //                        final ResultSet rs = resultSet;
    //
    //                        internalIter = new ObjIteratorEx<>() {
    //                            private boolean hasNext = false;
    //                            private List<String> columnLabels = null;
    //
    //                            @Override
    //                            public boolean hasNext() {
    //                                if (!hasNext) {
    //                                    try {
    //                                        if (rs.next()) {
    //                                            hasNext = true;
    //                                        }
    //                                    } catch (SQLException e) {
    //                                        throw new UncheckedSQLException(e);
    //                                    }
    //                                }
    //
    //                                return hasNext;
    //                            }
    //
    //                            @Override
    //                            public T next() {
    //                                if (!hasNext()) {
    //                                    throw new NoSuchElementException(InternalUtil.ERROR_MSG_FOR_NO_SUCH_EX);
    //                                }
    //
    //                                try {
    //                                    if (columnLabels == null) {
    //                                        columnLabels = JdbcUtil.getColumnLabelList(rs);
    //                                    }
    //
    //                                    final T result = rowMapper.apply(rs, columnLabels);
    //                                    hasNext = false;
    //                                    return result;
    //                                } catch (SQLException e) {
    //                                    throw new UncheckedSQLException(e);
    //                                }
    //                            }
    //
    //                            @Override
    //                            public void advance(long n) {
    //                                N.checkArgNotNegative(n, "n");
    //
    //                                final long m = hasNext ? n - 1 : n;
    //                                hasNext = false;
    //
    //                                try {
    //                                    JdbcUtil.skip(rs, m);
    //                                } catch (SQLException e) {
    //                                    throw new UncheckedSQLException(e);
    //                                }
    //                            }
    //
    //                            @Override
    //                            public long count() {
    //                                long result = hasNext ? 1 : 0;
    //                                hasNext = false;
    //
    //                                try {
    //                                    while (rs.next()) {
    //                                        result++;
    //                                    }
    //                                } catch (SQLException e) {
    //                                    throw new UncheckedSQLException(e);
    //                                }
    //
    //                                return result;
    //                            }
    //
    //                            @Override
    //                            public void close() {
    //                                try {
    //                                    JdbcUtil.closeQuietly(rs, true, false);
    //                                } finally {
    //                                    if (noTransactionForStream) {
    //                                        SqlExecutor.this.close(localConn, ds);
    //                                    } else {
    //                                        SqlExecutor.this.close(localConn, inputConn, ds);
    //                                    }
    //                                }
    //                            }
    //                        };
    //                    } finally {
    //                        if (internalIter == null) {
    //                            try {
    //                                JdbcUtil.closeQuietly(resultSet, true, false);
    //                            } finally {
    //                                if (noTransactionForStream) {
    //                                    SqlExecutor.this.close(localConn, ds);
    //                                } else {
    //                                    SqlExecutor.this.close(localConn, inputConn, ds);
    //                                }
    //                            }
    //                        }
    //                    }
    //                }
    //
    //                return internalIter;
    //            }
    //        });
    //
    //        return Stream.of(lazyIter).onClose(lazyIter::close);
    //    }
    //
    //    private static Connection directGetConnectionFromPool(final DataSource ds) throws UncheckedSQLException {
    //        try {
    //            return ds.getConnection();
    //        } catch (SQLException e) {
    //            throw new UncheckedSQLException(e);
    //        }
    //    }
    //
    //    /**
    //     * Lazy execution, lazy fetching. No connection fetching/creating, no statement preparing or execution, no result fetching until {@code @TerminalOp} or {@code @TerminalOpTriggered} stream operation is called.
    //     *
    //     * <br />
    //     *
    //     * Execute one or more queries in one or more data sources specified by {@code jdbcSettings} and merge the results.
    //     * It's designed for partition.
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sqls
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    @LazyEvaluation
    //    public final <T> Stream<T> streamAll(final Class<? extends T> targetClass, final List<String> sqls, final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return streamAll(targetClass, sqls, null, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Lazy execution, lazy fetching. No connection fetching/creating, no statement preparing or execution, no result fetching until {@code @TerminalOp} or {@code @TerminalOpTriggered} stream operation is called.
    //     *
    //     * <br />
    //     *
    //     * Execute one or more queries in one or more data sources specified by {@code jdbcSettings} and merge the results.
    //     * It's designed for partition.
    //     *
    //     * @param <T>
    //     * @param targetClass
    //     * @param sqls
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    @LazyEvaluation
    //    public final <T> Stream<T> streamAll(final Class<? extends T> targetClass, final List<String> sqls, final StatementSetter statementSetter,
    //            final JdbcSettings jdbcSettings, final Object... parameters) {
    //        return streamAll(sqls, statementSetter, Jdbc.BiRowMapper.to(targetClass), jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Lazy execution, lazy fetching. No connection fetching/creating, no statement preparing or execution, no result fetching until {@code @TerminalOp} or {@code @TerminalOpTriggered} stream operation is called.
    //     *
    //     * <br />
    //     *
    //     * Execute one or more queries in one or more data sources specified by {@code jdbcSettings} and merge the results.
    //     * It's designed for partition.
    //     *
    //     * @param <T>
    //     * @param sqls
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    @LazyEvaluation
    //    public final <T> Stream<T> streamAll(final List<String> sqls, final Jdbc.BiRowMapper<? extends T> rowMapper, final JdbcSettings jdbcSettings,
    //            final Object... parameters) {
    //        return streamAll(sqls, null, rowMapper, jdbcSettings, parameters);
    //    }
    //
    //    /**
    //     * Lazy execution, lazy fetching. No connection fetching/creating, no statement preparing or execution, no result fetching until {@code @TerminalOp} or {@code @TerminalOpTriggered} stream operation is called.
    //     *
    //     * <br />
    //     *
    //     * Execute one or more queries in one or more data sources specified by {@code jdbcSettings} and merge the results.
    //     * It's designed for partition.
    //     *
    //     * @param <T>
    //     * @param sqls
    //     * @param statementSetter
    //     * @param rowMapper
    //     * @param jdbcSettings
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @return
    //     */
    //    @SafeVarargs
    //    @LazyEvaluation
    //    public final <T> Stream<T> streamAll(final List<String> sqls, final StatementSetter statementSetter, final Jdbc.BiRowMapper<? extends T> rowMapper,
    //            final JdbcSettings jdbcSettings, final Object... parameters) {
    //        N.checkArgNotEmpty(sqls, "sqls");
    //        N.checkArgNotNull(rowMapper, "rowMapper");
    //
    //        if (sqls.size() == 1) {
    //            return stream(sqls.get(0), statementSetter, rowMapper, jdbcSettings, parameters);
    //        }
    //
    //        final boolean isQueryInParallel = jdbcSettings != null && jdbcSettings.isQueryInParallel();
    //
    //        return Stream.of(sqls)
    //                .__(s -> isQueryInParallel ? s.parallel(sqls.size()) : s)
    //                .flatMap(sql -> stream(sql, statementSetter, rowMapper, jdbcSettings, parameters));
    //    }
    //
    //    /**
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    public final boolean execute(final String sql, final Object... parameters) throws UncheckedSQLException {
    //        return execute(null, sql, parameters);
    //    }
    //
    //    /**
    //     * Execute the sql with the specified parameters.
    //     *
    //     * @param conn
    //     * @param sql
    //     * @param parameters it can be {@code Object[]/List} for (named) parameterized query, or {@code Map<String, Object>/Entity} for named parameterized query.
    //     * DO NOT use primitive array {@code boolean[]/char[]/byte[]/short[]/int[]/long[]/float[]/double[]} for passing multiple parameters.
    //     * @throws UncheckedSQLException the unchecked SQL exception
    //     */
    //    @SafeVarargs
    //    public final boolean execute(final Connection conn, final String sql, final Object... parameters) throws UncheckedSQLException {
    //        final ParsedSql parsedSql = getParsedSql(sql);
    //        final StatementSetter statementSetter = checkStatementSetter(parsedSql, null);
    //        final JdbcSettings jdbcSettings = checkJdbcSettings(null, parsedSql, _sqlMapper.getAttrs(sql));
    //
    //        final SqlOperation sqlOperation = JdbcUtil.getSqlOperation(parsedSql.parameterizedSql());
    //        DataSource ds = null;
    //        Connection localConn = null;
    //        PreparedStatement stmt = null;
    //
    //        try {
    //            ds = getDataSource(parsedSql.parameterizedSql(), parameters, jdbcSettings);
    //
    //            localConn = getConnection(conn, ds, jdbcSettings, sqlOperation);
    //
    //            stmt = prepareStatement(ds, localConn, parsedSql, statementSetter, jdbcSettings, false, false, parameters);
    //
    //            return JdbcUtil.execute(stmt);
    //        } catch (SQLException e) {
    //            String msg = ExceptionUtil.getErrorMessage(e, true) + ". [SQL] " + parsedSql.sql();
    //            throw new UncheckedSQLException(msg, e);
    //        } finally {
    //            close(stmt);
    //            close(localConn, conn, ds);
    //        }
    //    }
    //
    //    /**
    //     * Refer to {@code beginTransaction(IsolationLevel, boolean, JdbcSettings)}.
    //     *
    //     * @return
    //     * @see #beginTransaction(IsolationLevel, boolean, JdbcSettings)
    //     */
    //    public SqlTransaction beginTransaction() {
    //        return beginTransaction(IsolationLevel.DEFAULT);
    //    }
    //
    //    /**
    //     *
    //     * Refer to {@code beginTransaction(IsolationLevel, boolean, JdbcSettings)}.
    //     *
    //     * @param isolationLevel
    //     * @return
    //     * @see #beginTransaction(IsolationLevel, boolean, JdbcSettings)
    //     */
    //    public SqlTransaction beginTransaction(final IsolationLevel isolationLevel) {
    //        return beginTransaction(isolationLevel, false);
    //    }
    //
    //    /**
    //     *
    //     * Refer to {@code beginTransaction(IsolationLevel, boolean, JdbcSettings)}.
    //     *
    //     * @param forUpdateOnly
    //     * @return
    //     * @see #beginTransaction(IsolationLevel, boolean, JdbcSettings)
    //     */
    //    public SqlTransaction beginTransaction(final boolean forUpdateOnly) {
    //        return beginTransaction(IsolationLevel.DEFAULT, forUpdateOnly);
    //    }
    //
    //    /**
    //     *
    //     * Refer to {@code beginTransaction(IsolationLevel, boolean, JdbcSettings)}.
    //     *
    //     * @param isolationLevel
    //     * @param forUpdateOnly
    //     * @return
    //     * @see #beginTransaction(IsolationLevel, boolean, JdbcSettings)
    //     */
    //    public SqlTransaction beginTransaction(IsolationLevel isolationLevel, boolean forUpdateOnly) {
    //        return beginTransaction(isolationLevel, forUpdateOnly, null);
    //    }
    //
    //    /**
    //     * If this method is called where a transaction is started by {@code JdbcUtil.beginTransaction} or in {@code Spring} with the same {@code DataSource} in the same thread,
    //     * the {@code Connection} started the Transaction will be used here.
    //     * That's to say the transaction started by {@code JdbcUtil.beginTransaction} or in {@code Spring} will have the final control on commit/roll back over the {@code Connection}.
    //     * <br />
    //     * Otherwise a {@code Connection} directly from the specified {@code DataSource}(Connection pool) will be borrowed and used.
    //     * <br />
    //     * Transactions started by {@code SqlExecutor.beginTransaction} won't be shared by {@code JdbcUtil.beginTransaction} or Spring.
    //     *
    //     * <br />
    //     * <br />
    //     *
    //     * The connection opened in the transaction will be automatically closed after the transaction is committed or rolled back.
    //     * DON'T close it again by calling the close method.
    //     *
    //     * Transaction can be started:
    //     *
    //     * <pre>
    //     * <code>
    //     *   final SqlTransaction tran = JdbcUtil.beginTransaction(IsolationLevel.READ_COMMITTED);
    //     *   try {
    //     *       // sqlExecutor.insert(...);
    //     *       // sqlExecutor.update(...);
    //     *       // sqlExecutor.query(...);
    //     *
    //     *       tran.commit();
    //     *   } finally {
    //     *       // The connection will be automatically closed after the transaction is committed or rolled back.
    //     *       tran.rollbackIfNotCommitted();
    //     *   }
    //     * </code>
    //     * </pre>
    //     *
    //     * @param isolationLevel
    //     * @param forUpdateOnly
    //     * @param jdbcSettings
    //     * @return
    //     */
    //    public SqlTransaction beginTransaction(final IsolationLevel isolationLevel, final boolean forUpdateOnly,
    //            @SuppressWarnings("unused") final JdbcSettings jdbcSettings) {
    //        N.checkArgNotNull(isolationLevel, "isolationLevel");
    //
    //        //    final DataSource ds = jdbcSettings != null && jdbcSettings.getQueryWithDataSource() != null
    //        //            ? getDataSource(Strings.EMPTY, N.EMPTY_OBJECT_ARRAY, jdbcSettings)
    //        //            : _ds;
    //
    //        //    final DataSource ds = _ds;
    //        //
    //        //    SqlTransaction tran = SqlTransaction.getTransaction(ds, CreatedBy.JDBC_UTIL);
    //        //
    //        //    if (tran == null) {
    //        //        Connection conn = null;
    //        //        boolean noException = false;
    //        //
    //        //        try {
    //        //            conn = getConnection(ds);
    //        //            tran = new SqlTransaction(ds, conn, isolationLevel == IsolationLevel.DEFAULT ? _defaultIsolationLevel : isolationLevel, CreatedBy.JDBC_UTIL,
    //        //                    true);
    //        //            tran.incrementAndGetRef(isolationLevel, forUpdateOnly);
    //        //
    //        //            noException = true;
    //        //        } catch (SQLException e) {
    //        //            throw new UncheckedSQLException(e);
    //        //        } finally {
    //        //            if (noException == false) {
    //        //                close(conn, ds);
    //        //            }
    //        //        }
    //        //
    //        //        logger.info("Create a new SqlTransaction(id={})", tran.id());
    //        //        SqlTransaction.putTransaction(tran);
    //        //    } else {
    //        //        logger.info("Reusing the existing SqlTransaction(id={})", tran.id());
    //        //        tran.incrementAndGetRef(isolationLevel, forUpdateOnly);
    //        //    }
    //        //
    //        //    return tran;
    //
    //        return JdbcUtil.beginTransaction(_ds, isolationLevel, forUpdateOnly);
    //    }
    //
    //    /**
    //     * Does table exist.
    //     *
    //     * @param tableName
    //     * @return true, if successful
    //     */
    //    public boolean doesTableExist(final String tableName) {
    //        N.checkArgNotEmpty(tableName, "tableName");
    //
    //        Connection conn = getConnection();
    //
    //        try {
    //            return JdbcUtil.doesTableExist(conn, tableName);
    //        } finally {
    //            closeConnection(conn);
    //        }
    //    }
    //
    //    /**
    //     * Returns {@code true} if succeed to create table, otherwise {@code false} is returned.
    //     *
    //     * @param tableName
    //     * @param schema
    //     * @return true, if successful
    //     */
    //    public boolean createTableIfNotExists(final String tableName, final String schema) {
    //        N.checkArgNotEmpty(tableName, "tableName");
    //
    //        Connection conn = getConnection();
    //
    //        try {
    //            return JdbcUtil.createTableIfNotExists(conn, tableName, schema);
    //        } finally {
    //            closeConnection(conn);
    //        }
    //    }
    //
    //    /**
    //     * Returns {@code true} if succeed to drop table, otherwise {@code false} is returned.
    //     *
    //     * @param tableName
    //     * @return true, if successful
    //     */
    //    public boolean dropTableIfExists(final String tableName) {
    //        N.checkArgNotEmpty(tableName, "tableName");
    //
    //        Connection conn = getConnection();
    //
    //        try {
    //            return JdbcUtil.dropTableIfExists(conn, tableName);
    //        } finally {
    //            closeConnection(conn);
    //        }
    //    }
    //
    //    /**
    //     * Gets the column name list.
    //     *
    //     * @param tableName
    //     * @return
    //     */
    //    public ImmutableList<String> getColumnNameList(final String tableName) {
    //        N.checkArgNotEmpty(tableName, "tableName");
    //
    //        ImmutableList<String> columnNameList = _tableColumnNamePool.get(tableName);
    //
    //        if (columnNameList == null) {
    //            Connection conn = getConnection();
    //
    //            try {
    //                columnNameList = ImmutableList.wrap(JdbcUtil.getColumnNameList(conn, tableName));
    //                _tableColumnNamePool.put(tableName, columnNameList);
    //            } catch (SQLException e) {
    //                throw new UncheckedSQLException(e);
    //            } finally {
    //                closeConnection(conn);
    //            }
    //        }
    //
    //        return columnNameList;
    //    }
    //
    //    /**
    //     * Gets the connection.
    //     *
    //     * @return
    //     */
    //    public Connection getConnection() {
    //        return getConnection(_ds);
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     */
    //    public void closeConnection(final Connection conn) {
    //        close(conn, _ds);
    //    }
    //
    //    /**
    //     * Gets the data source.
    //     *
    //     * @param sql
    //     * @param parameters
    //     * @param jdbcSettings
    //     * @return
    //     */
    //    @SuppressWarnings("unused")
    //    protected DataSource getDataSource(final String sql, final Object[] parameters, final JdbcSettings jdbcSettings) {
    //        return _ds;
    //    }
    //
    //    /**
    //     * Gets the data source.
    //     *
    //     * @param sql
    //     * @param parametersList
    //     * @param jdbcSettings
    //     * @return
    //     */
    //    @SuppressWarnings("unused")
    //    protected DataSource getDataSource(final String sql, final List<?> parametersList, final JdbcSettings jdbcSettings) {
    //        return _ds;
    //    }
    //
    //    /**
    //     * Gets the connection.
    //     *
    //     * @param inputConn
    //     * @param ds
    //     * @param jdbcSettings
    //     * @param op
    //     * @return
    //     */
    //    @SuppressWarnings("unused")
    //    protected Connection getConnection(final Connection inputConn, final DataSource ds, final JdbcSettings jdbcSettings, final SqlOperation op) {
    //        if (inputConn != null) {
    //            return inputConn;
    //        }
    //
    //        final SqlTransaction tran = SqlTransaction.getTransaction(ds, CreatedBy.JDBC_UTIL);
    //
    //        if (tran == null || (tran.isForUpdateOnly() && op == SqlOperation.SELECT)) {
    //            return getConnection(ds);
    //        }
    //
    //        return tran.connection();
    //    }
    //
    //    /**
    //     * Gets the connection.
    //     *
    //     * @param ds
    //     * @return
    //     */
    //    @SuppressWarnings("static-method")
    //    protected Connection getConnection(final DataSource ds) {
    //        return JdbcUtil.getConnection(ds);
    //    }
    //
    //    /**
    //     *
    //     * @param ds
    //     * @param localConn
    //     * @param parsedSql
    //     * @param statementSetter
    //     * @param jdbcSettings
    //     * @param autoGeneratedKeys
    //     * @param isBatch
    //     * @param parameters
    //     * @return
    //     * @throws SQLException the SQL exception
    //     */
    //    @SuppressWarnings({ "unused", "resource", "deprecation" })
    //    protected PreparedStatement prepareStatement(final DataSource ds, final Connection localConn, final ParsedSql parsedSql,
    //            final StatementSetter statementSetter, final JdbcSettings jdbcSettings, final boolean autoGeneratedKeys, final boolean isBatch,
    //            final Object... parameters) throws SQLException {
    //        final String sql = parsedSql.parameterizedSql();
    //
    //        PreparedStatement stmt = null;
    //
    //        if (jdbcSettings == null || jdbcSettings.isLogSQL() == JdbcUtil.isSqlLogEnabled()) {
    //            stmt = prepareStatement(localConn, sql, autoGeneratedKeys, jdbcSettings);
    //        } else {
    //            final SqlLogConfig sqlLogConfig = JdbcUtil.isSQLLogEnabled_TL.get();
    //            final boolean prevSqlLogEnabled = sqlLogConfig.isEnabled;
    //            final int prevMaxSqlLogLength = sqlLogConfig.maxSqlLogLength;
    //
    //            JdbcUtil.enableSqlLog();
    //
    //            try {
    //                stmt = prepareStatement(localConn, sql, autoGeneratedKeys, jdbcSettings);
    //            } finally {
    //                JdbcUtil.enableSqlLog(prevSqlLogEnabled, prevMaxSqlLogLength);
    //            }
    //        }
    //
    //        setParameters(parsedSql, stmt, statementSetter, isBatch, parameters);
    //
    //        return stmt;
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     * @param sql
    //     * @param autoGeneratedKeys
    //     * @param jdbcSettings
    //     * @return
    //     * @throws SQLException the SQL exception
    //     */
    //    @SuppressWarnings({ "static-method", "resource" })
    //    protected PreparedStatement prepareStatement(final Connection conn, String sql, final boolean autoGeneratedKeys, final JdbcSettings jdbcSettings)
    //            throws SQLException {
    //        PreparedStatement stmt = null;
    //
    //        if (jdbcSettings == null) {
    //            stmt = JdbcUtil.prepareStatement(conn, sql, autoGeneratedKeys);
    //        } else {
    //            if (N.notEmpty(jdbcSettings.getReturnedColumnIndexes())) {
    //                //    if (jdbcSettings.getReturnedColumnIndexes().length != 1) {
    //                //        throw new IllegalArgumentException("only 1 generated key is supported At present");
    //                //    }
    //
    //                stmt = JdbcUtil.prepareStatement(conn, sql, jdbcSettings.getReturnedColumnIndexes());
    //            } else if (N.notEmpty(jdbcSettings.getReturnedColumnNames())) {
    //                //    if (jdbcSettings.getReturnedColumnNames().length != 1) {
    //                //        throw new IllegalArgumentException("only 1 generated key is supported At present");
    //                //    }
    //
    //                stmt = JdbcUtil.prepareStatement(conn, sql, jdbcSettings.getReturnedColumnNames());
    //            } else if (jdbcSettings.isAutoGeneratedKeys() || autoGeneratedKeys) {
    //                stmt = JdbcUtil.prepareStatement(conn, sql, jdbcSettings.isAutoGeneratedKeys() || autoGeneratedKeys);
    //            } else if ((jdbcSettings.getResultSetType() != -1) || (jdbcSettings.getResultSetConcurrency() != -1)
    //                    || (jdbcSettings.getResultSetHoldability() != -1)) {
    //                int resultSetType = (jdbcSettings.getResultSetType() == -1) ? JdbcSettings.DEFAULT_RESULT_SET_TYPE : jdbcSettings.getResultSetType();
    //
    //                int resultSetConcurrency = (jdbcSettings.getResultSetConcurrency() == -1) ? JdbcSettings.DEFAULT_RESULT_SET_CONCURRENCY
    //                        : jdbcSettings.getResultSetConcurrency();
    //
    //                if (jdbcSettings.getResultSetHoldability() != -1) {
    //                    stmt = JdbcUtil.prepareStatement(conn, sql, resultSetType, resultSetConcurrency, jdbcSettings.getResultSetHoldability());
    //                } else {
    //                    stmt = JdbcUtil.prepareStatement(conn, sql, resultSetType, resultSetConcurrency);
    //                }
    //            } else {
    //                stmt = JdbcUtil.prepareStatement(conn, sql);
    //            }
    //
    //            if (jdbcSettings.getFetchSize() != -1) {
    //                stmt.setFetchSize(jdbcSettings.getFetchSize());
    //            }
    //
    //            if (jdbcSettings.getMaxRows() != -1) {
    //                stmt.setMaxRows(jdbcSettings.getMaxRows());
    //            }
    //
    //            if (jdbcSettings.getMaxFieldSize() != -1) {
    //                stmt.setMaxFieldSize(jdbcSettings.getMaxFieldSize());
    //            }
    //
    //            if (jdbcSettings.getFetchDirection() != -1) {
    //                stmt.setFetchDirection(jdbcSettings.getFetchDirection());
    //            }
    //
    //            if (jdbcSettings.getQueryTimeout() != -1) {
    //                stmt.setQueryTimeout(jdbcSettings.getQueryTimeout());
    //            }
    //        }
    //
    //        return stmt;
    //    }
    //
    //    //    protected CallableStatement prepareCallableStatement(final DataSource ds, final Connection localConn, final ParsedSql parsedSql,
    //    //            final StatementSetter statementSetter, final JdbcSettings jdbcSettings, final boolean autoGeneratedKeys, final boolean isBatch,
    //    //            final Object... parameters) throws SQLException {
    //    //        String sql = parsedSql.getPureSQL();
    //    //
    //    //        if (isBatch) {
    //    //            sql = ds.getSliceSelector().select(null, sql, (List<?>) parameters[0], null);
    //    //        } else {
    //    //            sql = ds.getSliceSelector().select(null, sql, parameters, null);
    //    //        }
    //    //
    //    //        logSQL(sql, jdbcSettings, parameters);
    //    //
    //    //        final CallableStatement stmt = prepareCallableStatement(localConn, sql, jdbcSettings);
    //    //
    //    //        setParameters(parsedSql, stmt, statementSetter, isBatch, parameters);
    //    //
    //    //        return stmt;
    //    //    }
    //    //
    //    //    protected CallableStatement prepareCallableStatement(final Connection conn, String sql, final JdbcSettings jdbcSettings) throws SQLException {
    //    //        CallableStatement stmt = null;
    //    //
    //    //        if (jdbcSettings == null) {
    //    //            stmt = conn.prepareCall(sql);
    //    //        } else {
    //    //            if ((jdbcSettings.getResultSetType() != -1) || (jdbcSettings.getResultSetConcurrency() != -1) || (jdbcSettings.getResultSetHoldability() != -1)) {
    //    //                int resultSetType = (jdbcSettings.getResultSetType() == -1) ? JdbcSettings.DEFAULT_RESULT_SET_TYPE : jdbcSettings.getResultSetType();
    //    //
    //    //                int resultSetConcurrency = (jdbcSettings.getResultSetConcurrency() == -1) ? JdbcSettings.DEFAULT_RESULT_SET_CONCURRENCY
    //    //                        : jdbcSettings.getResultSetConcurrency();
    //    //
    //    //                if (jdbcSettings.getResultSetHoldability() != -1) {
    //    //                    stmt = conn.prepareCall(sql, resultSetType, resultSetConcurrency, jdbcSettings.getResultSetHoldability());
    //    //                } else {
    //    //                    stmt = conn.prepareCall(sql, resultSetType, resultSetConcurrency);
    //    //                }
    //    //            } else {
    //    //                stmt = conn.prepareCall(sql);
    //    //            }
    //    //
    //    //            if (jdbcSettings.getFetchSize() != -1) {
    //    //                stmt.setFetchSize(jdbcSettings.getFetchSize());
    //    //            }
    //    //
    //    //            if (jdbcSettings.getMaxRows() != -1) {
    //    //                stmt.setMaxRows(jdbcSettings.getMaxRows());
    //    //            }
    //    //
    //    //            if (jdbcSettings.getMaxFieldSize() != -1) {
    //    //                stmt.setMaxFieldSize(jdbcSettings.getMaxFieldSize());
    //    //            }
    //    //
    //    //            if (jdbcSettings.getFetchDirection() != -1) {
    //    //                stmt.setFetchDirection(jdbcSettings.getFetchDirection());
    //    //            }
    //    //
    //    //            if (jdbcSettings.getQueryTimeout() != -1) {
    //    //                stmt.setQueryTimeout(jdbcSettings.getQueryTimeout());
    //    //            }
    //    //        }
    //    //        return stmt;
    //    //    }
    //
    //    /**
    //     * Sets the parameters.
    //     *
    //     * @param parsedSql
    //     * @param stmt
    //     * @param statementSetter
    //     * @param isBatch
    //     * @param parameters
    //     * @throws SQLException the SQL exception
    //     */
    //    @SuppressWarnings("static-method")
    //    protected void setParameters(final ParsedSql parsedSql, final PreparedStatement stmt, final StatementSetter statementSetter, final boolean isBatch,
    //            final Object... parameters) throws SQLException {
    //        if (isBatch || (N.isEmpty(parameters) && statementSetter == StatementSetter.DEFAULT)) {
    //            // ignore
    //        } else {
    //            statementSetter.accept(parsedSql, stmt, parameters);
    //        }
    //    }
    //
    //    /**
    //     *
    //     * @param rs
    //     */
    //    @SuppressWarnings("static-method")
    //    protected void close(final ResultSet rs) {
    //        JdbcUtil.closeQuietly(rs);
    //    }
    //
    //    /**
    //     *
    //     * @param stmt
    //     */
    //    @SuppressWarnings("static-method")
    //    protected void close(final PreparedStatement stmt) {
    //        JdbcUtil.closeQuietly(stmt);
    //    }
    //
    //    /**
    //     *
    //     * @param rs
    //     * @param stmt
    //     */
    //    @SuppressWarnings("static-method")
    //    protected void close(final ResultSet rs, final PreparedStatement stmt) {
    //        JdbcUtil.closeQuietly(rs, stmt);
    //    }
    //
    //    /**
    //     *
    //     * @param localConn
    //     * @param inputConn
    //     * @param ds
    //     */
    //    protected void close(final Connection localConn, final Connection inputConn, final DataSource ds) {
    //        if (inputConn == null) {
    //            final SqlTransaction tran = SqlTransaction.getTransaction(ds, CreatedBy.JDBC_UTIL);
    //
    //            if (tran != null && tran.connection() == localConn) {
    //                // ignore.
    //            } else {
    //                close(localConn, ds);
    //            }
    //        }
    //    }
    //
    //    /**
    //     *
    //     * @param conn
    //     * @param ds
    //     */
    //    @SuppressWarnings("static-method")
    //    protected void close(final Connection conn, final DataSource ds) {
    //        JdbcUtil.releaseConnection(conn, ds);
    //    }
    //
    //    //    /**
    //    //     * Close the underline data source.
    //    //     */
    //    //    public void close() {
    //    //        // Nothing to close.
    //    //    }
    //
    //    /**
    //     * Gets the batch size.
    //     *
    //     * @param jdbcSettings
    //     * @return
    //     */
    //    @SuppressWarnings("static-method")
    //    protected int getBatchSize(final JdbcSettings jdbcSettings) {
    //        return ((jdbcSettings == null) || (jdbcSettings.getBatchSize() < 0)) ? JdbcSettings.DEFAULT_BATCH_SIZE : jdbcSettings.getBatchSize();
    //    }
    //
    //    /**
    //     * Check statement setter.
    //     *
    //     * @param parsedSql
    //     * @param statementSetter
    //     * @return
    //     */
    //    @SuppressWarnings({ "static-method", "unused" })
    //    protected StatementSetter checkStatementSetter(final ParsedSql parsedSql, StatementSetter statementSetter) {
    //        if (statementSetter == null) {
    //            statementSetter = StatementSetter.DEFAULT;
    //        }
    //
    //        return statementSetter;
    //    }
    //
    //    /**
    //     * Check jdbc settings.
    //     *
    //     * @param jdbcSettings
    //     * @param parsedSql
    //     * @param attrs
    //     * @return
    //     */
    //    protected JdbcSettings checkJdbcSettings(final JdbcSettings jdbcSettings, final ParsedSql parsedSql, final Map<String, String> attrs) {
    //        JdbcSettings newJdbcSettings = null;
    //
    //        if (jdbcSettings == null) {
    //            newJdbcSettings = setJdbcSettingsForParsedSql(_jdbcSettings, parsedSql, attrs);
    //        } else {
    //            newJdbcSettings = setJdbcSettingsForParsedSql(jdbcSettings, parsedSql, attrs);
    //        }
    //
    //        return newJdbcSettings;
    //    }
    //
    //    /**
    //     * Sets the jdbc settings for named SQL.
    //     *
    //     * @param jdbcSettings
    //     * @param parsedSql
    //     * @param attrs
    //     * @return
    //     */
    //    @SuppressWarnings("static-method")
    //    protected JdbcSettings setJdbcSettingsForParsedSql(JdbcSettings jdbcSettings, final ParsedSql parsedSql, final Map<String, String> attrs) {
    //        if ((parsedSql == null) || N.isEmpty(attrs)) {
    //            return jdbcSettings;
    //        } else {
    //            jdbcSettings = jdbcSettings.copy();
    //
    //            String attr = attrs.get(SqlMapper.BATCH_SIZE);
    //            if (attr != null) {
    //                jdbcSettings.setBatchSize(Numbers.toInt(attr));
    //            }
    //
    //            attr = attrs.get(SqlMapper.FETCH_SIZE);
    //            if (attr != null) {
    //                jdbcSettings.setFetchSize(Numbers.toInt(attr));
    //            }
    //
    //            attr = attrs.get(SqlMapper.RESULT_SET_TYPE);
    //            if (attr != null) {
    //                Integer resultSetType = SqlMapper.RESULT_SET_TYPE_MAP.get(attr);
    //
    //                if (resultSetType == null) {
    //                    throw new IllegalArgumentException("Result set type: '" + attr + "' is not supported");
    //                }
    //
    //                jdbcSettings.setResultSetType(resultSetType);
    //            }
    //
    //            attr = attrs.get(SqlMapper.TIMEOUT);
    //            if (attr != null) {
    //                jdbcSettings.setQueryTimeout(Numbers.toInt(attr));
    //            }
    //
    //            return jdbcSettings;
    //        }
    //    }
    //
    //    /**
    //     * Gets the named SQL.
    //     *
    //     * @param sql
    //     * @return
    //     */
    //    protected ParsedSql getParsedSql(final String sql) {
    //        N.checkArgNotNull(sql, "sql");
    //
    //        ParsedSql parsedSql = null;
    //
    //        if (_sqlMapper != null) {
    //            parsedSql = _sqlMapper.get(sql);
    //        }
    //
    //        if (parsedSql == null) {
    //            parsedSql = ParsedSql.parse(sql);
    //        }
    //
    //        return parsedSql;
    //    }
    //
    //    /**
    //     * Gets the column label list.
    //     *
    //     * @param sql should be prepared sql because it will be cached.
    //     * @param rs
    //     * @return
    //     * @throws SQLException the SQL exception
    //     */
    //    protected static ImmutableList<String> getColumnLabelList(final String sql, final ResultSet rs) throws SQLException {
    //        ImmutableList<String> labelList = N.notEmpty(sql) ? _sqlColumnLabelPool.get(sql) : null;
    //
    //        if (labelList == null) {
    //            labelList = ImmutableList.wrap(JdbcUtil.getColumnLabelList(rs));
    //
    //            if (N.notEmpty(sql) && sql.length() <= CACHED_SQL_LENGTH) {
    //                if (_sqlColumnLabelPool.size() >= SQL_CACHE_SIZE) {
    //                    final List<String> tmp = new ArrayList<>(_sqlColumnLabelPool.keySet());
    //                    Maps.removeKeys(_sqlColumnLabelPool, tmp.subList(0, (int) (tmp.size() * 0.25)));
    //                }
    //
    //                _sqlColumnLabelPool.put(sql, labelList);
    //            }
    //        }
    //
    //        return labelList;
    //    }
    //
    //    /**
    //     * Refer to http://landawn.com/introduction-to-jdbc.html about how to set parameters in <code>java.sql.PreparedStatement</code>
    //     *
    //     *
    //     */
    //    public interface StatementSetter extends Throwables.TriConsumer<ParsedSql, PreparedStatement, Object[], SQLException> {
    //
    //        StatementSetter DEFAULT = JdbcUtil::setParameters;
    //
    //        /**
    //         * Sets the parameters.
    //         *
    //         * @param parsedSql
    //         * @param stmt
    //         * @param parameters
    //         * @throws SQLException the SQL exception
    //         */
    //        @Override
    //        void accept(final ParsedSql parsedSql, final PreparedStatement stmt, final Object[] parameters) throws SQLException;
    //
    //        static StatementSetter create(Throwables.Consumer<PreparedStatement, SQLException> stmtSetter) {
    //            return (parsedSql, stmt, parameters) -> stmtSetter.accept(stmt);
    //        }
    //
    //        static StatementSetter create(Throwables.BiConsumer<NamedQuery, Object[], SQLException> stmtSetter) {
    //            return (parsedSql, stmt, parameters) -> stmtSetter.accept(new NamedQuery(stmt, parsedSql), parameters);
    //        }
    //    }
}
