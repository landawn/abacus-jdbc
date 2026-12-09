package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.parser.ParserUtil;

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
    }
}
