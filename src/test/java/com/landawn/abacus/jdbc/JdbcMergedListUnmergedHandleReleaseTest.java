package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.util.Holder;
import com.landawn.abacus.util.u;

/**
 * {@code ResultExtractor.toMergedList} keeps one value per entity property, so a row that repeats an entity id can leave
 * its JDBC handle in the intermediate dataset only. A successful merge must free such handles and keep those the merged
 * entities hold.
 */
public class JdbcMergedListUnmergedHandleReleaseTest extends TestBase {

    public static class Parent {
        @Id
        private Long id;
        private java.sql.Array tags;
        private List<Child> children;
        private Child primary;

        public Child getPrimary() {
            return primary;
        }

        public void setPrimary(final Child primary) {
            this.primary = primary;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public java.sql.Array getTags() {
            return tags;
        }

        public void setTags(final java.sql.Array tags) {
            this.tags = tags;
        }

        public List<Child> getChildren() {
            return children;
        }

        public void setChildren(final List<Child> children) {
            this.children = children;
        }
    }

    @Table(name = "child", alias = "ch")
    public static class Child {
        @Id
        private Long id;
        private java.sql.Array data;
        private List<Grand> grands;

        public List<Grand> getGrands() {
            return grands;
        }

        public void setGrands(final List<Grand> grands) {
            this.grands = grands;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public java.sql.Array getData() {
            return data;
        }

        public void setData(final java.sql.Array data) {
            this.data = data;
        }
    }

    @lombok.Data
    public static class Grand {
        @Id
        private Long id;
        private java.sql.Array data;
    }

    public static class OptionalParent {
        @Id
        private Long id;
        private Optional<java.sql.Array> tags;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Optional<java.sql.Array> getTags() {
            return tags;
        }

        public void setTags(final Optional<java.sql.Array> tags) {
            this.tags = tags;
        }
    }

    // The dataset holds raw arrays. Only the setter introduces the holder.
    public static class WrappingParent {
        @Id
        private Long id;
        private Optional<Object> storedTags;
        private int extraReads;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Object getTags() {
            return storedTags;
        }

        public void setTags(final Object value) {
            storedTags = Optional.ofNullable(value);
        }

        public String getExtra() {
            extraReads++;
            throw new IllegalStateException("not loaded");
        }

        public void setExtra(final String unused) {
            throw new IllegalStateException("not selected");
        }
    }

    public static class NestedHolders extends WrappingParent {
        @Override
        public void setTags(final Object value) {
            super.setTags(Holder.of(u.Nullable.of(u.Optional.of(value))));
        }
    }

    /** Rows of {@code id, tags} or, with children, {@code id, tags, children.id, children.data}. */
    private static ResultSet rows(final Object[]... rows) throws SQLException {
        return labeledRows(new String[] { "id", "tags", "children.id", "children.data" }, rows);
    }

