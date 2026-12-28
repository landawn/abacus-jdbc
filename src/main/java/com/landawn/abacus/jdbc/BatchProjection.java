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

import java.lang.annotation.Annotation;
import java.lang.ref.WeakReference;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.annotation.JsonXmlField;
import com.landawn.abacus.jdbc.dao.DaoBase;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Triple;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple2;

/**
 * Tracks mapped IDs, JDBC handles and LOB streams for one read during {@code batchGet},
 * {@code refresh}, {@code batchRefresh}, a joined read or a built-in bean read.
 * An override or handler can omit a key, restore its input arguments or redact IDs before returning.
 * Only the mapper knows which values came from direct ID columns.
 */
@Internal
public final class BatchProjection implements AutoCloseable {
    private static final ThreadLocal<BatchProjection> CURRENT = new ThreadLocal<>();
    private static final Object CYCLIC = new Object();
    private static final int[] HANDLE_ONLY = new int[0];
    private static final PropInfo[] NO_IDS = new PropInfo[0];

    private final long ownerThreadId = Thread.currentThread().threadId();
    private BatchProjection previous = CURRENT.get();
    private boolean closed;
    private final DaoBase<?, ?> dao;
    private BeanInfo bean;
    private PropInfo[] ids;
    private final Handles handles;
    private final ResultSet captureCursor;
    private final JdbcUtil.ResultCapture resultCapture;
    private boolean awaitingBean;
    private Handle lastBeanHandles; // of the bean this capture recorded last
    private boolean deferToEnclosing;
    private ReadScope activeRead;
    private List<Handle> directRows;
    // A nested read may stream many unrelated rows of the same type. Keep only weak identities so
    // those rows can be collected while the override runs. A copied list still holds its rows alive.
    // A handle-only projection never needs an ID index. Allocate each map on its first completed row.
    private WeakIdentityConcurrentMap<Object[]> byRow;
    private WeakIdentityConcurrentMap<Handle> handlesByRow;
    private PropInfo[] lastProperties;
    private int[] positions;
    private Boolean[] rawJson;

    /**
     * Starts tracking on this thread. Close in reverse order, including on failure.
     *
     * @param dao the DAO performing the read
     * @param bean the target entity metadata
     * @param ids the entity's ID properties in declaration order. Empty if the caller needs no IDs: those of the
     *        nearest enclosing projection of the same entity, if any, are then captured for that projection.
     * @param handles the collector of this operation. It takes over the handles of failed reads, which are released
     *        when it is closed. Must not be {@code null}.
     */
    public BatchProjection(final DaoBase<?, ?> dao, final BeanInfo bean, final PropInfo[] ids, final Handles handles) {
        this(dao, bean, ids, handles, null, null);
    }

    private BatchProjection(final DaoBase<?, ?> dao, final BeanInfo bean, final PropInfo[] ids, final Handles handles, final ResultSet captureCursor,
            final JdbcUtil.ResultCapture resultCapture) {
        this.dao = dao;
        this.bean = bean;
        this.ids = ids.length == 0 ? enclosingIds(bean, ids) : ids;
        this.handles = handles;
        this.captureCursor = captureCursor;
        this.resultCapture = resultCapture;
        CURRENT.set(this);
    }

    // The mapper knows the bean class and column layout only when a row passes its filter.
    // A setter can reenter the same mapper, so bind this scope to the exact source cursor.
    static BatchProjection captureHandles(final ResultSet rs, final JdbcUtil.ResultCapture receiver) {
        return new BatchProjection(null, null, NO_IDS, new Handles(), rs, receiver);
    }

    // A filter or setter may map a separate bean on this same cursor. Only the mapper
    // invoked for the accepted element hands its handles to this read.
    void expectBean() {
        awaitingBean = true;
        lastBeanHandles = null;
    }

    // Tells the capture whether the destination kept the bean mapped last. A set can decline an equal one.
    void settleBean(final boolean accepted) {
        for (Handle handle = lastBeanHandles; handle != null; handle = handle.next) {
            resultCapture.settleBean(handle.value, accepted);
        }
        lastBeanHandles = null;
    }

    // Only the innermost projection of an entity observes the mapper. A single-batch batchGet or a refresh called by
    // a list override tracks handles only, and would otherwise hide the IDs of the rows the enclosing batch compares.
    private PropInfo[] enclosingIds(final BeanInfo entity, final PropInfo[] none) {
        for (BatchProjection scope = previous; scope != null; scope = scope.previous) {
            if (scope.bean == entity) {
                return scope.ids;
            }
        }
        return none;
    }

    /**
     * Checks whether a batch is tracking reads on this DAO, including through nested calls.
     *
     * @param dao the DAO performing a read
     * @return whether the read must reach the mapper for an active batch on this DAO
     */
    public static boolean isReading(final DaoBase<?, ?> dao) {
        return isReading(dao, null, Set.of());
    }

