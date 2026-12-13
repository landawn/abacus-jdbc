package com.landawn.abacus.jdbc.dao;

import static com.landawn.abacus.query.Dsl.PLC;
import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.Beans;

import lombok.Data;

/**
 * A join key whose mapped column name is longer than 128 characters, selected by the caller under a spelling of that column:
 * the key must not be added to the selection a second time, on either side of the join.
 *
 * <p>Covered, for a column name declared in MIXED case and for one declared in lower case, each selected (a) exactly as
 * declared, (b) all lower case, (c) all upper case and (d) in another mixed-case spelling:</p>
 * <ul>
 * <li>source side: {@code DaoUtil.includeSourceJoinPropNames}/{@code includeAllSourceJoinPropNames} return the caller's
 *     selection unchanged;</li>
 * <li>referenced side: the select list built by {@code JoinInfo.batchSelectSqlPlan} (one-to-many with batch size 1 and 2,
 *     many-to-many) and {@code JoinInfo.selectSqlPlan} (many-to-many) contains no added key column;</li>
 * <li>end to end on H2: {@code loadJoinEntities} (single entity and collection, one-to-many and many-to-many) and the
 *     join {@code list(selectPropNames, joinEntityClass, cond)} run a statement with the key column once and match the
 *     loaded entities.</li>
 * </ul>
 *
 * <p>Both snake-case and camel-case policies must use the declared column, even when only the
 * column-to-property map recognizes the spelling. Applying a naming policy to the caller's spelling
 * can otherwise select an entirely different column.</p>
 */
public class JoinKeyLongColumnSpellingTest extends TestBase {

    static final String TAIL = "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx";
    static final String MIXED_COLUMN = "LongColumnName" + TAIL;
    static final String LOWER_COLUMN = "longcolumnname" + TAIL;
    static final String OTHER_MIXED_SPELLING = "lONGcOLUMNnAME" + TAIL;

    @Data
    @Table("lmc_src_mixed")
    public static class SrcMixed {
        @Id
        @Column(MIXED_COLUMN)
        private Long userId;
        private String name;
        @JoinedBy("userId=ownerId")
        private List<ChildMixed> items;
        @JoinedBy("userId=LmcLinkMixed.srcId, LmcLinkMixed.tagId=tagKey")
        private List<TagMixed> tags;
    }

    @Data
    @Table("lmc_child_mixed")
    public static class ChildMixed {
        @Id
        private Long id;
        @Column(MIXED_COLUMN)
        private Long ownerId;
        private String name;
    }

    @Data
    @Table("lmc_tag_mixed")
    public static class TagMixed {
        @Id
        @Column(MIXED_COLUMN)
        private Long tagKey;
        private String name;
    }

    @Data
    @Table("lmc_src_lower")
    public static class SrcLower {
        @Id
        @Column(LOWER_COLUMN)
        private Long userId;
        private String name;
        @JoinedBy("userId=ownerId")
        private List<ChildLower> items;
        @JoinedBy("userId=LmcLinkLower.srcId, LmcLinkLower.tagId=tagKey")
        private List<TagLower> tags;
    }

    @Data
    @Table("lmc_child_lower")
    public static class ChildLower {
        @Id
        private Long id;
        @Column(LOWER_COLUMN)
        private Long ownerId;
        private String name;
    }

    @Data
    @Table("lmc_tag_lower")
    public static class TagLower {
        @Id
        @Column(LOWER_COLUMN)
        private Long tagKey;
        private String name;
    }

    @Data
    @Table("lmc_src_shadow")
    public static class SrcShadow {
        @Id
        private Long id;
        @JoinedBy("id=ownerId")
        private List<ChildShadow> items;
    }

    /** The key's column name ({@code owner}) is also the name of another property. */
    @Data
    @Table("lmc_child_shadow")
    public static class ChildShadow {
        @Id
        private Long id;
        @Column("owner")
        private Long ownerId;
        @Column("owner_name")
        private String owner;
    }