    private static ResultSet labeledRows(final String[] labels, final Object[]... rows) throws SQLException {
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        final int columnCount = rows[0].length;
        when(rs.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(columnCount);
        for (int i = 0; i < columnCount; i++) {
            when(metadata.getColumnLabel(i + 1)).thenReturn(labels[i]);
            when(metadata.getColumnName(i + 1)).thenReturn(labels[i]);
        }
        final int[] cursor = { -1 };
        when(rs.next()).thenAnswer(invocation -> ++cursor[0] < rows.length);
        when(rs.getObject(anyInt())).thenAnswer(invocation -> rows[cursor[0]][(Integer) invocation.getArgument(0) - 1]);
        when(rs.getLong(anyInt())).thenAnswer(invocation -> (Long) rows[cursor[0]][(Integer) invocation.getArgument(0) - 1]);
        when(rs.getArray(anyInt())).thenAnswer(invocation -> rows[cursor[0]][(Integer) invocation.getArgument(0) - 1]);
        return rs;
    }

    @Test
    void aTypedOptionalReleasesOnlyTheDisplacedHandle() throws SQLException {
        final java.sql.Array first = mock(java.sql.Array.class);
        final java.sql.Array second = mock(java.sql.Array.class);
        final ResultSet rs = rows(new Object[] { 7L, first }, new Object[] { 7L, second });

        final var merged = Jdbc.ResultExtractor.toMergedList(OptionalParent.class).apply(rs);
        assertEquals(1, merged.size());
        final java.sql.Array kept = merged.get(0).getTags().orElseThrow();
        assertTrue(kept == first || kept == second);
        verify(kept == first ? second : first).free();
        verify(kept, never()).free();
    }

    @Test
    void aSetterMayWrapTheRetainedHandleAndUnrelatedComputedGettersAreNeverInvoked() throws SQLException {
        final java.sql.Array first = mock(java.sql.Array.class);
        final java.sql.Array second = mock(java.sql.Array.class);
        final ResultSet rs = rows(new Object[] { 7L, first }, new Object[] { 7L, second });

        final var merged = Jdbc.ResultExtractor.toMergedList(WrappingParent.class, "id").apply(rs);
        assertEquals(1, merged.size());
        assertEquals(0, merged.get(0).extraReads);
        final java.sql.Array kept = (java.sql.Array) ((Optional<?>) merged.get(0).getTags()).orElseThrow();
        assertTrue(kept == first || kept == second);
        verify(kept == first ? second : first).free();
        verify(kept, never()).free();
    }

    @Test
    void nestedHoldersProtectTheSameHandleAcrossEntities() throws SQLException {
        final java.sql.Array shared = mock(java.sql.Array.class);
        final java.sql.Array other = mock(java.sql.Array.class);
        final ResultSet rs = rows(new Object[] { 7L, shared }, new Object[] { 7L, other }, new Object[] { 8L, shared });

        final var merged = Jdbc.ResultExtractor.toMergedList(NestedHolders.class, "id").apply(rs);
        assertEquals(2, merged.size());
        for (final NestedHolders parent : merged) {
            final Holder<?> holder = (Holder<?>) ((Optional<?>) parent.getTags()).orElseThrow();
            final Object handle = ((u.Optional<?>) ((u.Nullable<?>) holder.value()).orElseNull()).orElseNull();
            verify((java.sql.Array) handle, never()).free();
        }
        verify(shared, never()).free();
    }

    @Test
    void aFailedMergeReleasesWrappedHandlesOnce() throws SQLException {
        final java.sql.Array shared = mock(java.sql.Array.class);
        final ResultSet rs = rows(new Object[] { 7L, shared }, new Object[] { 8L, shared });
        final var extractor = Jdbc.ResultExtractor.toMergedList(OptionalParent.class, "missing");
        assertThrows(RuntimeException.class, () -> extractor.apply(rs));
        verify(shared).free();
    }

    @Test
    void aFailedFreeAlsoReleasesWrappedHandlesOfUndeliveredEntities() throws SQLException {
        final java.sql.Array first = mock(java.sql.Array.class);
        final java.sql.Array second = mock(java.sql.Array.class);
        final SQLException failure = new SQLException("free");
        doThrow(failure).when(first).free();
        doThrow(failure).when(second).free();
        final ResultSet rs = rows(new Object[] { 7L, first }, new Object[] { 7L, second });
        assertSame(failure, assertThrows(SQLException.class, () -> Jdbc.ResultExtractor.toMergedList(OptionalParent.class).apply(rs)));
        verify(first).free();
        verify(second).free();
    }

    @Test
    void aHandleReplacedByARepeatedIdIsFreed() throws SQLException {
        final java.sql.Array first = mock(java.sql.Array.class);
        final java.sql.Array second = mock(java.sql.Array.class);
        final ResultSet rs = rows(new Object[] { 7L, first }, new Object[] { 7L, second });

        final List<Parent> merged = Jdbc.ResultExtractor.toMergedList(Parent.class).apply(rs);

        assertEquals(1, merged.size());
        final java.sql.Array kept = merged.get(0).getTags();
        assertTrue(kept == first || kept == second);
        final java.sql.Array dropped = kept == first ? second : first;
        // Before the fix the handle the entity lost was never freed.
        verify(dropped).free();
        verify(kept, never()).free();
    }

    @Test
    void everyMergeOverloadFreesTheReplacedHandle() throws SQLException {
        for (int overload = 0; overload < 2; overload++) {
            final java.sql.Array first = mock(java.sql.Array.class);
            final java.sql.Array second = mock(java.sql.Array.class);
            final ResultSet rs = rows(new Object[] { 7L, first }, new Object[] { 7L, second });

            final List<Parent> merged = (overload == 0 ? Jdbc.ResultExtractor.toMergedList(Parent.class, "id")
                    : Jdbc.ResultExtractor.toMergedList(Parent.class, List.of("id"))).apply(rs);

            assertEquals(1, merged.size());
            final java.sql.Array kept = merged.get(0).getTags();
            verify(kept == first ? second : first).free();
            verify(kept, never()).free();
        }
    }

    @Test
    void handlesOfDistinctEntitiesAreKept() throws SQLException {
        final java.sql.Array first = mock(java.sql.Array.class);
        final java.sql.Array second = mock(java.sql.Array.class);
        final ResultSet rs = rows(new Object[] { 7L, first }, new Object[] { 8L, second });

        final List<Parent> merged = Jdbc.ResultExtractor.toMergedList(Parent.class).apply(rs);

        assertEquals(2, merged.size());
        verify(first, never()).free();
        verify(second, never()).free();
    }

    @Test
    void aSharedHandleThatAnEntityStillHoldsIsKept() throws SQLException {
        final java.sql.Array shared = mock(java.sql.Array.class);
        final ResultSet rs = rows(new Object[] { 7L, shared }, new Object[] { 7L, shared });

        final List<Parent> merged = Jdbc.ResultExtractor.toMergedList(Parent.class).apply(rs);

        assertSame(shared, merged.get(0).getTags());
        verify(shared, never()).free();
    }

    @Test
    void tableAliasRetainsTheHandleDeliveredToASingleBeanProperty() throws SQLException {
        final java.sql.Array data = mock(java.sql.Array.class);
        final ResultSet rs = labeledRows(new String[] { "id", "ch.id", "ch.data" }, new Object[] { 7L, 10L, data }, new Object[] { 7L, 10L, data });
        final List<Parent> merged = Jdbc.ResultExtractor.toMergedList(Parent.class).apply(rs);
        assertEquals(1, merged.size());
        assertSame(data, merged.getFirst().getPrimary().getData());
        verify(data, never()).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "children.grand", "children.grands" })
    void multiLevelPathsRetainTheDeliveredHandles(final String path) throws SQLException {
        final java.sql.Array first = mock(java.sql.Array.class);
        final java.sql.Array second = mock(java.sql.Array.class);
        final ResultSet rs = labeledRows(new String[] { "id", "children.id", path + ".id", path + ".data" }, new Object[] { 7L, 10L, 1L, first },
                new Object[] { 7L, 10L, 2L, second });
        final List<Parent> merged = Jdbc.ResultExtractor.toMergedList(Parent.class).apply(rs);
        assertEquals(1, merged.size());
        final List<Child> children = merged.getFirst().getChildren();
        final List<java.sql.Array> handles = children.getFirst().getGrands().stream().map(Grand::getData).toList();
        assertEquals(List.of(first, second), handles);
        verify(first, never()).free();
        verify(second, never()).free();
    }