    // A delegated @Query can map a different type from its DAO's own entity. Cached copies
    // have no mapper identity, so a warm cache would change the number of rows returned.
    static boolean isReading(final DaoBase<?, ?> dao, final Class<?> entityClass, final Set<Class<?>> rowClasses) {
        for (BatchProjection scope = CURRENT.get(); scope != null; scope = scope.previous) {
            if (scope.resultCapture != null) {
                continue;
            }
            if (scope.dao == dao || scope.bean.clazz == entityClass) {
                return true;
            }
            for (final Class<?> rowClass : rowClasses) {
                if (rowClass != Object.class && rowClass.isAssignableFrom(scope.bean.clazz)) {
                    return true;
                }
            }
        }
        return false;
    }

    // Only an erased or Object-valued result needs inspection. Never call bean getters or
    // consume a lazy Iterable just to test a cache entry. A repeated container is visited once.
    static boolean containsRows(final Object value) {
        final BatchProjection active = CURRENT.get();
        return active != null && active.containsRows(value, new IdentityHashMap<>(4), 0);
    }

    private boolean containsRows(final Object value, final IdentityHashMap<Object, Boolean> seen, final int depth) {
        final Object item = Jdbc.unwrapHolders(value);
        if (item == null) {
            return false;
        }
        // The batch reads own these scopes. Check the current row type before walking the enclosing reads.
        for (@SuppressWarnings("resource")
        BatchProjection scope = this; scope != null; scope = scope.previous) {
            if (scope.resultCapture == null && scope.bean.clazz.isInstance(item)) {
                return true;
            }
        }
        if (!(item instanceof Collection<?> || item instanceof Map<?, ?> || item instanceof Object[] || item instanceof Tuple<?>
                || item instanceof Triple<?, ?, ?> || item instanceof Map.Entry<?, ?>)) {
            return item instanceof Iterable<?>; // An opaque iterable cannot be inspected safely.
        }
        if (seen.put(item, Boolean.TRUE) != null) {
            return false;
        }
        if (depth >= 32) {
            return true;
        }
        if (item instanceof final Tuple2<?, ?> pair) {
            return containsRows(pair._1, seen, depth + 1) || containsRows(pair._2, seen, depth + 1);
        }
        if (item instanceof final Tuple<?> tuple) {
            for (final Object element : tuple.toArray()) {
                if (containsRows(element, seen, depth + 1)) {
                    return true;
                }
            }
            return false;
        }
        if (item instanceof final Triple<?, ?, ?> triple) {
            return containsRows(triple.left(), seen, depth + 1) || containsRows(triple.middle(), seen, depth + 1)
                    || containsRows(triple.right(), seen, depth + 1);
        }
        if (item instanceof final Map.Entry<?, ?> entry) {
            return containsRows(entry.getKey(), seen, depth + 1) || containsRows(entry.getValue(), seen, depth + 1);
        }
        if (item instanceof final Map<?, ?> map) {
            for (final Map.Entry<?, ?> entry : map.entrySet()) {
                if (containsRows(entry.getKey(), seen, depth + 1) || containsRows(entry.getValue(), seen, depth + 1)) {
                    return true;
                }
            }
            return false;
        }
        final Collection<?> elements = item instanceof final Object[] array ? Arrays.asList(array) : (Collection<?>) item;
        for (final Object element : elements) {
            if (containsRows(element, seen, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Looks up a completed bean by reference identity, even after the tracking scope has closed.
     *
     * @param row a row returned by the list call
     * @return the captured ID components in declaration order, or {@code null} for a null row, an incomplete ID,
     *         a cyclic ID, or an instance the JDBC bean mapper did not populate on this thread during this scope
     */
    public Object[] idOf(final Object row) {
        return byRow == null ? null : byRow.get(row);
    }

    /**
     * Checks whether a built-in read can return a JDBC handle directly or through a holder
     * such as {@code Optional<Blob>}.
     *
     * @param bean entity metadata
     * @return whether to observe handle ownership during cross-batch matching
     */
    public static boolean mayReadHandles(final BeanInfo bean) {
        for (final PropInfo property : bean.propInfoList) {
            if (mayReadHandle(property)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks the effective projection of a built-in list call. A raw expression or alias with an
     * unknown target can still populate a handle property, so it needs the full bean check.
     *
     * @param bean entity metadata
     * @param selection selected properties, or null or empty for the default projection
     * @return whether the selection can supply a JDBC handle directly or through a holder
     */
    public static boolean mayReadHandles(final BeanInfo bean, final Collection<String> selection) {
        if (N.isEmpty(selection)) {
            return mayReadHandles(bean);
        }
        for (final String name : selection) {
            final PropInfo property = DaoUtil.selectedProperty(bean, name);
            if (property == null) {
                return mayReadHandles(bean);
            }
            if (mayReadHandle(property)) {
                return true;
            }
        }
        return false;
    }

    static boolean mayReadHandle(final PropInfo property) {
        if (property.dbType == null) {
            return false;
        }
        final Type<?> dbTarget = Jdbc.holderElementType(property.dbType);
        if (!canHoldHandle(dbTarget.javaType())) {
            return false;
        }
        final Type<?> destType = Jdbc.holderElementType(property.type);
        final Class<?> dest = destType.javaType();
        if (canHoldHandleOrStream(dest)) {
            return true;
        }
        if (Collection.class.isAssignableFrom(dest) || Object[].class.isAssignableFrom(dest)) {
            final Type<?> element = destType.elementType();
            return element == null || canHoldHandleOrStream(Jdbc.holderElementType(element).javaType());
        }
        return false;
    }

    private static boolean canHoldHandle(final Class<?> type) {
        // ObjectType uses getObject for ResultSet's parent interfaces as well as Object.
        return type.isAssignableFrom(ResultSet.class) || ResultSet.class.isAssignableFrom(type) || Blob.class.isAssignableFrom(type)
                || Clob.class.isAssignableFrom(type) || java.sql.Array.class.isAssignableFrom(type) || SQLXML.class.isAssignableFrom(type);
    }

    static boolean canHoldHandleOrStream(final Class<?> type) {
        return canHoldHandle(type) || type.isAssignableFrom(java.io.Reader.class) || java.io.Reader.class.isAssignableFrom(type)
                || type.isAssignableFrom(java.io.InputStream.class) || java.io.InputStream.class.isAssignableFrom(type);
    }

    // lent: read by a custom getter or type handler, which keeps it. A handle that is neither owned nor lent was received or
    // bound before the read that returned it again.
    record Handle(PropInfo property, Object value, boolean owned, boolean lent, Handle next) {
    }

    Handle handlesOf(final Object row) {
        return handlesByRow == null ? null : handlesByRow.get(row);
    }

    void attachChild(final Object parent, final Object child) {
        handles.joined.observe(handlesOf(child), parent);
    }

    static boolean ownsHandles(final PropInfo property) {
        return Jdbc.ownsTypeHandles(property.dbType);
    }

    static boolean ownsHandle(final PropInfo property, final Jdbc.ColumnGetter<?> getter, final Object value) {
        // Check before conversion. Closing a stream opened on a borrowed LOB must not free
        // an input or a locator that the caller received in an earlier result.
        return !lendsHandle(property, getter) && !JdbcUtil.isProtectedHandle(value);
    }

    static boolean lendsHandle(final PropInfo property, final Jdbc.ColumnGetter<?> getter) {
        return getter == null ? !ownsHandles(property) : !(getter instanceof Jdbc.OwnedColumnGetter);
    }

    // Only completed batches that actually read handles need this marker. A cache must not copy or
    // replay them. Weak references let removing a row also release the last reference to its handles.
    static final class HandleRows<T> extends ArrayList<T> {
        private static final long serialVersionUID = 1L;
        private final transient List<WeakReference<Object>> owned = new ArrayList<>();

        HandleRows(final List<T> rows) {
            super(rows);
        }

        void remember(final Object handle) {
            owned.add(new WeakReference<>(handle));
        }
    }

    // Capture the mapped identities before an afterInvoke callback can replace a property or clear the list.
    // If it fails, defer cleanup to the enclosing read so a handle shared across batches is released once.
    static Runnable pendingDelivery(final Object result) {
        final BatchProjection scope = CURRENT.get();
        if (scope != null && scope.handlesByRow != null) {
            final List<Handle> pending = new ArrayList<>();
            if (result instanceof final List<?> rows) {
                for (final Object row : rows) {
                    final Handle chain = scope.handlesByRow.get(row);
                    if (chain != null) {
                        pending.add(chain);
                    }
                }
            } else {
                final Handle chain = scope.handlesByRow.get(result);
                if (chain != null) {
                    pending.add(chain);
                }
            }
            if (!pending.isEmpty()) {
                return () -> scope.handles.captureFailed(scope, pending);
            }
        }
        if (result instanceof final HandleRows<?> rows && rows.owned != null && !rows.owned.isEmpty()) {
            final JdbcUtil.ResultCleanup pending = new JdbcUtil.ResultCleanup(null);
            for (final WeakReference<Object> handle : rows.owned) {
                pending.discard(handle.get());
            }
            return () -> pending.finishRead(List.of(), null, Jdbc.ResultShape.CELLS, null);
        }
        return null;
    }

    /**
     * Loads associations before delivering a batch to its caller. Only the batch mapper's ownership
     * records can authorize cleanup. A custom batch implementation can return borrowed rows.
     *
     * @param <T> the source entity type
     * @param rows the result of the source batch lookup
     * @param loader the join operation
     * @return the same source rows after a successful load
     * @throws SQLException if loading a join fails
     */
    public static <T> List<T> loadJoins(final List<T> rows, final Throwables.Consumer<? super List<T>, SQLException> loader) throws SQLException {
        return JoinDelivery.read(null, () -> rows, loader);
    }

    static void captureBatch(final Object result, final JoinDelivery delivery) {
        if (result instanceof final HandleRows<?> rows && rows.owned != null) {
            for (final WeakReference<Object> handle : rows.owned) {
                delivery.own(handle.get(), rows);
            }
        }
    }

    /**
     * Defers releasing discarded rows' JDBC handles until the operation has identified the retained
     * rows or refreshed targets. A later query may return the same locator. On failure, the collector
     * releases pending owned handles, including those captured before a mapper or handler failed.
     */
    @Internal
    public static final class Handles implements AutoCloseable {
        private final JoinDelivery joined;
        private final boolean children;
        private JdbcUtil.ResultCleanup cleanup;
        private Set<PropInfo> properties;
        private int rowCount;
        private boolean forceVerify;

        Handles() {
            this(null, false);
        }

        Handles(final JoinDelivery joined, final boolean children) {
            this.joined = joined;
            this.children = children;
        }

        /**
         * Runs a read with an empty collection of pending handles and releases what is left of them afterwards. Unlike
         * try-with-resources, a {@link VirtualMachineError} thrown while releasing them takes precedence over the read's failure.
         *
         * @param <R> the result type
         * @param read the read to run
         * @return the result of {@code read}
         * @throws SQLException if {@code read} throws it
         */
        public static <R> R use(final Throwables.Function<? super Handles, ? extends R, SQLException> read) throws SQLException {
            return JdbcFailures.useAndClose(new Handles(), read);
        }

        /**
         * Runs a lookup whose rows this operation consumes, for example by merging them into other entities, and
         * registers the handles mapped into them. If it fails, the handles it has already read are registered.
         *
         * @param <T> the row type
         * @param dao the DAO performing the lookup
         * @param bean the target entity metadata
         * @param lookup the lookup to run on this thread
         * @return the result of {@code lookup}
         * @throws SQLException if {@code lookup} throws it
         */
        public <T> List<T> load(final DaoBase<?, ?> dao, final BeanInfo bean, final Throwables.Supplier<List<T>, SQLException> lookup) throws SQLException {
            final BatchProjection projection = new BatchProjection(dao, bean, NO_IDS, this);
            final List<T> rows;
            try (projection) {
                rows = lookup.get();
            } catch (final Throwable failure) { // NOSONAR - also handles of a row a handler refused to deliver
                projection.captureFailure();
                throw failure;
            }
            capture(projection, rows);
            return rows;
        }

        /**
         * Registers handles mapped into the returned rows, including locators wrapped by a
         * property conversion. Unrelated reads by the override do not participate.
         *
         * @param projection this batch's mapping scope, if any
         * @param rows rows returned by this read
         */
        public void capture(final BatchProjection projection, final List<?> rows) {
            rowCount += rows.size();
            if (projection == null || projection.handlesByRow == null) {
                return;
            }
            // The override returned normally. Only the actual returned rows belong to the batch.
            projection.directRows = null;
            for (final Object row : rows) {
                recordHandleChain(projection, projection.handlesByRow.get(row));
            }
        }

        void captureFailed(final BatchProjection projection, final List<Handle> failed) {
            if (joined != null) {
                for (final Handle chain : failed) {
                    joined.observe(chain, null);
                }
                return;
            }
            forceVerify = true;
            for (final Handle chain : failed) {
                recordHandleChain(projection, chain);
            }
        }

        private void recordHandleChain(final BatchProjection projection, final Handle chain) {
            for (Handle handle = chain; handle != null; handle = handle.next) {
                if (cleanup == null) {
                    cleanup = new JdbcUtil.ResultCleanup(null);
                    properties = Collections.newSetFromMap(new IdentityHashMap<>());
                }
                if (handle.owned) {
                    cleanup.discard(handle.value);
                    if (properties.isEmpty()) {
                        // A setter or handler may move a locator to a different property, including
                        // a null or unselected column. Resolve the possible destinations once.
                        for (final PropInfo candidate : projection.bean.propInfoList) {
                            if (canRetainHandle(candidate)) {
                                properties.add(candidate);
                            }
                        }
                    }
                    properties.add(handle.property);
                } else {
                    cleanup.borrowHandle(handle.value);
                }
            }
        }

        static boolean canRetainHandle(final PropInfo property) {
            final Class<?> type = property.clazz;
            if (Collection.class.isAssignableFrom(type) || Object[].class.isAssignableFrom(type)) {
                final Type<?> element = property.type.elementType();
                return element == null || Jdbc.isHolderClass(element.javaType()) || canHoldHandleOrStream(Jdbc.holderElementType(element).javaType());
            }
            return canHoldHandleOrStream(type) || Jdbc.isHolderClass(type);
        }

        // A setter can add elements to a mapped singleton. Inspect only the direct property
        // and its elements, never an arbitrary graph of caller-owned beans.
        static void visitHandles(final Object value, final Consumer<Object> visitor) {
            final Object content = Jdbc.unwrapHolders(value);
            if (content instanceof final Collection<?> items) {
                for (final Object item : items) {
                    visitHandle(Jdbc.unwrapHolders(item), visitor);
                }
            } else if (content instanceof final Object[] items) {
                for (final Object item : items) {
                    visitHandle(Jdbc.unwrapHolders(item), visitor);
                }
            } else {
                visitHandle(content, visitor);
            }
        }

        private static void visitHandle(final Object value, final Consumer<Object> visitor) {
            if (JdbcUtil.isResultHandle(value) || value instanceof java.io.InputStream || value instanceof java.io.Reader) {
                visitor.accept(value);
            }
        }

        /**
         * Completes a batch lookup. Marks results containing mapped JDBC handles so DAO caches skip them
         * and an outer handler can release the original handles if it prevents delivery.
         *
         * @param <T> the row type
         * @param rows rows retained after duplicate removal
         * @return the rows to deliver to the caller
         */
        public <T> List<T> deliverBatch(final List<T> rows) {
            if (cleanup == null || rows.isEmpty()) {
                deliver(rows);
                return rows;
            }
            final HandleRows<T> result = new HandleRows<>(rows);
            deliver(result, false, result);
            return result;
        }

        /**
         * Releases only handles absent from the final result, including any replacement entities.
         *
         * @param rows rows being delivered to the caller
         */
        public void deliver(final List<?> rows) {
            deliver(rows, false);
        }

        /**
         * Releases only handles absent from the final result, including any replacement entities.
         * When {@code forceCheck} is {@code true}, inspects {@code rows} even if {@code rows.size()}
         * equals the captured row count (used when duplicate targets can share one source row).
         *
         * @param rows rows being delivered to the caller
         * @param forceCheck whether to bypass the {@code rowCount == rows.size()} fast path
         */
        public void deliver(final List<?> rows, final boolean forceCheck) {
            deliver(rows, forceCheck, null);
        }

        private void deliver(final List<?> rows, final boolean forceCheck, final HandleRows<?> batch) {
            final JdbcUtil.ResultCleanup pending = cleanup;
            cleanup = null;
            if (pending == null || (!forceCheck && !forceVerify && rowCount == rows.size()) || properties.isEmpty()) {
                if (batch != null && pending != null) {
                    pending.forEachOwnedHandle(false, batch::remember);
                }
                return;
            }
            if (!retainHandlesOf(rows, pending)) {
                return;
            }
            if (batch != null) {
                pending.forEachOwnedHandle(true, batch::remember);
            }
            pending.finishRead(List.of(), null, Jdbc.ResultShape.CELLS, null);
        }

        // Inspect possible direct destinations without traversing unrelated bean properties.
        private boolean retainHandlesOf(final List<?> rows, final JdbcUtil.ResultCleanup pending) {
            try {
                final Consumer<Object> retain = pending::retainIfDiscarded;
                for (final Object row : rows) {
                    if (row != null) {
                        for (final PropInfo property : properties) {
                            visitHandles(property.getPropValue(row), retain);
                        }
                    }
                }
                return true;
            } catch (final RuntimeException unreadable) { // NOSONAR - ownership cannot be established safely
                return false;
            }
        }

        /**
         * Completes a write that merged looked-up rows into {@code rows}. Releases the handles of the looked-up rows that
         * {@code rows} do not hold. Unlike after a read, a handle that cannot be released is only logged: the write has
         * succeeded and may be committed, so reporting it as failed would be wrong.
         *
         * @param rows the written rows being returned to the caller
         */
        public void deliverWritten(final List<?> rows) {
            final JdbcUtil.ResultCleanup pending = cleanup;
            cleanup = null;
            if (pending == null || !retainHandlesOf(rows, pending)) {
                return;
            }
            final Throwable failure = pending.freeUnretained();
            if (failure instanceof final Error error) {
                throw error;
            } else if (failure != null) {
                JdbcFailures.restoreInterruptIfInterrupted(failure);
                JdbcUtil.logSafely(() -> JdbcUtil.logger.warn(failure, "Failed to release a JDBC handle that an upsert has replaced"));
            }
        }

        /** Releases pending handles if the operation failed before delivery. */
        @Override
        public void close() {
            if (cleanup != null) {
                final JdbcUtil.ResultCleanup pending = cleanup;
                cleanup = null;
                pending.finishRead(List.of(), null, Jdbc.ResultShape.CELLS, null);
            }
        }
    }

    /**
     * Restores the previous scope. Repeated calls have no effect. Captured IDs remain available via {@link #idOf(Object)}.
     *
     * @throws IllegalStateException if called on another thread or while a nested scope is still open
     */
    @Override
    public void close() {
        if (Thread.currentThread().threadId() != ownerThreadId) {
            throw new IllegalStateException("BatchProjection must be closed on the thread that opened it");
        }
        if (closed) {
            return;
        }
        if (CURRENT.get() != this) {
            throw new IllegalStateException("Nested BatchProjection instances must be closed in reverse order");
        }
        closed = true;
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
            previous = null;
        }
    }

    static Row beginRow(final BeanInfo bean, final PropInfo[] properties, final String[] nestedPaths) {
        return beginRow(bean, properties, nestedPaths, null, null);
    }

    /**
     * Starts tracking one bean row.
     *
     * @param delivered the weak identities of handles this mapper has already delivered, or
     *        {@code null} if its layout reads no handle
     * @return the row's tracker, or {@code null} if nothing needs tracking
     */
    static Row beginRow(final BeanInfo bean, final PropInfo[] properties, final String[] nestedPaths, final ResultSet cursor,
            final WeakIdentityConcurrentMap<Boolean> delivered) {
        for (BatchProjection scope = CURRENT.get(); scope != null; scope = scope.previous) {
            if (scope.resultCapture != null) {
                if (!scope.awaitingBean || scope.captureCursor != cursor) {
                    continue;
                }
                scope.awaitingBean = false;
                if (scope.bean == null) {
                    scope.bean = bean;
                    scope.ids = scope.enclosingIds(bean, NO_IDS);
                    // A batch or join load already owns rows of this entity, and may still match, retry
                    // or attach them. An eager read must not release their handles before it has decided.
                    scope.deferToEnclosing = scope.resultCapture.eager && scope.isEnclosed(bean);
                }
                if (scope.deferToEnclosing) {
                    continue;
                }
            }
            if (scope.bean == bean) {
                // Both mappers allocate a fresh property array per layout. Keep the positions on the
                // row itself because a constructor or setter can reenter and rebind the same mapper.
                if (scope.lastProperties != properties) {
                    scope.positions = scope.resolve(properties, nestedPaths);
                    scope.lastProperties = properties;
                }
                return scope.positions == null ? null : new Row(scope, delivered);
            }
        }
        // One row of a stream, or a direct mapper call. If it fails, nobody else can reach what it has read.
        return delivered == null ? null : new Row(properties, delivered);
    }

    private boolean isEnclosed(final BeanInfo entity) {
        for (BatchProjection scope = previous; scope != null; scope = scope.previous) {
            if (scope.resultCapture == null && scope.bean == entity) {
                return true;
            }
        }
        return false;
    }

    /** Whether a row of this layout can hold a JDBC handle or a stream opened on one, also through a nested property. */
    static boolean readsHandles(final PropInfo[] properties) {
        for (final PropInfo property : properties) {
            if (property != null && holdsHandle(property)) {
                return true;
            }
        }
        return false;
    }

    static boolean holdsHandle(final PropInfo property) {
        return mayReadHandle(property) || canHoldHandleOrStream(Jdbc.holderElementType(property.type).javaType());
    }

    private int[] resolve(final PropInfo[] properties, final String[] nestedPaths) {
        if (ids.length > 0) {
            final int[] indexes = new int[properties.length];
            Arrays.fill(indexes, -1);
            boolean complete = true;
            for (int id = 0; id < ids.length; id++) {
                boolean found = false;
                for (int i = 0; i < properties.length; i++) {
                    // A self-join can use the very same PropInfo for a nested object's ID.
                    if (properties[i] == ids[id] && (nestedPaths == null || nestedPaths[i] == null)) {
                        indexes[i] = id;
                        found = true;
                    }
                }
                if (!found) {
                    complete = false;
                    break;
                }
            }
            if (complete) {
                return indexes;
            }
        }
        // Keep tracking owned handles on ID-less projections so failed or aborted batches do not leak them.
        for (int i = 0; i < properties.length; i++) {
            final PropInfo property = properties[i];
            if (property != null && (resultCapture != null || nestedPaths == null || nestedPaths[i] == null) && holdsHandle(property)) {
                return HANDLE_ONLY;
            }
        }
        return null;
    }

    private boolean rawJson(final int index) {
        if (rawJson == null) {
            rawJson = new Boolean[ids.length];
        }
        if (rawJson[index] == null) {
            rawJson[index] = isRawJsonField(ids[index]);
        }
        return rawJson[index];
    }

    // PropInfo recognizes all three field annotations. Resolve the optional libraries only when
    // present on a mismatched ID column. A getter annotation alone does not affect field conversion.
    private static boolean isRawJsonField(final PropInfo property) {
        if (property.field == null) {
            return false;
        }
        final JsonXmlField field = property.field.getAnnotation(JsonXmlField.class);
        if (field != null && field.isJsonRawValue()) {
            return true;
        }
        for (final Annotation annotation : property.field.getDeclaredAnnotations()) {
            final Class<? extends Annotation> type = annotation.annotationType();
            final String flag = switch (type.getName()) {
                case "com.fasterxml.jackson.annotation.JsonRawValue" -> "value";
                case "com.alibaba.fastjson2.annotation.JSONField" -> "jsonDirect";
                default -> null;
            };
            if (flag != null) {
                try {
                    if (Boolean.TRUE.equals(type.getMethod(flag).invoke(annotation))) {
                        return true;
                    }
                } catch (final ReflectiveOperationException ignored) {
                    // Older versions may lack the optional flag, as in ParserUtil.
                }
            }
        }
        return false;
    }

    // Container-valued keys must keep their mapped contents even if a handler edits a nested
    // value. These copies are for comparison only. Never substitute them for the bean's values.
    private static Object snapshot(final Object value, final IdentityHashMap<Object, Boolean> ancestors) {
        if (!(value instanceof Collection<?> || value instanceof Map<?, ?> || value instanceof Object[])) {
            return RollbackActionLog.IdSnapshot.copyIdValue(DaoUtil.keyComponent(value));
        }
        // Only ancestors indicate a cycle. Sibling components may legitimately share a container.
        // Never put a cyclic copy into a comparison key: hashCode and equals could recurse as well.
        final IdentityHashMap<Object, Boolean> path = ancestors == null ? new IdentityHashMap<>(4) : ancestors;
        if (path.put(value, Boolean.TRUE) != null) {
            return CYCLIC;
        }
        try {
            if (value instanceof final Collection<?> items) {
                final Collection<Object> copy = items instanceof Set ? new LinkedHashSet<>() : new ArrayList<>(items.size());
                for (final Object item : items) {
                    final Object component = snapshot(item, path);
                    if (component == CYCLIC) {
                        return CYCLIC;
                    }
                    copy.add(component);
                }
                return copy;
            }
            if (value instanceof final Map<?, ?> entries) {
                final Map<Object, Object> copy = new LinkedHashMap<>();
                for (final Map.Entry<?, ?> entry : entries.entrySet()) {
                    final Object key = snapshot(entry.getKey(), path);
                    final Object item = snapshot(entry.getValue(), path);
                    if (key == CYCLIC || item == CYCLIC) {
                        return CYCLIC;
                    }
                    copy.put(key, item);
                }
                return copy;
            }
            final Object[] items = (Object[]) value;
            final Object[] copy = new Object[items.length];
            for (int i = 0; i < items.length; i++) {
                copy[i] = snapshot(items[i], path);
                if (copy[i] == CYCLIC) {
                    return CYCLIC;
                }
            }
            return copy;
        } finally {
            path.remove(value);
        }
    }

    /**
     * Registers rows mapped directly by a DAO override that failed before returning them.
     * Independent queries and collectors manage their own delivery boundaries.
     */
    public void captureFailure() {
        if (directRows != null) {
            handles.captureFailed(this, directRows);
            directRows = null;
        }
    }

    // Each projection owns its read stack. A nested refresh can start a collector while the
    // enclosing projection still has a query open on this thread.
    static ReadScope beginRead(final ResultSet rs) {
        final BatchProjection owner = currentOperation();
        if (owner == null) {
            return null;
        }
        final ReadScope read = new ReadScope(owner, rs);
        owner.activeRead = read;
        return read;
    }

    // A collector on the query's cursor must wait for cursor and statement close. A collector
    // on a different cursor delivers its rows independently, even inside a custom extractor.
    static ReadScope beginCollection(final ResultSet rs) {
        final BatchProjection owner = currentOperation();
        return owner == null || (owner.activeRead != null && owner.activeRead.cursor == rs) ? null : beginRead(rs);
    }

    // The capture of a bean read records into its own receiver. The read stack belongs to the batch
    // around it, or a query started by a filter would add its rows to the outer query's read.
    private static BatchProjection currentOperation() {
        BatchProjection scope = CURRENT.get();
        while (scope != null && scope.resultCapture != null) {
            scope = scope.previous;
        }
        return scope;
    }

    static final class ReadScope {
        private final BatchProjection owner;
        private final ReadScope previous;
        private final ResultSet cursor;
        private List<Handle> handles;
        private boolean closed;

        ReadScope(final BatchProjection owner, final ResultSet cursor) {
            this.owner = owner;
            previous = owner.activeRead;
            this.cursor = cursor;
        }

        void record(final Handle chain) {
            if (handles == null) {
                handles = new ArrayList<>(4);
            }
            handles.add(chain);
        }

        void finish(final Throwable failure) {
            if (closed) {
                return;
            }
            closed = true;
            owner.activeRead = previous;
            final List<Handle> recorded = handles;
            handles = null;
            if (failure == null || recorded == null) {
                return;
            }
            owner.handles.captureFailed(owner, recorded);
        }
    }

    static final class Row {
        private final BatchProjection scope;
        private final int[] positions;
        private final PropInfo[] properties;
        private final WeakIdentityConcurrentMap<Boolean> delivered;
        private Object[] values;
        private Handle handles;

        // No read surrounds this row. It releases its own handles if it fails.
        Row(final PropInfo[] properties, final WeakIdentityConcurrentMap<Boolean> delivered) {
            scope = null;
            positions = HANDLE_ONLY;
            this.properties = properties;
            this.delivered = delivered;
        }

        Row(final BatchProjection scope, final WeakIdentityConcurrentMap<Boolean> delivered) {
            this.scope = scope;
            this.delivered = delivered;
            positions = scope.positions;
            properties = scope.lastProperties;
            values = positions == HANDLE_ONLY ? null : new Object[scope.ids.length];
        }

        Object read(final int column, final Object value) {
            return read(column, value, null);
        }

        void handle(final PropInfo property, final Object value, final boolean owned, final boolean lent) {
            // The same mapper can alternate between direct calls, streams and eager reads.
            // An identity returned by a previous successful read is now caller-owned.
            handles = new Handle(property, value, owned && (delivered == null || delivered.get(value) == null), lent, handles);
        }

        private boolean capturesResult() {
            return scope != null && scope.resultCapture != null;
        }

        // A batch looks its handles up through direct properties of the row. Other reads only keep identities.
        boolean tracksNestedHandles() {
            return scope == null || scope.resultCapture != null;
        }

        // The entire result can be lost, even after successful mapping. Record the identities
        // on both completion and abort, without retaining each mapped bean.
        private void captureResultHandles() {
            scope.lastBeanHandles = handles;
            for (Handle handle = handles; handle != null; handle = handle.next) {
                scope.resultCapture.beanHandle(handle.value, handle.owned, delivered);
                if (handle.lent) {
                    scope.resultCapture.lend(handle.value);
                }
            }
        }

        void untrack(final Object value) {
            if (handles != null && handles.value == value) {
                handles = handles.next;
            }
        }

        void abort(final Throwable failure) {
            if (handles != null) {
                if (scope == null) {
                    releaseFailedRow(failure);
                } else if (capturesResult()) {
                    captureResultHandles();
                } else if (scope.activeRead != null) {
                    scope.activeRead.record(handles);
                } else {
                    // A direct mapper can fail before any row is available to capture, even
                    // when the override catches that exception and successfully retries.
                    scope.handles.captureFailed(scope, List.of(handles));
                }
                handles = null;
            }
        }

        private void releaseFailedRow(final Throwable failure) {
            final JdbcUtil.ResultCapture failed = JdbcUtil.ResultCapture.eager();
            for (Handle handle = handles; handle != null; handle = handle.next) {
                failed.beanHandle(handle.value, handle.owned, null);
            }
            handles = null;
            failed.releaseBeans(failure);
        }

        Object read(final int column, final Object value, final Jdbc.ColumnGetter<?> getter) {
            final PropInfo mapped = properties[column];
            final Object handle = mapped != null && Jdbc.isHolderClass(mapped.clazz) ? Jdbc.unwrapHolders(value) : value;
            if (JdbcUtil.isResultHandle(handle) && mapped != null && mapped.clazz.isInstance(value)) {
                handle(mapped, handle, ownsHandle(mapped, getter, handle), lendsHandle(mapped, getter));
            }
            if (positions == HANDLE_ONLY) {
                return value;
            }
            final int index = positions[column];
            if (index < 0) {
                return value;
            }

            final PropInfo property = scope.ids[index];
            if (property.isReadOnlyProperty) {
                // Leave read-only property failures to setPropValue without masking them with a conversion error.
                return value;
            }

            // Convert once and pass that same value to setPropValue. A second conversion can read
            // an exhausted InputStream or a closed Reader, or invoke a stateful converter twice.
            final Object converted;
            if (value == null) {
                converted = property.type.defaultValue();
            } else if (property.clazz.isInstance(value) || property.clazz.isPrimitive() && ClassUtil.wrap(property.clazz) == value.getClass()) {
                converted = value;
            } else {
                final Object raw = scope.rawJson(index) ? N.toJson(value) : value;
                converted = property.clazz.isInstance(raw) ? raw : N.convert(raw, property.type);
            }

            // A setter or handler can edit a binary or temporal key in place. Snapshot it before
            // assignment without calling a bean getter on unrelated results.
            if (values != null) {
                values[index] = snapshot(converted, null);
                if (values[index] == CYCLIC) {
                    values = null; // Preserve the row as an unverified ID and still track its handles.
                }
            }
            return converted;
        }

        void finish(final Object row) {
            if (scope == null) {
                for (Handle handle = handles; handle != null; handle = handle.next) {
                    delivered.put(handle.value, Boolean.TRUE);
                }
                return;
            }
            // A list override can delegate to another batchGet. Its caller can return the same
            // instances, but must never pick up a key from a different, equal-looking instance
            // or from an inner scope whose ID layout differs from the outer scope's.
            for (BatchProjection current = scope; current != null; current = current.previous) {
                if (current.resultCapture == null && current.bean == scope.bean) {
                    if (values != null && (current == scope || Arrays.equals(current.ids, scope.ids))) {
                        if (current.byRow == null) {
                            current.byRow = new WeakIdentityConcurrentMap<>();
                        }
                        current.byRow.put(row, values);
                    }
                    if (handles != null) {
                        if (current.handlesByRow == null) {
                            current.handlesByRow = new WeakIdentityConcurrentMap<>();
                        }
                        current.handlesByRow.put(row, handles);
                    }
                }
            }
            if (handles != null) {
                if (capturesResult()) {
                    captureResultHandles();
                } else if (scope.handles.children && scope.activeRead != null && scope.activeRead.previous == null) {
                    // Matching and subsequent loads can still fail after the child query has succeeded.
                    scope.handles.joined.observe(handles, null);
                } else if (scope.activeRead != null) {
                    scope.activeRead.record(handles);
                } else if (scope == CURRENT.get()) {
                    // There is no query around a bare BiRowMapper.apply call. Keep its handles
                    // only until this override returns or fails, never on an enclosing projection.
                    if (scope.directRows == null) {
                        scope.directRows = new ArrayList<>(4);
                    }
                    scope.directRows.add(handles);
                }
            }
        }
    }
}
