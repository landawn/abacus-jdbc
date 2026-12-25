package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.sql.Blob;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.AbstractList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.util.Triple;
import com.landawn.abacus.util.Tuple;

@Tag("base-test")
class BatchProjectionReadScopeTest {
    public record Document(@Id long id, Blob content) {
    }

    public record Keyed(@Id Object key) {
    }

    interface DocumentDao extends CrudDao<Document, Long, DocumentDao> {
    }

    private final BeanInfo bean = ParserUtil.getBeanInfo(Document.class);
    private final PropInfo content = bean.getPropInfo("content");

    @Test
    void nestedCollectionFailureReleasesOnlyItsOwnRowsAndRestoresTheParentCursor() throws SQLException {
        final ResultSet parent = mock(ResultSet.class);
        final ResultSet child = mock(ResultSet.class);
        final Blob discarded = mock(Blob.class);
        final Blob delivered = mock(Blob.class);
        try (var handles = new BatchProjection.Handles();
             var scope = new BatchProjection(null, bean, new PropInfo[0], handles)) {
            final BatchProjection.ReadScope outer = BatchProjection.beginRead(parent);
            assertNull(BatchProjection.beginCollection(parent));
            final BatchProjection.ReadScope inner = BatchProjection.beginCollection(child);
            assertNotNull(inner);
            final BatchProjection.Row incomplete = BatchProjection.beginRow(bean, new PropInfo[] { content }, null);
            incomplete.read(0, discarded);
            incomplete.abort();
            inner.finish(new SQLException("failed to read the next column"));
            inner.finish(null);
            assertNull(BatchProjection.beginCollection(parent));

            final BatchProjection.Row valid = BatchProjection.beginRow(bean, new PropInfo[] { content }, null);
            final Document result = new Document(5L, (Blob) valid.read(0, delivered));
            valid.finish(result);
            outer.finish(null);
            handles.capture(scope, List.of(result));
            handles.deliver(List.of(result));
        }

        verify(discarded).free();
        verify(delivered, never()).free();
        assertNull(BatchProjection.beginCollection(parent));
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void deliveryReleasesALocatorOnlyWhenItCanVerifyThatTheRowDroppedIt(final boolean readable) throws SQLException {
        final Blob locator = mock(Blob.class);
        final Document doc = new Document(1L, locator);
        final List<Document> delivered = new AbstractList<>() {
            @Override
            public Document get(final int index) {
                if (!readable) {
                    throw new IllegalStateException("delivery view unavailable");
                }
                return new Document(doc.id(), null);
            }

            @Override
            public int size() {
                return 1;
            }
        };
        try (var handles = new BatchProjection.Handles();
             var scope = new BatchProjection(null, bean, new PropInfo[0], handles)) {
            final BatchProjection.Row row = BatchProjection.beginRow(bean, new PropInfo[] { content }, null);
            row.handle(content, locator, true);
            row.finish(doc);
            handles.capture(scope, List.of(doc));
            handles.deliver(delivered, true);
        }
        verify(locator, readable ? times(1) : never()).free();
    }

    @Test
    void abortedDirectMapperReleasesOnlyHandlesStillOwnedByTheRow() throws SQLException {
        final Blob owned = mock(Blob.class);
        final Blob borrowed = mock(Blob.class);
        final Blob transferred = mock(Blob.class);
        try (var handles = new BatchProjection.Handles();
             var scope = new BatchProjection(null, bean, new PropInfo[0], handles)) {
            final BatchProjection.Row row = BatchProjection.beginRow(bean, new PropInfo[] { content }, null);
            row.handle(content, owned, true);
            row.handle(content, borrowed, false);
            row.handle(content, transferred, true);
            row.untrack(transferred);
            row.abort();
            row.abort();
            verify(owned, never()).free();
        }

        verify(owned).free();
        verify(borrowed, never()).free();
        verify(transferred, never()).free();
    }

    @Test
    void arrayKeysRetainTheOriginalSetAndBinaryComponentsAcrossNestedReads() {
        final BeanInfo keyed = ParserUtil.getBeanInfo(Keyed.class);
        final PropInfo[] fields = { keyed.getPropInfo("key") };
        final Set<String> labels = new LinkedHashSet<>(List.of("a", "b"));
        final byte[] bytes = { 5, 7 };
        final Object[] key = { labels, bytes };
        try (var handles = new BatchProjection.Handles();
             var outer = new BatchProjection(null, keyed, fields, handles);
             var unrelated = new BatchProjection(null, bean, new PropInfo[0], handles);
             var inner = new BatchProjection(null, keyed, new PropInfo[0], handles)) {
            final BatchProjection.Row row = BatchProjection.beginRow(keyed, fields, null);
            final Keyed record = new Keyed(row.read(0, key));
            row.finish(record);
            labels.clear();
            bytes[0] = 0;
            key[1] = null;

            assertSame(key, record.key());
            assertArrayEquals(new Object[] { Set.of("a", "b"), new byte[] { 5, 7 } }, (Object[]) outer.idOf(record)[0]);
            assertArrayEquals(outer.idOf(record), inner.idOf(record));
            assertNull(unrelated.idOf(record));
        }
    }

    @Test
    void cacheInspectionDistinguishesAnErasedResultFromKnownRowTypesWithoutConsumingLazyValues() {
        final DocumentDao delegate = mock(DocumentDao.class);
        final Document doc = new Document(1L, null);
        final Iterable<Document> lazy = () -> {
            throw new AssertionError("cache inspection must not iterate a lazy source");
        };
        try (var handles = new BatchProjection.Handles();
             var scope = new BatchProjection(null, bean, new PropInfo[0], handles)) {
            assertFalse(BatchProjection.isReading(delegate, Keyed.class, Set.of(Object.class, Keyed.class)));
            assertTrue(BatchProjection.isReading(delegate, Keyed.class, Set.of(Record.class)));
            assertTrue(BatchProjection.containsRows(lazy));
            assertTrue(BatchProjection.containsRows(Map.of("rows", Tuple.of(doc, 7))));
            assertTrue(BatchProjection.containsRows(new Object[] { null, Triple.of("left", "middle", Map.entry("key", doc)) }));
            assertFalse(BatchProjection.containsRows(Map.of("summary", Tuple.of("total", 7))));
            assertFalse(BatchProjection.containsRows(new Object[] { null, List.of("no rows") }));
            Object nested = "value";
            for (int i = 0; i < 40; i++) {
                nested = List.of(nested);
            }
            // Beyond the inspection limit a cache hit cannot safely rule out an embedded row.
            assertTrue(BatchProjection.containsRows(nested));
        }
        assertFalse(BatchProjection.containsRows(lazy));
    }

    @Test
    void unknownProjectionFallsBackToAllPropertiesForHandleTracking() {
        assertFalse(BatchProjection.mayReadHandles(bean, List.of("id")));
        assertTrue(BatchProjection.mayReadHandles(bean, List.of("id", "payload_alias")));
        assertFalse(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(Count.class), List.of("total_alias")));
    }

    public record Count(int total) {
    }
}