    public interface SrcMixedDao extends UncheckedCrudDao<SrcMixed, Long, SrcMixedDao>, UncheckedCrudJoinEntityHelper<SrcMixed, Long, SrcMixedDao> {
    }

    public interface ChildMixedDao extends UncheckedCrudDao<ChildMixed, Long, ChildMixedDao> {
    }

    public interface TagMixedDao extends UncheckedCrudDao<TagMixed, Long, TagMixedDao> {
    }

    public interface SrcLowerDao extends UncheckedCrudDao<SrcLower, Long, SrcLowerDao>, UncheckedCrudJoinEntityHelper<SrcLower, Long, SrcLowerDao> {
    }

    public interface ChildLowerDao extends UncheckedCrudDao<ChildLower, Long, ChildLowerDao> {
    }

    public interface TagLowerDao extends UncheckedCrudDao<TagLower, Long, TagLowerDao> {
    }

    public interface SrcShadowDao extends UncheckedCrudDao<SrcShadow, Long, SrcShadowDao>, UncheckedCrudJoinEntityHelper<SrcShadow, Long, SrcShadowDao> {
    }

    /** The spellings (a)-(d) of the key's column name, by label. */
    private static Map<String, String> spellings(final boolean mixedDeclaration) {
        final Map<String, String> result = new LinkedHashMap<>();
        result.put("as declared", mixedDeclaration ? MIXED_COLUMN : LOWER_COLUMN);
        result.put("lower case", LOWER_COLUMN);
        result.put("upper case", MIXED_COLUMN.toUpperCase(Locale.ROOT));
        result.put("declared mixed case", MIXED_COLUMN);
        result.put("other mixed case", OTHER_MIXED_SPELLING);
        return result;
    }

    private static List<String> selectColumns(final String sql) {
        return Arrays.asList(sql.substring("SELECT ".length(), sql.indexOf(" FROM ")).split(", "));
    }

    private static String shorten(final Object value) {
        return String.valueOf(value).replace(TAIL, "~").replace(TAIL.toUpperCase(Locale.ROOT), "~");
    }

    private static Class<?> srcClass(final boolean mixed) {
        return mixed ? SrcMixed.class : SrcLower.class;
    }

    private static Class<?> srcDaoClass(final boolean mixed) {
        return mixed ? SrcMixedDao.class : SrcLowerDao.class;
    }

    private static String srcTable(final boolean mixed) {
        return mixed ? "lmc_src_mixed" : "lmc_src_lower";
    }

    private static Class<?> childClass(final boolean mixed) {
        return mixed ? ChildMixed.class : ChildLower.class;
    }

    @Test
    public void testPrecondition_BeanMetadataDoesNotResolveOtherCaseVariants() {
        // Otherwise the cases below would not reach the column-to-property map.
        for (final Class<?> cls : List.of(SrcMixed.class, ChildMixed.class, TagMixed.class, SrcLower.class, ChildLower.class, TagLower.class)) {
            assertNull(ParserUtil.getBeanInfo(cls).getPropInfo(OTHER_MIXED_SPELLING), cls.getSimpleName());
        }

        assertNull(ParserUtil.getBeanInfo(ChildLower.class).getPropInfo(MIXED_COLUMN));
        assertNotNull(ParserUtil.getBeanInfo(ChildMixed.class).getPropInfo(MIXED_COLUMN));
    }

