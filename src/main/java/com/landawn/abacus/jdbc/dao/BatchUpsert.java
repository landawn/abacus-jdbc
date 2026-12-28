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
package com.landawn.abacus.jdbc.dao;

import java.sql.SQLException;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;
import java.util.function.Predicate;

import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.BatchProjection;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.cs;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Strings;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.function.Function;

/**
 * Resolves the match columns once and merges matching inputs in encounter order. Inserts run first,
 * then updates by ID, then updates by match values for nullable IDs. The result keeps input order.
 * The checked and unchecked CRUD interfaces share this implementation.
 */
final class BatchUpsert<T> {
    private final CrudDao<T, ?, ?> dao;
    private final int batchSize;
    private final BeanInfo entityInfo;
    private final PropInfo[] matchProperties;
    private final List<String> matchNames;
    private final List<String> idNames;
    private final List<PropInfo> idProperties;
    private BatchProjection.Handles handles; // of the loaded rows, or null if the entity class can hold none

    private BatchUpsert(final CrudDao<T, ?, ?> dao, final int batchSize, final Class<?> type, final Collection<String> matchPropNames) {
        this.dao = dao;
        this.batchSize = batchSize;
        entityInfo = ParserUtil.getBeanInfo(type);
        idNames = QueryUtil.idPropNames(type);
        idProperties = N.map(idNames, entityInfo::getPropInfo);

        final List<PropInfo> properties = new ArrayList<>(matchPropNames.size());
        final Set<String> seen = matchPropNames.size() > 1 ? HashSet.newHashSet(matchPropNames.size()) : null;
        matchNames = new ArrayList<>(matchPropNames.size());
        for (final String name : matchPropNames) {
            final PropInfo property = matchProperty(entityInfo, name);

            // Match, bind, and exclude from the merge by the same canonical name. Different spellings of
            // one property (e.g. EMAIL and email) must also read a single value from the input.
            if (seen == null || seen.add(property.name)) {
                properties.add(property);
                matchNames.add(property.name);
            }
        }
        matchProperties = properties.toArray(PropInfo[]::new);
    }

    private static PropInfo matchProperty(final BeanInfo entityInfo, final String name) {
        final PropInfo property = DaoUtil.mappedProperty(entityInfo, name);
        if (property == null) {
            throw new IllegalArgumentException("No property found with name: '" + name + "' in class: " + entityInfo.clazz.getName());
        }
        return property;
    }

    /**
     * Validates non-list input while copying it for the three-argument batchUpsert overload.
     * That overload can be overridden, so it receives a mutable view, never the backing list.
     * AbstractList routes mutations from iterators and views through the indexed methods below.
     *
     * @param <T> the entity element type
     */
    static final class ValidatedBatchList<T> extends AbstractList<T> implements RandomAccess {
        private ArrayList<T> elements;
        private boolean modified;
        private boolean shared;

        private ValidatedBatchList(final ArrayList<T> elements) {
            this.elements = elements;
        }

        static <T> ValidatedBatchList<T> copyAndValidate(final Collection<? extends T> entities) {
            final ArrayList<T> list = new ArrayList<>(entities.size());
            copyNonNullEntities(entities, list);
            return new ValidatedBatchList<>(list);
        }

        boolean isUnmodified() {
            return !modified;
        }

        private ArrayList<T> takeSnapshot() {
            modified = true; // A retained view must be revalidated on the next call.
            shared = true;
            return elements;
        }

        private ArrayList<T> writable() {
            modified = true;
            if (shared) {
                // A DAO callback can still mutate this view after lookup keys have been read.
                // Detach on the first write so a later merge cannot target the wrong row.
                elements = new ArrayList<>(elements);
                shared = false;
            }
            return elements;
        }

        @Override
        public int size() {
            return elements.size();
        }

        @Override
        public T get(final int index) {
            return elements.get(index);
        }

        @Override
        public T set(final int index, final T element) {
            Objects.checkIndex(index, elements.size());
            return writable().set(index, element);
        }

