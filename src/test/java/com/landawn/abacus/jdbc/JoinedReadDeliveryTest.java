/*
 * Copyright (c) 2026, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Blob;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.stream.Stream;

@Tag("2025")
class JoinedReadDeliveryTest extends DaoImplAnnotatedQueryTestSupport {
    @Table("folder")
    @lombok.Data
    public static class Folder {
        @Id
        private long id;
        private Blob marker;
        @JoinedBy("id=folderId")
        private List<Entry> entries;
        @JoinedBy("id=folderId")
        private List<Note> notes;
    }

    @Table("folder_entry")
    @lombok.Data
    public static class Entry {
        private long folderId;
        private Blob content;
    }

    @Table("folder_note")
    @lombok.Data
    public static class Note {
        private long folderId;
        private Blob content;
    }

    public interface Folders extends ReadOnlyCrudDao<Folder, Long, Folders>, ReadOnlyCrudJoinEntityHelper<Folder, Long, Folders> {
    }

    public interface UncheckedFolders
            extends UncheckedReadOnlyCrudDao<Folder, Long, UncheckedFolders>, UncheckedReadOnlyCrudJoinEntityHelper<Folder, Long, UncheckedFolders> {
    }

    private void parents(final Blob first, final Blob second) throws SQLException {
        when(columns.getColumnCount()).thenReturn(2);
        when(columns.getColumnLabel(2)).thenReturn("marker");
        when(rows.next()).thenReturn(true, second != null, false);
        when(rows.getLong(1)).thenReturn(1L, 2L);
        when(rows.getBlob(2)).thenReturn(first, second);
    }

    private ResultSet children(final Blob first, final Blob second) throws SQLException {
        final ResultSet childRows = mock(ResultSet.class);
        final ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(childRows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(2);
        when(metadata.getColumnLabel(1)).thenReturn("folderId");
        when(metadata.getColumnLabel(2)).thenReturn("content");
        when(childRows.next()).thenReturn(true, second != null, false);
        when(childRows.getLong(1)).thenReturn(1L, 2L);
        when(childRows.getBlob(2)).thenReturn(first, second);
        return childRows;
    }

    private static Folder folder(final long id) {
        final Folder folder = new Folder();
        folder.setId(id);
        return folder;
    }

    @ParameterizedTest
    @ValueSource(strings = { "single", "batch", "ifAbsent" })
    void existingParentsReleaseChildrenReadBeforeTheCursorFails(final String method) throws SQLException {
        final Folders dao = create(Folders.class);
        final Folder first = folder(1);
        final Blob child = mock(Blob.class);
        final ResultSet entries = children(child, null);
        final SQLException read = new SQLException("second child");
        final SQLException cleanup = new SQLException("free child");
        when(statement.executeQuery()).thenReturn(entries);
        when(entries.next()).thenReturn(true).thenThrow(read);
        doThrow(cleanup).when(child).free();

        assertSame(read, assertThrows(SQLException.class, () -> {
            switch (method) {
                case "single" -> dao.loadJoinEntities(first, Entry.class);
                case "batch" -> dao.loadJoinEntities(List.of(first, folder(2)), "entries");
                default -> dao.loadJoinEntitiesIfAbsent(first, "entries");
            }
        }));
        assertEquals(List.of(cleanup), List.of(read.getSuppressed()));
        assertNull(first.getEntries());
        verify(child).free();
    }

    @Test
    void existingParentsReleaseUnmatchedChildrenOnlyOnceAndKeepSharedHandles() throws SQLException {
        final Folders dao = create(Folders.class);
        final Folder first = folder(1);
        final Folder second = folder(2);
        final Blob assigned = mock(Blob.class);
        final Blob borrowed = mock(Blob.class);
        final Blob unmatched = mock(Blob.class);
        second.setMarker(borrowed);
        final ResultSet entries = children(assigned, assigned);
        when(entries.next()).thenReturn(true, true, true, true, true, false);
        when(entries.getLong(1)).thenReturn(1L, 3L, 4L, 5L, 6L);
        when(entries.getBlob(2)).thenReturn(assigned, assigned, borrowed, unmatched, unmatched);
        when(statement.executeQuery()).thenReturn(entries);

        dao.loadJoinEntities(List.of(first, second), Entry.class);

        assertSame(assigned, first.getEntries().getFirst().getContent());
        assertTrue(second.getEntries().isEmpty());
        verify(assigned, never()).free();
        verify(borrowed, never()).free();
        verify(unmatched).free();
    }

    /** Loads both associations, entries first. */
    private static void loadBoth(final Folders dao, final String method, final Folder parent) throws SQLException {
        final List<String> names = List.of("entries", "notes");
        final List<Folder> parents = List.of(parent, folder(2));
        final Executor direct = Runnable::run;
        switch (method) {
            case "single" -> dao.loadJoinEntities(parent, names);
            case "batch" -> dao.loadJoinEntities(parents, names);
            case "all" -> dao.loadAllJoinEntities(parent);
            case "allBatch" -> dao.loadAllJoinEntities(parents);
            case "ifAbsent" -> dao.loadJoinEntitiesIfAbsent(parent, names);
            case "ifAbsentBatch" -> dao.loadJoinEntitiesIfAbsent(parents, names);
            case "executor" -> dao.loadJoinEntities(parent, names, direct);
            case "executorBatch" -> dao.loadJoinEntities(parents, names, direct);
            case "executorIfAbsent" -> dao.loadJoinEntitiesIfAbsent(parent, names, direct);
            case "executorIfAbsentBatch" -> dao.loadJoinEntitiesIfAbsent(parents, names, direct);
            default -> throw new IllegalArgumentException(method);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "single", "batch", "all", "allBatch", "ifAbsent", "ifAbsentBatch", "executor", "executorBatch", "executorIfAbsent",
            "executorIfAbsentBatch" })
    void aHandleAttachedByOneAssociationSurvivesTheOthers(final String method) throws SQLException {
        final Folders dao = create(Folders.class);
        // Attached first and echoed for an unmatched row afterwards, then the other way round.
        for (final boolean attachedFirst : new boolean[] { true, false }) {
            final Folder parent = folder(1);
            final Blob shared = mock(Blob.class);
            final Blob unmatched = mock(Blob.class);
            final ResultSet matching = children(shared, unmatched);
            final ResultSet stray = children(shared, unmatched);
            when(matching.getLong(1)).thenReturn(1L, 9L);
            when(stray.getLong(1)).thenReturn(8L, 9L);
            when(statement.executeQuery()).thenReturn(attachedFirst ? matching : stray, attachedFirst ? stray : matching);

            loadBoth(dao, method, parent);

            assertSame(shared, attachedFirst ? parent.getEntries().getFirst().getContent() : parent.getNotes().getFirst().getContent());
            verify(shared, never()).free();
            // The query for a single parent selects its children, so every row is attached.
            verify(unmatched, times(method.toLowerCase(Locale.ROOT).endsWith("batch") ? 1 : 0)).free();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "single", "batch", "all", "ifAbsent", "executor", "executorBatch" })
    void aFailedLaterAssociationKeepsAttachedHandlesAndReleasesTheRest(final String method) throws SQLException {
        final Folders dao = create(Folders.class);
        final Folder parent = folder(1);
        final Blob shared = mock(Blob.class);
        final Blob unmatched = mock(Blob.class);
        final Blob pending = mock(Blob.class);
        final ResultSet entries = children(shared, unmatched);
        final ResultSet notes = children(shared, pending);
        final SQLException failure = new SQLException("notes");
        when(entries.getLong(1)).thenReturn(1L, 9L);
        when(notes.next()).thenReturn(true, true).thenThrow(failure);
        when(statement.executeQuery()).thenReturn(entries, notes);

        assertSame(failure, assertThrows(SQLException.class, () -> loadBoth(dao, method, parent)));

        assertSame(shared, parent.getEntries().getFirst().getContent());
        verify(shared, never()).free();
        verify(unmatched, times(method.toLowerCase(Locale.ROOT).endsWith("batch") ? 1 : 0)).free();
        verify(pending).free();
    }

    @Test
    void parallelAssociationsWaitForEachOther() throws Exception {
        final Folder parent = folder(1);
        final Blob shared = mock(Blob.class);
        final Blob unmatched = mock(Blob.class);
        final Folders dao = create(Folders.class);
        final ResultSet matching = children(shared, null);
        final ResultSet stray = children(shared, unmatched);
        when(stray.getLong(1)).thenReturn(8L, 9L);
        final CountDownLatch strayRead = new CountDownLatch(1);
        final AtomicInteger order = new AtomicInteger();
        when(statement.executeQuery()).thenAnswer(ignored -> order.getAndIncrement() == 0 ? stray : matching);
        // The association that attaches the shared handle goes on only after the other one has read its rows.
        when(stray.next()).thenReturn(true, true).thenAnswer(ignored -> {
            strayRead.countDown();
            return false;
        });
        when(matching.next()).thenAnswer(ignored -> {
            assertTrue(strayRead.await(10, TimeUnit.SECONDS));
            verify(shared, never()).free();
            verify(unmatched, never()).free();
            return true;
        }).thenReturn(false);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            dao.loadJoinEntities(List.of(parent, folder(2)), List.of("entries", "notes"), executor);
        }

        final Blob attached = parent.getEntries().isEmpty() ? parent.getNotes().getFirst().getContent() : parent.getEntries().getFirst().getContent();
        assertSame(shared, attached);
        verify(shared, never()).free();
        verify(unmatched).free();
    }

    @Test
    void failedLaterChunkKeepsAnEarlierAttachmentToAnExistingParent() throws SQLException {
        final Folders dao = create(Folders.class);
        final List<Folder> owners = new ArrayList<>();
        for (int i = 1; i <= JdbcUtil.DEFAULT_BATCH_SIZE + 2; i++) {
            owners.add(folder(i));
        }
        final Blob shared = mock(Blob.class);
        final Blob pending = mock(Blob.class);
        final ResultSet first = children(shared, null);
        final ResultSet last = children(shared, pending);
        final SQLException failure = new SQLException("later chunk");
        when(last.next()).thenReturn(true, true).thenThrow(failure);
        when(statement.executeQuery()).thenReturn(first, last);

        assertSame(failure, assertThrows(SQLException.class, () -> dao.loadJoinEntities(owners, Entry.class)));
        assertSame(shared, owners.getFirst().getEntries().getFirst().getContent());
        assertNull(owners.getLast().getEntries());
        verify(shared, never()).free();
        verify(pending).free();
    }

    @Test
    void joinedReadReleasesParentAndEarlierChildrenWhenTheChildCursorFails() throws SQLException {
        final Folders dao = create(Folders.class);
        final Blob parent = mock(Blob.class);
        final Blob child = mock(Blob.class);
        parents(parent, null);
        final ResultSet entries = children(child, null);
        final SQLException failure = new SQLException("second child");
        when(entries.next()).thenReturn(true).thenThrow(failure);
        when(statement.executeQuery()).thenReturn(rows, entries);

        assertSame(failure, assertThrows(SQLException.class, () -> dao.get(1L, Entry.class)));
        verify(child).free();
        verify(parent).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "get", "getOrNull", "first", "only", "list" })
    void failedLoadsReleaseParent(final String method) throws SQLException {
        final Folders dao = create(Folders.class);
        final Blob parent = mock(Blob.class);
        parents(parent, null);
        final SQLException failure = new SQLException("child");
        when(statement.executeQuery()).thenReturn(rows).thenThrow(failure);

        assertSame(failure, assertThrows(SQLException.class, () -> {
            switch (method) {
                case "get" -> dao.get(1L, true);
                case "getOrNull" -> dao.getOrNull(1L, null, Entry.class);
                case "first" -> dao.findFirst(null, List.of(Entry.class), Filters.eq("id", 1L));
                case "only" -> dao.findOnlyOne(null, true, Filters.eq("id", 1L));
                default -> dao.list(null, Entry.class, Filters.eq("id", 1L));
            }
        }));
        verify(parent).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "get", "getOrNull", "first", "only", "list", "stream" })
    void uncheckedLoadsReleaseParent(final String method) throws SQLException {
        final UncheckedFolders dao = create(UncheckedFolders.class);
        final Blob parent = mock(Blob.class);
        parents(parent, null);
        when(statement.executeQuery()).thenReturn(rows).thenThrow(new SQLException("child"));

        assertThrows(UncheckedSQLException.class, () -> {
            switch (method) {
                case "get" -> dao.get(1L, Entry.class);
                case "getOrNull" -> dao.getOrNull(1L, true);
                case "first" -> dao.findFirst(null, true, Filters.eq("id", 1L));
                case "only" -> dao.findOnlyOne(null, Entry.class, Filters.eq("id", 1L));
                case "list" -> dao.list(null, List.of(Entry.class), Filters.eq("id", 1L));
                default -> dao.stream(null, Entry.class, Filters.eq("id", 1L)).toList();
            }
        });
        verify(parent).free();
    }

    @ParameterizedTest
    @ValueSource(strings = { "get", "batch", "list", "stream" })
    void laterFailureReleasesEarlierChildrenAndDeduplicatesAliases(final String method) throws SQLException {
        final Folders dao = create(Folders.class);
        final Blob parent = mock(Blob.class);
        final Blob child = mock(Blob.class);
        parents(parent, null);
        final ResultSet entries = children(child, parent);
        when(statement.executeQuery()).thenReturn(rows, entries).thenThrow(new SQLException("notes"));
        final List<Class<?>> types = List.of(Entry.class, Note.class);
        if ("stream".equals(method)) {
            assertThrows(UncheckedSQLException.class, () -> dao.stream(null, types, Filters.eq("id", 1L)).toList());
        } else {
            assertThrows(SQLException.class, () -> {
                switch (method) {
                    case "get" -> dao.get(1L, null, types);
                    case "batch" -> dao.batchGet(List.of(1L), null, types);
                    default -> dao.list(null, types, Filters.eq("id", 1L));
                }
            });
        }
        verify(parent).free();
        verify(child).free();
    }

    @Test
    void successfulGetReturnsBothHandles() throws SQLException {
        final Folders dao = create(Folders.class);
        final Blob parent = mock(Blob.class);
        final Blob child = mock(Blob.class);
        parents(parent, null);
        final ResultSet entries = children(child, null);
        when(statement.executeQuery()).thenReturn(rows, entries);
        final Folder loaded = dao.getOrNull(1L, Entry.class);
        assertSame(parent, loaded.getMarker());
        assertSame(child, loaded.getEntries().getFirst().getContent());
        verify(parent, never()).free();
        verify(child, never()).free();
    }

    @Test
    void partialStreamReleasesOnlyUndeliveredParentsAndTheirChildren() throws SQLException {
        final Folders dao = create(Folders.class);
        final Blob first = mock(Blob.class);
        final Blob firstChild = mock(Blob.class);
        final Blob second = mock(Blob.class);
        final Blob secondChild = mock(Blob.class);
        parents(first, second);
        final ResultSet entries = children(firstChild, secondChild);
        when(statement.executeQuery()).thenReturn(rows, entries);
        try (Stream<Folder> stream = dao.stream(null, Entry.class, Filters.gt("id", 0))) {
            final Folder delivered = stream.first().get();
            assertSame(first, delivered.getMarker());
            assertSame(firstChild, delivered.getEntries().getFirst().getContent());
        }
        verify(first, never()).free();
        verify(firstChild, never()).free();
        verify(second).free();
        verify(secondChild).free();
    }

    @Test
    void closingAfterHasNextReleasesEntireBatch() throws SQLException {
        final Folders dao = create(Folders.class);
        final Blob shared = mock(Blob.class);
        parents(shared, shared);
        final ResultSet entries = children(shared, shared);
        when(statement.executeQuery()).thenReturn(rows, entries);
        try (Stream<Folder> stream = dao.stream(null, Entry.class, Filters.gt("id", 0))) {
            assertTrue(Stream.iteratorWithoutCloseWarning(stream).hasNext());
        }
        verify(shared).free();
    }

    @Test
    void previouslyDeliveredHandleAlsoAppearingInUnreturnedRowRemainsOpen() throws SQLException {
        final Folders dao = create(Folders.class);
        final Blob shared = mock(Blob.class);
        parents(shared, shared);
        final ResultSet entries = children(shared, shared);
        when(statement.executeQuery()).thenReturn(rows, entries);
        assertSame(shared, dao.stream(null, Entry.class, Filters.gt("id", 0)).first().get().getMarker());
        verify(shared, never()).free();
    }

    @Test
    void failedParentReadReleasesEarlierRowsBeforeALoaderIsAvailable() throws SQLException {
        final Folders dao = create(Folders.class);
        final Blob parent = mock(Blob.class);
        parents(parent, null);
        when(rows.next()).thenReturn(true).thenThrow(new SQLException("next row"));
        assertThrows(UncheckedSQLException.class, () -> dao.stream(null, Entry.class, Filters.gt("id", 0)).toList());
        verify(parent).free();
    }

    /** Loads the associations of a joined read on other threads, one after the other. */
    public interface WorkerFolders extends ReadOnlyCrudDao<Folder, Long, WorkerFolders>, ReadOnlyCrudJoinEntityHelper<Folder, Long, WorkerFolders> {
        @Override
        default void loadAllJoinEntities(final Collection<Folder> entities) throws SQLException {
            loadAllJoinEntities(entities, command -> {
                final Thread worker = new Thread(command);
                worker.start();
                try {
                    worker.join();
                } catch (final InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            });
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "list", "stream" })
    void aFailedJoinedReadReleasesChildrenLoadedOnAWorker(final String method) throws SQLException {
        final WorkerFolders dao = create(WorkerFolders.class);
        final Blob parent = mock(Blob.class);
        final Blob child = mock(Blob.class);
        parents(parent, null);
        final ResultSet entries = children(child, parent);
        final SQLException failure = new SQLException("notes");
        when(statement.executeQuery()).thenReturn(rows, entries).thenThrow(failure);

        if ("stream".equals(method)) {
            assertSame(failure,
                    assertThrows(UncheckedSQLException.class, () -> dao.stream(null, true, Filters.gt("id", 0)).toList()).getCause());
        } else {
            assertSame(failure, assertThrows(SQLException.class, () -> dao.list(null, true, Filters.gt("id", 0))));
        }

        verify(parent).free();
        verify(child).free();
    }

    @Test
    void aSuccessfulJoinedReadKeepsChildrenLoadedOnAWorker() throws SQLException {
        final WorkerFolders dao = create(WorkerFolders.class);
        final Blob parent = mock(Blob.class);
        final Blob shared = mock(Blob.class);
        final Blob unmatched = mock(Blob.class);
        parents(parent, null);
        final ResultSet entries = children(shared, unmatched);
        final ResultSet notes = children(shared, parent);
        when(entries.getLong(1)).thenReturn(8L, 9L);
        when(notes.getLong(1)).thenReturn(1L, 9L);
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getBlob(2)).thenReturn(parent, (Blob) null);
        when(statement.executeQuery()).thenReturn(rows, entries, notes);

        final List<Folder> folders = dao.list(null, true, Filters.gt("id", 0));

        assertSame(shared, folders.getFirst().getNotes().getFirst().getContent());
        verify(parent, never()).free();
        verify(shared, never()).free();
        verify(unmatched).free();
    }

    @Test
    void aPartialStreamReleasesUndeliveredChildrenLoadedOnAWorker() throws SQLException {
        final WorkerFolders dao = create(WorkerFolders.class);
        final Blob first = mock(Blob.class);
        final Blob second = mock(Blob.class);
        parents(null, mock(Blob.class));
        final ResultSet entries = children(first, second);
        final ResultSet notes = children(null, null);
        when(statement.executeQuery()).thenReturn(rows, entries, notes);

        try (Stream<Folder> stream = dao.stream(null, true, Filters.gt("id", 0))) {
            assertSame(first, stream.first().get().getEntries().getFirst().getContent());
        }

        verify(first, never()).free();
        verify(second).free();
    }

    public interface ParallelFolders extends ReadOnlyCrudDao<Folder, Long, ParallelFolders>, ReadOnlyCrudJoinEntityHelper<Folder, Long, ParallelFolders> {
        @Override
        default Stream<Folder> stream(final Collection<String> selectPropNames, final Condition cond) {
            return stream(cond).parallel(4);
        }
    }

    @Test
    void aStreamOverrideCanReturnAParallelStream() throws SQLException {
        final ParallelFolders dao = create(ParallelFolders.class);
        final int count = 5 * JdbcUtil.DEFAULT_BATCH_SIZE;
        final Blob shared = mock(Blob.class);
        final AtomicInteger position = new AtomicInteger();
        parents(shared, null);
        when(rows.next()).thenAnswer(ignored -> position.incrementAndGet() <= count);
        when(rows.getLong(1)).thenAnswer(ignored -> (long) position.get());
        when(rows.getBlob(2)).thenReturn(shared);
        final ResultSet none = mock(ResultSet.class);
        final ResultSetMetaData childColumns = children(null, null).getMetaData();
        when(none.getMetaData()).thenReturn(childColumns);
        final AtomicInteger queries = new AtomicInteger();
        when(statement.executeQuery()).thenAnswer(ignored -> queries.getAndIncrement() == 0 ? rows : none);

        assertEquals(count, dao.stream(null, Entry.class, Filters.gt("id", 0)).toList().size());
        verify(shared, never()).free();
    }

    @Test
    void detachedChildIsFreedEvenWhenTheLoadSucceeds() throws SQLException {
        final Folders dao = create(Folders.class);
        final Blob first = mock(Blob.class);
        final Blob second = mock(Blob.class);
        final Blob matched = mock(Blob.class);
        final Blob detached = mock(Blob.class);
        parents(first, second);
        final ResultSet entries = children(matched, detached);
        when(entries.getLong(1)).thenReturn(1L, 3L);
        when(statement.executeQuery()).thenReturn(rows, entries);

        final List<Folder> folders = dao.list(null, Entry.class, Filters.gt("id", 0));
        assertSame(matched, folders.getFirst().getEntries().getFirst().getContent());
        assertTrue(folders.getLast().getEntries().isEmpty());
        verify(matched, never()).free();
        verify(detached).free();
        verify(first, never()).free();
        verify(second, never()).free();
    }

    @Test
    void failedLaterBatchCannotReclaimAnEarlierDeliveredLocator() throws SQLException {
        final Folders dao = create(Folders.class);
        final Blob shared = mock(Blob.class);
        final Blob unreturned = mock(Blob.class);
        final AtomicInteger position = new AtomicInteger();
        parents(shared, null);
        when(rows.next()).thenAnswer(invocation -> position.incrementAndGet() <= JdbcUtil.DEFAULT_BATCH_SIZE + 2);
        when(rows.getLong(1)).thenAnswer(invocation -> (long) position.get());
        when(rows.getBlob(2)).thenAnswer(invocation -> position.get() == JdbcUtil.DEFAULT_BATCH_SIZE + 2 ? unreturned : shared);
        final AtomicInteger calls = new AtomicInteger();
        try (var batches = new JoinDelivery.Batches<>(dao, dao.stream(Filters.gt("id", 0)), batch -> {
            if (calls.incrementAndGet() == 2) {
                throw new SQLException("later batch");
            }
        })) {
            for (int i = 0; i < JdbcUtil.DEFAULT_BATCH_SIZE; i++) {
                assertSame(shared, batches.next().getMarker());
            }
            assertThrows(UncheckedSQLException.class, batches::hasNext);
        }
        verify(shared, never()).free();
        verify(unreturned).free();
    }

    @Test
    void reentrantCloseWaitsForTheLoaderBeforeReleasingItsKeys() throws SQLException {
        final Folders dao = create(Folders.class);
        final Blob parent = mock(Blob.class);
        parents(parent, null);
        final AtomicReference<JoinDelivery.Batches<Folder>> loading = new AtomicReference<>();
        try (var batches = new JoinDelivery.Batches<>(dao, dao.stream(Filters.gt("id", 0)), batch -> {
            loading.get().close();
            verify(parent, never()).free();
        })) {
            loading.set(batches);
            assertFalse(batches.hasNext());
        }
        verify(parent).free();
    }

    @Test
    void borrowedGetterTakesPrecedenceOverAnOwnedAlias() throws SQLException {
        final Folders dao = create(Folders.class);
        final Blob shared = mock(Blob.class);
        final var owned = Jdbc.BiRowMapper.builder().get("marker", Jdbc.ColumnGetter.owned((rs, i) -> shared)).to(Folder.class);
        final var lent = Jdbc.BiRowMapper.builder().get("marker", (rs, i) -> shared).to(Folder.class);
        final List<String> labels = List.of("marker");
        assertThrows(SQLException.class, () -> JoinDelivery.read(dao, () -> List.of(owned.apply(rows, labels), lent.apply(rows, labels)), ignored -> {
            throw new SQLException("child");
        }));
        verify(shared, never()).free();
    }

    @Test
    void manualRowsRemainBorrowedOnFailure() throws SQLException {
        final Folders dao = create(Folders.class);
        final Blob borrowed = mock(Blob.class);
        final Folder manual = new Folder();
        manual.setMarker(borrowed);
        final SQLException load = new SQLException("child");
        assertSame(load, assertThrows(SQLException.class, () -> JoinDelivery.read(dao, () -> List.of(manual), ignored -> {
            throw load;
        })));
        verify(borrowed, never()).free();
        assertEquals(borrowed, manual.getMarker());
    }
}
