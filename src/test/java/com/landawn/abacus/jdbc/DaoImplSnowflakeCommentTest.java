package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.Locale;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.annotation.DaoConfig;
import com.landawn.abacus.jdbc.dao.ReadOnlyDao;
import com.landawn.abacus.query.Filters;

/** A DAO whose database reports Snowflake reads {@code //} as a line comment in a literal predicate. */
class DaoImplSnowflakeCommentTest extends DaoImplAnnotatedQueryTestSupport {

    @DaoConfig(addLimitForSingleQuery = true)
    public interface SnowflakeDao extends ReadOnlyDao<Record, SnowflakeDao> {
    }

    private SnowflakeDao dao() throws SQLException {
        when(database.getDatabaseProductName()).thenReturn("Snowflake");
        return create(SnowflakeDao.class);
    }

    private String preparedSql() throws SQLException {
        final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        return sql.getValue();
    }

    private static void assertNoPredicateOnTheCommentLine(final String sql) {
        // The builder joins lines. Text after // on the same line is a comment on Snowflake.
        assertFalse(Pattern.compile("//[^\\n]*AND", Pattern.CASE_INSENSITIVE).matcher(sql).find(), sql);
        assertTrue(sql.replaceAll("\\s+", " ").toUpperCase(Locale.ROOT).contains("AND ID = 2"), sql);
    }

    @Test
    void countDoesNotCutThePredicateAtAnOrderByInsideASlashComment() throws SQLException {
        // The ORDER BY in the comment used to count as the outer clause, dropping "AND id = 2" from the count.
        assertEquals(0, dao().count(Filters.expr("id > 0 // ORDER BY note\n AND id = 2 ORDER BY id")));
        final String sql = preparedSql();
        assertNoPredicateOnTheCommentLine(sql);
        assertFalse(sql.toUpperCase(Locale.ROOT).contains("ORDER BY ID"), sql);
    }

    @Test
    void slashCommentsAreRemovedBeforeTheBuilderJoinsTheLines() throws SQLException {
        // The comment was kept, and the builder turned the rest of the predicate into comment text.
        assertTrue(dao().list(Filters.expr("id > 0 // note\n AND id = 2")).isEmpty());
        assertNoPredicateOnTheCommentLine(preparedSql());
    }
}