        @Override
        public void add(final int index, final T element) {
            Objects.checkIndex(index, elements.size() + 1);
            writable().add(index, element);
            modCount++;
        }

        @Override
        public boolean addAll(final Collection<? extends T> c) {
            return addAll(size(), c);
        }

        @Override
        public boolean addAll(final int index, final Collection<? extends T> c) {
            Objects.checkIndex(index, elements.size() + 1);
            Objects.requireNonNull(c);
            if (c.isEmpty()) {
                return false;
            }
            if (writable().addAll(index, c)) {
                modCount++;
                return true;
            }
            return false;
        }

        @Override
        public T remove(final int index) {
            Objects.checkIndex(index, elements.size());
            final T removed = writable().remove(index);
            modCount++;
            return removed;
        }

        @Override
        protected void removeRange(final int fromIndex, final int toIndex) {
            Objects.checkFromToIndex(fromIndex, toIndex, elements.size());
            // Clearing an empty view is not a structural change to the parent list.
            if (fromIndex == toIndex) {
                return;
            }
            writable().subList(fromIndex, toIndex).clear();
            modCount++;
        }

        @Override
        public boolean removeAll(final Collection<?> c) {
            Objects.requireNonNull(c);
            if (c.isEmpty() || elements.isEmpty()) {
                return false;
            }
            return removeIf(c::contains);
        }

        @Override
        public boolean retainAll(final Collection<?> c) {
            Objects.requireNonNull(c);
            if (elements.isEmpty()) {
                return false;
            }
            return removeIf(element -> !c.contains(element));
        }

        @Override
        public boolean removeIf(final Predicate<? super T> filter) {
            Objects.requireNonNull(filter);
            if (elements.isEmpty()) {
                return false;
            }
            if (writable().removeIf(filter)) {
                modCount++;
                return true;
            }
            return false;
        }

        // listIterator and subList are deliberately not overridden: a write through an iterator or a view already reaches
        // set, add, remove or removeRange above. Marking the list modified when a view was merely obtained made read-only
        // calls (indexOf, lastIndexOf, equals) force a second copy and null scan of the whole input.
    }

    private static <T> void copyNonNullEntities(final Collection<? extends T> entities, final ArrayList<T> list) {
        for (final T entity : entities) {
            if (entity == null) {
                throw new IllegalArgumentException(
                        list.isEmpty() ? "The first element in the specified collection 'entities' cannot be null" : "An element of 'entities' cannot be null");
            }

            list.add(entity);
        }
    }

    @SuppressWarnings("deprecation")
    static <T> List<T> execute(final CrudDao<T, ?, ?> dao, final Collection<? extends T> entities, final Collection<String> matchPropNames, final int batchSize)
            throws SQLException {
        // Validate matchPropNames and batchSize before copying/scanning entities so invalid arguments fail fast in O(matchPropNames).
        final List<String> names = DaoUtil.snapshotMatchPropNames(matchPropNames);
        N.checkArgPositive(batchSize, cs.batchSize);

        // A Collection need not iterate in the same order twice. Pairing keys from one iteration with the
        // payloads from another can update the wrong row, even before generated IDs change a filtered view.
        final List<T> input;
        final boolean shared;
        final T first;
        if (entities == null || entities.isEmpty()) {
            input = List.of();
            shared = false;
            first = null;
        } else if (entities instanceof final ValidatedBatchList<?> validated && validated.isUnmodified()) {
            @SuppressWarnings("unchecked")
            final List<T> reused = (List<T>) validated.takeSnapshot();
            input = reused;
            shared = true;
            first = reused.getFirst();
        } else {
            // The three-argument batchUpsert override can observe the hand-off list. Revalidate a
            // modified or reused list into a plain ArrayList before passing it to batchInsert or returning it.
            final ArrayList<T> copied = new ArrayList<>(entities.size());
            copyNonNullEntities(entities, copied);
            input = copied;
            shared = false;
            first = copied.isEmpty() ? null : copied.getFirst();
        }

        final Class<T> target = dao.targetEntityClass();
        if (input.isEmpty()) {
            if (target == null) {
                // A custom implementation can omit the entity class. With no input, only the spelling can be checked.
                for (final String name : names) {
                    if (Strings.isBlank(name)) {
                        throw new IllegalArgumentException("'matchPropNames' cannot contain a null, empty or blank property name: " + names);
                    }
                }
            } else {
                final BeanInfo entityInfo = ParserUtil.getBeanInfo(target);
                for (final String name : names) {
                    matchProperty(entityInfo, name);
                }
            }

            return new ArrayList<>();
        }

        final BatchUpsert<T> operation = new BatchUpsert<>(dao, batchSize, target != null ? target : first.getClass(), names);
        if (!BatchProjection.mayReadHandles(operation.entityInfo)) {
            return operation.run(input, shared);
        }

        // As in Dao.upsert, nobody else can reach a JDBC handle (e.g. a Blob) of a loaded row that the merge replaced, that
        // belongs to a repeated lookup of the row, or whose write or commit failed.
        return BatchProjection.Handles.use(handles -> {
            operation.handles = handles;
            final List<T> saved = operation.run(input, shared);
            handles.deliverWritten(saved);
            return saved;
        });
    }