    @Test
    void handlesHeldByNestedEntitiesAreKept() throws SQLException {
        final java.sql.Array parentFirst = mock(java.sql.Array.class);
        final java.sql.Array parentSecond = mock(java.sql.Array.class);
        final java.sql.Array childTen = mock(java.sql.Array.class);
        final java.sql.Array childEleven = mock(java.sql.Array.class);
        final ResultSet rs = rows(new Object[] { 7L, parentFirst, 10L, childTen }, new Object[] { 7L, parentSecond, 11L, childEleven });

        final List<Parent> merged = Jdbc.ResultExtractor.toMergedList(Parent.class).apply(rs);

        assertEquals(1, merged.size());
        final Parent parent = merged.get(0);
        final List<java.sql.Array> childData = new ArrayList<>();
        for (final Child child : parent.getChildren()) {
            childData.add(child.getData());
        }
        assertEquals(Set.of(childTen, childEleven), Set.copyOf(childData));
        verify(childTen, never()).free();
        verify(childEleven, never()).free();
        final java.sql.Array kept = parent.getTags();
        verify(kept, never()).free();
        verify(kept == parentFirst ? parentSecond : parentFirst).free();
    }

    @Test
    void aFailedFreeReleasesEveryHandleAndIsReported() throws SQLException {
        final java.sql.Array first = mock(java.sql.Array.class);
        final java.sql.Array second = mock(java.sql.Array.class);
        final java.sql.Array other = mock(java.sql.Array.class);
        final SQLException freeFailure = new SQLException("free");
        doThrow(freeFailure).when(first).free();
        doThrow(freeFailure).when(second).free();
        final ResultSet rs = rows(new Object[] { 7L, first }, new Object[] { 7L, second }, new Object[] { 8L, other });

        assertSame(freeFailure, assertThrows(SQLException.class, () -> Jdbc.ResultExtractor.toMergedList(Parent.class).apply(rs)));
        // The entities are not delivered, so nothing can free their handles later. Each handle is freed once.
        verify(first).free();
        verify(second).free();
        verify(other).free();
    }
}
