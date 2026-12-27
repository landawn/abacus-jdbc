package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Blob;
import java.sql.SQLException;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.dao.ReadOnlyCrudDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyCrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.UncheckedReadOnlyCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedReadOnlyCrudJoinEntityHelper;

@Tag("2025")
class BatchJoinDeliveryTest extends DaoImplAnnotatedQueryTestSupport {
    @Table("joined_document")
    @lombok.Data
    public static class Document {
        @Id
        private long id;
        private Blob payload;
        @JoinedBy("id=documentId")
        private List<Attachment> attachments;
    }

    @Table("joined_attachment")
    @lombok.Data
    public static class Attachment {
        private long documentId;
    }

    public interface Documents extends ReadOnlyCrudDao<Document, Long, Documents>, ReadOnlyCrudJoinEntityHelper<Document, Long, Documents> {
    }

    public interface UncheckedDocuments
            extends UncheckedReadOnlyCrudDao<Document, Long, UncheckedDocuments>, UncheckedReadOnlyCrudJoinEntityHelper<Document, Long, UncheckedDocuments> {
    }

    private Blob sourceRow() throws SQLException {
        final Blob payload = mock(Blob.class);
        when(columns.getColumnCount()).thenReturn(2);
        when(columns.getColumnLabel(2)).thenReturn("payload");
        when(rows.next()).thenReturn(true, false);
        when(rows.getLong(1)).thenReturn(1L);
        when(rows.getBlob(2)).thenReturn(payload);
        return payload;
    }

    @ParameterizedTest
    @ValueSource(strings = { "one", "several", "all" })
    void failedJoinFreesSourceBlobAndSuppressesCleanupFailure(final String selection) throws SQLException {
        final Documents dao = create(Documents.class);
        final Blob payload = sourceRow();
        final SQLException load = new SQLException("loading attachments");
        final SQLException cleanup = new SQLException("freeing payload");
        when(statement.executeQuery()).thenReturn(rows).thenThrow(load);
        doThrow(cleanup).when(payload).free();

        final SQLException failure = assertThrows(SQLException.class, () -> {
            switch (selection) {
                case "one" -> dao.batchGet(List.of(1L), Attachment.class);
                case "several" -> dao.batchGet(List.of(1L), null, List.of(Attachment.class));
                default -> dao.batchGet(List.of(1L), true);
            }
        });

        assertSame(load, failure);
        assertEquals(List.of(cleanup), List.of(failure.getSuppressed()));
        verify(payload).free();
    }

    @Test
    void uncheckedJoinFailureAlsoFreesTheSourceBlob() throws SQLException {
        final UncheckedDocuments dao = create(UncheckedDocuments.class);
        final Blob payload = sourceRow();
        when(statement.executeQuery()).thenReturn(rows).thenThrow(new SQLException("loading attachments"));

        assertThrows(UncheckedSQLException.class, () -> dao.batchGet(List.of(1L), true));
        verify(payload).free();
    }

    @Test
    void fatalCleanupTakesPrecedenceOverJoinFailure() throws SQLException {
        final Documents dao = create(Documents.class);
        final Blob payload = sourceRow();
        final SQLException load = new SQLException("loading attachments");
        final InternalError fatal = new InternalError("freeing payload");
        when(statement.executeQuery()).thenReturn(rows).thenThrow(load);
        doThrow(fatal).when(payload).free();

        assertSame(fatal, assertThrows(InternalError.class, () -> dao.batchGet(List.of(1L), true)));
        assertEquals(List.of(load), List.of(fatal.getSuppressed()));
        verify(payload).free();
    }

    @Test
    void successfulJoinDeliversSourceBlob() throws SQLException {
        final Documents dao = create(Documents.class);
        final Blob payload = sourceRow();

        assertSame(payload, dao.batchGet(List.of(1L), true).getFirst().getPayload());
        verify(payload, never()).free();
    }

    @Test
    void manualBatchDoesNotTransferOwnership() throws SQLException {
        final Document manual = new Document();
        final Blob borrowed = mock(Blob.class);
        manual.setPayload(borrowed);

        assertThrows(SQLException.class, () -> BatchProjection.loadJoins(List.of(manual), documents -> {
            throw new SQLException("loading attachments");
        }));
        verify(borrowed, never()).free();
    }
}