    private List<T> run(final List<T> input, final boolean shared) throws SQLException {
        return DaoUtil.executeUpsert(dao, input.size() > 1, () -> write(input, match(input), shared));
    }

    private List<T> load(final Throwables.Supplier<List<T>, SQLException> lookup) throws SQLException {
        return handles == null ? lookup.get() : handles.load(dao, entityInfo, lookup);
    }

    // Count actual stored rows before verification adds alternate lookup keys for the same row.
    private record Matches<T>(List<T> paired, List<Object> lookupKeys, int storedRows) {
    }

    // The input index doubles as the result index. All pending keys share one marker, so a
    // batch of new entities needs no row wrappers. A hit records the last query that saw it.
    private static final class LoadedRow<T> {
        final T entity;
        int lastBatch;
        boolean soleResult;
        boolean ambiguousBatch;

        LoadedRow(final T entity, final int lastBatch) {
            this.entity = entity;
            this.lastBatch = lastBatch;
        }
    }

    private record LoadResult(int storedRows, boolean anyOversizedBatch) {
    }

    private Matches<T> match(final List<T> input) throws SQLException {
        final List<Object> keys = new ArrayList<>(input.size());
        final List<Object> distinct = new ArrayList<>(input.size());
        final Map<Object, LoadedRow<T>> index = HashMap.newHashMap(input.size());
        final LoadedRow<T> pending = new LoadedRow<>(null, -1);
        for (final T entity : input) {
            final Object key = DaoUtil.matchKey(entity, matchProperties);
            keys.add(key);
            if (index.putIfAbsent(key, pending) == null) {
                distinct.add(key);
            }
        }

        // An extra result spelling can be an alias for a requested key, or a separate row
        // matching the same predicate. Resolve these before issuing any writes.
        final Set<Object> remaining = new HashSet<>();
        final LoadResult loaded = loadRows(distinct, index, remaining);
        final int storedRows = loaded.storedRows;
        if (storedRows == 0) {
            return new Matches<>(List.of(), List.of(), 0);
        }

        // All keys matched exactly when the stored rows, less any alternate spellings, cover
        // the input index. Skip another hash lookup per key on this common update path.
        final boolean allMatched = storedRows - remaining.size() == distinct.size();
        if (!allMatched) {
            // A scalar null already had an IS NULL lookup and cannot have another spelling.
            distinct.removeIf(key -> key == null || index.get(key) != pending);
        }
        verifyMatches(allMatched ? List.of() : distinct, index, remaining, storedRows, loaded.anyOversizedBatch);

        final List<T> paired = new ArrayList<>(input.size());
        for (final Object key : keys) {
            paired.add(index.get(key).entity);
        }
        return new Matches<>(paired, keys, storedRows);
    }

