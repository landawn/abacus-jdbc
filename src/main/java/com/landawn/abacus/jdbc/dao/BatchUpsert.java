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
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.SqlTransaction;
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
import com.landawn.abacus.util.function.Function;

/**
 * Resolves the match columns once, pairs existing rows with the input, and applies the writes in that order.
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
            final PropInfo property = DaoUtil.mappedProperty(entityInfo, name);
            if (property == null) {
                throw new IllegalArgumentException("No property found with name: '" + name + "' in class: " + type.getName());
            }

            // Match, bind, and exclude from the merge by the same canonical name. Different spellings of
            // one property (e.g. EMAIL and email) must also read a single value from the input.
            if (seen == null || seen.add(property.name)) {
                properties.add(property);
                matchNames.add(property.name);
            }
        }
        matchProperties = properties.toArray(PropInfo[]::new);
    }

    /**
     * Single-pass snapshot of a non-list input collection that validates all elements are non-null
     * during the copy, avoiding a redundant copy and null scan when {@link CrudDao#batchUpsert(Collection, int)}
     * delegates to {@link CrudDao#batchUpsert(Collection, Collection, int)}. Tracks mutations so any override that
     * mutates the received list triggers re-validation.
     *
     * @param <T> the entity element type
     */
    static final class ValidatedBatchList<T> extends ArrayList<T> {
        private static final long serialVersionUID = 1L;
        private boolean modified;

        private ValidatedBatchList(final int initialCapacity) {
            super(initialCapacity);
        }

        static <T> ValidatedBatchList<T> copyAndValidate(final Collection<? extends T> entities) {
            final ValidatedBatchList<T> list = new ValidatedBatchList<>(entities.size());
            boolean first = true;

            for (final T entity : entities) {
                if (entity == null) {
                    throw new IllegalArgumentException(
                            first ? "The first element in the specified collection 'entities' cannot be null" : "An element of 'entities' cannot be null");
                }

                first = false;
                list.addValidated(entity);
            }

            return list;
        }

        private void addValidated(final T element) {
            super.add(element);
        }

        boolean isUnmodified() {
            return !modified;
        }

        void markConsumed() {
            modified = true;
        }

        @Override
        public T set(final int index, final T element) {
            modified = true;
            return super.set(index, element);
        }

        @Override
        public boolean add(final T e) {
            modified = true;
            return super.add(e);
        }

        @Override
        public void add(final int index, final T element) {
            modified = true;
            super.add(index, element);
        }

        @Override
        public void addFirst(final T element) {
            modified = true;
            super.addFirst(element);
        }

        @Override
        public void addLast(final T element) {
            modified = true;
            super.addLast(element);
        }

        @Override
        public boolean addAll(final Collection<? extends T> c) {
            modified = true;
            return super.addAll(c);
        }

        @Override
        public boolean addAll(final int index, final Collection<? extends T> c) {
            modified = true;
            return super.addAll(index, c);
        }

        @Override
        public T remove(final int index) {
            modified = true;
            return super.remove(index);
        }

        @Override
        public boolean remove(final Object o) {
            modified = true;
            return super.remove(o);
        }

        @Override
        public T removeFirst() {
            modified = true;
            return super.removeFirst();
        }

        @Override
        public T removeLast() {
            modified = true;
            return super.removeLast();
        }

        @Override
        protected void removeRange(final int fromIndex, final int toIndex) {
            modified = true;
            super.removeRange(fromIndex, toIndex);
        }

        @Override
        public boolean removeAll(final Collection<?> c) {
            modified = true;
            return super.removeAll(c);
        }

        @Override
        public boolean retainAll(final Collection<?> c) {
            modified = true;
            return super.retainAll(c);
        }

        @Override
        public boolean removeIf(final Predicate<? super T> filter) {
            modified = true;
            return super.removeIf(filter);
        }

        @Override
        public void clear() {
            modified = true;
            super.clear();
        }

        @Override
        public void replaceAll(final UnaryOperator<T> operator) {
            modified = true;
            super.replaceAll(operator);
        }

        @Override
        public void sort(final Comparator<? super T> c) {
            modified = true;
            super.sort(c);
        }

        @Override
        public Iterator<T> iterator() {
            final Iterator<T> delegate = super.iterator();
            return new Iterator<>() {
                @Override
                public boolean hasNext() {
                    return delegate.hasNext();
                }

                @Override
                public T next() {
                    return delegate.next();
                }

                @Override
                public void remove() {
                    modified = true;
                    delegate.remove();
                }

                @Override
                public void forEachRemaining(final Consumer<? super T> action) {
                    delegate.forEachRemaining(action);
                }
            };
        }

        @Override
        public ListIterator<T> listIterator() {
            modified = true;
            return super.listIterator();
        }

        @Override
        public ListIterator<T> listIterator(final int index) {
            modified = true;
            return super.listIterator(index);
        }

        @Override
        public List<T> subList(final int fromIndex, final int toIndex) {
            modified = true;
            return super.subList(fromIndex, toIndex);
        }
    }

    private static <T> ArrayList<T> copyAndValidateToArrayList(final Collection<? extends T> entities) {
        final ArrayList<T> list = new ArrayList<>(entities.size());
        boolean first = true;

        for (final T entity : entities) {
            if (entity == null) {
                throw new IllegalArgumentException(
                        first ? "The first element in the specified collection 'entities' cannot be null" : "An element of 'entities' cannot be null");
            }

            first = false;
            list.add(entity);
        }

        return list;
    }

    @SuppressWarnings("deprecation")
    static <T> List<T> execute(final CrudDao<T, ?, ?> dao, final Collection<? extends T> entities, final Collection<String> matchPropNames, final int batchSize)
            throws SQLException {
        // A Collection need not iterate in the same order twice. Pairing keys from one iteration with the
        // payloads from another can update the wrong row, even before generated IDs change a filtered view.
        final List<T> input;
        final T first;
        if (entities == null || entities.isEmpty()) {
            input = List.of();
            first = null;
        } else if (entities instanceof final ValidatedBatchList<?> validated && validated.isUnmodified()) {
            // WHY: CrudDao.batchUpsert(Collection, int) already snapshotted and null-checked this
            // non-List collection in one pass; reuse it directly to avoid a second copy and scan,
            // and mark it consumed so a retained reference can never skip validation on a later call.
            validated.markConsumed();
            @SuppressWarnings("unchecked")
            final List<T> reused = (List<T>) validated;
            input = reused;
            first = reused.getFirst();
        } else {
            // The three-argument batchUpsert override can observe the hand-off list. Revalidate a
            // modified or reused list into a plain ArrayList before passing it to batchInsert or returning it.
            final ArrayList<T> copied = copyAndValidateToArrayList(entities);
            input = copied;
            first = copied.isEmpty() ? null : copied.getFirst();
        }
        N.checkArgNotEmpty(matchPropNames, cs.matchPropNames);
        N.checkArgPositive(batchSize, cs.batchSize);

        final Class<T> target = dao.targetEntityClass();
        if (target == null && first == null) {
            // A custom implementation can omit the entity class. With no input, only the spelling can be checked.
            for (final String name : matchPropNames) {
                if (Strings.isBlank(name)) {
                    throw new IllegalArgumentException("'matchPropNames' cannot contain a null, empty or blank property name: " + matchPropNames);
                }
            }

            return new ArrayList<>();
        }

        final BatchUpsert<T> operation = new BatchUpsert<>(dao, batchSize, target != null ? target : first.getClass(), matchPropNames);
        return input.isEmpty() ? new ArrayList<>() : operation.run(input);
    }

    private List<T> run(final List<T> input) throws SQLException {
        // A failure of a lookup must mark an enclosing transaction rollback-only just like a failed write.
        // A single row outside a transaction keeps the ordinary upsert semantics, including on JTA connections.
        final javax.sql.DataSource ds = dao.dataSource();
        final SqlTransaction transaction = input.size() > 1 || JdbcUtil.isInTransaction(ds) ? JdbcUtil.beginTransaction(ds) : null;
        Throwable failure = null;

        try {
            final List<T> saved = write(input, match(input));
            if (transaction != null) {
                transaction.commit();
            }
            return saved;
        } catch (final Throwable ex) {
            failure = ex;
            throw ex;
        } finally {
            DaoUtil.rollbackIfNotCommitted(transaction, failure);
        }
    }

    // Count actual stored rows before verification adds alternate lookup keys for the same row.
    private record Matches<T>(List<T> paired, int storedRows) {
    }

    // The input index doubles as the result index. All pending keys share one marker, so a
    // batch of new entities needs no row wrappers. A hit records the last query that saw it.
    private static final class LoadedRow<T> {
        final T entity;
        int lastBatch;
        boolean soleResult;

        LoadedRow(final T entity, final int lastBatch) {
            this.entity = entity;
            this.lastBatch = lastBatch;
        }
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
        final int storedRows = loadRows(distinct, index, remaining);
        if (storedRows == 0) {
            return new Matches<>(List.of(), 0);
        }

        // All keys matched exactly when the stored rows, less any alternate spellings, cover
        // the input index. Skip another hash lookup per key on this common update path.
        final boolean allMatched = storedRows - remaining.size() == distinct.size();
        if (!allMatched) {
            // A scalar null already had an IS NULL lookup and cannot have another spelling.
            distinct.removeIf(key -> key == null || index.get(key) != pending);
        }
        verifyMatches(allMatched ? List.of() : distinct, index, remaining, storedRows);

        final List<T> paired = new ArrayList<>(input.size());
        for (final Object key : keys) {
            paired.add(index.get(key).entity);
        }
        return new Matches<>(paired, storedRows);
    }

    private int loadRows(final List<Object> keys, final Map<Object, LoadedRow<T>> index, final Set<Object> remaining) throws SQLException {
        final Function<T, Object> rowId = keys.size() > batchSize && !idNames.isEmpty() ? DaoUtil.createIdExtractor(idNames, entityInfo) : null;
        int count = 0;
        for (int from = 0, end; from < keys.size(); from = end) {
            end = from + Math.min(batchSize, keys.size() - from);
            final List<Object> batch = keys.subList(from, end);
            final List<T> rows = dao.list(lookupCondition(batch));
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
                }
            }
        }
        return count;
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
    private void verifyMatches(final List<Object> missing, final Map<Object, LoadedRow<T>> index, final Set<Object> remaining, final int storedRows)
            throws SQLException {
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

        if (missing.isEmpty() && (storedRows == 1 || !DaoUtil.mayHaveKeyAliases(entityInfo, matchNames))) {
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
            final LoadedRow<T> row = entry.getValue();
            if (!likelyMatches.add(DaoUtil.normalizedMatchKey(key, matchNames, hint)) || (storedRows > 1 && !row.soleResult && hasNullId(row.entity))) {
                dao.findOnlyOne(matchCondition(key, parts));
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
            if (DaoUtil.mayMatchOutsideHint(property.clazz)) {
                return true;
            }
        }
        return false;
    }

    private void verifyOne(final Object key, final Condition[] parts, final Map<Object, LoadedRow<T>> index, final Set<Object> remaining) throws SQLException {
        // Bind the values captured before the first SELECT. A computed getter or callback
        // could otherwise redirect this write to a different row.
        final T row = dao.findOnlyOne(matchCondition(key, parts)).orElseNull();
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

    private List<T> write(final List<T> input, final Matches<T> matches) throws SQLException {
        if (matches.storedRows == 0) {
            // Both batchUpsert and batchInsert can be overridden. Keep their lists separate from
            // the result while sharing the entities so generated IDs remain visible to the caller.
            final List<T> result = input instanceof ValidatedBatchList ? new ArrayList<>(input) : input;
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
        if (!inserts.isEmpty()) {
            dao.batchInsert(inserts, batchSize);
        }

        // Aliases share the same loaded instance. Merge every input in order, but queue each instance
        // once so database triggers see one final update. Mutable beans can change their hash code on
        // every merge. Only repeated matches need the extra identity table.
        final int updateCount = input.size() - inserts.size();
        final IdentityHashMap<T, Boolean> queued = updateCount > matches.storedRows ? new IdentityHashMap<>(matches.storedRows) : null;
        final List<T> updates = new ArrayList<>(Math.min(updateCount, matches.storedRows));
        final List<T> nullableIds = new ArrayList<>();
        Set<String> ignored = null;

        for (int i = 0; i < paired.size(); i++) {
            final T row = paired.get(i);
            if (row == null) {
                paired.set(i, input.get(i));
                continue;
            }

            if (ignored == null) {
                ignored = DaoUtil.mergeIgnoredPropNames(row.getClass(), idNames, matchNames);
            }
            Beans.mergeInto(input.get(i), row, false, ignored);
            if (queued == null || queued.put(row, Boolean.TRUE) == null) {
                (hasNullId(row) ? nullableIds : updates).add(row);
            }
        }

        if (!updates.isEmpty()) {
            dao.batchUpdate(updates, batchSize);
        }

        if (!nullableIds.isEmpty()) {
            // Nullable IDs need not uniquely identify a row. Match by the original columns and keep the ID out of SET.
            final Collection<String> columns = JdbcUtil.getUpdatePropNames(entityInfo.clazz, new HashSet<>(idNames));
            if (!columns.isEmpty()) {
                for (final T row : nullableIds) {
                    // A concurrent write can change uniqueness between the lookup and the update.
                    if (dao.update(row, columns, DaoUtil.typedAllEqual(row, matchNames, entityInfo.clazz)) > 1) {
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
