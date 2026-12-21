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
import java.sql.Blob;
import java.sql.Clob;
import java.sql.ResultSet;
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

import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.annotation.JsonXmlField;
import com.landawn.abacus.jdbc.dao.DaoBase;
import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.type.BlobType;
import com.landawn.abacus.type.ClobType;
import com.landawn.abacus.type.HolderType;
import com.landawn.abacus.type.JdkOptionalType;
import com.landawn.abacus.type.NClobType;
import com.landawn.abacus.type.NullableType;
import com.landawn.abacus.type.ObjectType;
import com.landawn.abacus.type.OptionalType;
import com.landawn.abacus.type.SQLArrayType;
import com.landawn.abacus.type.SQLXMLType;
import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Triple;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple2;

/**
 * Tracks mapped IDs, JDBC handles and streams opened from LOBs during one {@code batchGet} call to {@code list}.
 * An override or handler can omit a key, restore its input arguments or redact IDs before returning.
 * Only the mapper knows which values came from direct ID columns.
 */
@Internal
public final class BatchProjection implements AutoCloseable {
    private static final ThreadLocal<BatchProjection> CURRENT = new ThreadLocal<>();
    private static final Object CYCLIC = new Object();
    private static final int[] HANDLE_ONLY = new int[0];

    private final long ownerThreadId = Thread.currentThread().threadId();
    private BatchProjection previous = CURRENT.get();
    private boolean closed;
    private final DaoBase<?, ?> dao;
    private final BeanInfo bean;
    private final PropInfo[] ids;
    private final Handles handles;
    private ReadScope activeRead;
    private List<Handle> directRows;
    // A nested read may stream many unrelated rows of the same type. Keep only weak identities so
    // those rows can be collected while the override runs. A copied list still holds its rows alive.
    private final WeakIdentityConcurrentMap<Object[]> byRow = new WeakIdentityConcurrentMap<>();
    private WeakIdentityConcurrentMap<Handle> handlesByRow;
    private PropInfo[] lastProperties;
    private int[] positions;
    private Boolean[] rawJson;

    /**
     * Starts tracking on this thread. Close in reverse order, including on failure.
     *
     * @param dao the DAO invoking the list method
     * @param bean the target entity metadata
     * @param ids the entity's ID properties in declaration order
     */
    public BatchProjection(final DaoBase<?, ?> dao, final BeanInfo bean, final PropInfo[] ids) {
        this(dao, bean, ids, null);
    }