    private LoadResult loadRows(final List<Object> keys, final Map<Object, LoadedRow<T>> index, final Set<Object> remaining) throws SQLException {
        final Function<T, Object> rowId = keys.size() > batchSize && !idNames.isEmpty() ? DaoUtil.createIdExtractor(idNames, entityInfo) : null;
        int count = 0;
        boolean anyOversizedBatch = false;
        for (int from = 0, end; from < keys.size(); from = end) {
            end = from + Math.min(batchSize, keys.size() - from);
            final List<Object> batch = keys.subList(from, end);
            final List<T> rows = load(() -> dao.list(lookupCondition(batch)));
            // By pigeonhole principle, unique match keys can never return more rows than queried keys.
            final boolean oversized = rows.size() > batch.size();
            anyOversizedBatch |= oversized;
            if (rows.isEmpty() && keys.size() > batchSize) {
                // These predicates had no hits, so they cannot hide aliases of hits in other
                // batches. Only this working list changes, never the input or its ordered keys.
                Collections.fill(batch, null);
            }
            for (final T row : rows) {
                final Object key = DaoUtil.matchKey(row, matchProperties);
                final LoadedRow<T> previous = index.get(key);
                if (previous == null || previous.entity == null) {
                    if (previous == null) {
                        remaining.add(key);
                    }
                    final LoadedRow<T> loaded = new LoadedRow<>(row, from);
                    loaded.soleResult = rows.size() == 1;
                    loaded.ambiguousBatch = oversized;
                    index.put(key, loaded);
                    count++;
                } else {
                    // A case-insensitive database can return one row in several batches. Keep the
                    // original instance, and detect repeats within any batch, including later ones.
                    if (previous.lastBatch == from || !sameRow(previous.entity, row, rowId)) {
                        throw new IllegalStateException("Duplicate key (attempted merging values " + previous.entity + " and " + row + ")");
                    }
                    previous.lastBatch = from;
                    previous.soleResult |= rows.size() == 1;
                    previous.ambiguousBatch |= oversized;
                }
            }
        }
        return new LoadResult(count, anyOversizedBatch);
    }

    private static <T> boolean sameRow(final T first, final T second, final Function<T, Object> rowId) {
        return rowId == null || N.equals(DaoUtil.valueKey(rowId.apply(first)), DaoUtil.valueKey(rowId.apply(second)));
    }

    private Condition lookupCondition(final List<Object> keys) {
        if (matchProperties.length == 1) {
            return DaoUtil.singlePropValuesToCondition(matchNames.getFirst(), keys, entityInfo);
        }

        final Condition[] alternatives = new Condition[keys.size()];
        final Condition[] parts = new Condition[matchProperties.length];
        for (int i = 0; i < keys.size(); i++) {
            alternatives[i] = matchCondition(keys.get(i), parts);
        }
        return Filters.or(alternatives);
    }

    private Condition matchCondition(final Object key, final Condition[] parts) {
        for (int i = 0; i < matchProperties.length; i++) {
            final PropInfo property = matchProperties[i];
            parts[i] = DaoUtil.typedEqual(property.name, DaoUtil.matchValue(key, i), property);
        }
        return Filters.and(parts);
    }

