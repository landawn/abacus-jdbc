package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.sql.Blob;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.annotation.Type.Scope;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedDao;
import com.landawn.abacus.jdbc.dao.UncheckedDaoBase;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateDao;
import com.landawn.abacus.jdbc.dao.UncheckedReadOnlyDao;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.util.EntityId;

public class BatchProjectionReviewFixesTest extends TestBase {

    public record Item(@Id byte[] key, @Id int line, String text) {
    }

    interface ItemDao extends CrudDao<Item, EntityId, ItemDao> {
    }

    public record Document(@Id String id, Blob content) {
    }

    public static final class ClobReaderBean {
        @Id
        public Long id;
        @Type(name = "Clob", scope = Scope.PERSISTENCE)
        public Reader body;
    }

    public static final class BlobOptionalStreamBean {
        @Id
        public Long id;
        @Type(name = "Blob", scope = Scope.PERSISTENCE)
        public Optional<InputStream> data;
    }

    public static final class BlobListBean {
        @Id
        public Long id;
        @Type(name = "Blob", scope = Scope.PERSISTENCE)
        public List<Blob> blobs;
    }

    public static final class BlobArrayBean {
        @Id
        public Long id;
        @Type(name = "Blob", scope = Scope.PERSISTENCE)
        public Blob[] blobs;
    }

    public static final class PlainStreamAndMaterializedClobBean {
        @Id
        public Long id;
        public Reader reader;
        public InputStream stream;
        @Type(name = "Clob", scope = Scope.PERSISTENCE)
        public String text;
    }

    public static final class MovedHandlesBean {
        @Id
        public Long id;
        public Blob original;
        public Closeable closeable;
        public List<Reader> readers;
        public InputStream[] streams;
        public List<Optional<Blob>> optionalBlobs;
    }

    interface UncheckedPlainDao extends UncheckedDao<Document, UncheckedPlainDao> {
    }

    interface UncheckedRoDao extends UncheckedReadOnlyDao<Document, UncheckedRoDao> {
    }

    interface UncheckedAppendDao extends UncheckedNonUpdateDao<Document, UncheckedAppendDao> {
    }

    private static <T, TD extends UncheckedDaoBase<T, TD>> Class<TD> acceptUncheckedRoot(final UncheckedDaoBase<T, TD> dao) {
        return dao.targetEntityClass() == null ? null : null;
    }

    // F020: UncheckedDaoBase is public and accessible from outside com.landawn.abacus.jdbc.dao.
    @Test
    @SuppressWarnings("deprecation")
    public void testUncheckedDaoBaseIsPublicRoot() {
        final UncheckedPlainDao plain = mock(UncheckedPlainDao.class);
        final UncheckedRoDao ro = mock(UncheckedRoDao.class);
        final UncheckedAppendDao append = mock(UncheckedAppendDao.class);

        final UncheckedDaoBase<Document, UncheckedPlainDao> r1 = plain;
        final UncheckedDaoBase<Document, UncheckedRoDao> r2 = ro;
        final UncheckedDaoBase<Document, UncheckedAppendDao> r3 = append;
        assertNull(acceptUncheckedRoot(r1));
        assertNull(acceptUncheckedRoot(r2));
        assertNull(acceptUncheckedRoot(r3));
        assertSame(plain, r1);
        assertSame(ro, r2);
        assertSame(append, r3);
    }

