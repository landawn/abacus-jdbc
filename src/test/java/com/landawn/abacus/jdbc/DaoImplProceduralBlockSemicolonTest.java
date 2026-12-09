package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.JdbcUtil.DaoCreationOptions;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.NonDBOperation;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlScript;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.SqlMapper;

/**
 * The trailing semicolon of a procedural block ({@code BEGIN ... END;}, {@code DECLARE ... END label;}) is part of the
 * block and kept, for inline and SqlMapper SQL alike: Oracle rejects an anonymous block sent without it (PLS-00103).
 * 4.10.0 stripped it from inline SQL, and SqlMapper SQL lost it in {@link ParsedSql#parameterizedSql()}, which strips
 * every trailing semicolon. Any other inline SQL still loses at most one trailing semicolon.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DaoImplProceduralBlockSemicolonTest extends TestBase {

    private final JdbcDataSource h2 = new JdbcDataSource();
    private final List<String> preparedSqls = new CopyOnWriteArrayList<>();
    private Connection keeper;
    private DataSource capturing;
    private BiFunction<Annotation, SqlMapper, DaoImpl.QueryInfo> resolver;

    @BeforeAll
    @SuppressWarnings({ "rawtypes", "unchecked" })
    void setUp() throws Exception {
        h2.setURL("jdbc:h2:mem:block_semicolon_" + UUID.randomUUID());
        keeper = h2.getConnection();

        try (Statement st = keeper.createStatement()) {
            st.execute("CREATE TABLE block_row (id BIGINT PRIMARY KEY, a INT)");
        }

        capturing = capturingDataSource();

        final Field field = DaoImpl.class.getDeclaredField("sqlAnnoMap");
        field.setAccessible(true);
        resolver = (BiFunction) ((Map) field.get(null)).get(Query.class);
    }

    @AfterAll
    void tearDown() throws SQLException {
        keeper.close();
    }

    @BeforeEach
    void clear() {
        preparedSqls.clear();
    }

    @Test
    void inlineBlockKeepsItsSemicolon() throws Exception {
        assertSql("BEGIN block_proc(?); END;", "BEGIN block_proc(?); END;", "block");
        assertSql("BEGIN block_proc(?); END my_block;", "BEGIN block_proc(?); END my_block;", "labeledBlock");
        assertSql("DECLARE x NUMBER; BEGIN x := 1; END \"My Block\";", "DECLARE x NUMBER; BEGIN x := 1; END \"My Block\";", "quotedLabelBlock");
        // Leading comments are skipped, keywords match in any case, and whitespace before the semicolon is kept.
        assertSql("/* c */ -- line\n declare x number; begin x := 1; end ;", "/* c */ -- line\n declare x number; begin x := 1; end ;", "commentedBlock");
        // A doubled semicolon after a block still loses exactly one.
        assertSql("BEGIN block_proc(1); END;", "BEGIN block_proc(1); END;", "doubledBlock");
    }

    @Test
    void otherSqlLosesExactlyOneSemicolon() throws Exception {
        assertSql("UPDATE block_row SET a = :a", "UPDATE block_row SET a = :a", "plainUpdate");
        assertSql("SELECT 1;", "SELECT 1;", "doubled");
        assertSql("BEGIN", "BEGIN", "postgresBegin");
        assertSql("BEGIN TRANSACTION", "BEGIN TRANSACTION", "postgresBeginTransaction");
        assertSql("SELECT CASE WHEN a = 1 THEN 1 END FROM block_row", "SELECT CASE WHEN a = 1 THEN 1 END FROM block_row", "caseEnd");
        assertSql("SELECT CASE WHEN a = 1 THEN 1 END", "SELECT CASE WHEN a = 1 THEN 1 END", "caseEndLast");
        assertSql("DECLARE @x INT; SELECT @x", "DECLARE @x INT; SELECT @x", "transactSqlDeclare");
        // END in a trailing comment or string is no END keyword.
        assertSql("BEGIN; SELECT 1 -- END", "BEGIN; SELECT 1 -- END", "endInComment");
    }

    // An Oracle block may be labelled ("<<outer>> BEGIN ... END outer;"). In 4.10.0 the leading "<<" hid the block, so its
    // semicolon was stripped (PLS-00103).
    @Test
    void labelledBlockKeepsItsSemicolon() throws Exception {
        assertSql("<<outer>> BEGIN block_proc(?); END outer;", "<<outer>> BEGIN block_proc(?); END outer;", "labelledBlock");
        assertSql("<< outer >> DECLARE x NUMBER; BEGIN x := 1; END;", "<< outer >> DECLARE x NUMBER; BEGIN x := 1; END;", "spacedLabelledDeclare");
        assertSql("/* c */ <<a>> <<\"B\">> begin null; end \"B\";", "/* c */ <<a>> <<\"B\">> begin null; end \"B\";", "twoLabelsBlock");

        final BlockDao dao = JdbcUtil.createDao(BlockDao.class, capturing);
        assertEquals("<<outer>> BEGIN block_proc(?); END outer;", prepared(() -> dao.labelledBlock(1)));
    }

    // Only "<< label >>" before BEGIN/DECLARE makes a block, and a stored-program definition is no block (see Query#value()).
    @Test
    void malformedLabelOrDefinitionLosesExactlyOneSemicolon() throws Exception {
        assertSql("<<outer>> SELECT 1", "<<outer>> SELECT 1", "labelledSelect");
        assertSql("<<outer BEGIN NULL; END", "<<outer BEGIN NULL; END", "unclosedLabel");
        assertSql("<< >> BEGIN NULL; END", "<< >> BEGIN NULL; END", "emptyLabel");
        assertSql("<<outer>>", "<<outer>>", "labelOnly");
        assertSql("CREATE OR REPLACE PROCEDURE p AS BEGIN NULL; END p", "CREATE OR REPLACE PROCEDURE p AS BEGIN NULL; END p", "createProcedure");
        // The documented way to keep one semicolon after inline positional SQL.
        assertSql("CREATE OR REPLACE PROCEDURE p AS BEGIN NULL; END p;", "CREATE OR REPLACE PROCEDURE p AS BEGIN NULL; END p;", "doubledCreateProcedure");

        final BlockDao dao = JdbcUtil.createDao(BlockDao.class, capturing);
        assertEquals("CREATE OR REPLACE PROCEDURE p AS BEGIN NULL; END p;", prepared(dao::doubledCreateProcedure));
    }

    @Test
    void sqlMapperBlockKeepsItsSemicolon() throws Exception {
        final SqlMapper sqlMapper = new SqlMapper();
        final ParsedSql byId = ParsedSql.parse("BEGIN block_proc(?); END;");
        final ParsedSql positional = ParsedSql.parse("BEGIN block_proc(?); END my_block;");
        final ParsedSql doubled = ParsedSql.parse("UPDATE block_row SET a = :a;;");
        sqlMapper.add("blockSql", byId, Map.of());
        sqlMapper.add("positionalBlockSql", positional, Map.of());
        sqlMapper.add("doubledSql", doubled, Map.of());

        // By id: the block is used as supplied, not re-parsed.
        DaoImpl.QueryInfo info = resolve("blockById", sqlMapper);
        assertSame(byId, info.parsedSql);
        assertEquals("BEGIN block_proc(?); END;", info.sql);

        // A value naming an id.
        info = resolve("positionalByValue", sqlMapper);
        assertSame(positional, info.parsedSql);
        assertEquals("BEGIN block_proc(?); END my_block;", info.sql);

        // Other SqlMapper SQL is run in its parameterized form, without trailing semicolons, as in 4.10.0.
        info = resolve("doubledById", sqlMapper);
        assertEquals("UPDATE block_row SET a = :a;", info.parsedSql.originalSql());
        assertEquals("UPDATE block_row SET a = ?", info.sql);

        // The SQL the driver prepares.
        final MappedBlockDao dao = JdbcUtil.createDao(MappedBlockDao.class, capturing, DaoCreationOptions.builder().sqlMapper(sqlMapper).build());
        assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.blockById(1)));
        assertEquals("BEGIN block_proc(?); END my_block;", prepared(() -> dao.positionalByValue(1)));
        assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.procedureById(1)));
        assertEquals("UPDATE block_row SET a = ?", prepared(() -> dao.doubledById(1)));
        assertArrayEquals(new String[] { "BEGIN block_proc(?); END;", "BEGIN block_proc(?); END my_block;", "UPDATE block_row SET a = ?" }, dao.sqls());
    }

    @Test
    void sqlMapperAndSqlScriptBlockWithDoubledSemicolonLosesExactlyOne() throws Exception {
        final SqlMapper sqlMapper = new SqlMapper();
        sqlMapper.add("doubledBlockSql", ParsedSql.parse("BEGIN block_proc(?); END;;"), Map.of());
        sqlMapper.add("doubledLabeledBlockSql", ParsedSql.parse("BEGIN block_proc(?); END my_block;;"), Map.of());
        sqlMapper.add("singleBlockSql", ParsedSql.parse("BEGIN block_proc(?); END;"), Map.of());

        // As inline @Query("BEGIN block_proc(1); END;;") (see inlineBlockKeepsItsSemicolon): one semicolon is stripped and
        // the block keeps its own. It used to run as "BEGIN block_proc(?); END", every semicolon stripped.
        assertEquals("BEGIN block_proc(?); END;", resolve("doubledBlockById", sqlMapper).sql);
        assertEquals("BEGIN block_proc(?); END;", resolve("doubledBlockByValue", sqlMapper).sql);
        assertEquals("BEGIN block_proc(?); END my_block;", resolve("doubledLabeledBlockById", sqlMapper).sql);
        assertEquals("BEGIN block_proc(?); END;", resolve("singleBlockById", sqlMapper).sql);

        final ScriptBlockDao dao = JdbcUtil.createDao(ScriptBlockDao.class, capturing, DaoCreationOptions.builder().sqlMapper(sqlMapper).build());
        assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.doubledBlockById(1)));
        assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.doubledBlockByValue(1)));
        assertEquals("BEGIN block_proc(?); END my_block;", prepared(() -> dao.doubledLabeledBlockById(1)));
        assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.singleBlockById(1)));
        assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.doubledProcedureById(1)));
        // @SqlScript entries are SqlMapper entries of the DAO.
        assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.scriptDoubledBlock(1)));
        assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.scriptSingleBlock(1)));
        assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.scriptPaddedBlock(1)));
        // Other SQL still runs in its parameterized form.
        assertEquals("UPDATE block_row SET a = ?", prepared(() -> dao.scriptDoubledUpdate(1)));
        assertArrayEquals(new String[] { "BEGIN block_proc(?); END;", "BEGIN block_proc(?); END;", "BEGIN block_proc(?); END;", "UPDATE block_row SET a = ?" },
                dao.sqls());
    }

    @Test
    void inlineBlockReachesTheDriverWithItsSemicolon() throws Exception {
        final BlockDao dao = JdbcUtil.createDao(BlockDao.class, capturing);

        assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.block(1)));
        assertEquals("BEGIN block_proc(?); END my_block;", prepared(() -> dao.labeledBlock(1)));
        assertEquals("BEGIN block_proc(?); END;", prepared(() -> dao.procedureBlock(1)));
        // A named query is run in its parameterized form, which has no trailing semicolon.
        assertEquals("UPDATE block_row SET a = ?", prepared(() -> dao.plainUpdate(1)));
        assertEquals("SELECT 1;", prepared(dao::doubled));
        assertEquals("BEGIN", prepared(dao::postgresBegin));
    }

    @Test
    void multipleSqlDefaultMethodKeepsTheSemicolonOfABlock() throws Exception {
        final BlockDao dao = JdbcUtil.createDao(BlockDao.class, capturing);

        assertArrayEquals(new String[] { "BEGIN block_proc(1); END;", "SELECT 1", "BEGIN" }, dao.sqls());
    }

    private void assertSql(final String expectedSql, final String expectedOriginalSql, final String methodName) throws Exception {
        final DaoImpl.QueryInfo info = resolve(methodName, null);
        assertEquals(expectedSql, info.sql, methodName);
        assertEquals(expectedOriginalSql, info.parsedSql.originalSql(), methodName);
    }

    private DaoImpl.QueryInfo resolve(final String methodName, final SqlMapper sqlMapper) throws Exception {
        for (final Class<?> dao : List.of(BlockDao.class, MappedBlockDao.class, ScriptBlockDao.class)) {
            for (final Method method : dao.getDeclaredMethods()) {
                if (method.getName().equals(methodName)) {
                    return resolver.apply(method.getAnnotation(Query.class), sqlMapper);
                }
            }
        }

        throw new AssertionError("no method " + methodName);
    }

    private String prepared(final org.junit.jupiter.api.function.Executable call) {
        preparedSqls.clear();
        assertThrows(Exception.class, call);
        assertEquals(1, preparedSqls.size(), preparedSqls.toString());

        return preparedSqls.get(0);
    }

    /** Delegates to H2, except that preparing a statement records its SQL and fails. */
    private DataSource capturingDataSource() {
        return (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { DataSource.class }, (dsProxy, dsMethod, dsArgs) -> {
            final Object result = invoke(h2, dsMethod, dsArgs);

            if (!(result instanceof final Connection conn)) {
                return result;
            }

            return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Connection.class }, (connProxy, connMethod, connArgs) -> {
                if (connMethod.getName().equals("prepareStatement") || connMethod.getName().equals("prepareCall")) {
                    preparedSqls.add((String) connArgs[0]);
                    throw new SQLException("captured");
                }

                return invoke(conn, connMethod, connArgs);
            });
        });
    }

    private static Object invoke(final Object target, final Method method, final Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (final InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Table("block_row")
    public static class BlockRow {
        @Id
        private long id;
        private int a;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public int getA() {
            return a;
        }

        public void setA(final int a) {
            this.a = a;
        }
    }

    public interface BlockDao extends Dao<BlockRow, BlockDao> {
        @Query("BEGIN block_proc(?); END;")
        int block(int a) throws SQLException;

        @Query(" BEGIN block_proc(?); END my_block; ")
        int labeledBlock(int a) throws SQLException;

        @Query("DECLARE x NUMBER; BEGIN x := 1; END \"My Block\";")
        int quotedLabelBlock() throws SQLException;

        @Query("/* c */ -- line\n declare x number; begin x := 1; end ;")
        int commentedBlock() throws SQLException;

        @Query("BEGIN block_proc(1); END;;")
        int doubledBlock() throws SQLException;

        @Query(value = "BEGIN block_proc(?); END;", procedure = true)
        void procedureBlock(int a) throws SQLException;

        @Query("UPDATE block_row SET a = :a;")
        int plainUpdate(@Bind("a") int a) throws SQLException;

        @Query("SELECT 1;;")
        int doubled() throws SQLException;

        @Query("BEGIN;")
        int postgresBegin() throws SQLException;

        @Query("BEGIN TRANSACTION;")
        int postgresBeginTransaction() throws SQLException;

        @Query("SELECT CASE WHEN a = 1 THEN 1 END FROM block_row;")
        int caseEnd() throws SQLException;

        @Query("SELECT CASE WHEN a = 1 THEN 1 END;")
        int caseEndLast() throws SQLException;

        @Query("DECLARE @x INT; SELECT @x;")
        int transactSqlDeclare() throws SQLException;

        @Query("BEGIN; SELECT 1 -- END\n;")
        int endInComment() throws SQLException;

        @Query("<<outer>> BEGIN block_proc(?); END outer;")
        int labelledBlock(int a) throws SQLException;

        @Query("<< outer >> DECLARE x NUMBER; BEGIN x := 1; END;")
        int spacedLabelledDeclare() throws SQLException;

        @Query("/* c */ <<a>> <<\"B\">> begin null; end \"B\";")
        int twoLabelsBlock() throws SQLException;

        @Query("<<outer>> SELECT 1;")
        int labelledSelect() throws SQLException;

        @Query("<<outer BEGIN NULL; END;")
        int unclosedLabel() throws SQLException;

        @Query("<< >> BEGIN NULL; END;")
        int emptyLabel() throws SQLException;

        @Query("<<outer>>;")
        int labelOnly() throws SQLException;

        @Query("CREATE OR REPLACE PROCEDURE p AS BEGIN NULL; END p;")
        int createProcedure() throws SQLException;

        @Query("CREATE OR REPLACE PROCEDURE p AS BEGIN NULL; END p;;")
        int doubledCreateProcedure() throws SQLException;

        @Query({ "BEGIN block_proc(1); END;", "SELECT 1;", "BEGIN;" })
        @NonDBOperation
        default String[] sqls(final String... sqls) {
            return sqls.clone();
        }
    }

    public interface MappedBlockDao extends Dao<BlockRow, MappedBlockDao> {
        @Query(id = "blockSql")
        int blockById(int a) throws SQLException;

        @Query("positionalBlockSql")
        int positionalByValue(int a) throws SQLException;

        @Query(id = "blockSql", procedure = true)
        void procedureById(int a) throws SQLException;

        @Query(id = "doubledSql")
        int doubledById(@Bind("a") int a) throws SQLException;

        @Query(id = { "blockSql", "positionalBlockSql", "doubledSql" })
        @NonDBOperation
        default String[] sqls(final String... sqls) {
            return sqls.clone();
        }
    }

    public interface ScriptBlockDao extends Dao<BlockRow, ScriptBlockDao> {
        @SqlScript(id = "scriptDoubledBlockSql")
        String SCRIPT_DOUBLED_BLOCK = "BEGIN block_proc(?); END;;";

        @SqlScript(id = "scriptSingleBlockSql")
        String SCRIPT_SINGLE_BLOCK = "BEGIN block_proc(?); END;";

        @SqlScript(id = "scriptPaddedBlockSql")
        String SCRIPT_PADDED_BLOCK = " BEGIN block_proc(?); END; ";

        @SqlScript(id = "scriptDoubledUpdateSql")
        String SCRIPT_DOUBLED_UPDATE = "UPDATE block_row SET a = :a;;";

        @Query(id = "doubledBlockSql")
        int doubledBlockById(int a) throws SQLException;

        @Query("doubledBlockSql")
        int doubledBlockByValue(int a) throws SQLException;

        @Query(id = "doubledLabeledBlockSql")
        int doubledLabeledBlockById(int a) throws SQLException;

        @Query(id = "singleBlockSql")
        int singleBlockById(int a) throws SQLException;

        @Query(id = "doubledBlockSql", procedure = true)
        void doubledProcedureById(int a) throws SQLException;

        @Query(id = "scriptDoubledBlockSql")
        int scriptDoubledBlock(int a) throws SQLException;

        @Query(id = "scriptSingleBlockSql")
        int scriptSingleBlock(int a) throws SQLException;

        @Query(id = "scriptPaddedBlockSql")
        int scriptPaddedBlock(int a) throws SQLException;

        @Query(id = "scriptDoubledUpdateSql")
        int scriptDoubledUpdate(@Bind("a") int a) throws SQLException;

        @Query(id = { "doubledBlockSql", "scriptDoubledBlockSql", "scriptPaddedBlockSql", "scriptDoubledUpdateSql" })
        @NonDBOperation
        default String[] sqls(final String... sqls) {
            return sqls.clone();
        }
    }
}
