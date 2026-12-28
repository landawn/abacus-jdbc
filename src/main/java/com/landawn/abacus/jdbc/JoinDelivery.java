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

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

import javax.sql.DataSource;

import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.dao.DaoBase;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.stream.Stream;

/**
 * Keeps ownership of mapped JDBC values until a joined read delivers the corresponding parents
 * or an explicit load assigns children to an existing parent. Only identities recorded by a mapper
 * can be released.
 */
@Internal
public final class JoinDelivery implements AutoCloseable {
    private static final ThreadLocal<JoinDelivery> LOADING = new ThreadLocal<>();
    private static final PropInfo[] NO_IDS = new PropInfo[0];

    // In ascending order of precedence when the outcomes of several threads are merged.
    private enum State {
        PENDING, ATTACHED, BORROWED
    }

    private enum Delivery {
        RESULT, STREAM, IN_PLACE
    }

    private final Delivery delivery;
    private IdentityHashMap<Object, State> handles;
    private IdentityHashMap<Object, List<Object>> byParent;
    private WeakIdentityConcurrentMap<Boolean> previous;
    private Object parents;
    private IdentityHashMap<Object, Boolean> parentSet;

    private JoinDelivery(final Delivery delivery) {
        this.delivery = delivery;
    }

    private BatchProjection project(final DaoBase<?, ?> dao, final BeanInfo bean) {
        return bean == null ? null : new BatchProjection(dao, bean, NO_IDS, new BatchProjection.Handles(this, false));
    }

    private static BeanInfo trackedBean(final DaoBase<?, ?> dao) {
        @SuppressWarnings("deprecation")
        final Class<?> type = dao == null ? null : dao.targetEntityClass();
        final BeanInfo bean = type == null ? null : ParserUtil.getBeanInfo(type);
        return bean != null && BatchProjection.mayReadHandles(bean) ? bean : null;
    }

    /**
     * Reads and populates parents under a single delivery boundary. A completed batch supplies
     * its own handle records and needs no additional projection.
     *
     * @param <R> the result type
     * @param dao the parent DAO, or {@code null} for an already mapped batch
     * @param source the parent lookup
     * @param loader the association loader
     * @return the populated result
     * @throws SQLException if the lookup or a join fails
     */
    public static <R> R read(final DaoBase<?, ?> dao, final Throwables.Supplier<R, SQLException> source,
            final Throwables.Consumer<? super R, SQLException> loader) throws SQLException {
        return JdbcFailures.useAndClose(new JoinDelivery(Delivery.RESULT), delivery -> {
            final R result;
            final BatchProjection projection = delivery.project(dao, trackedBean(dao));
            try (projection) {
                result = source.get();
            } catch (final Throwable failure) {
                if (projection != null) {
                    projection.captureFailure();
                }
                throw failure;
            }

            final Object rows = Jdbc.unwrapHolders(result);
            if (rows instanceof BatchProjection.HandleRows<?>) {
                BatchProjection.captureBatch(rows, delivery);
            } else if (projection != null) {
                if (rows instanceof final List<?> list) {
                    for (final Object row : list) {
                        delivery.observe(projection.handlesOf(row), row);
                    }
                } else {
                    delivery.observe(projection.handlesOf(rows), rows);
                }
            }
            delivery.load(rows, result, loader);
            delivery.finish(true);
            return result;
        });
    }

    private <R> void load(final Object rows, final R result, final Throwables.Consumer<? super R, SQLException> loader) throws SQLException {
        final JoinDelivery outer = LOADING.get();
        parents = rows;
        LOADING.set(this);
        try {
            loader.accept(result);
        } finally {
            parents = null;
            parentSet = null;
            if (outer == null) {
                LOADING.remove();
            } else {
                LOADING.set(outer);
            }
        }
    }

    // A loader can reenter the DAO for an unrelated entity. Its caller owns that separate read.
    private boolean ownsParent(final Object parent) {
        if (parent == parents) {
            return true;
        }
        if (!(parents instanceof final List<?> list)) {
            return false;
        }
        if (!list.isEmpty() && list.getFirst() == parent) {
            return true; // Most loaders pass the same owners on.
        }
        if (parentSet == null) {
            parentSet = new IdentityHashMap<>(list.size());
            for (final Object row : list) {
                parentSet.put(row, Boolean.TRUE);
            }
        }
        return parentSet.containsKey(parent);
    }

