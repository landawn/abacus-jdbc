package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.sql.SQLException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.query.condition.Condition;

/**
 * The column-name fallback of {@code DaoUtil.containsSourceProp}: a selected spelling of the join key's column that the bean
 * metadata does not resolve (a case variant of a column name longer than 128 characters) still counts as the selected key.
 */
public class DaoUtilSourceJoinPropColumnFallbackTest extends TestBase {

    static final String LONG_COLUMN = "longcolumnname"
            + "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx";

    public static final class LongColumnJoinSource {
        @com.landawn.abacus.annotation.Id
        @com.landawn.abacus.annotation.Column(LONG_COLUMN)
        private Long userId;

        private String name;

        @com.landawn.abacus.annotation.JoinedBy("userId=ownerId")
        private List<LongColumnJoinChild> items;

        public Long getUserId() {
            return userId;
        }

        public void setUserId(final Long userId) {
            this.userId = userId;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public List<LongColumnJoinChild> getItems() {
            return items;
        }

        public void setItems(final List<LongColumnJoinChild> items) {
            this.items = items;
        }
    }

    public static final class LongColumnJoinChild {
        private Long ownerId;

        public Long getOwnerId() {
            return ownerId;
        }

        public void setOwnerId(final Long ownerId) {
            this.ownerId = ownerId;
        }
    }

    interface LongColumnJoinDao extends Dao<LongColumnJoinSource, LongColumnJoinDao>, JoinEntityHelper<LongColumnJoinSource, LongColumnJoinDao> {
    }

    interface LongColumnCrudDao extends CrudDao<LongColumnJoinSource, Long, LongColumnCrudDao> {
    }

    @SuppressWarnings("deprecation")
    @Test
    void batchGetRecognizesTheSelectedIdAcrossChunksWhenOnlyTheColumnMapResolvesIt() throws SQLException {
        final String mixedCaseColumn = "Long" + LONG_COLUMN.substring(4);
        final List<String> selected = List.of(mixedCaseColumn, "name");
        final LongColumnCrudDao dao = Mockito.mock(LongColumnCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.when(dao.targetEntityClass()).thenReturn(LongColumnJoinSource.class);
        final LongColumnJoinSource row = new LongColumnJoinSource();
        row.setUserId(1L);
        Mockito.when(dao.list(Mockito.eq(selected), Mockito.any(Condition.class))).thenReturn(List.of(row));

        assertEquals(List.of(row), dao.batchGet(List.of(1L, 2L), selected, 1));
        Mockito.verify(dao, Mockito.times(2)).list(Mockito.eq(selected), Mockito.any(Condition.class));
    }

    @SuppressWarnings("deprecation")
    @Test
    void batchGetKeepsRowsFromEveryChunkWhenAnExpressionResemblesTheId() throws SQLException {
        final List<String> selected = List.of("user - id", "name");
        final LongColumnCrudDao dao = Mockito.mock(LongColumnCrudDao.class, Mockito.CALLS_REAL_METHODS);
        Mockito.when(dao.targetEntityClass()).thenReturn(LongColumnJoinSource.class);
        // A projection without the ID leaves it null on both rows. They must not be deduplicated.
        final LongColumnJoinSource first = new LongColumnJoinSource();
        final LongColumnJoinSource second = new LongColumnJoinSource();
        Mockito.when(dao.list(Mockito.eq(selected), Mockito.any(Condition.class))).thenReturn(List.of(first)).thenReturn(List.of(second));

        assertEquals(List.of(first, second), dao.batchGet(List.of(1L, 2L), selected, 1));
        Mockito.verify(dao, Mockito.times(2)).list(Mockito.eq(selected), Mockito.any(Condition.class));
    }

    @SuppressWarnings({ "deprecation", "rawtypes", "unchecked" })
    @Test
    public void testIncludeSourceJoinPropNames_ColumnSpellingUnresolvedByBeanMetadata() {
        final String mixedCaseColumn = "Long" + LONG_COLUMN.substring(4);
        // Precondition: the bean metadata does not resolve this spelling, so only the column-name map recognizes it.
        assertNull(ParserUtil.getBeanInfo(LongColumnJoinSource.class).getPropInfo(mixedCaseColumn));

        final LongColumnJoinDao dao = Mockito.mock(LongColumnJoinDao.class);
        Mockito.when(dao.targetDaoInterface()).thenReturn((Class) LongColumnJoinDao.class);
        Mockito.when(dao.targetEntityClass()).thenReturn(LongColumnJoinSource.class);
        Mockito.when(dao.targetTableName()).thenReturn("long_column_join_source");

        final List<String> alreadySelected = List.of(mixedCaseColumn, "name");
        assertSame(alreadySelected, DaoUtil.includeSourceJoinPropNames(dao, alreadySelected, LongColumnJoinChild.class));
        assertSame(alreadySelected, DaoUtil.includeAllSourceJoinPropNames(dao, alreadySelected));

        final List<String> missingKey = List.of("name");
        assertEquals(List.of("name", "userId"), DaoUtil.includeSourceJoinPropNames(dao, missingKey, LongColumnJoinChild.class));

        final List<String> expression = List.of("user - id");
        assertEquals(List.of("user - id", "userId"), DaoUtil.includeSourceJoinPropNames(dao, expression, LongColumnJoinChild.class));
        assertEquals(List.of("user - id", "userId"), DaoUtil.includeAllSourceJoinPropNames(dao, expression));
    }
}
