package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.sql.PreparedStatement;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.ParsedSql;

/**
 * The bean parameter plan cached by a {@link NamedQuery} must not survive a {@code close()} that runs concurrently with
 * the binding of a bean (e.g. {@code Future.cancel} of an async query): the store of a newly resolved plan is ordered with
 * {@code close()} by the query's lock, so it either sees the query closed or is dropped by the close.
 */
class NamedQueryBeanPlanCloseRaceTest extends TestBase {

    private static Object cachedBeanPlan(final NamedQuery query) throws Exception {
        final java.lang.reflect.Field field = NamedQuery.class.getDeclaredField("cachedBeanParameterPlan");
        field.setAccessible(true);
        return field.get(query);
    }

    // BUG FIX: the store tested isClosed and then cached the plan without the lock under which close() sets isClosed, so a
    // close() (and its drop of the cache) between the test and the store left the closed query pinning the bean class.
    // Here close() runs while the binding thread waits for the lock: the bind still completes, and nothing is cached.
    @Test
    void planResolvedWhileTheQueryClosesIsNotCached() throws Exception {
        // Warm-up on another query: the bean metadata is loaded before the race, so the binder blocks on nothing but the store.
        try (NamedQuery warmUp = new NamedQuery(mock(PreparedStatement.class), ParsedSql.parse("INSERT INTO t (id, name) VALUES (:id, :name)"))) {
            warmUp.setParameters(new NamedQueryReviewFixTest.PlanBeanA(0, "a0"));
        }

        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("INSERT INTO t (id, name) VALUES (:id, :name)"));
        final AtomicReference<Throwable> bindFailure = new AtomicReference<>();
        final Thread binder = new Thread(() -> {
            try {
                query.setParameters(new NamedQueryReviewFixTest.PlanBeanA(1, "a1"));
            } catch (final Throwable e) {
                bindFailure.set(e);
            }
        }, "bean-binder");

        synchronized (query) {
            binder.start();

            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);

            while (binder.getState() != Thread.State.BLOCKED && binder.isAlive() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }

            assertTrue(binder.getState() == Thread.State.BLOCKED, "the store of the resolved plan must wait for the query's lock");

            // Reentrant: close() takes the same lock, sets isClosed and drops the cache before the binder can store.
            query.close();
        }

        binder.join(TimeUnit.SECONDS.toMillis(10));

        assertNull(bindFailure.get());
        assertNull(cachedBeanPlan(query));
        // The mock statement accepts binding after close, as some drivers do.
        verify(stmt).setInt(1, 1);
        verify(stmt).close();
    }
}