    /**
     * Starts tracking on this thread with an attached handle collector so failed queries inside this
     * projection release only their own undelivered handles without retaining unrelated reads.
     *
     * @param dao the DAO invoking the list method
     * @param bean the target entity metadata
     * @param ids the entity's ID properties in declaration order
     * @param handles the enclosing batch handle collector, or {@code null} when not collecting failed handles
     */
    public BatchProjection(final DaoBase<?, ?> dao, final BeanInfo bean, final PropInfo[] ids, final Handles handles) {
        this.dao = dao;
        this.bean = bean;
        this.ids = ids;
        this.handles = handles;
        CURRENT.set(this);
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
        if (bean.clazz.isInstance(item)) {
            return true;
        }
        for (BatchProjection scope = previous; scope != null; scope = scope.previous) {
            if (scope.bean.clazz.isInstance(item)) {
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
        return byRow.get(row);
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

    private static boolean mayReadHandle(final PropInfo property) {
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

    private static boolean canHoldHandleOrStream(final Class<?> type) {
        return canHoldHandle(type) || type.isAssignableFrom(java.io.Reader.class) || java.io.Reader.class.isAssignableFrom(type)
                || type.isAssignableFrom(java.io.InputStream.class) || java.io.InputStream.class.isAssignableFrom(type);
    }

    private record Handle(PropInfo property, Object value, boolean owned, Handle next) {
    }

    static boolean ownsHandles(final PropInfo property) {
        // The built-in holder readers delegate to the element's JDBC getter. A registered
        // application Type can instead lend a locator, even when its Java type is Optional.
        Type<?> reader = property.dbType;
        Class<?> type = reader.getClass();
        while (type == JdkOptionalType.class || type == OptionalType.class || type == NullableType.class || type == HolderType.class) {
            reader = reader.elementType();
            if (reader == null) {
                return false;
            }
            type = reader.getClass();
        }
        return type == BlobType.class || type == ClobType.class || type == NClobType.class || type == SQLArrayType.class || type == SQLXMLType.class
                || type == ObjectType.class;
    }

    static boolean ownsHandle(final PropInfo property, final Jdbc.ColumnGetter<?> getter, final Object value) {
        // Check bound inputs before a nested proxy returns and pops its input scope.
        return (getter == null ? ownsHandles(property) : getter instanceof Jdbc.OwnedColumnGetter) && !DaoImpl.BoundInputs.isCurrentInput(value);
    }

    /**
     * Defers releasing duplicate rows' JDBC handles until all batches have reported their retained rows.
     * A later batch may return the very same locator. Only rows passed back to batchGet participate.
     */
    @Internal
    public static final class Handles implements AutoCloseable {
        private JdbcUtil.ResultCleanup cleanup;
        private Set<PropInfo> properties;
        private int rowCount;
        private boolean forceVerify;

        /** Starts an empty collection of pending handles. */
        public Handles() {
        }

        /**
         * Registers handles mapped into the actual list result, including locators wrapped by a
         * property conversion. Unrelated reads by the override do not participate.
         *
         * @param projection this batch's mapping scope, if any
         * @param rows rows returned by the list call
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

        private static boolean canRetainHandle(final PropInfo property) {
            final Class<?> type = property.clazz;
            if (Collection.class.isAssignableFrom(type) || Object[].class.isAssignableFrom(type)) {
                final Type<?> element = property.type.elementType();
                return element == null || Jdbc.isHolderClass(element.javaType()) || canHoldHandleOrStream(Jdbc.holderElementType(element).javaType());
            }
            return canHoldHandleOrStream(type) || Jdbc.isHolderClass(type);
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
            final JdbcUtil.ResultCleanup pending = cleanup;
            cleanup = null;
            if (pending == null || (!forceCheck && !forceVerify && rowCount == rows.size()) || properties.isEmpty()) {
                return;
            }
            // Inspect possible direct destinations without traversing unrelated bean properties.
            try {
                for (final Object row : rows) {
                    if (row != null) {
                        for (final PropInfo property : properties) {
                            final Object value = Jdbc.unwrapHolders(property.getPropValue(row));
                            // A handler can add more elements to a singleton after conversion.
                            // Protect pending identities only, never take ownership of other elements.
                            if (value instanceof final Collection<?> items) {
                                for (final Object item : items) {
                                    pending.retainIfDiscarded(Jdbc.unwrapHolders(item));
                                }
                            } else if (value instanceof final Object[] items) {
                                for (final Object item : items) {
                                    pending.retainIfDiscarded(Jdbc.unwrapHolders(item));
                                }
                            } else {
                                pending.retainIfDiscarded(value);
                            }
                        }
                    }
                }
            } catch (final RuntimeException unreadable) { // NOSONAR - ownership cannot be established safely
                return;
            }
            pending.finishRead(List.of(), null, Jdbc.ResultShape.CELLS, null);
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
        for (BatchProjection scope = CURRENT.get(); scope != null; scope = scope.previous) {
            if (scope.bean == bean) {
                // Both mappers allocate a fresh property array per layout. Keep the positions on the
                // row itself because a constructor or setter can reenter and rebind the same mapper.
                if (scope.lastProperties != properties) {
                    scope.positions = scope.resolve(properties, nestedPaths);
                    scope.lastProperties = properties;
                }
                return scope.positions == null ? null : new Row(scope);
            }
        }
        return null;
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
            if (property != null && (nestedPaths == null || nestedPaths[i] == null)
                    && (mayReadHandle(property) || canHoldHandleOrStream(Jdbc.holderElementType(property.type).javaType()))) {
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
        final BatchProjection owner = CURRENT.get();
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
        final BatchProjection owner = CURRENT.get();
        return owner == null || (owner.activeRead != null && owner.activeRead.cursor == rs) ? null : beginRead(rs);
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
            if (owner.handles != null) {
                owner.handles.captureFailed(owner, recorded);
            } else {
                final JdbcUtil.ResultCleanup cleanup = new JdbcUtil.ResultCleanup(failure);
                for (final Handle chain : recorded) {
                    for (Handle h = chain; h != null; h = h.next) {
                        if (!h.owned) {
                            cleanup.borrowHandle(h.value);
                        }
                    }
                }
                for (final Handle chain : recorded) {
                    for (Handle h = chain; h != null; h = h.next) {
                        if (h.owned) {
                            cleanup.releaseHandle(h.value);
                        }
                    }
                }
                cleanup.rethrowIfChanged(failure);
            }
        }
    }

    static final class Row {
        private final BatchProjection scope;
        private final int[] positions;
        private final PropInfo[] properties;
        private Object[] values;
        private Handle handles;

        Row(final BatchProjection scope) {
            this.scope = scope;
            positions = scope.positions;
            properties = scope.lastProperties;
            values = positions == HANDLE_ONLY ? null : new Object[scope.ids.length];
        }

        Object read(final int column, final Object value) {
            return read(column, value, null);
        }

        void handle(final PropInfo property, final Object value, final boolean owned) {
            handles = new Handle(property, value, owned, handles);
        }

        void untrack(final Object value) {
            if (handles != null && handles.value == value) {
                handles = handles.next;
            }
        }

        void abort() {
            if (handles != null) {
                if (scope.activeRead != null) {
                    scope.activeRead.record(handles);
                } else if (scope.handles != null) {
                    // A direct mapper can fail before any row is available to capture, even
                    // when the override catches that exception and successfully retries.
                    scope.handles.captureFailed(scope, List.of(handles));
                }
                handles = null;
            }
        }

        Object read(final int column, final Object value, final Jdbc.ColumnGetter<?> getter) {
            final PropInfo mapped = properties[column];
            final Object handle = mapped != null && Jdbc.isHolderClass(mapped.clazz) ? Jdbc.unwrapHolders(value) : value;
            if (JdbcUtil.isResultHandle(handle) && mapped != null && mapped.clazz.isInstance(value)) {
                handle(mapped, handle, ownsHandle(mapped, getter, handle));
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
            // A list override can delegate to another batchGet. Its caller can return the same
            // instances, but must never pick up a key from a different, equal-looking instance
            // or from an inner scope whose ID layout differs from the outer scope's.
            for (BatchProjection current = scope; current != null; current = current.previous) {
                if (current.bean == scope.bean) {
                    if (values != null && (current == scope || Arrays.equals(current.ids, scope.ids))) {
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
                if (scope.activeRead != null) {
                    scope.activeRead.record(handles);
                } else if (scope.handles != null && scope == CURRENT.get()) {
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