    // All chunks of one explicit load share a scope. A later chunk can echo a locator
    // already assigned to a caller's parent, or attach an earlier unmatched locator.
    static void loadChildren(final JoinInfo join, final List<?> owners, final Throwables.Consumer<BatchProjection, SQLException> loader) throws SQLException {
        if (owners.isEmpty() || !BatchProjection.mayReadHandles(join.referencedBeanInfo)) {
            loader.accept(null);
            return;
        }
        final JoinDelivery enclosing = LOADING.get();
        final boolean shared = enclosing != null && enclosing.ownsParent(JoinInfo.ownerEntity(owners.getFirst()));
        if (shared && enclosing.delivery != Delivery.IN_PLACE) {
            enclosing.mapChildren(join.referencedBeanInfo, loader);
            return;
        }
        @SuppressWarnings("resource")
        final JoinDelivery load = shared ? enclosing : new JoinDelivery(Delivery.IN_PLACE);
        final AutoCloseable cleanup = () -> {
            load.keepOwnerHandles(join, owners);
            if (!shared) {
                load.finish(false);
            }
        };
        JdbcFailures.useAndClose(cleanup, ignored -> {
            load.mapChildren(join.referencedBeanInfo, loader);
            return null;
        });
    }

    // Keep a mapped child handle that an owner already holds in a direct property of its own.
    private void keepOwnerHandles(final JoinInfo join, final List<?> owners) {
        // Only inspect those properties if a mapped child handle might be discarded.
        if (handles == null || !handles.containsValue(State.PENDING)) {
            return;
        }
        try {
            join.visitOwnerHandles(owners, handle -> handles.replace(handle, State.BORROWED));
        } catch (final RuntimeException unreadable) { // NOSONAR - ownership cannot be established safely
            handles.replaceAll((handle, state) -> State.BORROWED);
        }
    }

    /**
     * Runs an explicit load of one or more associations into existing parents. All of them share one decision about
     * the child handles they read: a handle left over by one association can be attached by another, and must then
     * stay open. The leftovers are released after {@code loader} returns or fails.
     *
     * @param parents the parent, or the non-empty list of parents
     * @param loader loads the associations, each within {@link SharedLoad#run(Throwables.Runnable)}. It must not
     *        return before every action it started has finished.
     * @throws SQLException if loading an association or releasing a handle fails
     */
    public static void loadExisting(final Object parents, final Throwables.Consumer<? super SharedLoad, SQLException> loader) throws SQLException {
        JdbcFailures.useAndClose(new SharedLoad(parents), load -> {
            loader.accept(load);
            return null;
        });
    }

    /**
     * The child handles of one explicit load. Its associations can load on several threads. Each thread tracks its own
     * reads and adds the outcome here when it is done. If a joined read started the load, that read receives the outcome.
     */
    @Internal
    public static final class SharedLoad implements AutoCloseable {
        private final Object parents;
        private final JoinDelivery enclosing;
        private final JoinDelivery total;
        private boolean closed;

        private SharedLoad(final Object parents) {
            this.parents = parents;
            // A loader override can use an executor inside a joined read. The workers cannot see that read, so
            // remember it here. It must still release their handles if it fails before delivering the parents.
            final JoinDelivery current = LOADING.get();
            enclosing = current != null && ownsParents(current) ? current : null;
            total = newPart();
        }

        private boolean ownsParents(final JoinDelivery delivery) {
            return delivery.ownsParent(parents instanceof final List<?> list ? list.getFirst() : parents);
        }

        private JoinDelivery newPart() {
            final JoinDelivery part = new JoinDelivery(enclosing == null ? Delivery.IN_PLACE : enclosing.delivery);
            part.previous = enclosing == null ? null : enclosing.previous;
            return part;
        }