    /** Confirms ambiguous database comparisons before any inserts or updates. */
    private void verifyMatches(final List<Object> missing, final Map<Object, LoadedRow<T>> index, final Set<Object> remaining, final int storedRows,
            final boolean anyOversizedBatch) throws SQLException {
        if (missing.isEmpty() && !remaining.isEmpty()) {
            throw ambiguousMatch();
        }

        // WHY: when a single unmatched input key produced the sole stored row under a different
        // spelling (e.g. case-insensitive "ABC" matching stored "abc"), only that key could have
        // selected the row and uniqueness is already established — pair directly without a 2nd SELECT.
        if (storedRows == 1 && !remaining.isEmpty() && missing.size() == 1) {
            index.put(missing.getFirst(), index.get(remaining.iterator().next()));
            return;
        }

        if (missing.isEmpty() && !anyOversizedBatch && (storedRows == 1 || !DaoUtil.mayHaveKeyAliases(entityInfo, matchNames))) {
            return;
        }

        final Set<Object> likelyMatches = HashSet.newHashSet(storedRows);
        final boolean checkMisses = mayMatchOutsideHint();
        final Function<Object, Object> hint = checkMisses ? DaoUtil.matchHintForBatch(index.keySet(), matchNames.size() > 1)
                : DaoUtil::normalizedMatchCandidate;
        final Condition[] parts = new Condition[matchProperties.length];
        for (final Map.Entry<Object, LoadedRow<T>> entry : index.entrySet()) {
            final Object key = entry.getKey();
            if (entry.getValue().entity == null || remaining.contains(key)) {
                continue;
            }
            // For a nullable ID, UPDATE will use the match columns themselves. Even two exact
            // spellings with different hints under a custom collation can then update both rows.
            // A lookup returning this row alone already established uniqueness under SQL equality.
            // Oversized batches must also be verified even when hints did not collide.
            final LoadedRow<T> row = entry.getValue();
            if (!likelyMatches.add(DaoUtil.normalizedMatchKey(key, matchNames, hint)) || row.ambiguousBatch
                    || (storedRows > 1 && !row.soleResult && hasNullId(row.entity))) {
                load(() -> dao.findOnlyOne(matchCondition(key, parts)).toList());
            }
        }

        for (final Object key : remaining) {
            likelyMatches.add(DaoUtil.normalizedMatchKey(key, matchNames, hint));
        }

        if (missing.isEmpty()) {
            return;
        }

        // When one row has no exact match, hold back one likely spelling. If all other
        // predicates miss, only this one could have selected the row in the first place.
        final boolean canInfer = checkMisses && storedRows == 1 && !remaining.isEmpty() && missing.size() > 1;
        Object deferred = null;
        for (int i = 0; i < missing.size(); i++) {
            final Object key = missing.get(i);
            if (likelyMatches.contains(DaoUtil.normalizedMatchKey(key, matchNames, hint))) {
                if (canInfer && deferred == null) {
                    deferred = key;
                } else {
                    verifyOne(key, parts, index, remaining);
                }
                missing.set(i, null);
            }
        }

        missing.removeIf(Objects::isNull);
        if (checkMisses) {
            // An exact hit can hide a second spelling or a timestamp that lost precision
            // in the driver. Treating that input as new can cause a duplicate-key INSERT.
            // Check possible inserts in groups so a batch of misses costs one more query.
            for (int from = 0, end; from < missing.size(); from = end) {
                end = from + Math.min(batchSize, missing.size() - from);
                DaoUtil.verifyMissingKeys(missing.subList(from, end), group -> dao.exists(lookupCondition(group)),
                        key -> verifyOne(key, parts, index, remaining));
            }

            if (deferred != null) {
                if (remaining.isEmpty()) {
                    verifyOne(deferred, parts, index, remaining);
                } else {
                    index.put(deferred, index.get(remaining.iterator().next()));
                    return;
                }
            }
        } else {
            for (final Object key : missing) {
                if (remaining.isEmpty()) {
                    break;
                }
                verifyOne(key, parts, index, remaining);
            }
        }

        if (!remaining.isEmpty()) {
            throw ambiguousMatch();
        }
    }

    private boolean mayMatchOutsideHint() {
        for (final PropInfo property : matchProperties) {
            if (DaoUtil.mayMatchOutsideHintFor(property)) {
                return true;
            }
        }
        return false;
    }

    private void verifyOne(final Object key, final Condition[] parts, final Map<Object, LoadedRow<T>> index, final Set<Object> remaining) throws SQLException {
        // Bind the values captured before the first SELECT. A computed getter or callback
        // could otherwise redirect this write to a different row.
        final T row = N.firstOrNullIfEmpty(load(() -> dao.findOnlyOne(matchCondition(key, parts)).toList()));
        if (row != null) {
            final Object rowKey = DaoUtil.matchKey(row, matchProperties);
            // A row committed since the batch lookup can first appear here. All aliases must merge into the same entity.
            LoadedRow<T> original = index.get(rowKey);
            if (original == null || original.entity == null) {
                original = new LoadedRow<>(row, -1);
                index.put(rowKey, original);
            }
            index.put(key, original);
            remaining.remove(rowKey);
        }
    }