    // F069: mayReadHandles recognizes dbType handles mapped to LOB streams and locator containers.
    @Test
    public void testMayReadHandles_DbTypeStreamsAndContainers() {
        assertTrue(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(ClobReaderBean.class)));
        assertTrue(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(ClobReaderBean.class), List.of("body")));
        assertFalse(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(ClobReaderBean.class), List.of("id")));

        assertTrue(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(BlobOptionalStreamBean.class)));
        assertTrue(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(BlobOptionalStreamBean.class), List.of("data")));

        assertTrue(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(BlobListBean.class)));
        assertTrue(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(BlobListBean.class), List.of("blobs")));

        assertTrue(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(BlobArrayBean.class)));
        assertTrue(BatchProjection.mayReadHandles(ParserUtil.getBeanInfo(BlobArrayBean.class), List.of("blobs")));

        final BeanInfo plainInfo = ParserUtil.getBeanInfo(PlainStreamAndMaterializedClobBean.class);
        assertFalse(BatchProjection.mayReadHandles(plainInfo));
        assertFalse(BatchProjection.mayReadHandles(plainInfo, List.of("reader", "stream", "text")));
    }

    // F070: Handles.deliver retains handles moved into Closeable, List<Reader>, InputStream[], and List<Optional<Blob>>.
    @Test
    public void testHandlesDeliver_RetainsMovedHandlesInCloseableStreamAndHolderContainers() throws SQLException, IOException {
        final ItemDao dao = mock(ItemDao.class);
        final BeanInfo info = ParserUtil.getBeanInfo(MovedHandlesBean.class);
        final PropInfo idProp = info.getPropInfo("id");
        final PropInfo originalProp = info.getPropInfo("original");

        final Reader retainedReader = mock(Reader.class);
        final InputStream retainedStream = mock(InputStream.class);
        final Closeable retainedCloseable = mock(Closeable.class);
        final Blob retainedOptionalBlob = mock(Blob.class);
        final Blob discardedBlob = mock(Blob.class);

        final MovedHandlesBean kept = new MovedHandlesBean();
        kept.id = 1L;
        kept.closeable = retainedCloseable;
        kept.readers = List.of(retainedReader);
        kept.streams = new InputStream[] { retainedStream };
        kept.optionalBlobs = List.of(Optional.of(retainedOptionalBlob));

        final MovedHandlesBean dropped = new MovedHandlesBean();
        dropped.id = 2L;
        dropped.original = discardedBlob;

        final BatchProjection.Handles handles = new BatchProjection.Handles();
        try (BatchProjection scope = new BatchProjection(dao, info, new PropInfo[] { idProp }, new BatchProjection.Handles())) {
            final PropInfo[] layout = { idProp, originalProp };
            final BatchProjection.Row r1 = BatchProjection.beginRow(info, layout, null);
            assertNotNull(r1);
            r1.read(0, 1L);
            r1.handle(originalProp, retainedCloseable, true);
            r1.handle(originalProp, retainedReader, true);
            r1.handle(originalProp, retainedStream, true);
            r1.handle(originalProp, retainedOptionalBlob, true);
            r1.finish(kept);

            final BatchProjection.Row r2 = BatchProjection.beginRow(info, layout, null);
            assertNotNull(r2);
            r2.read(0, 2L);
            r2.read(1, discardedBlob);
            r2.finish(dropped);

            handles.capture(scope, List.of(kept, dropped));
        }

        handles.deliver(List.of(kept));

        verify(retainedCloseable, never()).close();
        verify(retainedReader, never()).close();
        verify(retainedStream, never()).close();
        verify(retainedOptionalBlob, never()).free();
        verify(discardedBlob, times(1)).free();
    }

    // F071: ID-less projections still track owned handles and release them on close without delivery.
    @Test
    public void testBeginRow_IdLessProjectionStillTracksAndFreesHandles() throws SQLException {
        final ItemDao dao = mock(ItemDao.class);
        final BeanInfo docBean = ParserUtil.getBeanInfo(Document.class);
        final PropInfo idProp = docBean.getPropInfo("id");
        final PropInfo contentProp = docBean.getPropInfo("content");
        final Blob blob = mock(Blob.class);
        final Document doc = new Document(null, blob);

        final BatchProjection scope = new BatchProjection(dao, docBean, new PropInfo[] { idProp }, new BatchProjection.Handles());
        try (BatchProjection.Handles handles = new BatchProjection.Handles()) {
            try (scope) {
                final BatchProjection.Row row = BatchProjection.beginRow(docBean, new PropInfo[] { contentProp }, null);
                assertNotNull(row);
                assertSame(blob, row.read(0, blob));
                row.finish(doc);
                handles.capture(scope, List.of(doc));
            }
            assertNull(scope.idOf(doc));
        }

        verify(blob, times(1)).free();
    }

    // A read that fails before delivery frees the captured handles. Only a VM error raised by that replaces the read's failure.
    @Test
    public void testHandlesUse_ReleasesAfterAFailedReadAndPrefersAVmError() throws SQLException {
        for (final boolean vmError : new boolean[] { false, true }) {
            final BeanInfo docBean = ParserUtil.getBeanInfo(Document.class);
            final Blob blob = mock(Blob.class);
            final Throwable releaseFailure = vmError ? new InternalError("release") : new SQLException("release");
            doThrow(releaseFailure).when(blob).free();
            final SQLException readFailure = new SQLException("read");

            final Throwable thrown = assertThrows(Throwable.class, () -> BatchProjection.Handles.use(handles -> {
                try (var scope = new BatchProjection(mock(ItemDao.class), docBean, new PropInfo[] { docBean.getPropInfo("id") }, handles)) {
                    final BatchProjection.Row row = BatchProjection.beginRow(docBean, new PropInfo[] { docBean.getPropInfo("content") }, null);
                    row.read(0, blob);
                    final Document doc = new Document("a", blob);
                    row.finish(doc);
                    handles.capture(scope, List.of(doc));
                }
                throw readFailure;
            }));

            assertSame(vmError ? releaseFailure : readFailure, thrown);
            verify(blob, times(1)).free();
        }
    }

    // F072: Nested scopes with the same BeanInfo but different ID layouts must not cross-publish IDs.
    @Test
    public void testNestedScopesWithDifferentIdsDoNotLeakIdArrayToOuter() {
        final ItemDao dao = mock(ItemDao.class);
        final BeanInfo bean = ParserUtil.getBeanInfo(Item.class);
        final PropInfo key = bean.getPropInfo("key");
        final PropInfo line = bean.getPropInfo("line");
        final Item item = new Item(new byte[] { 1, 2 }, 7, "x");

        final BatchProjection outer = new BatchProjection(dao, bean, new PropInfo[] { key, line }, new BatchProjection.Handles());
        final BatchProjection inner = new BatchProjection(dao, bean, new PropInfo[] { line, key }, new BatchProjection.Handles());
        try (outer;
             inner) {
            final BatchProjection.Row row = BatchProjection.beginRow(bean, new PropInfo[] { line, key }, null);
            assertNotNull(row);
            row.read(0, 7);
            row.read(1, new byte[] { 1, 2 });
            row.finish(item);
        }

        assertNull(outer.idOf(item));
        final Object[] innerIds = inner.idOf(item);
        assertNotNull(innerIds);
        assertEquals(7, innerIds[0]);
    }

    // F072 companion: different sized ID arrays also stay isolated.
    @Test
    public void testNestedScopesWithDifferentIdLengthsStayIsolated() {
        final ItemDao dao = mock(ItemDao.class);
        final BeanInfo bean = ParserUtil.getBeanInfo(Item.class);
        final PropInfo key = bean.getPropInfo("key");
        final PropInfo line = bean.getPropInfo("line");
        final Item item = new Item(new byte[] { 3 }, 9, "y");

        final BatchProjection outer = new BatchProjection(dao, bean, new PropInfo[] { key, line }, new BatchProjection.Handles());
        final BatchProjection inner = new BatchProjection(dao, bean, new PropInfo[] { key }, new BatchProjection.Handles());
        try (outer;
             inner) {
            final BatchProjection.Row row = BatchProjection.beginRow(bean, new PropInfo[] { key }, null);
            assertNotNull(row);
            row.read(0, new byte[] { 3 });
            row.finish(item);
        }

        assertNull(outer.idOf(item));
        assertNotNull(inner.idOf(item));
        assertEquals(1, inner.idOf(item).length);
    }

    @Test
    public void testHandlesDeliver_SkipsNullRowsSafely() {
        final BatchProjection.Handles handles = new BatchProjection.Handles();
        assertThrows(NullPointerException.class, () -> handles.capture(null, null));
    }
}