        /**
         * Loads associations of the shared parents on the current thread.
         *
         * @param action the load
         * @throws SQLException if the load fails
         */
        public void run(final Throwables.Runnable<SQLException> action) throws SQLException {
            final JoinDelivery current = LOADING.get();
            if (current != null && ownsParents(current)) {
                action.run(); // A joined read, or an outer explicit load, already decides for these parents.
                return;
            }
            @SuppressWarnings("resource")
            final JoinDelivery part = newPart();
            final AutoCloseable merge = () -> add(part);
            JdbcFailures.useAndClose(merge, ignored -> {
                part.load(parents, null, none -> action.run());
                return null;
            });
        }

        private synchronized void add(final JoinDelivery part) {
            if (closed) {
                part.finish(false);
            } else {
                total.takeOver(part);
            }
        }

        /** Releases the child handles that no association has attached, or leaves the decision to the enclosing read. */
        @Override
        public synchronized void close() {
            closed = true;
            if (enclosing == null) {
                total.finish(false);
            } else {
                enclosing.takeOver(total);
            }
        }
    }

    private void takeOver(final JoinDelivery part) {
        if (part.handles == null) {
            return;
        }
        part.handles.forEach((handle, state) -> identities().merge(handle, state, (old, added) -> old.compareTo(added) >= 0 ? old : added));
        if (part.byParent != null) {
            if (byParent == null) {
                byParent = new IdentityHashMap<>();
            }
            part.byParent.forEach((parent, values) -> byParent.computeIfAbsent(parent, key -> new ArrayList<>(values.size())).addAll(values));
        }
        part.handles = null;
        part.byParent = null;
    }

    private void mapChildren(final BeanInfo bean, final Throwables.Consumer<BatchProjection, SQLException> loader) throws SQLException {
        try (BatchProjection projection = new BatchProjection(null, bean, NO_IDS, new BatchProjection.Handles(this, true))) {
            loader.accept(projection);
        }
    }

    static void attached(final BatchProjection projection, final Object parent, final Object child) {
        if (projection != null && child != null) {
            projection.attachChild(parent, child);
        }
    }

    void observe(final BatchProjection.Handle chain, final Object parent) {
        for (BatchProjection.Handle handle = chain; handle != null; handle = handle.next()) {
            if (handle.owned()) {
                own(handle.value(), parent);
            } else {
                identities().put(handle.value(), State.BORROWED);
            }
        }
    }

    private IdentityHashMap<Object, State> identities() {
        if (handles == null) {
            handles = new IdentityHashMap<>(4);
        }
        return handles;
    }

    void own(final Object value, final Object parent) {
        if (value == null || previous != null && previous.get(value) != null) {
            return;
        }
        final State old = identities().putIfAbsent(value, State.PENDING);
        if (parent == null || old == State.BORROWED) {
            return;
        }
        if (delivery == Delivery.STREAM) {
            if (byParent == null) {
                byParent = new IdentityHashMap<>();
            }
            byParent.computeIfAbsent(parent, key -> new ArrayList<>(1)).add(value);
        } else {
            // The caller can already see a successfully assigned child of an existing parent,
            // even if a later assignment fails. A queried parent still awaits delivery.
            handles.put(value, delivery == Delivery.IN_PLACE ? State.BORROWED : State.ATTACHED);
        }
    }

    private void delivered(final Object parent) {
        final List<Object> values = byParent == null ? null : byParent.remove(parent);
        if (values != null) {
            for (final Object value : values) {
                handles.put(value, State.BORROWED);
            }
        }
    }

    private void finish(final boolean success) {
        final IdentityHashMap<Object, State> pending = handles;
        handles = null;
        byParent = null;
        if (pending == null) {
            return;
        }
        if (delivery == Delivery.STREAM && previous == null) {
            previous = new WeakIdentityConcurrentMap<>();
        }
        final JdbcUtil.ResultCleanup cleanup = new JdbcUtil.ResultCleanup(null);
        pending.forEach((value, state) -> {
            if (delivery == Delivery.STREAM) {
                // Drivers can return the very same locator in a later batch. Remember only weak
                // identities so a long traversal never keeps all earlier result rows alive.
                previous.put(value, Boolean.TRUE);
            }
            if (state != State.BORROWED) {
                cleanup.discard(value);
                if (success && state == State.ATTACHED) {
                    cleanup.retainIfDiscarded(value);
                }
            }
        });
        cleanup.finishRead(List.of(), null, Jdbc.ResultShape.CELLS, null);
    }