    @SuppressWarnings({ "deprecation", "rawtypes", "unchecked" })
    @Test
    public void testSourceSide_KeySelectedUnderColumnSpelling_SelectionUnchanged() {
        for (final boolean mixed : new boolean[] { true, false }) {
            final JoinEntityHelper dao = Mockito.mock(JoinEntityHelper.class);
            Mockito.when(dao.targetDaoInterface()).thenReturn((Class) srcDaoClass(mixed));
            Mockito.when(dao.targetEntityClass()).thenReturn(srcClass(mixed));
            Mockito.when(dao.targetTableName()).thenReturn(srcTable(mixed));

            for (final Map.Entry<String, String> spelling : spellings(mixed).entrySet()) {
                final String message = (mixed ? "mixed" : "lower") + " declaration, selected " + spelling.getKey();
                final List<String> selection = List.of(spelling.getValue(), "name");

                assertSame(selection, DaoUtil.includeSourceJoinPropNames(dao, selection, childClass(mixed)), message);
                assertSame(selection, DaoUtil.includeSourceJoinPropNames(dao, selection, List.<Class<?>> of(childClass(mixed))), message);
                assertSame(selection, DaoUtil.includeAllSourceJoinPropNames(dao, selection), message);
            }

            assertEquals(List.of("name", "userId"), DaoUtil.includeSourceJoinPropNames(dao, List.of("name"), childClass(mixed)));
        }
    }

    @Test
    public void testReferencedSide_KeySelectedUnderColumnSpelling_NotAddedAgain() {
        for (final Dsl dsl : List.of(PSC, Dsl.PAC, PLC)) {
            for (final boolean mixed : new boolean[] { true, false }) {
                final JoinInfo items = JoinInfo.getPropJoinInfo(srcDaoClass(mixed), srcClass(mixed), srcTable(mixed), "items");
                final JoinInfo tags = JoinInfo.getPropJoinInfo(srcDaoClass(mixed), srcClass(mixed), srcTable(mixed), "tags");

                for (final Map.Entry<String, String> spelling : spellings(mixed).entrySet()) {
                    final String message = (mixed ? "mixed" : "lower") + " declaration, selected " + spelling.getKey() + ": ";
                    final List<String> selection = List.of(spelling.getValue(), "name");

                    for (final int batchSize : new int[] { 1, 2 }) {
                        final String oneToMany = items.batchSelectSqlPlan(dsl)._1.apply(selection, batchSize);
                        assertSelectsKeyOnce(oneToMany, 2, "ownerId", message + shorten(oneToMany));

                        // The many-to-many batch statement also selects the middle table's source key.
                        final String manyToMany = tags.batchSelectSqlPlan(dsl)._1.apply(selection, batchSize);
                        assertSelectsKeyOnce(manyToMany, 3, "tagKey", message + shorten(manyToMany));
                    }

                    final String manyToManySingle = tags.selectSqlPlan(dsl)._1.apply(selection);
                    assertSelectsKeyOnce(manyToManySingle, 2, "tagKey", message + shorten(manyToManySingle));
                }
            }
        }
    }

    private static void assertSelectsKeyOnce(final String sql, final int expectedColumnCount, final String keyPropName, final String message) {
        final List<String> columns = selectColumns(sql);

        assertEquals(expectedColumnCount, columns.size(), message);
        // An added key is selected under its canonical property name.
        assertTrue(columns.stream().noneMatch(it -> it.endsWith(" AS \"" + keyPropName + "\"")), message);
    }

    @Test
    public void testReferencedSide_KeyNotSelected_Added() {
        for (final boolean mixed : new boolean[] { true, false }) {
            final String column = mixed ? MIXED_COLUMN : LOWER_COLUMN;
            final JoinInfo items = JoinInfo.getPropJoinInfo(srcDaoClass(mixed), srcClass(mixed), srcTable(mixed), "items");
            final JoinInfo tags = JoinInfo.getPropJoinInfo(srcDaoClass(mixed), srcClass(mixed), srcTable(mixed), "tags");

            for (final int batchSize : new int[] { 1, 2 }) {
                assertEquals(List.of(column + " AS \"ownerId\"", "name AS \"name\""),
                        selectColumns(items.batchSelectSqlPlan(PSC)._1.apply(List.of("name"), batchSize)));
                assertEquals(3, selectColumns(tags.batchSelectSqlPlan(PSC)._1.apply(List.of("name"), batchSize)).size());
            }

            assertEquals(List.of(column + " AS \"tagKey\"", "name AS \"name\""), selectColumns(tags.selectSqlPlan(PSC)._1.apply(List.of("name"))));
        }
    }

