package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.SQLException;
import java.util.List;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.annotation.BindList;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.annotation.SqlFragmentList;

class DaoInvocationMetadataTest extends TestBase {
    private final JdbcDataSource dataSource = new JdbcDataSource();

    @BeforeEach
    void configureDatabase() {
        dataSource.setURL("jdbc:h2:mem:dao_invocation_" + System.nanoTime());
    }

    public static class Row {
        @Id
        private int id;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }
    }

    interface OverloadedDao extends ReadOnlyDao<Row, OverloadedDao> {
        @CacheResult(enabled = true)
        @Query("SELECT ? + 1")
        int findValue(int value) throws SQLException;

        @CacheResult(enabled = true)
        @Query("SELECT ? + 10")
        int findValue(Integer value) throws SQLException;
    }

    @Test
    void sharedCacheSeparatesOverloadsWithIdenticalBoxedArguments() throws SQLException {
        final Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap();
        final OverloadedDao dao = JdbcUtil.createDao(OverloadedDao.class, dataSource, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());

        assertEquals(4, dao.findValue(3));
        assertEquals(13, dao.findValue(Integer.valueOf(3)));
        assertEquals(4, dao.findValue(3));
        assertEquals(13, dao.findValue(Integer.valueOf(3)));
    }

    @Test
    void localCacheSeparatesOverloadsWithIdenticalBoxedArguments() throws SQLException {
        final OverloadedDao dao = JdbcUtil.createDao(OverloadedDao.class, dataSource);
        try (JdbcUtil.DaoCacheScope scope = JdbcUtil.openDaoCacheScope()) {
            assertEquals(13, dao.findValue(Integer.valueOf(3)));
            assertEquals(4, dao.findValue(3));
        }
    }

    interface GenericRead<P> {
        @Query("SELECT :id + 1")
        int findByProbe(P probe) throws SQLException;
    }

    interface ProbeDao extends ReadOnlyDao<Row, ProbeDao>, GenericRead<Row> {
    }

    interface Intermediate<X, ID, T, D extends ReadOnlyCrudDao<T, ID, D>> extends ReadOnlyCrudDao<T, ID, D> {
    }

    interface ReorderedDao extends Intermediate<String, Integer, Row, ReorderedDao> {
    }

    @Test
    @SuppressWarnings("deprecation")
    void resolvesEntityAtCrudInterfaceRegardlessOfIntermediateTypeVariableNames() {
        final ReorderedDao dao = JdbcUtil.createDao(ReorderedDao.class, dataSource);
        assertEquals(Row.class, dao.targetEntityClass());
    }

    @Test
    void genericStatementParameterUsesBoundTypeAlsoInDaoPackage() throws SQLException {
        final ProbeDao dao = JdbcUtil.createDao(ProbeDao.class, dataSource);
        final Row probe = new Row();
        probe.setId(17);
        assertEquals(18, dao.findByProbe(probe));
    }

    interface FragmentDao extends ReadOnlyDao<Row, FragmentDao> {
        @Query("SELECT {a} || {b} || {a}")
        String combine(@SqlFragment("a") String first, @SqlFragment("b") String second) throws SQLException;

        @Query("SELECT CONCAT({parts}, {end})")
        String combineList(@SqlFragmentList("parts") List<String> parts, @SqlFragment("end") String end) throws SQLException;

        @Query("SELECT CONCAT({numbers})")
        String combineNumbers(@SqlFragmentList("numbers") int[] numbers) throws SQLException;

        @Query("SELECT ? + CASE WHEN 2 IN ({a}) AND 4 IN ({b}) THEN 1 ELSE 0 END + ?")
        int score(int start, @BindList("a") int[] first, @BindList("b") List<Integer> second, int end) throws SQLException;
    }

    @Test
    void substitutesOnlyTokensInOriginalSql() throws SQLException {
        final FragmentDao dao = JdbcUtil.createDao(FragmentDao.class, dataSource);
        assertEquals("{b}2{b}", dao.combine("'{b}'", "2"));
        assertEquals("a{end}3", dao.combineList(List.of("'a'", "'{end}'"), "3"));
        assertEquals("123", dao.combineNumbers(new int[] { 1, 2, 3 }));
    }

    @Test
    void bindListsAdvanceIndexAcrossArraysCollectionsAndScalars() throws SQLException {
        final FragmentDao dao = JdbcUtil.createDao(FragmentDao.class, dataSource);
        assertEquals(31, dao.score(10, new int[] { 1, 2 }, List.of(3, 4, 5), 20));
        assertEquals(30, dao.score(10, new int[] { 2 }, List.of(5), 20));
    }
}
