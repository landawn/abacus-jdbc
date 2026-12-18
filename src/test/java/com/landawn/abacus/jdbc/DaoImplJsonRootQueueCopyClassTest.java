package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentNavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.util.u;

/**
 * A root result of a container class the JSON parser cannot construct is copied into the JSON cache as a default container
 * that the declared return type accepts. Only {@code ArrayList}, {@code LinkedHashSet}, {@code LinkedHashMap},
 * {@code TreeSet} and {@code TreeMap} used to be tried, so a method declaring a {@code Queue}, {@code Deque},
 * {@code BlockingQueue} or {@code ConcurrentNavigableMap} and returning such a container ({@code Collections.asLifoQueue},
 * {@code ArrayBlockingQueue}, {@code ArrayDeque.reversed()}, {@code ConcurrentSkipListMap.descendingMap()}) failed every
 * call: "No default constructor found in class ...".
 *
 * <p>Each test returns the source on the first call, then removes it, so the second call proves it was served (copied)
 * from the cache.</p>
 */
@Tag("integration")
class DaoImplJsonRootQueueCopyClassTest extends TestBase {
    private static final Map<String, Object> results = new HashMap<>();
    private static com.zaxxer.hikari.HikariDataSource dataSource;
    private static QueueDao dao;

    @BeforeAll
    static void setUp() {
        dataSource = (com.zaxxer.hikari.HikariDataSource) JdbcUtil.createHikariDataSource("jdbc:h2:mem:json_root_queue_copy_class", "sa", "");
        dao = JdbcUtil.createDao(QueueDao.class, dataSource);
    }

    @AfterAll
    static void tearDown() {
        dataSource.close();
        results.clear();
    }

    public static class Value {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    @SuppressWarnings("unchecked")
    public interface QueueDao extends NonUpdateCrudDao<Value, Long, QueueDao> {
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Queue<Integer> queue(final String key) {
            return (Queue<Integer>) results.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default BlockingQueue<Integer> blockingQueue(final String key) {
            return (BlockingQueue<Integer>) results.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Deque<Integer> deque(final String key) {
            return (Deque<Integer>) results.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default ConcurrentNavigableMap<Integer, String> navigableMap(final String key) {
            return (ConcurrentNavigableMap<Integer, String>) results.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default u.Optional<Queue<Integer>> heldQueue(final String key) {
            return (u.Optional<Queue<Integer>>) results.get(key);
        }
    }

    private static <T> T cached(final String key, final Object source, final Supplier<T> call) {
        results.put(key, source);
        final T first = call.get();
        results.remove(key);
        final T cached = call.get();
        assertNotSame(first, cached);
        return cached;
    }

    @Test
    void lifoQueueCopyKeepsItsPollOrderAfterMutation() {
        final Queue<Integer> source = Collections.asLifoQueue(new ArrayDeque<>(List.of(1, 2, 3)));
        final Queue<Integer> copy = cached("lifo", source, () -> dao.queue("lifo"));

        assertInstanceOf(Queue.class, copy);
        assertEquals("java.util.Collections$AsLIFOQueue", copy.getClass().getName());
        assertEquals(List.of(1, 2, 3), new ArrayList<>(copy));
        assertEquals(source.poll(), copy.poll());
        source.add(4);
        copy.add(4);
        assertEquals(source.peek(), copy.peek());
        assertEquals(source.poll(), copy.poll());
        assertEquals(source.poll(), copy.poll());
    }

    @Test
    void checkedQueueIsCopied() {
        final Queue<Integer> source = Collections.checkedQueue(new ArrayDeque<>(List.of(3, 1, 2)), Integer.class);
        final Queue<Integer> copy = cached("checked", source, () -> dao.queue("checked"));

        assertEquals(List.of(3, 1, 2), new ArrayList<>(copy));
        @SuppressWarnings({ "rawtypes", "unchecked" })
        final Queue rawCopy = copy;
        assertThrows(ClassCastException.class, () -> rawCopy.add("wrong"));
    }

    @Test
    void arrayBlockingQueueIsCopiedAsABlockingQueue() {
        final ArrayBlockingQueue<Integer> source = new ArrayBlockingQueue<>(10);
        source.addAll(List.of(1, 2, 3));
        final BlockingQueue<Integer> copy = cached("blocking", source, () -> dao.blockingQueue("blocking"));

        assertInstanceOf(BlockingQueue.class, copy);
        assertEquals(List.of(1, 2, 3), new ArrayList<>(copy));
    }

    @Test
    void reversedDequeViewIsCopiedInItsIterationOrder() {
        final Deque<Integer> source = new ArrayDeque<>(List.of(1, 2, 3)).reversed();
        final Deque<Integer> copy = cached("reversed", source, () -> dao.deque("reversed"));

        assertEquals(List.of(3, 2, 1), new ArrayList<>(copy));
        assertEquals(3, copy.peekFirst());
    }

    @Test
    void descendingSkipListMapViewKeepsItsOrder() {
        final ConcurrentNavigableMap<Integer, String> source = new ConcurrentSkipListMap<>(Map.of(1, "a", 2, "b", 3, "c")).descendingMap();
        final ConcurrentNavigableMap<Integer, String> copy = cached("descending", source, () -> dao.navigableMap("descending"));

        assertInstanceOf(ConcurrentSkipListMap.class, copy);
        assertEquals(List.of(3, 2, 1), new ArrayList<>(copy.keySet()));
        assertEquals(3, copy.firstKey());
        assertEquals("b", copy.get(2));
    }

    @Test
    void heldLifoQueueIsCopied() {
        final Queue<Integer> source = Collections.asLifoQueue(new ArrayDeque<>(List.of(1, 2, 3)));
        final Queue<Integer> copy = cached("held", u.Optional.of(source), () -> dao.heldQueue("held")).get();

        assertEquals(List.of(1, 2, 3), new ArrayList<>(copy));
    }
}