    // "owner" is the key's column name, but as a selected name it means the property "owner" (column owner_name).
    @Test
    public void testReferencedSide_KeyColumnNameThatIsAnotherProperty_KeyStillAdded() {
        final JoinInfo items = JoinInfo.getPropJoinInfo(SrcShadowDao.class, SrcShadow.class, "lmc_src_shadow", "items");

        for (final int batchSize : new int[] { 1, 2 }) {
            final String sql = items.batchSelectSqlPlan(PSC)._1.apply(List.of("owner"), batchSize);

            assertEquals(List.of("owner AS \"ownerId\"", "owner_name AS \"owner\""), selectColumns(sql), sql);
        }
    }

    @Tag("integration")
    @SuppressWarnings({ "rawtypes", "unchecked" })
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    public void testLoad_KeySelectedUnderColumnSpelling_SelectedOnceAndEntitiesMatched(final boolean camelCase) throws Exception {
        final Dsl dsl = camelCase ? PLC : PSC;
        final JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:join_key_long_column_" + System.nanoTime());
        try (Connection conn = h2.getConnection()) {
            try (Statement stmt = conn.createStatement()) {
                for (final boolean mixed : new boolean[] { true, false }) {
                    final String suffix = mixed ? "mixed" : "lower";
                    final String column = mixed ? MIXED_COLUMN : LOWER_COLUMN;

                    stmt.execute("CREATE TABLE lmc_src_" + suffix + " (" + column + " BIGINT PRIMARY KEY, name VARCHAR(32))");
                    stmt.execute("CREATE TABLE lmc_child_" + suffix + " (id BIGINT PRIMARY KEY, " + column + " BIGINT, name VARCHAR(32))");
                    stmt.execute("CREATE TABLE lmc_tag_" + suffix + " (" + column + " BIGINT PRIMARY KEY, name VARCHAR(32))");
                    stmt.execute("CREATE TABLE lmc_link_" + suffix + (camelCase ? " (srcId BIGINT, tagId BIGINT)" : " (src_id BIGINT, tag_id BIGINT)"));

                    for (int i = 1; i <= 3; i++) {
                        stmt.execute("INSERT INTO lmc_src_" + suffix + " VALUES (" + i + ", 's" + i + "')");
                        stmt.execute("INSERT INTO lmc_tag_" + suffix + " VALUES (" + (i * 100) + ", 't" + i + "')");
                        stmt.execute("INSERT INTO lmc_child_" + suffix + " VALUES (" + (i * 10) + ", " + i + ", 'c" + i + "a')");
                        stmt.execute("INSERT INTO lmc_child_" + suffix + " VALUES (" + (i * 10 + 1) + ", " + i + ", 'c" + i + "b')");
                        stmt.execute("INSERT INTO lmc_link_" + suffix + " VALUES (" + i + ", " + (i * 100) + ")");
                    }
                }
            }

            final List<String> executed = new CopyOnWriteArrayList<>();
            final DataSource ds = recordingPreparedSql(h2, executed);

            for (final boolean mixed : new boolean[] { true, false }) {
                final UncheckedCrudJoinEntityHelper dao = (UncheckedCrudJoinEntityHelper) JdbcUtil.createDao((Class) srcDaoClass(mixed), ds, dsl.sqlDialect());
                JdbcUtil.createDao((Class) (mixed ? ChildMixedDao.class : ChildLowerDao.class), ds, dsl.sqlDialect());
                JdbcUtil.createDao((Class) (mixed ? TagMixedDao.class : TagLowerDao.class), ds, dsl.sqlDialect());

                for (final Map.Entry<String, String> spelling : spellings(mixed).entrySet()) {
                    final String message = (camelCase ? "camel case, " : "snake case, ") + (mixed ? "mixed" : "lower") + " declaration, selected "
                            + spelling.getKey() + ": ";
                    final List<String> selection = List.of(spelling.getValue(), "name");

                    for (final boolean batch : new boolean[] { true, false }) {
                        final List<Object> sources = new ArrayList<>(((UncheckedCrudDao) dao).list(Filters.alwaysTrue()));
                        sources.sort((x, y) -> Long.compare(userId(x), userId(y)));
                        assertEquals(3, sources.size());

                        final List<Object> loaded = batch ? sources : sources.subList(0, 1);

                        // one-to-many
                        executed.clear();

                        if (batch) {
                            dao.loadJoinEntities(loaded, "items", selection);
                        } else {
                            dao.loadJoinEntities(loaded.get(0), "items", selection);
                        }

                        assertEquals(1, executed.size(), message);
                        assertEquals(2, selectColumns(executed.get(0)).size(), message + shorten(executed.get(0)));

                        for (final Object source : loaded) {
                            final long id = userId(source);
                            final List<Object> items = Beans.getPropValue(source, "items");
                            final List<String> names = new ArrayList<>();

                            for (final Object item : items) {
                                assertEquals((Long) id, Beans.getPropValue(item, "ownerId"), message);
                                names.add(Beans.getPropValue(item, "name"));
                            }

                            names.sort(null);
                            assertEquals(List.of("c" + id + "a", "c" + id + "b"), names, message);
                        }

                        // many-to-many
                        executed.clear();

                        if (batch) {
                            dao.loadJoinEntities(loaded, "tags", selection);
                        } else {
                            dao.loadJoinEntities(loaded.get(0), "tags", selection);
                        }

                        assertEquals(1, executed.size(), message);
                        assertEquals(batch ? 3 : 2, selectColumns(executed.get(0)).size(), message + shorten(executed.get(0)));

                        for (final Object source : loaded) {
                            final long id = userId(source);
                            final List<Object> tags = Beans.getPropValue(source, "tags");

                            assertEquals(1, tags.size(), message);
                            assertEquals((Long) (id * 100), Beans.getPropValue(tags.get(0), "tagKey"), message);
                            assertEquals("t" + id, Beans.getPropValue(tags.get(0), "name"), message);
                        }
                    }

                    // The source selection of a join list: the source key is selected once, and the items are matched by it.
                    executed.clear();

                    final List<Object> sources = new ArrayList<>(((UncheckedJoinEntityHelper) dao).list(selection, childClass(mixed), Filters.alwaysTrue()));

                    assertEquals(2, selectColumns(executed.get(0)).size(), message + shorten(executed.get(0)));
                    assertEquals(3, sources.size(), message);

                    for (final Object source : sources) {
                        final long id = userId(source);
                        final List<Object> items = Beans.getPropValue(source, "items");

                        assertEquals("s" + id, Beans.getPropValue(source, "name"), message);
                        assertEquals(2, items.size(), message);

                        for (final Object item : items) {
                            assertEquals((Long) id, Beans.getPropValue(item, "ownerId"), message);
                        }
                    }
                }
            }
        }
    }

