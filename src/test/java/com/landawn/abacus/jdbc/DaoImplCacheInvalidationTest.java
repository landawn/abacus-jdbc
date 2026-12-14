package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.SqlTransaction.CreatedBy;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;

class DaoImplCacheInvalidationTest extends TestBase {
    private final Source source = mock(Source.class);

    @ParameterizedTest(name = "custom cache = {0}")
    @ValueSource(booleans = { true, false })
    void writeDuringCachePut_removesTheStaleEntryBeforeTheNextRead(final boolean customCache) {
        final var entries = new InterleavedMap();
        final Jdbc.DaoCache cache = Jdbc.DaoCache.createByMap(entries);
        final CachedDao dao = create(customCache ? mock(Jdbc.DaoCache.class, delegatesTo(cache)) : cache);
        when(source.load("row")).thenReturn("old", "new");
        entries.beforeNextPut.set(dao::invalidate);

        assertEquals("old", dao.getInherited("row"));
        assertTrue(entries.isEmpty(), "The invalidation ran before the stale result reached the map");
        assertEquals("new", dao.getInherited("row"));
        assertFalse(entries.isEmpty());
        assertEquals("new", dao.getInherited("row"));
        verify(source, times(2)).load("row");
    }

    @Test
    void writeDuringRead_preventsStoringAnOutdatedResult() {
        final var entries = new ConcurrentHashMap<String, Object>();
        final CachedDao dao = create(Jdbc.DaoCache.createByMap(entries));
        when(source.load("row")).thenAnswer(call -> {
            dao.invalidate();
            return "old";
        }).thenReturn("new");

        assertEquals("old", dao.getInherited("row"));
        assertTrue(entries.isEmpty());
        assertEquals("new", dao.getInherited("row"));
        assertEquals(1, entries.size());
    }

    @Test
    void nestedReads_skipInheritedCachingButRespectExplicitMethodPolicies() {
        final CachedDao dao = create(Jdbc.DaoCache.createByMap());
        when(source.load("part")).thenReturn("first", "second", "third");
        when(source.load("explicit")).thenReturn("explicit", "changed");

        assertEquals("first/explicit", dao.getComposite());
        assertEquals("first/explicit", dao.getComposite());
        assertEquals("first/explicit", dao.getNested());
        assertEquals("explicit", dao.getExplicit());
        assertEquals("second", dao.getInherited("part"));
        assertEquals("second", dao.getInherited("part"));
        verify(source, times(2)).load("part");
        verify(source).load("explicit");
    }

    @Test
    void nestedReadFailure_restoresInheritedCachingForTheNextCall() {
        final CachedDao dao = create(Jdbc.DaoCache.createByMap());
        final IllegalStateException failure = new IllegalStateException("failed read");
        when(source.load("part")).thenThrow(failure).thenReturn("restored", "stale");
        assertSame(failure, assertThrows(IllegalStateException.class, dao::getComposite));
        assertEquals("restored", dao.getInherited("part"));
        assertEquals("restored", dao.getInherited("part"));
        verify(source, times(2)).load("part");
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedCommitRegistration_preservesAnEarlierWriteFailure(final boolean writeFails) {
        final CachedDao dao = create(Jdbc.DaoCache.createByMap());
        final TransactionContext transaction = mock(TransactionContext.class);
        final IllegalStateException registration = new IllegalStateException("registration failed");
        final IllegalArgumentException write = new IllegalArgumentException("write failed");
        doThrow(registration).when(transaction).addCommitAction(any(), any(Runnable.class));
        if (writeFails) {
            when(source.load("refresh")).thenThrow(write);
        }

        try (var contexts = mockStatic(TransactionContext.class)) {
            contexts.when(() -> TransactionContext.getTransaction(source, CreatedBy.JDBC_UTIL)).thenReturn(transaction);

            final RuntimeException reported = assertThrows(RuntimeException.class, dao::refresh);
            if (writeFails) {
                assertSame(write, reported);
                assertEquals(List.of(registration), List.of(reported.getSuppressed()));
            } else {
                assertSame(registration, reported);
            }
        }
        verify(transaction).addCommitAction(any(), any(Runnable.class));
    }

    @Test
    void emptyMethodFilters_matchNeitherReadsNorWrites() {
        final CachedDao dao = create(Jdbc.DaoCache.createByMap());
        when(source.load("row")).thenReturn("first", "second", "third");
        assertEquals("first", dao.getInherited("row"));
        dao.updateWithoutRefresh();
        assertEquals("first", dao.getInherited("row"));
        assertEquals("second", dao.getUncached("row"));
        assertEquals("third", dao.getUncached("row"));
    }

    private CachedDao create(final Jdbc.DaoCache cache) {
        return JdbcUtil.createDao(CachedDao.class, source, JdbcUtil.DaoCreationOptions.builder().cache(cache).build());
    }

    private interface Source extends DataSource {
        String load(String key);
    }

    @CacheResult(enabled = true, filter = { "" })
    public interface EmptyFilter {
    }

    @CacheResult(enabled = true, filter = "getInherited")
    @RefreshCache(filter = {})
    public interface CachedDao extends NonUpdateCrudDao<Record, Long, CachedDao>, EmptyFilter {
        default String getInherited(final String key) {
            return ((Source) dataSource()).load(key);
        }

        default String getUncached(final String key) {
            return ((Source) dataSource()).load(key);
        }

        @CacheResult(enabled = true)
        default String getExplicit() {
            return ((Source) dataSource()).load("explicit");
        }

        @CacheResult(enabled = true, cacheNestedResults = false)
        default String getComposite() {
            return getNested();
        }

        @CacheResult(enabled = true, cacheNestedResults = false)
        default String getNested() {
            return getInherited("part") + "/" + getExplicit();
        }

        @RefreshCache
        default void invalidate() {
        }

        @RefreshCache
        default void refresh() {
            ((Source) dataSource()).load("refresh");
        }

        default void updateWithoutRefresh() {
        }
    }

    // Run the write between the pre-insertion generation check and publication of the entry.
    private static final class InterleavedMap extends ConcurrentHashMap<String, Object> {
        private static final long serialVersionUID = 1L;

        final AtomicReference<Runnable> beforeNextPut = new AtomicReference<>();

        @Override
        public Object put(final String key, final Object value) {
            final Runnable pending = beforeNextPut.getAndSet(null);
            if (pending != null) {
                pending.run();
            }
            return super.put(key, value);
        }
    }
}