    private static IllegalStateException ambiguousMatch() {
        return new IllegalStateException("The batch lookup returned additional rows for a match key. Use unique match columns.");
    }

    private List<T> write(final List<T> input, final Matches<T> matches, final boolean shared) throws SQLException {
        if (matches.storedRows == 0) {
            // Both batchUpsert and batchInsert can be overridden. Keep their lists separate from
            // the result while sharing the entities so generated IDs remain visible to the caller.
            final List<T> result = shared ? new ArrayList<>(input) : input;
            dao.batchInsert(new ArrayList<>(result), batchSize);
            return result;
        }

        final List<T> paired = matches.paired;
        final List<T> inserts = new ArrayList<>();
        for (int i = 0; i < paired.size(); i++) {
            if (paired.get(i) == null) {
                inserts.add(input.get(i));
            }
        }
        final int updateCount = paired.size() - inserts.size();

        // Merge matched rows before invoking batchInsert so an immutable target or unmatched subclass
        // property fails fast without executing inserts, firing triggers, or burning sequence values.
        // Aliases share the same loaded instance. Merge every input in order, but queue each instance
        // once so database triggers see one final update. Mutable beans can change their hash code on
        // every merge. Only repeated matches need the extra identity table.
        final IdentityHashMap<T, Boolean> queued = updateCount > matches.storedRows ? new IdentityHashMap<>(matches.storedRows) : null;
        final List<T> updates = new ArrayList<>(Math.min(updateCount, matches.storedRows));
        final List<Integer> nullableIdIndexes = new ArrayList<>();
        Class<?> ignoredClass = null;
        Set<String> ignored = null;

        for (int i = 0; i < paired.size(); i++) {
            final T row = paired.get(i);
            if (row == null) {
                paired.set(i, input.get(i));
                continue;
            }

            if (row.getClass() != ignoredClass) {
                ignoredClass = row.getClass();
                ignored = DaoUtil.mergeIgnoredPropNames(ignoredClass, idNames, matchNames);
            }
            Beans.mergeInto(input.get(i), row, false, ignored);
            if (queued == null || queued.put(row, Boolean.TRUE) == null) {
                if (hasNullId(row)) {
                    nullableIdIndexes.add(i);
                } else {
                    updates.add(row);
                }
            }
        }

        if (!inserts.isEmpty()) {
            dao.batchInsert(inserts, batchSize);
        }

        // Several inputs can merge into one row. Capture the distinct update count before
        // a batchUpdate override can resize its argument.
        final int expectedUpdates = updates.size();
        if (expectedUpdates > 0 && dao.batchUpdate(updates, batchSize) > expectedUpdates) {
            throw new DuplicateResultException("More records updated than expected for ID properties " + idNames);
        }

        if (!nullableIdIndexes.isEmpty()) {
            // A write callback can mutate the loaded match values. Use them only in the original
            // predicate and never let the mutated values (or the nullable ID) enter SET.
            final Set<String> excluded = new HashSet<>(idNames);
            excluded.addAll(matchNames);
            final Collection<String> columns = JdbcUtil.getUpdatePropNames(entityInfo.clazz, excluded);
            if (!columns.isEmpty()) {
                final Condition[] parts = new Condition[matchProperties.length];
                for (final int index : nullableIdIndexes) {
                    // The merge or an earlier write callback can change a loaded property. Reuse the
                    // predicate that selected this row so a changed getter cannot redirect the UPDATE.
                    final Condition predicate = matchCondition(matches.lookupKeys.get(index), parts);
                    // A concurrent write can change uniqueness between the lookup and the update.
                    if (dao.update(paired.get(index), columns, predicate) > 1) {
                        throw new DuplicateResultException("More than one record updated for match properties " + matchNames);
                    }
                }
            }
        }

        return paired;
    }

    private boolean hasNullId(final Object row) {
        for (final PropInfo property : idProperties) {
            if (property.getPropValue(row) == null) {
                return true;
            }
        }
        return false;
    }
}