    @Tag("integration")
    @Test
    void explicitWriteTargetsResolveLongColumnSpellingsBeforeValidationAndBinding() throws Exception {
        final JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:long_column_target_" + System.nanoTime());
        try (Connection conn = h2.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE lmc_child_mixed(id BIGINT PRIMARY KEY, " + MIXED_COLUMN + " BIGINT UNIQUE, name VARCHAR(32))");
            final ChildMixedDao children = JdbcUtil.createDao(ChildMixedDao.class, h2);
            final ChildMixed item = new ChildMixed();
            item.setId(1L);
            item.setOwnerId(10L);
            final List<String> owner = List.of(OTHER_MIXED_SPELLING);
            children.insert(item, List.of("id", OTHER_MIXED_SPELLING));
            assertEquals(10L, children.getOrNull(1L).getOwnerId());
            item.setOwnerId(11L);
            assertEquals(1, children.update(item, owner));
            assertEquals(11L, children.getOrNull(1L).getOwnerId());
            assertEquals(1, children.update(OTHER_MIXED_SPELLING, 12L, 1L));
            assertEquals(12L, children.getOrNull(1L).getOwnerId());
            assertEquals(1, children.update(Map.of(OTHER_MIXED_SPELLING, 13L), Filters.eq("id", 1L)));
            assertEquals(13L, children.getOrNull(1L).getOwnerId());

            assertThrows(IllegalArgumentException.class, () -> children.update(Map.of("ownerId", 14L, OTHER_MIXED_SPELLING, 15L), 1L));
            assertThrows(IllegalArgumentException.class, () -> children.batchUpdate(List.of(), List.of("ownerId", OTHER_MIXED_SPELLING)));
            assertEquals(13L, children.getOrNull(1L).getOwnerId());
        }
    }