    @Override
    public void close() {
        finish(false);
    }

    /**
     * Batches a parent stream for association loading, transferring mapped handles one returned parent
     * at a time. A short-circuiting terminal operation leaves the rest of the batch here for cleanup.
     *
     * @param <T> the parent entity type
     */
    @Internal
    public static final class Batches<T> implements Iterator<T>, AutoCloseable {
        private final JoinDelivery delivery = new JoinDelivery(Delivery.STREAM);
        private final DaoBase<?, ?> dao;
        private final DataSource route;
        private final BeanInfo bean;
        private final Stream<List<T>> source;
        private final Iterator<List<T>> iterator;
        private final Throwables.Consumer<List<T>, SQLException> loader;
        private BatchProjection projection;
        private Iterator<T> ready;
        private boolean loading;
        private volatile boolean closed;

        /**
         * Takes ownership of the parent stream and loads associations lazily on the DAO's current route.
         * @param dao parent DAO
         * @param source parent stream to consume and close
         * @param loader association loader for one batch
         */
        public Batches(final DaoBase<?, ?> dao, final Stream<T> source, final Throwables.Consumer<List<T>, SQLException> loader) {
            this.dao = dao;
            route = DaoUtil.pinnedDataSource(dao);
            bean = trackedBean(dao);
            // Track rows before split so a later read failure cannot strand handles in a partial batch. A parallel
            // stream from an override would run this step ahead on its workers, even between batches when no projection is open.
            final Stream<T> observed = bean == null ? source : source.sequential().onEach(row -> delivery.observe(projection.handlesOf(row), row));
            this.source = observed.split(JdbcUtil.DEFAULT_BATCH_SIZE);
            iterator = Stream.iteratorWithoutCloseWarning(this.source);
            this.loader = loader;
        }

        @Override
        public boolean hasNext() {
            synchronized (this) {
                if (closed || ready != null && ready.hasNext()) {
                    return !closed;
                }
                if (loading) {
                    throw new IllegalStateException("A joined batch is already being loaded");
                }
                loading = true;
                ready = null;
            }

            // A pin allocates a routing frame. Keep it around the page fetch and joins only,
            // never around downstream user code or the transfer of each buffered row.
            return route == null || DaoUtil.pinnedDataSource(dao) == route ? loadBatch() : DaoUtil.withPinnedDataSource(dao, route, this::loadBatch);
        }

        private boolean loadBatch() {
            Throwable failure = null;
            Iterator<T> batch = null;
            try {
                delivery.finish(false);
                final List<T> rows;
                try (BatchProjection read = delivery.project(dao, bean)) {
                    projection = read;
                    rows = !closed && iterator.hasNext() ? iterator.next() : null;
                } finally {
                    projection = null;
                }
                if (!closed && rows != null) {
                    delivery.load(rows, rows, loader);
                    batch = rows.iterator();
                }
            } catch (final Throwable ex) { // NOSONAR - include driver errors and undeclared checked failures
                failure = ex;
            }
            synchronized (this) {
                loading = false;
                if (!closed && failure == null) {
                    ready = batch;
                    return batch != null && batch.hasNext();
                }
                closed = true;
            }
            release(failure);
            return false;
        }

        @Override
        public T next() {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            synchronized (this) {
                if (closed) {
                    throw new NoSuchElementException();
                }
                final T row = ready.next();
                delivery.delivered(row);
                return row;
            }
        }

        @Override
        public void close() {
            synchronized (this) {
                if (closed) {
                    return;
                }
                closed = true;
                ready = null;
                // A close from a driver callback must not race with assignment or free a value
                // still being used as a join key. The loading thread finishes cleanup on return.
                if (loading) {
                    return;
                }
            }
            release(null);
        }

        private void release(final Throwable primary) {
            final Throwable failure = JdbcFailures.closeAndMerge(source, JdbcFailures.closeAndMerge(delivery, primary));
            if (failure != null) {
                throw failure instanceof SQLException sql ? new UncheckedSQLException(sql) : JdbcFailures.rethrow(failure);
            }
        }
    }
}
