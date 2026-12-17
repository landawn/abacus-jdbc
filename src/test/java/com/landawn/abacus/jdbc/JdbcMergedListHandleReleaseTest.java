package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;

/**
 * {@code ResultExtractor.toMergedList} reads the rows into a dataset that only the extractor can reach. When merging
 * fails, the JDBC handles in that dataset must be freed, while a successful merge hands them to the entities.
 */
public class JdbcMergedListHandleReleaseTest extends TestBase {

    public static class MergeItem {
        @Id
        private Long id;
        private String name;
        private java.sql.Array tags;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }

        public java.sql.Array getTags() {
            return tags;
        }

        public void setTags(final java.sql.Array tags) {
            this.tags = tags;
        }
    }

    private static ResultSet oneRow(final java.sql.Array tags) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(3);
        when(metadata.getColumnLabel(1)).thenReturn("id");
        when(metadata.getColumnLabel(2)).thenReturn("name");
        when(metadata.getColumnLabel(3)).thenReturn("tags");
        when(metadata.getColumnName(1)).thenReturn("id");
        when(metadata.getColumnName(2)).thenReturn("name");
        when(metadata.getColumnName(3)).thenReturn("tags");
        when(rs.next()).thenReturn(true, false);
        when(rs.getLong(1)).thenReturn(7L);
        when(rs.getObject(1)).thenReturn(7L);
        when(rs.getString(2)).thenReturn("seven");
        when(rs.getObject(2)).thenReturn("seven");
        when(rs.getArray(3)).thenReturn(tags);
        when(rs.getObject(3)).thenReturn(tags);
        return rs;
    }

    @Test
    public void failedMergeByIdPropertyFreesTheReadHandles() throws SQLException {
        final java.sql.Array tags = mock(java.sql.Array.class);
        final ResultSet rs = oneRow(tags);

        assertThrows(RuntimeException.class, () -> Jdbc.ResultExtractor.toMergedList(MergeItem.class, "noSuchProperty").apply(rs));

        verify(tags).free();
    }

    @Test
    public void failedMergeByCompositeKeyFreesTheReadHandles() throws SQLException {
        final java.sql.Array tags = mock(java.sql.Array.class);
        final ResultSet rs = oneRow(tags);

        assertThrows(RuntimeException.class, () -> Jdbc.ResultExtractor.toMergedList(MergeItem.class, List.of("id", "noSuchProperty")).apply(rs));

        verify(tags).free();
    }

    @Test
    public void successfulMergeHandsTheHandleToTheEntity() throws SQLException {
        final java.sql.Array tags = mock(java.sql.Array.class);
        final ResultSet rs = oneRow(tags);

        final List<MergeItem> merged = Jdbc.ResultExtractor.toMergedList(MergeItem.class).apply(rs);

        assertEquals(1, merged.size());
        assertEquals(7L, merged.get(0).getId());
        assertSame(tags, merged.get(0).getTags());
        verify(tags, never()).free();
    }
}
