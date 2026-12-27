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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("2025")
class JdbcWorkerQueueTest {
    @Test
    void inspectingAnEmptyQueueDoesNotRetainTheCallerAsARetiringWorker() throws Exception {
        final var queue = new JdbcWorkerFactory.ElasticTaskQueue();
        try (var pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, queue)) {
            queue.bind(pool);
            assertNull(pool.getQueue().poll(0, TimeUnit.SECONDS));
            final Field retiring = queue.getClass().getDeclaredField("retiringWorkers");
            retiring.setAccessible(true);
            assertEquals(Set.of(), retiring.get(queue));
        }
    }

    @Test
    void reusingTheThreadFactoryDoesNotLeaveTasksCountedAfterExit() throws Exception {
        final var queue = new JdbcWorkerFactory.ElasticTaskQueue();
        try (var pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, queue)) {
            queue.bind(pool);
            final Runnable removed = new FutureTask<>(() -> 1);
            queue.put(removed);
            final FutureTask<Runnable> take = new FutureTask<>(queue::take);
            final Thread thread = pool.getThreadFactory().newThread(take);
            thread.start();
            assertSame(removed, take.get(5, TimeUnit.SECONDS));
            assertTrue(thread.join(java.time.Duration.ofSeconds(5)));
            assertEquals(0, pool.submittedTaskCount());
        }
    }

    @Test
    void directDequeuesDoNotLeavePhantomTasksEvenInsideAWorker() throws Exception {
        final var queue = new JdbcWorkerFactory.ElasticTaskQueue();
        try (var pool = new JdbcWorkerFactory.ElasticThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, queue)) {
            queue.bind(pool);
            final Runnable removed = new FutureTask<>(() -> 1);
            queue.put(removed);
            assertSame(removed, queue.poll(1, TimeUnit.SECONDS));
            assertEquals(0, pool.submittedTaskCount());

            pool.submit(() -> {
                queue.put(removed);
                assertSame(removed, queue.take());
                assertEquals(1, pool.submittedTaskCount());
                return null;
            }).get(5, TimeUnit.SECONDS);
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(0, pool.submittedTaskCount());
        }
    }
}
