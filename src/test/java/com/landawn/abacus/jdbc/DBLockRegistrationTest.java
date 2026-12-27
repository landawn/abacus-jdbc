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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.management.ManagementFactory;
import java.sql.Connection;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("2025")
class DBLockRegistrationTest {
    @Test
    void expiryWaitsForThePendingCodeToFinishRegistration() throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        final Thread owner = Thread.currentThread();
        final AtomicLong now = new AtomicLong(System.currentTimeMillis());
        final AtomicInteger reads = new AtomicInteger();
        final AtomicReference<Thread> contender = new AtomicReference<>();
        try (Connection keepAlive = ds.getConnection();
             DBLock lock = new DBLock(ds, "lease_test", () -> {
                 final long sampled = now.get();
                 if (Thread.currentThread() == owner && reads.incrementAndGet() == 3) {
                     // Between removing the pending code and publishing the registration, let
                     // the competing DELETE commit. Its local invalidation must wait for us.
                     now.addAndGet(120_000L);
                     contender.get().start();
                     awaitBlockedInvalidation(contender.get(), owner);
                 }
                 return sampled;
             })) {
            final FutureTask<String> replacement = new FutureTask<>(() -> lock.tryLock("resource", 60_000L, 0L));
            contender.set(Thread.ofPlatform().unstarted(replacement));
            reads.set(0);
            assertNull(lock.tryLock("resource", 60_000L, 0L));
            final String code = replacement.get(10, TimeUnit.SECONDS);
            assertNotNull(code);
            assertTrue(lock.unlock("resource", code));
        }
    }

    private static void awaitBlockedInvalidation(final Thread contender, final Thread owner) {
        final var threads = ManagementFactory.getThreadMXBean();
        final long start = System.nanoTime();
        while (contender.isAlive() && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10)) {
            final var info = threads.getThreadInfo(contender.threadId(), 40);
            if (info != null && info.getThreadState() == Thread.State.BLOCKED && info.getLockOwnerId() == owner.threadId()) {
                // The subsequent INSERT also needs the registration lock. Blocking there is too late.
                for (final StackTraceElement frame : info.getStackTrace()) {
                    if (frame.getClassName().equals(DBLock.class.getName()) && frame.getMethodName().equals("deleteExpiredRow")) {
                        return;
                    }
                }
                fail("The contender reached registration before invalidating the deleted lease");
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        fail("The expired lease was not invalidated during registration");
    }

    @ParameterizedTest
    @ValueSource(ints = { 3, 4 })
    void leaseCheckFailureReleasesTheCommittedRowBeforeOrAfterRegistration(final int failingRead) throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        final IllegalStateException failure = new IllegalStateException("lease clock unavailable");
        final AtomicInteger reads = new AtomicInteger();
        final Thread caller = Thread.currentThread();
        try (Connection keepAlive = ds.getConnection();
             DBLock lock = new DBLock(ds, "lease_test", () -> {
                 if (Thread.currentThread() == caller && reads.incrementAndGet() == failingRead) {
                     throw failure;
                 }
                 return System.currentTimeMillis();
             })) {
            // The first two reads timestamp the expired-row DELETE and the INSERT.
            reads.set(0);
            assertSame(failure, assertThrows(IllegalStateException.class, () -> lock.tryLock("resource", 0)));
            final String replacement = lock.tryLock("resource", 0);
            assertNotNull(replacement);
            assertTrue(lock.unlock("resource", replacement));
        }
    }
}