    @Tag("integration")
    @Test
    void refreshAndUpsertAcceptTheSameColumnSpellingsAsRead() throws Exception {
        final JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:long_column_write_" + System.nanoTime());
        try (Connection conn = h2.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE lmc_child_mixed(id BIGINT PRIMARY KEY, " + MIXED_COLUMN + " BIGINT UNIQUE, name VARCHAR(32))");
            stmt.execute("INSERT INTO lmc_child_mixed VALUES(1, 41, 'stored')");
            final ChildMixedDao children = JdbcUtil.createDao(ChildMixedDao.class, h2);
            final ChildMixed item = children.getOrNull(1L, List.of("id", OTHER_MIXED_SPELLING));
            assertEquals(41L, item.getOwnerId());
            item.setOwnerId(null);
            assertTrue(children.refresh(item, List.of(OTHER_MIXED_SPELLING)));
            assertEquals(41L, item.getOwnerId());
            item.setOwnerId(null);
            assertEquals(1, children.batchRefresh(List.of(item), List.of(OTHER_MIXED_SPELLING, "ownerId")));
            assertEquals(41L, item.getOwnerId());
            item.setId(null);
            item.setName("single");
            assertEquals(1L, children.upsert(item, List.of(OTHER_MIXED_SPELLING)).getId());
            assertEquals("single", children.getOrNull(1L).getName());
            item.setName("batch");
            assertEquals(1L, children.batchUpsert(List.of(item), List.of(OTHER_MIXED_SPELLING, "ownerId")).getFirst().getId());
            assertEquals("batch", children.getOrNull(1L).getName());

            final SrcMixedDao sources = JdbcUtil.createDao(SrcMixedDao.class, h2);
            assertThrows(IllegalArgumentException.class, () -> sources.batchUpsert(List.of(), List.of("items")));
            assertThrows(IllegalArgumentException.class, () -> sources.upsert(new SrcMixed(), List.of("tags")));
        }
    }

    private static long userId(final Object source) {
        return Beans.<Long> getPropValue(source, "userId");
    }

    /** Wraps {@code ds} so that the SQL of every prepared statement is added to {@code executed}. */
    private static DataSource recordingPreparedSql(final DataSource ds, final List<String> executed) {
        final ClassLoader loader = JoinKeyLongColumnSpellingTest.class.getClassLoader();

        return (DataSource) Proxy.newProxyInstance(loader, new Class<?>[] { DataSource.class }, (proxy, method, args) -> {
            final Object result = invoke(ds, method, args);

            if (result instanceof Connection) {
                return Proxy.newProxyInstance(loader, new Class<?>[] { Connection.class }, (connProxy, connMethod, connArgs) -> {
                    if ("prepareStatement".equals(connMethod.getName())) {
                        executed.add((String) connArgs[0]);
                    }

                    return invoke(result, connMethod, connArgs);
                });
            }

            return result;
        });
    }

    private static Object invoke(final Object target, final Method method, final Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (final InvocationTargetException e) {
            throw e.getCause();
        }
    }
}

@Data
@Table("lmc_link_mixed")
final class LmcLinkMixed {
    private Long srcId;
    private Long tagId;
}

@Data
@Table("lmc_link_lower")
final class LmcLinkLower {
    private Long srcId;
    private Long tagId;
}
